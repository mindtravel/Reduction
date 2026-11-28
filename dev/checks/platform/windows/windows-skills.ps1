# Native Windows smoke test against :platform:windows:installDist. Uses an isolated local CLI fixture.
param(
    [string]$Distribution = (Join-Path $PSScriptRoot '../../../../platform/windows/build/install/reduction'),
    [string]$Java = 'java.exe',
    [string]$Javac = 'javac.exe',
    [string]$CompilerJar
)
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'Run in native Windows PowerShell.' }
$lib = (Resolve-Path (Join-Path $Distribution 'lib')).Path
$sources = (Resolve-Path (Join-Path $PSScriptRoot '../../../fixtures/harness/windows')).Path
$testRoot = Join-Path ([IO.Path]::GetTempPath()) ('reduction-skills-' + [guid]::NewGuid().ToString())
[IO.Directory]::CreateDirectory($testRoot) | Out-Null
$previousEnvironment = @{}
foreach ($name in 'REDUCTION_CODEX_HOME','REDUCTION_CODEX_EXE','REDUCTION_MODEL_CATALOG','AGENT_TIMEOUT') {
    $previousEnvironment[$name] = [Environment]::GetEnvironmentVariable($name)
}
try {
    $env:REDUCTION_CODEX_HOME = Join-Path $testRoot 'fixture-codex'
    $marker = Join-Path $env:REDUCTION_CODEX_HOME '.sandbox/setup_marker.json'
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($marker)) | Out-Null
    [IO.File]::WriteAllText($marker, '{}')
    $env:REDUCTION_MODEL_CATALOG = $null
    $env:REDUCTION_CODEX_EXE = Join-Path $testRoot 'skill-reader.exe'
    $env:AGENT_TIMEOUT = '15'
    $csc = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
    & $csc /nologo /target:exe "/out:$env:REDUCTION_CODEX_EXE" /r:System.Web.Extensions.dll (Join-Path $sources 'StaffSkillProbe.cs')
    if ($LASTEXITCODE) { throw "C# fixture compile failed ($LASTEXITCODE)" }
    $source = Join-Path $sources 'StaffSkillSmoke.java'
    if ($CompilerJar) {
        $jars = (Get-ChildItem $lib -Filter '*.jar' | ForEach-Object FullName) -join ';'
        & $Java -jar $CompilerJar -17 -proc:none -cp $jars -d $testRoot $source
    } else {
        & $Javac --release 17 -cp "$lib/*" -d $testRoot $source
    }
    if ($LASTEXITCODE) { throw "Java fixture compile failed ($LASTEXITCODE)" }
    & $Java "-Dfile.encoding=UTF-8" -cp "$testRoot;$lib/*" StaffSkillSmoke $testRoot
    if ($LASTEXITCODE) { throw "Windows skill smoke failed ($LASTEXITCODE)" }
} finally {
    foreach ($name in $previousEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $previousEnvironment[$name])
    }
    $real = (Resolve-Path -LiteralPath $testRoot).Path
    $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
    if ([IO.Path]::GetDirectoryName($real) -eq $tempRoot -and [IO.Path]::GetFileName($real) -match '^reduction-skills-[a-f0-9-]{36}$') {
        Remove-Item -Recurse -Force -LiteralPath $real
    }
}
