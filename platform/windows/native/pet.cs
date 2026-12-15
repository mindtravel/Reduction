// Reduction's desktop pet: a small black hole that lives on the desktop, always on top.
//
//   it breathes while idle, opens its wings while listening, spins them while thinking, pulses while speaking
//   the screen behind it is really bent round it, by the graphics card
//   the keys it answers to are listed in keys.txt beside it, one "action = key" a line, read again whenever
//       the file is saved; as it comes:
//   hold Ctrl+Space and speak, let go to send   (anywhere on the computer; its own microphone)
//   hold Ctrl+Shift+Space and speak: what was said, put in order and stripped of the spoken filler, is
//       put on the clipboard, to be pasted where it is wanted (dictation; nothing is sent to the conversation,
//       and nothing is typed anywhere)
//   Ctrl+Alt+Space opens or closes the panel; Esc puts away whichever of its windows is in front
//   what it says appears in a box above it that can be edited, copied with one click, and resized
//   click it to open or close the panel            (cards, history, settings): a card beside the pet, with no
//       title bar or frame, that goes where the pet goes. The page in it is drawn by WebView2, the web
//       engine that comes with Windows, inside the pet's own window: no browser is started
//   drag it anywhere; right-click for the menu
//
// It only shows what the service is doing and passes on what is done to it.
//
// How the bending works. Windows hands over the picture of the desktop straight from the graphics card
// (desktop duplication), only when it has changed, and without this window in it. The piece under the pet is
// laid under the pet as a picture, and a pixel shader — a few lines that run on the graphics card for every
// pixel — moves each pixel the way a heavy thing bends light.
//
//   ReductionPet.exe --url http://localhost:8780 [--panel 1]
//   ReductionPet.exe --snapshot <png> --pose <idle|listening|thinking|speaking|asleep> [--at <seconds>] [--skin handwritten_letter|study-rivers] [--river-art <png>]
//       draws the pet over a made-up background into a picture and leaves: how its looks are checked.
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
// What the pet does at a key, whatever window is in front. Which key does what is the user's to say, in a
// file of lines "action = key"; an action with nothing after the sign has no key.
//
// Two actions are held, not pressed: the key held down is speaking, and letting go sends. A tap of such a key
// is still the key it was: it is held back for a moment to see which it is, and a tap is passed on as it
// was. Typing on fast, with the next key down before this one is up, passes it on at once, ahead of that key.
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
  delegate IntPtr Hook(int code, IntPtr message, IntPtr stroke);
  [DllImport("user32.dll")] static extern IntPtr SetWindowsHookEx(int kind, Hook hook, IntPtr module, uint thread);
  [DllImport("user32.dll")] static extern bool UnhookWindowsHookEx(IntPtr hook);
  [DllImport("user32.dll")] static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr message, IntPtr stroke);
  [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern IntPtr GetModuleHandle(string name);
  [DllImport("user32.dll")] static extern short GetAsyncKeyState(int key);
  [DllImport("user32.dll")] static extern void keybd_event(byte key, byte scan, uint flags, UIntPtr extra);
  [DllImport("user32.dll")] static extern uint MapVirtualKey(uint code, uint kind);

  public class Binding { public string Action; public int Key, Mods; public bool Hold; }

  const int Ctrl = 1, Alt = 2, Shift = 4, Win = 8;
  const uint Up = 2, Extended = 1, Injected = 0x10;
  public const int HoldMs = 350;

  /// The actions there are, and whether each is held rather than pressed.
  public static readonly Dictionary<string, bool> Actions = new Dictionary<string, bool> {
    { "talk", true }, { "dictate", true }, { "panel", false }, { "full", false }, { "close", false }, { "quiet", false }, { "annotate", false }, { "point", false }
  };

  public const string Default =
@"# Reduction 桌宠的快捷键。一行一条：动作 = 按键。等号后面留空，这个动作就没有快捷键。保存后立即生效。
# 按键写法：Ctrl、Alt、Shift、Win 加一个键，用 + 连接。例如 Space、Esc、F8、Alt+Q、Ctrl+Shift+Space
#
# talk     按住说话，松开发送（日常聊天）
# dictate  按住说话，松开后整理成书面文字，放进剪贴板（AI 输入法）
# panel    打开或收起面板
# full     面板在卡片和全屏之间切换。只在面板在最前面时生效
# close    收起桌宠最前面的那个窗口（面板或回复框）。只在它们在最前面时生效，其余时候这个键照常
# quiet    让它安静：停下朗读
# annotate 圈画批注：例如 annotate = Ctrl+Shift+F8，可把手写板按键映射到同一组合
# point    指着这里问：例如 point = Ctrl+Alt+F8，截取鼠标附近内容，确认后发送
#
# talk 和 dictate 是按住才算：轻敲一下，这个键还是它原来的作用。

talk = Ctrl+Space
dictate = Ctrl+Shift+Space
panel = Ctrl+Alt+Space
full = F11
close = Esc
quiet =
annotate =
point =
";

  public List<Binding> Bindings = new List<Binding>();
  /// Whether the held keys are listened for at all.
  public bool HoldsEnabled = true;
  public Action<string> Held = delegate { }, Pressed = delegate { };
  public Action LetGo = delegate { };
  /// Whether a pressed action has anything to do just now; when not, its key is passed on untouched.
  public Func<string, bool> Applies = delegate { return true; };

  readonly Hook keep;                    // kept, or the hook would be collected while Windows still calls it
  IntPtr hook;
  readonly DispatcherTimer wait = new DispatcherTimer();
  Binding pending; bool talking; int active, passing, swallowed;

  readonly DispatcherTimer tapWindow = new DispatcherTimer();
  uint firstTap;
  public Func<bool> CanInterrupt = delegate { return false; };

  void FlushTap() {
    if (!tapWindow.IsEnabled) return;
    tapWindow.Stop();
    Send(0x20, false); Send(0x20, true);
  }

  public Keys() {
    tapWindow.Interval = TimeSpan.FromMilliseconds(HoldMs);
    tapWindow.Tick += delegate { FlushTap(); };
    keep = Each;
    wait.Interval = TimeSpan.FromMilliseconds(HoldMs);
    wait.Tick += delegate {
      wait.Stop();
      if (pending == null) return;
      FlushTap();
      string action = pending.Action; pending = null;
      if (action == "interruptOnly") {
        passing = active; active = 0; Send(passing, false); return;
      }
      talking = true;
      try { Held(action); } catch { }
    };
  }

  public bool Start() {
    if (hook == IntPtr.Zero) hook = SetWindowsHookEx(13, keep, GetModuleHandle(null), 0);
    return hook != IntPtr.Zero;
  }
  public void Stop() {
    if (hook != IntPtr.Zero) UnhookWindowsHookEx(hook);
    hook = IntPtr.Zero; wait.Stop(); FlushTap();
    if (pending != null && active != 0) { Send(active, false); Send(active, true); }
    pending = null; talking = false; active = passing = swallowed = 0;
  }

  // ── the file ──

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

  /// Reads the file's text. What cannot be read is told of in [wrong], a line each, and left out.
  public static List<Binding> Parse(string text, List<string> wrong) {
    List<Binding> made = new List<Binding>(); int number = 0;
    foreach (string raw in text.Split('\n')) {
      number++;
      string line = raw.Trim();
      if (line.Length == 0 || line[0] == '#') continue;
      int sign = line.IndexOf('=');
      string action = sign < 0 ? line : line.Substring(0, sign).Trim().ToLowerInvariant();
      if (sign < 0 || !Actions.ContainsKey(action)) { wrong.Add("第 " + number + " 行：不认识的动作 " + action); continue; }
      string keys = line.Substring(sign + 1).Trim();
      if (keys.Length == 0) continue;
      Binding binding = new Binding(); binding.Action = action; binding.Hold = Actions[action];
      bool good = true;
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
      foreach (Binding other in made) {
        if (other.Key == binding.Key && other.Mods == binding.Mods) { wrong.Add("第 " + number + " 行：" + keys + " 已经给了 " + other.Action); good = false; }
      }
      if (good) made.Add(binding);
    }
    return made;
  }

  // ── the keyboard ──

  static bool IsDown(int key) { return (GetAsyncKeyState(key) & 0x8000) != 0; }
  static int ModsNow() {
    return (IsDown(0x11) ? Ctrl : 0) | (IsDown(0x12) ? Alt : 0) | (IsDown(0x10) ? Shift : 0) | (IsDown(0x5B) || IsDown(0x5C) ? Win : 0);
  }
  static bool IsModifier(int key) { return key == 0x5B || key == 0x5C || (key >= 0x10 && key <= 0x12) || (key >= 0xA0 && key <= 0xA5); }

  Binding Find(int key, int mods, bool hold) {
    foreach (Binding binding in Bindings) if (binding.Hold == hold && binding.Key == key && binding.Mods == mods) return binding;
    return null;
  }

  static void Send(int key, bool up) { keybd_event((byte)key, (byte)MapVirtualKey((uint)key, 0), up ? Up : 0, UIntPtr.Zero); }

  IntPtr Each(int code, IntPtr message, IntPtr at) {
    if (code < 0) return CallNextHookEx(hook, code, message, at);
    Stroke stroke = (Stroke)Marshal.PtrToStructure(at, typeof(Stroke));
    if ((stroke.Flags & Injected) != 0) return CallNextHookEx(hook, code, message, at);       // what this very class passed on
    int kind = message.ToInt32(), key = (int)stroke.Key;
    bool down = kind == 0x100 || kind == 0x104;

    if (down) {
      if (key != 0x20) FlushTap();
      if (pending != null && key != active) {
        // Typing on: the held-back key goes first, then this one, both as they were pressed.
        pending = null; wait.Stop(); passing = active; Send(active, false); active = 0;
        keybd_event((byte)key, (byte)stroke.Scan, (stroke.Flags & 1) != 0 ? Extended : 0, UIntPtr.Zero);
        return (IntPtr)1;
      }
      if (key == swallowed || (key == active && (pending != null || talking))) return (IntPtr)1;   // the key repeating while held
      if (key == passing || IsModifier(key)) return CallNextHookEx(hook, code, message, at);
      int mods = ModsNow();
      Binding hold = HoldsEnabled ? Find(key, mods, true) : null;
      if (hold != null && !Applies(hold.Action)) hold = null;
      if (hold == null && key == 0x20 && mods == 0 && CanInterrupt() && Find(key, mods, false) == null)
        hold = new Binding { Action = "interruptOnly" };
      if (hold != null) { pending = hold; active = key; wait.Start(); return (IntPtr)1; }
      Binding press = Find(key, mods, false);
      if (press != null && Applies(press.Action)) {
        swallowed = key;
        string action = press.Action;
        wait.Dispatcher.BeginInvoke(new Action(delegate { try { Pressed(action); } catch { } }));
        return (IntPtr)1;
      }
      // Passed on now, it is passed on until it is let go: it does not turn into something else half way.
      passing = key;
      return CallNextHookEx(hook, code, message, at);
    }

    if (key == swallowed) { swallowed = 0; return (IntPtr)1; }
    if (key == passing) { passing = 0; return CallNextHookEx(hook, code, message, at); }
    if (key == active && pending != null) {
      // A tap: the key it was, passed on whole.
      bool plainSpace = key == 0x20 && pending.Mods == 0;
      pending = null; wait.Stop(); active = 0;
      if (plainSpace && CanInterrupt()) {
        if (tapWindow.IsEnabled && unchecked(stroke.Time - firstTap) <= HoldMs) {
          tapWindow.Stop();
          wait.Dispatcher.BeginInvoke(new Action(delegate { Pressed("interrupt"); }));
        } else {
          FlushTap(); firstTap = stroke.Time; tapWindow.Start();
        }
        return (IntPtr)1;
      }
      FlushTap();
      Send(key, false); Send(key, true);
      return (IntPtr)1;
    }
    if (key == active && talking) {
      talking = false; active = 0;
      try { LetGo(); } catch { }
      return (IntPtr)1;
    }
    return CallNextHookEx(hook, code, message, at);
  }
}

