#!/bin/sh
cd "$(dirname "$0")"

if [ -n "$JAVA" ] && [ -x "$JAVA" ]; then
    PATH="$(dirname "$JAVA"):$PATH"
    export PATH
fi

java8() {
    java -version 2>&1 | grep -Eq 'version "(1\.8|8)\.'
}

if ! java8; then
    if [ -x runtime/linux-x64/bin/java ] && \
       runtime/linux-x64/bin/java -version 2>&1 | grep -Eq 'version "(1\.8|8)\.'; then
        PATH="$PWD/runtime/linux-x64/bin:$PATH"
        export PATH
        echo "[星落核心] 运行时 = ./runtime/linux-x64/bin/java"
    else
        sh install-java8.sh || exit 1
        PATH="$PWD/java8/bin:$PATH"
        export PATH
        echo "[星落核心] 运行时 = ./java8/bin/java"
    fi
fi

java -Xms128M -Xmx512M -jar server.jar nogui
