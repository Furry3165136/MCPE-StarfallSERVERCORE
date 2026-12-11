#!/bin/sh
set -e

MIRROR="https://mirrors.cloud.tencent.com/ubuntu/pool/universe/o/openjdk-8"
VER="8u514-b01~us1-0ubuntu1~22.04.1"
BASE="$(pwd)/java8"

case "$(uname -m)" in
    x86_64)  A="amd64" ;;
    aarch64) A="arm64" ;;
    *) echo "[星落核心] 暂不支持架构 $(uname -m)"; exit 1 ;;
esac

command -v dpkg-deb >/dev/null 2>&1 || { echo "[星落核心] 需要 dpkg-deb"; exit 1; }
command -v curl >/dev/null 2>&1 || command -v wget >/dev/null 2>&1 || {
    echo "[星落核心] 需要 curl 或 wget"; exit 1; }

mkdir -p "$BASE/_pkgs" "$BASE/root" "$BASE/bin"

fetch() {
    F="$1"
    [ -s "$BASE/_pkgs/$F" ] && return 0
    echo "[星落核心] 下载 $F"
    if command -v curl >/dev/null 2>&1; then
        curl -sSfL --max-time 300 -o "$BASE/_pkgs/$F" "$MIRROR/$F"
    else
        wget -q --timeout=300 -O "$BASE/_pkgs/$F" "$MIRROR/$F"
    fi
}

PROBE="openjdk-8-jre-headless_${VER}_${A}.deb"
if ! fetch "$PROBE" 2>/dev/null; then
    if command -v curl >/dev/null 2>&1; then
        LIST="$(curl -sSfL --max-time 15 "$MIRROR/" 2>/dev/null || true)"
    else
        LIST="$(wget -q --timeout=15 -O - "$MIRROR/" 2>/dev/null || true)"
    fi
    CAND="$(printf '%s' "$LIST" | grep -oE "openjdk-8-jdk-headless_[^\"]+~22\.04\.1_${A}\.deb" | sort -u | tail -1 || true)"
    [ -n "$CAND" ] || { echo "[星落核心] 腾讯云源上找不到可用的 Java 8 包"; exit 1; }
    VER="$(printf '%s' "$CAND" | sed -E "s/^openjdk-8-jdk-headless_(.+)~us1-0ubuntu1~22\.04\.1_${A}\.deb$/\1~us1-0ubuntu1~22.04.1/")"
    rm -f "$BASE/_pkgs/$PROBE"
fi

for PKG in openjdk-8-jre-headless openjdk-8-jdk-headless; do
    F="${PKG}_${VER}_${A}.deb"
    fetch "$F"
    dpkg-deb --fsys-tarfile "$BASE/_pkgs/$F" | tar -xmf - -C "$BASE/root"
done

JH="$BASE/root/usr/lib/jvm/java-8-openjdk-$A"
[ -x "$JH/bin/java" ] || { echo "[星落核心] 安装结果里没有 java"; exit 1; }

printf '#!/bin/sh\nexport LD_LIBRARY_PATH="%s/jre/lib/%s:%s/jre/lib/%s/server${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"\nexec "%s/bin/java" "$@"\n' \
    "$JH" "$A" "$JH" "$A" "$JH" > "$BASE/bin/java"
chmod +x "$BASE/bin/java"

echo "[星落核心] Java 8 已就绪"
"$BASE/bin/java" -version 2>&1 | sed 's/^/  /'
