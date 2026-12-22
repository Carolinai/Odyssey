<#
  组装「免预装 Node」的便携内核目录。

  产出目录默认 ./harness-dist，结构是：

    harness-dist/
      node/node.exe|node                 便携 Node 运行时（只拷可执行文件，不需要 npm）
      dsh/node_modules/@deepseek-ai/dsh  从 npm 装出来的一份干净 dsh
      harness-info.txt                   版本与来源留痕

  之后用  mvn -Pportable -DskipTests package  把它复制进 target/harness/，
  与 wms-analyzer.jar 放在一起交付 —— 目标机器上就不用装 Node 了。

  为什么要单独一个目录、而不是直接写 target/：mvn clean 会清掉 target/，
  而这个目录是要跨 clean 复用的。它已在 .gitignore 里。

  例：
    powershell -ExecutionPolicy Bypass -File scripts/make-portable-harness.ps1
    powershell -ExecutionPolicy Bypass -File scripts/make-portable-harness.ps1 -Output D:\dist\harness
    powershell -ExecutionPolicy Bypass -File scripts/make-portable-harness.ps1 -NodeSource C:\node\node.exe
#>
[CmdletBinding()]
param(
    # 产出目录（相对路径按仓库根算）
    [string]$Output = "harness-dist",
    # dsh 版本；必须与开发/联调时用的是同一条线，否则协议可能对不上
    [string]$DshVersion = "0.1.7-rc.2",
    # 便携 node 的来源：可执行文件本身，或放着它的目录；留空则自动探测当前机器的 node
    [string]$NodeSource = "",
    # 复制哪一份 node 运行时：win | linux；留空按当前系统判断（即"给本机平台打包"）
    [string]$Platform = "",
    # 跳过最后的自检（不建议：自检正是"这个包到底能不能跑"的唯一证据）
    [switch]$SkipVerify,
    # 强制重装 dsh 包（默认已有同版本就直接复用，省掉重下几百 MB）
    [switch]$Force
)

$ErrorActionPreference = "Stop"

function Info($m) { Write-Host "  $m" }
function Step($m) { Write-Host ""; Write-Host "== $m" -ForegroundColor Cyan }
function Fail($m) { Write-Host ""; Write-Host "[错误] $m" -ForegroundColor Red; exit 1 }

# 跑外部命令（node / npm / dsh）时临时把 ErrorActionPreference 压成 Continue。
# 原因：Windows PowerShell 5.1 下，被 2>&1 重定向的原生命令只要往 stderr 写一行，
# 那一行就会被包成 ErrorRecord，配合 Stop 直接中断脚本 —— npm 打一行 warning
# 就足以让整个组装失败（而 .bat 里默认调的就是 5.1 的 powershell）。
# 真错误仍然由 $LASTEXITCODE 与 Test-Path 判定，所以放宽这里不会漏掉它们。
function Invoke-Native {
    param([Parameter(Mandatory)][scriptblock]$Command)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try { & $Command } finally { $ErrorActionPreference = $prev }
}

# 仓库根 = 本脚本所在目录的上一级
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $repoRoot "pom.xml"))) { Fail "找不到 pom.xml，这个脚本要放在仓库的 scripts/ 下。" }

if (-not [System.IO.Path]::IsPathRooted($Output)) { $Output = Join-Path $repoRoot $Output }
$Output = [System.IO.Path]::GetFullPath($Output)

$isWindowsHost = $true
if ($PSVersionTable.PSVersion.Major -ge 6) { $isWindowsHost = $IsWindows }
if ([string]::IsNullOrWhiteSpace($Platform)) { $Platform = if ($isWindowsHost) { "win" } else { "linux" } }
$Platform = $Platform.ToLowerInvariant()
if ($Platform -ne "win" -and $Platform -ne "linux") { Fail "-Platform 只认 win 或 linux，收到：$Platform" }

