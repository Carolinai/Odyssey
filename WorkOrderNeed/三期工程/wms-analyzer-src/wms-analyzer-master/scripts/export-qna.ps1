# 把「提问 + 回答」整批导出成一个 CSV 与一份 Markdown（给客户沉淀用）。
#
# 数据源只有一个：运行期库 data\db\aiinsight.mv.db 里的 t_ask_record
# （question / answer_snapshot 两列是当初为了"审计里永远查得到"另外存下来的永久快照）。
# 注意 data\audit\*.log 那套审计账**只有问题、没有回答正文**，别拿它当数据源。
#
# 用法：先停服务（文件库同一时刻只能一个进程打开），然后双击 export-qna.bat，
# 或在 PowerShell 里 `.\export-qna.ps1 -ServiceDir D:\wms-analyzer`。
#
# 产出（默认落在服务目录下的 qna-export-yyyyMMdd-HHmm\）：
#   问答总表.csv   带 UTF-8 BOM，Excel 双击直接正常显示；一行一条问答，原文不截断
#   问答沉淀.md    按项目分组的 Markdown（一问一节），给人读 / 二次整理
#   h2-export.log  H2 那一次运行的输出，出错时看它
#
# 几条别改错的：
#   * 生成给 H2 的 .sql 必须**无 BOM**（PS 5.1 的 Set-Content -Encoding UTF8 会加 BOM，
#     RunScript 会把它当成 SQL 的一部分，报 `Syntax error ... "\feffCALL CSVWRITE"`）。
#   * CSVWRITE 的文件名走绝对路径、正斜杠；它按 JDBC 进程的当前目录解析相对路径。
#   * CSV 本身没有 BOM，Excel 会把中文认成 GBK —— 所以回写一份带 BOM 的副本给 Excel，
#     原始那份不动（喂给别的系统时用不带 BOM 的更省事）。
#   * 只导 answer_snapshot 非空的行：失败 / 中止的提问没有答面，导出去就是一格空的。

param(
    [string]$ServiceDir = '',
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'

function Pause {
    # 双击运行时停一下好让人看清结果；被脚本调用（没有控制台）时直接过。
try { Read-Host '按回车退出' } catch { }
}

function Fail([string]$Message) {
    Write-Host ''
    Write-Host $Message -ForegroundColor Red
    Write-Host ''
    Pause
    exit 1
}

# ---- 定位服务目录、jar、库 ----
if (-not $ServiceDir) {
    if (Test-Path (Join-Path $PSScriptRoot 'wms-analyzer.jar')) {
        $ServiceDir = $PSScriptRoot
    } elseif (Test-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'wms-analyzer.jar')) {
        $ServiceDir = Split-Path -Parent $PSScriptRoot
    } else {
        $ServiceDir = $PSScriptRoot
    }
}
$ServiceDir = (Resolve-Path $ServiceDir).Path
Write-Host "服务目录：$ServiceDir"

$jar = Join-Path $ServiceDir 'wms-analyzer.jar'
if (-not (Test-Path $jar)) {
    # 开发态：源码仓库里 jar 在 target\ 下
    $dev = Join-Path $ServiceDir 'target\wms-analyzer.jar'
    if (Test-Path $dev) { $jar = $dev }
}
if (-not (Test-Path $jar)) {
    $found = Get-ChildItem -Path $ServiceDir -Filter '*.jar' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -like 'wms-analyzer*' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($found) { $jar = $found.FullName }
}
if (-not (Test-Path $jar)) {
    Fail "没找到 wms-analyzer.jar（在 $ServiceDir 下）。请把本脚本放到服务目录（jar 旁边）再运行，或用 -ServiceDir 指定。"
}
Write-Host "胖包：$jar"

$dbFile = Join-Path $ServiceDir 'data\db\aiinsight.mv.db'
if (-not (Test-Path $dbFile)) {
    Fail "没找到运行期库：$dbFile`n（这个脚本导的是 t_ask_record 里的问答快照，没有库就没数据可导）"
}
$dbUrl = 'jdbc:h2:file:' + (($dbFile -replace '\\', '/') -replace '\.mv\.db$', '')
Write-Host "运行期库：$dbFile"

$java = 'java'
if ($env:JAVA_HOME) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (Test-Path $candidate) { $java = $candidate }
}

