$ErrorActionPreference = "Stop"

$mysqlCommand = Get-Command -Name "mysql" -CommandType Application -ErrorAction SilentlyContinue
if ($null -eq $mysqlCommand) {
    Write-Host "MySQL command-line client 'mysql' was not found." -ForegroundColor Red
    Write-Host "Install MySQL 8.4 Client tools and add the MySQL bin folder to PATH, then reopen PowerShell."
    exit 1
}

$root = $PSScriptRoot
$backendDirectory = Join-Path $root "backend"
$environmentFile = Join-Path $backendDirectory ".env"
$schemaPath = Join-Path $backendDirectory "src\main\resources\schema.sql"
$values = @{}

if (Test-Path -LiteralPath $environmentFile -PathType Leaf) {
    foreach ($line in Get-Content -LiteralPath $environmentFile) {
        if ($line -match '^\s*#' -or $line -notmatch '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            continue
        }
        $key = $matches[1]
        if ($key -eq "DB_PASS") {
            continue
        }
        $value = $matches[2].Trim()
        if ($value.Length -ge 2 -and
            (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        $values[$key] = $value
    }
}

$databaseName = "medroute"
$databaseHost = "localhost"
$databasePort = 3306
$databaseUser = "root"

if ($values.ContainsKey("DB_URL") -and $values["DB_URL"] -match '^jdbc:mysql://(?<host>\[[^\]]+\]|[^:/?]+)(:(?<port>[0-9]+))?/(?<database>[^?/#]+)') {
    $databaseHost = $matches["host"].Trim("[", "]")
    if ($matches["port"]) {
        $databasePort = [int]$matches["port"]
    }
    $databaseName = $matches["database"]
}
elseif ($values.ContainsKey("DB_URL")) {
    Write-Host "DB_URL in backend\.env is not a supported jdbc:mysql URL." -ForegroundColor Red
    exit 1
}

if ($values.ContainsKey("DB_NAME") -and -not [string]::IsNullOrWhiteSpace($values["DB_NAME"])) {
    $databaseName = $values["DB_NAME"]
}
if ($values.ContainsKey("DB_HOST") -and -not [string]::IsNullOrWhiteSpace($values["DB_HOST"])) {
    $databaseHost = $values["DB_HOST"]
}
if ($values.ContainsKey("DB_PORT") -and -not [string]::IsNullOrWhiteSpace($values["DB_PORT"])) {
    $parsedPort = 0
    if (-not [int]::TryParse($values["DB_PORT"], [ref]$parsedPort)) {
        Write-Host "DB_PORT in backend\.env must be an integer." -ForegroundColor Red
        exit 1
    }
    $databasePort = $parsedPort
}
if ($values.ContainsKey("DB_USER") -and -not [string]::IsNullOrWhiteSpace($values["DB_USER"])) {
    $databaseUser = $values["DB_USER"]
}

if ($databaseName -notmatch '^[A-Za-z0-9_]+$') {
    Write-Host "The database name must contain only letters, numbers, and underscores." -ForegroundColor Red
    exit 1
}
if ($databasePort -lt 1 -or $databasePort -gt 65535) {
    Write-Host "The MySQL port must be between 1 and 65535." -ForegroundColor Red
    exit 1
}
if ($databaseHost -match '[\r\n"]' -or $databaseUser -match '[\r\n"]') {
    Write-Host "DB_HOST and DB_USER must not contain quotes or line breaks." -ForegroundColor Red
    exit 1
}
if (-not (Test-Path -LiteralPath $schemaPath -PathType Leaf)) {
    Write-Host "Schema file not found: $schemaPath" -ForegroundColor Red
    exit 1
}

$securePassword = $null
$passwordPointer = [IntPtr]::Zero
$plainPassword = $null
$credentialPath = $null

try {
    $securePassword = Read-Host "MySQL password for $databaseUser (leave blank if none)" -AsSecureString
    $passwordPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($securePassword)
    $plainPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordPointer)

    $escapeOptionValue = {
        param([string]$value)
        return $value.Replace("\", "\\").Replace('"', '\"').Replace("`r", "\r").Replace("`n", "\n")
    }

    $optionFile = @(
        "[client]"
        "host=$(& $escapeOptionValue $databaseHost)"
        "port=$databasePort"
        "user=`"$(& $escapeOptionValue $databaseUser)`""
        "password=`"$(& $escapeOptionValue $plainPassword)`""
        "default-character-set=utf8mb4"
    ) -join "`r`n"

    $credentialPath = Join-Path $env:TEMP ("medroute-mysql-" + [Guid]::NewGuid().ToString("N") + ".cnf")
    [IO.File]::WriteAllText($credentialPath, $optionFile, [Text.UTF8Encoding]::new($false))
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPointer)
    $passwordPointer = [IntPtr]::Zero
    $securePassword.Dispose()
    $securePassword = $null
    $plainPassword = $null
    $optionFile = $null

    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $credentialAcl = Get-Acl -LiteralPath $credentialPath
    $credentialAcl.SetAccessRuleProtection($true, $false)
    $credentialAcl.SetOwner($identity.User)
    $credentialRule = [Security.AccessControl.FileSystemAccessRule]::new(
        $identity.User,
        [Security.AccessControl.FileSystemRights]::FullControl,
        [Security.AccessControl.AccessControlType]::Allow)
    $credentialAcl.SetAccessRule($credentialRule)
    Set-Acl -LiteralPath $credentialPath -AclObject $credentialAcl

    $mysqlPath = $mysqlCommand.Source
    $createDatabaseSql = "CREATE DATABASE IF NOT EXISTS ``$databaseName`` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
    & $mysqlPath "--defaults-extra-file=$credentialPath" "--host=$databaseHost" "--port=$databasePort" "--execute=$createDatabaseSql"
    if ($LASTEXITCODE -ne 0) {
        throw "MySQL could not create or access database '$databaseName'. Check the host, port, user, and password."
    }

    $schemaArguments = @(
        "--defaults-extra-file=`"$credentialPath`""
        "--host=$databaseHost"
        "--port=$databasePort"
        "--database=$databaseName"
        "--default-character-set=utf8mb4"
    )
    $schemaProcess = Start-Process -FilePath $mysqlPath -ArgumentList $schemaArguments `
        -RedirectStandardInput $schemaPath -NoNewWindow -Wait -PassThru
    if ($schemaProcess.ExitCode -ne 0) {
        throw "MySQL returned exit code $($schemaProcess.ExitCode) while applying schema.sql."
    }

    Write-Host "`nTables found in '$databaseName':" -ForegroundColor Cyan
    $tables = @(& $mysqlPath "--defaults-extra-file=$credentialPath" "--host=$databaseHost" `
        "--port=$databasePort" "--database=$databaseName" "--batch" "--skip-column-names" `
        "--execute=SHOW TABLES;")
    if ($LASTEXITCODE -ne 0) {
        throw "MySQL could not list tables in '$databaseName'."
    }
    $tables | ForEach-Object { Write-Host $_ }

    $expectedTables = @(
        "junctions", "roads", "fleet_units", "facilities", "hospital_capacity",
        "supply_hubs", "supply_inventory", "dispatch_requests", "resource_holds",
        "dispatch_assignments", "simulation_events"
    )
    $missingTables = @($expectedTables | Where-Object { $_ -notin $tables })
    if ($missingTables.Count -gt 0) {
        throw "Schema verification failed; missing tables: $($missingTables -join ', ')."
    }
    Write-Host "Verified all 11 MedRoute tables." -ForegroundColor Green
}
catch {
    Write-Host "Database setup failed: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
finally {
    if ($passwordPointer -ne [IntPtr]::Zero) {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPointer)
    }
    if ($null -ne $securePassword) {
        $securePassword.Dispose()
    }
    $plainPassword = $null
    if ($credentialPath -and (Test-Path -LiteralPath $credentialPath)) {
        try {
            Remove-Item -LiteralPath $credentialPath -Force -ErrorAction Stop
        }
        catch {
            Write-Warning "Could not remove the temporary MySQL credential file: $credentialPath"
        }
    }
}
