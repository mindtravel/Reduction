using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Reflection;
using System.Runtime.Serialization;
using System.Globalization;
using System.Web.Script.Serialization;
using System.Collections.Generic;
using System.Diagnostics;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Interop;
using System.Windows.Threading;
using System.Runtime.InteropServices;
using Microsoft.Web.WebView2.Wpf;

class PetReplyCheck {
  static string http = "http://example.test/open?q=one#section";
  static string https = "https://example.test/path?q=two%20words#report";
  static bool useSystemBrowser;
  static FixtureDesktopGuard desktopGuard;
  [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
  [DllImport("user32.dll", EntryPoint="GetWindowLongPtrW")] static extern IntPtr GetWindowLongPtr(IntPtr window, int index);
  const int GWL_EXSTYLE = -20;
  const long WS_EX_TRANSPARENT = 0x20, WS_EX_NOACTIVATE = 0x08000000;

  // Only this test UI thread is hooked. Other applications and user windows are untouched.
  sealed class FixtureDesktopGuard : IDisposable {
    delegate IntPtr HookProc(int code, IntPtr wParam, IntPtr lParam);
    [StructLayout(LayoutKind.Sequential)] struct Bounds { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll", SetLastError=true)] static extern IntPtr SetWindowsHookEx(int kind, HookProc callback, IntPtr module, uint thread);
    [DllImport("user32.dll")] static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr wParam, IntPtr lParam);
    [DllImport("user32.dll", SetLastError=true)] static extern bool UnhookWindowsHookEx(IntPtr hook);
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr window, out Bounds bounds);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int metric);
    readonly HookProc callback;
    readonly List<Window> windows = new List<Window>();
    readonly Dictionary<IntPtr,string> observed = new Dictionary<IntPtr,string>();
    readonly JavaScriptSerializer diagnostic = new JavaScriptSerializer();
    readonly uint process = (uint)System.Diagnostics.Process.GetCurrentProcess().Id;
    IntPtr hook;
    string violation;
    int blocked;
    public FixtureDesktopGuard() {
      callback = delegate(int code, IntPtr wParam, IntPtr lParam) {
        if (code == 5) { blocked++; return new IntPtr(1); } // HCBT_ACTIVATE
        return CallNextHookEx(hook, code, wParam, lParam);
      };
      hook = SetWindowsHookEx(5, callback, IntPtr.Zero, GetCurrentThreadId()); // WH_CBT, thread-local
      if (hook == IntPtr.Zero) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(), "Cannot isolate fixture activation");
    }
    public void Watch(Window window) {
      window.WindowStartupLocation = WindowStartupLocation.Manual;
      window.ShowActivated = false; window.Left = -10000; window.Top = -10000;
      windows.Add(window);
      window.SourceInitialized += delegate { CheckWindow(window,"source-initialized"); };
      window.LocationChanged += delegate { CheckWindow(window,"location-changed"); };
      window.SizeChanged += delegate { CheckWindow(window,"size-changed"); };
      window.IsVisibleChanged += delegate { CheckWindow(window,"visibility-changed"); };
      window.Activated += delegate { violation = "A fixture window activated despite the test-thread veto";CheckWindow(window,"activated"); };
    }
    void CheckWindow(Window window,string eventName) {
      IntPtr handle = new WindowInteropHelper(window).Handle; Bounds bounds=new Bounds();
      bool hasBounds=handle!=IntPtr.Zero && GetWindowRect(handle,out bounds);
      bool nativeVisible=handle!=IntPtr.Zero && IsWindowVisible(handle);
      int left=GetSystemMetrics(76),top=GetSystemMetrics(77);
      int right=left+GetSystemMetrics(78),bottom=top+GetSystemMetrics(79);
      uint foregroundProcess;IntPtr foreground=GetForegroundWindow();
      GetWindowThreadProcessId(foreground,out foregroundProcess);
      bool intersects=hasBounds && bounds.Right>left && bounds.Left<right && bounds.Bottom>top && bounds.Top<bottom;
      string details=diagnostic.Serialize(new {
        kind="fixture-window",eventName=eventName,hwnd=handle.ToInt64(),title=window.Title,
        hasBounds=hasBounds,rect=new {left=bounds.Left,top=bounds.Top,right=bounds.Right,bottom=bounds.Bottom},
        nativeVisible=nativeVisible,wpfVisible=window.IsVisible,
        wpfPlacement=new {left=window.Left,top=window.Top,width=window.Width,height=window.Height},
        virtualBounds=new {left=left,top=top,right=right,bottom=bottom},intersectsDesktop=intersects,
        foregroundHwnd=foreground.ToInt64(),foregroundPid=foregroundProcess,fixturePid=process
      });
      string previous;
      if(eventName!="assert" || !observed.TryGetValue(handle,out previous) || previous!=details) {
        Console.WriteLine("GUARD "+details);observed[handle]=details;
      }
      if (nativeVisible && intersects)
        violation = violation ?? ("A fixture window entered the desktop: "+window.Title+"; event="+eventName+
          "; nativeVisible="+nativeVisible+"; wpfVisible="+window.IsVisible);
    }
    public void AssertSafe() {
      foreach(Window window in windows) CheckWindow(window,"assert");
      uint foregroundProcess;
      GetWindowThreadProcessId(GetForegroundWindow(),out foregroundProcess);
      if(foregroundProcess==process)violation="The fixture process acquired the foreground";
      if(violation!=null)throw new Exception(violation);
    }
    public void Report() { AssertSafe();Console.WriteLine("PASS fixture windows stayed offscreen and never owned foreground; test-thread activation vetoes="+blocked); }
    public void Dispose() {
      IntPtr active=hook;hook=IntPtr.Zero;
      try {
        if(active!=IntPtr.Zero && !UnhookWindowsHookEx(active))
          throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(),"Cannot release fixture activation hook");
      } finally { GC.KeepAlive(callback); }
    }
  }

  static void KeepOffscreen(Window window) {
    if(desktopGuard==null)throw new Exception("Fixture activation guard must be installed before creating windows");
    desktopGuard.Watch(window);
  }

  [STAThread] static int Main(string[] args) {
    if (args.Length == 4) {
      var plain = new Uri(args[2]); var secure = new Uri(args[3]);
      if (!plain.IsLoopback || !secure.IsLoopback || plain.Scheme != "http" || secure.Scheme != "https")
        throw new ArgumentException("System browser checks require dedicated HTTP and HTTPS loopback fixtures");
      http = plain.AbsoluteUri; https = secure.AbsoluteUri; useSystemBrowser = true;
    }
    var app = new Application();
    int result = 1;
    app.Startup += async delegate {
      try {
        if(args.Length==3 && args[2]=="--geometry") VerifyGeometry(Assembly.LoadFrom(args[0]).GetType("ReplyBox",true));
        else if(args.Length==3 && args[2]=="--live-words") VerifyLiveWordsAlone(args[0],args[1]);
        else if(args.Length==3 && args[2]=="--question-cards") await VerifyQuestionCards(args[0],args[1]);
        else if(args.Length==3 && args[2]=="--workspace-folder") await VerifyWorkspaceFolder(args[0],args[1]);
        else await Verify(args[0], args[1]);
        if(desktopGuard!=null)desktopGuard.Report();
        result = 0;
      }
      catch (Exception e) { Console.Error.WriteLine(e); }
      finally { app.Shutdown(); }
    };
    try {
      if(!(args.Length==3 && args[2]=="--geometry"))desktopGuard=new FixtureDesktopGuard();
      app.Run();
    } finally {
      if(desktopGuard!=null) { desktopGuard.Dispose();desktopGuard=null; }
    }
    return result;
  }

  // The isolated service declines the first answer before accepting a retry.
  static async Task VerifyQuestionCards(string binary, string service) {
    if (!new Uri(service).IsLoopback) throw new ArgumentException("A loopback question fixture is required");
    const string wanted = "22222222-2222-4222-8222-222222222222";
    const string link = @"[计划 \[甲\]\\稿\_\*](#card=" + wanted + ")";
    var assembly = Assembly.LoadFrom(binary);
    var rt = assembly.GetType("ReplyBox", true);
    var pt = assembly.GetType("Pet", true);
    var box = Activator.CreateInstance(rt, new object[] {service, Path.Combine(Path.GetTempPath(),"pet-answer-"+Guid.NewGuid().ToString("N"))});
    var pet = Activator.CreateInstance(pt);
    var win = (Window)rt.GetField("Window").GetValue(box);
    KeepOffscreen(win);
    pt.GetField("window", Fields).SetValue(pet,win);
    pt.GetField("api", Fields).SetValue(pet,service.TrimEnd('/'));
    var question = new Dictionary<string,object> {{"project","fixture"},{"order","order-1"},{"version","specific-question-version"}};
    pt.GetField("displayedQuestion", Fields).SetValue(pet,question);
    rt.GetField("SubmitAnswer").SetValue(box, Delegate.CreateDelegate(typeof(Action<string,Action<bool>>),pet,pt.GetMethod("SubmitPetAnswer",Fields)));
    var draft=(TextBox)rt.GetField("answer",Fields).GetValue(box);
    var send=(Button)rt.GetField("send",Fields).GetValue(box);
    Action<bool> say = reference => {
      rt.GetMethod("Say").Invoke(box,new object[]{"问题",120d,new string[0]});
      if(reference) rt.GetMethod("LimitAnswer").Invoke(box,null);
    };
    Action<Button> click = button => button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent,button));
    try {
      say(false);
      if (draft.MaxLength != 0) throw new Exception("Unbound chat acquired a length limit");
      say(true);
      if (draft.MaxLength != 2000) throw new Exception("Missing answer length limit");
      string expected = "前" + link + "后";
      draft.Text = expected;
      click(send);
      await WaitFor(()=>Task.FromResult(Object.Equals(send.Content,"重试")),"A failed answer did not become retryable");
      if(draft.Text!=expected) throw new Exception("Answer failed and lost the linked draft");
      click(send);
      await WaitFor(()=>Task.FromResult(draft.Text.Length==0),"Successful answer did not clear submitted draft");
      rt.GetMethod("Say").Invoke(box,new object[]{expected,120d,null});
      int version=(int)rt.GetField("version",Fields).GetValue(box);
      rt.GetMethod("ReceiveCard",Fields).Invoke(box,new object[]{"fallback:"+version});
      if(rt.GetField("renderState",Fields).GetValue(box).ToString()!="Native" ||
         ((WebView2)rt.GetField("cardView",Fields).GetValue(box)).IsVisible ||
         !((TextBox)rt.GetField("text",Fields).GetValue(box)).IsVisible)
        throw new Exception("A failed render did not fall back to the shared native text layer");
      Console.WriteLine("PASS WPF linked answer, size bound, retry draft and native fallback layer");
    } finally {
      ((WebView2)rt.GetField("cardView",Fields).GetValue(box)).Dispose();win.Close();
    }
  }

  static async Task VerifyWorkspaceFolder(string binary, string service) {
    if (!new Uri(service).IsLoopback) throw new ArgumentException("A loopback workspace fixture is required");
    var assembly = Assembly.LoadFrom(binary);
    var petType = assembly.GetType("Pet", true);
    var panelType = assembly.GetType("Panel", true);
    var replyType = assembly.GetType("ReplyBox", true);
    var profile = Path.Combine(Path.GetDirectoryName(binary), "webview");
    var panel = Activator.CreateInstance(panelType);
    var pet = Activator.CreateInstance(petType);
    var reply = Activator.CreateInstance(replyType, new object[] {service, profile});
    var replyWindow = (Window)replyType.GetField("Window").GetValue(reply);
    KeepOffscreen(replyWindow);
    var petWindow = new Window { Width = 80, Height = 80, ShowInTaskbar = false };
    KeepOffscreen(petWindow);
    var links = Activator.CreateInstance(assembly.GetType("PetBrowserLinks", true), new object[] {
      reply, panel, new Action<Uri>(uri => { throw new Exception("Folder test dispatched a browser link"); })
    });
    petType.GetField("window", Fields).SetValue(pet, petWindow);
    petType.GetField("box", Fields).SetValue(pet, reply);
    petType.GetField("panel", Fields).SetValue(pet, panel);
    petType.GetField("browserLinks", Fields).SetValue(pet, links);
    try {
      petWindow.Show();
      panelType.GetMethod("Build", Fields).Invoke(panel, new object[] {service, profile});
      var window = (Window)panelType.GetField("host", Fields).GetValue(panel);
      var web = (WebView2)panelType.GetField("view", Fields).GetValue(panel);
      KeepOffscreen(window);
      // Exercise the full-panel branch and a real topmost HWND without moving it onto the user's monitor.
      panelType.GetField("full", Fields).SetValue(panel, true);
      window.Topmost = true;
      window.Show();
      const string button = "document.querySelector('.directory-folder-button')";
      await WaitFor(async () => web.CoreWebView2 != null &&
        await web.ExecuteScriptAsync("!!document.querySelector('#tabCards')") == "true", "Card directory did not initialize");
      await web.ExecuteScriptAsync("document.querySelector('#tabCards').click()");
      await WaitFor(async () => await web.ExecuteScriptAsync("!!" + button) == "true", "Bound folder button did not render");
      var hwnd = new WindowInteropHelper(window).Handle;
      var serializer = new JavaScriptSerializer();
      Func<string> state = () => IsWindowVisible(hwnd)
        ? (bool)panelType.GetProperty("Full").GetValue(panel) ? "Full" : "Windowed"
        : "Yielded";
      Action<string> observe = id => Console.WriteLine("FOLDER_TRACE " + serializer.Serialize(new { @event = id, state = state() }));
      if (state() != "Full") throw new Exception("The native full-panel fixture did not become visible");
      await web.ExecuteScriptAsync("document.getElementById('textInput').value = 'unsent folder fixture'; document.body.dataset.folderWitness = 'retained'");
      const string hit = "(()=>{const b=" + button + ";b.scrollIntoView({block:'nearest'});const r=b.getBoundingClientRect();return [r.left+r.width/2,r.top+r.height/2]})()";
      await Click(web, hit);
      await WaitFor(async () => await web.ExecuteScriptAsync(
        "document.querySelector('#toast')?.textContent === 'fixture folder unavailable'") == "true", "HTTP 400 did not show the folder error");
      observe("WF02");
      if (!window.IsVisible || !(bool)panelType.GetProperty("Full").GetValue(panel))
        throw new Exception("Rejected folder request hid the full panel");

      await Click(web, hit);
      await WaitFor(() => Task.FromResult(!window.IsVisible && !IsWindowVisible(hwnd)),
        "Successful folder request left the full panel visible");
      observe("WF01");
      if (!petWindow.IsVisible) throw new Exception("Folder handoff hid the pet used to return");
      petType.GetMethod("TogglePanel", Fields).Invoke(pet, null);
      if (!window.IsVisible || !(bool)panelType.GetProperty("Full").GetValue(panel) ||
          !Object.ReferenceEquals(web, panelType.GetField("view", Fields).GetValue(panel)) ||
          await web.ExecuteScriptAsync("document.getElementById('textInput').value === 'unsent folder fixture' && document.body.dataset.folderWitness === 'retained'") != "true")
        throw new Exception("Returning from the folder did not restore the same panel and page");
      observe("WF03");
      Console.WriteLine("PASS workspace folder HTTP 400 kept panel; HTTP 200 yielded; pet restored the same WebView and DOM");
    } finally {
      panelType.GetMethod("Close").Invoke(panel, null);
      ((WebView2)replyType.GetField("cardView", Fields).GetValue(reply)).Dispose();
      replyWindow.Close();
      petWindow.Close();
    }
  }

  static async Task Verify(string binary, string service) {
    if (!new Uri(service).IsLoopback) throw new ArgumentException("A loopback reply fixture is required");
    var assembly = Assembly.LoadFrom(binary);
    VerifyGlobalKeys(assembly.GetType("GlobalKeyLease", true));
    VerifyVoiceKeys(assembly.GetType("Keys", true));
    VerifyKeyLifecycle(assembly);
    await VerifyPetPoll(assembly);
    var type = assembly.GetType("ReplyBox", true);
    VerifyGeometry(type);
    var profile = Path.Combine(Path.GetTempPath(), "reduction-reply-" + Guid.NewGuid());
    var box = Activator.CreateInstance(type, new object[] {service, profile});
    var view = (WebView2)type.GetField("cardView", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
    var window = (Window)type.GetField("Window").GetValue(box);
    var text = (TextBox)type.GetField("text", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
    KeepOffscreen(window);
    view.NavigationStarting += (s,e) => Console.WriteLine("Navigation {0}, cancelled {1}", e.Uri, e.Cancel);
    view.NavigationCompleted += (s,e) => Console.WriteLine("Navigation completed: {0}", e.WebErrorStatus);
    view.CoreWebView2InitializationCompleted += (s,e) => {
      if (!e.IsSuccess) Console.Error.WriteLine(e.InitializationException);
    };
    if (window.ResizeMode != ResizeMode.NoResize || window.SizeToContent != SizeToContent.Manual)
      throw new Exception("Reply geometry must be explicitly constrained");
    var samples = new[] {
      new[] {"用不了麦克风", "d.body.innerText.trim()==='用不了麦克风'"},
      new[] {"Today's courses\n\n- **Deep Learning**, room 13-303\n- **Advanced Databases**, room 13-310", "d.querySelectorAll('li strong').length===2 && !d.body.innerText.includes('**')"},
      new[] {"<!doctype html><html><body><table><tr><th>Room</th><td>13-310</td></tr></table></body></html>", "d.querySelector('td')?.textContent==='13-310'"}
    };
    try {
      foreach(var sample in samples) {
        type.GetMethod("Say").Invoke(box, new object[] {sample[0], 60d, null});
        bool passed = false;
        for(int i=0; i<160; i++) {
          await Task.Delay(150);
          if(view.CoreWebView2==null || !view.IsVisible) continue;
          string test = "(()=>{const d=document.querySelector('iframe')?.contentDocument;return !!d && (" + sample[1] + ")})()";
          if(await view.ExecuteScriptAsync(test)=="true" && view.ActualHeight>=24) { passed=true; break; }
        }
        if(!passed || text.Text!=sample[0]) throw new Exception("Reply render/source verification failed, page=" + view.Source);
      }
      var receive = type.GetMethod("ReceiveCard", BindingFlags.Instance | BindingFlags.NonPublic);
      int version = (int)type.GetField("version", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
      string opened = null;
      type.GetField("OpenCard").SetValue(box, new Action<string>(name => opened = name));
      var height = view.Height;
      receive.Invoke(box, new object[] {"height:" + (version - 1) + ":250"});
      receive.Invoke(box, new object[] {"card:" + (version - 1) + ":old"});
      if (view.Height != height || opened != null) throw new Exception("Old reply changed the current view");
      receive.Invoke(box, new object[] {"card:" + version + ":current:card"});
      if (opened != "current:card") throw new Exception("Current CARD link was discarded");
      type.GetMethod("Say").Invoke(box, new object[] {"Original source", 60d, new[] {"Continue"}});
      receive.Invoke(box, new object[] {"fallback:" + (version + 1)});
      receive.Invoke(box, new object[] {"height:" + (version + 1) + ":190"});
      var options = (WrapPanel)type.GetField("options", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
      if (view.IsVisible || !text.IsVisible || text.Text != "Original source" || options.Children.Count != 1)
        throw new Exception("Fallback lost source or response options");
      string target = null;
      type.GetField("OpenReply").SetValue(box,new Action<string>(id => target=id));
      var expand = (Button)type.GetField("expand",Fields).GetValue(box);
      type.GetMethod("ShowReply").Invoke(box,new object[]{"摘要 [报告](#card=verified)",60d,null,"saved-id",null,null});
      if (!expand.IsVisible || text.Text != "摘要 [报告](#card=verified)") throw new Exception("pet-reply.md PR01");
      expand.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
      if (target != "saved-id" || window.IsVisible) throw new Exception("pet-reply.md PR02");
      type.GetMethod("Say").Invoke(box,new object[]{"短回复",60d,null});
      if (expand.IsVisible) throw new Exception("pet-reply.md PR05");
      VerifyLiveWords(type,box,view,window,text);
      VerifyKeyDismiss(assembly,service);
      await VerifyThemeAndSize(type,box,view,window,text);
      await VerifyExternal(assembly, box, view, service, profile);
      await VerifyPetWait(assembly);
      Console.WriteLine("PASS themed CARD renders lists/tables; stale replies are ignored and fallback retains source and options");
    } finally { view.Dispose(); window.Close(); }
  }

  const BindingFlags Fields = BindingFlags.Instance | BindingFlags.NonPublic;

  // The same check without a service: live words never ask the page for anything.
  static void VerifyLiveWordsAlone(string binary,string service) {
    var type=Assembly.LoadFrom(binary).GetType("ReplyBox",true);
    var box=Activator.CreateInstance(type,new object[]{service,Path.Combine(Path.GetTempPath(),"reduction-reply-"+Guid.NewGuid())});
    var window=(Window)type.GetField("Window").GetValue(box);
    var view=(WebView2)type.GetField("cardView",Fields).GetValue(box);
    KeepOffscreen(window);
    try { VerifyLiveWords(type,box,view,window,(TextBox)type.GetField("text",Fields).GetValue(box)); }
    finally { view.Dispose(); window.Close(); }
  }

  static Rect ActualBounds(Window window) {
    return new Rect(window.Left, window.Top, window.Width, window.Height);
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

  static long ExtendedStyle(Window window) {
    var handle = new WindowInteropHelper(window).Handle;
    if (handle == IntPtr.Zero) throw new Exception("Native reply window has no handle");
    return GetWindowLongPtr(handle, GWL_EXSTYLE).ToInt64();
  }

  // Words still being heard change several times a second: they move to one bottom subtitle line.
  static void VerifyLiveWords(Type type,object box,WebView2 web,Window window,TextBox text) {
    var hear=type.GetMethod("Hear");var versionField=type.GetField("version",Fields);
    var finalField=type.GetField("speechFinal",Fields);
    Action<string> observe = edge => Console.WriteLine("VOICE " + edge + " " + type.GetField("renderState",Fields).GetValue(box));
    Rect work=new Rect(-14000,-12000,1920,1000), pet=new Rect(-13200,-11600,200,200);
    type.GetField("WorkArea").SetValue(box,new Func<Rect>(()=>work));
    type.GetField("PetBounds").SetValue(box,new Func<Rect>(()=>pet));
    Action<string,Rect,string> requireSubtitle = (edge,bounds,expectedState) => {
      string state=(string)type.GetField("renderState",Fields).GetValue(box).ToString();
      if(state!=expectedState) throw new Exception("pet-reply.md "+edge+": expected state "+expectedState+" got "+state);
      if(Math.Abs(bounds.Bottom-work.Bottom)>0.6)
        throw new Exception("pet-reply.md "+edge+": subtitle bottom must sit on work area bottom, got "+bounds.Bottom+" expected "+work.Bottom);
      if(Math.Abs((bounds.Left+bounds.Width/2)-(work.Left+work.Width/2))>0.6)
        throw new Exception("pet-reply.md "+edge+": subtitle must be horizontally centred, got "+(bounds.Left+bounds.Width/2)+" expected "+(work.Left+work.Width/2));
      if(bounds.Width>work.Width*0.6+0.6)
        throw new Exception("pet-reply.md "+edge+": subtitle exceeded 60% work width: "+bounds.Width+" > "+(work.Width*0.6));
      long ex=ExtendedStyle(window);
      if((ex&(WS_EX_TRANSPARENT|WS_EX_NOACTIVATE))!=(WS_EX_TRANSPARENT|WS_EX_NOACTIVATE))
        throw new Exception("pet-reply.md "+edge+": subtitle must pass clicks through and never activate, ex=0x"+ex.ToString("X"));
      if(!window.AllowsTransparency) throw new Exception("pet-reply.md "+edge+": subtitle window must allow translucent background");
      var card=(Border)window.Content;
      var brush=card.Background as SolidColorBrush;
      if(brush==null||brush.Color.A==0||brush.Color.A==255)
        throw new Exception("pet-reply.md "+edge+": subtitle background must be semi-transparent, alpha="+(brush==null?-1:brush.Color.A));
      if(window.IsActive) throw new Exception("pet-reply.md "+edge+": subtitle took focus");
    };
    IntPtr handle=new WindowInteropHelper(window).Handle;
    hear.Invoke(box,new object[]{"在听…"});
    handle=new WindowInteropHelper(window).Handle;
    observe("VT01");
    if((bool)finalField.GetValue(box))throw new Exception("pet-reply.md VT01: live words must not be final");
    int version=(int)versionField.GetValue(box);
    Rect first=ActualBounds(window);
    requireSubtitle("SB01/VT01",first,"Speech");
    double height=first.Height, centerX=work.Left+work.Width/2, maxWidth=work.Width*0.6;
    if(height<20||height>60) throw new Exception("SB01: subtitle must be one fixed line high, got "+height);
    double width=first.Width;
    foreach(string words in new[]{"我们","我们讨论","我们讨论报销单。下一","我们讨论报销单。下一句","我们讨论报销。"}) {
      hear.Invoke(box,new object[]{words});
      Rect now=ActualBounds(window);
      requireSubtitle("SB02",now,"Speech");
      if(Math.Abs(now.Height-height)>0.01||Math.Abs((now.Left+now.Width/2)-centerX)>0.6)
        throw new Exception("SB02: live words moved the subtitle height or centre at \""+words+"\": "+now);
      width=now.Width;
      if(text.Text!=words||!text.IsVisible||web.IsVisible||(int)versionField.GetValue(box)!=version)
        throw new Exception("Live words: live words must stay plain text in the same reply at \""+words+"\"");
    }
    string longer=String.Join("",System.Linq.Enumerable.Repeat("这一句说得很长很长。",40));
    hear.Invoke(box,new object[]{longer});
    Rect capped=ActualBounds(window);
    requireSubtitle("SB02",capped,"Speech");
    if(Math.Abs(capped.Width-maxWidth)>1)
      throw new Exception("SB02: long words must stop at the 60% work width cap, got "+capped.Width+" expected "+maxWidth);
    if(capped.Width<=width) throw new Exception("SB02: long words did not widen the subtitle");
    if(Math.Abs(capped.Height-height)>0.01) throw new Exception("SB02: long words changed the subtitle height");
    text.UpdateLayout();
    var scroll=FindScrollViewer(text);
    if(scroll==null||scroll.ScrollableWidth<=0||scroll.ScrollableWidth-scroll.HorizontalOffset>1)
      throw new Exception("SB02: overflowing subtitle must scroll to the newest words, scrollable="+(scroll==null?-1:scroll.ScrollableWidth)+" offset="+(scroll==null?-1:scroll.HorizontalOffset));
    Rect newest=text.GetRectFromCharacterIndex(text.Text.Length-1,true);
    if(newest.Left< -1||newest.Right>text.ActualWidth+1)
      throw new Exception("SB02: newest character is outside the visible text area, rect="+newest+" width="+text.ActualWidth);
    hear.Invoke(box,new object[]{"改短了"});
    Rect shorter=ActualBounds(window);
    requireSubtitle("SB02",shorter,"Speech");
    if(shorter.Width>=capped.Width-0.6)
      throw new Exception("SB02: shorter words must shrink the subtitle width, got "+shorter.Width+" capped="+capped.Width);
    observe("VT02");
    if((bool)finalField.GetValue(box))throw new Exception("pet-reply.md VT02: updated live words must not be final");
    var finish=type.GetMethod("FinishSpeech");
    if(finish==null)throw new Exception("pet-reply.md VT03: missing native finalization, Say replaces the transcript");
    finish.Invoke(box,new object[]{"改短了。",60d});
    Action<string> check = edge => {
      Rect now=ActualBounds(window);
      requireSubtitle(edge,now,"Speech");
      if(!text.IsVisible || web.Visibility!=Visibility.Collapsed || text.Text!="改短了。" ||
         (int)versionField.GetValue(box)!=version ||
         !Object.ReferenceEquals(Window.GetWindow(text),window) ||
         new WindowInteropHelper(window).Handle!=handle)
        throw new Exception("pet-reply.md "+edge+": expected original native transcript and bounds, got "+now+" web="+web.Visibility+" text="+text.Text);
      if(!(bool)finalField.GetValue(box))throw new Exception("pet-reply.md "+edge+": speech must be final");
      observe(edge);
    };
    check("VT03");
    var receive=type.GetMethod("ReceiveCard",Fields);
    receive.Invoke(box,new object[]{"height:"+version+":24"});
    receive.Invoke(box,new object[]{"fallback:"+version});
    check("VT04");
    hear.Invoke(box,new object[]{"下一段"});
    Rect next=ActualBounds(window);
    requireSubtitle("VT05",next,"Speech");
    if((int)versionField.GetValue(box)==version || text.Text!="下一段" || Math.Abs(next.Height-height)>0.01)
      throw new Exception("pet-reply.md VT05: next utterance inherited the previous size or version");
    observe("VT05");
    if((bool)finalField.GetValue(box))throw new Exception("pet-reply.md VT05: next utterance must save as live words");
    var showReply=type.GetMethod("ShowReply");
    if(showReply==null) throw new Exception("ReplyBox.ShowReply is missing");
    string reply="普通回复";
    showReply.Invoke(box,new object[]{reply,60d,null,null,null,null});
    Rect placed=ActualBounds(window);
    if(type.GetField("renderState",Fields).GetValue(box).ToString()!="Text" || text.Text!=reply || !text.IsVisible || web.IsVisible)
      throw new Exception("SB04: reply did not return to the plain reply layer");
    long replyEx=ExtendedStyle(window);
    if((replyEx&(WS_EX_TRANSPARENT|WS_EX_NOACTIVATE))!=0)
      throw new Exception("SB04: subtitle styles leaked into the reply bubble, ex=0x"+replyEx.ToString("X"));
    var replyCard=(Border)window.Content;
    var replyBrush=replyCard.Background as SolidColorBrush;
    if(replyBrush==null||replyBrush.Color.A!=255)
      throw new Exception("SB04: reply background must be opaque again");
    if(text.TextWrapping!=TextWrapping.Wrap||!text.AcceptsReturn)
      throw new Exception("SB04: reply text did not restore wrapping");
    if(new WindowInteropHelper(window).Handle!=handle)
      throw new Exception("SB04: reply used a different window handle");
    if(!work.Contains(placed)) throw new Exception("SB04: reply escaped the work area: "+placed);
    Rect margin=pet;margin.Inflate(11.9,11.9);
    if(placed.IntersectsWith(margin)) throw new Exception("SB04: reply overlapped the pet: "+placed+" pet="+pet);
    if(Math.Abs(placed.Bottom-work.Bottom)<1&&Math.Abs((placed.Left+placed.Width/2)-centerX)<1)
      throw new Exception("SB04: reply stayed in the bottom subtitle position: "+placed);
    var finished=type.GetMethod("FinishSpeech");
    finished.Invoke(box,new object[]{"整理结果",0.05});
    Thread.Sleep(120);
    type.GetMethod("Tick").Invoke(box,new object[]{false});
    if(window.IsVisible || type.GetField("renderState",Fields).GetValue(box).ToString()!="Hidden")
      throw new Exception("SB05: subtitle result did not dismiss itself after its few seconds");
    Console.WriteLine("PASS native speech keeps its text control and bounds through finalization");
  }
  static void VerifyKeyDismiss(Assembly assembly,string service) {
    var petType=assembly.GetType("Pet",true);
    var keysType=assembly.GetType("Keys",true);
    var replyType=assembly.GetType("ReplyBox",true);
    var box=Activator.CreateInstance(replyType,new object[]{service,Path.Combine(Path.GetTempPath(),"reduction-reply-key-"+Guid.NewGuid())});
    var window=(Window)replyType.GetField("Window").GetValue(box);
    var text=(TextBox)replyType.GetField("text",Fields).GetValue(box);
    var view=(WebView2)replyType.GetField("cardView",Fields).GetValue(box);
    KeepOffscreen(window);
    try { view.Source=new Uri("about:blank"); } catch { }
    var pet=Activator.CreateInstance(petType);
    petType.GetField("box",Fields).SetValue(pet,box);
    var keys=Activator.CreateInstance(keysType);
    keysType.GetField("Activity",Any).SetValue(keys,Delegate.CreateDelegate(typeof(Action),pet,petType.GetMethod("KeyActivity",Fields)));
    var errors=new List<string>();
    keysType.GetField("Bindings",Any).SetValue(keys,ParseKeys(keysType,DefaultKeys(keysType),errors));
    keysType.GetField("HoldsEnabled",Any).SetValue(keys,true);
    var dispatchMethod=keysType.GetMethod("Dispatch",Any);
    var dispatch=new Func<bool,int,int,bool>(delegate(bool down,int vk,int mods) {
      return (bool)dispatchMethod.Invoke(keys,new object[]{down,vk,mods});
    });
    DateTime clock=new DateTime(2026,1,1,12,0,0);
    bool focus=false;
    replyType.GetField("WorkArea").SetValue(box,new Func<Rect>(delegate { return new Rect(-14000,-12000,1920,1000); }));
    replyType.GetField("PetBounds").SetValue(box,new Func<Rect>(delegate { return new Rect(-13200,-11600,200,200); }));
    replyType.GetField("Now").SetValue(box,new Func<DateTime>(delegate { return clock; }));
    replyType.GetField("KeyboardFocus").SetValue(box,new Func<bool>(delegate { return focus; }));
    string opened=null;
    replyType.GetField("OpenCard").SetValue(box,new Action<string>(delegate(string id) { opened=id; }));
    var stateField=replyType.GetField("renderState",Fields);
    var versionField=replyType.GetField("version",Fields);
    Action<string,string,Action> step=delegate(string edge,string expected,Action action) {
      action();
      string actual=(string)stateField.GetValue(box).ToString();
      if(actual!=expected) throw new Exception("pet-reply.md "+edge+": expected "+expected+" got "+actual);
      Console.WriteLine("DISPLAY "+edge+" "+actual);
    };
    Action<string,double> show=delegate(string words,double seconds) {
      replyType.GetMethod("ShowReply").Invoke(box,new object[]{words,seconds,null,null,null,null});
    };
    Action<string> receive=delegate(string value) {
      replyType.GetMethod("ReceiveCard",Fields).Invoke(box,new object[]{value});
    };
    Action<string> hear=delegate(string words) { replyType.GetMethod("Hear").Invoke(box,new object[]{words}); };
    Action hide=delegate { replyType.GetMethod("Hide").Invoke(box,null); };
    Action<bool> tick=delegate(bool hold) { replyType.GetMethod("Tick").Invoke(box,new object[]{hold}); };
    Action press=delegate {
      dispatch(true,0x41,0); dispatch(false,0x41,0); PumpUi();
    };
    Action advance=delegate { clock=clock.AddSeconds(3); };
    if((string)stateField.GetValue(box).ToString()!="Hidden") throw new Exception("pet-reply.md DS: reply box must start Hidden");
    try {
      step("DS01","Text",delegate { show("first",60d); });
      clock=clock.AddSeconds(1); press();
      if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
        throw new Exception("UD01: a key inside the 2 s grace hid the reply");
      advance();
      foreach(int modifier in new[]{0x10,0x11,0x12,0x5B,0x5C,0xA0,0xA1,0xA2,0xA3,0xA4,0xA5}) {
        dispatch(true,modifier,0); dispatch(false,modifier,0); PumpUi();
        if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
          throw new Exception("UD01: modifier-only key 0x"+modifier.ToString("X")+" hid the reply");
      }
      focus=true; press(); focus=false;
      if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
        throw new Exception("UD03: a key while the bubble had keyboard focus hid it");
      Exception hookError=null;
      var hookThread=new Thread(delegate() {
        try { dispatch(true,0x41,0); dispatch(false,0x41,0); } catch(Exception error) { hookError=error; }
      });
      hookThread.Start();
      if(!hookThread.Join(500)) throw new Exception("UD02: key signal waited for the UI thread");
      if(hookError!=null) throw hookError;
      if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
        throw new Exception("UD02: key hid the reply before the UI thread handled the signal");
      PumpUi();
      if((string)stateField.GetValue(box).ToString()!="Hidden"||window.IsVisible)
        throw new Exception("UD02: key signal did not hide the reply on the UI thread");
      Console.WriteLine("DISPLAY DS08 Hidden");
      if(window.IsVisible||text.Text!="first") throw new Exception("UD02: key dismissal did not hide the reply bubble");
      step("DS01","Text",delegate { show("second",60d); });
      step("DS04","Native",delegate { receive("fallback:"+(int)versionField.GetValue(box)); });
      advance(); focus=true; press(); focus=false;
      if((string)stateField.GetValue(box).ToString()!="Native"||!window.IsVisible)
        throw new Exception("UD03: a key while editing the native bubble hid it");
      step("DS09","Text",delegate { show("third",60d); });
      step("DS05","Text",delegate { show("fourth",60d); });
      step("DS07","Hidden",hide);
      step("DS02","Speech",delegate { hear("在听"); });
      advance(); press();
      if((string)stateField.GetValue(box).ToString()!="Speech"||!window.IsVisible)
        throw new Exception("UD04: a key hid the speech subtitle");
      step("DS18","Speech",delegate { hear("下一段"); });
      step("DS17","Text",delegate { show("reply",60d); });
      step("DS06","Speech",delegate { hear("又在听"); });
      step("DS19","Hidden",hide);
      step("DS01","Text",delegate { show("card",60d); });
      step("DS03","Card",delegate { receive("height:"+(int)versionField.GetValue(box)+":190"); });
      int cardVersion=(int)versionField.GetValue(box);
      receive("card:"+cardVersion+":linked");
      if(opened!="linked"||(string)stateField.GetValue(box).ToString()!="Card"||!window.IsVisible)
        throw new Exception("UD04: clicking a link inside the bubble dismissed it or lost the click");
      advance();
      step("DS16","Hidden",press);
      step("DS01","Text",delegate { show("star1",60d); });
      step("DS03","Card",delegate { receive("height:"+(int)versionField.GetValue(box)+":190"); });
      step("DS13","Text",delegate { show("star2",60d); });
      step("DS04","Native",delegate { receive("fallback:"+(int)versionField.GetValue(box)); });
      step("DS10","Speech",delegate { hear("native speak"); });
      step("DS17","Text",delegate { show("speech done",60d); });
      step("DS03","Card",delegate { receive("height:"+(int)versionField.GetValue(box)+":190"); });
      step("DS14","Speech",delegate { hear("card speak"); });
      step("DS17","Text",delegate { show("after card speech",60d); });
      step("DS03","Card",delegate { receive("height:"+(int)versionField.GetValue(box)+":190"); });
      step("DS15","Hidden",hide);
      step("DS01","Text",delegate { show("native1",60d); });
      step("DS04","Native",delegate { receive("fallback:"+(int)versionField.GetValue(box)); });
      step("DS11","Hidden",hide);
      step("DS01","Text",delegate { show("native2",60d); });
      step("DS04","Native",delegate { receive("fallback:"+(int)versionField.GetValue(box)); });
      advance();
      step("DS12","Hidden",press);

      foreach(int mods in new[]{1,5}) {
        step("DS01","Text",delegate { show("hotkey",60d); });
        advance();
        step("DS08","Hidden",delegate {
          if(!dispatch(true,0x20,mods)) throw new Exception("UD02: voice hotkey was not dispatched through the existing hook path");
          PumpUi();
          if(window.IsVisible) throw new Exception("UD02: voice hotkey after grace did not hide the reply");
          dispatch(false,0x20,mods); PumpUi();
        });
      }
      show("timer",5d);
      clock=clock.AddSeconds(2.5);
      tick(false);
      if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
        throw new Exception("UD05: reply did not stay past the grace without a key; mouse movement is not action");
      clock=clock.AddSeconds(2.4);
      tick(false);
      if((string)stateField.GetValue(box).ToString()!="Text"||!window.IsVisible)
        throw new Exception("UD05: reply disappeared before ReplySeconds elapsed");
      clock=clock.AddSeconds(0.2);
      tick(false);
      if((string)stateField.GetValue(box).ToString()!="Hidden"||window.IsVisible)
        throw new Exception("UD05: reply did not disappear at the unchanged ReplySeconds timer");
      var replySeconds=petType.GetMethod("ReplySeconds",BindingFlags.Static|BindingFlags.NonPublic);
      if((double)replySeconds.Invoke(null,new object[]{"12345678"})!=2d ||
         (double)replySeconds.Invoke(null,new object[]{new string('x',400)})!=20d)
        throw new Exception("UD05: ReplySeconds numbers changed");
      Console.WriteLine("PASS reply bubble leaves on a real key after the 2 s grace; grace, modifiers, focus, link click, speech and silence behave");
    } finally {
      view.Dispose(); window.Close();
    }
  }

  static void VerifyGeometry(Type type) {
    var choose=type.GetMethod("ChooseBounds",BindingFlags.Public|BindingFlags.Static);
    var convert=type.GetMethod("FromPixels",BindingFlags.Public|BindingFlags.Static);
    var areas=new[] {new Rect(0,0,1920,1040),new Rect(-1920,0,1920,1040),
      new Rect(0,-1440,2560,1400),new Rect(-1280,-720,1280,680),
      new Rect(0,0,640,480),new Rect(0,0,900,280),new Rect(0,0,480,640)};
    int cases=0;
    foreach(Rect work in areas) {
      var positions=new[] {new Point(work.Left+8,work.Top+8),new Point(work.Right-208,work.Top+8),
        new Point(work.Left+8,work.Bottom-208),new Point(work.Right-208,work.Bottom-208),
        new Point(work.Left+(work.Width-200)/2,work.Top+(work.Height-200)/2)};
      foreach(Point origin in positions) foreach(double dpi in new[] {1d,1.25d,1.5d,2d}) {
        Rect pet=new Rect(origin.X,origin.Y,200,200);
        var toDevice=new Matrix(dpi,0,0,dpi,0,0);var fromDevice=new Matrix(1/dpi,0,0,1/dpi,0,0);
        Rect pixels=work;pixels.Transform(toDevice);
        Rect actualWork=(Rect)convert.Invoke(null,new object[]{pixels,fromDevice});
        pixels=pet;pixels.Transform(toDevice);
        Rect actualPet=(Rect)convert.Invoke(null,new object[]{pixels,fromDevice});
        var arguments=new object[]{actualPet,actualWork,new Size(400,360),12d};
        Rect result=(Rect)choose.Invoke(null,arguments);
        Rect margin=actualPet;margin.Inflate(11.9,11.9);
        if(result.IsEmpty || !actualWork.Contains(result) || result.IntersectsWith(margin) || result.Width<160 || result.Height<64)
          throw new Exception("RP12: reply outside work area or overlapping pet at DPI "+dpi+": "+result+" / "+actualPet+" / "+actualWork);
        for(int repeat=0;repeat<5;repeat++)
          if((Rect)choose.Invoke(null,arguments)!=result)throw new Exception("RP12: placement oscillated without new geometry");
        var subtitleMethod=type.GetMethod("SubtitleBounds",BindingFlags.Public|BindingFlags.Static);
        if(subtitleMethod!=null) {
          double subtitleWidth=Math.Min(400d,actualWork.Width*0.6);
          Rect subtitle=(Rect)subtitleMethod.Invoke(null,new object[]{actualWork,subtitleWidth,38d});
          if(subtitle.IsEmpty||!actualWork.Contains(subtitle)||Math.Abs(subtitle.Bottom-actualWork.Bottom)>0.01||
             Math.Abs((subtitle.Left+subtitle.Width/2)-(actualWork.Left+actualWork.Width/2))>0.01||
             Math.Abs(subtitle.Width-subtitleWidth)>0.01||Math.Abs(subtitle.Height-38d)>0.01)
            throw new Exception("SB06: subtitle bounds do not sit centred on the bottom at DPI "+dpi+": "+subtitle+" / "+actualWork);
        }
        cases++;
      }
    }
    if(!((Rect)choose.Invoke(null,new object[]{new Rect(0,0,200,200),new Rect(0,0,200,200),new Size(400,360),12d})).IsEmpty)
      throw new Exception("RP12: an impossible work area must not overlap the pet");
    Console.WriteLine("PASS RP12: "+cases+" pure placement cases, four corners, side placement, negative monitors and 96/120/144/192 DPI; no windows moved");
  }

  static Color BrushColor(Brush brush) { return ((SolidColorBrush)brush).Color; }
  static async Task VerifyThemeAndSize(Type type,object box,WebView2 web,Window window,TextBox text) {
    var say=type.GetMethod("Say");var receive=type.GetMethod("ReceiveCard",Fields);
    var apply=type.GetMethod("ApplySkin");var versionField=type.GetField("version",Fields);
    var draft=(TextBox)type.GetField("answer",Fields).GetValue(box);
    var send=(Button)type.GetField("send",Fields).GetValue(box);
    var options=(WrapPanel)type.GetField("options",Fields).GetValue(box);
    var card=(Border)window.Content;
    const string words="Theme reply [card](#card=theme-id)\n\nSecond paragraph.";
    say.Invoke(box,new object[]{words,60d,new[]{"Continue"}});
    if(text.Visibility!=Visibility.Visible || web.Width<298 || window.Width<320 || window.Width>420)
      throw new Exception("RP12: linked reply kept its native placeholder at a readable width");
    await WaitFor(async()=>web.IsVisible && await web.ExecuteScriptAsync(
      "!!document.querySelector('iframe')?.contentDocument?.querySelector('a')")=="true","Themed reply did not render");
    window.UpdateLayout();
    if(web.ActualWidth<298 || window.ActualWidth<320 || window.ActualWidth>420)
      throw new Exception("RP12: actual CARD viewport became a narrow strip");
    await web.ExecuteScriptAsync("(()=>{const f=document.querySelector('iframe'),d=f.contentDocument;window.replyWitness=f;const w=d.createTreeWalker(d.body,NodeFilter.SHOW_TEXT);let n;while(n=w.nextNode()){const i=n.textContent.indexOf('Theme');if(i>=0){const r=d.createRange();r.setStart(n,i);r.setEnd(n,i+5);d.getSelection().removeAllRanges();d.getSelection().addRange(r);break;}}})()");
    draft.Text="unfinished themed answer";draft.Select(3,4);text.Select(0,5);
    int version=(int)versionField.GetValue(box);
    string state=type.GetField("renderState",Fields).GetValue(box).ToString();
    double width=window.Width;
    var colors=new Dictionary<string,object>{{"surface","#F7F1E7"},{"ink","#352A24"},{"border","#BDAE9D"}};
    apply.Invoke(box,new object[]{"handwritten_letter",colors});
    await WaitFor(async()=>await web.ExecuteScriptAsync("document.documentElement.dataset.skin==='handwritten_letter'")=="true","Skin-only message was not applied");
    var expectedSurface=(Color)ColorConverter.ConvertFromString((string)colors["surface"]);
    var expectedInk=(Color)ColorConverter.ConvertFromString((string)colors["ink"]);
    var expectedBorder=(Color)ColorConverter.ConvertFromString((string)colors["border"]);
    foreach(Brush brush in new[]{window.Background,card.Background,text.Background,draft.Background,send.Background})
      if(BrushColor(brush)!=expectedSurface)throw new Exception("RP07: a native surface did not use replyTheme");
    foreach(Brush brush in new[]{text.Foreground,draft.Foreground,send.Foreground})
      if(BrushColor(brush)!=expectedInk)throw new Exception("RP07: native ink did not use replyTheme");
    if(BrushColor(card.BorderBrush)!=expectedBorder || web.DefaultBackgroundColor.R!=expectedSurface.R ||
       web.DefaultBackgroundColor.G!=expectedSurface.G || web.DefaultBackgroundColor.B!=expectedSurface.B)
      throw new Exception("RP07: border or WebView background did not use replyTheme");
    if((int)versionField.GetValue(box)!=version || text.Text!=words || text.SelectionStart!=0 || text.SelectionLength!=5 ||
       draft.Text!="unfinished themed answer" || draft.SelectionStart!=3 || draft.SelectionLength!=4 ||
       type.GetField("renderState",Fields).GetValue(box).ToString()!=state || window.Width!=width)
      throw new Exception("RP07: skin-only update reset reply identity, selection, draft or width");
    if(await web.ExecuteScriptAsync("document.querySelector('iframe')===window.replyWitness && window.replyWitness.contentDocument.getSelection().toString()==='Theme'")!="true")
      throw new Exception("RP07: skin-only update remounted CARD or discarded selection");
    say.Invoke(box,new object[]{words,60d,new[]{"Continue"}});
    version=(int)versionField.GetValue(box);
    receive.Invoke(box,new object[]{"fallback:"+version});
    draft.Text="fallback draft";text.Select(1,3);
    colors=new Dictionary<string,object>{{"surface","#152431"},{"ink","#E9F1F7"},{"border","#53778A"}};
    apply.Invoke(box,new object[]{"black_minimal",colors});
    if(web.IsVisible || !text.IsVisible || (int)versionField.GetValue(box)!=version || text.Text!=words ||
       text.SelectionStart!=1 || text.SelectionLength!=3 || draft.Text!="fallback draft" || options.Children.Count!=1 ||
       type.GetField("renderState",Fields).GetValue(box).ToString()!="Native")
      throw new Exception("RP10: fallback theme update reset source, selection, options or state");
    if(window.Left>-9000 || window.Top>-9000)throw new Exception("Native reply fixture escaped its offscreen position");
    Console.WriteLine("PASS RP07/RP10/RP12: linked CARD stays readable; native surfaces/ink/border follow supplied theme; skin-only preserves version, iframe, selection and answer draft");
  }

  static async Task WaitFor(Func<Task<bool>> predicate, string label) {
    for (int i = 0; i < 100; i++) {
      if(desktopGuard!=null)desktopGuard.AssertSafe();
      if (await predicate()) { if(desktopGuard!=null)desktopGuard.AssertSafe();return; }
      await Task.Delay(80);
    }
    throw new Exception(label);
  }

  // WebView2 dispatches a trusted pointer click. A DOM .click() deliberately cannot open links in replies.
  static async Task Click(WebView2 web, string browserExpression) {
    if(desktopGuard!=null)desktopGuard.AssertSafe();
    string location = await web.ExecuteScriptAsync(browserExpression);
    double[] point = new JavaScriptSerializer().Deserialize<double[]>(location);
    string position = String.Format(CultureInfo.InvariantCulture, "\"x\":{0},\"y\":{1}", point[0], point[1]);
    foreach (var action in new[] {"mousePressed", "mouseReleased"})
      await web.CoreWebView2.CallDevToolsProtocolMethodAsync("Input.dispatchMouseEvent",
        "{\"type\":\"" + action + "\"," + position + ",\"button\":\"left\",\"clickCount\":1}");
  }

  static async Task ConfirmBrowser(string expected) {
    if (!useSystemBrowser) return;
    // The focused default browser reports the address even when it blocks the fixture's untrusted TLS certificate.
    await WaitFor(() => Task.FromResult(BrowserShows(expected)), "The system browser address bar did not show " + expected);
    Console.WriteLine("PASS system browser address: " + expected);
  }

  static bool BrowserShows(string expected) {
    var automation = System.Windows.Automation.AutomationElement.RootElement;
    var browsers = automation.FindAll(System.Windows.Automation.TreeScope.Children, System.Windows.Automation.Condition.TrueCondition);
    foreach (System.Windows.Automation.AutomationElement window in browsers) {
      try {
        string process = System.Diagnostics.Process.GetProcessById(window.Current.ProcessId).ProcessName.ToLowerInvariant();
        if (process != "chrome" && process != "msedge" && process != "firefox" && process != "brave") continue;
        var edits = window.FindAll(System.Windows.Automation.TreeScope.Descendants,
          new System.Windows.Automation.PropertyCondition(System.Windows.Automation.AutomationElement.ControlTypeProperty, System.Windows.Automation.ControlType.Edit));
        foreach (System.Windows.Automation.AutomationElement edit in edits) {
          var id = edit.Current.AutomationId;
          if (edit.Current.ClassName != "OmniboxViewViews" && id != "view_id_omnibox" && id != "urlbar-input" && id != "addressEditBox") continue;
          object p;
          if (!edit.TryGetCurrentPattern(System.Windows.Automation.ValuePattern.Pattern,out p)) continue;
          var value = ((System.Windows.Automation.ValuePattern)p).Current.Value;
          var target = new Uri(expected);
          if (value == target.AbsoluteUri || Uri.UnescapeDataString(value) == Uri.UnescapeDataString(target.AbsoluteUri) ||
              Uri.UnescapeDataString(value) == Uri.UnescapeDataString(target.Authority + target.PathAndQuery + target.Fragment)) return true;
        }
      } catch (System.Windows.Automation.ElementNotAvailableException) { }
      catch (ArgumentException) { }
      catch (InvalidOperationException) { }
    }
    return false;
  }

  static async Task VerifyExternal(Assembly assembly, object box, WebView2 replyView, string service, string profile) {
    var boxType = box.GetType();
    var panelType = assembly.GetType("Panel", true);
    var panel = Activator.CreateInstance(panelType);
    panelType.GetField("Place").SetValue(panel, new Func<double, double, Point>((width,height) => new Point(-10000,-10000)));
    panelType.GetMethod("Build", Fields).Invoke(panel,new object[]{service,profile});
    var panelWindow=(Window)panelType.GetField("host",Fields).GetValue(panel);
    if(panelWindow==null)throw new Exception("Could not build the isolated panel");
    KeepOffscreen(panelWindow);
    var replyWindow = (Window)boxType.GetField("Window").GetValue(box);
    var petType = assembly.GetType("Pet", true);
    var pet = Activator.CreateInstance(petType);
    var petWindow = new Window {Left = -10000, Top = -10000, Width = 80, Height = 80, ShowInTaskbar = false, ShowActivated = false};
    KeepOffscreen(petWindow);
    petWindow.Show();
    petType.GetField("window", Fields).SetValue(pet,petWindow);
    petType.GetField("box", Fields).SetValue(pet,box);
    petType.GetField("panel", Fields).SetValue(pet,panel);
    var dispatched = new List<string>();
    bool fail = false;
    var linksType = assembly.GetType("PetBrowserLinks", true);
    var links = Activator.CreateInstance(linksType, new object[] {box,panel,new Action<Uri>(uri => {
      if (fail) throw new System.ComponentModel.Win32Exception("No default handler");
      if (useSystemBrowser) linksType.GetMethod("Launch").Invoke(null,new object[]{uri});
      dispatched.Add(uri.AbsoluteUri);
    })});
    petType.GetField("browserLinks", Fields).SetValue(pet,links);
    string original = "Original reply [HTTP](" + http + ") and [card](#card=notes)\n\n" + https + "\n\n"+
      "`http://code.invalid`";
    try {
      boxType.GetMethod("Say").Invoke(box, new object[] {original, 60d, new[] {"Continue"}});
      var draft = (TextBox)boxType.GetField("answer", Fields).GetValue(box);
      draft.Text = "unfinished reply";
      await WaitFor(async () => replyView.IsVisible && await replyView.ExecuteScriptAsync(
        "document.querySelector('iframe')?.contentDocument?.querySelectorAll('a').length === 3") == "true", "Reply links failed to render");
      await replyView.ExecuteScriptAsync("document.querySelector('iframe').contentDocument.body.dataset.witness='sameReply'");
      // A wrapped inline link has separate painted line boxes. Its bounding-box center can hit the paragraph instead.
      const string replyHit = "(()=>{const f=document.querySelector('iframe'),a=f.contentDocument.querySelector('a[href^=\"https:\"]'),r=Array.from(a.getClientRects()).find(box=>a.contains(f.contentDocument.elementFromPoint(box.left+box.width/2,box.top+box.height/2))),b=f.getBoundingClientRect();return [b.left+r.left+r.width/2,b.top+r.top+r.height/2]})()";
      await Click(replyView, replyHit);
      await WaitFor(() => Task.FromResult(dispatched.Count == 1 && !replyWindow.IsVisible), "External reply click did not collapse");
      await ConfirmBrowser(https);
      if (dispatched[0] != https || !petWindow.IsVisible || (bool)panelType.GetProperty("Open").GetValue(panel))
        throw new Exception("Incorrect external destination or visible panel");
      petType.GetMethod("TogglePanel", Fields).Invoke(pet,null);
      if (!replyWindow.IsVisible || draft.Text != "unfinished reply" ||
          await replyView.ExecuteScriptAsync("document.querySelector('iframe').contentDocument.body.dataset.witness") != "\"sameReply\"")
        throw new Exception("Pet did not restore the same reply DOM and draft");

      panelType.GetMethod("Show").Invoke(panel, new object[] {service,profile});
      var panelView = (WebView2)panelType.GetField("view", Fields).GetValue(panel);
      await WaitFor(async () => panelView.CoreWebView2 != null && await panelView.ExecuteScriptAsync("!!document.body") == "true", "Panel did not navigate");
      await panelView.ExecuteScriptAsync("(()=>{let a=document.createElement('a');a.id='fixtureExternal';a.href='" + http +
        "';a.target='_blank';a.textContent='Fixture link';a.style='position:fixed;left:30px;top:30px;z-index:2147483647;background:white;color:black;padding:10px';document.body.append(a);window.fixtureConversation='original message';})()");
      const string panelHit = "(()=>{const r=document.getElementById('fixtureExternal').getBoundingClientRect();return [r.left+r.width/2,r.top+r.height/2]})()";
      fail = true;
      await Click(panelView, panelHit);
      await Task.Delay(250);
      if (!replyWindow.IsVisible || !(bool)panelType.GetProperty("Open").GetValue(panel)) throw new Exception("Browser launch failure hid chat");
      fail = false;
      await Click(panelView,panelHit);
      await WaitFor(() => Task.FromResult(dispatched.Count == 2 && !replyWindow.IsVisible && !(bool)panelType.GetProperty("Open").GetValue(panel)),
        "Panel external click did not collapse both windows");
      await ConfirmBrowser(http);
      if (dispatched[1] != http || !petWindow.IsVisible) throw new Exception("HTTP target or pet visibility changed");
      petType.GetMethod("TogglePanel", Fields).Invoke(pet,null);
      if (!replyWindow.IsVisible || !(bool)panelType.GetProperty("Open").GetValue(panel) ||
          await panelView.ExecuteScriptAsync("window.fixtureConversation") != "\"original message\"")
        throw new Exception("Panel lost original conversation on restore");
      foreach (string blocked in new[] {"file:///C:/blocked","mailto:fixture@example.test","javascript:void(0)","relative.txt"})
        linksType.GetMethod("Open").Invoke(links,new object[]{blocked});
      if (dispatched.Count != 2 || !replyWindow.IsVisible) throw new Exception("Unsafe link dispatched");
      boxType.GetMethod("Say").Invoke(box,new object[]{original,60d,null});
      var version = boxType.GetField("version",Fields).GetValue(box);
      boxType.GetMethod("ReceiveCard",Fields).Invoke(box,new object[]{"fallback:"+version});
      if (replyView.IsVisible || !((TextBox)boxType.GetField("text",Fields).GetValue(box)).IsVisible)
        throw new Exception("Fallback did not switch to the shared native text layer");
      Console.WriteLine("PASS trusted HTTP panel and HTTPS reply clicks delivered exact URIs; failure and other schemes kept chat visible; pet restored original windows, DOM and draft");
    } finally { panelType.GetMethod("Close").Invoke(panel,null); petWindow.Close(); }
  }

  // A held key leaves one request waiting; letting go or quitting must end it and leave no waiter.
  static async Task VerifyPetWait(Assembly assembly) {
    var petType = assembly.GetType("Pet", true);
    var pet = Activator.CreateInstance(petType);
    var window = new Window { Left = -10000, Top = -10000, Width = 80, Height = 80, ShowInTaskbar = false, ShowActivated = false };
    KeepOffscreen(window);
    var listener = new TcpListener(IPAddress.Loopback, 0);
    listener.Start();
    var port = ((IPEndPoint)listener.LocalEndpoint).Port;
    var paths = new System.Collections.Concurrent.ConcurrentQueue<string>();
    var ended = new TaskCompletionSource<bool>();
    var fixture = Task.Run(async delegate {
      try {
        using (var first = await listener.AcceptTcpClientAsync()) {
          var stream = first.GetStream();
          paths.Enqueue((await ReadRequest(stream)).Split(' ')[1]);
          var body = Encoding.UTF8.GetBytes("{\"state\":\"listening\",\"line\":\"ignored\",\"lineId\":42,\"kind\":\"say\",\"choices\":[]}");
          var head = Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " +
            body.Length + "\r\nConnection: close\r\n\r\n");
          await stream.WriteAsync(head, 0, head.Length); await stream.WriteAsync(body, 0, body.Length); await stream.FlushAsync();
        }
        using (var second = await listener.AcceptTcpClientAsync()) {
          var stream = second.GetStream();
          paths.Enqueue((await ReadRequest(stream)).Split(' ')[1]);
          // Stay open until the client gives up; only then may this fixture finish.
          var read = stream.ReadAsync(new byte[1], 0, 1);
          ended.TrySetResult(await Task.WhenAny(read, Task.Delay(4000)) == read);
        }
      } catch { ended.TrySetResult(true); }
    });
    var captureType = assembly.GetType("PetCaptureClient", true);
    var capture = Activator.CreateInstance(captureType, new object[] {
      "http://127.0.0.1:" + port, new Action<Action>(a => { }), new Action<string>(m => { })
    });
    captureType.GetField("phase", Fields).SetValue(capture, Enum.Parse(assembly.GetType("PetCapturePhase", true), "Recording"));
    try {
      window.Show();
      petType.GetField("window", Fields).SetValue(pet, window);
      petType.GetField("pet", Fields).SetValue(pet, new Canvas { Visibility = Visibility.Visible });
      petType.GetField("lifetime", Fields).SetValue(pet, Enum.Parse(assembly.GetType("PetLifetime", true), "Running"));
      petType.GetField("capture", Fields).SetValue(pet, capture);
      petType.GetField("api", Fields).SetValue(pet, "http://127.0.0.1:" + port);
      petType.GetField("lineId", Fields).SetValue(pet, 41L);
      petType.GetMethod("StartPetWait", Fields).Invoke(pet, null);
      await WaitFor(() => Task.FromResult(paths.Count >= 1), "The held key did not leave a request waiting");
      if (!paths.ToArray()[0].StartsWith("/pet?after=41")) throw new Exception("The wait did not ask after the last line: " + paths.ToArray()[0]);
      await WaitFor(() => Task.FromResult(paths.Count >= 2), "A non-partial line made the wait ask for the same line again");
      if (paths.ToArray()[1] != "/pet?after=42") throw new Exception("The wait repeated a line it had already been given: " + paths.ToArray()[1]);
      petType.GetMethod("CancelPetWait", Fields).Invoke(pet, null);
      await WaitFor(() => Task.FromResult(ended.Task.IsCompleted), "Releasing the key did not end the waiting request");
      if (!ended.Task.Result) throw new Exception("The waiting request was not aborted");
      if ((bool)petType.GetField("waitingForPet", Fields).GetValue(pet) ||
          petType.GetField("petWait", Fields).GetValue(pet) != null)
        throw new Exception("A cancelled wait left its state or request behind");
      Console.WriteLine("PASS held-key wait asked /pet?after=<last>, advanced past a non-partial line, and cancelling it ended the request without leaving a waiter");
    } finally {
      captureType.GetMethod("Dispose").Invoke(capture, null);
      listener.Stop(); fixture.Wait(5000); window.Close();
    }
  }

  static async Task<string> ReadRequest(Stream stream) {
    var buffer = new byte[1]; var request = new StringBuilder();
    while (buffer[0] != (byte)'\n' || request.Length < 2 ||
           request[request.Length - 2] != '\r' || request[request.Length - 1] != '\n') {
      if (await stream.ReadAsync(buffer, 0, 1) == 0) break;
      request.Append((char)buffer[0]);
      if (request.Length > 4096) break;
    }
    return request.ToString();
  }

  const BindingFlags Any = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
  static void PumpUi() { Dispatcher.CurrentDispatcher.Invoke(new Action(delegate { }), DispatcherPriority.ApplicationIdle); }
  static string DefaultKeys(Type keys) { return (string)keys.GetField("Default").GetRawConstantValue(); }
  static object ParseKeys(Type keys, string text, List<string> wrong) {
    return keys.GetMethod("Parse").Invoke(null, new object[] { text, wrong });
  }

  static void VerifyShiftPurpose(Type keys) {
    var failures = new List<string>();
    long now = 1000;
    bool switchAllowed = true;
    object current = null;
    List<string> held = null, letGo = null, switched = null;
    var dispatchMethod = keys.GetMethod("Dispatch", Any);
    var bindingsField = keys.GetField("Bindings", Any);
    Action<string> reset = delegate(string text) {
      current = Activator.CreateInstance(keys);
      var wrong = new List<string>();
      bindingsField.SetValue(current, ParseKeys(keys, text, wrong));
      if (wrong.Count != 0) throw new Exception("Unexpected parse error: " + string.Join("; ", wrong.ToArray()));
      keys.GetField("HoldsEnabled", Any).SetValue(current, true);
      keys.GetField("Applies", Any).SetValue(current, new Func<string, bool>(delegate(string action) { return true; }));
      held = new List<string>(); letGo = new List<string>(); switched = new List<string>();
      keys.GetField("Held", Any).SetValue(current, new Action<string>(delegate(string action) { held.Add(action); }));
      keys.GetField("Pressed", Any).SetValue(current, new Action<string>(delegate(string action) { }));
      keys.GetField("LetGo", Any).SetValue(current, new Action<string>(delegate(string action) { letGo.Add(action); }));
      keys.GetField("Switched", Any).SetValue(current, new Action<string>(delegate(string action) { switched.Add(action); }));
      keys.GetField("Now", Any).SetValue(current, new Func<long>(delegate { return now; }));
      keys.GetField("ShiftSwitchAllowed", Any).SetValue(current, new Func<bool>(delegate { return switchAllowed; }));
    };
    Func<bool, int, int, bool> dispatch = delegate(bool down, int key, int mods) {
      bool swallowed = (bool)dispatchMethod.Invoke(current, new object[] { down, key, mods });
      PumpUi();
      return swallowed;
    };
    var defaultText = DefaultKeys(keys);
    Func<string, string, string, Action, bool> scenario = delegate(string name, string expectedFinal, string expectedSwitches, Action body) {
      try {
        reset(defaultText); now = 1000; switchAllowed = true;
        body(); PumpUi();
        string final = letGo.Count == 0 ? "<none>" : letGo[letGo.Count - 1];
        string actualSwitches = string.Join(",", switched.ToArray());
        if (final != expectedFinal || actualSwitches != expectedSwitches) {
          failures.Add(name + ": expected final=" + expectedFinal + " switched=[" + expectedSwitches + "] got final=" + final + " switched=[" + actualSwitches + "]");
          return false;
        }
        return true;
      } catch (Exception error) {
        failures.Add(name + ": " + error.Message);
        return false;
      }
    };
    const int Ctrl = 0x11, ShiftKey = 0xA0, RightShift = 0xA1, Space = 0x20;
    scenario("Shift held at Space up", "dictate", "dictate", delegate {
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, Space, 1);
    });
    scenario("Shift up 100 ms before Space up", "dictate", "dictate,talk", delegate {
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, ShiftKey, 0);
      now += 100;
      dispatch(false, Space, 0);
    });
    scenario("Shift up 600 ms before Space up", "talk", "dictate,talk", delegate {
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, ShiftKey, 0);
      now += 600;
      dispatch(false, Space, 0);
    });
    scenario("Ctrl+Shift+Space, Shift up 600 ms before Space up", "talk", "talk", delegate {
      dispatch(true, Space, 1 | 4);
      dispatch(false, ShiftKey, 0);
      now += 600;
      dispatch(false, Space, 0);
    });
    scenario("Ctrl+Shift+Space, Shift up 100 ms before Space up", "dictate", "talk", delegate {
      dispatch(true, Space, 1 | 4);
      dispatch(false, ShiftKey, 0);
      now += 100;
      dispatch(false, Space, 0);
    });
    scenario("Shift up then down again before Space up", "dictate", "dictate,talk,dictate", delegate {
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, ShiftKey, 0);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, Space, 0);
    });
    scenario("Never Shift", "talk", "", delegate {
      dispatch(true, Space, 1);
      dispatch(false, Space, 0);
    });
    scenario("Space up before Shift up", "dictate", "dictate", delegate {
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, Space, 0);
      dispatch(false, ShiftKey, 0);
    });
    scenario("Ctrl released before Shift", "dictate", "dictate", delegate {
      dispatch(true, Space, 1);
      dispatch(false, Ctrl, 0);
      dispatch(true, ShiftKey, 4);
      dispatch(false, Space, 0);
    });
    scenario("Right Shift also switches", "dictate", "dictate", delegate {
      dispatch(true, Space, 1);
      dispatch(true, RightShift, 1 | 4);
      dispatch(false, Space, 0);
    });
    scenario("Pointer mode does not switch", "talk", "", delegate {
      switchAllowed = false;
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, Space, 0);
    });
    scenario("Unrelated talk/dictate bindings ignore Shift", "talk", "", delegate {
      reset("talk = Ctrl+Space\ndictate = Ctrl+Alt+Space\nfull = F11\nclose = Esc\nannotate =\npoint =\n");
      dispatch(true, Space, 1);
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, ShiftKey, 0);
      dispatch(false, Space, 0);
    });
    scenario("Shift stays owned by the application", "dictate", "dictate,talk,dictate", delegate {
      dispatch(true, Space, 1);
      if (dispatch(true, ShiftKey, 1 | 4)) throw new Exception("Shift down was swallowed");
      if (dispatch(false, ShiftKey, 0)) throw new Exception("Shift up was swallowed");
      dispatch(true, ShiftKey, 1 | 4);
      dispatch(false, Space, 0);
    });
    if (failures.Count != 0) throw new Exception("Shift purpose switching failed:\n" + string.Join("\n", failures.ToArray()));
    Console.WriteLine("PASS held voice keys follow the final Shift state with a 250 ms release grace, switch visibly, stay within talk/dictate, and never swallow Shift");
  }

  static void VerifyVoiceKeys(Type keys) {
    var errors = new List<string>();
    var defaultText = DefaultKeys(keys);
    var bindings = (System.Collections.IEnumerable)ParseKeys(keys, defaultText, errors);
    var actionsBySpace = new Dictionary<string, int>();
    foreach (object binding in bindings) {
      var t = binding.GetType();
      if ((int)t.GetField("Key").GetValue(binding) != 32) continue;
      var action = (string)t.GetField("Action").GetValue(binding);
      if ((bool)t.GetField("Hold").GetValue(binding) != true)
        throw new Exception("Unexpected hold mode for " + action);
      actionsBySpace.Add(action, (int)t.GetField("Mods").GetValue(binding));
    }
    if (errors.Count != 0 || actionsBySpace.Count != 2 || actionsBySpace["talk"] != 1 || actionsBySpace["dictate"] != 5)
      throw new Exception("Default must bind only Ctrl+Space and Ctrl+Shift+Space");
    var declared = (System.Collections.IDictionary)keys.GetField("Actions", BindingFlags.Public | BindingFlags.Static).GetValue(null);
    if (declared.Contains("panel") || declared.Contains("quiet"))
      throw new Exception("panel and quiet must not be global key actions");
    var oldErrors = new List<string>();
    var oldConfig = "talk = Ctrl+Space\ndictate = Ctrl+Shift+Space\npanel = Ctrl+Alt+Space\nfull = F11\nclose = Esc\nquiet =\nannotate =\npoint =\n";
    var oldBindings = (System.Collections.IEnumerable)ParseKeys(keys, oldConfig, oldErrors);
    int count = 0; bool oldPanelSpace = false;
    foreach (object binding in oldBindings) {
      var t = binding.GetType();
      string action = (string)t.GetField("Action").GetValue(binding);
      if (action == "panel" || action == "quiet") throw new Exception("Obsolete action became active: " + action);
      if ((int)t.GetField("Key").GetValue(binding) == 32 && (int)t.GetField("Mods").GetValue(binding) == 3) oldPanelSpace = true;
      count++;
    }
    if (oldErrors.Count != 0 || count != 4 || oldPanelSpace)
      throw new Exception("Old panel/quiet lines must be ignored silently without errors");
    Console.WriteLine("PASS default binds only talk and dictate; old panel/quiet config is ignored without errors");

    object test = Activator.CreateInstance(keys);
    var setBindings = new Action<string>(delegate(string text) {
      var wrong = new List<string>();
      keys.GetField("Bindings", Any).SetValue(test, ParseKeys(keys, text, wrong));
      if (wrong.Count != 0) throw new Exception("Unexpected parse error: " + string.Join("; ", wrong.ToArray()));
    });
    int[] counts = new int[3]; string lastHeld = null;
    keys.GetField("Held", Any).SetValue(test, new Action<string>(delegate(string action) { lastHeld = action; Interlocked.Increment(ref counts[0]); }));
    keys.GetField("LetGo", Any).SetValue(test, new Action<string>(delegate(string action) { Interlocked.Increment(ref counts[1]); }));
    keys.GetField("Pressed", Any).SetValue(test, new Action<string>(delegate(string action) { Interlocked.Increment(ref counts[2]); }));
    keys.GetField("HoldsEnabled", Any).SetValue(test, true);
    keys.GetField("Applies", Any).SetValue(test, new Func<string, bool>(delegate(string action) { return true; }));
    var dispatchMethod = keys.GetMethod("Dispatch", Any);
    if (dispatchMethod == null) throw new Exception("Keys must expose a hook-free event path for ordered dispatch");
    var dispatch = new Func<bool, int, int, bool>(delegate(bool down, int key, int mods) {
      return (bool)dispatchMethod.Invoke(test, new object[] { down, key, mods });
    });

    setBindings(defaultText);
    if (dispatch(true, 0x20, 0) || dispatch(false, 0x20, 0)) throw new Exception("Plain Space must pass through");
    PumpUi();
    if (counts[0] != 0 || counts[1] != 0) throw new Exception("Plain Space started an action");

    dispatch(true, 0x20, 0); dispatch(true, 0x11, 1); dispatch(false, 0x11, 0); dispatch(false, 0x20, 0); PumpUi();
    if (counts[0] != 0) throw new Exception("Space before Ctrl must not be taken over");

    setBindings("annotate = Space\n");
    if (dispatch(true, 0x20, 0) || dispatch(false, 0x20, 0)) throw new Exception("Custom binding took bare Space");
    PumpUi();
    if (counts[2] != 0) throw new Exception("Custom binding performed its action on bare Space");

    setBindings(defaultText);
    counts[0] = counts[1] = counts[2] = 0;
    var clock = Stopwatch.StartNew();
    if (!dispatch(true, 0x20, 1)) throw new Exception("Ctrl+Space was not swallowed");
    PumpUi();
    if (counts[0] != 1 || clock.ElapsedMilliseconds >= 300)
      throw new Exception("Matched hold must start immediately without the 350 ms wait");
    if (!dispatch(true, 0x20, 1)) throw new Exception("Auto-repeat was not swallowed");
    PumpUi();
    if (counts[0] != 1) throw new Exception("Auto-repeat restarted the same hold");
    if (!dispatch(false, 0x20, 1)) throw new Exception("Matching release was not swallowed");
    PumpUi();
    if (counts[1] != 1) throw new Exception("Matching release did not finish the hold");
    if (dispatch(false, 0x20, 1)) throw new Exception("Duplicate release was swallowed again");

    counts[0] = counts[1] = counts[2] = 0;
    if (!dispatch(true, 0x20, 1)) throw new Exception("Ctrl+Space was not swallowed");
    PumpUi();
    if (dispatch(false, 0x11, 0)) throw new Exception("Releasing Ctrl must pass through");
    if (!dispatch(true, 0x20, 0)) throw new Exception("Repeat while Ctrl is up was not held as the same action");
    PumpUi();
    if (counts[0] != 1) throw new Exception("Releasing Ctrl restarted or switched the action");
    if (!dispatch(false, 0x20, 0)) throw new Exception("Space release after Ctrl was not swallowed");
    PumpUi();
    if (counts[1] != 1) throw new Exception("Space release after Ctrl did not finish the original action");

    counts[0] = counts[1] = counts[2] = 0; lastHeld = null;
    if (!dispatch(true, 0x20, 5)) throw new Exception("Ctrl+Shift+Space was not swallowed");
    PumpUi();
    if (counts[0] != 1 || lastHeld != "dictate") throw new Exception("Ctrl+Shift+Space did not start dictation once");
    if (!dispatch(false, 0x20, 5)) throw new Exception("Dictation release was not swallowed");
    PumpUi();
    if (counts[1] != 1) throw new Exception("Dictation release did not end the hold");
    if (dispatch(true, 0x20, 3) || dispatch(false, 0x20, 3)) throw new Exception("Removed Ctrl+Alt+Space still taken");
    PumpUi();
    if (counts[0] != 1 || counts[2] != 0) throw new Exception("Ctrl+Alt+Space still started an action");

    counts[0] = counts[1] = counts[2] = 0;
    if (!dispatch(true, 0x7A, 0)) throw new Exception("F11 was not swallowed");
    if (!dispatch(true, 0x7A, 0)) throw new Exception("Held F11 repeat was not swallowed");
    PumpUi();
    if (counts[2] != 1) throw new Exception("F11 press did not fire exactly once");
    dispatch(false, 0x7A, 0); PumpUi();
    if (counts[2] != 1) throw new Exception("F11 release fired again");
    keys.GetField("Applies", Any).SetValue(test, new Func<string, bool>(delegate(string action) { return action != "full"; }));
    counts[2] = 0;
    if (dispatch(true, 0x7A, 0) || dispatch(false, 0x7A, 0)) throw new Exception("Inapplicable key was swallowed");
    PumpUi();
    if (counts[2] != 0) throw new Exception("Inapplicable key fired its action");
    keys.GetField("Applies", Any).SetValue(test, new Func<string, bool>(delegate(string action) { return true; }));

    setBindings(defaultText);
    counts[0] = counts[1] = 0;
    Exception background = null;
    var stall = new Thread(delegate() {
      try { dispatch(true, 0x20, 1); Thread.Sleep(30); dispatch(false, 0x20, 1); } catch (Exception error) { background = error; }
    });
    stall.Start(); Thread.Sleep(160); stall.Join(2000); if (background != null) throw background;
    PumpUi(); PumpUi();
    if (counts[0] != 0 || counts[1] != 0)
      throw new Exception("A press already released during a UI stall must be discarded, not started late");
    counts[0] = counts[1] = 0;
    if (!dispatch(true, 0x20, 1)) throw new Exception("Ctrl+Space was not swallowed before stall test");
    PumpUi();
    if (counts[0] != 1) throw new Exception("Ctrl+Space did not start before release stall");
    background = null;
    stall = new Thread(delegate() {
      try { Thread.Sleep(10); dispatch(false, 0x20, 1); } catch (Exception error) { background = error; }
    });
    stall.Start(); Thread.Sleep(120); stall.Join(2000); if (background != null) throw background;
    PumpUi();
    if (counts[1] != 1) throw new Exception("A release during a UI stall was lost after the hold had started");

    int installs = 0, uninstalls = 0, installThread = 0;
    int uiThread = Thread.CurrentThread.ManagedThreadId;
    keys.GetField("Install", Any).SetValue(test, new Func<IntPtr>(delegate {
      Interlocked.Increment(ref installs); installThread = Thread.CurrentThread.ManagedThreadId; return (IntPtr)1;
    }));
    keys.GetField("Uninstall", Any).SetValue(test, new Action<IntPtr>(delegate(IntPtr hook) { Interlocked.Increment(ref uninstalls); }));
    if (!(bool)keys.GetMethod("Start").Invoke(test, null)) throw new Exception("Listener did not start");
    if (installs != 1 || installThread == uiThread)
      throw new Exception("Listener must register once on its own message-loop thread");
    if (!(bool)keys.GetMethod("Start").Invoke(test, null) || installs != 1)
      throw new Exception("Starting an active listener registered it twice");
    keys.GetMethod("Stop").Invoke(test, null);
    if (uninstalls != 1) throw new Exception("Stopping the listener did not unregister it");
    if (!(bool)keys.GetMethod("Start").Invoke(test, null) || installs != 2)
      throw new Exception("Recovery after cleanup did not register a fresh listener once");
    keys.GetMethod("Stop").Invoke(test, null);
    if (uninstalls != 2) throw new Exception("Second cleanup did not unregister the listener");
    Console.WriteLine("PASS exact matching, immediate dispatch, ordered UI-stall handling and one-time listener registration/cleanup");
    VerifyShiftPurpose(keys);
  }

  static void VerifyKeyLifecycle(Assembly assembly) {
    var petType = assembly.GetType("Pet", true);
    var keysType = assembly.GetType("Keys", true);
    var leaseType = assembly.GetType("GlobalKeyLease", true);
    var pet = Activator.CreateInstance(petType);
    var keys = Activator.CreateInstance(keysType);
    int installs = 0, uninstalls = 0;
    keysType.GetField("Install", Any).SetValue(keys, new Func<IntPtr>(delegate { Interlocked.Increment(ref installs); return (IntPtr)1; }));
    keysType.GetField("Uninstall", Any).SetValue(keys, new Action<IntPtr>(delegate(IntPtr hook) { Interlocked.Increment(ref uninstalls); }));
    var errors = new List<string>();
    keysType.GetField("Bindings", Any).SetValue(keys, ParseKeys(keysType, DefaultKeys(keysType), errors));
    string leaseName = "Local\\ReductionKeyLifecycle-" + Guid.NewGuid();
    object lease = Activator.CreateInstance(leaseType, new object[] { leaseName });
    petType.GetField("keys", Fields).SetValue(pet, keys);
    petType.GetField("globalKeys", Fields).SetValue(pet, lease);
    petType.GetField("lifetime", Fields).SetValue(pet, Enum.Parse(assembly.GetType("PetLifetime", true), "Running"));
    petType.GetField("hiddenToTray", Fields).SetValue(pet, false);
    petType.GetField("pet", Fields).SetValue(pet, new Canvas { Visibility = Visibility.Visible });
    petType.GetField("capture", Fields).SetValue(pet, null);
    var register = petType.GetMethod("RegisterGlobalKeys", Fields);
    var unregister = petType.GetMethod("UnregisterGlobalKeys", Fields);
    if (register == null || unregister == null)
      throw new Exception("Pet must register and unregister global keys at lifecycle boundaries, not on /pet replies");
    register.Invoke(pet, new object[] { "startup" });
    if (installs != 1) throw new Exception("Startup did not register the listener once");
    register.Invoke(pet, new object[] { "restore" });
    if (installs != 1) throw new Exception("Restore while already registered registered the listener again");
    unregister.Invoke(pet, new object[] { "hide" });
    if (uninstalls != 1) throw new Exception("Hiding did not unregister the listener");
    using (var competitor = (IDisposable)Activator.CreateInstance(leaseType, new object[] { leaseName })) {
      if (!(bool)leaseType.GetMethod("Acquire").Invoke(competitor, null))
        throw new Exception("Hiding did not release the global key lease");
    }
    register.Invoke(pet, new object[] { "restore" });
    if (installs != 2) throw new Exception("Restoring after cleanup did not register a fresh listener once");
    var captureType = assembly.GetType("PetCaptureClient", true);
    var capture = Activator.CreateInstance(captureType, new object[] { "http://127.0.0.1:1", new Action<Action>(delegate(Action a) { a(); }), new Action<string>(delegate(string m) { }) });
    captureType.GetField("phase", Fields).SetValue(capture, Enum.Parse(assembly.GetType("PetCapturePhase", true), "Recording"));
    petType.GetField("capture", Fields).SetValue(pet, capture);
    petType.GetMethod("Heard", Fields).Invoke(pet, new object[] { null });
    if (installs != 2 || uninstalls != 1 ||
        captureType.GetField("phase", Fields).GetValue(capture).ToString() != "Recording")
      throw new Exception("An ordinary /pet reply changed the listener or recording state");
    petType.GetField("capture", Fields).SetValue(pet, null);
    captureType.GetMethod("Dispose").Invoke(capture, null);
    unregister.Invoke(pet, new object[] { "quit" });
    if (uninstalls != 2) throw new Exception("Quitting did not unregister the listener");
    Console.WriteLine("PASS listener registration follows startup/hide/restore/quit, re-registers once after cleanup, and ignores ordinary /pet replies");
  }

  static async Task VerifyPetPoll(Assembly assembly) {
    var petType = assembly.GetType("Pet", true);
    var pet = Activator.CreateInstance(petType);
    var window = new Window { Left = -10000, Top = -10000, Width = 80, Height = 80, ShowInTaskbar = false, ShowActivated = false };
    KeepOffscreen(window);
    var listener = new TcpListener(IPAddress.Loopback, 0);
    listener.Start();
    int port = ((IPEndPoint)listener.LocalEndpoint).Port;
    int requests = 0;
    TcpClient first = null, second = null;
    string firstPath = null, secondPath = null;
    var firstArrived = new TaskCompletionSource<bool>();
    var secondArrived = new TaskCompletionSource<bool>();
    var server = Task.Run(async delegate {
      try {
        first = await listener.AcceptTcpClientAsync();
        firstPath = (await ReadRequest(first.GetStream())).Split(' ')[1];
        Interlocked.Increment(ref requests); firstArrived.TrySetResult(true);
        second = await listener.AcceptTcpClientAsync();
        secondPath = (await ReadRequest(second.GetStream())).Split(' ')[1];
        Interlocked.Increment(ref requests); secondArrived.TrySetResult(true);
      } catch { firstArrived.TrySetResult(true); secondArrived.TrySetResult(true); }
    });
    try {
      petType.GetField("window", Fields).SetValue(pet, window);
      petType.GetField("pet", Fields).SetValue(pet, new Canvas { Visibility = Visibility.Visible });
      petType.GetField("lifetime", Fields).SetValue(pet, Enum.Parse(assembly.GetType("PetLifetime", true), "Running"));
      petType.GetField("api", Fields).SetValue(pet, "http://127.0.0.1:" + port);
      petType.GetField("lineId", Fields).SetValue(pet, 1L);
      petType.GetField("state", Fields).SetValue(pet, "idle");
      petType.GetField("hiddenToTray", Fields).SetValue(pet, false);
      petType.GetField("capture", Fields).SetValue(pet, null);
      petType.GetField("browserLinks", Fields).SetValue(pet, FormatterServices.GetUninitializedObject(assembly.GetType("PetBrowserLinks", true)));
      var poll = petType.GetMethod("PollPet", Fields);
      if (poll == null) throw new Exception("Pet must keep one explicit /pet query path");
      poll.Invoke(pet, null);
      await WaitFor(() => Task.FromResult(firstArrived.Task.IsCompleted), "First /pet query did not arrive");
      poll.Invoke(pet, null);
      await Task.Delay(200);
      if (requests != 1) throw new Exception("A second /pet query was left in flight");
      if (firstPath != "/pet") throw new Exception("Ordinary poll asked the wrong path: " + firstPath);
      petType.GetMethod("CancelPetWait", Fields).Invoke(pet, null);
      await Task.Delay(150);
      if (!Object.Equals(petType.GetField("state", Fields).GetValue(pet), "idle"))
        throw new Exception("A cancelled /pet reply overwrote the state");
      poll.Invoke(pet, null);
      await WaitFor(() => Task.FromResult(secondArrived.Task.IsCompleted), "Query after cancelling the old one did not arrive");
      if (secondPath != "/pet") throw new Exception("New poll asked the wrong path: " + secondPath);
      var secondStream = second.GetStream();
      var good = Encoding.UTF8.GetBytes("{\"state\":\"idle\",\"lineId\":5,\"line\":\"\",\"kind\":\"say\"}");
      var goodHead = Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + good.Length + "\r\nConnection: close\r\n\r\n");
      await secondStream.WriteAsync(goodHead, 0, goodHead.Length); await secondStream.WriteAsync(good, 0, good.Length); await secondStream.FlushAsync();
      await WaitFor(() => Task.FromResult(Convert.ToInt64(petType.GetField("lineId", Fields).GetValue(pet)) == 5), "New /pet reply did not update state");
      try {
        var firstStream = first.GetStream();
        var bad = Encoding.ASCII.GetBytes("HTTP/1.1 500 Failed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        await firstStream.WriteAsync(bad, 0, bad.Length); await firstStream.FlushAsync();
      } catch { }
      await Task.Delay(150);
      if (!Object.Equals(petType.GetField("state", Fields).GetValue(pet), "idle") ||
          Convert.ToInt64(petType.GetField("lineId", Fields).GetValue(pet)) != 5)
        throw new Exception("A stale /pet reply overwrote the newer state");
      petType.GetMethod("CancelPetWait", Fields).Invoke(pet, null);
      Console.WriteLine("PASS only one /pet query stays in flight and a stale reply cannot overwrite the newer state");
    } finally {
      try { if (first != null) first.Close(); } catch { }
      try { if (second != null) second.Close(); } catch { }
      listener.Stop(); server.Wait(2000);
    }
  }

  static void VerifyGlobalKeys(Type type) {
    string name = @"Local\ReductionPetKeyFixture-" + Guid.NewGuid();
    using (var first = (IDisposable)Activator.CreateInstance(type, new object[] {name})) {
      var acquire = type.GetMethod("Acquire");
      if (!(bool)acquire.Invoke(first, null)) throw new Exception("Primary lease refused");
      Func<bool> compete = () => {
        bool acquired = false;
        var thread = new Thread(delegate() {
          using (var other = (IDisposable)Activator.CreateInstance(type, new object[] {name}))
            acquired = (bool)acquire.Invoke(other, null);
        });
        thread.Start();
        if (!thread.Join(3000)) throw new Exception("Secondary lease blocked");
        return acquired;
      };
      if (compete()) throw new Exception("Two instances acquired the global keys");
      type.GetMethod("Release").Invoke(first, null);
      if (!compete()) throw new Exception("Global keys were not released");
    }
    Console.WriteLine("PASS exclusive global hotkey lease and handoff");
  }
}
