# Starts RedFlag Radar on this Windows PC and puts it on the internet through a
# Cloudflare Tunnel: no server, no open ports, no domain needed.
#
#   powershell -ExecutionPolicy Bypass -File deploy\public\start-tunnel.ps1
#
# First run: asks for the Gemini key and an admin password and creates .env
# (with fresh database and login secrets). Then builds and starts everything
# and prints the public https address. The site is online while this PC is on
# and Docker Desktop runs. Stop it with:
#   docker compose -f docker-compose.public.yml -f docker-compose.tunnel.yml --profile quick down

Set-Location (Join-Path $PSScriptRoot '..\..')
$files = @('-f', 'docker-compose.public.yml', '-f', 'docker-compose.tunnel.yml')

function Say([string]$text) { Write-Host "`n==> $text" -ForegroundColor Cyan }
function Warn([string]$text) { Write-Host "!!  $text" -ForegroundColor Yellow }

function New-Secret {
    $bytes = New-Object byte[] 36
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    return ([Convert]::ToBase64String($bytes)) -replace '[+/=]', ''
}

function Read-Secret([string]$prompt) {
    $secure = Read-Host $prompt -AsSecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
}

Say '1/4 Checking Docker'
docker info *> $null
if ($LASTEXITCODE -ne 0) {
    Warn 'Docker is not running. Start Docker Desktop, wait until it says "Engine running", then run this again.'
    exit 1
}

Say '2/4 Settings (.env)'
if (Test-Path .env) {
    Write-Host '.env already exists, keeping it.'
} else {
    do {
        $key = (Read-Secret 'Gemini API key (free tier: from a project WITHOUT billing)').Trim()
    } while ($key.Length -lt 20 -or $key.Contains("'"))
    do {
        $admin = Read-Secret 'Admin password (at least 12 characters, no quote marks)'
        if ($admin.Length -lt 12 -or $admin.Contains("'")) { Warn 'Too short or contains a quote mark, try again.' }
    } while ($admin.Length -lt 12 -or $admin.Contains("'"))
    $lines = @(
        '# Created by deploy/public/start-tunnel.ps1. Never commit this file.',
        'DOMAIN=tunnel.local',
        "GEMINI_API_KEY='$key'",
        "POSTGRES_PASSWORD=$(New-Secret)",
        "JWT_SECRET=$(New-Secret)$(New-Secret)",
        "ADMIN_PASSWORD='$admin'",
        'SIGNUP_ENABLED=true',
        'MAX_USERS=500',
        '# Free Gemini tier: keep the site-wide AI use low',
        'LIMIT_ANALYSES_PER_USER_PER_DAY=3',
        'LIMIT_QUESTIONS_PER_USER_PER_DAY=30',
        'LIMIT_ANALYSES_PER_DAY=20',
        'LIMIT_QUESTIONS_PER_DAY=300',
        'LIMIT_IMPORTS_PER_USER_PER_DAY=5',
        '# Optional: token of a named Cloudflare tunnel for a fixed address',
        'TUNNEL_TOKEN='
    )
    [IO.File]::WriteAllLines((Join-Path (Get-Location) '.env'), $lines, (New-Object Text.UTF8Encoding $false))
    Write-Host 'Created .env (it is in .gitignore, so it is never pushed to GitHub).'
}

$named = Select-String -Path .env -Pattern '^TUNNEL_TOKEN=\S+' -Quiet
$kind = if ($named) { 'named' } else { 'quick' }
$tunnel = "tunnel-$kind"

Say "3/4 Building and starting ($kind tunnel). First time: 10-20 minutes"
docker compose @files --profile $kind up -d --build
if ($LASTEXITCODE -ne 0) { Warn 'Starting failed; see the messages above.'; exit 1 }

Write-Host 'Waiting for the backend to start...'
$started = $false
for ($i = 0; $i -lt 150; $i++) {
    $log = (docker compose @files logs backend 2>$null) -join "`n"
    if ($log -match 'Started BackendApplication') { $started = $true; break }
    if ($log -match 'APPLICATION FAILED TO START|development settings') {
        Warn 'The backend stopped. Last lines of its log:'
        docker compose @files logs --tail 40 backend
        exit 1
    }
    Start-Sleep -Seconds 10
}
if (-not $started) { Warn 'The backend has not started after 25 minutes. Check: docker compose -f docker-compose.public.yml logs backend'; exit 1 }

Say '4/4 Public address'
if ($kind -eq 'named') {
    Write-Host 'Your named tunnel is running: open the hostname you set up in Cloudflare.' -ForegroundColor Green
} else {
    $url = $null
    for ($i = 0; $i -lt 60 -and -not $url; $i++) {
        $tlog = (docker compose @files --profile quick logs $tunnel 2>&1) -join "`n"
        # The newest address wins: after a restart the log also holds old, dead ones.
        $all = [regex]::Matches($tlog, 'https://[a-z0-9-]+\.trycloudflare\.com')
        if ($all.Count -gt 0 -and $tlog -match 'Registered tunnel connection') { $url = $all[$all.Count - 1].Value } else { Start-Sleep -Seconds 2 }
    }
    if ($url) {
        Write-Host "RedFlag Radar is live: $url" -ForegroundColor Green
        Write-Host 'This address changes every time the tunnel restarts (quick tunnels are for demos).'
    } else {
        Warn "No address yet. Run: docker compose -f docker-compose.public.yml -f docker-compose.tunnel.yml --profile quick logs $tunnel"
    }
}
Write-Host "Sign in as 'admin' with your admin password and upload a few public annual reports as samples."
Write-Host 'Keep this PC awake (Settings > System > Power: Sleep = Never while plugged in).'