enum PetLifetime { Running, Quitting, Stopping }

partial class Pet {
  string url, api, placeFile, panelData;
  long lineId = -1;
  long? bubbleLine;
  bool readingLine;
  long petWaitSeen = -1;                                         // newest line the held request has already been given
  bool waitingForPet; HttpWebRequest petWait; int petWaitGeneration; PetCaptureClient capture;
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
    double visibleLeft = bodyStart.X + body.ActualWidth * .05 * device.M11;
    double targetLeft = monitor.Monitor.Right - visibleWidth * device.M11;
    double clipWidth = (visibleLeft - petStart.X) / device.M11 + visibleWidth;
    openPosition = new Point(window.Left, window.Top);
    parked = true;
    recoveredFromTray = false;
    pet.Clip = new RectangleGeometry(new Rect(0, 0, clipWidth, pet.ActualHeight));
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
    if (capture != null) capture.Finish(false);
    if (annotation != null) annotation.Close();
    UpdateGlobalKeys(false);
    panel.Hide();
    if (box != null) box.Hide();
    if (desktop != null) desktop.Paused = true;
    window.Hide();
  }

  internal void QuitFromTray() {
    if (lifetime != PetLifetime.Running) return;
    lifetime = PetLifetime.Quitting;
    StopM6();
    if (annotation != null) annotation.Close();
    UpdateGlobalKeys(false);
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
    poll.Stop(); UpdateGlobalKeys(false);
    if (globalKeys != null) { globalKeys.Dispose(); globalKeys = null; }
    panel.Close();
    if (box != null) box.Window.Close();
    if (desktop != null) desktop.Stop();
    if (capture != null) capture.Dispose();
    if (annotation != null) annotation.Close();
  }

  void FinishQuit() {
    StopResources();
    Application.Current.Shutdown();
  }

  internal void RestoreFromTray() {
    if (lifetime != PetLifetime.Running || window.Dispatcher.HasShutdownStarted) return;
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
    poll.Tick += delegate {
      box.Tick(state == "listening" || readingLine); ReadKeys(true); ReadGestures(true);
      UpdateParking();
      if (capture != null && capture.Listening) {
        // While the key is held one request stays open until the host has another line.
        if (!waitingForPet) StartPetWait();
      } else {
        if (waitingForPet) CancelPetWait();
        if (!waitingForPet) {
          waitingForPet = true;
          Ask("/pet", "GET", delegate(Dictionary<string, object> answer) { waitingForPet = false; Heard(answer); });
        }
      }
    };
    poll.Start();

    // Speaking: a key held, anywhere. The pet itself is only clicked and dragged.
    box = new ReplyBox(url, panelData);
    box.ApplySkin(replySkin, replyTheme);
    browserLinks = new PetBrowserLinks(box, panel, PetBrowserLinks.Launch);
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
      WaitHandle[] requests = PetAsked == null ? new WaitHandle[] { PanelAsked } : new WaitHandle[] { PanelAsked, PetAsked };
      try {
        while (!window.Dispatcher.HasShutdownStarted) {
          int requested = WaitHandle.WaitAny(requests);
          window.Dispatcher.BeginInvoke(new Action(delegate {
            if (requested == 0) OpenPanel(); else RestoreFromTray();
          }));
        }
      } catch (ObjectDisposedException) { }
    });
    asked.IsBackground = true; asked.Start();

    keys.Held = delegate(string action) {
      if(annotation.PointerActive&&action=="talk")annotation.FirstContact();
      else if (!annotation.Active) {
        // Dictation ends on the clipboard. It is emptied the moment the key goes down, so a paste
        // gives either nothing or what was just said, and never what an earlier turn left there.
        if (action == "dictate") box.ClearClipboard();
        OpenPet(); capture.Begin(action == "dictate");
      }
    };
    keys.LetGo = delegate { if(annotation.PointerActive)annotation.ReleasePointer();else {capture.Finish(true);CancelPetWait();} };
    spaceFile = System.IO.Path.Combine(home, "pet-space.txt");
    try { keys.HoldsEnabled = File.ReadAllText(spaceFile).Trim() != "off"; } catch { }
    keys.CanInterrupt = delegate { return !annotation.Active && (state == "speaking" || state == "thinking"); };
    keys.Pressed = delegate(string action) {
      if (action == "panel") TogglePanel();
      else if (action == "annotate") OpenAnnotation(null);
      else if (action == "point") OpenPointer();
      else if (action == "full") panel.ToggleFull();
      else if (action == "interrupt") {
        if (state == "speaking") Ask("/bridge/stopSpeaking", "POST", null);
        else if (state == "thinking") Ask("/pet/interrupt", "POST", null);
      }
      else if (action == "quiet") Ask("/bridge/stopSpeaking", "POST", null);
      else if (action == "close") {
        // From the whole screen, the first press brings it back to a card; the next puts it away.
        if (panel.IsFront && panel.Full) panel.ToggleFull();
        else if (panel.IsFront) panel.Hide(); else if (box.Shown) box.Hide(); else panel.Hide();
      }
    };
    // Closing is for the pet's own windows: anywhere else the key is whatever it is there.
    keys.Applies = delegate(string action) {
      if (annotation.Active) return annotation.PointerActive&&action=="talk";
      if (action == "full") return panel.IsFront;
      return action != "close" || ((panel.IsFront || box.IsFront || window.IsActive) && (panel.Open || box.Shown));
    };
    keysFile = System.IO.Path.Combine(home, "keys.txt");
    try { if (!File.Exists(keysFile)) File.WriteAllText(keysFile, Keys.Default.Replace("\r\n", "\n").Replace("\n", "\r\n"), new UTF8Encoding(true)); } catch { }
    ReadKeys(false);
    gesturesFile = System.IO.Path.Combine(home, "pet-gestures.txt");
    try { if (!File.Exists(gesturesFile)) File.WriteAllText(gesturesFile, PetGestures.DefaultText); } catch { }
    ReadGestures(false);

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
    Add(menu, "收起桌宠", HideToTray);
    Add(menu, "发送到 Codex…", CodexChat.Show);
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
    using (var tray = new PetTray(RestoreFromTray, OpenPanel, HideToTray, QuitFromTray)) {
      application.Run(window);
    }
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

  void UpdateGlobalKeys(bool connected) {
    connected = connected && lifetime == PetLifetime.Running;
    if (globalKeys == null) return;
    if (connected && globalKeys.Acquire()) {
      if (!keys.Start()) globalKeys.Release();
    } else if (!connected) {
      if (capture != null) capture.Finish(false);
      keys.Stop();
      globalKeys.Release();
    }
  }

  void Heard(Dictionary<string, object> now) {
    if (lifetime != PetLifetime.Running) return;
    object reading;
    readingLine = now != null && now.TryGetValue("readingLine", out reading) && Object.Equals(reading, true);
    object reportedState, reportedLine;
    bool connected = now != null && now.TryGetValue("state", out reportedState) && reportedState is string &&
      now.ContainsKey("lineId") && now.TryGetValue("line", out reportedLine) && reportedLine is string;
    UpdateGlobalKeys(connected && !hiddenToTray);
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
  void StartPetWait() {
    int generation = ++petWaitGeneration;
    waitingForPet = true;
    long after = Math.Max(lineId, petWaitSeen);
    HttpWebRequest request;
    try {
      request = (HttpWebRequest)WebRequest.Create(api + "/pet?after=" + (after < 0 ? 0 : after));
    } catch { waitingForPet = false; return; }
    request.Proxy = null; request.Method = "GET";
    request.Timeout = request.ReadWriteTimeout = 30000;
    petWait = request;
    ThreadPool.QueueUserWorkItem(delegate {
      Dictionary<string, object> answer = null;
      try {
        using (WebResponse response = request.GetResponse())
        using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) {
          answer = new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
        }
      } catch { }
      finally { if (Object.ReferenceEquals(petWait, request)) petWait = null; }
      if (window.Dispatcher.HasShutdownStarted) return;
      window.Dispatcher.BeginInvoke(new Action(delegate {
        if (generation != petWaitGeneration) return;
        object seen;
        if (answer != null && answer.TryGetValue("lineId", out seen)) {
          long id = Convert.ToInt64(seen);
          if (id > petWaitSeen) petWaitSeen = id;
        }
        waitingForPet = false;
        Heard(answer);
        if (lifetime == PetLifetime.Running && capture != null && capture.Listening) StartPetWait();
      }));
    });
  }

  /// Ends the request that is waiting: letting go, losing the service or quitting leaves no thread behind.
  void CancelPetWait() {
    petWaitGeneration++;
    waitingForPet = false;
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

  static EventWaitHandle PanelAsked, PetAsked;

  [STAThread] static void Main(string[] args) {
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
    using (PetAsked = new EventWaitHandle(false, EventResetMode.AutoReset, "ReductionPetRestore-" + installId)) {
      if (!first) {
        bool panelRequested = Array.IndexOf(args, "--panel") >= 0;
        if (panelRequested) PanelAsked.Set();
        if (!panelRequested || Array.IndexOf(args, "--restore-pet") >= 0) PetAsked.Set();
        return;
      }
      new Pet().Run(args);
    }
  }
}
