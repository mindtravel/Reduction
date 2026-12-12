[CmdletBinding()]
param([string]$PlatformRoot)
# What the installer decides before it changes anything: which recovery journals it accepts,
# which damaged snapshots and checkpoints it refuses, and which occupied port it will not
# adopt. A few small files stand in for a bundle and a journal, the function bodies are read
# out of install-package.ps1 without running its top-level, and the process table is stubbed.
# No installer, backend, JVM, port or scheduled task is involved.
$ErrorActionPreference='Stop'
if(!$PlatformRoot){$PlatformRoot=Join-Path $PSScriptRoot '../../../../platform/windows'}
$PlatformRoot=(Get-Item -LiteralPath $PlatformRoot).FullName
$encoding=[Text.UTF8Encoding]::new($false)
$root=[IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-activation-'+[guid]::NewGuid().ToString('N')))).FullName
$passed=0
function Pass([string]$Edge,[string]$Text){$script:passed++;Write-Output "PASS $Edge $Text"}
function Expect-Failure([string]$Edge,[scriptblock]$Action,[string]$Pattern,[string]$Text){
    $message=$null
    try{& $Action|Out-Null}catch{$message=[string]$_.Exception.Message}
    if($null -eq $message){throw "$Edge expected a failure: $Text"}
    if($message -notmatch $Pattern){throw "$Edge failed for another reason: $message"}
    Pass $Edge $Text
}
function Sha([string]$Path){(Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()}
function Write-File([string]$Path,[string]$Text){
    [IO.Directory]::CreateDirectory((Split-Path -Parent $Path))|Out-Null
    [IO.File]::WriteAllText($Path,$Text,$encoding)
}
# The installer dot-sources these at its top; the fixture needs the same helpers.
. (Join-Path $PlatformRoot 'windows-release.ps1')
. (Join-Path $PlatformRoot 'windows-installation.ps1')
# Defining the function ASTs is enough: install-package.ps1's parameter block, dot-sources,
# lock and Install-ReductionPackage call are deliberately not evaluated.
$tokens=$null;$errors=$null
$ast=[System.Management.Automation.Language.Parser]::ParseFile((Join-Path $PlatformRoot 'install-package.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw ('Could not parse install-package.ps1: '+$errors[0].Message)}
foreach($definition in $ast.FindAll({param($node) $node -is [System.Management.Automation.Language.FunctionDefinitionAst]},$true)){
    . ([scriptblock]::Create($definition.Extent.Text))
}
try {
    $install=Join-Path $root 'install'
    $recovery=Join-Path $install '.activation-recovery'
    $launcher=Join-Path $install 'start-windows.ps1'
    $petPath=Join-Path $install 'ReductionPet.exe'
    $InstallDir=$install
    $fixtureHome=Join-Path $root 'home'
    [IO.Directory]::CreateDirectory($fixtureHome)|Out-Null

    # A bundle is only what Read-ReleaseManifest verifies: a manifest, its release id and the
    # two files the manifest names. jar and java.exe need not exist for a path decision.
    $releaseId='1.2.3-'+[guid]::NewGuid().ToString('N')
    $bundle=Join-Path $install ('bundles/'+$releaseId)
    Write-File (Join-Path $bundle 'lib/desktop.jar') 'jar bytes'
    Write-File (Join-Path $bundle 'shell/ReductionPet.exe') 'pet bytes'
    Write-File (Join-Path $bundle 'release-id.txt') $releaseId
    $manifest=[ordered]@{
        schema=2; channel='stable'; personalLibraryRecovery=1; publicRelayRecovery=1
        releaseId=$releaseId; sourceVersion=('a'*64)
        files=[ordered]@{
            'lib/desktop.jar'=(Sha (Join-Path $bundle 'lib/desktop.jar'))
            'shell/ReductionPet.exe'=(Sha (Join-Path $bundle 'shell/ReductionPet.exe'))
            'release-id.txt'=(Sha (Join-Path $bundle 'release-id.txt'))
        }
    }
    Write-File (Join-Path $bundle 'release-manifest.json') ($manifest|ConvertTo-Json -Depth 6)
    $identity=Read-ReleaseManifest $bundle -VerifyFiles
    $previousReceipt=[ordered]@{Java=(Join-Path $bundle 'java\bin\java.exe');Library=(Join-Path $bundle 'lib');DataHome=$fixtureHome;BackendPort=1234}

    function New-Journal([string]$Bundle=$bundle){
        $names=@($WindowsActivationFiles)
        $files=[ordered]@{};$after=[ordered]@{}
        foreach($name in $names){
            $path=Join-Path $recovery $name
            $content=if($name -eq 'installation.json'){($previousReceipt|ConvertTo-Json -Compress)}else{'before:'+$name}
            Write-File $path $content
            $files[$name]=Sha $path
            $after[$name]=('0'*64)
        }
        [ordered]@{
            format=2; installDir=$InstallDir
            candidate=[ordered]@{Java=(Join-Path $Bundle 'java\bin\java.exe');Library=(Join-Path $Bundle 'lib');DataHome=$fixtureHome;BackendPort=1234;identity=$identity}
            files=$files; after=$after; shortcuts=@(); previousPids=@(); backendRunning=$false; petRunning=$false
        }
    }
    function Reset-Fixture {
        if(Test-Path -LiteralPath $recovery){Remove-Item -LiteralPath $recovery -Recurse -Force}
        [IO.Directory]::CreateDirectory($recovery)|Out-Null
        if(Test-Path -LiteralPath (Join-Path $install 'bundles/not-a-release')){Remove-Item -LiteralPath (Join-Path $install 'bundles/not-a-release') -Recurse -Force}
    }
    function Save-Journal($Journal){
        Write-File (Join-Path $recovery 'transaction.json') ($Journal|ConvertTo-Json -Depth 8)
    }

    # The process table is never consulted by these decisions; an empty one keeps a live pet,
    # backend or listener on the test machine out of the result.
    function Get-CimInstance {
        [CmdletBinding()]
        param([Parameter(Position=0)][string]$ClassName,[string]$Filter)
        @()
    }

    # AD01: a journal left by the earlier installer cannot be recovered by this package.
    Reset-Fixture
    Save-Journal ([ordered]@{format=1})
    Expect-Failure 'AD01' {Restore-Activation} 'unfinished activation' 'format 1 asks for the original package instead of guessing'

    # AD02: only format 2 is understood.
    Reset-Fixture
    $journal=New-Journal;$journal.format=3;Save-Journal $journal
    Expect-Failure 'AD02' {Restore-Activation} 'Invalid activation recovery transaction' 'an unknown journal format is refused'

    # AD03: a journal for another installation directory is refused.
    Reset-Fixture
    $journal=New-Journal;$journal.installDir=$install+'-elsewhere';Save-Journal $journal
    Expect-Failure 'AD03' {Restore-Activation} 'Invalid activation recovery transaction' 'a journal naming another installation is refused'

    # AD04: the trailing separator is normalized, so a matching directory is still accepted.
    Reset-Fixture
    $journal=New-Journal;$journal.installDir=$install+'\';$journal.files.'Reduction.vbs'=('b'*64);Save-Journal $journal
    Expect-Failure 'AD04' {Restore-Activation} 'snapshot differs' 'a trailing separator does not reject the matching installation'

    # AD05: the journal must name a complete candidate.
    Reset-Fixture
    $journal=New-Journal;$journal.candidate.Remove('Library');Save-Journal $journal
    Expect-Failure 'AD05' {Restore-Activation} 'Invalid activation recovery transaction' 'a candidate without its library is refused'

    # AD06: the restart decisions must be real booleans.
    Reset-Fixture
    $journal=New-Journal;$journal.backendRunning='yes';Save-Journal $journal
    Expect-Failure 'AD06' {Restore-Activation} 'Invalid activation recovery transaction' 'a non-boolean backendRunning is refused'

    # AD07: the journal must describe exactly the activation file set.
    Reset-Fixture
    $journal=New-Journal;$journal.files.Remove('Reduction.vbs');Save-Journal $journal
    Expect-Failure 'AD07' {Restore-Activation} 'Invalid activation recovery transaction' 'a journal missing an activation file is refused'

    # AD08: the candidate bundle must live under this installation's bundles directory.
    Reset-Fixture
    $journal=New-Journal;$journal.candidate.Library=(Join-Path $root 'outside/lib');Save-Journal $journal
    Expect-Failure 'AD08' {Restore-Activation} 'outside its recorded installation' 'a bundle outside install\bundles is refused'

    # AD09: the bundle directory must carry a release identity.
    Reset-Fixture
    $stray=Join-Path $install 'bundles/not-a-release'
    [IO.Directory]::CreateDirectory((Join-Path $stray 'lib'))|Out-Null
    $journal=New-Journal;$journal.candidate.Library=(Join-Path $stray 'lib');Save-Journal $journal
    Expect-Failure 'AD09' {Restore-Activation} 'outside its recorded installation' 'a bundle directory that is not a release id is refused'

    # AD10: a snapshot whose bytes differ from the journal is never restored.
    Reset-Fixture
    $journal=New-Journal;$journal.files.'Reduction.vbs'=('b'*64);Save-Journal $journal
    Expect-Failure 'AD10' {Restore-Activation} 'snapshot differs at Reduction.vbs' 'a damaged activation snapshot is refused by name'

    # AD11: neither the previous nor the staged bytes may be replaced by a third version.
    Reset-Fixture
    $journal=New-Journal;Save-Journal $journal
    foreach($name in $WindowsActivationFiles){
        $path=Join-Path $install $name
        $content=if($name -eq 'installation.json'){($previousReceipt|ConvertTo-Json -Compress)}else{'before:'+$name}
        Write-File $path $content
    }
    Write-File (Join-Path $install 'Reduction.vbs') 'neither before nor after'
    Expect-Failure 'AD11' {Restore-Activation} 'Installed file changed during activation: Reduction.vbs' 'a file changed to a third version during activation is refused'

    # AD12: the personal library checkpoint named by the journal must still hash to itself.
    Reset-Fixture
    $journal=New-Journal;$journal.libraryCheckpoint=('c'*64);Save-Journal $journal
    foreach($name in $WindowsActivationFiles){
        $content=if($name -eq 'installation.json'){($previousReceipt|ConvertTo-Json -Compress)}else{'before:'+$name}
        Write-File (Join-Path $install $name) $content
    }
    Write-File (Join-Path $recovery 'personal-library.json') 'damaged checkpoint'
    Expect-Failure 'AD12' {Restore-Activation} 'personal library recovery receipt changed' 'a damaged personal library checkpoint is refused'

    # AD13: the settings conversion checkpoint gets the same treatment.
    Reset-Fixture
    $journal=New-Journal;$journal.settingsCheckpoint=('d'*64);Save-Journal $journal
    foreach($name in $WindowsActivationFiles){
        $content=if($name -eq 'installation.json'){($previousReceipt|ConvertTo-Json -Compress)}else{'before:'+$name}
        Write-File (Join-Path $install $name) $content
    }
    Write-File (Join-Path $recovery 'settings-conversion.json') 'damaged checkpoint'
    Expect-Failure 'AD13' {Restore-Activation} 'settings conversion receipt changed' 'a damaged settings conversion checkpoint is refused'

    # AD14: when the active receipt already matches the staged one, recovery retires the
    # journal instead of restoring anything, and clears only a valid retired directory name.
    Reset-Fixture
    $journal=New-Journal;$journal.after.'installation.json'=$journal.files.'installation.json';Save-Journal $journal
    $receipt=Join-Path $install 'installation.json'
    Write-File $receipt ($previousReceipt|ConvertTo-Json -Compress)
    $before=Sha $receipt
    Restore-Activation
    if(Test-Path -LiteralPath $recovery){throw 'AD14 a committed recovery journal was not retired.'}
    if((Sha $receipt) -cne $before){throw 'AD14 a committed receipt was rewritten.'}
    Pass 'AD14' 'an already committed receipt retires the journal without touching the active receipt'

    # AD15: a port owned by something that is not this installation's backend is refused
    # before any program is started. The listener and backend queries are stubbed.
    $portInstall=Join-Path $root 'port-install'
    $portBundle=Join-Path $portInstall ('bundles/'+$releaseId)
    $portJava=Join-Path $portBundle 'java\bin\java.exe'
    Write-File $portJava 'not a program'
    [IO.Directory]::CreateDirectory((Join-Path $portBundle 'lib'))|Out-Null
    . (Join-Path $PlatformRoot 'start-windows.ps1')
    function Assert-InstalledFiles { param([string]$InstallDir,$Runtime) }
    function Get-ActivationBackends { param($Runtime) @() }
    function Get-NetTCPConnection {
        [CmdletBinding()]
        param([string]$State,[int]$LocalPort,[string]$LocalAddress)
        [pscustomobject]@{LocalAddress='127.0.0.1';LocalPort=$LocalPort;OwningProcess=4242}
    }
    $config=[pscustomobject]@{BackendPort=1234;Package=[pscustomobject]@{releaseId=$releaseId};Java=$portJava;Library=(Join-Path $portBundle 'lib');DataHome=$fixtureHome}
    Expect-Failure 'AD15' {Start-InstalledReduction $portInstall $config $false $true $false $false} 'different backend' 'an occupied port owned by another program is refused as a different backend'

    Write-Output "PASS activation decisions AD01-AD15 ($passed assertions) without an installer, backend, JVM, port or scheduled task"
} finally {
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}
