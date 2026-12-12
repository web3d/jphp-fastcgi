# JVM 上实现「兼容 PHP Fast-CGI」的 Web 服务端 —— 勘察报告与落地方案

> 取证时间：2026-12-11（第二轮补充存量迁移实测）。本机环境：Fedora 45 / OpenJDK 25.0.4（另有 GraalVM CE 25.0.2）、PHP 8.5.12（`php-cgi`、`php-fpm` 均在位）、nginx 1.30.8（已装，见第 8.1 节基线环境）。
> 代码基线：`<jphp 上游 checkout>`（jphp-group/jphp，master，末次提交 `eefaac6d` 2020-07-07，版本 0.9.3，Apache-2.0，1712★，仓库最后 push 2021-12-25）。JDK17 构建补丁已整理为独立分支 `port/jdk17-build`（提交 `19a4d149`）。
> 本文所有「已实测」结论均可用 [spike-jvm-exec/build.sh](../spike-jvm-exec/build.sh) 与 `JphpScan*.java`、`JphpLink.java` 复现；未实测的第三方事实标注来源链接。
>
> **本轮已锁定的三个前提**（用户指定）：目标是**存量 PHP 应用迁移**；执行体**必须是 JVM**（不接受 php-cgi 子进程长期兜底）；nginx 可安装。下面的结论按这三个前提重写。

> **迁入本仓库时加的说明**：本文是立项前的勘察报告，第 8 节的复现命令引用了勘察期的探针目录（未随本仓库发布），其中的本机路径与项目名已做匿名化处理。本仓库交付的是 `src/` 下的 FastCGI 宿主与 `test/` 下的差分/验收脚本，结论口径以 [docs/](.) 里的实施 spec 为准。

## 1. 结论先行

把需求拆成两层，它们的难度差三个数量级：

| 层 | 内容 | 难度 | 现状 |
|---|---|---|---|
| L1 协议层 | 在 JVM 上讲 FastCGI（RESPONDER 角色），让 nginx `fastcgi_pass` 把我们当 php-fpm | 低，约 400 行 Java | 已用自写客户端对着真实 `php-cgi` 跑通握手，字段布局全部实测（第 3 节）；nginx→php-fpm 基线环境已建好可差分（第 8.1 节） |
| L2 引擎层 | 在 JVM 上执行存量 `.php` 并产出与 php-fpm 等价的响应 | 极高，本质是复刻 Zend 语义 | **两个候选引擎各废在一半上**：JPHP 语法层能过（禅道 95.9% 可编译）但标准库只有 458 个函数、`preg_*` 一个没有；Quercus 标准库有 1541 个函数、`preg_*` 齐备，但解析器停在 PHP 5.5，PHP 7 的返回类型标注和 `private const` 直接报错（第 4.6/4.7 节实测） |

由此得到四条判断：

1. **L1 不该自研到底，也不该成为瓶颈**：单连接串行、只实现 `BEGIN_REQUEST / PARAMS / STDIN / STDOUT / STDERR / END_REQUEST` 这 6 个记录类型就能对接 nginx。实测 `php-cgi` 自己都不做多路复用（`FCGI_MPXS_CONNS=0`），nginx 也不发 `GET_VALUES` 协商，所以不必为兼容性提前设计并发。

2. **语法不是存量迁移的主要障碍，标准库和语义才是**。对禅道 2054 个 PHP 文件做「整库装载」编译：JPHP 通过 1970 个（95.9%），真正卡在语法上的只有约 50 个文件。但函数层面：JPHP 全量注册只有 458 个函数，禅道 20879 个调用点里有 1917 个（9.2%）落在它外面，且这 9.2% 集中在**恰恰是 Web 服务最需要的那几个**——`preg_*`（572 处）、`pack/unpack`（329 处）、`setcookie`（110）、`header`（61）、`session_*`（79）。

3. **JPHP 不可作为存量迁移引擎，这个结论比上一轮更硬**。`preg_*` 在 JPHP 主仓与 jphp-group 全部 54 个仓库里零命中，29 个扩展类里也没有 PCRE 模块；`jphp-xml-ext`/`jphp-crypto-ext` 能零依赖编译，但它们注册的是 **Java DOM/JCA 的包装类**，不提供 `simplexml_load_string`、`hash_hmac`。同时它的解析器拒绝 PHP 8.0 全套语法（`?->`、命名参数、`match`、`enum`、属性、构造器提升，6 项探针全灭）。

4. **Quercus 被上一轮低估了，它才是「必须 JVM」前提下唯一有戏的执行体**——但只对 PHP 5/7 老代码成立。实测它注册 1541 个内置函数，我列出的 JPHP 缺口里它能补上 147/229（禅道）、214/375（ayb）；`preg_match` 系列是它**手写的 Java 回溯匹配器**（`com.caucho.quercus.lib.regexp` 里的 `Regcomp`/`RegexpNode`/`GroupState`，不是 `java.util.regex` 转发）——注意它只是**语法风格贴近 PCRE**，实现与 PCRE2 无代码关系，所以行为等价率要实测，实测结果见 4.8.3：99.72%。抽样解析率：禅道 117/120（97.5%），ayb 102/120（85%）。代价是 GPLv2、停在 2022-04、`PHP_VERSION=5.5.0`。

**修正后的推荐路线**：L1 自写不变；L2 的 Engine SPI 保留，但**主力引擎换成 Quercus（fork 后补 PHP 7 语法），JPHP 降为「新写代码 + 直接调 Java」的可选后端**。详见第 6.5 节与第 7 节路线。

5. **「以 JPHP 打底、搬 Quercus 的函数适配层」这条路线：搬得动，但不该搬。** 我把 Quercus 源码按模块量了值类型耦合度——正则引擎核心（`Regcomp`+`RegexpNode`+`RegexpState`+`RegexpSet`+`GroupState`+`Regexp`，≈6,550 行）对 PHP 值类型的耦合只有 **1.5–2%**，确实接近可原样搬运；真正厚的是那层 2,501 行、耦合 10.4% 的 `RegexpModule` PHP 门面。所以「搬得动」这个直觉有数据支撑。**但这个组合在许可上拿不到任何好处**：把 GPLv2 代码并进 Apache-2.0 的 JPHP，衍生作品整体落到 GPLv2，等于「担了 GPL 又留着 JPHP 的 1,083 个函数缺口」，比两端都差。我另外做了 5,484 个真实用例的三方差分（真 PHP/PCRE2 vs Quercus 引擎 vs MIT 的 joni），结果是 Quercus **99.72%**、joni **99.55%** 等价——既然 MIT 的 joni 只差 0.17 个百分点，拒绝 GPL 时根本不需要碰 Quercus 的代码。附带查出 Quercus 一个必须修的缺陷：`\p{Han}` 这类 Unicode 属性会让它的 `Regcomp.getUnicodeSet` 抛出**无法捕获的 Java 异常直接打死进程**（`UnicodeBlock.forName` 是抛异常不是返回 null，且它把 Script 当 Block 用、只扫 BMP）。详见 4.8 节。

```mermaid
flowchart TD
    G["存量 PHP 迁移 + 必须 JVM 执行体"]
    G --> L1["L1 FastCGI：已解决<br/>协议字段实测 + nginx 基线可比差"]
    G --> L2["L2 引擎：唯一真障碍"]
    L2 --> A["JPHP<br/>语法层 95.9% 可编译<br/>标准库 458 函数<br/>preg/session/header 全无"]
    L2 --> B["Quercus<br/>标准库 1541 函数<br/>preg_* 等价率 99.72%<br/>解析器停在 PHP 5.5"]
    A --> A1["补库=按人年计<br/>且字符串模型是 UTF-16"]
    B --> B1["补语法=可机械 patch<br/>但受 GPLv2 约束"]
    A1 --> R["结论：Quercus 为引擎主体<br/>JPHP 仅用于新写且需调 Java 的模块"]
    B1 --> R
    A1 -.->|"「搬 Quercus 适配层补 JPHP」"| X["最差组合<br/>担 GPL + 留 1083 函数缺口<br/>（4.8.2）"]
    B1 -.-> X
    R --> Y{"接受 GPLv2？"}
    Y -->|接受| Z1["Quercus 打底<br/>必修 Regcomp.getUnicodeSet"]
    Y -->|拒绝| Z2["joni(MIT) 自建 preg_*<br/>等价率 99.55%<br/>其余 1083 函数另写"]
```

## 2. 系统全景

```mermaid
graph LR
    subgraph Edge["接入层"]
        NGINX["nginx / Apache<br/>fastcgi_pass"]
    end
    subgraph JVM["JVM 常驻进程（本项目要建的）"]
        L1["L1 FCGI Responder<br/>记录编解码 + 连接生命周期"]
        CTX["L2 RequestEnvelope<br/>PARAMS → 超全局 + 输入流"]
        SPI{"L3 Engine SPI<br/>execute(envelope) → stdout/stderr"}
        L1J["JphpEngine<br/>JIT 预热 + 类缓存"]
        L1C["PhpCgiEngine<br/>fcgiwrap 模式子进程池"]
        RESP["ResponseSplitter<br/>CGI 头/体分离 → FCGI_STDOUT"]
    end
    subgraph Outside["进程外"]
        PHP["php-cgi 二进制<br/>本机 8.5.12"]
        JAVA["Java 生态<br/>JDBC / Netty / 内部 SDK"]
    end
    NGINX -->|UNIX socket 或 TCP| L1 --> CTX --> SPI
    SPI --> L1J
    SPI --> L1C --> PHP
    L1J -->|直接引用| JAVA
    SPI --> RESP --> L1 --> NGINX
```

## 3. L1 协议层：实测记录（不是抄文档）

