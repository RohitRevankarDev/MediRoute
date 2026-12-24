$ErrorActionPreference = "Stop"

$prerequisites = @(
    @{ Name = "java"; Install = "Install a Java 21 JDK and add its bin folder to PATH." }
    @{ Name = "mvn"; Install = "Install Apache Maven and add its bin folder to PATH." }
    @{ Name = "node"; Install = "Install a current Node.js LTS release; npm.cmd is included." }
    @{ Name = "npm.cmd"; Install = "Repair or reinstall Node.js, then reopen PowerShell so npm.cmd is on PATH." }
)

$missing = @()
foreach ($prerequisite in $prerequisites) {
    if ($null -eq (Get-Command -Name $prerequisite.Name -ErrorAction SilentlyContinue)) {
        $missing += $prerequisite
    }
}
if ($missing.Count -gt 0) {
    foreach ($prerequisite in $missing) {
        Write-Host "Missing prerequisite '$($prerequisite.Name)': $($prerequisite.Install)" -ForegroundColor Red
    }
    exit 1
}

$root = $PSScriptRoot
$backendDirectory = Join-Path $root "backend"
$frontendDirectory = Join-Path $root "frontend"
$backendEnvPath = Join-Path $backendDirectory ".env"
$backendEnv = @{}

if (Test-Path -LiteralPath $backendEnvPath -PathType Leaf) {
    foreach ($line in Get-Content -LiteralPath $backendEnvPath) {
        if ($line -match '^\s*#' -or $line -notmatch '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            continue
        }
        $key = $matches[1]
        $value = $matches[2].Trim()
        if ($value.Length -ge 2 -and
            (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        $backendEnv[$key] = $value
    }
}
else {
    Write-Host "No backend\.env found. The Spring Boot defaults will be used; copy backend\.env.example to backend\.env to customize them." -ForegroundColor Yellow
}

$effectiveDbPass = $env:DB_PASS
if ($backendEnv.ContainsKey("DB_PASS")) {
    $effectiveDbPass = $backendEnv["DB_PASS"]
}
if ([string]::IsNullOrWhiteSpace($effectiveDbPass)) {
    Write-Host "Reminder: DB_PASS is empty. Set it in backend\.env if your MySQL account requires a password." -ForegroundColor Yellow
}

$mysqlReachable = $false
try {
    $mysqlReachable = Test-NetConnection -ComputerName "localhost" -Port 3306 `
        -InformationLevel Quiet -WarningAction SilentlyContinue
}
catch {
    $mysqlReachable = $false
}
if (-not $mysqlReachable) {
    Write-Host "Warning: MySQL is not responding on localhost:3306. Start MySQL and check DB_URL before using the backend." -ForegroundColor Yellow
}

$powershellCommand = Get-Command -Name "powershell.exe" -ErrorAction SilentlyContinue
if ($null -eq $powershellCommand) {
    $powershellCommand = Get-Command -Name "pwsh.exe" -ErrorAction SilentlyContinue
}
if ($null -eq $powershellCommand) {
    Write-Host "Could not find powershell.exe or pwsh.exe to open the service windows." -ForegroundColor Red
    exit 1
}
$powershellExe = $powershellCommand.Source
function ConvertTo-PowerShellStringLiteral {
    param([string]$Value)
    return "'" + $Value.Replace("'", "''") + "'"
}

$backendLines = @("Set-Location -LiteralPath $(ConvertTo-PowerShellStringLiteral $backendDirectory)")
$previousEnvironment = @{}
foreach ($key in $backendEnv.Keys) {
    if ($key -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
        continue
    }
    $previousEnvironment[$key] = [Environment]::GetEnvironmentVariable($key, "Process")
    [Environment]::SetEnvironmentVariable($key, $backendEnv[$key], "Process")
}
$backendLines += "mvn spring-boot:run"
$backendCommand = $backendLines -join "`r`n"
$encodedBackendCommand = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($backendCommand))
try {
    Start-Process -FilePath $powershellExe -ArgumentList @("-NoExit", "-EncodedCommand", $encodedBackendCommand) | Out-Null
}
finally {
    foreach ($key in $previousEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $previousEnvironment[$key], "Process")
    }
    $previousEnvironment.Clear()
}
$effectiveDbPass = $null
if ($backendEnv.ContainsKey("DB_PASS")) {
    $backendEnv["DB_PASS"] = $null
}

$frontendLines = @(
    "Set-Location -LiteralPath $(ConvertTo-PowerShellStringLiteral $frontendDirectory)"
    "if (-not (Test-Path -LiteralPath 'node_modules' -PathType Container)) { npm.cmd install; if (`$LASTEXITCODE -ne 0) { throw 'npm.cmd install failed.' } }"
    "npm.cmd run dev"
)
$frontendCommand = $frontendLines -join "`r`n"
$encodedFrontendCommand = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($frontendCommand))
Start-Process -FilePath $powershellExe -ArgumentList @("-NoExit", "-EncodedCommand", $encodedFrontendCommand) | Out-Null

Write-Host "MedRoute startup windows opened."
Write-Host "Frontend:  http://localhost:3000"
Write-Host "Backend:   http://localhost:8080/api/health"
Write-Host "WebSocket: ws://localhost:8080/ws/live"
Write-Host "To stop the services, press Ctrl+C in each service window or close those windows."
