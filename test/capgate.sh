#!/usr/bin/env bash
# 能力闸门：证明 demo 语料只用到了 JPHP 已存在的函数 + 宿主自带的那几个。
#
# 为什么要这么一道闸：差分的意义是"协议层对不对"，一旦语料里出现 JPHP 根本没有的函数，
# 失败原因就从"宿主写错报文"变成"引擎缺函数"，两类问题会互相掩盖。L2（标准库兼容层）
# 的决策范围正是这张缺口清单，所以它必须是显式测量出来的，而不是等差分跑挂了才发现。
#
# 清单来源：test/jphp-functions.txt —— 遍历 CompileScope 注册表得到的 458 个函数名
# （含 zend/json 兼容扩展），不是照着文档抄的。引擎换了版本就重跑 ./scripts/dump-inventory.sh。
set -uo pipefail

HOST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
INV="${INV:-$HOST_DIR/test/jphp-functions.txt}"
CORPUS="${1:-$HOST_DIR/demo}"
HOST_FUNCS="header http_response_code header_remove php_sapi_name"

# 语言构造 / 不是函数调用的标识符：grep 出来的 "xxx(" 里要剔掉这些
KEYWORDS='if|foreach|for|while|do|switch|case|return|echo|print|printf|list|array|isset|unset|empty|exit|die|include|include_once|require|require_once|function|fn|match|new|throw|clone|yield|and|or|xor|catch|declare|eval|static|use|try|endif|endforeach|endfor|endwhile|endswitch|declare'

if [ ! -f "$INV" ]; then
  echo "[capgate] 找不到函数清单：$INV" >&2
  echo "[capgate] 重新生成：./scripts/build-engine.sh && ./scripts/dump-inventory.sh（或把 INV= 指到已有清单）" >&2
  exit 2
fi

# 语料自己声明的函数（含 include 链上的 inc/*.php）不是"引擎缺函数"，要先从 used 里剔掉
declared=$(
  find "$CORPUS" -name '*.php' -exec cat {} + 2>/dev/null \
    | grep -ohP '(?<=\bfunction\s)[a-zA-Z_][a-zA-Z0-9_]*' \
    | tr 'A-Z' 'a-z' | sort -u
)

used=$(
  # 先把 `new Exception` 这类类名抹掉：它们后面跟着 ( 时会伪装成函数调用
  # 语料含子目录（inc/ 是模块缓存验收链，见 spec §8.6 TC-81），所以递归读而不是 demo/*.php
  find "$CORPUS" -name '*.php' -exec cat {} + 2>/dev/null \
    | sed -e 's/\bnew[[:space:]]\+[A-Za-z_][A-Za-z0-9_]*//g' \
    | grep -ohP '(?<![>$:\w-])[a-zA-Z_][a-zA-Z0-9_]*(?=\s*\()' \
    | sort -u \
    | grep -Ev "^($KEYWORDS)$"
)

# 判定用关联数组，不用 `printf … | grep -q`：spec §8.10 F9 —— 本脚本开了 `set -o pipefail`，
# `grep -q` 命中即关管道，`printf` 会被 SIGPIPE 打死（141），pipefail 把整条管道判成非零，
# 于是"名单里明明有"却随机漏跳（10 轮红 4 轮、每轮名字不同）。改成纯 bash 查找既消掉这个坑，
# 也省掉 430 次 grep 冷启动。
declare -A IN_DECLARED=()
for d in $declared; do IN_DECLARED["$d"]=1; done
declare -A IN_HOST=()
for h in $HOST_FUNCS; do IN_HOST["$h"]=1; done

missing=()
for f in $used; do
  lc="${f,,}"   # 注册表里的函数名一律小写；类名构造（__construct 之类）不算调用
  [ -n "${IN_DECLARED[$lc]:-}" ] && continue   # 语料自备
  [ -n "${IN_HOST[$lc]:-}" ] && continue
  grep -qxF "$lc" "$INV" || missing+=("$f")    # 单进程读文件，没有早退管道可假阴
done

echo "[capgate] corpus=$CORPUS  used=$(printf '%s\n' $used | wc -l)  inventory=$(wc -l < "$INV")"
echo "[capgate] used: $(printf '%s ' $used)"

if [ ${#missing[@]} -gt 0 ]; then
  echo
  echo "[capgate] ✗ 语料用到了清单里没有的函数（会被 diff 误判成宿主 bug）："
  printf '          %s\n' "${missing[@]}"
  exit 1
fi
echo "[capgate] ✓ 语料函数全部在 JPHP 清单或宿主兼容层内"
