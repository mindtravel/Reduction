# Internal installation operations. Only install-package.ps1 owns the transaction.
function Write-AtomicFile([string]$Path, [byte[]]$Bytes) {
    $next = "$Path-$([guid]::NewGuid().ToString('N')).tmp"
    try {
        [IO.File]::WriteAllBytes($next, $Bytes)
        if ([IO.File]::Exists($Path)) { Move-TransactionalPath $Path { [IO.File]::Replace($next, $Path, "$next.previous") } }
        else { Move-TransactionalPath $Path { [IO.File]::Move($next, $Path) } }
    } finally { [IO.File]::Delete($next); [IO.File]::Delete("$next.previous") }
}

function Read-LegacyInstallation([string]$InstallDir, [switch]$CheckLauncher) {
    $file = Get-Item -LiteralPath (Join-Path $InstallDir 'windows-runtime.json') -Force -ErrorAction Stop
    if ($file.PSIsContainer -or ($file.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'Invalid legacy installation receipt.' }
    $previous = Get-Content -Raw -Encoding UTF8 -LiteralPath $file.FullName | ConvertFrom-Json
    if (!$previous.DataHome -or ![IO.Path]::IsPathRooted($previous.DataHome) -or
        $previous.BackendPort -lt 1 -or $previous.BackendPort -gt 65535 -or
        $previous.Package.releaseId -cnotmatch '^\d+\.\d+\.\d+-[a-f0-9]{32}$') { throw 'Invalid legacy installation identity.' }
    $bundle = Join-Path (Join-Path $InstallDir 'bundles') $previous.Package.releaseId
    if ([IO.Path]::GetFullPath($previous.Java) -ine (Join-Path $bundle 'java\bin\java.exe') -or
        [IO.Path]::GetFullPath($previous.Library) -ine (Join-Path $bundle 'lib')) { throw 'Legacy runtime is outside its recorded package.' }
    $identity = Read-ReleaseManifest $bundle -VerifyFiles -LegacyInstallation
    Assert-ReleaseIdentity $previous.Package $identity
    if ($previous.Package.PSObject.Properties['channel'] -and $previous.Package.channel -cne $identity.channel) {
        throw 'Legacy installation channel differs from its sealed package.'
    }
    if ($CheckLauncher) {
        foreach ($name in 'start-windows.ps1','windows-release.ps1') {
            if ((Get-FileSha256 (Join-Path $InstallDir $name)) -cne (Get-FileSha256 (Join-Path $bundle $name))) {
                throw "Legacy launcher differs from its package: $name"
            }
        }
        if ((Get-FileSha256 (Join-Path $InstallDir 'ReductionPet.exe')) -cne $previous.ShellSha256) { throw 'Legacy shell differs from its receipt.' }
    }
    $defaultPet = $InstallDir.TrimEnd('\') -ieq (Join-Path $env:LOCALAPPDATA 'Reduction')
    $petHome = if ($defaultPet) { $InstallDir } elseif ($previous.DataDir) { Join-Path $previous.DataDir 'pet' } else { Join-Path $InstallDir 'pet' }
    $previous | Add-Member -NotePropertyMembers @{PetDataDir=$petHome; GlobalKeys=$defaultPet} -Force
    return $previous
}

function New-InstallationPlan([string]$InstallDir, [string]$Bundle, $Previous, $Options) {
    $identity = Read-ReleaseManifest $Bundle -VerifyFiles
    $channel = $identity.channel
    if ($Previous) {
        $previousChannel = if ($Previous.Package.channel) { $Previous.Package.channel } else { 'stable' }
        if ($previousChannel -cne $channel) { throw 'This installation belongs to a different release channel.' }
    }
    $homePath = if ($Options.ContainsKey('DataHome')) { $Options.DataHome } elseif ($Previous) { $Previous.DataHome } elseif ($channel -ne 'stable') { [IO.Directory]::CreateDirectory("$InstallDir-profile").FullName } else { $env:USERPROFILE }
    $defaultPort = @{stable=8780;beta=18781;internal=18782}[$channel]
    $runtime = [ordered]@{
        schema=2; InstallationId=$(if ($Previous.InstallationId) { $Previous.InstallationId } else { [guid]::NewGuid().ToString() })
        Generation=$(if ($Previous) { [long]$Previous.Generation + 1 } else { 1 })
        TransactionId=[guid]::NewGuid().ToString(); Package=$identity; DataHome=[IO.Path]::GetFullPath($homePath)
        Java=(Join-Path $Bundle 'java/bin/java.exe'); Library=(Join-Path $Bundle 'lib')
        Python=(Join-Path $Bundle 'card-runtime/python/python.exe'); Node=(Join-Path $Bundle 'card-runtime/node/node.exe')
        BackendPort=$(if ($Options.ContainsKey('BackendPort')) { $Options.BackendPort } elseif ($Previous) { $Previous.BackendPort } else { $defaultPort })
        GlobalKeys=$(if ($Options.ContainsKey('GlobalKeys')) { $Options.GlobalKeys -eq 'Enabled' } elseif ($Previous) { $Previous.GlobalKeys } else { $channel -eq 'stable' })
    }
    foreach ($name in 'ConfigDir','DataDir','PetDataDir','CodexHome') {
        $value = if ($Options.ContainsKey($name)) { $Options[$name] } elseif ($Previous) { $Previous.$name }
        if (!$value) {
            $value = switch ($name) {
                ConfigDir { Join-Path $runtime.DataHome '.config/reduction' }
                DataDir { Join-Path $runtime.DataHome '.local/share/reduction' }
                PetDataDir { Join-Path $runtime.DataDir 'pet' }
                CodexHome { Join-Path $runtime.DataDir 'native-codex-home' }
            }
        }
        if (![IO.Path]::IsPathRooted($value)) { throw "$name must be absolute." }
        $runtime[$name] = [IO.Path]::GetFullPath($value)
    }
    foreach ($name in 'Git','Browser','ProjectRoot','ModelCatalog','CodexExe','WslProjectRoot') {
        $value = if ($Options.ContainsKey($name)) { $Options[$name] } elseif ($Previous) { $Previous.$name }
        if ($value) { $runtime[$name] = $value }
    }
    if (!(Test-Path -LiteralPath $runtime.DataHome -PathType Container)) { throw 'DataHome must be an existing profile directory.' }
    $program = if ($runtime.ProjectRoot) { $runtime.ProjectRoot } else { $InstallDir }
    $locations = @($program,$runtime.ConfigDir,$runtime.DataDir) | ForEach-Object { [IO.Path]::GetFullPath($_).TrimEnd([char[]]'\/') + '\' }
    for ($i=0; $i -lt $locations.Count; $i++) {
        for ($j=0; $j -lt $locations.Count; $j++) {
            if ($i -ne $j -and $locations[$i].StartsWith($locations[$j],[StringComparison]::OrdinalIgnoreCase)) {
                throw 'Program resources, settings and user data need separate directories.'
            }
        }
    }
    $shell = New-Object -ComObject WScript.Shell
    $shortcuts = @()
    foreach ($kind in 'Desktop','Startup') {
        $option = if ($kind -eq 'Desktop') { 'DesktopShortcut' } else { 'Startup' }
        $directoryOption = $kind + 'Directory'
        $old = @($Previous.ManagedShortcuts | Where-Object Kind -eq $kind) | Select-Object -First 1
        $directory = if ($Options.ContainsKey($directoryOption)) { $Options[$directoryOption] } elseif ($old) { Split-Path -Parent $old.Path } else { [Environment]::GetFolderPath($kind) }
        $shortcutName = if ($channel -eq 'stable') { 'Reduction.lnk' } else { "Reduction ($channel).lnk" }
        $path = Join-Path ([IO.Path]::GetFullPath($directory)) $shortcutName
        $present = Test-Path -LiteralPath $path -PathType Leaf
        $adoptShortcut = $Previous -and !$Previous.InstallationId -and !$Options.ContainsKey($option)
        $enabled = if ($Options.ContainsKey($option)) { $Options[$option] -eq 'Enabled' } elseif ($adoptShortcut) { $present } elseif ($Previous) { [bool]$Previous.$option -and $present } else { $channel -eq 'stable' -or $kind -eq 'Desktop' }
        $runtime[$option] = $enabled
        $arguments = '"' + (Join-Path $InstallDir 'Reduction.vbs') + '"' + $(if ($kind -eq 'Desktop') { ' panel' } else { '' })
        if ($present) {
            $existing = $shell.CreateShortcut($path)
            if ($existing.TargetPath -ine (Join-Path $env:WINDIR 'System32/wscript.exe') -or $existing.Arguments -cne $arguments) {
                if ($adoptShortcut) { $runtime[$option] = $false; continue }
                if (!$enabled) { continue }
                throw "Shortcut belongs to another target: $path"
            }
        }
        $runtime[$option] = $enabled
        $shortcuts += [pscustomobject]@{ Kind=$kind; Path=$path; Enabled=$enabled; Arguments=$arguments; Before=$(if ($present) { Get-FileSha256 $path } else { $null }); After=$null }
    }
    $runtime.ManagedShortcuts = @($shortcuts | Select-Object Kind,Path)
    [pscustomobject]@{ Runtime=[pscustomobject]$runtime; Shortcuts=$shortcuts }
}

function Save-ShortcutPlan($Plan, [string]$Folder, [string]$InstallDir) {
    $shell = New-Object -ComObject WScript.Shell
    foreach ($entry in $Plan.Shortcuts) {
        $before = Join-Path $Folder ($entry.Kind + '.before.lnk')
        $next = Join-Path $Folder ($entry.Kind + '.next.lnk')
        if ($entry.Before) { [IO.File]::Copy($entry.Path, $before) }
        if ($entry.Enabled) {
            # Retain existing bytes, including Windows' identity for a disabled startup item.
            if ($entry.Before) { [IO.File]::Copy($entry.Path, $next) }
            else {
                $link = $shell.CreateShortcut($next)
                $link.TargetPath = Join-Path $env:WINDIR 'System32/wscript.exe'
                $link.Arguments = $entry.Arguments
                $link.WorkingDirectory = $InstallDir
                $link.IconLocation = Join-Path $InstallDir 'reduction.ico'
                $link.Description = 'Reduction'
                $link.Save()
                $check = $shell.CreateShortcut($next)
                if ($check.Arguments -cne $entry.Arguments -or $check.TargetPath -ine $link.TargetPath -or $check.IconLocation -ine $link.IconLocation) { throw 'Shortcut verification failed.' }
            }
            $entry.After = Get-FileSha256 $next
        }
    }
}

function Set-ShortcutPlan($Entries, [string]$Folder, [bool]$Restore) {
    foreach ($entry in $Entries) {
        # Windows PowerShell 5 serialized the old no-output branch as {} for a missing shortcut.
        if ($entry.Before -is [pscustomobject] -and @($entry.Before.PSObject.Properties).Count -eq 0 -and
            ![IO.File]::Exists((Join-Path $Folder ($entry.Kind + '.before.lnk')))) { $entry.Before = $null }
        $actual = if (Test-Path -LiteralPath $entry.Path -PathType Leaf) { Get-FileSha256 $entry.Path }
        $expected = if ($Restore) { $entry.After } else { $entry.Before }
        $desired = if ($Restore) { $entry.Before } else { $entry.After }
        if ($actual -ceq $desired) { continue }
        if ($actual -cne $expected) { throw "Shortcut changed during installation: $($entry.Path)" }
        if (!$desired) { [IO.File]::Delete($entry.Path); continue }
        $suffix = if ($Restore) { '.before.lnk' } else { '.next.lnk' }
        $source = Join-Path $Folder ($entry.Kind + $suffix)
        if ((Get-FileSha256 $source) -cne $desired) { throw 'Shortcut recovery bytes changed.' }
        Write-AtomicFile $entry.Path ([IO.File]::ReadAllBytes($source))
    }
}

function Set-InstalledProgram([string]$InstallDir, [string]$Bundle) {
    foreach ($name in $WindowsProgramFiles) {
        $relative = if ($WindowsShellFiles -contains $name) { 'shell/' + $name } else { $name }
        Write-AtomicFile (Join-Path $InstallDir $name) ([IO.File]::ReadAllBytes((Join-Path $Bundle $relative)))
    }
    $vbs = @('Set shell = CreateObject("WScript.Shell")','Set fs = CreateObject("Scripting.FileSystemObject")',
        'app = fs.GetParentFolderName(WScript.ScriptFullName)',
        'cmd = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File """ & app & "\start-windows.ps1"" -InstallDir """ & app & """"',
        'If WScript.Arguments.Count > 0 Then cmd = cmd & " -Panel"','shell.Run cmd, 0, False') -join "`r`n"
    Write-AtomicFile (Join-Path $InstallDir 'Reduction.vbs') ([Text.Encoding]::ASCII.GetBytes($vbs))
}
