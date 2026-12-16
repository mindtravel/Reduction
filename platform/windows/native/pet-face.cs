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

// ── the pet's appearance: XAML, skin, animation, snapshot and screen bending ──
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
    menu.Items.Add("隐藏桌宠", null, delegate { hide(); });
    menu.Items.Add(new Forms.ToolStripSeparator());
    menu.Items.Add("退出 Reduction", null, delegate { quit(); });

    icon = new Forms.NotifyIcon();
    icon.Text = "Reduction 正在后台运行";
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


partial class Pet {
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

  Window window; Canvas pet, face; Ellipse sideL, sideR, gap, core, body, glow; Image behind;
  ReplyBox box; Panel panel = new Panel(); PetBrowserLinks browserLinks; bool wantPanel;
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

}
