$ErrorActionPreference = 'Stop'
# LOCAL is deny-only in the workspace token. The conditional ACE also requires this user's SID.
$root = Join-Path $env:USERPROFILE '.reduction-mcp-accounts'
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
function Protect-AccountItem([string]$Path) {
    $item = Get-Item -Force -LiteralPath $Path
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Unexpected account link' }
    $flags = if ($item.PSIsContainer) { 'OICI' } else { '' }
    $acl = Get-Acl -LiteralPath $Path
    if ($acl.Sddl -like "*XA;*;$sid;(Member_of {SID(S-1-2-0)})*" -and $acl.AreAccessRulesProtected) { return }
    $acl.SetSecurityDescriptorSddlForm("D:P(A;$flags;FA;;;SY)(XA;$flags;FA;;;$sid;(Member_of {SID(S-1-2-0)}))",[Security.AccessControl.AccessControlSections]::Access)
    Set-Acl -LiteralPath $Path -AclObject $acl
}
New-Item -ItemType Directory -Force -Path $root | Out-Null
Protect-AccountItem $root
foreach ($id in 'xhs','outlook') {
    $folder = Join-Path $root $id
    New-Item -ItemType Directory -Force -Path $folder | Out-Null
    Protect-AccountItem $folder
}
Set-Content -LiteralPath "$root\probe" -Value 'account-isolation' -Encoding Ascii
$old = Join-Path $env:LOCALAPPDATA 'ReductionMCP\xhs\cookies.json'
$new = Join-Path $root 'xhs\cookies.json'
if (Test-Path -LiteralPath $old) {
    Protect-AccountItem $old
    if (-not (Test-Path -LiteralPath $new)) {
        Move-Item -LiteralPath $old -Destination $new
        if ((Get-Acl -LiteralPath $new).Sddl -notmatch "Member_of") { throw "Account migration ACL mismatch" }
    }
}
