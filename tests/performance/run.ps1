param([string]$Serial)
$ErrorActionPreference='Stop'
$target='com.chekayo.feishuantirecall.perftest/com.chekayo.feishuantirecall.PerfActivity'
$package='com.chekayo.feishuantirecall.perftest'
function Invoke-PerfAdb {
    $params=@()
    if ($Serial) { $params=@('-s',$Serial) }
    $output=& adb @params @args
    if($LASTEXITCODE){throw 'ADB command failed'}
    return ($output -join "`n")
}
function Read-PerfSamples {
    $dump=Invoke-PerfAdb shell dumpsys activity $target
    if($dump -notmatch '(?m)^\s*PERF (.+)$'){throw 'No samples. Check device and test package.'}
    return $Matches[1].Trim()
}
function Start-PerfActivity([string]$Exercise){
    $result=Invoke-PerfAdb shell am start -S -W -n $target --ez exercise $Exercise
    if($result -notmatch 'Status: ok' -or $result -notmatch 'LaunchState: COLD' -or $result -notmatch 'TotalTime: (\d+)'){throw $result}
    $elapsed=[int]$Matches[1]
    Start-Sleep -Milliseconds 850
    $samples=Read-PerfSamples
    if ($samples -notmatch 'ready=(\d+)') {throw 'No first draw of tab controls'}
    Write-Output "cold=$elapsed ready=$($Matches[1])"
}
1..5 | ForEach-Object { Start-PerfActivity 'false' }
1..2 | ForEach-Object {
    Start-PerfActivity 'true'
    Start-Sleep -Seconds 7
    $sample=Read-PerfSamples
    if ($sample -notmatch 'idle-start' -or ([regex]::Matches($sample,'tab=')).Count -ne 13){throw "Tab sequence incomplete: $sample"}
    $frames=Invoke-PerfAdb shell dumpsys gfxinfo $package
    $metrics=$frames.Split("`n") | Where-Object {$_ -match '^(Total frames rendered:|Janky frames:|95th percentile:)'} | Select-Object -First 3
    if ($metrics.Count -ne 3) {throw 'Incomplete frame metrics'}
    Write-Output $metrics
    Start-Sleep -Seconds 38
    $sample=Read-PerfSamples
    Write-Output $sample
    if ($sample -notmatch 'idle-start(.*?)idle-end.*?stopped(.*)$'){throw 'Expected foreground and background samples'}
    $idle=([regex]::Matches($Matches[1],'scan')).Count
    $background=([regex]::Matches($Matches[2],'scan')).Count
    Write-Output "idle=$idle background=$background"
}
$null=Invoke-PerfAdb shell am start -S -W -n $target --ez checks true
Start-Sleep -Seconds 2
$checks=Read-PerfSamples
if ($checks -notmatch 'passed=([1-9]\d*)'){throw "Settings checks failed: $checks"}
Write-Output "Settings checks passed: $($Matches[1])"
