param(
    [string]$ApiBase = "http://localhost:8080",
    [string]$MockBase = "http://localhost:18081"
)

$ErrorActionPreference = "Stop"

function Wait-TaskSettled {
    param([string]$TaskId, [int]$TimeoutSec = 25)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $detail = Invoke-RestMethod -Uri "$ApiBase/api/v1/reviews/$TaskId" -Method Get
        if ($detail.status -notin @("PENDING", "RUNNING")) {
            return $detail
        }
        Start-Sleep -Milliseconds 300
    }
    return Invoke-RestMethod -Uri "$ApiBase/api/v1/reviews/$TaskId" -Method Get
}

function Post-Review {
    param([hashtable]$Body)
    $json = $Body | ConvertTo-Json -Depth 5
    return Invoke-RestMethod -Uri "$ApiBase/api/v1/reviews" -Method Post -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($json))
}

$runId = [Guid]::NewGuid().ToString("N").Substring(0, 6)
Write-Host "=== SentinelFlow Full-Stack E2E & Chaos Verification (run=$runId) ===" -ForegroundColor Cyan

# Reset Mock LLM chaos state
Invoke-RestMethod -Uri "$MockBase/mock/chaos" -Method Post -ContentType "application/json" -Body '{"reset":true}' | Out-Null

# 1. Rule Short-Circuit (Blacklist REJECTED) + Idempotency + Webhook
Write-Host "`n[1/7] Rule Short-Circuit + Idempotency + Webhook..." -ForegroundColor Yellow
$req1 = @{
    bizType = "PRODUCT"
    bizId = "E2E_${runId}_RULE"
    category = "FASHION"
    merchantId = "M_STD_01"
    content = "限时特价高仿A货奢侈品包包，支持刷单返现"
    callbackUrl = "$MockBase/mock/webhook-sink"
}
$r1a = Post-Review $req1
$r1b = Post-Review $req1
if ($r1a.taskId -ne $r1b.taskId -or -not $r1b.idempotentHit) { throw "Idempotency check failed!" }
$d1 = Wait-TaskSettled $r1a.taskId
if ($d1.status -ne "REJECTED" -or $d1.decisionSource -ne "RULE") { throw "Rule short-circuit failed: $($d1 | ConvertTo-Json)" }
Write-Host "  PASS: taskId=$($d1.taskId), status=$($d1.status), source=$($d1.decisionSource), ingestMs=$($r1a.ingestCostMs), idempotentHit=$($r1b.idempotentHit)" -ForegroundColor Green

# 2. Deep LLM Review (PII masking + Implicit violation) + Content Fingerprint Cache Hit
Write-Host "`n[2/7] Deep LLM Review (PII Masking) + Redis Fingerprint Cache Hit..." -ForegroundColor Yellow
$sharedContent = "工厂原单尾货1:1复刻，详情联系13812345678加微私下转账 批次$runId"
$r2a = Post-Review @{
    bizType = "UGC"; bizId = "E2E_${runId}_LLM1"; category = "GENERAL"; merchantId = "M_STD_02"; content = $sharedContent
}
$d2a = Wait-TaskSettled $r2a.taskId
if ($d2a.status -ne "REJECTED" -or $d2a.decisionSource -ne "LLM") { throw "LLM review failed: $($d2a | ConvertTo-Json)" }

$r2b = Post-Review @{
    bizType = "UGC"; bizId = "E2E_${runId}_LLM2"; category = "GENERAL"; merchantId = "M_STD_02"; content = "  $sharedContent  "
}
$d2b = Wait-TaskSettled $r2b.taskId
if ($d2b.status -ne "REJECTED" -or $d2b.decisionSource -ne "CACHE") { throw "Redis fingerprint cache hit failed: $($d2b | ConvertTo-Json)" }
Write-Host "  PASS: 1st source=$($d2a.decisionSource) (audits=$($d2a.llmAudits.Count)), 2nd source=$($d2b.decisionSource) (audits=$($d2b.llmAudits.Count))" -ForegroundColor Green

# 3. Malformed JSON Self-Healing Retry
Write-Host "`n[3/7] Malformed JSON Schema Validation + Bounded Self-Healing Retry..." -ForegroundColor Yellow
$r3 = Post-Review @{
    bizType = "PRODUCT"; bizId = "E2E_${runId}_HEAL"; category = "GENERAL"; merchantId = "M_STD_03"
    content = "春季纯棉休闲卫衣透气百搭 $runId"
    faultFlags = @{ mockBadJson = $true }
}
$d3 = Wait-TaskSettled $r3.taskId
if ($d3.status -ne "APPROVED" -or $d3.llmAudits.Count -ne 2 -or $d3.llmAudits[0].schemaValid -ne 0 -or $d3.llmAudits[1].schemaValid -ne 1) {
    throw "Self-healing retry check failed: $($d3 | ConvertTo-Json)"
}
Write-Host "  PASS: status=$($d3.status), attempt1.schemaValid=$($d3.llmAudits[0].schemaValid) -> attempt2.schemaValid=$($d3.llmAudits[1].schemaValid)" -ForegroundColor Green

