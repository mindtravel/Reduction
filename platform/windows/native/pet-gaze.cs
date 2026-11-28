using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;
using Ellipse = System.Windows.Shapes.Ellipse;

sealed class PetGaze {
  sealed class Session {
    public Process Process;
    public string Token;
    public bool Stopping, ReportedError, Calibrated;
    public System.Windows.Rect CalibrationBounds;
    public Dictionary<string, object> Sample;
    public readonly List<string> StopWithSession = new List<string>();
    public readonly BlockingCollection<string> Input = new BlockingCollection<string>(2);
  }

  readonly Dispatcher dispatcher;
  readonly Action<object> publish;
  readonly Func<System.Windows.Rect?> viewportBounds;
  readonly Func<System.Windows.Point, System.Windows.Point?> viewportPoint;
  readonly DispatcherTimer timer;
  Session current;
  Process setupProcess;
  string pendingId, pendingToken;

  public PetGaze(Dispatcher dispatcher, Action<object> publish, Func<System.Windows.Rect?> viewportBounds,
                 Func<System.Windows.Point, System.Windows.Point?> viewportPoint) {
    this.dispatcher = dispatcher; this.publish = publish;
    this.viewportBounds = viewportBounds; this.viewportPoint = viewportPoint;
    timer = new DispatcherTimer(DispatcherPriority.Input, dispatcher) { Interval = TimeSpan.FromMilliseconds(33) };
    timer.Tick += Pump;
  }

  static string BaseDirectory { get { return AppDomain.CurrentDomain.BaseDirectory; } }
  static string DefaultPython(string id) {
    string root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Reduction", "gaze-python", id);
    return File.Exists(Path.Combine(root, "ready")) ? Path.Combine(root, "Scripts", "python.exe") : null;
  }

  static readonly Lazy<Dictionary<string, Dictionary<string,object>>> NativeProviders =
    new Lazy<Dictionary<string, Dictionary<string,object>>>(() => {
      var path = Path.Combine(BaseDirectory, "gaze-native.json");
      try {
        return new JavaScriptSerializer().Deserialize<Dictionary<string, Dictionary<string,object>>>(File.ReadAllText(path));
      } catch (IOException) { return new Dictionary<string, Dictionary<string,object>>(); }
        catch (ArgumentException) { return new Dictionary<string, Dictionary<string,object>>(); }
        catch (InvalidOperationException) { return new Dictionary<string, Dictionary<string,object>>(); }
    });
  public static bool SafeId(string id) {
    return id != null && System.Text.RegularExpressions.Regex.IsMatch(id, @"\A[a-z][a-z0-9-]{0,45}\z");
  }
  public static bool ValidId(string id) { return SafeId(id) && NativeProviders.Value.ContainsKey(id); }
  public static string DisplayName(string id) {
    if (ValidId(id)) return NativeProviders.Value[id]["name"] as string;
    return id == "webgazer" ? "WebGazer" : SafeId(id) ? id : "眼动结果";
  }

  public static bool ValidToken(string token) {
    ulong value;
    return UInt64.TryParse(token, NumberStyles.None, CultureInfo.InvariantCulture, out value);
  }

