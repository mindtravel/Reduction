[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-z][a-z0-9-]{0,45}$')][string]$Plugin,
    [string]$Python,
    [switch]$Interactive
)

$ErrorActionPreference = 'Stop'
$env:PYTHONUTF8 = '1'
$pluginRoot = Join-Path $env:LOCALAPPDATA "Reduction/gaze-python/$Plugin"
$worker = Join-Path $PSScriptRoot 'gaze-provider.py'
$target = Join-Path $pluginRoot 'Scripts/python.exe'
$ready = Join-Path $pluginRoot 'ready'
$registrations = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'gaze-native.json') | ConvertFrom-Json
$registration = $registrations.PSObject.Properties[$Plugin]
if (!$registration) { throw 'Unregistered native gaze provider.' }
$packages = @{ $Plugin = @($registration.Value.packages) }

function Invoke-Python([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Python exited with code $LASTEXITCODE." }
}

function Test-GazePython([string]$Executable) {
    if (!$Executable -or !(Test-Path -LiteralPath $Executable -PathType Leaf)) { return $false }
    # Plugin venvs require ensurepip, which the packaged card runtime omits.
    $check = "import importlib.util, struct, sys; sys.exit(not (sys.platform == 'win32' and struct.calcsize('P') == 8 and sys.version_info[:2] in ((3, 11), (3, 12)) and importlib.util.find_spec('ensurepip') is not None))"
    try {
        & $Executable -B -c $check *> $null
        return $LASTEXITCODE -eq 0
    } catch {
        return $false
    }
}

function Find-Python {
    if ($Python) {
        $explicit = (Resolve-Path -LiteralPath $Python).Path
        if (Test-GazePython $explicit) { return $explicit }
        throw 'The -Python path must point to 64-bit Python 3.11 or 3.12 with ensurepip.'
    }
    $runtime = Join-Path $PSScriptRoot 'installation.json'
    if (Test-Path -LiteralPath $runtime -PathType Leaf) {
        $configured = (Get-Content -LiteralPath $runtime -Raw | ConvertFrom-Json).Python
        if (Test-GazePython $configured) { return $configured }
    }
    $launcher = Get-Command py.exe -CommandType Application -ErrorAction SilentlyContinue
    if ($launcher) {
        foreach ($version in '-3.11-64','-3.12-64') {
            $selected = & $launcher.Source $version -c 'import sys; print(sys.executable)' 2>$null
            if ($LASTEXITCODE -eq 0 -and (Test-GazePython $selected)) { return $selected }
        }
    }
    foreach ($version in '311','312') {
        $candidate = Join-Path $env:LOCALAPPDATA "Programs/Python/Python$version/python.exe"
        if (Test-GazePython $candidate) { return $candidate }
    }
    foreach ($command in (Get-Command python.exe -All -CommandType Application -ErrorAction SilentlyContinue)) {
        if ($command.Source -notlike '*\Microsoft\WindowsApps\*' -and (Test-GazePython $command.Source)) {
            return $command.Source
        }
    }
    throw 'Install 64-bit Python 3.11 or 3.12 with pip from https://www.python.org/downloads/windows/ and run this installer again. You can also pass -Python with the path to an existing python.exe.'
}

$lock = New-Object Threading.Mutex($false, "Local\ReductionGazeSetup-$Plugin")
$acquired = $false
try {
    try { $acquired = $lock.WaitOne(0) }
    catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { throw "Another $Plugin installation is in progress." }

    if (Test-Path -LiteralPath $ready -PathType Leaf) { Remove-Item -LiteralPath $ready }
    if (!(Test-Path -LiteralPath $target -PathType Leaf)) {
        $source = Find-Python
        Invoke-Python $source @('-m', 'venv', $pluginRoot)
    }
    Invoke-Python $target (@('-m', 'pip', 'install', '--disable-pip-version-check', '--no-input') + $packages[$Plugin])
    Invoke-Python $target @($worker, '--check', $Plugin)
    [IO.File]::WriteAllText($ready, $Plugin)
    Write-Host "$Plugin is ready. Return to Reduction to calibrate the camera."
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    if ($Interactive) { [void](Read-Host 'Press Enter to close') }
    exit 1
} finally {
    if ($acquired) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
