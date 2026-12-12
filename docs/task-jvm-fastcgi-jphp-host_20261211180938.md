# Spec：基于现有 JPHP 跑通 JVM 侧 FastCGI RESPONDER

> 迁入本仓库时把文档内的本机路径改写成了仓库视角；技术内容与原始记录一致。

- 编号：无 issue 跟踪（个人研究项目，提交信息用描述式，不臆造编号）
- 日期：2026-12-11
- 关联：[jvm-php-fastcgi-design.md](./jvm-php-fastcgi-design.md) 第 3 节（L1 协议实测）、第 4.3 节（三个已验证钩子）、第 4.5 节（常驻化风险）
- 引擎基线：`jphp` 子仓 `port/jdk17-build` 分支（提交 `19a4d149`），标准库天花板 458 函数
- 状态：**已实施并验收完毕**（P0 含模块缓存）。第 3 节是编码前的设计稿，文件名/布局与实际交付有出入，以 §8.7 的交付物表和 README 为准。

## 1. 概要设计

### 1.1 背景与目标

设计文档已经量化了两条互相独立的障碍：L1（在 JVM 上讲 FastCGI 协议）难度低且协议字段已逐条实测；L2（JPHP 的标准库只有 458 个函数，`preg_*` 一个没有）是按人年计的大坑。你现在的指示是把这两件事**解耦**：先只解决 L1，用现成的 JPHP 作为被承载的引擎，把「nginx → JVM 常驻进程 → 执行 .php → 回响应」这条链路真正跑通；PHP 兼容层的完整适配（选 Quercus、搬适配层、还是 joni 自建）留到链路可验证之后再决策。

业务目标（做到什么程度算完成）：

1. 一个 JVM 常驻进程监听 TCP，nginx `fastcgi_pass` 指过去后，浏览器/`curl` 能拿到真实响应；
2. 同一份 PHP 语料，分别经 **php-fpm（基线）** 与 **本 JVM 服务** 处理，响应可逐字节差分——这是判断 L1 是否真的对齐 fpm 的唯一硬证据；
3. 进程在任何脚本异常（未捕获 Throwable、`exit`、死循环、非法 `SCRIPT_FILENAME`）下**都不退出**，且能继续服务后续请求；
4. 语料限定在 JPHP 现有 458 函数的能力圈内，所以第 2 条的失败只可能来自协议层或 CGI 语义层，不会与 L2 的标准库缺口混在一起。

技术原则：

- **不为 L1 引入外部依赖**。协议已在 3.1/3.4 逐字段实测（8 字节头、6 个必需记录类型、`FCGI_MPXS_CONNS=0`），手写约 500 行即可（协议层 ~250 + CGI 装配 ~150 + 引擎适配 ~100），不引 Netty/jFastCGI。理由：MPXS=0 意味着一条连接同一时刻只有一个在途请求，状态机是线性的，库能提供的并发多路复用我们用不上，反而多一层不可控。
- **协议层与引擎层严格隔离**。`fcgi` 包只认 `byte[]` 和参数 map，不知道 JPHP 存在；引擎调用收在一个接口后面。这样下一步无论换成 Quercus 还是自建 preg 栈，L1 代码零改动。
- **只加 L1 自身所需的最小 PHP 侧接口**：`header()`/`http_response_code()`/`header_remove()` 三个函数 + 一个 `RequestStream`（接管 `php://` 协议，见 D3）。这四样不是「PHP 兼容适配」的一部分，而是 CGI 输入输出协议的组成部分——没有头函数响应头无从产生，没有 `RequestStream` 脚本会往 JVM 控制台漏字节。除此之外不补任何标准库函数。

### 1.2 非目标（明确不做，避免范围漂移）

| 不做 | 原因 | 归到 |
|---|---|---|
| `preg_*` / `mb_*` / `curl_*` / `openssl_*` / `session_*` 等标准库补齐 | 正是你要留到下一步决策的部分 | S-next |
| 测试语料里出现上述函数 | 会让「L1 是否跑通」和「JPHP 能吃多少存量」两个问题混淆 | 见 §4.1 的能力闸门 |
| FastCGI 多路复用（一条连接并发多请求） | 实测 `php-cgi` 自己 `FCGI_MPXS_CONNS=0`，nginx 也不依赖 | 不做 |
| `AUTHORIZER` / `FILTER` 角色 | nginx 只用 RESPONDER | 不做 |
| multipart/form-data 的 `$_FILES` 解析 | 与链路验证无关 | P1 |
| `fastcgi_finish_request()` | JPHP 无此函数，且需要一个 flush-后-继续跑的引擎钩子 | P1 |
| 脚本热重载、编译产物持久化 | 先证明协议对，再谈性能 | P1 |
| Unix domain socket 监听 | TCP 已够（nginx `fastcgi_pass 127.0.0.1:9100`）；UDS 只需换 `ServerSocketChannel` 的 `UnixDomainSocketAddress`，留接口 | P1 |

### 1.3 系统边界与复用/新建划分

```mermaid
flowchart LR
    subgraph EX["已存在（复用，不改）"]
      NG["nginx 1.x<br/>已在跑，8100/8101 已占"]
      FPM["php-fpm 8.5.12<br/>unix:/run/php-fpm/www.sock<br/>= 差分基线"]
      JP["JPHP port/jdk17-build<br/>458 函数 / 已实测三钩子"]
    end
    subgraph NEW["本项目新建"]
      direction TB
      A["协议层（约 250 行）<br/>帧编解码 / 连接状态机<br/>只认 byte[] 与 map，不知 JPHP"]
      B["引擎适配层（约 100 行）<br/>EngineBackend 接口<br/>+ JphpBackend 实现"]
      C["CGI 层（约 150 行）<br/>参数装配 $_SERVER/$_GET/$_POST<br/>响应头缓冲 + php:// 接管"]
      D["main + 生命周期<br/>每连接一线程 / 每N请求断连换env<br/>优雅关闭"]
      A --> C --> B
      D --> A
    end
    NG -->|fastcgi_pass 127.0.0.1:9100| A
    B -->|Environment per request| JP
    NG -.->|同 location 换 upstream| FPM
```

新建代码放在 `jphp` 子仓**之外**：`jphp-fastcgi（本仓库）/`。理由——`jphp/` 是上游 clone，工作树要保持干净以便随时 `git fetch` 对比上游；宿主是我们自己的东西，不该混进 fork 的历史。`port/jdk17-build` 分支上只做真正属于引擎的补丁（本 spec 只有 §2.4 那一处一行改动，且排在链路跑通之后）。

### 1.4 关键设计决策

**D1：一连接一线程，串行处理，不做多路复用。** 依据是 3.4 的实测 `FCGI_MPXS_CONNS=0`、`FCGI_MAX_CONNS=2`、`FCGI_MAX_REQS=2`。接口上把「连接内并发度」写成常量，将来要改不动协议层。

**D2：每请求一个新 `Environment`，共享一个 `CompileScope`。** 4.2/4.5 已定位：`ModuleManager` 是每 Environment 一份（`env/ModuleManager.java:14-16`），所以共享 scope 也躲不开每请求重新编译（实测 compile≈42ms）。**P0 阶段接受这 42ms**，因为目标是协议正确性；预热器列为 P1，且要先修 §2.4 那一行。

这条要对「预热」的期望值做一次纠偏（本轮读 `Environment.java` 全文的结论，别把 P1 想成免费的）：`Environment(parent, output)` 第一句是转调 `Environment(scope, output)`，而后者在 `:296` 起有一整段 `for (Extension e : scope.extensions.values()) { e.onLoad(this); … }` 的**扩展重注册**（把 Zend/Json 的全部函数、类、常量再往新 env 的 map 里灌一遍），加上 fork 自己 `:216-224` 的 `classMap.putAll` + 逐个 `ClassEntity.initEnvironment(this)`。也就是说 fork 相对冷建**只省下 `importModule` 那 42ms 编译**，注册开销一分不掉。所以 P1 的真实收益要先量出来（`JphpLink` 式的计时代码，分别测「冷建 env」「fork env」「env+命中模块缓存」三档），再决定值不值得为此改引擎。**不要在 P0 里顺手做预热**。这个取舍写进 spec，免得后面把「慢」误当成「协议层有问题」。

**D3：响应头由宿主缓冲，且必须接管 `php://` 协议。** 4.3 实测脚本 `echo` 全部落进 per-request 的 `ByteArrayOutputStream`，但 `php://stdout` 绕过它直写 `System.out`（`ext/core/classes/stream/MiscStream.java:82`）。本轮把这条读全了，发现问题比「stdout 漏出去」更大——`MiscStream.__construct` 只认四个路径（`:80-88`）：

| 脚本写法 | JPHP 现状 | 对常驻服务的后果 |
|---|---|---|
| `php://stdout` | `outputStream = System.out`（`:82-83`） | 响应体撕裂：这段字节直接进了 JVM 标准输出，不进 FastCGI 帧 |
| `php://stderr` | `outputStream = System.err`（`:86-87`） | 同上，且与宿主的 STDERR 记录混流 |
| `php://stdin` | `inputStream = System.in`（`:84-85`） | **危险**：读的是 JVM 自己的标准输入。用 nohup/管道启动时这会读到不该读的字节或直接挂住线程 |
| `php://input`（读原始请求体，REST 类存量代码几乎必用） | `MiscStream` 无此分支 → `:88` 抛 `Unknown type stream - input` | 差分表现为「fpm 拿到 body、JVM 报 warning」 |
| `php://output`（`file_put_contents('php://output', …)`） | 同样无分支 → 抛错 | 同上 |
| `php://memory` | 正常（`:80-81`） | 无需处理 |

所以 P0 的做法不是"屏蔽 stdout"这么轻，而是**给每个请求换一个 `php://` 协议实现**。机制在源码里是现成的、且有同仓先例：

- `Stream.java:343 public static void registerProtocol(Environment env, String protocol, Class<? extends Stream> clazz)` 写的是 `env.setUserValue(Stream.class.getName()+"#"+protocol, …)`，**每 env 一份**；`Stream.java:218` 的 `of()` 按 `Stream#<protocol>` 取类名 → `env.fetchClass(...)` 实例化（`:229 newObject(env, trace, true, path, mode)`）。
- 先例就在同一个包：`MemoryMiscStream.java:14` 是 `extends MiscStream` 的**原生子类**，`@Name("php\\io\\MemoryStream")` + 覆盖 `@Signature __construct` + 构造器写成 `(Environment env, ClassEntity clazz)`，然后 `super.__construct(env, new StringMemory("memory"), args[1])`。我们要做的 `RequestStream` 与它同构。
- `getClassName()` 取的是 `@Name` 注解值（`reflection/support/ReflectionUtils.java:16-26`），而 `fetchClass` 用**小写名**查 `classMap`（`Environment.java:644`），查不到会回落 `scope.fetchUserClass()`（`:652`）——所以新类必须 `registerClass(scope, RequestStream.class)` 注册进 scope 才能被 `of()` 解析到。`Extension.registerClass` 在 `ext/support/Extension.java:88`，`onLoad(Environment)` 在 `:68`，正是每 env 的挂点。

落地三步：

1. `WebCompatExtension.onRegister(scope)`：`registerFunctions(new HeaderFunctions())` + `registerClass(scope, RequestStream.class)`；
2. `WebCompatExtension.onLoad(env)`：`Stream.registerProtocol(env, "php", RequestStream.class)`；
3. `RequestStream extends MiscStream`，`@Name("php\\io\\FcgiStream")`，覆盖 `__construct` 时**把路径判断全部写成 `equals`**（顺带绕开下面那个上游缺陷），并按 PHP 语义分派：`stdout`/`output` → 本请求输出缓冲（与 `echo` 同一个 `ByteArrayOutputStream`，混排顺序才和 fpm 一致）；`stderr` → 本请求 STDERR 缓冲；`input`/`stdin` → 由 STDIN 记录拼出的请求体 `ByteArrayInputStream`（fpm 下 `php://stdin` 其实是 `/dev/null`，这里给请求体更贴近脚本预期，差异记入 README）；`memory` → 透传父类。

   注册方式已核对可行：`Stream extends BaseObject`（`Stream.java:36`），不是 `BaseWrapper`，所以用 `registerClass` 而不是 `registerWrapperClass`——后者才是 `Extension.java:89` 会抛 `Class already registered` / "Please use registerWrapperClass" 的那条路。`CoreExtension.java:125` 自己就是这么注册 `MiscStream` 的。

