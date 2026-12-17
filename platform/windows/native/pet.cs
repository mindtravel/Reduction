// Reduction's desktop pet: a small black hole that lives on the desktop, always on top.
// Keys come from keys.txt: hold Ctrl+Space to talk and send, hold Ctrl+Shift+Space to dictate onto the clipboard.
// Plain Space is always left for typing; F11 and Esc work only on the pet's own windows.
// Click it for the panel (cards, history, settings), drag it anywhere, right-click for the menu.
// Windows hands over the desktop picture; a pixel shader bends it round the pet.
//   ReductionPet.exe --url http://localhost:8780 [--panel 1]
//   ReductionPet.exe --snapshot <png> --pose <idle|listening|thinking|speaking|asleep> [--at <seconds>] [--skin handwritten_letter|study-rivers] [--river-art <png>]
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

// ── the keys ──────────────────────────────────────────────────────────────
// keys.txt maps actions to keys. The hook runs on its own message-loop thread: unmatched keys pass through,
// matched presses and releases are swallowed and queued in order, and a press released before a stalled UI
// handles it is dropped. Plain Space always passes through.
sealed class GlobalKeyLease : IDisposable {
  readonly Mutex gate;
  bool held;

  public GlobalKeyLease(string name) { gate = new Mutex(false, name); }

  public bool Acquire() {
    if (held) return true;
    try { held = gate.WaitOne(0); }
    catch (AbandonedMutexException) { held = true; }
    return held;
  }

  public void Release() {
    if (!held) return;
    gate.ReleaseMutex(); held = false;
  }

  public void Dispose() { Release(); gate.Dispose(); }
}

