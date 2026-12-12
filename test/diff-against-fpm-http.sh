#!/usr/bin/env bash
# HTTP 层差分（spec §6 第 6 步，主验收路径）：nginx :8102→php-fpm 与 :8103→JVM 宿主，
# 两个 server 块除 fastcgi_pass 目标外逐行相同（见 test/nginx-http-diff.conf），
# 因此这里看到的任何响应差都只能来自后端。
#
# 与 test/diff-against-fpm.sh 的分工：那条走裸 FastCGI，比的是记录层（帧类型/分片/appStatus/STDERR）；
# 这条走 nginx，比的是被 nginx 改写之后的东西：状态行、Content-Type 推断、Header 合并与替换、
# chunked 与 Content-Length 的选择、状态码兜底。
# 附带的好处：两侧 docroot 相同（都是 /usr/share/nginx/fcgi-demo），路径差自然消失，掩蔽项比裸帧少。
#
# 前置：
#   1) 宿主把 fpm 的 docroot 也放进围栏：./run.sh --docroot /usr/share/nginx/fcgi-demo
#   2) nginx 装了差分块：sudo cp test/nginx-http-diff.conf /etc/nginx/conf.d/ \
#        && sudo nginx -t && sudo systemctl reload nginx
#   3) 语料已同步（test/diff-against-fpm.sh 会做，或手工 sudo cp -f demo/* /usr/share/nginx/fcgi-demo/）
set -uo pipefail

HOST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FPM_PORT="${FPM_PORT:-8102}"
HOST_HTTP_PORT="${HOST_HTTP_PORT:-8103}"
VHOST="${VHOST:-diff.local}"
OUT="${OUT:-$HOST_DIR/test/http-frames}"

QKEYS='nul%00o=v1&v=1%002&%20%20k2=K2&.l=1&..k=2&d..e=3&k3%20=4&__auto=5&[x]=1&=nv&k2&%09t=9&normal=ok'
GETQ='?name=z%20m&n=3&+=plus&arr[]=x&arr[]=y&empty='
POSTBODY='k=2&j=1&arr[]=q'

# 用例表：标签 | 方法 | 路径+query | body（空表示不带 --data）
CASES=(
  "index|GET|index.php|"
  "docroot-index|GET|/|"
  "server|GET|server.php?a=1&b=2|"
  "get|GET|get.php$GETQ|"
  "qkeys|GET|qkeys.php?$QKEYS|"
  "post|POST|post.php|$POSTBODY"
  "header|GET|header.php|"
  "status404|GET|status404.php|"
  "exit|GET|exit.php|"
  "fatal|GET|fatal.php|"
  "ob|GET|ob.php|"
  "stream|POST|stream.php|hello=world"
  "big|GET|big.php|"
  "head-req|HEAD|index.php|"
  "query-only|GET|index.php?x=1&y=2|"
  # Location：隐式 302 与显式 301 各一条（nginx 会不会绝对化 Location 在这里见分晓）
  "loc|GET|loc.php|"
  "loc301|GET|loc.php?code=301|"
  # 闸门两条：\.php 命中 location ~ \.php$ 所以确实打到后端
  "nope|GET|nope.php|"
  "adir-xphp|GET|adir/x.php|"
  # 模块缓存（spec §8.6 TC-81/82/88）：第一条暖机、第二条必然命中代次缓存；
  # 两条都要求和 fpm 逐字节一致，缓存若把状态漏到下一个请求，第二条就先红
  "inc|GET|inc.php|"
  "inc-warm|GET|inc.php|"
)

mkdir -p "$OUT"
for p in "$FPM_PORT" "$HOST_HTTP_PORT"; do
  curl -sS -o /dev/null --max-time 5 "http://127.0.0.1:$p/index.php" 2>/dev/null \
    || { echo "[http-diff] 127.0.0.1:$p 不通。装 test/nginx-http-diff.conf 后 reload nginx" >&2; exit 2; }
done

# 掩蔽项，逐条都是"两侧必然不同且与后端 CGI 实现无关"：
#   Date            —— 两个请求相差毫秒
#   X-Powered-By    —— fpm 报 PHP/8.5.12，JPHP 自报 7.1.99（属 L2 决策，宿主不伪造）
#   php=x.y.z       —— 同上，脚本自己打印 PHP_VERSION 时的形态。**sapi= 不掩**，
#                      fpm-fcgi 两侧一致正是宿主伪装 SAPI 的对齐点
#   SERVER_PORT     —— nginx 按监听端口填（8102 vs 8103）
#   REMOTE_PORT     —— curl 每次的客户端临时端口
#   USER / HOME     —— fpm 取自 pool 环境（apache），宿主只能是 JVM 用户；键与位置仍参与 order= 比对
#   rt/rtf 与 t_digits —— 墙上时钟；**类型词保留**，integer/double 退化在这里会暴露
norm() {
  sed -E \
    -e 's/^Date: .*/Date: (masked)/' \
    -e 's/^X-Powered-By: .*/X-Powered-By: (masked)/' \
    -e 's/php=[0-9][0-9.]*/php=(version)/' \
    -e 's/^(SERVER_PORT|REMOTE_PORT|USER|HOME)(: |=).*/\1=(masked)/' \
    -e 's/^(rt|rtf)=[0-9.]+( integer| double)?$/\1=(time)\2/' \
    -e 's/^t_digits=[0-9/]+$/t_digits=(masked)/'
}

fetch() { # $1=port $2=method $3=path $4=body
  local port="$1" method="$2" path="$3" body="$4"
  # -g 关掉 curl 的 URL globbing，否则 arr[]=x 的方括号会被当成范围展开
  if [ "$method" = "HEAD" ]; then
    curl -sS -g -I --max-time 20 -H "Host: $VHOST" -H 'User-Agent: fcgi-diff' "http://127.0.0.1:$port/$path"
  elif [ -n "$body" ]; then
    curl -sS -g -i --max-time 20 -H "Host: $VHOST" -H 'User-Agent: fcgi-diff' \
      -H 'Content-Type: application/x-www-form-urlencoded' --data "$body" "http://127.0.0.1:$port/$path"
  else
    curl -sS -g -i --max-time 20 -H "Host: $VHOST" -H 'User-Agent: fcgi-diff' "http://127.0.0.1:$port/$path"
  fi
}

pass=0; fail=0; failed=()
for c in "${CASES[@]}"; do
  IFS='|' read -r name method path body <<< "$c"
  fetch "$FPM_PORT" "$method" "$path" "$body" | norm > "$OUT/$name.fpm" 2>&1
  fetch "$HOST_HTTP_PORT" "$method" "$path" "$body" | norm > "$OUT/$name.host" 2>&1
  if diff -q "$OUT/$name.fpm" "$OUT/$name.host" >/dev/null; then
    pass=$((pass+1)); printf '  ✓ %-14s %s\n' "$name" "$path"
  else
    fail=$((fail+1)); failed+=("$name")
    printf '  ✗ %-14s %s  -> %s\n' "$name" "$path" "$OUT/$name.diff"
    diff -u "$OUT/$name.fpm" "$OUT/$name.host" > "$OUT/$name.diff"
  fi
done

echo
echo "[http-diff] pass=$pass fail=$fail total=${#CASES[@]}   （明细在 $OUT/）"
[ $fail -eq 0 ] || { echo "[http-diff] 失败用例：${failed[*]}"; exit 1; }