**这条是 P0 必做项，不是可选优化**：`php://stdin` 误读 JVM 标准输入足以让线程挂死或读到脏字节，而「进程绝不退出」是本次的验收判据之一。风险点只有一个——`RequestStream` 覆盖 `@Signature __construct` 能否被子类 ClassEntity 正确分发；有 `MemoryMiscStream` 在，这条属于已验证的框架用法，但编码时仍要先用一个 `php://stdout` 最小脚本单独验一次，别和协议层问题混在一起排查。

另外 `MiscStream.java:82` 的 `"stdout".endsWith(path)` 操作数写反了（应为 `path.equals("stdout")`，同文件 `stdin`/`stderr` 用的都是 `equals`），意味着 `php://t`、`php://ut` 都会被当成 stdout 打开。本 spec 不改引擎，记为上游 issue；我们的 `RequestStream` 自己写对即可。

**D4：状态行走 `Status:` 头，不写协议字段。** 3.3 实测 php-cgi 的行为如此（`Status: 404 Foo` → nginx 侧转 `HTTP/1.1 404`），我们对齐它而不是发明新机制。

**D5：任何引擎异常都收敛成一条 END_REQUEST，绝不 `System.exit`。** 4.3 明确 `Environment.java:934-935` 的 `catchUncaught` 分支会 `System.exit(exitCode)`。所以只走 `include`/`includeNoThrow` 并在外层 `catch (Throwable)`，把 `DieException`（正常 `exit`）与真异常分开计账。

## 2. 详细设计

### 2.1 协议层：帧编解码与连接状态机

记录头（8 字节，实测于 3.1）：

```
偏移 0        1        2..3          4..5          6      7
     +--------+--------+-------------+-------------+------+--------+
     |version | type   | requestId   | contentLen  | pad  | reserv |
     |  =1    |        |  大端 UInt16|  大端 UInt16|1Byte | 1Byte  |
     +--------+--------+-------------+-------------+------+--------+
     后接 contentLen 字节负载，再 pad 字节补齐到 8 的倍数
```

必须实现的记录类型（值来自 3.2 实测表）：

| 常量 | 值 | 方向 | P0 是否实现 |
|---|---|---|---|
| `BEGIN_REQUEST` | 1 | 收 | 是。校验 role==RESPONDER(1)，否则回 `END_REQUEST(protocolStatus=UNKNOWN_ROLE=3)`；`flags & FCGI_KEEP_CONN` 决定是否关连接 |
| `ABORT_REQUEST` | 2 | 收 | 记标志位，请求结束时丢弃输出（超时看门狗也用它） |
| `END_REQUEST` | 3 | 发 | 是。`appStatus` UInt32 + `protocolStatus` UInt16 + 2 字节 reserved，`len=8` |
| `PARAMS` | 4 | 收 | 是。名称/值长度 <128 单字节，`>=128` 用 `0x80|len` 双字节大端；**空 PARAMS 记录 = 参数结束** |
| `STDIN` | 5 | 收 | 是。空 STDIN 记录 = 请求体结束 |
| `STDOUT` | 6 | 发 | 是。负载 >65535 必须切成多条 |
| `STDERR` | 7 | 发 | 是。未捕获异常与 warning 走这里（php-fpm 行为） |
| `DATA` | 8 | 收 | 收下并挂起（nginx 的 `fastcgi_split_path_info` 会发），P0 不参与语义 |
| `GET_VALUES` | 9 | 收 | 是。回 `FCGI_MAX_CONNS/FCGI_MAX_PROCS/FCGI_MPXS_CONNS=0`，与 3.4 实测的 php-cgi 应答同构 |
| `GET_VALUES_RESULT` | 10 | 发 | 同上 |
| `UNKNOWN_TYPE` | 11 | 发 | 是。收到未知 type 时回，`requestId=0` |

连接状态机（单连接内，严格线性）：

```mermaid
stateDiagram-v2
    [*] --> OPEN: accept
    OPEN --> PARAMS: BEGIN_REQUEST(role=RESPONDER)
    OPEN --> OPEN: BEGIN_REQUEST(role≠RESPONDER)<br/>END_REQUEST(UNKNOWN_ROLE)
    PARAMS --> BODY: 空 PARAMS 记录<br/>→ 装配 CGI 变量
    BODY --> RUN: 空 STDIN 记录<br/>→ 交给引擎
    RUN --> DONE: 引擎返回 / DieException / Throwable
    DONE --> PARAMS: KEEP_CONN 且未越 maxRequests
    DONE --> [*]: 非 KEEP_CONN 或达到 maxRequests → 关连接
    PARAMS --> [*]: 连接被对端关闭
    BODY --> [*]: 连接被对端关闭
```

超时与异常边界：

| 情况 | 处理 | 依据 |
|---|---|---|
| 半包（头读了 3 字节连接断） | 丢弃该连接，不回 END_REQUEST | nginx 侧会自己记 502 |
| `contentLen` 声明超过实际 | 读到 EOF 即止，按已读内容处理 | 宽松接受，与 php-cgi 一致 |
| 单条 STDOUT >64KB | 切多条 | 3.1 实测负载上限 `0xffff` |
| 请求超过 `request.termination-timeout` | 看门狗置 abort 标志 → 已缓冲内容丢弃 → `END_REQUEST(appStatus=非0, protocolStatus=REQUEST_COMPLETE)`，并**关闭该连接**迫使 nginx 重连换新线程 | 3.5 表里 php-fpm 的 `request_terminate_timeout` 对应做法；PHP 循环不检查中断，只能弃用 worker |

### 2.2 CGI 变量装配

nginx 发来的 PARAMS 已是 CGI/1.1 环境变量集，宿主的工作是：**(a)** 校验安全，**(b)** 补齐 JPHP 不会自己填的部分，**(c)** 解析 `$_GET`/`$_POST`/`$_COOKIE`。

安全闸门（P0，对应 3.5 的 `security.limit_extensions`）：

```
SCRIPT_FILENAME 必须存在且是普通文件
扩展名 ∈ {.php, .phar}                    ← 白名单，可配
规范化后路径必须以 DOCUMENT_ROOT 为前缀     ← 防 ../ 穿越
任一不满足 → 回 STDOUT 内容 "Status: 404 Not Found\r\n\r\nFile not found."
              + END_REQUEST(REQUEST_COMPLETE)
```

最后那句刻意与 php-fpm 的 404 字节完全一致（3.3 里 nginx 显示 `File not found.` 就是这条），这样差分测试时 nginx 行为不会因我们而变。

`$_SERVER` 映射表（键名必须逐字对齐，存量 PHP 大量按这些键分支）：

| 来源 | 键 | 备注 |
|---|---|---|
| PARAMS 原样透传 | `REQUEST_METHOD`、`QUERY_STRING`、`CONTENT_TYPE`、`CONTENT_LENGTH`、`GATEWAY_INTERFACE`、`REMOTE_ADDR`、`REMOTE_PORT`、`SERVER_ADDR`、`SERVER_PORT`、`SERVER_SOFTWARE`、`SERVER_PROTOCOL`、`REQUEST_URI`、`DOCUMENT_ROOT`、`PATH_TRANSLATED`、`PATH_INFO`、`SCRIPT_NAME` | 3.3 实测基线拿到 31 个键，`baseline-response.json` 是逐项对齐的对照表 |
| 宿主合成 | `FCGI_ROLE=RESPONDER`、`PHP_SELF`、`REQUEST_TIME_FLOAT`、`REQUEST_TIME` | fpm 会注入 `FCGI_ROLE`；baseline 实测有它，缺了应用会走错分支 |
| 全部 `HTTP_*` 参数 | `HTTP_COOKIE`、`HTTP_USER_AGENT`、`HTTP_ACCEPT`… | **不做键名白名单，PARAMS 里以 `HTTP_` 开头的原样全收**。存量代码常读自定头（`HTTP_X_REQUESTED_WITH`、`HTTP_AUTHORIZATION`），漏收会在差分里表现为「fpm 有、JVM 无」这种最难查的缺键 |
| 进程环境继承 | `USER` 等 | 3.3 明确 `$_SERVER['USER']` 来自进程环境而非 PARAMS，我们同样从 `System.getenv()` 填 |

超全局注入沿用已验证的写法（4.3 + `spike-jvm-exec/JphpRunWeb.java:16-33`）：`scope.superGlobals.add(...)` 是 `public final Set`，把 `_SERVER/_GET/_POST/_COOKIE/_REQUEST/_FILES` 加进去后编译器按引用语义解析；再 `env.getGlobals().put(...)` 填值。

解析规则：

| 超全局 | 输入 | P0 实现深度 |
|---|---|---|
| `$_GET` | `QUERY_STRING` | `k=v&k=v`，`+`→空格、`%XX` 解码、空值→空串、`a[b]` 建嵌套数组（这一条 ThinkPHP/禅道都依赖，不能省） |
| `$_POST` | STDIN + `CONTENT_TYPE=application/x-www-form-urlencoded` | 同 `$_GET` 解析器复用 |
| `$_POST` | `multipart/form-data` | **P0 不做**，见非目标 |
| `$_COOKIE` | `HTTP_COOKIE` | `k=v; k=v` |
| `$_REQUEST` | 合并 | 按 `variables_order="GPCS"` 默认序：G→P→C，后写覆盖前写 |
| `$_FILES` | — | 空数组占位 |

注意 `$_POST` 生效要求 `CONTENT_LENGTH`、`CONTENT_TYPE`、STDIN 三者齐备——3.3 实测 php-cgi 正是这三条组合出来的，缺一条就静默得到空 `$_POST`，这是最容易做错又最难发现的地方。

### 2.3 引擎抽象层

```mermaid
classDiagram
    class EngineBackend {
        <<interface>>
        +HttpResponse handle(WebRequest req)
        +void dispose()
        +String describe()
    }
    class WebRequest {
        +String scriptPath
        +Map~String,String~ server
        +byte[] body
        +Map query
        +Map post
        +Map cookie
    }
    class HttpResponse {
        +int status
        +HeaderTable headers（自实现有序多值表，不引第三方 Multimap）
        +byte[] body
        +byte[] stderr
        +int appStatus
    }
    class JphpBackend {
        -CompileScope scope (共享, 建时一次)
        -AtomicReference~Environment~ warmParent (P1, 需 §2.4 补丁)
        +handle(WebRequest)
    }
    class WebCompatExtension {
        <<Extension>>
        +onRegister(CompileScope)
        +onLoad(Environment)
    }
    class HeaderFunctions {
        <<FunctionsContainer>>
        +static header()
        +static http_response_code()
        +static header_remove()
    }
    class RequestStream {
        <<MiscStream 子类>>
        +__construct() 重定向 stdout/stderr/input/output
    }
    EngineBackend <|.. JphpBackend
    WebCompatExtension --> HeaderFunctions : registerFunctions
    WebCompatExtension --> RequestStream : registerClass + registerProtocol
    JphpBackend --> WebCompatExtension : registerExtension
    JphpBackend --> HttpResponse : 组装
```

`JphpBackend.handle()` 的确切调用序（1/2/3/5/6/7 每一步都已在 4.3 实测；4a 是 D3 新增）：

```
1  ByteArrayOutputStream bo = new ByteArrayOutputStream()          // 脚本 echo 落点
   ByteArrayOutputStream se = new ByteArrayOutputStream()          // php://stderr 落点
2  Environment env = new Environment(scope, bo)                    // P0 冷建；
                                                                   // WebCompatExtension 已随
                                                                   // Environment.java:296 的
                                                                   // onLoad 循环自动注册 php 协议
   // P1 若做预热：env = fork(warmParent, bo)，前提是 §2.4 那行补丁已落
3  env.getDefaultBuffer().setImplicitFlush(true)
4  env.setUserValue("fcgi.stderr", se)                             // 每请求槽位用的是
   env.setUserValue("fcgi.body", req.body)                          // Environment.java:828-834
                                                                   // 的 userValues（无 attribute API）
   env.getGlobals().put("_SERVER", ...) 等六个超全局
5  try { env.importModule(new Context(new FileInputStream(p), p, UTF_8)).include(env) }
6  catch (DieException d) { status = 200; exitCode = d.getExitCode() }   // 正常 exit
7  catch (Throwable t)    { stderr = 栈摘要; appStatus = 1 }              // 绝不外漂到 catchUncaught
8  组装 Response：宿主缓冲的头 + CRLFCRLF + bo.toByteArray()；se 的内容作为 STDERR 帧发出
```

