[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Java,
    [Parameter(Mandatory)][string]$Library
)
$ErrorActionPreference='Stop'
$relayMainClass='com.mindtravel.reduction.platform.relaysupervisor.RelayMainKt'
$classpath=$Library.TrimEnd('\')+'\*'

function Get-WindowsPreferredAddress([string]$Alias) {
    $address=@(Get-NetIPAddress -AddressFamily IPv4 -InterfaceAlias $Alias -ErrorAction SilentlyContinue |
        Where-Object {$_.AddressState -eq 'Preferred'} |
        Select-Object -First 1 -ExpandProperty IPAddress)
    if(!$address.Count){return $null}
    return [string]$address[0]
}

function Get-KotlinSourceAddress([string]$Alias) {
    $output=@(& $Java '-Dfile.encoding=UTF-8' '-cp' $classpath $relayMainClass '--operation' 'SourceAddress' '--interface-alias' $Alias)
    if($LASTEXITCODE -ne 0){throw ("Kotlin source-address lookup failed for '$Alias'.")}
    $lines=@($output | Where-Object {"$_" -ne ''})
    if(!$lines.Count){throw ("Kotlin source-address lookup printed nothing for '$Alias'.")}
    try {$parsed=$lines[-1] | ConvertFrom-Json} catch {throw ("Kotlin source-address lookup printed invalid JSON for '$Alias': " + $lines[-1])}
    if($null -eq $parsed.PSObject.Properties['sourceAddress']){
        throw ("Kotlin source-address lookup omitted sourceAddress for '$Alias': " + $lines[-1])
    }
    return $parsed.sourceAddress
}

$loopback=Get-NetIPAddress -IPAddress '127.0.0.1' -AddressFamily IPv4 -ErrorAction SilentlyContinue | Select-Object -First 1
if(!$loopback){throw 'Windows reports no loopback interface alias.'}
$aliases=[Collections.Generic.List[string]]::new()
$aliases.Add([string]$loopback.InterfaceAlias)
foreach($entry in @(Get-NetIPAddress -AddressFamily IPv4 | Where-Object {$_.AddressState -eq 'Preferred'})){
    $alias=[string]$entry.InterfaceAlias
    if(!$aliases.Contains($alias)){$aliases.Add($alias)}
}

$differences=@()
foreach($alias in $aliases){
    $expected=Get-WindowsPreferredAddress $alias
    $actual=Get-KotlinSourceAddress $alias
    if("$expected" -cne "$actual"){
        $differences+=("'{0}': Windows='{1}' Kotlin='{2}'" -f $alias,"$expected","$actual")
    }
}
if($differences.Count){
    throw ("Relay source address differs from Windows:`n" + ($differences -join "`n"))
}
Write-Output ("PASS relay source address matches Windows for {0} aliases" -f $aliases.Count)
