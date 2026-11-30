#!/bin/sh
# 一键开会：启动 Java 服务 + 公网隧道，打印给老师用的地址
cd "$(dirname "$0")"
PORT="${1:-8099}"

# 1) 服务已经在跑就不重复启动
if ! curl -s "http://127.0.0.1:$PORT/api/stats" >/dev/null 2>&1; then
  java -cp "out:lib/sqlite-jdbc.jar:lib/gson.jar" Main "$PORT" web > server.log 2>&1 &
  sleep 2
fi

# 2) 隧道
if pgrep -f "cloudflared tunnel" >/dev/null 2>&1; then
  echo "隧道已经在跑了，地址看 demo-url.txt"
else
  ./cloudflared tunnel --url "http://127.0.0.1:$PORT" --no-autoupdate --protocol http2 --edge-ip-version 4 > tunnel.log 2>&1 &
  sleep 12
  grep -o "https://[a-z0-9-]*\.trycloudflare\.com" tunnel.log | head -1 > demo-url.txt
  cat demo-url.txt
fi
