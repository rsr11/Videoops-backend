# Run in the same PowerShell session as docker compose. Never print the JSON.
param([string]$Profile = "videoops-iam")
$ErrorActionPreference = "Stop"
$raw = aws configure export-credentials --profile $Profile --format process
if ($LASTEXITCODE -ne 0) { throw "AWS credential export failed; run aws login --profile $Profile first." }
$creds = ($raw -join "`n") | ConvertFrom-Json
if (-not $creds.AccessKeyId -or -not $creds.SecretAccessKey -or -not $creds.SessionToken -or -not $creds.Expiration) {
    throw "Expected temporary session credentials. Do not substitute long-lived access keys."
}
$expiry = [DateTimeOffset]::Parse([string]$creds.Expiration)
if ($expiry -le [DateTimeOffset]::UtcNow.AddMinutes(10)) { throw "Credentials expire soon. Refresh your AWS login first." }
$env:AWS_ACCESS_KEY_ID = [string]$creds.AccessKeyId
$env:AWS_SECRET_ACCESS_KEY = [string]$creds.SecretAccessKey
$env:AWS_SESSION_TOKEN = [string]$creds.SessionToken
Remove-Variable raw,creds
Write-Host "Temporary AWS credentials loaded into this shell; expire at $($expiry.ToLocalTime())."
