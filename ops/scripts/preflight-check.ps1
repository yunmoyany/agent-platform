# =====================================================================
# 部署前自检脚本（Windows / PowerShell 5.1+，纯只读检查，不修改任何文件）
#
# 用法:
#   powershell -ExecutionPolicy Bypass -File ops/scripts/preflight-check.ps1 [-ProjectDir <repo-root>]
#
# 检查项:
#   1. java / mvn / node / docker compose 可用性（缺失仅 WARN，不抛未捕获异常）
#   2. .env 是否存在、必填键是否非空（只判断键与是否为空，绝不回显密钥值）；
#      命中内置默认/占位密码时给出 WARN 提醒生产修改
#   3. `docker compose config -q` compose 语法校验：基础文件必检，存在的
#      可选 override 文件（prebuilt / tracing / prod）叠加校验（不依赖 daemon 启动）
#   4. 项目所在磁盘剩余空间
#   5. 端口 8080 / 8083 / 3306 / 6379 本机占用冲突检测
#
# 退出码: 0 = 无 FAIL（允许存在 WARN）；1 = 存在 FAIL 项。
# =====================================================================

[CmdletBinding()]
param(
    [string]$ProjectDir
)

$ErrorActionPreference = 'Continue'

if (-not $ProjectDir) {
    $ProjectDir = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}
$ProjectDir = (Resolve-Path $ProjectDir).Path

$script:Results = New-Object System.Collections.Generic.List[object]

function Add-Result {
    param([string]$Level, [string]$Message)
    $script:Results.Add([pscustomobject]@{ Level = $Level; Message = $Message })
}

function Write-Section { param([string]$Title) Write-Host "`n=== $Title ===" -ForegroundColor Cyan }

# ---------- 1. 工具链可用性 ----------
function Test-Tool {
    param(
        [string]$Name,
        [string[]]$VersionArgs,
        [string]$Label
    )
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if (-not $cmd) {
        Add-Result 'WARN' "$Label 未在 PATH 中找到（本机开发/构建可能受限，生产 Docker 部署可忽略）。"
        return
    }
    try {
        $raw = & $Name @VersionArgs 2>&1 | Select-Object -First 1
        $versionLine = ($raw | Out-String).Trim()
        if ($LASTEXITCODE -eq 0) {
            Add-Result 'PASS' "$Label 可用: $versionLine"
        } else {
            Add-Result 'WARN' "$Label 命令执行返回非零退出码: $versionLine"
        }
    } catch {
        Add-Result 'WARN' "$Label 调用异常: $($_.Exception.Message)"
    }
}

Write-Section '1. 工具链可用性'
Test-Tool -Name 'java'  -VersionArgs @('-version') -Label 'JDK'
Test-Tool -Name 'mvn'   -VersionArgs @('-v')       -Label 'Maven'
Test-Tool -Name 'node'  -VersionArgs @('-v')      -Label 'Node.js'

$dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
if ($dockerCmd) {
    try {
        $composeVer = & docker compose version 2>&1 | Select-Object -First 1
        if ($LASTEXITCODE -eq 0) {
            Add-Result 'PASS' "Docker Compose 可用: $(($composeVer | Out-String).Trim())"
        } else {
            Add-Result 'WARN' "docker compose 子命令不可用: $(($composeVer | Out-String).Trim())"
        }
    } catch {
        Add-Result 'WARN' "docker compose 调用异常: $($_.Exception.Message)"
    }
} else {
    Add-Result 'WARN' 'docker 未在 PATH 中找到（跳过 compose 校验；生产 Docker 部署请先安装 Docker Desktop / Engine）。'
}

# ---------- 2. .env 与必填键 ----------
Write-Section '2. 环境变量 (.env) 检查'

$requiredKeys = @(
    'MYSQL_ROOT_PASSWORD',
    'MYSQL_PASSWORD',
    'REDIS_PASSWORD',
    'JWT_SECRET',
    'CRYPTO_SECRET'
)

