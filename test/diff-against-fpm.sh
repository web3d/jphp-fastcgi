#!/usr/bin/env bash
# php-fpm（基线）vs JPHP 宿主 的逐用例差分：同一份请求，两个后端，比帧序列 + CGI 流。
#
# 为什么在 FCGI 记录层做差分而不是走 curl：nginx 会把 app_status、STDOUT 分片尺寸、
# FCGI_STDERR 全抹平，而这些恰恰是本轮取证定下来的契约（见 ../docs 里的 spec §2）。
# nginx 侧的 HTTP 差分是发布前的一道额外确认，不替代这里。
#
# 前置：
#   1) 宿主在跑： ../run.sh（默认 127.0.0.1:9100）
#   2) 语料已同步到 $FPM_DOCROOT（本脚本会试 sudo -n cp；失败就打印手工命令退出）
#   3) 先过 test/capgate.sh，否则失败原因可能是引擎缺函数
set -uo pipefail

HOST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FPM_SOCK="${FPM_SOCK:-/run/php-fpm/www.sock}"
FPM_DOCROOT="${FPM_DOCROOT:-/usr/share/nginx/fcgi-demo}"
HOST_PORT="${HOST_PORT:-9100}"
OUT="${OUT:-$HOST_DIR/test/frames}"
WAIT="${WAIT:-2500}"
CLI="$HOST_DIR/test/fcgi-client.cjs"
NODE_BIN="$(command -v node || echo /usr/bin/node)"

# 用例表：语料文件 | 客户端参数（两个后端拿到完全相同的 PARAMS/STDIN）
CASES=(
  "index.php|"
  "server.php|--qs a=1&b=2"
  "get.php|--qs 'name=z%20m&n=3&+=plus&arr[]=x&arr[]=y&empty='"
  # 键规范化四条实测规则的合相用例：NUL 截断（键截、值留）、前导空格删除、. 与空格换下划线、
  # []/=空键 与无 '=' 的 token
  "qkeys.php|--qs 'nul%00o=v1&v=1%002&%20%20k2=K2&.l=1&..k=2&d..e=3&k3%20=4&__auto=5&[x]=1&=nv&k2&%09t=9&normal=ok'"
  "post.php|--method POST --ct application/x-www-form-urlencoded --body 'k=2&j=1&arr[]=q'"
  "header.php|"
  "status404.php|"
  # Location：隐式 302 的 CGI 流（短语 Found）+ 302 之后 body 照发
  "loc.php|"
  "exit.php|"
  "fatal.php|"
  "ob.php|"
  "stream.php|--ct application/x-www-form-urlencoded --body 'hello=world'"
  "big.php|"
  # 模块缓存验收（spec §8.6 TC-81/82）：入口 require 三个文件，其中 inc/heavy.php 是 400 函数。
  # 输出里带类静态计数、函数 static 计数、常量、重复 include 次数——缓存复用若破坏按请求隔离，
  # 这一条会第一个红。
  "inc.php|"
  # 闸门两条：文件不存在 / 扩展名不在白名单（fpm 的响应体是它自己造的，不经过脚本）
  "nope.php|"
  "badext.txt|"
)

# 用例脚本自身之外的依赖（同步时要一起进 fpm docroot）
DEPS=("inc/lib.php" "inc/heavy.php" "inc/leaf.php")

mkdir -p "$OUT"
[ -S "$FPM_SOCK" ] || { echo "[diff] fpm socket 不存在：$FPM_SOCK" >&2; exit 2; }

# fpm 的 socket 默认只放行 listen.acl_users（本机是 apache,nginx），普通用户连不上。
# 基线侧因此可能需要 root：优先用已有 sudo 时间戳，其次吃 SUDO_PASS，都不行就明确要求。
FPM_RUN=()
if [ -r "$FPM_SOCK" ] && [ -w "$FPM_SOCK" ]; then
  :
elif [ -n "${SUDO_PASS:-}" ]; then
  FPM_RUN=(sudo -S -p '')
elif sudo -n true 2>/dev/null; then
  FPM_RUN=(sudo -n)
