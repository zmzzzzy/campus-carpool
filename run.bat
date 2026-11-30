@echo off
chcp 65001 >nul
cd /d %~dp0
start "" http://127.0.0.1:8099
java -cp "out;lib\sqlite-jdbc.jar;lib\gson.jar" Main 8099 web
