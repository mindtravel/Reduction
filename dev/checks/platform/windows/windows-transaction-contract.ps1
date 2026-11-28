# Run the real installer/launcher against a synthetic backend executable.
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).Path
. (Join-Path $repo 'platform/windows/windows-release.ps1')
$fixture = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('reduction-transaction-check-' + [guid]::NewGuid()))).FullName
$package = Join-Path $fixture 'package'
$bundle = Join-Path $package 'bundle'
foreach ($directory in @($package,$bundle,(Join-Path $bundle 'shell'),(Join-Path $bundle 'lib'),(Join-Path $bundle 'java/bin'),(Join-Path $bundle 'public-sync'))) { [IO.Directory]::CreateDirectory($directory) | Out-Null }
foreach ($name in 'start-windows.ps1','windows-release.ps1','windows-installation.ps1') { [IO.File]::Copy((Join-Path $repo ('platform/windows/' + $name)), (Join-Path $bundle $name)) }
[IO.File]::Copy((Join-Path $repo 'platform/windows/install-package.ps1'), (Join-Path $package 'install-package.ps1'))
[IO.File]::Copy((Join-Path $repo 'platform/windows/public-sync/activation.ps1'), (Join-Path $bundle 'public-sync/activation.ps1'))
foreach ($name in $WindowsShellFiles) { [IO.File]::WriteAllText((Join-Path $bundle ('shell/' + $name)), 'MZfixture') }
[IO.File]::WriteAllText((Join-Path $bundle 'lib/desktop.jar'), 'fixture')
$compiler = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
& $compiler /nologo /target:exe /platform:x64 /r:System.Web.Extensions.dll "/out:$(Join-Path $bundle 'java/bin/java.exe')" (Join-Path $PSScriptRoot 'WindowsBackendFixture.cs')
if ($LASTEXITCODE) { throw 'Backend fixture compilation failed.' }
$releaseId = '1.0.0-' + [guid]::NewGuid().ToString('N')
[IO.File]::WriteAllText((Join-Path $bundle 'release-id.txt'), $releaseId)
$hashes = @{}
foreach ($file in Get-ChildItem -LiteralPath $bundle -Recurse -File) { $hashes[$file.FullName.Substring($bundle.Length + 1).Replace('\','/')] = Get-FileSha256 $file.FullName }
[IO.File]::WriteAllText((Join-Path $bundle 'release-manifest.json'), (@{schema=2;releaseId=$releaseId;sourceVersion=('a'*64);personalLibraryRecovery=1;publicRelayRecovery=1;files=$hashes}|ConvertTo-Json -Depth 8))
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = Join-Path $fixture 'candidate.zip'
[IO.Compression.ZipFile]::CreateFromDirectory($package, $zip)
& (Join-Path $PSScriptRoot 'windows-package-contract.ps1') -Package $zip
Write-Output "PASS installer transaction with synthetic process; evidence: $fixture"
