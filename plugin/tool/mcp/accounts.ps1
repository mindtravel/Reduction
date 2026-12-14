param(
    [Parameter(Mandatory=$true)][string]$Root,
    [Parameter(Mandatory=$true)][string[]]$Folders,
    [Parameter(Mandatory=$true)][string]$ProbePath,
    [Parameter(Mandatory=$true)][string]$ProbeValue
)
$ErrorActionPreference = 'Stop'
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
New-Item -ItemType Directory -Force -Path $Root | Out-Null
Protect-AccountItem $Root
foreach ($id in $Folders) {
    if (!$id) { continue }
    $folder = Join-Path $Root $id
    New-Item -ItemType Directory -Force -Path $folder | Out-Null
    Protect-AccountItem $folder
}
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $ProbePath) | Out-Null
Set-Content -LiteralPath $ProbePath -Value $ProbeValue -Encoding Ascii
