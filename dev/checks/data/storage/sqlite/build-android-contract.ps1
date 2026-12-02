param(
    [Parameter(Mandatory)][string]$JavaHome,
    [Parameter(Mandatory)][string]$CompilerDirectory,
    [Parameter(Mandatory)][string]$DependencyDirectory,
    [Parameter(Mandatory)][string]$AndroidJar,
    [Parameter(Mandatory)][string]$D8Jar,
    [Parameter(Mandatory)][string]$Aapt2,
    [Parameter(Mandatory)][string]$ApkSignerJar,
    [Parameter(Mandatory)][string]$EvidenceDirectory,
    [Parameter(Mandatory)][string]$Package
)
$ErrorActionPreference='Stop'
if ($Package -notmatch '^com\.mindtravel\.reduction\.sqlcontract\.[a-z][a-z0-9]*$') { throw 'Use a unique test-only package' }
$root=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../../../..'))
$evidence=[IO.Path]::GetFullPath($EvidenceDirectory)
if (Test-Path -LiteralPath $evidence) { throw 'Use a new isolated build directory' }
New-Item -ItemType Directory -Path ($evidence+'/source'),($evidence+'/classes'),($evidence+'/dex') -Force | Out-Null
$java=Join-Path $JavaHome 'bin/java.exe'
$jar=Join-Path $JavaHome 'bin/jar.exe'
$keytool=Join-Path $JavaHome 'bin/keytool.exe'
$selectionFile=Join-Path $root 'dev/checks/plugin/harness/superagent/isolated-inputs.json'
$selection=Get-Content -LiteralPath $selectionFile -Raw | ConvertFrom-Json
$sources=@(
    Get-ChildItem (Join-Path $root $selection.coreProduction) -Filter '*.kt'
    Get-ChildItem (Join-Path $root $selection.coreFixtures) -Filter '*.kt'
    foreach ($directory in $selection.directories) { Get-ChildItem (Join-Path $root $directory) -Filter '*.kt' }
    foreach ($source in $selection.production) { Get-Item (Join-Path $root $source) }
    Get-Item (Join-Path $root 'data/storage/src/sqlite/SqliteDatabase.kt')
    Get-Item (Join-Path $root 'runtime/api/src/Cancellation.kt')
    Get-Item (Join-Path $root 'data/src/testFixtures/kotlin/sqlite/SqliteContractCases.kt')
    Get-Item (Join-Path $root 'platform/android/src/app/AndroidSqliteDatabase.kt')
    Get-Item (Join-Path $PSScriptRoot 'SqliteContractInstrumentation.kt')
)
if (($sources | Group-Object Name | Where-Object Count -gt 1)) { throw 'Duplicate frozen names' }
$manifest=@()
Copy-Item -LiteralPath $selectionFile -Destination ($evidence+'/isolated-inputs.json')
$manifest+=@{path=$selectionFile;frozen=($evidence+'/isolated-inputs.json');sha256=(Get-FileHash -LiteralPath $selectionFile).Hash.ToLowerInvariant()}
foreach ($source in $sources) {
    $frozen=Join-Path ($evidence+'/source') $source.Name
    Copy-Item -LiteralPath $source.FullName -Destination $frozen
    $manifest+=@{path=$source.FullName;frozen=$frozen;sha256=(Get-FileHash -LiteralPath $frozen).Hash.ToLowerInvariant()}
}
$golden=Join-Path $root $selection.coreGolden
Copy-Item -LiteralPath $golden -Destination ($evidence+'/upstream-conformance.json')
$manifest+=@{path=$golden;frozen=($evidence+'/upstream-conformance.json');sha256=(Get-FileHash -LiteralPath $golden).Hash.ToLowerInvariant()}
$manifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath ($evidence+'/inputs.json')
$dependencies=@('kotlin-stdlib-2.0.21.jar','annotations-13.0.jar','junit-4.13.2.jar','hamcrest-core-1.3.jar') | ForEach-Object { Join-Path $DependencyDirectory $_ }
$compiler=(Get-ChildItem -LiteralPath $CompilerDirectory -Filter '*.jar').FullName -join ';'
$compileArgs=@('-Xmx768m','-cp',$compiler,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-jvm-target','17','-no-stdlib','-no-reflect',
    '-classpath',((@($AndroidJar)+$dependencies)-join ';'),'-d',($evidence+'/classes')) + @($manifest | Where-Object {$_.frozen.EndsWith('.kt')} | ForEach-Object frozen)
