#!/usr/bin/env bash
# 模块缓存的资源曲线验收（spec §8.6 TC-87）+ 每请求对象回收验收（§8.6 TC-89 / §8.9 F8）。
#
# 采三类外部可读的指标，对应 spec §8.5 承诺的口径：
#   1) Metaspace（jstat -gc 的 MU/MC）——缓存模块的字节码住在这里，逐轮线性爬就是设计错了；
#   2) Loaded/Unloaded class 数（jstat -class）——每代一个 ClassLoader，整代轮换后旧类必须能 unload；
#   3) jmap -histo:live 里 CallCache 外层 `Item;` 数组的 **bytes**——rows 只增不删（§8.1 F6），
#      外层数组永远只有 1 个实例，长度体现在字节数上（length×8），所以读 bytes 列不是 count 列。
#      每请求对象要按宿主的实际子类数：`fcgi.CgiEnvironment` / `fcgi.ModuleCache$CachedScope`
#      （F8 的教训：按父类 `php.runtime.env.Environment` 全名匹配恒为 0，会把整包钉死读成没漏），
#      外加 `java.util.LinkedHashMap$Entry` 总量当粗指标。TC-89 判在最后一轮断连 + 2×GC.run 之后。
#
# 两段：
#   A 段打长驻实例（默认 9100，rotate 缺省 20000，4×1000 打不满 → 只测稳态，不测轮换）；
#   B 段自起一个 rotate 很小（缺省 1200）的实例，4 轮必然跨过几次整代轮换，专门验旧代可回收。
#
# 用法：PORT=9100 ROUNDS=4 PER=1000 ENV_MAX=16 ./test/module-cache-soak.sh
# 前置：./build.sh 过；A 段的实例已在跑（本脚本不起它，免得动差分基线）。
set -uo pipefail

HOST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SOAK="$HOST_DIR/test/fcgi-soak.cjs"
NODE_BIN="$(command -v node || echo /usr/bin/node)"
DEMO="$HOST_DIR/demo"
PORT="${PORT:-9100}"
TARGET="${TARGET:-inc.php}"
ROUNDS="${ROUNDS:-4}"
PER="${PER:-1000}"
CONNS="${CONNS:-4}"
B_PORT="${B_PORT:-9104}"
ROTATE="${ROTATE:-1200}"
WORKDIR="${WORKDIR:-/tmp/jphp-soak}"
KEEP_BLOG="${KEEP_BLOG:-0}"   # 1 = 保留 B 段实例日志（默认删；histo 明细在 cleanup 前已打印需要时再看）
PIDS=()
STARTED_PID=""
# report() 每采一次就覆写这四个值，TC-89 读的是最后一次（断连 + 显式 full GC 之后）
LAST_ENV="" LAST_CSCOPE="" LAST_LOADER="" LAST_LH=""
FAILED=0
ENV_MAX="${ENV_MAX:-16}"   # 断连+GC 后每请求对象的存活上界：连接数 + 代次数 + 一点余量

cleanup() {
  for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null; done
  rm -rf "$WORKDIR"
}
trap cleanup EXIT

die() { echo "[soak] $*" >&2; exit 2; }

pid_of_port() {  # $1=port → 监听该端口的进程 pid（没有则空）
  ss -ltnp 2>/dev/null | grep -E "127\.0.0.1\]:$1([^0-9]|$)" \
    | sed -n 's/.*pid=\([0-9]*\).*/\1/p' | head -1
}

jcol() {  # $1=pid $2=-gc|-class $3=列名（表头驱动，JDK 列序会变）
  jstat "$2" "$1" 1000 1 2>/dev/null | awk -v c="$3" '
    NR==1 { for (i=1; i<=NF; i++) if ($i == c) n = i; if (!n) next; next }
    { print $n }'
}

hist() {  # $1=pid $2=输出文件；-histo:live 自带一次含类卸载的 full GC，正合验收
  # 类名以实测直方图为准（spec §8.6 TC-87）：CallCache 的 Item 声明在抽象基类上，
  # 所以行数组类型是 [Lphp.runtime.invoke.cache.CallCache$Item;，不是各子类的 $Item。
  # env/scope 必须按**宿主的实际子类**统计（spec §8.9 F8）：按父类全名等值匹配恒为 0，
  # 会把"每请求对象整包钉死"读成"没漏"。
  # JDK 模块类的直方图行末尾带 ` (java.base@25.0.4.1)`（JDK 9+ 的 jmap 行为），所以**只有**
  # java.* 那一条不能用 `$` 收尾锚定——按 `\$Entry$` 匹配会稳定得到 0，把"粗指标"读成假零。
  # 宿主/引擎类都在 unnamed module，没有后缀，继续用 `$` 收紧（免得 ModuleEntity 之类的
  # 前缀行串味）。
  jmap -histo:live "$1" 2>/dev/null | grep -E \
    'invoke\.cache\.CallCache\$Item;|invoke\.cache\.[A-Za-z]+CallCache$| php\.runtime\.reflection\.ModuleEntity$| php\.runtime\.env\.CompileScope$| fcgi\.CgiEnvironment$| fcgi\.ModuleCache\$CachedScope$| java\.util\.LinkedHashMap\$Entry([[:space:]]|$)| php\.runtime\.loader\.RuntimeClassLoader$' \
    > "$2" || true
}

