# Interactive Windows desktop smoke. Only processes and windows created by this fixture are controlled.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class FolderPickerTestWindows {
    private delegate bool WindowVisitor(IntPtr window, IntPtr state);
    [DllImport("user32.dll")]
    private static extern bool EnumWindows(WindowVisitor callback, IntPtr state);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr window, StringBuilder title, int count);
    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr window, out uint pid);
    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")]
    public static extern bool IsWindowEnabled(IntPtr window);
    [DllImport("user32.dll")]
    public static extern IntPtr GetWindow(IntPtr window, uint command);
    [DllImport("user32.dll")]
    public static extern bool IsChild(IntPtr parent, IntPtr child);
    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool PostMessage(IntPtr target, uint message, IntPtr wParam, IntPtr lParam);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SendMessageTimeout(IntPtr target, uint message, IntPtr wParam,
        IntPtr lParam, uint flags, uint timeout, out IntPtr result);

    public static IntPtr Find(int processId, string title) {
        IntPtr found = IntPtr.Zero;
        EnumWindows(delegate(IntPtr window, IntPtr state) {
            uint pid;
            GetWindowThreadProcessId(window, out pid);
            if (pid != processId || !IsWindowVisible(window)) return true;
            var caption = new StringBuilder(256);
            GetWindowText(window, caption, caption.Capacity);
            if (caption.ToString() != title) return true;
            found = window;
            return false;
        }, IntPtr.Zero);
        return found;
    }

    public static bool AboveOwner(IntPtr dialog, IntPtr owner) {
        bool sawDialog = false, above = false;
        EnumWindows(delegate(IntPtr window, IntPtr state) {
            if (window == dialog) sawDialog = true;
            if (window != owner) return true;
            above = sawDialog;
            return false;
        }, IntPtr.Zero);
        return above;
    }

    public static bool Responsive(IntPtr window) {
        IntPtr result;
        // WM_NULL tests the fixture's message loop, without activating the panel.
        return IsWindowEnabled(window) && SendMessageTimeout(window, 0, IntPtr.Zero, IntPtr.Zero,
            2, 2000, out result) != IntPtr.Zero;
    }
}
'@

function New-FixtureProcessInfo([string]$Script) {
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($Script))
    $info = [Diagnostics.ProcessStartInfo]::new(
        "$env:SystemRoot/System32/WindowsPowerShell/v1.0/powershell.exe",
        "-NoProfile -NonInteractive -STA -EncodedCommand $encoded")
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.StandardOutputEncoding = [Text.UTF8Encoding]::new($false)
    return $info
}

