param([string]$Root = 'D:\java--files\Bank')
$ErrorActionPreference = 'Stop'
$work = Join-Path $env:TEMP 'bank-a04-e2e'; New-Item -ItemType Directory -Force $work | Out-Null
$logDir = 'D:\DeepSeekWork\bank-a04-logs'; New-Item -ItemType Directory -Force $logDir | Out-Null
$mysql = 'D:\mysql\bin\mysql.exe'; $java = 'D:\soft\openjdk17\bin\java.exe'; $javac = 'D:\soft\openjdk17\bin\javac.exe'
$redisDir = 'D:\DeepSeekWork\bank-a04-tools\redis-5.0.14.1'
$base = Join-Path $env:TEMP 'bank-ledger-test-mysql'
$rootPw = (Get-Content -Raw -LiteralPath (Join-Path $base 'admin.pw')).Trim()
Invoke-Expression (Get-Content -Raw (Join-Path $base 'test-db.env.ps1'))
$ledgerUrl = $env:BANK_LEDGER_TEST_DB_URL; $ledgerUser = $env:BANK_LEDGER_TEST_DB_USER; $ledgerPw = $env:BANK_LEDGER_TEST_DB_PASSWORD
$run = Get-Random -Minimum 10000 -Maximum 99999
$fails = New-Object System.Collections.ArrayList; $passes = 0
function Check([bool]$cond, [string]$msg) { if ($cond) { $script:passes++; Write-Host ("PASS " + $msg) } else { [void]$script:fails.Add($msg); Write-Host ("FAIL " + $msg) } }
function Hex([int]$n) { $b = New-Object byte[] $n; $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($b); $rng.Dispose(); return ([BitConverter]::ToString($b) -replace '-','').ToLower() }
function RootSql([string]$sql, [string]$db = '') {
  $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $rootPw
  try { $a = @('--no-defaults','-h','127.0.0.1','-P','13306','-u','root','--default-character-set=utf8mb4','--batch','--skip-column-names'); if ($db) { $a += "--database=$db" }; $a += '-e'; $a += $sql; $o = & $mysql @a 2>&1; return [pscustomobject]@{Out=($o -join "`n"); Code=$LASTEXITCODE} } finally { $env:MYSQL_PWD = $old }
}
function RootFile([string]$file, [string]$db) {
  $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $rootPw
  try { $f = $file -replace '\\','/'; $o = & $mysql --no-defaults -h 127.0.0.1 -P 13306 -u root --default-character-set=utf8mb4 --batch --skip-column-names -D $db -e "SOURCE $f" 2>&1; return [pscustomobject]@{Out=($o -join "`n"); Code=$LASTEXITCODE} } finally { $env:MYSQL_PWD = $old }
}
function AppSql([string]$sql) { $old = $env:MYSQL_PWD; $env:MYSQL_PWD = $ledgerPw; try { $o = & $mysql --no-defaults -h 127.0.0.1 -P 13306 -u bank_ledger_app --default-character-set=utf8mb4 --batch --skip-column-names -D bank_ledger_test -e $sql 2>$null; return (($o | Where-Object { $_ -ne $null }) -join "`n").Trim() } finally { $env:MYSQL_PWD = $old } }
function Http([string]$method, [string]$url, [hashtable]$headers = @{}, $body = $null) {
  $tf = Join-Path $work ("resp-" + [Guid]::NewGuid().ToString('N'))
  $a = @('-s','-o',$tf,'-w','%{http_code}','-X',$method,'--max-time','30')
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
function Hdr([string]$token, [string]$trace) { return @{ Authorization = "Bearer $token"; 'X-Trace-Id' = $trace } }
function Idem([string]$tag) { return "idem-$tag-$run-$(Get-Random -Minimum 1000 -Maximum 9999)" }

$procs = @()
try {
  [void](RootSql 'DROP DATABASE IF EXISTS bank_iam_test; CREATE DATABASE bank_iam_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;' 'mysql')
  $mig = RootFile (Join-Path $Root 'sql\mysql\iam\V1__iam_schema.sql') 'bank_iam_test'
  Check ($mig.Code -eq 0) "IAM V1 migration applied (code=$($mig.Code))"
  $iamPw = Hex 18
  $grants = (Get-Content -Raw (Join-Path $Root 'sql\mysql\iam\runtime-grants.sql')) -replace 'bank_iam\.', 'bank_iam_test.'
  $sql = "CREATE USER IF NOT EXISTS 'bank_iam_app'@'127.0.0.1' IDENTIFIED BY '$iamPw'; ALTER USER 'bank_iam_app'@'127.0.0.1' IDENTIFIED BY '$iamPw'; " + $grants
  $g = RootSql $sql 'mysql'
  Check ($g.Code -eq 0) "IAM runtime account grants applied (minimal; audit append-only)"
  $synthPw = 'Syn' + (Hex 12) + '!9a'
  $crypto = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\org\springframework\security\spring-security-crypto\6.5.11') -Filter '*.jar' | Select-Object -First 1).FullName
  [IO.File]::WriteAllText((Join-Path $work 'HashGen.java'), 'import org.springframework.security.crypto.bcrypt.BCrypt; public class HashGen { public static void main(String[] a) { System.out.println(BCrypt.hashpw(a[0], BCrypt.gensalt(10))); } }')
  & $javac -cp $crypto -d $work (Join-Path $work 'HashGen.java') 2>$null
  $hash = (& $java -cp "$work;$crypto" HashGen $synthPw).Trim()
  Check ($hash.StartsWith('$2a$') -and -not ($hash -like "*$synthPw*")) "BCrypt hash generated for synthetic run-only password (not in repo/normal config)"
  $users = @(
    @('P-ENT-A-OP','entA_op','T-ENT-A','ENTERPRISE_OPERATOR'),
    @('P-ENT-B-OP','entB_op','T-ENT-B','ENTERPRISE_OPERATOR'),
    @('P-PER-1','personal1','T-PER-1','PERSONAL_CUSTOMER'),
    @('TELLER-01','teller01','T-BANK-OPS','TELLER'),
    @('P-OPS-MAKER','ops_maker','T-BANK-OPS','OPS_MAKER'),
    @('P-OPS-CHECKER','ops_checker','T-BANK-OPS','OPS_CHECKER'),
    @('P-AUDITOR','auditor','T-BANK-OPS','AUDITOR'),
    @('P-ADMIN','admin','T-BANK-OPS','ADMIN')
  )
  $seed = @("INSERT INTO iam_tenant (tenant_id, tenant_type, display_name, status, created_at) VALUES ('T-ENT-A','ENTERPRISE','Synthetic Enterprise A','ACTIVE',UTC_TIMESTAMP(3)),('T-ENT-B','ENTERPRISE','Synthetic Enterprise B','ACTIVE',UTC_TIMESTAMP(3)),('T-PER-1','PERSONAL','Synthetic Personal 1','ACTIVE',UTC_TIMESTAMP(3)),('T-BANK-OPS','BANK_OPS','Synthetic Bank Ops','ACTIVE',UTC_TIMESTAMP(3));")
  foreach ($u in $users) { $seed += "INSERT INTO iam_principal (principal_id, login_name, password_hash, tenant_id, principal_type, status, authz_version, created_at, updated_at) VALUES ('$($u[0])','$($u[1])','$hash','$($u[2])','USER','ACTIVE',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)); INSERT INTO iam_role (principal_id, role_code) VALUES ('$($u[0])','$($u[3])');" }
  $s = RootSql (($seed -join ' ') -replace "`n",' ') 'bank_iam_test'
  Check ($s.Code -eq 0) "Synthetic IAM identities/roles seeded in isolated schema only"
  foreach ($k in @('HTTP_PROXY','http_proxy','HTTPS_PROXY','https_proxy','ALL_PROXY','all_proxy','NO_PROXY','no_proxy')) { [Environment]::SetEnvironmentVariable($k, $null, 'Process') }
  $redisConf = Join-Path $work 'redis.conf'
  [IO.File]::WriteAllText($redisConf, "bind 127.0.0.1`nport 16379`nprotected-mode yes`nsave `"`"`nappendonly no`ndir $($work -replace '\\','/')`nlogfile `"`"`n")
  $redisProc = Start-Process -FilePath (Join-Path $redisDir 'redis-server.exe') -ArgumentList "`"$redisConf`"" -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logDir 'e2e-redis.out.log') -RedirectStandardError (Join-Path $logDir 'e2e-redis.err.log')
  $procs += $redisProc
  Start-Sleep -Milliseconds 900
  $ping = & (Join-Path $redisDir 'redis-cli.exe') -h 127.0.0.1 -p 16379 ping 2>$null
  Check ($ping -eq 'PONG') "Real isolated Redis 5.0.14.1 started on 127.0.0.1:16379 (PONG)"
  $jwtSecret = Hex 32
  $internalSecret = Hex 32
  $env:BANK_AUTH_ISSUER='bank-iam'; $env:BANK_AUTH_TOKEN_SECRET=$jwtSecret; $env:BANK_AUTH_INTERNAL_SECRET=$internalSecret
  $env:BANK_IAM_PORT='18091'; $env:BANK_IAM_DB_URL='jdbc:mysql://127.0.0.1:13306/bank_iam_test?connectionTimeZone=UTC&characterEncoding=utf8&sslMode=DISABLED&allowPublicKeyRetrieval=true'; $env:BANK_IAM_DB_USER='bank_iam_app'; $env:BANK_IAM_DB_PASSWORD=$iamPw; $env:BANK_AUTH_AUDIENCE='bank-gateway,bank-ledger,bank-iam'; $env:BANK_IAM_TOKEN_TTL_SECONDS='300'
  $iam = Start-Process -FilePath $java -ArgumentList '-jar', (Join-Path $Root 'bank-iam\target\bank-iam-0.1.0-SNAPSHOT.jar') -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logDir 'e2e-iam.out.log') -RedirectStandardError (Join-Path $logDir 'e2e-iam.err.log'); $procs += $iam
  $env:BANK_GATEWAY_PORT='18090'; $env:BANK_REDIS_HOST='127.0.0.1'; $env:BANK_REDIS_PORT='16379'; $env:BANK_IAM_URI='http://127.0.0.1:18091'; $env:BANK_LEDGER_URI='http://127.0.0.1:18092'; $env:BANK_GATEWAY_AUDIENCE='bank-gateway'; $env:BANK_AUTH_AUDIENCE='bank-gateway'; $env:BANK_GATEWAY_RATE_LIMIT='40'; $env:BANK_GATEWAY_RATE_WINDOW_SECONDS='30'; $env:BANK_GATEWAY_REPLAY_TTL_SECONDS='600'
  $gw = Start-Process -FilePath $java -ArgumentList '-jar', (Join-Path $Root 'bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar') -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logDir 'e2e-gateway.out.log') -RedirectStandardError (Join-Path $logDir 'e2e-gateway.err.log'); $procs += $gw
  $env:BANK_LEDGER_PORT='18092'; $env:BANK_LEDGER_DB_URL=$ledgerUrl; $env:BANK_LEDGER_DB_USER=$ledgerUser; $env:BANK_LEDGER_DB_PASSWORD=$ledgerPw; $env:BANK_AUTH_ENFORCE='true'; $env:BANK_AUTH_AUDIENCE='bank-ledger'; $env:BANK_IAM_INTROSPECT_URL='http://127.0.0.1:18091/internal/v1/authz/introspect'
  $ledger = Start-Process -FilePath $java -ArgumentList '-jar', (Join-Path $Root 'bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar') -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logDir 'e2e-ledger.out.log') -RedirectStandardError (Join-Path $logDir 'e2e-ledger.err.log'); $procs += $ledger
  function WaitUp([string]$name, [string]$url) { $r=$null; for ($i=0; $i -lt 75; $i++) { $r = Http 'GET' $url @{} $null; if ($r.Status -eq 200) { return $true }; Start-Sleep -Milliseconds 800 }; Write-Host ("DOWN " + $name + " last=" + $r.Status + " " + $r.Text); return $false }
  Check (WaitUp 'iam' 'http://127.0.0.1:18091/actuator/health') "IAM UP on 18091"
  Check (WaitUp 'gateway' 'http://127.0.0.1:18090/actuator/health') "Gateway UP on 18090"
  Check (WaitUp 'ledger' 'http://127.0.0.1:18092/actuator/health') "Ledger UP on 18092"
  $GW = 'http://127.0.0.1:18090'; $LG = 'http://127.0.0.1:18092'
  function Login([string]$u) { return Http 'POST' "$GW/v1/auth/login" @{ 'X-Trace-Id' = "trace-login-$u-$run" } @{ username = $u; password = $synthPw } }
  $badPw = Http 'POST' "$GW/v1/auth/login" @{ 'X-Trace-Id' = "trace-login-bad-$run" } @{ username = 'entA_op'; password = 'WrongSyntheticPassword!' }
  Check ($badPw.Status -eq 401 -and $badPw.Body.code -eq 'INVALID_CREDENTIALS') "wrong password login rejected 401 INVALID_CREDENTIALS"
  $tokens = @{}
  foreach ($u in $users) { $lr = Login $u[1]; if ($lr.Status -ne 200) { Check $false ("login " + $u[1] + " status=" + $lr.Status) } else { $tokens[$u[1]] = $lr.Body.token } }
  Check ($tokens.Count -eq $users.Count) "all synthetic principals logged in via gateway -> IAM"
  $tEntA = $tokens['entA_op']; $tEntB = $tokens['entB_op']; $tPer = $tokens['personal1']; $tTeller = $tokens['teller01']; $tMaker = $tokens['ops_maker']; $tChecker = $tokens['ops_checker']; $tAud = $tokens['auditor']; $tAdmin = $tokens['admin']
  function Post([string]$token, [string]$path, $body, [string]$tag) { $h = Hdr $token ("trace-$tag-$run"); $h['Idempotency-Key'] = Idem $tag; return Http 'POST' ($GW + $path) $h $body }
  function Get([string]$token, [string]$path, [string]$tag) { $h = Hdr $token ("trace-$tag-$run"); return Http 'GET' ($GW + $path) $h $null }
  $cA = Post $tTeller '/v1/customers' @{ customerType='CORPORATE'; credentialRef="SIM-REF-A04-CA-$run"; requestNo="REQ-A04-CA-$run" } 'custA'
  $cB = Post $tTeller '/v1/customers' @{ customerType='CORPORATE'; credentialRef="SIM-REF-A04-CB-$run"; requestNo="REQ-A04-CB-$run" } 'custB'
  $cP = Post $tTeller '/v1/customers' @{ customerType='PERSONAL'; credentialRef="SIM-REF-A04-CP-$run"; requestNo="REQ-A04-CP-$run" } 'custP'
  Check ($cA.Status -eq 200 -and $cB.Status -eq 200 -and $cP.Status -eq 200) "teller created synthetic customers via gateway"
  $caId=$cA.Body.customerId; $cbId=$cB.Body.customerId; $cpId=$cP.Body.customerId
  $accA = Post $tTeller '/v1/accounts' @{ customerId=$caId; productCode='DEMAND_CNY'; currency='CNY'; requestNo="REQ-A04-ACCA-$run" } 'accA'
  $accB = Post $tTeller '/v1/accounts' @{ customerId=$cbId; productCode='DEMAND_CNY'; currency='CNY'; requestNo="REQ-A04-ACCB-$run" } 'accB'
  $accP = Post $tTeller '/v1/accounts' @{ customerId=$cpId; productCode='DEMAND_CNY'; currency='CNY'; requestNo="REQ-A04-ACCP-$run" } 'accP'
  Check ($accA.Status -eq 200 -and $accB.Status -eq 200 -and $accP.Status -eq 200) "teller opened accounts A/B/P via gateway"
  $A=$accA.Body.accountId; $B=$accB.Body.accountId; $P=$accP.Body.accountId
  $till = Post $tTeller '/v1/tills' @{ tellerId='TELLER-01'; currency='CNY'; requestNo="REQ-A04-TILL-$run" } 'till'
  Check ($till.Status -eq 200) "teller opened own till"
  $tillOther = Post $tTeller '/v1/tills' @{ tellerId='TELLER-02'; currency='CNY'; requestNo="REQ-A04-TILL2-$run" } 'till2'
  Check ($tillOther.Status -eq 403 -and $tillOther.Body.code -eq 'ACCESS_DENIED') "teller cannot open till for another teller (403)"
  $tillId = $till.Body.tillId
  $sess = Post $tTeller "/v1/tills/$tillId/sessions" @{ tellerId='TELLER-01'; bizDate='2027-01-01'; requestNo="REQ-A04-SES-$run" } 'sess'
  Check ($sess.Status -eq 200) "teller opened own session"
  $sessId = $sess.Body.sessionId
  $sessOther = Post $tTeller "/v1/tills/$tillId/sessions" @{ tellerId='TELLER-02'; bizDate='2027-01-01'; requestNo="REQ-A04-SES2-$run" } 'sess2'
  Check ($sessOther.Status -eq 403) "teller cannot open session with another tellerId (403)"
  function Grant([string]$principal, [string]$type, [string]$rid) { return Http 'POST' "$GW/v1/admin/principals/$principal/grants" (Hdr $tAdmin ("trace-grant-$principal-$run")) @{ resourceType=$type; resourceId=$rid } }
  function MkGrant([string]$p, [string]$t, [string]$r, [string]$label) { $x = Grant $p $t $r; Check ($x.Status -eq 200) "admin granted $label to $p" }
  MkGrant 'TELLER-01' 'ACCOUNT' $A 'ACCOUNT A'; MkGrant 'TELLER-01' 'ACCOUNT' $P 'ACCOUNT P'
  MkGrant 'P-ENT-A-OP' 'CUSTOMER' $caId 'CUSTOMER A'; MkGrant 'P-ENT-A-OP' 'ACCOUNT' $A 'ACCOUNT A'
  MkGrant 'P-ENT-B-OP' 'CUSTOMER' $cbId 'CUSTOMER B'; MkGrant 'P-ENT-B-OP' 'ACCOUNT' $B 'ACCOUNT B'
  MkGrant 'P-PER-1' 'CUSTOMER' $cpId 'CUSTOMER P'; MkGrant 'P-PER-1' 'ACCOUNT' $P 'ACCOUNT P'
  MkGrant 'P-OPS-MAKER' 'ACCOUNT' $A 'ACCOUNT A'; MkGrant 'P-AUDITOR' 'ACCOUNT' $A 'ACCOUNT A'
  $nonAdmin = Http 'POST' "$GW/v1/admin/principals" (Hdr $tEntA ("trace-nonadmin-$run")) @{ principalId='P-X'; loginName='xx'; password='Synthetic-Pass-12345'; tenantId='T-ENT-A'; roles=@('ADMIN') }
  Check ($nonAdmin.Status -eq 403 -and $nonAdmin.Body.code -eq 'ACCESS_DENIED') "non-admin denied IAM admin endpoint (403)"
  $adminTenant = Http 'POST' "$GW/v1/admin/tenants" (Hdr $tAdmin ("trace-admin-tenant-$run")) @{ tenantId="T-EXTRA-$run"; tenantType='ENTERPRISE'; displayName='Synthetic Extra' }
  Check ($adminTenant.Status -eq 200) "admin can create tenant via admin API"
  $depA = Post $tTeller '/v1/cash-deposits' @{ slipNo="SLIP-A04-DA-$run"; accountId=$A; amountFen=100000; sessionId=$sessId; authorizationRef="AUTH-REF-A04-DA-$run" } 'depA'
  Check ($depA.Status -eq 200 -and $depA.Body.deliveryState -eq 'RECEIVED') "teller cash deposit A 100000 via gateway"
  $depB = Post $tTeller '/v1/cash-deposits' @{ slipNo="SLIP-A04-DB-$run"; accountId=$B; amountFen=100; sessionId=$sessId; authorizationRef="AUTH-REF-A04-DB-$run" } 'depB'
  Check ($depB.Status -eq 403) "teller deposit to ungranted account B denied 403"
  $depP = Post $tTeller '/v1/cash-deposits' @{ slipNo="SLIP-A04-DP-$run"; accountId=$P; amountFen=20000; sessionId=$sessId; authorizationRef="AUTH-REF-A04-DP-$run" } 'depP'
  Check ($depP.Status -eq 200) "teller cash deposit P 20000 via gateway"
  $tellerTransfer = Post $tTeller '/v1/transfers' @{ transferNo="TRF-A04-TELLER-$run"; payerAccountId=$A; payeeRef=$B; amountFen=100; currency='CNY' } 'tellerTr'
  Check ($tellerTransfer.Status -eq 403) "teller denied transfer (role not allowed)"
  $q = Get $tEntA "/v1/accounts/$A/balance" 'entA-balA'
  Check ($q.Status -eq 200 -and $q.Body.bookFen -eq 100000) "Enterprise A operator reads own granted account balance 100000"
  $qB = Get $tEntA "/v1/accounts/$B/balance" 'entA-balB'
  Check ($qB.Status -eq 403 -and $qB.Body.code -eq 'ACCESS_DENIED') "Enterprise A operator cannot read Enterprise B account (403)"
  $qP = Get $tEntA "/v1/accounts/$P/balance" 'entA-balP'
  Check ($qP.Status -eq 403) "Enterprise A operator cannot read personal account (403)"
  $trNo = "TRF-A04-A2B-$run"; $trBody = @{ transferNo=$trNo; payerAccountId=$A; payeeRef=$B; amountFen=30000; currency='CNY' }
  $kTr = Idem 'trA2B'; $hTr = Hdr $tEntA ("trace-a2b-$run"); $hTr['Idempotency-Key'] = $kTr; $hTr['X-Client-Id'] = 'T-ENT-B'; $hTr['X-Auth-Roles'] = 'ADMIN'; $hTr['X-Auth-Subject'] = 'FORGED'
  $tr = Http 'POST' "$GW/v1/transfers" $hTr $trBody
  Check ($tr.Status -eq 200 -and $tr.Body.replayed -eq $false -and $tr.Body.journalNo) "Enterprise A transfers A->B 30000 with forged X-Client-Id/X-Auth-* stripped by gateway"
  $j1 = $tr.Body.journalNo
  $trReplayH = Hdr $tEntA ("trace-a2b-replay-$run"); $trReplayH['Idempotency-Key'] = Idem 'trA2B-replay'
  $trReplay = Http 'POST' "$GW/v1/transfers" $trReplayH $trBody
  Check ($trReplay.Status -eq 200 -and $trReplay.Body.replayed -eq $true -and $trReplay.Body.journalNo -eq $j1) "new Idempotency-Key + same bizNo/content -> business replay same journal"
  $trConflictH = Hdr $tEntA ("trace-a2b-conflict-$run"); $trConflictH['Idempotency-Key'] = Idem 'trA2B-conflict'
  $trConflict = Http 'POST' "$GW/v1/transfers" $trConflictH @{ transferNo=$trNo; payerAccountId=$A; payeeRef=$B; amountFen=30001; currency='CNY' }
  Check ($trConflict.Status -eq 409 -and $trConflict.Body.code -eq 'IDEMPOTENCY_CONFLICT') "same bizNo + different content -> 409 IDEMPOTENCY_CONFLICT"
  $trReplaySameKey = Http 'POST' "$GW/v1/transfers" $hTr $trBody
  Check ($trReplaySameKey.Status -eq 409 -and $trReplaySameKey.Body.code -eq 'REQUEST_REPLAYED') "same Idempotency-Key -> gateway 409 REQUEST_REPLAYED"
  $unauthTr = Post $tEntA '/v1/transfers' @{ transferNo="TRF-A04-A-FROMB-$run"; payerAccountId=$B; payeeRef=$A; amountFen=100; currency='CNY' } 'trUnauth'
  Check ($unauthTr.Status -eq 403) "Enterprise A operator cannot debit ungranted payer account B (403)"
  $q = Get $tEntA "/v1/accounts/$A/balance" 'entA-balA2'; Check ($q.Status -eq 200 -and $q.Body.bookFen -eq 70000) "A balance 70000 after transfer"
  $tq = Get $tEntA "/v1/transactions/$trNo`?type=TRANSFER" 'entA-tx'
  Check ($tq.Status -eq 200 -and $tq.Body.journalNo -eq $j1) "Enterprise A queries own transaction (200 original journal)"
  $tqB = Get $tEntB "/v1/transactions/$trNo`?type=TRANSFER" 'entB-tx'
  Check ($tqB.Status -eq 404 -and $tqB.Body.code -eq 'TRANSACTION_NOT_FOUND') "Enterprise B cannot see Enterprise A transaction (404)"
  $qb = Get $tEntB "/v1/accounts/$B/balance" 'entB-balB'; Check ($qb.Status -eq 200 -and $qb.Body.bookFen -eq 30000) "Enterprise B reads own account 30000"
  $qbA = Get $tEntB "/v1/accounts/$A/balance" 'entB-balA'; Check ($qbA.Status -eq 403) "Enterprise B cannot read Enterprise A account (403)"
  $trB = Post $tEntB '/v1/transfers' @{ transferNo="TRF-A04-B2A-$run"; payerAccountId=$B; payeeRef=$A; amountFen=10000; currency='CNY' } 'b2a'
  Check ($trB.Status -eq 200 -and $trB.Body.journalNo) "Enterprise B transfers B->A 10000 (own granted payer)"
  $holdB = Post $tEntB '/v1/holds' @{ holdNo="HLD-A04-B-$run"; accountId=$A; amountFen=1000; currency='CNY'; reason='unauthorized hold probe'; approvalRef="APR-REF-A04-B-$run" } 'holdB'
  Check ($holdB.Status -eq 403) "Enterprise B cannot freeze Enterprise A account (403)"
  $custB = Post $tEntB '/v1/customers' @{ customerType='CORPORATE'; credentialRef="SIM-REF-A04-X-$run"; requestNo="REQ-A04-X-$run" } 'custByEntB'
  Check ($custB.Status -eq 403) "Enterprise operator denied account opening (403)"
  $qp = Get $tPer "/v1/accounts/$P/balance" 'per-balP'; Check ($qp.Status -eq 200 -and $qp.Body.bookFen -eq 20000) "Personal customer reads own account 20000"
  $qpA = Get $tPer "/v1/accounts/$A/balance" 'per-balA'; Check ($qpA.Status -eq 403) "Personal cannot read Enterprise A account (403)"
  $trP = Post $tPer '/v1/transfers' @{ transferNo="TRF-A04-P2A-$run"; payerAccountId=$P; payeeRef=$A; amountFen=5000; currency='CNY' } 'p2a'
  Check ($trP.Status -eq 200 -and $trP.Body.journalNo) "Personal transfers P->A 5000 (own granted payer)"
  $trPA = Post $tPer '/v1/transfers' @{ transferNo="TRF-A04-P-A2B-$run"; payerAccountId=$A; payeeRef=$B; amountFen=500; currency='CNY' } 'pFromA'
  Check ($trPA.Status -eq 403) "Personal cannot debit Enterprise A account (403)"
  $qp2 = Get $tPer "/v1/accounts/$P/balance" 'per-balP2'; Check ($qp2.Status -eq 200 -and $qp2.Body.bookFen -eq 15000) "Personal balance 15000 after transfer"
  $mQ = Get $tMaker "/v1/accounts/$A/balance" 'maker-read'; Check ($mQ.Status -eq 200) "Ops maker can read granted account (200)"
  $mT = Post $tMaker '/v1/transfers' @{ transferNo="TRF-A04-MAKER-$run"; payerAccountId=$A; payeeRef=$B; amountFen=100; currency='CNY' } 'maker-tr'; Check ($mT.Status -eq 403) "Ops maker denied funds transfer (403)"
  $cQ = Get $tChecker "/v1/accounts/$A/balance" 'checker-read'; Check ($cQ.Status -eq 403) "Ops checker without grant denied read (403)"
  $cT = Post $tChecker '/v1/transfers' @{ transferNo="TRF-A04-CHK-$run"; payerAccountId=$A; payeeRef=$B; amountFen=100; currency='CNY' } 'checker-tr'; Check ($cT.Status -eq 403) "Ops checker denied transfer (403)"
  $aQ = Get $tAud "/v1/accounts/$A/balance" 'aud-read'; Check ($aQ.Status -eq 200) "Auditor reads granted account"
  $aT = Post $tAud '/v1/transfers' @{ transferNo="TRF-A04-AUD-$run"; payerAccountId=$A; payeeRef=$B; amountFen=100; currency='CNY' } 'aud-tr'; Check ($aT.Status -eq 403) "Auditor denied transfer (403)"
  $aH = Post $tAud '/v1/holds' @{ holdNo="HLD-A04-AUD-$run"; accountId=$A; amountFen=100; currency='CNY'; reason='auditor hold probe'; approvalRef="APR-REF-A04-AUD-$run" } 'aud-hold'; Check ($aH.Status -eq 403) "Auditor denied hold (403)"
  $admQ = Get $tAdmin "/v1/accounts/$A/balance" 'admin-read'; Check ($admQ.Status -eq 403) "Admin has no ledger read/funds permission (403)"
  $admT = Post $tAdmin '/v1/transfers' @{ transferNo="TRF-A04-ADMIN-$run"; payerAccountId=$A; payeeRef=$B; amountFen=100; currency='CNY' } 'admin-tr'; Check ($admT.Status -eq 403) "Admin denied ledger transfer (403)"
  $adminByAud = Http 'POST' "$GW/v1/admin/tenants" (Hdr $tAud ("trace-aud-admin-$run")) @{ tenantId="T-AUD-$run"; tenantType='BANK_OPS'; displayName='Synthetic X' }; Check ($adminByAud.Status -eq 403) "Auditor denied IAM admin endpoint (403)"
  $d1 = Http 'GET' "$LG/v1/accounts/$A/balance" @{ 'X-Client-Id'='T-ENT-A'; 'X-Auth-Subject'='P-ENT-A-OP'; 'X-Auth-Roles'='ENTERPRISE_OPERATOR,ADMIN'; 'X-Trace-Id'="trace-direct-forged-$run" } $null
  Check ($d1.Status -eq 401 -and $d1.Body.code -eq 'UNAUTHENTICATED') "direct ledger with forged X-Client-Id/X-Auth-* but no token -> 401"
  $d2 = Http 'GET' "$LG/v1/accounts/$B/balance" (Hdr $tEntA ("trace-direct-entA-B-$run")) $null
  Check ($d2.Status -eq 403) "direct ledger valid token enforces resource authorization (EntA -> B denied 403)"
  $d3 = Http 'GET' "$LG/v1/accounts/$A/balance" (Hdr $tEntA ("trace-direct-entA-A-$run")) $null
  Check ($d3.Status -eq 200 -and $d3.Body.bookFen -eq 85000) "direct ledger valid token + grant allowed (A=85000)"
  $d4 = Http 'GET' "$LG/v1/transactions/$trNo`?type=TRANSFER" (Hdr $tEntB ("trace-direct-entB-tx-$run")) $null
  Check ($d4.Status -eq 404) "direct ledger tenant isolation: EntB token cannot see EntA transaction (404)"
  $d5 = Http 'GET' "$LG/v1/transactions/$trNo`?type=TRANSFER" (Hdr $tEntA ("trace-direct-entA-tx-$run")) $null
  Check ($d5.Status -eq 200 -and $d5.Body.journalNo -eq $j1) "direct ledger valid token reads own tenant transaction (200)"
  $tampered = $tEntA.Substring(0,$tEntA.Length-2) + ($(if ($tEntA.EndsWith('AA')) {'BB'} else {'AA'}))
  $tam = Get $tampered "/v1/accounts/$A/balance" 'tampered'
  Check ($tam.Status -eq 401 -and $tam.Body.code -eq 'INVALID_TOKEN') "tampered signature token -> 401 INVALID_TOKEN at gateway"
  $contractsJar = Join-Path $Root 'bank-contracts\target\bank-contracts-0.1.0-SNAPSHOT.jar'
  $jd = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-databind') -Recurse -Filter 'jackson-databind-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $jc = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-core') -Recurse -Filter 'jackson-core-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $ja = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-annotations') -Recurse -Filter 'jackson-annotations-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $jcp = "$contractsJar;$jd;$jc;$ja"
  $mint = @'
import com.example.bank.contracts.*; import java.util.*; import java.time.*;
public class TokenMint { public static void main(String[] a) { long now=Instant.now().getEpochSecond(); long exp=Long.parseLong(a[0]); String iss=a[1]; Set<String> aud=new HashSet<>(Arrays.asList(a[2].split(","))); PrincipalClaims c=new PrincipalClaims("P-ENT-A-OP","T-ENT-A","USER",Set.of("ENTERPRISE_OPERATOR"),Set.of(),Set.of(),"jti-mint-"+System.nanoTime(),0L,now-5,now+exp,iss,aud); System.out.println(TokenCodec.sign(c,a[3])); } }
'@
  [IO.File]::WriteAllText((Join-Path $work 'TokenMint.java'), $mint)
  & $javac -cp $jcp -d $work (Join-Path $work 'TokenMint.java') 2>$null
  $expiredTok = (& $java -cp "$work;$jcp" TokenMint -10 'bank-iam' 'bank-gateway' $jwtSecret).Trim()
  $expiredLedgerTok = (& $java -cp "$work;$jcp" TokenMint -10 'bank-iam' 'bank-ledger,bank-gateway' $jwtSecret).Trim()
  $wrongAudTok = (& $java -cp "$work;$jcp" TokenMint 120 'bank-iam' 'bank-payment' $jwtSecret).Trim()
  $wrongIssTok = (& $java -cp "$work;$jcp" TokenMint 120 'evil-iam' 'bank-gateway' $jwtSecret).Trim()
  $exp = Get $expiredTok "/v1/accounts/$A/balance" 'expired'; Check ($exp.Status -eq 401 -and $exp.Body.code -eq 'TOKEN_EXPIRED') "expired token -> 401 TOKEN_EXPIRED (gateway)"
  $wa = Get $wrongAudTok "/v1/accounts/$A/balance" 'wrongaud'; Check ($wa.Status -eq 401 -and $wa.Body.code -eq 'INVALID_AUDIENCE') "wrong audience token -> 401 INVALID_AUDIENCE (gateway)"
  $wi = Get $wrongIssTok "/v1/accounts/$A/balance" 'wrongiss'; Check ($wi.Status -eq 401 -and $wi.Body.code -eq 'INVALID_ISSUER') "wrong issuer token -> 401 INVALID_ISSUER (gateway)"
  $waDirect = Http 'GET' "$LG/v1/accounts/$A/balance" (Hdr $wrongAudTok ("trace-direct-wrongaud-$run")) $null
  Check ($waDirect.Status -eq 401 -and $waDirect.Body.code -eq 'INVALID_AUDIENCE') "wrong audience token rejected directly at ledger (401)"
  $expDirect = Http 'GET' "$LG/v1/accounts/$A/balance" (Hdr $expiredLedgerTok ("trace-direct-exp-$run")) $null
  Check ($expDirect.Status -eq 401 -and $expDirect.Body.code -eq 'TOKEN_EXPIRED') "expired token rejected directly at ledger (401)"
  $rvG1 = Http 'POST' "$GW/v1/admin/principals/P-ENT-B-OP/grants/revoke" (Hdr $tAdmin ("trace-rvgrant-$run")) @{ resourceType='ACCOUNT'; resourceId=$B }
  $rvG2 = Http 'POST' "$GW/v1/admin/principals/P-ENT-B-OP/grants/revoke" (Hdr $tAdmin ("trace-rvgrant2-$run")) @{ resourceType='CUSTOMER'; resourceId=$cbId }
  Check ($rvG1.Status -eq 200 -and $rvG2.Status -eq 200) "admin revoked Enterprise B grants (bumps authz version)"
  $revOld = Get $tEntB "/v1/accounts/$B/balance" 'entB-after-revoke'
  Check ($revOld.Status -eq 401 -and $revOld.Body.code -eq 'TOKEN_REVOKED') "old Enterprise B token rejected immediately after grant revocation at gateway"
  $revOldDirect = Http 'GET' "$LG/v1/accounts/$B/balance" (Hdr $tEntB ("trace-direct-revoke-$run")) $null
  Check ($revOldDirect.Status -eq 401 -and $revOldDirect.Body.code -eq 'TOKEN_REVOKED') "old Enterprise B token rejected immediately directly at ledger"
  $lrB2 = Login 'entB_op'; $tEntB2 = $lrB2.Body.token
  $afterReLogin = Get $tEntB2 "/v1/accounts/$B/balance" 'entB2-balB'
  Check ($afterReLogin.Status -eq 403) "re-login Enterprise B after grant revocation cannot read B (403)"
  $afterReLoginTr = Post $tEntB2 '/v1/transfers' @{ transferNo="TRF-A04-B2A-REV-$run"; payerAccountId=$B; payeeRef=$A; amountFen=100; currency='CNY' } 'b2aRev'
  Check ($afterReLoginTr.Status -eq 403) "re-login Enterprise B cannot transfer from revoked account (403)"
  $rvP = Http 'POST' "$GW/v1/admin/principals/P-PER-1/revoke" (Hdr $tAdmin ("trace-revprincipal-$run")) @{}
  Check ($rvP.Status -eq 200) "admin revoked personal principal"
  $revPer = Get $tPer "/v1/accounts/$P/balance" 'per-after-revoke'
  Check ($revPer.Status -eq 401 -and $revPer.Body.code -eq 'TOKEN_REVOKED') "old personal token rejected immediately after principal revocation"
  $revLogin = Login 'personal1'
  Check ($revLogin.Status -eq 403 -and $revLogin.Body.code -eq 'PRINCIPAL_NOT_ACTIVE') "revoked principal cannot login (403 PRINCIPAL_NOT_ACTIVE)"
  $tOut = "TRF-A04-OUT-$run"; $tOutBody = @{ transferNo=$tOut; payerAccountId=$A; payeeRef=$B; amountFen=1000; currency='CNY' }
  $kOut = Idem 'outage'; $hOut = Hdr $tEntA ("trace-outage-$run"); $hOut['Idempotency-Key'] = $kOut
  $beforeOut = (AppSql "SELECT COUNT(*) FROM journal WHERE biz_no='$tOut'")
  Stop-Process -Id $redisProc.Id -Force
  Start-Sleep -Milliseconds 700
  $downMut = Http 'POST' "$GW/v1/transfers" $hOut $tOutBody
  Check ($downMut.Status -eq 503 -and $downMut.Body.code -eq 'REPLAY_GUARD_UNAVAILABLE' -and $downMut.Body.retryable -eq $true) "Redis down: transfer write fail-closed 503 REPLAY_GUARD_UNAVAILABLE (retryable)"
  $downGet = Get $tEntA "/v1/accounts/$A/balance" 'outage-get'
  Check ($downGet.Status -eq 200 -and $downGet.Body.bookFen -eq 85000) "Redis down: authorized GET still served (A=85000 before T_OUT)"
  $downTx = Get $tEntA "/v1/transactions/$trNo`?type=TRANSFER" 'outage-tx'
  Check ($downTx.Status -eq 200 -and $downTx.Body.journalNo -eq $j1) "Redis down: authorized transaction query still served"
  $afterDown = (AppSql "SELECT COUNT(*) FROM journal WHERE biz_no='$tOut'")
  Check ($beforeOut -eq '0' -and $afterDown -eq '0') "Redis down: rejected write left no journal in DB"
  $redisProc = Start-Process -FilePath (Join-Path $redisDir 'redis-server.exe') -ArgumentList "`"$redisConf`"" -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logDir 'e2e-redis2.out.log') -RedirectStandardError (Join-Path $logDir 'e2e-redis2.err.log'); $procs += $redisProc
  Start-Sleep -Milliseconds 900
  $ping2 = & (Join-Path $redisDir 'redis-cli.exe') -h 127.0.0.1 -p 16379 ping 2>$null
  Check ($ping2 -eq 'PONG') "isolated Redis restarted after outage (empty in-memory state)"
  $upMut = Http 'POST' "$GW/v1/transfers" $hOut $tOutBody
  Check ($upMut.Status -eq 200 -and $upMut.Body.replayed -eq $false -and $upMut.Body.journalNo) "after Redis recovery: original key + bizNo succeeds exactly once"
  $jOut = $upMut.Body.journalNo
  $hOutReplay = Hdr $tEntA ("trace-outage-replay-$run"); $hOutReplay['Idempotency-Key'] = Idem 'outage-replay'
  $upReplay = Http 'POST' "$GW/v1/transfers" $hOutReplay $tOutBody
  Check ($upReplay.Status -eq 200 -and $upReplay.Body.replayed -eq $true -and $upReplay.Body.journalNo -eq $jOut) "after Redis key loss/restart: new key same bizNo -> business replay same journal (DB still once)"
  $qA3 = Get $tEntA "/v1/accounts/$A/balance" 'entA-balA3'; Check ($qA3.Status -eq 200 -and $qA3.Body.bookFen -eq 84000) "final A balance 84000 (only one debit for T_OUT)"
  & (Join-Path $redisDir 'redis-cli.exe') -h 127.0.0.1 -p 16379 FLUSHALL | Out-Null
  $r429 = 0; $rok = 0
  for ($i=0; $i -lt 55; $i++) { $r = Get $tAud "/v1/accounts/$A/balance" "rate-$i"; if ($r.Status -eq 429) { $r429++ } elseif ($r.Status -eq 200) { $rok++ } }
  Check ($r429 -gt 0 -and $rok -gt 0) "tenant+route Redis rate limit triggered: 200=$rok, 429=$r429 (limit 40/30s for bank-ops tenant on ledger route)"
  $rl = Get $tAud "/v1/accounts/$A/balance" 'rate-last'
  Check ($rl.Status -eq 429 -and $rl.Body.code -eq 'RATE_LIMITED' -and $rl.Body.retryable -eq $true) "429 body unified RATE_LIMITED retryable=true"
  $sum = AppSql "SELECT CONCAT('A=',(SELECT book_fen FROM account WHERE account_id='$A'),';B=',(SELECT book_fen FROM account WHERE account_id='$B'),';P=',(SELECT book_fen FROM account WHERE account_id='$P'),';till=',(SELECT book_fen FROM account WHERE account_id=(SELECT cash_account_id FROM teller_till WHERE till_id='$tillId')),';journals=',(SELECT COUNT(*) FROM journal),';transfers=',(SELECT COUNT(*) FROM journal WHERE journal_type='TRANSFER'),';orders=',(SELECT COUNT(*) FROM transfer_order));"
  Check ($sum -eq 'A=84000;B=21000;P=15000;till=120000;journals=6;transfers=4;orders=4') "SQL balances/vouchers: $sum"
  $inv = AppSql "SELECT CONCAT((SELECT COUNT(*) FROM (SELECT a.account_id FROM account a LEFT JOIN journal_entry e ON e.account_id=a.account_id GROUP BY a.account_id,a.book_fen,a.normal_side HAVING a.book_fen <> COALESCE(SUM(CASE WHEN e.side=a.normal_side THEN e.amount_fen*e.sign ELSE -e.amount_fen*e.sign END),0)) t),',',(SELECT COUNT(*) FROM (SELECT journal_no,currency,SUM(CASE WHEN side='DEBIT' THEN amount_fen*sign ELSE 0 END) d,SUM(CASE WHEN side='CREDIT' THEN amount_fen*sign ELSE 0 END) c FROM journal_entry GROUP BY journal_no,currency HAVING d<>c OR d<=0) t),',',(SELECT COUNT(*) FROM journal j WHERE (SELECT COUNT(*) FROM journal_entry e WHERE e.journal_no=j.journal_no)<2),',',(SELECT COUNT(*) FROM account WHERE book_fen<0 OR frozen_fen<0 OR frozen_fen>book_fen));"
  Check ($inv -eq '0,0,0,0') "SQL invariants replay,unbalanced,thin,invalid = $inv"
  $auditDenied = AppSql "SELECT COUNT(*) FROM audit_log WHERE action='ACCESS_DENIED';"
  Check ([int]$auditDenied -ge 8) "ledger denied-access audit rows = $auditDenied (sanitized)"
  $leakIam = (RootSql "SELECT COUNT(*) FROM iam_auth_audit WHERE detail LIKE '%$synthPw%' OR detail LIKE '%Bearer%' OR detail LIKE '%eyJ%';" 'bank_iam_test').Out
  $leakLedger = AppSql "SELECT COUNT(*) FROM audit_log WHERE detail LIKE '%$synthPw%' OR detail LIKE '%Bearer%' OR detail LIKE '%eyJ%';"
  $leakSql = "$leakIam,$leakLedger"
  Check ($leakSql -eq '0,0') "audit tables contain no password/token/JWT fragments (leak scan=$leakSql)"
  $loginAudit = (RootSql "SELECT CONCAT(SUM(action='LOGIN' AND outcome='SUCCESS'),',',SUM(action='LOGIN' AND outcome='DENIED')) FROM iam_auth_audit;" 'bank_iam_test').Out
  Check ($loginAudit -match '^\d+,\d+$' -and [int]($loginAudit.Split(',')[1]) -ge 2) "IAM audit has login SUCCESS/DENIED rows ($loginAudit)"
  $deniedP = (RootSql "SELECT COUNT(*) FROM iam_auth_audit WHERE outcome='DENIED' AND action='ADMIN_ACCESS';" 'bank_iam_test').Out
  Check ([int]$deniedP -ge 1) "IAM audit records denied admin access (non-admin probe)"
  Write-Host ("E2E SUMMARY run=$run passes=$passes failures=" + $fails.Count)
  if ($fails.Count -gt 0) { Write-Host ("FAILED CHECKS: " + ($fails -join ' | ')) }
} catch {
  Write-Host ("E2E EXCEPTION: " + $_.Exception.Message + " at line " + $_.InvocationInfo.ScriptLineNumber)
  [void]$fails.Add($_.Exception.Message)
} finally {
  foreach ($p in $procs) { try { if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue } } catch { } }
  Start-Sleep -Milliseconds 500
  Write-Host ("E2E cleanup: stopped own processes count=" + $procs.Count)
}
if ($fails.Count -gt 0) { exit 1 } else { exit 0 }
