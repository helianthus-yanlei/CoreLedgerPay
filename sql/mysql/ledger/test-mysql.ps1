<#
.SYNOPSIS
    Manage an isolated temporary MySQL 8 instance for the bank-ledger test suite (A01).

.DESCRIPTION
    Safety rules (A01-R1):
      * The script only operates on a BaseDir that is either absent (it then creates it together with an ownership
        marker) or already carries this script's own marker file ".bank-ledger-test-mysql-instance" containing
        marker=bank-ledger-test-mysql-instance-v1, the exact absolute data_dir and the same port. Any other existing
        directory is refused untouched: no files are created, changed or deleted in it.
      * It never deletes directories or files. An existing "<BaseDir>\data" that is not fully initialised
        (mysql.ibd missing) is refused and left untouched for manual inspection; only a completely absent data
        directory is initialised by "mysqld --initialize-insecure".
      * A listening port is claimed only when EVERY listener on it is a mysqld.exe bound to 127.0.0.1 whose command
        line, parsed into complete arguments (quote- and space-aware), contains --no-defaults, an exact
        --datadir=<this BaseDir>\data (normalised absolute path, exact comparison), an exact --port=<Port>,
        --bind-address=127.0.0.1 and --mysqlx=0. Substring matching is never used. Any other listener is a conflict:
        init/start/reset/stop refuse before creating directories, connecting or stopping anything.
        The existing 3306 service is never touched.
      * No mysql/mysqladmin command runs unless the listener was verified as this owned instance. Credentials are
        passed to the child client through the MYSQL_PWD environment variable only (never on the command line).
      * The script never reads or changes global MySQL configuration, system environment variables or user credentials.

    Actions:
      init    initialise if needed, start the owned instance, bootstrap random-password accounts on first run, reset schema + migrations + grants
      start   initialise if needed, start the owned instance, bootstrap accounts on first run
      reset   drop and recreate the test schema on the verified owned instance, apply V1/V2 migrations and runtime grants
      stop    shut down the verified owned instance
      status  read-only report (refuses an unowned BaseDir, never connects)

    Generated credentials are written OUTSIDE the repository:
      <BaseDir>\admin.pw          root password for this temporary instance (used only by this script)
      <BaseDir>\test-db.env.ps1   environment assignments for the tests (load with Invoke-Expression)

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init
    Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
    mvn.cmd -B -pl bank-ledger -am verify
    powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
#>
[CmdletBinding()]
param(
    [ValidateSet('init', 'start', 'stop', 'reset', 'status')]
    [string]$Action = 'status',
    [int]$Port = 13306,
    [string]$BaseDir = (Join-Path $env:TEMP 'bank-ledger-test-mysql'),
    [string]$MysqlHome = 'D:\mysql',
    [string]$Schema = 'bank_ledger_test'
)

$ErrorActionPreference = 'Stop'

# Pure command-line ownership helpers live in mysql-owner-check.ps1 (definitions only; no side effects on import).
. (Join-Path $PSScriptRoot 'mysql-owner-check.ps1')

