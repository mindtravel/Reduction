// Reduction's desktop pet: a small black hole that lives on the desktop, always on top.
//
//   it breathes while idle, opens its wings while listening, spins them while thinking, pulses while speaking
//   the screen behind it is really bent round it, by the graphics card
//   the keys it answers to are listed in keys.txt beside it, one "action = key" a line, read again whenever
//       the file is saved; as it comes:
//   hold the space bar and speak, let go to send   (anywhere on the computer; its own microphone)
//   hold Ctrl and the space bar and speak: what was said, put in order and stripped of the spoken filler, is
//       put on the clipboard, to be pasted where it is wanted (dictation; nothing is sent to the conversation,
//       and nothing is typed anywhere)
//   Ctrl+Shift+Space opens or closes the panel; Esc puts away whichever of its windows is in front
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

static class PetConnectionDefaults {
  private static readonly Lazy<Dictionary<string, object>> values = new Lazy<Dictionary<string, object>>(delegate {
    using (var stream = typeof(PetConnectionDefaults).Assembly.GetManifestResourceStream("Reduction.desktop-defaults.json")) {
      if (stream == null) throw new InvalidOperationException("Missing packaged desktop defaults");
      using (var reader = new StreamReader(stream))
        return new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
    }
  });
  public static string Host { get { return (string)values.Value["pcHost"]; } }
  public static string BindHost { get { return (string)values.Value["bindHost"]; } }
  public static string Url { get { return new UriBuilder(Uri.UriSchemeHttp, Host, (int)values.Value["port"]).Uri.GetLeftPart(UriPartial.Authority); } }
  public static string ProxyBypass { get { return "--proxy-bypass-list=" + Host + ";" + BindHost; } }
}

sealed class PetTray : IDisposable {
  readonly Forms.NotifyIcon icon;
  readonly Forms.ContextMenuStrip menu;
  readonly System.Drawing.Icon logo;

  public PetTray(Action restore, Action openPanel, Action hide, Action quit) {
    string file = System.IO.Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "reduction.ico");
    logo = File.Exists(file) ? new System.Drawing.Icon(file, Forms.SystemInformation.SmallIconSize)
                             : System.Drawing.Icon.ExtractAssociatedIcon(System.Reflection.Assembly.GetExecutingAssembly().Location);
    menu = new Forms.ContextMenuStrip();
    menu.ShowImageMargin = false;
    menu.Items.Add("找回桌宠", null, delegate { restore(); });
    menu.Items.Add("打开主面板", null, delegate { openPanel(); });
    menu.Items.Add("收起桌宠", null, delegate { hide(); });
    menu.Items.Add(new Forms.ToolStripSeparator());
    menu.Items.Add("退出桌宠", null, delegate { quit(); });

    icon = new Forms.NotifyIcon();
    icon.Text = "Reduction";
    icon.Icon = logo;
    icon.ContextMenuStrip = menu;
    icon.MouseClick += delegate(object sender, Forms.MouseEventArgs e) {
      if (e.Button == Forms.MouseButtons.Left) restore();
    };
    icon.Visible = true;
  }

  public void Dispose() {
    icon.Visible = false;
    icon.Dispose();
    menu.Dispose();
    if (logo != null) logo.Dispose();
  }
}

// ── the bending, as the graphics card runs it ─────────────────────────────
class LensEffect : ShaderEffect {
  // Distances are in units of the square the pet sits in: its side is 1, its centre at 0.5.
  const string Source = @"
sampler2D behind : register(s0);
float swirl : register(c0);
float4 main(float2 uv : TEXCOORD) : COLOR {
  float2 d = uv - 0.5;
  float r = max(length(d), 0.0001);
  float hole = 0.23, outer = 0.495;
  float f = saturate((outer - r) / (outer - hole));      // 1 at the rim of the hole, 0 where the bending ends
  f = f * f * (3 - 2 * f);
  float from = r - 0.8 * hole * hole / r * f;            // how far out this pixel's light really comes from;
                                                         // below zero it came round the far side
  float s, c; sincos(swirl * f * f, s, c);               // and it is dragged round, most at the rim
  float2 dir = d / r;
  float4 light = tex2D(behind, 0.5 + float2(dir.x * c - dir.y * s, dir.x * s + dir.y * c) * from);
  float edge = saturate((outer - r) / (outer * 0.22));   // toward its outer edge the bent picture is all but the
  edge = edge * edge * (3 - 2 * edge);                   // real screen: there it thins out into it, so no edge shows
  float a = edge * step(hole * 0.55, r);
  return float4(light.rgb * a, a);
}";

  [DllImport("d3dcompiler_47.dll")]
  static extern int D3DCompile(byte[] source, UIntPtr size, string name, IntPtr defines, IntPtr include,
      [MarshalAs(UnmanagedType.LPStr)] string entry, [MarshalAs(UnmanagedType.LPStr)] string target, uint flags1, uint flags2, out IntPtr code, out IntPtr errors);

  public static readonly DependencyProperty InputProperty = RegisterPixelShaderSamplerProperty("Input", typeof(LensEffect), 0);
  public static readonly DependencyProperty SwirlProperty =
      DependencyProperty.Register("Swirl", typeof(double), typeof(LensEffect), new UIPropertyMetadata(0.8, PixelShaderConstantCallback(0)));
  public Brush Input { get { return (Brush)GetValue(InputProperty); } set { SetValue(InputProperty, value); } }
  public double Swirl { get { return (double)GetValue(SwirlProperty); } set { SetValue(SwirlProperty, value); } }

  /// The effect, or null when the shader cannot be built on this machine.
  public static LensEffect Create() {
    try {
      byte[] text = Encoding.ASCII.GetBytes(Source);
      IntPtr code, errors;
      // ps_2_0: the oldest kind there is, so it also runs where the graphics card is not used.
      if (D3DCompile(text, (UIntPtr)text.Length, "lens", IntPtr.Zero, IntPtr.Zero, "main", "ps_2_0", 0, 0, out code, out errors) < 0) return null;
      IntPtr at = Com.Call<Com.GetPointer>(code, 3)(code);
      byte[] bytes = new byte[(int)Com.Call<Com.GetPointer>(code, 4)(code)];
      Marshal.Copy(at, bytes, 0, bytes.Length);
      Marshal.Release(code);
      LensEffect effect = new LensEffect();
      PixelShader shader = new PixelShader();
      shader.SetStreamSource(new MemoryStream(bytes));
      effect.PixelShader = shader;
      effect.UpdateShaderValue(InputProperty);
      effect.UpdateShaderValue(SwirlProperty);
      return effect;
    } catch { return null; }
  }
}

// ── calling into the graphics system ──────────────────────────────────────
// Its objects are reached by the position of a method in the object's table; the positions are fixed by Windows.
static class Com {
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate IntPtr GetPointer(IntPtr self);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Query(IntPtr self, ref Guid id, out IntPtr found);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Get(IntPtr self, out IntPtr found);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int GetAt(IntPtr self, uint index, out IntPtr found);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int GetOutputDesc(IntPtr self, out OutputDesc desc);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Duplicate(IntPtr self, IntPtr device, out IntPtr duplication);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Acquire(IntPtr self, uint timeoutMs, out FrameInfo info, out IntPtr resource);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Simple(IntPtr self);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int CreateTexture(IntPtr self, ref TextureDesc desc, IntPtr initial, out IntPtr texture);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate void GetTextureDesc(IntPtr self, out TextureDesc desc);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate void CopyPart(IntPtr self, IntPtr to, uint toSub, uint x, uint y, uint z, IntPtr from, uint fromSub, ref Box box);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int GetRects(IntPtr self, uint size, IntPtr buffer, out uint used);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate int Map(IntPtr self, IntPtr resource, uint sub, int kind, uint flags, out Mapped mapped);
  [UnmanagedFunctionPointer(CallingConvention.StdCall)] public delegate void Unmap(IntPtr self, IntPtr resource, uint sub);

  [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] public struct OutputDesc {
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Name;
    public int Left, Top, Right, Bottom, Attached, Rotation; public IntPtr Monitor;
  }
  [StructLayout(LayoutKind.Sequential)] public struct FrameInfo {
    public long LastPresentTime, LastMouseUpdateTime; public uint AccumulatedFrames; public int RectsCoalesced, ProtectedContentMaskedOut;
    public int PointerX, PointerY, PointerVisible; public uint TotalMetadataBufferSize, PointerShapeBufferSize;
  }
  [StructLayout(LayoutKind.Sequential)] public struct TextureDesc {
    public uint Width, Height, MipLevels, ArraySize; public int Format; public uint SampleCount, SampleQuality; public int Usage; public uint BindFlags, CpuAccessFlags, MiscFlags;
  }
  [StructLayout(LayoutKind.Sequential)] public struct Box { public uint Left, Top, Front, Right, Bottom, Back; }
  [StructLayout(LayoutKind.Sequential)] public struct Mapped { public IntPtr Data; public uint RowPitch, DepthPitch; }

  public static T Call<T>(IntPtr self, int slot) where T : class {
    return (T)(object)Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(Marshal.ReadIntPtr(self), slot * IntPtr.Size), typeof(T));
  }
  public static IntPtr As(IntPtr self, string id) {
    Guid guid = new Guid(id); IntPtr found;
    if (Call<Query>(self, 0)(self, ref guid, out found) < 0) throw new InvalidOperationException("no " + id);
    return found;
  }
}

// ── the picture of the desktop, from the graphics card ────────────────────
class Desktop {
  [DllImport("d3d11.dll")] static extern int D3D11CreateDevice(IntPtr adapter, int driver, IntPtr software, uint flags, IntPtr levels, uint levelCount, uint sdk, out IntPtr device, out int level, out IntPtr context);
  [DllImport("user32.dll")] static extern bool SetWindowDisplayAffinity(IntPtr window, uint affinity);
  /// Keeps a window out of every picture taken of the screen, this one's included. False where Windows cannot.
  public static bool KeepOut(IntPtr window, bool exclude = true) { return SetWindowDisplayAffinity(window, exclude ? 0x11u : 0u); }

  IntPtr device, context, output, duplication, small;     // small: a piece of the desktop the size of the pet, readable from here
  int left, top, width, height;
  public volatile bool Paused;
  public volatile int X, Y;                               // where on the screen the piece wanted is, set by the window
  public volatile float ReadMs; public volatile int Reads;
  readonly int side; readonly int[] piece; readonly object gate = new object(); volatile bool fresh, running;
  IntPtr rects = Marshal.AllocHGlobal(16 * 4096);

  public Desktop(int side) {
    this.side = side; piece = new int[side * side];
    int level;
    if (D3D11CreateDevice(IntPtr.Zero, 1, IntPtr.Zero, 0x20, IntPtr.Zero, 0, 7, out device, out level, out context) < 0) throw new InvalidOperationException("no graphics device");
    IntPtr dxgi = Com.As(device, "54ec77fa-1377-44e6-8c32-88fd5f44c84c"), adapter, first;
    Com.Call<Com.Get>(dxgi, 7)(dxgi, out adapter);
    if (Com.Call<Com.GetAt>(adapter, 7)(adapter, 0, out first) < 0) throw new InvalidOperationException("no screen");
    Com.OutputDesc desc; Com.Call<Com.GetOutputDesc>(first, 7)(first, out desc);
    left = desc.Left; top = desc.Top;
    output = Com.As(first, "00cddea8-939b-4b83-a340-a685226666cc");
    Open();
  }

  void Open() {
    if (Com.Call<Com.Duplicate>(output, 22)(output, device, out duplication) < 0) throw new InvalidOperationException("the desktop cannot be read");
  }

  public void Start() {
    running = true;
    Thread worker = new Thread(Run); worker.IsBackground = true; worker.Start();
  }
  public void Stop() { running = false; }

  /// Whether this frame changed anything inside the square at (x, y). Windows says which parts of the desktop changed.
  bool Touched(Com.FrameInfo info, int x, int y) {
    if (info.TotalMetadataBufferSize == 0) return false;
    if (info.TotalMetadataBufferSize > 16 * 4096) return true;                       // too much changed to list: assume so
    uint used;
    if (Com.Call<Com.GetRects>(duplication, 10)(duplication, 16 * 4096, rects, out used) < 0 || used > 0) return true;   // things were moved about
    if (Com.Call<Com.GetRects>(duplication, 9)(duplication, 16 * 4096, rects, out used) < 0) return true;
    for (int i = 0; i < used / 16; i++) {
      int l = Marshal.ReadInt32(rects, i * 16), t = Marshal.ReadInt32(rects, i * 16 + 4), r = Marshal.ReadInt32(rects, i * 16 + 8), b = Marshal.ReadInt32(rects, i * 16 + 12);
      if (l < x + side && r > x && t < y + side && b > y) return true;
    }
    return false;
  }