  public void Start(string id, string token) {
    if (!ValidId(id)) return;
    if (current != null) {
      if (current.Token == token) return;
      if (current.Stopping && pendingToken == null) {
        pendingId = id;
        pendingToken = token;
      } else {
        Send(token, "error", "另一个眼动插件正在运行，请先停用它。");
      }
      return;
    }
    if (setupProcess != null) {
      Send(token, "error", "正在安装眼动依赖，完成后会重新启动插件。");
      return;
    }
    string python = Environment.GetEnvironmentVariable("REDUCTION_GAZE_PYTHON");
    if (String.IsNullOrWhiteSpace(python)) python = DefaultPython(id);
    string script = Path.Combine(BaseDirectory, "gaze-provider.py");
    if (!File.Exists(python) || !File.Exists(script)) {
      Send(token, "error", File.Exists(script) ? "请先运行 install-gaze-plugins.ps1 安装 Python 眼动依赖。" : "当前桌宠安装缺少眼动程序。请重新安装此版本。");
      return;
    }
    var bounds = viewportBounds();
    if (!bounds.HasValue) { Send(token, "error", "请先打开摄像头调试页面。"); return; }

    var process = new Process { StartInfo = new ProcessStartInfo(python, "-I -X utf8 -u \"" + script + "\" " + id) {
      UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true,
      RedirectStandardOutput = true, RedirectStandardError = true,
      StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8,
      WorkingDirectory = BaseDirectory
    } };
    var session = new Session { Process = process, Token = token, CalibrationBounds = bounds.Value };
    try {
      process.Start();
    } catch (Exception error) {
      process.Dispose();
      Send(token, "error", "无法启动眼动插件：" + error.Message);
      return;
    }
    current = session;
    process.OutputDataReceived += delegate(object sender, DataReceivedEventArgs e) { Read(session, e.Data); };
    process.ErrorDataReceived += delegate { };
    process.BeginOutputReadLine();
    process.BeginErrorReadLine();
    ThreadPool.QueueUserWorkItem(delegate {
      try {
        var input = process.StandardInput;
        foreach (string line in session.Input.GetConsumingEnumerable()) {
          input.WriteLine(line);
          input.Flush();
        }
        input.Close();
      } catch (InvalidOperationException) { }
      catch (IOException) { }
    });
    ThreadPool.QueueUserWorkItem(delegate {
      process.WaitForExit();
      dispatcher.BeginInvoke(new Action(() => Finish(session)));
    });
    timer.Start();
    Send(token, "status", "正在加载眼动模型…");
  }

  // 12 MiB of lossless PNG expands to 16 MiB on the base64 transport.
  const int MaxFrameChars = 16 * 1024 * 1024;
  public void Frame(string token, string image) {
    if (current == null || current.Stopping || current.Token != token) return;
    if (image.Length == 0 || image.Length > MaxFrameChars) {
      Send(token, "error", "摄像头无损画面大小无效。");
      StopSession();
      return;
    }
    QueueInput(new {kind = "frame", image = image});
  }

  public void TargetShown(string token, string stepText) {
    int step;
    if (current == null || current.Stopping || current.Token != token ||
        !Int32.TryParse(stepText, NumberStyles.None, CultureInfo.InvariantCulture, out step) || step < 1 || step > 9) return;
    QueueInput(new {kind = "target-shown", step = step});
  }

  void QueueInput(object value) {
    if (!current.Input.TryAdd(new JavaScriptSerializer {MaxJsonLength = MaxFrameChars + 1024}.Serialize(value))) {
      Send(current.Token, "error", "眼动插件未及时读取摄像头画面。请重新校准。");
      StopSession();
    }
  }

  public void CheckCalibrationBounds() {
    if (current == null || current.Stopping || current.Calibrated) return;
    var bounds = viewportBounds();
    if (bounds.HasValue && bounds.Value == current.CalibrationBounds) return;
    Send(current.Token, "error", "校准时面板位置或尺寸发生变化。请重新开始校准。");
    StopSession();
  }