function Get-NormalizedPath {
    param([string]$Path)
    $full = [System.IO.Path]::GetFullPath($Path)
    if ($full.Length -gt 3) { $full = $full.TrimEnd('\', '/') }
    return $full
}

$mysqld = Get-NormalizedPath (Join-Path $MysqlHome 'bin\mysqld.exe')
$mysql = Get-NormalizedPath (Join-Path $MysqlHome 'bin\mysql.exe')
$mysqladmin = Get-NormalizedPath (Join-Path $MysqlHome 'bin\mysqladmin.exe')
foreach ($exe in @($mysqld, $mysql, $mysqladmin)) {
    if (-not (Test-Path -LiteralPath $exe -PathType Leaf)) { throw "MySQL binary not found: $exe (use -MysqlHome to point at your MySQL 8 installation)" }
}
if ($Schema -notmatch '^[a-z][a-z0-9_]{0,40}_test$') {
    throw "Schema must match ^[a-z][a-z0-9_]{0,40}_test$ (isolated test schema only): $Schema"
}
if ($Port -lt 1024 -or $Port -gt 65535 -or $Port -eq 3306) {
    throw "Port must be an unprivileged port other than 3306 (the existing service): $Port"
}

$baseFull = Get-NormalizedPath $BaseDir
if ($baseFull -match '^[A-Za-z]:\\?$' -or $baseFull.Length -lt 10) {
    throw "BaseDir is too broad to manage safely: $baseFull"
}
$sqlDir = Get-NormalizedPath $PSScriptRoot
$repoRoot = Get-NormalizedPath (Join-Path $sqlDir '..\..\..')
if ($baseFull -eq $sqlDir -or $baseFull -eq $repoRoot) {
    throw "BaseDir must not be the repository or the sql script directory: $baseFull"
}

$dataDir = Get-NormalizedPath (Join-Path $baseFull 'data')
if (-not $dataDir.StartsWith($baseFull + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing: data dir is not strictly inside BaseDir: $dataDir"
}

$markerName = '.bank-ledger-test-mysql-instance'
$markerFile = Join-Path $baseFull $markerName
$markerLine = 'marker=bank-ledger-test-mysql-instance-v1'
$errLog = Join-Path $baseFull 'mysqld.err'
$pidFile = Join-Path $baseFull 'mysqld.pid'
$initErr = Join-Path $baseFull 'init.err'
$adminPwFile = Join-Path $baseFull 'admin.pw'
$envFile = Join-Path $baseFull 'test-db.env.ps1'
$script:VerifiedOwnInstance = $false

function New-RandomPassword {
    $alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789'
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    $chars = @()
    for ($i = 0; $i -lt 24; $i++) { $chars += $alphabet[$bytes[$i] % $alphabet.Length] }
    return (-join $chars)
}

function Get-AdminPassword {
    if (-not (Test-Path -LiteralPath $adminPwFile -PathType Leaf)) { return '' }
    return (Get-Content -LiteralPath $adminPwFile -Raw).Trim()
}

function Test-OwnedBaseDir {
    if (-not (Test-Path -LiteralPath $markerFile -PathType Leaf)) { return $false }
    $text = Get-Content -LiteralPath $markerFile -Raw
    if ($text -notmatch '(?m)^marker=bank-ledger-test-mysql-instance-v1\s*$') { return $false }
    $expectedData = '(?m)^data_dir=' + [regex]::Escape($dataDir) + '\s*$'
    if ($text -notmatch $expectedData) { return $false }
    if ($text -notmatch ('(?m)^port=' + $Port + '\s*$')) { return $false }
    if ($text -notmatch ('(?m)^schema=' + [regex]::Escape($Schema) + '\s*$')) { return $false }
    return $true
}

function Assert-BaseDirUsable {
    # $true: BaseDir exists and is provably owned by this test instance; $false: it does not exist yet.
    if (-not (Test-Path -LiteralPath $baseFull)) { return $false }
    if (-not (Test-Path -LiteralPath $baseFull -PathType Container)) {
        throw "REFUSE: BaseDir exists but is not a directory: $baseFull. Nothing was changed."
    }
    if (-not (Test-OwnedBaseDir)) {
        throw "REFUSE: directory exists but is not a verified bank-ledger test instance (ownership marker missing or mismatched). Nothing was changed: $baseFull"
    }
    return $true
}

function Initialize-OwnedBaseDir {
    if (Test-Path -LiteralPath $baseFull) { return }
    New-Item -ItemType Directory -Force -Path $baseFull | Out-Null
    $markerLines = @($markerLine, "data_dir=$dataDir", "port=$Port", "schema=$Schema")
    Set-Content -LiteralPath $markerFile -Value $markerLines -Encoding ASCII
}

function Test-IsOwnListener {
    param($Listener)
    if ($null -eq $Listener) { return $false }
    if ($Listener.Name -ne 'mysqld.exe') { return $false }
    if ($Listener.Address -ne '127.0.0.1') { return $false }
    # Exact argument parsing + exact normalised absolute path / exact port comparison (never substring matching).
    return (Test-IsOwnListenerCommandLine -CommandLine ([string]$Listener.CommandLine) -ExpectedDataDir $dataDir -ExpectedPort $Port)
}

function Get-PortState {
    $listeners = @()
    foreach ($c in @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)) {
        $proc = $null
        try { $proc = Get-CimInstance Win32_Process -Filter ("ProcessId={0}" -f $c.OwningProcess) -ErrorAction SilentlyContinue } catch { $proc = $null }
        $name = ''
        $cmd = ''
        if ($null -ne $proc) { $name = [string]$proc.Name; $cmd = [string]$proc.CommandLine }
        $listeners += [pscustomobject]@{
            Address     = [string]$c.LocalAddress
            Port        = [int]$c.LocalPort
            ProcessId   = [int]$c.OwningProcess
            Name        = $name
            CommandLine = $cmd
        }
    }
    if ($listeners.Count -eq 0) {
        return [pscustomobject]@{ State = 'free'; Listeners = @() }
    }
    $allOurs = $true
    foreach ($l in $listeners) {
        if (-not (Test-IsOwnListener $l)) { $allOurs = $false }
    }
    if ($allOurs) { return [pscustomobject]@{ State = 'ours'; Listeners = $listeners } }
    return [pscustomobject]@{ State = 'foreign'; Listeners = $listeners }
}

function Assert-PortNotForeign {
    # Returns 'free' or 'ours'. Throws (refusing any action) when the port is used by anything else.
    $ps = Get-PortState
    if ($ps.State -eq 'foreign') {
        $desc = ($ps.Listeners | ForEach-Object { "PID $($_.ProcessId) $($_.Name) on $($_.Address):$($_.Port)" }) -join '; '
        throw ("REFUSE: port {0} is in use by another process ({1}); it is not this bank-ledger test instance (datadir {2}). No connection was attempted and nothing was changed." -f $Port, $desc, $dataDir)
    }
    return $ps.State
}

function Initialize-DataDirIfNeeded {
    if (-not (Test-OwnedBaseDir)) { throw "REFUSE: cannot initialise data dir without a verified ownership marker: $baseFull" }
    if (Test-Path -LiteralPath (Join-Path $dataDir 'mysql.ibd') -PathType Leaf) { return }
    if ((Get-NormalizedPath $dataDir) -ne (Get-NormalizedPath (Join-Path $baseFull 'data'))) { throw "REFUSE: unexpected data dir path: $dataDir" }
    if (Test-Path -LiteralPath $dataDir) {
        # Never auto-delete an existing (possibly partially initialised) data directory. Refuse and leave it untouched.
        throw "REFUSE: owned data directory exists but is not fully initialised (mysql.ibd is missing): $dataDir. It was left untouched; inspect it and remove it manually if it is genuinely a partial A01 test datadir."
    }
    & $mysqld --no-defaults --initialize-insecure "--basedir=$MysqlHome" "--datadir=$dataDir" "--log-error=$initErr"
    if ($LASTEXITCODE -ne 0) { throw "mysqld --initialize-insecure failed (exit code $LASTEXITCODE); see $initErr" }
    Write-Host "[test-mysql] initialized owned data dir at $dataDir"
}

function Start-ServerIfNeeded {
    $state = Assert-PortNotForeign
    if ($state -eq 'ours') {
        Write-Host "[test-mysql] already running on 127.0.0.1:$Port (verified owned datadir $dataDir)"
        return
    }
    # Port is free and BaseDir has been verified as owned (or was just created with the ownership marker).
    Initialize-DataDirIfNeeded
    $arguments = @(
        '--no-defaults',
        ('--basedir="' + $MysqlHome + '"'),
        ('--datadir="' + $dataDir + '"'),
        "--port=$Port",
        '--bind-address=127.0.0.1',
        '--mysqlx=0',
        '--skip-log-bin',
        ('--log-error="' + $errLog + '"'),
        ('--pid-file="' + $pidFile + '"'),
        '--character-set-server=utf8mb4',
        '--collation-server=utf8mb4_0900_ai_ci',
        '--default-time-zone=+00:00',
        '--max-connections=100'
    ) -join ' '
    # Start-Process (ShellExecute) detaches mysqld from the caller's stdout/stderr pipe so scripts that capture
    # this script's output return immediately while the server keeps running in the background.
    # Windows PowerShell 5.1 builds a case-insensitive environment dictionary for Start-Process and fails when the
    # caller has keys differing only by case (for example NO_PROXY and no_proxy). Drop those duplicates in THIS
    # script process only; nothing global is changed. mysqld does not need proxy settings.
    foreach ($proxyKey in @('NO_PROXY', 'no_proxy')) {
        Remove-Item -Path ("Env:" + $proxyKey) -ErrorAction SilentlyContinue
    }
    $proc = Start-Process -FilePath $mysqld -ArgumentList $arguments -WorkingDirectory $baseFull -WindowStyle Hidden -PassThru
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 500
        $state = Assert-PortNotForeign
        if ($state -eq 'ours') {
            Write-Host "[test-mysql] started owned instance on 127.0.0.1:$Port (launcher PID $($proc.Id))"
            return
        }
        if ($proc.HasExited) { throw "mysqld exited early (exit code $($proc.ExitCode)); see $errLog" }
    }
    throw "mysqld did not become the verified owner of 127.0.0.1:$Port within 30s; see $errLog"
}

function Invoke-MysqlText {
    param([string]$User, [string]$Password, [string]$Sql, [string]$Database = '')
    if (-not $script:VerifiedOwnInstance) {
        throw 'REFUSE: refusing to run a MySQL client because this owned instance was not verified.'
    }
    $argsList = @('--no-defaults', '-h', '127.0.0.1', '-P', "$Port", '-u', $User, '--default-character-set=utf8mb4', '--batch', '--skip-column-names')
    if ($Database) { $argsList += "--database=$Database" }
    $argsList += '-e'
    $argsList += $Sql
    $prevEap = $ErrorActionPreference
    $hadPwd = Test-Path Env:MYSQL_PWD
    $oldPwd = $env:MYSQL_PWD
    if ($Password) { $env:MYSQL_PWD = $Password } else { Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue }
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $mysql @argsList
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
        if ($hadPwd) { $env:MYSQL_PWD = $oldPwd } else { Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue }
    }
    if ($code -ne 0) { throw "mysql command failed (exit code $code) for user $User" }
    return $out
}

