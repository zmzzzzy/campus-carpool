@echo off
chcp 65001 >nul
cd /d %~dp0
if exist out rmdir /s /q out
mkdir out
javac -encoding UTF-8 -cp "lib\sqlite-jdbc.jar;lib\gson.jar" -d out src\Main.java
if errorlevel 1 (echo 编译失败 & pause & exit /b 1)
echo 编译完成，双击 run.bat 启动
pause