  void Run() {
    Stopwatch clock = Stopwatch.StartNew();
    int atX = int.MinValue, atY = int.MinValue; bool have = false;
    while (running) {
      if (Paused) { Thread.Sleep(33); continue; }
      try {
        Com.FrameInfo info; IntPtr resource;
        // Waits for the desktop to change, but no longer than a frame: the pet may have been moved meanwhile.
        int result = Com.Call<Com.Acquire>(duplication, 8)(duplication, 16, out info, out resource);
        if (result == unchecked((int)0x887A0026)) {         // the desktop was taken away (a mode change, the lock screen): ask again
          Marshal.Release(duplication); Thread.Sleep(500); Open(); have = false; continue;
        }
        if (result < 0) continue;                           // nothing changed in this while
        int x = X - left, y = Y - top;
        // Only the piece under the pet is fetched, and only when that piece changed or the pet has moved.
        if (info.LastPresentTime != 0 && (!have || x != atX || y != atY || Touched(info, x, y))) {
          long began = clock.ElapsedTicks;
          IntPtr texture = Com.As(resource, "6f15aaf2-d208-4e89-9ab4-489535d34f9c");
          if (small == IntPtr.Zero) {
            Com.TextureDesc desc; Com.Call<Com.GetTextureDesc>(texture, 10)(texture, out desc);
            width = (int)desc.Width; height = (int)desc.Height;
            desc.Width = desc.Height = (uint)side; desc.Usage = 3; desc.BindFlags = 0; desc.CpuAccessFlags = 0x20000; desc.MiscFlags = 0;
            Com.Call<Com.CreateTexture>(device, 5)(device, ref desc, IntPtr.Zero, out small);
          }
          // What lies off the screen is left out, and stays black.
          int fromX = Math.Max(0, x), fromY = Math.Max(0, y), toX = Math.Min(width, x + side), toY = Math.Min(height, y + side);
          if (toX > fromX && toY > fromY) {
            Com.Box box = new Com.Box { Left = (uint)fromX, Top = (uint)fromY, Front = 0, Right = (uint)toX, Bottom = (uint)toY, Back = 1 };
            Com.Call<Com.CopyPart>(context, 46)(context, small, 0, (uint)(fromX - x), (uint)(fromY - y), 0, texture, 0, ref box);
            Com.Mapped mapped;
            if (Com.Call<Com.Map>(context, 14)(context, small, 0, 1, 0, out mapped) >= 0) {
              lock (gate) {
                if (toX - fromX < side || toY - fromY < side) Array.Clear(piece, 0, piece.Length);
                for (int row = fromY - y; row < toY - y; row++) {
                  Marshal.Copy(new IntPtr(mapped.Data.ToInt64() + (long)row * mapped.RowPitch + (fromX - x) * 4), piece, row * side + (fromX - x), toX - fromX);
                }
                fresh = true;
              }
              Com.Call<Com.Unmap>(context, 15)(context, small, 0);
              atX = x; atY = y; have = true;
            }
          }
          Marshal.Release(texture);
          ReadMs = ReadMs * 0.9f + (float)((clock.ElapsedTicks - began) * 1000.0 / Stopwatch.Frequency) * 0.1f; Reads++;
        }
        Marshal.Release(resource);
        Com.Call<Com.Simple>(duplication, 14)(duplication);
      } catch { Thread.Sleep(200); }
    }
  }

  /// The newest piece, if there is one not yet shown.
  public bool Take(WriteableBitmap into) {
    if (!fresh) return false;
    lock (gate) { into.WritePixels(new Int32Rect(0, 0, side, side), piece, side * 4, 0); fresh = false; }
    return true;
  }
}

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
    { "talk", true }, { "dictate", true }, { "panel", false }, { "full", false }, { "close", false }, { "quiet", false }, { "annotate", false }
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
#
# talk 和 dictate 是按住才算：轻敲一下，这个键还是它原来的作用。

talk = Space
dictate = Ctrl+Space
panel = Ctrl+Shift+Space
full = F11
close = Esc
quiet =
annotate =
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

sealed class ReductionTextField : TextBox {
  public ReductionTextField() {
    FontSize = 15;
    FontFamily = new FontFamily("Microsoft YaHei UI, Segoe UI");
  }
}

// ── the box the pet speaks in ─────────────────────────────────────────────
// A themed CARD beside the pet. Its context menu supports copying, editing and closing.
// The window fits its content and never takes the
// keyboard by appearing — only when clicked.
class ReplyBox {
  const double ReplyCornerRadius = 12;
  [DllImport("user32.dll")] static extern int SetWindowRgn(IntPtr window, IntPtr region, bool redraw);
  [DllImport("gdi32.dll")] static extern IntPtr CreateRoundRectRgn(int left, int top, int right, int bottom, int width, int height);
  public readonly Window Window = new Window();
  readonly TextBox text = new ReductionTextField();
  readonly RichTextBox preview = new RichTextBox();
  readonly Border card = new Border();
  readonly ScrollViewer replyScroll = new ScrollViewer();
  Brush surface = Brushes.Black, ink = Brushes.White, border = Brushes.DimGray;
  string skin = "";
  bool placing;
  double renderedHeight;

  readonly Microsoft.Web.WebView2.Wpf.WebView2 cardView = new Microsoft.Web.WebView2.Wpf.WebView2();
  readonly Uri cardPage;
  enum RenderState { Hidden, Pending, Rendered, Fallback, Editing }
  readonly DispatcherTimer renderTimeout = new DispatcherTimer { Interval = TimeSpan.FromSeconds(4) };
  RenderState renderState;
  bool cardReady, cardLoadFailed;
  int version;
  public Action<string, Action<bool>> SubmitAnswer;
  readonly TextBox answer = new ReductionTextField();
  readonly StackPanel replies = new StackPanel();
  readonly WrapPanel options = new WrapPanel();
  readonly Button send = new Button();
  bool sending;
  readonly Button cite = new Button();
  System.Windows.Controls.Primitives.Popup cardPicker;
  public Action<Action<string>> ReadAnswerCardIndex;
  public Action<string> OpenCard;
  public Action<string> OpenExternal;
  static readonly System.Text.RegularExpressions.Regex spans = new System.Text.RegularExpressions.Regex(
    @"(`+)[\s\S]*?\1|!\[[^\]\r\n]*\]\([^\r\n)]*\)|(?<!!)\[(?<label>(?:\\[^\r\n]|[^\]\\\r\n])+)\]\((?<target>#card=[^()\s]+|(?i:https?://)(?:[^\s()<>]|\([^\s()<>]*\))+)\)|(?<bare>(?i:https?://)[^\s<>""'`，。！？；、]+)");
  readonly ContextMenu actions = new ContextMenu();
  DateTime until = DateTime.MinValue;
  bool kept, setting;
  bool live; double liveFloor;                                   // words still being heard, and the height they keep
  public Func<Point> Anchor;                                      // the point its bottom edge is centred on
  public Func<Rect> PetBounds;                                    // pet and work area share screen DIP coordinates
  public Func<Rect> WorkArea;

