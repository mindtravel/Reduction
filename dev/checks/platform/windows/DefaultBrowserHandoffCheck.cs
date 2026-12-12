using System;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Shapes;
using System.Windows.Threading;
using System.Web.Script.Serialization;
using Microsoft.Web.WebView2.Wpf;

// Loads the installed assembly from an isolated directory. The newly opened test page
// reports its own URL and focus. Input targets only the isolated WebView2 and pet window.
class DefaultBrowserHandoffCheck {
    const BindingFlags Internal = BindingFlags.Instance | BindingFlags.NonPublic;
    [StructLayout(LayoutKind.Sequential)] struct Pixel { public int X, Y; }
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hwnd,out uint pid);
    [DllImport("user32.dll")] static extern IntPtr WindowFromPoint(Pixel p);
    [DllImport("user32.dll")] static extern IntPtr GetAncestor(IntPtr hwnd,uint mode);
    [DllImport("user32.dll")] static extern bool ScreenToClient(IntPtr hwnd,ref Pixel p);
    [DllImport("user32.dll")] static extern bool GetCursorPos(out Pixel p);
    [DllImport("user32.dll")] static extern bool SetCursorPos(int x,int y);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr hwnd,uint msg,IntPtr w,IntPtr l);
    static readonly JavaScriptSerializer Json = new JavaScriptSerializer();
    static int status=1;

    static object Field(object obj,string name) { return obj.GetType().GetField(name,Internal).GetValue(obj); }
    static async Task Until(Func<Task<bool>> ready,string reason) {
        for(int i=0;i<160;i++){if(await ready())return;await Task.Delay(75);}
        throw new Exception(reason);
    }
    static string ForegroundBrowser(){
        uint id;
        GetWindowThreadProcessId(GetForegroundWindow(),out id);
        try{
            string p=Process.GetProcessById((int)id).ProcessName.ToLowerInvariant();
            return p=="msedge"||p=="chrome"||p=="firefox"||p=="brave"||p=="opera" ? p : "";
        }catch(ArgumentException){return "";}
    }
    [STAThread] static int Main(string[] args) {
        if(args.Length!=4 || !new Uri(args[1]).IsLoopback || !new Uri(args[2]).IsLoopback || !new Uri(args[3]).IsLoopback) return 2;
        var asm=Assembly.LoadFrom(args[0]);
        var type=asm.GetType("Pet",true);
        var pet=Activator.CreateInstance(type);
        // Exercise the complete production Run/mouse handlers, with screen acquisition disabled
        // before the Dispatcher executes startup, rendering or input.
        var lens=type.GetField("lens",Internal);
        Dispatcher.CurrentDispatcher.Hooks.OperationStarted += delegate { lens.SetValue(pet,null); };
        var signal=new EventWaitHandle(false,EventResetMode.AutoReset);
        type.GetField("PanelAsked",BindingFlags.Static|BindingFlags.NonPublic).SetValue(null,signal);
        bool started=false;
        EventManager.RegisterClassHandler(typeof(Window),FrameworkElement.LoadedEvent,new RoutedEventHandler(async delegate(object sender,RoutedEventArgs ev) {
            var window=Field(pet,"window") as Window;
            if(started || !Object.ReferenceEquals(sender,window))return;
            started=true;
            try {
                if (lens.GetValue(pet)!=null || Field(pet,"desktop")!=null) throw new Exception("Unexpected desktop capture");
                await Verify(pet,window,args[2],args[3]);
                status=0;
            }catch(Exception err){Console.Error.WriteLine(err);}
            finally{ type.GetMethod("QuitFromTray",Internal).Invoke(pet,new object[0]); }
        }));
        type.GetMethod("Run").Invoke(pet,new object[]{new string[]{"--url",args[1],"--global-keys","0","--pet-data",Path.Combine(Path.GetDirectoryName(args[0]),"pet")}});
        return status;
    }
    static async Task Verify(object pet,Window petWindow,string url,string proofUrl) {
        var type=pet.GetType();
        var work=SystemParameters.WorkArea;
        petWindow.Left=work.Left+35;petWindow.Top=work.Top+70;
        type.GetMethod("OpenPanel",Internal).Invoke(pet,null);
        var panel=Field(pet,"panel");var panelType=panel.GetType();
        var host=(Window)Field(panel,"host");var view=(WebView2)Field(panel,"view");
        var box=Field(pet,"box");
        var reply=(Window)box.GetType().GetField("Window").GetValue(box);
        var target=Json.Serialize(url);
        string selector="Array.from(document.querySelectorAll('.msg-row.assistant a')).find(a=>a.href==="+target+")";
        await Until(async()=>view.CoreWebView2!=null && await view.ExecuteScriptAsync("!!("+selector+")")=="true","Fixture history link was not rendered");
        const string draft="unsent default-browser fixture 118";
        string ready=await view.ExecuteScriptAsync("(()=>{let a="+selector+";a.closest('.msg-row').dataset.handoffWitness='same';let t=document.getElementById('textInput');t.value="+Json.Serialize(draft)+";t.dispatchEvent(new Event('input',{bubbles:true}));a.scrollIntoView({block:'center'});return true})()");
        if(ready!="true")throw new Exception("Could not prepare fixture");
        box.GetType().GetMethod("Say").Invoke(box,new object[]{"Receipt-window witness",60d,new string[]{"Continue"}});
        var answer=(System.Windows.Controls.TextBox)Field(box,"answer");
        answer.Text="unfinished narrow reply";
        var hit=await view.ExecuteScriptAsync("(()=>{const a="+selector+";const r=Array.from(a.getClientRects()).find(r=>a.contains(document.elementFromPoint(r.left+r.width/2,r.top+r.height/2)));return r?[r.left+r.width/2,r.top+r.height/2]:null})()");
        var p=Json.Deserialize<double[]>(hit);
        if(p==null)throw new Exception("Fixture anchor not hit-testable");
        foreach(var action in new[]{"mousePressed","mouseReleased"}){
            var input=String.Format(CultureInfo.InvariantCulture,"{{\"type\":\"{0}\",\"x\":{1},\"y\":{2},\"button\":\"left\",\"clickCount\":1}}",action,p[0],p[1]);
            await view.CoreWebView2.CallDevToolsProtocolMethodAsync("Input.dispatchMouseEvent",input);
        }
        await Until(()=>Task.FromResult(!host.IsVisible&&!reply.IsVisible&&petWindow.IsVisible),"External link did not collapse both windows and retain pet");
        bool arrived=false,focus=false; string proc="";
        using(var wc=new WebClient()){wc.Proxy=null;
            for(int i=0;i<100;i++){
                var data=Json.Deserialize<System.Collections.Generic.Dictionary<string,object>>(await wc.DownloadStringTaskAsync(new Uri(proofUrl)));
                arrived=(bool)data["arrived"]; var front=ForegroundBrowser();
                if((bool)data["freshFocusedPage"] && front.Length>0){focus=true;proc=front;break;}
                await Task.Delay(100);
            }
        }
        if(!arrived)throw new Exception("System default browser never reached synthetic HTTP page");
        Console.WriteLine("HANDOFF browserForeground="+(focus?proc:"unverified")+" panelHidden="+(!host.IsVisible)+" replyHidden="+(!reply.IsVisible)+" remainingPet="+petWindow.IsVisible);
        var body=(Ellipse)Field(pet,"body");
        var at=body.PointToScreen(new Point(body.ActualWidth/2,body.ActualHeight/2));
        var screen=new Pixel{X=(int)Math.Round(at.X),Y=(int)Math.Round(at.Y)};
        var handle=new WindowInteropHelper(petWindow).Handle;
        if(GetAncestor(WindowFromPoint(screen),2)!=handle)throw new Exception("Isolated pet body is not the window at the tap location");
        Pixel original;GetCursorPos(out original);
        var client=screen;ScreenToClient(handle,ref client);
        IntPtr xy=new IntPtr(((client.Y&65535)<<16)|(client.X&65535));
        try {
            SetCursorPos(screen.X,screen.Y);
            if(!PostMessage(handle,0x201,new IntPtr(1),xy))throw new Exception("Pet button down failed");
            await Task.Delay(90);
            if(!PostMessage(handle,0x202,IntPtr.Zero,xy))throw new Exception("Pet button up failed");
            await Until(()=>Task.FromResult(host.IsVisible&&reply.IsVisible),"Production pet tap failed to restore panel and reply");
        }finally{
            Pixel now;if(GetCursorPos(out now)&&now.X==screen.X&&now.Y==screen.Y)SetCursorPos(original.X,original.Y);
        }
        var same=await view.ExecuteScriptAsync("(()=>{let a="+selector+";return a?.closest('.msg-row')?.dataset.handoffWitness==='same'&&document.getElementById('textInput').value==="+Json.Serialize(draft)+"})()");
        if(same!="true"||answer.Text!="unfinished narrow reply"||!petWindow.IsVisible||Field(pet,"desktop")!=null)
            throw new Exception("Restore lost fixture DOM or draft");
        Console.WriteLine("RESTORE via=pet-WM_LBUTTONDOWN-UP sameMessageDom=true sameComposerDraft=true sameReplyDraft=true panelVisible=true replyVisible=true remainingPet=true captureDisabled=true");
    }
}
