// Run through pet-tray.ps1: only a copied shell, synthetic loopback service and isolated profile are used.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

static class PetTrayCheck {
  const BindingFlags Any = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
  [StructLayout(LayoutKind.Sequential)] struct IconId { public uint bytes; public IntPtr window; public uint id; public Guid guid; }
  [StructLayout(LayoutKind.Sequential)] struct Bounds { public int left, top, right, bottom; }
  [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] struct IconData {
    public uint bytes; public IntPtr window; public uint id, flags, callback; public IntPtr icon;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string tip;
    public uint state, stateMask;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string info;
    public uint version;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string title;
    public uint infoFlags; public Guid guid; public IntPtr balloon;
  }
  delegate bool EnumWindow(IntPtr window, IntPtr context);
  [DllImport("user32.dll")] static extern bool EnumWindows(EnumWindow callback, IntPtr context);
  [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint owner);
  [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern uint RegisterWindowMessage(string name);
  [DllImport("shell32.dll", CharSet = CharSet.Unicode)] static extern bool Shell_NotifyIcon(uint action, ref IconData icon);
  [DllImport("shell32.dll")] static extern int Shell_NotifyIconGetRect(ref IconId identifier, out Bounds rectangle);

  static void Require(bool value, string why) { if (!value) throw new InvalidOperationException(why); }
  static int Query(IconId item) { Bounds rect; return Shell_NotifyIconGetRect(ref item, out rect); }
  static List<IconId> Icons() {
    uint pid = (uint)Process.GetCurrentProcess().Id;
    var found = new List<IconId>();
    EnumWindows(delegate(IntPtr window, IntPtr unused) {
      uint owner; GetWindowThreadProcessId(window, out owner);
      if (owner == pid) for (uint id = 0; id <= 32; id++) {
        var item = new IconId { bytes = (uint)Marshal.SizeOf(typeof(IconId)), window = window, id = id };
        if (Query(item) == 0) found.Add(item);
      }
      return true;
    }, IntPtr.Zero);
    return found;
  }

  static void VerifyPanelCallbacks(Assembly assembly, string service, string profile) {
    var type = assembly.GetType("Panel",true);
    var panel = Activator.CreateInstance(type,true);
    var accept = type.GetMethod("AcceptInitialization",Any);
    Require(accept != null,"Panel initialization must validate its current view before reporting failure");
    int failures = 0;
    type.GetField("Failed").SetValue(panel,new Action<string>(why => failures++));
    type.GetField("SizeFile").SetValue(panel,Path.Combine(profile,"probe-panel-size.txt"));
    type.GetMethod("Build",Any).Invoke(panel,new object[] {service,Path.Combine(profile,"failure-view")});
    var old = type.GetField("view",Any).GetValue(panel);
    Require(old != null,"Running panel was not constructed");
    Require(!(bool)accept.Invoke(panel,new object[] {old,false,"E_ABORT during normal startup"}) && failures == 1,
      "A running panel failed without reporting its error");
    type.GetMethod("Build",Any).Invoke(panel,new object[] {service,Path.Combine(profile,"replacement-view")});
    var current = type.GetField("view",Any).GetValue(panel);
    Require(current != null && !Object.ReferenceEquals(old,current),"Panel retry did not create a distinct view");
    Require(!(bool)accept.Invoke(panel,new object[] {old,false,"late E_ABORT from old view"}) && failures == 1,
      "An obsolete view reported a new panel failure");
    Require(Object.ReferenceEquals(current,type.GetField("view",Any).GetValue(panel)),"Old callback destroyed the replacement view");
    type.GetMethod("Close").Invoke(panel,new object[0]);
    Require(!(bool)accept.Invoke(panel,new object[] {current,false,"late E_ABORT after Close"}) && failures == 1,
      "Closing panel forwarded an aborted initialization");
    Console.WriteLine("PASS running initialization failures report once; obsolete and closed views cannot report or replace panel state");
  }

  static void VerifyActions(Assembly assembly) {
    int restored = 0, opened = 0, hidden = 0, exited = 0;
    var type = assembly.GetType("PetTray", true);
    var tray = (IDisposable)Activator.CreateInstance(type, new object[] {
      new Action(() => restored++), new Action(() => opened++), new Action(() => hidden++), new Action(() => exited++)
    });
    var icon = (Forms.NotifyIcon)type.GetField("icon", Any).GetValue(tray);
    using (tray) {
      Require(icon.Visible && icon.Icon != null && icon.Text == "Reduction 正在后台运行", "Reduction tray identity is absent");
      var items = icon.ContextMenuStrip.Items.OfType<Forms.ToolStripMenuItem>().ToArray();
      Require(items.Select(i => i.Text).SequenceEqual(new[] { "找回桌宠", "打开主面板", "隐藏桌宠", "退出 Reduction" }), "Tray menu actions changed");
      var click = typeof(Forms.NotifyIcon).GetMethod("OnMouseClick", Any);
      click.Invoke(icon, new object[] { new Forms.MouseEventArgs(Forms.MouseButtons.Right, 1, 0, 0, 0) });
      Require(restored == 0, "Right click unexpectedly restored the pet");
      click.Invoke(icon, new object[] { new Forms.MouseEventArgs(Forms.MouseButtons.Left, 1, 0, 0, 0) });
      foreach (var item in items) item.PerformClick();
      Require(restored == 2 && opened == 1 && hidden == 1 && exited == 1, "Tray actions did not dispatch correctly");
    }
    Require(!icon.Visible, "Disposed NotifyIcon remains visible");
    Console.WriteLine("PASS tray identity, left click, four menu actions and disposal");
  }

  // A tiny synthetic service avoids any production backend, model calls or library access.
  sealed class Fixture : IDisposable {
    readonly TcpListener listener = new TcpListener(IPAddress.Loopback, 0);
    volatile bool stopped;
    public readonly string Origin;
    public Fixture() {
      listener.Start(); Origin = "http://127.0.0.1:" + ((IPEndPoint)listener.LocalEndpoint).Port;
      new Thread(delegate() {
        while (!stopped) try {
          var client = listener.AcceptTcpClient();
          ThreadPool.QueueUserWorkItem(delegate { Serve(client); });
        } catch (SocketException) { if (!stopped) throw; }
      }) { IsBackground = true }.Start();
    }
    static void Serve(TcpClient client) {
      using (client) try {
        client.ReceiveTimeout = client.SendTimeout = 3000;
        using (var stream = client.GetStream()) using (var reader = new StreamReader(stream, Encoding.ASCII, false, 1024, true)) {
          string first = reader.ReadLine(), line;
          while (!String.IsNullOrEmpty(line = reader.ReadLine())) { }
          bool state = first != null && first.StartsWith("GET /pet ", StringComparison.Ordinal);
          string body = state ? "{\"state\":\"idle\",\"lineId\":0,\"line\":\"\",\"skin\":\"handwritten_letter\"}" : "<!doctype html><title>Reduction tray fixture</title><p>Synthetic tray check</p>";
          byte[] payload = Encoding.UTF8.GetBytes(body);
          byte[] header = Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: " + (state ? "application/json" : "text/html") + "; charset=utf-8\r\nContent-Length: " + payload.Length + "\r\n\r\n");
          stream.Write(header, 0, header.Length); stream.Write(payload, 0, payload.Length);
        }
      } catch (IOException) { }
    }
    public void Dispose() { stopped = true; listener.Stop(); }
  }

  [STAThread] static int Main(string[] args) {
    try {
      Require(args.Length == 1 || args.Length == 2 && args[1] == "--initializing-quit", "Pass the isolated ReductionPet.exe and optional --initializing-quit");
      bool initializingQuit = args.Length == 2;
      string exe = Path.GetFullPath(args[0]), directory = Path.GetDirectoryName(exe);
      Require(String.Equals(directory, AppDomain.CurrentDomain.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar), StringComparison.OrdinalIgnoreCase), "Probe and shell must share the isolated installation");
      Require(!String.IsNullOrEmpty(Environment.GetEnvironmentVariable("REDUCTION_DATA_DIR")), "An isolated profile is required");
      var assembly = Assembly.LoadFrom(exe);
      VerifyActions(assembly);
      var type = assembly.GetType("Pet", true);
      var pet = Activator.CreateInstance(type, true);
      Func<string, object> field = name => type.GetField(name, Any).GetValue(pet);
      Action<string> call = name => type.GetMethod(name, Any).Invoke(pet, new object[0]);
      string installId = Guid.NewGuid().ToString("N");
      string petData = Path.Combine(Environment.GetEnvironmentVariable("REDUCTION_DATA_DIR"), "pet");
      bool first;
      using (var mutex = new Mutex(true, "ReductionPet-" + installId, out first))
      using (var panelAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetPanel-" + installId))
      using (var petAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetRestore-" + installId))
      using (var fixture = new Fixture()) {
        Require(first, "Isolated single-instance identity was already in use");
        type.GetField("PanelAsked", BindingFlags.Static | BindingFlags.NonPublic).SetValue(null, panelAsked);
        type.GetField("PetAsked", BindingFlags.Static | BindingFlags.NonPublic).SetValue(null, petAsked);
        var timer = new DispatcherTimer(DispatcherPriority.ApplicationIdle) { Interval = TimeSpan.FromMilliseconds(200) };
        int phase = 0;
        Exception failure = null;
        IconId icon = new IconId();
        Window original = null;
        IntPtr originalHandle = IntPtr.Zero;
        DateTime deadline = DateTime.UtcNow.AddSeconds(25);
        var quitRequested = new ManualResetEvent(false);
        var finished = new ManualResetEvent(false);
        var quitClock = new Stopwatch();
        // Startup/normal operations have 25s. Quit has its own 10s budget (8s capture lease + UI cleanup).
        new Thread(delegate() {
          quitRequested.WaitOne();
          if (!finished.WaitOne(10000)) {
            Console.Error.WriteLine("FAIL native quit exceeded its separate 10 second budget");
            Environment.Exit(1);
          }
        }) { IsBackground = true }.Start();
        Action requestQuit = delegate { quitClock.Start(); quitRequested.Set(); call("QuitFromTray"); };
        Action<bool, string> checkWindow = delegate(bool visible, string label) {
          var window = (Window)field("window");
          Require(Object.ReferenceEquals(window, original) && new WindowInteropHelper(window).Handle == originalHandle, label + ": original window was replaced");
          Require(window.IsVisible == visible && (bool)field("hiddenToTray") == !visible, label + ": unexpected visibility/state");
          Require(Query(icon) == 0 && Icons().Count == 1, label + ": tray icon disappeared or duplicated");
        };
        timer.Tick += delegate {
          try {
            Require(DateTime.UtcNow < deadline, "Tray behavior check timed out in phase " + phase);
            var window = (Window)field("window");
            if (window == null || Application.Current == null) return;
            if (phase == 0) {
              if (!window.IsVisible || Icons().Count != 1) return;
              original = window; originalHandle = new WindowInteropHelper(window).Handle; icon = Icons()[0];
              if (initializingQuit) {
                VerifyPanelCallbacks(assembly,fixture.Origin,petData);
                call("OpenPanel");
                var panel = field("panel");
                var panelType = panel.GetType();
                var pending = panelType.GetField("view",Any).GetValue(panel);
                Require(pending != null && pending.GetType().GetProperty("CoreWebView2").GetValue(pending,null) == null,
                  "The startup-quit test must close a genuinely unfinished WebView initialization");
                var report = (Action<string>)panelType.GetField("Failed").GetValue(panel);
                requestQuit();
                Require(field("lifetime").ToString() != "Running", "Quit did not enter its explicit lifecycle state immediately");
                Require((bool)panelType.GetField("leaving",Any).GetValue(panel) && panelType.GetField("view",Any).GetValue(panel) == null,
                  "Panel was not invalidated before asynchronous capture shutdown");
                Require(!(bool)panelType.GetMethod("AcceptInitialization",Any).Invoke(panel,new object[] {pending,false,"HRESULT 0x80004004 E_ABORT"}),
                  "Late aborted initialization was accepted after Quit");
                report("late E_ABORT while Quitting"); // The actual production failure handler must not show a modal or launch a browser.
                call("OpenPanel");
                Require(panelType.GetField("view",Any).GetValue(panel) == null,"Quit allowed the panel to be rebuilt");
                Console.WriteLine("PASS requested quit with CoreWebView2 still null; late E_ABORT was ignored and panel reopening was refused");
                phase = 5; timer.Stop(); return;
              }
              // Simulate Explorer losing only this isolated test icon; never restart the user's shell.
              var data = new IconData { bytes = (uint)Marshal.SizeOf(typeof(IconData)), window = icon.window, id = icon.id };
              Require(Shell_NotifyIcon(2, ref data) && Query(icon) != 0, "Could not remove the isolated test icon");
              SendMessage(icon.window, RegisterWindowMessage("TaskbarCreated"), IntPtr.Zero, IntPtr.Zero);
              Require(Query(icon) == 0 && Icons().Count == 1, "TaskbarCreated did not restore the lost Shell registration");
              Console.WriteLine("PASS taskbar recreation restores a lost icon registration");
              call("HideToTray"); checkWindow(false, "Hide");
            } else if (phase == 1) {
              checkWindow(false, "Hidden poll"); call("RestoreFromTray"); checkWindow(true, "Restore");
              Console.WriteLine("PASS hiding preserves original window and Shell icon; restore returns the same instance");
            } else if (phase == 2) {
              window.Close(); checkWindow(false, "Window.Close"); call("RestoreFromTray");
              SendMessage(originalHandle, 0x10, IntPtr.Zero, IntPtr.Zero); checkWindow(false, "WM_CLOSE"); call("RestoreFromTray");
              SendMessage(originalHandle, 0x112, new IntPtr(0xf060), IntPtr.Zero);
            } else if (phase == 3) {
              checkWindow(false, "SC_CLOSE");
              Console.WriteLine("PASS Window.Close, WM_CLOSE and SC_CLOSE hide without losing the tray");
              call("OpenPanel"); checkWindow(true, "OpenPanel");
              var panel = field("panel");
              Require((bool)panel.GetType().GetProperty("Open").GetValue(panel, null), "OpenPanel did not open its panel");
              call("HideToTray");
              using (var second = Process.Start(new ProcessStartInfo(exe, "--url " + fixture.Origin + " --panel 1 --global-keys 0 --installation-id " + installId + " --pet-data \"" + petData + "\"") { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = directory })) {
                if (!second.WaitForExit(5000)) { second.Kill(); throw new InvalidOperationException("Duplicate launch did not exit"); }
                Require(second.ExitCode == 0, "Duplicate launch failed");
              }
            } else if (phase == 4) {
              if (!window.IsVisible) return;
              checkWindow(true, "Duplicate --panel");
              Console.WriteLine("PASS panel entry and duplicate launch restore hidden pet without duplicating its tray");
              timer.Stop(); requestQuit();
            }
            phase++;
          } catch (Exception error) {
            failure = error; timer.Stop();
            if (Application.Current != null) Application.Current.Shutdown();
          }
        };
        timer.Start();
        type.GetMethod("Run", Any).Invoke(pet, new object[] { new[] { "--url", fixture.Origin, "--skin", "handwritten_letter", "--global-keys", "0", "--pet-data", petData } });
        if (failure != null) throw failure;
        Require(phase == 5 && icon.window != IntPtr.Zero, "Shell exited before the checks completed");
        Require(Query(icon) != 0 && Icons().Count == 0, "Explicit quit left a Shell notification icon behind");
        Require(quitClock.IsRunning && quitClock.ElapsedMilliseconds < 10000,"Shutdown exceeded its independent quit budget");
        if (initializingQuit) {
          var panel = field("panel");
          ((Action<string>)panel.GetType().GetField("Failed").GetValue(panel))("late E_ABORT while Stopping");
          Require(field("lifetime").ToString() == "Stopping","Quit did not finish its stopping transition");
        }
        finished.Set();
        Console.WriteLine("PASS explicit tray quit returns from Run and removes the actual Shell icon in {0} ms",quitClock.ElapsedMilliseconds);
      }
      return 0;
    } catch (Exception error) { Console.Error.WriteLine(error); return 1; }
  }
}
