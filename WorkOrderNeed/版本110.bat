@echo off
chcp 65001 >nul
cd /d "%~dp0."
"C:\Program Files\Git\bin\bash.exe" fetch-build-info.sh 10.0.106.110
echo.
pause