$nodeExeName = if ($Platform -eq "win") { "node.exe" } else { "node" }
$dshEntryRel = "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js"

Write-Host ""
Write-Host "组装便携内核：$Output" -ForegroundColor White
Info "目标平台   : $Platform"
Info "dsh 版本   : $DshVersion"

# ---------------------------------------------------------------- 1. 便携 Node
Step "1/4 便携 Node 运行时"

function Resolve-NodeExe {
    param([string]$Hint, [string]$WantName)
    if (-not [string]::IsNullOrWhiteSpace($Hint)) {
        if (Test-Path $Hint -PathType Leaf) { return (Get-Item $Hint).FullName }
        if (Test-Path $Hint -PathType Container) {
            $c = Join-Path $Hint $WantName
            if (Test-Path $c) { return (Get-Item $c).FullName }
            Fail "在 $Hint 里找不到 $WantName"
        }
        Fail "NodeSource 指向的路径不存在：$Hint"
    }
    # 自动探测：问 node 自己"你在哪"。PATH 里那个很可能是 .cmd 包装器
    # （DSH Desktop 就装了一个），而 process.execPath 永远是真正的可执行文件。
    $probe = Get-Command node -ErrorAction SilentlyContinue
    if (-not $probe) { Fail "PATH 里没有 node，无法自动探测。请用 -NodeSource 指定便携 node 的位置（要求 Node >= 24）。" }
    $real = Invoke-Native { & node -p "process.execPath" 2>$null }
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($real)) {
        Fail "探测 node 的真实路径失败，请用 -NodeSource 显式指定。"
    }
    return $real.Trim()
}

$srcNode = Resolve-NodeExe -Hint $NodeSource -WantName $nodeExeName
Info "来源       : $srcNode"
$nodeVer = Invoke-Native { & $srcNode --version 2>$null }
if ($LASTEXITCODE -ne 0) { Fail "拷来的 node 跑不起来：$srcNode" }
Info "版本       : $nodeVer"
$major = [int](($nodeVer -replace '^v', '') -split '\.')[0]
if ($major -lt 24) {
    # 不直接失败：也许用户就是要用一个已知可用的旧版；但必须显眼地说出来
    Write-Host "  [警告] 内核要求 Node >= 24，这份是 $nodeVer —— 出了怪问题先怀疑这里。" -ForegroundColor Yellow
}

$nodeDir = Join-Path $Output "node"
New-Item -ItemType Directory -Force -Path $nodeDir | Out-Null
$dstNode = Join-Path $nodeDir $nodeExeName
Copy-Item -LiteralPath $srcNode -Destination $dstNode -Force
Info "已拷到     : node/$nodeExeName  ($([math]::Round((Get-Item $dstNode).Length / 1MB, 1)) MB)"
Info "只拷可执行文件：内核只被当作 `$node bin.js` 调用，用不到 npm。"

# ---------------------------------------------------------------- 2. dsh 包
Step "2/4 dsh 包（从 npm 装一份干净的）"

$dshDir = Join-Path $Output "dsh"
$installedPkg = Join-Path $dshDir "node_modules/@deepseek-ai/dsh/package.json"
$installedVer = $null
if (Test-Path $installedPkg) {
    $installedVer = (Get-Content $installedPkg -Raw | ConvertFrom-Json).version
}

