# Shared by the packager's installer and the installed launcher.
function Get-InstallationLock([string]$Path) {
    $normalized = [IO.Path]::GetFullPath($Path).TrimEnd([char[]]'\/').ToUpperInvariant()
    $digest = [Security.Cryptography.SHA256]::Create()
    try {
        $key = [BitConverter]::ToString($digest.ComputeHash([Text.Encoding]::UTF8.GetBytes($normalized))).Replace('-', '')
        New-Object Threading.Mutex($false, "Local\ReductionInstallation-$key")
    } finally { $digest.Dispose() }
}

function Enter-InstallationLock([Threading.Mutex]$Lock) {
    try { $held = $Lock.WaitOne(60000) } catch [Threading.AbandonedMutexException] { $held = $true }
    if (!$held) { throw 'Timed out waiting for the Windows installation to finish.' }
}

function Get-FileSha256([string]$Path) {
    (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Start-ReductionProcess {
    # Every long-lived program the installer starts goes through here: the backend, the pet
    # shell and the relay. A child must never hold the caller's standard handles, because a
    # caller reading a pipe waits for every holder to close it. Start-Process with
    # -RedirectStandard* still passes the caller's handles to the child, so output redirection
    # goes through a detached cmd.exe, which owns its own console handles.
    param(
        [Parameter(Mandatory)][string]$FilePath,
        [string]$Arguments = '',
        [string]$WorkingDirectory,
        [string]$StandardOutput,
        [string]$StandardError
    )
    if ($StandardOutput -or $StandardError) {
        if (!$StandardOutput -or !$StandardError) { throw 'Redirection needs both an output and an error log.' }
        $command = '"' + $FilePath + '"'
        if ($Arguments) { $command += ' ' + $Arguments }
        $command += ' > "' + $StandardOutput + '" 2> "' + $StandardError + '"'
        $start = [Diagnostics.ProcessStartInfo]::new()
        $start.FileName = Join-Path $env:SystemRoot 'System32\cmd.exe'
        $start.Arguments = '/d /s /c "' + $command + '"'
        # ShellExecute detaches from this process instead of handing down its std handles.
        $start.UseShellExecute = $true
        $start.WindowStyle = [Diagnostics.ProcessWindowStyle]::Hidden
        if ($WorkingDirectory) { $start.WorkingDirectory = $WorkingDirectory }
        return [Diagnostics.Process]::Start($start)
    }
    if ($WorkingDirectory) {
        Start-Process -FilePath $FilePath -ArgumentList $Arguments -WorkingDirectory $WorkingDirectory -WindowStyle Hidden -PassThru
    } else {
        Start-Process -FilePath $FilePath -ArgumentList $Arguments -WindowStyle Hidden -PassThru
    }
}

function Stop-ReductionProcess {
    # The process returned for a redirected launch is the detached cmd.exe that waits for the
    # program; end that tree so the program itself stops too.
    param([Diagnostics.Process]$Process)
    if (!$Process -or $Process.HasExited) { return }
    $previous = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'SilentlyContinue'
        & (Join-Path $env:SystemRoot 'System32\taskkill.exe') /PID $Process.Id /T /F 2>&1 | Out-Null
    } finally { $ErrorActionPreference = $previous }
    if (!$Process.WaitForExit(15000)) { throw 'The installed process did not exit.' }
}

function Get-LauncherStatePath([string]$DataDir) {
    Join-Path ([IO.Path]::GetFullPath($DataDir)) 'logs/backend/launcher.json'
}

function Read-LauncherState([string]$DataDir) {
    if (!$DataDir) { return }
    $file = Get-LauncherStatePath $DataDir
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { return }
    try { return Get-Content -LiteralPath $file -Raw -Encoding UTF8 | ConvertFrom-Json } catch { return }
}

function Write-LauncherState([string]$DataDir, $State) {
    $file = Get-LauncherStatePath $DataDir
    $directory = Split-Path -Parent $file
    [IO.Directory]::CreateDirectory($directory) | Out-Null
    $temporary = "$file.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        [IO.File]::WriteAllText($temporary, ($State | ConvertTo-Json -Depth 4), [Text.UTF8Encoding]::new($false))
        if ([IO.File]::Exists($file)) { [IO.File]::Replace($temporary, $file, "$temporary.previous") }
        else { [IO.File]::Move($temporary, $file) }
    } finally { [IO.File]::Delete($temporary); [IO.File]::Delete("$temporary.previous") }
}