$scriptFile = Join-Path $PSScriptRoot '../../../../platform/windows/resources/choose-workspace-folder.ps1'
$pickerScript = [IO.File]::ReadAllText((Resolve-Path $scriptFile))
$ownerScript = @'
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Windows.Forms
Add-Type -ReferencedAssemblies System.Windows.Forms -TypeDefinition "public class TestPanel : System.Windows.Forms.Form { protected override bool ShowWithoutActivation { get { return true; } } }"
$form = [TestPanel]::new()
$form.Text = 'Reduction Panel'
$form.ShowInTaskbar = $false
$form.Width = 280
$form.Height = 100
[Windows.Forms.Application]::Run($form)
'@
$fixtureId = [Guid]::NewGuid().ToString('N')
$fixture = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('Reduction-folder-picker-' + $fixtureId)))
$initial = $fixture.CreateSubdirectory('工作区 含空格')
$panelTitle = 'Reduction Panel'
$panel = $null
$owner = [IntPtr]::Zero
try {
    $panelInfo = New-FixtureProcessInfo $ownerScript
    $panel = [Diagnostics.Process]::Start($panelInfo)
    $panelError = $panel.StandardError.ReadToEndAsync()
    $deadline = [DateTime]::UtcNow.AddSeconds(20)
    do {
        if ($panel.HasExited) { throw "Fixture panel exited before opening. $($panelError.Result)" }
        $owner = [FolderPickerTestWindows]::Find($panel.Id, $panelTitle)
        if ($owner -ne [IntPtr]::Zero -and [FolderPickerTestWindows]::Responsive($owner)) { break }
        Start-Sleep -Milliseconds 100
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($owner -eq [IntPtr]::Zero -or ![FolderPickerTestWindows]::Responsive($owner)) {
        throw 'Could not obtain the fixture panel HWND'
    }
    foreach ($action in @('select', 'cancel')) {
        $info = New-FixtureProcessInfo $pickerScript
        $info.EnvironmentVariables['REDUCTION_PICKER_START'] = $initial.FullName
        $info.EnvironmentVariables['REDUCTION_PICKER_OWNER'] = $owner.ToInt64().ToString([Globalization.CultureInfo]::InvariantCulture)
        $process = [Diagnostics.Process]::Start($info)
        try {
            $stdout = $process.StandardOutput.ReadToEndAsync()
            $stderr = $process.StandardError.ReadToEndAsync()
            $deadline = [DateTime]::UtcNow.AddSeconds(30)
            $ready = $false
            $classes = @()
            do {
                if ($process.HasExited) { throw "Picker exited before showing its window. $($stderr.Result)" }
                # Process.MainWindowHandle skips owned top-level windows.
                $hwnd = [FolderPickerTestWindows]::Find($process.Id, '选择工作区文件夹')
                if ($hwnd -ne [IntPtr]::Zero) {
                    $window = [Windows.Automation.AutomationElement]::FromHandle($hwnd)
                    if ($window.Current.ProcessId -ne $process.Id) { throw 'Unexpected dialog process' }
                    $controls = $window.FindAll([Windows.Automation.TreeScope]::Descendants, [Windows.Automation.Condition]::TrueCondition)
                    $classes = @($controls | ForEach-Object { $_.Current.ClassName })
                    $names = @($controls | ForEach-Object { $_.Current.Name })
                    $address = @($classes -match 'Breadcrumb|Address Band') -or @($names -match '^(地址|Address)')
                    $search = @($classes -match 'Search') -or @($names -match '^(搜索|Search)')
                    $navigation = @($classes -match 'NamespaceTreeControl|ExplorerNavPane|SysTreeView32')
                    $startedAt = ($names -join ' ').Contains($initial.Name)
                    $id = if ($action -eq 'select') { '1' } else { '2' }
                    $button = $controls | Where-Object {
                        $_.Current.ClassName -eq 'Button' -and $_.Current.AutomationId -eq $id -and $_.Current.IsEnabled
                    } | Select-Object -First 1
                    if ($address -and $search -and $navigation -and $startedAt -and $null -ne $button) {
                        $ready = $true
                        break
                    }
                }
                Start-Sleep -Milliseconds 150
            } while ([DateTime]::UtcNow -lt $deadline)
            if (!$ready) { throw "Picker controls unavailable for $action. Classes: $($classes -join ',')" }
            $actualOwner = [FolderPickerTestWindows]::GetWindow($hwnd, 4) # GW_OWNER
            if ($actualOwner -ne $owner) { throw "Incorrect GW_OWNER for ${action}: expected=$owner actual=$actualOwner" }
            if (![FolderPickerTestWindows]::AboveOwner($hwnd, $owner)) { throw "Picker is behind the fixture panel during $action" }
            if ([FolderPickerTestWindows]::IsWindowEnabled($owner)) { throw "Fixture panel remained enabled during modal $action" }
            $buttonHandle = [IntPtr]$button.Current.NativeWindowHandle
            if (![FolderPickerTestWindows]::IsChild($hwnd, $buttonHandle) -or
                ![FolderPickerTestWindows]::PostMessage($buttonHandle, 0x00F5, [IntPtr]::Zero, [IntPtr]::Zero)) {
                throw 'Could not invoke the fixture-owned dialog button'
            }
            if (!$process.WaitForExit(10000)) { throw "Picker did not exit after $action" }
            if ($process.ExitCode -ne 0) { throw $stderr.Result }
            $expected = if ($action -eq 'select') { $initial.FullName } else { '' }
            if ($stdout.Result -cne $expected) { throw "Unexpected UTF-8 output on $action" }
            if ([FolderPickerTestWindows]::Find($panel.Id, $panelTitle) -ne $owner -or ![FolderPickerTestWindows]::Responsive($owner)) {
                throw "Fixture panel was not usable after $action"
            }
            Write-Output "PASS $action (GW_OWNER=$owner; dialog=$hwnd above panel; modal panel re-enabled; Explorer controls and UTF-8 result verified)"
        } finally {
            try {
                if (!$process.HasExited) { $process.Kill(); $process.WaitForExit() }
                $process.Dispose()
            } catch { Write-Warning "Folder dialog process cleanup failed: $($_.Exception.Message)" }
        }
    }
} finally {
    try {
        if ($null -ne $panel) {
            if (!$panel.HasExited) {
                if ($owner -ne [IntPtr]::Zero -and [FolderPickerTestWindows]::Find($panel.Id, $panelTitle) -eq $owner) {
                    [void][FolderPickerTestWindows]::PostMessage($owner, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)
                }
                if (!$panel.WaitForExit(2000)) { $panel.Kill(); $panel.WaitForExit() }
            }
            $panel.Dispose()
        }
    } catch { Write-Warning "Folder dialog panel cleanup failed: $($_.Exception.Message)" }
    try { if ($null -ne $initial) { $initial.Delete() } }
    catch { Write-Warning "Folder dialog initial fixture cleanup failed: $($_.Exception.Message)" }
    try { if ($null -ne $fixture) { $fixture.Delete() } }
    catch { Write-Warning "Folder dialog fixture cleanup failed: $($_.Exception.Message)" }
}
