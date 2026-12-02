param(
    [Parameter(Mandatory)][string]$JavaHome,
    [Parameter(Mandatory)][string]$CompilerDirectory,
    [Parameter(Mandatory)][string]$DependencyDirectory,
    [Parameter(Mandatory)][string]$SqliteJdbc,
    [Parameter(Mandatory)][string]$Slf4jApi,
    [Parameter(Mandatory)][string]$EvidenceDirectory
)
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../../../..'))
if (!(Test-Path -LiteralPath (Join-Path $root 'AGENTS.md'))) { throw 'Repository root not found' }
$evidence = [IO.Path]::GetFullPath($EvidenceDirectory)
if (Test-Path -LiteralPath $evidence) { throw 'Use a new evidence directory; previous runs are immutable' }
New-Item -ItemType Directory -Path ($evidence+'/source'),($evidence+'/classes'),($evidence+'/core-classes'),($evidence+'/dependencies') -Force | Out-Null
$java = Join-Path $JavaHome 'bin/java.exe'
$javac = Join-Path $JavaHome 'bin/javac.exe'
$selectionFile = Join-Path $PSScriptRoot 'isolated-inputs.json'
$selection = Get-Content -LiteralPath $selectionFile -Raw | ConvertFrom-Json
$coreSources = @(Get-ChildItem (Join-Path $root $selection.coreProduction) -Filter '*.kt')
$sources = @(
    $coreSources
    Get-ChildItem (Join-Path $root $selection.coreFixtures) -Filter '*.kt'
    Get-ChildItem (Join-Path $root $selection.coreTests) -Filter '*.kt'
    foreach ($directory in $selection.directories) { Get-ChildItem (Join-Path $root $directory) -Filter '*.kt' }
    foreach ($source in $selection.production) { Get-Item (Join-Path $root $source) }
    foreach ($source in $selection.tests) { Get-Item (Join-Path $root ('tests/plugin/harness/superagent/runtime/test/superagent/'+$source)) }
    foreach ($source in $selection.adapterTests) { Get-Item (Join-Path $root $source) }
    Get-ChildItem (Join-Path $root 'data/src/storage/sqlite') -Filter '*.kt'
    Get-ChildItem (Join-Path $root 'data/test/sqlite') -Filter '*.kt'
    Get-Item (Join-Path $root 'data/test/JdbcSqliteInterfaceTest.kt')
    Get-Item (Join-Path $root 'data/src/storage/RunLedgerDatabase.kt')
    Get-Item (Join-Path $root 'data/src/storage/JdbcLedger.kt')
    Get-Item (Join-Path $root 'runtime/api/src/Cancellation.kt')
)
if (($sources | Group-Object Name | Where-Object Count -gt 1)) { throw 'Duplicate frozen source filenames' }
$manifest = @()
Copy-Item -LiteralPath $selectionFile -Destination ($evidence+'/isolated-inputs.json')
$manifest += @{kind='selection';path=$selectionFile;frozen=($evidence+'/isolated-inputs.json');sha256=(Get-FileHash -LiteralPath $selectionFile).Hash.ToLowerInvariant()}
foreach ($source in $sources) {
    $frozen = Join-Path ($evidence+'/source') $source.Name
    Copy-Item -LiteralPath $source.FullName -Destination $frozen
    $manifest += @{kind='source';phase=$(if ($source.FullName -in $coreSources.FullName) {'core'} else {'suite'});path=$source.FullName;frozen=$frozen;sha256=(Get-FileHash -LiteralPath $frozen).Hash.ToLowerInvariant()}
}
$jars = @('kotlin-stdlib-2.0.21.jar','annotations-13.0.jar','junit-4.13.2.jar','hamcrest-core-1.3.jar','json-20240303.jar') |
    ForEach-Object { Join-Path $DependencyDirectory $_ }
$jars += @($SqliteJdbc,$Slf4jApi)
foreach ($jar in $jars) {
    $source = Get-Item -LiteralPath $jar
    $frozen = Join-Path ($evidence+'/dependencies') $source.Name
    Copy-Item -LiteralPath $source.FullName -Destination $frozen
    $manifest += @{kind='dependency';path=$source.FullName;frozen=$frozen;sha256=(Get-FileHash -LiteralPath $frozen).Hash.ToLowerInvariant()}
}
$compiler = @(Get-ChildItem -LiteralPath $CompilerDirectory -Filter '*.jar')
foreach ($jar in $compiler) {
    $manifest += @{kind='compiler';path=$jar.FullName;frozen=$jar.FullName;sha256=(Get-FileHash -LiteralPath $jar.FullName).Hash.ToLowerInvariant()}
}
New-Item -ItemType Directory -Path ($evidence+'/classes/superagent') -Force | Out-Null
foreach ($name in @('upstream-conformance.json','policy-conformance.json')) {
    $resource = if ($name -eq 'upstream-conformance.json') { Join-Path $root $selection.coreGolden } else { Join-Path $root ('tests/plugin/harness/superagent/runtime/resources/superagent/'+$name) }
    $frozenResource = $evidence+'/classes/superagent/'+$name
    Copy-Item -LiteralPath $resource -Destination $frozenResource
    $manifest += @{kind='resource';path=$resource;frozen=$frozenResource;sha256=(Get-FileHash -LiteralPath $frozenResource).Hash.ToLowerInvariant()}
}
$runner = Join-Path $PSScriptRoot 'CoreJUnitRunner.java'
$frozenRunner = $evidence+'/source/CoreJUnitRunner.java'
Copy-Item -LiteralPath $runner -Destination $frozenRunner
$manifest += @{kind='runner';path=$runner;frozen=$frozenRunner;sha256=(Get-FileHash -LiteralPath $frozenRunner).Hash.ToLowerInvariant()}
$manifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath ($evidence+'/inputs.json')
$sourceArguments = @($manifest | Where-Object kind -eq 'source' | ForEach-Object frozen)
foreach ($entry in $manifest) {
    if ((Get-FileHash -LiteralPath $entry.frozen).Hash.ToLowerInvariant() -ne $entry.sha256) { throw 'Frozen input changed before compilation' }
}
$classpath = @($manifest | Where-Object kind -eq 'dependency' | ForEach-Object frozen) -join ';'
$coreDependencyNames = @('kotlin-stdlib-2.0.21.jar','annotations-13.0.jar','json-20240303.jar')
$coreClasspath = @($manifest | Where-Object { $_.kind -eq 'dependency' -and [IO.Path]::GetFileName($_.frozen) -in $coreDependencyNames } | ForEach-Object frozen) -join ';'
$coreArguments = @('-Xmx768m','-cp',($compiler.FullName -join ';'),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
    '-module-name','superagent-core','-jvm-target','17','-no-stdlib','-no-reflect','-classpath',$coreClasspath,'-d',($evidence+'/core-classes')) +
    @($manifest | Where-Object { $_.kind -eq 'source' -and $_.phase -eq 'core' } | ForEach-Object frozen)
