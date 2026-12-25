$ErrorActionPreference = "Stop"

$root = $PSScriptRoot
$backendDirectory = Join-Path $root "backend"
$frontendDirectory = Join-Path $root "frontend"

foreach ($requiredPath in @(
    (Join-Path $backendDirectory "pom.xml"),
    (Join-Path $frontendDirectory "package.json"),
    (Join-Path $frontendDirectory "next.config.ts")
)) {
    if (-not (Test-Path -LiteralPath $requiredPath -PathType Leaf)) {
        Write-Host "Required project file not found: $requiredPath" -ForegroundColor Red
        exit 1
    }
}

$backendWrapper = Join-Path $backendDirectory "mvnw.cmd"
if (-not (Get-Command -Name "java" -ErrorAction SilentlyContinue)) {
    Write-Host "Java was not found on PATH. Install a Java 21 JDK and reopen PowerShell." -ForegroundColor Red
    exit 1
}
if ((-not (Test-Path -LiteralPath $backendWrapper -PathType Leaf)) -and
    (-not (Get-Command -Name "mvn" -ErrorAction SilentlyContinue))) {
    Write-Host "Maven was not found on PATH and backend\mvnw.cmd does not exist." -ForegroundColor Red
    exit 1
}
if (-not (Get-Command -Name "npm.cmd" -ErrorAction SilentlyContinue)) {
    Write-Host "npm.cmd was not found on PATH. Install Node.js and reopen PowerShell." -ForegroundColor Red
    exit 1
}

$mysqlServices = @(Get-Service -Name "MySQL*" -ErrorAction SilentlyContinue)
if ($mysqlServices.Count -eq 0) {
    Write-Host "No MySQL* Windows service was found. The backend may not connect to its database." -ForegroundColor Yellow
}
foreach ($service in $mysqlServices) {
    if ($service.Status -eq "Running") {
        Write-Host "MySQL service $($service.Name) is running."
        continue
    }

    try {
        Start-Service -Name $service.Name -ErrorAction Stop
        Write-Host "Started MySQL service $($service.Name)."
    }
    catch {
        Write-Host "Could not start MySQL service $($service.Name): $($_.Exception.Message)" -ForegroundColor Yellow
        Write-Host "If elevation is required, run this in Administrator PowerShell: Start-Service $($service.Name)" -ForegroundColor Yellow
    }
}

foreach ($port in @(8000, 3000)) {
    $listenerLines = @(netstat.exe -ano -p tcp | Where-Object {
        $_ -match "^\s*TCP\s+\S+:$port\s+\S+\s+LISTENING\s+(\d+)\s*$"
    })
    if ($listenerLines.Count -gt 0) {
        $processIds = @(
            foreach ($line in $listenerLines) {
                if ($line -match "^\s*TCP\s+\S+:$port\s+\S+\s+LISTENING\s+(\d+)\s*$") {
                    $matches[1]
                }
            }
        ) | Select-Object -Unique
        Write-Host "Port $port is already in use by PID(s): $($processIds -join ', '). Stop the conflicting process and retry." -ForegroundColor Red
        exit 1
    }
}

$backendEnvPath = Join-Path $backendDirectory ".env"
if (Test-Path -LiteralPath $backendEnvPath -PathType Leaf) {
    foreach ($line in Get-Content -LiteralPath $backendEnvPath) {
        if ($line -match '^\s*#' -or
            $line -notmatch '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            continue
        }

        $key = $matches[1]
        $value = $matches[2].Trim()
        if ($value.Length -ge 2 -and
            (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        [Environment]::SetEnvironmentVariable($key, $value, "Process")
    }
}
else {
    Write-Host "No backend\.env found; Spring Boot defaults will be used." -ForegroundColor Yellow
}

$env:MEDROUTE_DEMO_FLEET_ENABLED = "true"
$env:MEDROUTE_DEMO_TOOLS_ENABLED = "true"
if (-not $env:MEDROUTE_HOSPITAL_RESPONSE_TIMEOUT_SECONDS) {
    $env:MEDROUTE_HOSPITAL_RESPONSE_TIMEOUT_SECONDS = "90"
}
foreach ($demoCredential in @{
        DEMO_HOSPITAL_EMAIL = "desk.demo@medroute.local"
        DEMO_HOSPITAL_PASSWORD = "MedRoute-Desk-Demo-2026!"
        DEMO_CONTROL_EMAIL = "control.demo@medroute.local"
        DEMO_CONTROL_PASSWORD = "MedRoute-Control-Demo-2026!"
    }.GetEnumerator()) {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($demoCredential.Key, "Process"))) {
        [Environment]::SetEnvironmentVariable($demoCredential.Key, $demoCredential.Value, "Process")
    }
}

$powerShellCommand = Get-Command -Name "powershell.exe" -ErrorAction SilentlyContinue
if ($null -eq $powerShellCommand) {
    $powerShellCommand = Get-Command -Name "pwsh.exe" -ErrorAction SilentlyContinue
}
if ($null -eq $powerShellCommand) {
    Write-Host "Could not find powershell.exe or pwsh.exe to open the service windows." -ForegroundColor Red
    exit 1
}