hnum() {  # $1=histo 文件 $2=ERE $3=列（2=#instances 3=#bytes，$1 是 "序号:" 别拿）
  # 正则在 shell 层用 grep 匹配，不塞进 awk -v：-v 会先吃掉反斜杠，
  # "\[" 变 "[" 就成了未闭合的字符集（awk: invalid regexp: unbalanced [），首轮就是这么哑火的。
  local v
  v="$(grep -E -- "$2" "$1" 2>/dev/null | head -1 | awk -v c="$3" '{print $c}')"
  case "$v" in ''|*[!0-9]*) echo 0;; (*) echo "$v";; esac
}

report() {  # $1=标签 $2=pid → 顺带把 env/cscope/loader/lh 存进全局，供 TC-89 断言
  # 分两行声明：bash 在一条 local 里会先展开所有实参，"$tag" 那时还没赋值，set -u 下直接炸
  local tag="$1" pid="$2" mu mc loaded unloaded
  local f="$WORKDIR/$tag.histo"
  mu=$(jcol "$pid" -gc MU); mc=$(jcol "$pid" -gc MC)
  loaded=$(jcol "$pid" -class Loaded); unloaded=$(jcol "$pid" -class Unloaded)
  hist "$pid" "$f"
  LAST_ENV="$(hnum "$f" ' fcgi\.CgiEnvironment$' 2)"
  LAST_CSCOPE="$(hnum "$f" ' fcgi\.ModuleCache\$CachedScope$' 2)"
  LAST_LOADER="$(hnum "$f" ' php\.runtime\.loader\.RuntimeClassLoader$' 2)"
  LAST_LH="$(hnum "$f" ' java\.util\.LinkedHashMap\$Entry([[:space:]]|$)' 2)"
  printf '    %-12s MU=%-8s MC=%-8s loaded=%-6s unloaded=%-6s rows=%s/%sB outerArr=%s/%sB scope=%s genScope=%s module=%s loader=%s env=%s lhEntry=%s cc=%s\n' \
    "$tag" "${mu:-?}" "${mc:-?}" "${loaded:-?}" "${unloaded:-?}" \
    "$(hnum "$f" '\[Lphp\.runtime\.invoke\.cache\.CallCache\$Item;' 2)" \
    "$(hnum "$f" '\[Lphp\.runtime\.invoke\.cache\.CallCache\$Item;' 3)" \
    "$(hnum "$f" '\[\[Lphp\.runtime\.invoke\.cache\.CallCache\$Item;' 2)" \
    "$(hnum "$f" '\[\[Lphp\.runtime\.invoke\.cache\.CallCache\$Item;' 3)" \
    "$(hnum "$f" ' php\.runtime\.env\.CompileScope$' 2)" \
    "$LAST_CSCOPE" \
    "$(hnum "$f" ' php\.runtime\.reflection\.ModuleEntity$' 2)" \
    "$LAST_LOADER" "$LAST_ENV" "$LAST_LH" \
    "$(hnum "$f" 'invoke\.cache\.[A-Za-z]+CallCache$' 2)"
}

start_instance() {  # $1=port $2=log $3..=额外参数；结果放 STARTED_PID
  local port="$1" log="$2"; shift 2
  [ -z "$(pid_of_port "$port")" ] || die "端口 $port 已被 pid=$(pid_of_port "$port") 占用"
  # 不用命令替换取 pid：那会在子壳里跑，PIDS 追加不回父进程，收尾就杀不掉（孤儿实例的老坑）
  ( cd "$HOST_DIR" && LISTEN="127.0.0.1:$port" DOCROOT="$DEMO" nohup ./run.sh "$@" > "$log" 2>&1 & disown 2>/dev/null || true )
  local p=""
  for _ in $(seq 1 60); do
    if ( exec 3<>"/dev/tcp/127.0.0.1/$port" ) 2>/dev/null; then
      p="$(pid_of_port "$port")"; [ -n "$p" ] && break
    fi
    sleep 0.5
  done
  [ -n "$p" ] || die "端口 $port 的实例没起来，见 $log"
  grep -qa BindException "$log" && die "端口 $port 绑定失败（见 $log）"
  PIDS+=("$p")
  STARTED_PID="$p"
}

round() {  # $1=标签 $2=pid $3=port $4=per
  local tag="$1" pid="$2" port="$3" per="$4"
  printf '  %s\n' "$tag"
  "$NODE_BIN" "$SOAK" --port "$port" --script "$DEMO/$TARGET" --n "$per" --conns "$CONNS" \
    | sed 's/^/    /'
  report "$tag" "$pid"
}

mkdir -p "$WORKDIR"
[ -f "$DEMO/$TARGET" ] || die "语料不存在：$DEMO/$TARGET"
echo "[soak] target=$TARGET rounds=$ROUNDS per=$PER conns=$CONNS"