# 内置开发默认值 / 占位弱密码片段（仅做子串命中，命中即 WARN；不回显具体值）
$weakPatterns = @(
    'AgentRoot#2026!',
    'AgentDb#2026!',
    'AgentRedis#2026!',
    'AgentReadOnly#2026!',
    'AgentPlatformJwtSecretKeyForHS256SignatureAtLeast64BytesLong2026!',
    'AgentPlatformAes256SecretKey2026',
    'change_me',
    'your_dashscope_api_key',
    'admin123'
)

$envPath = Join-Path $ProjectDir '.env'
$envValues = @{}

if (-not (Test-Path $envPath)) {
    Add-Result 'WARN' '.env 文件不存在；可从 .env.example 复制后填写（.env 不纳入 Git）。'
} else {
    foreach ($line in Get-Content -LiteralPath $envPath) {
        $trimmed = $line.Trim()
        if ([string]::IsNullOrWhiteSpace($trimmed) -or $trimmed.StartsWith('#')) { continue }
        $eq = $trimmed.IndexOf('=')
        if ($eq -le 0) { continue }
        $key = $trimmed.Substring(0, $eq).Trim()
        $val = $trimmed.Substring($eq + 1).Trim().Trim('"').Trim("'")
        $envValues[$key] = $val
    }
    Add-Result 'PASS' '.env 已加载（密钥值不回显）。'

    foreach ($key in $requiredKeys) {
        if (-not $envValues.ContainsKey($key) -or [string]::IsNullOrWhiteSpace($envValues[$key])) {
            Add-Result 'FAIL' "必填键 $key 缺失或为空，请在 .env 中填写。"
        } else {
            $isWeak = $false
            foreach ($pat in $weakPatterns) {
                if ($envValues[$key] -like "*$pat*") { $isWeak = $true; break }
            }
            if ($isWeak) {
                Add-Result 'WARN' "$key 使用了内置默认/占位弱密码，生产环境必须替换为高强度随机值。"
            } else {
                Add-Result 'PASS' "必填键 $key 已配置（非空）。"
            }
        }
    }

    # 可选但启用 RAG 时建议配置的键，缺失仅提醒
    if (-not $envValues.ContainsKey('EMBEDDING_API_KEY') -or [string]::IsNullOrWhiteSpace($envValues['EMBEDDING_API_KEY'])) {
        Add-Result 'WARN' 'EMBEDDING_API_KEY 未配置：启用知识库 RAG 检索前需填入阿里云百炼 DashScope Key。'
    }
}

# ---------- 3. compose 语法校验 ----------
Write-Section '3. Docker Compose 配置校验'

# Compose check matrix: the base file is mandatory; optional override files are
# stacked on top of it only when present on disk. prebuilt/tracing/prod files
# are overrides (they only patch specific services), so none can be validated
# standalone. A validation failure in prebuilt/tracing fails the check; the prod
# override is optional, so its failure only warns (production still needs its
# strong-secret env vars configured out of band).
$composeChecks = @(
    @{ Label = '基础 docker-compose.yml';                Files = @('docker-compose.yml');                                   FailOnError = $true  },
    @{ Label = 'docker-compose.yml + prebuilt 覆盖文件'; Files = @('docker-compose.yml', 'docker-compose.prebuilt.yml'); FailOnError = $true  },
    @{ Label = 'docker-compose.yml + tracing 覆盖文件';  Files = @('docker-compose.yml', 'docker-compose.tracing.yml');  FailOnError = $true  },
    @{ Label = 'docker-compose.yml + prod 覆盖文件';     Files = @('docker-compose.yml', 'docker-compose.prod.yml');     FailOnError = $false }
)