`WebCompatExtension extends php.runtime.ext.support.Extension`，要实现的两个方法签名已核实（`ext/support/Extension.java`）：抽象方法 `onRegister(CompileScope)`（`:66`）里做 `registerFunctions(new HeaderFunctions())`（`:141`）和 `registerClass(scope, RequestStream.class)`（`:88`）；**非**抽象的 `onLoad(Environment)`（`:68`）每建一个 env 调一次，里面做 `Stream.registerProtocol(env, "php", RequestStream.class)`。抽象方法 `getStatus()` 返回 `Status.EXPERIMENTAL`。

`HeaderFunctions extends php.runtime.ext.support.compile.FunctionsContainer`，函数写成 `public static Memory header(Environment env, TraceInfo trace, Memory... args)`——参照 `core/OutputFunctions.java:19` 的 `print(Environment, Memory)` 与 `:31` 的 `ob_start(Environment, TraceInfo, Memory×3)`：JPHP 按形参列表反射出参数个数与可选位，**静态方法不需要 `@Signature`**（`OutputFunctions` 里的 `flush`/`print` 都没加）。函数体里用 `env.getUserValue("fcgi.headers", HeaderTable.class)` 取本请求头表——**不要用 `Environment.current()`**：它读的是 `Environment.java:145` 那个 `static final ThreadLocal`，而 `:336` 在构造末尾无条件 `environment.set(this)`，同线程建第二个 env 会覆盖绑定，且这个 ThreadLocal **没有任何 remove 调用**（全文件仅 `:151 current()` 读它），复用线程会一直持有最后一个 env。我们按 D1「一连接一线程、线程随连接死亡」，滞留上界就是并发连接数；但仍显式传 env 而不是依赖 `current()`，才便于单测直接构造。三个函数的语义按 PHP 对齐：

| 函数 | 语义 | 与 PHP 的已知偏差（本 spec 刻意接受） |
|---|---|---|
| `header(string $s, bool $replace = true, int $http_response_code = 0)` | 累积到头表；`Status:` 前缀设状态码；`location` + 未显式状态 → 302 | 不做「输出已开始后 header() 报 warning」的时序检测 |
| `http_response_code(int $code = 0)` | 传 0 返回当前码，非 0 设置 | 不校验 1xx/5xx 全集 |
| `header_remove(?string $name)` | 删头；传 null 清全部（不含 Status） | 无 |

`setcookie()` **不在 P0**：它只是 `header("Set-Cookie: ...")` 的语法糖，等标准库决策时一起处理。这个边界要守住，否则又会滑进"顺手补一个函数"的坡。

### 2.4 一行 JPHP 引擎补丁（本 spec 唯一改 `jphp/` 的地方）

`jphp/jphp-runtime/src/php/runtime/env/Environment.java:209-228` 现状（本轮已重新核到源码原文）：

```java
public Environment(Environment parent, OutputStream output) {
    this(parent.scope, parent.defaultBuffer.getOutput());   // ← output 形参被丢弃
    configuration.putAll(parent.configuration);
    classMap.putAll(parent.classMap);
    for (ClassEntity e : classMap.values()) { e.initEnvironment(this); }
    functionMap.putAll(parent.functionMap);
    constantMap.putAll(parent.constantMap);
    moduleManager.apply(parent.moduleManager);              // ← 注册表确实从 parent 继承
    packageManager.apply(parent.packageManager);
}
```

对照同文件 `:231 public Environment(CompileScope scope, OutputStream output)`，它在 `:250` 有 `this.defaultBuffer.setOutput(output)`。也就是说**这个 fork 构造器该做的事——继承 classMap/functionMap/moduleManager——全都做对了，只有第一行把 output 传错了**。

后果：fork 出来的每请求 Environment 与 parent **共用同一个输出流**，4.3 验证过的 per-request 输出隔离（`captured=38B`）在这个模型下失效。补丁本身是一个 token：

```java
-        this(parent.scope, parent.defaultBuffer.getOutput());
+        this(parent.scope, output);
```

风险面很窄：`Environment(parent)`（`:205`）显式把 `parent.defaultBuffer.getOutput()` 当参数传进来，改完行为不变；其余调用点编码时 `grep` 一遍确认（预期只有测试或零引用）。这行和它的分析适合提给上游。

**但它不是 P0 的阻塞项，P0 也不该做预热。** 原因见 D2 的纠偏：fork 只省编译、不省扩展重注册，收益未量化。所以本 spec 的排法是——P0 全程 `new Environment(scope, bo)`，`jphp/` 工作树零改动；这行补丁作为 §6 第 6 步（链路已跑通、有差分基线可比之后）单独一个 commit 落到 `port/jdk17-build`，配套一个「冷建 vs fork」的计时对比，用数据决定预热值不值得做。

顺带两条本轮读源码发现、需要记进设计文档的 JPHP 事实：

`Environment.java:289` 处 `//classMap.putAll(scope.getClassMap());` 是**被注释掉的**——冷建 Environment 不从 scope 继承类映射，类只能靠 `:296` 那段扩展 `onLoad` 注册和 `module.include()` 时的类注册进来。这解释了 4.3 的「类在 include 时才注册」，也意味着 §2.3 的 `WebCompatExtension` 只要走 `registerClass(scope, …)` / `registerFunction(scope, …)` 就会在每个新 env 上生效，无需额外机制（D3 的 `RequestStream` 同理，但它在 `onLoad` 里还要调一次 `registerProtocol`）。


### 2.5 生命周期与并发

| 项 | 值 | 说明 |
|---|---|---|
| 监听 | `127.0.0.1:9100`（可配 `--listen`） | 8100/8101 已被 nginx baseline 占（实测），9000/9100/8200 空闲 |
| 线程模型 | **每连接一个专用线程，连接关闭即线程结束**（不回收复用） | D1。不用池化的原因见下行 |
| `ThreadLocal` 滞留 | 由上一行的"线程随连接死亡"天然解决 | `Environment.java:145` 的 `static final ThreadLocal<Environment> environment` 在 `:336` 构造末尾 `set(this)`，而**全文件没有任何 `remove()`**（只有 `:151 current()` 读）。若线程复用，它会永久持有最后一个 env，连带 classMap→ModuleEntity→生成的类→ClassLoader，正好喂给 4.5 定位的 Metaspace 增长。一连接一线程且线程不复用，滞留上界就是并发连接数 |
| `maxConns` | 与并发连接上限（默认 8，`Semaphore` 限流）一致，`GET_VALUES` 如实上报 | 对齐 3.4 里 php-cgi 报 `MAX_CONNS=2` 的做法 |
| 每请求重建 | 每 N 请求（默认 500）主动断开连接并重建 Environment/触发 `dispose()` | 3.5 的 `pm.max_requests` 对应项，防 4.5 定位的 Metaspace 无界增长（`JvmCompiler.java:243` 每次编译类名带随机 UUID） |
| 优雅关闭 | `SIGTERM` → 停止 accept → 等在途请求 ≤5s → 关监听 | 不写 `System.exit` 兜底 |
| 日志 | 一行一请求到 **stdout**：`reqId method script status bytes ms`；异常栈到 stderr | 便于和第 4 节的差分日志对齐。**附带不变量**：跑完 `demo/` 全语料后，JVM stdout 里只能出现这些以 `reqId` 开头的行；若混进脚本内容即证明 D3 的协议接管没生效（TCP 部署下 stdout 不是协议通道，所以泄漏不会破坏响应，但会让"响应体是否完整"这个判据失去意义，故仍要断言） |

## 3. 交付物清单

```
jphp-fastcgi/                    ← 当初是 jphp-src 下的子目录，现已独立成仓库
  build.sh                                    ← 编译链：javac --release 17 + ASM 7.3.1（引擎产物由 scripts/build-engine.sh 生成）
  run.sh
  src/main/java/org/develnext/jphp/fcgi/
    FcgiRecord.java       帧头编解码 + 类型常量（枚举化，禁裸整型常量散落）
    FcgiStream.java       DataInputStream 上的读循环 / 写缓冲
    FcgiConnection.java   §2.1 状态机
    CgiEnv.java           §2.2 安全闸门 + 超全局装配
    QueryString.java      urldecode / a[b] 嵌套
    WebRequest.java
    HttpResponse.java     头表 + 状态 + 体
    EngineBackend.java    §2.3 接口
    JphpBackend.java      §2.3 调用序
    WebCompatExtension.java + HeaderFunctions.java
    RequestStream.java    §1.4 D3：接管 php:// 协议（stdout/stderr/input/output/memory）
    Main.java             监听 / 并发限流 / 优雅关闭
  demo/                                     ← 11 个 .php + 1 个非 php 文件，全部过 §4.1 闸门
    index.php  server.php  get.php  post.php
    header.php(含两次同名 Set-Cookie)  status404.php
    exit.php  fatal.php  big.php(>64KB 输出)
    stream.php(php://stdout + php://input)  traversal.php
    badext.txt                              ← 故意放在 docroot 内，验证扩展名白名单
  test/
    fcgi-client.cjs       复用 spike-jvm-exec/fcgi-probe.cjs 改造：可直接对 9100 发脚本化帧序列
    frames/*.bin          §3.1 存档的真实 php-cgi 帧，做协议层回放断言
    diff-against-fpm.sh   §4.2 差分主脚本
    capgate.sh            §4.1 能力闸门
  README.md               启动与差分复现

<jphp 上游 checkout>                  ← P0 零改动；§6 第 6 步才动 Environment.java:210 一行（§2.4），独立 commit 落 port/jdk17-build
docs/           ← 本文档
```

新增文件都用英文小写名（遵循既有约定）。`org.develnext.jphp.fcgi` 这个包名与上游 `org.develnext.jphp.core` 同构，若将来想把 FastCGI 宿主作为官方扩展提交，不需要改名。

## 4. 测试与验收

### 4.1 前置闸门：语料必须落在 JPHP 能力圈内

这是本次验收的**有效性前提**。上一轮已经吃过口径的亏（孤立编译把链接失败算成语法失败、`comm` 的 locale 排序把覆盖率算反），所以这里把闸门做成可执行的：

```
test/capgate.sh：
  对 demo/*.php 用 token_get_all() 抽出全部全局函数调用
  （只取 T_STRING 且后随 '(' 、且不在 class/interface/-> 之后的，避免把方法名算成函数）
  与 spike-jvm-exec/jphp-inv3.functions.txt（458 个，实测导出）做差集
  白名单只放 §2.3 自建的 3 个：header / http_response_code / header_remove
  用 LC_ALL=C 的 awk 哈希集合，不用 comm（排序陷阱已记录）
  → 差集非空即 FAIL，退出码非 0
```

闸门先于差分跑，失败就不往下走。**白名单必须是这 3 个的具体名单而不是"任意自建函数"**，否则语料会随手长胖，又变回"L1 与 L2 混判"。同理 `language construct`（`exit`/`echo`/`isset`）在 `token_get_all` 里是 `T_EXIT`/`T_ECHO`/`T_ISSET` 而不是 `T_STRING`，抽取时天然排除，不需要额外放行。

于是任何一条差分失败都**只能**归因于协议层或 CGI 语义层，不能是 JPHP 缺函数。这条要写进 README，作为后续讨论的口径声明。

### 4.2 主验收：与 php-fpm 逐字节差分

基线环境已就绪（8.1 节：nginx `127.0.0.1:8100` → `unix:/run/php-fpm/www.sock`，实测 200 + 31 个 `$_SERVER` 键）。做法是**同一个 location 换 upstream**，保证除引擎外所有变量都相同：

