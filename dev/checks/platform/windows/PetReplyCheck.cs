using System;
using System.IO;
using System.Reflection;
using System.Globalization;
using System.Web.Script.Serialization;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Web.WebView2.Wpf;

class PetReplyCheck {
  static string http = "http://example.test/open?q=one#section";
  static string https = "https://example.test/path?q=two%20words#report";
  static bool useSystemBrowser;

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
        if(args.Length==3 && args[2]=="--question-cards") await VerifyQuestionCards(args[0],args[1]);
        else await Verify(args[0], args[1]);
        result = 0;
      }
      catch (Exception e) { Console.Error.WriteLine(e); }
      finally { app.Shutdown(); }
    };
    app.Run();
    return result;
  }

  // The isolated service supplies two same-name cards and declines the first answer before accepting a retry.
  static async Task VerifyQuestionCards(string binary, string service) {
    if (!new Uri(service).IsLoopback) throw new ArgumentException("A loopback question fixture is required");
    const string title = @"计划 [甲]\稿_*";
    const string wanted = "22222222-2222-4222-8222-222222222222";
    const string link = @"[计划 \[甲\]\\稿\_\*](#card=" + wanted + ")";
    var assembly = Assembly.LoadFrom(binary);
    var rt = assembly.GetType("ReplyBox", true);
    var pt = assembly.GetType("Pet", true);
    var box = Activator.CreateInstance(rt, new object[] {service, Path.Combine(Path.GetTempPath(),"pet-answer-"+Guid.NewGuid().ToString("N"))});
    var pet = Activator.CreateInstance(pt);
    var win = (Window)rt.GetField("Window").GetValue(box);
    win.ShowActivated = false; win.Left = -10000; win.Top = -10000;
    pt.GetField("window", Fields).SetValue(pet,win);
    pt.GetField("api", Fields).SetValue(pet,service.TrimEnd('/'));
    var question = new Dictionary<string,object> {{"project","fixture"},{"order","order-1"},{"version","specific-question-version"}};
    pt.GetField("displayedQuestion", Fields).SetValue(pet,question);
    var load = (Action<Action<string>>)Delegate.CreateDelegate(typeof(Action<Action<string>>),pet,pt.GetMethod("ReadAnswerCardIndex",Fields));
    rt.GetField("ReadAnswerCardIndex").SetValue(box,load);
    rt.GetField("SubmitAnswer").SetValue(box, Delegate.CreateDelegate(typeof(Action<string,Action<bool>>),pet,pt.GetMethod("SubmitPetAnswer",Fields)));
    var draft=(TextBox)rt.GetField("answer",Fields).GetValue(box);
    var cite=(Button)rt.GetField("cite",Fields).GetValue(box);
    var send=(Button)rt.GetField("send",Fields).GetValue(box);
    Action<bool> say = reference => {
      rt.GetMethod("Say").Invoke(box,new object[]{"问题",120d,new string[0]});
      if(reference) rt.GetMethod("EnableAnswerCardReferences").Invoke(box,null);
    };
    Action<Button> click = button => button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent,button));
    Func<StackPanel> picker = () => {
      var popup=(System.Windows.Controls.Primitives.Popup)rt.GetField("cardPicker",Fields).GetValue(box);
      if(popup==null || !popup.IsOpen) throw new Exception("Card picker did not open");
      return (StackPanel)((Border)popup.Child).Child;
    };
    Func<Task<StackPanel>> select = async () => {
      click(cite);var panel=picker();var list=(ListBox)panel.Children[1];
      await WaitFor(()=>Task.FromResult(list.Items.Count==2),"Question did not load the isolated card index");
      var first=(ListBoxItem)list.Items[0];var second=(ListBoxItem)list.Items[1];
      if(Object.Equals(first.Content,second.Content)) throw new Exception("Duplicate card names cannot be distinguished");
      ((TextBox)panel.Children[0]).Text = wanted;
      if(list.Items.Count!=1)throw new Exception("Search did not resolve the chosen card ID");
      list.SelectedIndex=0;click((Button)panel.Children[3]);return panel;
    };
    try {
      say(false);
      if(cite.Visibility!=Visibility.Collapsed || draft.MaxLength!=0) throw new Exception("Unbound chat acquired question controls");
      say(true);
      draft.Text="前替换后";draft.Select(1,2);
      await select();
      string expected="前"+link+"后";
      if(draft.Text!=expected || draft.CaretIndex!=1+link.Length || draft.SelectionLength!=0 || draft.MaxLength!=2000)
        throw new Exception("Card insertion lost the selection, escaped title or stable destination");
      click(send);
      await WaitFor(()=>Task.FromResult(Object.Equals(send.Content,"重试")),"A failed answer did not become retryable");
      if(draft.Text!=expected) throw new Exception("Answer failed and lost the linked draft");
      click(send);
      await WaitFor(()=>Task.FromResult(draft.Text.Length==0),"Successful answer did not clear submitted draft");
      say(true);draft.Text=new string('x',1998);draft.Select(100,0);var over=await select();
      if(draft.Text.Length!=1998 || !((TextBlock)over.Children[2]).Text.Contains("2000"))
        throw new Exception("An oversized citation changed the answer draft");
      Action<string> delayed=null;rt.GetField("ReadAnswerCardIndex").SetValue(box,new Action<Action<string>>(callback=>delayed=callback));
      say(true);draft.Text="上一问题";click(cite);var previous=picker();
      say(true);draft.Text="下一问题";delayed("[]");
      if(draft.Text!="下一问题" || ((ListBox)previous.Children[1]).Items.Count!=0)
        throw new Exception("An old card-index response changed a new question");
      string opened=null;rt.GetField("OpenCard").SetValue(box,new Action<string>(id=>opened=id));
      rt.GetMethod("Say").Invoke(box,new object[]{expected,120d,null});
      int version=(int)rt.GetField("version",Fields).GetValue(box);
      rt.GetMethod("ReceiveCard",Fields).Invoke(box,new object[]{"fallback:"+version});
      var preview=(RichTextBox)rt.GetField("preview",Fields).GetValue(box);
      var paragraph=(System.Windows.Documents.Paragraph)preview.Document.Blocks.FirstBlock;
      foreach(var inline in paragraph.Inlines) if(inline is System.Windows.Documents.Hyperlink) {
        var anchor=(System.Windows.Documents.Hyperlink)inline;
        if(new System.Windows.Documents.TextRange(anchor.ContentStart,anchor.ContentEnd).Text!=title) throw new Exception("Fallback link label changed");
        anchor.RaiseEvent(new RoutedEventArgs(System.Windows.Documents.Hyperlink.ClickEvent,anchor));
      }
      if(opened!=wanted)throw new Exception("Fallback did not open the cited stable ID");
      Console.WriteLine("PASS WPF question-card citation, duplicates, selection, size bound, retry draft, stale response and fallback destination");
    } finally {
      ((WebView2)rt.GetField("cardView",Fields).GetValue(box)).Dispose();win.Close();
    }
  }

  static async Task Verify(string binary, string service) {
    var assembly = Assembly.LoadFrom(binary);
    VerifyGlobalKeys(assembly.GetType("GlobalKeyLease", true));
    var type = assembly.GetType("ReplyBox", true);
    var profile = Path.Combine(Path.GetTempPath(), "reduction-reply-" + Guid.NewGuid());
    var box = Activator.CreateInstance(type, new object[] {service, profile});
    var view = (WebView2)type.GetField("cardView", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
    var window = (Window)type.GetField("Window").GetValue(box);
    var text = (TextBox)type.GetField("text", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(box);
    window.Left = -10000; window.Top = -10000;
    view.NavigationStarting += (s,e) => Console.WriteLine("Navigation {0}, cancelled {1}", e.Uri, e.Cancel);
    view.NavigationCompleted += (s,e) => Console.WriteLine("Navigation completed: {0}", e.WebErrorStatus);
    view.CoreWebView2InitializationCompleted += (s,e) => {
      if (!e.IsSuccess) Console.Error.WriteLine(e.InitializationException);
    };
    if (window.ResizeMode != ResizeMode.NoResize || window.Background != System.Windows.Media.Brushes.Black) throw new Exception("Reply chrome is visible");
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
      await VerifyExternal(assembly, box, view, service, profile);
      Console.WriteLine("PASS black CARD renders lists/tables; stale replies are ignored and fallback retains source and options");
    } finally { view.Dispose(); window.Close(); }
  }

  const BindingFlags Fields = BindingFlags.Instance | BindingFlags.NonPublic;
  static async Task WaitFor(Func<Task<bool>> predicate, string label) {
    for (int i = 0; i < 100; i++) { if (await predicate()) return; await Task.Delay(80); }
    throw new Exception(label);
  }

  // WebView2 dispatches a trusted pointer click. A DOM .click() deliberately cannot open links in replies.
  static async Task Click(WebView2 web, string browserExpression) {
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
    var replyWindow = (Window)boxType.GetField("Window").GetValue(box);
    var petType = assembly.GetType("Pet", true);
    var pet = Activator.CreateInstance(petType);
    var petWindow = new Window {Left = -10000, Top = -10000, Width = 80, Height = 80, ShowInTaskbar = false, ShowActivated = false};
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
    string openedCard = null;
    boxType.GetField("OpenCard").SetValue(box,new Action<string>(name => openedCard = name));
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
      var count = dispatched.Count;
      boxType.GetMethod("Say").Invoke(box,new object[]{original,60d,null});
      var version = boxType.GetField("version",Fields).GetValue(box);
      boxType.GetMethod("ReceiveCard",Fields).Invoke(box,new object[]{"fallback:"+version});
      var preview = (RichTextBox)boxType.GetField("preview",Fields).GetValue(box);
      var para = (System.Windows.Documents.Paragraph)preview.Document.Blocks.FirstBlock;
      var fallbackLinks = new List<System.Windows.Documents.Hyperlink>();
      foreach (var inline in para.Inlines) if (inline is System.Windows.Documents.Hyperlink) fallbackLinks.Add((System.Windows.Documents.Hyperlink)inline);
      if (fallbackLinks.Count != 3 || !preview.IsVisible) throw new Exception("Fallback did not retain URLs");
      fallbackLinks[1].RaiseEvent(new RoutedEventArgs(System.Windows.Documents.Hyperlink.ClickEvent,fallbackLinks[1]));
      if (openedCard != "notes" || !replyWindow.IsVisible || dispatched.Count != count) throw new Exception("Fallback CARD link escaped the application");
      if (!useSystemBrowser) {
        fallbackLinks[0].RaiseEvent(new RoutedEventArgs(System.Windows.Documents.Hyperlink.ClickEvent,fallbackLinks[0]));
        if (dispatched.Count != count+1 || dispatched[count] != http || replyWindow.IsVisible) throw new Exception("Fallback HTTP link did not hand off");
      }
      Console.WriteLine("PASS trusted HTTP panel and HTTPS reply clicks delivered exact URIs; failure and other schemes kept chat visible; pet restored original windows, DOM and draft");
    } finally { panelType.GetMethod("Close").Invoke(panel,null); petWindow.Close(); }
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
