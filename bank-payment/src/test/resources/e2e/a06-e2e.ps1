param(
    [string]$Root = 'D:\java--files\Bank',
    [string]$ToolsDir = 'D:\DeepSeekWork\bank-a06-tools',
    [string]$LogRoot = 'D:\DeepSeekWork\bank-a06-logs'
)
$ErrorActionPreference = 'Stop'
$run = [Guid]::NewGuid().ToString('N').Substring(0, 10)
$work = Join-Path $env:TEMP ("bank-a06-e2e-" + $run)
$logDir = Join-Path $LogRoot $run
New-Item -ItemType Directory -Force -Path $work, $logDir | Out-Null
[IO.File]::WriteAllText((Join-Path $work '.a06-e2e-owner'), "run=$run`nroot=$Root`n", (New-Object System.Text.UTF8Encoding($false)))
$mysql = 'D:\mysql\bin\mysql.exe'
$java = 'D:\soft\openjdk17\bin\java.exe'
$javac = 'D:\soft\openjdk17\bin\javac.exe'
$redisDir = Join-Path $ToolsDir 'redis-5.0.14.1'
$rmqHome = Join-Path $ToolsDir 'rocketmq-5.3.2\rocketmq-all-5.3.2-bin-release'
$mysqlBase = Join-Path $work 'mysql'
$MY_PORT = 13317
$REDIS_PORT = 16389
$NS_PORT = 19877
$BROKER_PORT = 10921
$GW_PORT = 18110; $IAM_PORT = 18111; $LEDGER_PORT = 18112; $PAYMENT_PORT = 18113
$GW = "http://127.0.0.1:$GW_PORT"; $PAY = "http://127.0.0.1:$PAYMENT_PORT"
$procs = @()
$paymentProc = $null
$passes = 0
$fails = New-Object System.Collections.ArrayList
function Check([bool]$cond, [string]$msg) {
    if ($cond) { $script:passes++; Write-Host ("PASS " + $msg) }
    else { [void]$script:fails.Add($msg); Write-Host ("FAIL " + $msg) }
}
function Hex([int]$n) {
    $b = New-Object byte[] $n
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($b); $rng.Dispose()
    return ([BitConverter]::ToString($b) -replace '-', '').ToLower()
}
function Http([string]$method, [string]$url, [hashtable]$headers = @{}, $body = $null) {
    $tf = Join-Path $work ("resp-" + [Guid]::NewGuid().ToString('N'))
    $a = @('-s', '-o', $tf, '-w', '%{http_code}', '-X', $method, '--max-time', '40')
    foreach ($k in $headers.Keys) { $a += '-H'; $a += ($k + ': ' + [string]$headers[$k]) }
    $bf = $null
    if ($null -ne $body) {
        $bf = $tf + '.json'
        [IO.File]::WriteAllText($bf, ($body | ConvertTo-Json -Depth 12 -Compress), (New-Object System.Text.UTF8Encoding($false)))
        $a += '-H'; $a += 'Content-Type: application/json'; $a += '--data-binary'; $a += ('@' + $bf)
    }
    $code = & curl.exe @a $url 2>$null
    $content = ''
    if (Test-Path $tf) { $content = [IO.File]::ReadAllText($tf, (New-Object System.Text.UTF8Encoding($false))); Remove-Item $tf -Force -ErrorAction SilentlyContinue }
    if ($bf -and (Test-Path $bf)) { Remove-Item $bf -Force -ErrorAction SilentlyContinue }
    $status = 0; [void][int]::TryParse(([string]$code).Trim(), [ref]$status)
    $j = $null; try { if ($content) { $j = $content | ConvertFrom-Json } } catch { }
    return [pscustomobject]@{ Status = $status; Body = $j; Text = $content }
}
function RawHttp([string]$method, [string]$url, [hashtable]$headers, [string]$raw) {
    $tf = Join-Path $work ("raw-" + [Guid]::NewGuid().ToString('N'))
    $bf = $tf + '.json'
    [IO.File]::WriteAllText($bf, $raw, (New-Object System.Text.UTF8Encoding($false)))
    $a = @('-s', '-o', $tf, '-w', '%{http_code}', '-X', $method, '--max-time', '40')
    foreach ($k in $headers.Keys) { $a += '-H'; $a += ($k + ': ' + [string]$headers[$k]) }
    $a += '-H'; $a += 'Content-Type: application/json'; $a += '--data-binary'; $a += ('@' + $bf)
    $code = & curl.exe @a $url 2>$null
    $content = ''; if (Test-Path $tf) { $content = [IO.File]::ReadAllText($tf, (New-Object System.Text.UTF8Encoding($false))) }
    Remove-Item $tf, $bf -Force -ErrorAction SilentlyContinue
    $status = 0; [void][int]::TryParse(([string]$code).Trim(), [ref]$status)
    $j = $null; try { if ($content) { $j = $content | ConvertFrom-Json } } catch { }
    return [pscustomobject]@{ Status = $status; Body = $j; Text = $content }
}
function Hdr([string]$token, [string]$trace) { return @{ Authorization = "Bearer $token"; 'X-Trace-Id' = $trace } }
function Idem([string]$tag) { return "idem-$tag-$run-$(Get-Random -Minimum 1000 -Maximum 9999)" }
function Start-Proc([string]$file, [string[]]$arguments, [string]$out, [string]$err) {
    $p = Start-Process -FilePath $file -ArgumentList $arguments -PassThru -WindowStyle Hidden -RedirectStandardOutput $out -RedirectStandardError $err
    $script:procs += $p
    return $p
}
function Wait-Up([string]$name, [string]$url) {
    $r = $null
    for ($i = 0; $i -lt 100; $i++) {
        $r = Http 'GET' $url @{} $null
        if ($r.Status -eq 200) { return $true }
        Start-Sleep -Milliseconds 700
    }
    Write-Host ("DOWN " + $name + " last=" + $r.Status + " " + $r.Text)
    return $false
}
function Wait-Until([scriptblock]$condition, [int]$seconds = 30) {
    $end = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $end) { if (& $condition) { return $true }; Start-Sleep -Milliseconds 250 }
    return $false
}
function PaymentSql([string]$sql) {
    $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $script:payPw
    try {
        $a = @('--no-defaults', '-h', '127.0.0.1', '-P', "$MY_PORT", '-u', 'bank_payment_app', '--default-character-set=utf8mb4', '--batch', '--skip-column-names', '-D', 'bank_payment_test', '-e', $sql)
        $o = & $mysql @a 2>$null
        return (($o | Where-Object { $null -ne $_ }) -join "`n").Trim()
    } finally { $env:MYSQL_PWD = $old }
}
function RootSql([string]$sql, [string]$db = 'mysql') {
    $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $script:rootPw
    try {
        $a = @('--no-defaults', '-h', '127.0.0.1', '-P', "$MY_PORT", '-u', 'root', '--default-character-set=utf8mb4', '--batch', '--skip-column-names', '-D', $db, '-e', $sql)
        $o = & $mysql @a 2>&1
        return [pscustomobject]@{ Out = (($o | Where-Object { $null -ne $_ }) -join "`n").Trim(); Code = $LASTEXITCODE }
    } finally { $env:MYSQL_PWD = $old }
}
function RootFile([string]$file, [string]$db) {
    $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $script:rootPw
    try {
        $f = ($file -replace '\\', '/')
        $o = & $mysql --no-defaults -h 127.0.0.1 -P $MY_PORT -u root --default-character-set=utf8mb4 --batch --skip-column-names -D $db -e "SOURCE $f" 2>&1
        return [pscustomobject]@{ Out = (($o | Where-Object { $null -ne $_ }) -join "`n").Trim(); Code = $LASTEXITCODE }
    } finally { $env:MYSQL_PWD = $old }
}
function PaymentBody([string]$clientNo, [string]$payer, $items, [string]$approval = 'APPROVED', [string]$topPayment = '') {
    $items = @($items)
    $total = 0; foreach ($item in $items) { $total += [long]$item.amountFen }
    $doc = @{ clientBatchNo = $clientNo; payerAccountId = $payer; currency = 'CNY'; totalCount = $items.Count;
        totalFen = $total; approvalStatus = $approval; nonce = (Hex 8); timestamp = '2027-01-01T00:00:00Z'; items = $items }
    if ($topPayment) { $doc['paymentStatus'] = $topPayment }
    return $doc
}
function Item([string]$no, [long]$amount, [string]$ref, [string]$state = 'UNPAID') {
    if ($state -eq 'OMIT') { return @{ clientItemNo = $no; payeeRef = $ref; amountFen = $amount } }
    return @{ clientItemNo = $no; payeeRef = $ref; amountFen = $amount; paymentStatus = $state }
}
function BusinessKeyCounts([string]$key) {
    return PaymentSql "SELECT CONCAT((SELECT COUNT(*) FROM payroll_batch WHERE business_key='$key'),',',(SELECT COUNT(*) FROM payroll_item i JOIN payroll_batch b ON b.id=i.batch_id WHERE b.business_key='$key'),',',(SELECT COUNT(*) FROM payroll_tx_decision WHERE business_key='$key'),',',(SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.business_key='$key'),',',(SELECT COUNT(*) FROM payroll_inbox WHERE business_key='$key'),',',(SELECT COUNT(*) FROM payroll_tx_check_log WHERE business_key='$key'));"
}
function PostPay([string]$token, $body, [string]$tag, [string]$key = '') {
    if (-not $key) { $key = Idem $tag }
    $h = Hdr $token ("trace-$tag-$run"); $h['Idempotency-Key'] = $key
    return Http 'POST' "$GW/v1/payroll-batches" $h $body
}
function GetPay([string]$token, [string]$path, [string]$tag) {
    return Http 'GET' ($GW + $path) (Hdr $token ("trace-$tag-$run")) $null
}
function PayloadJob([string]$token, [string]$idem, [string]$json, [string]$tag) {
    $bf = Join-Path $work ("job-$tag-$run.json")
    [IO.File]::WriteAllText($bf, $json, (New-Object System.Text.UTF8Encoding($false)))
    return Start-Job -ArgumentList $GW, $token, $idem, $tag, $run, $bf -ScriptBlock {
        param($url, $tok, $key, $tagName, $runId, $file)
        $a = @('-s', '-o', (Join-Path $env:TEMP ("a06-job-" + $tagName + "-" + $runId + ".out")), '-w', '%{http_code}', '-X', 'POST',
            '--max-time', '60', '-H', ("Authorization: Bearer " + $tok), '-H', ("Idempotency-Key: " + $key),
            '-H', ("X-Trace-Id: trace-job-" + $tagName + "-" + $runId), '-H', 'Content-Type: application/json', '--data-binary', ('@' + $file), ($url + '/v1/payroll-batches'))
        $code = & curl.exe @a 2>$null
        $status = 0; [void][int]::TryParse(([string]$code).Trim(), [ref]$status)
        Remove-Item (Join-Path $env:TEMP ("a06-job-" + $tagName + "-" + $runId + ".out")) -Force -ErrorAction SilentlyContinue
        return $status
    }
}

