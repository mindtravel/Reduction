# Called only on an explicit promotion request, on the release owner's Windows desktop.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$ReviewFile)
$ErrorActionPreference='Stop'
$review=Get-Content -Raw -Encoding UTF8 -LiteralPath $ReviewFile | ConvertFrom-Json
$androidOnly = $null -ne $review.platforms -and @($review.platforms).Count -eq 1 -and $review.platforms[0] -ceq 'android'
if ($null -ne $review.platforms -and (-not $androidOnly -or $review.channel -cne 'stable' -or
        $null -ne $review.windows -or $null -ne $review.windowsMetadata)) {
    throw 'Invalid platform selection.'
}
if ($review.channel -cnotin @('beta','stable') -or $review.version -notmatch '^\d+\.\d+\.\d+$' -or
    $review.android -cnotmatch '^[0-9a-f]{64}$' -or (-not $androidOnly -and ($review.windows -cnotmatch '^[0-9a-f]{64}$' -or
        $review.windowsMetadata -cnotmatch '^[0-9a-f]{64}$')) -or
    $review.manifest -cnotmatch '^[0-9a-f]{64}$' -or $review.candidate -cnotmatch '^[0-9a-f]{64}$' -or
    $review.source -cnotmatch '^[0-9a-f]{64}$') {
    throw 'Invalid release approval request.'
}
$session=(Get-Process -Id $PID).SessionId
if ($session -eq 0 -or -not [Environment]::UserInteractive) {throw 'Open promotion from your Windows desktop.'}
$owner=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$explorer=@(Get-CimInstance Win32_Process -Filter "Name='explorer.exe' AND SessionId=$session" | ForEach-Object {
    (Invoke-CimMethod -InputObject $_ -MethodName GetOwnerSid).Sid
})
if ($owner -notin $explorer) {throw 'Approval requires the signed-in Windows desktop owner.'}
Add-Type -AssemblyName System.Windows.Forms
$channelName=if ($review.channel -ceq 'beta') {'内测版'} else {'正式版'}
$parts=@("发布 Reduction $($review.version) 到$channelName？","",
    "渠道地址    $($review.url)","Android 构建号    $($review.code)",
    "开发候选    $($review.candidate)","构建源码 SHA-256    $($review.source)","Android SHA-256    $($review.android)",
    "发布清单 SHA-256    $($review.manifest)")
if ($androidOnly) {
    $title = 'Reduction 手机发布确认'
    $parts += @('', '同意会向当前手机正式版的更新渠道发布上述 Android 安装包及升级补丁。')
} else {
    $title = 'Reduction 双端发布确认'
    $parts += @("Windows SHA-256    $($review.windows)", "Windows 发布信息 SHA-256    $($review.windowsMetadata)", '', '同意会向这个渠道发布上述两个安装包。')
    if ($null -ne $review.metadataRoute) {
        if ($review.channel -cne 'stable' -or $review.url -cne 'https://ai.7-sunday.com/Reduction/manifest.json' -or
            $review.directory -cne '/var/www/Reduction' -or $review.metadataRoute.helperSha256 -cnotmatch '^[0-9a-f]{64}$' -or
            $review.metadataRoute.configSha256 -cnotmatch '^[0-9a-f]{64}$') { throw 'Invalid stable metadata route request.' }
        $parts += @("若公开下载路径缺失，同意为本版 /Reduction/release-$($review.version).json 开通 GET 和 HEAD。",
            "路由程序    $($review.metadataRoute.helper)", "路由程序 SHA-256    $($review.metadataRoute.helperSha256)",
            "原站配置 SHA-256    $($review.metadataRoute.configSha256)")
    }
}
$result=[Windows.Forms.MessageBox]::Show(($parts -join [Environment]::NewLine),
    $title,[Windows.Forms.MessageBoxButtons]::YesNo,
    [Windows.Forms.MessageBoxIcon]::Question,[Windows.Forms.MessageBoxDefaultButton]::Button2)
if ($result -ne [Windows.Forms.DialogResult]::Yes) { exit 2 }
[pscustomobject]@{manifest=$review.manifest;channel=$review.channel;windowsMetadata=$review.windowsMetadata;sid=$owner} | ConvertTo-Json -Compress
