#!/usr/bin/env bash
# 模块缓存验收（spec §8.6 的 TC-82/83/84/85/86/88）。
#
# 全部断言打在**本脚本自己起的实例**上（9101/9102/9103），不碰差分用的 9100：
# 冷/暖、validate 模式、开关对照都需要"进程刚起来"这个前提，共用长驻实例会测不准。
#
# 前置：./build.sh 已跑过；JPHP 产物在 /tmp/jphp_port/out（run.sh 的默认 WORK）。
set -uo pipefail

HOST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CLI="$HOST_DIR/test/fcgi-client.cjs"
NODE_BIN="$(command -v node || echo /usr/bin/node)"
DEMO="$HOST_DIR/demo"
WORKDIR="${WORKDIR:-/tmp/jphp-cache-check}"
PASS=0; FAIL=0; FAILED=()
PIDS=()

ok() { PASS=$((PASS+1)); printf '  ✓ %s\n' "$1"; }
no() { FAIL=$((FAIL+1)); FAILED+=("$1"); printf '  ✗ %s — %s\n' "$1" "$2"; }

cleanup() {
  for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null; done
  rm -rf "$DEMO/_cachetest.php" "$DEMO/_cachetest_twice.php" "$DEMO/_cachetest" "$WORKDIR"
}
trap cleanup EXIT

pid_of_port() {  # $1=port → 监听该端口的进程 pid（没有则空）
  ss -ltnp 2>/dev/null | grep -E "127\.0\.0\.1\]:$1([^0-9]|$)" \
    | sed -n 's/.*pid=\([0-9]*\).*/\1/p' | head -1
}

# 端口占用者若是本脚本上一轮（被中断）留下的宿主实例，就地收掉；
# 否则一律退出——把测试实例起在别人的端口上，断言会打在错误的进程上（假失败/假通过都出现过）。
precheck() {
  local port p
  for port in 9101 9102 9103; do
    p="$(pid_of_port "$port")"
    [ -z "$p" ] && continue
    if ps -p "$p" -o args= 2>/dev/null | grep -q 'org.develnext.jphp.fcgi.Main'; then
      echo "[cache-check] 端口 $port 上是上一轮残留的宿主实例 pid=$p，先收掉"
      kill -9 "$p" 2>/dev/null; sleep 0.3
    else
      echo "[cache-check] 端口 $port 被非本测试进程占用（pid=$p），换 WORKDIR/端口再跑" >&2
      exit 2
    fi
  done
}

# run.sh 里是 exec java，所以 nohup 直接起就够；但 $! 经过 "cd && VAR=x nohup …" 这条
# 后台复合命令后拿到的是子壳 pid，杀它会漏掉真身，所以一律按端口反查 pid 记账。
start() {  # $1=port $2=log $3..=额外参数
  local port="$1" log="$2"; shift 2
  ( cd "$HOST_DIR" && LISTEN="127.0.0.1:$port" DOCROOT="$DEMO" nohup ./run.sh "$@" \
      > "$log" 2>&1 & echo $! > "$log.pid"; disown 2>/dev/null || true )
  # 就绪判定用 TCP 连接探测：ss 把本机监听渲染成 [::ffff:127.0.0.1]:9101，
  # 端口后面跟的是 ']' 不是空格，按 "127.0.0.1:$port " 去 grep 永远不命中。
  local p=""
  for _ in $(seq 1 60); do
    if ( exec 3<>"/dev/tcp/127.0.0.1/$port" ) 2>/dev/null; then
      p="$(pid_of_port "$port")"
      [ -n "$p" ] && break
    fi
    sleep 0.5
  done
  if [ -z "$p" ]; then
    echo "[cache-check] 端口 $port 没起来，见 $log" >&2
    head -8 "$log" >&2
    exit 2
  fi
  # 绑不上端口时进程会自己退出，但端口可能被同机另一个实例占着——探测仍会成功。
  # 所以还要看日志：出现 BindException 就是"连上了但不是我这个进程"，必须立刻停。
  if grep -qa 'BindException' "$log"; then
    echo "[cache-check] 端口 $port 被占，本实例绑定失败（日志有 BindException）" >&2
    exit 2
  fi
  PIDS+=("$p")
  echo "$p" > "$log.realpid"
}

req() {  # $1=port $2=语料相对路径 → 帧序列（含 STDOUT 段）
  "$NODE_BIN" "$CLI" --port "$1" --script "$DEMO/$2" 2>&1
}

