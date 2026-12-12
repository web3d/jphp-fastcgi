#!/usr/bin/env bash
# 编译 FastCGI 宿主（20 个源文件 → target/classes）。
#
# 依赖是**离散 classpath**，不打 fat-jar：宿主类在前、引擎产物在后，
# 顺序反了会让引擎里的同名类顶掉宿主的（见 run.sh 同款注释）。
#
# 前置：./scripts/build-engine.sh 先把 JPHP 编到 $ENGINE。
set -euo pipefail

REPO="$(cd "$(dirname "$0")" && pwd)"
ENGINE="${ENGINE:-$REPO/engine/out}"
LIB="${LIB:-$REPO/lib}"
ASM="$(ls "$LIB"/asm*.jar | tr '\n' ':')"
GSON="$LIB/gson-2.9.1.jar"
OUT="$REPO/target/classes"

if [ ! -d "$ENGINE/php/runtime" ]; then
  echo "[build] 缺少引擎产物 $ENGINE/php/runtime" >&2
  echo "[build] 先跑：JPHP_SRC=/path/to/jphp ./scripts/build-engine.sh" >&2
  exit 1
fi
for j in asm-7.3.1.jar gson-2.9.1.jar; do
  [ -f "$LIB/$j" ] || { echo "[build] 缺 $LIB/$j" >&2; exit 1; }
done

SRCS="$(mktemp)"
trap 'rm -f "$SRCS"' EXIT
rm -rf "$REPO/target"
mkdir -p "$OUT"
find "$REPO/src/main/java" -name '*.java' > "$SRCS"
javac -nowarn -proc:none --release 17 -encoding UTF-8 \
      -cp "$ENGINE:$ASM:$GSON" -d "$OUT" @"$SRCS"
echo "OK -> $OUT ($(wc -l < "$SRCS") files)"
