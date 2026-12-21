#!/bin/sh
# 编译核心源码到 build/starfall/core/，Java 8 字节码（major 52）。
# 需要系统提供 javac 8+（--release 8 保证目标版本），不依赖 Maven / Gradle。
set -e
cd "$(dirname "$0")"
rm -rf build
mkdir -p build
if command -v javac >/dev/null 2>&1; then
    javac -encoding UTF-8 --release 8 -d build src/starfall/core/StarfallServer.java
else
    # 只有 JRE + jdk.compiler 模块的环境
    java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 --release 8 \
        -d build src/starfall/core/StarfallServer.java
fi
echo "编译完成：build/starfall/core/ 下 $(ls build/starfall/core/ | wc -l) 个 class"
echo "覆盖到 core/starfall/core/ 即可重出只含 core 的修复包。"
