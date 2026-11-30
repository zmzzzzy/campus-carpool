#!/bin/sh
# 编译：需要 JDK 17+
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
javac -encoding UTF-8 -cp "lib/sqlite-jdbc.jar:lib/gson.jar" -d out src/Main.java
echo "编译好了：out/"