class Keys {
  [StructLayout(LayoutKind.Sequential)] struct Stroke { public uint Key, Scan, Flags, Time; public IntPtr Extra; }
  [StructLayout(LayoutKind.Sequential)] struct Msg { public IntPtr hwnd; public uint message; public UIntPtr wParam; public IntPtr lParam; public uint time; public int x, y; }
  delegate IntPtr Hook(int code, IntPtr message, IntPtr stroke);
  [DllImport("user32.dll")] static extern IntPtr SetWindowsHookEx(int kind, Hook hook, IntPtr module, uint thread);
  [DllImport("user32.dll")] static extern bool UnhookWindowsHookEx(IntPtr hook);
  [DllImport("user32.dll")] static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr message, IntPtr stroke);
  [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern IntPtr GetModuleHandle(string name);
  [DllImport("user32.dll")] static extern short GetAsyncKeyState(int key);
  [DllImport("user32.dll")] static extern bool PeekMessage(out Msg msg, IntPtr window, uint first, uint last, uint remove);
  [DllImport("user32.dll")] static extern int GetMessage(out Msg msg, IntPtr window, uint first, uint last);
  [DllImport("user32.dll")] static extern bool TranslateMessage(ref Msg msg);
  [DllImport("user32.dll")] static extern IntPtr DispatchMessage(ref Msg msg);
  [DllImport("user32.dll")] static extern bool PostThreadMessage(uint thread, uint message, IntPtr wParam, IntPtr lParam);
  [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
  public class Binding { public string Action; public int Key, Mods; public bool Hold; }
  const int Ctrl = 1, Alt = 2, Shift = 4, Win = 8;
  const uint Injected = 0x10;
  /// The actions there are, and whether each is held rather than pressed.
  public static readonly Dictionary<string, bool> Actions = new Dictionary<string, bool> {
    { "talk", true }, { "dictate", true }, { "full", false }, { "close", false }, { "annotate", false }, { "point", false }
  };
  public const string Default =
@"# Reduction 桌宠的快捷键。一行一条：动作 = 按键；等号后留空就是没有快捷键，保存后立即生效。
# 例如 Space、Esc、F8、Alt+Q；修饰键 Ctrl/Alt/Shift/Win 要完全匹配才接管，只按空格永远照常输入。
#
# talk 按住说话，松开发送；dictate 按住说话，松开整理后放进剪贴板（AI 输入法）
# full 面板在卡片和全屏间切换，只在面板最前时生效；close 收起桌宠最前的窗口，只在它最前时生效
# annotate 圈画批注（如 Ctrl+Shift+F8）；point 指着这里问（如 Ctrl+Alt+F8）；默认都不占键
# 面板用桌宠点击、右键菜单或托盘打开；让它安静在右键菜单里。

talk = Ctrl+Space
dictate = Ctrl+Shift+Space
full = F11
close = Esc
annotate =
point =
";
  public List<Binding> Bindings = new List<Binding>();
  public bool HoldsEnabled = true;
  public Action<string> Held = delegate { }, Pressed = delegate { };
  /// Receives the action the hold finally ends as ("talk" or "dictate").
  public Action<string> LetGo = delegate { };
  /// Receives the visible action whenever Shift switches a held talk/dictate pair.
  public Action<string> Switched = delegate { };
  /// Whether a talk/dictate pair may switch while held; pointer annotation turns this off.
  public Func<bool> ShiftSwitchAllowed = delegate { return true; };
  /// Milliseconds; tests replace this to drive shift timing without waiting.
  public Func<long> Now = delegate { return clock.ElapsedMilliseconds; };
  static readonly Stopwatch clock = Stopwatch.StartNew();
  /// How long after Shift is released it still counts as held when the main key goes up.
  public const long ShiftGraceMs = 250;
  /// Set by any real non-modifier key press; carries no key identity and never blocks the hook.
  public Action Activity = delegate { };
  int activityPending;
  /// Whether an action has anything to do just now; when not, its key is passed on untouched.
  public Func<string, bool> Applies = delegate { return true; };
  class Press { public string Action; public bool Hold; public volatile bool Released; public bool Started; }
  readonly HashSet<int> shiftKeysDown = new HashSet<int>();
  bool shiftSwitchable, initialShiftDown;
  string shiftPurpose = "talk";
  long lastShiftUp = -1;
  bool ShiftDownNow { get { return initialShiftDown || shiftKeysDown.Count > 0; } }
  static bool IsShiftKey(int key) { return key == 0x10 || key == 0xA0 || key == 0xA1; }
  /// A held pair may switch only when talk and dictate differ by exactly one Shift on the same key.
  bool CanSwitchPurpose(Binding match, int key) {
    if (!ShiftSwitchAllowed()) return false;
    Binding talk = null, dictate = null;
    if (match.Hold && match.Action == "talk" && match.Key == key && (match.Mods & Shift) == 0) {
      talk = match;
      foreach (Binding b in Bindings)
        if (b.Hold && b.Action == "dictate" && b.Key == key && b.Mods == (match.Mods | Shift)) { dictate = b; break; }
    } else if (match.Hold && match.Action == "dictate" && match.Key == key) {
      dictate = match;
      foreach (Binding b in Bindings)
        if (b.Hold && b.Action == "talk" && b.Key == key && (b.Mods & Shift) == 0 && (b.Mods | Shift) == match.Mods) { talk = b; break; }
    }
    return talk != null && dictate != null && talk.Key == dictate.Key && dictate.Mods == (talk.Mods | Shift);
  }
  void TrackShift(bool down, int key) {
    if (!shiftSwitchable || activePress == null || !IsShiftKey(key)) return;
    if (down) {
      shiftKeysDown.Add(key);
    } else {
      bool removed = shiftKeysDown.Remove(key);
      bool removedInitial = initialShiftDown;
      if (removedInitial) initialShiftDown = false;
      if (!removed && !removedInitial) return;
    }
    bool downNow = ShiftDownNow;
    if (!downNow) lastShiftUp = Now();
    string purpose = downNow ? "dictate" : "talk";
    if (purpose == shiftPurpose) return;
    shiftPurpose = purpose;
    Press press = activePress;
    ui.BeginInvoke(new Action(delegate {
      if (press.Released) return;
      try { Switched(purpose); } catch { }
    }));
  }
  string FinalPurpose(Press press) {
    if (press == null) return "talk";
    if (!press.Hold || !shiftSwitchable) return press.Action;
    bool grace = lastShiftUp >= 0 && Now() - lastShiftUp <= ShiftGraceMs;
    return (ShiftDownNow || grace) ? "dictate" : "talk";
  }
  readonly Hook keep;                    // kept, or the hook would be collected while Windows still calls it
  readonly Dispatcher ui = Dispatcher.CurrentDispatcher;
  readonly object gate = new object();
  Func<IntPtr> Install;
  Action<IntPtr> Uninstall;
  Thread listener; uint listenerThread; IntPtr hook; int activeKey; Press activePress;
  public Keys() {
    keep = Each;
    Install = delegate { return SetWindowsHookEx(13, keep, GetModuleHandle(null), 0); };
    Uninstall = delegate(IntPtr current) { if (current != IntPtr.Zero) UnhookWindowsHookEx(current); };
  }
  /// Registers the hook once on one dedicated thread with its own message loop.
  public bool Start() {
    Thread started; var ready = new ManualResetEventSlim(false); bool installed = false;
    lock (gate) {
      if (listener != null) return true;
      started = new Thread(delegate() {
        try {
          Msg message; PeekMessage(out message, IntPtr.Zero, 0, 0, 0);
          listenerThread = GetCurrentThreadId(); hook = Install(); installed = hook != IntPtr.Zero; ready.Set();
          if (!installed) return;
          try { while (GetMessage(out message, IntPtr.Zero, 0, 0) > 0) { TranslateMessage(ref message); DispatchMessage(ref message); } }
          finally { IntPtr current = hook; hook = IntPtr.Zero; listenerThread = 0; if (current != IntPtr.Zero) Uninstall(current); }
        } catch { ready.Set(); }
      }) { IsBackground = true, Name = "Reduction hotkeys" };
      listener = started; started.Start();
    }
    if (!ready.Wait(2000) || !installed) { started.Join(2000); lock (gate) { if (Object.ReferenceEquals(listener, started)) listener = null; } return false; }
    return true;
  }
  public void Stop() {
    Thread current; uint thread;
    lock (gate) {
      if (activePress != null) activePress.Released = true;
      activePress = null; activeKey = 0; shiftSwitchable = false; initialShiftDown = false; shiftKeysDown.Clear(); lastShiftUp = -1;
      current = listener; thread = listenerThread; listener = null;
    }
    if (current != null) { if (thread != 0) PostThreadMessage(thread, 0x0012, IntPtr.Zero, IntPtr.Zero); current.Join(2000); }
  }
  static int KeyOf(string name) {
    string n = name.ToLowerInvariant();
    switch (n) {
      case "space": return 0x20; case "esc": case "escape": return 0x1B; case "enter": case "return": return 0x0D;
      case "tab": return 0x09; case "backspace": return 0x08; case "capslock": return 0x14; case "insert": return 0x2D;
      case "delete": case "del": return 0x2E; case "home": return 0x24; case "end": return 0x23; case "pageup": return 0x21;
      case "pagedown": return 0x22; case "pause": return 0x13; case "scrolllock": return 0x91; case "left": return 0x25;
      case "up": return 0x26; case "right": return 0x27; case "down": return 0x28; case "`": return 0xC0;
    }
    if (n.Length == 1 && (char.IsLetter(n[0]) && n[0] < 128 || char.IsDigit(n[0]))) return char.ToUpperInvariant(n[0]);
    int f;
    if (n.Length >= 2 && n[0] == 'f' && int.TryParse(n.Substring(1), out f) && f >= 1 && f <= 24) return 0x70 + f - 1;
    return 0;
  }
  public static List<Binding> Parse(string text, List<string> wrong) {
    List<Binding> made = new List<Binding>(); int number = 0;
    foreach (string raw in text.Split('\n')) {
      number++; string line = raw.Trim();
      if (line.Length == 0 || line[0] == '#') continue;
      int sign = line.IndexOf('=');
      string action = sign < 0 ? line : line.Substring(0, sign).Trim().ToLowerInvariant();
      if (action == "panel" || action == "quiet") continue; // old global bindings are ignored without rewriting the file
      if (sign < 0 || !Actions.ContainsKey(action)) { wrong.Add("第 " + number + " 行：不认识的动作 " + action); continue; }
      string keys = line.Substring(sign + 1).Trim();
      if (keys.Length == 0) continue;
      Binding binding = new Binding(); binding.Action = action; binding.Hold = Actions[action]; bool good = true;
      foreach (string part in keys.Split('+')) {
        string name = part.Trim().ToLowerInvariant();
        if (name == "ctrl" || name == "control") binding.Mods |= Ctrl;
        else if (name == "alt") binding.Mods |= Alt;
        else if (name == "shift") binding.Mods |= Shift;
        else if (name == "win") binding.Mods |= Win;
        else if (binding.Key == 0 && KeyOf(name) != 0) binding.Key = KeyOf(name);
        else good = false;
      }
      if (!good || binding.Key == 0) { wrong.Add("第 " + number + " 行：看不懂的按键 " + keys); continue; }
      foreach (Binding other in made) if (other.Key == binding.Key && other.Mods == binding.Mods) { wrong.Add("第 " + number + " 行：" + keys + " 已经给了 " + other.Action); good = false; }
      if (good) made.Add(binding);
    }
    return made;
  }
  static bool IsDown(int key) { return (GetAsyncKeyState(key) & 0x8000) != 0; }
  static int ModsNow() { return (IsDown(0x11) ? Ctrl : 0) | (IsDown(0x12) ? Alt : 0) | (IsDown(0x10) ? Shift : 0) | (IsDown(0x5B) || IsDown(0x5C) ? Win : 0); }
  static bool IsModifier(int key) { return key == 0x5B || key == 0x5C || (key >= 0x10 && key <= 0x12) || (key >= 0xA0 && key <= 0xA5); }
  Binding Find(int key, int mods, bool hold) { foreach (Binding b in Bindings) if (b.Hold == hold && b.Key == key && b.Mods == mods) return b; return null; }
  void SignalActivity() {
    if (Interlocked.Exchange(ref activityPending, 1) != 0) return;
    try {
      ui.BeginInvoke(DispatcherPriority.Send, new Action(delegate {
        Interlocked.Exchange(ref activityPending, 0);
        try { Activity(); } catch { }
      }));
    } catch { Interlocked.Exchange(ref activityPending, 0); }
  }
  /// Takes one key event without touching the system hook. Returns whether it was swallowed.
  public bool Dispatch(bool down, int key, int mods) {
    if (down && key != 0 && !IsModifier(key)) SignalActivity();
    lock (gate) {
      if (down) {
        if (activeKey != 0) {
          if (IsShiftKey(key)) TrackShift(true, key);
          return key == activeKey; // repeats die; another key stays the application's
        }
        if (IsModifier(key) || (key == 0x20 && mods == 0)) return false;
        Binding match = HoldsEnabled ? Find(key, mods, true) : null;
        if (match != null && !Applies(match.Action)) match = null;
        if (match == null) { match = Find(key, mods, false); if (match != null && !Applies(match.Action)) match = null; }
        if (match == null) return false;
        activeKey = key; Press press = activePress = new Press { Action = match.Action, Hold = match.Hold };
        shiftSwitchable = press.Hold && CanSwitchPurpose(match, key);
        shiftPurpose = press.Action;
        initialShiftDown = shiftSwitchable && (mods & Shift) != 0;
        shiftKeysDown.Clear();
        lastShiftUp = -1;
        if (press.Hold) ui.BeginInvoke(new Action(delegate {
          if (press.Released) return; press.Started = true; if (press.Released) { press.Started = false; return; }
          try { Held(press.Action); } catch { }
        }));
        else ui.BeginInvoke(new Action(delegate { try { Pressed(press.Action); } catch { } }));
        return true;
      }
      if (key == 0) return false;
      if (key != activeKey) {
        if (IsShiftKey(key)) TrackShift(false, key);
        return false;
      }
      Press current = activePress;
      string purpose = FinalPurpose(current);
      activeKey = 0; activePress = null; if (current != null) current.Released = true;
      shiftSwitchable = false; initialShiftDown = false; shiftKeysDown.Clear(); lastShiftUp = -1;
      if (current != null && current.Hold) ui.BeginInvoke(new Action(delegate {
        if (!current.Started) return; try { LetGo(purpose); } catch { }
      }));
      return true;
    }
  }
  IntPtr Each(int code, IntPtr message, IntPtr at) {
    if (code < 0) return CallNextHookEx(hook, code, message, at);
    Stroke stroke = (Stroke)Marshal.PtrToStructure(at, typeof(Stroke));
    if ((stroke.Flags & Injected) != 0) return CallNextHookEx(hook, code, message, at);
    int kind = message.ToInt32(); bool down = kind == 0x100 || kind == 0x104, up = kind == 0x101 || kind == 0x105;
    if (!down && !up) return CallNextHookEx(hook, code, message, at);
    int key = (int)stroke.Key;
    if (Dispatch(down, key, down ? ModsNow() : 0)) return (IntPtr)1;
    return CallNextHookEx(hook, code, message, at);
  }
}

static class PetDiag {
  static readonly object gate = new object(); static readonly Stopwatch clock = Stopwatch.StartNew(); static string file;
  public static void Use(string path) { file = path; }
  public static void Write(string kind, params string[] fields) {
    if (String.IsNullOrEmpty(file)) return;
    var line = new StringBuilder("{\"at\":").Append(clock.ElapsedMilliseconds).Append(",\"kind\":\"").Append(kind).Append('"');
    for (int i = 0; i + 1 < fields.Length; i += 2) line.Append(",\"").Append(fields[i]).Append("\":\"").Append(fields[i + 1].Replace("\\", "\\\\").Replace("\"", "\\\"").Replace("\r", "").Replace("\n", " ")).Append('"');
    try { lock (gate) File.AppendAllText(file, line.Append("}\n").ToString(), new UTF8Encoding(false)); } catch { }
  }
}

enum PetLifetime { Running, Quitting, Stopping }

partial class Pet {
  string url, api, placeFile, panelData;
  long lineId = -1;
  long? bubbleLine;
  bool readingLine;
  long petWaitSeen = -1;                                         // newest line the held request has already been given
  bool waitingForPet, petWaitLong; HttpWebRequest petWait; int petWaitGeneration; PetCaptureClient capture;
  PetAnnotation annotation;
  M6RawPen m6Pen;
  readonly DispatcherTimer m6Poll=new DispatcherTimer{Interval=TimeSpan.FromSeconds(2)};
  bool m6Polling, m6Notice;
  int m6Epoch;
  string spaceFile, keysFile; DateTime keysRead;
  GlobalKeyLease globalKeys;
  readonly PetPointer pointer = new PetPointer();
  PetGestures gestures = PetGestures.Default;
  string gesturesFile;
  DateTime gesturesRead;
  DispatcherTimer poll = new DispatcherTimer(); Keys keys = new Keys();
  readonly Stopwatch idle = Stopwatch.StartNew();
  Point openPosition;
  bool parked, menuOpen, hiddenToTray, recoveredFromTray;
  volatile bool panelFront, boxFront, petFront, panelOpen, boxShown;
  PetLifetime lifetime = PetLifetime.Running;

  void UpdateParking() {
    if (paperTheme || hiddenToTray) return;
    if (pointer.IsDown || (capture != null && capture.Active) || panel.Open || box.Shown || menuOpen || pet.IsMouseOver ||
        (state != "idle" && state != "asleep")) {
      idle.Restart();
      return;
    }
    if (parked || idle.ElapsedMilliseconds < (recoveredFromTray ? 8000 : 1800)) return;
    Panel.MonitorInfo monitor;
    if (!Panel.ReadMonitor(new WindowInteropHelper(window).Handle, out monitor)) return;
    var device = PresentationSource.FromVisual(window).CompositionTarget.TransformToDevice;
    var bodyStart = body.PointToScreen(new Point(0, 0));
    var petStart = pet.PointToScreen(new Point(0, 0));
    double visibleWidth = body.ActualWidth * .34;
    // Tuck into whichever side edge the pet is nearer to; the strip that stays visible is the one facing the screen.
    double bodyMiddle = bodyStart.X + body.ActualWidth * device.M11 / 2;
    bool toLeft = bodyMiddle < (monitor.Monitor.Left + monitor.Monitor.Right) / 2.0;
    double visibleLeft = bodyStart.X + body.ActualWidth * (toLeft ? .61 : .05) * device.M11;
    double targetLeft = toLeft ? monitor.Monitor.Left : monitor.Monitor.Right - visibleWidth * device.M11;
    double clipStart = (visibleLeft - petStart.X) / device.M11;
    openPosition = new Point(window.Left, window.Top);
    parked = true;
    recoveredFromTray = false;
    pet.Clip = toLeft ? new RectangleGeometry(new Rect(clipStart, 0, Math.Max(0, pet.ActualWidth - clipStart), pet.ActualHeight))
      : new RectangleGeometry(new Rect(0, 0, clipStart + visibleWidth, pet.ActualHeight));
    window.Left += (targetLeft - visibleLeft) / device.M11;
    double bodyBottom = bodyStart.Y + body.ActualHeight * device.M22;
    double y = Math.Min(monitor.Work.Bottom - bodyBottom, 0);
    y = Math.Max(y, monitor.Work.Top - bodyStart.Y);
    window.Top += y / device.M22;
  }

  void OpenPet() {
    if (lifetime != PetLifetime.Running) return;
    idle.Restart();
    if (!parked) return;
    parked = false;
    pet.Clip = null;
    window.Left = openPosition.X;
    window.Top = openPosition.Y;
  }

  internal void HideToTray() {
    if (lifetime != PetLifetime.Running || hiddenToTray) return;
    hiddenToTray = true;
    StopM6();
    wantPanel = false;
    CancelPetWait();
    if (capture != null) capture.Finish(false, false);
    if (annotation != null) annotation.Close();
    UnregisterGlobalKeys("hide");
    panel.Hide();
    if (box != null) box.Hide();
    if (desktop != null) desktop.Paused = true;
    window.Hide();
  }

  internal void QuitFromTray() {
    if (lifetime != PetLifetime.Running) return;
    lifetime = PetLifetime.Quitting;
    StopM6();
    panel.FlushDrafts();
    if (annotation != null) annotation.Close();
    if (capture != null) capture.Finish(false, false);
    UnregisterGlobalKeys("quit");
    panel.Close();
    if (capture == null) { FinishQuit(); return; }
    capture.Quit(delegate(bool released) {
      if (!released) Trace.TraceWarning("Capture release was not acknowledged; the backend lease owns cleanup.");
      FinishQuit();
    });
  }

  void StopResources() {
    if (lifetime == PetLifetime.Stopping) return;
    lifetime = PetLifetime.Stopping;
    StopM6();
    CancelPetWait();
    poll.Stop();
    if (capture != null) capture.Finish(false, false);
    UnregisterGlobalKeys("shutdown");
    if (globalKeys != null) { globalKeys.Dispose(); globalKeys = null; }
    panel.Close();
    if (box != null) box.Window.Close();
    if (desktop != null) desktop.Stop();
    if (capture != null) capture.Dispose();
    if (annotation != null) annotation.Close();
  }

  internal void RequestFullExit() {
    if (lifetime != PetLifetime.Running) return;
    ThreadPool.QueueUserWorkItem(delegate {
      Dictionary<string, object> answer = null;
      try { answer = AskNow("/exit", "POST", "{}"); } catch { }
      if (window == null || window.Dispatcher.HasShutdownStarted) return;
      window.Dispatcher.BeginInvoke(new Action(delegate {
        if (lifetime != PetLifetime.Running) return;
        if (answer == null) { MessageBox.Show("无法连接 Reduction 后台，未退出。"); return; }
        string status = Value(answer, "status");
        if (status == "confirm") {
          if (!ConfirmFullExit(answer)) return;
          ConfirmAndExit();
        } else if (status == "exiting") {
          QuitFromTray();
        } else {
          MessageBox.Show("退出请求没有得到确认，请稍后再试。");
        }
      }));
    });
  }

  static string Value(Dictionary<string, object> body, string key) {
    object value;
    return body != null && body.TryGetValue(key, out value) ? value as string : null;
  }

  static bool ConfirmFullExit(Dictionary<string, object> answer) {
    object raw;
    System.Collections.IEnumerable items = answer != null && answer.TryGetValue("items", out raw) ? raw as System.Collections.IEnumerable : null;
    var labels = new List<string>();
    if (items != null) foreach (object item in items) if (item != null) labels.Add(Convert.ToString(item));
    string message = "还有 " + labels.Count + " 件事在进行：" + String.Join("、", labels.ToArray());
    var dialog = new Window {
      Title = "退出 Reduction", Width = 420, SizeToContent = SizeToContent.Height,
      WindowStartupLocation = WindowStartupLocation.CenterScreen, ResizeMode = ResizeMode.NoResize,
      ShowInTaskbar = false, Topmost = true
    };
    var stack = new StackPanel { Margin = new Thickness(20) };
    stack.Children.Add(new TextBlock { Text = message, TextWrapping = TextWrapping.Wrap });
    var row = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 16, 0, 0) };
    var cancel = new Button { Content = "取消", MinWidth = 80, Margin = new Thickness(0, 0, 8, 0), IsCancel = true };
    var exit = new Button { Content = "仍然退出", MinWidth = 80, IsDefault = true };
    bool confirmed = false;
    cancel.Click += delegate { dialog.DialogResult = false; };
    exit.Click += delegate { confirmed = true; dialog.DialogResult = true; };
    row.Children.Add(cancel); row.Children.Add(exit);
    stack.Children.Add(row);
    dialog.Content = stack;
    dialog.ShowDialog();
    return confirmed;
  }

  void ConfirmAndExit() {
    if (lifetime != PetLifetime.Running) return;
    lifetime = PetLifetime.Quitting;
    StopM6();
    panel.FlushDrafts();
    if (annotation != null) annotation.Close();
    if (capture != null) capture.Finish(false, false);
    UnregisterGlobalKeys("quit");
    panel.Close();
    if (capture == null) { SendExitConfirmAndQuit(); return; }
    capture.Quit(delegate(bool released) {
      if (!released) Trace.TraceWarning("Capture release was not acknowledged; the backend lease owns cleanup.");
      SendExitConfirmAndQuit();
    });
  }

  void SendExitConfirmAndQuit() {
    ThreadPool.QueueUserWorkItem(delegate {
      try { AskNow("/exit", "POST", "{\"confirm\":true}"); } catch { }
      if (window != null && !window.Dispatcher.HasShutdownStarted)
        window.Dispatcher.BeginInvoke(new Action(delegate { FinishQuit(); }));
    });
  }

  Dictionary<string, object> AskNow(string path, string method, string payload) {
    HttpWebRequest request = (HttpWebRequest)WebRequest.Create(api + path);
    request.Proxy = null; request.Method = method; request.Timeout = request.ReadWriteTimeout = 3000;
    if (method == "POST") {
      request.Headers.Add("X-Reduction", "1");
      byte[] bytes = payload == null ? new byte[0] : Encoding.UTF8.GetBytes(payload);
      request.ContentType = "application/json; charset=utf-8";
      request.ContentLength = bytes.Length;
      if (bytes.Length > 0) using (var stream = request.GetRequestStream()) stream.Write(bytes, 0, bytes.Length);
    }
    using (WebResponse response = request.GetResponse())
    using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
      return new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
  }

  void FinishQuit() {
    StopResources();
    Application.Current.Shutdown();
  }

  internal void RestoreFromTray() {
    if (lifetime != PetLifetime.Running || window.Dispatcher.HasShutdownStarted) return;
    bool wasHidden = hiddenToTray;
    hiddenToTray = false;
    StartM6();
    recoveredFromTray = true;
    OpenPet();
    if (window.WindowState == WindowState.Minimized) window.WindowState = WindowState.Normal;
    if (!window.IsVisible) window.Show();

    var handle = new WindowInteropHelper(window).Handle;
    Panel.MonitorInfo monitor;
    if (handle != IntPtr.Zero && Panel.ReadCursorMonitor(handle, out monitor) &&
        Panel.MovePetWithinWorkArea(handle, monitor.Work)) {
      // A move onto a different DPI monitor may resize the window after SetWindowPos.
      window.Dispatcher.BeginInvoke(DispatcherPriority.Loaded, new Action(delegate {
        if (!hiddenToTray && window.IsVisible && new WindowInteropHelper(window).Handle == handle)
          Panel.MovePetWithinWorkArea(handle, monitor.Work);
      }));
    }
    if (!paperTheme && desktop != null) desktop.Paused = !Desktop.KeepOut(handle);
    if (wasHidden) RegisterGlobalKeys("restore");
  }

  // ── on the desktop ──────────────────────────────────────────────────────
  public void Run(string[] args) {
    string keysOption = null, previewSkin = null, home = null;
    for (int i = 0; i + 1 < args.Length; i += 2) {
      if (args[i] == "--url") url = args[i + 1]; else if (args[i] == "--panel") wantPanel = true;
      else if (args[i] == "--global-keys") keysOption = args[i + 1];
      else if (args[i] == "--skin") previewSkin = args[i + 1];
      else if (args[i] == "--pet-data") home = args[i + 1];
    }
    // Asked by number: under the name "localhost" Windows first tries an address the service does not listen on, and waits.
    if (url == null) url = PetConnectionDefaults.Url;
    api = url.Replace(PetConnectionDefaults.Host, PetConnectionDefaults.BindHost);
    if (String.IsNullOrWhiteSpace(home) || !System.IO.Path.IsPathRooted(home) || (keysOption != "0" && keysOption != "1"))
      throw new ArgumentException("Supply --pet-data and --global-keys explicitly.");
    home = System.IO.Path.GetFullPath(home);
    PetDiag.Use(System.IO.Path.Combine(home, "pet-diagnostics.txt"));
    bool globalKeysEnabled = keysOption == "1";
    Uri apiUri;
    if (globalKeysEnabled && Uri.TryCreate(api, UriKind.Absolute, out apiUri) && apiUri.IsLoopback)
      globalKeys = new GlobalKeyLease(@"Local\ReductionPetGlobalKeys");
    Directory.CreateDirectory(home);
    placeFile = System.IO.Path.Combine(home, "pet-place.txt");
    panelData = System.IO.Path.Combine(home, "panel");
    Build();
    capture = new PetCaptureClient(api, delegate(Action action) {
      if (!window.Dispatcher.HasShutdownStarted) window.Dispatcher.BeginInvoke(action);
    }, delegate(string message) { if (capture.Listening) Hear(message); else Say(message, 8); });
    annotation = new PetAnnotation(new PenAnnotationServer(api), delegate(System.Drawing.Rectangle areaToCapture) {
      bool wasVisible = window.IsVisible;
      if (wasVisible) window.Hide();
      try { return PenScreen.Freeze(areaToCapture); }
      finally { if (wasVisible && !hiddenToTray && lifetime == PetLifetime.Running) window.Show(); }
    }, delegate(string message) { Say(message, 8); });
    annotation.MayStartM6=()=>lifetime==PetLifetime.Running&&!hiddenToTray&&!capture.Active&&!menuOpen;
    if (IsPaperSkin(previewSkin)) SetSkin(previewSkin);

    // Where it sat last time; otherwise the bottom right corner, above the taskbar.
    Rect area = SystemParameters.WorkArea;
    window.Left = area.Right - 330; window.Top = area.Bottom - 320;
    try {
      string[] place = File.ReadAllText(placeFile).Split(',');
      double x = double.Parse(place[0], System.Globalization.CultureInfo.InvariantCulture), y = double.Parse(place[1], System.Globalization.CultureInfo.InvariantCulture);
      if (x >= area.Left - 200 && x <= area.Right - 100 && y >= area.Top - 100 && y <= area.Bottom - 100) { window.Left = x; window.Top = y; }
    } catch { }

    pet.Visibility = Visibility.Hidden;
    if (Array.IndexOf(args, "--restore-pet") >= 0)
      window.Loaded += delegate { RestoreFromTray(); };
    double last = 0, since = 0; int frames = 0; Stopwatch clock = Stopwatch.StartNew(); string note = System.IO.Path.Combine(home, "pet-status.txt");
    CompositionTarget.Rendering += delegate {
      double now = clock.Elapsed.TotalSeconds, dt = Math.Min(0.1, now - last); last = now;
      Step(dt);
      if (desktop != null && !desktop.Paused && PresentationSource.FromVisual(pet) != null) {
        Point corner = pet.PointToScreen(new Point(0, 0));
        desktop.X = (int)Math.Round(corner.X); desktop.Y = (int)Math.Round(corner.Y);
        desktop.Take(picture);
      }
      frames++;
      if (now - since >= 5) {                                    // how it is really doing, noted for whoever wants to know
        try {
          File.WriteAllText(note, string.Format("{0:0} frames a second; bending: {1}; the screen was read {2:0} times a second, {3:0.00} ms each",
              frames / (now - since), (desktop == null || desktop.Paused) ? "off" : (lens == null ? "read but not bent" : "on the graphics card"),
              desktop == null ? 0 : desktop.Reads / (now - since), desktop == null ? 0 : desktop.ReadMs));
        } catch { }
        frames = 0; since = now; if (desktop != null) desktop.Reads = 0;
      }
    };

    poll.Interval = TimeSpan.FromMilliseconds(350);
    poll.Tick += delegate { PollTick(); };
    poll.Start();

    // Speaking: a key held, anywhere. The pet itself is only clicked and dragged.
    box = new ReplyBox(url, panelData);
    box.ApplySkin(replySkin, replyTheme);
    browserLinks = new PetBrowserLinks(box, panel, PetBrowserLinks.Launch);
    panel.StateChanged = delegate(bool front, bool open) { panelFront = front; panelOpen = open; };
    Action syncBox = delegate { boxFront = box.IsFront; boxShown = box.Shown; };
    Action syncPet = delegate { petFront = window.IsActive; };
    box.Window.Activated += delegate { syncBox(); }; box.Window.Deactivated += delegate { syncBox(); }; box.Window.IsVisibleChanged += delegate { syncBox(); };
    window.Activated += delegate { syncPet(); }; window.Deactivated += delegate { syncPet(); }; window.IsVisibleChanged += delegate { syncPet(); };
    box.SubmitAnswer = SubmitPetAnswer;
    box.OpenReply = delegate(string id) { OpenPanel(); panel.ReviewReply(id); };
    box.OpenCard = delegate(string name) { OpenPanel(); panel.ReviewCard(name); };
    box.Anchor = delegate { return new Point(window.Left + window.Width / 2, window.Top + 118); };
    box.PetBounds = delegate {
      var source = PresentationSource.FromVisual(window);
      if (source != null && source.CompositionTarget != null && pet.IsLoaded) {
        return ReplyBox.FromPixels(new Rect(pet.PointToScreen(new Point(0, 0)),
          pet.PointToScreen(new Point(pet.ActualWidth, pet.ActualHeight))), source.CompositionTarget.TransformFromDevice);
      }
      return new Rect(window.Left + (window.Width - 200) / 2, window.Top + window.Height - 200, 200, 200);
    };
    box.WorkArea = delegate { return ReplyBox.ScreenWorkArea(window); };
    window.LocationChanged += delegate { box.Place(); panel.Follow(); };
    window.SizeChanged += delegate { box.Place(); };
    // The card sits beside the pet, its foot level with the pet's, on whichever side there is room.
    panel.Place = delegate(double wide, double high) {
      Rect work = SystemParameters.WorkArea;
      double x = window.Left + 52 - wide;
      if (x < work.Left) x = window.Left + 268;
      // A card too wide to stand on either side of the pet stands as far over as the screen lets it.
      x = Math.Max(work.Left, Math.Min(x, work.Right - wide));
      double y = Math.Max(work.Top, Math.Min(window.Top + 300 - high, work.Bottom - high));
      return new Point(x, y);
    };
    panel.SizeFile = System.IO.Path.Combine(home, "panel-size.txt");
    panel.Failed = delegate(string why) {
      if (lifetime != PetLifetime.Running) return;
      MessageBox.Show("面板开不了：这台电脑上没有 WebView2 运行时（Windows 11 自带，Windows 10 可从微软官网安装）。先在浏览器里打开。\n" + why);
      if (lifetime != PetLifetime.Running) return;
      try { Process.Start(url); } catch { }
    };
    // A relaunch can address either the control panel or the desktop pet.
    Thread asked = new Thread(delegate() {
      var waits = new List<WaitHandle>();
      var kinds = new List<int>();
      if (PanelAsked != null) { waits.Add(PanelAsked); kinds.Add(0); }
      if (PetAsked != null) { waits.Add(PetAsked); kinds.Add(1); }
      if (ExitAsked != null) { waits.Add(ExitAsked); kinds.Add(2); }
      if (waits.Count == 0) return;
      try {
        while (!window.Dispatcher.HasShutdownStarted) {
          int requested = kinds[WaitHandle.WaitAny(waits.ToArray())];
          window.Dispatcher.BeginInvoke(new Action(delegate {
            if (requested == 0) OpenPanel();
            else if (requested == 1) RestoreFromTray();
            else QuitFromTray();
          }));
        }
      } catch (ObjectDisposedException) { }
    });
    asked.IsBackground = true; asked.Start();

    keys.Activity = KeyActivity;
    keys.ShiftSwitchAllowed = delegate { return !annotation.PointerActive; };
    keys.Held = delegate(string action) {
      if (annotation.PointerActive && action == "talk") annotation.FirstContact();
      else if (!annotation.Active) {
        PetDiag.Write("action", "action", action);
        OpenPet(); capture.Begin(action == "dictate");
      }
    };
    keys.Switched = delegate(string action) {
      if (annotation.PointerActive || annotation.Active) return;
      OpenPet(); capture.SetDictate(action == "dictate");
    };
    keys.LetGo = delegate(string action) {
      if (annotation.PointerActive) annotation.ReleasePointer();
      else {
        // Dictation ends on the clipboard, and the clipboard is emptied once the final purpose is
        // decided so a paste never finds an earlier turn's text; a talk turn never touches it.
        if (action == "dictate") box.ClearClipboard();
        capture.Finish(true, action == "dictate");
        CancelPetWait();
      }
    };
    spaceFile = System.IO.Path.Combine(home, "pet-space.txt");
    try { keys.HoldsEnabled = File.ReadAllText(spaceFile).Trim() != "off"; } catch { }
    keys.Pressed = delegate(string action) {
      if (action == "annotate") { PetDiag.Write("action", "action", action); OpenAnnotation(null); }
      else if (action == "point") { PetDiag.Write("action", "action", action); OpenPointer(); }
      else if (action == "full") { PetDiag.Write("action", "action", action); panel.ToggleFull(); }
      else if (action == "close") {
        PetDiag.Write("action", "action", action);
        // From the whole screen, the first press brings it back to a card; the next puts it away.
        if (panel.IsFront && panel.Full) panel.ToggleFull();
        else if (panel.IsFront) panel.Hide(); else if (box.Shown) box.Hide(); else panel.Hide();
      }
    };
    // Closing is for the pet's own windows: anywhere else the key is whatever it is there.
    keys.Applies = delegate(string action) {
      if (annotation.Active) return annotation.PointerActive && action == "talk";
      if (action == "full") return panelFront;
      return action != "close" || ((panelFront || boxFront || petFront) && (panelOpen || boxShown));
    };
    keysFile = System.IO.Path.Combine(home, "keys.txt");
    try { if (!File.Exists(keysFile)) File.WriteAllText(keysFile, Keys.Default.Replace("\r\n", "\n").Replace("\n", "\r\n"), new UTF8Encoding(true)); } catch { }
    ReadKeys(false);
    gesturesFile = System.IO.Path.Combine(home, "pet-gestures.txt");
    try { if (!File.Exists(gesturesFile)) File.WriteAllText(gesturesFile, PetGestures.DefaultText); } catch { }
    ReadGestures(false);
    RegisterGlobalKeys("startup");

    pet.MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e) {
      if (!HitsPet(pet.PointToScreen(e.GetPosition(pet)))) return;
      idle.Restart();
      Point at = e.GetPosition(window);
      pointer.Press(at.X, at.Y);
      pet.CaptureMouse();
    };
    pet.MouseMove += delegate(object sender, MouseEventArgs e) {
      Point at = e.GetPosition(window);
      if (!pointer.CrossedDragThreshold(at.X, at.Y) || gestures.For(PetGesture.Drag) != PetGestureAction.Move) return;
      // From here Windows itself moves the window with the mouse, until the button is let go.
      pet.ReleaseMouseCapture();
      OpenPet();
      try { window.DragMove(); } catch { }
      pointer.Release(false);
      idle.Restart();
      try { File.WriteAllText(placeFile, string.Format(System.Globalization.CultureInfo.InvariantCulture, "{0},{1}", window.Left, window.Top)); } catch { }
    };
    pet.MouseLeftButtonUp += delegate(object sender, MouseButtonEventArgs e) {
      pet.ReleaseMouseCapture();
      if (!pointer.Release(HitsPet(pet.PointToScreen(e.GetPosition(pet))))) return;
      switch (gestures.For(PetGesture.Tap)) {
        case PetGestureAction.TogglePanel: TogglePanel(); break;
        case PetGestureAction.OpenPanel: if (!RestoreBrowserChat()) OpenPanel(); break;
      }
    };

    ContextMenu menu = new ContextMenu();
    System.Drawing.Rectangle? annotationMonitor = null;
    menu.Opened += delegate { menuOpen = true; OpenPet(); };
    menu.Closed += delegate { menuOpen = false; idle.Restart(); };
    Add(menu, "打开或关闭面板", TogglePanel);
    var penMenu = Add(menu, "圈画批注", delegate { OpenAnnotation(annotationMonitor); });
    Add(menu,"指着这里问",OpenPointer).ToolTip="可在快捷键中添加 point = Ctrl+Alt+F8，鼠标指到哪里就截哪里。";
    penMenu.ToolTip = "可在桌宠「快捷键…」中设置 annotate = Ctrl+Shift+F8，再将手写板按键映射到同一组合。";
    Add(menu, "让它安静", delegate { Ask("/bridge/stopSpeaking", "POST", null); });
    MenuItem bySpace = new MenuItem(); bySpace.Header = "按住按键说话"; bySpace.IsCheckable = true; bySpace.IsChecked = keys.HoldsEnabled;
    bySpace.Click += delegate {
      keys.HoldsEnabled = bySpace.IsChecked;
      try { File.WriteAllText(spaceFile, keys.HoldsEnabled ? "on" : "off"); } catch { }
    };
    menu.Items.Add(bySpace);
    Add(menu, "快捷键…", delegate { try { Process.Start("notepad.exe", "\"" + keysFile + "\""); } catch { } });
    Add(menu, "桌宠手势…", delegate { try { Process.Start("notepad.exe", "\"" + gesturesFile + "\""); } catch { } });
    Add(menu, "隐藏桌宠", HideToTray);
    Add(menu, "发送到 Codex…", CodexChat.Show);
    Add(menu, "退出 Reduction", RequestFullExit);
    pet.ContextMenu = menu;
    pet.ContextMenuOpening += delegate(object sender, ContextMenuEventArgs e) {
      try { annotationMonitor = PenScreen.AtPointer(); } catch { annotationMonitor = null; }
      if (gestures.For(PetGesture.ContextMenu) == PetGestureAction.None) e.Handled = true;
    };

    // Every close entry point (including WM_CLOSE) keeps the tray available.
    window.Closing += delegate(object sender, System.ComponentModel.CancelEventArgs e) {
      if (lifetime == PetLifetime.Stopping) return;
      e.Cancel = true;
      HideToTray();
    };
    window.Closed += delegate { StopResources(); };
    Application application = new Application();
    application.ShutdownMode = ShutdownMode.OnExplicitShutdown;
    application.SessionEnding += delegate { StopResources(); };
    using (var tray = new PetTray(RestoreFromTray, OpenPanel, HideToTray, RequestFullExit)) {
      application.Run(window);
    }
  }

  [DllImport("user32.dll", EntryPoint="GetWindowLongPtrW")] static extern IntPtr StopKeyStyle(IntPtr window, int index);
  [DllImport("user32.dll", EntryPoint="SetWindowLongPtrW")] static extern IntPtr StopKeyStyle(IntPtr window, int index, IntPtr value);
  Window stopKey;
  /// The brake beside the pet. The assistant never takes the mouse, so this is how the person stops it.
  void ShowStopKey(bool acting) {
    if (!acting) { if (stopKey != null && stopKey.IsVisible) stopKey.Hide(); return; }
    if (stopKey == null) {
      Button key = new Button {
        Content = "\u25A0 \u505C\u6B62", FontSize = 14, FontWeight = FontWeights.SemiBold, Padding = new Thickness(14, 6, 14, 6),
        Foreground = Brushes.White, Background = new SolidColorBrush(Color.FromRgb(0xD9, 0x30, 0x25)),
        BorderThickness = new Thickness(0), Cursor = Cursors.Hand, Focusable = false, ToolTip = "\u505C\u6B62\u7535\u8111\u64CD\u4F5C"
      };
      key.Click += delegate {
        stopKey.Hide();
        Ask("/stop-desktop", "POST", delegate(Dictionary<string, object> response) { }, "{}");
      };
      stopKey = new Window {
        WindowStyle = WindowStyle.None, AllowsTransparency = true, Background = Brushes.Transparent, ShowInTaskbar = false,
        Topmost = true, ShowActivated = false, Focusable = false, ResizeMode = ResizeMode.NoResize,
        SizeToContent = SizeToContent.WidthAndHeight, Content = key, Title = "Reduction Stop", Owner = window
      };
      // Pressing it must not take the keyboard away from what the person is working in.
      stopKey.SourceInitialized += delegate {
        IntPtr handle = new WindowInteropHelper(stopKey).Handle;
        StopKeyStyle(handle, -20, new IntPtr(StopKeyStyle(handle, -20).ToInt64() | 0x08000000L | 0x80L));
      };
    }
    stopKey.Left = window.Left + window.Width / 2 + 70; stopKey.Top = window.Top + window.Height - 64;
    if (!stopKey.IsVisible) stopKey.Show();
  }
  static MenuItem Add(ContextMenu menu, string text, Action act) {
    MenuItem item = new MenuItem(); item.Header = text; item.Click += delegate { act(); }; menu.Items.Add(item); return item;
  }

  void OpenPointer(){
    if(lifetime!=PetLifetime.Running||hiddenToTray||annotation.Active)return;
    if(capture.Active){Say("请先结束当前录音",5);return;}
    try{var at=PenScreen.Pointer();annotation.OpenPointer(PenScreen.AtPoint(at),at);}
    catch(Exception){Say("无法定位鼠标，请重新取景",5);}
  }
  void OpenAnnotation(System.Drawing.Rectangle? monitor) {
    if (lifetime != PetLifetime.Running || hiddenToTray) return;
    if (capture.Active) { Say("请先结束当前录音", 5); return; }
    try { annotation.Open(monitor ?? PenScreen.AtPointer()); }
    catch (Exception) { Say("找不到笔所在的显示器", 5); }
  }
  void StartM6() {
    if(m6Pen==null||annotation==null||hiddenToTray||lifetime!=PetLifetime.Running)return;
    m6Poll.Start();RefreshM6();
  }
  void StopM6() {
    ++m6Epoch;m6Poll.Stop();m6Polling=false;
    if(m6Pen!=null)m6Pen.Dispose();
    if(annotation!=null)annotation.SetM6Enabled(false);
  }
  async void RefreshM6() {
    if(m6Polling||m6Pen==null||annotation==null||hiddenToTray||lifetime!=PetLifetime.Running)return;
    int epoch=m6Epoch;m6Polling=true;
    try {
      bool enabled=await annotation.AutoAvailable();
      if(epoch!=m6Epoch)return;
      if(enabled) {
        bool ready=m6Pen.Start();annotation.SetM6Enabled(ready);
        if(!ready&&!m6Notice){m6Notice=true;Say("无法订阅 M6 笔尖，可从桌宠打开圈画批注",8);}
      } else {m6Notice=false;m6Pen.Dispose();annotation.SetM6Enabled(false);}
    } catch(Exception) {
      if(epoch==m6Epoch){m6Pen.Dispose();annotation.SetM6Enabled(false);}
    } finally {if(epoch==m6Epoch)m6Polling=false;}
  }

  string lastReviewId;
  bool hasPetState;

  void RegisterGlobalKeys(string reason) {
    if (globalKeys == null || lifetime != PetLifetime.Running || hiddenToTray) { PetDiag.Write("listener", "reason", reason, "result", globalKeys == null ? "disabled" : "skipped"); return; }
    bool ok = globalKeys.Acquire() && keys.Start();
    if (!ok) globalKeys.Release();
    PetDiag.Write("listener", "reason", reason, "result", ok ? "registered" : "failed");
  }
  void UnregisterGlobalKeys(string reason) { keys.Stop(); if (globalKeys != null) globalKeys.Release(); PetDiag.Write("listener", "reason", reason, "result", "stopped"); }

  void Heard(Dictionary<string, object> now) {
    if (lifetime != PetLifetime.Running) return;
    if (now != null && now.ContainsKey("exiting") && Object.Equals(now["exiting"], true)) { QuitFromTray(); return; }
    object reading;
    readingLine = now != null && now.TryGetValue("readingLine", out reading) && Object.Equals(reading, true);
    object reportedState, reportedLine;
    bool connected = now != null && now.TryGetValue("state", out reportedState) && reportedState is string &&
      now.ContainsKey("lineId") && now.TryGetValue("line", out reportedLine) && reportedLine is string;
    object skin, appearance;
    if (connected && now.TryGetValue("skin", out skin)) {
      now.TryGetValue("replyTheme", out appearance);
      replyTheme = appearance as Dictionary<string, object>;
      SetSkin(skin as string);
    }
    if (hiddenToTray) {
      state = connected ? (string)now["state"] : "asleep";
      if (connected) {
        lineId = Convert.ToInt64(now["lineId"]);
        object review;
        if (now.TryGetValue("reviewId", out review)) lastReviewId = review as string;
        hasPetState = true;
      }
      return;
    }
    if (pet.Visibility != Visibility.Visible) {
      pet.Visibility = Visibility.Visible;
      StartLens();
    }
    if (capture != null && capture.Listening) {
      // The fixed "listening" notice is already in the bubble; each tentative line replaces it
      // in that same bubble, so the words appear while the key is held instead of after release.
      if (!connected) return;
      object partialKind;
      if (!now.TryGetValue("kind", out partialKind) || !Object.Equals(partialKind, "partial")) return;
      long partialId = Convert.ToInt64(now["lineId"]);
      if (partialId == lineId) return;
      lineId = partialId;
      object partialLine;
      if (now.TryGetValue("line", out partialLine) && partialLine is string && !String.IsNullOrEmpty((string)partialLine))
        Hear((string)partialLine);
      return;
    }
    if (!connected) { state = "asleep"; return; }
    if (browserLinks.Pending) { state = (string)now["state"]; return; }
    if (wantPanel) { wantPanel = false; OpenPanel(); }            // asked for at the start: opened once the service answers
    object reviewId, card;
    if (now.TryGetValue("reviewId", out reviewId) && (string)reviewId != lastReviewId) {
      lastReviewId = (string)reviewId;
      if (hasPetState && !panel.Open && now.TryGetValue("reviewCard", out card)) {
        OpenPanel();
        panel.ReviewCard((string)card);
      }
    }
    hasPetState = true;
    state = (string)now["state"];
    object acting; now.TryGetValue("acting", out acting);
    ShowStopKey(acting is bool && (bool)acting);
    if (state == "listening" || state == "thinking" || state == "speaking") OpenPet();
    long id = Convert.ToInt64(now["lineId"]);
    if (lineId < 0) lineId = id;                                   // nothing old is repeated when the pet starts
    else if (id != lineId) {
      lineId = id;
      object kind; now.TryGetValue("kind", out kind);
      // A tentative line belongs only to the held key; it is never shown as a finished reply.
      if ((string)kind == "partial") return;
      string line = (string)now["line"];
      if ((string)kind == "dictation-progress") {
        if (PrepareBubble(line)) box.FinishSpeech(line, 60);
      } else if ((string)kind == "dictation" || (string)kind == "transcript") {
        bool copy = (string)kind == "dictation";
        if (PrepareBubble(line)) {
          box.FinishSpeech(line, copy ? 4 : ReplySeconds(line));
          if (copy) box.Copy();
        }
      }
      else if ((string)kind == "question") {
        OpenPet();
        object reference; now.TryGetValue("questionRef",out reference);
        displayedQuestion = reference as Dictionary<string,object>;
        object choices; now.TryGetValue("choices", out choices);
        box.Say(line, 120, choices as System.Collections.IEnumerable ?? new string[0]);
        if (displayedQuestion != null) box.LimitAnswer();
      } else if (PrepareBubble(line)) {
        object detail, cards, undos;
        now.TryGetValue("detailId", out detail);
        now.TryGetValue("cards", out cards);
        now.TryGetValue("undos", out undos);
        box.ShowReply(line, ReplySeconds(line), null, detail as string, cards, undos);
        bubbleLine = id;
      }
    }
  }

  void SubmitPetAnswer(string value, Action<bool> done) {
    var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
    var question = displayedQuestion;
    if (question != null) {
      var answer = new Dictionary<string,object>(question);
      answer["decision"] = "input"; answer["note"] = value;
      Ask("/chief/answer", "POST", delegate(Dictionary<string,object> response) {
        object ok; done(response != null && response.TryGetValue("ok",out ok) && Object.Equals(ok,true));
      }, serializer.Serialize(answer));
    } else {
      Ask("/bridge/submitText","POST",delegate(Dictionary<string,object> response) {
        object result; done(response != null && response.TryGetValue("result",out result) && Object.Equals(result,true));
      },serializer.Serialize(new string[] { value }));
    }
  }

  Dictionary<string,object> displayedQuestion;

  static double ReplySeconds(string text) { return Math.Min(20, Math.Max(2, text.Length * 0.125)); }

  void KeyActivity() { if (box != null) box.UserKey(); }

  bool PrepareBubble(string text) {
    if (lifetime != PetLifetime.Running || string.IsNullOrEmpty(text)) return false;
    OpenPet();
    displayedQuestion = null;
    bubbleLine = null;
    return true;
  }

  void Say(string text, double seconds) {
    if (PrepareBubble(text)) box.Say(text, seconds <= 0 ? ReplySeconds(text) : seconds);
  }

  void Hear(string text) {
    if (PrepareBubble(text)) box.Hear(text);
  }

  /// A held key waits on one request instead of asking on a timer: the host answers with the next line
  /// (or after about 25 seconds), then the next request starts at once.
  void PollTick() { box.Tick(state == "listening" || readingLine); ReadKeys(true); ReadGestures(true); UpdateParking(); PollPet(); }
  void PollPet() {
    if (capture != null && capture.Listening) { if (!waitingForPet) StartPetWait(); return; }
    if (waitingForPet && petWaitLong) CancelPetWait();
    if (!waitingForPet) StartPetQuery(false);
  }
  void StartPetWait() { StartPetQuery(true); }
  void StartPetQuery(bool holdWait) {
    int generation = ++petWaitGeneration; waitingForPet = true; petWaitLong = holdWait;
    string path = "/pet";
    if (holdWait) { long after = Math.Max(lineId, petWaitSeen); path += "?after=" + (after < 0 ? 0 : after); }
    HttpWebRequest request;
    try { request = (HttpWebRequest)WebRequest.Create(api + path); }
    catch { waitingForPet = false; petWaitLong = false; return; }
    request.Proxy = null; request.Method = "GET"; request.Timeout = request.ReadWriteTimeout = holdWait ? 30000 : 1500; petWait = request;
    ThreadPool.QueueUserWorkItem(delegate {
      Dictionary<string, object> answer = null;
      try {
        using (WebResponse response = request.GetResponse())
        using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
          answer = new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
      } catch { }
      finally { if (Object.ReferenceEquals(petWait, request)) petWait = null; }
      if (window.Dispatcher.HasShutdownStarted) return;
      window.Dispatcher.BeginInvoke(new Action(delegate {
        if (generation != petWaitGeneration) return;
        object seen;
        if (answer != null && answer.TryGetValue("lineId", out seen)) { long id = Convert.ToInt64(seen); if (id > petWaitSeen) petWaitSeen = id; }
        waitingForPet = false; petWaitLong = false; Heard(answer);
        if (holdWait && lifetime == PetLifetime.Running && capture != null && capture.Listening) StartPetWait();
      }));
    });
  }
  void CancelPetWait() {
    petWaitGeneration++; waitingForPet = false; petWaitLong = false;
    HttpWebRequest request = petWait; petWait = null;
    if (request != null) { try { request.Abort(); } catch { } }
  }

  /// Asks the service off the window's thread, and hands the answer (null when there is none) back on it.
  void Ask(string path, string method, Action<Dictionary<string, object>> then, string payload = null) {
    ThreadPool.QueueUserWorkItem(delegate {
      Dictionary<string, object> answer = null;
      try {
        HttpWebRequest request = (HttpWebRequest)WebRequest.Create(api + path);
        request.Proxy = null; request.Timeout = 1500; request.Method = method;
        if (method == "POST") { request.Headers.Add("X-Reduction", "1");
          if (payload == null && path.StartsWith("/bridge/", StringComparison.Ordinal)) payload = "[]";
          byte[] bytes = payload == null ? new byte[0] : Encoding.UTF8.GetBytes(payload);
          request.ContentLength = bytes.Length;
          if (payload != null) {
            request.Timeout = 15000; request.ContentType = "application/json; charset=utf-8";
            using (var stream = request.GetRequestStream()) stream.Write(bytes, 0, bytes.Length);
          } }
        using (WebResponse response = request.GetResponse())
        using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) {
          answer = new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
        }
      } catch { }
      if (then != null) window.Dispatcher.BeginInvoke(new Action(delegate { then(answer); }));
    });
  }

  /// Reads the keys from their file when it has been saved since they were last read.
  void ReadKeys(bool tell) {
    try {
      DateTime saved = File.GetLastWriteTimeUtc(keysFile);
      if (saved == keysRead) return;
      keysRead = saved;
      List<string> wrong = new List<string>();
      keys.Bindings = Keys.Parse(File.ReadAllText(keysFile), wrong);
      if (wrong.Count > 0) Say("快捷键里有看不懂的，这几行没有生效：\n" + string.Join("\n", wrong.ToArray()), 30);
      else if (tell) Say("快捷键已更新", 3);
    } catch { }
  }

  void ReadGestures(bool tell) {
    try {
      var file = new FileInfo(gesturesFile);
      if (file.LastWriteTimeUtc == gesturesRead) return;
      gesturesRead = file.LastWriteTimeUtc;
      if (file.Exists && file.Length > 4096) throw new FormatException("Gesture configuration is too large.");
      gestures = file.Exists ? PetGestures.Parse(File.ReadAllText(gesturesFile)) : PetGestures.Default;
    } catch {
      if (tell) Say("桌宠手势配置无效，仍使用上次生效的设置。", 8);
    }
  }

  bool RestoreBrowserChat() { if (lifetime != PetLifetime.Running || !browserLinks.Pending) return false; OpenPet(); return browserLinks.Restore(); }

  void TogglePanel() { if (lifetime != PetLifetime.Running || RestoreBrowserChat()) return; if (panel.Open) panel.Hide(); else OpenPanel(); }

  void OpenPanel() {
    if (lifetime != PetLifetime.Running) return;
    if (hiddenToTray) RestoreFromTray(); else OpenPet();
    panel.Show(url, panelData);
  }

  static EventWaitHandle PanelAsked, PetAsked, ExitAsked;

  [STAThread] static void Main(string[] args) {
    if (args.Length > 0 && args[0] == "--deliver") { Environment.Exit(WindowInput.Run(args)); return; }
    if (args.Length > 0 && args[0] == "--allow-front") { Environment.Exit(WindowInput.AllowFront()); return; }
    if (args.Length > 0 && args[0] == "--read") {
      // Looked up by name: the reader needs Windows Runtime references that other builds of this file do not carry.
      var reader = typeof(Pet).GetNestedType("WindowText", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Public);
      Environment.Exit(reader == null ? 4 : (int)reader.GetMethod("Run").Invoke(null, new object[] { args })); return;
    }
    string snapshot = null, pose = "idle", skin = null, riverArt = null; double at = 3;
    for (int i = 0; i + 1 < args.Length; i += 2) {
      if (args[i] == "--snapshot") snapshot = args[i + 1]; else if (args[i] == "--pose") pose = args[i + 1];
      else if (args[i] == "--at") at = double.Parse(args[i + 1], System.Globalization.CultureInfo.InvariantCulture);
      else if (args[i] == "--skin") skin = args[i + 1];
      else if (args[i] == "--river-art") riverArt = args[i + 1];
    }
    if (snapshot != null) { new Pet().Snapshot(snapshot, pose, at, skin, riverArt); return; }
    string installId = null;
    for (int i = 0; i + 1 < args.Length; i += 2) if (args[i] == "--installation-id") installId = args[i + 1];
    Guid installation;
    if (!Guid.TryParse(installId, out installation)) throw new ArgumentException("Supply --installation-id.");
    installId = installation.ToString("N");
    bool first;
    using (Mutex one = new Mutex(true, "ReductionPet-" + installId, out first))
    using (PanelAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetPanel-" + installId))
    using (PetAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetRestore-" + installId))
    using (ExitAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetExit-" + installId)) {
      if (!first) {
        bool panelRequested = Array.IndexOf(args, "--panel") >= 0;
        if (panelRequested) PanelAsked.Set();
        if (!panelRequested || Array.IndexOf(args, "--restore-pet") >= 0) PetAsked.Set();
        return;
      }
      new Pet().Run(args);
    }
  }

  // Input for one window, sent to that window as messages: the person's keyboard, pointer and
  // foreground window are never used. The window is never told it is active: some programs
  // answer that by taking the real foreground. Each action is sent once. The answer says how much of the window's picture changed and
  // claims nothing beyond that.
  //   ReductionPet.exe --deliver scroll|click|key|text --window <id> [--x --y] [--direction --amount --by] [--key] [--text]
  // Every value is base64 of its UTF-8 text. x and y are pixels of the picture the caller was shown:
  // --left --top say where that picture starts on the screen and --scale how much it was shrunk.
  static class WindowInput {
    [StructLayout(LayoutKind.Sequential)] struct Spot { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct Box { public int L, T, R, B; }
    [DllImport("user32.dll", EntryPoint = "PostMessageW")] static extern bool Post(IntPtr h, uint m, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr h, out Box r);
    [DllImport("user32.dll")] static extern bool ScreenToClient(IntPtr h, ref Spot p);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr h, IntPtr dc, uint flags);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsChild(IntPtr parent, IntPtr h);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, IntPtr process);
    delegate bool Each(IntPtr h, IntPtr l);
    [DllImport("user32.dll")] static extern bool EnumChildWindows(IntPtr parent, Each each, IntPtr l);
    [StructLayout(LayoutKind.Sequential)] struct Threads { public int Size, Flags; public IntPtr Active, Focus, Capture, Menu, Move, Caret; public Box CaretBox; }
    [DllImport("user32.dll")] static extern bool GetGUIThreadInfo(uint thread, ref Threads info);
    [StructLayout(LayoutKind.Sequential)] struct Key { public ushort Code, Scan; public uint Flags, Time; public IntPtr Extra; public uint Pad1, Pad2; }
    [StructLayout(LayoutKind.Sequential)] struct Sent { public uint Kind; public Key Key; }
    [DllImport("user32.dll")] static extern uint SendInput(uint count, Sent[] inputs, int size);
    [DllImport("user32.dll")] static extern bool AllowSetForegroundWindow(int process);
    /**
     * Windows refuses to let a background program bring a window forward while the person has
     * just been typing. A program that sent the last key may, and may pass that on: this sends
     * Alt with a key that means nothing in between, so no menu opens, then lets any program
     * bring its window forward until the next input.
     */
    public static int AllowFront() {
      Func<ushort, bool, Sent> key = (code, up) => new Sent { Kind = 1, Key = new Key { Code = code, Flags = up ? 2u : 0u } };
      var keys = new[] { key(0x12, false), key(0xE8, false), key(0xE8, true), key(0x12, true) };
      uint sent = SendInput((uint)keys.Length, keys, Marshal.SizeOf(typeof(Sent)));
      bool allowed = AllowSetForegroundWindow(-1);
      Console.WriteLine("{\"allowed\":" + (allowed && sent == keys.Length ? "true" : "false") + "}");
      return 0;
    }
    /** Many programs draw in a child window; a message for a place goes to the innermost one there. */
    static IntPtr Under(IntPtr window, int x, int y) {
      IntPtr found = window; long least = long.MaxValue;
      EnumChildWindows(window, (h, l) => {
        Box r; if (!IsWindowVisible(h) || !GetWindowRect(h, out r) || x < r.L || x >= r.R || y < r.T || y >= r.B) return true;
        long area = (long)(r.R - r.L) * (r.B - r.T); if (area <= least) { least = area; found = h; } return true; }, IntPtr.Zero);
      return found;
    }
    /** Keys with no place go where the window itself keeps its focus. */
    static IntPtr Focused(IntPtr window) {
      var info = new Threads(); info.Size = Marshal.SizeOf(typeof(Threads));
      return GetGUIThreadInfo(GetWindowThreadProcessId(window, IntPtr.Zero), ref info) && info.Focus != IntPtr.Zero && IsChild(window, info.Focus) ? info.Focus : window;
    }
    static IntPtr Pair(int low, int high) { return (IntPtr)(((high & 0xFFFF) << 16) | (low & 0xFFFF)); }
    static byte[] Picture(IntPtr h) {
      Box r; if (!GetWindowRect(h, out r) || r.R - r.L < 2 || r.B - r.T < 2) return new byte[0];
      int w = r.R - r.L, t = r.B - r.T;
      using (var bitmap = new System.Drawing.Bitmap(w, t)) {
        using (var g = System.Drawing.Graphics.FromImage(bitmap)) { IntPtr dc = g.GetHdc(); PrintWindow(h, dc, 2); g.ReleaseHdc(dc); }
        var data = bitmap.LockBits(new System.Drawing.Rectangle(0, 0, w, t), System.Drawing.Imaging.ImageLockMode.ReadOnly, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
        var bytes = new byte[data.Stride * t]; Marshal.Copy(data.Scan0, bytes, 0, bytes.Length); bitmap.UnlockBits(data); return bytes;
      }
    }
    static double Changed(byte[] before, byte[] after) {
      if (before.Length == 0 || before.Length != after.Length) return before.Length == after.Length ? 0 : 1;
      int different = 0, seen = 0;
      for (int i = 0; i + 2 < before.Length; i += 16) { seen++; if (before[i] != after[i] || before[i + 1] != after[i + 1] || before[i + 2] != after[i + 2]) different++; }
      return seen == 0 ? 0 : different / (double)seen;
    }
    public static int Run(string[] args) {
      SetProcessDPIAware();
      var given = new Dictionary<string, string>();
      try { for (int i = 2; i + 1 < args.Length; i += 2) given[args[i]] = Encoding.UTF8.GetString(Convert.FromBase64String(args[i + 1])); }
      catch (FormatException) { Console.WriteLine("{\"delivered\":false,\"reason\":\"unreadable value\"}"); return 2; }
      Func<string, int, int> number = (name, otherwise) => { string v; double n; return given.TryGetValue(name, out v) && double.TryParse(v, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out n) ? (int)Math.Round(n) : otherwise; };
      Func<string, string> word = name => { string v; return given.TryGetValue(name, out v) ? v.Trim().ToLowerInvariant() : ""; };
      string action = args.Length > 1 ? args[1] : "";
      IntPtr window = (IntPtr)number("--window", 0);
      Box frame;
      if (window == IntPtr.Zero || !IsWindow(window) || !GetWindowRect(window, out frame)) { Console.WriteLine("{\"delivered\":false,\"reason\":\"no such window\"}"); return 2; }
      string shrunk; double scale;
      if (!given.TryGetValue("--scale", out shrunk) || !double.TryParse(shrunk, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out scale) || scale <= 0) scale = 1;
      int left = number("--left", frame.L), top = number("--top", frame.T);
      int x = Math.Max(frame.L + 1, Math.Min(frame.R - 2, given.ContainsKey("--x") ? left + (int)Math.Round(number("--x", 0) / scale) : (frame.L + frame.R) / 2));
      int y = Math.Max(frame.T + 1, Math.Min(frame.B - 2, given.ContainsKey("--y") ? top + (int)Math.Round(number("--y", 0) / scale) : (frame.T + frame.B) / 2));
      bool placed = given.ContainsKey("--x") && given.ContainsKey("--y");
      IntPtr target = args.Length > 1 && (args[1] == "key" || args[1] == "text") && !placed ? Focused(window) : Under(window, x, y);
      var inside = new Spot { X = x, Y = y }; ScreenToClient(target, ref inside);
      string text; if (!given.TryGetValue("--text", out text)) text = "";
      int notches = 0, key = 0;
      if (action == "scroll") {
        int amount = Math.Max(1, number("--amount", 3)); amount = word("--by") == "page" ? amount * 4 : (amount + 2) / 3;
        notches = word("--direction") == "up" ? amount : word("--direction") == "down" || word("--direction") == "" ? -amount : 0;
      }
      if (action == "key") {
        string name = word("--key");
        var named = new Dictionary<string, int> { { "return", 0x0D }, { "enter", 0x0D }, { "tab", 0x09 }, { "escape", 0x1B }, { "space", 0x20 }, { "backspace", 0x08 }, { "delete", 0x2E },
          { "home", 0x24 }, { "end", 0x23 }, { "pageup", 0x21 }, { "pagedown", 0x22 }, { "left", 0x25 }, { "up", 0x26 }, { "right", 0x27 }, { "down", 0x28 } };
        if (!named.TryGetValue(name, out key) && name.Length == 1 && char.IsLetterOrDigit(name[0]) && name[0] < 128) key = char.ToUpperInvariant(name[0]);
      }
      if ((action == "scroll" && notches == 0) || (action == "key" && key == 0) || (action == "text" && text.Length == 0)) { Console.WriteLine("{\"delivered\":false,\"reason\":\"not something this can send\"}"); return 2; }
      Action send = () => {
        if (action == "scroll") {
          for (int i = 0; i < Math.Min(40, Math.Abs(notches)); i++) { Post(target, 0x020A, (IntPtr)((notches > 0 ? 120 : -120) << 16), Pair(x, y)); Thread.Sleep(25); } }
        else if (action == "click") { IntPtr at = Pair(inside.X, inside.Y); Post(target, 0x0200, IntPtr.Zero, at); Post(target, 0x0201, (IntPtr)1, at); Thread.Sleep(40); Post(target, 0x0202, IntPtr.Zero, at); }
        else if (action == "key") { Post(target, 0x0100, (IntPtr)key, (IntPtr)1); Thread.Sleep(30); Post(target, 0x0101, (IntPtr)key, unchecked((IntPtr)(long)0xC0000001)); }
        else if (action == "text") foreach (char unit in text) { Post(target, 0x0102, (IntPtr)unit, (IntPtr)1); Thread.Sleep(8); }
      };
      if (action != "scroll" && action != "click" && action != "key" && action != "text") { Console.WriteLine("{\"delivered\":false,\"reason\":\"unknown action\"}"); return 2; }
      IntPtr front = GetForegroundWindow();
      byte[] before = Picture(window);
      send(); Thread.Sleep(number("--settle", 450));
      double changed = Changed(before, Picture(window));
      // A program may bring itself forward when acted on; the person's own window gets the front back.
      bool kept = GetForegroundWindow() == front;
      if (!kept && front != IntPtr.Zero) SetForegroundWindow(front);
      Console.WriteLine("{\"delivered\":true,\"changed\":" + changed.ToString("0.000", System.Globalization.CultureInfo.InvariantCulture) +
        ",\"foregroundKept\":" + (kept ? "true" : "false") + "}");
      return 0;
    }
  }
}
