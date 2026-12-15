[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Bundle,
    [Parameter(Mandatory)][string]$EvidenceDir,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Java
)

$ErrorActionPreference = 'Stop'
$bundlePath = (Resolve-Path -LiteralPath $Bundle).Path
if (!$JavaHome) { throw 'Supply JavaHome with a JDK 17 installation for the contract compiler.' }
$compiler = Join-Path $JavaHome 'bin/javac.exe'
if (!$Java) { $Java = Join-Path $bundlePath 'java/bin/java.exe' }
$lib = Join-Path $bundlePath 'lib'
$classpath = Join-Path $lib '*'
foreach ($file in $compiler, $java, (Join-Path $lib 'desktop.jar'), (Join-Path $lib 'card.jar')) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing CARD matrix input: $file" }
}
if (!(Test-Path -LiteralPath (Join-Path $bundlePath 'card-runtime/desktop/card/files.py') -PathType Leaf)) {
    throw 'The extracted Windows candidate does not contain its CARD runtime.'
}

$evidence = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
$work = [IO.Directory]::CreateDirectory((Join-Path $evidence ('card-matrix-' + [guid]::NewGuid().ToString('N')))).FullName
$classes = [IO.Directory]::CreateDirectory((Join-Path $work 'classes')).FullName
$scratch = [IO.Directory]::CreateDirectory((Join-Path $work 'files')).FullName
$vars = @{
    REDUCTION_ROOT = $bundlePath
    REDUCTION_CONFIG_DIR = (Join-Path $work 'config')
    REDUCTION_DATA_DIR = (Join-Path $work 'data')
    REDUCTION_TOOLS_DIR = (Join-Path $work 'tools')
}
$old = @{}
foreach ($key in $vars.Keys) {
    $old[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, $vars[$key], 'Process')
}
try {
    $python = Join-Path $bundlePath 'card-runtime/python/python.exe'
    & $python -I -B -X utf8 (Join-Path $PSScriptRoot 'card-original-paths.py') (Join-Path $bundlePath 'card-runtime/desktop/card/files.py') $scratch
    if ($LASTEXITCODE) { throw 'Packaged CARD original-path check failed.' }
    & $compiler -encoding UTF-8 -cp $classpath -d $classes (Join-Path $PSScriptRoot 'CardPackageCheck.java')
    if ($LASTEXITCODE) { throw 'CARD export matrix compilation failed.' }
    $log = Join-Path $work 'exports.log'
    $javaArguments = @('-Djava.awt.headless=true', '-Dfile.encoding=UTF-8', "-Djava.io.tmpdir=$scratch",
        "-Duser.home=$work", '-cp', "$classes;$classpath", 'CardPackageCheck')
    & $java @javaArguments 2>&1 | Tee-Object -FilePath $log
    if ($LASTEXITCODE) { throw "CARD export matrix failed. See $log." }
    & (Join-Path $bundlePath 'card-runtime/node/node.exe') (Join-Path $PSScriptRoot 'card-export-receipts.mjs') $log
    if ($LASTEXITCODE) { throw 'CARD export receipt verification failed.' }
    $formats = @(Select-String -LiteralPath $log -Pattern '^PASS export (\w+) ' | ForEach-Object { $_.Matches[0].Groups[1].Value })
    $receipt = [ordered]@{
        formats = $formats
        desktopSha256 = (Get-FileHash -LiteralPath (Join-Path $lib 'desktop.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
        cardSha256 = (Get-FileHash -LiteralPath (Join-Path $lib 'card.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
        completedUtc = [DateTime]::UtcNow.ToString('o')
    }
    [IO.File]::WriteAllText((Join-Path $work 'exports.json'), ($receipt | ConvertTo-Json))
} finally {
    foreach ($key in $vars.Keys) { [Environment]::SetEnvironmentVariable($key, $old[$key], 'Process') }
}
