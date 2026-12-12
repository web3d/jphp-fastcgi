#!/usr/bin/env bash
# 把 JPHP 编译成宿主能用的 classpath 形态（不产 fat-jar）。
#
# 为什么不用 gradle：上游 jphp 1.0.3 的构建脚本钉在 gradle 5.1.1 + JDK 8，
# 在 JDK 15+ 上根本跑不起来；这里绕开 gradle，直接 javac 四个模块（runtime/core/zend/json）。
#
# 关于补丁：上游 `port/jdk17-build` 分支已经把 JDK17 适配提交进去了，所以对推荐的那份
# checkout 来说，下面的 sed 是**幂等 no-op**；留着它们是为了让一份 vanilla 上游源码也能
# 直接编（那时它们才是真补丁）。补丁是否生效一律用断言验证，不靠 sed 的退出码。
# 补丁清单与来历见 NOTICE。
#
# 前置：JDK 17+；一份 jphp 源码 checkout。
#
# 用法：
#   JPHP_SRC=/path/to/jphp ./scripts/build-engine.sh
#   ENGINE=/tmp/jphp_port/out ./scripts/build-engine.sh    # 产物写到别处
set -uo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${JPHP_SRC:-$REPO/../jphp}"
ENGINE="${ENGINE:-$REPO/engine/out}"
WORK="${WORK:-$REPO/engine/work}"
LIB="${LIB:-$REPO/lib}"

[ -d "$SRC/jphp-runtime/src/php/runtime" ] || {
  echo "[engine] JPHP 源码不对：$SRC 下没有 jphp-runtime/src/php/runtime" >&2
  echo "[engine] 用 JPHP_SRC=/path/to/jphp 指定（上游 https://github.com/jphp-compiler/jphp 即可）" >&2
  exit 1
}
for j in asm-7.3.1.jar gson-2.9.1.jar; do
  [ -f "$LIB/$j" ] || { echo "[engine] 缺 $LIB/$j" >&2; exit 1; }
done
if [ -d "$SRC/.git" ]; then
  br="$(git -C "$SRC" rev-parse --abbrev-ref HEAD 2>/dev/null || echo '?')"
  if [ "$br" != "port/jdk17-build" ]; then
    echo "[engine] 提示：$SRC 在 $br 分支。本脚本自带 JDK17 适配，但那条路径没有经过"
    echo "[engine]       port/jdk17-build 的同机差分验证，出问题先回到该分支复现。"
  fi
fi

ASM="$(ls "$LIB"/asm*.jar | tr '\n' ':')"
GSON="$LIB/gson-2.9.1.jar"

rm -rf "$WORK/src" "$ENGINE"
mkdir -p "$WORK/src" "$ENGINE"
cp -r "$SRC/jphp-runtime/src" "$WORK/src/runtime"
cp -r "$SRC/jphp-core/src" "$WORK/src/core"

# 补丁 1：CallCompiler 里一个未使用的 JDK 内部 BCEL import（JDK 9+ 不可见）
sed -i '/com\.sun\.org\.apache\.bcel\.internal\.generic\.INVOKESTATIC/d' \
  "$WORK/src/core/org/develnext/jphp/core/compiler/jvm/statement/expr/value/CallCompiler.java"
# 补丁 2/3：yield 在 Java 14+ 是受限标识符
sed -i 's/return yield(env, trace, Memory\.NULL);/return this.yield(env, trace, Memory.NULL);/' \
  "$WORK/src/runtime/php/runtime/lang/Generator.java"
sed -i 's/return yield(null);/return this.yield(null);/' \
  "$WORK/src/runtime/php/runtime/util/generator/Generator.java"
# 补丁要**验证**，不能只 sed 了事：原文一旦变了，sed 是静默 no-op，
# 失败点会漂到几百秒后的 javac 报错，看不出是没打上补丁。
assert_patched() {  # $1=文件 $2=不该再出现的串 $3=补丁名
  if grep -qF -- "$2" "$1"; then
    echo "[engine] ✗ 补丁 $3 没生效：$1 里仍有 '$2'" >&2
    echo "[engine]   源码与本项目适配的行号/文本不一致，请核对后再编（别改回硬跳过）" >&2
    exit 1
  fi
}
assert_patched "$WORK/src/core/org/develnext/jphp/core/compiler/jvm/statement/expr/value/CallCompiler.java" \
  'com.sun.org.apache.bcel' 'BCEL-import'
assert_patched "$WORK/src/runtime/php/runtime/lang/Generator.java" \
  'return yield(' 'yield-lang'
assert_patched "$WORK/src/runtime/php/runtime/util/generator/Generator.java" \
  'return yield(' 'yield-util'
# 补丁 4：Launcher 用了 sun.misc.Unsafe（CLI 启动器，宿主不加载它，直接排出编译清单）
find "$WORK/src/runtime" -name '*.java' > "$WORK/rt.txt"
find "$WORK/src/core" -name '*.java' ! -name 'Launcher.java' > "$WORK/core.txt"

echo "[engine] javac runtime ($(wc -l < "$WORK/rt.txt") files)"
javac -nowarn -proc:none --release 17 -d "$ENGINE" @"$WORK/rt.txt"
echo "[engine] javac core ($(wc -l < "$WORK/core.txt") files)"
javac -nowarn -proc:none --release 17 -cp "$ENGINE:$ASM" -d "$ENGINE" @"$WORK/core.txt"
cp -r "$SRC/jphp-runtime/src/main/resources/"* "$ENGINE/" 2>/dev/null || true

# zend/json 兼容扩展：PHP 标准函数几乎都住在这里，缺了宿主跑不了真实脚本
if [ -d "$SRC/exts/jphp-zend-ext/src/main/java" ]; then
  find "$SRC/exts/jphp-zend-ext/src/main/java" "$SRC/exts/jphp-json-ext/src/main/java" \
       -name '*.java' > "$WORK/ext.txt"
  echo "[engine] javac zend+json ($(wc -l < "$WORK/ext.txt") files)"
  javac -nowarn -proc:none --release 17 -cp "$ENGINE:$GSON" -d "$ENGINE" @"$WORK/ext.txt"
  cp -r "$SRC/exts/jphp-zend-ext/src/main/resources/"* "$ENGINE/" 2>/dev/null || true
  # 两个扩展的 SPI 清单要合并成一个文件（分开会互相覆盖）
  mkdir -p "$ENGINE/META-INF/services"
  : > "$ENGINE/META-INF/services/php.runtime.ext.support.Extension"
  for f in "$SRC"/exts/jphp-{zend,json}-ext/src/main/resources/META-INF/services/*; do
    [ -f "$f" ] || continue
    cat "$f" >> "$ENGINE/META-INF/services/php.runtime.ext.support.Extension"
    echo >> "$ENGINE/META-INF/services/php.runtime.ext.support.Extension"
  done
else
  echo "[engine] ✗ 没找到 exts/jphp-zend-ext —— 编出来的引擎没有 PHP 标准函数，拒绝交付" >&2
  exit 1
fi

echo "[engine] OK -> $ENGINE ($(find "$ENGINE" -name '*.class' | wc -l) classes)"