foreach ($k in @('HTTP_PROXY','http_proxy','HTTPS_PROXY','https_proxy','ALL_PROXY','all_proxy','NO_PROXY','no_proxy')) {
    [Environment]::SetEnvironmentVariable($k, $null, 'Process')
}

try {
    Write-Host ("A06 E2E run=$run work=$work logs=$logDir")
    $init = & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root 'sql\mysql\payment\test-mysql.ps1') -Action init -Port $MY_PORT -BaseDir $mysqlBase -Schema 'bank_payment_test'
    if ($LASTEXITCODE -ne 0) { throw "payment isolated MySQL init failed code=$LASTEXITCODE" }
    $rootPw = (Get-Content -Raw -LiteralPath (Join-Path $mysqlBase 'admin.pw')).Trim()
    Invoke-Expression (Get-Content -Raw -LiteralPath (Join-Path $mysqlBase 'test-db.env.ps1'))
    $payUrl = $env:BANK_PAYMENT_TEST_DB_URL; $payPw = $env:BANK_PAYMENT_TEST_DB_PASSWORD

    # Separate IAM and ledger schemas on the same owned temporary MySQL instance.
    [void](RootSql 'DROP DATABASE IF EXISTS bank_iam_test; CREATE DATABASE bank_iam_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;')
    $iamMig = RootFile (Join-Path $Root 'sql\mysql\iam\V1__iam_schema.sql') 'bank_iam_test'
    $iamPw = Hex 18
    $iamGrants = (Get-Content -Raw (Join-Path $Root 'sql\mysql\iam\runtime-grants.sql')) -replace 'bank_iam\.', 'bank_iam_test.'
    $ig = RootSql ("CREATE USER 'bank_iam_app'@'127.0.0.1' IDENTIFIED BY '$iamPw'; " + $iamGrants)
    [void](RootSql 'DROP DATABASE IF EXISTS bank_ledger_test; CREATE DATABASE bank_ledger_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;')
    $lm = @()
    foreach ($f in (Get-ChildItem -LiteralPath (Join-Path $Root 'sql\mysql\ledger') -Filter 'V*.sql' | Sort-Object Name)) {
        $lm += (RootFile $f.FullName 'bank_ledger_test')
    }
    $ledgerPw = Hex 18
    $ledgerGrants = (Get-Content -Raw (Join-Path $Root 'sql\mysql\ledger\runtime-grants.sql')) -replace 'bank_ledger\.', 'bank_ledger_test.'
    $lg = RootSql ("CREATE USER 'bank_ledger_app'@'127.0.0.1' IDENTIFIED BY '$ledgerPw'; " + $ledgerGrants)
    Check ($iamMig.Code -eq 0 -and $ig.Code -eq 0 -and $lg.Code -eq 0 -and (@($lm | Where-Object { $_.Code -ne 0 }).Count -eq 0)) "isolated IAM/ledger migrations and least-privilege grants applied"

    $synthPw = 'Syn' + (Hex 12) + '!9a'
    $crypto = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\org\springframework\security\spring-security-crypto') -Recurse -Filter 'spring-security-crypto-*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
    [IO.File]::WriteAllText((Join-Path $work 'HashGen.java'), 'import org.springframework.security.crypto.bcrypt.BCrypt; public class HashGen { public static void main(String[] a) { System.out.println(BCrypt.hashpw(a[0], BCrypt.gensalt(10))); } }')
    & $javac -cp $crypto -d $work (Join-Path $work 'HashGen.java') 2>$null
    $hash = (& $java -cp "$work;$crypto" HashGen $synthPw).Trim()
    $users = @(
        @('P-ENT-A-OP','entA_op','T-ENT-A','ENTERPRISE_OPERATOR'),
        @('P-ENT-B-OP','entB_op','T-ENT-B','ENTERPRISE_OPERATOR'),
        @('P-AUDITOR','auditor','T-BANK-OPS','AUDITOR'),
        @('TELLER-01','teller01','T-BANK-OPS','TELLER'),
        @('P-ADMIN','admin','T-BANK-OPS','ADMIN')
    )
    $seed = "INSERT INTO iam_tenant (tenant_id, tenant_type, display_name, status, created_at) VALUES ('T-ENT-A','ENTERPRISE','Synthetic Enterprise A','ACTIVE',UTC_TIMESTAMP(3)),('T-ENT-B','ENTERPRISE','Synthetic Enterprise B','ACTIVE',UTC_TIMESTAMP(3)),('T-BANK-OPS','BANK_OPS','Synthetic Bank Ops','ACTIVE',UTC_TIMESTAMP(3));"
    foreach ($u in $users) {
        $seed += "INSERT INTO iam_principal (principal_id, login_name, password_hash, tenant_id, principal_type, status, authz_version, created_at, updated_at) VALUES ('$($u[0])','$($u[1])','$hash','$($u[2])','USER','ACTIVE',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)); INSERT INTO iam_role (principal_id, role_code) VALUES ('$($u[0])','$($u[3])');"
    }
    $seeded = RootSql $seed 'bank_iam_test'
    Check ($seeded.Code -eq 0) "synthetic IAM users seeded in isolated schema"
    $keys = Join-Path $work 'crypto-keys'
    New-Item -ItemType Directory -Force -Path $keys | Out-Null
    $cryptoJar = Join-Path $Root 'bank-crypto\target\bank-crypto-0.1.0-SNAPSHOT.jar'
    $bc = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\org\bouncycastle\bcprov-jdk18on') -Recurse -Filter 'bcprov-jdk18on-*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
    & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool init $keys | Out-Null
    Check ($LASTEXITCODE -eq 0 -and (Test-Path -LiteralPath (Join-Path $keys 'bank-payment.current.properties'))) "runtime-only A05 data keys initialized in owned temp directory"

    $redisConf = Join-Path $work 'redis.conf'
    [IO.File]::WriteAllText($redisConf, "bind 127.0.0.1`nport $REDIS_PORT`nprotected-mode yes`nsave `"`"`nappendonly no`ndir $($work -replace '\\','/')`nlogfile `"`"`n")
    $redisProc = Start-Proc (Join-Path $redisDir 'redis-server.exe') @("`"$redisConf`"") (Join-Path $logDir 'redis.out.log') (Join-Path $logDir 'redis.err.log')
    Start-Sleep -Milliseconds 800
    $ping = & (Join-Path $redisDir 'redis-cli.exe') -h 127.0.0.1 -p $REDIS_PORT ping 2>$null
    Check ($ping -eq 'PONG') "isolated Redis 5.0.14.1 PONG on $REDIS_PORT"

    $mqDir = Join-Path $work 'rocketmq'; New-Item -ItemType Directory -Force -Path $mqDir | Out-Null
    [IO.File]::WriteAllText((Join-Path $mqDir 'namesrv.conf'), "listenPort=$NS_PORT`nkvConfigPath=$($mqDir -replace '\\','/')/namesrv-kv.json`nconfigStorePath=$($mqDir -replace '\\','/')/namesrv.properties`n")
    $store = ($mqDir -replace '\\', '/') + '/store'
    [IO.File]::WriteAllText((Join-Path $mqDir 'broker.conf'), "brokerClusterName=BankA06Cluster`nbrokerName=bank-a06-e2e-broker`nbrokerId=0`nnamesrvAddr=127.0.0.1:$NS_PORT`nbrokerIP1=127.0.0.1`nlistenPort=$BROKER_PORT`nautoCreateTopicEnable=true`nautoCreateSubscriptionGroup=true`nbrokerRole=ASYNC_MASTER`nflushDiskType=ASYNC_FLUSH`nstorePathRootDir=$store`nstorePathCommitLog=$store/commitlog`nmappedFileSizeCommitLog=10485760`nmappedFileSizeConsumeQueue=300000`ntransactionTimeOut=6000`ntransactionCheckInterval=2000`ntransactionCheckMax=30`ndiskMaxUsedSpaceRatio=98`n")
    $cp = "$rmqHome\conf;$rmqHome\lib\*"
    $nsLog = Join-Path $logDir 'namesrv'; $brLog = Join-Path $logDir 'broker'
    $ns = Start-Proc $java @('-Xms256m','-Xmx256m','-Xmn128m','-XX:MaxDirectMemorySize=256m',"-Drocketmq.home.dir=$rmqHome",("-Drmq.logback.configurationFile="+$rmqHome+'\conf\rmq.namesrv.logback.xml'),'-cp',$cp,'org.apache.rocketmq.namesrv.NamesrvStartup','-c',(Join-Path $mqDir 'namesrv.conf')) ($nsLog + '.out.log') ($nsLog + '.err.log')
    $okNs = Wait-Until { @(Get-NetTCPConnection -State Listen -LocalPort $NS_PORT -ErrorAction SilentlyContinue).Count -gt 0 } 30
    $br = Start-Proc $java @('-Xms512m','-Xmx512m','-Xmn256m','-XX:MaxDirectMemorySize=512m',"-Drocketmq.home.dir=$rmqHome",("-Drmq.logback.configurationFile="+$rmqHome+'\conf\rmq.broker.logback.xml'),'-cp',$cp,'org.apache.rocketmq.broker.BrokerStartup','-c',(Join-Path $mqDir 'broker.conf')) ($brLog + '.out.log') ($brLog + '.err.log')
    $okBr = Wait-Until { @(Get-NetTCPConnection -State Listen -LocalPort $BROKER_PORT -ErrorAction SilentlyContinue).Count -gt 0 } 40
    Check ($okNs -and $okBr) "real RocketMQ 5.3.2 namesrv=$NS_PORT broker=$BROKER_PORT started"
    if ($okNs -and $okBr) { Start-Sleep -Seconds 2 }

    $jwtSecret = Hex 32; $internalSecret = Hex 32
    $env:BANK_AUTH_ISSUER = 'bank-iam'; $env:BANK_AUTH_TOKEN_SECRET = $jwtSecret; $env:BANK_AUTH_INTERNAL_SECRET = $internalSecret
    $env:BANK_IAM_PORT = "$IAM_PORT"; $env:BANK_IAM_DB_URL = "jdbc:mysql://127.0.0.1:$MY_PORT/bank_iam_test?connectionTimeZone=UTC&characterEncoding=utf8&sslMode=DISABLED&allowPublicKeyRetrieval=true"
    $env:BANK_IAM_DB_USER = 'bank_iam_app'; $env:BANK_IAM_DB_PASSWORD = $iamPw
    $env:BANK_AUTH_AUDIENCE = 'bank-gateway,bank-ledger,bank-payment,bank-iam'; $env:BANK_IAM_TOKEN_TTL_SECONDS = '600'
    $iam = Start-Proc $java @('-Xms256m','-Xmx384m','-jar',(Join-Path $Root 'bank-iam\target\bank-iam-0.1.0-SNAPSHOT.jar')) (Join-Path $logDir 'iam.out.log') (Join-Path $logDir 'iam.err.log')
    $env:BANK_GATEWAY_PORT = "$GW_PORT"; $env:BANK_REDIS_HOST = '127.0.0.1'; $env:BANK_REDIS_PORT = "$REDIS_PORT"
    $env:BANK_IAM_URI = "http://127.0.0.1:$IAM_PORT"; $env:BANK_LEDGER_URI = "http://127.0.0.1:$LEDGER_PORT"; $env:BANK_PAYMENT_URI = "http://127.0.0.1:$PAYMENT_PORT"
    $env:BANK_GATEWAY_AUDIENCE = 'bank-gateway'; $env:BANK_AUTH_AUDIENCE = 'bank-gateway'
    $env:BANK_GATEWAY_RATE_LIMIT = '1000'; $env:BANK_GATEWAY_RATE_WINDOW_SECONDS = '30'; $env:BANK_GATEWAY_REPLAY_TTL_SECONDS = '600'
    $gatewayProc = Start-Proc $java @('-Xms256m','-Xmx384m','-jar',(Join-Path $Root 'bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar')) (Join-Path $logDir 'gateway.out.log') (Join-Path $logDir 'gateway.err.log')
    $env:BANK_LEDGER_PORT = "$LEDGER_PORT"; $env:BANK_LEDGER_DB_URL = "jdbc:mysql://127.0.0.1:$MY_PORT/bank_ledger_test?connectionTimeZone=UTC&characterEncoding=utf8&sslMode=DISABLED&allowPublicKeyRetrieval=true"
    $env:BANK_LEDGER_DB_USER = 'bank_ledger_app'; $env:BANK_LEDGER_DB_PASSWORD = $ledgerPw; $env:BANK_AUTH_ENFORCE = 'true'
    $env:BANK_AUTH_AUDIENCE = 'bank-ledger'; $env:BANK_IAM_INTROSPECT_URL = "http://127.0.0.1:$IAM_PORT/internal/v1/authz/introspect"
    $env:BANK_CRYPTO_KEY_DIR = $keys; $env:BANK_LEDGER_CRYPTO_OWNER = 'bank-ledger'; $env:BANK_CRYPTO_REQUIRE = 'true'
    $ledger = Start-Proc $java @('-Xms384m','-Xmx512m','-jar',(Join-Path $Root 'bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar')) (Join-Path $logDir 'ledger.out.log') (Join-Path $logDir 'ledger.err.log')

    function Start-Payment([string]$suffix, [string]$recovery, [int]$stale, [int]$itemDelay) {
        $env:BANK_PAYMENT_PORT = "$PAYMENT_PORT"; $env:BANK_PAYMENT_DB_URL = $payUrl; $env:BANK_PAYMENT_DB_USER = 'bank_payment_app'; $env:BANK_PAYMENT_DB_PASSWORD = $payPw
        $env:BANK_AUTH_AUDIENCE = 'bank-payment'; $env:BANK_PAYMENT_AUTH_AUDIENCE = 'bank-payment'; $env:BANK_PAYROLL_AUTH_ENFORCE = 'true'
        $env:BANK_AUTH_ENFORCE = 'true'; $env:BANK_PAYMENT_URI = "http://127.0.0.1:$PAYMENT_PORT"; $env:BANK_LEDGER_URI = "http://127.0.0.1:$LEDGER_PORT"
        $env:BANK_CRYPTO_KEY_DIR = $keys; $env:BANK_CRYPTO_OWNER = 'bank-payment'
        $env:BANK_ROCKETMQ_NAMESRV = "127.0.0.1:$NS_PORT"; $env:BANK_PAYROLL_MQ_ENABLED = 'true'
        $env:BANK_PAYROLL_TOPIC = 'BANK_PAYROLL_BATCH_A06_E2E'; $env:BANK_PAYROLL_PRODUCER_GROUP = 'bank-payment-a06-e2e-tx-v1'; $env:BANK_PAYROLL_CONSUMER_GROUP = 'bank-payment-a06-e2e-consume-v1'
        $env:BANK_PAYROLL_RECOVERY_ENABLED = $recovery; $env:BANK_PAYROLL_RECOVERY_STALE_SECONDS = "$stale"; $env:BANK_PAYROLL_RECOVERY_SCAN_INTERVAL_MS = '1200'
        $env:BANK_PAYROLL_TEST_DELAY_BEFORE_SEND_MS = '250'; $env:BANK_PAYROLL_TEST_UNKNOWN_AFTER_COMMIT_PREFIX = 'TXCHECK-'; $env:BANK_PAYROLL_TEST_ITEM_DELAY_MS = "$itemDelay"
        return (Start-Proc $java @('-Xms384m','-Xmx640m','-jar',(Join-Path $Root 'bank-payment\target\bank-payment-0.1.0-SNAPSHOT.jar')) (Join-Path $logDir ("payment-" + $suffix + '.out.log')) (Join-Path $logDir ("payment-" + $suffix + '.err.log')))
    }
    $paymentProc = Start-Payment 'p1' 'false' 30 700
    Check ((Wait-Up 'iam' "http://127.0.0.1:$IAM_PORT/actuator/health") -and (Wait-Up 'gateway' "$GW/actuator/health") -and (Wait-Up 'ledger' "http://127.0.0.1:$LEDGER_PORT/actuator/health") -and (Wait-Up 'payment' "$PAY/actuator/health")) "IAM/Gateway/Ledger/Payment UP on isolated ports"

    function Login([string]$u) { return Http 'POST' "$GW/v1/auth/login" @{ 'X-Trace-Id' = "trace-login-$u-$run" } @{ username = $u; password = $synthPw } }
    $tokens = @{}
    foreach ($u in $users) { $lr = Login $u[1]; if ($lr.Status -eq 200) { $tokens[$u[1]] = $lr.Body.token } }
    Check ($tokens.Count -eq $users.Count) "all 5 synthetic principals logged in via gateway/IAM"
    $tA = $tokens['entA_op']; $tB = $tokens['entB_op']; $tAud = $tokens['auditor']; $tTeller = $tokens['teller01']; $tAdmin = $tokens['admin']

    function PostGw([string]$token, [string]$path, $body, [string]$tag) {
        $h = Hdr $token ("trace-$tag-$run"); $h['Idempotency-Key'] = Idem $tag
        return Http 'POST' ($GW + $path) $h $body
    }
    function Grant([string]$principal, [string]$type, [string]$rid) {
        return Http 'POST' "$GW/v1/admin/principals/$principal/grants" (Hdr $tAdmin ("trace-grant-$principal-$run")) @{ resourceType = $type; resourceId = $rid }
    }
    $cA = PostGw $tTeller '/v1/customers' @{ customerType = 'CORPORATE'; credentialRef = "SIM-REF-A06-CA-$run"; requestNo = "REQ-A06-CA-$run" } 'custA'
    $cB = PostGw $tTeller '/v1/customers' @{ customerType = 'CORPORATE'; credentialRef = "SIM-REF-A06-CB-$run"; requestNo = "REQ-A06-CB-$run" } 'custB'
    $accA = PostGw $tTeller '/v1/accounts' @{ customerId = $cA.Body.customerId; productCode = 'DEMAND_CNY'; currency = 'CNY'; requestNo = "REQ-A06-ACCA-$run" } 'accA'
    $accB = PostGw $tTeller '/v1/accounts' @{ customerId = $cB.Body.customerId; productCode = 'DEMAND_CNY'; currency = 'CNY'; requestNo = "REQ-A06-ACCB-$run" } 'accB'
    $A = $accA.Body.accountId; $B = $accB.Body.accountId
    $g1 = Grant 'P-ENT-A-OP' 'CUSTOMER' $cA.Body.customerId; $g2 = Grant 'P-ENT-A-OP' 'ACCOUNT' $A
    $g3 = Grant 'P-ENT-B-OP' 'CUSTOMER' $cB.Body.customerId; $g4 = Grant 'P-ENT-B-OP' 'ACCOUNT' $B
    $g5 = Grant 'P-AUDITOR' 'ACCOUNT' $A
    Check ($accA.Status -eq 200 -and $accB.Status -eq 200 -and $g1.Status -eq 200 -and $g2.Status -eq 200 -and $g3.Status -eq 200 -and $g4.Status -eq 200 -and $g5.Status -eq 200) "enterprise A/B accounts created and payer grants established"

    $ref1 = "BEN-A06-001-$run"; $ref2 = "BEN-A06-002-$run"
    $batch1 = "PAYROLL-A06-OK-$run"; $body1 = PaymentBody $batch1 $A @((Item 'A06-W1' 10000 $ref1), (Item 'A06-W2' 20000 $ref2))
    $r1 = PostPay $tA $body1 'ok1'
    Check ($r1.Status -eq 202 -and $r1.Body.status -eq 'ACCEPTED' -and $r1.Body.acceptedCount -eq 2 -and $r1.Body.paidCount -eq 0 -and $r1.Body.queryUrl -and $r1.Body.itemsUrl) "POST via gateway -> 202 ACCEPTED, query URLs, never claims paid"
    $pb1 = $r1.Body.batchNo
    $wait1 = Wait-Until { (PaymentSql "SELECT CONCAT(distribution_status,'/',status,'/',distributed_count,'/',(SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=b.id),'/',(SELECT COUNT(*) FROM payroll_inbox i WHERE i.batch_no=b.batch_no)) FROM payroll_batch b WHERE batch_no='$pb1'") -eq 'DISTRIBUTED/PENDING_PAYMENT/2/2/1' } 30
    Check $wait1 "batch 1 distributed: 2 unique PENDING_PAYMENT tasks and inbox"
    $q1 = GetPay $tA "/v1/payroll-batches/$pb1" 'query1'
    Check ($q1.Status -eq 200 -and $q1.Body.status -eq 'PENDING_PAYMENT' -and $q1.Body.distributionStatus -eq 'DISTRIBUTED' -and $q1.Body.acceptedCount -eq 2 -and $q1.Body.pendingPaymentCount -eq 2 -and $q1.Body.pendingDistributionCount -eq 0 -and $q1.Body.paidCount -eq 0 -and $q1.Body.unknownCount -eq 0 -and $q1.Body.failedCount -eq 0) "GET batch shows item-derived accepted/distributed/pending, paid/unknown/failed all 0"
    $ip1 = GetPay $tA "/v1/payroll-batches/$pb1/items?limit=1" 'items1'
    $ip2 = GetPay $tA ("/v1/payroll-batches/$pb1/items?limit=1&cursor=" + $ip1.Body.nextCursor) 'items2'
    Check ($ip1.Status -eq 200 -and $ip1.Body.items.Count -eq 1 -and $ip1.Body.hasMore -eq $true -and $ip2.Status -eq 200 -and $ip2.Body.items.Count -eq 1 -and $ip2.Body.hasMore -eq $false) "items cursor pagination returns 1+1"
    Check (($ip1.Text + $ip2.Text) -notmatch 'BEN-A06' -and ($ip1.Body.items[0].payeeRefMask -match '\*')) "item query returns only masked payee references, never plaintext"
    $cross = GetPay $tB "/v1/payroll-batches/$pb1" 'cross'
    Check ($cross.Status -eq 404 -and $cross.Body.code -eq 'PAYROLL_BATCH_NOT_FOUND') "cross-tenant batch query rejected 404"
    $crossItems = GetPay $tB "/v1/payroll-batches/$pb1/items" 'crossitems'
    Check ($crossItems.Status -eq 404) "cross-tenant item query rejected 404"

    $key1 = Idem 'ok1-lost'
    $replay = Http 'POST' "$GW/v1/payroll-batches" (@{ Authorization = "Bearer $tA"; 'X-Trace-Id' = "trace-replay-$run"; 'Idempotency-Key' = $key1 }) $body1
    Check ($replay.Status -eq 202 -and $replay.Body.replayed -eq $true -and $replay.Body.batchNo -eq $pb1) "new Idempotency-Key + same request replays original batch"
    $sameKey = Idem 'samekey'
    $sameKeyH = Hdr $tA "trace-samekey-1-$run"; $sameKeyH['Idempotency-Key'] = $sameKey
    $sameKeyFirst = Http 'POST' "$GW/v1/payroll-batches" $sameKeyH $body1
    $sameKeyH2 = Hdr $tA "trace-samekey-2-$run"; $sameKeyH2['Idempotency-Key'] = $sameKey
    $againSame = Http 'POST' "$GW/v1/payroll-batches" $sameKeyH2 $body1
    Check ($sameKeyFirst.Status -eq 202 -and $againSame.Status -eq 409 -and $againSame.Body.code -eq 'REQUEST_REPLAYED') "gateway Redis replay guard rejects same Idempotency-Key (409)"
    $diff = PostPay $tA (PaymentBody $batch1 $A @((Item 'A06-W1' 10000 $ref1), (Item 'A06-W2' 20001 $ref2))) 'diff'
    Check ($diff.Status -eq 409 -and $diff.Body.code -eq 'IDEMPOTENCY_CONFLICT') "same batch number + changed economics -> 409 IDEMPOTENCY_CONFLICT"
    $crossItem = PostPay $tA (PaymentBody "PAYROLL-A06-CROSS-$run" $A @((Item 'A06-W1' 100 $ref1))) 'crossitem'
    Check ($crossItem.Status -eq 409 -and $crossItem.Body.code -eq 'ITEM_ALREADY_USED') "same item number in a different batch -> 409 ITEM_ALREADY_USED"

    $paidBody = PaymentBody "PAYROLL-A06-PAID-$run" $A @((Item 'A06-PAID-1' 100 $ref1 'PAID'))
    $paidR = PostPay $tA $paidBody 'paid'
    $pendingBody = PaymentBody "PAYROLL-A06-PENDING-$run" $A @((Item 'A06-PEND-1' 100 $ref1)) 'PENDING'
    $pendingR = PostPay $tA $pendingBody 'pending'
    Check ($paidR.Status -eq 409 -and $paidR.Body.code -eq 'UPSTREAM_ALREADY_PAID' -and $pendingR.Status -eq 422 -and $pendingR.Body.code -eq 'UPSTREAM_NOT_APPROVED') "upstream paid/unapproved records are refused without acceptance"
    Check ((PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no IN ('PAYROLL-A06-PAID-$run','PAYROLL-A06-PENDING-$run')") -eq '0' -and (PaymentSql "SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_item i ON i.id=t.item_id WHERE i.client_item_no IN ('A06-PAID-1','A06-PEND-1')") -eq '0') "paid/unapproved records generated zero batches and zero payment tasks"

    # A06-R1: top-level and item payment status combinations must reject before any half message / DB write.
    $r1TopPaid = "R1-TOP-PAID-$run"; $r1TopPaidRow = "R1-ROW-PAID-$run"
    $r1TopUnknown = "R1-TOP-UNKNOWN-$run"; $r1UnknownRow = "R1-ROW-UNKNOWN-$run"
    $r1ItemPaid = "R1-ITEM-PAID-$run"; $r1ItemPaidRow = "R1-ROW-ITEM-PAID-$run"
    $r1ItemUnknown = "R1-ITEM-UNKNOWN-$run"; $r1ItemUnknownRow = "R1-ROW-ITEM-UNKNOWN-$run"
    $r1MixedPaid = "R1-MIXED-PAID-$run"
    $r1MixedPriority = "R1-MIXED-PRIORITY-$run"
    $r1MixedUnknown = "R1-MIXED-UNKNOWN-$run"
    $r1PaidUnknown = "R1-PAID-AND-UNKNOWN-$run"
    $r1UnknownPaid = "R1-UNKNOWN-AND-PAID-$run"
    $r1InheritPaid = "R1-INHERIT-PAID-$run"
    $r1InheritUnknown = "R1-INHERIT-UNKNOWN-$run"
    $r1Rejects = @(
        @{ Tag='r1-top-paid'; Client=$r1TopPaid; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1TopPaid $A @((Item $r1TopPaidRow 133 $ref1 'UNPAID')) 'APPROVED' 'PAID') },
        @{ Tag='r1-top-unknown'; Client=$r1TopUnknown; Expected='UPSTREAM_PAYMENT_STATUS_UNCONFIRMED'; Body=(PaymentBody $r1TopUnknown $A @((Item $r1UnknownRow 133 $ref1 'UNPAID')) 'APPROVED' 'UNKNOWN') },
        @{ Tag='r1-item-paid'; Client=$r1ItemPaid; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1ItemPaid $A @((Item $r1ItemPaidRow 133 $ref1 'PAID')) 'APPROVED' 'UNPAID') },
        @{ Tag='r1-item-unknown'; Client=$r1ItemUnknown; Expected='UPSTREAM_PAYMENT_STATUS_UNCONFIRMED'; Body=(PaymentBody $r1ItemUnknown $A @((Item $r1ItemUnknownRow 133 $ref1 'UNKNOWN')) 'APPROVED' 'UNPAID') },
        @{ Tag='r1-mixed-paid'; Client=$r1MixedPaid; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1MixedPaid $A @((Item "R1-MIXED-ROW-A-$run" 133 $ref1 'UNPAID'), (Item "R1-MIXED-ROW-B-$run" 133 $ref1 'PAID'))) },
        @{ Tag='r1-mixed-priority'; Client=$r1MixedPriority; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1MixedPriority $A @((Item "R1-MIXED-ROW-C-$run" 133 $ref1 'UNKNOWN'), (Item "R1-MIXED-ROW-D-$run" 133 $ref1 'PAID')) 'APPROVED' 'UNPAID') },
        @{ Tag='r1-mixed-unknown'; Client=$r1MixedUnknown; Expected='UPSTREAM_PAYMENT_STATUS_UNCONFIRMED'; Body=(PaymentBody $r1MixedUnknown $A @((Item "R1-MIXED-ROW-E-$run" 133 $ref1 'UNKNOWN'), (Item "R1-MIXED-ROW-F-$run" 133 $ref1 'UNPAID')) 'APPROVED' 'UNPAID') },
        @{ Tag='r1-paid-and-unknown'; Client=$r1PaidUnknown; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1PaidUnknown $A @((Item "R1-PAID-UNKNOWN-ROW-$run" 133 $ref1 'UNKNOWN')) 'APPROVED' 'PAID') },
        @{ Tag='r1-unknown-and-paid'; Client=$r1UnknownPaid; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1UnknownPaid $A @((Item "R1-UNKNOWN-PAID-ROW-$run" 133 $ref1 'PAID')) 'APPROVED' 'UNKNOWN') },
        @{ Tag='r1-inherit-paid'; Client=$r1InheritPaid; Expected='UPSTREAM_ALREADY_PAID'; Body=(PaymentBody $r1InheritPaid $A @((Item "R1-INHERIT-PAID-ROW-$run" 133 $ref1 'OMIT')) 'APPROVED' 'PAID') },
        @{ Tag='r1-inherit-unknown'; Client=$r1InheritUnknown; Expected='UPSTREAM_PAYMENT_STATUS_UNCONFIRMED'; Body=(PaymentBody $r1InheritUnknown $A @((Item "R1-INHERIT-UNKNOWN-ROW-$run" 133 $ref1 'OMIT')) 'APPROVED' 'UNKNOWN') }
    )
    foreach ($c in $r1Rejects) {
        $resp = PostPay $tA $c.Body $c.Tag
        $key = "T-ENT-A#" + $c.Client
        $counts = BusinessKeyCounts $key
        $sends = @(Select-String -LiteralPath (Join-Path $logDir 'payment-p1.out.log') -Pattern ('PAYROLL_HALF_SEND clientBatchNo=' + [regex]::Escape($c.Client) + ' ') -ErrorAction SilentlyContinue).Count
        Check ($resp.Status -eq 409 -and $resp.Body.code -eq $c.Expected -and $counts -eq '0,0,0,0,0,0' -and $sends -eq 0) "R1 conflict $($c.Tag) -> 409 $($c.Expected); rows(batch,item,decision,task,inbox,check)=$counts halfSends=$sends"
    }

    $paidKey = "T-ENT-A#$r1TopPaid"
    $r1PaidCorrected = PaymentBody $r1TopPaid $A @((Item $r1TopPaidRow 133 $ref1 'UNPAID')) 'APPROVED' 'UNPAID'
    $paidCorr = PostPay $tA $r1PaidCorrected 'r1-paid-corrected'
    $paidDist = Wait-Until { (PaymentSql "SELECT CONCAT((SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.business_key='$paidKey'),',',(SELECT COUNT(*) FROM payroll_inbox WHERE business_key='$paidKey'))") -eq '1,1' } 30
    $paidRetry = PostPay $tA $r1PaidCorrected 'r1-paid-retry'
    $paidCounts = BusinessKeyCounts $paidKey
    $paidSends = @(Select-String -LiteralPath (Join-Path $logDir 'payment-p1.out.log') -Pattern ('PAYROLL_HALF_SEND clientBatchNo=' + [regex]::Escape($r1TopPaid) + ' ') -ErrorAction SilentlyContinue).Count
    Check ($paidCorr.Status -eq 202 -and $paidDist -and $paidRetry.Status -eq 202 -and $paidRetry.Body.replayed -eq $true -and $paidCounts -eq '1,1,1,1,1,0' -and $paidSends -eq 1) "R1 paid conflict corrected with same business/item numbers -> 202, replay=true, rows=$paidCounts halfSends=$paidSends"

    $unknownKey = "T-ENT-A#$r1TopUnknown"
    $r1UnknownCorrected = PaymentBody $r1TopUnknown $A @((Item $r1UnknownRow 133 $ref1 'OMIT'))
    $unknownCorr = PostPay $tA $r1UnknownCorrected 'r1-unknown-corrected'
    $unknownDist = Wait-Until { (PaymentSql "SELECT CONCAT((SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.business_key='$unknownKey'),',',(SELECT COUNT(*) FROM payroll_inbox WHERE business_key='$unknownKey'))") -eq '1,1' } 30
    $unknownRetry = PostPay $tA $r1UnknownCorrected 'r1-unknown-retry'
    $unknownCounts = BusinessKeyCounts $unknownKey
    $unknownSends = @(Select-String -LiteralPath (Join-Path $logDir 'payment-p1.out.log') -Pattern ('PAYROLL_HALF_SEND clientBatchNo=' + [regex]::Escape($r1TopUnknown) + ' ') -ErrorAction SilentlyContinue).Count
    Check ($unknownCorr.Status -eq 202 -and $unknownDist -and $unknownRetry.Status -eq 202 -and $unknownRetry.Body.replayed -eq $true -and $unknownCounts -eq '1,1,1,1,1,0' -and $unknownSends -eq 1) "R1 unknown conflict corrected as documented omitted-status default -> 202, replay=true, rows=$unknownCounts halfSends=$unknownSends"

    $r1Legal = "R1-LEGAL-$run"; $r1LegalRow = "R1-LEGAL-ROW-$run"; $r1LegalKey = "T-ENT-A#$r1Legal"
    $r1LegalBody = PaymentBody $r1Legal $A @((Item $r1LegalRow 133 $ref1 'UNPAID')) 'APPROVED' 'UNPAID'
    $legalAccepted = PostPay $tA $r1LegalBody 'r1-legal'
    $legalDist = Wait-Until { (PaymentSql "SELECT CONCAT((SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.business_key='$r1LegalKey'),',',(SELECT COUNT(*) FROM payroll_inbox WHERE business_key='$r1LegalKey'))") -eq '1,1' } 30
    $legalRetry = PostPay $tA $r1LegalBody 'r1-legal-retry'
    $legalCounts = BusinessKeyCounts $r1LegalKey
    $legalSends = @(Select-String -LiteralPath (Join-Path $logDir 'payment-p1.out.log') -Pattern ('PAYROLL_HALF_SEND clientBatchNo=' + [regex]::Escape($r1Legal) + ' ') -ErrorAction SilentlyContinue).Count
    Check ($legalAccepted.Status -eq 202 -and $legalDist -and $legalRetry.Status -eq 202 -and $legalRetry.Body.replayed -eq $true -and $legalCounts -eq '1,1,1,1,1,0' -and $legalSends -eq 1) "R1 legal all-UNPAID control -> 202, replay=true, rows=$legalCounts halfSends=$legalSends"

    $badAmount = PaymentBody "PAYROLL-A06-BAD-$run" $A @((Item 'A06-BAD-1' 100 $ref1))
    $badRaw = $badAmount | ConvertTo-Json -Depth 8 -Compress
    $badRaw = $badRaw -replace '"amountFen":100', '"amountFen":10.9'
    $badHdr = Hdr $tA "trace-bad-$run"; $badHdr['Idempotency-Key'] = Idem 'bad'
    $badF = RawHttp 'POST' "$GW/v1/payroll-batches" $badHdr $badRaw
    $dupRaw = '{"clientBatchNo":"PAYROLL-A06-DUP-' + $run + '","payerAccountId":"' + $A + '","currency":"CNY","totalCount":1,"totalFen":100,"items":[{"clientItemNo":"A06-DUP-1","payeeRef":"' + $ref1 + '","amountFen":100,"amountFen":100}]}'
    $dupHdr = Hdr $tA "trace-dup-$run"; $dupHdr['Idempotency-Key'] = Idem 'dup'
    $dupF = RawHttp 'POST' "$GW/v1/payroll-batches" $dupHdr $dupRaw
    $sumBody = PaymentBody "PAYROLL-A06-SUM-$run" $A @((Item 'A06-SUM-1' 100 $ref1))
    $sumBody.totalFen = 101
    $sumF = PostPay $tA $sumBody 'sum'
    Check ($badF.Status -eq 400 -and $dupF.Status -eq 400 -and $sumF.Status -eq 400 -and $sumF.Body.code -eq 'TOTAL_AMOUNT_MISMATCH') "HTTP rejects fractional amount, duplicate JSON field, and total mismatch (400)"
    Check ((PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no LIKE 'PAYROLL-A06-BAD-$run%' OR client_batch_no LIKE 'PAYROLL-A06-DUP-$run%' OR client_batch_no LIKE 'PAYROLL-A06-SUM-$run%'") -eq '0') "invalid HTTP requests left zero batches"

    $forgedNoTok = Http 'GET' "$PAY/v1/payroll-batches/$pb1" @{ 'X-Client-Id' = 'T-ENT-A'; 'X-Auth-Tenant' = 'T-ENT-A'; 'X-Auth-Roles' = 'ENTERPRISE_OPERATOR'; 'X-Auth-Subject' = 'P-ENT-A-OP' } $null
    Check ($forgedNoTok.Status -eq 401 -and $forgedNoTok.Body.code -eq 'UNAUTHENTICATED') "direct payment with forged identity headers but no token -> 401"
    $forgeBody = PaymentBody "PAYROLL-A06-FORGE-$run" $A @((Item "A06-F-$run" 300 $ref1))
    $forgeH = @{ Authorization = "Bearer $tA"; 'X-Trace-Id' = "trace-forge-$run"; 'Idempotency-Key' = (Idem 'forge'); 'X-Auth-Tenant' = 'T-ENT-B'; 'X-Auth-Subject' = 'P-ENT-B-OP'; 'X-Auth-Roles' = 'ENTERPRISE_OPERATOR,ADMIN'; 'X-Client-Id' = 'T-ENT-B' }
    $forge = Http 'POST' "$PAY/v1/payroll-batches" $forgeH $forgeBody
    $forgeBatchNo = $forge.Body.batchNo
    $forgeTenant = PaymentSql "SELECT tenant_id FROM payroll_batch WHERE batch_no='$forgeBatchNo'"
    Check ($forge.Status -eq 202 -and $forgeTenant -eq 'T-ENT-A') "direct payment ignores forged X-Auth/X-Client headers and uses verified tenant (status=$($forge.Status) code=$($forge.Body.code) message=$($forge.Body.message) batch=$forgeBatchNo tenant=$forgeTenant)"
    $audDeny = PostPay $tAud (PaymentBody "PAYROLL-A06-AUD-$run" $A @((Item 'A06-AUD-1' 100 $ref1))) 'auddeny'
    $otherPayer = PostPay $tA (PaymentBody "PAYROLL-A06-OTHER-$run" $B @((Item 'A06-OTHER-1' 100 $ref1))) 'otherpayer'
    Check ($audDeny.Status -eq 403 -and $otherPayer.Status -eq 403 -and $otherPayer.Body.code -eq 'PAYER_ACCOUNT_NOT_AUTHORIZED') "non-enterprise role and ungranted payer account denied 403"

    $sameBodyJson = PaymentBody "PAYROLL-A06-CONC-$run" $A @((Item "A06-C-$run-1" 100 $ref1), (Item "A06-C-$run-2" 200 $ref2)) | ConvertTo-Json -Depth 8 -Compress
    $jobs = @()
    for ($i = 0; $i -lt 5; $i++) { $jobs += PayloadJob $tA (Idem "conc$i") $sameBodyJson "conc$i" }
    [void](Wait-Job $jobs -Timeout 90)
    $concStatuses = @(); foreach ($j in $jobs) { $concStatuses += Receive-Job $j; Remove-Job $j -Force }
    $concOk = @($concStatuses | Where-Object { $_ -eq 202 }).Count
    $concBatchNo = PaymentSql "SELECT batch_no FROM payroll_batch WHERE client_batch_no='PAYROLL-A06-CONC-$run'"
    Check ($concOk -eq 5 -and $concBatchNo -ne '' -and (PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no='PAYROLL-A06-CONC-$run'") -eq '1' -and (PaymentSql "SELECT COUNT(*) FROM payroll_item WHERE batch_id=(SELECT id FROM payroll_batch WHERE batch_no='$concBatchNo')") -eq '2') "5 concurrent same submissions -> all 202, one batch/two items (statuses=$($concStatuses -join ','))"

    $raceClient = "PAYROLL-A06-RACE-$run"
    $raceJobs = @()
    for ($i = 0; $i -lt 3; $i++) {
        $rb = PaymentBody $raceClient $A @((Item "A06-R-$run-COMMON" 100 $ref1), (Item "A06-R-$run-V$i" 10 $ref2)) | ConvertTo-Json -Depth 8 -Compress
        $raceJobs += PayloadJob $tA (Idem "race$i") $rb "race$i"
    }
    [void](Wait-Job $raceJobs -Timeout 90)
    $raceStatuses = @(); foreach ($j in $raceJobs) { $raceStatuses += Receive-Job $j; Remove-Job $j -Force }
    $raceOk = @($raceStatuses | Where-Object { $_ -eq 202 }).Count
    $raceConflict = @($raceStatuses | Where-Object { $_ -eq 409 }).Count
    Check ($raceOk -eq 1 -and $raceConflict -eq 2 -and (PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no='$raceClient'") -eq '1' -and (PaymentSql "SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK' AND business_key LIKE '%$raceClient%'") -ge '1') "3 concurrent same-number/different-content: 1 accepted + 2 rollbacks; only one batch"
    $raceBatchNo = PaymentSql "SELECT batch_no FROM payroll_batch WHERE client_batch_no='$raceClient'"
    Check ((Wait-Until { (PaymentSql "SELECT CONCAT(distributed_count,'/',(SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=b.id)) FROM payroll_batch b WHERE batch_no='$raceBatchNo'") -eq '2/2' } 30)) "rolled-back concurrent variants produced no payment tasks; winner has exactly 2"

    $txClient = "TXCHECK-RECOVER1-$run"
    $txBody = PaymentBody $txClient $A @((Item "A06-TX-$run-1" 1000 $ref1), (Item "A06-TX-$run-2" 2000 $ref2))
    $txR = PostPay $tA $txBody 'txcheck'
    Check ($txR.Status -eq 503 -and $txR.Body.code -eq 'ACCEPTANCE_RESULT_UNKNOWN') "TXCHECK prefix simulates committed local transaction with lost broker acknowledgement -> 503 Unknown"
    $txKey = "T-ENT-A#$txClient"
    $txDone = Wait-Until { (PaymentSql "SELECT COUNT(*) FROM payroll_tx_check_log WHERE business_key='$txKey' AND observed_state='COMMIT'") -ge '1' -and (PaymentSql "SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.client_batch_no='$txClient'") -eq '2' } 35
    Check $txDone "real Broker checkback used original txId+businessKey and committed message; consumer created 2 tasks"
    $txReplay = PostPay $tA $txBody 'txreplay'
    Check ($txReplay.Status -eq 202 -and $txReplay.Body.replayed -eq $true) "after lost response, same clientBatchNo retry returns original batch"

    $dbDownClient = "TXCHECK-DBDOWN-$run"
    $dbDownBody = PaymentBody $dbDownClient $A @((Item "A06-DBD-$run-1" 777 $ref1))
    $dbDownR = PostPay $tA $dbDownBody 'dbdown'
    Check ($dbDownR.Status -eq 503 -and $dbDownR.Body.code -eq 'ACCEPTANCE_RESULT_UNKNOWN') "second TXCHECK committed then reported Unknown before primary DB outage"
    $stopDb = & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root 'sql\mysql\payment\test-mysql.ps1') -Action stop -Port $MY_PORT -BaseDir $mysqlBase -Schema 'bank_payment_test'
    $dbStopped = ($LASTEXITCODE -eq 0)
    $dbKey = "T-ENT-A#$dbDownClient"
    $unknownLogged = Wait-Until { @(Select-String -LiteralPath (Join-Path $logDir 'payment-p1.out.log') -Pattern ('PAYROLL_CHECKBACK.*' + [regex]::Escape($dbKey) + '.*decision=UNKNOWN reason=DB_UNAVAILABLE') -ErrorAction SilentlyContinue).Count -ge 1 } 25
    Check ($dbStopped -and $unknownLogged) "primary DB unavailable during real Broker checkback -> handler logged/returned UNKNOWN"
    $startDb = & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root 'sql\mysql\payment\test-mysql.ps1') -Action start -Port $MY_PORT -BaseDir $mysqlBase -Schema 'bank_payment_test'
    $dbRestart = ($LASTEXITCODE -eq 0)
    $converged = Wait-Until { (PaymentSql "SELECT COUNT(*) FROM payroll_tx_check_log WHERE business_key='$dbKey' AND observed_state='COMMIT'") -ge '1' -and (PaymentSql "SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id WHERE b.client_batch_no='$dbDownClient'") -eq '1' } 40
    Check ($dbRestart -and $converged) "after primary DB recovery, Broker checkback converged to COMMIT and consumer distributed task"

    $killClient = "PAYROLL-A06-KILL-$run"
    $killItems = @(); for ($i = 1; $i -le 5; $i++) { $killItems += Item "A06-K-$run-$i" (100 * $i) $ref1 }
    $killR = PostPay $tA (PaymentBody $killClient $A $killItems) 'kill'
    $killBatch = $killR.Body.batchNo
    $partial = Wait-Until {
        $n = PaymentSql "SELECT distributed_count FROM payroll_batch WHERE batch_no='$killBatch'"
        return ($n -match '^\d+$' -and [int]$n -ge 1 -and [int]$n -lt 5)
    } 20
    $partialCount = PaymentSql "SELECT distributed_count FROM payroll_batch WHERE batch_no='$killBatch'"
    if ($partial) { Stop-Process -Id $paymentProc.Id -Force -ErrorAction SilentlyContinue; Start-Sleep -Milliseconds 500 }
    Check ($killR.Status -eq 202 -and $partial) "payment process killed after distribution committed partially ($partialCount/5)"
    $paymentProc = Start-Payment 'p2' 'true' 2 150
    $up2 = Wait-Up 'payment-p2' "$PAY/actuator/health"
    $resumed = Wait-Until {
        (PaymentSql "SELECT CONCAT(distributed_count,'/',(SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=b.id),'/',(SELECT COUNT(*) FROM payroll_inbox WHERE batch_no=b.batch_no)) FROM payroll_batch b WHERE batch_no='$killBatch'") -eq '5/5/1'
    } 75
    Check ($up2 -and $resumed) "restarted consumer resumed partially committed batch to 5/5/1 without loss"
    Check ((PaymentSql "SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=(SELECT id FROM payroll_batch WHERE batch_no='$killBatch')") -eq '5' -and (PaymentSql "SELECT COUNT(DISTINCT item_id) FROM payroll_payment_task WHERE batch_id=(SELECT id FROM payroll_batch WHERE batch_no='$killBatch')") -eq '5') "restart created exactly 5 unique tasks (no duplicates)"

    $recoverClient = "TXCHECK-RECOVER2-$run"
    $recoverBody = PaymentBody $recoverClient $A @((Item "A06-RC-$run-1" 111 $ref1), (Item "A06-RC-$run-2" 222 $ref2))
    $recoverR = PostPay $tA $recoverBody 'recover2'
    $recoverBatch = PaymentSql "SELECT batch_no FROM payroll_batch WHERE client_batch_no='$recoverClient'"
    $recoverDone = Wait-Until {
        (PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE batch_no='$recoverBatch' AND redelivery_count>=1 AND distribution_status='DISTRIBUTED'") -eq '1' -and
        (PaymentSql "SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=(SELECT id FROM payroll_batch WHERE batch_no='$recoverBatch')") -eq '2'
    } 30
    Check ($recoverR.Status -eq 503 -and $recoverDone) "over-window accepted batch was recovered by persisted scanner using original business key"
    Check (@(Select-String -LiteralPath (Join-Path $logDir 'payment-p2.out.log') -Pattern ('PAYROLL_REDELIVER batchNo=' + [regex]::Escape($recoverBatch)) -ErrorAction SilentlyContinue).Count -ge 1) "recovery log records original batchNo and regenerated traceId only"
    $dupAttempts = Wait-Until { [int](PaymentSql "SELECT attempts FROM payroll_inbox WHERE batch_no='$recoverBatch'") -ge 2 } 20
    Check ($dupAttempts -and (PaymentSql "SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=(SELECT id FROM payroll_batch WHERE batch_no='$recoverBatch')") -eq '2') "scanner copy plus transaction-checkback copy delivered twice; inbox recorded attempts>=2 with still 2 tasks"

    $redisKey = Idem 'redisfail'; $rfClient = "PAYROLL-A06-REDIS-$run"
    $rfBody = PaymentBody $rfClient $A @((Item "A06-RF-$run-1" 333 $ref1))
    Stop-Process -Id $redisProc.Id -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 700
    $rfH = Hdr $tA "trace-rf-$run"; $rfH['Idempotency-Key'] = $redisKey
    $rfDown = Http 'POST' "$GW/v1/payroll-batches" $rfH $rfBody
    Check ($rfDown.Status -eq 503 -and $rfDown.Body.code -eq 'REPLAY_GUARD_UNAVAILABLE' -and (PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no='$rfClient'") -eq '0') "Redis down: gateway write fail-closed 503 before payment; no batch persisted"
    $getDown = GetPay $tA "/v1/payroll-batches/$pb1" 'get-redis-down'
    Check ($getDown.Status -eq 200) "Redis down: authorized payroll GET still works"
    $redisProc = Start-Proc (Join-Path $redisDir 'redis-server.exe') @("`"$redisConf`"") (Join-Path $logDir 'redis2.out.log') (Join-Path $logDir 'redis2.err.log')
    Start-Sleep -Milliseconds 800
    $ping2 = & (Join-Path $redisDir 'redis-cli.exe') -h 127.0.0.1 -p $REDIS_PORT ping 2>$null
    $rfUp = Http 'POST' "$GW/v1/payroll-batches" $rfH $rfBody
    Check ($ping2 -eq 'PONG' -and $rfUp.Status -eq 202 -and $rfUp.Body.replayed -eq $false) "Redis restarted empty: same key/request accepted once via DB idempotency"
    $rfReplayKey = Idem 'redis-replay'
    $rfReplayH = Hdr $tA "trace-rf-replay-$run"; $rfReplayH['Idempotency-Key'] = $rfReplayKey
    $rfReplay = Http 'POST' "$GW/v1/payroll-batches" $rfReplayH $rfBody
    Check ($rfReplay.Status -eq 202 -and $rfReplay.Body.replayed -eq $true -and (PaymentSql "SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no='$rfClient'") -eq '1') "after Redis key loss: new key + original business number replays same batch (DB once)"

    $summary = PaymentSql "SELECT CONCAT('batches=',(SELECT COUNT(*) FROM payroll_batch),';items=',(SELECT COUNT(*) FROM payroll_item),';tasks=',(SELECT COUNT(*) FROM payroll_payment_task),';pending=',(SELECT COUNT(*) FROM payroll_payment_task WHERE status='PENDING_PAYMENT'),';paid_tasks=',(SELECT COUNT(*) FROM payroll_payment_task WHERE status='PAID'),';paid_batches=',(SELECT COUNT(*) FROM payroll_batch WHERE status='PAID'),';commits=',(SELECT COUNT(*) FROM payroll_tx_decision WHERE state='COMMIT'),';rollbacks=',(SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK'),';check_commit=',(SELECT COUNT(*) FROM payroll_tx_check_log WHERE observed_state='COMMIT'),';inboxes=',(SELECT COUNT(*) FROM payroll_inbox));"
    Write-Host ("A06_DB_SUMMARY " + $summary)
    Check ($summary -match 'batches=\d+;items=\d+;tasks=\d+;pending=\d+;paid_tasks=0;paid_batches=0' -and ([int](PaymentSql "SELECT COUNT(*) FROM payroll_item") -ge [int](PaymentSql "SELECT COUNT(*) FROM payroll_payment_task WHERE status='PENDING_PAYMENT'"))) "final SQL: all tasks remain PENDING_PAYMENT, zero PAID tasks/batches"
    Check ((PaymentSql "SELECT COUNT(*) FROM payroll_payment_task t LEFT JOIN payroll_item i ON i.id=t.item_id WHERE i.id IS NULL OR t.amount_fen<>i.amount_fen OR t.tenant_id<>i.tenant_id") -eq '0') "SQL task-to-item ownership/amount integrity mismatch=0"
    Check ((PaymentSql "SELECT COUNT(*) FROM payroll_item i WHERE i.status='PENDING_PAYMENT' AND NOT EXISTS (SELECT 1 FROM payroll_payment_task t WHERE t.item_id=i.id)") -eq '0') "every PENDING_PAYMENT item has a unique task"

    $leakFiles = @(Get-ChildItem -LiteralPath $logDir -Filter 'payment-*.log')
    $leaks = 0
    foreach ($lf in $leakFiles) { $leaks += @(Select-String -LiteralPath $lf.FullName -Pattern ("BEN-A06|" + [regex]::Escape($synthPw) + "|Bearer [A-Za-z0-9_-]+|eyJhbGci") -ErrorAction SilentlyContinue).Count }
    Check ($leaks -eq 0) "payment logs contain no synthetic payee refs, passwords, Bearer tokens, or JWT fragments (leaks=$leaks)"
    $checkLeak = PaymentSql "SELECT COUNT(*) FROM payroll_tx_check_log WHERE CONCAT(transaction_id,business_key,reason) REGEXP 'BEN-A06|Bearer|eyJ'" 
    Check ($checkLeak -eq '0') "checkback evidence table carries only txId/businessKey/decision (leak rows=$checkLeak)"
    Write-Host ("E2E SUMMARY run=$run passes=$passes failures=" + $fails.Count + " logs=$logDir")
    if ($fails.Count -gt 0) { Write-Host ("FAILED CHECKS: " + ($fails -join ' | ')) }
} catch {
    Write-Host ("E2E EXCEPTION: " + $_.Exception.Message + " at line " + $_.InvocationInfo.ScriptLineNumber)
    [void]$fails.Add($_.Exception.Message)
} finally {
    foreach ($p in $procs) {
        try { if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue } } catch { }
    }
    Start-Sleep -Milliseconds 400
    try {
        if (Test-Path -LiteralPath (Join-Path $mysqlBase 'admin.pw')) {
            & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root 'sql\mysql\payment\test-mysql.ps1') -Action stop -Port $MY_PORT -BaseDir $mysqlBase -Schema 'bank_payment_test' | Out-Null
        }
    } catch { Write-Host ("cleanup mysql stop warning: " + $_.Exception.Message) }
    $marker = Join-Path $work '.a06-e2e-owner'
    $fullWork = [IO.Path]::GetFullPath($work)
    $expectedPrefix = [IO.Path]::GetFullPath((Join-Path $env:TEMP 'bank-a06-e2e-'))
    if ((Test-Path -LiteralPath $marker) -and $fullWork.StartsWith($expectedPrefix, [StringComparison]::OrdinalIgnoreCase) -and (Get-Content -Raw -LiteralPath $marker) -match ("run=" + [regex]::Escape($run))) {
        Remove-Item -LiteralPath $fullWork -Recurse -Force -ErrorAction SilentlyContinue
        Write-Host ("cleanup owned workdir=" + (-not (Test-Path -LiteralPath $fullWork)))
    }
    Write-Host ("E2E cleanup: stopped own processes count=" + $procs.Count + "; logs retained at " + $logDir)
}
if ($fails.Count -gt 0) { exit 1 } else { exit 0 }