# ---- 产出目录 ----
if (-not $OutDir) {
    $OutDir = Join-Path $ServiceDir ('qna-export-' + (Get-Date -Format 'yyyyMMdd-HHmm'))
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$OutDir = (Resolve-Path $OutDir).Path
Write-Host "输出目录：$OutDir"

$rawCsv = Join-Path $OutDir 'qna-raw.csv'
$sqlPath = Join-Path $OutDir 'export.sql'
$logPath = Join-Path $OutDir 'h2-export.log'

$query = 'SELECT id, ask_day, project_name, user_name, model_name, question, answer_snapshot ' +
    'FROM t_ask_record WHERE answer_snapshot IS NOT NULL ORDER BY id'
$sql = "CALL CSVWRITE('" + ($rawCsv -replace '\\', '/') + "', '" + $query + "', 'charset=UTF-8');"
# 关键：无 BOM
[IO.File]::WriteAllText($sqlPath, $sql, (New-Object System.Text.UTF8Encoding($false)))

if (Test-Path $rawCsv) { Remove-Item $rawCsv -Force }

Write-Host ''
Write-Host '正在读库导出（库越大越慢，2000 条量级通常几秒到半分钟）…'
$arguments = @(
    '-cp', $jar,
    '-Dloader.main=org.h2.tools.RunScript',
    'org.springframework.boot.loader.PropertiesLauncher',
    '-url', $dbUrl,
    '-user', 'sa',
    '-script', $sqlPath,
    '-showResults'
)
$output = & $java @arguments 2>&1
$code = $LASTEXITCODE
$output | Out-File -FilePath $logPath -Encoding UTF8

if (-not (Test-Path $rawCsv)) {
    $text = ($output | Out-String)
    if ($text -match 'Database may be already in use') {
        Fail "库被占用：服务还开着。请先停掉服务（start-jar.bat / start.bat 那个窗口关掉、或任务管理器结束），再重新运行本脚本。"
    }
    Write-Host ($output | Select-Object -Last 15 | Out-String)
    Fail "导出失败（java 退出码 $code）。完整输出见：$logPath"
}

# ---- 交给 Excel 的那一份：补 UTF-8 BOM ----
$bytes = [IO.File]::ReadAllBytes($rawCsv)
$excelCsv = Join-Path $OutDir '问答总表.csv'
$bom = New-Object byte[] 3
$bom[0] = 0xEF; $bom[1] = 0xBB; $bom[2] = 0xBF
$out = New-Object byte[] ($bytes.Length + 3)
[Array]::Copy($bom, 0, $out, 0, 3)
[Array]::Copy($bytes, 0, $out, 3, $bytes.Length)
[IO.File]::WriteAllBytes($excelCsv, $out)

# ---- 给人读的那一份：按项目分组的 Markdown ----
$text = [Text.Encoding]::UTF8.GetString($bytes)
$tmpCsv = Join-Path $OutDir 'qna-parse.csv'
[IO.File]::WriteAllBytes($tmpCsv, $out)
$rows = @(Import-Csv -Path $tmpCsv -Encoding UTF8)
Remove-Item $tmpCsv -Force

$md = New-Object System.Text.StringBuilder
[void]$md.AppendLine('# 问答沉淀')
[void]$md.AppendLine('')
[void]$md.AppendLine('导出时间：' + (Get-Date -Format 'yyyy-MM-dd HH:mm') + '　|　共 **' + $rows.Count + '** 条问答')
[void]$md.AppendLine('')
[void]$md.AppendLine('> 一条提问一节；回答是当时落库的原文，未做删改。')
[void]$md.AppendLine('')

$groups = $rows | Group-Object -Property PROJECT_NAME
foreach ($g in $groups) {
    $projectName = $g.Name
    if (-not $projectName) { $projectName = '（未记录项目）' }
    [void]$md.AppendLine('## ' + $projectName + '（' + $g.Count + ' 条）')
    [void]$md.AppendLine('')
    $i = 0
    foreach ($r in $g.Group) {
        $i++
        $who = $r.USER_NAME
        if (-not $who) { $who = '（未记录）' }
        $model = $r.MODEL_NAME
        if (-not $model) { $model = '（未记录）' }
        [void]$md.AppendLine('### ' + $i + '. ' + $r.ASK_DAY + '　' + $who + '　' + $model)
        [void]$md.AppendLine('')
        [void]$md.AppendLine('**问**：' + ($r.QUESTION -replace "`r`n", "`n"))
        [void]$md.AppendLine('')
        [void]$md.AppendLine('**答**：')
        [void]$md.AppendLine('')
        [void]$md.AppendLine(($r.ANSWER_SNAPSHOT -replace "`r`n", "`n"))
        [void]$md.AppendLine('')
    }
}

$mdPath = Join-Path $OutDir '问答沉淀.md'
[IO.File]::WriteAllText($mdPath, $md.ToString(), (New-Object System.Text.UTF8Encoding($true)))

# ---- 汇总 ----
$sizeMb = [Math]::Round(((Get-Item $excelCsv).Length / 1MB), 2)
$mdMb = [Math]::Round(((Get-Item $mdPath).Length / 1MB), 2)
Write-Host ''
Write-Host ('导出完成：' + $rows.Count + ' 条问答') -ForegroundColor Green
Write-Host ("  问答总表.csv   $sizeMb MB（带 BOM，Excel 双击可直接打开）")
Write-Host ("  问答沉淀.md    $mdMb MB（按项目分组，一问一节）")
Write-Host ("  h2-export.log  H2 运行输出（出错时才需要看）")
Write-Host ''
Write-Host '注意：CSV 与 Markdown 里都含提问人姓名与项目名，交给客户前确认这些字段是否要保留。'
Write-Host ''
Pause