  public ReplyBox(string service, string profile) {
    cardPage = new Uri(new Uri(service), "/pet-reply.html");
    Window.WindowStyle = WindowStyle.None; Window.Background = Brushes.Black;
    Window.Topmost = true; Window.ShowInTaskbar = false; Window.ShowActivated = false; Window.Title = "Reduction Reply";
    Window.ResizeMode = ResizeMode.NoResize; Window.SizeToContent = SizeToContent.Manual;
    Window.Width = 400; Window.Height = 64; Window.MaxWidth = 520;

    card.Background = Brushes.Black;
    card.BorderBrush = border; card.BorderThickness = new Thickness(1);
    card.CornerRadius = new CornerRadius(ReplyCornerRadius);
    card.Padding = new Thickness(10, 6, 10, 6);
    DockPanel rows = new DockPanel();
    MenuItem copy = new MenuItem { Header = "复制全文" };
    copy.Click += delegate { Copy(); };
    MenuItem edit = new MenuItem { Header = "编辑原文" };
    edit.Click += delegate {
      if (cardView.Visibility == Visibility.Visible) { cardView.Focus(); return; }
      renderTimeout.Stop(); renderState = RenderState.Editing;
      cardView.Visibility = preview.Visibility = Visibility.Collapsed;
      text.Visibility = Visibility.Visible; kept = true; Place(); text.Focus();
    };
    MenuItem close = new MenuItem { Header = "关闭" };
    close.Click += delegate { Hide(); };
    actions.Items.Add(copy); actions.Items.Add(edit); actions.Items.Add(close);
    card.ContextMenu = actions;
    Window.PreviewKeyDown += delegate(object sender, KeyEventArgs e) {
      if (e.Key == Key.Escape) { Hide(); e.Handled = true; }
    };
    replies.Visibility = Visibility.Collapsed;
    replies.Children.Add(options);
    DockPanel inputRow = new DockPanel();
    Style(send, "发送"); send.Focusable = true;
    DockPanel.SetDock(send, Dock.Right); inputRow.Children.Add(send);
    Style(cite, "引用卡片"); cite.Focusable = true; cite.Visibility = Visibility.Collapsed;
    cite.Click += delegate { PickAnswerCard(); };
    DockPanel.SetDock(cite, Dock.Right); inputRow.Children.Add(cite);
    answer.Background = Brushes.Black; answer.Foreground = Brushes.White; answer.CaretBrush = Brushes.White;
    answer.BorderBrush = Brushes.DimGray; answer.MinWidth = 135; answer.Padding = new Thickness(5, 2, 5, 2);
    answer.ToolTip = "输入自己的回答";
    System.Windows.Automation.AutomationProperties.SetName(answer, "输入自己的回答");
    inputRow.Children.Add(answer); replies.Children.Add(inputRow);
    replyScroll.Content = replies; replyScroll.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
    replyScroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
    replyScroll.Visibility = Visibility.Collapsed;
    DockPanel.SetDock(replyScroll, Dock.Bottom); rows.Children.Add(replyScroll);
    send.Click += delegate { SendAnswer(answer.Text); };
    answer.KeyDown += delegate(object sender, KeyEventArgs e) {
      if (e.Key == Key.Enter) { e.Handled = true; SendAnswer(answer.Text); }
    };
    text.Background = Brushes.Transparent; text.BorderThickness = new Thickness(0);
    text.Foreground = new SolidColorBrush(Color.FromRgb(0xF2, 0xF2, 0xF2)); text.CaretBrush = Brushes.White;
    text.SelectionBrush = new SolidColorBrush(Color.FromRgb(0x5B, 0x8D, 0xEF));
    text.TextWrapping = TextWrapping.Wrap; text.AcceptsReturn = true; text.MaxWidth = 480;
    text.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
    // Edited by hand, it is the user's now: it stays until closed.
    text.TextChanged += delegate { if (!setting) { kept = true; Place(); } };
    preview.Background = text.Background; preview.Foreground = text.Foreground;
    preview.BorderThickness = new Thickness(0); preview.FontFamily = text.FontFamily;
    preview.FontSize = text.FontSize; preview.MaxWidth = text.MaxWidth;
    preview.IsReadOnly = true; preview.IsDocumentEnabled = true;
    preview.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
    preview.Visibility = Visibility.Collapsed;
    Grid content = new Grid(); content.Children.Add(text); content.Children.Add(preview);
    cardView.DefaultBackgroundColor = System.Drawing.Color.Black;
    cardView.CreationProperties = new Microsoft.Web.WebView2.Wpf.CoreWebView2CreationProperties {
      UserDataFolder = profile, AdditionalBrowserArguments = PetConnectionDefaults.ProxyBypass
    };
    cardView.Width = 420; cardView.Height = 1; cardView.Visibility = Visibility.Collapsed;
    cardView.NavigationStarting += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationStartingEventArgs e) {
      if (e.Uri != cardPage.AbsoluteUri) e.Cancel = true;
      else { cardReady = false; cardLoadFailed = false; }
    };
    cardView.NavigationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationCompletedEventArgs e) {
      if (!e.IsSuccess) { cardLoadFailed = true; RenderFallback(); }
    };
    cardView.CoreWebView2InitializationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2InitializationCompletedEventArgs e) {
      if (!e.IsSuccess) { RenderFallback(); return; }
      var web = cardView.CoreWebView2;
      web.Settings.IsStatusBarEnabled = false;
      web.ContextMenuRequested += delegate(object source, Microsoft.Web.WebView2.Core.CoreWebView2ContextMenuRequestedEventArgs menu) {
        menu.Handled = true; actions.PlacementTarget = cardView; actions.IsOpen = true;
      };
      web.NewWindowRequested += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2NewWindowRequestedEventArgs args) { args.Handled = true; };
      web.PermissionRequested += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2PermissionRequestedEventArgs args) { args.State = Microsoft.Web.WebView2.Core.CoreWebView2PermissionState.Deny; };
      web.WebMessageReceived += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2WebMessageReceivedEventArgs args) {
        if (args.Source != cardPage.AbsoluteUri) return;
        string value; try { value = args.TryGetWebMessageAsString(); } catch { return; }
        ReceiveCard(value);
      };
    };
    content.Children.Add(cardView);
    rows.Children.Add(content);
    card.Child = rows; Window.Content = card;
    Window.SourceInitialized += delegate { RoundWindow(Window.ActualWidth, Window.ActualHeight); };
    Window.SizeChanged += delegate { Place(); RoundWindow(Window.ActualWidth, Window.ActualHeight); };
    renderTimeout.Tick += delegate { RenderFallback(); };
  }

  void Style(Button button, object label) {
    button.Content = label; button.Margin = new Thickness(6, 0, 0, 0); button.Padding = new Thickness(8, 1, 8, 2);
    button.Background = surface; button.BorderBrush = border; button.BorderThickness = new Thickness(0);
    button.Foreground = ink; button.FontSize = 12; button.Cursor = Cursors.Hand;
    button.Focusable = false;
  }

  static bool ThemeColor(Dictionary<string, object> theme, string name, out Color value) {
    value = Colors.Black; object raw;
    if (theme == null || !theme.TryGetValue(name, out raw) || !(raw is string) ||
        !System.Text.RegularExpressions.Regex.IsMatch((string)raw, @"\A#[0-9a-fA-F]{6}\z")) return false;
    value = (Color)ColorConverter.ConvertFromString((string)raw); return true;
  }

  // Colors come from InstalledSkins.petAppearance; native code has no skin-to-color table.
  public void ApplySkin(string id, Dictionary<string, object> theme) {
    id = id ?? ""; Color nextSurface, nextInk, nextBorder;
    bool palette = ThemeColor(theme, "surface", out nextSurface) &
      ThemeColor(theme, "ink", out nextInk) & ThemeColor(theme, "border", out nextBorder);
    bool colorsChanged = palette && (((SolidColorBrush)surface).Color != nextSurface ||
      ((SolidColorBrush)ink).Color != nextInk || ((SolidColorBrush)border).Color != nextBorder);
    if (skin == id && !colorsChanged) return;
    skin = id;
    if (palette) {
      surface = new SolidColorBrush(nextSurface); ink = new SolidColorBrush(nextInk); border = new SolidColorBrush(nextBorder);
    }
    Window.Background = surface; PaintNative(card); PaintNative(actions);
    if (cardPicker != null) PaintNative(cardPicker.Child);
    Color background = ((SolidColorBrush)surface).Color;
    cardView.DefaultBackgroundColor = System.Drawing.Color.FromArgb(background.A, background.R, background.G, background.B);
    if (cardReady && cardView.CoreWebView2 != null && renderState != RenderState.Hidden) {
      var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
      cardView.CoreWebView2.PostWebMessageAsJson(serializer.Serialize(new { type = "skin", skin = skin, version = version }));
    }
  }

  void PaintNative(DependencyObject node) {
    if (node == null || node == cardView) return;
    var control = node as Control;
    if (control != null) { control.Background = surface; control.Foreground = ink; control.BorderBrush = border; }
    var field = node as System.Windows.Controls.Primitives.TextBoxBase;
    if (field != null) { field.CaretBrush = ink; field.SelectionBrush = border; }
    var block = node as TextBlock; if (block != null) block.Foreground = ink;
    var panel = node as System.Windows.Controls.Panel; if (panel != null) panel.Background = surface;
    var edge = node as Border; if (edge != null) { edge.Background = surface; edge.BorderBrush = border; }
    var words = node as System.Windows.Documents.TextElement; if (words != null) words.Foreground = ink;
    foreach (object child in LogicalTreeHelper.GetChildren(node)) PaintNative(child as DependencyObject);
  }

  public static Rect FromPixels(Rect pixels, Matrix fromDevice) {
    pixels.Transform(fromDevice); return pixels;
  }

  public static Rect ScreenWorkArea(Window owner) {
    Panel.MonitorInfo monitor;
    if (Panel.ReadMonitor(new WindowInteropHelper(owner).Handle, out monitor)) {
      var source = PresentationSource.FromVisual(owner);
      Matrix fromDevice = source == null || source.CompositionTarget == null ? Matrix.Identity : source.CompositionTarget.TransformFromDevice;
      return FromPixels(new Rect(monitor.Work.Left, monitor.Work.Top,
        monitor.Work.Right - monitor.Work.Left, monitor.Work.Bottom - monitor.Work.Top), fromDevice);
    }
    return SystemParameters.WorkArea;
  }

  static double Clamp(double value, double low, double high) { return Math.Max(low, Math.Min(value, high)); }

  // Pure geometry: both providers and the returned rectangle use the same screen DIP coordinates.
  public static Rect ChooseBounds(Rect pet, Rect work, Size wanted, double gap) {
    if (work.IsEmpty || work.Width <= 16 || work.Height <= 16) return Rect.Empty;
    Rect area = new Rect(work.Left + 8, work.Top + 8, work.Width - 16, work.Height - 16);
    double width = Math.Min(wanted.Width, area.Width), height = Math.Min(wanted.Height, area.Height);
    var regions = new[] {
      new Rect(area.Left, area.Top, area.Width, Math.Max(0, Math.Min(area.Bottom, pet.Top - gap) - area.Top)),
      new Rect(area.Left, Math.Max(area.Top, Math.Min(area.Bottom, pet.Bottom + gap)), area.Width,
        Math.Max(0, area.Bottom - Math.Max(area.Top, pet.Bottom + gap))),
      new Rect(area.Left, area.Top, Math.Max(0, Math.Min(area.Right, pet.Left - gap) - area.Left), area.Height),
      new Rect(Math.Max(area.Left, Math.Min(area.Right, pet.Right + gap)), area.Top,
        Math.Max(0, area.Right - Math.Max(area.Left, pet.Right + gap)), area.Height)
    };
    Rect best = Rect.Empty; double score = -1;
    for (int i = 0; i < regions.Length; i++) {
      Rect region = regions[i];
      double w = Math.Min(width, region.Width), h = Math.Min(height, region.Height);
      if (w < Math.Min(160, width) || h < Math.Min(64, height)) continue;
      double x = i == 2 ? region.Right - w : i == 3 ? region.Left : Clamp(pet.Left + pet.Width / 2 - w / 2, region.Left, region.Right - w);
      double y = i == 0 ? region.Bottom - h : i == 1 ? region.Top : Clamp(pet.Top + pet.Height / 2 - h / 2, region.Top, region.Bottom - h);
      Rect candidate = new Rect(x, y, w, h);
      if (w == width && h == height) return candidate;
      if (w * h > score) { best = candidate; score = w * h; }
    }
    return best;
  }

  bool LayoutReply() {
    if (placing) return true;
    placing = true;
    try {
      Rect area = WorkArea == null ? SystemParameters.WorkArea : WorkArea();
      if (area.IsEmpty || area.Width <= 16 || area.Height <= 16) return false;
      double wide = Math.Min(400, area.Width - 16), inner = Math.Max(1, wide - 22);
      // This measuring element is never collapsed, even while the link or CARD view is visible.
      var measure = new TextBlock { Text = text.Text, TextWrapping = TextWrapping.Wrap,
        FontFamily = text.FontFamily, FontSize = text.FontSize, FontStyle = text.FontStyle,
        FontWeight = text.FontWeight, Padding = text.Padding };
      measure.Measure(new Size(inner, Double.PositiveInfinity));
      double bodyHeight = renderState == RenderState.Rendered ? renderedHeight : Math.Max(24, Math.Ceiling(measure.DesiredSize.Height));
      if (live) {
        // Three lines are there from the first word; more text makes it taller, a rewrite never shorter.
        if (liveFloor <= 0) {
          measure.Text = "国\n国\n国"; measure.Measure(new Size(inner, Double.PositiveInfinity));
          liveFloor = Math.Ceiling(measure.DesiredSize.Height);
        }
        liveFloor = bodyHeight = Math.Max(bodyHeight, liveFloor);
      }
      double answerHeight = 0;
      if (replies.Visibility == Visibility.Visible) {
        replies.Measure(new Size(inner, Double.PositiveInfinity));
        answerHeight = Math.Min(120, Math.Ceiling(replies.DesiredSize.Height));
      }
      // The reply may grow with its text, but not take the whole desktop: past this point the
      // reply viewport scrolls and the pet keeps room to stay visible beside it.
      double bodyLimit = Math.Max(120, (area.Height - 16) * .65 - answerHeight);
      bodyHeight = Math.Min(bodyHeight, bodyLimit);
      Size wanted = new Size(wide, bodyHeight + answerHeight + 14);
      bool positioned = PetBounds != null || Anchor != null;
      Rect bounds;
      if (positioned) {
        Rect petBounds;
        if (PetBounds != null) petBounds = PetBounds();
        else { Point at = Anchor(); petBounds = new Rect(at.X, at.Y, 0, 0); }
        bounds = ChooseBounds(petBounds, area, wanted, PetBounds == null ? 0 : 12);
        if (bounds.IsEmpty) return false;
      } else bounds = new Rect(0, 0, wanted.Width, Math.Min(wanted.Height, area.Height - 16));
      inner = Math.Max(1, bounds.Width - 22);
      answerHeight = Math.Min(answerHeight, Math.Max(0, (bounds.Height - 14) * .45));
      double viewport = Math.Max(1, bounds.Height - 14 - answerHeight);
      text.Width = preview.Width = cardView.Width = inner;
      text.MaxHeight = preview.MaxHeight = cardView.Height = viewport;
      replyScroll.MaxHeight = answerHeight;
      if (Math.Abs(Window.Width - bounds.Width) > .1) Window.Width = bounds.Width;
      if (Math.Abs(Window.Height - bounds.Height) > .1) Window.Height = bounds.Height;
      RoundWindow(bounds.Width, bounds.Height);
      if (positioned) {
        if (Double.IsNaN(Window.Left) || Math.Abs(Window.Left - bounds.Left) > .1) Window.Left = bounds.Left;
        if (Double.IsNaN(Window.Top) || Math.Abs(Window.Top - bounds.Top) > .1) Window.Top = bounds.Top;
      }
      return true;
    } finally { placing = false; }
  }

  void RoundWindow(double width, double height) {
    if (width <= 0 || height <= 0) return;
    var handle = new WindowInteropHelper(Window).Handle;
    if (handle == IntPtr.Zero) return;
    var source = PresentationSource.FromVisual(Window);
    double scale = source == null || source.CompositionTarget == null ? 1 : source.CompositionTarget.TransformToDevice.M11;
    int round = (int)Math.Round(ReplyCornerRadius * scale);
    SetWindowRgn(handle, CreateRoundRectRgn(0, 0, (int)Math.Round(width * scale) + 1,
      (int)Math.Round(height * scale) + 1, round, round), true);
  }

  /// Puts what the box holds on the clipboard, and says on the button whether it got there.
  public bool Copy() {
    // Another program may hold the clipboard for a moment: asked a few times before giving up.
    for (int attempt = 0; attempt < 6; attempt++) {
      try { Clipboard.SetDataObject(text.Text, true); return true; }
      catch { Thread.Sleep(40); }
    }
    return false;
  }

  public bool Shown { get { return Window.IsVisible; } }
  public bool IsFront { get { return Window.IsActive; } }

  void RenderFallback() {
    if (renderState != RenderState.Pending) return;
    renderTimeout.Stop();
    renderState = RenderState.Fallback;
    cardView.Visibility = Visibility.Collapsed;
    Place();
  }

  void ReceiveCard(string value) {
    if (value == "ready") { cardReady = true; SendCard(); return; }
    string[] parts = value.Split(new[] { ':' }, 3);
    int received;
    if (parts.Length < 2 || !int.TryParse(parts[1], out received) || received != version) return;
    if (parts[0] == "fallback" && parts.Length == 2) { RenderFallback(); return; }
    if (parts.Length != 3 || (renderState != RenderState.Pending && renderState != RenderState.Rendered)) return;
    if (parts[0] == "edited" && renderState == RenderState.Rendered) {
      try {
        string edited = Encoding.UTF8.GetString(Convert.FromBase64String(parts[2]));
        setting = true; text.Text = edited; setting = false;
        kept = true;
      } catch { setting = false; }
      return;
    }
    if (parts[0] == "external" && renderState == RenderState.Rendered && Shown) {
      if (OpenExternal != null) OpenExternal(parts[2]);
      return;
    }
    if (parts[0] == "card" && renderState == RenderState.Rendered && Shown && parts[2].Length > 0) {
      if (OpenCard != null) OpenCard(parts[2]);
      return;
    }
    int height;
    if (parts[0] != "height" || !int.TryParse(parts[2], out height) || height <= 0) return;
    renderTimeout.Stop();
    renderState = RenderState.Rendered;
    renderedHeight = Math.Max(24, height) + 2;
    preview.Visibility = text.Visibility = Visibility.Collapsed;
    cardView.Visibility = Visibility.Visible;
    Place();
  }

  void SendCard() {
    if (!cardReady || renderState != RenderState.Pending) return;
    var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
    cardView.CoreWebView2.PostWebMessageAsJson(serializer.Serialize(new {version = version, words = text.Text, skin = skin}));
  }

  /// Shows [words] for [seconds]; while the mouse is on it, or it is being worked in, it stays.
  void ShowLinks(string words) {
    var paragraph = new System.Windows.Documents.Paragraph();
    int offset = 0;
    foreach (System.Text.RegularExpressions.Match match in spans.Matches(words)) {
      bool bare = match.Groups["bare"].Success;
      if (!bare && !match.Groups["target"].Success) continue;
      string target = bare ? match.Value.TrimEnd('.', ',', ';', ':', '!', '?') : match.Groups["target"].Value;
      if (bare) {
        int balance = 0;
        foreach (char c in target) { if (c == '(') balance++; if (c == ')') balance--; }
        while (balance < 0 && target.EndsWith(")", StringComparison.Ordinal)) { target = target.Substring(0, target.Length - 1); balance++; }
      }
      bool cardLink = target.StartsWith("#card=", StringComparison.Ordinal);
      string name = cardLink ? Uri.UnescapeDataString(target.Substring(6)) : null;
      if (cardLink && String.IsNullOrWhiteSpace(name)) continue;
      paragraph.Inlines.Add(new System.Windows.Documents.Run(words.Substring(offset, match.Index - offset)));
      var link = new System.Windows.Documents.Hyperlink(new System.Windows.Documents.Run(bare ? target : System.Text.RegularExpressions.Regex.Replace(match.Groups["label"].Value, @"\\([\\\[\]*_~\x60<>&!])", "$1")));
      link.Foreground = ink; link.ToolTip = cardLink ? name : target;
      link.Click += delegate {
        if (cardLink) { if (OpenCard != null) OpenCard(name); }
        else if (OpenExternal != null) OpenExternal(target);
      };
      paragraph.Inlines.Add(link);
      offset = match.Index + (bare ? target.Length : match.Length);
    }
    preview.Document.Blocks.Clear();
    bool linked = offset > 0;
    if (linked) {
      paragraph.Inlines.Add(new System.Windows.Documents.Run(words.Substring(offset)));
      paragraph.Margin = new Thickness(0); preview.Document.PagePadding = new Thickness(0);
      preview.Document.Blocks.Add(paragraph);
    }
    preview.Visibility = linked ? Visibility.Visible : Visibility.Collapsed;
    text.Visibility = linked ? Visibility.Collapsed : Visibility.Visible;
    if (linked) preview.ScrollToHome();
  }

  public void EnableAnswerCardReferences() {
    answer.MaxLength = 2000;
    cite.Visibility = Visibility.Visible;
    Place();
  }

  void CloseCardPicker() {
    if (cardPicker != null) cardPicker.IsOpen = false;
    cardPicker = null;
  }

  void PickAnswerCard() {
    if (sending || ReadAnswerCardIndex == null || cite.Visibility != Visibility.Visible) return;
    CloseCardPicker();
    int questionVersion = version, start = answer.SelectionStart, replaced = answer.SelectionLength;
    var search = new ReductionTextField { Margin = new Thickness(4) };
    System.Windows.Automation.AutomationProperties.SetName(search, "搜索卡片");
    var list = new ListBox { MaxHeight = 180, MinHeight = 40 };
    System.Windows.Automation.AutomationProperties.SetName(list, "可引用的卡片");
    var status = new TextBlock { Text = "正在读取卡片…", Margin = new Thickness(4) };
    var pick = new Button { Content = "插入引用", IsEnabled = false, Margin = new Thickness(4) };
    var content = new StackPanel { Width = 280, Background = surface };
    content.Children.Add(search); content.Children.Add(list); content.Children.Add(status); content.Children.Add(pick);
    var popup = new System.Windows.Controls.Primitives.Popup {
      Child = new Border { Child = content, Background = surface, BorderBrush = border, BorderThickness = new Thickness(1) },
      PlacementTarget = cite, Placement = System.Windows.Controls.Primitives.PlacementMode.Bottom, StaysOpen = false
    };
    cardPicker = popup;
    PaintNative(popup.Child);
    Action insert = delegate {
      var card = list.SelectedItem as ListBoxItem;
      if (card == null || version != questionVersion || !popup.IsOpen || sending) return;
      var row = (KeyValuePair<string,string>)card.Tag;
      string title = System.Text.RegularExpressions.Regex.Replace(row.Value, @"[\\\[\]*_~\x60<>&!]", @"\$0");
      string link = "[" + title + "](#card=" + Uri.EscapeDataString(row.Key).Replace("(", "%28").Replace(")", "%29") + ")";
      if (answer.Text.Length - replaced + link.Length > answer.MaxLength) {
        status.Text = "回答最多 2000 字，放不下这条引用。"; return;
      }
      popup.IsOpen = false;
      answer.Focus(); answer.Select(start, replaced); answer.SelectedText = link;
      answer.Select(start + link.Length, 0);
    };
    pick.Click += delegate { insert(); };
    list.SelectionChanged += delegate { pick.IsEnabled = list.SelectedItem != null; };
    list.MouseDoubleClick += delegate { insert(); };
    content.PreviewKeyDown += delegate(object sender, KeyEventArgs e) {
      if (e.Key == Key.Escape) { e.Handled = true; popup.IsOpen = false; answer.Focus(); }
      else if (e.Key == Key.Enter) { e.Handled = true; insert(); }
    };
    popup.IsOpen = true; search.Focus();
    ReadAnswerCardIndex(delegate(string json) {
      if (!popup.IsOpen || version != questionVersion) return;
      try {
        var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
        var rows = serializer.Deserialize<List<Dictionary<string,object>>>(json);
        var cards = new List<KeyValuePair<string,string>>();
        var counts = new Dictionary<string,int>();
        foreach (var row in rows) {
          object id, name;
          if (!row.TryGetValue("id", out id) || !row.TryGetValue("name", out name) ||
              String.IsNullOrWhiteSpace(id as string) || String.IsNullOrWhiteSpace(name as string)) continue;
          string title = (string)name;
          cards.Add(new KeyValuePair<string,string>((string)id, title));
          int count; counts.TryGetValue(title, out count); counts[title] = count + 1;
        }
        Action filter = delegate {
          list.Items.Clear();
          foreach (var card in cards) {
            if (card.Value.IndexOf(search.Text, StringComparison.OrdinalIgnoreCase) < 0 &&
                card.Key.IndexOf(search.Text, StringComparison.OrdinalIgnoreCase) < 0) continue;
            string label = counts[card.Value] > 1 ? card.Value + " · " + card.Key : card.Value;
            list.Items.Add(new ListBoxItem { Content = label, Tag = card, ToolTip = label, Background = surface, Foreground = ink });
          }
          status.Text = list.Items.Count == 0 ? "没有匹配的卡片" : "";
        };
        search.TextChanged += delegate { filter(); }; filter();
      } catch (Exception) { status.Text = "未能读取卡片，请重新打开重试。"; }
    });
  }

  void SendAnswer(string value) {
    value = value.Trim();
    if (sending || value.Length == 0 || SubmitAnswer == null || (answer.MaxLength > 0 && value.Length > answer.MaxLength)) return;
    CloseCardPicker();
    sending = true; kept = true; cite.IsEnabled = send.IsEnabled = options.IsEnabled = answer.IsEnabled = false;
    answer.Text = value; send.Content = "发送中";
    int submittedVersion = version;
    SubmitAnswer(value, delegate(bool ok) {
      if (version != submittedVersion) return;
      sending = false; cite.IsEnabled = send.IsEnabled = options.IsEnabled = answer.IsEnabled = true;
      send.Content = ok ? "发送" : "重试";
      if (ok) { answer.Clear(); options.Children.Clear(); replies.Visibility = replyScroll.Visibility = Visibility.Collapsed; kept = false; Place(); }
      else { kept = true; answer.Focus(); }
    });
  }

  /// Shows words that are still being heard. They change several times a second, so they stay plain text
  /// in a box that keeps its size: nothing is rendered again, swapped or made smaller while they change.
  public void Hear(string words) {
    if (!live) {
      CloseCardPicker(); renderTimeout.Stop();
      cite.Visibility = Visibility.Collapsed; answer.MaxLength = 0;
      version++; renderState = RenderState.Fallback; renderedHeight = 0;
      sending = false; send.IsEnabled = options.IsEnabled = answer.IsEnabled = true; send.Content = "发送";
      replies.Visibility = replyScroll.Visibility = Visibility.Collapsed;
      options.Children.Clear(); answer.Clear();
      cardView.Visibility = preview.Visibility = Visibility.Collapsed; text.Visibility = Visibility.Visible;
      live = true; liveFloor = 0; kept = false;
    } else if (text.Text == words) return;
    setting = true; text.Text = words; setting = false;
    until = DateTime.Now.AddSeconds(600);
    if (!LayoutReply()) return;
    if (!Window.IsVisible) { Window.Show(); Place(); }
    text.ScrollToEnd();
  }

  public void Say(string words, double seconds, System.Collections.IEnumerable choices = null) {
    CloseCardPicker(); live = false;
    cite.Visibility = Visibility.Collapsed; cite.IsEnabled = true; answer.MaxLength = 0;
    version++; renderState = RenderState.Pending; renderedHeight = 0;
    sending = false; send.IsEnabled = options.IsEnabled = answer.IsEnabled = true; send.Content = "发送";
    cardView.Visibility = Visibility.Collapsed;
    replies.Visibility = replyScroll.Visibility = choices == null ? Visibility.Collapsed : Visibility.Visible;
    options.Children.Clear(); answer.Clear();
    if (choices != null) foreach (object item in choices) {
      string value = item as string;
      if (String.IsNullOrWhiteSpace(value)) continue;
      Button choice = new Button(); Style(choice, value.Length > 26 ? value.Substring(0, 25) + "…" : value);
      choice.ToolTip = value; choice.Focusable = true;
      choice.Click += delegate { SendAnswer(value); };
      options.Children.Add(choice);
    }
    setting = true; text.Text = words; setting = false;
    ShowLinks(words);
    text.ScrollToHome(); kept = false;
    until = DateTime.Now.AddSeconds(seconds);
    // Keep the plain-text fallback visible until the rendered document reports its size.
    cardView.Height = 1; cardView.Visibility = Visibility.Hidden;
    if (!LayoutReply()) return;
    if (!Window.IsVisible) Window.Show();
    renderTimeout.Stop(); renderTimeout.Start();
    if (cardView.Source == null) cardView.Source = cardPage;
    else if (cardLoadFailed && cardView.CoreWebView2 != null) cardView.CoreWebView2.Reload();
    else SendCard();
    Place();
  }

  public void Hide() {
    CloseCardPicker(); renderTimeout.Stop(); renderState = RenderState.Hidden; version++;
    kept = live = false;
    Window.Hide();
  }

  public void ResumeAfterBrowser() {
    // Explicitly reopening a reply keeps its existing document, selection and unfinished answer.
    kept = true;
    Window.Show(); Place();
  }

  /// Called now and then: the box goes when its time is up and nobody is at it.
  public void Tick(bool hold) {
    if (!Window.IsVisible || hold || kept || sending || (cardPicker != null && cardPicker.IsOpen) || answer.Text.Length > 0 || Window.IsMouseOver || Window.IsActive) return;
    if (DateTime.Now > until) Hide();
  }

  public void Place() {
    if (Window.IsVisible && !LayoutReply()) Window.Hide();
  }
}