if (-not $Force -and $installedVer -eq $DshVersion) {
    Info "复用已有安装：dsh/ 里已经是 $installedVer（要重装加 -Force）"
} else {
    if ($installedVer) { Info "已有版本是 $installedVer，与要求的 $DshVersion 不一致，重装" }
    if (Test-Path $dshDir) {
        Info "清掉上一次的安装结果：dsh/"
        Remove-Item -LiteralPath $dshDir -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $dshDir | Out-Null

    $npm = Get-Command npm -ErrorAction SilentlyContinue
    if (-not $npm) { Fail "PATH 里没有 npm，装不了 dsh 包。请先装 Node/npm，或在目标平台的机器上组装这个包。" }

    # 为什么不用桌面版自带的那份 dsh：那份是桌面应用改造过的（多出 react-dom、
    # dsh-desktop-* 等 90 个依赖），既大又和这里的用法无关。从 npm 装才能拿到干净的一条线。
    Info "npm install @deepseek-ai/dsh@$DshVersion  →  dsh/  （500 多个包，要几分钟）"
    Invoke-Native {
        & npm install --prefix $dshDir "@deepseek-ai/dsh@$DshVersion" --omit=dev --no-audit --no-fund --loglevel=error 2>&1 |
            ForEach-Object { if ("$_".Trim()) { Write-Host "      $_" } }
    }
    if ($LASTEXITCODE -ne 0) {
        Fail "npm install 失败（退出码 $LASTEXITCODE）。检查网络能否访问 npm 源，或换 -DshVersion。"
    }
}

$dshEntry = Join-Path $Output $dshEntryRel
if (-not (Test-Path $dshEntry)) { Fail "装完了但找不到入口：$dshEntryRel —— 这个版本可能改了目录结构。" }
Info "入口       : $dshEntryRel"
$dshPkg = Get-Content (Join-Path $dshDir "node_modules/@deepseek-ai/dsh/package.json") -Raw | ConvertFrom-Json
Info "实际版本   : $($dshPkg.version)"

# 原生模块决定这份包能不能跨平台拷 —— 实测 dsh 里确实有（node-pty / koffi / sharp / sherpa-onnx 等），
# 而且都是 win-x64 的二进制，所以换平台必须重装，不能靠拷目录
$nativeAddons = Get-ChildItem (Join-Path $dshDir "node_modules") -Recurse -Filter *.node -ErrorAction SilentlyContinue
if ($nativeAddons) {
    $owners = $nativeAddons | ForEach-Object {
        $rel = $_.FullName.Substring($dshDir.Length + 1)
        (($rel -split 'node_modules\\')[-1] -split '\\')[0]
    } | Group-Object | Sort-Object Count -Descending
    Write-Host "  [重要] 这份 dsh 里有 $($nativeAddons.Count) 个原生模块（*.node），node_modules 不是纯 JS：" -ForegroundColor Yellow
    Write-Host "         它只适用于 $Platform + 本机架构。换平台（例如要发 Linux）得在那个平台上重跑本脚本。" -ForegroundColor Yellow
    $owners | Select-Object -First 6 | ForEach-Object { Write-Host "           $($_.Count)x $($_.Name)" }
} else {
    Info "没有原生模块（*.node）：node_modules 是纯 JS，理论上可跨平台复用。"
}

# ---------------------------------------------------------------- 3. 自检
Step "3/4 自检：用包内的 node + 包内的 dsh 真的跑一次"

if ($SkipVerify) {
    Write-Host "  [跳过] -SkipVerify" -ForegroundColor Yellow
} else {
    $overlay = Join-Path $repoRoot "dsh/dsh-readonly.patch.yml"
    if (-not (Test-Path $overlay)) { Fail "找不到只读覆盖层：dsh/dsh-readonly.patch.yml" }

    # 特意用一个干净的 DSH_HOME：部署机器上就是这个状态，
    # 借开发机现成的 harness 状态跑通说明不了问题。
    $probeHome = Join-Path $Output ".dsh-probe-home"
    if (Test-Path $probeHome) { Remove-Item -LiteralPath $probeHome -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $probeHome | Out-Null

    $prevHome = $env:DSH_HOME
    $prevMode = $env:DSH_PERMISSION_MODE
    $prevNoColor = $env:NO_COLOR
    try {
        $env:DSH_HOME = $probeHome
        $env:DSH_PERMISSION_MODE = "read-only"
        $env:NO_COLOR = "1"
        Info "DSH_HOME   : 空目录（模拟部署机）"
        $dump = Invoke-Native { & $dstNode $dshEntry --profile acp --dump-config --patch $overlay 2>&1 }
        $code = $LASTEXITCODE
    } finally {
        $env:DSH_HOME = $prevHome
        $env:DSH_PERMISSION_MODE = $prevMode
        $env:NO_COLOR = $prevNoColor
    }

    if ($code -ne 0) {
        Write-Host ""
        ($dump | Select-Object -Last 20) | ForEach-Object { Write-Host "      $_" }
        Fail "自检失败：包内的 node+dsh 跑不起来（退出码 $code）。这份包别发出去。"
    }

    $dumpText = $dump -join "`n"
    $disabled = ([regex]::Matches($dumpText, '(?m)^\s*disabled: true')).Count
    Info "退出码     : 0（内核接受了这层只读覆盖补丁）"
    Info "被禁用的行 : $disabled"
    if ($disabled -lt 20) { Fail "只读覆盖层生效的行数只有 $disabled，明显不对（至少几十行）。别发这份包。" }
    # 抽查几个最要紧的写/执行行确实被关掉了
    foreach ($id in @("tool-bash", "tool-pwsh", "tool-fs-search", "agent-instructions", "tool-web")) {
        if ($dumpText -notmatch "(?m)^- id: $([regex]::Escape($id))\s*$") {
            Write-Host "  [警告] 覆盖层里的 $id 没出现在合成结果里 —— 内核版本可能变了，值得复核。" -ForegroundColor Yellow
        }
    }
    Remove-Item -LiteralPath $probeHome -Recurse -Force -ErrorAction SilentlyContinue
}

# ---------------------------------------------------------------- 4. 留痕
Step "4/4 写留痕文件"

$info = @(
    "wms-analyzer 便携内核（免预装 Node）",
    "",
    "组装时间   : $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')",
    "目标平台   : $Platform",
    "Node       : $nodeVer  (node/$nodeExeName)",
    "Node 来源  : $srcNode",
    "dsh        : $($dshPkg.version)  ($dshEntryRel)",
    "dsh 来源   : npm install @deepseek-ai/dsh@$DshVersion",
    "",
    "启动脚本会在这个目录存在时自动把这两项指过来：",
    "  app.dsh.node-path = <交付目录>/harness/node/$nodeExeName",
    "  app.dsh.entry     = <交付目录>/harness/$dshEntryRel",
    "所以目标机器上不需要装 Node。要覆盖这两项，在命令行上再传一次同名参数即可",
    "（启动脚本发现你传了 app.dsh.* 就不再自动指定，所以一定以你传的为准）。",
    "",
    "dsh 是 MIT 许可的 DeepSeek Harness（https://www.npmjs.com/package/@deepseek-ai/dsh），",
    "本目录是其未修改的发行版拷贝，随本工程一起分发。"
)
$infoPath = Join-Path $Output "harness-info.txt"
# UTF-8 无 BOM：Windows 记事本与 Linux 都能直接看
[System.IO.File]::WriteAllText($infoPath, ($info -join "`r`n") + "`r`n", (New-Object System.Text.UTF8Encoding($false)))
Info "已写       : harness-info.txt"

$totalMb = [math]::Round((Get-ChildItem $Output -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)
$nodeMb = [math]::Round((Get-Item $dstNode).Length / 1MB, 1)
$dshMb = [math]::Round((Get-ChildItem $dshDir -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)

Write-Host ""
Write-Host "完成：$Output" -ForegroundColor Green
Info "总体积     : $totalMb MB   (node $nodeMb MB + dsh $dshMb MB)"
Write-Host ""
Write-Host "下一步：mvn -Pportable -DskipTests package" -ForegroundColor White
Write-Host "        打完包后 target/harness/ 就在 jar 旁边，整个 target/ 拷到服务器即可。" -ForegroundColor White
Write-Host ""
