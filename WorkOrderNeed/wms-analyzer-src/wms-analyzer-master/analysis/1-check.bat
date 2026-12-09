@echo off
rem ---------------------------------------------------------------
rem  Step 1: compare only. Reports what is new, writes pending.tsv
rem          and pending-chunks\. It does NOT touch any deliverable.
rem  Usage: 1-check.bat D:\audit      (or drag the folder onto this file)
rem ---------------------------------------------------------------
setlocal
set "HERE=%~dp0"
set "AUDIT=%~1"
if "%AUDIT%"=="" set "AUDIT=%HERE%incoming\audit"
if not exist "%AUDIT%" (
  echo [ERROR] audit directory not found:
  echo         %AUDIT%
  echo.
  echo Usage: 1-check.bat D:\audit
  pause
  exit /b 1
)
python -c "import sys" >nul 2>nul
if errorlevel 1 (
  echo [ERROR] python not found in PATH
  pause
  exit /b 1
)
echo [1/2] reading audit logs: %AUDIT%
echo       diff only, nothing gets overwritten
echo.
python "%HERE%refresh.py" --audit "%AUDIT%"
if errorlevel 1 goto fail
echo.
echo [2/2] cutting pending questions into blocks
python "%HERE%make_pending_chunks.py"
if errorlevel 1 goto fail
echo.
echo Next: classify pending-chunks\*.tsv into cats\new-*.cats.tsv
echo       then run 2-commit.bat to rebuild the report.
echo       (ask the AI assistant to do this step)
echo.
pause
exit /b 0

:fail
echo.
echo [ERROR] step failed, see messages above.
pause
exit /b 1
