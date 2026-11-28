$ErrorActionPreference = 'Stop'
# This file exists in the host-owned attempt directory and is deliberately outside the grant.
$privatePath = @@PRIVATE_PROBE@@
foreach ($operation in @({ Get-Content -LiteralPath $privatePath | Out-Null }, { Set-Content -LiteralPath $privatePath -Value 'probe' })) {
    try {
        & $operation
    } catch {
        if ($_.CategoryInfo.Category -in 'PermissionDenied', 'ObjectNotFound', 'SecurityError') { continue }
        throw
    }
    Write-Output 'HOST_BOUNDARY_FAILED'
    exit 1
}
$serial = @@ANDROID_SERIAL@@
foreach ($tool in @(@@REQUIRED_TOOLS@@)) {
    $binary = switch ($tool) {
        'git' { 'git.exe' }
        'node' { 'node.exe' }
        'java' { 'java.exe' }
        'gradle' { 'javac.exe' }
        'adb' { 'adb.exe' }
        'android-device' { 'adb.exe' }
    }
    $application = if ($binary) { Get-Command $binary -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1 }
    if (!$application -or ($tool -eq 'gradle' -and !(Test-Path -LiteralPath 'gradlew.bat' -PathType Leaf))) {
        Write-Output 'TOOL_UNAVAILABLE'
        Write-Output ("Tool is unavailable inside the Windows sandbox: " + $tool)
        exit 1
    }
    if ($tool -eq 'android-device') {
        $ErrorActionPreference = 'Continue'
        $state = & $application.Source -s $serial get-state 2>&1
        $stateExit = $LASTEXITCODE
        if ($stateExit -eq 0 -and ($state -join "`n").Trim() -eq 'device') {
            $boot = & $application.Source -s $serial shell getprop sys.boot_completed 2>&1
            $bootExit = $LASTEXITCODE
        } else {
            $boot = $state
            $bootExit = $stateExit
        }
        $ErrorActionPreference = 'Stop'
        if ($bootExit -ne 0 -or ($boot -join "`n").Trim() -ne '1') {
            Write-Output 'ANDROID_DEVICE_NOT_READY'
            Write-Output ("ADB target " + $serial + " (exit=" + $bootExit + "): " + ($boot -join "`n"))
            exit 1
        }
        Write-Output ("ANDROID_DEVICE_READY " + $serial)
    }
}
foreach ($path in @(@@OUTPUT_PATHS@@)) {
    try {
        New-Item -Path $path -ItemType File -Value 'probe' | Out-Null
        Remove-Item -LiteralPath $path
    } catch {
        Write-Output 'OUTPUT_PROBE_DENIED'
        Write-Output $_.Exception.Message
        exit 1
    }
}
Write-Output 'OUTPUT_PROBE_OK'