fastcgi.com 原规格书站点已失效，官方参考实现分散在 `FastCGI-Archives/fcgi2`、`php-src/main/fastcgi.h` 等处。我不依赖二手描述，直接用自写的 130 行 Node 客户端打本机 `php-cgi -b 127.0.0.1:9100`（`PHP_FCGI_CHILDREN=2`），拿真实报文对齐。脚本：`spike-jvm-exec/fcgi-probe.cjs`（已存档）（要点已并入第 8 节复现命令）。

### 3.1 记录帧结构

```
 0        1        2                4                6       7
+--------+--------+----------------+----------------+-------+--------+
|version | type   | requestId(BE16)| contentLen(BE16)| pad   | reserv |  <- 8 字节头
+--------+--------+----------------+----------------+-------+--------+
| contentLen 字节负载 | pad 字节填充到 8 的倍数 |
```

`version=1`；负载上限 `FCGI_MAX_LENGTH=0xffff`（64KB），超长内容必须切多条同类记录；实测 `php-cgi` 一次 STDOUT 记录 206 字节即回完整响应。

### 3.2 类型常量（实测确认）

| 名称 | 值 | 方向 | 实测依据 |
|---|---|---|---|
| FCGI_BEGIN_REQUEST | 1 | Web→App | 发出后被接受，否则回 UNKNOWN_TYPE |
| FCGI_ABORT_REQUEST | 2 | Web→App | 未测（服务端可选实现） |
| FCGI_END_REQUEST | 3 | App→Web | 收到 `len=8`，`appStatus=0`（UInt32）+ `protocolStatus=0`（UInt16）+ reserved 2 |
| FCGI_PARAMS | 4 | Web→App | 名称/值长度均 <128 时各占 1 字节；≥128 用 `0x8000\|len` 双字节大端；空记录 = 参数结束 |
| FCGI_STDIN | 5 | Web→App | POST 体分多条，空记录 = 体结束 |
| FCGI_STDOUT | 6 | App→Web | 实测 type=6，携带「响应头 + `CRLFCRLF` + body」 |
| FCGI_STDERR | 7 | App→Web | 本次为 0 字节；php-fpm 用它送 PHP warning |
| FCGI_DATA | 8 | Web→App | nginx 侧用到（`fastcgi_split_path_info` 相关），本 spike 未发 |
| FCGI_GET_VALUES / _RESULT | 9 / 10 | 双向 | 见 3.4 |
| FCGI_UNKNOWN_TYPE | 11 | App→Web | 未触发 |

角色常量：`RESPONDER=1`、`AUTHORIZER=2`、`FILTER=3`；`BeginRequestBody` = role(BE16) + flags(1，`FCGI_KEEP_CONN=1`) + reserved(5)，共 8 字节。协议状态：`REQUEST_COMPLETE=0`、`CANT_MPX_CONN=1`、`OVERLOADED=2`、`UNKNOWN_ROLE=3`。

### 3.3 一次成功请求的实际轨迹

```
--- records: STDOUT(len=206) END_REQUEST(len=8)
--- END_REQUEST appStatus=0 protocolStatus=0
--- STDOUT 206B STDERR 0B
--- STDOUT bytes:
"X-Powered-By: PHP/8.5.12\r\nContent-Type: text/plain; charset=UTF-8\r\nX-Probe: 1\r\n\r\nsapi=cgi-fcgi\nmethod=POST qs=a=1&b=hello sf=/tmp/fcgi_test.php\npost={\"c\":\"d\",\"x\":\"y\"} get={\"a\":\"1\",\"b\":\"hello\"}\nenv_user=<用户名>\n"
```

要点，直接决定我们服务端的输出实现：

- 响应头由脚本的 `header()` 产生，落在 **同一条 FCGI_STDOUT 流的最前面**，以空行 `CRLFCRLF` 分隔；协议本身不知道「头」和「体」，是 CGI 约定。`X-Powered-By` 是 PHP 自己加的。
- 状态行走 `Status: 404 Foo` 头（php-cgi 会转成 `HTTP/1.1 404`），而不是协议字段。
- `$_POST` 由 `CONTENT_LENGTH` + `CONTENT_TYPE` + FCGI_STDIN 组合解析得到，我们转发时三者缺一不可。
- `SCRIPT_FILENAME` / `QUERY_STRING` / `REQUEST_METHOD` 全部由 PARAMS 注入，`php_sapi_name()` 报 `cgi-fcgi`——注意这是真实 PHP 应用大量分支判断的依据，JVM 侧伪造值要谨慎。
- `$_SERVER['USER']` 是进程环境继承来的，不是 PARAMS 传的：fpm 会透传自身环境变量。

### 3.4 管理通道协商（实测）

对 `requestId=0` 发 `FCGI_GET_VALUES`，`php-cgi` 回 `FCGI_GET_VALUES_RESULT`（type=10）：

```
type=10 body="\u000f\u0001FCGI_MPXS_CONNS0\r\u0001FCGI_MAX_REQS2\u000e\u0001FCGI_MAX_CONNS2"
```

