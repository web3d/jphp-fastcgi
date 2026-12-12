# Spec：把 FastCGI 宿主抽成独立仓库 `jphp-fastcgi`

- 日期：2026-12-12
- 触发指令原文：「把 fastcgi 适配这一块整理成一个独立模块，单独初始化仓库，并在我的 github 上同步创建对应的仓库然后 push」
- 前置：模块缓存 P0 已收口（见 [task-jvm-fastcgi-jphp-host_20261211180938.md](./task-jvm-fastcgi-jphp-host_20261211180938.md) §8.11）
- 目标仓库：`github.com/web3d/jphp-fastcgi`（public）

## 1. 边界：什么进、什么不进

```mermaid
flowchart LR
  subgraph 本仓库
    H["src/ 宿主（帧状态机 + CGI 装配 + 模块缓存 + php:// 接管）"]
    T["test/ 差分与验收脚本 + 引擎函数清单"]
    D["demo/ 语料"]
    S["scripts/build-engine.sh / dump-inventory.sh"]
    L["lib/ ASM×5 + gson（版本钉死）"]
    DOC["docs/ spec + 勘察报告"]
  end
  J["jphp 上游 checkout<br/>（含 port/jdk17-build）"] -->|scripts/build-engine.sh| E["engine/out<br/>（.gitignore，7 MB 产物）"]
  S --> E
  E -->|javac -cp / java -cp| H
```

进仓库的是**我们自己写的那一层**与其可复现条件：宿主源码、验收语料、测试脚本、能力清单、
构建脚本、第三方 jar、两份设计文档。不进的是编译产物（`engine/`、`target/`、`test/frames*/`）
和上游引擎源码（Apache-2.0，但整仓复制进来会让"我们的改动"和"上游"混成一团，且没法 `git fetch` 对比）。

判定依据：`jphp-src` 目录当初就按"`jphp/` 是上游 clone，工作树要保持干净"分的层
（spec §1.3），这次只是把那条边界变成仓库边界。

## 2. 依赖策略（三个选择及理由）

| 决策 | 选择 | 为什么不是另一个 |
|---|---|---|
| 引擎怎么来 | `scripts/build-engine.sh` 从 `$JPHP_SRC` 现编到 `engine/out`，**不入库** | 提交 7 MB / 1217 个 class 会把仓库变成二进制堆，且和上游版本无法对账 |
| jar 怎么来 | `lib/` 里入库（ASM 7.3.1 ×5 + gson 2.9.1，624 KB） | 只写"自己去 maven 下"会让第一次构建就失败；ASM 版本换 8/9 会撞 `Java 14+ 的 class 文件版本`问题，钉死比联网更值钱 |
| JDK17 补丁放哪 | 脚本内 `sed` + **断言验证**，对 `port/jdk17-build` 分支是幂等 no-op | 只写"请用我那个分支"别人就没法用 vanilla 上游；只写补丁不给断言，则 sed 静默失配会把失败推到几百秒后的 javac |

`--release 17` 锁的是编译目标（`jphp-runtime` 的 `IList/GapList` 等在 JDK 21+ 与
`List.reversed()` 冲突），运行期用 JDK 17/21/25 都行——本机实测跑在 25.0.4 上。

## 3. 发布前的清理项（public 仓库）

| 项 | 处理 |
|---|---|
| 本机绝对路径 | 两份文档共 10 处本机用户目录下的绝对路径改成仓库视角；`build.sh`/`run.sh` 里写死的仓库根路径改成按 `$(dirname $0)` 解析 |
| 私有语料名 | 勘察报告里的两个被扫项目目录名换成"语料 A/语料 B"，只保留文件数/函数数等统计口径 |
| 失效链接 | 指向未发布勘察目录（`spike-jvm-exec/*`）的相对链接改成纯文本并注明未发布 |
| 凭据 | 全仓 grep 过本机提权口令、token 前缀、用户名、主机名、公网 IP，无命中；差分脚本里的 `SUDO_PASS` 只是环境变量名，值不入库。本行自身也不得写出任何被检字面量 |
| 许可 | 补 Apache-2.0 `LICENSE`（随上游）+ `NOTICE`（列明引擎补丁与随仓 jar 的出处） |
| 误导件 | `test/jphp-classes.txt`（实测只有 4 条，类是按需注册的）不入库，`dump-inventory.sh` 里注明原因 |

## 4. 验收（改完必须自己跑一遍，不能只搬文件）

1. `./scripts/build-engine.sh` 从零产出 `engine/out`，且三条补丁断言通过；
2. `./build.sh` 编译 20 个宿主源文件通过；
3. `./run.sh` 起在新端口，`test/capgate.sh` 退出码 0；
4. `test/diff-against-fpm.sh` 指向新仓库实例：16/16（证"搬家没改行为"）；
5. `test/module-cache-check.sh`：pass=11 fail=0（脚本内部用 `$HOST_DIR/run.sh`，天然验证相对路径正确）；
6. `git ls-files` 里没有 `engine/`、`target/`、`test/frames*/`。

## 5. 不做的事

不改任何 `.java` 逻辑（搬家不是重构）；不合并 `jphp` 上游源码；不给宿主加 `package.json`/`pom.xml`
之类的构建体系（现有脚本链已验证，引入 gradle 反而撞上 §2 说的 JDK 版本问题）；
不把禅道格式套进提交信息（这是无 issue 跟踪的个人仓库，按描述式写）。
