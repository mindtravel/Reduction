[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ShellDirectory,
    [Parameter(Mandatory)][string]$Service,
    [Parameter(Mandatory)][string]$Profile,
    [string]$EvidenceDir
)
$ErrorActionPreference = 'Stop'
$shell = (Resolve-Path -LiteralPath $ShellDirectory).ProviderPath
$profilePath = [IO.Directory]::CreateDirectory($Profile).FullName
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
$references = @('WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll','System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll') |
    ForEach-Object { '/r:' + (Join-Path $framework $_) }
$references += @('WPF/UIAutomationClient.dll','WPF/UIAutomationTypes.dll') | ForEach-Object { '/r:' + (Join-Path $framework $_) }
$references += @('Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll') | ForEach-Object { '/r:' + (Join-Path $shell $_) }
$reply = Join-Path $profilePath 'PetReplyCheck.exe'
$probe = $null
foreach ($name in 'Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll','WebView2Loader.dll') {
    Copy-Item -LiteralPath (Join-Path $shell $name) -Destination $profilePath -Force
}
try {
    & (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 "/out:$reply" @references `
        (Join-Path $PSScriptRoot 'PetReplyCheck.cs')
    if ($LASTEXITCODE) { throw 'Reply contract compilation failed.' }
    $probe = Start-Process -FilePath $reply -ArgumentList ('"' + (Join-Path $shell 'ReductionPet.exe') + '" "' + $Service + '"') -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $profilePath 'reply.out.log') -RedirectStandardError (Join-Path $profilePath 'reply.err.log')
    $null = $probe.Handle
    if (!$probe.WaitForExit(45000)) { $probe.Kill(); $probe.WaitForExit(); throw 'Reply contract timed out.' }
    Get-Content -LiteralPath (Join-Path $profilePath 'reply.out.log')
    if ($probe.ExitCode) {
        Get-Content -LiteralPath (Join-Path $profilePath 'reply.err.log')
        throw 'Reply contract failed.'
    }
} finally {
    if ($probe) {
        try { $probe.Dispose() } catch { Write-Warning "Reply probe cleanup failed: $($_.Exception.Message)" }
    }
    if ($EvidenceDir) {
        $evidence = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
        foreach ($name in 'reply.out.log','reply.err.log') {
            $path = Join-Path $profilePath $name
            try {
                if (Test-Path -LiteralPath $path -PathType Leaf) { Copy-Item -LiteralPath $path -Destination (Join-Path $evidence $name) -Force }
            } catch { Write-Warning "Reply log cleanup failed: $($_.Exception.Message)" }
        }
    }
}