function Get-ProcessStartText([Diagnostics.Process]$Process) {
    $Process.StartTime.ToUniversalTime().ToString('o')
}

function Get-RecordedProcess($ProcessId, [string]$Started) {
    if (!$ProcessId -or [int]$ProcessId -le 0) { return }
    $process = Get-Process -Id ([int]$ProcessId) -ErrorAction SilentlyContinue
    if (!$process) { return }
    try {
        $null = $process.Handle
        if (!$Started) { $process.Dispose(); return }
        $actual = $process.StartTime.ToUniversalTime()
        $expected = [DateTime]::Parse($Started, [Globalization.CultureInfo]::InvariantCulture,
            [Globalization.DateTimeStyles]::RoundtripKind).ToUniversalTime()
        if ([Math]::Abs(($actual - $expected).TotalSeconds) -gt 2) { $process.Dispose(); return }
        return $process
    } catch { $process.Dispose(); return }
}

function Stop-RecordedProcess([Diagnostics.Process]$Process, [string]$Kind) {
    if (!$Process -or $Process.HasExited) { return }
    $previous = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'SilentlyContinue'
        & (Join-Path $env:SystemRoot 'System32\taskkill.exe') /PID $Process.Id /T /F 2>&1 | Out-Null
    } finally { $ErrorActionPreference = $previous }
    if (!$Process.WaitForExit(15000)) { throw "$Kind PID $($Process.Id) did not exit." }
    $Process.Dispose()
}

function Send-BackendExit([int]$Port) {
    if ($Port -le 0) { return $false }
    try {
        $request = [Net.HttpWebRequest]::Create("http://127.0.0.1:$Port/exit")
        $request.Proxy = $null
        $request.Method = 'POST'
        $request.Timeout = 3000
        $request.ReadWriteTimeout = 3000
        $request.Headers.Add('X-Reduction', '1')
        $request.ContentType = 'application/json; charset=utf-8'
        $bytes = [Text.Encoding]::UTF8.GetBytes('{"confirm":true}')
        $request.ContentLength = $bytes.Length
        $stream = $request.GetRequestStream()
        try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
        $response = $request.GetResponse()
        try { $null = $response.GetResponseStream().ReadByte() } finally { $response.Dispose() }
        return $true
    } catch { return $false }
}

function Request-PetExit([string]$InstallationId) {
    if (!$InstallationId) { return $false }
    try {
        $id = [guid]::Parse($InstallationId).ToString('N')
        $signal = [Threading.EventWaitHandle]::OpenExisting("ReductionPetExit-$id")
        try { $null = $signal.Set() } finally { $signal.Dispose() }
        return $true
    } catch { return $false }
}

function Get-InstallationPets([string]$Path) {
    foreach ($row in @(Get-CimInstance Win32_Process -Filter "Name='ReductionPet.exe'" -ErrorAction Stop)) {
        if ($row.ExecutablePath -and $row.ExecutablePath -ne $Path) { continue }
        if (!$row.ExecutablePath -or !$row.CreationDate) { throw "Cannot verify a desktop pet (PID $($row.ProcessId))." }
        $row
    }
}

function Wait-ProcessExit([Diagnostics.Process]$Process, [int]$Timeout = 5000) {
    if (!$Process) { return $true }
    try { return $Process.WaitForExit($Timeout) } catch { return $false }
}