```mermaid
sequenceDiagram
    participant T as test/diff-against-fpm.sh
    participant N as nginx :8100
    participant P as php-fpm（基线）
    participant J as fastcgi-host :9100
    T->>N: curl --resolve ... /server.php（upstream=php-fpm）
    N->>P: BEGIN_REQUEST+PARAMS+STDIN
    P-->>N: STDOUT + END_REQUEST
    N-->>T: 响应头+体 → 存 baseline.<case>.txt
    T->>N: 同请求（upstream=JVM，改 location 后 nginx -s reload）
    N->>J: 同帧序列
    J-->>N: STDOUT + END_REQUEST
    N-->>T: → 存 jvm.<case>.txt
    T->>T: 逐 case diff，忽略 X-Powered-By 与 Date
    Note over T: 输出差异矩阵：case × (状态行/头集/体字节)
```

| 用例 | 断言 | 覆盖了哪条实测结论 |
|---|---|---|
| `index.php` `echo "hello"` | 状态行 `200`、体逐字节等 | 3.3「头与体同流、CRLFCRLF 分隔」 |
| `server.php` 打印全部 `$_SERVER` 键排序后 join | 键集合与值等（剔除 `USER`/`REQUEST_TIME*`/`SERVER_SOFTWARE`） | 3.3 的 31 键基线；`FCGI_ROLE` 必须存在 |
| `get.php?a=1&b[]=x&c[d]=e` | `$_GET` 结构一致，含 `b` 是数组、`c` 是嵌套 | §2.2 解析规则 |
| `post.php` urlencoded | `$_POST` 与 `$_REQUEST` 合并序一致 | 3.3「CONTENT_LENGTH+CONTENT_TYPE+STDIN 三者缺一不可」 |
| `header.php` 自定义 3 个头 | 头**集合**一致（顺序差异记为软失败） | D3 头表缓冲 |
| `status404.php` `http_response_code(404)` | nginx 侧返回 404 而非 200 | D4 状态行走 `Status:` 头 |
| `exit.php` 中间 `exit;` | 体截断位置一致，nginx 无 502 | 4.3「DieException 可捕获、JVM 存活」 |
| `fatal.php` 未捕获异常 | **服务进程仍存活**；后续请求正常；STDERR 有内容 | D5「异常绝不漂到 catchUncaught」 |
| `big.php` 输出 200KB | 体完整不截断 | 3.1「>64KB 必须切多条 STDOUT」 |
| `stream.php` 写 `php://stdout`+读 `php://input` | 体与 fpm 逐字节等（这段字节必须出现在**响应体**里，而不是 JVM 控制台） | D3「接管 `php://` 协议」 |
| `badext.txt` / `traversal.php` | `File not found.` + nginx 404，与 fpm 字节一致 | §2.2 安全闸门、3.5 `limit_extensions` |
| 连发 1000 请求后 `jcmd GC.class_stats`/`jstat` | Metaspace 不单调增长 | 4.5 `JvmCompiler.java:243` 的泄漏点 |

### 4.3 协议层单测（不经 nginx）

用 `test/fcgi-client.cjs` 直接对 9100 发裸帧，覆盖 nginx 不会触发但必须正确的分支：

| 场景 | 期望 |
|---|---|
| `GET_VALUES`（`requestId=0`） | 回 type=10，含 `FCGI_MPXS_CONNS=0`，与 3.4 实测 php-cgi 同构 |
| `role=AUTHORIZER(2)` 的 BEGIN_REQUEST | `END_REQUEST(protocolStatus=UNKNOWN_ROLE=3)`，连接不崩 |
| 未知 type=99 | `UNKNOWN_TYPE(11)`，`requestId=0` |
| 无 KEEP_CONN 标志 | 服务端发完 END_REQUEST 后主动关闭 |
| PARAMS 中某键长度 = 200（≥128） | 双字节 `0x80\|len` 大端编码被正确解析（§3.1 实测过的分支） |
| 只发 BEGIN_REQUEST 不发空 PARAMS 就断开 | 无资源泄漏（`try/finally` 关流） |

### 4.4 完成判据

全部满足才算跑通：

1. `capgate.sh` 对 `demo/` 退出码 0（语料在能力圈内，差分口径成立）；
2. `diff-against-fpm.sh` 中除已声明的软失败（头顺序、`X-Powered-By`、时间类 `$_SERVER` 键）外，**其余用例状态行与响应体逐字节一致**；
3. `fatal.php` 与 200KB 用例跑完后进程存活、`reqId` 连续，无 `System.exit` 痕迹；
4. 1000 请求后 Metaspace 稳定；
5. §4.3 的 6 条裸帧断言全绿；
6. 全语料跑完后，服务进程的 **stdout 只有以 `reqId` 开头的日志行、stderr 只有启动/致命信息**（D3 协议接管生效的直接证据；若有脚本字节漏进控制台，说明 `php://` 仍走 `System.out`）；
7. 未向 `php-fpm`/nginx 基线做任何写操作（仅换 upstream 的 conf 副本，原始 `nginx-baseline.conf` 不覆盖）。

## 5. 需要你定的两件事

1. **验收靶子是禅道还是自造 demo 语料？** 本 spec 默认自造 12 个 demo 文件（受能力闸门约束）。如果你希望直接拿禅道某个入口页当靶子，我可以先扫出「只用 458 函数圈内调用」的最小子集，但那会把工期从「协议层」拉长到「引擎能力探测」，与「兼容适配留到下一步」的指示相冲。
2. **`--listen` 用 TCP 还是直接上 UDS？** 默认 TCP 9100。UDS 在 JDK17+ 只需 `SocketChannel.open(StandardProtocolFamily.UNIX)`，nginx `fastcgi_pass unix:/run/jphp-fcgi.sock` 即可，少一跳内核回环。但 SELinux 下 unix socket 路径有额外上下文要求（8.1 节已为 docroot 踩过一次），会引入与 L1 无关的排障变量。

已替你定下、无需回复的一项（若不同意请推翻）：`Environment.java:210` 的一行补丁**不在 P0 做**，见 §2.4 —— 它唯一的消费者是 fork 预热，而 fork 的收益未量化（D2），P0 用冷建路径即可跑通协议；补丁放到 §6 第 7 步，带计时对比再决定。这样 P0 全程不动 `jphp/`，与「补丁整理成独立分支」的既有约束也更干净。

## 6. 实施顺序（确认后按此执行）

0. 重建 JPHP 编译产物：`/tmp/jphp-build/out` 已不在（本轮核实），跑 `spike-jvm-exec/build.sh`（输出 `/tmp/jphp_port/out`），产出 `runtime+core+zend+json` 四类 class + ASM 7.3.1 classpath。这是后续所有步骤的前置，且**当前 `jphp/` 工作树必须仍是干净的**（实测 `port/jdk17-build` @ `19a4d149`）。
1. `FcgiRecord` + `FcgiStream` + `FcgiConnection`，先拿 §3.1 存档的真实帧做离线回放断言（不接引擎，回固定字节）→ 交付即有 §4.3 的裸帧证据；
2. `CgiEnv` + `QueryString`，`JphpBackend` 走 P0 冷编译路径；
3. `WebCompatExtension` 三个函数 + `RequestStream` 接管 `php://` 协议（D3，P0 必做）；
4. `Main` 监听、并发限流与生命周期（含 ThreadLocal 滞留上界=并发数）；
5. `capgate.sh` → `demo/` → `diff-against-fpm.sh`；
6. 按差分结果迭代；
7. 然后做 §2.4 补丁 + 「冷建 vs fork」计时对比，用数据决定是否引入预热；
8. 收尾回写本 spec（若有偏差）与设计文档（补上 D3 的 `php://` 协议缺口与 `MiscStream:82` 那个 `endsWith` 缺陷），并汇报。**不自动提交**，提交信息按仓库风格（`jphp` 上游是纯描述式，无禅道前缀）。

## 7. 实施回写（2026-12-11 晚，第 5/6 步完成后）

### 7.1 验收现状

| 闸门 | 结果 | 证据 |
|---|---|---|
| `test/capgate.sh` | `used=25`，全部落在 458 函数清单 + 宿主兼容层内，退出码 0 | 反向对照（`/tmp` 语料）能拦下 `rewind/preg_match/xml_parser_create` |
| `test/diff-against-fpm.sh`（裸 FastCGI 记录层） | **pass=15 fail=0** | `test/frames/*.fpm` vs `*.host` |
| `test/diff-against-fpm-http.sh`（nginx HTTP 层） | **pass=19 fail=0** | `test/http-frames/*.diff` 全空 |
| 判据 3（进程存活） | `fatal.php` × 1000 + `big.php`(111KB) 后进程在、`req=` 连续、无 `System.exit` | `/tmp/host.log` |
| 判据 4（Metaspace 稳定） | **通过**（修 `RuntimeClassLoader` 共享之后，见 §7.5） | 四轮 ×1000 请求：`MU` 9.5–12.6MB 平台期；Full GC 后存活 `CompileScope`=2、`ModuleEntity`=1 |

§4.4 判据 7 需修正一处措辞：本轮为了做 HTTP 差分，确实向 nginx 新增了 `conf.d/nginx-http-diff.conf`（两个只听 127.0.0.1 的块），原始 `nginx-baseline.conf` 未改；对 `/usr/share/nginx/fcgi-demo/` 做过语料同步（`cp` 留副本 + `chmod -R a+rX`）。复位命令见 §7.8。

### 7.2 归一化掩蔽清单（先修测量工具，再报通过率）

裸帧侧与 HTTP 侧各自只掩蔽"两侧必然不同且与 CGI 实现无关"的字段，每条都有归属：

```
docroot 路径        部署差异（HTTP 侧两侧同 root，故无需掩蔽）
USER / HOME         fpm 取 pool 环境（apache），宿主只能是 JVM 用户；键与位置仍参与 order= 比对
X-Powered-By        JPHP 自报 7.1.99，宿主不伪造 8.5.12            → L2 决策
php=<PHP_VERSION>   同上                                           → L2 决策
SERVER_PORT         nginx 按监听端口填（8102 vs 8103）
REMOTE_PORT         curl 每次的客户端临时端口
rt= / rtf= 的数值    墙上时钟（类型词 integer/double 保留比对）
Date:               相差毫秒
```

审计做法：对 `server`、`badext`、`index` 三个用例跑一次**不带 `--normalize`** 的原始 diff，逐条确认差异全部落在上表内。原始差里除了掩蔽项，只剩 `X-Powered-By`/`php=` 两处版本串——即协议层与 CGI 层没有未声明的偏差。归一模式下不再输出帧的原始 `len=` 与 `total=`：长度由内容决定，内容含路径与版本串，保留它只会制造假失败；帧的**类型、顺序、分片个数、appStatus** 仍逐帧比。

### 7.3 CGI 层实测规则（已落进代码，替换掉原 §2.2 的推断）