$coreArguments | ConvertTo-Json | Set-Content -LiteralPath ($evidence+'/core-compile-command.json')
& $java @coreArguments *> ($evidence+'/core-compile.log')
$coreCompileExit = $LASTEXITCODE
$compileExit = $coreCompileExit
if ($coreCompileExit -eq 0) {
    $compileArguments = @('-Xmx768m','-cp',($compiler.FullName -join ';'),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-module-name','superagent-app-contract','-jvm-target','17','-no-stdlib','-no-reflect','-classpath',($evidence+'/core-classes;'+$classpath),'-d',($evidence+'/classes')) +
        @($manifest | Where-Object { $_.kind -eq 'source' -and $_.phase -eq 'suite' } | ForEach-Object frozen)
    $compileArguments | ConvertTo-Json | Set-Content -LiteralPath ($evidence+'/compile-command.json')
    & $java @compileArguments *> ($evidence+'/compile.log')
    $compileExit = $LASTEXITCODE
}
$runnerExit = $null
$testExit = $null
if ($compileExit -eq 0) {
    $testClasspath = $evidence+'/classes;'+$evidence+'/core-classes;'+$classpath
    $runnerArguments = @('-cp',$testClasspath,'-d',($evidence+'/classes'),$frozenRunner)
    $runnerArguments | ConvertTo-Json | Set-Content -LiteralPath ($evidence+'/runner-command.json')
    & $javac @runnerArguments *> ($evidence+'/runner.log')
    $runnerExit = $LASTEXITCODE
    if ($runnerExit -eq 0) {
        $testArguments = @(('-DsqliteContractEvidence='+$evidence+'/sqlite-traces'),('-DsessionContractEvidence='+$evidence+'/session-traces'),('-DassistantIngressEvidence='+$evidence+'/assistant-traces'),'-cp',$testClasspath,'CoreJUnitRunner',($evidence+'/junit.json'),($evidence+'/classes'),($evidence+'/core-classes'),'189',
            'com.mindtravel.reduction.plugin.harness.superagent.core.SuperAgentDomainTest',
            'com.mindtravel.reduction.plugin.harness.superagent.core.SuperAgentCoreConformanceTest',
            'com.mindtravel.reduction.plugin.harness.superagent.core.SuperAgentCoreEdgesTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentPersistentConformanceTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentStoreTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentEffectsTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentOutboxTest',
            'com.mindtravel.reduction.plugin.harness.superagent.runtime.SuperAgentHealthTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentStoreReadTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentPassesTest',
            'com.mindtravel.reduction.plugin.harness.superagent.runtime.SuperAgentWorkerSlotsTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentSessionInboxTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentAssessorTest',
            'com.mindtravel.reduction.plugin.harness.superagent.runtime.SuperAgentPolicyTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentAssistantIngressTest',
            'com.mindtravel.reduction.checks.superagentruntime.SuperAgentStoreSettingsTest',
            'com.mindtravel.reduction.data.JdbcSqliteInterfaceTest')
        $testArguments | ConvertTo-Json | Set-Content -LiteralPath ($evidence+'/run-command.json')
        & $java @testArguments *> ($evidence+'/junit.log')
        $testExit = $LASTEXITCODE
    }
}
$unchanged = @($manifest | Where-Object {
    (Get-FileHash -LiteralPath $_.path).Hash.ToLowerInvariant() -ne $_.sha256 -or
    (Get-FileHash -LiteralPath $_.frozen).Hash.ToLowerInvariant() -ne $_.sha256
}).Count -eq 0
$result = @{coreCompileExit=$coreCompileExit;compileExit=$compileExit;runnerExit=$runnerExit;testExit=$testExit;inputsUnchanged=$unchanged;
    compilerSourceArguments=$sourceArguments;scope='isolated actual Kotlin/JDBC; Android and host integration not included'}
$result | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath ($evidence+'/result.json')
Get-Content -LiteralPath ($evidence+'/core-compile.log')
if (Test-Path -LiteralPath ($evidence+'/compile.log')) { Get-Content -LiteralPath ($evidence+'/compile.log') }
if ($null -ne $runnerExit -and $runnerExit -ne 0) { Get-Content -LiteralPath ($evidence+'/runner.log') }
if ($null -ne $testExit) { Get-Content -LiteralPath ($evidence+'/junit.log') }
if ($compileExit -ne 0 -or $runnerExit -ne 0 -or $testExit -ne 0 -or !$unchanged) { exit 1 }
Write-Output "PASS native Kotlin/JDBC contract; evidence=$evidence"