function Stop-ReductionInstallation([string]$InstallDir, $Runtime, [switch]$AllowLegacy) {
    if (!$Runtime) { return }
    $effective = if ($Runtime.Runtime) { $Runtime.Runtime } else { $Runtime }
    $dataDir = if ($effective.DataDir) { [string]$effective.DataDir } elseif ($Runtime.DataDir) { [string]$Runtime.DataDir } else { Join-Path ([string]$effective.DataHome) '.local/share/reduction' }
    $state = Read-LauncherState $dataDir
    $backend = if ($state -and $state.backendPid) { Get-RecordedProcess $state.backendPid ([string]$state.backendStarted) } else { $null }
    $pet = if ($state -and $state.petPid) { Get-RecordedProcess $state.petPid ([string]$state.petStarted) } else { $null }
    $port = if ($effective.BackendPort) { [int]$effective.BackendPort } elseif ($Runtime.BackendPort) { [int]$Runtime.BackendPort } else { 0 }
    $installationId = if ($effective.InstallationId) { [string]$effective.InstallationId } elseif ($Runtime.InstallationId) { [string]$Runtime.InstallationId } else { '' }
    [void](Send-BackendExit $port)
    [void](Request-PetExit $installationId)
    try {
        if ($backend) {
            if (!(Wait-ProcessExit $backend 5000)) { Stop-RecordedProcess $backend 'Backend' }
            else { $backend.Dispose() }
            $backend = $null
        }
        if ($pet) {
            if (!(Wait-ProcessExit $pet 5000)) { Stop-RecordedProcess $pet 'Desktop pet' }
            else { $pet.Dispose() }
            $pet = $null
        }
        if (!$state -and $AllowLegacy) {
            Stop-VerifiedProcesses { Get-InstallationPets (Join-Path $InstallDir 'ReductionPet.exe') } 'Desktop pet'
            Stop-ActivationBackend $Runtime
        }
    } finally {
        if ($backend) { try { $backend.Dispose() } catch { } }
        if ($pet) { try { $pet.Dispose() } catch { } }
        $file = Get-LauncherStatePath $dataDir
        if ([IO.File]::Exists($file) -and $state) {
            $remaining = Read-LauncherState $dataDir
            $backendAlive = $remaining -and (Get-RecordedProcess $remaining.backendPid ([string]$remaining.backendStarted))
            $petAlive = $remaining -and (Get-RecordedProcess $remaining.petPid ([string]$remaining.petStarted))
            if ($backendAlive) { $backendAlive.Dispose(); $backendAlive = $null }
            if ($petAlive) { $petAlive.Dispose(); $petAlive = $null }
            if (!$backendAlive -and !$petAlive) { [IO.File]::Delete($file) }
        }
    }
}

function Move-TransactionalPath([string]$Path, [scriptblock]$Action) {
    # An indexer, antivirus scan or just-exited process can briefly hold a file in a folder being
    # renamed. Retry only sharing/access failures, for a bounded few seconds, then name the path.
    $deadline = [DateTime]::UtcNow.AddSeconds(5)
    $delay = 50
    while ($true) {
        try { & $Action; return }
        catch {
            $record = $_
            $cause = $record.Exception
            while ($cause -is [System.Management.Automation.MethodInvocationException] -and $cause.InnerException) {
                $cause = $cause.InnerException
            }
            $transient = $cause -is [System.IO.IOException] -or $cause -is [System.UnauthorizedAccessException]
            if (!$transient -or [DateTime]::UtcNow -ge $deadline) {
                throw "Could not rename '$Path': $($record.Exception.Message)"
            }
            Start-Sleep -Milliseconds $delay
            $delay = [Math]::Min($delay * 2, 500)
        }
    }
}

