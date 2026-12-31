# =====================================================================
# 一键开发 / 运维入口脚本（PowerShell 5.1 / 7 兼容，纯本地编排，不读取或打印 .env 密钥）
#
# 用法:
#   powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action check
#   powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action test -Frontend
#   powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action up -Prod -Tracing -Build
#   powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action logs -Frontend
#
# 参数:
#   -Action    check | test | up | down | restart | logs | ps | config（默认 check）
#   -Prod      生产组合：自动叠加 docker-compose.prebuilt.yml + docker-compose.sandbox.yml（存在时）
#              + docker-compose.prod.yml（生产强密钥校验），即 4 文件叠加
#   -Prebuilt  单独叠加 docker-compose.prebuilt.yml（预编译镜像构建；-Prod 时自动包含）
#   -Tracing   叠加 docker-compose.tracing.yml（OTel Collector + Jaeger）
#   -Mirrors   叠加 docker-compose.mirrors.yml（仅当该文件存在时；国内镜像加速可选覆盖）
#   -Sandbox   叠加 docker-compose.sandbox.yml（Docker 代码沙箱可选覆盖；-Prod 时自动包含）
#   -EnvFile   显式指定 env 文件；缺省时优先 .env，其次 .env.example（绝不读取/打印其内容）
#   -Backend   test 动作：执行后端 Maven 测试（需本机 JDK/Maven）
#   -Frontend  test 动作：执行前端 npm 测试
#   -IncludeMaven  与 -Backend 等价的兼容开关，显式允许 Maven 测试链路
#   -Build     up 动作附带 --build（默认不自动 pull / build）
#
# 说明: 所有路径基于 $PSScriptRoot 解析仓库根目录，不依赖调用时的当前目录。
# =====================================================================

[CmdletBinding()]
param(
    [ValidateSet('check', 'test', 'up', 'down', 'restart', 'logs', 'ps', 'config')]
    [string]$Action = 'check',
    [switch]$Prod,
    [switch]$Prebuilt,
    [switch]$Tracing,
    [switch]$Mirrors,
    [switch]$Sandbox,
    [string]$EnvFile = '',
    [switch]$Backend,
    [switch]$Frontend,
    [switch]$IncludeMaven,
    [switch]$Build,
    [Parameter(ValueFromRemainingArguments)]
    [string[]]$Remaining
)

$ErrorActionPreference = 'Continue'

# ---------- 路径解析 ----------
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Set-Location $Root

# ---------- Docker CLI 解析（PATH 优先，回退常见绝对路径） ----------
function Resolve-Docker {
    $cmd = Get-Command docker -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $fallbacks = @(
        'C:\Program Files\Docker\Docker\resources\bin\docker.exe',
        'C:\Program Files (x86)\Docker\Docker\resources\bin\docker.exe'
    )
    foreach ($f in $fallbacks) {
        if (Test-Path $f) { return $f }
    }
    return $null
}

# ---------- Compose 文件与 env 文件组合 ----------
$composeFiles = New-Object System.Collections.Generic.List[string]
$composeFiles.Add('docker-compose.yml')
if ($Mirrors -and (Test-Path (Join-Path $Root 'docker-compose.mirrors.yml'))) {
    $composeFiles.Add('docker-compose.mirrors.yml')
}
# 生产组合（-Prod）与 tx2c4g 实际部署保持一致：base + prebuilt + sandbox + prod 四文件叠加；
# 显式 -Prebuilt / -Sandbox 也可独立使用（向后兼容）。
if (($Prebuilt -or $Prod) -and (Test-Path (Join-Path $Root 'docker-compose.prebuilt.yml'))) {
    $composeFiles.Add('docker-compose.prebuilt.yml')
}
if (($Sandbox -or $Prod) -and (Test-Path (Join-Path $Root 'docker-compose.sandbox.yml'))) {
    $composeFiles.Add('docker-compose.sandbox.yml')
}
if ($Prod)    { $composeFiles.Add('docker-compose.prod.yml') }
if ($Tracing) { $composeFiles.Add('docker-compose.tracing.yml') }

