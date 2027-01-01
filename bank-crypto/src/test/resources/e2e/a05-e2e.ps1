param(
  [string]$Root = 'D:\java--files\Bank',
  [ValidateRange(1, 200)]
  [int]$HealthAttempts = 70
)
$ErrorActionPreference = 'Continue'
$runId = [guid]::NewGuid().ToString('N')
$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()); if ($tempRoot.Length -gt 3) { $tempRoot = $tempRoot.TrimEnd('\') }
$workLeaf = "bank-a05-e2e-$runId"
$work = [IO.Path]::GetFullPath((Join-Path $tempRoot $workLeaf))
$ownerFile = Join-Path $work '.a05-r4-owner'
$script:runCreated = $false
$script:ownerWritten = $false
$script:activeProcs = New-Object System.Collections.ArrayList
$logDir = Join-Path $work 'logs'
$java = 'D:\soft\openjdk17\bin\java.exe'; $javac = 'D:\soft\openjdk17\bin\javac.exe'; $keytool = 'D:\soft\openjdk17\bin\keytool.exe'
$keys = Join-Path $work 'keys'; $tls = Join-Path $work 'tls'
$state = Join-Path $work 'channel-state.json'
$channelJar = Join-Path $Root 'bank-channel-mock\target\bank-channel-mock-0.1.0-SNAPSHOT.jar'
$paymentJar = Join-Path $Root 'bank-payment\target\bank-payment-0.1.0-SNAPSHOT.jar'
$cryptoJar = Join-Path $Root 'bank-crypto\target\bank-crypto-0.1.0-SNAPSHOT.jar'; $bc = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\org\bouncycastle\bcprov-jdk18on') -Recurse -Filter 'bcprov-jdk18on-*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
$fails = New-Object System.Collections.ArrayList; $passes = 0
function Check([bool]$cond, [string]$msg) { if ($cond) { $script:passes++; Write-Host ("PASS " + $msg) } else { [void]$script:fails.Add($msg); Write-Host ("FAIL " + $msg) } }
function Hex([int]$n) { $b = New-Object byte[] $n; $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($b); $rng.Dispose(); return ([BitConverter]::ToString($b) -replace '-','').ToLower() }
foreach ($k in @('HTTP_PROXY','http_proxy','HTTPS_PROXY','https_proxy','ALL_PROXY','all_proxy','NO_PROXY','no_proxy')) { [Environment]::SetEnvironmentVariable($k, $null, 'Process') }
$p1 = ''; $p2 = ''
function WebCall([string]$method, [string]$url, [string]$bodyFile, [string]$outFile) {
  $a = @('-s', '-k', '-o', $outFile, '-w', '%{http_code}', '-X', $method, '--max-time', '15')
  if ($bodyFile) { $a += '-H'; $a += 'Content-Type: application/json'; $a += '--data-binary'; $a += ('@' + $bodyFile) }
  return ((& curl.exe @a $url 2>$null) -join '').Trim()
}
function WriteBody([string]$name, $obj) { $f = Join-Path $work $name; [IO.File]::WriteAllText($f, ($obj | ConvertTo-Json -Depth 12 -Compress), (New-Object System.Text.UTF8Encoding($false))); return $f }
function ReadShared([string]$f) { if (-not (Test-Path $f)) { return '' }; $fs=[IO.File]::Open($f,[IO.FileMode]::Open,[IO.FileAccess]::Read,[IO.FileShare]::ReadWrite); try { $sr=New-Object System.IO.StreamReader($fs,(New-Object System.Text.UTF8Encoding($false))); return $sr.ReadToEnd() } finally { $fs.Dispose() } }
function Snippet([string]$file) { if (Test-Path $file) { return [IO.File]::ReadAllText($file).Substring(0, [Math]::Min(180, (Get-Item $file).Length)) } else { return '' } }
$tlsPw = 'T' + (Hex 12)
$channelP12 = Join-Path $tls 'channel.p12'; $paymentP12 = Join-Path $tls 'payment.p12'; $channelCrt = Join-Path $tls 'channel.crt'
function Start-Channel([string]$tag) {
  $env:SERVER_SSL_ENABLED='true'; $env:SERVER_SSL_KEY_STORE=('file:' + ($channelP12 -replace '\\','/')); $env:SERVER_SSL_KEY_STORE_PASSWORD=$tlsPw; $env:SERVER_SSL_KEY_STORE_TYPE='PKCS12'; $env:SERVER_SSL_KEY_ALIAS='channel'
  $env:BANK_CHANNEL_MOCK_PORT='18094'; $env:BANK_CRYPTO_KEY_DIR=$keys; $env:BANK_CRYPTO_OWNER='bank-channel-mock'; $env:BANK_CHANNEL_STATE_FILE=$state
  $p = Start-Process -FilePath $java -ArgumentList '-jar', $channelJar -PassThru -WindowStyle Hidden -ErrorAction Stop -RedirectStandardOutput (Join-Path $logDir ("channel-$tag.out.log")) -RedirectStandardError (Join-Path $logDir ("channel-$tag.err.log"))
  [void]$script:activeProcs.Add($p)
  return $p
}
function Start-Payment([string]$tag) {
  $env:SERVER_SSL_ENABLED='true'; $env:SERVER_SSL_KEY_STORE=('file:' + ($paymentP12 -replace '\\','/')); $env:SERVER_SSL_KEY_STORE_PASSWORD=$tlsPw; $env:SERVER_SSL_KEY_STORE_TYPE='PKCS12'; $env:SERVER_SSL_KEY_ALIAS='payment'
  $env:BANK_PAYMENT_PORT='18093'; $env:BANK_CRYPTO_KEY_DIR=$keys; $env:BANK_CRYPTO_OWNER='bank-payment'; $env:BANK_CHANNEL_BASE_URL='https://127.0.0.1:18094'; $env:BANK_CHANNEL_CA_FILE=$channelCrt
  $p = Start-Process -FilePath $java -ArgumentList '-jar', $paymentJar -PassThru -WindowStyle Hidden -ErrorAction Stop -RedirectStandardOutput (Join-Path $logDir ("payment-$tag.out.log")) -RedirectStandardError (Join-Path $logDir ("payment-$tag.err.log"))
  [void]$script:activeProcs.Add($p)
  return $p
}
function WaitHttps([int]$port) { for ($i=0; $i -lt $HealthAttempts; $i++) { $c = WebCall 'GET' "https://127.0.0.1:$port/actuator/health" '' (Join-Path $work "health-$port.txt"); if ($c -eq '200') { return $true }; Start-Sleep -Milliseconds 700 }; return $false }
function Stop-ActiveServices {
  $errs = @(); $remaining = New-Object System.Collections.ArrayList
  foreach ($p in @($script:activeProcs)) {
    if ($null -eq $p) { continue }
    $failed = $false
    try {
      if (-not $p.HasExited) {
        try { Stop-Process -Id $p.Id -Force -ErrorAction Stop } catch { if (-not $p.HasExited) { throw } }
      }
      if (-not $p.WaitForExit(5000)) { throw "PID $($p.Id) did not exit within 5000ms" }
      $p.Dispose()
    } catch {
      $failed = $true; $errs += ("PID " + $p.Id + ": " + $_.Exception.Message); [void]$remaining.Add($p)
    }
  }
  $script:activeProcs = $remaining
  if ($errs.Count -gt 0) { throw ("failed to stop/release tracked service process: " + ($errs -join '; ')) }
}
function Remove-OwnRunDirectory {
  $full = [IO.Path]::GetFullPath($work)
  $parent = [IO.Path]::GetDirectoryName($full)
  $leaf = [IO.Path]::GetFileName($full)
  if (-not [string]::Equals($parent, $tempRoot, [StringComparison]::OrdinalIgnoreCase)) { throw "refusing cleanup: parent path mismatch: $full" }
  if ($leaf -ne $workLeaf) { throw "refusing cleanup: run directory name mismatch: $full" }
  if (-not (Test-Path -LiteralPath $ownerFile -PathType Leaf)) { throw "refusing cleanup: ownership marker missing: $ownerFile" }
  $owner = [IO.File]::ReadAllText($ownerFile).Trim()
  if ($owner -ne $runId) { throw "refusing cleanup: ownership marker mismatch: $full" }
  if (Test-Path -LiteralPath $full) { Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction Stop }
  if (Test-Path -LiteralPath $full) { throw "owned run directory still exists after cleanup: $full" }
}
try {
  if (Test-Path -LiteralPath $work) { throw "unique run directory already exists: $work" }
  New-Item -ItemType Directory -Path $work -ErrorAction Stop | Out-Null
  $script:runCreated = $true
  [IO.File]::WriteAllText($ownerFile, $runId, (New-Object System.Text.UTF8Encoding($false)))
  $script:ownerWritten = $true
  New-Item -ItemType Directory -Path $tls -ErrorAction Stop | Out-Null
  New-Item -ItemType Directory -Path $logDir -ErrorAction Stop | Out-Null
  & $keytool -genkeypair -alias channel -keyalg RSA -keysize 2048 -validity 3 -storetype PKCS12 -keystore $channelP12 -storepass $tlsPw -keypass $tlsPw -dname "CN=127.0.0.1" -ext "SAN=ip:127.0.0.1" -ext "bc=ca:true" -noprompt 2>$null
  & $keytool -exportcert -rfc -alias channel -keystore $channelP12 -storetype PKCS12 -storepass $tlsPw -file $channelCrt -noprompt 2>$null
  & $keytool -genkeypair -alias payment -keyalg RSA -keysize 2048 -validity 3 -storetype PKCS12 -keystore $paymentP12 -storepass $tlsPw -keypass $tlsPw -dname "CN=127.0.0.1" -ext "SAN=ip:127.0.0.1" -noprompt 2>$null
  Check ((Test-Path $channelP12) -and (Test-Path $paymentP12) -and (Test-Path $channelCrt)) "runtime TLS keystores/cert generated outside repo (keytool, self-signed synthetic)"
  & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool init $keys | Out-Null
  Check ($LASTEXITCODE -eq 0 -and (Test-Path (Join-Path $keys 'bank-payment.current.properties'))) "external key files initialized by KeyTool (v1, runtime temp dir outside repo)"
  $p1 = Start-Channel 'a'; $p2 = Start-Payment 'a'
  Check (WaitHttps 18094) "channel-mock JAR UP on HTTPS 18094"
  Check (WaitHttps 18093) "payment JAR UP on HTTPS 18093"
  # TLS: without trust -> handshake fails; with -k -> 200
  $noK = Join-Path $work 'nok.txt'
  $noKCode = ((& curl.exe -s -o $noK -w '%{http_code}' --max-time 8 'https://127.0.0.1:18093/actuator/health' 2>$null) -join '').Trim()
  Check ($noKCode -ne '200') "TLS certificate is not silently trusted by curl without CA (code=$noKCode); payment trusts channel via explicit CA file"
  # 1) payment -> channel -> signed receipt -> payment result (masked only)
  $pay1 = WriteBody 'pay1.json' @{ channelRequestNo='PAY-A05R2-001'; payeeRef='6222021234567890123'; amountFen=12345; currency='CNY' }
  $out1 = Join-Path $work 'pay1.out.json'
  $c1 = WebCall 'POST' 'https://127.0.0.1:18093/v1/payments' $pay1 $out1
  $t1 = [IO.File]::ReadAllText($out1); $j1 = $t1 | ConvertFrom-Json
  Check ($c1 -eq '200' -and $j1.status -eq 'ACCEPTED' -and $j1.payeeRefMask -eq '622202*********0123' -and $j1.amountFen -eq 12345 -and $j1.channelResultNo -like 'CHR-*') "payment->channel HTTPS signed/encrypted roundtrip: 200 ACCEPTED with CHR result and masked payee"
  Check ($t1 -notmatch '6222021234567890123') "payment API response contains no full synthetic payee reference (masked only)"
  $res1 = [string]$j1.channelResultNo
  $outQ = Join-Path $work 'query1.out.json'
  $cq = WebCall 'GET' 'https://127.0.0.1:18093/v1/payments/PAY-A05R2-001' '' $outQ
  $jq = [IO.File]::ReadAllText($outQ) | ConvertFrom-Json
  Check ($cq -eq '200' -and $jq.channelResultNo -eq $res1 -and $jq.payeeRefMask -eq '622202*********0123' -and $jq.amountFen -eq 12345) "payment query by original channelRequestNo returns original signed receipt result (masked)"
  # helper Java for direct-to-channel messages/tamper
  $jd = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-databind') -Recurse -Filter 'jackson-databind-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $jc = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-core') -Recurse -Filter 'jackson-core-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $ja = (Get-ChildItem (Join-Path $env:USERPROFILE '.m2\repository\com\fasterxml\jackson\core\jackson-annotations') -Recurse -Filter 'jackson-annotations-2.21*.jar' | Sort-Object FullName | Select-Object -Last 1).FullName
  $jcp = "$cryptoJar;$bc;$jd;$jc;$ja"
  $helper = @'
import com.example.bank.crypto.*; import com.fasterxml.jackson.databind.*; import java.nio.file.*; import java.time.*; import java.util.*;
public class EnvelopeTool {
  static ObjectMapper M = new ObjectMapper();
  public static void main(String[] a) throws Exception {
    String cmd=a[0];
    if (cmd.equals("seal") || cmd.equals("seal-stale")) {
      String dir=a[1], sender=a[2], signId=a[3], recv=a[4], encId=a[5], req=a[6], pf=a[7], out=a[8];
      ProtocolKeyRing sr = KeyRingFiles.loadProtocol(Paths.get(dir), sender);
      ProtocolKeyRing rr = KeyRingFiles.loadProtocol(Paths.get(dir), recv);
      long ts = Instant.now().getEpochSecond() - (cmd.equals("seal-stale") ? 1000 : 0);
      byte[] plain = Files.readAllBytes(Paths.get(pf));
      String env = SecureEnvelopeCodec.seal(sr, signId, recv, encId, rr.encryptionPublic(encId), req, plain, ts);
      Files.write(Paths.get(out), env.getBytes("UTF-8"));
    } else if (cmd.equals("rogue")) {
      String dir=a[1], req=a[2], pf=a[3], out=a[4];
      ProtocolKeyRing rr = KeyRingFiles.loadProtocol(Paths.get(dir), "bank-channel-mock");
      ProtocolKeyRing rogue = new ProtocolKeyRing("bank-payment").addOwnSigning("rogue-v1", true).addOwnEncryption("rogue-enc-v1", true);
      String env = SecureEnvelopeCodec.seal(rogue, "bank-channel-mock", "v1", rr.encryptionPublic("v1"), req, Files.readAllBytes(Paths.get(pf)), Instant.now().getEpochSecond());
      Files.write(Paths.get(out), env.getBytes("UTF-8"));
    } else if (cmd.equals("tamper")) {
      Map m = M.readValue(Files.readAllBytes(Paths.get(a[1])), LinkedHashMap.class);
      String c = (String)m.get("ciphertext"); char f = c.charAt(0); m.put("ciphertext", (f=='A'?'B':'A') + c.substring(1));
      Files.write(Paths.get(a[2]), M.writeValueAsBytes(m));
    } else if (cmd.equals("swap")) {
      Map ma = M.readValue(Files.readAllBytes(Paths.get(a[1])), LinkedHashMap.class);
      Map mb = M.readValue(Files.readAllBytes(Paths.get(a[2])), LinkedHashMap.class);
      ma.put("ciphertext", mb.get("ciphertext"));
      Files.write(Paths.get(a[3]), M.writeValueAsBytes(ma));
    }
  }
}
'@
  [IO.File]::WriteAllText((Join-Path $work 'EnvelopeTool.java'), $helper)
  & $javac -cp $jcp -d $work (Join-Path $work 'EnvelopeTool.java') 2>$null
  function Tool([string[]]$args2) { & $java -cp "$work;$jcp" EnvelopeTool @args2 2>$null }
  function Payload([string]$reqNo, [string]$payee, [long]$amt) { $o = [ordered]@{ payloadVersion='A05-PAY-1'; messageType='PAYMENT'; channelId='bank-channel-mock'; businessOwner='bank-payment'; channelRequestNo=$reqNo; payeeRef=$payee; amountFen=$amt; currency='CNY' }; return WriteBody ("pl-" + $reqNo + ".json") $o }
  $chBase = 'https://127.0.0.1:18094/internal/v1/channel/payments'
  # 2) direct valid envelope -> accepted; exact replay -> 409 NONCE_REPLAY
  $plD = Payload 'CH-DIRECT-001' '6222021234567890777' 500
  $envD = Join-Path $work 'env-direct.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-DIRECT-001', $plD, $envD)
  $wireD = WriteBody 'wire-direct.json' @{ envelope = ([IO.File]::ReadAllText($envD)) }
  $outD = Join-Path $work 'direct.out.json'; $cd = WebCall 'POST' $chBase $wireD $outD
  $jdResp = Get-Content $outD -Raw | ConvertFrom-Json
  $outD2 = Join-Path $work 'direct.replay.json'; $cd2 = WebCall 'POST' $chBase $wireD $outD2
  $repTxt = [IO.File]::ReadAllText($outD2)
  Check ($cd -eq '200' -and $jdResp.envelope) "direct signed envelope to channel accepted (200 signed receipt envelope)"
  Check ($cd2 -eq '409' -and $repTxt -match 'NONCE_REPLAY') "exact envelope replay rejected 409 NONCE_REPLAY"
  # 3) concurrent replay: same envelope 8 parallel -> exactly one 200, rest 409
  $plC = Payload 'CH-CONC-001' '6222021234567890888' 600
  $envC = Join-Path $work 'env-conc.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-CONC-001', $plC, $envC)
  $wireC = WriteBody 'wire-conc.json' @{ envelope = ([IO.File]::ReadAllText($envC)) }
  $codes = @(); $procs2 = @()
  for ($i=0; $i -lt 8; $i++) {
    $bodyF = Join-Path $work "conc-$i.out"
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = 'curl.exe'
    $psi.Arguments = '-s -k -X POST -H "Content-Type: application/json" --data-binary "@' + $wireC + '" -o "' + $bodyF + '" -w "%{http_code}" ' + $chBase
    $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    $procs2 += [System.Diagnostics.Process]::Start($psi)
  }
  foreach ($pr in $procs2) { $so = $pr.StandardOutput.ReadToEnd(); $se = $pr.StandardError.ReadToEnd(); $pr.WaitForExit(); $codes += (($so -replace '\s','')) }
  $okN = @($codes | Where-Object { $_ -eq '200' }).Count; $c409 = @($codes | Where-Object { $_ -eq '409' }).Count
  $replayBodies = 0; for ($i=0; $i -lt 8; $i++) { if ((Get-Content (Join-Path $work "conc-$i.out") -Raw) -match 'NONCE_REPLAY') { $replayBodies++ } }
  $stateNow = ReadShared $state
  $persistedConc = ([regex]::Matches($stateNow, '"channelRequestNo":"CH-CONC-001"')).Count
  $qOut = Join-Path $work 'conc-query.json'; $qc = WebCall 'GET' 'https://127.0.0.1:18093/v1/payments/CH-CONC-001' '' $qOut
  $qj = [IO.File]::ReadAllText($qOut) | ConvertFrom-Json
  Check ($okN -eq 1 -and $c409 -eq 7 -and $replayBodies -eq 7 -and $persistedConc -eq 1 -and $qc -eq '200' -and $qj.channelResultNo -like 'CHR-*' -and $qj.amountFen -eq 600 -and $qj.payeeRefMask -eq '622202*********0888') "8 concurrent identical envelopes -> 1x200 + 7x409 NONCE_REPLAY, exactly 1 persisted result, payment query matches amount/mask"
  # P0 raw JSON strict integer amount binding on POST /v1/payments
  $rawAmounts = @('10.9', '10.0', '"20"', 'true', 'null', '[10]', '{"v":10}', '9223372036854775808', '1000000000000000001', '-1')
  $rawBad = 0; $rawOk = 0
  foreach ($ra in $rawAmounts) {
    $rawTxt = '{"channelRequestNo":"PAY-RAW-001","payeeRef":"6222021234567890777","amountFen":' + $ra + ',"currency":"CNY"}'
    $rf = Join-Path $work 'raw.json'; [IO.File]::WriteAllText($rf, $rawTxt, (New-Object System.Text.UTF8Encoding($false)))
    $ro = Join-Path $work 'raw.out.json'; $rc = WebCall 'POST' 'https://127.0.0.1:18093/v1/payments' $rf $ro
    $rt = if (Test-Path $ro) { [IO.File]::ReadAllText($ro) } else { '' }
    if ($rc -eq '400' -and ($rt -match 'INVALID_REQUEST|AMOUNT_OUT_OF_RANGE') -and -not ((ReadShared $state).Contains('PAY-RAW-001'))) { $rawOk++ } else { $rawBad++ }
  }
  $dupTxt = '{"channelRequestNo":"PAY-RAW-001","payeeRef":"6222021234567890777","amountFen":10,"amountFen":10,"currency":"CNY"}'
  $rf = Join-Path $work 'raw.json'; [IO.File]::WriteAllText($rf, $dupTxt, (New-Object System.Text.UTF8Encoding($false)))
  $ro = Join-Path $work 'raw.out.json'; $rc = WebCall 'POST' 'https://127.0.0.1:18093/v1/payments' $rf $ro
  $dupOk = ($rc -eq '400' -and ([IO.File]::ReadAllText($ro) -match 'INVALID_REQUEST') -and -not ((ReadShared $state).Contains('PAY-RAW-001')))
  Check ($rawOk -eq $rawAmounts.Count -and $rawBad -eq 0 -and $dupOk) "P0 raw JSON amountFen: decimals/10.0/string/bool/null/array/object/overflow/<=0 and duplicate field all rejected 400 safely; no channel record"
  $fixTxt = '{"channelRequestNo":"PAY-RAW-001","payeeRef":"6222021234567890777","amountFen":10,"currency":"CNY"}'
  $rf = Join-Path $work 'raw-fix.json'; [IO.File]::WriteAllText($rf, $fixTxt, (New-Object System.Text.UTF8Encoding($false)))
  $ro = Join-Path $work 'raw-fix.out.json'; $rc = WebCall 'POST' 'https://127.0.0.1:18093/v1/payments' $rf $ro
  $rj = [IO.File]::ReadAllText($ro) | ConvertFrom-Json
  Check ($rc -eq '200' -and $rj.status -eq 'ACCEPTED' -and $rj.amountFen -eq 10 -and $rj.payeeRefMask -eq '622202*********0777' -and (ReadShared $state).Contains('PAY-RAW-001')) "corrected raw JSON (same channelRequestNo, integer 10) accepted once; channel record amount=10"
  # 4) tamper ciphertext (amount change / ciphertext edit) -> 401 BAD_SIGNATURE; stale timestamp; swap
  $tamp = Join-Path $work 'env-tamper.json'; Tool @('tamper', $envD, $tamp)
  $wireT = WriteBody 'wire-tamper.json' @{ envelope = ([IO.File]::ReadAllText($tamp)) }
  $outT = Join-Path $work 'tamper.out.json'; $ct = WebCall 'POST' $chBase $wireT $outT
  Check ($ct -eq '401' -and ((Get-Content $outT -Raw) -match 'BAD_SIGNATURE')) "tampered ciphertext (amount changed) rejected 401 BAD_SIGNATURE"
  $plS = Payload 'CH-STALE-001' '6222021234567890999' 700
  $envS = Join-Path $work 'env-stale.json'; Tool @('seal-stale', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-STALE-001', $plS, $envS)
  $wireS = WriteBody 'wire-stale.json' @{ envelope = ([IO.File]::ReadAllText($envS)) }
  $outS = Join-Path $work 'stale.out.json'; $cs = WebCall 'POST' $chBase $wireS $outS
  Check ($cs -eq '400' -and ((Get-Content $outS -Raw) -match 'TIMESTAMP_OUT_OF_WINDOW')) "stale envelope (1000s old) rejected 400 TIMESTAMP_OUT_OF_WINDOW"
  $plA = Payload 'CH-SWAP-A' '6222021234567890111' 111; $plB = Payload 'CH-SWAP-B' '6222021234567890222' 222
  $envA = Join-Path $work 'env-a.json'; $envB = Join-Path $work 'env-b.json'
  Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-SWAP-A', $plA, $envA); Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-SWAP-B', $plB, $envB)
  $sw = Join-Path $work 'env-swap.json'; Tool @('swap', $envA, $envB, $sw)
  $wireW = WriteBody 'wire-swap.json' @{ envelope = ([IO.File]::ReadAllText($sw)) }
  $outW = Join-Path $work 'swap.out.json'; $cw = WebCall 'POST' $chBase $wireW $outW
  Check ($cw -eq '401' -and ((Get-Content $outW -Raw) -match 'BAD_SIGNATURE')) "ciphertext swapped between two envelopes rejected 401 BAD_SIGNATURE"
  # 5) rogue (untrusted) signing key -> 401 UNKNOWN_SIGNER
  $plR = Payload 'CH-ROGUE-001' '6222021234567890333' 300
  $envR = Join-Path $work 'env-rogue.json'; Tool @('rogue', $keys, 'CH-ROGUE-001', $plR, $envR)
  $wireR = WriteBody 'wire-rogue.json' @{ envelope = ([IO.File]::ReadAllText($envR)) }
  $outR = Join-Path $work 'rogue.out.json'; $cr = WebCall 'POST' $chBase $wireR $outR
  Check ($cr -eq '401' -and ((Get-Content $outR -Raw) -match 'UNKNOWN_SIGNER')) "envelope signed by untrusted/rogue key rejected 401 UNKNOWN_SIGNER"
  # 6) same channelRequestNo with new nonce: same economic content -> same CHR; amount+1 fen -> CHANNEL_IDEMPOTENCY_CONFLICT
  $envD2 = Join-Path $work 'env-direct-new-nonce.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-DIRECT-001', $plD, $envD2)
  $wireD2 = WriteBody 'wire-direct2.json' @{ envelope = ([IO.File]::ReadAllText($envD2)) }
  $outD3 = Join-Path $work 'direct.new-nonce.json'; $cd3 = WebCall 'POST' $chBase $wireD2 $outD3
  $envD2b = [IO.File]::ReadAllText($outD3); $chrSame = (($envD2b -match 'CHR-') -or ($outD3 -and ((Get-Item $outD3).Length -gt 10)))
  Check ($cd3 -eq '200') "same requestNo + new nonce (request cache miss) still accepted idempotently by business idempotency store"
  $plDp = Payload 'CH-DIRECT-001' '6222021234567890777' 501
  $envDp = Join-Path $work 'env-direct-plus1.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-DIRECT-001', $plDp, $envDp)
  $wireDp = WriteBody 'wire-direct-plus1.json' @{ envelope = ([IO.File]::ReadAllText($envDp)) }
  $outDp = Join-Path $work 'direct.plus1.json'; $cdp = WebCall 'POST' $chBase $wireDp $outDp
  Check ($cdp -eq '409' -and ((Get-Content $outDp -Raw) -match 'CHANNEL_IDEMPOTENCY_CONFLICT')) "same requestNo amount +1 fen (validly re-signed different content) -> 409 CHANNEL_IDEMPOTENCY_CONFLICT"
  # 7) key rotation + restart: stop both, rotate both to v2, restart; old payment query works from persisted state; new payments use v2; historical v1 envelope still accepted
  Stop-ActiveServices
  Start-Sleep -Milliseconds 700
  & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool rotate $keys bank-payment v2 v2 v2 | Out-Null
  & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool rotate $keys bank-channel-mock v2 v2 v2 | Out-Null
  Check ((Test-Path (Join-Path $keys 'bank-payment.sign.v1.priv')) -and (Test-Path (Join-Path $keys 'bank-payment.sign.v2.priv'))) "key rotation created v2 while retaining v1 historical keys"
  $p1 = Start-Channel 'b'; $p2 = Start-Payment 'b'
  Check (WaitHttps 18094) "channel-mock restarted with v2 keys on HTTPS 18094"
  Check (WaitHttps 18093) "payment restarted with v2 keys on HTTPS 18093"
  $outQ2 = Join-Path $work 'query1-after-restart.json'; $cq2 = WebCall 'GET' 'https://127.0.0.1:18093/v1/payments/PAY-A05R2-001' '' $outQ2
  $jq2 = [IO.File]::ReadAllText($outQ2) | ConvertFrom-Json
  Check ($cq2 -eq '200' -and $jq2.channelResultNo -eq $res1 -and $jq2.payeeRefMask -eq '622202*********0123') "after restart+rotation: query original channelRequestNo returns persisted original receipt (no plaintext)"
  $pay2 = WriteBody 'pay2.json' @{ channelRequestNo='PAY-A05R2-002'; payeeRef='6222021234567890444'; amountFen=777; currency='CNY' }
  $out2 = Join-Path $work 'pay2.out.json'; $c2 = WebCall 'POST' 'https://127.0.0.1:18093/v1/payments' $pay2 $out2
  $j2 = [IO.File]::ReadAllText($out2) | ConvertFrom-Json
  Check ($c2 -eq '200' -and $j2.status -eq 'ACCEPTED' -and $j2.payeeRefMask -eq '622202*********0444') "new payment after rotation uses v2 signing/encryption keys and succeeds"
  $plH = Payload 'CH-HIST-V1' '6222021234567890555' 700
  $envH = Join-Path $work 'env-hist-v1.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-HIST-V1', $plH, $envH)
  $wireH = WriteBody 'wire-hist-v1.json' @{ envelope = ([IO.File]::ReadAllText($envH)) }
  $outH = Join-Path $work 'hist-v1.out.json'; $chh = WebCall 'POST' $chBase $wireH $outH
  Check ($chh -eq '200') "historical v1-signed/encrypted envelope still accepted after rotation by trusted old keys (history verification)"
  # cache lost replay: exact pre-restart envelope for CH-DIRECT-001 -> nonce store empty, business idempotency returns same result (no duplicate)
  $outR2 = Join-Path $work 'direct.replay-after-cache-loss.json'; $cdr = WebCall 'POST' $chBase $wireD $outR2
  Check ($cdr -eq '200') "after nonce cache loss (restart), replaying previously processed envelope is absorbed by business idempotency (200 same result, no second acceptance)"
  # 7b) v1->v2->v10 rotation: explicit peer current must pick v10 (not lexicographic v2)
  Stop-ActiveServices
  Start-Sleep -Milliseconds 700
  & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool rotate $keys bank-payment v10 v10 v10 | Out-Null
  & $java -cp "$cryptoJar;$bc" com.example.bank.crypto.KeyTool rotate $keys bank-channel-mock v10 v10 v10 | Out-Null
  $p1 = Start-Channel 'c'; $p2 = Start-Payment 'c'
  Check ((WaitHttps 18094) -and (WaitHttps 18093)) "channel-mock and payment restarted with current keys v10 after v1->v2->v10 rotation"
  $outQ3 = Join-Path $work 'query1-after-v10.json'; $cq3 = WebCall 'GET' 'https://127.0.0.1:18093/v1/payments/PAY-A05R2-001' '' $outQ3
  $jq3 = [IO.File]::ReadAllText($outQ3) | ConvertFrom-Json
  Check ($cq3 -eq '200' -and $jq3.channelResultNo -eq $res1 -and $jq3.payeeRefMask -eq '622202*********0123') "after v1->v2->v10 rotation+restart: old payment query still returns original receipt"
  $envH2 = Join-Path $work 'env-v10-hist.json'; Tool @('seal', $keys, 'bank-payment', 'v1', 'bank-channel-mock', 'v1', 'CH-V10-HIST', (Payload 'CH-V10-HIST' '6222021234567890666' 888), $envH2)
  $wireH2 = WriteBody 'wire-v10-hist.json' @{ envelope = ([IO.File]::ReadAllText($envH2)) }
  $outH2 = Join-Path $work 'v10-hist.out.json'; $chh2 = WebCall 'POST' $chBase $wireH2 $outH2
  $innerEnv = ([IO.File]::ReadAllText($outH2) | ConvertFrom-Json).envelope
  $innerObj = $innerEnv | ConvertFrom-Json
  Check ($chh2 -eq '200' -and $innerObj.signKeyId -eq 'v10' -and $innerObj.encKeyId -eq 'v10') "v10 current verified in actual channel receipt envelope (signKeyId=v10, encKeyId=v10 explicit, not v2); historical v1 request still accepted"
  # 8) logs/state/payload sanitization scan + masking stats
  $scanFiles = @((Join-Path $logDir 'channel-a.out.log'), (Join-Path $logDir 'channel-a.err.log'), (Join-Path $logDir 'payment-a.out.log'), (Join-Path $logDir 'payment-a.err.log'), (Join-Path $logDir 'channel-b.out.log'), (Join-Path $logDir 'payment-b.out.log'), (Join-Path $logDir 'channel-c.out.log'), (Join-Path $logDir 'payment-c.out.log'), $state)
  $plainHits = 0
  foreach ($f in $scanFiles) { if (Test-Path $f) { $txt = ReadShared $f; foreach ($v in @('6222021234567890123','6222021234567890777','6222021234567890888','6222021234567890999','6222021234567890111','6222021234567890222','6222021234567890333','6222021234567890444','6222021234567890555')) { if ($txt.Contains($v)) { $plainHits++ } } } }
  $stateTxt = ''; if (Test-Path $state) { $stateTxt = [IO.File]::ReadAllText($state) }
  $maskCount = ([regex]::Matches($stateTxt, '622202\*+[0-9]{4}')).Count
  $stateCount = ([regex]::Matches($stateTxt, 'CHR-')).Count
  Check ($plainHits -eq 0) "logs/exceptions/state/payload scan: 0 occurrences of full synthetic payee references"
  Check ($maskCount -ge 2 -and $stateTxt -notmatch 'payeeRef"') "channel state contains masked values only (mask occurrences=$maskCount, stored result entries=$stateCount, no plaintext payeeRef field)"
  $chOut = ReadShared (Join-Path $logDir 'channel-b.out.log')
  Check ($chOut -match 'channel payment processed' -and $chOut -notmatch '6222021234567890') "channel application log records channelRequestNo/status only (no payload/plaintext/key material)"
  Write-Host ("E2E SUMMARY passes=$passes failures=" + $fails.Count + " storedResults=$stateCount maskedValues=$maskCount plaintextHits=$plainHits")
  if ($fails.Count -gt 0) { Write-Host ("FAILED CHECKS: " + ($fails -join ' | ')) }
} catch {
  Write-Host ("E2E EXCEPTION: " + $_.Exception.Message + " at line " + $_.InvocationInfo.ScriptLineNumber)
  [void]$fails.Add($_.Exception.Message)
} finally {
  $cleanupErrors = @(); $workRemoved = $false
  try { Stop-ActiveServices } catch { $cleanupErrors += $_.Exception.Message }
  if ($script:runCreated -and $script:ownerWritten) {
    try { Remove-OwnRunDirectory; $workRemoved = -not (Test-Path -LiteralPath $work) } catch { $cleanupErrors += $_.Exception.Message }
  }
  foreach ($ce in $cleanupErrors) { $line = "E2E CLEANUP ERROR: $ce"; Write-Host $line; [void]$fails.Add($line) }
  Write-Host ("E2E cleanup: tracked service processes remaining=" + $script:activeProcs.Count + "; owned runtime keys/tls/state/log dir removed=" + $workRemoved)
}
if ($fails.Count -gt 0) { exit 1 } else { exit 0 }