// ── the panel ─────────────────────────────────────────────────────────────
// The full page — conversation, cards, settings — as a card beside the pet: a bare window of the pet's own
// with the page drawn in it by WebView2. It opens beside the pet at the size it was left at; any edge or
// corner drags it to another size, and it can take the whole screen and come back. Closing it only puts
// it away, so that it is there at once the next time.
//
// The window has no frame of its own, so the page cannot be dragged by: it is the page that asks, through
// messages — "resize:<edge>" when one of its edges is pressed, "fullscreen" to change between the two.
// A native-only entry point: the web service and phone cannot dispatch messages.
class CodexChat {
  class Entry {
    public Guid Id;
    public string Title;
    public DateTime Time;
    public override string ToString() { return Title + "  ·  " + Time.ToLocalTime().ToString("MM-dd HH:mm") + "  ·  " + Id.ToString("N").Substring(0, 8); }
  }
  static List<Entry> Chats() {
    string home = Environment.GetEnvironmentVariable("CODEX_HOME");
    if (String.IsNullOrEmpty(home)) home = System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".codex");
    var index = new Dictionary<Guid, Entry>();
    var json = new System.Web.Script.Serialization.JavaScriptSerializer();
    using (var file = new FileStream(System.IO.Path.Combine(home,"session_index.jsonl"),FileMode.Open,FileAccess.Read,FileShare.ReadWrite | FileShare.Delete))
    using (var reader = new StreamReader(file,Encoding.UTF8)) {
      string line;
      while ((line=reader.ReadLine()) != null) {
        try {
          var item=json.Deserialize<Dictionary<string,object>>(line);
          Guid id; DateTime time;
          if (!Guid.TryParse(Convert.ToString(item["id"]),out id)) continue;
          DateTime.TryParse(Convert.ToString(item["updated_at"]),out time);
          index[id]=new Entry { Id=id, Title=Convert.ToString(item["thread_name"]), Time=time };
        } catch (ArgumentException) { } catch (KeyNotFoundException) { }
      }
    }
    var result=new List<Entry>(index.Values);
    result.Sort((a,b)=>b.Time.CompareTo(a.Time)); return result;
  }
  static string Executable() {
    string root=System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"OpenAI","Codex","bin");
    foreach(var process in Process.GetProcessesByName("codex")) {
      using(process) { try { string path=process.MainModule.FileName;
        if(path.StartsWith(root+System.IO.Path.DirectorySeparatorChar,StringComparison.OrdinalIgnoreCase)) return path;
      } catch(System.ComponentModel.Win32Exception) {} catch(InvalidOperationException) {} }
    }
    string[] candidates=Directory.GetFiles(root,"codex.exe",SearchOption.AllDirectories);
    if(candidates.Length==0) throw new FileNotFoundException("找不到本机 Codex CLI。");
    Array.Sort(candidates,(a,b)=>File.GetLastWriteTimeUtc(b).CompareTo(File.GetLastWriteTimeUtc(a)));return candidates[0];
  }
  // Win32 argv quoting, including backslashes immediately before a quote or the closing delimiter.
  static string Quote(string value) {
    var b=new StringBuilder("\""); int slashes=0;
    foreach(char c in value) {
      if(c=='\\') {slashes++;continue;}
      b.Append('\\',c=='"' ? 2*slashes+1 : slashes); b.Append(c);slashes=0;
    }
    return b.Append('\\',2*slashes).Append('"').ToString();
  }
  internal static string Queue(Guid id,string message) {
    if(String.IsNullOrWhiteSpace(message)||message.Length>8000) throw new ArgumentException("消息需要 1 到 8000 个字符。");
    var start=new ProcessStartInfo(Executable(),"queue --thread "+id.ToString()+" --message="+Quote(message)+" --resume");
    start.UseShellExecute=false;start.CreateNoWindow=true;start.RedirectStandardOutput=true;start.RedirectStandardError=true;
    start.StandardOutputEncoding=Encoding.UTF8;start.StandardErrorEncoding=Encoding.UTF8;
    using(var proc=Process.Start(start)) {
      var stdout=proc.StandardOutput.ReadToEndAsync();var stderr=proc.StandardError.ReadToEndAsync();
      if(!proc.WaitForExit(30000)) {try{proc.Kill();}catch(InvalidOperationException){} throw new IOException("等待超时。请先查看目标聊天，避免重复发送。");}
      var detail=(stdout.Result+"\n"+stderr.Result).Trim();
      if(proc.ExitCode!=0) throw new IOException(detail.Length==0?"Codex 未接受消息。":detail);
      if(detail.IndexOf("could not resume thread",StringComparison.OrdinalIgnoreCase)>=0) return "已排队，当前会话未被自动唤醒。请勿重复发送。\n"+detail;
      return "已交给 Codex 队列。\n"+detail;
    }
  }
  static Window open;
  public static void Show() {
    if(open!=null){open.Activate();return;}
    var w=new Window { Title="发送到 Codex",Width=480,Height=365,MinWidth=340,MinHeight=300,Topmost=true,WindowStartupLocation=WindowStartupLocation.CenterScreen };
    var stack=new StackPanel{Margin=new Thickness(16)};w.Content=stack;
    var list=new ComboBox();var message=new ReductionTextField{AcceptsReturn=true,TextWrapping=TextWrapping.Wrap,Height=88,MaxLength=8000,VerticalScrollBarVisibility=ScrollBarVisibility.Auto,Margin=new Thickness(0,10,0,10)};
    var send=new Button{Content="发送到所选聊天",Padding=new Thickness(8),IsEnabled=false};
    var status=new ReductionTextField{IsReadOnly=true,BorderThickness=new Thickness(0),TextWrapping=TextWrapping.Wrap,Height=85,VerticalScrollBarVisibility=ScrollBarVisibility.Auto};
    stack.Children.Add(new TextBlock{Text="已有 Codex 聊天"});stack.Children.Add(list);stack.Children.Add(message);stack.Children.Add(send);stack.Children.Add(status);
    try{list.ItemsSource=Chats();if(list.Items.Count==0)status.Text="没有找到已命名的本机聊天。";}catch(Exception e){status.Text=e.Message;}
    bool busy=false;Action update=delegate{send.IsEnabled=!busy && list.SelectedItem!=null && !String.IsNullOrWhiteSpace(message.Text);};
    list.SelectionChanged+=delegate{update();};message.TextChanged+=delegate{update();};
    send.Click+=async delegate{var target=(Entry)list.SelectedItem;var text=message.Text;busy=true;update();list.IsEnabled=false;message.IsReadOnly=true;status.Text="正在提交…";
      try{status.Text=await System.Threading.Tasks.Task.Run(()=>Queue(target.Id,text));message.Clear();}catch(Exception e){status.Text=e.Message;}
      finally{busy=false;list.IsEnabled=true;message.IsReadOnly=false;update();}
    };
    w.Closing+=delegate(object sender,System.ComponentModel.CancelEventArgs e){if(busy)e.Cancel=true;};
    w.Closed+=delegate{open=null;};open=w;w.Show();
  }
}

