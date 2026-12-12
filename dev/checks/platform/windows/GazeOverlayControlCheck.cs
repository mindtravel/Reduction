using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows;
using System.Windows.Automation.Peers;
using System.Windows.Automation.Provider;
using System.Windows.Interop;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

class GazeOverlayControlCheck {
    [StructLayout(LayoutKind.Sequential)]
    struct Pixel {
        public int X, Y;
        public Pixel(Point point) { X = (int)Math.Round(point.X); Y = (int)Math.Round(point.Y); }
    }
    [StructLayout(LayoutKind.Sequential)]
    struct Bounds { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] static extern IntPtr WindowFromPoint(Pixel point);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern bool IsChild(IntPtr parent, IntPtr child);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr handle);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr handle);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr handle, out Bounds bounds);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr handle, StringBuilder title, int size);
    [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr handle, uint message, IntPtr wParam, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr handle, uint message, IntPtr wParam, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr handle, IntPtr after, int x, int y, int cx, int cy, uint flags);

    static void Require(bool ok, string message) { if (!ok) throw new InvalidOperationException(message); }
    static string Title(IntPtr handle) {
        var text = new StringBuilder(128);
        GetWindowText(handle, text, text.Capacity);
        return text.ToString();
    }
    static void Dispatch() {
        Dispatcher.CurrentDispatcher.Invoke(DispatcherPriority.ApplicationIdle, new Action(delegate {}));
    }
    static IntPtr Handle(Window window) { return new WindowInteropHelper(window).Handle; }
    static IEnumerable<AutomationPeer> Peers(AutomationPeer root) {
        yield return root;
        foreach (var child in root.GetChildren() ?? new List<AutomationPeer>())
            foreach (var descendant in Peers(child)) yield return descendant;
    }
    static Window Display() {
        return Application.Current.Windows.Cast<Window>().Single(w => w.Title == "Reduction 眼动结果" && w.IsVisible);
    }
    static Window[] ResultWindows(Window display) {
        return new[] { display }.Concat(display.OwnedWindows.Cast<Window>().Where(w => w.IsVisible)).ToArray();
    }
    static IInvokeProvider StopTarget(Window display) {
        foreach (var window in ResultWindows(display)) {
            window.UpdateLayout();
            var root = UIElementAutomationPeer.CreatePeerForElement(window);
            foreach (var peer in Peers(root)) {
                if (peer.GetAutomationControlType() != AutomationControlType.Button || peer.GetName() != "停止眼动调试") continue;
                var invoke = peer.GetPattern(PatternInterface.Invoke) as IInvokeProvider;
                var target = peer as UIElementAutomationPeer;
                if (invoke == null || target == null || peer.IsOffscreen() || !peer.IsEnabled()) continue;
                var point = peer.GetClickablePoint();
                if (Double.IsNaN(point.X) || Double.IsNaN(point.Y)) continue;
                var receiver = WindowFromPoint(new Pixel(point));
                var hwnd = Handle(window);
                if (receiver != hwnd && !IsChild(hwnd, receiver)) continue;
                var hit = window.InputHitTest(window.PointFromScreen(point)) as DependencyObject;
                if (hit == target.Owner || (hit != null && target.Owner.IsAncestorOf(hit))) {
                    // WM_MOUSEACTIVATE must allow the click without activating even on a non-input desktop.
                    Require(SendMessage(hwnd, 0x0021, hwnd, new IntPtr(0x02010001)).ToInt64() == 3,
                        "The stop button would activate its window.");
                    return invoke;
                }
            }
        }
        throw new InvalidOperationException("No named stop button receives pointer input and supports Invoke.");
    }

    // The test never dispatches mouse or keyboard input to the desktop. The backdrop
    // runs in another process so same-thread transparency alone cannot pass the test.
    sealed class Backdrop : Forms.Form {
        protected override bool ShowWithoutActivation { get { return true; } }
        protected override Forms.CreateParams CreateParams {
            get { var options = base.CreateParams; options.ExStyle |= 0x08000000; return options; }
        }
    }
    static void RunBackdrop(string[] args) {
        using (var form = new Backdrop { FormBorderStyle = Forms.FormBorderStyle.None, ShowInTaskbar = false,
            TopMost = true, Text = "Fixture 0", StartPosition = Forms.FormStartPosition.Manual }) {
            var button = new Forms.Button { Text = "Fixture", Dock = Forms.DockStyle.Fill };
            int clicks = 0;
            button.Click += delegate { form.Text = "Fixture " + (++clicks); };
            form.Controls.Add(button);
            form.Shown += delegate {
                SetWindowPos(form.Handle, new IntPtr(-1), Int32.Parse(args[1]), Int32.Parse(args[2]),
                    Int32.Parse(args[3]), Int32.Parse(args[4]), 0x0010);
                Console.WriteLine(form.Handle.ToInt64() + " " + button.Handle.ToInt64());
                Console.Out.Flush();
            };
            using (var lifetime = new Forms.Timer { Interval = 15000 }) {
                lifetime.Tick += delegate { form.Close(); };
                lifetime.Start();
                Forms.Application.Run(form);
            }
        }
    }
    static void ClickBackdrop(Point point, IntPtr button, IntPtr form, ref int clicks, string label) {
        var target = WindowFromPoint(new Pixel(point));
        Require(target == button, label + " did not pass through to the other process's fixture button.");
        SendMessage(button, 0x00F5, IntPtr.Zero, IntPtr.Zero); // BM_CLICK, only after checking the exact receiver.
        Require(Title(form) == "Fixture " + (++clicks), label + " click was not received by the fixture.");
    }
    static IntPtr MarkerAt(Point point) {
        var p = new Pixel(point);
        foreach (var source in PresentationSource.CurrentSources.OfType<HwndSource>()) {
            var hwnd = source.Handle;
            Bounds r;
            if (Title(hwnd) == "Reduction 注视点" && IsWindowVisible(hwnd) && GetWindowRect(hwnd, out r) &&
                r.Left <= p.X && p.X < r.Right && r.Top <= p.Y && p.Y < r.Bottom) return hwnd;
        }
        throw new InvalidOperationException("No visible gaze marker was placed at the synthetic point.");
    }
    static void CheckOverlay() {
        // Size the synthetic fixture from the actual display, including a strip below it for the gaze marker.
        Bounds box;
        var measuring = new GazeResultOverlay(delegate {});
        try {
            measuring.Update("", "idle", null, null);
            Require(GetWindowRect(Handle(Display()), out box), "Cannot locate the native result display.");
        } finally { measuring.Close(); }
        var info = new ProcessStartInfo(Process.GetCurrentProcess().MainModule.FileName,
            String.Format(CultureInfo.InvariantCulture, "--backdrop {0} {1} {2} {3}", box.Left - 4, box.Top - 4,
                box.Right - box.Left + 8, box.Bottom - box.Top + 65)) {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true
        };
        using (var process = Process.Start(info)) {
            IntPtr form = IntPtr.Zero;
            try {
                var ready = process.StandardOutput.ReadLineAsync();
                Require(ready.Wait(5000) && !String.IsNullOrEmpty(ready.Result), "Backdrop process did not initialize.");
                var handles = ready.Result.Split(' ');
                form = new IntPtr(Int64.Parse(handles[0]));
                var button = new IntPtr(Int64.Parse(handles[1]));
                var markerPoint = new Point((box.Left + box.Right) / 2, box.Bottom + 28);
                int clicks = 0, stops = 0;
                ClickBackdrop(markerPoint, button, form, ref clicks, "Positive control");
                GazeResultOverlay overlay = null;
                var owned = new HashSet<IntPtr>();
                overlay = new GazeResultOverlay(delegate { stops++; overlay.Hide(); });
                try {
                    foreach (var state in new[] { "idle", "tracking" }) {
                        bool tracking = state == "tracking";
                        if (tracking) overlay.Update("webgazer", state, .25, .60, markerPoint);
                        else overlay.Update("", state, null, null);
                        Dispatch();
                        var display = Display();
                        var group = ResultWindows(display).Select(Handle).ToList();
                        var expected = tracking ? "跟踪中" : "等待启动";
                        Require(Peers(UIElementAutomationPeer.CreatePeerForElement(display)).Any(p => p.GetName() == expected),
                            "Unexpected result state, expected " + expected);
                        var invoke = StopTarget(display);
                        ClickBackdrop(display.PointToScreen(new Point(20, display.ActualHeight / 2)),
                            button, form, ref clicks, state + " result text");
                        if (tracking) {
                            group.Add(MarkerAt(markerPoint));
                            ClickBackdrop(markerPoint, button, form, ref clicks, "Tracking dot");
                        }
                        foreach (var hwnd in group) owned.Add(hwnd);
                        Require(!group.Contains(GetForegroundWindow()), "Showing gaze results took foreground focus.");
                        int before = stops;
                        invoke.Invoke();
                        Dispatch();
                        Require(stops == before + 1, state + " stop click did not invoke exactly one callback.");
                        Require(group.All(h => !IsWindowVisible(h)), "Stopping did not hide every result surface.");
                        Require(!group.Contains(GetForegroundWindow()), "Stopping gaze results took foreground focus.");
                    }
                } finally { overlay.Close(); }
                Dispatch();
                Require(owned.All(h => !IsWindow(h)), "Closing the overlay left a native handle alive.");
            } finally {
                if (form != IntPtr.Zero) PostMessage(form, 0x0010, IntPtr.Zero, IntPtr.Zero);
                if (!process.WaitForExit(2000)) { process.Kill(); process.WaitForExit(); }
            }
        }
    }
    [STAThread] static int Main(string[] args) {
        try {
            Require(Environment.UserInteractive, "An interactive Windows desktop is required.");
            if (args.Length == 0) return NativeTestDesktop.Run(Process.GetCurrentProcess().MainModule.FileName, "--check");
            if (args.Length == 5 && args[0] == "--backdrop") { RunBackdrop(args); return 0; }
            Require(args.SequenceEqual(new[] { "--check" }), "Invalid probe arguments.");
            new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            CheckOverlay();
            Console.WriteLine("Verified idle and tracking stop, click-through, focus and native window cleanup.");
            return 0;
        } catch (Exception e) { Console.Error.WriteLine(e); return 1; }
    }
}
