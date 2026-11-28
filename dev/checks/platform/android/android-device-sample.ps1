<#
.SYNOPSIS
Replaces an existing Android app over USB and verifies cold and background-return samples.
.DESCRIPTION
Uses Android SDK aapt/aapt2, apksigner.jar and Java. The default operation replaces an
existing package. AllowFreshInstall also permits a missing package. SampleOnly verifies
the exact installed APK and skips installation. Writes structured evidence in a new run directory.
.EXAMPLE
Some Windows WinUSB devices only appear with ADB_LIBUSB=1. Use an unused port so the
diagnostic does not alter an existing server:
    $env:ADB_LIBUSB = '1'
    & $adbExe -P $testPort start-server
    & $adbExe -P $testPort devices -l
Pass this port to the script. If the device shows unauthorized, approve USB debugging on it.
#>
[CmdletBinding()]
param(
    [string]$AdbPath = 'adb.exe',
    [ValidateRange(1,65535)][int]$AdbPort = 5037,
    [string]$Serial,
    [Parameter(Mandatory)][string]$ApkPath,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ApkSha256,
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$')][string]$PackageName,
    [ValidatePattern('^\.?[A-Za-z_$][A-Za-z0-9_.$]*$')][string]$ActivityName,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$JavaPath = 'java.exe',
    [string]$NodePath = 'node.exe',
    [Parameter(Mandatory)][string]$ApkSignerJar,
    [string]$AaptPath = 'aapt2.exe',
    [ValidatePattern('^/[^\r\n]+$')][string]$AaptWslPath,
    [switch]$AllowFreshInstall,
    [switch]$SampleOnly,
    [ValidateRange(5,60)][int]$LaunchTimeoutSeconds = 25
)
$ErrorActionPreference = 'Stop'
$apkDigest = $ApkSha256.ToLowerInvariant()
$activity = if ($ActivityName -and $ActivityName.StartsWith('.')) { $PackageName + $ActivityName } else { $ActivityName }
$component = $null
$acceptedActivities = @()
$outputRoot = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($OutputDirectory)).FullName
$run = [IO.Directory]::CreateDirectory((Join-Path $outputRoot ('android-device-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0,8)))).FullName
$receiptPath = Join-Path $run 'evidence.json'
$voiceGuardState = Join-Path $run 'voice-guard.json'
$receipt = [ordered]@{
    schema=1; status='running'; startedAt=(Get-Date -Format o)
    target=[ordered]@{package=$PackageName;activity=$activity;apkSha256=$apkDigest}
    preflight=[ordered]@{};install=[ordered]@{};samples=[ordered]@{}
    crashes=[ordered]@{status='not-run';events=@()}
}
$script:device = $null
$stage = 'preflight'
$scratchPath = $null
$copiedBase = $null
$deviceEpoch = 0L
$voiceOwned = $false
$utf8 = [Text.UTF8Encoding]::new($false)

function Save-Evidence {
    $next = "$receiptPath.next"
    [IO.File]::WriteAllText($next, ($receipt | ConvertTo-Json -Depth 14) + [Environment]::NewLine, $utf8)
    if ([IO.File]::Exists($receiptPath)) {
        $backup = "$receiptPath.previous"
        [IO.File]::Replace($next,$receiptPath,$backup)
        [IO.File]::Delete($backup)
    }
    else { [IO.File]::Move($next,$receiptPath) }
}
function Check([bool]$Condition,[string]$Explanation) {
    if (!$Condition) { throw $Explanation }
}
function Native-Argument([string]$Value) {
    # Windows joins arguments as a single command line. Quote inner quotes and trailing slashes.
    '"' + [regex]::Replace([regex]::Replace($Value, '(\\*)"', '$1$1\"'), '(\\+)$', '$1$1') + '"'
}
function Run-Native([string]$Executable,[string[]]$Arguments,[int]$Seconds,[switch]$Utf8Output) {
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $Executable
    $startInfo.Arguments = (($Arguments | ForEach-Object { Native-Argument $_ }) -join ' ')
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    if ($Utf8Output) {
        # adb exec-out streams the UTF-8 XML bytes. A Windows console code page is not part of that transport.
        $startInfo.StandardOutputEncoding = [Text.UTF8Encoding]::new($false,$true)
    }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        Check ($process.Start()) 'Could not start the required tool.'
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $until = [DateTime]::UtcNow.AddSeconds($Seconds)
        while (!$process.WaitForExit(250)) {
            if ([DateTime]::UtcNow -ge $until) {
                try { $process.Kill() } catch {}
                throw 'A tool timed out. Check the target state before retrying an installation.'
            }
        }
        [pscustomobject]@{exit=$process.ExitCode;text=$stdout.GetAwaiter().GetResult();error=$stderr.GetAwaiter().GetResult()}
    } finally { $process.Dispose() }
}
function Run-Adb([string[]]$Arguments,[int]$Seconds = 12,[switch]$HostOnly,[switch]$Utf8Output) {
    $routing = @('-P',[string]$AdbPort)
    if (!$HostOnly) {
        Check ($null -ne $script:device) 'No USB device has been selected.'
        if ($script:device.transport) { $routing += @('-t',$script:device.transport) }
        else { $routing += @('-s',$script:device.serial) }
    }
    Run-Native $adbExe ($routing + $Arguments) $Seconds -Utf8Output:$Utf8Output
}
function Read-Adb([string[]]$Arguments) {
    $reply = Run-Adb $Arguments
    Check ($reply.exit -eq 0) ('ADB command failed at ' + $Arguments[0] + '.')
    $reply.text
}
function Invoke-VoiceGuard([string]$Phase) {
    $arguments = @((Join-Path $PSScriptRoot 'android-voice-guard.mjs'),$Phase,'--adb',$adbExe,
        '--port',[string]$AdbPort,'--serial',$script:device.serial,'--package',$PackageName,'--state',$voiceGuardState)
    if ($Phase -eq 'after') { $arguments += '--cleanup-owned' }
    $command = Run-Native $nodeExe $arguments 30
    Check ([IO.File]::Exists($voiceGuardState)) 'The Android voice guard did not create a receipt.'
    $state = [IO.File]::ReadAllText($voiceGuardState) | ConvertFrom-Json
    $section = if ($Phase -eq 'before') { $state.before } else { @($state.cleanupAttempts)[-1] }
    [pscustomobject]@{exit=$command.exit;status=$section.status;user=$state.before.samples[0].user;error=$section.error}
}
function Invoke-Aapt([string]$Path,[string]$Mode) {
    $apkArgument = $Path
    $prefix = @()
    if ($AaptWslPath) {
        $mapped = Run-Native $aaptExe @('--exec','wslpath','-a',$Path) 10
        # Some Windows WSL launchers send a wide-character startup notice before stdout.
        $pathLines = @((($mapped.text -replace [char]0,'') -split '\r?\n') | Where-Object { $_ -match '^/' })
        Check ($mapped.exit -eq 0 -and $pathLines.Count -eq 1) 'The APK path could not be mapped into WSL.'
        $apkArgument = $pathLines[0]
        $prefix = @('--exec',$AaptWslPath)
    }
    $toolName = if ($AaptWslPath) { [IO.Path]::GetFileNameWithoutExtension($AaptWslPath) } else { [IO.Path]::GetFileNameWithoutExtension($aaptExe) }
    $arguments = if ($Mode -eq 'badging') { @('dump','badging',$apkArgument) }
        elseif ($toolName -ieq 'aapt') { @('dump','xmltree',$apkArgument,'AndroidManifest.xml') }
        else { @('dump','xmltree','--file','AndroidManifest.xml',$apkArgument) }
    $dump = Run-Native $aaptExe ($prefix+$arguments) 25
    Check ($dump.exit -eq 0) 'Android SDK aapt could not inspect the APK.'
    $dump.text -replace [char]0,''
}
function Activity-Class([string]$Name) {
    if ($Name.StartsWith('.')) { return $PackageName + $Name }
    if ($Name -notlike '*.*') { return "$PackageName.$Name" }
    $Name
}
function Apk-Activities([string]$Path) {
    $tree = Invoke-Aapt $Path 'xmltree'
    $activities = [Collections.Generic.List[object]]::new()
    $node = $null
    foreach ($line in ($tree -split '\r?\n')) {
        if ($line -match '^\s*E:\s+([^\s(]+)') {
            $kind = $Matches[1]
            $node = $null
            if ($kind -in @('activity','activity-alias')) {
                $node = [ordered]@{kind=$kind;name=$null;target=$null}
                $activities.Add($node)
            }
            continue
        }
        if (!$node) { continue }
        $value = [regex]::Match($line, '^\s*A:\s+(?:android|http://schemas\.android\.com/apk/res/android):(name|targetActivity)(?:\([^)]*\))?\s*=\s*"([^"]+)"')
        if ($value.Success) {
            $class = Activity-Class $value.Groups[2].Value
            if ($value.Groups[1].Value -eq 'name') { $node.name = $class }
            else { $node.target = $class }
        }
    }
    $activities | Where-Object name
}
function Apk-Metadata([string]$Path) {
    $badging = Invoke-Aapt $Path 'badging'
    $id = [regex]::Match($badging,"(?m)^package: name='([^'\r\n]+)'\s+versionCode='(\d+)'\s+versionName='([^'\r\n]*)'")
    Check $id.Success 'APK package and version code were not reported by aapt.'
    $launchers = @([regex]::Matches($badging,"(?m)^launchable-activity: name='([^'\r\n]+)'") | ForEach-Object {$_.Groups[1].Value})
    [ordered]@{package=$id.Groups[1].Value;versionCode=[long]$id.Groups[2].Value;versionName=$id.Groups[3].Value;launchers=$launchers}
}
function Approved-Entry([string]$Name,$ManifestActivities,$Launchers) {
    $matching = @($ManifestActivities | Where-Object name -CEQ $Name)
    Check ($matching.Count -eq 1) 'The activity is not uniquely declared in the supplied Android manifest.'
    $entry = $matching[0]
    if ($entry.kind -eq 'activity-alias') {
        $target = @($ManifestActivities | Where-Object {$_.kind -eq 'activity' -and $_.name -ceq $entry.target})
        Check ($target.Count -eq 1) 'The alias target is not a unique activity in the APK.'
        return $entry
    }
    Check ($Launchers -ccontains $Name -or @($ManifestActivities | Where-Object target -CEQ $Name).Count) 'The real activity is neither a declared launcher nor a launcher alias target.'
    $entry
}
function Current-Launcher([int]$User) {
    $raw = Read-Adb @('shell','cmd','package','resolve-activity','--brief','--user',[string]$User,'-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER','-p',$PackageName)
    $found = [regex]::Match($raw, ('(?m)^\s*' + [regex]::Escape($PackageName) + '/([A-Za-z0-9_.$]+)\s*$'))
    Check $found.Success 'Android did not resolve a launcher component for the target package and user.'
    Activity-Class $found.Groups[1].Value
}

function Apk-Certificates([string]$Path) {
    $check = Run-Native $javaExe @('-jar',$signerPath,'verify','--print-certs',$Path) 45
    Check ($check.exit -eq 0) 'APK signature verification failed.'
    $certs = @([regex]::Matches($check.text,'(?im)^Signer #\d+ certificate SHA-256 digest:\s*([a-f0-9]{64})\s*$') |
        ForEach-Object { $_.Groups[1].Value.ToLowerInvariant() } | Sort-Object -Unique)
    Check ($certs.Count -gt 0) 'apksigner reported no signing certificate.'
    $certs
}
function Connected-Usb {
    $listing = Run-Adb @('devices','-l') -HostOnly
    Check ($listing.exit -eq 0 -and $listing.text -match '(?m)^List of devices attached') 'ADB device enumeration failed.'
    $rows = @([regex]::Matches($listing.text,'(?m)^(\S+)[\t ]+(device|offline|unauthorized|recovery|sideload|bootloader)(?:[ \t]+([^\r\n]*))?\r?$') |
        ForEach-Object {
            $details = $_.Groups[3].Value
            $transport = [regex]::Match($details,'(?:^|\s)transport_id:(\d+)').Groups[1].Value
            [pscustomobject]@{serial=$_.Groups[1].Value;state=$_.Groups[2].Value;usb=($details -match '(?:^|\s)usb:\S+');transport=$transport}
        })
    if ($Serial) {
        $selected = @($rows | Where-Object serial -CEQ $Serial)
    } else {
        Check (@($rows | Where-Object usb).Count -le 1) 'Multiple USB transports are visible. Specify the intended physical serial.'
        $usb = Run-Adb @('-d','get-serialno') -HostOnly
        if ($usb.exit -ne 0 -or $usb.text.Trim() -in @('','unknown')) {
            if ($rows | Where-Object {$_.usb -and $_.state -eq 'unauthorized'}) {
                throw 'The USB device is unauthorized. Unlock it and approve USB debugging before retrying.'
            }
            throw 'ADB did not select an authorized USB transport. On Windows see Get-Help -Examples for the isolated WinUSB diagnostic.'
        }
        $selected = @($rows | Where-Object serial -CEQ $usb.text.Trim())
    }
    Check ($selected.Count -eq 1 -and $selected[0].state -eq 'device') 'Target device is absent, ambiguous, unauthorized or offline.'
    $deviceRow = $selected[0]
    Check ($deviceRow.serial -notmatch '^(emulator-|\S+:)|\._adb|^adb-.*-tls') 'Emulators and wireless ADB transports are excluded.'
    if (!$deviceRow.usb -and $Serial) {
        $usb = Run-Adb @('-d','get-serialno') -HostOnly
        Check ($usb.exit -eq 0 -and $usb.text.Trim() -ceq $deviceRow.serial) 'The given serial could not be proved to be a physical USB transport.'
    }
    $deviceRow
}
function Android-User {
    $value = (Read-Adb @('shell','am','get-current-user')).Trim()
    Check ($value -match '^\d+$') 'The active Android user could not be determined.'
    [int]$value
}
function Installed([int]$User,[switch]$AllowMissing) {
    $paths = Run-Adb @('shell','pm','path','--user',[string]$User,$PackageName)
    $dump = Read-Adb @('shell','dumpsys','package',$PackageName)
    $reported = $dump -match ('(?m)^\s*Package \['+[regex]::Escape($PackageName)+'\]')
    if ($AllowMissing -and !$reported -and $paths.exit -in @(0,1) -and !$paths.text.Trim() -and !$paths.error.Trim()) { return $null }
    $base = @([regex]::Matches($paths.text,'(?m)^package:(/[A-Za-z0-9_./~=-]+/base\.apk)\r?$') | ForEach-Object { $_.Groups[1].Value })
    Check ($paths.exit -eq 0 -and $base.Count -eq 1 -and $reported) 'The target is not installed for this Android user, or its base APK could not be isolated.'
    $otherUsers = @([regex]::Matches($dump,'(?m)^\s*User (\d+):[^\r\n]*\binstalled=true\b') |
        Where-Object {[int]$_.Groups[1].Value -ne $User})
    if (!$SampleOnly) { Check (!$otherUsers.Count) 'The same package belongs to another Android user too. No shared APK was replaced.' }
    $version = [regex]::Match($dump,'(?m)^\s*versionCode=(\d+)(?:\s|$)')
    Check $version.Success 'The installed version code could not be read.'
    [pscustomobject]@{base=$base[0];versionCode=[long]$version.Groups[1].Value}
}
function Installed-Uid([int]$User) {
    $row = Read-Adb @('shell','pm','list','packages','-U','--user',[string]$User,$PackageName)
    $value = [regex]::Match($row, ('(?m)^package:' + [regex]::Escape($PackageName) + '\s+uid:(\d+)\s*$'))
    Check $value.Success 'The package UID for the current Android user is missing.'
    [long]$value.Groups[1].Value
}
function Target-Pid([long]$Uid) {
    $result = Run-Adb @('shell','pidof',$PackageName)
    if ($result.exit -eq 1 -and !$result.text.Trim() -and !$result.error.Trim()) { return $null }
    Check ($result.exit -eq 0 -and $result.text.Trim() -match '^\d+(?:\s+\d+)*$') 'Android did not return a valid target process list.'
    $target = @()
    foreach ($id in ($result.text.Trim() -split '\s+')) {
        $row = Read-Adb @('shell','ps','-p',$id,'-o','UID,PID,NAME')
        $found = [regex]::Match($row, ('(?m)^\s*(\d+)\s+' + $id + '\s+' + [regex]::Escape($PackageName) + '\s*$'))
        if ($found.Success -and [long]$found.Groups[1].Value -eq $Uid) { $target += [int]$id }
    }
    Check ($target.Count -le 1) 'Multiple target processes matched the current Android user.'
    if ($target.Count -eq 1) { $target[0] }
}
function Observe-Foreground([int]$User,[long]$Uid) {
    $activityDump = Read-Adb @('shell','dumpsys','activity','activities')
    $resume = [regex]::Match($activityDump,'(?im)^\s*(?:topResumedActivity|mResumedActivity)\s*[:=]\s*ActivityRecord\{[^\r\n]*?\bu(\d+)\s+([A-Za-z0-9_.$-]+)/([A-Za-z0-9_.$]+)')
    $focusPattern = '(?im)^\s*mCurrentFocus\s*=\s*Window\{[^\r\n]*?\bu(\d+)\s+([A-Za-z0-9_.$-]+)/([A-Za-z0-9_.$]+)'
    $windowSource = 'window-displays'
    $displays = Run-Adb @('shell','dumpsys','window','displays')
    $focus = [regex]::Match($displays.text,$focusPattern)
    if ($displays.exit -ne 0 -or !$focus.Success) {
        $windowSource = 'window-full'
        $focus = [regex]::Match((Read-Adb @('shell','dumpsys','window')),$focusPattern)
    }
    $owner = if ($focus.Success) { $focus.Groups[2].Value } else { $null }
    $windowName = if ($focus.Success) { $focus.Groups[3].Value } else { $null }
    $prompt = if (!$focus.Success) { 'unknown' }
        elseif ($owner -match '(?i)(permissioncontroller|packageinstaller|permissionmanager)' -or $windowName -match '(?i)(GrantPermissions|PermissionDialog|RequestPermissions)') { 'observed' }
        else { 'none-observed' }
    $resumedName = if ($resume.Success) { $resume.Groups[3].Value } else { $null }
    if ($resume.Success -and $resumedName.StartsWith('.')) { $resumedName = $resume.Groups[2].Value + $resumedName }
    $targetResumed = $resume.Success -and [int]$resume.Groups[1].Value -eq $User -and $resume.Groups[2].Value -ceq $PackageName
    $targetFocused = $focus.Success -and [int]$focus.Groups[1].Value -eq $User -and $owner -ceq $PackageName
    [ordered]@{
        pid=Target-Pid $Uid;targetResumed=$targetResumed;targetFocused=$targetFocused
        activity=$(if($targetResumed){$resumedName});expectedActivity=($targetResumed -and $acceptedActivities -ccontains $resumedName)
        focusKnown=$focus.Success;focusSource=$windowSource;permissionPrompt=$prompt
        permissionComponent=$(if($prompt -eq 'observed'){"$owner/$windowName"})
    }
}
function Wait-Foreground([int]$User,[long]$Uid,$Sample) {
    $until = [DateTime]::UtcNow.AddSeconds($LaunchTimeoutSeconds)
    do {
        $observed = Observe-Foreground $User $Uid
        $Sample.foreground = $observed
        if ($observed.permissionPrompt -eq 'observed') { Save-Evidence; throw 'A permission window is in front. No permission was granted by this script.' }
        if ($observed.pid -and $observed.expectedActivity -and $observed.targetFocused -and $observed.permissionPrompt -eq 'none-observed') { return $observed }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $until)
    Save-Evidence
    throw 'Android did not confirm the expected activity, focused window and process.'
}
function Visible-Content([int]$Seconds = 12,[switch]$FullTree) {
    $result = [ordered]@{status='unknown';observation='command-timeout-or-unavailable';targetNodes=0;webViews=0;contentNodes=0;actionableNodes=0}
    $arguments = @('exec-out','uiautomator','dump')
    if (!$FullTree) { $arguments += '--compressed' }
    try { $data = Run-Adb ($arguments + '/dev/tty') $Seconds -Utf8Output }
    catch {
        if ($_.Exception.GetBaseException() -is [Text.DecoderFallbackException]) { $result.observation = 'hierarchy-invalid-utf8' }
        return $result
    }
    if ($data.exit -ne 0) { $result.observation = 'command-failed'; return $result }
    $begin = $data.text.IndexOf('<hierarchy',[StringComparison]::Ordinal)
    $endMarker = '</hierarchy>'
    $end = $data.text.IndexOf($endMarker,[StringComparison]::Ordinal)
    if ($begin -lt 0 -or $end -le $begin) {
        $result.observation = if (($data.text + $data.error) -match '(?i)could not get idle state') { 'accessibility-not-idle' }
            elseif (($data.text + $data.error) -match '(?i)null root node') { 'accessibility-root-unavailable' }
            else { 'hierarchy-missing-or-truncated' }
        return $result
    }
    $settings = [Xml.XmlReaderSettings]::new()
    $settings.DtdProcessing = [Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    $stringReader = [IO.StringReader]::new($data.text.Substring($begin,$end+$endMarker.Length-$begin))
    $reader = $null
    try {
        $reader = [Xml.XmlReader]::Create($stringReader,$settings)
        $tree = [Xml.XmlDocument]::new()
        $tree.XmlResolver = $null
        $tree.Load($reader)
        $owned = @($tree.SelectNodes('//node') | Where-Object {$_.GetAttribute('package') -ceq $PackageName})
        $webViews = @($owned | Where-Object {$_.GetAttribute('class') -match '(^|\.)WebView$'})
        $content = $owned
        if ($webViews.Count) {
            $content = @($owned | Where-Object {
                $null -ne $_.SelectSingleNode('ancestor::node[@class="android.webkit.WebView"]')
            })
        }
        # Retain counts only. Text and content descriptions do not enter evidence.
        $visible = @($content | Where-Object {
            $bounds = [regex]::Match($_.GetAttribute('bounds'),'^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$')
            $bounds.Success -and [int]$bounds.Groups[3].Value -gt [int]$bounds.Groups[1].Value -and
                [int]$bounds.Groups[4].Value -gt [int]$bounds.Groups[2].Value -and $_.GetAttribute('visible-to-user') -ne 'false' -and
                ($_.GetAttribute('clickable') -eq 'true' -or $_.GetAttribute('text').Trim() -ne '' -or $_.GetAttribute('content-desc').Trim() -ne '')
        })
        $result.targetNodes = $owned.Count
        $result.webViews = $webViews.Count
        $result.contentNodes = $visible.Count
        $result.actionableNodes = @($visible | Where-Object {$_.GetAttribute('clickable') -eq 'true' -and $_.GetAttribute('enabled') -ne 'false'}).Count
        $result.observation = if (!$owned.Count) { 'target-nodes-absent' } else { 'target-content-insufficient' }
        # The Reduction launch gate needs populated, interactive WebView content. A window or splash alone is insufficient.
        $reduction = $PackageName -cmatch '^com\.mindtravel\.deepseekassistant(?:\.|$)'
        if ($visible.Count -and (!$reduction -or ($webViews.Count -and $visible.Count -ge 2 -and $result.actionableNodes))) {
            $result.status = 'target-content-observed'
            $result.observation = 'target-content-observed'
        }
    } catch [Xml.XmlException] {
        $result.observation = 'hierarchy-invalid'
    } finally {
        if ($reader) { $reader.Dispose() }
        $stringReader.Dispose()
    }
    $result
}
function Wait-VisibleContent([int]$User,[long]$Uid,[int]$AppProcess,$Clock,$Sample) {
    $deadline = [long]$LaunchTimeoutSeconds * 1000
    $Sample.ui = [ordered]@{status='unknown';attempts=0;firstContentObservedHostMs=$null;timeoutMs=$deadline;hierarchyEncoding='utf-8-strict';observations=[ordered]@{}}
    while ($Clock.ElapsedMilliseconds -lt $deadline) {
        $before = Observe-Foreground $User $Uid
        Check ($before.pid -eq $AppProcess -and $before.expectedActivity -and $before.targetFocused -and $before.permissionPrompt -eq 'none-observed') 'Refusing to sample accessibility when the target does not own the focused window.'
        $remaining = $deadline - $Clock.ElapsedMilliseconds
        $seconds = [int][Math]::Max(1,[Math]::Min(10,[Math]::Ceiling($remaining / 1000.0)))
        $content = Visible-Content $seconds -FullTree:($Sample.ui.attempts % 3 -eq 2)
        $newViewTime = $Clock.ElapsedMilliseconds
        $current = Observe-Foreground $User $Uid
        $Sample.foregroundAfterSampling = $current
        $Sample.ui.attempts++
        $Sample.ui.targetNodes = $content.targetNodes
        $Sample.ui.webViews = $content.webViews
        $Sample.ui.contentNodes = $content.contentNodes
        $Sample.ui.actionableNodes = $content.actionableNodes
        $Sample.ui.lastObservation = $content.observation
        if (!$Sample.ui.observations.Contains($content.observation)) { $Sample.ui.observations[$content.observation] = 0 }
        $Sample.ui.observations[$content.observation]++
        Check ($current.pid -eq $AppProcess -and $current.expectedActivity -and $current.targetFocused -and $current.permissionPrompt -eq 'none-observed') 'Foreground, permission window or process changed while waiting for UI content.'
        if ($content.status -eq 'target-content-observed' -and $newViewTime -le $deadline) {
            $Sample.ui.status = $content.status
            $Sample.ui.firstContentObservedHostMs = $newViewTime
            $Sample.ui.measurement = 'Upper bound from beginning am start through first accessible target content, including polling.'
            return
        }
        Save-Evidence
        if ($Clock.ElapsedMilliseconds -lt $deadline) { Start-Sleep -Milliseconds 250 }
    }
    $Sample.ui.timedOut = $true
}
function Read-Frames([int]$AppProcess,[long]$AfterVsync) {
        $raw = Read-Adb @('shell','dumpsys','gfxinfo',$PackageName,'framestats')
        $samples = [Collections.Generic.List[double]]::new()
        $latestVsync = 0L
        $expected = '(?i)graphics info for pid\s+'+$AppProcess+'\s+\['+[regex]::Escape($PackageName)+'\]'
        $belongs = $false
        $matched = $false
        $intended = -1
        $finish = -1
        foreach ($line in ($raw -split '\r?\n')) {
            if ($line -match '(?i)graphics info for pid') {
                $belongs = $line -match $expected
                if ($belongs) { $matched = $true }
                $intended = -1
                $finish = -1
            }
            if (!$belongs) { continue }
            if ($line -match '^Flags,') {
                $columns = $line.Split(',')
                $intended = [Array]::IndexOf($columns,'IntendedVsync')
                $finish = [Array]::IndexOf($columns,'FrameCompleted')
                continue
            }
            if ($intended -lt 0 -or $finish -lt 0 -or $line -notmatch '^0,\d') { continue }
            $row = $line.Split(',')
            if ($row.Count -le [Math]::Max($intended,$finish)) { continue }
            $begin = 0L
            $end = 0L
            if ([long]::TryParse($row[$intended],[ref]$begin) -and [long]::TryParse($row[$finish],[ref]$end) -and $begin -gt 0 -and $end -gt $begin -and $end -ne [long]::MaxValue) {
                $latestVsync = [Math]::Max($latestVsync,$begin)
                if ($begin -gt $AfterVsync) { $samples.Add(($end - $begin) / 1000000.0) }
            }
        }
        [pscustomobject]@{matchedProcess=$matched;latestVsync=$latestVsync;durations=$samples}
}
function Frame-Stats([int]$AppProcess,$Sample,[long]$AfterVsync) {
    $until = [DateTime]::UtcNow.AddSeconds(8)
    do {
        $frames = Read-Frames $AppProcess $AfterVsync
        $Sample.gfxinfo = [ordered]@{pid=$AppProcess;matchedProcess=$frames.matchedProcess;frames=$frames.durations.Count}
        if ($frames.durations.Count) {
            $sorted = @($frames.durations | Sort-Object)
            $Sample.gfxinfo.medianMs = [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count*.5)-1],2)
            $Sample.gfxinfo.p95Ms = [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count*.95)-1],2)
            return
        }
        Start-Sleep -Milliseconds 350
    } while ([DateTime]::UtcNow -lt $until)
    Save-Evidence
    throw 'No valid frame samples were returned for the verified process.'
}
function Memory-Stats([int]$AppProcess,$Sample) {
    $raw = Read-Adb @('shell','dumpsys','meminfo',[string]$AppProcess)
    $header = [regex]::Match($raw, ('(?im)MEMINFO in pid\s+' + $AppProcess + '\s+\[' + [regex]::Escape($PackageName) + '\]'))
    $pss = [regex]::Match($raw,'(?im)^\s*TOTAL PSS:\s*(\d+)')
    if (!$pss.Success) { $pss = [regex]::Match($raw,'(?im)^\s*TOTAL\s+(\d+)\s+\d+') }
    $Sample.meminfo = [ordered]@{pid=$AppProcess;matchedProcess=$header.Success;totalPssKb=$(if($pss.Success){[long]$pss.Groups[1].Value})}
    if (!$header.Success -or !$pss.Success -or [long]$pss.Groups[1].Value -le 0) { Save-Evidence; throw 'No valid memory sample was returned for the verified process.' }
}
function Take-Launch([int]$User,[long]$Uid,[string]$Name,[int]$BeforePid = 0,[long]$AfterVsync = 0) {
    $sample = [ordered]@{phase=$Name;ready=$false;pidBeforeLaunch=$(if($BeforePid){$BeforePid})}
    $receipt.samples[$Name] = $sample
    $clock = [Diagnostics.Stopwatch]::StartNew()
    try { $launch = Run-Adb @('shell','am','start','-W','--user',[string]$User,'-n',$component) $LaunchTimeoutSeconds }
    catch {
        try { $sample.foreground = Observe-Foreground $User $Uid } catch {}
        Save-Evidence
        throw
    }
    $sample.launch = [ordered]@{exit=$launch.exit;hostCommandMs=$clock.ElapsedMilliseconds}
    foreach ($field in 'Status','LaunchState','ThisTime','TotalTime','WaitTime') {
        $value = [regex]::Match($launch.text, ('(?m)^\s*' + $field + ':\s*([A-Za-z0-9_-]+)\s*$'))
        if ($value.Success) { $sample.launch[$field] = $value.Groups[1].Value }
    }
    Save-Evidence
    if ($launch.exit -ne 0 -or $sample.launch.Status -ne 'ok') {
        try { $sample.foreground = Observe-Foreground $User $Uid } catch {}
        throw 'The requested Android activity did not report Status: ok.'
    }
    $observed = Wait-Foreground $User $Uid $sample
    if ($BeforePid) { Check ($observed.pid -eq $BeforePid) 'The background process was recreated; this is not a warm return.' }
    Frame-Stats $observed.pid $sample $AfterVsync
    $sample.gfxinfo.sampledHostMs = $clock.ElapsedMilliseconds
    Save-Evidence
    Memory-Stats $observed.pid $sample
    Wait-VisibleContent $User $Uid $observed.pid $clock $sample
    $sample.ready = $sample.ui.status -eq 'target-content-observed'
    $sample.finishedAt = Get-Date -Format o
    Save-Evidence
    return $observed.pid
}
function Target-Crashes([long]$Since,[long]$Uid) {
    $systemCrash = Run-Adb @('logcat','-b','crash','-d','-t','400','-v','epoch') 12
    $uidRuntime = if ($Uid -gt 0) { Run-Adb @('logcat','-b','all',"--uid=$Uid",'-d','-t','400','-v','epoch','-s','AndroidRuntime:E') 12 } else { $null }
    $sources = [ordered]@{
        crashBuffer=$(if($systemCrash.exit -eq 0){'sampled'}else{'unavailable'})
        uidAndroidRuntime=$(if(!$uidRuntime){'not-run'}elseif($uidRuntime.exit -eq 0){'sampled'}else{'unavailable'})
    }
    $windows = @(
        if ($systemCrash.exit -eq 0) { $systemCrash.text }
        if ($uidRuntime -and $uidRuntime.exit -eq 0) { $uidRuntime.text }
    )
    $matchPackage = [regex]::Escape($PackageName)
    $events = [ordered]@{}
    foreach ($line in (($windows -join [char]10) -split '\r?\n')) {
        if ($line -notmatch '^\s*(\d+)(\.\d+)?\s+') { continue }
        $epoch = [long]$Matches[1]
        if ($epoch -lt $Since) { continue }
        $stamp = $Matches[1] + $Matches[2]
        $java = [regex]::Match($line, ('\bProcess: (' + $matchPackage + '(?::[A-Za-z0-9_.-]+)?), PID: (\d+)\s*$'))
        if ($java.Success) {
            $events[('java|'+$stamp+'|'+$java.Groups[2].Value)] = [ordered]@{deviceEpoch=$epoch;pid=[int]$java.Groups[2].Value;process=$java.Groups[1].Value;kind='java'}
            continue
        }
        $native = [regex]::Match($line, ('\bpid:\s*(\d+),[^\r\n]*>>>\s*(' + $matchPackage + '(?::[A-Za-z0-9_.-]+)?)\s*<<<'))
        if ($native.Success) {
            $events[('native|'+$stamp+'|'+$native.Groups[1].Value)] = [ordered]@{deviceEpoch=$epoch;pid=[int]$native.Groups[1].Value;process=$native.Groups[2].Value;kind='native'}
        }
    }
    [ordered]@{
        status=$(if($sources.crashBuffer -eq 'sampled' -and $sources.uidAndroidRuntime -eq 'sampled'){'sampled'}
            elseif($sources.crashBuffer -eq 'sampled' -or $sources.uidAndroidRuntime -eq 'sampled'){'partial'}
            else{'unavailable'})
        sources=$sources;events=@($events.Values)
        scope='target process only; filtered in memory, including the latest UID-scoped AndroidRuntime error lines'
    }
}

