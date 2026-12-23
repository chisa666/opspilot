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
$errors = ($rows | Where-Object { $_.success -ne "true" }).Count
$elapsed = $rows | ForEach-Object { [double]$_.elapsed } | Sort-Object
$minTs = ($rows | ForEach-Object { [double]$_.timeStamp } | Measure-Object -Minimum).Minimum
$maxTs = ($rows | ForEach-Object { [double]$_.timeStamp + [double]$_.elapsed } | Measure-Object -Maximum).Maximum
$durationSec = [Math]::Max(0.001, ($maxTs - $minTs) / 1000.0)
$qps = [Math]::Round($total / $durationSec, 1)
$p50 = $elapsed[[Math]::Floor($total * 0.50)]
$p95 = $elapsed[[Math]::Floor($total * 0.95)]
$p99 = $elapsed[[Math]::Floor([Math]::Min($total - 1, $total * 0.99))]
$errPct = [Math]::Round(($errors * 100.0) / [Math]::Max(1, $total), 2)

Write-Output "=== JMETER SUMMARY ==="
Write-Output "Total=$total, Errors=$errors ($errPct%), Duration=$([Math]::Round($durationSec, 2))s, QPS=$qps, P50=${p50}ms, P95=${p95}ms, P99=${p99}ms"
