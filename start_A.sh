#!/system/bin/sh
# 星落核心 Alpha v0.0.1 · Android 启动入口（MT 管理器可点「执行」）
#
# 说明：
#   1) 工作目录优先 $PREFIX/tmp，避开禁止执行 ELF 的路径
#   2) 路径不可用时跳过内置运行时，不做无效复制
#   3) 复制后先执行 java -version 自检，失败自动回退
#   4) USE_BUNDLED=0 跳过内置，USE_BUNDLED=1 强制尝试

case "$0" in
    */*) DIR="${0%/*}" ;;
    *)   DIR="." ;;
esac
DIR="$(cd "$DIR" 2>/dev/null && pwd)" || DIR="$(pwd)"
cd "$DIR" || exit 1

# 1) 架构 → 选 runtime 插槽（当前只随包 aarch64）
ARCH="$(uname -m 2>/dev/null)"
[ -z "$ARCH" ] && ARCH="$(getprop ro.product.cpu.abi 2>/dev/null)"
[ -z "$ARCH" ] && ARCH=aarch64
case "$ARCH" in
    aarch64|arm64*) RT="$DIR/runtime/android-aarch64" ;;
    armv7*|arm*)    RT="$DIR/runtime/android-arm" ;;
    x86_64)         RT="$DIR/runtime/android-x86_64" ;;
    i686|i386)      RT="$DIR/runtime/android-i686" ;;
    *)              RT="$DIR/runtime/android-aarch64" ;;
esac

# 2) 工作目录：优先 Termux 的 $PREFIX/tmp（可执行 ELF），
#    再退 /data/local/tmp，最后才用 TMPDIR / 服务端目录。
#    绝不主动把 ELF 放进 /data/user/0/<app>/ 或 /data/data/<app>/。
WORK=""
if [ -n "$PREFIX" ] && mkdir -p "$PREFIX/tmp/starfallcore" 2>/dev/null; then
    WORK="$PREFIX/tmp/starfallcore"
elif mkdir -p "/data/local/tmp/starfallcore" 2>/dev/null; then
    WORK="/data/local/tmp/starfallcore"
elif mkdir -p "${TMPDIR:-/data/local/tmp}/starfallcore" 2>/dev/null; then
    WORK="${TMPDIR:-/data/local/tmp}/starfallcore"
elif mkdir -p "$DIR/.starfall_work" 2>/dev/null; then
    WORK="$DIR/.starfall_work"
else
    WORK="$DIR"
fi

# 判定：这个 WORK 会不会被 Android 禁止 exec ELF
#   Termux 的 /data/data/com.termux/... 与 /data/user/0/com.termux/... 放行
WORK_BLOCKED=0
case "$WORK" in
    /data/user/0/*|/data/data/*)
        case "$WORK" in
            *com.termux*) ;;
            *) WORK_BLOCKED=1 ;;
        esac ;;
    /storage/*|/sdcard/*) WORK_BLOCKED=1 ;;
esac

unset LD_PRELOAD 2>/dev/null
export TMPDIR="$WORK"
export LANG=C.UTF-8
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$WORK"

JAVA_BIN=""
BUNDLED_NOTE=""
RT_EXISTS=0
if [ -f "$RT/usr/lib/jvm/java-17-openjdk/bin/java" ]; then RT_EXISTS=1; fi
if [ "$RT_EXISTS" = "0" ]; then
    BUNDLED_NOTE="本包只随附 runtime/android-aarch64，未含 $ARCH 版本（$RT）"
    echo "[星落核心] ⚠ $BUNDLED_NOTE"
fi

# 3) 内置运行时：仅在路径允许 且 未被显式关闭 时尝试
if [ "$USE_BUNDLED" != "0" ] && [ "$RT_EXISTS" = "1" ]; then
    if [ "$WORK_BLOCKED" = "1" ] && [ "$USE_BUNDLED" != "1" ]; then
        BUNDLED_NOTE="工作区 $WORK 不可执行 ELF，已跳过内置运行时"
        echo "[星落核心] ⚠ $BUNDLED_NOTE"
    else
        if [ ! -f "$WORK/runtime/.ready" ]; then
            echo "[星落核心] 首次启动，复制内置 Java 运行时到 $WORK（约 149MB，稍等）…"
            mkdir -p "$WORK/runtime" 2>/dev/null
            cp -r "$RT/." "$WORK/runtime/" 2>/dev/null
            touch "$WORK/runtime/.ready" 2>/dev/null
        fi
        chmod -R +x "$WORK/runtime/usr/lib/jvm/java-17-openjdk/bin" 2>/dev/null
        JH="$WORK/runtime/usr/lib/jvm/java-17-openjdk"
        export JAVA_HOME="$JH"
        export LD_LIBRARY_PATH="$WORK/runtime/usr/lib:$JH/lib:$JH/lib/server"
        CANDIDATE="$JH/bin/java"
        # 自检不通过时回退到下一候选
        if "$CANDIDATE" -version >/dev/null 2>&1; then
            JAVA_BIN="$CANDIDATE"
            echo "[星落核心] 内置运行时自检通过 = $JAVA_BIN (bionic / $ARCH)"
        else
            BUNDLED_NOTE="内置运行时自检未通过，已回退"
            echo "[星落核心] ⚠ $BUNDLED_NOTE"
            rm -f "$WORK/runtime/.ready" 2>/dev/null
            JAVA_BIN=""
        fi
    fi
fi

# 4) 回退链：JAVA 显式指定 → Termux → MT Java 插件 → 系统 java
if [ -z "$JAVA_BIN" ]; then
    JAVA_FOUND=""
    for c in "${JAVA:-}" "${PREFIX:+${PREFIX}/bin/java}" \
             /data/data/com.termux/files/usr/bin/java \
             /data/user/0/com.termux/files/usr/bin/java \
             /data/data/bin.mt.plus/files/java/bin/java \
             /data/user/0/bin.mt.plus/files/java/bin/java \
             "$DIR/runtime/bin/java" \
             "$HOME/java/bin/java" \
             java; do
        [ -n "$c" ] || continue
        if command -v "$c" >/dev/null 2>&1; then JAVA_FOUND="$c"; break; fi
        if [ -x "$c" ]; then JAVA_FOUND="$c"; break; fi
    done
    JAVA_BIN="$JAVA_FOUND"
fi

if [ -z "$JAVA_BIN" ]; then
    echo "=================================================="
    echo "[星落核心] 没有可执行的 Java 运行时"
    [ -n "$BUNDLED_NOTE" ] && echo "  原因：$BUNDLED_NOTE"
    echo "  Android 10+ 禁止从 App 私有目录 / /sdcard 执行 ELF，"
    echo "  纯目录包在 MT 终端里无法直接跑内置 Java。三条出路："
    echo "   ① 装 Termux（一个终端 App，无需装 Java），在 Termux 里执行："
    echo "        cd \"$DIR\" && sh start_A.sh"
    echo "   ② MT 装了 Java 环境插件： USE_BUNDLED=0 sh start_A.sh"
    echo "   ③ 已有 java： JAVA=/path/to/java sh start_A.sh"
    echo "  想「只点 MT 就连 Termux 都不装」→ 需要 APK 形态（把 JRE 放进"
    echo "  nativeLibraryDir），纯脚本无法做到。"
    echo "=================================================="
    exit 1
fi

echo "[星落核心] Java   = $JAVA_BIN"
echo "[星落核心] 工作区 = $WORK"
echo "[星落核心] 服务端 = $DIR"

# 5) 触发窗口：MT 等终端会把 TERM 设成 dumb 或不导出，旧写法会整段跳过，
#    导致三次↑ / 三次数字 1 都收不到。这里无条件兜底。
#    STARFALL_PIPE=1 可显式恢复「零延迟直接起服」。
if [ "$STARFALL_PIPE" = "1" ]; then
    TERM=dumb; export TERM
else
    TERM=xterm; export TERM
    STARFALL_BOOT_DEBUG=1; export STARFALL_BOOT_DEBUG
fi
# 想跳过按键直接进菜单：BOOT_MENU=1 sh start_A.sh
[ "$BOOT_MENU" = "1" ] && STARFALL_BOOT_MENU=1 && export STARFALL_BOOT_MENU

# 6) 让引导层拉起菜单子进程时能找到同一个 java（MT Java 插件常不在 PATH 里）
case "$JAVA_BIN" in
    */*) PATH="$(dirname "$JAVA_BIN"):$PATH"; export PATH ;;
esac
exec "$JAVA_BIN" -Xms128M -Xmx256M -jar server.jar nogui