function Invoke-MysqlFile {
    param([string]$User, [string]$Password, [string]$FilePath, [string]$Database)
    $fwd = ($FilePath -replace '\\', '/')
    [void](Invoke-MysqlText -User $User -Password $Password -Database $Database -Sql "SOURCE $fwd")
}

function Initialize-CredentialsIfNeeded {
    if (-not $script:VerifiedOwnInstance) { throw 'REFUSE: owned instance was not verified; not bootstrapping credentials.' }
    $hasAdmin = Test-Path -LiteralPath $adminPwFile -PathType Leaf
    $hasEnv = Test-Path -LiteralPath $envFile -PathType Leaf
    if ($hasAdmin -and $hasEnv) { return }
    if ($hasAdmin -or $hasEnv) {
        throw "REFUSE: inconsistent credential files in $baseFull (admin.pw / test-db.env.ps1 partly missing). Remove the owned BaseDir manually and run -Action init again."
    }
    Write-Host '[test-mysql] creating temporary-instance accounts with random passwords'
    $rootPw = New-RandomPassword
    $migratorPw = New-RandomPassword
    $appPw = New-RandomPassword
    $bootstrap = @(
        "CREATE USER 'bank_ledger_migrator'@'127.0.0.1' IDENTIFIED BY '$migratorPw';",
        "CREATE USER 'bank_ledger_app'@'127.0.0.1' IDENTIFIED BY '$appPw';",
        "ALTER USER 'root'@'localhost' IDENTIFIED BY '$rootPw';"
    ) -join ' '
    [void](Invoke-MysqlText -User 'root' -Password '' -Sql $bootstrap)
    Set-Content -LiteralPath $adminPwFile -Value $rootPw -Encoding ASCII
    $url = "jdbc:mysql://127.0.0.1:$Port/${Schema}?connectionTimeZone=UTC&characterEncoding=utf8&sslMode=DISABLED&allowPublicKeyRetrieval=true"
    $envLines = @(
        "`$env:BANK_LEDGER_TEST_DB_URL = '$url'",
        "`$env:BANK_LEDGER_TEST_DB_USER = 'bank_ledger_app'",
        "`$env:BANK_LEDGER_TEST_DB_PASSWORD = '$appPw'",
        "`$env:BANK_LEDGER_TEST_MIGRATOR_PASSWORD = '$migratorPw'",
        "`$env:BANK_LEDGER_TEST_SCHEMA = '$Schema'"
    )
    Set-Content -LiteralPath $envFile -Value $envLines -Encoding ASCII
    Write-Host "[test-mysql] wrote test environment file: $envFile"
}

