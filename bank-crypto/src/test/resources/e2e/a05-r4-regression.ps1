[CmdletBinding()]
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..\..')).Path,
  [string]$JavaHome = 'D:\soft\openjdk17',
  [string]$MavenHome = 'D:\soft\Maven\apache-maven-3.9.16',
  [string]$MysqlHome = 'D:\mysql',
  [string]$SandboxParent = [IO.Path]::GetTempPath(),
  [int]$ExpectedTests = 102
)

$ErrorActionPreference = 'Stop'
$runId = [guid]::NewGuid().ToString('N')
$utf8 = New-Object System.Text.UTF8Encoding($false)
$r4Fails = New-Object System.Collections.ArrayList
$script:r4Passes = 0
$script:sandboxCreated = $false
$script:ownerWritten = $false
$script:mysqlInitAttempted = $false
$script:childPs = (Get-Process -Id $PID).Path
$originalTemp = $env:TEMP; $originalTmp = $env:TMP; $originalJavaToolOptions = $env:JAVA_TOOL_OPTIONS

function Get-FullPathNormalized([string]$Path) {
  $full = [IO.Path]::GetFullPath($Path)
  if ($full.Length -gt 3) { $full = $full.TrimEnd('\', '/') }
  return $full
}

$rootFull = Get-FullPathNormalized $Root
$parentFull = Get-FullPathNormalized $SandboxParent
$sandboxLeaf = "bank-a05-r4-$runId"
$sandbox = [IO.Path]::GetFullPath((Join-Path $parentFull $sandboxLeaf))
$ownerFile = Join-Path $sandbox '.a05-r4-owner'
$sandboxTmp = Join-Path $sandbox 'tmp'
$sandboxLogs = Join-Path $sandbox 'logs'
$mysqlDir = Join-Path $sandbox 'mysql'

function Check-R4([bool]$Condition, [string]$Message) {
  if ($Condition) {
    $script:r4Passes++
    Write-Host ("PASS R4 " + $Message)
  } else {
    [void]$script:r4Fails.Add($Message)
    Write-Host ("FAIL R4 " + $Message)
  }
}

function Invoke-ChildCapture([string]$FilePath, [string[]]$ArgumentList) {
  $oldEap = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $lines = @(& $FilePath @ArgumentList 2>&1 | ForEach-Object { [string]$_ })
    $code = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $oldEap
  }
  return [pscustomobject]@{ Code = $code; Lines = $lines }
}

function Get-OwnJavaProcessIds([string]$Needle) {
  $ids = @()
  $procs = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" -ErrorAction Stop)
  foreach ($proc in $procs) {
    if (([string]$proc.CommandLine).IndexOf($Needle, [StringComparison]::OrdinalIgnoreCase) -ge 0) {
      $ids += [int]$proc.ProcessId
    }
  }
  return $ids
}

function Test-IsFrameworkTempEntry([string]$Name) {
  return ($Name -like 'tomcat.*') -or ($Name -like 'tomcat-docbase.*') -or ($Name -like 'mockitoboot*.jar')
}

function Get-A05TempResidues {
  $allowed = @('bank-crypto-keys-other-test', 'bank-a05-e2e')
  return @(Get-ChildItem -LiteralPath $sandboxTmp -Force -ErrorAction Stop | Where-Object {
    ($allowed -notcontains $_.Name) -and ($_.Name -notlike 'hsperfdata_*') -and -not (Test-IsFrameworkTempEntry $_.Name)
  })
}

function Remove-OwnSandbox {
  $full = Get-FullPathNormalized $sandbox
  $parent = [IO.Path]::GetDirectoryName($full)
  $leaf = [IO.Path]::GetFileName($full)
  if (-not [string]::Equals($parent, $parentFull, [StringComparison]::OrdinalIgnoreCase)) { throw "refusing sandbox cleanup: parent mismatch: $full" }
  if ($leaf -ne $sandboxLeaf) { throw "refusing sandbox cleanup: name mismatch: $full" }
  if (-not (Test-Path -LiteralPath $ownerFile -PathType Leaf)) { throw "refusing sandbox cleanup: ownership marker missing: $full" }
  if ([IO.File]::ReadAllText($ownerFile).Trim() -ne $runId) { throw "refusing sandbox cleanup: ownership marker mismatch: $full" }
  if (Test-Path -LiteralPath $full) { Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction Stop }
  if (Test-Path -LiteralPath $full) { throw "sandbox still exists after cleanup: $full" }
}

$mavenExit = -1; $tests = 0; $testFailures = 0; $testErrors = 0; $testSkipped = 0
$e2eExit = -1; $e2ePasses = -1; $e2eFailures = -1
$abnormalExit = -1
$exitCode = 1

try {
  foreach ($required in @(
      (Join-Path $JavaHome 'bin\java.exe'), (Join-Path $JavaHome 'bin\javac.exe'), (Join-Path $JavaHome 'bin\keytool.exe'),
      (Join-Path $MavenHome 'bin\mvn.cmd'), (Join-Path $MysqlHome 'bin\mysqld.exe'), (Join-Path $rootFull 'pom.xml'),
      (Join-Path $rootFull 'sql\mysql\ledger\test-mysql.ps1'))) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "required file not found: $required" }
  }
  if (-not (Test-Path -LiteralPath $parentFull -PathType Container)) {
    New-Item -ItemType Directory -Path $parentFull -Force -ErrorAction Stop | Out-Null
  }
  if (Test-Path -LiteralPath $sandbox) { throw "unique sandbox already exists: $sandbox" }
  New-Item -ItemType Directory -Path $sandbox -ErrorAction Stop | Out-Null
  $script:sandboxCreated = $true
  [IO.File]::WriteAllText($ownerFile, $runId, $utf8)
  $script:ownerWritten = $true
  foreach ($dir in @($sandboxTmp, $sandboxLogs)) { New-Item -ItemType Directory -Path $dir -ErrorAction Stop | Out-Null }
  $faultRoot = Join-Path $sandbox 'missing-services'
  New-Item -ItemType Directory -Path $faultRoot -ErrorAction Stop | Out-Null

  $marker1Text = "A05-R4 T01 unrelated same-prefix marker | keep unchanged | $runId"
  $marker2Text = "A05-R4 T02 legacy fixed E2E marker | keep unchanged | $runId"
  $marker1Dir = Join-Path $sandboxTmp 'bank-crypto-keys-other-test'
  $marker2Dir = Join-Path $sandboxTmp 'bank-a05-e2e'
  $marker1 = Join-Path $marker1Dir 'marker.txt'
  $marker2 = Join-Path $marker2Dir 'marker.txt'
  foreach ($dir in @($marker1Dir, $marker2Dir)) { New-Item -ItemType Directory -Path $dir -ErrorAction Stop | Out-Null }
  [IO.File]::WriteAllText($marker1, $marker1Text, $utf8)
  [IO.File]::WriteAllText($marker2, $marker2Text, $utf8)
  $marker1Hash = (Get-FileHash -LiteralPath $marker1 -Algorithm SHA256).Hash
  $marker2Hash = (Get-FileHash -LiteralPath $marker2 -Algorithm SHA256).Hash

  $env:TEMP = $sandboxTmp; $env:TMP = $sandboxTmp
  $env:JAVA_HOME = $JavaHome
  $env:Path = (Join-Path $JavaHome 'bin') + ';' + (Join-Path $MavenHome 'bin') + ';' + $env:Path
  $env:JAVA_TOOL_OPTIONS = '-Djava.io.tmpdir="' + $sandboxTmp + '"'

  $portListener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
  $portListener.Start(); $mysqlPort = $portListener.LocalEndpoint.Port; $portListener.Stop()
  if ($mysqlPort -eq 3306) { throw 'ephemeral MySQL port unexpectedly equals protected port 3306' }

  $mysqlScript = Join-Path $rootFull 'sql\mysql\ledger\test-mysql.ps1'
  $script:mysqlInitAttempted = $true
  $mysqlInit = Invoke-ChildCapture $script:childPs @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $mysqlScript,
    '-Action', 'init', '-Port', [string]$mysqlPort, '-BaseDir', $mysqlDir, '-MysqlHome', $MysqlHome, '-Schema', 'bank_ledger_test')
  $mysqlInit.Lines | ForEach-Object { Write-Host $_ }
  if ($mysqlInit.Code -ne 0) { throw "isolated MySQL init failed with exit code $($mysqlInit.Code)" }
  $mysqlEnvFile = Join-Path $mysqlDir 'test-db.env.ps1'
  if (-not (Test-Path -LiteralPath $mysqlEnvFile -PathType Leaf)) { throw 'isolated MySQL env file missing after init' }
  Invoke-Expression (Get-Content -LiteralPath $mysqlEnvFile -Raw)
  Write-Host ("R4 MySQL: isolated loopback port=$mysqlPort, data under owned sandbox")

  Write-Host 'R4 STEP Maven clean verify'
  $mvn = Join-Path $MavenHome 'bin\mvn.cmd'
  $oldEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
  Push-Location -LiteralPath $rootFull
  try { & $mvn -B clean verify; $mavenExit = $LASTEXITCODE } finally { Pop-Location; $ErrorActionPreference = $oldEap }

  $reports = @(Get-ChildItem -LiteralPath $rootFull -Recurse -File -Filter 'TEST-*.xml' -ErrorAction Stop |
      Where-Object { $_.FullName -match '\\target\\surefire-reports\\' })
  foreach ($report in $reports) {
    [xml]$xml = Get-Content -LiteralPath $report.FullName -Raw
    $suite = $xml.testsuite
    $tests += [int]$suite.tests; $testFailures += [int]$suite.failures
    $testErrors += [int]$suite.errors; $testSkipped += [int]$suite.skipped
  }
  Write-Host ("R4 MAVEN SUMMARY exit={0} tests={1} failures={2} errors={3} skipped={4}" -f $mavenExit, $tests, $testFailures, $testErrors, $testSkipped)
  Check-R4 ($mavenExit -eq 0) "T05 Maven clean verify exit code is 0 (actual=$mavenExit)"
  Check-R4 (($tests -ge $ExpectedTests) -and ($testFailures -eq 0) -and ($testErrors -eq 0) -and ($testSkipped -eq 0)) "T05 tests=$tests (>= $ExpectedTests), failures=$testFailures, errors=$testErrors, skipped=$testSkipped"

  $marker1Ok = (Test-Path -LiteralPath $marker1 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker1), $marker1Text, [StringComparison]::Ordinal)
  $marker2Ok = (Test-Path -LiteralPath $marker2 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker2), $marker2Text, [StringComparison]::Ordinal)
  Check-R4 $marker1Ok "T01 unrelated same-prefix directory and marker content preserved after Maven (sha256=$marker1Hash)"
  Check-R4 $marker2Ok "T02 legacy fixed E2E directory and marker content preserved after Maven (sha256=$marker2Hash)"

  $e2eScript = Join-Path $rootFull 'bank-crypto\src\test\resources\e2e\a05-e2e.ps1'
  $e2e = Invoke-ChildCapture $script:childPs @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $e2eScript, '-Root', $rootFull)
  $e2e.Lines | ForEach-Object { Write-Host $_ }
  $e2eExit = $e2e.Code
  $e2eText = $e2e.Lines -join "`n"
  if ($e2eText -match 'E2E SUMMARY passes=(\d+) failures=(\d+)') { $e2ePasses = [int]$Matches[1]; $e2eFailures = [int]$Matches[2] }
  Write-Host ("R4 E2E SUMMARY exit={0} passes={1} failures={2}" -f $e2eExit, $e2ePasses, $e2eFailures)
  Check-R4 (($e2eExit -eq 0) -and ($e2ePasses -eq 32) -and ($e2eFailures -eq 0)) "T06 HTTPS E2E exit=$e2eExit, passes=$e2ePasses, failures=$e2eFailures (expected 32/0)"
  Check-R4 ($e2eText -match 'E2E cleanup: tracked service processes remaining=0; owned runtime keys/tls/state/log dir removed=True') 'T03 E2E reports all tracked service processes released and owned runtime work directory removed'

  $afterNormal = @(Get-ChildItem -LiteralPath $sandboxTmp -Force -ErrorAction Stop)
  $unexpectedNormal = @(Get-A05TempResidues)
  $frameworkResidue = @($afterNormal | Where-Object { Test-IsFrameworkTempEntry $_.Name })
  $normalRunDirs = @($afterNormal | Where-Object { $_.Name -like 'bank-a05-e2e-*' })
  $normalProcesses = @(Get-OwnJavaProcessIds $sandbox)
  Write-Host ("R4 TEMP CHECK after normal run: a05OrJunitResidues={0}, existingFrameworkTempEntries={1}, e2eRunDirs={2}, ownedJavaProcesses={3}" -f $unexpectedNormal.Count, $frameworkResidue.Count, $normalRunDirs.Count, $normalProcesses.Count)
  if ($unexpectedNormal.Count -gt 0) { Write-Host ("R4 TEMP RESIDUE: " + (($unexpectedNormal | ForEach-Object { $_.Name }) -join ', ')) }
  Check-R4 (($unexpectedNormal.Count -eq 0) -and ($normalRunDirs.Count -eq 0)) 'T03 no generated JUnit/key/TLS/state/run directories remain in sandbox temp'
  Check-R4 ($normalProcesses.Count -eq 0) 'T03 no Java process referencing this sandbox remains after normal E2E'
  Check-R4 ($normalRunDirs.Count -eq 0) 'T03 no E2E run directory remains after normal run (framework tomcat/mockitoboot files, if any, stay only inside the owned sandbox until final cleanup)'

  $marker1Ok = (Test-Path -LiteralPath $marker1 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker1), $marker1Text, [StringComparison]::Ordinal)
  $marker2Ok = (Test-Path -LiteralPath $marker2 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker2), $marker2Text, [StringComparison]::Ordinal)
  Check-R4 $marker1Ok 'T01 same-prefix marker still exists with byte-identical content after full E2E'
  Check-R4 $marker2Ok 'T02 legacy fixed-directory marker still exists with byte-identical content after full E2E'

  $abnormal = Invoke-ChildCapture $script:childPs @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $e2eScript,
    '-Root', $faultRoot, '-HealthAttempts', '1')
  $abnormal.Lines | ForEach-Object { Write-Host $_ }
  $abnormalExit = $abnormal.Code
  $abnormalText = $abnormal.Lines -join "`n"
  $abnormalProcesses = @(Get-OwnJavaProcessIds $sandbox)
  $abnormalRunDirs = @(Get-ChildItem -LiteralPath $sandboxTmp -Directory -Filter 'bank-a05-e2e-*' -ErrorAction Stop)
  Write-Host ("R4 ABNORMAL STARTUP SUMMARY exit={0} e2eRunDirs={1} ownedJavaProcesses={2}" -f $abnormalExit, $abnormalRunDirs.Count, $abnormalProcesses.Count)
  Check-R4 ($abnormalExit -ne 0) "T04 injected service startup failure exits non-zero (actual=$abnormalExit)"
  Check-R4 ($abnormalText -match 'E2E cleanup: tracked service processes remaining=0; owned runtime keys/tls/state/log dir removed=True') 'T04 failed startup still releases tracked service processes and its owned run directory'
  Check-R4 (($abnormalProcesses.Count -eq 0) -and ($abnormalRunDirs.Count -eq 0)) 'T04 no service process or E2E run directory remains after abnormal startup'
  $marker1Ok = (Test-Path -LiteralPath $marker1 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker1), $marker1Text, [StringComparison]::Ordinal)
  $marker2Ok = (Test-Path -LiteralPath $marker2 -PathType Leaf) -and [string]::Equals([IO.File]::ReadAllText($marker2), $marker2Text, [StringComparison]::Ordinal)
  Check-R4 ($marker1Ok -and $marker2Ok) 'T04 both protected markers remain byte-identical after abnormal startup failure'

  if ($r4Fails.Count -eq 0) { $exitCode = 0 }
} catch {
  $msg = "R4 EXCEPTION: " + $_.Exception.Message + " at line " + $_.InvocationInfo.ScriptLineNumber
  Write-Host $msg
  [void]$r4Fails.Add($msg)
  $exitCode = 1
} finally {
  $cleanupErrors = @()
  $mysqlStopStatus = 'not-attempted'
  if ($script:mysqlInitAttempted) {
    try {
      $mysqlStop = Invoke-ChildCapture $script:childPs @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
        (Join-Path $rootFull 'sql\mysql\ledger\test-mysql.ps1'), '-Action', 'stop', '-Port', [string]$mysqlPort,
        '-BaseDir', $mysqlDir, '-MysqlHome', $MysqlHome, '-Schema', 'bank_ledger_test')
      $mysqlStop.Lines | ForEach-Object { Write-Host $_ }
      if ($mysqlStop.Code -ne 0) { $mysqlStopStatus = 'false'; $cleanupErrors += "isolated MySQL stop exit code $($mysqlStop.Code)" } else { $mysqlStopStatus = 'true' }
    } catch { $mysqlStopStatus = 'false'; $cleanupErrors += ("isolated MySQL stop: " + $_.Exception.Message) }
  }
  if ($script:sandboxCreated) {
    try {
      $owned = @(Get-OwnJavaProcessIds $sandbox)
      foreach ($ownedPid in $owned) {
        Stop-Process -Id $ownedPid -Force -ErrorAction Stop
        Wait-Process -Id $ownedPid -Timeout 10 -ErrorAction Stop
      }
      if ($owned.Count -gt 0) { Write-Host ("R4 cleanup stopped wrapper-owned leftover Java processes=" + $owned.Count) }
    } catch { $cleanupErrors += ("leftover owned Java cleanup: " + $_.Exception.Message) }
    if ($script:ownerWritten) {
      try { Remove-OwnSandbox } catch { $cleanupErrors += ("owned sandbox cleanup: " + $_.Exception.Message) }
    }
  }
  foreach ($ce in $cleanupErrors) { Write-Host ("R4 CLEANUP ERROR: " + $ce) }
  if ($cleanupErrors.Count -gt 0) { $exitCode = 1 }
  $sandboxRemoved = $false
  if ($script:sandboxCreated) { $sandboxRemoved = -not (Test-Path -LiteralPath $sandbox) }
  Write-Host ("R4 cleanup: mysqlStopped=" + $mysqlStopStatus + "; ownedSandboxRemoved=" + $sandboxRemoved + "; cleanupErrors=" + $cleanupErrors.Count)
  $env:TEMP = $originalTemp; $env:TMP = $originalTmp; $env:JAVA_TOOL_OPTIONS = $originalJavaToolOptions
}

Write-Host ("R4 REGRESSION SUMMARY checksPassed={0} failures={1} mavenExit={2} tests={3} e2eExit={4} e2ePasses={5} abnormalExit={6}" -f $script:r4Passes, $r4Fails.Count, $mavenExit, $tests, $e2eExit, $e2ePasses, $abnormalExit)
if ($r4Fails.Count -gt 0) { Write-Host ("R4 FAILED CHECKS: " + ($r4Fails -join ' | ')) }
exit $exitCode
