#!/usr/bin/env bash
# 重新生成 test/jphp-functions.txt（capgate 的能力清单）。
#
# 这份清单不是照文档抄的，是**遍历引擎注册表**测出来的：CompileScope 装上
# zend/json/SPL 扩展后，getFunctionMap() 的键就是这台机器上真正可调用的函数全集。
# 引擎换了版本（或补了 L2 的函数）就必须重跑一次，否则 capgate 会拿旧清单误拦新语料。
#
# 用法：./scripts/dump-inventory.sh      # 产物覆盖 test/jphp-functions.txt
set -euo pipefail

REPO="$(cd "$(dirname "$0")" && pwd)"
ENGINE="${ENGINE:-$REPO/engine/out}"
LIB="${LIB:-$REPO/lib}"
ASM="$(ls "$LIB"/asm*.jar | tr '\n' ':')"
GSON="$LIB/gson-2.9.1.jar"
OUT="${OUT:-$REPO/engine/out}"

[ -d "$OUT/php/runtime" ] || { echo "[inv] 先 ./scripts/build-engine.sh" >&2; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
javac -nowarn -proc:none -cp "$OUT:$ASM:$GSON" -d "$WORK" "$REPO/scripts/DumpInventory3.java"
java --add-opens java.base/java.lang=ALL-UNNAMED \
     -cp "$WORK:$OUT:$ASM:$GSON" DumpInventory3 "$WORK/inv"
mv "$WORK/inv.functions.txt" "$REPO/test/jphp-functions.txt"
echo "[inv] -> $REPO/test/jphp-functions.txt ($(wc -l < "$REPO/test/jphp-functions.txt") 个函数)"
echo "[inv] 同时生成的 inv.classes.txt 不入库：实测只有 4 条（类是按需注册的，注册表里没有全量），"
echo "[inv] 拿它当『类清单』会得出错误结论。"