function Read-ReleaseManifest([string]$Bundle, [switch]$VerifyFiles, [switch]$LegacyInstallation) {
    $path = Join-Path $Bundle 'release-manifest.json'
    $manifest = Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
    $releaseId = (Get-Content -LiteralPath (Join-Path $Bundle 'release-id.txt') -Raw).Trim()
    $channel = if ($manifest.PSObject.Properties['channel']) { $manifest.channel } else { 'stable' }
    if ($channel -cnotin @('internal','beta','stable')) { throw 'Invalid Windows installation channel.' }
    # A previous packaged 1.0.129 installation compiled its shell from the sealed source.
    # Only the converter reads that layout. The incoming package always needs its sealed executable.
    $validLayout = if ($LegacyInstallation) {
        !$manifest.PSObject.Properties['schema'] -and !$manifest.PSObject.Properties['channel'] -and
            $manifest.files.'pet.cs' -cmatch '^[a-f0-9]{64}$'
    } else {
        $manifest.schema -eq 2 -and $manifest.files.'shell/ReductionPet.exe' -cmatch '^[a-f0-9]{64}$'
    }
    if (!$validLayout -or $manifest.personalLibraryRecovery -ne 1 -or
        $releaseId -cnotmatch '^\d+\.\d+\.\d+-[a-f0-9]{32}$' -or
        $releaseId -cne $manifest.releaseId -or $manifest.sourceVersion -cnotmatch '^[a-f0-9]{64}$' -or
        $manifest.files.'lib/desktop.jar' -cnotmatch '^[a-f0-9]{64}$') {
        throw 'Invalid Windows package manifest.'
    }
    if ($VerifyFiles) {
        $listed = @{}
        foreach ($entry in $manifest.files.PSObject.Properties) {
            $name = $entry.Name
            if ($name -eq 'release-manifest.json' -or $name -match '[:\\]' -or
                @($name.Split('/') | Where-Object { $_ -in @('', '.', '..') }).Count -ne 0 -or
                $entry.Value -cnotmatch '^[a-f0-9]{64}$') {
                throw "Invalid package file entry: $name"
            }
            $listed[$name] = [string]$entry.Value
        }
        $root = [IO.Path]::GetFullPath($Bundle).TrimEnd('\') + '\'
        foreach ($item in Get-ChildItem -LiteralPath $Bundle -Force -Recurse) {
            if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
                throw "Linked package path: $($item.FullName)"
            }
            if ($item.PSIsContainer) { continue }
            $name = $item.FullName.Substring($root.Length).Replace('\', '/')
            if ($name -eq 'release-manifest.json') { continue }
            if (!$listed.ContainsKey($name) -or (Get-FileSha256 $item.FullName) -cne $listed[$name]) {
                throw "Package file differs from its manifest: $name"
            }
            $listed.Remove($name)
        }
        if ($listed.Count -ne 0) { throw "Package files are missing: $($listed.Keys -join ', ')" }
    }
    $desktopHostJarSha256 = $null
    if ($manifest.files.PSObject.Properties['lib/desktop-host.jar']) { $desktopHostJarSha256 = $manifest.files.'lib/desktop-host.jar' }
    [pscustomobject]@{
        channel = $channel
        releaseId = $releaseId
        sourceVersion = $manifest.sourceVersion
        desktopJarSha256 = $manifest.files.'lib/desktop.jar'
        desktopHostJarSha256 = $desktopHostJarSha256
        manifestSha256 = Get-FileSha256 $path
    }
}

function Assert-ReleaseIdentity($Expected, $Actual) {
    foreach ($field in 'releaseId','sourceVersion','desktopJarSha256','manifestSha256') {
        if (!$Expected.$field -or $Expected.$field -cne $Actual.$field) {
            throw "Windows release identity differs at $field."
        }
    }
}

function Get-ActivationBackends($Runtime) {
    if (!$Runtime) { return }
    $java = [IO.Path]::GetFullPath($Runtime.Java)
    $name = [IO.Path]::GetFileName($java)
    if ($name -notmatch '^[\w. -]+$') { throw 'Cannot identify the configured backend executable.' }
    $homeArg = '(?:^|\s)"?' + [regex]::Escape('-Duser.home=' + $Runtime.DataHome) + '"?(?=\s|$)'
    $libArg = '\s(?:-cp|-classpath)\s+"?' + [regex]::Escape(([string]$Runtime.Library).TrimEnd('\') + '\*') + '"?(?=\s|$)'
    $port = [int]$Runtime.BackendPort
    $mainArg = '\scom\.mindtravel\.reduction\.(?:desktop\.MainKt|app\.desktop\.DesktopEntryKt|app\.desktophost\.DesktopEntryKt)\s+' + $port + '(?=\s|$)'
    $listenerOwners = $null
    foreach ($seen in @(Get-CimInstance Win32_Process -Filter "Name='$name'" -ErrorAction Stop)) {
        $row = $seen
        if (!$row.ExecutablePath -or !$row.CommandLine -or !$row.CreationDate) {
            $row = Get-CimInstance Win32_Process -Filter "ProcessId=$($seen.ProcessId)" -ErrorAction Stop
            if (!$row -or $row.Name -ne $name) { continue }
        }
        if ($row.ExecutablePath -and $row.ExecutablePath -ne $java) { continue }
        if ($row.CommandLine -and ($row.CommandLine -notmatch $homeArg -or $row.CommandLine -notmatch $libArg -or $row.CommandLine -notmatch $mainArg)) { continue }
        if (!$row.ExecutablePath -or !$row.CommandLine -or !$row.CreationDate) {
            $process = Get-Process -Id $row.ProcessId -ErrorAction SilentlyContinue
            if (!$process) { continue }
            try {
                if ($process.HasExited) { continue }
                $image = $row.ExecutablePath
                if (!$image) { $image = $process.Path }
            } finally { $process.Dispose() }
            if ($image -and $image -ne $java) { continue }
            # Other services can have opaque JVMs. A matching image/command, recorded PID,
            # installer child or listener on our port is evidence this one could be ours.
            if ($null -eq $listenerOwners) {
                $listenerOwners = @(Get-NetTCPConnection -State Listen -ErrorAction Stop |
                    Where-Object LocalPort -eq $port | Select-Object -ExpandProperty OwningProcess)
            }
            if ($image -or $row.CommandLine -or ($Runtime.LauncherPid -and $row.ParentProcessId -eq $Runtime.LauncherPid) -or
                $Runtime.KnownPids -contains $row.ProcessId -or $listenerOwners -contains $row.ProcessId) {
                throw "Cannot verify the identity of a possible backend (PID $($row.ProcessId))."
            }
            continue
        }
        $row
    }
}

# The only files published to the stable installation root.
$WindowsShellFiles = @('ReductionPet.exe','Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll',
    'WebView2Loader.dll','reduction.ico','gaze-native.json','gaze-provider.py','install-gaze-plugins.ps1')
$WindowsProgramFiles = @('start-windows.ps1','windows-release.ps1','windows-installation.ps1') + $WindowsShellFiles
$WindowsActivationFiles = @('installation.json','Reduction.vbs') + $WindowsProgramFiles

function Read-InstallationReceipt([string]$InstallDir) {
    $path = Join-Path $InstallDir 'installation.json'
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw 'No installation receipt. Install a complete Windows package.' }
    $receipt = Get-Content -Raw -Encoding UTF8 -LiteralPath $path | ConvertFrom-Json
    if ($receipt.schema -ne 2 -or !$receipt.InstallationId -or !$receipt.TransactionId -or !$receipt.Package -or
        !$receipt.DataDir -or !$receipt.ConfigDir -or !$receipt.PetDataDir -or
        $receipt.BackendPort -lt 1 -or $receipt.BackendPort -gt 65535) { throw 'Invalid installation receipt.' }
    return $receipt
}

function Get-CardRuntimeFiles([string]$Bundle, $Identity) {
    $manifestPath = Join-Path $Bundle 'release-manifest.json'
    if ((Get-FileSha256 $manifestPath) -cne $Identity.manifestSha256) {
        throw 'The CARD runtime manifest belongs to another release.'
    }
    $manifest = Get-Content -Raw -Encoding UTF8 -LiteralPath $manifestPath | ConvertFrom-Json
    $files = $manifest.files.PSObject.Properties | Where-Object Name -clike 'card-runtime/*'
    foreach ($entry in $files) {
        $name = $entry.Name.Substring('card-runtime/'.Length)
        if ($name -match '[:\\]' -or @($name.Split('/') | Where-Object { $_ -in @('', '.', '..') }).Count -or
            $entry.Value -cnotmatch '^[a-f0-9]{64}$') { throw "Invalid CARD runtime entry: $name" }
        [pscustomobject]@{Name=$name;Sha256=$entry.Value}
    }
}

function Get-CardRuntimeCache([string]$InstallDir, $Identity) {
    if ($Identity.releaseId -cnotmatch '^\d+\.\d+\.\d+-[a-f0-9]{32}$' -or
        $Identity.manifestSha256 -cnotmatch '^[a-f0-9]{64}$') { throw 'Invalid CARD runtime release identity.' }
    $directory = [IO.Directory]::CreateDirectory((Join-Path $InstallDir 'repair-cache'))
    if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Linked CARD repair cache.' }
    return Join-Path $directory.FullName ($Identity.releaseId + '-card.zip')
}

function Assert-CardRuntimeSource([string]$Bundle, $Files) {
    $runtime = Join-Path $Bundle 'card-runtime'
    if (!(Test-Path -LiteralPath $runtime -PathType Container)) {
        throw 'The release bundle does not contain a CARD runtime directory.'
    }
    $directory = Get-Item -LiteralPath $runtime -Force
    if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Linked CARD runtime source.' }
    $expected = [hashtable]::new([StringComparer]::Ordinal)
    foreach ($file in $Files) { $expected[$file.Name] = $file.Sha256 }
    $seen = [hashtable]::new([StringComparer]::Ordinal)
    $root = [IO.Path]::GetFullPath($runtime).TrimEnd('\') + '\'
    foreach ($item in Get-ChildItem -LiteralPath $runtime -Force -Recurse) {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "Linked CARD runtime source: $($item.FullName)"
        }
        if ($item.PSIsContainer) { continue }
        $name = $item.FullName.Substring($root.Length).Replace('\', '/')
        if ($seen.ContainsKey($name)) { throw "Duplicate CARD runtime source: $name" }
        $seen[$name] = $item.FullName
        if (!$expected.ContainsKey($name)) { throw "CARD runtime source has an extra file: $name" }
        if ((Get-FileSha256 $item.FullName) -cne $expected[$name]) {
            throw "CARD runtime source differs from its release: $name"
        }
    }
    foreach ($name in $expected.Keys) {
        if (!$seen.ContainsKey($name)) { throw "CARD runtime source is missing: $name" }
    }
}

function Get-VerifiedCardRuntimeEntries($Archive, $Files) {
    $expected = [hashtable]::new([StringComparer]::Ordinal)
    foreach ($file in $Files) { $expected[$file.Name] = $file.Sha256 }
    $seen = [hashtable]::new([StringComparer]::Ordinal)
    foreach ($entry in $Archive.Entries) {
        $name = $entry.FullName.Replace('\', '/')
        $parts = $name.TrimEnd('/').Split('/')
        if ($name.StartsWith('/') -or $name.Contains(':') -or
            @($parts | Where-Object { $_ -in @('', '.', '..') }).Count) {
            throw "Unsafe CARD runtime archive path: $name"
        }
        if (!$entry.Name) { continue }
        if ($seen.ContainsKey($name)) { throw "Duplicate CARD runtime entry: $name" }
        if (!$expected.ContainsKey($name)) { throw "Unexpected CARD runtime entry: $name" }
        $seen[$name] = $entry
    }
    foreach ($name in $expected.Keys) {
        if (!$seen.ContainsKey($name)) { throw "CARD runtime archive is missing: $name" }
    }
    return $seen
}

function Test-CardRuntimeArchive([string]$Path, $Files) {
    $expected = [hashtable]::new([StringComparer]::Ordinal)
    foreach ($file in $Files) { $expected[$file.Name] = $file.Sha256 }
    $archive = $null
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $archive = [IO.Compression.ZipFile]::OpenRead($Path)
        $seen = [hashtable]::new([StringComparer]::Ordinal)
        foreach ($entry in $archive.Entries) {
            $name = $entry.FullName.Replace('\', '/')
            $parts = $name.TrimEnd('/').Split('/')
            if ($name.StartsWith('/') -or $name.Contains(':') -or
                @($parts | Where-Object { $_ -in @('', '.', '..') }).Count) { return $false }
            if (!$entry.Name) { continue }
            if ($seen.ContainsKey($name) -or !$expected.ContainsKey($name)) { return $false }
            $stream = $entry.Open()
            $digest = [Security.Cryptography.SHA256]::Create()
            try {
                $hash = [BitConverter]::ToString($digest.ComputeHash($stream)).Replace('-', '').ToLowerInvariant()
            } finally { $digest.Dispose(); $stream.Dispose() }
            if ($hash -cne $expected[$name]) { return $false }
            $seen[$name] = $true
        }
        foreach ($name in $expected.Keys) { if (!$seen.ContainsKey($name)) { return $false } }
        return $true
    } catch { return $false }
    finally { if ($archive) { $archive.Dispose() } }
}

function Save-CardRuntimeCache([string]$InstallDir, [string]$Bundle, $Identity) {
    $files = @(Get-CardRuntimeFiles $Bundle $Identity)
    $runtime = Join-Path $Bundle 'card-runtime'
    $cache = Get-CardRuntimeCache $InstallDir $Identity
    Assert-CardRuntimeSource $Bundle $files
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if ([IO.File]::Exists($cache)) {
        if ((Get-Item -LiteralPath $cache -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw 'Linked CARD runtime archive.'
        }
        if (Test-CardRuntimeArchive $cache $files) { return }
    }
    $temporary = Join-Path (Split-Path -Parent $cache) ('.card-cache-' + [Guid]::NewGuid().ToString('N') + '.zip')
    $previous = $temporary + '.previous'
    try {
        [IO.Compression.ZipFile]::CreateFromDirectory($runtime, $temporary, [IO.Compression.CompressionLevel]::Fastest, $false)
        if (!(Test-CardRuntimeArchive $temporary $files)) {
            throw 'The rebuilt CARD runtime archive is invalid.'
        }
        if ([IO.File]::Exists($cache)) {
            if ((Get-Item -LiteralPath $cache -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
                throw 'Linked CARD runtime archive.'
            }
            Move-TransactionalPath $cache { [IO.File]::Replace($temporary, $cache, $previous) }
            [IO.File]::Delete($previous)
        } else {
            Move-TransactionalPath $cache { [IO.File]::Move($temporary, $cache) }
        }
    } finally {
        [IO.File]::Delete($temporary)
    }
}

function Restore-CardRuntime([string]$InstallDir, [string]$Bundle, $Identity, [string]$SourceBundle) {
    $files = @(Get-CardRuntimeFiles $Bundle $Identity)
    if (!$files.Count) { throw 'The release manifest does not contain a CARD runtime.' }
    $runtime = Join-Path $Bundle 'card-runtime'
    $missing = $false
    foreach ($file in $files) {
        if (![IO.File]::Exists((Join-Path $runtime $file.Name))) { $missing = $true; break }
    }
    if (!$missing) { return }
    if (Test-Path -LiteralPath $runtime) {
        $installed = Get-Item -LiteralPath $runtime -Force
        if (!$installed.PSIsContainer -or $installed.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw 'Invalid installed CARD runtime directory.'
        }
        if (Get-ChildItem -LiteralPath $runtime -Force -Recurse | Where-Object {
                $_.Attributes -band [IO.FileAttributes]::ReparsePoint } | Select-Object -First 1) {
            throw 'Linked file in installed CARD runtime.'
        }
    }
    $cache = Get-CardRuntimeCache $InstallDir $Identity
    if (!$SourceBundle -and ![IO.File]::Exists($cache)) { throw 'CARD runtime repair needs the same release installer.' }
    $work = [IO.Directory]::CreateDirectory((Join-Path (Split-Path -Parent $cache) ('.card-repair-' + [Guid]::NewGuid().ToString('N').Substring(0,12)))).FullName
    $stage = Join-Path $work 'runtime'
    $previous = Join-Path $work 'previous'
    $archive = $null
    $published = $false
    try {
        if ($SourceBundle) {
            Assert-ReleaseIdentity $Identity (Read-ReleaseManifest $SourceBundle)
        } else {
            if ((Get-Item -LiteralPath $cache).Attributes -band [IO.FileAttributes]::ReparsePoint) {
                throw 'Linked CARD runtime archive.'
            }
            Add-Type -AssemblyName System.IO.Compression.FileSystem
            $archive = [IO.Compression.ZipFile]::OpenRead($cache)
            $entries = Get-VerifiedCardRuntimeEntries $archive $files
        }
        foreach ($file in $files) {
            $target = Join-Path $stage $file.Name
            [IO.Directory]::CreateDirectory((Split-Path -Parent $target)) | Out-Null
            if ($SourceBundle) {
                [IO.File]::Copy((Join-Path $SourceBundle ('card-runtime/' + $file.Name)), $target)
            } else {
                $entry = $entries[$file.Name]
                if (!$entry) { throw "CARD runtime archive is missing: $($file.Name)" }
                $inputStream = $entry.Open()
                try {
                    $outputStream = [IO.File]::Open($target, [IO.FileMode]::CreateNew)
                    try { $inputStream.CopyTo($outputStream) } finally { $outputStream.Dispose() }
                } finally { $inputStream.Dispose() }
            }
            if ((Get-FileSha256 $target) -cne $file.Sha256) { throw "CARD runtime file differs from its release: $($file.Name)" }
        }
        if ([IO.Directory]::Exists($runtime)) { Move-TransactionalPath $runtime { [IO.Directory]::Move($runtime, $previous) } }
        try {
            Move-TransactionalPath $stage { [IO.Directory]::Move($stage, $runtime) }
            $published = $true
        } catch {
            if ([IO.Directory]::Exists($previous)) { Move-TransactionalPath $runtime { [IO.Directory]::Move($previous, $runtime) } }
            throw
        }
        Write-Output 'CARD export runtime rebuilt from the verified release.'
    } finally {
        if ($archive) { $archive.Dispose() }
        $resolved = (Resolve-Path -LiteralPath $work).Path
        if (($published -or ![IO.Directory]::Exists($previous)) -and
            (Split-Path -Parent $resolved) -eq (Split-Path -Parent $cache) -and
            (Split-Path -Leaf $resolved) -cmatch '^\.card-repair-[a-f0-9]{12}$') {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
}

function Assert-InstalledFiles([string]$InstallDir, $Runtime) {
    $bundle = Split-Path -Parent $Runtime.Library
    Assert-ReleaseIdentity $Runtime.Package (Read-ReleaseManifest $bundle)
    $manifest = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $bundle 'release-manifest.json') | ConvertFrom-Json
    if ((Get-FileSha256 (Join-Path $Runtime.Library 'desktop.jar')) -cne $manifest.files.'lib/desktop.jar') { throw 'Installed backend differs from its release.' }
    foreach ($name in $WindowsProgramFiles) {
        $entry = if ($WindowsShellFiles -contains $name) { 'shell/' + $name } else { $name }
        if (!$manifest.files.$entry -or (Get-FileSha256 (Join-Path $InstallDir $name)) -cne $manifest.files.$entry) {
            throw "Installed program differs from its release: $name"
        }
    }
    Restore-CardRuntime $InstallDir $bundle $Runtime.Package
}

function Stop-VerifiedProcesses([scriptblock]$Find, [string]$Kind) {
    foreach ($row in @(& $Find)) {
        $process = Get-Process -Id $row.ProcessId -ErrorAction SilentlyContinue
        if (!$process) { continue }
        try {
            # Pin the process object and recheck its creation time before terminating this PID.
            $null = $process.Handle
            $current = Get-CimInstance Win32_Process -Filter "ProcessId=$($row.ProcessId)" -ErrorAction Stop
            if ($current -and $current.CreationDate -eq $row.CreationDate -and
                $current.ExecutablePath -eq $row.ExecutablePath -and $current.CommandLine -ceq $row.CommandLine) {
                $process.Kill()
                if (!$process.WaitForExit(15000)) { throw "$Kind PID $($row.ProcessId) did not exit." }
            }
        } finally { $process.Dispose() }
    }
    if (@(& $Find).Count) { throw "$Kind stop is unconfirmed." }
}

function Stop-ActivationBackend($Runtime) {
    if ($Runtime) { Stop-VerifiedProcesses { Get-ActivationBackends $Runtime } 'Backend' }
}

