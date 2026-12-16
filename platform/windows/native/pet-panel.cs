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
  DispatcherTimer sizeSettle;
  string gazeTestToken; // Empty for an older panel using untagged full-screen requests.
  bool wasFullBeforeGazeTest;
  string pendingReview;
  public void ReviewReply(string id) {
    pendingReview = "reply:" + id;
    TellPage();
  }

  public void ReviewCard(string name) {
    pendingReview = "review:" + name;
    TellPage();
  }

  public bool Open { get { return host != null && host.IsVisible; } }
  public bool IsFront { get { return host != null && host.IsVisible && host.IsActive; } }
  public bool Full { get { return full; } }
  public Action<bool,bool> StateChanged;
  void NotifyState() { var changed = StateChanged; if (changed != null) changed(IsFront, Open); }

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
      host.SourceInitialized += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) Shape(); NotifyState(); };
      host.SizeChanged += delegate {
        if (leaving || !Object.ReferenceEquals(host,builtHost)) return;
        if (!full) { width = host.ActualWidth; height = host.ActualHeight; }
        ScheduleSizeSettled();
      };
      host.Closing += delegate(object sender, System.ComponentModel.CancelEventArgs e) {
        if (!leaving && Object.ReferenceEquals(host,builtHost)) { e.Cancel = true; builtHost.Hide(); }
      };
      gaze = new PetGaze(host.Dispatcher, PublishGaze, GazeViewportBounds, GazeInViewport);
      host.LocationChanged += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) gaze.CheckCalibrationBounds(); };
      host.Activated += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) NotifyState(); };
      host.Deactivated += delegate { if (!leaving && Object.ReferenceEquals(host,builtHost)) { gaze.ClearPoint(); NotifyState(); } };
      host.IsVisibleChanged += delegate {
        if (leaving || !Object.ReferenceEquals(host,builtHost)) return;
        if (!Open) {
          gaze.StopCurrent();
          SetGazeTest(false, gazeTestToken);
          HideGazeResults();
        }
        PublishGaze(new { type = "gaze", kind = "visibility", visible = Open });
        NotifyState();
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

  /// Sizing during dragging or the full-screen animation is applied once the size stops changing.
  void ScheduleSizeSettled() {
    if (sizeSettle == null) {
      DispatcherTimer timer = new DispatcherTimer();
      timer.Interval = TimeSpan.FromMilliseconds(120);
      timer.Tick += delegate {
        timer.Stop();
        if (!Object.ReferenceEquals(sizeSettle, timer)) return;
        Shape();
        if (leaving || host == null || full || !host.IsVisible) return;
        // A size reached by dragging is the user's: kept, and used from now on.
        try { File.WriteAllText(SizeFile, string.Format(System.Globalization.CultureInfo.InvariantCulture, "{0:0},{1:0}", width, height)); } catch { }
      };
      sizeSettle = timer;
    }
    sizeSettle.Stop();
    sizeSettle.Start();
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
      if (pageReady && pendingReview != null) {
        view.CoreWebView2.PostWebMessageAsString(pendingReview);
        pendingReview = null;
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

  /// Runs the page's synchronous local-draft save before the window is disposed.
  public void FlushDrafts() {
    try {
      if (view != null && view.CoreWebView2 != null)
        view.CoreWebView2.ExecuteScriptAsync("window.ReductionFlushExitDrafts&&window.ReductionFlushExitDrafts()");
    } catch { }
  }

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
    if (sizeSettle != null) { sizeSettle.Stop(); sizeSettle = null; }
    try { if (gaze != null) gaze.StopCurrent(); } catch { }
    try { CloseGazeResults(); } catch { }
    try { if (oldView != null) oldView.Dispose(); } catch { }
    try { if (oldHost != null) oldHost.Close(); } catch { }
  }
}


// ── links shared by the reply box and panel ────────────────────────────────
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

