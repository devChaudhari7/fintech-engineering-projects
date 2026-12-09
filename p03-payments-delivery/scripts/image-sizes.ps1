# Measures what the multi-stage Dockerfile saves. Builds the single-stage "before" image and the
# multi-stage image from the same inputs, then writes their sizes and contents to results\image-sizes.md.
#
# Usage (Docker Desktop running):   .\scripts\image-sizes.ps1
# Plain ASCII on purpose: Windows PowerShell 5.1 misreads UTF-8 files without a BOM.

. "$PSScriptRoot\..\..\p02-payments-api\scripts\common.ps1"
$repo = (Resolve-Path "$PSScriptRoot\..\..").Path
$results = Join-Path (Split-Path -Parent $PSScriptRoot) 'results'
New-Item -ItemType Directory -Force $results | Out-Null

$images = @(
    [pscustomobject]@{ Name = 'Single-stage (before)'; Tag = 'payments-service:single-stage'; Args = @('-f', 'p03-payments-delivery/docker/Dockerfile.single-stage') },
    [pscustomobject]@{ Name = 'Multi-stage (after)'; Tag = 'payments-service:local'; Args = @('-f', 'p02-payments-api/Dockerfile', '--target', 'payments-service') }
)

# Size of the image as a gzip-compressed archive: roughly what a registry stores and a node downloads.
# (docker image inspect gives the unpacked size on disk.)
function Get-GzipSize([string]$Image) {
    $tar = Join-Path $env:TEMP ("image-size-{0}.tar" -f [guid]::NewGuid())
    $gz = "$tar.gz"
    try {
        Invoke-Docker save -o $tar $Image | Out-Null
        $in = [IO.File]::OpenRead($tar)
        $out = [IO.File]::Create($gz)
        $zip = [IO.Compression.GZipStream]::new($out, [IO.Compression.CompressionLevel]::Optimal)
        try { $in.CopyTo($zip) } finally { $zip.Dispose(); $out.Dispose(); $in.Dispose() }
        return (Get-Item $gz).Length
    } finally {
        Remove-Item -Force -ErrorAction SilentlyContinue $tar, $gz
    }
}

# What is inside: build tools present or not, and the big directories.
function Get-Contents([string]$Image) {
    # No double quotes in this command: Windows PowerShell 5.1 drops them when it calls docker.exe.
    $probe = 'for t in javac jshell mvn; do command -v $t >/dev/null 2>&1 && echo -n $t\ ; done; echo; ' +
             'for d in /opt/java/openjdk /usr/share/maven /root/.m2 /src /app; do [ -e $d ] && echo -n $d=$(du -sm $d | cut -f1)\ ; done; echo; id -u'
    $lines = @(Invoke-Docker run --rm --entrypoint sh $Image -c $probe)
    return [pscustomobject]@{ Tools = $lines[0].Trim(); Dirs = $lines[1].Trim(); Uid = $lines[2].Trim() }
}

Push-Location $repo
try {
    foreach ($i in $images) {
        Write-Host "Building $($i.Tag) ..."
        $watch = [Diagnostics.Stopwatch]::StartNew()
        Invoke-Docker build @($i.Args) -t $i.Tag . | Out-Null
        $i | Add-Member BuildSeconds ([math]::Round($watch.Elapsed.TotalSeconds, 1))
        $i | Add-Member Bytes ([long](Invoke-Docker image inspect -f '{{.Size}}' $i.Tag))
        Write-Host "  measuring the compressed size ..."
        $i | Add-Member GzipBytes (Get-GzipSize $i.Tag)
        $i | Add-Member Contents (Get-Contents $i.Tag)
    }
} finally { Pop-Location }

$before, $after = $images
function MB([long]$b) { '{0:N1} MB' -f ($b / 1e6) }
$saved = 1 - $after.Bytes / $before.Bytes
$savedGz = 1 - $after.GzipBytes / $before.GzipBytes

$md = New-Object System.Collections.Generic.List[string]
$md.Add("# Image size: single-stage vs multi-stage ($(Get-Date -Format 'yyyy-MM-dd HH:mm'))")
$md.Add('')
$md.Add('Both images are built from the same files (same allowlist, same pinned Maven image, same Maven command).')
$md.Add('MB = 1,000,000 bytes. "On disk" is the unpacked size (docker image inspect); "compressed" is the image')
$md.Add('saved and gzip-compressed, roughly what a registry stores and a node downloads.')
$md.Add('')
$md.Add('| Image | On disk | Compressed | Build tools inside | Largest parts (MB) | Runs as uid |')
$md.Add('|---|---|---|---|---|---|')
foreach ($i in $images) {
    $tools = if ($i.Contents.Tools) { $i.Contents.Tools } else { 'none' }
    $md.Add("| $($i.Name) | $(MB $i.Bytes) | $(MB $i.GzipBytes) | $tools | $($i.Contents.Dirs) | $($i.Contents.Uid) |")
}
$md.Add('')
$md.Add(("Multi-stage saves **{0:P0} on disk** ({1} less) and **{2:P0} compressed** ({3} less)." -f $saved, (MB ($before.Bytes - $after.Bytes)), $savedGz, (MB ($before.GzipBytes - $after.GzipBytes))))
$md.Add('')
$md.Add("Build times in this run (cache warm, so mostly cache hits): before $($before.BuildSeconds) s, after $($after.BuildSeconds) s.")
$file = Join-Path $results 'image-sizes.md'
$md | Set-Content -Encoding UTF8 $file
$md | ForEach-Object { Write-Host $_ }
Write-Host "Written to $file"