function Test-ComposeConfig {
    param(
        [string[]]$FileNames,
        [string]$Label,
        [bool]$FailOnError
    )
    # Skip override files that do not exist yet.
    foreach ($f in $FileNames) {
        if (-not (Test-Path (Join-Path $ProjectDir $f))) { return }
    }

    $composeArgs = @('compose')
    # Feed the example env file so validation never depends on the real .env
    # (whose secrets must not be read or echoed); compose ${VAR:-default}
    # fallbacks cover anything the example template leaves empty.
    if (Test-Path (Join-Path $ProjectDir '.env.example')) {
        $composeArgs += @('--env-file', '.env.example')
    }
    foreach ($f in $FileNames) { $composeArgs += @('-f', $f) }
    $composeArgs += @('config', '-q')

    try {
        $out = & docker @composeArgs 2>&1
        if ($LASTEXITCODE -eq 0) {
            Add-Result 'PASS' "$Label compose 配置校验通过。"
        } else {
            $detail = ($out | Out-String).Trim()
            if ($FailOnError) {
                Add-Result 'FAIL' "$Label compose 校验失败: $detail"
            } else {
                Add-Result 'WARN' "$Label compose 校验未通过（可选文件；若启用生产编排请先配齐强密钥等环境变量）: $detail"
            }
        }
    } catch {
        if ($FailOnError) {
            Add-Result 'FAIL' "$Label compose 校验异常: $($_.Exception.Message)"
        } else {
            Add-Result 'WARN' "$Label compose 校验异常（可选文件）: $($_.Exception.Message)"
        }
    }
}

if ($dockerCmd) {
    Push-Location $ProjectDir
    try {
        foreach ($check in $composeChecks) {
            Test-ComposeConfig -FileNames $check.Files -Label $check.Label -FailOnError $check.FailOnError
        }
    } finally {
        Pop-Location
    }
} else {
    Add-Result 'WARN' 'docker 不可用，跳过 compose 语法校验。'
}

# ---------- 4. 磁盘剩余空间 ----------
Write-Section '4. 磁盘空间检查'
try {
    $qualifier = (Split-Path $ProjectDir -Qualifier)
    $disk = Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='$qualifier'"
    $freeGb = [math]::Round($disk.FreeSpace / 1GB, 2)
    if ($freeGb -lt 5) {
        Add-Result 'WARN' "项目所在磁盘剩余空间 ${freeGb}GB，低于 5GB，建议清理后再构建/部署。"
    } else {
        Add-Result 'PASS' "项目所在磁盘剩余空间 ${freeGb}GB。"
    }
} catch {
    Add-Result 'WARN' "磁盘空间读取失败: $($_.Exception.Message)"
}

# ---------- 5. 端口占用冲突检测 ----------
Write-Section '5. 端口占用检测（127.0.0.1）'
$ports = @(8080, 8083, 3306, 6379)
foreach ($port in $ports) {
    try {
        $busy = Test-NetConnection -ComputerName 127.0.0.1 -Port $port -InformationLevel Quiet -WarningAction SilentlyContinue
        if ($busy) {
            Add-Result 'WARN' "端口 $port 已被占用；若为本项目既有容器/进程可忽略，否则需释放后再启动。"
        } else {
            Add-Result 'PASS' "端口 $port 空闲。"
        }
    } catch {
        Add-Result 'WARN' "端口 $port 检测异常: $($_.Exception.Message)"
    }
}

# ---------- 汇总 ----------
Write-Section '自检汇总'
$passCount = ($script:Results | Where-Object Level -eq 'PASS').Count
$warnCount = ($script:Results | Where-Object Level -eq 'WARN').Count
$failCount = ($script:Results | Where-Object Level -eq 'FAIL').Count

foreach ($r in $script:Results) {
    switch ($r.Level) {
        'PASS' { Write-Host "[PASS] $($r.Message)" -ForegroundColor Green }
        'WARN' { Write-Host "[WARN] $($r.Message)" -ForegroundColor Yellow }
        'FAIL' { Write-Host "[FAIL] $($r.Message)" -ForegroundColor Red }
    }
}

Write-Host "`n合计: PASS=$passCount  WARN=$warnCount  FAIL=$failCount" -ForegroundColor White

if ($failCount -gt 0) {
    Write-Host '自检未通过：存在 FAIL 项，请先修复后再部署。' -ForegroundColor Red
    exit 1
}
if ($warnCount -gt 0) {
    Write-Host '自检通过（含 WARN 提醒），可继续部署流程。' -ForegroundColor Yellow
} else {
    Write-Host '自检全部通过。' -ForegroundColor Green
}
exit 0