else
  echo "[diff] 当前用户读不了 $FPM_SOCK 的 ACL。二选一：" >&2
  echo "         sudo -v && bash $0" >&2
  echo "         SUDO_PASS=你的口令 bash $0" >&2
  exit 2
fi
fpm_call() {  # $@ = 传给 fcgi-client 的参数（不带 --script）
  # 用绝对路径起 node：sudo 的 secure_path 里通常没有用户的 PATH
  if [ ${#FPM_RUN[@]} -eq 0 ]; then
    "$NODE_BIN" "$CLI" "$@"
  elif [ -n "${SUDO_PASS:-}" ]; then
    printf '%s\n' "$SUDO_PASS" | "${FPM_RUN[@]}" "$NODE_BIN" "$CLI" "$@"
  else
    "${FPM_RUN[@]}" "$NODE_BIN" "$CLI" "$@"
  fi
}

# ---- 1. 同步语料（cp 留副本，不 mv；宿主的 docroot 始终是仓库里那份） ----
need_sync=0
for s in "${CASES[@]%%|*}" "${DEPS[@]}"; do
  [ -f "$HOST_DIR/demo/$s" ] || continue          # nope.php 是故意不存在的
  src="$HOST_DIR/demo/$s" dst="$FPM_DOCROOT/$s"
  [ -f "$dst" ] && cmp -s "$src" "$dst" || need_sync=1
done
if [ $need_sync -eq 1 ]; then
  # -r：inc/ 子目录（模块缓存链）也要跟着走
  if [ -n "${SUDO_PASS:-}" ]; then
    S=(sudo -S -p '')
    printf '%s\n' "$SUDO_PASS" | "${S[@]}" mkdir -p "$FPM_DOCROOT"
    printf '%s\n' "$SUDO_PASS" | "${S[@]}" cp -rf "$HOST_DIR"/demo/. "$FPM_DOCROOT"/
    printf '%s\n' "$SUDO_PASS" | "${S[@]}" chmod -R a+rX "$FPM_DOCROOT"
  elif sudo -n true 2>/dev/null; then
    sudo -n mkdir -p "$FPM_DOCROOT"
    sudo -n cp -rf "$HOST_DIR"/demo/. "$FPM_DOCROOT"/
    sudo -n chmod -R a+rX "$FPM_DOCROOT"
  else
    echo "[diff] 语料和 $FPM_DOCROOT 不一致，且 sudo 需要口令。先手工执行：" >&2
    echo "         sudo mkdir -p $FPM_DOCROOT && sudo cp -rf $HOST_DIR/demo/. $FPM_DOCROOT/ && sudo chmod -R a+rX $FPM_DOCROOT" >&2
    echo "       或 SUDO_PASS=口令 bash $0（口令只走标准输入，不落盘）" >&2
    exit 2
  fi
fi

# ---- 2. 逐用例双向请求 + diff ----
pass=0; fail=0; failed=()
for c in "${CASES[@]}"; do
  s="${c%%|*}"; extra="${c#*|}"
  name="${s%.php}"; name="${name%.txt}"
  # 用 eval 展开带引号的参数（用例表里的引号是给 --qs/--body 的空格和 & 用的）
  eval "set -- $extra"
  fpm_call --sock "$FPM_SOCK" --script "$FPM_DOCROOT/$s" --normalize --wait "$WAIT" "$@" \
    > "$OUT/$name.fpm" 2>&1
  "$NODE_BIN" "$CLI" --port "$HOST_PORT" --script "$HOST_DIR/demo/$s" --normalize --wait "$WAIT" "$@" \
    > "$OUT/$name.host" 2>&1
  if diff -q "$OUT/$name.fpm" "$OUT/$name.host" >/dev/null; then
    pass=$((pass+1)); printf '  ✓ %-12s\n' "$name"
  else
    fail=$((fail+1)); failed+=("$name")
    printf '  ✗ %-12s  diff %s\n' "$name" "$OUT/$name.diff"
    diff -u "$OUT/$name.fpm" "$OUT/$name.host" > "$OUT/$name.diff"
  fi
done

echo
echo "[diff] pass=$pass fail=$fail total=${#CASES[@]}   （明细在 $OUT/）"
[ $fail -eq 0 ] || { echo "[diff] 失败用例：${failed[*]}"; exit 1; }