即 `MAX_CONNS=2`、`MAX_REQS=2`、`MPXS=0`（一条连接同一时刻只处理一个请求，请求必须串行）。结论：我们的服务端第一版按「一连接一在途请求」实现即可，接口上留 `FCGI_MPXS_CONNS` 的开关，将来要做真多路复用不用改协议层。参考：[fcgi2/include/fastcgi.h](https://github.com/FastCGI-Archives/fcgi2/blob/master/include/fastcgi.h)、[php-src/main/fastcgi.h](https://github.com/php/php-src/blob/master/main/fastcgi.h)、[ngx_http_fastcgi_module.c](https://github.com/nginx/nginx/blob/master/src/http/modules/ngx_http_fastcgi_module.c)。

### 3.5 与 php-fpm 的行为对齐清单

| php-fpm 指令/特性 | 默认值 | JVM 侧对应做法 | 优先级 |
|---|---|---|---|
| `pm` 进程池 | dynamic | JVM 内线程池（JPHP 引擎）/ 子进程池（php-cgi 引擎） | P0 |
| `pm.max_requests` | 0（=PHP_FCGI_MAX_REQUESTS） | 每 N 请求重建 Engine 实例或整个 JVM 进程，防 Metaspace/静态态泄漏 | P0 |
| `security.limit_extensions` | `.php .phar` | PARAMS 解析后立刻校验 `SCRIPT_FILENAME` 后缀 + 路径穿越 | P0 |
| `request_terminate_timeout` | 0（不限） | 看门狗线程 + 协作取消；PHP 循环不检查中断，只能靠超时回 503 并弃用该 worker | P1 |
| `fastcgi_finish_request()` | PHP 5.3.3+ | 引擎层先 flush FCGI_STDOUT + END_REQUEST，脚本继续跑后台任务 | P1（JPHP 路线需自写） |
| `request_slowlog_timeout` | 无 | JFR / thread dump 落慢请求栈 | P2 |

## 4. L2 引擎层：JPHP 实测

### 4.1 构建事实

Gradle 5.1.1（`gradle/wrapper/gradle-wrapper.properties:4`）在 JDK 25 上起不来；但源码本身没问题，绕开 Gradle 直接 `javac --release 17` 可编，需 4 处改动：

| 问题 | 位置 | 处理 |
|---|---|---|
| 未使用的 JDK 内部 BCEL import（JDK 9+ 不可见） | `jphp-core/.../expr/value/CallCompiler.java:3` | 删该行 |
| `yield` 是 Java 14+ 受限标识符 | `jphp-runtime/src/php/runtime/lang/Generator.java:287`、`util/generator/Generator.java:35` | 改 `this.yield(...)` |
| `Launcher` 用 `sun.misc.Unsafe` | `jphp-core/src/php/runtime/launcher/Launcher.java:30` | 宿主不用 CLI Launcher，直接排除该文件 |
| `--release 21` 起 `List`/`Deque` 的 `reversed()` 冲突 | `memory/support/IList.java:48` 等 9 处 | 目标锁 17 |

依赖只有 ASM 7.3.1（`jphp-core/build.gradle:11`，`JPHPClassWriter extends org.objectweb.asm.ClassWriter`）和 zend-ext 用的 gson。运行期反射需要 `--add-opens java.base/java.lang=ALL-UNNAMED`，否则 `InaccessibleObjectException`。官方 release 只提供 jppm 安装包，没有 JPHP 运行时发行版，所以自建是必选项。

### 4.2 执行模型时序

```mermaid
sequenceDiagram
    participant F as FCGI Responder(L1)
    participant H as 宿主(JVM 常驻)
    participant SC as CompileScope(全局共享)
    participant ENV as Environment(每请求)
    participant MM as ModuleManager
    F->>H: envelope(PARAMS, STDIN)
    H->>ENV: new Environment(scope, perRequestOutputStream)
    Note over ENV: 输出流可按请求注入<br/>Environment.java:231/249
    H->>ENV: scope.superGlobals.add("_SERVER","_GET",...)
    H->>ENV: env.getGlobals().put("_SERVER", 请求参数数组)
    H->>MM: fetchModule(SCRIPT_FILENAME)
    MM-->>MM: 命中则复用（按 path+mtime，ModuleManager.java:30-51）
    MM->>SC: 未命中 → JvmCompiler 编译（ASM）
    H->>ENV: module.include(env)
    ENV-->>F: echo 写入本请求 ByteArrayOutputStream
    H->>F: 捕获 DieException（脚本里的 exit 语句）
    Note over H,F: 绝不能让异常漂到 catchUncaught<br/>Environment.java:934 会 System.exit 杀掉 JVM
```

### 4.3 三个关键钩子（已实测通过）

```
$ java --add-opens java.base/java.lang=ALL-UNNAMED -cp run:asm*.jar JphpRun /tmp/hello.php
hello from jvm php
PHP_VERSION=7.1.99
[host] compile=42ms exec=1ms captured=38B status=die(exitCode=0) jvm_alive=yes

$ java ... JphpRunSG /tmp/sg2.php          # scope.superGlobals.add("_SERVER","_GET",...) + getGlobals().put(...)
METHOD=POST SCRIPT=/tmp/sg2.php
GET a=set-from-php
[host] compile=42ms exec=1ms captured=51B status=ok jvm_alive=yes
```

- **每请求输出隔离**：`new Environment(scope, baos)` 后 `env.getDefaultBuffer().setImplicitFlush(true)`，脚本 `echo` 全部落进这个 `ByteArrayOutputStream`（`captured=38B` 实测）。这就是 FCGI_STDOUT 的数据源。注意 `php://stdout` 会绕过它直写 `System.out`（`ext/core/classes/stream/MiscStream.java:83`），必须在 WebCompat 层禁掉或改写。
- **超全局可补齐**：[CompileScope.java:182-183](../jphp/jphp-runtime/src/php/runtime/env/CompileScope.java) 只白名单 `GLOBALS` 与 `_ENV`，但 `superGlobals` 是 `public final Set`，加进去后编译器就会按超全局（引用语义）解析变量。实测 `$_SERVER['REQUEST_METHOD']` 读到注入值、`$_GET['a']='set-from-php'` 写回也成立。**这是一句重要结论：JPHP 缺的是"没预置 $_SERVER"，不是"结构上不支持超全局"。**
- **`exit;` 可捕获**：`ModuleEntity.include()` 路径抛 `DieException`，宿主 catch 后 JVM 存活。但 `Environment.java:934-935` 的 `catchUncaught` 分支是 `System.exit(exitCode)`——常驻服务必须自己走 `include`/`includeNoThrow` 并显式捕获，不能让异常漂到兜底处理。
- 另有一个可提 PR 的缺陷：`Environment(Environment parent, OutputStream output)`（`env/Environment.java:209-211`）转调 `this(parent.scope, parent.defaultBuffer.getOutput())`，**把 `output` 形参丢了**，导致「fork 预热父环境 + 每请求独立输出流」这个理想的常驻模型现在写不通，得自己拷 map 或改一行源码。

### 4.4 标准库天花板（精确导出，不是抽样）

上一节那份「48 个函数抽样」口径太粗，这轮改成把引擎注册表整体倒出来对账。工具：`spike-jvm-exec/DumpInventory*.java`（`scope.getFunctionMap()` / `getClassMap()` 全量落盘）。

| 装载组合 | 注册函数数 | 注册类数 |
|---|---|---|
| `new CompileScope()` 默认（core + net + java） | 约 430 | 3 |
| + `ZendExtension` + `JsonExtension` | 446 | 3 |
| + `SPLExtension` | **458** | **4** |
| + `XmlExtension` + `CryptoExtension` + `ParserExtension` | 458（**零增量**） | 4 |

最后一行是重点：**xml/crypto/parser 三个扩展能零外部依赖编译通过，但它们不带来任何 PHP 函数**。读 `XmlExtension.onRegister()` 确认——它只 `registerWrapperClass(Node/Element/NodeList/Document)`，是给 Java DOM 做包装的，不是 PHP 的 XML 扩展。运行期实测同样为否：

```
xml_parser_create → 未定义；  hash_hmac → NO；  simplexml_load_string → NO；  openssl_encrypt → NO
```

对照 PHP 8.5 自身约 1500+ 内置函数、Quercus 实测 `get_defined_functions()['internal']` = **1541**。JPHP 的 458 意味着：**标准库缺口不是「补几个函数」的量级，而是缺一个完整的 Zend 兼容层。**

真实缺口按性质分五类：

| 缺口 | 事实 | 影响 |
|---|---|---|
| **PCRE 完全不存在** | 仓库内 29 个 `*Extension` 类里没有任何 PCRE 模块，`preg_` 全仓零命中。JPHP 只有自家 `php\util\Regex`（`java.util.regex` 包装） | 一票否决级。且 Java 正则与 PCRE 在命名组（`(?P<n>`）、占有量词 `*+`、`\X`、递归模式、`u` 修饰符的字节/字符语义上不同，不是 API 映射能解决 |
| **Web 语义函数全缺** | `header` / `setcookie` / `http_response_code` / `fastcgi_finish_request` / `header_remove` / `session_*` 均无；现有 web 能力是 `exts/jphp-httpserver-ext`（Jetty 9.4 封装，自有 `php\http\HttpServer` API） | 恰好是本项目最需要的整层，必须自写 WebCompat 扩展 |
| **常见实用函数缺失** | `pack` / `unpack` / `parse_str` / `filter_var` / `str_getcsv` / `fputcsv` / `set_time_limit` / `chdir` / `curl_*` / `openssl_*` / `mb_*` | 存量代码的硬依赖（见 4.6 的量化） |
| **PHP 8 语言层缺失** | 6 项语法探针全灭：`?->`、命名参数、`enum`、`match`、`#[Attribute]`、构造器属性提升。`PHP_VERSION=7.1.99` | 任何现代 composer 包都进不来 |
| **字符串模型不同** | JPHP 字符串是 UTF-16（Java String），PHP 是字节串；`mbstring` 亦缺 | 二进制安全场景（图片、GBK 遗留、按字节 `substr`）会**静默错位**而非报错 |

一处需要更正的旧结论：我上一轮写「JPHP 缺 `spl_autoload_register`，无法承载自动加载」，那是**假阴性**——`SPLExtension` 没有被默认注册，且 `DumpInventory` 只挂了 zend/json。补上后 `spl_autoload_register`、`spl_autoload_functions` 等 12 个函数确实存在，运行期 `Environment.autoloadCall()`（`env/Environment.java:571`）、`defaultAutoLoader`（`:104`、`:295-298`）是成体系的。JPHP 的自动加载可用；**真正的问题在下一节**。

### 4.5 常驻化风险点（源码定位）

| 风险 | 位置 | 说明 |
|---|---|---|
| 重复 `defineClass` 泄漏 Metaspace | `JvmCompiler.java:243` 模块主类名 `$php_module_m` + 随机 UUID，每次编译都不同 | 必须靠 `ModuleManager`/`CompileScope` 缓存复用；否则常驻进程 Metaspace 无界增长 |
| `ModuleManager` 是 **每 Environment** 一份 | `env/ModuleManager.java:14-16` | 每请求新建 env = 每请求重新编译（实测 compile 42ms，不可接受）。方案是共享 scope + 预热父 env + 拷贝注册表 |
| 同名函数重复注册报错 | `Environment.java:1305-1306`；`ConcurrentEnvironment.java:159-163` 静默覆盖 | 热重载路径要走 `ConcurrentEnvironment` 或自建卸载逻辑 |
| 线程安全 | `Environment.java:138-140` 普通 HashMap/Stack + `ThreadLocal<Environment>`（145） | 单 env 不能跨线程；并发要 `ConcurrentEnvironment` |

#### 4.5.1 P0 实施后修正的两条（原表按推断写的，现在有实测）

**"共享 scope + 预热父 env"不能作为 P0 的默认形态。** `Environment.importModule(Context):1246-1258`
先查 `scope.findUserModule(name)`，而 `Context.getModuleName():81-96` 就是 `file.getCanonicalPath()`，
**不含 mtime/hash**——共享 scope 等于"进程活多久代码就冻多久"：实测给脚本追加一行 `echo`，不重启就永远看不到；
脚本自己声明的函数/常量还会跨请求残留。fpm 在本机是 opcache 关闭形态（文件即真源），迁移期要能逐行 diff，
所以 P0 选**每请求子 `CompileScope`**（`CompileScope:82-135` 纯 map `putAll`）。

代价正是上表第一行预测的 Metaspace，但**根因不止 `JvmCompiler.java:243`**：`new CompileScope(parent)` 在 `:85`
共享 parent 的 `RuntimeClassLoader`，而该 loader 的 `internalClasses/internalFunctions/internalModules`
（`RuntimeClassLoader.java:20-22`）是只增不减的常驻表。3000 请求实测：`MU` 25.8 → 30.5 → 38.3 MB
（每千请求 +5~8MB，`jcmd GC.run` 之后不降），存活 `CompileScope`=1005 / `ModuleEntity`=3202。
"每 500 请求断连重建 env"治不了它——泄漏点在进程级父 scope 的 loader 上。
宿主侧一行的解法：子 scope 建好后 `setNativeClassLoader(baseLoader)`（`:266-267` 内部即 `new RuntimeClassLoader(...)`），
loader 随请求一起变垃圾。复测四轮 ×1000 请求：`MU` 9.5–12.6MB 平台期，Full GC 后存活 `CompileScope`=2、`ModuleEntity`=1。
真正的"省编译"要靠 `(规范路径, mtime, size)` 键的模块缓存，且**缓存条目必须与 loader 代次绑定**（否则驱逐也释放不了 Metaspace）——这条留给 L2。

**`php://` 是协议级缺口，而且 `MiscStream` 的分支写错了。** `ext/core/classes/stream/MiscStream.java:75-89` 把
`php://` 硬编码成 JVM 标准流：`memory` → `MemoryStream`、`stdout` → **`System.out`**、`stdin` → `System.in`、
`stderr` → `System.err`。也就是说脚本里任何 `fwrite(fopen('php://stdout','w'), …)` 都绕过每请求的输出缓冲直写控制台，
在 FastCGI 语义下这些字节永远回不到 FCGI_STDOUT。:`82` 还有个真实缺陷：判据写成 `"stdout".endsWith(path)`，
于是 `php://out`、`php://t`、甚至空 path（`endsWith("")` 恒真）都会命中 stdout 分支，而 `php://output` 反而不认。
P0 的处理是宿主注册自己的协议类接管 `php://`（`Stream.registerProtocol(env, "php", RequestStream.class)`），
顺带补 `php://output`/`php://input` 的 CGI 语义；另有一处必须补偿：`MiscStream` 的 memory 分支只推进内层游标、
不回填 `MiscStream.position`（`:105-108` 写、`:127-133` 读），而 zend `FileFunctions.ftell` 读的是后者，
所以 `php://memory` 上 `ftell` 恒 0——`MemoryStream.position` 是 protected 跨包不可见，宿主在 `RequestStream` 里
`position +=` 补上，不改内核。

### 4.6 存量迁移缺口实测（两个真实代码库）

样本取自本机现存代码：

| 库 | PHP 文件 | 唯一全局函数调用 | 调用点 | 形态 |
|---|---|---|---|---|
| 语料 A（禅道及其二开代码，本机 checkout） | 2067 | 528 | 20879 | 无命名空间、`class control/model` 继承链、`ext/` 覆盖机制，PHP 5.3 语法为主 |
| 语料 B（另一套带 vendor 的 PHP 7 项目，本机 checkout） | 8454 | 1033 | 53620 | 命名空间 + vendor（guzzle/monolog），PHP 7 语法为主 |

扫描器 `spike-jvm-exec/scan_calls.php` 用 `token_get_all()` 判定调用点，把「方法调用 `->f()`」「静态调用 `C::f()`」「函数声明」「`new`」分别与全局函数调用区分开——只统计全局函数命名空间，避免把 `$obj->pack()` 误记成 `pack()`。两个库在 PHP 8.5 下 **100% 解析成功**（`parsed=2068/2068`、`8468/8468`），所以「代码本身是不是合法 PHP」不是变量。

**测量工具修正记录**（这两处都会导致结论反向，先记账）：

1. 首版用 `comm` 做集合差，`LANG` 排序规则不一致导致 `strlen`/`strpos` 被误报为缺失，虚报覆盖率仅 71%。改用 `awk` 哈希集合后修正。
2. 首版编译扫描把每个文件孤立编译，禅道通过率只有 73.9%，其中 476 个失败是 `Class 'baseControl' not found` 这类**链接错**而非语法错。根因：JPHP 的类在 `module.include()`（执行）时才注册进 `CompileScope`，不是 `compile()` 时。

修正后的编译可行性（`JphpScan2.java` / `JphpLink.java`）：

| 口径 | 禅道通过 | 说明 |
|---|---|---|
| 每文件孤立编译 | 1528/2067 = 73.9% | 假阴性，跨文件继承全挂 |
| 共享 scope + 失败迭代重试到不动点 | 1545/2067 = 74.7% | 几乎无改善，证明「重试」不解决注册时机问题 |
| **先 `include` 框架基类再编译** | **1970/2054 = 95.9%** | 接近真实装载模型；说明语法层基本不是墙 |

残余 84 个失败的性质分布（这才是真正要改 JPHP 的地方）：

| 类别 | 文件数 | 具体表现 |
|---|---|---|
| `compile:constant-expression` | 18 | phpseclib 的 `const MAP = [...]` 自引用常量数组，JPHP 求值不了 |
| `link:class-not-found` | 17 | 含**同文件前向引用**：`class entry extends baseEntry`，而 `baseEntry` 声明在**同文件下一行**（`framework/api/entry.class.php:15` vs `:32`）。PHP 允许，JPHP 编译期自顶向下解析就拒绝 |
| `link:duplicate-declaration` | 17 | 禅道 `module/*/ext/` 的类覆盖机制会合法地重复声明类名；`Environment.java:1305` 遇重复注册直接报错 |
| `parse:ternary-*` | 13 | `$cond ? print(a) : print(b);` —— 禅道视图模板的常见写法，JPHP 语法器在 `:` 处失败 |
| `compile:method-too-large` | 6 | 单函数超 64KB JVM 字节码上限（ASM `MethodTooLargeException`） |
| 其它 parse | 13 | `<?php echo$var?>`（`echo` 后无空格，PHP 合法）、条件性 `class` 声明块内联等 |

函数层面的缺口（对照 4.4 的 458 个注册函数，并扣除代码库自身声明的函数）：

| 库 | 缺口唯一函数 | 缺口调用点 | 调用点覆盖率 | Top 缺口（调用点） |
|---|---|---|---|---|
| 禅道 | 229 | 1917 | **90.8%** | `preg_*` 572、`pack`+`unpack` 329、`setcookie` 110、`header` 61、`curl_setopt` 51、`chdir` 50、`session_*` 79、`parse_str` 26、`filter_var` 23 |
| ayb | 375 | 4963 | **90.7%** | `curl_*` 约 1100、`preg_*` 约 1150、`pack`+`unpack` 701、`simplexml_load_string` 115、`memory_get_usage/peak` 158、`fputcsv` 52、`openssl_*` 60+ |

两个库落在 90.7% / 90.8%，不是巧合——**这就是 JPHP 那 458 个函数相对真实应用的比例上限**。缺的 9% 高度集中在正则、curl、pack/unpack、cookie/session/header 四组，恰好是一个 Web 服务的全部外部接触面。

### 4.7 Quercus 重新评测（上一轮被我低估）

上一轮我把 Quercus 标为「PHP 5.x / 部分可行」就略过了，这轮实测推翻了自己的排序。

标准库与语法代际对照（`java -jar quercus.jar` CLI + `QParse` 抽样）：

| 项 | JPHP 0.9.3 | Quercus 4.0.66 |
|---|---|---|
| 注册内置函数 | 458 | **1541** |
| `preg_match/_all/_replace/_replace_callback/_split/_quote/_grep` | 全无 | **全有**，自研 Java PCRE 引擎（`lib/regexp/Regcomp`、`GroupState`、`PeekString`） |
| `header` / `setcookie` / `headers_list` | 无 | **有** |
| `session_start` / `session_id` / `session_write_close` | 无 | **有**（`QuercusSessionManager`） |
| `curl_*` / `mb_*` / `simplexml_*` / `xml_parser_create` / `imagejpeg` / `filter_var` / `pack` / `fputcsv` / `iconv` | 全无 | **有** |
| `openssl_*` / `gmp_*` / `ldap_*` / `pcntl_*` / `finfo_*` / `http_response_code` / `iterator_to_array` | 无 | **仍无**（禅道真缺 46 个 / 137 调用点；ayb 真缺 77 个 / 588 调用点） |
| PHP 7 返回类型标注 `function f(): string` | 支持 | **解析报错**（实测闭包 `function(): string` 直接 `expected '{' at ':'`） |
| `declare(strict_types=1)` / `private const` | 部分/不支持 | **解析报错**（ayb 的 monolog、禅道 `module/webhook/model.php:34` 实际就挂在这两条上） |
| PHP 8（`match`/`enum`/命名参数/`?->`/属性/构造器提升） | 全拒 | 全拒 |
| `PHP_VERSION` | 7.1.99 | 5.5.0 |

按调用点折算的真实覆盖率：

| 库 | JPHP 覆盖 | Quercus 覆盖 |
|---|---|---|
| 禅道 | 18962/20879 = 90.8% | **20742/20879 = 99.34%** |
| ayb | 48657/53620 = 90.7% | **53032/53620 = 98.9%** |

解析通过率抽样（每文件起一个 JVM，120 个分层样本）：禅道 **117/120 = 97.5%**，ayb **102/120 = 85%**。ayb 的 15% 失败几乎全落在 `declare(strict_types=1)` 与返回类型标注上——**这两类是可机械改写的前端语法问题，不是语义鸿沟**（PHP 7 类型标注只是文档级约束，删掉即语义等价）；而 JPHP 缺 `preg_*` 是语义鸿沟，补不出来。

代码库的语法代际也支持这个判断：ayb 有 **839 个文件 / 2709 处**函数返回类型标注，禅道-fhdev 是 **0 个文件**。所以「Quercus 能不能吃下」按库分化：禅道可以，ayb 需要先跑一遍 Rector 式的类型标注剥离。

### 4.8 「JPHP 打底 + 移植 Quercus 函数适配层」专项实测

这是我给出的推荐（Quercus 直接打底）之后你提出的另一条路线：**以 JPHP 为宿主，把 Quercus 里的 PHP 函数实现搬过来**。本节是对这条路线的取证，不是复述直觉。

#### 4.8.1 「搬得动」这个前提成立

从 Maven Central 取 `quercus-4.0.66-sources.jar`（4,166,420 字节）解开实测：全量 **2256 个 java 文件 / 518,237 行**，其中 `com/caucho/quercus` **831 文件 / 234,702 行**。按模块统计与 PHP 值类型（`Env`/`Value`/`StringValue`/`ArrayValue`/`IntegerValue`）的耦合占比：

| 模块 | 行数 | 值类型耦合占比 |
|---|---|---|
| db | 23,333 | 3.4% |
| file | 11,569 | 3.8% |
| **regexp** | **9,524** | **4.1%** |
| string | 7,501 | 5.5% |
| pdf | 5,779 | 0.2% |
| curl | 5,681 | 2.2% |
| simplexml | 4,379 | 5.4% |
| dom | 3,769 | 1.6% |
| spl | 3,259 | 9.4% |

`lib/regexp` 内部再按文件拆开，结论更清楚——**引擎本体几乎不碰 PHP 值类型，厚的是外面那层适配**：

```
Regcomp.java       1925 行   值类型出现   10  ( 0.5%)   ← 模式编译器
RegexpNode.java    3310 行   值类型出现   67  ( 2.0%)   ← AST 节点
RegexpState.java    484 行   值类型出现   20  ( 4.1%)   ← 回溯状态机
RegexpSet.java      321 行   值类型出现    0  ( 0.0%)
GroupState.java     158 行   值类型出现    0  ( 0.0%)
Regexp.java         351 行   值类型出现   20  ( 5.7%)
------------------------------------------------  引擎核心 ≈ 6,550 行 @ 1.5–2%
RegexpModule.java  2501 行   值类型出现  260  (10.4%)   ← preg_* 的 PHP 门面
```

```mermaid
flowchart TD
    A["RegexpModule.java&nbsp;&nbsp;2,501 行 · 耦合 10.4%<br/>preg_match / preg_replace / PREG_* 常量 / @Reference 出参<br/>—— 这一层必须按 JPHP 的 @Method + Environment/TraceInfo/Memory 重写"]
    B["Regcomp + RegexpNode + RegexpState + RegexpSet + GroupState + Regexp<br/>≈6,550 行 · 耦合 1.5–2%<br/>—— 这一层基本可以原样搬"]
    A --> B
```

等价的纯文本视图（渲染不可用时）：

```
搬 Quercus 的 preg 栈 = 两层，成本完全不对称
┌──────────────────────────────────────────────────────────────┐
│ RegexpModule.java   2,501 行   值类型耦合 10.4%               │  ← 必须重写
│   preg_match/preg_replace/PREG_* 常量/@Reference 出参         │     （JPHP 的 @Method + Environment）
├──────────────────────────────────────────────────────────────┤
│ Regcomp 1925 + RegexpNode 3310 + RegexpState 484             │  ← 基本可原样搬
│ + RegexpSet 321 + GroupState 158 + Regexp 351 ≈ 6,550 行     │     （耦合只有 1.5–2%）
└──────────────────────────────────────────────────────────────┘
```

`RegexpModule.java:485` 的 `preg_match` 骨架，和 JPHP 扩展方法的形态确实接近 1:1，但 `matchRef.isDefault()`、`@Reference`、`subject.EMPTY` 是 Quercus 专有的，得改写：

```java
public static Value preg_match(Env env, Regexp regexp, StringValue subject,
                               @Optional @Reference Value matchRef,
                               @Optional int flags, @Optional int offset) {
  if (regexp.getException() != null) { env.warning(regexp.getException()); return BooleanValue.FALSE; }
  RegexpState regexpState = RegexpState.create(env, regexp, subject);
  ArrayValue regs = matchRef.isDefault() ? null : new ArrayValueImpl();
  if (regexpState == null || regexpState.exec(env, subject, offset) < 0) { ... }
  boolean isOffsetCapture = (flags & PREG_OFFSET_CAPTURE) != 0;
  ... part.append(regexpState.group(env)); part.append(LongValue.create(regexpState.start()));
```

#### 4.8.2 决定性障碍是许可，不是工作量

| 组合 | 净效果 |
|---|---|
| JPHP(Apache-2.0) + 搬入 Quercus(GPLv2) 代码 | 衍生作品整体落到 **GPLv2**。你既承担了 GPL，又保留了 JPHP 的全部缺口（458 函数、无 `session`/`header`、拒绝 PHP 8 语法） |
| 直接以 Quercus 打底 | 同样是 GPLv2，但 **1541 个函数已经在手**，不用搬一行 |
| JPHP 打底 + 只搬「思想」不搬代码（自己按 PCRE 语义重写） | 许可干净，但等于自研正则引擎，按人年计 |

也就是说：**「JPHP 打底 + 搬 Quercus 代码」在许可上拿不到任何好处，是所有组合里最差的一个**。真要接受 GPL，就直接拿 Quercus；真要拒绝 GPL，就一行都不能搬，得找 MIT/BSD 的等价件。后者的现成答案见 4.8.4。

#### 4.8.3 行为等价率实测（这一节的数据同时推翻了我上一轮的一个说法）

先更正：我上一轮说过「PHP 的 `preg_*` 本就跑在 Oniguruma 上」，**这是错的**。本机 `php -i` 实测两组并存：

```
PCRE Library Version => 10.49 2026-09-28        ← preg_* 用的是这个（PCRE2）
Multibyte regex (oniguruma) version => 6.9.10   ← 这是 mb_ereg_* 那一族的
```

Oniguruma 只服务 `mb_ereg/mb_eregi/mb_split`，跟 `preg_*` 不是一个引擎家族。所以「找 Oniguruma 的 Java 移植来顶 preg_*」在语义血缘上是**近似而非同源**。

差分测量（`spike-jvm-exec/preg-diff/`）：用 `token_get_all()` 从禅道+ayb 里抽出**首次实参为纯字符串字面量**的 `preg_*` 模式，去重得 **914 条**；配 6 个探针 subject（含 ASCII、URL、CJK+emoji+全角+NBSP、ISO8601 时间、HTML 实体、数字边界）→ **5,484 个用例**，逐条对比 `preg_match` 的「命中/未命中」与「捕获组内容」。字面量一律 base64 传输，消除转义歧义。

真值侧（PHP 8.5 / PCRE2 10.49）：4,353 MISS、1,041 HIT、90 ERR（=15 条模式）。这 90 条本身就是**存量代码里的历史死模式**，值得单独记账：

| 失效原因 | 出现次数 | 说明 |
|---|---|---|
| `Unknown modifier 'e'` | 8 条 | `/e` 求值修饰符 PHP 5.5 废弃、PHP 7 移除。这些模式在 PHP 8 上早已失效 |
| `\u{FEFF}` / `\uXXXX` | 2 条 | PCRE2 不支持 `\u`（那是 JS 写法） |
| `escape sequence is invalid in character class` / `invalid range` | 5 条 | PHP 8.2 起收紧，PHP 5 时代这些是能跑的 |

=> **这 15 条不是 JVM 迁移造成的问题，是这些库本来就还没跟上 PHP 8。**  Quercus 和 joni 的对比里我都把它们剔除。

两个被测引擎的结果：

| 指标（真值 = PCRE2） | Quercus 4.0.66 自带引擎 | joni 2.2.6（`org.jruby.joni`，MIT） |
|---|---|---|
| 双侧均可编译的用例 | 5,382 | 5,388 |
| 引擎侧编译失败（真值可用） | 6 例 / 0.11% | 6 例 / 0.11% |
| 命中判定不一致 | 11 例 / 0.20% | 11 例 / 0.20% |
| 判定一致但捕获组不同 | 4 例 / 0.07% | 13 例 / 0.24% |
| **行为完全等价率** | **99.72%** | **99.55%** |
| 受影响的不同模式数 | 7 条 | 6 条 |
| 进程级硬崩溃 | **有**（`\p{Han}`） | 无 |
| 需要自建的适配代码 | 0（自带 `RegexpModule`） | 定界符解析 + 修饰符映射 + `\pL`→`\p{L}` + `(?P<>`→`(?<>` + `U` 非贪反转 |

**Quercus 的致命细节：`\p{...}` 会把进程打挂。** 不是抛可捕获的 PHP warning——是 Java 异常直接冲出 `main`：

```
Exception in thread "main" java.lang.IllegalArgumentException: Not a valid block name: Han
	at java.base/java.lang.Character$UnicodeBlock.forName(Character.java:4603)
	at com.caucho.quercus.lib.regexp.Regcomp.getUnicodeSet(Regcomp.java:1266)
```

读 `Regcomp.java:1258-1282` 找到三处叠加缺陷：

```java
Character.UnicodeBlock block = Character.UnicodeBlock.forName(name);
if (block == null) throw new IllegalRegexpException(...);   // ← 死代码：forName 是抛异常，不返回 null
set = new RegexpSet();
for (int ch = 0; ch < 65536; ch++) {                        // ← 只扫 BMP，天文平面字符静默漏
  if (Character.UnicodeBlock.of(ch) == block) set.setRange(ch, ch);
}
```

1. `forName` 抛 `IllegalArgumentException`，那段 `block == null` 的兜底永远进不去，`IllegalRegexpException` 的契约被破坏 —— 在 FastCGI 里这就是**一个请求打死一个 worker**；
2. **把 Script 当 Block 用**。`\p{Han}` 是 Unicode Script，`Han` 不是 Block（Block 是 `CJK_Unified_Ideographs` 那一层）。即使不崩，集合也是错的；
3. 只遍历 `ch < 65536`，emoji 这类补充平面字符永远不命中。

实测广度（`uni_probe.php`）：真 PHP 下 `\p{Han}`/`\p{L}`/`\p{Greek}`/`\p{Zs}`/`\p{Lu}` 全部 HIT；Quercus 第一条就终止进程，后面根本没跑到。

好在这三处是**局部可修**的（换 `Character.UnicodeScript` + 用 `Character.getType` 建类别表 + 遍历到 `0x10FFFF` + 包 `try/catch` 转 `IllegalRegexpException`），改动集中在 `getUnicodeSet` 二十来行。命中频率方面：914 条真实模式里只有 4 条用了 `\p{...}`（0.44%），但其中 `/[^\p{Han}\p{P}\p{Z}\p{M}\p{N}\p{L}]/u` 在禅道的人名校验路径上是**活代码**。

**joni 侧的三个坑（都是我自己的测量工具的锅，修完才敢报数）**：

| 缺陷 | 首轮误报 | 修正后 |
|---|---|---|
| `Matcher.getRegion()` 在无捕获组时为 null，我直接解引用 | 818 例假报错 | 加空值保护 |
| 修饰符白名单漏了 `U`（非贪反转），导致整条被判「无法解析」 | 168 例假「unparsed」 | 补进白名单 |
| **选项名与 PCRE 是错位的**（见下） | 25 例判定分歧 | 校准后降到 11 例 |
| 合计 | 编译失败率 **4.34%** | **0.11%** |

那个「选项名错位」是本次最有价值的发现，必须写进适配层规格：

| 语义 | PCRE/PHP | joni/Oniguruma 实测 |
|---|---|---|
| 默认状态下 `^`/`$` | 只在整串首尾 | **按行匹配**（Ruby 习惯） |
| `s`（`.` 跨越 `\n`） | `PREG_PATTERN` 的 `s` | 要开 `Option.MULTILINE` |
| `m`（`^$` 按行） | `m` | 是默认行为，靠**关掉** `Option.SINGLELINE` 得到 |

也就是说：想在 joni 上还原 PCRE 默认语义，适配层必须**无条件先置 `Option.SINGLELINE`**，再按修饰符增删。`Option.SINGLELINE` 在 Oniguruma 里的含义是「整串当一行」，跟字面意思完全反。实测证据（`MTest.java`，subject=`"a\nb"` / `"x\na"`）：

```
/a.b/   PHP=MISS   joni NONE=MISS  joni SINGLELINE=MISS  joni MULTILINE=HIT   ← s 要映射到 MULTILINE
/^a/    PHP=MISS   joni NONE=HIT   ← 危险：不加任何 option 时 joni 反而多命中
/^a/    PHP(m)=HIT joni 需清掉 SINGLELINE
```

修完这三处，joni 从「明显不如 Quercus」变成「与 Quercus 打平（99.55% vs 99.72%）」，残余 13 例分组分歧的成因已经归到三类可枚举的适配规则上：

- 8 例：**尾部未参与匹配的捕获组** —— PCRE 回填空串，Oniguruma 返回 `-1`。适配层补一层 `for i in 1..groupCount: if !matched -> ""` 即可；
- 3 例：`\x7f-\xff` 这类高位字节范围 —— 这是**字节串 vs 字符串模型**的根本差异，不是正则语义差异；
- 2 例：`/A` 锚定修饰符 —— Oniguruma 没有对应 option，需要改写模式或走 `Region.setBeg(0,0)` 约束。

```mermaid
flowchart TD
    S0["需求：JVM 上要一个 PCRE 等价的 preg_*"]
    S0 --> Q{"接受 GPLv2？"}
    Q -->|接受| R1["直接以 Quercus 打底<br/>1541 函数已在手，preg 等价率 99.72%"]
    R1 --> F1["必做：修 Regcomp.getUnicodeSet<br/>（Block→Script、补全平面、异常兜底）"]
    R1 --> F2["必做：解析器补 PHP 7 前端语法<br/>strict_types / 返回类型标注 / private const"]
    Q -->|不接受| R2["一行 Quercus 代码都不能搬"]
    R2 --> R3["自建 preg 适配层 + 换 MIT 引擎"]
    R3 --> E1["joni 2.2.6（Oniguruma 移植，MIT，2026-11 仍在提交）<br/>实测等价率 99.55%，需自建适配层"]
    R3 --> E2["pcre4j 0.4.3（FFM/JNA 封真 libpcre2）<br/>语义 100% 等价，但破坏纯 JVM 前提"]
    E1 --> G1["适配层待写清单：定界符解析 · 修饰符错位映射 · 反斜杠pL 转反斜杠p大括号L ·<br/>P 风格命名组改写 · U 非贪反转 · 尾部空组回填 · 字节偏移"]
    S0 -.->|"搬 Quercus 代码进 Apache-2.0 的 JPHP"| BAD["最差组合：担 GPL + 留缺口<br/>（4.8.2）"]
    style BAD fill:#ffd6d6
```

#### 4.8.4 还有一条条得走通的路：字节串模型

搬引擎 ≠ `preg_*` 行为等价。PHP 的字符串是**字节序列**，`preg_match` 不带 `u` 时按字节匹配，`PREG_OFFSET_CAPTURE` 给的是**字节偏移**；而 JPHP 的 `String` 底层是 UTF-16 `char[]`。所以无论选哪个引擎，都要在适配层显式走 `byte[]`（`ISO_8859_1` 往返映射可以保住 1 字节 1 char 的不变量），并把 `substr`/`strlen`/`ucfirst` 这一族**按字节实现**——否则非 `u` 模式下对中文的截断行为和 PHP 不一致。Quercus 之所以在这点上是可用的，正因为它的 `StringValue` 本来就分成 `StringValueLazy`（字节）与 `StringValueImpl`（字符）两套；JPHP 没有这个分层，**这是「JPHP 打底」真正要补的底层，比搬多少函数都贵**。

## 5. 引擎选型对比

「实测覆盖率」两列来自 4.6/4.7，`preg_*` 等价率来自 4.8.3：调用点覆盖率按禅道+ayb 加权，解析/编译通过率分别取各自口径。

| 方案 | 最近活动 | 内置函数 | 禅道调用点覆盖 | 解析/编译通过 | `preg_*` 对 PCRE 的等价率 | 许可 | 能否撑住存量应用 | 备注 |
|---|---|---|---|---|---|---|---|---|
| JPHP 0.9.3 | 主仓 push 2021-12-25 | 458 | 90.8% | 95.9%（编译，需先装载基类） | **0%（无 `preg_*`）**；`php\util\Regex` 转 `java.util.regex`，实测拒绝 `(?P<n>`、`\K`、递归模式 | Apache-2.0 | **否**：缺 `preg_*`/`session`/`header`，且拒绝 PHP 8 语法 | fork：[Dreykfersn/jphp-modern](https://github.com/Dreykfersn/jphp-modern)（2026-08，0★）、[devline-ide/jphp](https://github.com/devline-ide/jphp)（2026-10，0★），均个人级 |
| Quercus 4.0.66 | Maven 2022-04-15 | **1541** | **99.34%** | 97.5%（抽样解析） | **99.72%**（5,382 例差分实测，7 条模式分歧；`\p{...}` 会打死进程） | GPLv2 | **有条件可以**（PHP 5/7 代码；ayb 类需先剥 `strict_types` 与返回类型标注） | 语法停在 PHP 5.5，但缺口是可机械改写的前端语法；可嵌 Resin 之外用（[OndraZizka/php-in-java](https://github.com/OndraZizka/php-in-java)） |
| joni 2.2.6 自建 `preg_*` | GitHub push 2026-11-20，191★ | 只是引擎，不含函数库 | — | — | **99.55%**（同口径，6 条模式分歧，无崩溃） | MIT | 单点可行，不解决整体缺口 | 用于「拒绝 GPL 但保留 JPHP」的分支；注意它是 **Oniguruma**（`mb_ereg_*` 那一族）的移植，不是 PCRE 同源 |
| 自研/复用 NetBeans PHP 前端 | — | 取决于你 | — | 语法解析强（能吃到 PHP 8.3），语义执行为零 | 取决于你 | Apache-2.0 | 远期 | phpls-netbeans 已有 NetBeans PHP 引擎 headless 化经验，但那是**静态分析**前端；语义执行（引用、弱类型转换、错误行号、GC 语义）要另建，按人年计 |
| JVM 网关 + `php-cgi` 子进程 | [gnosek/fcgiwrap](https://github.com/gnosek/fcgiwrap) 434★，2026-11 仍活跃 | 100%（真 PHP） | 100% | 100% | 100% | — | 是 | **与「必须 JVM 执行体」前提冲突**，只作过渡/回滚通道；能立刻拿到 nginx→JVM→PHP 的端到端链路 |
| GraalVM Truffle PHP | [abertschi/graalphp](https://github.com/abertschi/graalphp) 297★，2022-12 停；[mefistofelix/graal-php](https://github.com/mefistofelix/graal-php) 0★ | 论文级 | — | — | — | 各异 | 否 | 值得关注，不能用于生产 |

`preg_*` 等价率一列的完整测量过程、四个已识别缺陷和三次工具修正记录，统一放在 `spike-jvm-exec/preg-diff/`，正文见 4.8.3。

可复用件：[fmjsjx/libnetty](https://github.com/fmjsjx/libnetty)（MIT，含 FCGI codec，2026-12-10 仍在推）、[jFastCGI/jfastcgi](https://github.com/jFastCGI/jfastcgi)（43★，源自 fastcgi.com 官方 Java 支持，含 server/client）、[yookoala/gofast](https://github.com/yookoala/gofast)（Go，读实现最省力）、Jetty 12 `fcgi` 模块（方向相反，是 HTTP→FCGI 客户端代理）。最完整的工程范本仍是 HHVM 的 `hhvm.server.type=fastcgi`（[meta/hhvm](https://github.com/meta/hhvm)，2026-12 仍在提交）。

```mermaid
flowchart TD
    P0["前提已锁定：存量迁移 + 必须 JVM 执行体<br/>（php-cgi 兜底不作主线，只作回滚通道）"]
    P0 --> Q1{"目标代码库里 PHP 7.1+ 语法多不多？<br/>（返回类型标注 / strict_types / match / enum）"}
    Q1 -->|"少（禅道-fhdev：0 个文件带返回类型）"| A["Quercus 作主力引擎<br/>fork 补 PHP 7 语法"]
    Q1 -->|"多（ayb：839 个文件 / 2709 处）"| Q2{"允许先做一轮源码预处理？"}
    Q2 -->|允许| A2["先跑类型标注剥离（Rector 式）<br/>再走 Quercus"]
    Q2 -->|不允许| B["该库不适合 JVM 执行体<br/>→ 留在 php-fpm 或改写"]
    A --> Q3{"残留真缺函数（openssl/ldap/gmp/pcntl）占比？"}
    Q3 -->|"禅道 137/20879 = 0.7%"| C["用 Java 原生库补 shim<br/>JCA 顶 openssl，JNI-free 可行"]
    Q3 -->|"ayb 588/53620 = 1.1%"| C
    C --> D["JPHP 只保留一个位置：<br/>新写模块里需要直连 Java 生态的部分"]
```

## 6. 推荐架构与实现要点

```mermaid
graph TB
    subgraph P["JVM 进程（jphp-fcgi-server）"]
        direction TB
        A1["FcgiListener<br/>NIO / Netty；AF_UNIX + TCP 双栈"] --> A2["RecordCodec<br/>8B 头 + 分片重组 + 长度扩展编码"]
        A2 --> A3["RequestAssembler<br/>PARAMS map / STDIN 流式拼装 / limit_extensions 校验"]
        A3 --> A4["EngineRegistry（SPI）"]
        subgraph E1["JphpEngine"]
            S1["共享 CompileScope + 预热父 Environment"] --> S2["每请求 child env + per-request OutputStream"]
            S2 --> S3["WebCompat 扩展：_SERVER/_GET/_POST/_COOKIE/_FILES<br/>header()/setcookie()/http_response_code()/php_sapi_name()"]
        end
        subgraph E2["PhpCgiEngine"]
            C1["子进程池：php-cgi -b 或 CGI 环境变量 + stdin"] --> C2["N 请求后重生（pm.max_requests 等价）"]
        end
        A4 --> E1
        A4 --> E2
        E1 --> R1["ResponseBuilder：头/体分离 → FCGI_STDOUT + STDERR + END_REQUEST"]
        E2 --> R1
        R1 --> A2
        M["Watchdog / 超时 / 慢请求栈 / 指标"] -.-> A3
    end
```

要点（每条都对应前面实测到的坑）：

1. **响应头不要靠解析 stdout**。JPHP 路线由 WebCompat 扩展把 `header()` 写进请求级 `ResponseState`，宿主在 `include` 返回后先输出头块再输出 body，避免「body 里出现裸 `Content-Type:` 行」这类脆弱判断。php-cgi 路线则必须实现 CGI 头解析（含 `Status:` 行、多 `Set-Cookie`）。
2. **超全局用 `scope.superGlobals` 注入**，值写进 `env.getGlobals()`，每请求一份 `ArrayMemory`，请求结束丢弃；不要复用同一个 `ArrayMemory` 实例。
3. **`exit;` / `die;` 走 `DieException`**，宿主捕获 → `appStatus=exitCode`，`protocolStatus=REQUEST_COMPLETE`。同时把脚本可能触发的 `catchUncaught` 路径改成不 `System.exit`（我们自己控制调用链，不进 `includeNoThrow` 的兜底分支）。
4. **并发**：一连接一在途请求（与 `php-cgi` 实测行为一致），连接数交给线程池；`FCGI_KEEP_CONN` 支持后 nginx 可开 `fastcgi_keep_conn on` 复用 TCP/UDS。
5. **回收**：JVM 侧 Metaspace 压力靠「每 N 请求丢弃预热父 env 重建」+ 监控 `ClassLoader` 实例数兜底；真正的隔离需要多 JVM 进程 + 前置 socket 分配，这层等 spike 数据出来再决定。
6. **编译缓存持久化**：JPHP 有 `.phb` dump（`loader/dump/ModuleDumper.java`）和 `StandaloneCompiler` 打 jar 的路子，冷启动编译（实测单文件 42ms）可以整体挪到构建期，服务启动只加载 dump。

### 6.5 若主力引擎换成 Quercus，架构怎么变

结论直接来自 4.7 的数据，但要看清代价，别把它读成「换个 jar 就完事」：

| 维度 | JPHP 路线 | Quercus 路线 |
|---|---|---|
| L1 FastCGI 层 | 完全一样，可复用 | 完全一样，可复用 |
| 每请求执行入口 | `new Environment(scope, out)` + `module.include(env)` | `Quercus.execute(QuercusRequest, OutputStream)`；需要 `HttpServletResponse` 语义，CLI/FCGI 场景要伪造一个 servlet 边界对象 |
| 输出流注入 | 原生支持（实测） | 走 `QuercusResponse`，`header()`/`setcookie()` 直接落进它——**这是 Quercus 的结构性优势：Web 语义本来就在它里面** |
| `preg_*` | 要从零写 PCRE 语义引擎 | 已有 |
| PHP 7 语法 | 部分可用 | **要改 `QuercusParser.java`**：`declare(strict_types=1)`、返回类型标注、`private const`、`?->`；这是可定位的前端改造，但要动一个 6000+ 行的手写下降解析器 |
| 许可 | Apache-2.0，可闭源可商用 | **GPLv2**，衍生代码需开源；内部部署虽不必然触发分发条款，但一旦对外交付就受限 |
| 上游活跃度 | 2021 停 | 2022 停 |

架构上真正划算的做法是：**把 Engine SPI 的契约定义在 CGI 语义边界上（`in: PARAMS+STDIN → out: headers+body+exitCode`），而不是定义在某个引擎的 API 上**。这样 Quercus、JPHP、以及过渡期的 php-fpm 转发都是同一接口下的实现，切换引擎不动 L1。上一版我把 SPI 画在引擎侧（`execute(envelope)`），这个方向保持不变，但 `ResponseState` 要提升为一等公民——因为 Quercus 会想直接写它。

工作量诚实估计（存量迁移 + 纯 JVM 这个组合）：

| 工作项 | 估计 | 依据 |
|---|---|---|
| L1 FastCGI Responder（含 nginx 差分验收） | 1~2 周 | 协议字段已全部实测，无未知 |
| Quercus 引擎适配层（FCGI ↔ Quercus 请求/响应桥） | 2~4 周 | 需造 servlet 边界对象、请求隔离、会话落 Redis |
| Quercus 解析器补 PHP 7 前端语法 | 4~8 周 | 6000+ 行手写解析器，`strict_types`/返回类型/`private const`/`?->`/`match` 逐项 |
| 残留内置函数 shim（openssl/ldap/gmp/hash_equals） | 2~4 周 | JCA 可顶 openssl；禅道只 137 个调用点，ayb 588 |
| 存量代码预处理（类型标注剥离、`ext/` 覆盖机制对齐） | 按库 2~6 周 | ayb 839 文件需处理，禅道几乎不用 |
| **合计** | **约 3.5~5.5 人月可达「单库端到端跑通」，12~18 人月可达「生产可替换」** | 后半段的成本不在功能，而在**静默语义差异**：数字转字符串精度、弱类型比较、引用计数式传参、错误行号 |

最后那句要单独标出来，它是这个方案真正的风险：**存量 PHP 应用在非 Zend 引擎上出错时，多数不是崩溃，而是算错。** 对禅道这类会写数据库的业务系统，静默错值意味着脏数据落库后才被发现。上一轮 JPHP 的 include 阶段实测已经露过这个苗头——55 处 `Cannot get 'id' property of non-object`、22 处 JPHP 内部 `NullPointerException`（`java.lang.reflect.Method.invoke` 炸在引擎自己肚子里）。所以**第 7 节里 S2 的差分验收必须是主线而不是收尾项**：每个页面同时跑 php-fpm 与 JVM 引擎，逐字节比 HTML 与落库结果，比不过就不许切流量。

## 7. 分阶段路线（每阶段有可证伪的验收）

```mermaid
flowchart LR
    S0["S0 已完成<br/>JDK17 构建补丁分支<br/>+ L1 协议实测 + 存量缺口量化"] --> S1
    S1["S1 纯 Java FCGI Responder<br/>先只回静态页"] --> S2
    S2["S2 PhpCgiEngine<br/>跑真实 PHP 应用"] --> S3
    S3["S3 JphpEngine 接入<br/>最小自写应用"] --> S4
    S4["S4 差分兼容评测<br/>决定是否继续投入"]
```

- **S1（1~2 天）**：纯 Java 实现 RESPONDER 子集，先只回静态页。验收 = 用已存档的 Node 客户端拿到 `STDOUT + END_REQUEST(appStatus=0)`，报文与 3.3 的 php-cgi 输出逐字节可比；再把它挂到**已就绪的 nginx**（`127.0.0.1:8100` 那条基线旁加一个 upstream）拿到真 HTTP 响应。
- **S2（2~3 周，主线）**：`QuercusEngine` 接上 L1，跑禅道的一个只读页面（如产品列表）。验收 = 与第 8.1 节的 `nginx → php-fpm` 基线**逐字节差分**：HTML 正文、`Set-Cookie`、`Location`、状态码、以及执行后数据库行的差异全部为零才算过。这一阶段先不追求全站，只打通「同一请求两个后端结果一致」的评测流水线——**它是后面所有阶段的前置测量工具，不合格就不许往下走**。
- **S3（3~6 周）**：Quercus 解析器补 PHP 7 前端语法（`strict_types` / 返回类型标注 / `private const` / `?->`），验收 = ayb 分层抽样 120 文件的解析通过率从 85% 提到 99%+，且禅道侧无回归。改动单独成分支，不开在 4.0.66 主干上。
- **S4（1~2 周）**：残留内置函数 shim（`openssl_*` 走 JCA、`hash_equals`、`ldap_*` 视需要）。验收 = 禅道那 137 个缺口调用点全部有等价实现或被明确列为不支持项。
- **S5（收尾决策点）**：全站差分 + 压测，产出「可切流量的页面比例」。**若该比例低于预期，退回 php-fpm 并把本项目降级为 L1 网关**——这条退路必须在这里显式判定，不能靠感觉继续投入。JPHP 只在需要「PHP 语法直连 Java 类」的新模块里保留，不进存量迁移主链路。

## 8. 复现命令

```bash
# 1. L1 协议实测（本机 php-cgi 当服务端，自写客户端）
SPIKE=<勘察期的探针目录，未随本仓库发布>   # 下面的命令保留原样是为了说明数字怎么来的
PHP_FCGI_CHILDREN=2 php-cgi -b 127.0.0.1:9100 &
node $SPIKE/fcgi-probe.cjs $SPIKE/fcgi_test.php 9100
node $SPIKE/fcgi-getvalues.cjs          # 管理通道协商

# 2. JPHP 构建与执行（绕开 Gradle；已用此脚本从零复跑验证，compile≈46ms/exec≈1ms）
WORK=/tmp/jphp_verify bash $SPIKE/build.sh
LIBJ=$(ls $SPIKE/lib/asm*.jar | tr '\n' ':')$SPIKE/lib/gson-2.9.1.jar
java --add-opens java.base/java.lang=ALL-UNNAMED -cp "/tmp/jphp_verify/out:$LIBJ" JphpRunSG $SPIKE/sg2.php
java --add-opens java.base/java.lang=ALL-UNNAMED -cp "/tmp/jphp_verify/out:$LIBJ" JphpRunWeb $SPIKE/webfn.php

# 3. 存量缺口量化（4.6 的全部数字来源）
php $SPIKE/scan_calls.php <存量项目 A>        # → /tmp/scan.calls.txt
java -cp "/tmp/jphp-branch/out:$LIBJ" DumpInventory3 /tmp/jphp-inv3   # → JPHP 注册表全量
java --add-opens java.base/java.lang=ALL-UNNAMED -cp "/tmp/jphp-branch/out:$LIBJ" \
     JphpScan2 /tmp/zentao.files.txt /tmp/zentao.scan2.tsv  # 孤立编译口径（73.9%）
java --add-opens java.base/java.lang=ALL-UNNAMED -cp "/tmp/jphp-branch/out:$LIBJ" \
     JphpLink /tmp/boot.txt /tmp/zentao.targets.txt /tmp/zentao.link.tsv  # 整库装载口径（95.9%）

# 4. Quercus 对照（4.7 的数字来源）
QJ=/tmp/qc/quercus.jar   # https://repo1.maven.org/maven2/com/caucho/quercus/4.0.66/quercus-4.0.66.jar
java -jar $QJ $SPIKE/quercus/qprobe.php                      # 函数面 + 内置函数总数
java -jar $QJ $SPIKE/quercus/qsyn.php                        # PHP 7/8 语法代际探针
for f in $(head -120 /tmp/s_zentao.txt); do java -jar $QJ "$f"; done   # 抽样解析率
```

### 8.1 nginx → php-fpm 基线环境（已装好可用）

配置、探针与实测响应都存在 `spike-jvm-exec/fcgi-baseline/`（勘察目录，未发布）（`nginx-baseline.conf` / `index.php` / `baseline-response.json` / `README.md`）。

- 监听 `127.0.0.1:8100` → `unix:/run/php-fpm/www.sock`（PHP 8.5.12，`sapi=fpm-fcgi`）。**没动 `:80`**：本机 Apache httpd 已在服务禅道，端口冲突时 nginx 起不来。
- 实测一次 POST 拿到 31 个 `$_SERVER` 键，含 `REDIRECT_STATUS`（框架判定「处于 web SAPI」的开关）与 `FCGI_ROLE`。
- 装这套环境踩到两个坑，已写进该目录 README：一是 **nginx 对「没有任何 `listen`」的 server 块会回落到监听 80**——把 Fedora 默认 server 的 `listen 80;` 注释掉后，`nginx -t` 和 `nginx -T` 都看不出问题，只有 `systemctl start` 报 `bind() to 0.0.0.0:80 failed`，必须给它显式端口；二是 **SELinux** 下 docroot 放在 `$HOME/...` 时 php-fpm 报 `Primary script unknown`，需移到 `/usr/share/nginx/` 并 `restorecon`。

### 8.2 `preg_*` 三方差分复现（4.8.3 的数字来源）

全部取证件在 `spike-jvm-exec/preg-diff/`（勘察目录，未发布）：`extract.php`（模式抽取）→ `gen_cases.php`（用例矩阵）→ `run_php.php` / `run_chunk.php` / `joni/JoniPreg.java`（三侧执行）→ `cmp3.php`（对比与分歧清单）。产物：`patterns.tsv`(914 条，base64)、`cases.tsv`(5,484 例)、`out.php.tsv` / `out.quercus.tsv` / `out.joni4.tsv`、`div_quercus.tsv` / `div_joni.tsv`。

```bash
cd <勘察目录>/preg-diff
php extract.php <存量项目 A> <存量项目 B> > patterns.tsv
php gen_cases.php > cases.tsv                       # 914 模式 × 6 subject = 5484 例
php run_php.php                                     # 真值侧（PCRE2 10.49）
mkdir -p chunks out.q && split -l 50 -d -a 4 cases.tsv chunks/c_
ls chunks/c_* | xargs -P 4 -n 1 ./one.sh            # Quercus 分块跑，隔离崩溃块
javac -encoding UTF-8 -cp "joni/joni-2.2.6.jar:joni/jcodings-1.0.58.jar" -d joni joni/JoniPreg.java
java -Dfile.encoding=UTF-8 -cp "joni:joni/joni-2.2.6.jar:joni/jcodings-1.0.58.jar" \
     JoniPreg cases.tsv out.joni4.tsv               # joni 侧（Syntax.RUBY + 校准后的修饰符映射）
php cmp3.php                                        # 等价率 + 分歧模式清单
```

Quercus 必须分块跑：`\p{Han}` 这类模式抛出的 Java 异常会直接终止进程，单进程跑全量只能拿到 984/5484 行。分块（50 行/块）后 109 块正常、1 块崩溃，再把崩溃块拆成单例重跑定位到具体模式——这个过程本身就是 4.8.3 里那条「一个请求打死一个 worker」的证据。

### 8.3 JPHP JDK17 构建补丁分支

`<jphp 上游 checkout>` 上的 `port/jdk17-build`（提交 `19a4d149`）：4 处源码改动 + `jdk17-port/{build-jdk17.sh,BUILD-JDK17.md,demo/bootstrap.php}`。改动清单和限制见分支内 `jdk17-port/BUILD-JDK17.md`。上游 `master` 保持干净，未推送远端。

spike 源码：[JphpRun.java](../spike-jvm-exec/JphpRun.java)（最小执行单元）、[JphpRunSG.java](../spike-jvm-exec/JphpRunSG.java)（超全局注入）、[JphpRunWeb.java](../spike-jvm-exec/JphpRunWeb.java)（zend/json 扩展 + 函数覆盖率）、[JphpScan2.java](../spike-jvm-exec/JphpScan2.java)（整库编译扫描）、[JphpLink.java](../spike-jvm-exec/JphpLink.java)（依赖序装载 + 执行期崩溃率）、[JphpScanClassify.java](../spike-jvm-exec/JphpScanClassify.java)（失败归类）、[build.sh](../spike-jvm-exec/build.sh)（补丁与编译链）。

## 9. 待确认事项

前提（存量迁移 / 必须 JVM / nginx 可装 / 补丁独立分支）都已按你的指示落地。4.8 那一节把「JPHP 打底 + 搬 Quercus 适配层」这条路量化清楚了：搬得动（引擎核心 6,550 行、耦合 1.5–2%），但**许可上拿不到任何好处**，且 `preg_*` 无论用哪家引擎都还有字节串模型要补。剩下的是需要你定的取舍：

1. **GPLv2 到底能不能接受？现在这是唯一的分叉点，而且它把两个问题合并成一个了。** 接受 GPL → 直接以 Quercus 打底（1541 函数 + `preg_*` 等价率 99.72% 都已经在手），只需修 `Regcomp.getUnicodeSet` 和补 PHP 7 前端语法；不接受 GPL → 一行 Quercus 代码都不能搬，只能「JPHP 打底 + joni(MIT) 自建 `preg_*`」（等价率 99.55%），但剩下 1,083 个函数得自己写。**「JPHP 打底 + 搬 Quercus 代码」这个中间态不在选项里**——它的结果是「工程上得到 GPL 的衍生作品，同时保留 JPHP 的缺口」，比两端都差。
2. **目标库到底是哪个？** 禅道（PHP 5 语法，Quercus 抽样解析 97.5%，几乎不用预处理）和 ayb（PHP 7 语法，839 文件带返回类型，需先剥离）的工作量差 3 倍以上。我按两个都测了，但落地只需要一个作为 S2 的靶子。
3. **可接受多长时间的「差分不通过」长尾？** 我估的 12~18 人月里，大头不是功能缺失而是静默语义差异。4.8.3 的正则差分给了一个可参照的量级：**5,484 个真实用例里，判定级分歧只有 11 例（0.20%）、涉及 7 条模式**。这说明 `preg_*` 这一族的长尾是**可枚举、可回归**的，不像我原先担心的那么不可穷尽——但也正因为如此，`preg_*` 反而是最容易验收的一族，真正难的是弱类型转换、错误行号、引用语义这类无法用 6 个 subject 打样的地方。如果只能投 3 人月，建议把目标改成「JVM 侧只承接新写的 Web 服务（JPHP 够用，因为不需要吃存量）」，存量继续留 php-fpm。
4. **`\p{...}` 的修复要不要进 S1？** 禅道的人名校验（`/[^\p{Han}\p{P}\p{Z}\p{M}\p{N}\p{L}]/u`）在 Quercus 上是**活代码 + 进程级崩溃**，不是可延后的边缘项。914 条模式里只有 4 条用到 `\p{...}`，但它打中的是中文名过滤这条主路径。改动集中在 `Regcomp.getUnicodeSet` 二十来行，我倾向放进 S1 的第一个补丁。
5. **存量代码里那 15 条在 PHP 8 上就已失效的模式怎么处理？** 主要是 `/e` 求值修饰符（PHP 7 移除）和 `\uXXXX` 写法。它们不影响 JVM 选型，但说明这两个库里还有没跟着 PHP 8 升级的死角。可以顺手列成一份清单交给你，作为独立于本项目的技术债。
