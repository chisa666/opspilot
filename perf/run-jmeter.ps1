param(
    [string]$TargetHost = "localhost",
    [int]$TargetPort = 8080
)

$env:JAVA_HOME = "D:\JDK 21"
$jmeterBat = "D:\Environment\apache-jmeter-5.6.3\bin\jmeter.bat"
$plan = Join-Path $PSScriptRoot "opspilot-loadtest.jmx"
$outDir = Join-Path (Split-Path $PSScriptRoot -Parent) "eval-outputs"
New-Item -ItemType Directory -Path $outDir -Force | Out-Null
$jtl = Join-Path $outDir "jmeter-results.jtl"
$jlog = Join-Path $outDir "jmeter.log"
if (Test-Path $jtl) { Remove-Item $jtl -Force }

& $jmeterBat -n -t $plan "-Jhost=$TargetHost" "-Jport=$TargetPort" -l $jtl -j $jlog

$rows = Import-Csv $jtl
$total = $rows.Count
if ($total -eq 0) {
    Write-Output "=== JMETER FAILED: 0 SAMPLES ==="
    if (Test-Path $jlog) { Get-Content $jlog -Tail 30 }
    exit 1
}

function Show-Stats($label, $subset) {
    $n = $subset.Count
    $errs = ($subset | Where-Object { $_.success -ne "true" }).Count
    $el = $subset | ForEach-Object { [double]$_.elapsed } | Sort-Object
    $minTs = ($subset | ForEach-Object { [double]$_.timeStamp } | Measure-Object -Minimum).Minimum
    $maxTs = ($subset | ForEach-Object { [double]$_.timeStamp + [double]$_.elapsed } | Measure-Object -Maximum).Maximum
    $dur = [Math]::Max(0.001, ($maxTs - $minTs) / 1000.0)
    $qps = [Math]::Round($n / $dur, 1)
    $p50 = $el[[Math]::Floor($n * 0.50)]
    $p95 = $el[[Math]::Floor($n * 0.95)]
    $p99 = $el[[Math]::Floor([Math]::Min($n - 1, $n * 0.99))]
    $ep = [Math]::Round(($errs * 100.0) / [Math]::Max(1, $n), 2)
    Write-Output ("{0,-32} | n={1,4} | err={2,2} ({3,4}%) | QPS={4,7} | P50={5,3}ms | P95={6,3}ms | P99={7,3}ms" -f $label, $n, $errs, $ep, $qps, $p50, $p95, $p99)
}

Write-Output "=== JMETER CORE-PATH SUMMARY ==="
Show-Stats "TOTAL" $rows
Write-Output "--- Per Endpoint ---"
$rows | Group-Object label | Sort-Object Name | ForEach-Object {
    Show-Stats $_.Name $_.Group
}

try {
    $health = Invoke-RestMethod -Uri "http://${TargetHost}:${TargetPort}/api/health" -TimeoutSec 3
    Write-Output ("POST_LOAD_HEALTH: status={0} cacheSize={1} sse={2} broadcast={3}" -f $health.status, $health.inMemoryRunCacheSize, $health.sseActiveConnections, $health.eventBroadcastMode)
} catch {
}
