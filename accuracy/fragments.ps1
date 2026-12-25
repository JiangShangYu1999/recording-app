# Summary of the last 2.8.3 versus 2.8.4 speaker grouping comparison.
$ErrorActionPreference='Stop'
$logs=@(& adb logcat -d -s MeetingAccuracy:I | Where-Object { $_ -match 'MeetingAccuracy: compare ' })
if (!$logs.Count) { throw 'Run MeetingAccuracy#compareFragments first.' }
$pidText=($logs[-1].Trim() -split '\s+')[2]
$rows=foreach ($line in $logs) {
    if (($line.Trim() -split '\s+')[2] -ne $pidText) {continue}
    if ($line -notmatch 'compare (\S+) offset=(\d+) ref=(\d+) old DER=(\d+)/(\d+) clusters=(\d+) new DER=(\d+)/(\d+) clusters=(\d+)') {
        throw "Invalid comparison $line"
    }
    if ($Matches[5] -ne $Matches[8]) {throw 'Different reference durations'}
    [pscustomobject]@{
        id=$Matches[1]; offset=[int]$Matches[2]; truth=[int]$Matches[3]
        frames=[int]$Matches[5]; oldErrors=[int]$Matches[4]; newErrors=[int]$Matches[7]
        oldCount=[int]$Matches[6]; newCount=[int]$Matches[9]
    }
}
if (@($rows | Group-Object id,offset).Count -ne 18 -or $rows.Count -ne 18) { throw 'Incomplete comparison' }
$rows | Format-Table -AutoSize
foreach ($group in @($rows | Group-Object offset)) {
    $total=($group.Group | Measure-Object frames -Sum).Sum
    foreach ($version in 'old','new') {
        $errors=($group.Group | Measure-Object ($version+'Errors') -Sum).Sum
        $match=@($group.Group | Where-Object { $_.truth -eq $_.($version+'Count') }).Count
        "offset=$($group.Name) $version DER=$errors/$total ($([Math]::Round(100*$errors/$total,2))%) correct counts=$match/$($group.Count)"
    }
}
