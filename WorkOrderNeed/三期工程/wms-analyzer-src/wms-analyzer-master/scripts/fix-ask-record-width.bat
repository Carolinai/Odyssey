@echo off
chcp 65001 >nul
setlocal

REM ===========================================================================
REM  fix-ask-record-width.bat -- one-click fix for an OLD H2 database:
REM  widen t_ask_record.question / answer_snapshot to 20000 / 2000000.
REM
REM  All logic and all messages live in fix-ask-record-width.ps1; this file is
REM  a launcher only, and it is deliberately PURE ASCII. Reason: cmd re-reads a
REM  .bat with the console code page, so a Chinese UTF-8 .bat gets mis-parsed on
REM  a cp936 console (lines lose their "echo" and get merged together). The .ps1
REM  next to it is UTF-8 WITH BOM, which PowerShell parses by the BOM.
REM
REM  Usage:
REM    1. Stop the service first. H2 is a single-file database held under an
REM       exclusive lock, so a running service means "Database may be already
REM       in use" and this script will refuse to touch the file.
REM    2. Put this file, the .ps1 and wms-analyzer.jar in the same directory,
REM       then double-click this .bat.
REM       If the data directory is not next to the script, pass it as the
REM       first argument:
REM         fix-ask-record-width.bat  D:\wms-analyzer\data
REM ===========================================================================

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0fix-ask-record-width.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
    echo.
    echo [ERROR] fix-ask-record-width failed, exit code %RC%
    pause
    exit /b %RC%
)
pause
