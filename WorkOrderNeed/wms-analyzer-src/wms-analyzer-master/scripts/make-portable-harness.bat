@echo off
chcp 65001 >nul
setlocal

REM 组装「免预装 Node」的便携内核目录（参数原样转发给同名 .ps1）。
REM 例： make-portable-harness.bat
REM      make-portable-harness.bat -Output D:\dist\harness -DshVersion 0.1.7-rc.2

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0make-portable-harness.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
    echo.
    echo [ERROR] 组装便携内核失败，退出码 %RC%
    pause
    exit /b %RC%
)
pause