  public void Setup(string id) {
    if (!ValidId(id) || setupProcess != null) return;
    if (current != null) {
      publish(new { type = "gaze", kind = "setup-status", id = id, message = "请先停用正在使用的 Python 眼动插件。" });
      return;
    }
    string setup = Path.Combine(BaseDirectory, "install-gaze-plugins.ps1");
    try {
      if (!File.Exists(setup)) throw new FileNotFoundException("当前安装缺少眼动依赖安装脚本。");
      var process = Process.Start(new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System),
        "WindowsPowerShell", "v1.0", "powershell.exe"), "-NoProfile -ExecutionPolicy RemoteSigned -File \"" + setup + "\" -Plugin " + id + " -Interactive") {
        UseShellExecute = true, WorkingDirectory = BaseDirectory
      });
      setupProcess = process;
      ThreadPool.QueueUserWorkItem(delegate {
        process.WaitForExit();
        bool installed = process.ExitCode == 0;
        process.Dispose();
        dispatcher.BeginInvoke(new Action(delegate {
          setupProcess = null;
          if (installed) publish(new { type = "gaze", kind = "restart", id = id });
          else publish(new { type = "gaze", kind = "setup-status", id = id, message = "眼动依赖安装未完成。可重新打开安装窗口。" });
        }));
      });
      publish(new { type = "gaze", kind = "setup-status", id = id, message = "正在安装眼动依赖，请查看安装窗口。" });
    } catch (Exception error) {
      publish(new { type = "gaze", kind = "setup-status", id = id, message = "无法打开眼动依赖安装：" + error.Message });
    }
  }

  public void Stop(string token) {
    if (token == pendingToken) {
      pendingId = null; pendingToken = null;
      current.StopWithSession.Add(token);
      return;
    }
    if (current != null && current.StopWithSession.Contains(token)) return;
    if (current == null || current.Token != token) { Send(token, "stopped", null); return; }
    StopSession();
  }

  public void StopCurrent() {
    if (pendingToken != null) {
      current.StopWithSession.Add(pendingToken);
      pendingId = null;
      pendingToken = null;
    }
    StopSession();
  }

  void StopSession() {
    if (current == null || current.Stopping) return;
    current.Stopping = true;
    timer.Stop();
    current.Input.CompleteAdding();

    // A pipe close also reaches the worker if the pet itself exits unexpectedly.
    // The fallback is for a Python interpreter that has not yet installed its pipe watcher.
    Process process = current.Process;
    ThreadPool.QueueUserWorkItem(delegate {
      try { if (!process.WaitForExit(1200)) process.Kill(); }
      catch (InvalidOperationException) { }
      catch (System.ComponentModel.Win32Exception) { }
    });
  }

  public void ClearPoint() {
    if (current == null || current.Stopping) return;
    Interlocked.Exchange(ref current.Sample, null);
    Send(current.Token, "lost", null);
  }

  void Send(string token, string kind, string message) {
    publish(new { type = "gaze", token = token, kind = kind, message = message });
  }

  void Finish(Session session) {
    if (session != current) return;
    timer.Stop();
    current = null;
    session.Input.CompleteAdding();
    session.Process.Dispose();
    if (!session.Stopping && !session.ReportedError) Send(session.Token, "error", "眼动程序已退出。请重新启用插件。");
    Send(session.Token, "stopped", null);
    foreach (string stopped in session.StopWithSession) Send(stopped, "stopped", null);
    if (pendingToken == null) return;
    string id = pendingId, token = pendingToken;
    pendingId = null; pendingToken = null;
    Start(id, token);
  }

  void Read(Session session, string line) {
    if (String.IsNullOrEmpty(line) || line.Length > 8192 || line[0] != '{') return;
    Dictionary<string, object> data;
    try { data = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(line); }
    catch (ArgumentException) { return; }
    catch (InvalidOperationException) { return; }
    object type;
    if (data == null || !data.TryGetValue("kind", out type)) return;
    string kind = type as string;
    if (kind == "point" || kind == "lost") {
      Interlocked.Exchange(ref session.Sample, data);
      return;
    }
    if (kind == "ready" || kind == "frame-ack" || kind == "calibration" || kind == "calibrated") {
      dispatcher.BeginInvoke(new Action(delegate {
        if (session != current || session.Stopping) return;
        if (kind == "calibrated") session.Calibrated = true;
        data["type"] = "gaze";
        data["token"] = session.Token;
        publish(data);
      }));
      return;
    }
    if (kind != "status" && kind != "error") return;
    object message;
    if (!data.TryGetValue("message", out message) || !(message is string)) return;
    dispatcher.BeginInvoke(new Action(delegate {
      if (session != current || session.Stopping) return;
      if (kind == "error") session.ReportedError = true;
      Send(session.Token, kind, (string)message);
    }));
  }

  static bool Number(Dictionary<string, object> data, string key, out double number) {
    object raw;
    number = 0;
    if (!data.TryGetValue(key, out raw) || !(raw is int || raw is long || raw is double || raw is decimal)) return false;
    number = Convert.ToDouble(raw, CultureInfo.InvariantCulture);
    return !Double.IsNaN(number) && !Double.IsInfinity(number);
  }

  void Pump(object sender, EventArgs e) {
    var session = current;
    if (session == null || session.Stopping) return;
    var sample = Interlocked.Exchange(ref session.Sample, null);
    if (sample == null) return;
    double x, y;
    var bounds = session.CalibrationBounds;
    var point = session.Calibrated && (string)sample["kind"] == "point" &&
      Number(sample, "x", out x) && Number(sample, "y", out y)
      ? viewportPoint(new System.Windows.Point(bounds.X + x * bounds.Width, bounds.Y + y * bounds.Height)) : null;
    if (point.HasValue) publish(new { type = "gaze", token = session.Token, kind = "point", x = point.Value.X, y = point.Value.Y });
    else Send(session.Token, "lost", null);
  }
}

