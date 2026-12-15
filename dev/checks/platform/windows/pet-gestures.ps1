[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$SourceRoot,
    [string]$EvidenceDir
)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $SourceRoot).ProviderPath
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
if ($EvidenceDir) {
    $directory = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
} else {
    $directory = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('pet-gestures-' + [guid]::NewGuid().ToString('N')))).FullName
}
$gesture = Join-Path $directory 'PetGesturesCheck.exe'
try {
    & (Join-Path $framework 'csc.exe') /nologo "/out:$gesture" `
        (Join-Path $source 'platform/windows/native/pet-gestures.cs') `
        (Join-Path $PSScriptRoot 'PetGesturesCheck.cs')
    if ($LASTEXITCODE) { throw 'Gesture contract compilation failed.' }
    & $gesture
    if ($LASTEXITCODE) { throw 'Gesture contract failed.' }
} finally {
    Remove-Item -LiteralPath $gesture -Force -ErrorAction SilentlyContinue
}