1. **`$_SERVER` 键序 = `[USER,HOME]` + `[派生项]` + PARAMS arrival 的逆序 + `[FCGI_ROLE, PHP_SELF, REQUEST_TIME_FLOAT, REQUEST_TIME]`**。fpm 把每条参数头插进环境变量表，所以后到的排在前面（取证：`--extra '{"HTTP_APPLE":…,"HTTP_ZEBRA":…}'`）。`REQUEST_TIME` 是 integer、`REQUEST_TIME_FLOAT` 是 double，其余叶子是字符串 → 宿主 `Map<String,Object>` + `toMemory()` 按类型落 `LongMemory`/`DoubleMemory`。
2. **`fix_pathinfo` 派生项**（尾斜杠/PATH_INFO 场景）：fpm **不派生 `PATH_INFO`**（只有客户端显式发该参数才存在），只派生 `ORIG_SCRIPT_FILENAME`（原始值）与 `PATH_TRANSLATED`（原始路径削掉最后一段：`D/x.php/foo/bar`→`D/x.php/foo`，`D/x.php/`→`D/x.php`）；`PHP_SELF = SCRIPT_NAME + PATH_INFO(参数)`。
3. **状态短语表是照抄表，不是 IANA 查表**：直连 socket 逐码实测 69 个码值，47 个有短语（含 `413 Request Entity Too Large`、`414 Request-URI Too Long`、`416 Requested Range Not Satisfiable` 这些 RFC 已改名的旧写法），`102/103/207/208/226/418/419–425/427/430/449/450/507–510/599` 发裸码——表外一律留空由调用方发 `Status: NNN`。
4. **查询键四条**：键在 NUL 处截断而**值保留 NUL**（`nul%00o`→`nul`；`v=1%002` 的 strlen=3）；顶层名前导空格**删除**（`"  k2"`→`k2`，纯空格键整条丢弃）；其余 `.`/空格→`_`；无 `=` 的 token 值为空串，而 `[x]=1`、`=nv` 整条丢弃。
5. **`ftell` 在 `php://memory` 上失真**：`MiscStream` 的 memoryStream 分支只推进内层 `MemoryStream` 游标、不回填 `MiscStream.position`（`MiscStream.java:105-108/127-133`），而 zend `FileFunctions.ftell` 读的是后者。`MemoryStream.position` 是 protected 且跨包不可见 → 宿主侧在 `RequestStream.write/read/readFully` 里补 `position +=`，**不改内核**。
6. **致命错误日志**：JPHP 把用户态异常直接抛成 Java throwable（`BaseBaseException extends RuntimeException`），`t.getMessage()` 恒 null；真实消息/文件/行要 `getMessage(env)/getFile(env)/getLine(env)`。宿主据此拼 fpm 一行格式 `PHP Fatal error:  Uncaught <类>: <消息> in <文件>:<行>`（不复制 `Stack trace:` 段，引擎栈帧结构不同，拼出来既对不上基线也无诊断价值）。

闸门真值表另见 `fastcgi-host/test/fpm-gate-cases.md`。

### 7.4 新增决策 D6：每请求子 `CompileScope`（代码新鲜度）及其代价

原 §2.3 假设"每请求新建 Environment 即可"，漏了 `CompileScope` 的模块缓存：

```
Environment.importModule(Context) :1246-1258
  └─ scope.findUserModule(moduleName)   命中即跳过编译
       └─ moduleName = Context.getModuleName()   ← 不含 mtime；且是**原始路径串**，见 §8.1 F1 的修正
```

后果（实测）：共用一个 scope 时，改过的 `.php` 永远跑旧字节码，脚本自己声明的函数/常量还会跨请求残留。fpm 在本机是 opcache 关闭形态（文件即真源），差分语义要求对齐 → 改为**每请求 `new CompileScope(parent)` 子 scope**（构造是纯 map `putAll`，`:82-135`；比"编译后驱逐缓存"安全，无并发竞态）。

代价（同机、单连接串行，`ms=` 来自宿主日志）：

| 语料 | 共享 scope（缓存命中） | 每请求子 scope（每次重编译） |
|---|---|---|
| `server.php`（30 次） | 全部 `ms=1` | `ms=2×11 / 3×18 / 4×7 / 5×1 / 6×1 / 7×1 / 10×1`，中位 3 |
| `_scale.php`（402 行、400 个函数，临时件已删） | — | `ms=57/30/30/28/23` |
| 进程首个请求 | — | `ms=66`（运行时预热，非稳态） |
| HTTP 层吞吐（nginx→宿主，串行 curl） | — | 1000 请求 5.9s ≈ 170 req/s |

结论：**编译耗时随源码规模线性增长，而 fork 预热省不了它**（fork 只复用 env 骨架，`importModule` 照样跑），所以 §6 第 7 步的 `Environment.java:210` 补丁被 §7.5 的证据正式否决，P0 不动 `jphp/`。

### 7.5 已修：每请求独立 `RuntimeClassLoader`

`new CompileScope(parent)` 在 `:85` **共享** `parent.classLoader`，而 `RuntimeClassLoader` 内部有三张常驻注册表：

```
RuntimeClassLoader.java:20-22   internalClasses / internalFunctions / internalModules
                     :67/:89/:103  每次 load 都 put 进去
JvmCompiler.java:243             生成的类名带随机 UUID  → 同一文件重编译 = 新类，永不复用
```

于是"每请求重编译"必然把 new 出来的 `ClassEntity`/`ModuleEntity` 和 JVM 类永久挂在那**一个** loader 上。3000 请求后的直方图与 `jstat` 采样：

```
java.lang.Class        8360 实例
php.runtime.reflection.ClassEntity  5019      ModuleEntity 3202      Context 3202
php.runtime.env.CompileScope        1005      php.runtime.loader.RuntimeClassLoader  1
jstat -gc  MU: 25.8MB → 30.5MB → 38.3MB（每千请求 +5~8MB）；jcmd GC.run 之后 MU 反而略升 → 强可达，不是 warmup
VmRSS:     427MB → 431MB → 496MB → 647MB
```

注意 §2.5 里"每 500 请求主动断连重建"这条既有缓解**不足以治本**：泄漏点在进程级父 scope 的 loader 上，连接 recycled 不会释放它。

修法（宿主侧一行，不动 `jphp/`，**已落地**）：子 scope 建好后调 `CompileScope.setNativeClassLoader(...)`（`:266-267` 内部就是 `new RuntimeClassLoader(...)`）→ 请求结束时子 scope 与其 loader 一起变垃圾，类可随 loader 卸载；活跃 loader 上界 = 并发连接数（默认 8）。

落地后复测（`./run.sh --docroot /usr/share/nginx/fcgi-demo`，四轮 ×1000 请求，每轮结束 `jcmd GC.run`）：

```
round 1: MU=12.6MB CCSU=1.3MB RSS=230MB
round 2: MU= 9.5MB CCSU=1.0MB RSS=251MB
round 3: MU=12.1MB CCSU=1.2MB RSS=420MB    ← 抖动，不是上升趋势
round 4: MU= 9.5MB CCSU=1.0MB RSS=295MB
Full GC 后存活：CompileScope=2  RuntimeClassLoader=2  ModuleEntity=1  ClassEntity=4  Environment=1
jstat -class：Loaded 6431 / Unloaded 4002（净存活≈JDK+扩展类）
线程数 34 → 34（另跑 500 请求复核，无堆积）
每请求耗时：exit.php 中位 0ms、server.php 2–3ms（换 loader 的开销在噪声内）
两层差分复跑仍是 FCGI 15/15、HTTP 19/19
```

判据 4 因此由"未通过"转"通过"。**仍未做**的是模块缓存：每次重编译与 fpm 关 opcache 的语义一致，
但 `_scale.php` 那类大脚本 23–30ms/请求说明真实页面需要一层 `(规范路径, mtime, size)` 键的缓存，
且缓存条目必须与 loader 代次绑定（否则驱逐也释放不了 Metaspace）。这条留给下一步决策，不在 P0 里做。

### 7.6 已知边界（属 L2 引擎兼容层，本轮只记录不修）

- `strlen('é')`：fpm=2（字节），宿主=1（JPHP 字符串模型按码点）——影响所有按字节切的存量代码，是 L2 最重的一条。
- `PHP_VERSION` / `X-Powered-By`：JPHP 自称 7.1.99。存量代码里 `version_compare(PHP_VERSION,…)` 的分支会走错，属 L2 决策（伪造 8.x 风险更大）。
- `sapi` 两侧都是 `fpm-fcgi`，**这是刻意对齐点**，不掩蔽。
- 无每请求看门狗/超时（fpm `request_terminate_timeout`）；`flush()` 不产生中间 STDOUT 帧；`UNKNOWN_ROLE`/`UNKNOWN_TYPE` 的处理与 fpm 有意分歧（宿主回 `UNKNOWN_TYPE`，fpm 直接断连）。
- `include`/`require` 链在子 scope 下同样每次重编译，语义与 fpm 关 opcache 一致，但成本按被包含文件数叠加。

### 7.7 交付物增量（相对 §3 清单）

```
fastcgi-host/
  test/fcgi-client.cjs          裸帧客户端 + 归一化掩蔽（新增 STDERR 段、--dump 取值修复）
  test/diff-against-fpm.sh      FCGI 层 15 用例差分（sudo 走 SUDO_PASS 或 sudo -n，node 用绝对路径）
  test/diff-against-fpm-http.sh 新增：HTTP 层 19 用例差分
  test/nginx-http-diff.conf     新增：:8102→fpm / :8103→宿主，除 upstream 外逐行相同
  test/capgate.sh               语料能力闸门
  test/fpm-gate-cases.md        新增：闸门真值表（12 例实测）
  README.md                     新增：构建/运行/复位/耗时/边界
  demo/loc.php                  新增：Location 隐式 302 + 302 后 body 照发
  demo/qkeys.php                键规范化取证件（klen/vlen 双维度，NUL 在值里可见）
```

### 7.8 本机环境与复位

```
宿主：  cd fastcgi-host && kill -9 $(pgrep -f '[o]rg.develnext.jphp.fcgi.Main')
         setsid nohup ./run.sh --docroot /usr/share/nginx/fcgi-demo > /tmp/host.log 2>&1 &
  # 坑：SIGTERM 不一定让端口释放；pidfile 记录的常是包装进程 → 一律 kill -9 + pgrep 复核
  # 坑：pkill -f 'org.develnext...' 会匹配到发起命令的 shell 自身，用 [o]rg 括号技巧规避
nginx： sudo rm /etc/nginx/conf.d/nginx-http-diff.conf && sudo systemctl reload nginx
fpm 语料： sudo rm -rf /usr/share/nginx/fcgi-demo
fpm socket： srw-rw---- root:root + listen.acl_users=apache,nginx → 基线侧裸帧请求必须 root 跑 node
```


## 8. 模块缓存（进 P0；指令原文「模块缓存 进p0，然后继续实现完成为止」）

§7.5 末尾把模块缓存列为"下一步决策"，本节把它纳入 P0 并给完整设计与验收。
先取证后设计：8.1 的每一条都有源码行号或探针实测支撑，8.2 的形态完全由这些约束倒推出来。

### 8.1 取证（2026-12-12，探针 `/tmp/jphp_probe/CacheProbe.java` + `StaticProbe.java`）

**F1 缓存键是传入的原始路径串，不是规范路径。** 修正 §7.4 的笔误（原文写"`Context.getModuleName()` =
`file.getCanonicalPath()`"）。根因：宿主与 `ModuleManager` 都用的是
`Context(InputStream, String fileName, Charset)` 这个构造器，它在 `:22-31` 把 `file` 置 **null** 且
`moduleName = fileName`，而 `getModuleName()`（`:81-96`）只在 `file != null` 时才走 `getCanonicalPath()`：

```java
// CacheProbe 实测输出（module@ 是 ModuleEntity 的身份哈希）
  env.id=0 module@475530b9 -> n=1 f=1
  env.id=1 module@475530b9 -> n=1 f=1      ← 同一个对象 = 命中，没重编译
  env.id=2 module@475530b9 -> n=1 f=1
[2] 改文件后不重编
  env.id=4 module@475530b9 -> n=1 f=1      ← 字节码就是真源，mtime 完全不参与
[3] removeUserModule(rawPath)
  keys=[/tmp/jphp_probe/probe_mod.php]     ← 键 = 传进去的那个串
  env.id=5 module@61832929 -> NEW-BODY n=1 f=1   ← 摘掉即重编
```

推论：缓存键 = 入口的 `SCRIPT_FILENAME` 串 + 各 include 的解析后路径串（`__DIR__` 拼出来的绝对路径
与之相等，所以两侧对得上）；同一个文件的两种写法（软链、`..`）会各占一个条目——只是重复劳动，不影响正确性。

**F2 复用同一个 `ModuleEntity` 不破坏按请求隔离。** 这是模块缓存能否成立的前提，探针直接测：类静态属性、
方法内 `static` 变量、`define()` 常量、对象计数，跨 env 全部复位。

```
sharedScope req1..3 -> list=2 acc=1 built=2 X=set-once    ← 每 env 都从初值开始
perRequest  req1..3 -> list=2 acc=1 built=2 X=set-once
```