class Panel {
  [StructLayout(LayoutKind.Sequential)] internal struct Bounds { public int Left, Top, Right, Bottom; }
  [StructLayout(LayoutKind.Sequential)] internal struct MonitorInfo { public int Size; public Bounds Monitor, Work; public uint Flags; }
  [StructLayout(LayoutKind.Sequential)] struct ScreenPoint { public int X, Y; }
  [DllImport("user32.dll")] static extern bool GetCursorPos(out ScreenPoint point);
  [DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(ScreenPoint point, uint flags);
  [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr window, uint flags);
  [DllImport("user32.dll", CharSet=CharSet.Auto)] static extern bool GetMonitorInfo(IntPtr monitor, ref MonitorInfo info);
  [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr window, out Bounds rect);
  [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr window, IntPtr after, int x, int y, int width, int height, uint flags);
  Bounds restoredBounds;
  internal static bool ReadMonitor(IntPtr window, out MonitorInfo info) {
    info = new MonitorInfo { Size = Marshal.SizeOf(typeof(MonitorInfo)) };
    return GetMonitorInfo(MonitorFromWindow(window, 2), ref info);
  }
  internal static bool ReadCursorMonitor(IntPtr window, out MonitorInfo info) {
    ScreenPoint point;
    if (GetCursorPos(out point)) {
      info = new MonitorInfo { Size = Marshal.SizeOf(typeof(MonitorInfo)) };
      if (GetMonitorInfo(MonitorFromPoint(point, 2), ref info)) return true;
    }
    return ReadMonitor(window, out info);
  }

  internal static Point RecoveryLocation(Bounds window, Bounds work) {
    int width = window.Right - window.Left, height = window.Bottom - window.Top;
    int centerX = window.Left + width / 2, centerY = window.Top + height / 2;
    bool nearby = centerX >= work.Left && centerX < work.Right && centerY >= work.Top && centerY < work.Bottom;
    int margin = Math.Max(8, width / 32);
    int maxX = work.Right - width, maxY = work.Bottom - height;
    int x = maxX < work.Left ? work.Left + (work.Right - work.Left - width) / 2 :
      Math.Max(work.Left, Math.Min(maxX, nearby ? window.Left : maxX - margin));
    int y = maxY < work.Top ? maxY :
      Math.Max(work.Top, Math.Min(maxY, nearby ? window.Top : maxY - margin));
    return new Point(x, y);
  }

  internal static bool MovePetWithinWorkArea(IntPtr window, Bounds work) {
    Bounds bounds;
    if (!GetWindowRect(window, out bounds)) return false;
    Point location = RecoveryLocation(bounds, work);
    if (location.X == bounds.Left && location.Y == bounds.Top) return false;
    const uint NoResize = 0x0001, NoZOrder = 0x0004, NoActivation = 0x0010;
    return SetWindowPos(window, IntPtr.Zero, (int)location.X, (int)location.Y, 0, 0, NoResize | NoZOrder | NoActivation);
  }

  [DllImport("user32.dll")] static extern int SetWindowRgn(IntPtr window, IntPtr region, bool redraw);
  [DllImport("gdi32.dll")] static extern IntPtr CreateRoundRectRgn(int left, int top, int right, int bottom, int width, int height);
  [DllImport("user32.dll")] static extern bool ReleaseCapture();
  [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, uint message, IntPtr w, IntPtr l);

  /// The size it has until the user gives it another, and the least it may be made.
  public const int Width = 520, Height = 720, LeastWidth = 340, LeastHeight = 420;

  Window host; Microsoft.Web.WebView2.Wpf.WebView2 view;
  PetGaze gaze;
  GazeResultOverlay gazeResults;
  static readonly string[] GazeResultStates = { "idle", "preview", "calibrating", "tracking", "lost", "paused", "error" };
  readonly System.Web.Script.Serialization.JavaScriptSerializer gazeJson = new System.Web.Script.Serialization.JavaScriptSerializer();
  /// Where the card's top left corner goes, for a card of the given size.
  public Func<double, double, Point> Place;
  /// Told when the page cannot be drawn here at all.
  public Action<string> Failed = delegate { };
  /// Where the size the user gave it is kept.
  public string SizeFile;
  public Action<string> OpenExternal;
  internal Action YieldToWorkspaceFolder;

  double width = Width, height = Height;
  bool full, leaving, moving, pageReady;
  DispatcherTimer navigationRetry;
  string gazeTestToken; // Empty for an older panel using untagged full-screen requests.
  bool wasFullBeforeGazeTest;
  string reviewCard;

  public void ReviewCard(string name) {
    reviewCard = name;
    TellPage();
  }

  public bool Open { get { return host != null && host.IsVisible; } }
  public bool IsFront { get { return host != null && host.IsVisible && host.IsActive; } }
  public bool Full { get { return full; } }

  public void Show(string url, string dataFolder) {
    if (leaving) return;
    if (host == null) Build(url, dataFolder);
    if (host == null) return;
    ResumeAfterBrowser();
  }

  public void ResumeAfterBrowser() { if (!leaving && host != null) { host.Show(); Follow(); host.Activate(); } }

  bool Current(Microsoft.Web.WebView2.Wpf.WebView2 expected) {
    return !leaving && host != null && Object.ReferenceEquals(view, expected);
  }

  bool AcceptInitialization(Microsoft.Web.WebView2.Wpf.WebView2 expected, bool success, string why) {
    if (!Current(expected)) return false;
    if (!success) { Fail(why); return false; }
    return true;
  }

  void Build(string url, string dataFolder) {
    if (leaving) return;
    try {
      try {
        string[] kept = File.ReadAllText(SizeFile).Split(',');
        width = Math.Max(LeastWidth, double.Parse(kept[0], System.Globalization.CultureInfo.InvariantCulture));
        height = Math.Max(LeastHeight, double.Parse(kept[1], System.Globalization.CultureInfo.InvariantCulture));
      } catch { }
      Rect work = SystemParameters.WorkArea;
      width = Math.Min(width, work.Width); height = Math.Min(height, work.Height);

      host = new Window();
      var builtHost = host;
      host.WindowStyle = WindowStyle.None; host.ResizeMode = ResizeMode.NoResize; host.ShowInTaskbar = false;
      host.Background = Brushes.Black; host.Title = "Reduction Panel"; host.Width = width; host.Height = height;
      host.MinWidth = LeastWidth; host.MinHeight = LeastHeight;
      host.WindowStartupLocation = WindowStartupLocation.Manual;
      host.SourceInitialized += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) Shape(); };
      host.SizeChanged += delegate {
        if (leaving || !Object.ReferenceEquals(host,builtHost)) return;
        Shape();
        if (full || !host.IsVisible) return;
        // A size reached by dragging is the user's: kept, and used from now on.
        width = host.ActualWidth; height = host.ActualHeight;
        try { File.WriteAllText(SizeFile, string.Format(System.Globalization.CultureInfo.InvariantCulture, "{0:0},{1:0}", width, height)); } catch { }
      };
      host.Closing += delegate(object sender, System.ComponentModel.CancelEventArgs e) {
        if (!leaving && Object.ReferenceEquals(host,builtHost)) { e.Cancel = true; builtHost.Hide(); }
      };
      gaze = new PetGaze(host.Dispatcher, PublishGaze, GazeViewportBounds, GazeInViewport);
      host.LocationChanged += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) gaze.CheckCalibrationBounds(); };
      host.Deactivated += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) gaze.ClearPoint(); };
      host.IsVisibleChanged += delegate {
        if (leaving || !Object.ReferenceEquals(host,builtHost)) return;
        if (!Open) {
          gaze.StopCurrent();
          SetGazeTest(false, gazeTestToken);
          HideGazeResults();
        }
        PublishGaze(new { type = "gaze", kind = "visibility", visible = Open });
      };

      view = new Microsoft.Web.WebView2.Wpf.WebView2();
      var builtView = view;
      view.SizeChanged += delegate { if (Current(builtView)) gaze.CheckCalibrationBounds(); };
      view.DefaultBackgroundColor = System.Drawing.Color.Black;
      Microsoft.Web.WebView2.Wpf.CoreWebView2CreationProperties how = new Microsoft.Web.WebView2.Wpf.CoreWebView2CreationProperties();
      how.UserDataFolder = dataFolder;
      // The service is on this machine: no proxy stands between the page and it.
      how.AdditionalBrowserArguments = PetConnectionDefaults.ProxyBypass;
      view.CreationProperties = how;
      var service = new Uri(url);
      view.CoreWebView2InitializationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2InitializationCompletedEventArgs e) {
        if (!AcceptInitialization(builtView,e.IsSuccess,e.InitializationException == null ? "" : e.InitializationException.Message)) return;
        view.CoreWebView2.Settings.IsStatusBarEnabled = false;
        view.CoreWebView2.Settings.IsZoomControlEnabled = false;
        view.CoreWebView2.Settings.AreBrowserAcceleratorKeysEnabled = false;
        // Give the shell dialog the HWND of the panel that received the click.
        var pickerUrl = new Uri(new Uri(url), "/chief/choose-folder").AbsoluteUri;
        var web = view.CoreWebView2;
        web.AddWebResourceRequestedFilter(pickerUrl, Microsoft.Web.WebView2.Core.CoreWebView2WebResourceContext.All);
        web.WebResourceRequested += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2WebResourceRequestedEventArgs args) {
          if (!Current(builtView)) return;
          if (args.Request.Method == "POST" && args.Request.Uri == pickerUrl) {
            IntPtr owner = new WindowInteropHelper(host).Handle;
            args.Request.Headers.SetHeader("X-Reduction-Window", owner.ToInt64().ToString(System.Globalization.CultureInfo.InvariantCulture));
          }
        };
        var folderUrl = new Uri(service, "/chief/open-folder").AbsoluteUri;
        web.WebResourceResponseReceived += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2WebResourceResponseReceivedEventArgs args) {
          if (!Current(builtView) || args.Request.Method != "POST" || args.Request.Uri != folderUrl ||
              args.Response.StatusCode != 200 || YieldToWorkspaceFolder == null) return;
          YieldToWorkspaceFolder();
        };
        view.CoreWebView2.PermissionRequested += delegate(object asker, Microsoft.Web.WebView2.Core.CoreWebView2PermissionRequestedEventArgs asked) {
          if (!Current(builtView)) { asked.State = Microsoft.Web.WebView2.Core.CoreWebView2PermissionState.Deny; return; }
          try {
            Uri origin = new Uri(asked.Uri);
            bool local = origin.Host == PetConnectionDefaults.Host || origin.Host == PetConnectionDefaults.BindHost;
            bool media = asked.PermissionKind == Microsoft.Web.WebView2.Core.CoreWebView2PermissionKind.Camera ||
              asked.PermissionKind == Microsoft.Web.WebView2.Core.CoreWebView2PermissionKind.Microphone;
            if (local && media) asked.State = Microsoft.Web.WebView2.Core.CoreWebView2PermissionState.Allow;
          } catch { }
        };
        view.CoreWebView2.LaunchingExternalUriScheme += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2LaunchingExternalUriSchemeEventArgs asked) { asked.Cancel = true; };
        // A link in a card opens in the browser the user has, not in the card.
        view.CoreWebView2.NewWindowRequested += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2NewWindowRequestedEventArgs asked) {
          asked.Handled = true;
          if (!Current(builtView)) return;
          if (asked.IsUserInitiated && OpenExternal != null) OpenExternal(asked.Uri);
        };
        // What the page asks of its window.
        view.CoreWebView2.WebMessageReceived += delegate(object from, Microsoft.Web.WebView2.Core.CoreWebView2WebMessageReceivedEventArgs told) {
          if (!Current(builtView)) return;
          string what; try { what = told.TryGetWebMessageAsString(); } catch { return; }
          if (what == "fullscreen") ToggleFull();
          else if (what != null && what.StartsWith("resize:")) Drag(what.Substring(7));
          else if (what != null && what.StartsWith("gaze:", StringComparison.Ordinal) && IsGazeSource(told.Source, service)) {
            string[] parts = what.Split(new char[] { ':' }, 4);
            if (parts.Length == 4 && parts[1] == "start" && Open && PetGaze.ValidToken(parts[3])) gaze.Start(parts[2], parts[3]);
            else if (parts.Length == 4 && parts[1] == "frame" && Open) gaze.Frame(parts[2], parts[3]);
            else if (parts.Length == 4 && parts[1] == "shown" && Open) gaze.TargetShown(parts[2], parts[3]);
            else if (parts.Length == 4 && parts[1] == "results" && parts[2] == "show") ReportGazeResult(parts[3]);
            else if (parts.Length == 3 && parts[1] == "results" && parts[2] == "hide") HideGazeResults();
            else if (parts[1] == "test" && (parts.Length == 3 || (parts.Length == 4 && PetGaze.ValidToken(parts[3]))) &&
                     (parts[2] == "open" || parts[2] == "close"))
              SetGazeTest(parts[2] == "open", parts.Length == 4 ? parts[3] : "");
            else if (parts.Length == 3 && parts[1] == "stop" && PetGaze.ValidToken(parts[2])) gaze.Stop(parts[2]);
            else if (parts.Length == 3 && parts[1] == "setup" && IsFront) gaze.Setup(parts[2]);
            else if (parts.Length == 2 && parts[1] == "panel")
              PublishGaze(new { type = "gaze", kind = "visibility", visible = Open, testWindowTokens = true });
          }
        };
        TellPage();
      };
      // A service that was not up yet, or went away for a moment, is asked again.
      view.NavigationStarting += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationStartingEventArgs e) {
        if (!Current(builtView)) { e.Cancel = true; return; }
        Uri target;
        if (!Uri.TryCreate(e.Uri, UriKind.Absolute, out target) ||
            !String.Equals(target.GetLeftPart(UriPartial.Authority), service.GetLeftPart(UriPartial.Authority), StringComparison.OrdinalIgnoreCase)) {
          e.Cancel = true;
          if (e.IsUserInitiated && OpenExternal != null) OpenExternal(e.Uri);
          return;
        }
        gaze.StopCurrent();
        SetGazeTest(false, gazeTestToken);
        HideGazeResults();
        pageReady = false;
      };
      view.NavigationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationCompletedEventArgs e) {
        if (!Current(builtView)) return;
        if (e.IsSuccess) { pageReady = true; TellPage(); return; }
        if (e.WebErrorStatus == Microsoft.Web.WebView2.Core.CoreWebView2WebErrorStatus.OperationCanceled) return;
        if (navigationRetry != null) navigationRetry.Stop();
        DispatcherTimer again = new DispatcherTimer(); again.Interval = TimeSpan.FromSeconds(1.5);
        navigationRetry = again;
        again.Tick += delegate {
          again.Stop();
          if (Object.ReferenceEquals(navigationRetry,again)) navigationRetry = null;
          if (!Current(builtView)) return;
          try { builtView.CoreWebView2.Navigate(url); } catch { }
        };
        again.Start();
      };
      host.Content = view;
      view.Source = new Uri(url);
    } catch (Exception e) { Fail(e.Message); }
  }

  static bool IsGazeSource(string source, Uri service) {
    Uri page;
    return Uri.TryCreate(source, UriKind.Absolute, out page) &&
      String.Equals(page.GetLeftPart(UriPartial.Authority), service.GetLeftPart(UriPartial.Authority), StringComparison.OrdinalIgnoreCase) &&
      String.Equals(page.AbsolutePath, service.AbsolutePath, StringComparison.Ordinal);
  }

  void PublishGaze(object message) {
    try {
      if (view != null && view.CoreWebView2 != null) view.CoreWebView2.PostWebMessageAsJson(gazeJson.Serialize(message));
    } catch (InvalidOperationException) { }
    catch (System.Runtime.InteropServices.COMException) { }
  }

  void ReportGazeResult(string payload) {
    if (payload.Length > 80) return;
    string[] fields = payload.Split('|');
    if (fields.Length != 4 || Array.IndexOf(GazeResultStates, fields[1]) < 0) return;
    string provider = fields[0], state = fields[1];
    if (provider != "" && !PetGaze.SafeId(provider)) return;

    double? x = null, y = null;
    Point? screenPoint = null;
    if (!Open || gazeTestToken != null) { HideGazeResults(); return; }
    if (state == "tracking") {
      double px, py;
      var format = System.Globalization.CultureInfo.InvariantCulture;
      var style = System.Globalization.NumberStyles.AllowDecimalPoint;
      if (!Double.TryParse(fields[2], style, format, out px) || !Double.TryParse(fields[3], style, format, out py) ||
          Double.IsNaN(px) || Double.IsNaN(py) || px < 0 || px > 1 || py < 0 || py > 1) return;
      var bounds = GazeViewportBounds();
      if (!bounds.HasValue) { HideGazeResults(); return; }
      x = px; y = py;
      var rect = bounds.Value;
      screenPoint = new Point(rect.Left + Math.Min(px * rect.Width, rect.Width - 1),
                              rect.Top + Math.Min(py * rect.Height, rect.Height - 1));
    }
    if (gazeResults == null) gazeResults = new GazeResultOverlay(delegate {
      PublishGaze(new { type = "gaze", kind = "results-close" });
    });
    gazeResults.Update(provider, state, x, y, screenPoint);
  }

  void HideGazeResults() {
    if (gazeResults != null) gazeResults.Hide();
  }

  void CloseGazeResults() {
    if (gazeResults != null) gazeResults.Close();
    gazeResults = null;
  }

  Rect? GazeViewportBounds() {
    if (!Open || !pageReady || view == null || !view.IsLoaded || view.ActualWidth <= 0 || view.ActualHeight <= 0) return null;
    var start = view.PointToScreen(new Point(0, 0));
    var end = view.PointToScreen(new Point(view.ActualWidth, view.ActualHeight));
    return end.X > start.X && end.Y > start.Y ? new Rect(start, end) : (Rect?)null;
  }

  Point? GazeInViewport(Point screenPoint) {
    if (!Open || !pageReady || view == null || view.ActualWidth <= 0 || view.ActualHeight <= 0) return null;
    var point = view.PointFromScreen(screenPoint);
    double u = point.X / view.ActualWidth;
    double v = point.Y / view.ActualHeight;
    return u >= 0 && v >= 0 && u < 1 && v < 1 ? new Point(u, v) : (Point?)null;
  }

  /// The corners are round while it is a card, square when it has the whole screen.
  void Shape() {
    if (host == null) return;
    IntPtr window = new WindowInteropHelper(host).Handle;
    if (window == IntPtr.Zero) return;
    if (full) { SetWindowRgn(window, IntPtr.Zero, true); return; }
    PresentationSource source = PresentationSource.FromVisual(host);
    double scale = source == null ? 1 : source.CompositionTarget.TransformToDevice.M11;
    int round = (int)Math.Round(18 * scale);
    SetWindowRgn(window, CreateRoundRectRgn(0, 0, (int)Math.Round(host.ActualWidth * scale) + 1, (int)Math.Round(host.ActualHeight * scale) + 1, round, round), true);
  }

  /// The page is told whether it has the whole screen, to draw its button the right way round.
  void TellPage() {
    try {
      if (view == null || view.CoreWebView2 == null) return;
      view.CoreWebView2.PostWebMessageAsString(full ? "full" : "card");
      if (pageReady && reviewCard != null) {
        view.CoreWebView2.PostWebMessageAsString("review:" + reviewCard);
        reviewCard = null;
      }
    } catch { }
  }

  /// An edge or corner of the page is pressed: Windows itself takes the window from there, until the button is let go.
  void Drag(string edge) {
    if (host == null || full) return;
    int code;
    switch (edge) {
      case "w": code = 1; break; case "e": code = 2; break; case "n": code = 3; break; case "nw": code = 4; break;
      case "ne": code = 5; break; case "s": code = 6; break; case "sw": code = 7; break; case "se": code = 8; break;
      default: return;
    }
    moving = true;
    try {
      ReleaseCapture();
      SendMessage(new WindowInteropHelper(host).Handle, 0x0112, (IntPtr)(0xF000 + code), IntPtr.Zero);   // WM_SYSCOMMAND, SC_SIZE + edge
    } finally { moving = false; }
  }

  /// Position the borderless window in the monitor's native coordinates.
  public void ToggleFull() {
    if (!Open) return;
    if (gazeTestToken != null) {
      PublishGaze(new { type = "gaze", kind = "test-exit", token = gazeTestToken });
      return;
    }
    SetFull(!full);
  }

  void SetGazeTest(bool open, string token) {
    if (token == null) return;
    if (open && gazeTestToken == null && Open && pageReady) {
      wasFullBeforeGazeTest = full;
      if (SetFull(true)) {
        gazeTestToken = token;
        HideGazeResults();
        host.UpdateLayout();
      }
    } else if (!open && gazeTestToken == token) {
      gazeTestToken = null;
      SetFull(wasFullBeforeGazeTest);
    }
    PublishGaze(new { type = "gaze", kind = "test-window", token = token, open = gazeTestToken == token });
  }

  bool SetFull(bool entering) {
    if (host == null) return false;
    if (full == entering) return true;
    IntPtr window = new WindowInteropHelper(host).Handle;
    Bounds bounds = restoredBounds;
    if (entering) {
      MonitorInfo info;
      if (!ReadMonitor(window, out info) || !GetWindowRect(window, out restoredBounds)) return false;
      bounds = info.Monitor;
    }
    full = true;
    bool placed = SetWindowPos(window, new IntPtr(entering ? -1 : -2), bounds.Left, bounds.Top,
      bounds.Right - bounds.Left, bounds.Bottom - bounds.Top, Open ? 0x0040u : 0u);
    full = placed ? entering : !entering;
    Shape(); TellPage();
    return placed;
  }

  void Fail(string why) {
    if (leaving) return;
    leaving = true;
    ReleasePanel();
    leaving = false;
    Failed(why);
  }

  /// Puts the card where it belongs, beside the pet. With the whole screen, or while it is being dragged to a size, it stays put.
  public void Follow() {
    if (host == null || !host.IsVisible || Place == null || full || moving) return;
    Point at = Place(host.ActualWidth > 0 ? host.ActualWidth : width, host.ActualHeight > 0 ? host.ActualHeight : height);
    host.Left = at.X; host.Top = at.Y;
  }

  public void Hide() { if (host != null) host.Hide(); }

  public void Close() {
    leaving = true;
    ReleasePanel();
  }

  void ReleasePanel() {
    var oldView = view;
    var oldHost = host;
    // Invalidate callbacks before Dispose can complete an outstanding initialization with E_ABORT.
    host = null; view = null; pageReady = false;
    gazeTestToken = null; full = false;
    if (navigationRetry != null) { navigationRetry.Stop(); navigationRetry = null; }
    try { if (gaze != null) gaze.StopCurrent(); } catch { }
    try { CloseGazeResults(); } catch { }
    try { if (oldView != null) oldView.Dispose(); } catch { }
    try { if (oldHost != null) oldHost.Close(); } catch { }
  }
}