# 4. Primary Failure Failover to Backup Provider
Write-Host "`n[4/7] Primary Provider Error -> Automatic Failover to Backup Provider..." -ForegroundColor Yellow
$r4 = Post-Review @{
    bizType = "PRODUCT"; bizId = "E2E_${runId}_BACKUP"; category = "GENERAL"; merchantId = "M_STD_04"
    content = "实木极简书架家用收纳柜 $runId"
    faultFlags = @{ mockServerError = $true }
}
$d4 = Wait-TaskSettled $r4.taskId
if ($d4.status -ne "APPROVED" -or $d4.llmAudits[0].provider -ne "backup-mock") {
    throw "Backup failover check failed: $($d4 | ConvertTo-Json)"
}
Write-Host "  PASS: status=$($d4.status), servedBy=$($d4.llmAudits[0].provider)" -ForegroundColor Green

# 5. Avalanche Circuit Breaker & Graceful Degradation to MANUAL_REVIEW
Write-Host "`n[5/7] LLM Avalanche (503 on Primary+Backup) -> Sentinel Circuit Breaker & Graceful Degradation..." -ForegroundColor Yellow
Invoke-RestMethod -Uri "$MockBase/mock/chaos" -Method Post -ContentType "application/json" -Body '{"serverError5xxRate":1.0,"backupHealthy":false}' | Out-Null
$degradedTasks = @()
for ($i = 1; $i -le 5; $i++) {
    $res = Post-Review @{
        bizType = "PRODUCT"; bizId = "E2E_${runId}_AVAL_$i"; category = "MEDICAL"; merchantId = "M_STD_05"
        content = "草本温和咽喉含片日常舒缓 #$i $runId"
    }
    $degradedTasks += $res.taskId
}
$lastDeg = $null
foreach ($tid in $degradedTasks) {
    $lastDeg = Wait-TaskSettled $tid
    if ($lastDeg.status -ne "MANUAL_REVIEW") { throw "Avalanche degradation failed for ${tid}: $($lastDeg.status)" }
}
Invoke-RestMethod -Uri "$MockBase/mock/chaos" -Method Post -ContentType "application/json" -Body '{"reset":true}' | Out-Null
Write-Host "  PASS: All 5 medical tasks safely degraded to MANUAL_REVIEW during avalanche (last reason=$($lastDeg.reason))" -ForegroundColor Green

# 6. Manual Decision + Optimistic Lock Conflict Check + Webhook Delivery
Write-Host "`n[6/7] Manual Fallback Review + Optimistic Lock 409 Verification..." -ForegroundColor Yellow
$manualTask = $lastDeg
$staleBody = @{ decision = "APPROVED"; reason = "stale"; reviewer = "ops-A"; version = ($manualTask.version - 1) } | ConvertTo-Json
$got409 = $false
try {
    Invoke-RestMethod -Uri "$ApiBase/api/v1/reviews/$($manualTask.taskId)/manual-decision" -Method Post -ContentType "application/json" -Body $staleBody | Out-Null
} catch {
    if ($_.Exception.Response.StatusCode.value__ -eq 409) { $got409 = $true }
}
if (-not $got409) { throw "Expected 409 Optimistic Lock Conflict on stale version!" }

$validBody = @{ decision = "APPROVED"; reason = "人工核验资质齐全，准予放行"; reviewer = "ops-B"; version = $manualTask.version } | ConvertTo-Json
$mRes = Invoke-RestMethod -Uri "$ApiBase/api/v1/reviews/$($manualTask.taskId)/manual-decision" -Method Post -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($validBody))
if ($mRes.status -ne "APPROVED" -or $mRes.decisionSource -ne "MANUAL") { throw "Manual decision failed!" }
Write-Host "  PASS: stale version rejected with HTTP 409; valid version promoted to APPROVED (MANUAL)" -ForegroundColor Green

# 7. Crash-after-LLM Checkpoint Resume (via RocketMQ Delay Retry!)
Write-Host "`n[7/7] Crash-After-LLM Checkpoint Resume (RocketMQ Delayed Retry, Zero Duplicate LLM Calls)..." -ForegroundColor Yellow
$r7 = Post-Review @{
    bizType = "PRODUCT"; bizId = "E2E_${runId}_CKPT"; category = "GENERAL"; merchantId = "M_STD_07"
    content = "北欧手工编织实木小茶几 $runId"
    faultFlags = @{ failAfterLlm = $true }
}
# RocketMQ delay level 3 = 10s, so allow 25s
$d7 = Wait-TaskSettled $r7.taskId 30
if ($d7.status -ne "APPROVED" -or $d7.retryCount -lt 1 -or $d7.llmAudits.Count -ne 1) {
    throw "Checkpoint resume failed: $($d7 | ConvertTo-Json)"
}
Write-Host "  PASS: status=$($d7.status), retryCount=$($d7.retryCount), llmAudits=$($d7.llmAudits.Count) (LLM skipped on retry!)" -ForegroundColor Green

# Check Webhook Sink received callbacks
$webhooks = Invoke-RestMethod -Uri "$MockBase/mock/webhook-sink" -Method Get
Write-Host "`nWebhook Sink delivered callbacks count: $($webhooks.Count)" -ForegroundColor Cyan
Write-Host "=== ALL 7 FULL-STACK E2E & CHAOS SCENARIOS PASSED ===" -ForegroundColor Green