机理（源码对齐）：`Environment.registerModule():1288-1322` 把模块的类/函数/常量写进 **env 自己的**
`classMap/functionMap/constantMap`（不是 scope 的），`CompileScope.registerModule(module)` 这个会抛
redeclare 的批量入口只有扩展注册路径 `StandaloneLoader:65` 在用；调用点缓存 `CallCache` 按 `env.id`
分行且 `item.env.get() != env` 即作废（`CallCache.java:11-32`）。→ **不需要**额外的"静态复位护栏"。

**F3 每次请求真正写进 scope 的只有 `moduleMap`/`moduleIndexMap`。** `JvmCompiler` 全文对 scope 只有一句
`scope.addUserModule(module)`（`:306`），`scope.classMap/functionMap/constantMap` 只由扩展注册写入。
探针复核：2000 个 env 后 `moduleMap=1 classMap=3 functionMap=175`（175 全是扩展函数）。
→ harvest 只需搬两张 module 表，不必碰 class/function。

**F4 绝对路径 include 会被 JPHP 主动逐出——必须拦截，否则缓存对 include 链无效。**
`ModuleManager` 是**每 env 一份**且初始为空，所以请求里第一次 include 必然走 else 分支：

```java
// ModuleManager.java:32-50
ModuleEntity moduleEntity = modules.get(path);              // 新 env 恒为 null
if (moduleEntity != null && (…lastModified 校验…)) return moduleEntity;
else {
    env.scope.removeUserModule(path);                       // ← 打掉我们从代次继承下来的条目
    moduleEntity = fetchTemporaryModule(path, compiled);    // ← 于是每请求重编译
```

`removeUserModule` 全仓库只有这一个调用点（grep 确认），语义就是"文件变了，丢掉旧字节码"。
我们已经用 8.3 的 stamp 校验在请求开始前做完同一件事，所以这处在**代次播种进来的键上必须变成空操作**，
否则缓存只覆盖入口脚本、include 链照旧每次重编译（`inc.php` 语料的 29–42ms 就是它）。
非播种键（本请求内新编译的）仍放行，保持 JPHP 原意。

**F5 不能向 `ModuleManager` 预灌条目。** `Environment.__import():1385-1390` 的
`if (once && moduleManager.hasModule(path)) return Memory.TRUE;` 会让 `include_once` 直接跳过脚本体。
缓存只能放在 `CompileScope.moduleMap` 这一层。

**F6 新增保留曲线（缓存带来，必须设上界）。** `CallCache.cache` 是 `Item[][]`，下标 = `env.id`，
行只增不删；`Environment` 的 id 只在 `finalize()` 里 `freeIds.push(id)`（`:360-365`），且构造器用的是
`peek()` 而非 `pop()`（`:236-242`）。探针：3000 个 env 后 `$CALL_FUNC_CACHE rows=3006 filled=3001`、
`$CALL_CLASS_CACHE rows=3006`——每请求给每个**存活字节码类**留一行，且显式 `System.gc()` 也压不住。
今天（无缓存）不成问题，因为类随请求 loader 一起死；一旦类被代次长期持有，这行就是净增长。
→ P0 用**代次轮换**给出上界（8.5），轮换后旧类连同其 rows 一起变垃圾。

### 8.2 设计：不可变代次（generation）+ 每请求播种子 scope + 请求后 harvest

```mermaid
flowchart TB
    subgraph base["进程级 base scope（扩展/核心函数，不装模块）"]
        B["CompileScope() + WebCompatExtension<br/>loader 父 = RuntimeClassLoader(contextCL)"]
    end
    subgraph gen["Generation g（发布后只读，volatile 指针）"]
        GS["g.scope = new CompileScope(base)<br/>setNativeClassLoader(baseLoader)<br/>moduleMap ← 全部缓存模块"]
        ST["g.stamps: path → (mtime@编译时, size)"]
    end
    subgraph req["每请求（并发，无锁）"]
        RS["CachedScope = new CompileScope(g.scope)<br/>+ setNativeClassLoader(baseLoader)<br/>（继承 moduleMap，F4 的逐出对播种键失效）"]
        RUN["importModule 命中 → 跳过编译<br/>未命中 → 在本 scope 编译（JvmCompiler:306）"]
        H["请求结束 harvest：<br/>sub.moduleMap − g.moduleMap = 新条目"]
    end
    B --> GS
    GS --> RS --> RUN --> H
    H -- "有新增 / 校验失败 / 超上限"--> ROT["写锁内构造 g′（COW：拷贝 + 增删）<br/>volatile 发布；旧 g 整体变垃圾"]
    ROT --> GS
```

不变式：

1. **代次发布后其 `scope` 的三张表不再变化**，所以并发请求读它是无锁安全的（`CompileScope:82-135`
   的子构造是纯 `putAll`，读 parent 的 `HashMap`；若允许原地写就是并发 resize 竞态）。
2. 所有写入集中在**一个写锁**里的"构造下一代 + volatile 换指针"，读侧永远看到完整一致的快照。
3. 缓存层只碰 `moduleMap`/`moduleIndexMap`（F3），别的表原样继承 base。
4. 每请求仍是独立 `Environment` + 独立 `RuntimeClassLoader`（§7.5 的结论不变），
   缓存条目跨 loader 复用没有障碍：`ClassEntity` 自带 `Class` 引用，谁持有它就连带持有其 loader。

为什么不用另外两种形态：

| 形态 | 否决理由 |
|---|---|
| 直接共用一个可变 scope（边跑边写 moduleMap） | `moduleMap` 是 ConcurrentHashMap 尚可，但子 scope 构造要 `putAll` 父的普通 `HashMap`（classMap 等），并发写会读到半扩张的表；JPHP 自己也在 `Environment.importModule:1252` 用 `synchronized(scope)` 护着注册，说明它没打算让 scope 并发可写 |
| 预灌 `env.moduleManager` | F5 直接否掉：`include_once` 会变空操作 |

### 8.3 失效与一致性口径

编译期真值来自 `Context.lastModified`（`Context:17,26`，建 Context 时 stat 一次），收割时再 stat 一次
`length()`，存进 `g.stamps`。请求开始按模式校验：

| `--cache-validate` | 校验范围 | 与 fpm 的对应 | 代价 |
|---|---|---|---|
| `all`（缺省） | 代次内每个已缓存路径 stat 一次 | `opcache.validate_timestamps=1, revalidate_freq=0` | O(缓存文件数) 次 stat/请求 |
| `entry` | 只 stat 入口脚本 | `revalidate_freq>0` 的近似（include 永不复查） | 1 次 stat |
| `none` | 不校验 | `validate_timestamps=0` | 0，改文件必须重启/轮换 |

失效动作 = **只把变化的那些键从代次里摘掉**（COW 拷贝时跳过）+ 顺带清掉同路径的 stamp。
依据 F3：scope 里没有别的表引用旧模块，旧 `ClassEntity` 只被旧 `ModuleEntity` 引用 → 摘掉即可回收。
不做"整代清空"，因为 F2/F3 说明条目之间没有 scope 级的相互引用；
调用点缓存按 env 分行（F2 尾注），不会把旧 ClassEntity 漏给新请求。

已知偏差（写清楚，不掩盖）：

- mtime 秒级粒度 → 同一秒内改完又改回来可能看不见（opcache 同病）；size 兜掉大部分。
- 键是路径串而非 inode → 同文件的别名路径各算一份缓存，多花一次编译，不会算错。
- 负缓存没有：include 一个不存在的文件每次都会重新 stat + 报错（与 fpm 一致）。
- `none`/`entry` 会把"文件已改但代次仍是旧的"状态长期保留，这正好踩中 JPHP `registerModule`
  不幂等的坑（同一 env 二次导入同模块 → 误报 `Cannot redeclare`）。对策见 §8.8 的 F7。

### 8.4 配置项

```
--module-cache on|off        缺省 on；off = 完全退回 §7.5 的每请求重编译形态
--cache-validate all|entry|none   缺省 all
--cache-max-modules N        代次条目上限，缺省 4096；超限则整代轮换（不是 LRU）
--cache-rotate-requests N    每 N 个请求主动整代轮换，缺省 20000（治 F6 的 rows 增长）
--cache-stats-every N        每 N 个请求打一行 [cache] 统计（命中/失效/轮换/代次规模），缺省 200
```

`all|entry|none` 落成一等公民枚举 `CacheValidate`（不是散落的字符串比较）。

### 8.5 资源上界

- 活跃代次 = 1（旧代在换指针后无引用即垃圾）；每代 loader 数 = 参与过编译的请求数（暖机后趋 0）。
- Metaspace ≈ 缓存模块数 × 单模块字节码，另加 F6 的 rows；两个上界分别是
  `--cache-max-modules` 与 `--cache-rotate-requests`。
- 验收要在数据上成立：轮换后 `jstat -class` 的 Unloaded 必须跟得上 Loaded，
  `ClassCallCache$Item` 实例数不随请求数线性爬。
- **上面三条只是"设计意图"，§8.9 F8 用数据推翻了其中一条**：`--module-cache=on` 时光靠
  `--cache-max-modules` + `--cache-rotate-requests` 兜不住 Java 堆——每请求的 `Environment`
  会被跨请求复用的 `ClassEntity` 反向钉住，存活数 ≈ 累计请求数。宿主侧摘键之后才回到本节口径。

### 8.6 验收（TC-8x）

| 编号 | 断言 | 方法 |
|---|---|---|
| TC-81 | include 链字节差分仍与 fpm 一致 | `inc.php` 进两层差分（静态/常量/重复 include 计数三处取证点） |
| TC-82 | 跨请求无状态漏：`hits=1,2,3 fnStatic=… leaf=2` 每请求恒定 | 连打 20 次比对逐字节相同 |
| TC-83 | 缓存命中显著降本 | `inc.php` `ms=` 分布：暖机前 29–42ms → 命中后目标 ≤5ms |
| TC-84 | include 文件改动立即可见（`validate=all`） | 改 `inc/lib.php` 的 `INC_TAG` → 下一请求两侧同为 `inc-v2`；入口脚本同理 |
| TC-85 | `validate=none` 确实按代次钉死（反向证据，证明校验真的在起作用） | **前置：该实例必须先在改动发生前热过一次**（否则首个请求是冷编译，拿到新值属正常，测不出差异——首跑就是这样假失败的）。改动后该实例仍 `tag-A`，`validate=all` 实例已见新值 |
| TC-86 | `--module-cache=off` 与开缓存两层差分都全绿 | off/on 各跑一遍 FastCGI 层 16 用例（实测 16/16、16/16），HTTP 层 21/21；`module-cache-check.sh` 里另有 TC-86 的逐字节一致断言 |
| TC-87 | Metaspace 平台期 + 轮换可回收 + **每请求对象可回收** | 四轮 ×1000 请求（`test/fcgi-soak.cjs`，4 条 keepalive 连接串行流水），轮间采 `jstat -gc`（MU/MC）、`jstat -class`（Loaded/Unloaded）、`jmap -histo:live`。类名以实测直方图为准：`[Lphp.runtime.invoke.cache.CallCache\$Item;`（行数组，`Item` 声明在抽象基类 `CallCache` 上，不是各子类）、`[[L…CallCache\$Item;`（外层）、`php.runtime.reflection.ModuleEntity`、`php.runtime.loader.RuntimeClassLoader`。**踩过的坑（§8.9 F8）**：直方图的列是 `序号: #instances #bytes class`，取 `$2/$3` 不是 `$1/$2`；`Environment`/`CompileScope` 要按宿主的实际子类 `org.develnext.jphp.fcgi.CgiEnvironment`、`org.develnext.jphp.fcgi.ModuleCache$CachedScope` 统计——按父类名全名等值匹配会稳定报 0，把"没漏"读成假结论 |
| TC-88 | 并发正确性 | 8 连接并行 × 5 次打 `inc.php`，40 个响应逐字节一致（COW 无锁读的直接检验） |
| TC-89 | 断连 + 显式 full GC 后，每请求对象必须归零到并发量级 | `test/module-cache-soak.sh` 的 B 段末：停流后 `sleep 2` 等客户端真断开，`jcmd GC.run` 两次再采直方图，脚本自带断言（超阈值即非零退出）。判据：`CgiEnvironment`/`ModuleCache$CachedScope`/`RuntimeClassLoader` 存活数 ≤ 连接数 + 代次数（阈值 `ENV_MAX` 缺省 16），`java.util.LinkedHashMap$Entry` 回落到基线量级。§8.9 取证时另用过一组只实例化引擎自带类的临时语料做对照（证明污染来自"被缓存的用户类"），该文件属探针、不入交付 |

