# Run from the project root. Never prints credential values.
$ErrorActionPreference = 'Stop'
$required = @('DB_URL','DB_DIRECT_URL','DB_USERNAME','DB_PASSWORD','AWS_S3_BUCKET','GOOGLE_CLIENT_ID','VIDEOOPS_JWT_SECRET_BASE64')
$lines = Get-Content -LiteralPath '.env' -ErrorAction Stop
$values = @{}
foreach ($key in $required) {
    $matchesForKey = @($lines | Where-Object { $_ -cmatch ('^' + [regex]::Escape($key) + '=') })
    if ($matchesForKey.Count -ne 1) { throw "Expected exactly one literal $key= entry in .env" }
    $value = $matchesForKey[0].Substring($key.Length + 1)
    if ([string]::IsNullOrWhiteSpace($value)) { throw "Missing value for $key in .env" }
    $values[$key] = $value
}
try { $length = [Convert]::FromBase64String($values['VIDEOOPS_JWT_SECRET_BASE64']).Length }
catch { throw 'JWT secret is not valid Base64. Correct .env; do not print the key.' }
if ($length -ne 32 -or $values['VIDEOOPS_JWT_SECRET_BASE64'] -cnotmatch '^[A-Za-z0-9+/]{43}=$') { throw 'JWT secret must be unquoted Base64 encoding exactly 32 bytes.' }
if ($values['GOOGLE_CLIENT_ID'] -cnotmatch '^[A-Za-z0-9-]+\.apps\.googleusercontent\.com$') { throw 'GOOGLE_CLIENT_ID must be the unquoted OAuth web client ID.' }
Remove-Variable values,lines,matchesForKey,value
Write-Host 'Required .env entries present; JWT format and Google client ID format verified. No credentials printed.'
