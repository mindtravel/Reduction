$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$expected = Join-Path $env:LOCALAPPDATA 'Reduction\ReductionPet.exe'
$pet = Get-Process ReductionPet | Where-Object Path -eq $expected | Select-Object -First 1
if (!$pet) { throw 'ReductionPet is not running' }
$condition = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::ProcessIdProperty, $pet.Id)
$windows = [Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Children, $condition)
$panel = $windows | Where-Object { $_.Current.Name -eq 'Reduction Panel' } | Select-Object -First 1
if (!$panel) { throw 'Reduction Panel is closed' }
$nodes = $panel.FindAll([Windows.Automation.TreeScope]::Descendants, [Windows.Automation.Condition]::TrueCondition)
$classes = @($nodes | ForEach-Object { $_.Current.ClassName })
[ordered]@{
    processId = $pet.Id
    windowHandle = $panel.Current.NativeWindowHandle
    activeTab = ($nodes | Where-Object { $_.Current.ClassName -eq 'tab active' } | Select-Object -First 1).Current.Name
    accessibleNodes = $nodes.Count
    accessibleBubbles = @($classes -match '^bubble(?: |$)').Count
    accessibleSignatures = @($classes -eq 'meta').Count
} | ConvertTo-Json -Compress