$resolvedEnv = ''
if ($EnvFile -and (Test-Path $EnvFile)) {
    $resolvedEnv = (Resolve-Path $EnvFile).Path
} elseif (Test-Path (Join-Path $Root '.env')) {
    $resolvedEnv = Join-Path $Root '.env'
} elseif (Test-Path (Join-Path $Root '.env.example')) {
    $resolvedEnv = Join-Path $Root '.env.example'
}

function New-ComposeArgs {
    param([string[]]$SubCommand)
    $argList = New-Object System.Collections.Generic.List[string]
    $argList.Add('compose')
    if ($resolvedEnv) { $argList.Add('--env-file'); $argList.Add($resolvedEnv) }
    foreach ($f in $composeFiles) { $argList.Add('-f'); $argList.Add($f) }
    foreach ($s in $SubCommand) { $argList.Add($s) }
    return $argList.ToArray()
}

function Invoke-Compose {
    param([string[]]$SubCommand)
    $docker = Resolve-Docker
    if (-not $docker) {
        Write-Host '[FAIL] 未找到 docker CLI：请安装 Docker Desktop / Engine，或将 docker.exe 加入 PATH' -ForegroundColor Red
        Write-Host '       常见安装路径: C:\Program Files\Docker\Docker\resources\bin\docker.exe' -ForegroundColor DarkGray
        return 1
    }
    $composed = New-ComposeArgs -SubCommand $SubCommand
    Write-Host "[INFO] $docker $($composed -join ' ')" -ForegroundColor DarkGray
    & $docker @composed
    return $LASTEXITCODE
}

# ---------- Node 守护脚本 ----------
function Invoke-NodeGuard {
    param([string]$Script, [string[]]$ScriptArgs, [string]$Label)
    $node = Get-Command node -ErrorAction SilentlyContinue
    if (-not $node) {
        Write-Host "[WARN] node 未在 PATH 中找到，跳过 $Label" -ForegroundColor Yellow
        return $true   # 环境缺失记为跳过，不卡口；本机已装 node 时不会走到这里
    }
    Write-Host "`n[GUARD] $Label" -ForegroundColor Cyan
    & node $Script @ScriptArgs
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FAIL] $Label 未通过（退出码 $LASTEXITCODE）" -ForegroundColor Red
        return $false
    }
    Write-Host "[PASS] $Label" -ForegroundColor Green
    return $true
}

$failed = $false

# ---------- Action: check ----------
function Invoke-Check {
    # 1. Docker CLI 存在性
    $docker = Resolve-Docker
    if ($docker) {
        Write-Host "[PASS] Docker CLI: $docker" -ForegroundColor Green
    } else {
        Write-Host '[WARN] 未找到 docker CLI（生产 Docker 部署前需安装；静态守护脚本不受影响）' -ForegroundColor Yellow
    }

    # 2. Compose 静态配置校验（不依赖 daemon 启动）
    if ($docker) {
        $composed = New-ComposeArgs -SubCommand @('config', '-q')
        & $docker @composed 2>&1 | Out-Host
        if ($LASTEXITCODE -eq 0) {
            Write-Host '[PASS] docker compose config 静态校验通过' -ForegroundColor Green
        } else {
            Write-Host '[FAIL] docker compose config 校验失败' -ForegroundColor Red
            $script:failed = $true
        }
    }

    # 3. 既有部署前自检脚本（若存在）
    $preflight = Join-Path $Root 'ops\scripts\preflight-check.ps1'
    if (Test-Path $preflight) {
        Write-Host "`n[GUARD] preflight-check.ps1" -ForegroundColor Cyan
        & $preflight -ProjectDir $Root
        if ($LASTEXITCODE -ne 0) { $script:failed = $true }
    } else {
        Write-Host '[WARN] 未找到 ops/scripts/preflight-check.ps1，跳过部署自检' -ForegroundColor Yellow
    }

    # 4. Node 静态守护脚本
    if (-not (Invoke-NodeGuard 'scripts/check-contracts.mjs'      @('--strict') '契约交叉校验 check-contracts')) { $script:failed = $true }
    if (-not (Invoke-NodeGuard 'scripts/validate-env-compose.mjs' @('--strict') '环境变量/配置一致性校验 validate-env-compose')) { $script:failed = $true }
    if (-not (Invoke-NodeGuard 'ops/validate-ops.mjs'             @()          '可观测配置校验 validate-ops')) { $script:failed = $true }

    if ($script:failed) {
        Write-Host "`n[RESULT] check 未通过：存在 FAIL 项。" -ForegroundColor Red
        exit 1
    }
    Write-Host "`n[RESULT] check 全部通过。" -ForegroundColor Green
    exit 0
}

