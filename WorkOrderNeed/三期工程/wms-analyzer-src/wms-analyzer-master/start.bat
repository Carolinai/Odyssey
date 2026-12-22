@echo off
chcp 65001 >nul
setlocal

cd /d "%~dp0"

echo.
echo   WMS智能分析平台   http://localhost:8088
echo   源码直接运行，不编译打包；按 Ctrl+C 停止服务。
echo.

where mvn >nul 2>nul
if errorlevel 1 (
    echo [错误] 没有找到 mvn 命令：请先安装 Maven 3.6+ 并把它加进 PATH。
    pause
    exit /b 1
)

call mvn spring-boot:run

echo.
echo 服务已停止。
pause
