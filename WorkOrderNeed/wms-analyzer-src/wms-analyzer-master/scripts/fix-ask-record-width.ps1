<#
  fix-ask-record-width.ps1 —— 老库一次性修复：把 t_ask_record 的两列改宽

  为什么需要它：Hibernate 的 ddl-auto: update 只「加列」，不会把已有库上已经
  存在的那一列改宽。老库上 t_ask_record.question / answer_snapshot 还是
  500 / 2000 那一档，于是有两种症状：
    · 日志里一行「提问统计写入失败（不影响本次提问）」—— 长问题写不进统计表；
    · 统计里那几次提问点「下载问答」拿不到快照。
  目标宽度与 domain/AskRecord.java 上的声明一致：20000 / 2000000。

  用法（入口是旁边的 fix-ask-record-width.bat，双击即可）：
    1. 先停服务。H2 是单文件库，被运行中的进程独占锁着，不停下来会报
       「Database may be already in use」。
    2. 把 .bat / .ps1 与 wms-analyzer.jar 放在同一个目录，双击 .bat。
       数据目录不在脚本旁边时，把它作为第一个参数：
         fix-ask-record-width.bat  D:\wms-analyzer\data

  它自己会：探连通性 -> 备份 mv.db -> 执行两条 ALTER -> 回读列宽确认。
  全程只改这两列的宽度，不动任何数据；出错时把 H2 的原话（节选）打出来。

  实现上的五条备忘（改之前先读）：
    · 不抠 h2 jar：借 Spring Boot 的 PropertiesLauncher 跑 H2 自带的 Shell。
      部署机上可能只有 JRE（连 jar 命令都没有），这样少一步、也不用解包。
    · H2 Shell 的退出码永远是 0：SQL 报错时它只往 stdout 打一行 "Error: ..."，
      $LASTEXITCODE 照样是 0 —— 判成败要「退出码 + 输出文本」一起看。
    · 标记列必须带 AS MARK：H2 Shell 打在结果上面的表头就是那个字符串字面量
      本身（`SELECT 'TABLE-OK' …` 的表头就是 'TABLE-OK'），拿字面量当判据会把
      「0 行」也判成命中（踩过）。AS MARK 之后表头是 MARK，正文里出现的才是真结果。
      同理，`20000` 是 `2000000` 的子串，别改成比数字。
    · 用 .NET 的 Process 而不是 `& java`：Windows PowerShell 5.1 会把原生命令
      写到 stderr 的每一行包成 ErrorRecord，配上 $ErrorActionPreference="Stop"
      会直接中断脚本，还会把半截 Java 栈和 PS 的源码位置混进输出（踩过）。
      这里两个流分开收，退出码自己看。
    · 这个文件必须存成 UTF-8 带 BOM：Windows PowerShell 5.1 对无 BOM 的文件按
      系统代码页（中文 Windows 上是 GBK）解析，中文会把字符串的引号吞掉、脚本
      以一堆 Missing expression after ',' 崩掉。旁边的 .bat 则刻意保持纯 ASCII，
      原因见那个文件里的注释。
#>
[CmdletBinding()]
param(
    # 数据目录（放 db\aiinsight.mv.db 的那一层）；留空 = 脚本旁边的 data
    [string]$DataDir = ""
)

$ErrorActionPreference = "Stop"

function Info($m) { Write-Host "  $m" }
function Step($m) { Write-Host ""; Write-Host "== $m" -ForegroundColor Cyan }
function Fail($m) { Write-Host ""; Write-Host "[失败] $m" -ForegroundColor Red; exit 1 }

