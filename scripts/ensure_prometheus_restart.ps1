#requires -Version 7.0
<#
.SYNOPSIS
    确保 aiops-prometheus 使用 unless-stopped 重启策略并处于运行状态。

.DESCRIPTION
    Docker Desktop / 引擎重启后，restart=no 的容器不会自动拉起；本脚本幂等执行：
    1. 校验容器存在；
    2. 把重启策略设为 unless-stopped；
    3. 容器未运行时启动它；
    4. 等待 /-/ready 返回 200，失败则非零退出。

    注意：Docker Desktop 本身必须先运行；容器策略无法在引擎未启动时生效。
#>
param(
    [string]$ContainerName = 'aiops-prometheus',
    [string]$ReadyUrl = 'http://127.0.0.1:9090/-/ready',
    [int]$ReadyTimeoutSeconds = 20
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Invoke-Docker {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$DockerArgs)
    & docker @DockerArgs
}

$inspectFormat = '{{.State.Running}}|{{.HostConfig.RestartPolicy.Name}}'
$inspect = Invoke-Docker inspect $ContainerName --format $inspectFormat 2>$null
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace(($inspect -join ''))) {
    # 首次部署：Milvus compose 已创建 milvus 网络，但不再包含旧 prometheus 服务。
    # 这里按当前项目的口径创建独立容器，避免 README 的 4 容器栈缺掉指标采集。
    $network = Invoke-Docker network inspect milvus --format '{{.Name}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace(($network -join ''))) {
        throw "Docker 网络 milvus 不存在；请先执行 docker compose -f docker/milvus-standalone-docker-compose.yml up -d"
    }
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $configPath = Join-Path $repoRoot 'docker\prometheus.yml'
    if (-not (Test-Path -LiteralPath $configPath)) {
        throw "Prometheus 配置不存在：$configPath"
    }
    $mount = "${configPath}:/etc/prometheus/prometheus.yml:ro"
    Invoke-Docker run -d --name $ContainerName --restart unless-stopped --network milvus `
        -p 9090:9090 -v $mount prom/prometheus:v3.13.3 `
        --config.file=/etc/prometheus/prometheus.yml --storage.tsdb.path=/prometheus | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "创建 $ContainerName 失败"
    }
    $running = 'true'
    $policy = 'unless-stopped'
} else {
    $parts = ($inspect -join '').Split([char]'|', 2)
    $running = $parts[0]
    $policy = $parts[1]
}

if ($policy -ne 'unless-stopped') {
    Invoke-Docker update --restart unless-stopped $ContainerName | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "设置 $ContainerName 的 restart 策略失败"
    }
}

$policy = (Invoke-Docker inspect $ContainerName --format '{{.HostConfig.RestartPolicy.Name}}').Trim()
if ($policy -ne 'unless-stopped') {
    throw "$ContainerName 的 restart 策略仍为 '$policy'，期望 unless-stopped"
}

if ($running -ne 'true') {
    Invoke-Docker start $ContainerName | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "启动 $ContainerName 失败"
    }
}

$deadline = (Get-Date).AddSeconds($ReadyTimeoutSeconds)
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing -Uri $ReadyUrl -TimeoutSec 3
        if ($response.StatusCode -eq 200) {
            Write-Output "OK: $ContainerName restart=unless-stopped, ready=$ReadyUrl, http=200"
            exit 0
        }
    } catch {
        Start-Sleep -Milliseconds 500
    }
}

throw "$ContainerName 未在 $ReadyTimeoutSeconds 秒内就绪：$ReadyUrl"