$compileArgs | ConvertTo-Json | Set-Content ($evidence+'/compile-command.json')
& $java @compileArgs *> ($evidence+'/compile.log')
if ($LASTEXITCODE -ne 0) { Get-Content ($evidence+'/compile.log'); exit $LASTEXITCODE }
& $jar --create --file ($evidence+'/classes.jar') -C ($evidence+'/classes') .
if ($LASTEXITCODE -ne 0) { throw 'Could not create the class input JAR' }
$d8Args=@('-Xmx768m','-cp',$D8Jar,'com.android.tools.r8.D8','--lib',$AndroidJar,'--min-api','26','--output',($evidence+'/dex'),($evidence+'/classes.jar'))+$dependencies
$d8Args | ConvertTo-Json | Set-Content ($evidence+'/d8-command.json')
& $java @d8Args *> ($evidence+'/d8.log')
if ($LASTEXITCODE -ne 0) { Get-Content ($evidence+'/d8.log'); exit $LASTEXITCODE }
$xml='<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="'+$Package+'" android:versionCode="1" android:versionName="isolated-sqlite-contract"><uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/><application android:debuggable="true" android:label="Reduction SQL contract"/><instrumentation android:name="com.mindtravel.reduction.sqlcontract.SqliteContractInstrumentation" android:targetPackage="'+$Package+'"/></manifest>'
[IO.File]::WriteAllText(($evidence+'/AndroidManifest.xml'),$xml,[Text.UTF8Encoding]::new($false))
& $Aapt2 link -I $AndroidJar --manifest ($evidence+'/AndroidManifest.xml') -o ($evidence+'/unsigned.apk') *> ($evidence+'/aapt.log')
if ($LASTEXITCODE -ne 0) { Get-Content ($evidence+'/aapt.log'); exit $LASTEXITCODE }
Add-Type -AssemblyName System.IO.Compression
$archive=[IO.Compression.ZipFile]::Open(($evidence+'/unsigned.apk'),[IO.Compression.ZipArchiveMode]::Update)
try {
    foreach ($dex in Get-ChildItem ($evidence+'/dex') -Filter '*.dex') {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,$dex.FullName,$dex.Name) | Out-Null
    }
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,($evidence+'/upstream-conformance.json'),'superagent/upstream-conformance.json') | Out-Null
    $entry=$archive.CreateEntry('assets/source-manifest.json')
    $writer=[IO.StreamWriter]::new($entry.Open(),[Text.UTF8Encoding]::new($false))
    try { $writer.Write((@{package=$Package;inputs=$manifest;expectedChecks=55}|ConvertTo-Json -Depth 7)) } finally { $writer.Dispose() }
} finally { $archive.Dispose() }
& $keytool -genkeypair -alias contract -keystore ($evidence+'/test.keystore') -storepass android -keypass android -dname 'CN=Reduction SQL Contract' -keyalg RSA -keysize 2048 -validity 30 *> ($evidence+'/keytool.log')
if ($LASTEXITCODE -ne 0) { throw 'Could not generate isolated test key' }
& $java -jar $ApkSignerJar sign --ks ($evidence+'/test.keystore') --ks-pass pass:android --key-pass pass:android --out ($evidence+'/contract.apk') ($evidence+'/unsigned.apk') *> ($evidence+'/sign.log')
if ($LASTEXITCODE -ne 0) { throw 'Test APK signing failed' }
& $java -jar $ApkSignerJar verify ($evidence+'/contract.apk') *> ($evidence+'/verify.log')
if ($LASTEXITCODE -ne 0) { throw 'Test APK signature verification failed' }
$stable=@($manifest | Where-Object {(Get-FileHash -LiteralPath $_.path).Hash.ToLowerInvariant() -ne $_.sha256 -or (Get-FileHash -LiteralPath $_.frozen).Hash.ToLowerInvariant() -ne $_.sha256}).Count -eq 0
if (!$stable) { throw 'Source changed while building the isolated test APK' }
@{package=$Package;apk=($evidence+'/contract.apk');sha256=(Get-FileHash -LiteralPath ($evidence+'/contract.apk')).Hash.ToLowerInvariant();inputsUnchanged=$stable;nativeTests='not-run';scope='standalone test APK, not the Reduction app'} |
    ConvertTo-Json | Tee-Object -FilePath ($evidence+'/build-result.json')