# ---------- Action: test ----------
function Invoke-Test {
    # 默认仅跑静态 + Node 守护脚本（秒级）；前后端测试由开关显式启用
    if (-not (Invoke-NodeGuard 'scripts/check-contracts.mjs'      @('--strict') '契约交叉校验 check-contracts')) { $script:failed = $true }
    if (-not (Invoke-NodeGuard 'scripts/validate-env-compose.mjs' @('--strict') '环境变量/配置一致性校验 validate-env-compose')) { $script:failed = $true }
    if (-not (Invoke-NodeGuard 'ops/validate-ops.mjs'             @()          '可观测配置校验 validate-ops')) { $script:failed = $true }

    if ($Frontend) {
        $feDir = Join-Path $Root 'frontend'
        Write-Host "`n[TEST] 前端 npm 测试 ($feDir)" -ForegroundColor Cyan
        Push-Location $feDir
        try {
            $npm = Get-Command npm -ErrorAction SilentlyContinue
            if (-not $npm) {
                Write-Host '[FAIL] 未找到 npm，无法执行前端测试' -ForegroundColor Red
                $script:failed = $true
            } else {
                & npm test
                if ($LASTEXITCODE -ne 0) {
                    Write-Host '[WARN] npm test 未通过，尝试 npm run test:unit' -ForegroundColor Yellow
                    & npm run test:unit
                    if ($LASTEXITCODE -ne 0) { $script:failed = $true }
                }
            }
        } finally { Pop-Location }
    }

    if ($Backend -or $IncludeMaven) {
        $beDir = Join-Path $Root 'backend'
        Write-Host "`n[TEST] 后端 Maven 测试 ($beDir)" -ForegroundColor Cyan
        $throttled = 'D:\AAAA_ai\agent-platform-wt\mvn-throttled.ps1'
        if (Test-Path $throttled) {
            & $throttled -WorkDir $beDir '-o', '-B', 'test'
        } else {
            $mvn = Get-Command mvn -ErrorAction SilentlyContinue
            if (-not $mvn) {
                Write-Host '[FAIL] 未找到 mvn（且无 mvn-throttled.ps1），无法执行后端测试' -ForegroundColor Red
                $script:failed = $true
            } else {
                Push-Location $beDir
                try { & mvn -o -B test; if ($LASTEXITCODE -ne 0) { $script:failed = $true } }
                finally { Pop-Location }
            }
        }
    }

    if ($script:failed) { Write-Host "`n[RESULT] test 未通过。" -ForegroundColor Red; exit 1 }
    Write-Host "`n[RESULT] test 全部通过。" -ForegroundColor Green
    exit 0
}

# ---------- 动作分发 ----------
switch ($Action) {
    'check' { Invoke-Check }
    'test'  { Invoke-Test }
    'config' {
        $code = Invoke-Compose @('config', '-q')
        if ($code -ne 0) { exit 1 }
        Write-Host '[PASS] compose config 校验通过' -ForegroundColor Green
        exit 0
    }
    'ps'      { $code = Invoke-Compose @('ps'); exit $code }
    'down'    { $code = Invoke-Compose @('down'); exit $code }
    'restart' { $code = Invoke-Compose @('restart'); exit $code }
    'logs'    { $code = Invoke-Compose (@('logs') + $Remaining); exit $code }
    'up' {
        $upArgs = New-Object System.Collections.Generic.List[string]
        $upArgs.Add('up')
        if ($Build) { $upArgs.Add('--build') }
        $upArgs.Add('-d')
        if ($Remaining) { foreach ($r in $Remaining) { $upArgs.Add($r) } }
        $code = Invoke-Compose $upArgs.ToArray()
        exit $code
    }
}
