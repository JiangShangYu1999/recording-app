# AliMeeting test, CC BY-NC 4.0. Local evaluation only. PowerShell 7.4+
$ErrorActionPreference='Stop'
$root='https://huggingface.co/datasets/ggfox00000/dia-alimeeting-test/resolve/cef2837c4a1a0762074522c1bbbbb90eb4d1acf5'
$dir=New-Item -ItemType Directory -Force "$PSScriptRoot/../app/build/meetingTest"
Add-Type @'
public static class MeetingPcm {
    public static byte[] FirstChannel(byte[] pcm) {
        byte[] mono=new byte[pcm.Length/8];
        for(int i=0;i<mono.Length;i+=2) {
            mono[i]=pcm[i*8]; mono[i+1]=pcm[i*8+1];
        }
        return mono;
    }
}
'@
$expected=@{}
$followup=New-Item -ItemType Directory -Force "$dir/followup"
foreach ($line in Get-Content "$PSScriptRoot/checksums.txt") {
    $hash,$name=$line.Split(' ')
    $expected[$name]=$hash
}
foreach ($line in Get-Content "$PSScriptRoot/holdout.txt") {
    $hash,$name=$line.Split(' ')
    $expected["followup/$name"]=$hash
}
function Test-MeetingAsset([string]$name) {
    $path=Join-Path $dir.FullName $name
    (Test-Path -LiteralPath $path) -and (Get-FileHash -LiteralPath $path).Hash -eq $expected[$name]
}
$client=[Net.Http.HttpClient]::new()
try {
    foreach($name in ($expected.Keys | Sort-Object)) {
        if (Test-MeetingAsset $name) { continue }
        $id=[IO.Path]::GetFileNameWithoutExtension($name)
        $file=Join-Path $dir.FullName $name
        if ($name.EndsWith('.rttm')) {
            Invoke-WebRequest "$root/rttm/far/$id.rttm" -OutFile $file
            continue
        }
        $stream=$client.GetStreamAsync("$root/audio/far/$id.wav?download=true").GetAwaiter().GetResult()
        try {
            $header=[byte[]]::new(80)
            $stream.ReadExactly($header,0,80)
            if ([BitConverter]::ToUInt16($header,22) -ne 8 -or [BitConverter]::ToInt32($header,24) -ne 16000 -or
                [BitConverter]::ToUInt16($header,34) -ne 16 -or [Text.Encoding]::ASCII.GetString($header,72,4) -ne 'data') { throw "Unexpected WAV header $id" }
            $pcm=[byte[]]::new(90*16000*16)
            if ($name.StartsWith('followup/')) { $stream.ReadExactly($pcm,0,$pcm.Length) }
            $stream.ReadExactly($pcm,0,$pcm.Length)
        } finally { $stream.Dispose() }
        $mono=[MeetingPcm]::FirstChannel($pcm)
        $w=[IO.BinaryWriter]::new([IO.File]::Create($file))
        try {
            $w.Write([Text.Encoding]::ASCII.GetBytes('RIFF')); $w.Write([int](36+$mono.Length))
            $w.Write([Text.Encoding]::ASCII.GetBytes('WAVEfmt '))
            foreach($v in 16,65537,16000,32000,1048578){ $w.Write([int]$v) }
            $w.Write([Text.Encoding]::ASCII.GetBytes('data')); $w.Write([int]$mono.Length); $w.Write($mono)
        } finally { $w.Dispose() }
        "$id $((Get-FileHash $file).Hash)"
    }
} finally { $client.Dispose() }

foreach ($name in $expected.Keys) {
    if (!(Test-MeetingAsset $name)) {throw "Checksum mismatch $name"}
}