### 8.7 实施回写

新增交付物（全部在 `fastcgi-host/` 下，P0 范围内，不动 `jphp/`）：

| 文件 | 作用 |
|---|---|
| `src/main/java/org/develnext/jphp/fcgi/CacheValidate.java` | `all/entry/none` 三态枚举（业务常量枚举化，非法值直接报错退出，不静默兜底） |
| `src/main/java/org/develnext/jphp/fcgi/ModuleCache.java` | 代次、COW harvest、选择性失效、轮换、`forgetEnvironment` 摘键（§8.9 F8）、统计（§8.2 的形态） |
| `src/main/java/org/develnext/jphp/fcgi/CgiEnvironment.java` | `extends Environment`，只覆盖 `importModule` 做同请求幂等（§8.8 F7） |
| `FcgiConfig.java` / `JphpBackend.java` / `Main.java` | 五个新选项、acquire/newRequestScope/harvest/forgetEnvironment 接线、启动日志报 `cache=… purge=on` |
| `demo/inc.php` + `demo/inc/{lib,leaf,heavy}.php` | include 链验收语料（类静态、函数 `static`、`define`、重复 `require`） |
| `test/module-cache-check.sh` | TC-82/82b/83/84/84b/84c/85/86/86b/88，自起 9101–9103 |
| `test/module-cache-soak.sh` + `test/fcgi-soak.cjs` | TC-87 取数 + TC-89 断言（稳态段 A + 小轮换段 B） |

验收漏斗（谁证哪条，全部是本机构建 `target/classes`，JDK 17 编译 / JDK 25 运行）：

```mermaid
flowchart LR
  CG["capgate.sh<br/>语料函数闸门"] --> CK["module-cache-check.sh<br/>TC-82/83/84/85/86/88 行为"]
  CK --> D1["diff-against-fpm.sh<br/>FastCGI 报文层 16 用例"]
  D1 --> D2["diff-against-fpm-http.sh<br/>HTTP 层 21 用例"]
  CK --> SK["module-cache-soak.sh<br/>TC-87 资源曲线 + TC-89 回收断言"]
  style SK fill:#d6ffd6
```

**结果一览（跑在 F7 + F8 + F9 修复后的构建上）**

| 项 | 结果 |
|---|---|
| `test/capgate.sh` | ✓ used=430 / inventory=458，语料无缺函数（修掉 §8.10 F9 的随机假失败后连跑 12 轮全绿） |
| `test/module-cache-check.sh` | `pass=11 fail=0`（TC-82/82b/83/84/84b/84c/85/86/86b/88 全绿） |
| `test/diff-against-fpm.sh`（cache on，9100） | `pass=16 fail=0 total=16` |
| `HOST_PORT=9103 … diff-against-fpm.sh`（cache off） | `pass=16 fail=0 total=16`（TC-86 的 off 侧） |
| `test/diff-against-fpm-http.sh` | `pass=21 fail=0 total=21` |
| `test/module-cache-soak.sh` | TC-89 ✓ `env=0 cscope=0 loader=7 lhEntry=8170`（阈值 16），退出码 0 |

**TC-83 降本（同一构建、同语料 `inc.php`、4 连接 × 1200 请求）**

| 形态 | 第 1 轮 `ms`/`rps` | 第 2 轮（暖透）`ms`/`rps` | 单请求 |
|---|---|---|---|
| `--module-cache=off`（9103） | 8536 ms / 141 rps | 7590 ms / 158 rps | ≈6.3 ms |
| cache on，实例刚起（9111，见 §8.9） | 597 ms / 2010 rps | — | ≈0.50 ms |
| cache on，长驻暖态（9100） | 171 ms / 7018 rps | 169 ms / 7101 rps | **≈0.14 ms** |

即暖态吞吐相对 off **≈45×**（7101 ÷ 158）；`module-cache-check.sh` 里的 TC-83 单请求口径是冷 70 ms → 暖 2 ms。

**TC-87 资源曲线（A 段：长驻 9100，累计 ≈9200 请求，`rotate` 用缺省 20000 → 只测稳态）**

| 采样 | MU (KB) | MC (KB) | loaded | unloaded | `CallCache$Item` 行数组 | 外层数组 | module | env | `LinkedHashMap$Entry` |
|---|---|---|---|---|---|---|---|---|---|
| round0 | 12415.3 | 12864 | 3429 | 17 | 11 / 704 B | 8 / 528 B | 34 | 0 | 12 126 |
| round1 | 12415.3 | 12864 | 3429 | 17 | 11 / 704 B | 8 / 528 B | 34 | 0 | 60 746 |
| round2 | 12415.3 | 12864 | 3429 | 17 | 11 / 704 B | 8 / 528 B | 34 | 0 | 149 146 |
| round3 | 12415.3 | 12864 | 3429 | 17 | 11 / 704 B | 8 / 528 B | 34 | 0 | 496 116 |
| round4 | 12418.2 | 12864 | 3429 | 17 | 11 / 704 B | 8 / 528 B | 34 | 0 | 255 226 |

读法：Metaspace 四轮只动 3 KB（F1 的"每代一个 loader 就涨一块 MU"没有出现），
`loaded` 恒定 3429 说明稳态根本不需要轮换；rows 外层数组恒为 8 实例 / 528 B，
即 F6 的"rows 只增不删"在本语料上量级是**百字节**，不是 §8.1 担心的兆级——因为 `heavy.php`
的 400 个函数各占一行、行数组按 `env.id` 分格，稳态下 `env.id` 不再新增。
`lhEntry` 是堆内活表锯齿（12 万↔50 万），与请求数不同向；`env` 恒为 0 是 F8 修复后的直接读数。

**TC-87 轮换段（B 段：自起 9104，`--cache-rotate-requests 1200`，4200 请求 → 3 次整代轮换）**

| 采样 | MU (KB) | loaded | unloaded | module | loader | env | `lhEntry` |
|---|---|---|---|---|---|---|---|
| round0（暖 300） | 8520.7 | 3385 | 0 | 8 | 302 | 0 | 335 627 |
| round1 | 10775.4 | 5044 | 442 | 20 | 166 | 0 | 184 577 |
| round2 | 12127.5 | 5051 | 1681 | 4 | 84 | 0 | 93 563 |
| round3 | 16344.3 | 6709 | 2101 | 16 | 17 | 0 | 19 314 |
| round4 | 16363.5 | 8363 | 3754 | 20 | 115 | 0 | 128 018 |
| afterGC | **10754.2** | 8363 | **5407** | **4** | **7** | **0** | **8170** |

断连 + `jcmd GC.run`×2 后：`unloaded` 从 3754 跳到 5407（+1653 类，即旧代 loader 的类确实被卸载）、
MU 回落 5.6 MB、`module` 从 20 收到 4（= 当前代模块数）、loader 收到 7、`lhEntry` 回到 8170（≈冷启基线）。
宿主统计行 `[cache] requests=4200 … rotations=3 purged=4199 gen=8 modules=4`——
摘键次数与请求数一致（4199 ≈ 4200，差值是入口本身不计入 `moduleMap` 的那几次），
证明 `forgetEnvironment` 每请求都在跑，而不是"配了没生效"。

**F8 修复效果（同一探针口径，1200 请求、断连、`jcmd GC.run`×2 后采直方图）**

| 实例 | 构建 | 语料 | env | CachedScope | loader | `lhEntry` | RSS |
|---|---|---|---|---|---|---|---|
| 9107 | 修复前 | `inc.php` | 1197 | 1197 | 1199 | 1 325 506 | 684 MB |
| 9111 | 修复后 | 同 | **5** | **5** | **7** | **8270** | **200 MB** |

**本轮追加的测量工具修正**（除 §8.9 那三条、§8.10 F9 之外）：JDK 9+ 的 `jmap -histo` 会给
模块类名追加 ` (java.base@25.0.4.1)`，所以 ` java\.util\.LinkedHashMap\$Entry$` 这种以 `$`
收尾的模式恒为 0——soak 首轮报出的 `lhEntry=0` 就是这么来的假零，改成
`…\$Entry([[:space:]]|$)` 后才读到 12 126 / 8 170 这些真值。引擎与宿主类在 unnamed module
无后缀，仍用 `$` 收紧，避免前缀串味。

### 8.8 F7：同一 env 的二次 `importModule` 在缓存下会变成致命错误

发现过程不是推演出来的，是 `test/module-cache-check.sh` 的 TC-85 打出来的：`--cache-validate=none`
的实例在 include 文件被改动之后，第二次请求直接 500，宿主日志：

```
PHP Fatal error:  Uncaught Error: Cannot redeclare class CtCounter in .../demo/_cachetest/part.php:2
req=1 script=_cachetest.php status=500 bytes=103 ms=8
```

同一条语料在 `validate=all` 实例和 `--module-cache=off` 实例上都是 200。也就是说这是缓存引入的行为差异，
不是 JPHP 既有语义。

机理（源码定位，全在 `Environment.java`）：

1. 一个请求里 `require_once X; require X;`（非 once）会走两次 `ModuleManager.fetchModule(X)`。
   第一次 `modules` 为空 → 逐出 + 编译 + `modules.put` ；第二次命中 per-env 的 `ModuleManager:31`，
   但 `:33-35` 还要比对 `module.getContext().getLastModified() == new File(X).lastModified()`。
2. 缓存把旧字节码钉住之后，这个比对在"文件已改"时必然失败 → 走 else 分支 →
   `env.scope.removeUserModule(X)`（§8.1 F4 的那次逐出）→ 但 `CachedScope` 按 F4 拦下了逐出 →
   `Environment.importModule:1246-1258` 又 `findUserModule` 命中**同一个** `ModuleEntity` →
   对同一 env 再执行一次 `registerModule(module)`。
3. `registerModule` 的查重只看名字：`Environment.java:1293-1295` 是
   `if (classMap.put(entity.getLowerName(), entity) != null && !ignoreErrors) { error(...ERR_CANNOT_REDECLARE_CLASS) }`
   （函数同理，`:1305-1307`）。它**不比较模块身份**，所以同一个 `ClassEntity` 注册第二次也判为重复声明 →
   致命。冷编译路径之所以不炸，是因为第 1 步的 mtime 比对恰好通过，第二次 `fetchModule` 直接短路，
   压根不再调 `registerModule`。

结论：`registerModule` 不幂等（JPHP 既有事实，探针 + 源码双向确认），而缓存让"同请求同模块导入两次"
成为可达状态。修法必须在宿主侧把这条重复导入吃掉的，不能靠 F4 的拦截放行——放行等于把
`validate=none` 变成"每次 include 都重编译"，缓存的意义就没了（也不满足 §8.3 声明的 none 语义）。

采用：**每请求 env 记录已导入的模块名，同名二次导入直接返回首次结果，不再进 `registerModule`。**

- 落点：新增 `fastcgi-host/src/main/java/org/develnext/jphp/fcgi/CgiEnvironment.java`，
  `extends Environment`，只覆盖 `importModule(Context)`（`:1246` 是 public 非 final）。
  键用 `Context.getModuleName()`（与 `Environment:1247` 同一个取值口径），值用 `HashMap`（每 env 私有，无并发）。
- 语义影响：只影响"同一 env 内第二次导入同一个模块"这一条路径。脚本体照样重跑
  （`Environment.__import:1385-1412` 拿到 module 后照常 `include`，实测 `loaded=2` 不变），
  少掉的是一次必然误判的重复注册。
- 与 fpm 的已知偏差（**不是本次改动引入，记进 L2 待办**）：同一请求 `require_once X; require X;` 且 X 里
  声明了类/函数，php-fpm 8.5.12 实测 `HTTP/1.1 500`、响应体 0 字节、
  fpm 日志 `PHP Fatal error: Cannot redeclare function rd_fn() (previously declared in .../part.php:7)`；
  JPHP 冷编译路径不报（`tag=rd-A cls=1 fn=1 loaded=2`）。宿主保持与 JPHP 冷路径一致（缓存开合必须同结果），
  fpm 的致命属 L2 标准库/语义层差异，不在 P0 范围。取证语料：`/usr/share/nginx/fcgi-demo/_redeclare.php`。