// The result can stay over other windows without taking input from them.
sealed class GazeResultOverlay {
  const int ExtendedStyle = -20;
  const int ClickThrough = 0x00000020;
  const int ToolWindow = 0x00000080;
  const int NoActivate = 0x08000000;
  const double MapWidth = 74;
  const double MapHeight = 48;
  const double DotSize = 7;
  const double StopSize = 26;
  const double StopInset = 5;

  [DllImport("user32.dll", CharSet = CharSet.Auto)] static extern int GetWindowLong(IntPtr window, int index);
  [DllImport("user32.dll", CharSet = CharSet.Auto)] static extern int SetWindowLong(IntPtr window, int index, int value);
  [DllImport("user32.dll", SetLastError = true)]
  static extern bool SetWindowPos(IntPtr window, IntPtr after, int x, int y, int width, int height, uint flags);

  const int ScreenMarkerSize = 34;
  const uint NoMarkerResize = 0x0001;
  const uint NoMarkerMove = 0x0002;
  const uint NoMarkerZOrder = 0x0004;
  const uint NoMoveActivation = 0x0010;
  const uint ShowScreenMarker = 0x0040;
  const uint HideScreenMarkerFlag = 0x0080;

  readonly Window window;
  readonly Window stopWindow;
  readonly TextBlock providerText;
  readonly TextBlock stateText;
  readonly TextBlock coordinateText;
  readonly Ellipse dot;
  readonly DispatcherTimer pointExpiry;
  HwndSource marker;
  bool markerVisible;
  bool closed;

