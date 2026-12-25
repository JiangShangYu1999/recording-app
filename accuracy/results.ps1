# Read only the benchmark tag. Reject partial runs instead of mixing results across launches.
$ErrorActionPreference='Stop'
$logs = @(& adb logcat -d -s MeetingAccuracy:I | Where-Object { $_ -match 'MeetingAccuracy:' })
if (!$logs.Count) { throw 'No MeetingAccuracy results. Run the benchmark first.' }
$pidText=($logs[-1].Trim() -split '\s+')[2]
$rows=@($logs | Where-Object { ($_.Trim() -split '\s+')[2] -eq $pidText } | ForEach-Object { ($_ -split 'MeetingAccuracy: ')[-1] })
$rows
foreach ($mode in 'base','current') {
    $der=@($rows | Where-Object { $_ -match " $mode DER=" })
    $voiceMode=if ($mode -eq 'base') {'legacy'} else {'current'}
    $voice=@($rows | Where-Object { $_ -match " $voiceMode voice " })
    if ($der.Count -ne 12 -or $voice.Count -ne 28) { throw "Incomplete $mode measurements" }
    $wrongGroups=@()
    $errors=0
    $duration=0
    foreach ($line in $der) {
        $name=($line -split ' ')[0]
        $speakers=@(Get-Content "$PSScriptRoot/../app/build/meetingTest/$name.rttm" |
            Where-Object { [double](($_ -split ' +')[3]) -lt 90 } |
            Group-Object { ($_ -split ' +')[7] }).Count
        if ($line -match 'clusters=(\d+)' -and [int]$Matches[1] -ne $speakers) { $wrongGroups+=$name }
        if ($line -match 'DER=(\d+)/(\d+)') { $errors+=[int]$Matches[1]; $duration+=[int]$Matches[2] }
    }
    "$mode count mismatches $($wrongGroups.Count) $wrongGroups"
    "$mode DER $errors/$duration = $([Math]::Round(100*$errors/$duration,2))%"
    foreach ($subset in '8014|8016|8017|8021|8024|8027','8015|8022|8023|8025|8026|8028') {
        $part=0
        $frames=0
        foreach ($line in $der) {
            if ($line -match "_M($subset)_" -and $line -match 'DER=(\d+)/(\d+)') {
                $part+=[int]$Matches[1]
                $frames+=[int]$Matches[2]
            }
        }
        "$mode $subset DER $part/$frames = $([Math]::Round(100*$part/$frames,2))%"
    }
    foreach ($metric in 'correct','wrong','missing null','abstain','unknown=rejected','unknown=AUTO','unknown=CANDIDATE','unknown=missing') {
        "$voiceMode $metric " + @($voice | Where-Object { $_.Contains($metric) }).Count
    }
}
if (@($rows | Where-Object { $_ -match 'FLEURS .*CER=' }).Count -ne 2) { throw 'Missing CER results' }


$costs = @($rows | ForEach-Object {if ($_ -match 'extra=(\d+) recovered=true') { [int]$Matches[1] }})
if ($costs.Count) {
    $stats=$costs | Measure-Object -Average -Minimum -Maximum
    "Recovery affected $($stats.Count) clips, extra ms $($stats.Minimum) to $($stats.Maximum), mean $([Math]::Round($stats.Average))"
}
