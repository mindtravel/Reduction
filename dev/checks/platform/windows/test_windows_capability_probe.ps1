$ErrorActionPreference = 'Stop'

$templatePath = Join-Path $PSScriptRoot '../../../../platform/windows/platform-resources/artifact-probe.ps1'
$template = Get-Content -LiteralPath $templatePath -Raw
$powershell = Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'

foreach ($ready in @($true, $false)) {
    $probe = $template.Replace('@@REQUIRED_TOOLS@@', "'adb', 'android-device'").
        Replace('@@ANDROID_SERIAL@@', "'emulator-5568'").Replace('@@OUTPUT_PATHS@@', '')
    $fixture = @'
function Get-Command {
    param($Name, $CommandType, $ErrorAction)
    if ($Name -ne 'adb.exe') { throw "Unexpected tool $Name" }
    [pscustomobject]@{ Source = 'Invoke-FixtureAdb' }
}

function Invoke-FixtureAdb {
    if ($args[0] -cne '-s' -or $args[1] -cne 'emulator-5568') {
        $global:LASTEXITCODE = 3
        'Wrong device'
        return
    }
    $global:LASTEXITCODE = 0
    if ($args[2] -ceq 'get-state') { 'device'; return }
    if (($args[2..4] -join ' ') -ceq 'shell getprop sys.boot_completed') { 'BOOT_VALUE'; return }
    $global:LASTEXITCODE = 4
    'Unexpected ADB command'
}
'@
    $fixture = $fixture.Replace('BOOT_VALUE', [string][int]$ready)
    $document = $fixture + "`n" + $probe
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($document))
    $output = & $powershell -NoLogo -NoProfile -NonInteractive -EncodedCommand $encoded
    $code = $LASTEXITCODE
    if ($ready) {
        if ($code -ne 0 -or $output -notcontains 'ANDROID_DEVICE_READY emulator-5568' -or $output -notcontains 'OUTPUT_PROBE_OK') {
            throw "Expected the explicitly selected booted device to pass. code=$code output=$output"
        }
    } elseif ($code -ne 1 -or $output -notcontains 'ANDROID_DEVICE_NOT_READY' -or $output -contains 'OUTPUT_PROBE_OK') {
        throw "Expected the explicitly selected unbooted device to block. code=$code output=$output"
    }
}
Write-Output 'PASS native Windows probe command contract (2 cases, local fixture)'
