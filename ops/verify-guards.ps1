# =====================================================================
# 本地三层门禁串行校验：Node 静态守护脚本 + docker compose 静态配置校验。
#
# 用法:
#   powershell -ExecutionPolicy Bypass -File ops/verify-guards.ps1
#
# 流程:
#   1. node scripts/check-contracts.mjs --strict
#   2. node scripts/validate-env-compose.mjs --strict
#   3. node ops/validate-ops.mjs
#   4. docker compose config -q 静态校验：基础文件；+tracing；+mirrors（若存在）；+sandbox（若存在）；+prebuilt（若存在）；
#      +prod；生产 4 文件叠加（base+prebuilt+sandbox+prod，并断言 prod 安全开关生效）
#
# 任一环节非零退出码：立即打印失败项并以非零码退出；全部通过打印 ALL GUARDS PASSED 并 exit 0。
# 纯只读检查：不启动容器、不执行测试构建、不读取/打印 .env 密钥内容。
# =====================================================================

[CmdletBinding()]
param()

$ErrorActionPreference = 'Continue'
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Set-Location $Root

$failed = $false

function Resolve-Docker {
    $cmd = Get-Command docker -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $fallbacks = @(
        'C:\Program Files\Docker\Docker\resources\bin\docker.exe',
        'C:\Program Files (x86)\Docker\Docker\resources\bin\docker.exe'
    )
    foreach ($f in $fallbacks) { if (Test-Path $f) { return $f } }
    return $null
}

function Invoke-NodeGuard {
    param([string]$Script, [string[]]$ScriptArgs, [string]$Label)
    $node = Get-Command node -ErrorAction SilentlyContinue
    if (-not $node) {
        Write-Host "[FAIL] 未找到 node，无法执行 $Label" -ForegroundColor Red
        return $false
    }
    Write-Host "`n[GUARD] $Label" -ForegroundColor Cyan
    & node $Script @ScriptArgs
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FAIL] $Label 退出码 $LASTEXITCODE" -ForegroundColor Red
        return $false
    }
    Write-Host "[PASS] $Label" -ForegroundColor Green
    return $true
}

# ---------- 1~3. Node 守护脚本 ----------
if (-not (Invoke-NodeGuard 'scripts/check-contracts.mjs'      @('--strict') '契约交叉校验 check-contracts')) { $failed = $true }
if (-not (Invoke-NodeGuard 'scripts/validate-env-compose.mjs' @('--strict') '环境变量/配置一致性校验 validate-env-compose')) { $failed = $true }
if (-not (Invoke-NodeGuard 'ops/validate-ops.mjs'             @()          '可观测配置校验 validate-ops')) { $failed = $true }