  public GazeResultOverlay(Action requestStop) {
    if (requestStop == null) throw new ArgumentNullException("requestStop");
    window = new Window {
      Title = "Reduction 眼动结果",
      Width = 234 + StopSize,
      Height = 92,
      WindowStyle = WindowStyle.None,
      WindowStartupLocation = WindowStartupLocation.Manual,
      ResizeMode = ResizeMode.NoResize,
      Topmost = true,
      ShowActivated = false,
      ShowInTaskbar = false,
      Focusable = false,
      IsHitTestVisible = false,
      AllowsTransparency = true,
      Background = Brushes.Transparent
    };
    // WS_EX_TRANSPARENT passes input through the entire readout, including to other
    // applications. Give only the stop button its own small, non-activating input window.
    var stop = new Button {
      Content = "×", ToolTip = "停止眼动调试", FontSize = 17, Padding = new Thickness(0),
      Background = Paint(0x24, 0x24, 0x24), Foreground = Brushes.White,
      BorderBrush = Paint(0x50, 0x50, 0x50), Focusable = false
    };
    System.Windows.Automation.AutomationProperties.SetName(stop, "停止眼动调试");
    stop.Click += delegate { requestStop(); };
    stopWindow = new Window {
      Title = "Reduction 停止眼动调试", Content = stop, Width = StopSize, Height = StopSize,
      WindowStyle = WindowStyle.None, ResizeMode = ResizeMode.NoResize,
      WindowStartupLocation = WindowStartupLocation.Manual, ShowInTaskbar = false,
      ShowActivated = false, Focusable = false, Topmost = true, Background = Brushes.Transparent,
      AllowsTransparency = true
    };
    stopWindow.SourceInitialized += delegate {
      IntPtr handle = new WindowInteropHelper(stopWindow).Handle;
      SetWindowLong(handle, ExtendedStyle, GetWindowLong(handle, ExtendedStyle) | ToolWindow | NoActivate);
      HwndSource.FromHwnd(handle).AddHook(StopWindowMessage);
    };
    pointExpiry = new DispatcherTimer(DispatcherPriority.Background, window.Dispatcher) { Interval = TimeSpan.FromSeconds(1.2) };
    pointExpiry.Tick += delegate {
      pointExpiry.Stop();
      stateText.Text = StateLabel("lost");
      ClearPoint();
    };
    window.SourceInitialized += delegate {
      IntPtr handle = new WindowInteropHelper(window).Handle;
      SetWindowLong(handle, ExtendedStyle, GetWindowLong(handle, ExtendedStyle) | ClickThrough | ToolWindow | NoActivate);
      stopWindow.Owner = window;
    };
    window.LocationChanged += delegate { PlaceStop(); };
    window.DpiChanged += delegate {
      window.Dispatcher.BeginInvoke(DispatcherPriority.Loaded, new Action(PlaceStop));
    };
    SystemParameters.StaticPropertyChanged += SystemChanged;
    window.Closed += delegate {
      closed = true;
      pointExpiry.Stop();
      if (marker != null) marker.Dispose();
      SystemParameters.StaticPropertyChanged -= SystemChanged;
    };

    var content = new Grid();
    content.ColumnDefinitions.Add(new ColumnDefinition());
    content.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

    var labels = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
    providerText = new TextBlock { FontWeight = FontWeights.SemiBold, FontSize = 14, Foreground = Brushes.White, TextTrimming = TextTrimming.CharacterEllipsis };
    stateText = new TextBlock { FontSize = 12, Foreground = Paint(0xC6, 0xC6, 0xC6), Margin = new Thickness(0, 2, 0, 4) };
    coordinateText = new TextBlock { FontFamily = new FontFamily("Consolas"), FontSize = 11, Foreground = Paint(0xDE, 0xDE, 0xDE) };
    labels.Children.Add(providerText);
    labels.Children.Add(stateText);
    labels.Children.Add(coordinateText);
    content.Children.Add(labels);

    var map = new Canvas { Width = MapWidth, Height = MapHeight, Background = Paint(0x21, 0x21, 0x21) };
    var guide = Paint(0x3F, 0x3F, 0x3F);
    map.Children.Add(new System.Windows.Shapes.Line { X1 = MapWidth / 2, X2 = MapWidth / 2, Y2 = MapHeight, Stroke = guide, StrokeThickness = 1 });
    map.Children.Add(new System.Windows.Shapes.Line { X2 = MapWidth, Y1 = MapHeight / 2, Y2 = MapHeight / 2, Stroke = guide, StrokeThickness = 1 });
    dot = new Ellipse { Width = DotSize, Height = DotSize, Fill = Brushes.White, Visibility = Visibility.Collapsed };
    map.Children.Add(dot);
    var mapFrame = new Border {
      Child = map, BorderBrush = guide, BorderThickness = new Thickness(1),
      Margin = new Thickness(10, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center
    };
    Grid.SetColumn(mapFrame, 1);
    content.Children.Add(mapFrame);
    window.Content = new Border {
      Child = content, Background = Paint(0x11, 0x11, 0x11), BorderBrush = guide,
      BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(8), Padding = new Thickness(12, 10, 12 + StopSize, 10)
    };
  }

  public void Update(string provider, string state, double? x, double? y, Point? screenPoint = null) {
    if (closed) return;
    providerText.Text = ProviderName(provider);
    stateText.Text = StateLabel(state);
    bool hasPoint = state == "tracking" && WithinMap(x) && WithinMap(y);
    pointExpiry.Stop();
    if (hasPoint) {
      dot.Visibility = Visibility.Visible;
      coordinateText.Text = String.Format(CultureInfo.InvariantCulture, "X {0:F3}  Y {1:F3}", x.Value, y.Value);
      Canvas.SetLeft(dot, x.Value * (MapWidth - DotSize));
      Canvas.SetTop(dot, y.Value * (MapHeight - DotSize));
      pointExpiry.Start();
    } else {
      ClearPoint();
    }
    if (!window.IsVisible) {
      Place();
      window.Show();
      PlaceStop();
      stopWindow.Show();
    }
    if (hasPoint && screenPoint.HasValue) PlaceScreenMarker(screenPoint.Value);
    else HideScreenMarker();
  }

  void ClearPoint() {
    HideScreenMarker();
    dot.Visibility = Visibility.Collapsed;
    coordinateText.Text = "X —      Y —";
  }

  public void Hide() {
    if (closed) return;
    pointExpiry.Stop();
    HideScreenMarker();
    stopWindow.Hide();
    window.Hide();
  }

  void PlaceScreenMarker(Point point) {
    if (Double.IsNaN(point.X) || Double.IsNaN(point.Y) || Double.IsInfinity(point.X) || Double.IsInfinity(point.Y)) {
      HideScreenMarker();
      return;
    }
    int x = (int)Math.Round(point.X) - ScreenMarkerSize / 2;
    int y = (int)Math.Round(point.Y) - ScreenMarkerSize / 2;
    if (marker == null) {
      var parameters = new HwndSourceParameters("Reduction 注视点", ScreenMarkerSize, ScreenMarkerSize) {
        PositionX = x,
        PositionY = y,
        WindowStyle = unchecked((int)0x80000000), // WS_POPUP
        ExtendedWindowStyle = ClickThrough | ToolWindow | NoActivate,
        UsesPerPixelOpacity = true
      };
      marker = new HwndSource(parameters);
      marker.CompositionTarget.BackgroundColor = Colors.Transparent;
      var rings = new Grid { IsHitTestVisible = false };
      rings.Children.Add(new Ellipse { Margin = new Thickness(2), Stroke = Paint(19, 22, 24), StrokeThickness = 4 });
      rings.Children.Add(new Ellipse { Margin = new Thickness(3), Stroke = Paint(117, 255, 171), StrokeThickness = 1.5 });
      rings.Children.Add(new Ellipse { Width = 5, Height = 5, HorizontalAlignment = HorizontalAlignment.Center,
        VerticalAlignment = VerticalAlignment.Center, Fill = Paint(117, 255, 171), Stroke = Paint(19, 22, 24), StrokeThickness = 1 });
      marker.RootVisual = rings;
    }
    if (SetWindowPos(marker.Handle, new IntPtr(-1), x, y, ScreenMarkerSize, ScreenMarkerSize, NoMoveActivation | ShowScreenMarker)) {
      markerVisible = true;
    } else HideScreenMarker();
  }

  void HideScreenMarker() {
    if (!markerVisible) return;
    SetWindowPos(marker.Handle, IntPtr.Zero, 0, 0, 0, 0,
      NoMarkerResize | NoMarkerMove | NoMarkerZOrder | NoMoveActivation | HideScreenMarkerFlag);
    markerVisible = false;
  }

  public void Close() {
    if (closed) return;
    stopWindow.Close();
    window.Close();
  }

  static IntPtr StopWindowMessage(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam, ref bool handled) {
    const int MouseActivate = 0x0021, DoNotActivate = 3;
    if (message != MouseActivate) return IntPtr.Zero;
    handled = true;
    return new IntPtr(DoNotActivate); // MA_NOACTIVATE delivers the click without switching the foreground app.
  }

  void PlaceStop() {
    if (closed) return;
    // Both windows use WPF screen coordinates and share the owner's monitor.
    stopWindow.Left = window.Left + window.Width - StopSize - StopInset;
    stopWindow.Top = window.Top + StopInset;
  }

  void SystemChanged(object sender, System.ComponentModel.PropertyChangedEventArgs args) {
    if (args.PropertyName == "WorkArea" && window.IsVisible) {
      if (window.Dispatcher.CheckAccess()) Place();
      else window.Dispatcher.BeginInvoke(new Action(Place));
    }
  }

  void Place() {
    Rect area = SystemParameters.WorkArea;
    window.Left = Math.Max(area.Left, area.Right - window.Width - 14);
    window.Top = area.Top + 14;
  }

  static bool WithinMap(double? value) {
    return value.HasValue && value.Value >= 0 && value.Value <= 1;
  }

  static string ProviderName(string id) {
    return PetGaze.DisplayName(id);
  }

  static string StateLabel(string state) {
    switch (state) {
      case "preview": return "摄像头预览";
      case "calibrating": return "正在校准";
      case "tracking": return "跟踪中";
      case "lost": return "跟踪丢失";
      case "paused": return "已暂停";
      case "error": return "跟踪异常";
      default: return "等待启动";
    }
  }

  static SolidColorBrush Paint(byte r, byte g, byte b) {
    var brush = new SolidColorBrush(Color.FromRgb(r, g, b));
    brush.Freeze();
    return brush;
  }
}
