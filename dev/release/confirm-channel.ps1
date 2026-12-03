# Called only on an explicit promotion request, on the release owner's Windows desktop.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$ReviewFile)
$ErrorActionPreference='Stop'
$reviewBytes=[IO.File]::ReadAllBytes($ReviewFile)
$review=[Text.Encoding]::UTF8.GetString($reviewBytes) | ConvertFrom-Json
$reviewHasher=[Security.Cryptography.SHA256]::Create()
try {$reviewHash=[BitConverter]::ToString($reviewHasher.ComputeHash($reviewBytes)).Replace("-", "").ToLowerInvariant()} finally {$reviewHasher.Dispose()}
$androidOnly = $null -ne $review.platforms -and @($review.platforms).Count -eq 1 -and $review.platforms[0] -ceq 'android'
if ($null -ne $review.platforms -and (-not $androidOnly -or $review.channel -cne 'stable' -or
        $null -ne $review.windows -or $null -ne $review.windowsMetadata)) {
    throw 'Invalid platform selection.'
}
if ($review.channel -cnotin @('beta','stable','trial') -or $review.version -notmatch '^\d+\.\d+\.\d+$' -or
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
$channelName=switch ($review.channel) { 'beta' {'内测版'} 'trial' {'试用版'} default {'正式版'} }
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

}
if ($null -ne $review.metadataRoute) { throw 'Historical route approvals are read-only in this publisher.' }
if ($null -ne $review.publication) {
    $publication=$review.publication
    $uri=[Uri]$review.url
    $prefix=$uri.AbsolutePath.Substring(0,$uri.AbsolutePath.Length-'manifest.json'.Length)
    if ($publication.schema -ne 1 -or $publication.channel -cne $review.channel -or
        $publication.version -cne $review.version -or $publication.url -cne $review.url) {
        throw 'Invalid sealed publication declaration.'
    }
    $seen=@{}
    foreach ($artifact in $publication.artifacts) {
        if ($artifact.name -cnotmatch '^[A-Za-z0-9][A-Za-z0-9._-]*$' -or
            $artifact.path -cne ($prefix+$artifact.name) -or $artifact.sha256 -cnotmatch '^[0-9a-f]{64}$' -or
            $artifact.size -le 0 -or $seen.ContainsKey($artifact.path)) {
            throw 'Invalid exact public artifact.'
        }
        $seen[$artifact.path]=$true
        $parts += "公开 GET / HEAD    $($artifact.path)"
    }
    if (!$seen.ContainsKey($prefix+'manifest.json')) { throw 'Missing channel manifest route.' }
}
if ($null -ne $review.downloadProtocol) {
    if ($review.downloadProtocol -cne 'reduction-public-downloads-v1' -or $review.publicRoot -cnotmatch '^/') {
        throw 'Invalid sealed public projection.'
    }
    $parts += @("历史渠道目录    $($review.directory)", "公开投影目录    $($review.publicRoot)")
}
if ($null -ne $review.routeUpdate) {
    $route=$review.routeUpdate
    $toolNames=@('publish-routes.py','release_protocol.py','public_routes.py','proxy_config.py','public_projection.py','public_migration.py')
    if ($null -eq $review.publication -or $route.schema -ne 1 -or
        $route.helper -cnotmatch '^/[A-Za-z0-9_./-]+/publish-routes[.]py$' -or
        $route.configSha256 -cnotmatch '^[0-9a-f]{64}$' -or @($route.tools.PSObject.Properties).Count -ne $toolNames.Count) {
        throw 'Invalid release route configuration approval.'
    }
    $parts += @('', '同意由本次封存程序初始化声明的公开投影，并核对、开通以上精确下载路径。', "原代理配置 SHA-256    $($route.configSha256)")
    foreach ($name in $toolNames) {
        if ($route.tools.$name -cnotmatch '^[0-9a-f]{64}$') { throw 'Invalid frozen route program digest.' }
        $parts += "$name SHA-256    $($route.tools.$name)"
    }
}

if ($null -ne $review.migration) {
    $migration=$review.migration
    if ($null -eq $review.routeUpdate -or $migration.schema -ne 1 -or
        $migration.planSha256 -cnotmatch '^[0-9a-f]{64}$' -or
        $migration.config.sha256 -cne $review.routeUpdate.configSha256 -or
        $migration.fragment.sha256 -cnotmatch '^[0-9a-f]{64}$' -or $migration.blockSha256 -cnotmatch '^[0-9a-f]{64}$') {
        throw 'Invalid sealed historical route migration.'
    }
    $parts += @('', '同意退休已核对的旧宽下载规则，并保留已批准历史资产的精确路径。',
        "迁移计划 SHA-256    $($migration.planSha256)",
        "旧片段 SHA-256    $($migration.fragment.sha256)", "退休块 SHA-256    $($migration.blockSha256)",
        "历史原封存数量    $(@($migration.history).Count)", "保留路径数量    $(@($migration.retained).Count)",
        "全部历史原字节、保留路径和摘要    $ReviewFile")
}
$result=[Windows.Forms.MessageBox]::Show(($parts -join [Environment]::NewLine),
    $title,[Windows.Forms.MessageBoxButtons]::YesNo,
    [Windows.Forms.MessageBoxIcon]::Question,[Windows.Forms.MessageBoxDefaultButton]::Button2)
if ($result -ne [Windows.Forms.DialogResult]::Yes) { exit 2 }
[pscustomobject]@{manifest=$review.manifest;channel=$review.channel;windowsMetadata=$review.windowsMetadata;reviewSha256=$reviewHash;sid=$owner} | ConvertTo-Json -Compress