// ── the pet ────────────────────────────────────────────────────────────────
sealed class PetBrowserLinks {
  readonly ReplyBox reply;
  readonly Panel panel;
  readonly Action<Uri> launch;
  bool resumeReply, resumePanel;
  public bool Pending { get { return resumeReply || resumePanel; } }

  public PetBrowserLinks(ReplyBox reply, Panel panel, Action<Uri> launch) {
    this.reply = reply; this.panel = panel; this.launch = launch;
    panel.OpenExternal = Open; reply.OpenExternal = Open;
    panel.YieldToWorkspaceFolder = YieldPanel;
  }

  void YieldPanel() {
    if (Pending || !panel.Open || !panel.Full) return;
    resumePanel = true;
    panel.Hide();
  }

  public static void Launch(Uri address) {
    using (Process.Start(new ProcessStartInfo(address.AbsoluteUri) { UseShellExecute = true })) { }
  }

  public void Open(string address) {
    Uri uri;
    if (Pending || (!reply.Shown && !panel.Open) || !Uri.TryCreate(address, UriKind.Absolute, out uri) ||
        (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps) || String.IsNullOrEmpty(uri.Host)) return;
    try { launch(uri); }
    catch (System.ComponentModel.Win32Exception) { return; }
    catch (InvalidOperationException) { return; }
    resumeReply = reply.Shown; resumePanel = panel.Open;
    if (resumeReply) reply.Window.Hide();
    if (resumePanel) panel.Hide();
  }