mkdir -p "$WORKDIR"
precheck
rm -rf "$DEMO/_cachetest.php" "$DEMO/_cachetest_twice.php" "$DEMO/_cachetest"   # 上次中断的残留

# ---- 临时语料：入口 + 被 include 的文件（改后者验证 include 链失效） ----
cat > "$DEMO/_cachetest.php" <<'PHP'
<?php
require_once __DIR__ . '/_cachetest/part.php';
require __DIR__ . '/_cachetest/part.php';
echo 'tag=' . CT_TAG . ' cls=' . CtCounter::hit() . ' fn=' . ct_fn()
   . ' loaded=' . $GLOBALS['ct_loaded'] . "\n";
PHP
mkdir -p "$DEMO/_cachetest"
cat > "$DEMO/_cachetest/part.php" <<'PHP'
<?php
class CtCounter
{
    public static $n = 0;

    public static function hit()
    {
        self::$n = self::$n + 1;
        return self::$n;
    }
}

function ct_fn()
{
    static $k = 0;
    $k = $k + 1;
    return $k;
}

$GLOBALS['ct_loaded'] = isset($GLOBALS['ct_loaded']) ? $GLOBALS['ct_loaded'] + 1 : 1;

if (!defined('CT_TAG')) {
    define('CT_TAG', 'tag-A');
}
PHP
# part.php 被 require 两次（一次 once、一次不带 once）：脚本体必须跑两遍 → cls/fn/loaded 都到 2。
# 这一条同时钉住 F5：没有往每 env 的 ModuleManager 里预灌条目，否则第二次 require 会变空操作。
cat > "$DEMO/_cachetest_twice.php" <<'PHP'
<?php
require_once __DIR__ . '/_cachetest/part.php';
require_once __DIR__ . '/_cachetest/part.php';   // 同请求内第二次 once：不该再跑脚本体
echo 'tag=' . CT_TAG . ' cls=' . CtCounter::hit() . ' fn=' . ct_fn()
   . ' loaded=' . $GLOBALS['ct_loaded'] . "\n";
PHP

echo "[cache-check] 起实例（9101=validate:all  9102=validate:none  9103=cache off）"
start 9101 "$WORKDIR/h1.log"
start 9102 "$WORKDIR/h2.log" --cache-validate none
start 9103 "$WORKDIR/h3.log" --module-cache off

# 9102 必须在"改动发生之前"就把 part.php 编进代次，否则 TC-85 的首个请求是冷编译，
# 拿到新值属正常——那不叫 validate=none 失效，只是没缓存。首跑的假失败就在这。
prime=$(req 9102 _cachetest.php)
if printf '%s' "$prime" | grep -qa 'tag=tag-A'; then
  ok "TC-85 前置：validate=none 实例已预热到旧版（tag-A 入代次）"
else
  no "TC-85 前置：validate=none 实例预热" "预热就没拿到 tag-A：$(printf '%s' "$prime" | grep -a 'tag=' | head -1)"
fi

# ---- TC-82 按请求隔离：连打 5 次，帧序列逐字节相同 ----
ref=$(req 9101 _cachetest.php)
same=1
for _ in 1 2 3 4; do
  [ "$(req 9101 _cachetest.php)" = "$ref" ] || same=0
done
if [ $same -eq 1 ] && printf '%s' "$ref" | grep -qa 'tag=tag-A cls=1 fn=1 loaded=2'; then
  ok "TC-82 跨请求无状态漏（类静态/函数 static/define 每请求复位）"
else
  no "TC-82 跨请求无状态漏" "响应抖动或计数没复位：$(printf '%s' "$ref" | grep -a 'tag=' | head -1)"
fi

# ---- TC-82b 同请求内 once+普通 require 跑两遍 loaded=2；两次 once 只跑一遍 loaded=1 ----
twice=$(req 9101 _cachetest_twice.php)
if printf '%s' "$twice" | grep -qa 'cls=1 fn=1 loaded=1'; then
  ok "TC-82b 同请求内两次 require_once 只跑一遍脚本体、跨请求又照跑"
else
  no "TC-82b 同请求两次 require_once" "$(printf '%s' "$twice" | grep -a 'tag=' | head -1)"
fi

