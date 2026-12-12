#!/usr/bin/env bash
# 启动宿主。默认 127.0.0.1:9100，docroot 指向本仓库的 demo 语料。
#
# 额外参数原样透给 Main，例如：
#   ./run.sh --module-cache off --listen 127.0.0.1:9103
#   DOCROOT=/var/www/html LISTEN=127.0.0.1:9000 ./run.sh --cache-validate=all
#
# 重启一律 kill -9：SIGTERM 之后端口未必及时释放（README「构建与运行」有整段说明）。
set -euo pipefail

REPO="$(cd "$(dirname "$0")" && pwd)"
ENGINE="${ENGINE:-$REPO/engine/out}"
LIB="${LIB:-$REPO/lib}"
ASM="$(ls "$LIB"/asm*.jar | tr '\n' ':')"
GSON="$LIB/gson-2.9.1.jar"
OUT="$REPO/target/classes"

[ -d "$OUT/org/develnext/jphp/fcgi" ] || { echo "[run] 先 ./build.sh" >&2; exit 1; }
[ -d "$ENGINE/php/runtime" ] || { echo "[run] 先 ./scripts/build-engine.sh" >&2; exit 1; }

# classpath 顺序有讲究：宿主自己的类在前，避免和引擎产物里的同名类互相顶掉
exec java --add-opens java.base/java.lang=ALL-UNNAMED \
     -cp "$OUT:$ENGINE:$ASM:$GSON" \
     org.develnext.jphp.fcgi.Main \
     --listen "${LISTEN:-127.0.0.1:9100}" \
     --docroot "${DOCROOT:-$REPO/demo}" \
     "$@"