  public bool Restore() {
    if (!Pending) return false;
    if (resumePanel) panel.ResumeAfterBrowser();
    if (resumeReply) reply.ResumeAfterBrowser();
    resumeReply = resumePanel = false;
    return true;
  }
}

enum PetLifetime { Running, Quitting, Stopping }

class Pet {
  const string Look = @"
<Window xmlns='http://schemas.microsoft.com/winfx/2006/xaml/presentation'
        Title='Reduction Pet' Width='320' Height='310' WindowStyle='None' AllowsTransparency='True'
        Background='Transparent' Topmost='True' ShowInTaskbar='False' ResizeMode='NoResize'>
  <Grid>
    <Canvas Name='Pet' Width='200' Height='200' VerticalAlignment='Bottom' HorizontalAlignment='Center' Cursor='Hand' Background='#01000000'>
      <!-- The screen behind, bent. -->
      <Image Name='Behind' Width='200' Height='200' Stretch='Fill'/>
      <Ellipse Name='Glow' Canvas.Left='40' Canvas.Top='40' Width='120' Height='120' Opacity='0'>
        <Ellipse.Fill><RadialGradientBrush><GradientStop Color='#77FFFFFF' Offset='0.5'/><GradientStop Color='#00FFFFFF' Offset='1'/></RadialGradientBrush></Ellipse.Fill>
      </Ellipse>
      <!-- Black at the heart, thinning to nothing in a narrow band at the edge. -->
      <Ellipse Name='Body' Canvas.Left='44' Canvas.Top='44' Width='112' Height='112'>
        <Ellipse.Fill><RadialGradientBrush>
          <GradientStop Color='#FF040404' Offset='0'/><GradientStop Color='#FF040404' Offset='0.80'/><GradientStop Color='#00040404' Offset='0.90'/>
        </RadialGradientBrush></Ellipse.Fill>
      </Ellipse>
      <!-- The logo: a core, and two equal circles behind it of which only an arc shows. -->
      <Canvas Name='Face' Canvas.Left='52' Canvas.Top='52' Width='96' Height='96'>
        <Canvas.Clip><EllipseGeometry Center='48,48' RadiusX='44' RadiusY='44'/></Canvas.Clip>
        <Ellipse Name='SideL' Width='36' Height='36' Fill='#F2F2F2'/>
        <Ellipse Name='SideR' Width='36' Height='36' Fill='#F2F2F2'/>
        <Ellipse Name='Gap' Width='46.6' Height='46.6' Fill='#FF040404'/>
        <Ellipse Name='Core' Width='36' Height='36' Fill='#F2F2F2'/>
      </Canvas>
      <!-- One folded note, a small pen doodle, and the three-part Reduction stamp. -->
      <Viewbox Name='PaperMark' Canvas.Left='56' Canvas.Top='56' Width='88' Height='88' Visibility='Collapsed'>
        <Canvas Width='96' Height='96'>
          <Path Name='PaperGlow' Stroke='#7EDDB5' StrokeThickness='7' StrokeLineJoin='Round'
                Opacity='0' IsHitTestVisible='False'>
            <Path.Effect><BlurEffect Radius='5' RenderingBias='Performance'/></Path.Effect>
          </Path>
          <Path Name='PaperSheet' Fill='#FFF9E9' Stroke='#4C4036' StrokeThickness='2.2' StrokeLineJoin='Round'
                Data='M20,17 L62,13 L77,27 L81,76 Q81,81 76,82 L25,87 Q20,88 19,82 L16,23 Q15,18 20,17 Z'/>
          <Path Fill='#EADAB6' Stroke='#4C4036' StrokeThickness='1.65' StrokeLineJoin='Round'
                Data='M62,13 L63.7,28.5 L77,27 Z'/>
          <Canvas Name='PaperLetter' Width='96' Height='96'>
            <Path Stroke='#78523F' StrokeThickness='2.35' StrokeStartLineCap='Round' StrokeEndLineCap='Round'
                  Data='M26,35 C30,31 34,39 39,35 C43,31 47,36 50,34 M27,43 C31,42 35,46 41,43'/>
            <Path Stroke='#9A5B46' StrokeThickness='1.4' StrokeStartLineCap='Round' StrokeEndLineCap='Round'
                  Data='M62,37 L63,47 M57,43 L68,41 M60,39 L66,45 M66,38 L59,46'/>
            <Path Fill='#252624' Data='M174,256 A82,82 0 1 0 338,256 A82,82 0 1 0 174,256 Z
                  M188.26,174.47 A82,82 0 0 0 188.26,337.53 A106,106 0 0 1 188.26,174.47 Z
                  M323.74,174.47 A82,82 0 0 1 323.74,337.53 A106,106 0 0 0 323.74,174.47 Z'>
              <Path.RenderTransform><MatrixTransform Matrix='0.108,0,0,0.108,20.352,36.352'/></Path.RenderTransform>
            </Path>
          </Canvas>
          <Canvas Name='PaperRivers' Width='96' Height='96' Visibility='Collapsed'>
            <Image Name='RiverSeal' Canvas.Left='23' Canvas.Top='31' Width='51' Height='35' Stretch='Uniform'/>
            <Path Fill='#252624' Data='M174,256 A82,82 0 1 0 338,256 A82,82 0 1 0 174,256 Z
                  M188.26,174.47 A82,82 0 0 0 188.26,337.53 A106,106 0 0 1 188.26,174.47 Z
                  M323.74,174.47 A82,82 0 0 1 323.74,337.53 A106,106 0 0 0 323.74,174.47 Z'>
              <Path.RenderTransform><MatrixTransform Matrix='0.053,0,0,0.053,44.432,61.432'/></Path.RenderTransform>
            </Path>
          </Canvas>
        </Canvas>
      </Viewbox>
    </Canvas>
  </Grid>
</Window>";

  Window window; Canvas pet, face; Ellipse sideL, sideR, gap, core, body, glow; Image behind; ReplyBox box; Panel panel = new Panel(); PetBrowserLinks browserLinks; bool wantPanel;
  ScaleTransform gapScale = new ScaleTransform(), coreScale = new ScaleTransform(), paperScale = new ScaleTransform();
  Viewbox paperMark;
  System.Windows.Shapes.Path paperSheet, paperGlow;
  Brush animatedBackground;
  bool paperTheme, riverTheme, loadingRiverSeal;
  string replySkin = "";
  Dictionary<string, object> replyTheme;
  Canvas paperLetter, paperRivers;
  Image riverSeal;
  LensEffect lens; Desktop desktop; WriteableBitmap picture;
  volatile string state = "asleep"; string showing = "asleep";
  double t, blend, spinFrom = -10;

  string url, api, placeFile, panelData;
  long lineId = -1;
  bool waitingForPet; PetCaptureClient capture;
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

  T Find<T>(string name) where T : class { return (T)window.FindName(name); }

  void Build() {
    window = (Window)XamlReader.Parse(Look);
    pet = Find<Canvas>("Pet"); face = Find<Canvas>("Face"); behind = Find<Image>("Behind");
    sideL = Find<Ellipse>("SideL"); sideR = Find<Ellipse>("SideR"); gap = Find<Ellipse>("Gap"); core = Find<Ellipse>("Core");
    body = Find<Ellipse>("Body"); glow = Find<Ellipse>("Glow");
    gap.RenderTransform = gapScale; core.RenderTransform = coreScale;
    paperMark = Find<Viewbox>("PaperMark");
    paperSheet = Find<System.Windows.Shapes.Path>("PaperSheet");
    paperGlow = Find<System.Windows.Shapes.Path>("PaperGlow");
    paperGlow.Data = paperSheet.Data;
    paperLetter = Find<Canvas>("PaperLetter");
    paperRivers = Find<Canvas>("PaperRivers");
    riverSeal = Find<Image>("RiverSeal");
    paperMark.RenderTransform = paperScale;
    paperMark.RenderTransformOrigin = new Point(.5, .5);
    animatedBackground = pet.Background;
    lens = LensEffect.Create();
    window.SourceInitialized += delegate {
      HwndSource source = PresentationSource.FromVisual(window) as HwndSource;
      if (source != null) {
        source.AddHook(PetHitTest);
        m6Pen=new M6RawPen(source,(device,at,down)=>annotation.M6Sample(device,at,down,PenScreen.AtPoint),device=>annotation.M6Lost(device),
          ()=>Say("无法定位 M6 笔尖，可从桌宠打开圈画批注",8));
        m6Poll.Tick+=delegate{RefreshM6();};StartM6();
      }
    };
  }

  static bool IsPaperSkin(string skin) { return skin == "handwritten_letter" || skin == "study-rivers"; }

  void SetSkin(string skin) {
    replySkin = skin ?? "";
    if (box != null) box.ApplySkin(replySkin, replyTheme);
    SetPaperTheme(IsPaperSkin(skin));
    bool rivers = skin == "study-rivers";
    if (riverTheme == rivers) return;
    riverTheme = rivers;
    UpdateRiverSeal();
    if (riverTheme && riverSeal.Source == null) LoadRiverSeal();
  }

  void UpdateRiverSeal() {
    bool shown = riverTheme && riverSeal.Source != null;
    paperLetter.Visibility = shown ? Visibility.Collapsed : Visibility.Visible;
    paperRivers.Visibility = shown ? Visibility.Visible : Visibility.Collapsed;
  }

  static BitmapSource DecodeRiverSeal(Stream stream) {
    var image = new BitmapImage();
    image.BeginInit();
    image.CacheOption = BitmapCacheOption.OnLoad;
    image.StreamSource = stream;
    image.EndInit();
    if (image.PixelWidth != 220 || image.PixelHeight != 153) return null;
    image.Freeze();
    return image;
  }

