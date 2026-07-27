<#
.SYNOPSIS
    Downloads the wstunnel release binary and installs it as app/src/main/jniLibs/arm64-v8a/libwstunnel.so

.DESCRIPTION
    The binary is committed to this repository, so this script is only needed when bumping
    the wstunnel version or when verifying that the committed binary matches upstream.

    Upstream publishes an android_arm64 build only. Other ABIs would have to be cross-compiled
    from the Rust sources, which is why the app ships arm64-v8a exclusively.

    The `lib*.so` filename is mandatory: nativeLibraryDir is the only directory an unrooted
    Android app may execute from, and only files matching that pattern end up there.

.PARAMETER Verify
    Only check the committed binary against the expected hash; do not download or overwrite.

.EXAMPLE
    pwsh tools/fetch-wstunnel.ps1
    pwsh tools/fetch-wstunnel.ps1 -Verify
#>
[CmdletBinding()]
param(
    [switch]$Verify
)

$ErrorActionPreference = 'Stop'

$Version      = '10.6.2'
$Asset        = "wstunnel_${Version}_android_arm64.tar.gz"
$Url          = "https://github.com/erebe/wstunnel/releases/download/v$Version/$Asset"
$ArchiveSha256 = 'F1A754142CB79B6422E72D1BF7B5767A04D604F988ABE9F517FB33A7B5C3B46D'
$BinarySha256  = 'A2CE00228718493CA711C4CD68FA70C7C2A523DF4BAC497E0BAEB1D73DC6F584'

$repoRoot    = Split-Path -Parent $PSScriptRoot
$downloadDir = Join-Path $PSScriptRoot 'download'
$destDir     = Join-Path $repoRoot 'app/src/main/jniLibs/arm64-v8a'
$destFile    = Join-Path $destDir 'libwstunnel.so'

function Assert-Hash([string]$Path, [string]$Expected, [string]$Label) {
    $actual = (Get-FileHash $Path -Algorithm SHA256).Hash
    if ($actual -ne $Expected) {
        throw "$Label hash mismatch.`n  expected: $Expected`n  actual:   $actual"
    }
    Write-Host "OK  $Label matches $Expected" -ForegroundColor Green
}

if ($Verify) {
    if (-not (Test-Path $destFile)) { throw "Not found: $destFile" }
    Assert-Hash $destFile $BinarySha256 'committed binary'
    return
}

New-Item -ItemType Directory -Force $downloadDir | Out-Null
$archive = Join-Path $downloadDir $Asset

Write-Host "Downloading wstunnel $Version ..."
Invoke-WebRequest $Url -OutFile $archive
Assert-Hash $archive $ArchiveSha256 'release archive'

Write-Host 'Extracting ...'
tar -xzf $archive -C $downloadDir
$extracted = Join-Path $downloadDir 'wstunnel'
if (-not (Test-Path $extracted)) { throw "Archive did not contain a 'wstunnel' binary." }

# Sanity check the ELF header: a wrong-architecture binary fails at runtime with a
# confusing "no such file or directory" from exec, so catch it here instead.
$header = [IO.File]::ReadAllBytes($extracted)[0..19]
if (-not ($header[0] -eq 0x7F -and $header[1] -eq 0x45 -and $header[2] -eq 0x4C -and $header[3] -eq 0x46)) {
    throw 'Downloaded file is not an ELF binary.'
}
if ($header[4] -ne 2 -or $header[18] -ne 183) {
    throw 'Downloaded binary is not ELF64/AArch64.'
}
Write-Host 'OK  ELF64 AArch64' -ForegroundColor Green

New-Item -ItemType Directory -Force $destDir | Out-Null
Copy-Item $extracted $destFile -Force
Assert-Hash $destFile $BinarySha256 'installed binary'

Write-Host "Installed -> $destFile"