function ConvertTo-PowerShellStringLiteral {
    param([string]$Value)
    return "'" + $Value.Replace("'", "''") + "'"
}

$backendLines = @(
    "Set-Location -LiteralPath $(ConvertTo-PowerShellStringLiteral $backendDirectory)"
    "if (Test-Path -LiteralPath '.\mvnw.cmd' -PathType Leaf) { & '.\mvnw.cmd' spring-boot:run } else { mvn spring-boot:run }"
    "if (`$LASTEXITCODE -ne 0) { Write-Host ('Backend process exited with code ' + `$LASTEXITCODE) -ForegroundColor Red }"
)
$encodedBackendCommand = [Convert]::ToBase64String(
    [Text.Encoding]::Unicode.GetBytes(($backendLines -join "`r`n"))
)
$backendProcess = Start-Process -FilePath $powerShellCommand.Source -ArgumentList @(
    "-NoExit",
    "-ExecutionPolicy",
    "Bypass",
    "-EncodedCommand",
    $encodedBackendCommand
) -PassThru

$backendReady = $false
$backendHealthUrl = "http://localhost:8000/api/health"
for ($attempt = 0; $attempt -lt 60; $attempt++) {
    if ($backendProcess.HasExited) {
        Write-Host "The backend launcher exited before the health check succeeded." -ForegroundColor Red
        exit 1
    }
    try {
        $health = Invoke-RestMethod -Uri $backendHealthUrl -TimeoutSec 2
        if ($health.status -eq "UP") {
            $backendReady = $true
            break
        }
    }
    catch {
        $lastHealthError = $_.Exception.Message
    }
    Start-Sleep -Seconds 2
}
if (-not $backendReady) {
    $detail = if ($lastHealthError) { " Last check: $lastHealthError" } else { "" }
    Write-Host "Backend did not become ready at $backendHealthUrl within 120 seconds.$detail" -ForegroundColor Red
    exit 1
}

$frontendLines = @(
    "Set-Location -LiteralPath $(ConvertTo-PowerShellStringLiteral $frontendDirectory)"
    "`$env:NEXT_PUBLIC_API_URL = 'http://localhost:8000'"
    "`$env:NEXT_PUBLIC_WS_URL = 'ws://localhost:8000/ws/live'"
    "`$env:NEXT_PUBLIC_DEMO_MODE = 'true'"
    "`$env:NEXT_PUBLIC_DEMO_HOSPITAL_EMAIL = $(ConvertTo-PowerShellStringLiteral $env:DEMO_HOSPITAL_EMAIL)"
    "`$env:NEXT_PUBLIC_DEMO_HOSPITAL_PASSWORD = $(ConvertTo-PowerShellStringLiteral $env:DEMO_HOSPITAL_PASSWORD)"
    "`$env:NEXT_PUBLIC_DEMO_CONTROL_EMAIL = $(ConvertTo-PowerShellStringLiteral $env:DEMO_CONTROL_EMAIL)"
    "`$env:NEXT_PUBLIC_DEMO_CONTROL_PASSWORD = $(ConvertTo-PowerShellStringLiteral $env:DEMO_CONTROL_PASSWORD)"
    "foreach (`$key in @('DB_URL', 'DB_USER', 'DB_PASS', 'JWT_SECRET', 'GOOGLE_CLIENT_SECRET', 'TOMTOM_API_KEY', 'DEMO_HOSPITAL_PASSWORD', 'DEMO_CONTROL_PASSWORD')) { Remove-Item ('Env:' + `$key) -ErrorAction SilentlyContinue }"
    "npm.cmd run dev"
    "if (`$LASTEXITCODE -ne 0) { Write-Host ('Frontend process exited with code ' + `$LASTEXITCODE) -ForegroundColor Red }"
)
$encodedFrontendCommand = [Convert]::ToBase64String(
    [Text.Encoding]::Unicode.GetBytes(($frontendLines -join "`r`n"))
)
$frontendProcess = Start-Process -FilePath $powerShellCommand.Source -ArgumentList @(
    "-NoExit",
    "-ExecutionPolicy",
    "Bypass",
    "-EncodedCommand",
    $encodedFrontendCommand
) -PassThru

$frontendReady = $false
for ($attempt = 0; $attempt -lt 45; $attempt++) {
    if ($frontendProcess.HasExited) {
        Write-Host "The frontend launcher exited before the page became available." -ForegroundColor Red
        exit 1
    }
    try {
        $null = Invoke-WebRequest -Uri "http://localhost:3000/" -TimeoutSec 2 -UseBasicParsing
        $frontendReady = $true
        break
    }
    catch {
        $lastFrontendError = $_.Exception.Message
    }
    Start-Sleep -Seconds 2
}
if (-not $frontendReady) {
    $detail = if ($lastFrontendError) { " Last check: $lastFrontendError" } else { "" }
    Write-Host "Frontend did not become ready at http://localhost:3000 within 90 seconds.$detail" -ForegroundColor Red
    exit 1
}

Write-Host "MedRoute backend and frontend are ready."
Write-Host "Frontend:  http://localhost:3000"
Write-Host "Backend:   http://localhost:8000/api/health"
Write-Host "To stop either service, press Ctrl+C in its window."