function Reset-Schema {
    if (-not $script:VerifiedOwnInstance) { throw 'REFUSE: owned instance was not verified; not resetting schema.' }
    $rootPw = Get-AdminPassword
    if (-not $rootPw) { throw 'Temporary instance is not bootstrapped; run -Action init first.' }
    $adminSql = ('DROP DATABASE IF EXISTS `{0}`; CREATE DATABASE `{0}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; GRANT ALL PRIVILEGES ON `{0}`.* TO ''bank_ledger_migrator''@''127.0.0.1'';' -f $Schema)
    [void](Invoke-MysqlText -User 'root' -Password $rootPw -Sql $adminSql)

    # migrator credentials are stored in the env file only for the test instance; read them from the file.
    $envText = Get-Content -LiteralPath $envFile -Raw
    $migPw = [regex]::Match($envText, "BANK_LEDGER_TEST_MIGRATOR_PASSWORD\s*=\s*'([^']+)'").Groups[1].Value
    if (-not $migPw) { throw 'Migrator password not found in generated env file.' }

    # Apply every versioned migration (V*.sql) in version order; never modify or skip historical migrations.
    $migrations = @(Get-ChildItem -LiteralPath $sqlDir -Filter 'V*.sql' -File | Sort-Object Name)
    if ($migrations.Count -lt 2) { throw "No versioned migrations found in $sqlDir" }
    foreach ($migration in $migrations) {
        Invoke-MysqlFile -User 'bank_ledger_migrator' -Password $migPw -FilePath $migration.FullName -Database $Schema
    }
    Write-Host ("[test-mysql] applied migrations: " + (($migrations | ForEach-Object { $_.Name }) -join ', '))

    $grants = (Get-Content -LiteralPath (Join-Path $sqlDir 'runtime-grants.sql') -Raw) -replace 'bank_ledger\.', ($Schema + '.')
    [void](Invoke-MysqlText -User 'root' -Password $rootPw -Sql $grants)

    $tables = Invoke-MysqlText -User 'bank_ledger_migrator' -Password $migPw -Database $Schema -Sql 'SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE();'
    $subjects = Invoke-MysqlText -User 'bank_ledger_migrator' -Password $migPw -Database $Schema -Sql 'SELECT COUNT(*) FROM subject;'
    Write-Host "[test-mysql] schema $Schema reset: tables=$($tables -join '') subjects=$($subjects -join '')"
}

