# php-fpm 8.5.12 安全闸门真值表（本机直连 unix socket 实测）

宿主侧 `CgiEnv.prepare()` 的判序完全按这张表实现；表里每一行都是**发过裸帧请求、看过响应字节**才写下的，
不是照抄 fpm 文档。复现命令在每组的"取证"列，`node` 必须 root 跑
（`/run/php-fpm/www.sock` 是 `srw-rw---- root:root` + `listen.acl_users = apache,nginx`）：

```
printf '你的口令\n' | sudo -S -p '' node test/fcgi-client.cjs \
    --sock /run/php-fpm/www.sock --script <SCRIPT_FILENAME> --docroot /usr/share/nginx/fcgi-demo
```

## 1. 拒绝分支的字节

| 条件 | fpm 的 FCGI_STDERR | fpm 的 STDOUT |
|---|---|---|
| 脚本不存在 / 不是可读普通文件 | `Primary script unknown`（无换行） | `Status: 404 Not Found` + `X-Powered-By` + `Content-type: text/html; charset=UTF-8` + 空行 + `File not found.\n` |
| 脚本存在但扩展名不在 `security.limit_extensions` | `Access to the script '<原始 SCRIPT_FILENAME>' has been denied (see security.limit_extensions)` | 同上结构，`Status: 403 Forbidden` + `Access denied.\n` |

两条都以 `FCGI_END_REQUEST(appStatus=0)` 收尾，**只有闸门会走 FCGI_STDERR**：脚本自己写 `php://stderr`、
warning、fatal 全不进这条通道（实测见 `demo/stream.php` 与 `fatal.php`，它们的错误只进 fpm error_log）。

## 2. 判序（关键：存在性检查与扩展名检查谁先）

docroot 里有 `hello.php`（普通文件）、`bad.txt`（存在的非 php 文件）、`adir/`（存在的目录）。

| SCRIPT_FILENAME 尾部 | 结果 | 说明 |
|---|---|---|
| `nope.php` | 404 | 不存在，且 `.php` 在白名单里也没用 |
| `nope.txt` | 404 | 不存在 → **存在性先判** |
| `hello.PHP` | 404 | 大写扩展名不在白名单（fpm 按字面比较，不做大小写折叠）；本机文件系统区分大小写，所以先落在"不存在" |
| `.php` | 404 | 空文件名 |
| `adir/x.php` | 404 | 目录不存在该文件 |
| `adir`（存在的目录，无尾斜杠） | **403** | 存在 → 进扩展名闸门，`adir` 无 `.php` 后缀 → denied |
| `bad.txt`（存在的非 php 文件） | **403** | 同上 |
| `adir/`（目录 + 尾斜杠） | 404 | 见第 3 节 |
| docroot 本身 + 尾斜杠 | 404 | 同上 |
| `hello.php/`（存在的文件 + 尾斜杠） | **200** | 见第 3 节 |
| `hello.php/x/y` | 200 | 同上 |
| `hello.php/nothere` | 200 | 回溯只看前缀是不是普通文件 |

结论：**不带尾斜杠时先查存在性再查扩展名**（所以缺失的 `.txt` 是 404、存在的 `.txt` 是 403）；
**带尾斜杠时先做 PATH_INFO 前缀回溯**，回溯不到普通文件就直接 404，压根不走扩展名。

## 3. `fix_pathinfo` 的派生项（尾斜杠/路径信息场景）

对 `SCRIPT_FILENAME=<docroot>/server.php/` 与 `<docroot>/server.php/foo/bar` 两组实测：

| 键 | 值 |
|---|---|
| `PATH_INFO` | **不存在** —— fpm 不自造它；只有客户端显式在 PARAMS 里发 `PATH_INFO=/x/y` 时 `$_SERVER` 才有这个键 |
| `ORIG_SCRIPT_FILENAME` | 客户端原始给的 `SCRIPT_FILENAME`（未回溯的整串） |
| `PATH_TRANSLATED` | 原始路径**削掉最后一段**：`D/x.php/foo/bar` → `D/x.php/foo`；`D/x.php/` → `D/x.php` |
| `PHP_SELF` | `SCRIPT_NAME` + `PATH_INFO`（`PATH_INFO` 缺席时就是 `SCRIPT_NAME`） |
| `$_SERVER` 键数 | 33（比常规 GET 的 31 多出上面两个派生项） |

## 4. 目录围栏（宿主自加，fpm 默认没有）

fpm 靠 nginx 挡 `SCRIPT_FILENAME`，宿主直连时必须自己兜住：`CgiEnv` 在扩展名闸门之后额外要求
"规范化真实路径落在 `--docroot` 之内"（`toRealPath` 解符号链接，防 `../` 与软链逃逸）。
这条是**有意与 fpm 分歧**——不分歧就成了任意文件读。差分两侧因此都使用同一个 docroot 下的路径。

## 5. 归入 HTTP 层的差异

`/badext.txt` 这类非 `.php` 请求在 `location ~ \.php$` 之后由 `try_files` 静态处理，压根不到后端；
所以闸门的两条只在"路径以 `.php` 结尾"时才可能被真实流量触发（`nope.php`、`adir/x.php` 两条在
`test/diff-against-fpm-http.sh` 里就是走这个形状验的）。
