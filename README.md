# jphp-fastcgi — JVM 上的 PHP FastCGI RESPONDER

在现有 [JPHP](https://github.com/jphp-compiler/jphp) 之上做一层 **FastCGI 宿主**：nginx `fastcgi_pass` 指过来，
宿主装配 CGI 变量、跑安全闸门、把脚本交给 JPHP 执行，再按 CGI 流回帧。目标是让存量 PHP 能不改代码就跑在 JVM 上。

验收口径是**与 php-fpm 逐字节差分**：同一份 `.php`，一侧走 nginx→php-fpm，一侧走 nginx→本宿主，
把响应帧的类型、顺序、分片数、appStatus 和正文全部对齐。当前状态：记录层 16/16、HTTP 层 21/21、
缓存行为 11 项、资源曲线与每请求对象回收（TC-87/TC-89）全绿。

本 README 讲怎么跑、跑成什么样、哪些差异是**已知且刻意**的。设计与逐条实测依据在
[docs/task-jvm-fastcgi-jphp-host_20261211180938.md](docs/task-jvm-fastcgi-jphp-host_20261211180938.md)
（下文所有 "spec §x" 都指它，§7/§8 是实施回写与模块缓存），更早的选型勘察在
[docs/jvm-php-fastcgi-design.md](docs/jvm-php-fastcgi-design.md)。

## 快速开始

需要 JDK 17+ 和一份 JPHP 源码 checkout（引擎不在本仓库里，见 NOTICE）：

```bash
git clone https://github.com/jphp-compiler/jphp.git
JPHP_SRC=./jphp ./scripts/build-engine.sh   # 引擎 → engine/out（离散 classpath，不打 fat-jar）
./build.sh                                  # 宿主   → target/classes
./run.sh --listen 127.0.0.1:9100            # 默认 docroot=./demo
```

`scripts/build-engine.sh` 自带 JDK 17+ 的三处编译适配（见 NOTICE），所以对 vanilla 上游源码就能工作；
本仓库的全部实测数字取自我维护的 `port/jdk17-build` 分支（把同样几处改动提交成了分支，另附
`jdk17-port/build-jdk17.sh`），两者产出的字节码语义一致。

nginx 侧只需要：

```nginx
location ~ \.php$ { fastcgi_pass 127.0.0.1:9100; include fastcgi_params; }
```

差分与验收脚本另需 php-fpm（提供 `unix:/run/php-fpm/www.sock` 基线）和 nginx；只跑
`test/capgate.sh` 与 `test/module-cache-check.sh` 不需要它们。仓库结构：

```
src/main/java/org/develnext/jphp/fcgi/   宿主本体（帧状态机、CGI 装配、模块缓存、php:// 接管）
demo/                                    验收语料（同时是"能力闸门"的输入）
test/                                    差分 + 缓存行为 + 资源 soak 脚本，含引擎函数清单
scripts/                                 引擎编译与清单重生成
docs/                                    spec 与勘察报告
lib/                                     ASM 7.3.1 五个 jar + gson 2.9.1（版本钉死）
```

`engine/`、`target/`、`test/frames*/` 是产物，已在 `.gitignore` 里。

## 请求路径

```
nginx :8103 ──fastcgi_pass 127.0.0.1:9100──► FcgiConnection（帧状态机）
                                                 │
                                                 ├─ CgiEnv.prepare()   闸门 + $_SERVER/$_GET/… 装配
                                                 │    └─ 拒绝 → 直接回 fpm 同字节的 404/403 流（不进引擎）
                                                 │
                                                 └─ JphpBackend.handle()
                                                      每请求：ModuleCache.acquire() 取只读代次
                                                      → 派生子 CompileScope + 独立 RuntimeClassLoader
                                                      → new CgiEnvironment → importModule → include
                                                      → HttpResponse（CGI 流）→ FCGI_STDOUT ×N + END
                                                      → 收尾 harvest()：本请求新编译的模块并进下一代
```

## 模块缓存（P0 范围内，spec §8）

JPHP 的 `Environment.importModule:1246-1258` 本来就自带"scope 里有同名模块就跳过编译"的机制，
宿主只是把它做成**跨请求**可复用、且能安全失效的形态：

| 选项 | 缺省 | 含义 |
|---|---|---|
| `--module-cache on\|off` | `on` | 总开关。`off` 完全退回"每请求重编译"形态（fpm 关 opcache 的语义），用于对照与快速止血 |
| `--cache-validate all\|entry\|none` | `all` | `all`=代次内每个路径每请求 stat 一次（≈ `opcache.validate_timestamps=1, revalidate_freq=0`）；`entry`=只校验入口脚本；`none`=不校验（≈ `validate_timestamps=0`，改文件必须重启或等轮换） |
| `--cache-max-modules N` | 4096 | 代次条目上限，超限整代轮换（不是 LRU） |
| `--cache-rotate-requests N` | 20000 | 每 N 个请求主动整代轮换，治 `CallCache` 的行数增长（§8.1 F6） |
| `--cache-stats-every N` | 200 | 每 N 个请求打一行 `[cache] requests=… entryHits=… entryMiss=… moduleHits=… harvested=… invalidated=… rotations=… purged=… gen=… modules=…` |

形态是 **volatile 指针指向发布后只读的代次** + **每请求派生子 scope** + **请求后 COW harvest**：
读侧无锁，写侧一把锁内拷贝-增删-换指针。失效是**只摘变化的那几个键**（`[cache] gen 3→4 modules=5 invalidate(1)`），
不是整代清空。非法的 `--cache-validate` 值直接报错退出，不静默兜底。

一个必须知道的坑（spec §8.8 F7）：`Environment.registerModule:1293-1295` 的重复声明检查**只看类名**，
所以同一请求内第二次导入同一个模块会误报 `Cannot redeclare class`。冷编译路径靠 `ModuleManager` 的
per-env 短路躲过了，缓存复用字节码就躲不过。对策是 `CgiEnvironment` 覆盖 `importModule`，
同模块名在同一个 env 内幂等返回。附带的好性质：一个请求看到的永远是同一份字节码（请求级快照）。

第二个坑更贵（spec §8.9 F8）：JPHP 的 `ClassEntity.__initProps` 是 `HashMap<Environment,ArrayMemory>`
的**强键**表（`ClassEntity.java:891/924`，全仓没有 remove），而缓存的立足点正是"同一批 `ClassEntity`
跨请求复用"。结果是常驻代次反向钉住每一请求的 `Environment`（连带它的 scope、loader、`OutputBuffer`、
`CallStack`），实测 **≈470 KB/请求回收不掉**，且 Metaspace 完全看不出来（类没多、MU 平）。
对策是请求收尾时按 env 摘键：`ModuleCache.forgetEnvironment()` 遍历本请求用过的模块的
`getClasses()+getClosures()+getGenerators()`，在 `synchronized(props)` 里 `remove(env)`，
统计行随之多一个 `purged=`。所以**"按 env 复位"不等于"按 env 释放"**——加了缓存不等于可以不管生命周期。


## 构建与运行

```bash
./build.sh          # javac --release 17 → target/classes（classpath = engine/out + lib/ 的 ASM/GSON，离散 jar 不打 fat-jar）
./run.sh --docroot /usr/share/nginx/fcgi-demo   # 默认 127.0.0.1:9100，docroot 可给多个（围栏是并集）
```

`ENGINE=` / `LIB=` / `JPHP_SRC=` 三个环境变量可整体挪位置，脚本内部一律按仓库根解析，不写死安装路径。
docroot 用 `/usr/share/nginx/…` 不是讲究：SELinux 下把 docroot 放在家目录里，php-fpm 会报
`Primary script unknown`（宿主同样受策略约束），放系统目录最省事。

启动日志即自检：

```
[host] engine=jphp/1.0.3 extensions=11 likePhp=7.1.99 core=1.0.3 cache=validate=all purge=on maxModules=4096 rotateRequests=20000 gen=1 modules=0
[host] listening 127.0.0.1:9100 docroots=[…] max-conns=8 max-requests=500 idle-timeout=60000ms
```

第一行的 `cache=…` 是缓存自检：`off` 时这里就是 `cache=off`，`gen`/`modules` 给出当前代次规模；
`purge=on` 表示 F8 的摘键已挂上（反射拿得到 `ClassEntity.__initProps`），
若显示 `purge=unavailable` 说明引擎换了字段名、每请求对象会被钉住，必须停下来修（不静默降级）。

**重启一律 `kill -9`**：SIGTERM 之后端口未必及时释放，且 pidfile 记的常是包装进程，会留下"看起来重启了其实没换"的假象。

```bash
kill -9 $(pgrep -f '[o]rg.develnext.jphp.fcgi.Main'); sleep 1
setsid nohup ./run.sh --docroot /usr/share/nginx/fcgi-demo > /tmp/host.log 2>&1 &
```

（`pkill -f 'org.develnext…'` 会匹配到发起命令的 shell 自身，故用 `[o]rg` 括号技巧。）

改过 `.php` 却看不到效果时，先按这个顺序排除缓存：看 `[cache]` 日志有没有 `invalidate`；
`--cache-validate=none/entry` 下改动本来就不该被看见（§8.3）；要立刻干净就
`--module-cache=off` 起一份对照实例，或等一次整代轮换。

## 测试

| 脚本 | 层 | 说明 |
|---|---|---|
| `test/capgate.sh` | 前置闸门 | 递归从 `demo/**/*.php` 抽函数调用名（含 `inc/` 链），剔除语料自备函数，比对 JPHP 458 函数清单 + 宿主兼容层。**语料越界就先修语料，否则差分失败原因无法归因**。判定用 bash 关联数组而不是 `printf … \| grep -q`：后者在 `set -o pipefail` 下会因 `grep -q` 早退触发 SIGPIPE，把明明在名单里的函数随机判成缺函数（spec §8.10 F9） |
| `test/fcgi-client.cjs` | 工具 | 裸 FastCGI 客户端：一条请求进、帧序列出。`--sock`（基线，需 root）或 `--host/--port`（宿主），`--normalize` 打开掩蔽，`--dump` 存原始字节 |
| `test/fcgi-soak.cjs` | 工具 | 压测驱动：复用 keepalive 连接串行打 N 个请求（`--n`、`--conns`），只关心"有没有按请求回 END"，供 TC-87 采内存曲线 |
| `test/diff-against-fpm.sh` | 记录层 | 16 用例，逐帧比类型/顺序/分片数/appStatus + CGI 流正文（含 `inc.php` 的 include 链） |
| `test/diff-against-fpm-http.sh` | HTTP 层 | 21 用例走 nginx（`:8102`→fpm、`:8103`→宿主，两块除 upstream 外逐行相同），含 `inc` 与 `inc-warm` 两次命中 |
| `test/module-cache-check.sh` | 缓存行为 | 自起 9101(`validate=all`)/9102(`validate=none`)/9103(`cache off`) 三个实例跑 TC-82/82b/83/84/84b/84c/85/86/86b/88：按请求隔离、冷暖耗时、include 链失效与选择性摘键、`none` 钉死、off/on 逐字节一致、40 路并发一致 |
| `test/module-cache-soak.sh` | 缓存资源 | TC-87 + TC-89：A 段打长驻实例测稳态，B 段自起 `--cache-rotate-requests` 小的实例验整代轮换后旧类可回收；采 `jstat -gc`(MU)/`jstat -class`/`jmap -histo:live`。B 段末断连 + `jcmd GC.run`×2 后对 `CgiEnvironment`/`ModuleCache$CachedScope`/`RuntimeClassLoader` 存活数**带断言**（阈值 `ENV_MAX`，缺省 16），超了就非零退出。两个读数坑：宿主类要按实际子类名匹配（父类全名恒为 0）；JDK 9+ 的直方图会给模块类名追加 ` (java.base@…)`，所以 `java.util.*` 的模式不能以 `$` 收尾 |
| `test/fpm-gate-cases.md` | 取证 | 闸门真值表：12 个 `SCRIPT_FILENAME` 形状的实测结果与派生项 |
| `test/nginx-http-diff.conf` | 环境 | 上面 HTTP 差分的 nginx 配置，装法见文件头注释 |

跑差分与缓存验收：

```bash
SUDO_PASS=你的口令 bash test/diff-against-fpm.sh        # fpm socket 的 ACL 需要 root
bash test/diff-against-fpm-http.sh
bash test/module-cache-check.sh          # 自己起/收 9101–9103，不碰 9100
ROUNDS=4 PER=1000 bash test/module-cache-soak.sh   # A 段需要 9100 在跑
```


## 掩蔽了哪些字段（以及为什么这不算作弊）

`Date`、`X-Powered-By`、脚本打印的 `php=<PHP_VERSION>`、docroot 路径、`USER`/`HOME` 的值、
`SERVER_PORT`/`REMOTE_PORT`、`REQUEST_TIME(_FLOAT)` 的数值（**类型词 `integer`/`double` 保留比对**）。
每一条都属"部署差异或墙上时钟"。审计手段：对若干用例跑一次**不掩蔽**的原始 diff，确认差异只剩这些行——
本轮三个用例（`server`/`badext`/`index`）的原始差正是如此。归一模式下不再输出帧的原始 `len=`/`total=`，
因为长度由含路径与版本串的内容决定，保留它只会造出假失败；帧的类型、顺序、分片个数、appStatus 仍逐帧比。

## 每请求成本（同机，取宿主日志的 `ms=`）

| 语料 | 说明 | 中位耗时 |
|---|---|---|
| `exit.php` | 几乎空脚本（单连接串行） | 0 ms（500 请求里 432 次为 0） |
| `server.php` | 打印全部 `$_SERVER` + 形状断言（单连接串行） | 2–3 ms |
| `_scale.php`（临时件，402 行 400 个函数） | 编译成本随源码规模线性增长的标尺 | 23–30 ms |
| 进程首个请求 | 运行时预热，非稳态 | 66 ms |
| HTTP 全链路吞吐 | nginx→宿主，串行 curl | 1000 请求 5.9 s ≈ 170 req/s |
| `inc.php`，`--module-cache=off` | 每请求重编译整条 include 链（4 连接并发，`test/fcgi-soak.cjs`） | 中位 19 ms，p90 36 ms；141–158 req/s |
| `inc.php`，缓存开（暖态） | 同语料同并发，代次命中 | **中位 0 ms（p90 0）**；7018–7101 req/s ≈ 0.14 ms/请求 |
| `inc.php`，缓存开（冷→暖，单连接） | `module-cache-check.sh` TC-83 | 70 ms → 2 ms |

冷编译路径（缓存关、`validate` 判定为过期、或 `entry`/`none` 之外的首见文件）仍然是
"文件即真源"：编译耗时按脚本规模叠加。缓存把暖态 include 链的编译成本抹掉，
代价只剩每路径一次 `stat` 加一次 `synchronized` 内的 COW harvest——上表的 0 ms 中位就是这么来的。
`Environment` 骨架本身的构造约 1 ms，所以 §spec §2.4 的 fork 预热补丁收益上限就是 1 ms/请求，已否决，P0 不动 `jphp/`。

## 内存模型（这是踩过的坑，别退回旧写法）

`new CompileScope(parent)` 在 `CompileScope.java:85` **共享** parent 的 `RuntimeClassLoader`，而该 loader 的
`internalClasses/internalModules/internalFunctions`（`RuntimeClassLoader.java:20-22`）是常驻表，
加上 `JvmCompiler.java:243` 生成的类名带随机 UUID——"每请求重编译 + 共享 loader"= 每次编译都往进程级 loader 上永久挂一批类。

实测对照（3000 请求，`jstat -gc` + `jcmd GC.class_histogram`）：

| | 共享 loader | 每请求独立 loader（当前） |
|---|---|---|
| Metaspace used | 25.8 → 30.5 → 38.3 MB（每千请求 +5~8 MB，Full GC 后不降） | 9.5–12.6 MB 平台期（四轮 ×1000 请求） |
| 存活 `CompileScope` | 1005 | 2 |
| 存活 `ModuleEntity` | 3202 | 1 |
| VmRSS | 427 → 647 MB | 约 217 MB |

所以 `JphpBackend.handle()` 里必须紧跟一句 `perRequest.setNativeClassLoader(baseLoader)`
（`CompileScope.java:266-267` 内部就是 `new RuntimeClassLoader(...)`）。线程数在 500 请求前后恒为 34，
说明"连接即线程"没有线程堆积。

缓存引入后这一条仍然成立，只是"每请求一个 loader"变成"每请求一个 loader、每代次一个 scope"：
`ModuleCache.newGeneration()` 给每代新建 scope + 换 loader，整代被换掉后它编译的类随代次一起变垃圾，
所以 `--cache-rotate-requests` 是 Metaspace 的第二个上界（第一个是 `--cache-max-modules`）。
B 段实测：4200 请求触发 3 次整代轮换后，断连 + `jcmd GC.run`×2 让 `unloaded` 从 3754 跳到 5407、
MU 从 17.8 MB 回落到 10.8 MB——旧代确实是被完整卸载的，不是"看起来没涨"。

`php.runtime.invoke.cache.*` 的外层行数只增不删（`CallCache.put` 只扩容，spec §8.1 F6），轮换治不了它。
实测量级比当初担心的小两个数量级：`inc.php` 稳态下 `[L…CallCache$Item;` 恒为 **11 实例 / 704 B**、
外层 `[[L…` 恒为 **8 实例 / 528 B**（行数组按 `env.id` 分格，暖态 `env.id` 不再新增，所以格子数钉在并发量级）。
所以这条曲线在 P0 里已经从"观察项"变成"有读数的验收项"。

F8 是这一节最贵的一课：**Metaspace 平不代表堆没漏**。缓存复用 `ClassEntity` 时，
`ClassEntity.__initProps`（强键 `Environment`）会把每请求的 env 整包钉住，
1200 请求后直方图上是 `CgiEnvironment=1197 / CachedScope=1197 / RuntimeClassLoader=1199 /
LinkedHashMap$Entry=1 325 506`、RSS 684 MB，而 MU 只有 1.4 MB、`loaded` 恒定——纯看 Metaspace 会判"没问题"。
摘键上线后同一口径变成 `5 / 5 / 7 / 8270 / 200 MB`（spec §8.9 的对照表）。
判据因此写在 `module-cache-soak.sh` 的 TC-89 里（存活对象计数 + 非零退出码），而不是写在"改完了"这件事上。


## 已知边界（属下一步的 PHP 兼容层，不在本层修）

- `strlen('é')`：fpm=2 字节，JPHP=1（字符串模型按码点）。影响所有按字节切的存量代码，是 L2 最重的一条。
- `PHP_VERSION`/`X-Powered-By` 是 7.1.99；存量代码里 `version_compare(PHP_VERSION, …)` 会走错分支。宿主**不伪造** 8.x。
- `sapi` 两侧都是 `fpm-fcgi`（刻意对齐，参与差分）。
- 无每请求看门狗（对应 fpm `request_terminate_timeout`）；`flush()` 不产生中间 STDOUT 帧；
  `UNKNOWN_ROLE`/`UNKNOWN_TYPE` 的处理与 fpm 有意分歧（宿主回 `UNKNOWN_TYPE`，fpm 直接断连）。
- `include`/`require` 链现在走模块缓存（spec §8）：暖态下被包含文件不再重编译。但**同一秒内改完又改回来
  可能看不见**（mtime 秒级粒度，opcache 同病；size 兜掉大部分），`entry`/`none` 模式更是明确不复查 include。
- 同请求 `require_once X; require X;` 且 X 声明了类/函数：fpm 8.5.12 实测 500 + 空响应体
  （`Cannot redeclare function …`），JPHP 冷编译路径不报错、照常跑完脚本体。宿主与 JPHP 冷路径保持一致
  （缓存开合必须同结果），这条差异属 L2 语义层，已按实测取证（spec §8.8 末）。
- `php://memory` 的 `ftell` 是宿主侧补偿出来的（核心 `MiscStream` 不回填 position，见 `RequestStream` 注释）。

## 清理本机差分环境

```bash
sudo rm -f /etc/nginx/conf.d/nginx-http-diff.conf && sudo systemctl reload nginx
sudo rm -rf /usr/share/nginx/fcgi-demo
kill -9 $(pgrep -f '[o]rg.develnext.jphp.fcgi.Main')
```
