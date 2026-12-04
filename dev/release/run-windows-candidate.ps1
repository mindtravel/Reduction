# Run on the release owner's Windows session. All installations and profiles are fixtures.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Source,
    [Parameter(Mandatory)][string]$Distribution,
    [Parameter(Mandatory)][string]$OutputDir,
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [Parameter(Mandatory)][ValidateSet('internal','beta','stable','trial')][string]$Channel,
    [string]$JavaRuntime,
    [string]$JavaHome,
    [string]$CardPython,
    [string]$CardNode,
    [string]$WebView2Package,
    [string]$WorkDir = [IO.Path]::GetTempPath(),
    [switch]$BuildOnly
)
$ErrorActionPreference = 'Stop'
# WSL can inherit PowerShell 7's module search path from the invoking terminal.
$originalModules = $env:PSModulePath
$parent = [IO.Directory]::CreateDirectory($WorkDir).FullName.TrimEnd('\')
$work = [IO.Directory]::CreateDirectory((Join-Path $parent ('rdw-' + [guid]::NewGuid().ToString('N').Substring(0,16)))).FullName
$savedTemp = $env:TEMP
$savedTmp = $env:TMP
$owner = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$lock = [Threading.Mutex]::new($false, "Local\ReductionWindowsAcceptance-$owner")
$held = $false
$completed = $false
try {
    $env:PSModulePath = Join-Path $PSHOME 'Modules'
    Import-Module Microsoft.PowerShell.Utility -ErrorAction Stop
    # The interactive suites share this user's Explorer and native hotkeys.
    try { $held = $lock.WaitOne([TimeSpan]::FromMinutes(60)) } catch [Threading.AbandonedMutexException] { $held = $true }
    if (!$held) { throw 'Timed out waiting for the Windows release verifier.' }
    $env:TEMP = $work
    $env:TMP = $work
    # Older developer installations record build-capable interpreter paths here.
    $record = Join-Path $env:LOCALAPPDATA 'Reduction/windows-runtime.json'
    $tools = if (Test-Path -LiteralPath $record -PathType Leaf) { Get-Content -Raw -Encoding UTF8 -LiteralPath $record | ConvertFrom-Json }
    if (!$JavaRuntime -and $tools.Java) { $JavaRuntime = Split-Path -Parent (Split-Path -Parent $tools.Java) }
    if (!$JavaRuntime) { $JavaRuntime = $env:JAVA_HOME }
    if (!$JavaRuntime) { throw 'Configure REDUCTION_WINDOWS_JAVA_RUNTIME with a Windows x64 Java 17 directory.' }
    # The packaged JRE and the acceptance compiler are independent toolchains.
    if (!$JavaHome) { $JavaHome = $env:REDUCTION_WINDOWS_JAVA_HOME }
    if (!$JavaHome -and $env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/javac.exe') -PathType Leaf)) {
        $JavaHome = $env:JAVA_HOME
    }
    if (!$JavaHome -and (Test-Path -LiteralPath (Join-Path $JavaRuntime 'bin/javac.exe') -PathType Leaf)) { $JavaHome = $JavaRuntime }
    if (!$JavaHome) { throw 'Configure REDUCTION_WINDOWS_JAVA_HOME with a Windows JDK 17 for the acceptance compiler; the packaged JavaRuntime may remain a JRE.' }
    $compiler = Join-Path $JavaHome 'bin/javac.exe'
    if (!(Test-Path -LiteralPath $compiler -PathType Leaf)) { throw "Missing Windows JDK 17 compiler: $compiler. Set REDUCTION_WINDOWS_JAVA_HOME or -JavaHome." }
    $compilerPreference = $ErrorActionPreference
    try {
        # Native stderr is version output on some JDKs, not a PowerShell failure.
        $ErrorActionPreference = 'Continue'
        $compilerVersion = (& $compiler -version 2>&1 | Out-String).Trim()
        $compilerExit = $LASTEXITCODE
    } finally { $ErrorActionPreference = $compilerPreference }
    if ($compilerExit -ne 0 -or $compilerVersion -notmatch '^javac 17(?:\.|[ +\-]|$)') {
        throw "Windows acceptance requires javac 17; $compiler reported '$compilerVersion' (exit $compilerExit)."
    }
    $JavaHome = (Resolve-Path -LiteralPath $JavaHome).ProviderPath
    if (!$CardPython) { $CardPython = if ($tools.Python) { $tools.Python } else { 'python.exe' } }
    if (!$CardNode) { $CardNode = if ($tools.Node) { $tools.Node } else { 'node.exe' } }
    if (!$WebView2Package -and $tools.Library) {
        $cached = Join-Path (Split-Path -Parent $tools.Library) 'webview2.nupkg'
        if (Test-Path -LiteralPath $cached -PathType Leaf) { $WebView2Package = $cached }
    }
    $arguments = @{Version=$Version; Channel=$Channel; Distribution=$Distribution; JavaRuntime=$JavaRuntime;
        CardPython=$CardPython; CardNode=$CardNode; OutputDir=$work}
    if ($WebView2Package) { $arguments.WebView2Package = $WebView2Package }
    & (Join-Path $Source 'dev/release/build-windows-package.ps1') @arguments
    $name = "Reduction-Windows-x64-v$Version.zip"
    $archive = Join-Path $work $name
    [IO.File]::Copy($archive, (Join-Path $OutputDir $name))
    if ($BuildOnly) {
        [IO.File]::WriteAllText((Join-Path $OutputDir 'windows-build.json'), (@{schema=1;archive=$name;javaHome=$JavaHome} | ConvertTo-Json))
    } else {
        $checkerPath = if (Test-Path -LiteralPath (Join-Path $Source 'platform/windows/build.gradle.kts') -PathType Leaf) {
            'dev/checks/platform/windows/windows-contracts.ps1'
        } else { 'dev/checks/device/windows/windows-contracts.ps1' }
        $checker = Join-Path $Source $checkerPath
        foreach ($suite in 'Package','Interactive') {
            $evidence = [IO.Directory]::CreateDirectory((Join-Path $work $suite)).FullName
            $env:TEMP = $evidence
            $env:TMP = $evidence
            & $checker -Package $archive -EvidenceDir $evidence -Suite $suite -JavaHome $JavaHome
            $receiptName = $suite.ToLowerInvariant() + '.json'
            [IO.File]::Copy((Join-Path $evidence $receiptName), (Join-Path $OutputDir $receiptName))
            $resolved = (Resolve-Path -LiteralPath $evidence).Path
            if ([IO.Path]::GetDirectoryName($resolved) -ne $work -or [IO.Path]::GetFileName($resolved) -cne $suite) {
                throw 'Unexpected Windows contract scratch directory.'
            }
            $env:TEMP = $work
            $env:TMP = $work
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
    $completed = $true
} finally {
    if ($held) { $lock.ReleaseMutex() }
    $lock.Dispose()
    $env:TEMP = $savedTemp
    $env:TMP = $savedTmp
    $env:PSModulePath = $originalModules
    $resolved = (Resolve-Path -LiteralPath $work).Path
    if ([IO.Path]::GetDirectoryName($resolved) -ne $parent -or [IO.Path]::GetFileName($resolved) -cnotmatch '^rdw-[a-f0-9]{16}$') {
        throw 'Unexpected Windows build scratch directory.'
    }
    try { Remove-Item -LiteralPath $resolved -Recurse -Force }
    catch {
        if ($completed) { throw }
        Write-Warning "The failed Windows check retained scratch files at $resolved ($_)"
    }
}