# ---------- 4. Compose 静态配置校验 ----------
$docker = Resolve-Docker
if (-not $docker) {
    Write-Host "`n[WARN] 未找到 docker CLI，跳过 compose 静态配置校验（守护脚本结果仍有效）" -ForegroundColor Yellow
} else {
    $envFile = if (Test-Path (Join-Path $Root '.env')) { Join-Path $Root '.env' } else { Join-Path $Root '.env.example' }
    # prod 组合要求 .env 提供全部生产必填变量；本地开发 .env 往往只含开发配置，
    # 故 prod 静态校验统一用 .env.example 占位（实际密钥强度由启动期 SecuritySecretStrengthChecker 校验）。
    $prodEnvFile = if (Test-Path (Join-Path $Root '.env.example')) { Join-Path $Root '.env.example' } else { $envFile }

    $composeChecks = @(
        @{ Label = '基础 docker-compose.yml';              Files = @('docker-compose.yml') },
        @{ Label = 'docker-compose.yml + tracing 覆盖';     Files = @('docker-compose.yml', 'docker-compose.tracing.yml') },
        @{ Label = 'docker-compose.yml + mirrors 覆盖';    Files = @('docker-compose.yml', 'docker-compose.mirrors.yml') },
        @{ Label = 'docker-compose.yml + sandbox 覆盖';    Files = @('docker-compose.yml', 'docker-compose.sandbox.yml') },
        @{ Label = 'docker-compose.yml + prebuilt 覆盖';   Files = @('docker-compose.yml', 'docker-compose.prebuilt.yml') },
        @{ Label = 'docker-compose.yml + prod 覆盖';       Files = @('docker-compose.yml', 'docker-compose.prod.yml'); Prod = $true },
        @{ Label = '生产 4 文件叠加（base+prebuilt+sandbox+prod）'; Files = @('docker-compose.yml', 'docker-compose.prebuilt.yml', 'docker-compose.sandbox.yml', 'docker-compose.prod.yml'); Prod = $true }
    )

    foreach ($check in $composeChecks) {
        # 可选覆盖文件缺失时跳过（mirrors 为可选叠加层）
        $missing = $false
        foreach ($f in $check.Files) {
            if (-not (Test-Path (Join-Path $Root $f))) { $missing = $true; break }
        }
        if ($missing) { continue }

        $argList = New-Object System.Collections.Generic.List[string]
        $argList.Add('compose')
        $argList.Add('--env-file'); $argList.Add($(if ($check.ContainsKey('Prod') -and $check.Prod) { $prodEnvFile } else { $envFile }))
        foreach ($f in $check.Files) { $argList.Add('-f'); $argList.Add($f) }
        $argList.Add('config'); $argList.Add('-q')

        Write-Host "`n[GUARD] $($check.Label)" -ForegroundColor Cyan
        & $docker @($argList.ToArray()) 2>&1 | Out-Host
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[FAIL] $($check.Label) 校验失败（退出码 $LASTEXITCODE）" -ForegroundColor Red
            $failed = $true
        } else {
            Write-Host "[PASS] $($check.Label)" -ForegroundColor Green
        }
    }

    # 生产 4 文件叠加的语义断言：确认 prod 安全开关没有被覆盖层冲掉。
    $prodFiles = @('docker-compose.yml', 'docker-compose.prebuilt.yml', 'docker-compose.sandbox.yml', 'docker-compose.prod.yml')
    $prodMissing = $false
    foreach ($f in $prodFiles) { if (-not (Test-Path (Join-Path $Root $f))) { $prodMissing = $true; break } }
    if (-not $prodMissing) {
        $renderArgs = New-Object System.Collections.Generic.List[string]
        $renderArgs.Add('compose')
        $renderArgs.Add('--env-file'); $renderArgs.Add($prodEnvFile)
        foreach ($f in $prodFiles) { $renderArgs.Add('-f'); $renderArgs.Add($f) }
        $renderArgs.Add('config')
        Write-Host "`n[GUARD] 生产 4 文件叠加安全开关断言" -ForegroundColor Cyan
        $rendered = (& $docker @($renderArgs.ToArray()) 2>&1 | Out-String)
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[FAIL] 生产 4 文件叠加 config 渲染失败（退出码 $LASTEXITCODE）" -ForegroundColor Red
            $failed = $true
        } else {
            # 仅断言 prod override 中硬编码、不可被 .env 覆盖的安全开关；
            # DEMO_ADMIN_ENABLED 在 prod override 中是可被 .env 显式覆盖的默认值（默认 false），不在此强制断言。
            $required = @(
                @{ Name = 'SPRING_PROFILES_ACTIVE: prod'; Pattern = 'SPRING_PROFILES_ACTIVE:\s*"?prod"?' },
                @{ Name = 'ENFORCE_STRONG_SECRETS: "true"'; Pattern = 'ENFORCE_STRONG_SECRETS:\s*"?true"?' }
            )
            $missingSwitch = $false
            foreach ($r in $required) {
                if ($rendered -match $r.Pattern) {
                    Write-Host "[PASS] $($r.Name)" -ForegroundColor Green
                } else {
                    Write-Host "[FAIL] 生产 4 文件叠加缺少 $($r.Name)" -ForegroundColor Red
                    $missingSwitch = $true
                    $failed = $true
                }
            }
            if (-not $missingSwitch) {
                Write-Host "[PASS] 生产 4 文件叠加安全开关断言" -ForegroundColor Green
            }
        }
    }
}

Write-Host ''
if ($failed) {
    Write-Host 'GUARDS FAILED：存在未通过的门禁项，请按上述 FAIL 信息修复。' -ForegroundColor Red
    exit 1
}
Write-Host 'ALL GUARDS PASSED' -ForegroundColor Green
exit 0
