# Google FLEURS, cmn_hans_cn dev, CC BY 4.0. Cache only the beginning of the archive.
param([string]$OutputDir = "$PSScriptRoot/build/generated/demo")
$ErrorActionPreference = 'Stop'
$cache = New-Item -ItemType Directory -Force "$env:TEMP/recordingdemo"
$archive = Join-Path $cache.FullName 'dev.tar.gz'
if (!(Test-Path $archive) -or (Get-Item $archive).Length -lt 4000000) {
    $client = [Net.Http.HttpClient]::new()
    $inputStream = $client.GetStreamAsync('https://huggingface.co/datasets/google/fleurs/resolve/70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/cmn_hans_cn/audio/dev.tar.gz?download=true').GetAwaiter().GetResult()
    $out = [IO.File]::Create($archive)
    try {
        $buf = [byte[]]::new(65536)
        while ($out.Length -lt 6000000 -and ($count=$inputStream.Read($buf,0,$buf.Length)) -gt 0) { $out.Write($buf,0,$count) }
    } finally { $out.Dispose(); $inputStream.Dispose(); $client.Dispose() }
}
$pcm = [IO.MemoryStream]::new()
$writer = [IO.BinaryWriter]::new($pcm)
foreach ($id in '10149760684641961155','10291819997967779677','10338323678123157612') {
    tar.exe -xf $archive -C $cache.FullName "dev/$id.wav" 2>$null
    $bytes = [IO.File]::ReadAllBytes((Join-Path $cache.FullName "dev/$id.wav"))
    $pcm.Length / 32
    for ($i=58; $i -lt $bytes.Length; $i+=4) {
        $writer.Write([int16]([Math]::Clamp([double][BitConverter]::ToSingle($bytes,$i),-1.0,1.0)*32000))
    }
    $writer.Write([byte[]]::new(22400))
}
$pcm.Length / 32
$folder = New-Item -ItemType Directory -Force $OutputDir
$file = Join-Path $folder.FullName 'nature.wav'
$w = [IO.BinaryWriter]::new([IO.File]::Create($file))
try {
    $w.Write([Text.Encoding]::ASCII.GetBytes('RIFF')); $w.Write([int](36+$pcm.Length))
    $w.Write([Text.Encoding]::ASCII.GetBytes('WAVEfmt '))
    foreach ($v in 16,65537,16000,32000,1048578) { $w.Write([int]$v) }
    $w.Write([Text.Encoding]::ASCII.GetBytes('data')); $w.Write([int]$pcm.Length); $w.Write($pcm.ToArray())
} finally { $w.Dispose(); $writer.Dispose() }
(Get-FileHash $file).Hash
