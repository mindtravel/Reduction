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
  const double KeyGraceSeconds = 2;
  const double SubtitleHeight = 38;
  const double SubtitleMaxWidthFraction = 0.6;
  const byte SubtitleAlpha = 224;
  const int GWL_EXSTYLE = -20;
  const long WS_EX_TRANSPARENT = 0x20, WS_EX_NOACTIVATE = 0x08000000;
  const uint SWP_NOSIZE = 1, SWP_NOMOVE = 2, SWP_NOZORDER = 4, SWP_NOACTIVATE = 0x10, SWP_FRAMECHANGED = 0x20;
  [DllImport("user32.dll")] static extern int SetWindowRgn(IntPtr window, IntPtr region, bool redraw);
  [DllImport("gdi32.dll")] static extern IntPtr CreateRoundRectRgn(int left, int top, int right, int bottom, int width, int height);
  [DllImport("user32.dll", EntryPoint="GetWindowLongPtrW")] static extern IntPtr GetWindowLongPtr(IntPtr window, int index);
  [DllImport("user32.dll", EntryPoint="SetWindowLongPtrW")] static extern IntPtr SetWindowLongPtr(IntPtr window, int index, IntPtr value);
  [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr window, IntPtr after, int x, int y, int width, int height, uint flags);
  public readonly Window Window = new Window();
  readonly TextBox text = new ReductionTextField();
  readonly Border card = new Border();
  readonly ScrollViewer replyScroll = new ScrollViewer();
  Brush surface = Brushes.Black, ink = Brushes.White, border = Brushes.DimGray;
  string skin = "";
  bool placing;
  double renderedHeight;

  readonly Microsoft.Web.WebView2.Wpf.WebView2 cardView = new Microsoft.Web.WebView2.Wpf.WebView2();
  readonly Uri cardPage;
  // One state owns the layer and every visibility decision. Native is both the web fallback
  // and manual editing; it replaces the old Editing state plus the separate fallback flag.
  enum RenderState { Hidden, Text, Native, Card, Speech }
  enum PageState { Unopened, Loading, Ready, Failed }
  readonly DispatcherTimer renderTimeout = new DispatcherTimer { Interval = TimeSpan.FromSeconds(4) };
  RenderState renderState;
  bool speechFinal;
  PageState pageState;
  bool asking;
  int version;
  object replyCards = new object[0];
  object replyUndos = new object[0];
  public Action<string, Action<bool>> SubmitAnswer;
  readonly TextBox answer = new ReductionTextField();
  readonly StackPanel replies = new StackPanel();
  readonly WrapPanel options = new WrapPanel();
  readonly Button send = new Button();
  bool sending;
  public Action<string> OpenCard;
  public Action<string> OpenReply;
  readonly Button expand = new Button();
  string detailId;
  public Action<string> OpenExternal;
  readonly ContextMenu actions = new ContextMenu();
  DateTime until = DateTime.MinValue, keyAfter = DateTime.MinValue;
  bool kept, setting;
  public Func<Point> Anchor;                                      // the point its bottom edge is centred on
  public Func<Rect> PetBounds;                                    // pet and work area share screen DIP coordinates
  public Func<Rect> WorkArea;
  public Func<DateTime> Now;
  public Func<bool> KeyboardFocus;

  public ReplyBox(string service, string profile) {
    Now = delegate { return DateTime.Now; };
    KeyboardFocus = delegate { return Window.IsActive; };
    cardPage = new Uri(new Uri(service), "/pet-reply.html");
    Window.WindowStyle = WindowStyle.None; Window.Background = Brushes.Black; Window.AllowsTransparency = true;
    Window.Topmost = true; Window.ShowInTaskbar = false; Window.ShowActivated = false; Window.Title = "Reduction Reply";
    Window.ResizeMode = ResizeMode.NoResize; Window.SizeToContent = SizeToContent.Manual;
    Window.Width = 400; Window.Height = 64; Window.MaxWidth = 520;

    card.Background = Brushes.Black;
    card.BorderThickness = new Thickness(0);
    card.CornerRadius = new CornerRadius(ReplyCornerRadius);
    card.Padding = new Thickness(11, 7, 11, 7);
    DockPanel rows = new DockPanel();
    Style(expand, "展开");
    expand.HorizontalAlignment = HorizontalAlignment.Left;
    expand.Focusable = true;
    DockPanel.SetDock(expand, Dock.Bottom);
    rows.Children.Add(expand);
    expand.Click += delegate {
      if (Shown && detailId != null && OpenReply != null) { OpenReply(detailId); Hide(); }
    };
    MenuItem copy = new MenuItem { Header = "复制全文" };
    copy.Click += delegate { Copy(); };
    MenuItem edit = new MenuItem { Header = "编辑原文" };
    edit.Click += delegate {
      if (renderState == RenderState.Card) { cardView.Focus(); return; }
      if (!NativeLayer(renderState)) return;
      SetRenderState(RenderState.Native);
      kept = true; Place(); text.Focus();
    };
    MenuItem close = new MenuItem { Header = "关闭" };
    close.Click += delegate { Hide(); };
    actions.Items.Add(copy); actions.Items.Add(edit); actions.Items.Add(close);
    card.ContextMenu = actions;
    Window.PreviewKeyDown += delegate(object sender, KeyEventArgs e) {
      if (e.Key == Key.Escape) { Hide(); e.Handled = true; }
    };
    replies.Children.Add(options);
    DockPanel inputRow = new DockPanel();
    Style(send, "发送"); send.Focusable = true;
    DockPanel.SetDock(send, Dock.Right); inputRow.Children.Add(send);
    answer.Background = Brushes.Black; answer.Foreground = Brushes.White; answer.CaretBrush = Brushes.White;
    answer.BorderBrush = Brushes.DimGray; answer.MinWidth = 135; answer.Padding = new Thickness(5, 2, 5, 2);
    answer.ToolTip = "输入自己的回答";
    System.Windows.Automation.AutomationProperties.SetName(answer, "输入自己的回答");
    inputRow.Children.Add(answer); replies.Children.Add(inputRow);
    replyScroll.Content = replies; replyScroll.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
    replyScroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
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
    Grid content = new Grid(); content.Children.Add(text);
    cardView.DefaultBackgroundColor = System.Drawing.Color.Black;
    cardView.CreationProperties = new Microsoft.Web.WebView2.Wpf.CoreWebView2CreationProperties {
      UserDataFolder = profile, AdditionalBrowserArguments = PetConnectionDefaults.ProxyBypass
    };
    cardView.Width = 420; cardView.Height = 1;
    cardView.NavigationStarting += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationStartingEventArgs e) {
      if (e.Uri != cardPage.AbsoluteUri) e.Cancel = true;
      else pageState = PageState.Loading;
    };
    cardView.NavigationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2NavigationCompletedEventArgs e) {
      if (!e.IsSuccess) { pageState = PageState.Failed; RenderFallback(); }
    };
    cardView.CoreWebView2InitializationCompleted += delegate(object sender, Microsoft.Web.WebView2.Core.CoreWebView2InitializationCompletedEventArgs e) {
      if (!e.IsSuccess) { pageState = PageState.Failed; RenderFallback(); return; }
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
    ApplyVisibility();
  }

  static bool NativeLayer(RenderState state) {
    return state == RenderState.Text || state == RenderState.Native || state == RenderState.Speech;
  }

  // The bottom subtitle is the same window in its speaking states; no extra state is added.
  static bool Speaking(RenderState state) {
    return state == RenderState.Speech;
  }

  // The transition table: visibility follows only from renderState (and the reply's own data).
  void SetRenderState(RenderState next) {
    renderState = next;
    if (next == RenderState.Text) renderTimeout.Start(); else renderTimeout.Stop();
    ApplyVisibility();
  }

  void ApplyVisibility() {
    text.Visibility = NativeLayer(renderState) ? Visibility.Visible : Visibility.Collapsed;
    cardView.Visibility = renderState == RenderState.Card ? Visibility.Visible : Visibility.Collapsed;
    expand.Visibility = renderState != RenderState.Hidden && detailId != null ? Visibility.Visible : Visibility.Collapsed;
    replies.Visibility = replyScroll.Visibility = renderState != RenderState.Hidden && asking ? Visibility.Visible : Visibility.Collapsed;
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
    PaintNative(card); PaintNative(actions); PaintSurface();
    Color background = ((SolidColorBrush)surface).Color;
    cardView.DefaultBackgroundColor = System.Drawing.Color.FromArgb(background.A, background.R, background.G, background.B);
    if (pageState == PageState.Ready && cardView.CoreWebView2 != null && renderState != RenderState.Hidden) {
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

  void PaintSurface() {
    Color color = ((SolidColorBrush)surface).Color;
    if (Speaking(renderState)) {
      Window.Background = Brushes.Transparent;
      card.Background = new SolidColorBrush(Color.FromArgb(SubtitleAlpha, color.R, color.G, color.B));
    } else {
      Window.Background = surface;
      card.Background = surface;
    }
  }

  void ApplyWindowMode(bool subtitle) {
    var handle = new WindowInteropHelper(Window).Handle;
    if (handle == IntPtr.Zero) return;
    long ex = GetWindowLongPtr(handle, GWL_EXSTYLE).ToInt64();
    long wanted = subtitle ? ex | (WS_EX_TRANSPARENT | WS_EX_NOACTIVATE)
                           : ex & ~(WS_EX_TRANSPARENT | WS_EX_NOACTIVATE);
    if (wanted != ex) {
      SetWindowLongPtr(handle, GWL_EXSTYLE, new IntPtr(wanted));
      SetWindowPos(handle, IntPtr.Zero, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED);
    }
  }

  static ScrollViewer FindScrollViewer(DependencyObject node) {
    if (node == null) return null;
    var view = node as ScrollViewer;
    if (view != null) return view;
    int count = VisualTreeHelper.GetChildrenCount(node);
    for (int i = 0; i < count; i++) {
      var found = FindScrollViewer(VisualTreeHelper.GetChild(node, i));
      if (found != null) return found;
    }
    return null;
  }

  void ScrollTextToNewest() {
    text.UpdateLayout();
    var view = FindScrollViewer(text);
    if (view != null) view.ScrollToHorizontalOffset(view.ScrollableWidth);
    else text.ScrollToEnd();
  }

  public static Rect SubtitleBounds(Rect work, double width, double height) {
    if (work.IsEmpty || work.Width <= 0 || work.Height <= 0) return Rect.Empty;
    width = Math.Min(width, work.Width);
    height = Math.Min(height, work.Height);
    return new Rect(work.Left + (work.Width - width) / 2, work.Bottom - height, width, height);
  }

  bool LayoutReply() {
    if (placing) return true;
    placing = true;
    try {
      Rect area = WorkArea == null ? SystemParameters.WorkArea : WorkArea();
      if (area.IsEmpty || area.Width <= 16 || area.Height <= 16) return false;
      if (Speaking(renderState)) {
        text.TextWrapping = TextWrapping.NoWrap;
        text.AcceptsReturn = false;
        text.HorizontalScrollBarVisibility = ScrollBarVisibility.Hidden;
        text.VerticalScrollBarVisibility = ScrollBarVisibility.Disabled;
        text.MaxWidth = Double.PositiveInfinity;
        text.MaxHeight = Double.PositiveInfinity;
        text.Height = SubtitleHeight - 14;
        var subtitleMeasure = new TextBlock { Text = text.Text, TextWrapping = TextWrapping.NoWrap,
          FontFamily = text.FontFamily, FontSize = text.FontSize, FontStyle = text.FontStyle,
          FontWeight = text.FontWeight, Padding = text.Padding };
        subtitleMeasure.Measure(new Size(Double.PositiveInfinity, Double.PositiveInfinity));
        double contentWidth = Math.Ceiling(subtitleMeasure.DesiredSize.Width);
        double maxWidth = Math.Max(1, area.Width * SubtitleMaxWidthFraction);
        double width = Clamp(contentWidth + 24, Math.Min(72, maxWidth), maxWidth);
        Rect subtitle = SubtitleBounds(area, width, SubtitleHeight);
        if (subtitle.IsEmpty) return false;
        text.Width = cardView.Width = Math.Max(1, subtitle.Width - 22);
        cardView.Height = 1;
        replyScroll.MaxHeight = 0;
        Window.MaxWidth = Double.PositiveInfinity;
        if (Math.Abs(Window.Width - subtitle.Width) > .1) Window.Width = subtitle.Width;
        if (Math.Abs(Window.Height - subtitle.Height) > .1) Window.Height = subtitle.Height;
        RoundWindow(subtitle.Width, subtitle.Height);
        if (Double.IsNaN(Window.Left) || Math.Abs(Window.Left - subtitle.Left) > .1) Window.Left = subtitle.Left;
        if (Double.IsNaN(Window.Top) || Math.Abs(Window.Top - subtitle.Top) > .1) Window.Top = subtitle.Top;
        PaintSurface();
        ApplyWindowMode(true);
        return true;
      }
      text.TextWrapping = TextWrapping.Wrap;
      text.AcceptsReturn = true;
      text.HorizontalScrollBarVisibility = ScrollBarVisibility.Hidden;
      text.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
      text.MaxWidth = 480;
      text.Height = Double.NaN;
      Window.MaxWidth = 520;
      PaintSurface();
      ApplyWindowMode(false);
      double wide = Math.Min(400, area.Width - 16), inner = Math.Max(1, wide - 22);
      // This measuring element is never collapsed, even while the link or CARD view is visible.
      var measure = new TextBlock { Text = text.Text, TextWrapping = TextWrapping.Wrap,
        FontFamily = text.FontFamily, FontSize = text.FontSize, FontStyle = text.FontStyle,
        FontWeight = text.FontWeight, Padding = text.Padding };
      measure.Measure(new Size(inner, Double.PositiveInfinity));
      double bodyHeight = renderState == RenderState.Card ? renderedHeight : Math.Max(24, Math.Ceiling(measure.DesiredSize.Height));
      double answerHeight = 0;
      if (replies.Visibility == Visibility.Visible) {
        replies.Measure(new Size(inner, Double.PositiveInfinity));
        answerHeight = Math.Min(120, Math.Ceiling(replies.DesiredSize.Height));
      } else if (expand.Visibility == Visibility.Visible) {
        expand.Measure(new Size(inner, Double.PositiveInfinity));
        answerHeight = Math.Ceiling(expand.DesiredSize.Height);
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
      text.Width = cardView.Width = inner;
      text.MaxHeight = cardView.Height = viewport;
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
  public bool Copy() { return OnClipboard(delegate { Clipboard.SetDataObject(text.Text, true); }); }

  /// Empties the clipboard, so nothing from before can be pasted. Called as the dictation key goes
  /// down, on the thread that also answers the keyboard hook: one attempt here and no waiting, so a
  /// clipboard another program is holding cannot make the hook reply late. The retries, if needed,
  /// run on their own clipboard thread.
  public void ClearClipboard() {
    try { Clipboard.Clear(); return; } catch { }
    var retry = new Thread(delegate() { OnClipboard(Clipboard.Clear); });
    retry.SetApartmentState(ApartmentState.STA); retry.IsBackground = true; retry.Start();
  }

  // Another program may hold the clipboard for a moment: asked a few times before giving up.
  static bool OnClipboard(Action change) {
    for (int attempt = 0; attempt < 6; attempt++) {
      try { change(); return true; }
      catch { Thread.Sleep(40); }
    }
    return false;
  }

  public bool Shown { get { return Window.IsVisible; } }
  public bool IsFront { get { return Window.IsActive; } }

  void RenderFallback() {
    if (renderState != RenderState.Text) return;
    SetRenderState(RenderState.Native);
    Place();
  }

  void ReceiveCard(string value) {
    if (value == "ready") { pageState = PageState.Ready; SendCard(); return; }
    string[] parts = value.Split(new[] { ':' }, 3);
    int received;
    if (parts.Length < 2 || !int.TryParse(parts[1], out received) || received != version) return;
    if (parts[0] == "fallback" && parts.Length == 2) { RenderFallback(); return; }
    if (parts.Length != 3 || (renderState != RenderState.Text && renderState != RenderState.Card)) return;
    if (parts[0] == "reading" && renderState == RenderState.Card) {
      kept = true;
      return;
    }
    if (parts[0] == "edited" && renderState == RenderState.Card) {
      try {
        string edited = Encoding.UTF8.GetString(Convert.FromBase64String(parts[2]));
        setting = true; text.Text = edited; setting = false;
        kept = true;
      } catch { setting = false; }
      return;
    }
    if (parts[0] == "external" && renderState == RenderState.Card && Shown) {
      if (OpenExternal != null) OpenExternal(parts[2]);
      return;
    }
    if (parts[0] == "card" && renderState == RenderState.Card && Shown && parts[2].Length > 0) {
      if (OpenCard != null) OpenCard(parts[2]);
      return;
    }
    int height;
    if (parts[0] != "height" || renderState != RenderState.Text || !int.TryParse(parts[2], out height) || height <= 0) return;
    renderedHeight = Math.Max(24, height) + 2;
    SetRenderState(RenderState.Card);
    Place();
  }

  void SendCard() {
    if (pageState != PageState.Ready || renderState != RenderState.Text) return;
    var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
    cardView.CoreWebView2.PostWebMessageAsJson(serializer.Serialize(new {version = version, words = text.Text, skin = skin, previewCards = true, cards = replyCards, undos = replyUndos}));
  }

  void SendAnswer(string value) {
    value = value.Trim();
    if (sending || value.Length == 0 || SubmitAnswer == null || (answer.MaxLength > 0 && value.Length > answer.MaxLength)) return;
    sending = true; kept = true; send.IsEnabled = options.IsEnabled = answer.IsEnabled = false;
    answer.Text = value; send.Content = "发送中";
    int submittedVersion = version;
    SubmitAnswer(value, delegate(bool ok) {
      if (version != submittedVersion) return;
      sending = false; send.IsEnabled = options.IsEnabled = answer.IsEnabled = true;
      send.Content = ok ? "发送" : "重试";
      if (ok) { answer.Clear(); options.Children.Clear(); asking = false; ApplyVisibility(); kept = false; Place(); }
      else { kept = true; answer.Focus(); }
    });
  }

  void BeginText(bool listening, bool withChoices) {
    detailId = null; replyCards = new object[0]; replyUndos = new object[0];
    version++; renderedHeight = 0;
    kept = false; asking = withChoices; speechFinal = false;
    answer.MaxLength = 0;
    sending = false; send.IsEnabled = options.IsEnabled = answer.IsEnabled = true; send.Content = "发送";
    options.Children.Clear(); answer.Clear();
    SetRenderState(listening ? RenderState.Speech : RenderState.Text);
    if (listening) DismissPage();
  }

  void DismissPage() {
    if (pageState == PageState.Ready && cardView.CoreWebView2 != null)
      cardView.CoreWebView2.PostWebMessageAsJson(new System.Web.Script.Serialization.JavaScriptSerializer()
        .Serialize(new { type = "dismiss", version = version }));
  }

  /// Shows words that are still being heard. They change several times a second, so they stay plain text
  /// in a box that keeps its size: nothing is rendered again, swapped or made smaller while they change.
  public void Hear(string words) { Speech(words, false, 600); }
  public void FinishSpeech(string words, double seconds) { Speech(words, true, seconds); }

  void Speech(string words, bool final, double seconds) {
    if (renderState != RenderState.Speech || speechFinal) BeginText(true, false);
    speechFinal = final;
    until = Now().AddSeconds(seconds);
    if (text.Text != words) {
      setting = true; text.Text = words; setting = false;
    }
    if (!LayoutReply()) return;
    if (!Window.IsVisible) { Window.Show(); Place(); }
    ScrollTextToNewest();
  }

  public void LimitAnswer() { answer.MaxLength = 2000; }

  public void Say(string words, double seconds, System.Collections.IEnumerable choices = null) {
    ShowReply(words, seconds, choices, null, null, null);
  }

  public void ShowReply(string words, double seconds, System.Collections.IEnumerable choices, string messageId, object cards, object undos = null) {
    BeginText(false, choices != null);
    detailId = messageId;
    replyCards = cards ?? new object[0];
    replyUndos = undos ?? new object[0];
    ApplyVisibility();
    if (choices != null) foreach (object item in choices) {
      string value = item as string;
      if (String.IsNullOrWhiteSpace(value)) continue;
      Button choice = new Button(); Style(choice, value.Length > 26 ? value.Substring(0, 25) + "…" : value);
      choice.ToolTip = value; choice.Focusable = true;
      choice.Click += delegate { SendAnswer(value); };
      options.Children.Add(choice);
    }
    setting = true; text.Text = words; setting = false;
    text.ScrollToHome();
    DateTime now = Now();
    until = now.AddSeconds(seconds);
    keyAfter = now.AddSeconds(KeyGraceSeconds);
    // Keep the plain-text layer visible until the rendered document reports its size.
    cardView.Height = 1;
    if (!LayoutReply()) return;
    if (!Window.IsVisible) Window.Show();
    if (cardView.Source == null) { pageState = PageState.Loading; cardView.Source = cardPage; }
    else if (pageState == PageState.Failed && cardView.CoreWebView2 != null) {
      // After a failed page the browser core can refuse a reload outright. The plain-text layer
      // already shows the reply, so the page simply stays failed until the next reply tries again.
      try { cardView.CoreWebView2.Reload(); pageState = PageState.Loading; }
      catch (InvalidOperationException) { }
      catch (System.Runtime.InteropServices.COMException) { }
    }
    else SendCard();
    Place();
  }

  public void Hide() {
    version++;
    SetRenderState(RenderState.Hidden);
    kept = false;
    Window.Hide();
    DismissPage();
  }

  public void ResumeAfterBrowser() {
    // Explicitly reopening a reply keeps its existing document, selection and unfinished answer.
    kept = true;
    Window.Show(); Place();
  }

  /// Called now and then: the box goes when its time is up and nobody is at it.
  public void Tick(bool hold) {
    if (!Window.IsVisible || hold || kept || sending || answer.Text.Length > 0 || Window.IsMouseOver || Window.IsActive) return;
    if (Now() > until) Hide();
  }

  /// A real key went down after the reply's short grace: leave at once unless the user is
  /// typing into the bubble itself. The speech subtitle is not a reply bubble.
  public void UserKey() {
    if (!Window.IsVisible || renderState == RenderState.Hidden || renderState == RenderState.Speech) return;
    if (KeyboardFocus() || Now() < keyAfter) return;
    Hide();
  }

  public void Place() {
    if (Window.IsVisible && !LayoutReply()) Window.Hide();
  }
}

