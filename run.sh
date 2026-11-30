#!/bin/sh
# 启动：默认 8099 端口，数据库 carpool.db
cd "$(dirname "$0")"
PORT="${1:-8099}"
exec java -cp "out:lib/sqlite-jdbc.jar:lib/gson.jar" Main "$PORT" web