# ---- A 段：长驻实例（validate=all + 缺省 rotate，测稳态） ----
APID="$(pid_of_port "$PORT")"
if [ -n "$APID" ]; then
  ALOG="$(readlink "/proc/$APID/fd/1" 2>/dev/null || true)"
  echo "[soak] A 段：127.0.0.1:$PORT pid=$APID stdout=${ALOG:-?}"
  report "A.round0" "$APID"
  for r in $(seq 1 "$ROUNDS"); do
    round "A.round$r" "$APID" "$PORT" "$PER"
  done
  if [ -n "$ALOG" ] && [ -f "$ALOG" ]; then
    echo "[soak] A 段 [cache] 计数 harvest=$(grep -ac harvest "$ALOG") invalidate=$(grep -ac invalidate "$ALOG") rotate=$(grep -ac rotate "$ALOG") maxGen=$(grep -ao 'gen [0-9]*→' "$ALOG" | awk '{print $2}' | sort -n | tail -1)"
  fi
else
  echo "[soak] A 段跳过：127.0.0.1:$PORT 上没有实例"
fi

# ---- B 段：小轮换阈值实例（验"整代轮换后旧类可回收"） ----
# WORKDIR 会被 cleanup 连日志一起删掉，所以 B 段实例的日志写到 WORKDIR 外，收尾再采一次
BLOG="${BLOG:-/tmp/jphp-soak-b.log}"
: > "$BLOG"
echo "[soak] B 段：自起 127.0.0.1:$B_PORT --cache-rotate-requests $ROTATE（日志 $BLOG）"
start_instance "$B_PORT" "$BLOG" --cache-rotate-requests "$ROTATE"
BPID="$STARTED_PID"
"$NODE_BIN" "$SOAK" --port "$B_PORT" --script "$DEMO/$TARGET" --n 300 --conns 2 | sed 's/^/    warm /'
report "B.round0" "$BPID"
for r in $(seq 1 "$ROUNDS"); do
  round "B.round$r" "$BPID" "$B_PORT" "$PER"
done
# 采完最后一轮再触发一次显式 full GC：轮换后旧代的类必须能被卸载，Unloaded 才会跳
sleep 2   # 等 soak 客户端真断开（连接即线程，线程还活着时它压着的请求对象不算垃圾）
jcmd "$BPID" GC.run >/dev/null 2>&1
jcmd "$BPID" GC.run >/dev/null 2>&1
report "B.afterGC" "$BPID"

# ---- TC-89（spec §8.6 + §8.9 F8）：每请求对象必须随请求结束即垃圾 ----
# F8 的形态是"常驻代次里的 ClassEntity.__initProps 以 env 为强键"，Metaspace 完全看不出来
# （类没多、MU 平），只有断连 + full GC 后数存活 env 才抓得到。
if [ -n "$LAST_ENV" ] && [ "$LAST_ENV" -le "$ENV_MAX" ] \
   && [ "$LAST_CSCOPE" -le "$ENV_MAX" ] && [ "$LAST_LOADER" -le "$ENV_MAX" ]; then
  echo "[soak] TC-89 ✓ 断连 + 2×GC.run 后 env=$LAST_ENV cscope=$LAST_CSCOPE loader=$LAST_LOADER lhEntry=$LAST_LH（阈值 $ENV_MAX）"
else
  echo "[soak] TC-89 ✗ 每请求对象没回收：env=${LAST_ENV:-?} cscope=${LAST_CSCOPE:-?} loader=${LAST_LOADER:-?} lhEntry=${LAST_LH:-?}（阈值 $ENV_MAX）→ F8 复发，见 spec §8.9" >&2
  FAILED=1
fi
echo "[soak] B 段轮换日志尾部："
grep -a '^\[cache\]' "$BLOG" | tail -4 | sed 's/^/    /'
echo "[soak] B 段 gen 高水位=$(grep -ao 'gen [0-9]*→' "$BLOG" | awk '{print $2}' | sort -n | tail -1)  rotate 次数=$(grep -ac 'rotate:' "$BLOG")  统计行=$(grep -ac 'requests=' "$BLOG")  purged=$(grep -ao 'purged=[0-9]*' "$BLOG" | tail -1)"
[ "$KEEP_BLOG" = 1 ] || rm -f "$BLOG"

echo
echo "[soak] 判读：MU 与 rows 数组字节数逐轮应收敛而非线性爬；B 段 afterGC 的 unloaded 明显跳升"
echo "       （= 整代轮换后旧 loader 的类确实可回收）；genScope/module/loader 实例数钉在"
echo "       缓存规模或并发量级，而不是累计请求数——那才是每请求对象随请求结束即垃圾的证据。"
echo "       TC-89 的判据独立于 MU：每请求对象（env/cscope/loader）在断连 + full GC 后必须归零到 $ENV_MAX 以内。"
[ "$FAILED" = 0 ] || { echo "[soak] 有验收项失败（TC-89）" >&2; exit 1; }