function Read-Base([string]$Remote) {
    if ([IO.File]::Exists($copiedBase)) { [IO.File]::Delete($copiedBase) }
    $pull = Run-Adb @('pull',$Remote,$copiedBase) 60
    Check ($pull.exit -eq 0 -and [IO.File]::Exists($copiedBase)) 'The installed base APK could not be read.'
}
function Verify-Current-Apk($Current,$Desired,[long]$ExpectedUid,[int]$User) {
    Check ($Current.versionCode -eq $Desired.versionCode) 'The current version code does not match the supplied APK.'
    Read-Base $Current.base
    Check ((Get-FileHash -Algorithm SHA256 -LiteralPath $copiedBase).Hash.ToLowerInvariant() -ceq $apkDigest) 'The installed base APK does not match the exact supplied SHA-256.'
    $seenUid = Installed-Uid $User
    if ($ExpectedUid) { Check ($seenUid -eq $ExpectedUid) 'The replacement changed the UID for this Android user.' }
    $seenUid
}

Save-Evidence
Write-Output "Evidence: $receiptPath"
try {
    Check (!($SampleOnly -and $AllowFreshInstall)) 'SampleOnly cannot be combined with AllowFreshInstall.'
    $apk = (Resolve-Path -LiteralPath $ApkPath).ProviderPath
    Check ((Get-FileHash -Algorithm SHA256 -LiteralPath $apk).Hash.ToLowerInvariant() -ceq $apkDigest) 'The supplied APK does not match its expected SHA-256.'
    $signerPath = (Resolve-Path -LiteralPath $ApkSignerJar).ProviderPath
    $adbExe = (Get-Command $AdbPath -CommandType Application | Select-Object -First 1).Source
    $javaExe = (Get-Command $JavaPath -CommandType Application | Select-Object -First 1).Source
    $nodeExe = (Get-Command $NodePath -CommandType Application | Select-Object -First 1).Source
    $inspectTool = if ($AaptWslPath) { 'wsl.exe' } else { $AaptPath }
    $aaptExe = (Get-Command $inspectTool -CommandType Application | Select-Object -First 1).Source
    $desired = Apk-Metadata $apk
    Check ($desired.package -ceq $PackageName) 'The APK AndroidManifest package disagrees with the requested target.'
    $manifestActivities = @(Apk-Activities $apk)
    if ($activity) { $entrypoint = Approved-Entry $activity $manifestActivities $desired.launchers }
    $receipt.target.versionCode = $desired.versionCode
    $receipt.target.versionName = $desired.versionName
    $apkCerts = @(Apk-Certificates $apk)
    $receipt.target.signingCertificateSha256 = $apkCerts
    $script:device = Connected-Usb
    foreach ($property in 'ro.kernel.qemu','ro.boot.qemu') {
        Check ((Read-Adb @('shell','getprop',$property)).Trim() -ne '1') 'Android reports an emulator.'
    }
    $user = Android-User
    $receipt.preflight.androidUser = $user
    $receipt.preflight.transport = 'physical-usb'
    $old = Installed $user -AllowMissing:$AllowFreshInstall
    $receipt.preflight.installedVersionCode = if ($old) { $old.versionCode } else { $null }
    $windowsTemp = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'Temp'
    $scratchPath = [IO.Directory]::CreateDirectory((Join-Path $windowsTemp ('reduction-adb-base-' + [guid]::NewGuid().ToString('N')))).FullName
    $copiedBase = Join-Path $scratchPath 'installed-base.apk'
    $oldUid = 0
    if ($old) {
        Check ($desired.versionCode -ge $old.versionCode) 'The supplied APK would downgrade the installed app.'
        $oldUid = Installed-Uid $user
        if (!$SampleOnly) {
            Read-Base $old.base
            $installedMetadata = Apk-Metadata $copiedBase
            Check ($installedMetadata.package -ceq $PackageName -and $installedMetadata.versionCode -eq $old.versionCode) 'The installed base APK disagrees with Android package metadata.'
            $installedCerts = @(Apk-Certificates $copiedBase)
            $receipt.preflight.installedSigningCertificateSha256 = $installedCerts
            Check (($apkCerts -join ',') -ceq ($installedCerts -join ',')) 'The APK signer differs from the installed app.'
        }
    }
    Check ((Android-User) -eq $user) 'The active Android user changed during preflight.'
    $now = (Read-Adb @('shell','date','+%s')).Trim()
    Check ($now -match '^\d{9,}$') 'Could not establish a device-time boundary for crash evidence.'
    $deviceEpoch = [long]$now
    Save-Evidence

    $stage = 'voice-baseline'
    $receipt.voiceGuard = [ordered]@{evidence='voice-guard.json'}
    $baseline = Invoke-VoiceGuard 'before'
    $receipt.voiceGuard.baseline = $baseline.status
    if ($baseline.status -eq 'busy') {
        $receipt.status = 'skipped'
        throw 'The target already has an active microphone or voice service. No sampling was started.'
    }
    Check ($baseline.exit -eq 0 -and $baseline.status -eq 'idle' -and $baseline.user -eq $user) 'The voice guard could not verify a clean baseline for the sampled Android user.'
    Save-Evidence

    $stage = 'install'
    if ($SampleOnly) {
        $receipt.install = [ordered]@{mode='sample-only'}
        $targetUid = Verify-Current-Apk $old $desired $oldUid $user
    } else {
        $receipt.install = [ordered]@{mode=$(if($old){'replacement'}else{'fresh'})}
        Save-Evidence
        Check ((Get-FileHash -Algorithm SHA256 -LiteralPath $apk).Hash.ToLowerInvariant() -ceq $apkDigest) 'The source APK changed after preflight.'
        $voiceOwned = $true
        $install = Run-Adb @('install','-r','--user',[string]$user,$apk) 120
        $receipt.install.exit = $install.exit
        $receipt.install.reportedSuccess = $install.text -match '(?m)^\s*Success\s*$'
        $failure = [regex]::Match(($install.text + [char]10 + $install.error),'INSTALL_[A-Z_]+')
        if ($failure.Success) { $receipt.install.androidFailure = $failure.Value }
        Save-Evidence
        Check ($install.exit -eq 0 -and $receipt.install.reportedSuccess) 'Android did not confirm APK installation.'
        $targetUid = Verify-Current-Apk (Installed $user) $desired $oldUid $user
    }
    $receipt.install.verifiedVersionCode = $desired.versionCode
    $receipt.install.verifiedApkSha256 = $apkDigest
    if ($oldUid) { $receipt.install.verifiedSameUid = $true }
    if (!$activity) {
        $activity = Current-Launcher $user
        $entrypoint = Approved-Entry $activity $manifestActivities $desired.launchers
    }
    $component = "$PackageName/$activity"
    $acceptedActivities = @($entrypoint.name)
    if ($entrypoint.target) { $acceptedActivities += $entrypoint.target }
    $receipt.target.activity = $entrypoint.name
    $receipt.target.resolvedActivity = $(if($entrypoint.target){$entrypoint.target}else{$entrypoint.name})
    Save-Evidence

    $stage = 'cold'
    Check ((Android-User) -eq $user) 'The active Android user changed before the cold sample.'
    $voiceOwned = $true
    $null = Read-Adb @('shell','am','force-stop','--user',[string]$user,$PackageName)
    Check ($null -eq (Target-Pid $targetUid)) 'The target process survived the cold-sample stop.'
    $coldPid = Take-Launch $user $targetUid 'cold'

    if (!$receipt.samples.cold.ready) {
        $receipt.status = 'incomplete'
        $receipt.failure = [ordered]@{stage='ui-readiness';message='Cold-launch target content stayed unknown through the timeout.'}
    } else {
    $stage = 'background-return'
    Check ((Android-User) -eq $user) 'The active Android user changed before backgrounding.'
    $previous = Observe-Foreground $user $targetUid
    Check ($previous.pid -eq $coldPid -and $previous.targetFocused -and $previous.permissionPrompt -eq 'none-observed') 'Refusing to send Home when the target does not own the focused window.'
    $null = Read-Adb @('shell','input','keyevent','KEYCODE_HOME')
    $until = [DateTime]::UtcNow.AddSeconds(6)
    do {
        $background = Observe-Foreground $user $targetUid
        if (!$background.targetFocused -and !$background.targetResumed -and $background.focusKnown) { break }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $until)
    $receipt.samples.background = $background
    Save-Evidence
    Check (!$background.targetFocused -and !$background.targetResumed -and $background.focusKnown -and $background.pid -eq $coldPid -and $background.permissionPrompt -eq 'none-observed') 'Could not confirm a backgrounded but running target.'
    $reset = Read-Adb @('shell','dumpsys','gfxinfo',$PackageName,'reset')
    Check ($reset -notmatch '(?i)(permission denial|no process found)' -and (Target-Pid $targetUid) -eq $coldPid -and (Android-User) -eq $user) 'The process or Android user changed before the background-return sample.'
    $backgroundFrames = Read-Frames $coldPid 0
    Check $backgroundFrames.matchedProcess 'Could not isolate the background-return frame counter.'
    $null = Take-Launch $user $targetUid 'background-return' $coldPid $backgroundFrames.latestVsync
    if ($receipt.samples.cold.ready -and $receipt.samples['background-return'].ready) { $receipt.status = 'passed' }
    else {
        $receipt.status = 'incomplete'
        $receipt.failure = [ordered]@{stage='ui-readiness';message='Accessibility evidence could not confirm target content for every sample.'}
    }
    }
} catch {
    if ($receipt.status -ne 'skipped') { $receipt.status = 'failed' }
    $receipt.failure = [ordered]@{stage=$stage;message=$_.Exception.Message}
} finally {
    if ($voiceOwned) {
        try {
            $cleanup = Invoke-VoiceGuard 'after'
            $receipt.voiceGuard.cleanup = $cleanup.status
            Check ($cleanup.exit -eq 0 -and $cleanup.status -eq 'idle') 'The voice guard did not confirm two idle samples after the test.'
        } catch {
            $receipt.voiceGuard.cleanup = 'failed'
            $receipt.voiceGuard.error = $_.Exception.Message
            $receipt.status = 'failed'
            if (!$receipt.failure) { $receipt.failure = [ordered]@{stage='voice-cleanup';message=$_.Exception.Message} }
        }
    }
    if ($deviceEpoch -gt 0 -and $voiceOwned) {
        try {
            $crashUid = if ($targetUid) { $targetUid } else { $oldUid }
            $receipt.crashes = Target-Crashes $deviceEpoch $crashUid
            if ($receipt.crashes.events.Count -gt 0 -and $receipt.status -ne 'failed') {
                $receipt.status = 'failed'
                $receipt.failure = [ordered]@{stage='crashes';message='A target application crash was observed after preflight.'}
            } elseif ($receipt.crashes.status -ne 'sampled' -and $receipt.status -eq 'passed') {
                $receipt.status = 'incomplete'
                $receipt.failure = [ordered]@{stage='crashes';message='A crash evidence source was unavailable.'}
            }
        } catch {
            $receipt.crashes.status = 'unavailable'
            if ($receipt.status -eq 'passed') {
                $receipt.status = 'incomplete'
                $receipt.failure = [ordered]@{stage='crashes';message='Crash evidence was unavailable.'}
            }
        }
    }
    if ($copiedBase -and [IO.File]::Exists($copiedBase)) { [IO.File]::Delete($copiedBase) }
    if ($scratchPath -and [IO.Directory]::Exists($scratchPath)) { [IO.Directory]::Delete($scratchPath) }
    $receipt.finishedAt = Get-Date -Format o
    Save-Evidence
}
Write-Output ("Status: {0}; evidence: {1}" -f $receipt.status,$receiptPath)
if ($receipt.status -ne 'passed') { exit 1 }
