
param(
    [ValidateNotNullOrEmpty()]
    [ValidatePattern('\Aghcr\.io/rsr11/videoops-backend@sha256:[0-9a-f]{64}\z')]
    [string]$RegistryImage
)

$ErrorActionPreference = 'Stop'

Set-Location (Split-Path $PSScriptRoot -Parent)

# 1. Verify Docker
Write-Host '[1/6] Checking Docker...' -ForegroundColor Cyan

docker info --format '{{.ServerVersion}}'

if ($LASTEXITCODE -ne 0) {
    throw 'Start Docker Desktop first.'
}

$imageOptions = @()
if ($RegistryImage) {
    $expectedId = docker image inspect --format '{{.Id}}' $RegistryImage
    if ($LASTEXITCODE -ne 0 -or -not $expectedId) {
        throw "Image unavailable. Pull it first with docker pull $RegistryImage"
    }
    $imageOptions = @('--no-build', '--pull', 'never')
}

# 2. Initialize environment
Write-Host '[2/6] Initializing environment...' -ForegroundColor Cyan

Remove-Item Env:AWS_ACCESS_KEY_ID,
    Env:AWS_SECRET_ACCESS_KEY,
    Env:AWS_SESSION_TOKEN,
    Env:AWS_SECURITY_TOKEN,
    Env:AWS_SQS_QUEUE_URL `
    -ErrorAction SilentlyContinue

$env:VIDEOOPS_AWS_BRIDGE_DIR = Join-Path `
    $env:LOCALAPPDATA 'VideoOps\aws-bridge'

$env:VIDEOOPS_CONTAINER_WORKER_POLLING_ENABLED = 'true'
$env:VIDEOOPS_CONTAINER_DISPATCH_ENABLED = 'true'

# 3. Verify AWS authentication
Write-Host '[3/6] Checking AWS authentication...' -ForegroundColor Cyan

aws sts get-caller-identity `
    --profile videoops-iam `
    --no-cli-pager | Out-Null

if ($LASTEXITCODE -ne 0) {
    throw 'Run aws login --profile videoops-iam first.'
}

# 4. Initialize credential bridge
Write-Host '[4/6] Checking AWS credential bridge...' -ForegroundColor Cyan

$bridgeScript = Join-Path $PSScriptRoot 'videoops-aws-bridge.ps1'
$lockFile = Join-Path $env:VIDEOOPS_AWS_BRIDGE_DIR 'bridge.lock'
$credentialFile = Join-Path $env:VIDEOOPS_AWS_BRIDGE_DIR 'credentials.json'

function Test-BridgeRunning {
    if (-not (Test-Path $lockFile)) {
        return $false
    }

    try {
        $handle = [System.IO.File]::Open(
            $lockFile, 'Open', 'ReadWrite', 'None'
        )
        $handle.Dispose()
        return $false
    }
    catch [System.IO.IOException] {
        return $true
    }
}

if (-not (Test-BridgeRunning)) {
    Start-Process powershell.exe -ArgumentList @(
        '-NoProfile',
        '-File',
        ('"{0}"' -f $bridgeScript)
    )
}

$ready = $false

for ($i = 0; $i -lt 60; $i++) {
    if ((Test-BridgeRunning) -and (Test-Path $credentialFile)) {
        try {
            $expiry = [DateTimeOffset]::Parse(
                (Get-Content $credentialFile -Raw |
                    ConvertFrom-Json).Expiration
            )

            $age = (
                [DateTime]::UtcNow -
                (Get-Item $credentialFile).LastWriteTimeUtc
            ).TotalSeconds

            if (
                $expiry -gt [DateTimeOffset]::UtcNow.AddSeconds(60) `
                -and $age -lt 120
            ) {
                $ready = $true
                break
            }
        }
        catch {
            # Retry without printing credential contents.
        }
    }

    Start-Sleep -Seconds 2
}

if (-not $ready) {
    throw 'AWS credential bridge is not ready.'
}

Write-Host 'Credential bridge ready.' -ForegroundColor Green

# 5. Run configuration preflight
Write-Host '[5/6] Validating configuration...' -ForegroundColor Cyan

if (Select-String -Path '.env' `
    -Pattern '^\s*AWS_(ACCESS_KEY_ID|SECRET_ACCESS_KEY|SESSION_TOKEN|SECURITY_TOKEN)\s*=' `
    -Quiet) {
    throw 'Remove static AWS credentials from .env.'
}

& "$PSScriptRoot\videoops-docker-preflight.ps1"

$c = @(
    '--env-file', 'compose.videoops.env',
    '-f', 'compose.videoops.yaml'
)

$previousImage = $env:VIDEOOPS_RUNTIME_IMAGE
try {
    $env:VIDEOOPS_RUNTIME_IMAGE = 'videoops:local'
    if ($RegistryImage) {
        $env:VIDEOOPS_RUNTIME_IMAGE = $RegistryImage
    }
    docker compose @c --profile worker config --quiet
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker Compose validation failed.'
    }

    # 6. Start containers
    Write-Host "[6/6] Starting VideoOps with $env:VIDEOOPS_RUNTIME_IMAGE" -ForegroundColor Cyan
    docker compose @c --profile worker up -d --wait --wait-timeout 180 @imageOptions
    if ($LASTEXITCODE -ne 0) {
        throw 'VideoOps startup failed.'
    }

    if ($RegistryImage) {
        foreach ($service in @('api', 'worker')) {
            $containerId = docker compose @c --profile worker ps -q $service
            if ($LASTEXITCODE -ne 0 -or -not $containerId) {
                throw "No running container found for $service."
            }
            $actualId = docker inspect --format '{{.Image}}' $containerId
            if ($LASTEXITCODE -ne 0 -or $actualId -ne $expectedId) {
                throw "Image verification failed for $service."
            }
            Write-Host "Verified $service image $actualId" -ForegroundColor Green
        }
    }
    docker compose @c --profile worker ps -a
    if ($LASTEXITCODE -ne 0) { throw 'Could not check container status.' }
}
finally {
    $env:VIDEOOPS_RUNTIME_IMAGE = $previousImage
}

Write-Host ''
Write-Host 'VideoOps containers started!' -ForegroundColor Green
Write-Host 'API: http://127.0.0.1:8080'