# 给 ProcessStartInfo.Arguments 拼参数用：按 Windows 的转义规则加引号
# （反斜杠只在双引号前面才需要成对，末尾的反斜杠要翻倍）。
function Quote-Arg([string]$a) {
    if ($a.Length -eq 0) { return '""' }
    if ($a -notmatch '[\s"]') { return $a }
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append('"')
    $bs = 0
    foreach ($ch in $a.ToCharArray()) {
        if ($ch -eq '\') { $bs++; continue }
        if ($ch -eq '"') { [void]$sb.Append('\' * ($bs * 2 + 1)); [void]$sb.Append('"'); $bs = 0; continue }
        if ($bs -gt 0) { [void]$sb.Append('\' * $bs); $bs = 0 }
        [void]$sb.Append($ch)
    }
    if ($bs -gt 0) { [void]$sb.Append('\' * ($bs * 2)) }
    [void]$sb.Append('"')
    return $sb.ToString()
}

$scriptDir = $PSScriptRoot

if ([string]::IsNullOrWhiteSpace($DataDir)) {
    $dataPath = Join-Path $scriptDir "data"
} else {
    if (-not (Test-Path -LiteralPath $DataDir)) { Fail "数据目录不存在：$DataDir" }
    $dataPath = (Resolve-Path -LiteralPath $DataDir).Path
}
$dbFile = Join-Path $dataPath "db\aiinsight.mv.db"
# H2 的 file: URL 用正斜杠；反斜杠在 URL 里会被当成转义
$url = "jdbc:h2:file:" + ($dataPath -replace "\\", "/") + "/db/aiinsight"

Write-Host ""
Write-Host "WMS 分析平台 —— 老库修复：t_ask_record 的两列改宽" -ForegroundColor White
Info "数据库   : $dbFile"
Info "连接的库 : $url"

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if ($null -eq $javaCmd) {
    Fail "PATH 里找不到 java。请确认这台机器上装了 JDK 8+，或从服务那份 JDK 的 bin 目录里跑本脚本。"
}
$javaExe = $javaCmd.Source
if ([string]::IsNullOrWhiteSpace($javaExe)) { $javaExe = "java" }

$jar = Join-Path $scriptDir "wms-analyzer.jar"
if (-not (Test-Path -LiteralPath $jar)) {
    $candidate = Get-ChildItem -LiteralPath $scriptDir -Filter "*.jar" -File | Select-Object -First 1
    if ($null -eq $candidate) {
        Write-Host ""
        Write-Host "[失败] 这个目录里没找到 wms-analyzer.jar。" -ForegroundColor Red
        Info "请把本脚本和 jar 放在同一个目录；数据目录不在脚本旁边时，把它作为第一个参数："
        Info "  fix-ask-record-width.bat  D:\wms-analyzer\data"
        exit 1
    }
    $jar = $candidate.FullName
}

if (-not (Test-Path -LiteralPath $dbFile)) {
    Write-Host ""
    Write-Host "[失败] 没找到数据库文件：$dbFile" -ForegroundColor Red
    Info "数据目录不在脚本旁边时，把它作为第一个参数传进来："
    Info "  fix-ask-record-width.bat  D:\wms-analyzer\data"
    exit 1
}

# 跑一条 SQL，返回 @{ Code = 退出码; Out = stdout; Err = stderr }。
# stdout / stderr 分开收：H2 Shell 的 SQL 报错走 stdout（一行 "Error: …"），
# 连不上库时抛的异常走 stderr（整段 Java 栈）。
function Invoke-H2Sql([string]$Sql) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $javaExe
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $psi.Arguments = (@(
        "-cp", (Quote-Arg $jar),
        "-Dloader.main=org.h2.tools.Shell",
        "org.springframework.boot.loader.PropertiesLauncher",
        "-url", (Quote-Arg $url),
        "-user", "sa",
        "-sql", (Quote-Arg $Sql)
    ) -join " ")
    try {
        $p = [System.Diagnostics.Process]::Start($psi)
    } catch {
        Fail "起不了 java：$($_.Exception.Message)"
    }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    $p.WaitForExit()
    return @{ Code = $p.ExitCode; Out = $outTask.Result; Err = $errTask.Result }
}

# 从 H2 的话里挑有信息量的行，别把 40 行 Java 栈全倒给用户
function Get-H2Gist([string]$Text) {
    $lines = @(($Text -split "`r?`n") | Where-Object {
        $_ -match 'already in use|Locked by|Error:|JdbcSQL\w*Exception|IO Exception'
    } | Where-Object { $_ -notmatch 'FileSystemException' } | Select-Object -First 6)
    return $lines
}

# ---- 1/4 探连通性：库被服务占着的话，这一步就会失败 -------------------
Step "1/4 打开数据库看看（服务还在跑的话，这一步会失败）"
$r = Invoke-H2Sql "SELECT 'TABLE-OK' AS MARK FROM information_schema.tables WHERE UPPER(table_name)='T_ASK_RECORD';"
if ($r.Code -ne 0 -or $r.Out -match 'Error') {
    Write-Host ""
    Write-Host "[失败] 打不开数据库。多半是服务还在跑 —— H2 单文件库同一时刻只能有一个进程打开。" -ForegroundColor Red
    $all = $r.Out + "`n" + $r.Err
    if ($all -match 'already in use') { Info "它说的就是这句：Database may be already in use" }
    Write-Host ""
    Info "请先停掉服务："
    Info "  start-jar.bat 那个窗口按 Ctrl+C"
    Info "  注册成 Windows 服务的，在「服务」里把它停掉"
    Info "停干净之后再运行本脚本。"
    Write-Host ""
    Info "如果下面这段不是 H2 的报错，那就是这个 jar 本身有问题（不是完整的可执行 jar）。"
    Write-Host ""
    Info "H2 原话（节选）："
    $gist = Get-H2Gist $all
    if ($gist.Count -gt 0) { $gist | ForEach-Object { Write-Host ("    " + $_.Trim()) } } else { Write-Host $all }
    if ($all -match 'IO Exception' -and $all -notmatch 'already in use') {
        Write-Host ""
        Info "（上面句尾那串看不懂的字，是 Windows 的「文件正被另一个程序占用」被代码页弄花了 —— 不影响判断：先把服务停干净。）"
    }
    exit 1
}
if ($r.Out -notmatch 'TABLE-OK') {
    if ($r.Out -notmatch 'rows?,') {
        Write-Host ""
        Write-Host "[失败] 连上去了，但没拿到结果集 —— 上面那段输出有问题，先别继续。" -ForegroundColor Red
        Info "H2 原话（节选）："
        Write-Host $r.Out
        Write-Host $r.Err
        exit 1
    }
    Write-Host ""
    Write-Host "[跳过] 这个库里还没有 t_ask_record 表（看起来是全新库，本来就不需要修复）。" -ForegroundColor Yellow
    Info "起服务后 Hibernate 会按当前代码建表，宽度就是新的。"
    exit 0
}
Info "库能打开，t_ask_record 也在。"

# ---- 2/4 备份 --------------------------------------------------------
Step "2/4 备份数据库文件"
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$bak = "$dbFile.bak-$stamp"
try {
    Copy-Item -LiteralPath $dbFile -Destination $bak -ErrorAction Stop
} catch {
    Write-Host ""
    Write-Host "[失败] 备份没成功，后面就不动了。" -ForegroundColor Red
    Info "备份目标：$bak"
    Info "磁盘满了、或没有写权限时会出现这个。清一下空间再试。"
    exit 1
}
Info "已备份：$bak"

# ---- 3/4 两条 ALTER --------------------------------------------------
Step "3/4 执行 ALTER（两列一起改）"
$alter = "ALTER TABLE t_ask_record ALTER COLUMN question SET DATA TYPE VARCHAR(20000); " +
         "ALTER TABLE t_ask_record ALTER COLUMN answer_snapshot SET DATA TYPE VARCHAR(2000000);"
$r = Invoke-H2Sql $alter
if ($r.Code -ne 0 -or $r.Out -match 'Error') {
    Write-Host ""
    Write-Host "[失败] ALTER 报错了。H2 原话（节选）：" -ForegroundColor Red
    $gist = Get-H2Gist ($r.Out + "`n" + $r.Err)
    if ($gist.Count -gt 0) { $gist | ForEach-Object { Write-Host ("    " + $_.Trim()) } } else { Write-Host ($r.Out + $r.Err) }
    Info "这两条是各自独立的 DDL，H2 每条自己提交：第一条成了、第二条报错时第一条会留下。"
    Info "把上面这几行截下来发我。备份还在：$bak"
    exit 1
}
Info "两条都执行完了。"

# ---- 4/4 回读确认 ----------------------------------------------------
Step "4/4 回读列宽确认"
$verify = "SELECT 'QUESTION-OK' AS MARK FROM information_schema.columns WHERE UPPER(table_name)='T_ASK_RECORD' " +
          "AND UPPER(column_name)='QUESTION' AND character_maximum_length=20000 " +
          "UNION ALL SELECT 'SNAPSHOT-OK' AS MARK FROM information_schema.columns WHERE UPPER(table_name)='T_ASK_RECORD' " +
          "AND UPPER(column_name)='ANSWER_SNAPSHOT' AND character_maximum_length=2000000;"
$r = Invoke-H2Sql $verify
$ok = ($r.Code -eq 0) -and ($r.Out -notmatch 'Error') -and ($r.Out -match 'QUESTION-OK') -and ($r.Out -match 'SNAPSHOT-OK')
if (-not $ok) {
    Write-Host ""
    Write-Host "[失败] ALTER 没报错，但回读时没同时看到两列的目标宽度。" -ForegroundColor Red
    Info "这个时候先别起服务，把下面的输出截下来发我。"
    Write-Host ""
    Info "H2 原话（节选）："
    $gist = Get-H2Gist ($r.Out + "`n" + $r.Err)
    if ($gist.Count -gt 0) { $gist | ForEach-Object { Write-Host ("    " + $_.Trim()) } } else { Write-Host ($r.Out + $r.Err) }
    Info "备份还在：$bak"
    exit 1
}

Write-Host ""
Write-Host "[完成] 两列都到目标宽度了：" -ForegroundColor Green
Info "question        = 20000"
Info "answer_snapshot = 2000000"
Write-Host ""
Write-Host "接下来：" -ForegroundColor White
Info "1. 照常跑 start-jar.bat 起服务"
Info "2. 进「提问统计」页点「从审计日志导入」，把之前写失败的那几次补回来"
Info "3. 页面一切正常后，可以删掉备份：$bak"
Write-Host ""
exit 0
