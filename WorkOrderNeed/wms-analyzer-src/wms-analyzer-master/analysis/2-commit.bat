@echo off
rem ---------------------------------------------------------------
rem  Step 2: rebuild everything (report.md, charts, both .docx).
rem          Requires pending.tsv to be complete (every new question
rem          already classified in cats\new-*.cats.tsv).
rem  Usage: 2-commit.bat D:\audit
rem ---------------------------------------------------------------
setlocal
set "HERE=%~dp0"
set "AUDIT=%~1"
if "%AUDIT%"=="" set "AUDIT=%HERE%incoming\audit"
if not exist "%AUDIT%" (
  echo [ERROR] audit directory not found:
  echo         %AUDIT%
  echo.
  echo Usage: 2-commit.bat D:\audit
  pause
  exit /b 1
)
python -c "import sys" >nul 2>nul
if errorlevel 1 (
  echo [ERROR] python not found in PATH
  pause
  exit /b 1
)
echo [1/1] rebuilding from %AUDIT%
echo.
python "%HERE%refresh.py" --audit "%AUDIT%" --commit
if errorlevel 1 goto fail
echo.
echo Done. Outputs are in this folder:
echo   * .docx x2 (brief 2 pages / full 9 pages)
echo   * chart-questions.png  report.md  stats.json
echo.
pause
exit /b 0

:fail
echo.
echo [ERROR] rebuild failed, see messages above.
echo         If it says some questions are still unclassified,
echo         run 1-check.bat first and finish the classification.
pause
exit /b 1