  void LoadRiverSeal() {
    Uri backend;
    if (loadingRiverSeal || !Uri.TryCreate(api, UriKind.Absolute, out backend) || !backend.IsLoopback ||
        (backend.Scheme != Uri.UriSchemeHttp && backend.Scheme != Uri.UriSchemeHttps)) return;
    var asset = new Uri(backend, "/skins/study-rivers/mountain-seal.png");
    loadingRiverSeal = true;
    ThreadPool.QueueUserWorkItem(delegate {
      BitmapSource loaded = null;
      try {
        var request = (HttpWebRequest)WebRequest.Create(asset);
        request.Proxy = null;
        request.AllowAutoRedirect = false;
        request.Timeout = request.ReadWriteTimeout = 2000;
        using (var response = (HttpWebResponse)request.GetResponse()) {
          if (response.StatusCode == HttpStatusCode.OK && response.ContentType == "image/png" &&
              response.ContentLength > 0 && response.ContentLength <= 1024 * 1024) {
            using (var stream = response.GetResponseStream())
            using (var buffer = new MemoryStream((int)response.ContentLength)) {
              stream.CopyTo(buffer);
              buffer.Position = 0;
              loaded = DecodeRiverSeal(buffer);
            }
          }
        }
      } catch { /* An unavailable local asset leaves the paper appearance usable. */ }
      window.Dispatcher.BeginInvoke(new Action(delegate {
        loadingRiverSeal = false;
        if (loaded != null) riverSeal.Source = loaded;
        UpdateRiverSeal();
      }));
    });
  }

  void SetPaperTheme(bool enabled) {
    if (enabled == paperTheme) return;
    OpenPet();
    paperTheme = enabled;
    paperMark.Visibility = enabled ? Visibility.Visible : Visibility.Collapsed;
    behind.Visibility = glow.Visibility = body.Visibility = face.Visibility = enabled ? Visibility.Hidden : Visibility.Visible;
    pet.Background = enabled ? Brushes.Transparent : animatedBackground;
    if (desktop == null) {
      if (!enabled && window.IsLoaded && pet.IsVisible) StartLens();
      return;
    }
    desktop.Paused = hiddenToTray || enabled || !Desktop.KeepOut(new WindowInteropHelper(window).Handle);
    if (enabled) Desktop.KeepOut(new WindowInteropHelper(window).Handle, false);
  }

  bool HitsPet(Point screen) {
    if (!paperTheme) return HitsBody(body.PointFromScreen(screen));
    Point at = paperSheet.PointFromScreen(screen);
    Geometry sheet = paperSheet.RenderedGeometry;
    return sheet.FillContains(at) || sheet.StrokeContains(new Pen(Brushes.Black, paperSheet.StrokeThickness), at);
  }

  bool HitsBody(Point at) {
    // The body's gradient is fully transparent at 90% of the ellipse radius.
    double x = (at.X - body.ActualWidth / 2) / (body.ActualWidth * .45);
    double y = (at.Y - body.ActualHeight / 2) / (body.ActualHeight * .45);
    return x * x + y * y <= 1;
  }

  IntPtr PetHitTest(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam, ref bool handled) {
    const int WmNcHitTest = 0x84, HtTransparent = -1;
    if (message == WmNcHitTest) {
      long packed = lParam.ToInt64();
      Point screen = new Point(unchecked((short)packed), unchecked((short)(packed >> 16)));
      if (!HitsPet(screen) ||
          (pet.Clip != null && !pet.Clip.FillContains(pet.PointFromScreen(screen)))) {
        handled = true;
        return new IntPtr(HtTransparent);
      }
    }
    return IntPtr.Zero;
  }

  static void Put(Ellipse shape, double cx, double cy, double sx, double sy) {
    Canvas.SetLeft(shape, cx - shape.Width * sx / 2); Canvas.SetTop(shape, cy - shape.Height * sy / 2);
  }

  /// One frame's worth of movement. Everything follows from the state and the time.
  void Step(double dt) {
    t += dt;
    string now = state;
    if (showing != now) { showing = now; blend = 0; }
    blend = Math.Min(1, blend + dt * 2.4);
    double k = blend;
    // The figure is the logo, to scale: three circles of radius 82, the outer two centred 59 to either side.
    // Here the radius is 18, so the offset is 12.95.
    double spread = 12.95, size = 1, squash = 1, light = 0, bob = Math.Sin(t * 1.6) * 2, dim = 1, wind = 1;
    double lx = -1, ly = 0, rx = 1, ry = 0;
    switch (showing) {
      case "idle": {
        spread = 12.95 + Math.Sin(t * 1.6) * 0.6;
        double phase = t % 5.2;                                   // a blink now and then: the core flattens for a moment
        if (phase < 0.16) squash = 1 - Math.Sin(phase / 0.16 * Math.PI) * 0.85;
        if (t - spinFrom > 9) spinFrom = t;                       // and now and then the two wings swing once right round the core
        double turn = (t - spinFrom) / 1.3;
        if (turn < 1) {
          double a = (1 - Math.Cos(turn * Math.PI)) * Math.PI;
          lx = -Math.Cos(a); ly = -Math.Sin(a) * 0.6; rx = Math.Cos(a); ry = Math.Sin(a) * 0.6;
          spread = 12.95 + Math.Sin(turn * Math.PI) * 2;
        }
        break; }
      case "listening":
        spread = 12.95 + k * (4 + Math.Sin(t * 7)); size = 1 + k * 0.06; light = k * (0.55 + 0.3 * Math.Sin(t * 7)); bob = 0; wind = 0.8; break;
      case "thinking": {
        double a = t * 3.2;                                       // the two wings go round the core
        lx = -Math.Cos(a); ly = -Math.Sin(a) * 0.55; rx = Math.Cos(a); ry = Math.Sin(a) * 0.55; spread = 14; size = 0.94; wind = 2; break; }
      case "speaking": {
        double voice = Math.Abs(Math.Sin(t * 9)) * 0.6 + Math.Abs(Math.Sin(t * 5.3 + 1)) * 0.4;
        size = 1 + k * 0.10 * voice; spread = 12.95 + k * 2 * voice; light = k * 0.25 * voice; wind = 1.2 + 0.4 * voice; break; }
      default:
        dim = 0.45; squash = 0.18; bob = Math.Sin(t * 0.8) * 1.2; spread = 12; wind = 0.5; break;
    }
    if (paperTheme) {
      paperScale.ScaleX = paperScale.ScaleY = size;
      Canvas.SetTop(paperMark, 56 + bob);
      paperGlow.Opacity = showing == "listening" ? light : 0;
      return;
    }
    Put(sideL, 48 + lx * spread, 48 + ly * spread, 1, 1); Put(sideR, 48 + rx * spread, 48 + ry * spread, 1, 1);
    gapScale.ScaleX = gapScale.ScaleY = size; Put(gap, 48, 48, size, size);
    coreScale.ScaleX = size; coreScale.ScaleY = size * squash; Put(core, 48, 48, size, size * squash);
    face.Opacity = dim; glow.Opacity = light;
    Canvas.SetTop(body, 44 + bob); Canvas.SetTop(face, 52 + bob); Canvas.SetTop(glow, 40 + bob);
    // How far round the background is dragged: it breathes, and winds up tighter the busier the pet is.
    if (lens != null) lens.Swirl = (0.75 + 0.3 * Math.Sin(t * 0.6)) * wind;
  }

  // ── drawn into a picture, for checking ──────────────────────────────────
  public void Snapshot(string file, string pose, double at, string skin, string riverArt) {
    Build();
    bool paper = IsPaperSkin(skin);
    if (skin == "study-rivers" && riverArt != null)
      using (var stream = File.OpenRead(riverArt)) riverSeal.Source = DecodeRiverSeal(stream);
    int side = 600; int[] grid = new int[side * side];
    for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) {
      bool line = x % 28 < 3 || y % 28 < 3;
      grid[y * side + x] = line ? unchecked((int)0xFFE8D8A0) : ((x / 84 + y / 84) % 2 == 0 ? unchecked((int)0xFF3A4A5C) : unchecked((int)0xFF4C3F66));
    }
    picture = new WriteableBitmap(side, side, 96, 96, PixelFormats.Bgr32, null);
    picture.WritePixels(new Int32Rect(0, 0, side, side), grid, side * 4, 0);
    if (paper) SetSkin(skin);
    else { behind.Source = picture; behind.Effect = lens; }
    if (!paper && lens == null) Console.Error.WriteLine("the shader could not be built: the background is shown unbent");
    state = pose;
    for (int i = 0; i < (int)(at * 60); i++) Step(1 / 60.0);
    if (!paper) pet.Background = new ImageBrush(picture);                    // the plain background, to see the bent one against
    Size size = new Size(200, 200);
    pet.Measure(size); pet.Arrange(new Rect(size)); pet.UpdateLayout();
    RenderTargetBitmap shot = new RenderTargetBitmap(600, 600, 288, 288, PixelFormats.Pbgra32);
    shot.Render(pet);
    PngBitmapEncoder encoder = new PngBitmapEncoder();
    encoder.Frames.Add(BitmapFrame.Create(shot));
    using (FileStream stream = File.Create(file)) encoder.Save(stream);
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
      // While the key is held the words are asked for more often, so they arrive as they are spoken.
      TimeSpan pace = TimeSpan.FromMilliseconds(capture != null && capture.Listening ? 120 : 350);
      if (poll.Interval != pace) poll.Interval = pace;
      box.Tick(state == "listening"); ReadKeys(true); ReadGestures(true);
      UpdateParking();
      if (!waitingForPet) {
        waitingForPet = true;
        Ask("/pet", "GET", delegate(Dictionary<string, object> answer) { waitingForPet = false; Heard(answer); });
      }
    };
    poll.Start();

    // Speaking: a key held, anywhere. The pet itself is only clicked and dragged.
    box = new ReplyBox(url, panelData);
    box.ApplySkin(replySkin, replyTheme);
    browserLinks = new PetBrowserLinks(box, panel, PetBrowserLinks.Launch);
    box.ReadAnswerCardIndex = ReadAnswerCardIndex;
    box.SubmitAnswer = SubmitPetAnswer;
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

    keys.Held = delegate(string action) { if (!annotation.Active) { OpenPet(); capture.Begin(action == "dictate"); } };
    keys.LetGo = delegate { capture.Finish(true); };
    spaceFile = System.IO.Path.Combine(home, "pet-space.txt");
    try { keys.HoldsEnabled = File.ReadAllText(spaceFile).Trim() != "off"; } catch { }
    keys.CanInterrupt = delegate { return !annotation.Active && (state == "speaking" || state == "thinking"); };
    keys.Pressed = delegate(string action) {
      if (action == "panel") TogglePanel();
      else if (action == "annotate") OpenAnnotation(null);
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
      if (annotation.Active) return false;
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

  /// The screen behind is bent only when the pet can be kept out of the picture of it — otherwise it would bend itself.
  void StartLens() {
    if (hiddenToTray || paperTheme || desktop != null || lens == null) return;
    try {
      if (!Desktop.KeepOut(new WindowInteropHelper(window).Handle)) return;
      int side = (int)Math.Round(200 * PresentationSource.FromVisual(window).CompositionTarget.TransformToDevice.M11);
      picture = new WriteableBitmap(side, side, 96, 96, PixelFormats.Bgr32, null);
      Desktop made = new Desktop(side);
      behind.Source = picture; behind.Effect = lens;
      made.Start(); desktop = made;
    } catch { desktop = null; behind.Source = null; }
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
      string line = (string)now["line"];
      object kind; now.TryGetValue("kind", out kind);
      if ((string)kind == "dictation") Dictate(line);
      else if ((string)kind == "question") {
        OpenPet();
        object reference; now.TryGetValue("questionRef",out reference);
        displayedQuestion = reference as Dictionary<string,object>;
        object choices; now.TryGetValue("choices", out choices);
        box.Say(line, 120, choices as System.Collections.IEnumerable ?? new string[0]);
        if (displayedQuestion != null) box.EnableAnswerCardReferences();
      } else Say(line, 0);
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

  void ReadAnswerCardIndex(Action<string> done) {
    Ask("/bridge/listCards", "POST", delegate(Dictionary<string,object> response) {
      object result;
      done(response != null && response.TryGetValue("result", out result) ? result as string : null);
    });
  }

  Dictionary<string,object> displayedQuestion;

  void Say(string text, double seconds) {
    if (lifetime != PetLifetime.Running) return;
    if (string.IsNullOrEmpty(text)) return;
    OpenPet();
    bool reply = seconds <= 0;
    if (reply) seconds = Math.Min(40, Math.Max(4, text.Length * 0.25));
    displayedQuestion = null;
    box.Say(text, seconds);
  }

  /// Words while the key is held: the listening notice, then each tentative line, in one box that keeps still.
  void Hear(string text) {
    if (lifetime != PetLifetime.Running) return;
    if (string.IsNullOrEmpty(text)) return;
    OpenPet();
    displayedQuestion = null;
    box.Hear(text);
  }

  /// A dictation, put in order: put on the clipboard for the user to paste where it is wanted, and left in
  /// the box to be changed first. Nothing is typed: where the cursor happens to be is not where it is meant.
  void Dictate(string text) {
    Say(text, 60);
    box.Copy();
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
