# Run in a dedicated Windows PowerShell terminal. Do not redirect stdout to a credential file.
param([string]$Profile = 'videoops-iam', [switch]$Once)
$ErrorActionPreference = 'Stop'
$dir = Join-Path $env:LOCALAPPDATA 'VideoOps\aws-bridge'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
# Restrict directory access to current Windows user and SYSTEM. Do not use a shared directory.
$identity = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
& icacls $dir /inheritance:r /grant:r "${identity}:(OI)(CI)F" 'SYSTEM:(OI)(CI)F' | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Could not restrict bridge directory ACL.' }
$lock = [System.IO.File]::Open((Join-Path $dir 'bridge.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$utf8 = New-Object System.Text.UTF8Encoding($false)
$lastExpiry = $null
try {
    [System.IO.File]::WriteAllText((Join-Path $dir 'config'), "[profile videoops-bridge]`ncredential_process = /bin/cat /run/videoops-aws/credentials.json`nregion = ap-south-1`n", $utf8)
    [System.IO.File]::WriteAllText((Join-Path $dir 'empty-credentials'), '', $utf8)
    Remove-Item Env:AWS_ACCESS_KEY_ID,Env:AWS_SECRET_ACCESS_KEY,Env:AWS_SESSION_TOKEN,Env:AWS_SECURITY_TOKEN -ErrorAction SilentlyContinue
    do {
        $tmp = $null
        try {
            $raw = & aws configure export-credentials --profile $Profile --format process --no-cli-pager
            if ($LASTEXITCODE -ne 0) { throw 'Credential export failed.' }
            $c = ($raw -join "`n") | ConvertFrom-Json
            if ($c.Version -ne 1 -or -not $c.AccessKeyId -or -not $c.SecretAccessKey -or -not $c.SessionToken -or -not $c.Expiration) { throw 'Expected temporary credentials.' }
            $expiry = [DateTimeOffset]::Parse([string]$c.Expiration)
            if ($expiry -le [DateTimeOffset]::UtcNow.AddSeconds(60)) { throw 'Credentials expire too soon.' }
            # Serialize only the fields required by credential_process, without printing them.
            $payload = @{Version=1; AccessKeyId=$c.AccessKeyId; SecretAccessKey=$c.SecretAccessKey; SessionToken=$c.SessionToken; Expiration=$expiry.UtcDateTime.ToString('yyyy-MM-ddTHH:mm:ssZ', [System.Globalization.CultureInfo]::InvariantCulture)} | ConvertTo-Json -Compress
            $target = Join-Path $dir 'credentials.json'
            $tmp = Join-Path $dir ('credentials-' + [Guid]::NewGuid().ToString('N') + '.tmp')
            [System.IO.File]::WriteAllText($tmp, $payload, $utf8)
            if ([System.IO.File]::Exists($target)) { [System.IO.File]::Replace($tmp, $target, [NullString]::Value) }
            else { [System.IO.File]::Move($tmp, $target) }
            if ($lastExpiry -ne $expiry) { Write-Host "Bridge ready. Credential expiration: $($expiry.ToLocalTime())"; $lastExpiry = $expiry }
        } catch {
            # Do not echo exception details: an external command may include credential data.
            Write-Warning 'AWS bridge update failed. Keep this terminal open; renew aws login in another terminal. Last good snapshot retained.'
            if ($Once) { throw 'Bridge update failed.' }
        } finally {
            if ($tmp -and [System.IO.File]::Exists($tmp)) { [System.IO.File]::Delete($tmp) }
            Remove-Variable raw,c,payload -ErrorAction SilentlyContinue
        }
        if (-not $Once) { Start-Sleep -Seconds 60 }
    } while (-not $Once)
} finally { $lock.Dispose() }