### 8.9 F8：跨请求复用 `ClassEntity` 会把每请求的 `Environment` 钉死（缓存的真实代价）

TC-87 第一轮采数时最刺眼的不是 Metaspace，是 `jmap -histo:live` 报出
`php.runtime.loader.RuntimeClassLoader` 存活 **4051** 个——而该进程 `[cache] requests=4000`。
一请求一个 loader 且全都回收不掉，直接把 §7.5「活跃 loader 上界 = 并发连接数」和 §8.5 的结论推翻。

**先修测量工具**（三处自伤，都会把"漏"读成"没漏"或反之）：

1. `jmap -histo` 的列是 `序号: #instances #bytes class name`，脚本按 `$1/$2` 取的是序号和实例数，
   于是 `scope=295:` 这种带冒号的输出就是证据。正确取法是 `$2`（实例）/ `$3`（字节）。
2. 正则塞进 `awk -v pat=…` 会被 `-v` 先吃一遍反斜杠，`\[` 退化成 `[` →
   `awk: fatal: invalid regexp: unbalanced [`，整列变空。改在 shell 层 `grep -E` 或全名等值匹配。
3. 宿主自己的子类不匹配父类全名：实际类是 `org.develnext.jphp.fcgi.CgiEnvironment` 和
   `org.develnext.jphp.fcgi.ModuleCache$CachedScope`，按 `php.runtime.env.Environment$` 等值查恒为 0，
   于是 README 里那句"env 实例数钉在并发量级"曾经是从一个空读数读出来的。

测量修正后，A/B 对照（同机、同语料、`test/fcgi-soak.cjs` 4 连接、停流后 `jcmd GC.run` ×2 再采）：

| 实例 | 配置 | 语料 | 请求 | GC 后 `CgiEnvironment` | GC 后 `CachedScope` | GC 后 loader | GC 后 `LinkedHashMap$Entry` | RSS |
|---|---|---|---|---|---|---|---|---|
| 9107 | cache **on** `validate=all` | `inc.php`（4 模块，含用户类 + `new HC3()`） | 1200 | **1197** | **1197** | **1199** | 1 325 506 | 684 MB |
| 9108 | cache **off** | 同上 | 1200 | 4 | 0 | 5 | 7 080 | 352 MB |
| 9109 | cache **on** | `_coreobj.php`（只 `throw`/`new stdClass`/闭包，模块内**无**用户类） | 600 | 5 | 5 | 7 | 6 277 | 227 MB |
| 9110 | cache **off** | 同上 | 600 | 4 | 0 | 5 | 5 314 | 224 MB |

结论：漏是缓存引入的（off 侧全干净），且**只在"被缓存下来的模块里带 `ClassEntity`"时发生**
（9109 与 9107 的差就是模块里有没有用户类）。一个 env 被钉住连带活着的整包：它的 `CachedScope`
（含 `classMap`/`functionMap` 的浅拷贝 ≈ 1100 个 `LinkedHashMap$Entry`）、独立 loader、
`OutputBuffer`/`CallStack`/`ModuleManager`/`PackageManager`，实测 ≈ **470 KB/请求**（684−227 MB ÷ 1200）。

根因在 JPHP 侧，一行代码：

```java
// jphp-runtime/src/php/runtime/reflection/ClassEntity.java:891
final protected Map<Environment, ArrayMemory> __initProps = new HashMap<>();
// :894 get(env) 不加锁，:924 put(env, props) 在 synchronized(__initProps) 里，全仓没有 remove
```

全仓唯一的 `Map<Environment,…>` 强引用就是它（`CallCache` 用的是 `WeakReference<Environment>`，
`CallCache.java:70`，所以 F6 的 rows 只长不钉人）。调用点决定污染面：
`BaseObject.java:24/36/56`、`BaseWrapper.java:28/35`、`BaseBaseException.java:44/50` ——
**每次 `new` 一个用户类的对象，就往那个类的实体上记一个 env 键**。缓存的立足点恰恰是
"同一批 `ClassEntity` 跨请求复用"，于是常驻实体集合反向持有历史 env：请求结束、env 不可达的
前提被打破，整包对象全活。

```mermaid
flowchart LR
  G["ModuleCache.generation<br/>（volatile，进程级常驻）"] --> M["ModuleEntity（跨请求复用）"]
  M --> C["ClassEntity"]
  C --> P["__initProps: HashMap&lt;Environment,ArrayMemory&gt;<br/>ClassEntity.java:891/924"]
  P -->|强引用 env| E["该请求的 CgiEnvironment"]
  E --> S["ModuleCache$CachedScope<br/>（classMap 浅拷贝 ≈1100 条）"]
  E --> O["OutputBuffer / CallStack / ModuleManager / PackageManager"]
  S --> L["RuntimeClassLoader（每请求一个）"]
  style P fill:#ffd6d6
```

为什么不能只靠 `--cache-rotate-requests` 兜：钉住 env 的是**当时活跃的那一代**，
默认预算 20000 请求意味着单代最长可累积 20000 × 470 KB ≈ 9 GB 才轮到一次回收；
而 9109 那组对照说明引擎自带类（异常/`stdClass`）并不走这条路，所以轮换对另一半污染也帮不上。
更关键的是"开缓存 = 不能长驻"直接与 P0 目标相反，必须就地修。

采用修法（宿主侧，P0 不动 `jphp/`）：**请求收尾时把本请求 env 从它用过的每个类实体上摘掉**，
让 `__initProps` 回到"env 死即条目死"的应有生命周期。

- 落点：`ModuleCache.forgetEnvironment(Environment, Collection<ModuleEntity>)`，
  反射拿 `ClassEntity.__initProps`（`Field` 只解析一次并缓存；拿不到就在启动日志里报一次
  `purge=unavailable`，不静默），遍历该请求 scope 的 `moduleMap` 里每个模块的
  `getClasses() + getClosures() + getGenerators()`（后两者也 `extends ClassEntity`，同样带这张表），
  在 `synchronized(props)` 里 `remove(env)`。
- 摘键而非清表：同一代次可能正被别的连接使用，只能动自己那个 env 的键。
- 顺序：放在 `harvest()` 之后（`finally` 末尾），失败只记日志不影响响应——
  摘不干净最多是回到本次的漏，不会改变任何响应字节。
- 代价：每请求 O(缓存类数) 次 `HashMap.remove`（`inc.php` 是 6 个类），相对 0.2–1 ms 的请求成本可忽略；
  读侧 `get` 与摘键并发时最坏是对方白重算一次 props（`getInitProperties` 本来就允许 miss），语义安全。
- 已知不完整：若将来出现"引擎常驻类实体也被记 env"的语料（9109 没测出来，不代表不存在），
  这条摘键覆盖不到——所以 TC-89 的断言打在存活对象计数上，而不是打在"改完了"这件事上。
- 备选（本轮不做，留给 L2 决策）：把 `jphp` 那一行改成
  `Collections.synchronizedMap(new WeakHashMap<>())`（键弱引用，语义天然正确，且 `synchronized(__initProps)`
  与包装器的互斥锁是同一个对象，改动是一行）。代价是要在 `port/jdk17-build` 上永久背一个引擎补丁，
  与 §2.4 已否决的"为省 1 ms 动引擎"不同，这条是正确性补丁——但 P0 先保住"宿主自成闭环、
  可用 TC-89 自证"，上游化的决定放到 L2。

### 8.10 F9：`capgate.sh` 的假失败（`set -o pipefail` × `grep -q` 早退）

F8 修复后跑回归，第一项就是 `test/capgate.sh` 报 `✗ 语料用到了清单里没有的函数：h_fn_133`，
但同一个函数明明声明在 `demo/inc/heavy.php:137`。复跑一次变绿，再跑又红，且**每次报的名字不同**
（实测 10 轮里红 4 轮：`h_fn_122`、`h_fn_178`、`h_fn_173`、`h_fn_164`）——名字随机会漂移就说明这不是语料问题。

取证用一份加了调试输出的副本（把 `missing+=` 那行换成同时打印 `declared_hits`）：

```
DBG [h_fn_122] declared_hits=1 used_hits=1 declared_lines=403 used_lines=430 hex=685f666e5f313232
```

`declared_hits=1`——判失败的那一刻，名单里**确实有**这个名字。所以错在判定表达式本身，不在数据。

根因（一行 shell 语义）：原判定是

```bash
if printf '%s\n' $declared | grep -qxF "$lc"; then continue; fi
```

`grep -q` 命中即退出并关闭管道；父进程 `printf` 还没写完就被 SIGPIPE 打死（退出码 141）。
脚本顶部开了 `set -o pipefail`，于是**整条管道的退出码取"最后一个非零"**，即 printf 的 141，
`if` 判为假 → "语料自备"这一跳过后失效 → 落到"清单里没有"分支。是否触发取决于命中位置在
名单中的先后与调度时机（`declared` 约 400 行、跨多次 write），所以表现为随机假失败而非稳定失败。
同类写法在下一行 `HOST_FUNCS` 上也有（只有 4 个词，实际撞不到，但一并改）。

修法：把名单一次性灌进 bash 关联数组，循环体内**不起子进程、不留管道**（顺带把 430 次
`grep` 冷启动省掉）。判据不变：命中即跳过。这条属于测量工具修正，不改任何协议行为，
因此不影响 §7 已回填的差分数字。

**通用教训**（写进 §7.2 那类"先修测量工具"清单）：`set -o pipefail` 之下，
任何 `生成器 | grep -q` 作为布尔判定都可能在命中时返回假阴——要末先落到变量/文件再单进程
`grep -q pattern file`，要末在管道里改用 `grep -c` 之类必须读完的输出。

### 8.11 模块缓存收口（对齐 §4.4 的写法：全部满足才算做完）

1. `capgate.sh` 退出码 0，且**连跑 12 轮无随机红**（F9 修复前是 10 轮红 4 轮）；
2. `module-cache-check.sh` `pass=11 fail=0`——含 TC-85 的反向证据（`validate=none` 真钉死）
   与 TC-86 的 off/on 逐字节一致；
3. 两层差分在缓存 on/off 两形态下都全绿：16/16（记录层，两遍）+ 21/21（HTTP 层），
   即"加缓存没改动任何一个响应字节"；
4. TC-87：A 段四轮 ×1000 请求 MU 平台期（12 415 → 12 418 KB）、`loaded` 恒定 3429、
   rows 数组 704 B/528 B 恒定；B 段三次整代轮换后 `unloaded` +1653、MU 回落 5.6 MB；
5. TC-89：断连 + `jcmd GC.run`×2 后 `env=0 cscope=0 loader=7 lhEntry=8170`（阈值 16），
   脚本自带断言且失败非零退出——这条是 F8 的常驻守卫，不依赖人再去看直方图；
6. 启动日志如实报 `purge=on`（反射取不到 `__initProps` 时报 `purge=unavailable`，不静默）；
   统计行 `purged=` 与请求数同步（4200 请求 → `purged=4199`），证明摘键真的在跑；
7. 未动 `jphp/`：F8 的修法在宿主侧，引擎侧 `WeakHashMap` 方案留作 L2 决策（§8.9 末）；
8. 本轮临时件已清：探针语料 `demo/_coreobj.php` 移到 `/tmp/_coreobj.php.probe`（不入交付），
   9101–9111 探针实例全部 `kill -9`，只剩 9100 长驻基线。**未提交**（用户约束）。

已知不完整（不掩盖）：摘键范围只覆盖"本请求 `moduleMap` 里那些模块的类实体"。
若将来出现引擎常驻类实体也被记 env 的语料，这条抓不到——所以判据落在存活对象计数（TC-89）上，
而不是落在"代码改完了"上。`--cache-validate=none` 下长驻 + 每请求对象 + 大 include 链的组合，
仍需一次带 TC-89 的 soak 才能声明安全。