function Stop-Server {
    $state = Assert-PortNotForeign
    if ($state -eq 'free') {
        Write-Host "[test-mysql] not running on 127.0.0.1:$Port (nothing stopped)"
        return
    }
    $script:VerifiedOwnInstance = $true
    $rootPw = Get-AdminPassword
    if (-not $rootPw) { throw "Owned instance is running on $Port but admin.pw is missing; refusing to stop." }
    $hadPwd = Test-Path Env:MYSQL_PWD
    $oldPwd = $env:MYSQL_PWD
    $env:MYSQL_PWD = $rootPw
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $mysqladmin --no-defaults -h 127.0.0.1 -P $Port -u root shutdown | Out-Null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
        if ($hadPwd) { $env:MYSQL_PWD = $oldPwd } else { Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue }
    }
    if ($code -ne 0) { throw "mysqladmin shutdown failed (exit code $code)" }
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 500
        if ((Get-PortState).State -eq 'free') { Write-Host '[test-mysql] stopped'; return }
    }
    throw "owned mysqld still listening on $Port after shutdown"
}

function Show-Status {
    Write-Host ("[test-mysql] base dir={0}" -f $baseFull)
    if (Test-Path -LiteralPath $baseFull) {
        if (-not (Test-OwnedBaseDir)) {
            throw "REFUSE: directory exists but is not a verified bank-ledger test instance (ownership marker missing or mismatched): $baseFull"
        }
        Write-Host '[test-mysql] ownership marker: valid'
    } else {
        Write-Host '[test-mysql] base dir does not exist yet'
    }
    $ps = Get-PortState
    Write-Host ("[test-mysql] port {0}: {1}" -f $Port, $ps.State)
    foreach ($l in $ps.Listeners) {
        $ours = Test-IsOwnListener $l
        Write-Host ("  listener PID {0} {1} on {2}:{3} ours={4}" -f $l.ProcessId, $l.Name, $l.Address, $l.Port, $ours)
    }
    Write-Host ("[test-mysql] data initialized={0}; env file exists={1}" -f (Test-Path -LiteralPath (Join-Path $dataDir 'mysql.ibd')), (Test-Path -LiteralPath $envFile))
}