# ---- TC-83 冷/暖耗时（同实例同脚本，从宿主日志取 ms） ----
cold=$(grep -a 'script=_cachetest.php' "$WORKDIR/h1.log" | head -1 | sed -n 's/.*ms=\([0-9]*\).*/\1/p')
warmv=$(grep -a 'script=_cachetest.php' "$WORKDIR/h1.log" | tail -1 | sed -n 's/.*ms=\([0-9]*\).*/\1/p')
if [ -n "$cold" ] && [ -n "$warmv" ] && [ "$warmv" -le 5 ] && [ "$warmv" -le "$cold" ]; then
  ok "TC-83 缓存命中降本（冷 ${cold}ms → 暖 ${warmv}ms）"
else
  no "TC-83 缓存命中降本" "冷 ${cold:-?}ms / 暖 ${warmv:-?}ms（判据：暖 ≤5ms 且 ≤ 冷）"
fi

# ---- TC-84 validate=all：改被 include 的文件，下一请求就看见 ----
sed -i "s/'tag-A'/'tag-B'/" "$DEMO/_cachetest/part.php"
sleep 1.1                      # mtime 秒级粒度，等一秒再看（opcache 同病，spec §8.3 已记）
after=$(req 9101 _cachetest.php)
if printf '%s' "$after" | grep -qa 'tag=tag-B'; then
  ok "TC-84 validate=all：include 链上的改动下一请求生效"
else
  no "TC-84 validate=all" "改文件后仍是旧值：$(printf '%s' "$after" | grep -a 'tag=' | head -1)"
fi
# 摘掉的只是变的那个条目，其余仍在代次里
if grep -aq 'invalidate(1)' "$WORKDIR/h1.log"; then
  ok "TC-84b 选择性失效（日志出现 invalidate(1) 而不是整代清空）"
else
  no "TC-84b 选择性失效" "$(grep -a '^\[cache\]' "$WORKDIR/h1.log" | tail -2 | tr '\n' ' ')"
fi

# ---- TC-85 validate=none：同一次改动，另一个实例必须看不见 ----
after_none=$(req 9102 _cachetest.php)
if printf '%s' "$after_none" | grep -qa 'tag=tag-A'; then
  ok "TC-85 validate=none：不 stat 就按代次钉死（反证校验确实在起作用）"
else
  no "TC-85 validate=none" "不该看见新值：$(printf '%s' "$after_none" | grep -a 'tag=' | head -1)"
fi
sed -i "s/'tag-B'/'tag-A'/" "$DEMO/_cachetest/part.php"
sleep 1.1
back=$(req 9101 _cachetest.php)
if [ "$back" = "$ref" ]; then
  ok "TC-84c 改回去也立刻回到旧字节码"
else
  no "TC-84c 改回去也立刻回到旧字节码" "响应未复原"
fi

# ---- TC-86 --module-cache=off：与开缓存的实例逐字节一致 ----
off=$(req 9103 _cachetest.php)
if [ "$off" = "$back" ]; then
  ok "TC-86 off/on 两形态响应逐字节一致"
else
  no "TC-86 off/on 两形态响应逐字节一致" "off: $(printf '%s' "$off" | grep -a 'tag=' | head -1)"
fi
if grep -aq 'cache=off' "$WORKDIR/h3.log"; then
  ok "TC-86b 启动日志如实报出 cache=off"
else
  no "TC-86b 启动日志如实报出 cache=off" "$(head -1 "$WORKDIR/h3.log")"
fi

# ---- TC-88 并发正确性：8 路 × 5 次，全部逐字节一致 ----
for w in 1 2 3 4 5 6 7 8; do
  ( for i in 1 2 3 4 5; do
      "$NODE_BIN" "$CLI" --port 9101 --script "$DEMO/inc.php" > "$WORKDIR/c$w.$i" 2>&1
    done ) &
done
wait
base=$(cat "$WORKDIR/c1.1")
diffcnt=0
for f in "$WORKDIR"/c*; do
  [ "$(cat "$f")" = "$base" ] || diffcnt=$((diffcnt+1))
done
if [ "$diffcnt" -eq 0 ] && printf '%s' "$base" | grep -qa 'hits=1,2,3'; then
  ok "TC-88 8×5=40 并发请求（COW 无锁读 + harvest 写锁）响应全同"
else
  no "TC-88 并发请求响应全同" "$diffcnt 个样本与首样本不同"
fi

echo
echo "[cache-check] pass=$PASS fail=$FAIL"
[ $FAIL -eq 0 ] || { echo "[cache-check] 失败项：${FAILED[*]}"; exit 1; }
