@echo off
chcp 65001 >nul
setlocal

cd /d "%~dp0"

echo.
echo   WMS智能分析平台（jar 启动）    http://localhost:8088
echo   按 Ctrl+C 停止服务。
echo.

where java >nul 2>nul
if errorlevel 1 (
    echo [ERROR] "java" not found. Please install JDK 8+ and add it to PATH.
    pause
    exit /b 1
)

REM Prefer wms-analyzer.jar next to this script; otherwise take the first *.jar here.
set "APP_JAR="
if exist "%~dp0wms-analyzer.jar" set "APP_JAR=%~dp0wms-analyzer.jar"
if not defined APP_JAR (
    for %%f in ("%~dp0*.jar") do (
        if not defined APP_JAR set "APP_JAR=%%~ff"
    )
)
if not defined APP_JAR (
    echo [ERROR] No jar found in this folder.
    echo         Put wms-analyzer.jar next to this script.
    pause
    exit /b 1
)

echo   jar  : %APP_JAR%
echo   data : %~dp0data   (H2 database / code mirrors / workspaces)
echo          Delete that folder to reset everything.

REM 便携内核：jar 旁边有 harness\ 时（由 scripts\make-portable-harness.ps1 组装、
REM mvn -Pportable 复制进来），把内核要用的 node 与 dsh 指到包内 —— 机器上就不用装 Node 了。
REM
REM 这段刻意写成 goto 分支、而不是 if (...) 块里的一个参数字符串，有两个踩过的坑：
REM   1) set "V=a=""b c"" d" 里的双写引号**不是**字面引号，而是空引号对，
REM      展开后带空格的路径会被拆成两条参数（实测 argv 里在空格处被截断）；
REM   2) if (...) 块里 echo 出的半角 ")" 会提前终结这个块。
REM 所以这里只在命令行上直接写字面引号，并让 %HARNESS_NODE% 始终处在引号内部。
set "HARNESS_NODE=%~dp0harness\node\node.exe"
set "HARNESS_DSH=%~dp0harness\dsh\node_modules\@deepseek-ai\dsh\lib\bin.js"

REM 用户自己在命令行上指定了 app.dsh.*，就让他说话，别拿包内的去盖
REM （不去依赖 Spring 对重复命令行参数的取舍规则，行为是确定的）。
echo %*|findstr /I /C:"--app.dsh." >nul
if not errorlevel 1 goto :kernel_user_specified

if not exist "%HARNESS_NODE%" goto :kernel_not_bundled
if not exist "%HARNESS_DSH%" goto :kernel_not_bundled

echo   kernel: portable node + dsh  [harness\]
echo.
REM To tune JVM memory, set JAVA_OPTS before running, e.g.  set JAVA_OPTS=-Xmx2g
java %JAVA_OPTS% -jar "%APP_JAR%" %* --app.dsh.node-path="%HARNESS_NODE%" --app.dsh.entry="%HARNESS_DSH%"
goto :app_exit

:kernel_user_specified
echo   kernel: 按命令行上指定的 app.dsh.* 走，本包自带的 harness\ 不参与
echo.
java %JAVA_OPTS% -jar "%APP_JAR%" %*
goto :app_exit

:kernel_not_bundled
echo   kernel: 未随包提供 —— 分析功能需要机器上已装 Node 24+ 和一份 dsh 包（见 README）
echo.
java %JAVA_OPTS% -jar "%APP_JAR%" %*

:app_exit
echo.
echo Stopped.
pause