switch ($Action) {
    'init' {
        $exists = Assert-BaseDirUsable
        if (-not $exists) {
            [void](Assert-PortNotForeign)
            Initialize-OwnedBaseDir
        }
        Start-ServerIfNeeded
        $script:VerifiedOwnInstance = $true
        Initialize-CredentialsIfNeeded
        Reset-Schema
        Write-Host '[test-mysql] ready. In your build shell load the test environment with:'
        Write-Host ("  Invoke-Expression (Get-Content -Raw `"{0}`")   # works even when script execution is restricted" -f $envFile)
        Write-Host '  then: mvn.cmd -B clean verify'
    }
    'start' {
        $exists = Assert-BaseDirUsable
        if (-not $exists) {
            [void](Assert-PortNotForeign)
            Initialize-OwnedBaseDir
        }
        Start-ServerIfNeeded
        $script:VerifiedOwnInstance = $true
        Initialize-CredentialsIfNeeded
        Write-Host ("[test-mysql] ready. Load `"{0}`" into the test shell with Invoke-Expression." -f $envFile)
    }
    'reset' {
        if (-not (Assert-BaseDirUsable)) { throw "REFUSE: BaseDir does not exist: $baseFull" }
        $state = Assert-PortNotForeign
        if ($state -ne 'ours') { throw "REFUSE: no verified owned bank-ledger test instance is listening on 127.0.0.1:$Port" }
        $script:VerifiedOwnInstance = $true
        Reset-Schema
    }
    'stop' {
        $state = Assert-PortNotForeign
        if (-not (Assert-BaseDirUsable)) {
            if ($state -eq 'free') { Write-Host "[test-mysql] BaseDir does not exist and nothing is listening on $Port; nothing stopped."; return }
            throw "REFUSE: no owned BaseDir exists for the listener on $Port"
        }
        if ($state -eq 'free') { Write-Host "[test-mysql] not running on 127.0.0.1:$Port (nothing stopped)"; return }
        Stop-Server
    }
    'status' {
        Show-Status
    }
}
