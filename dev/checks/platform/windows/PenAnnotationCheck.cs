using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Ink;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Drawing = System.Drawing;

class PenAnnotationCheck {
  static void Check(bool condition,string message){if(!condition)throw new Exception(message);}
  sealed class Sound : IPenAudio {
    public int starts,stops;
    public void Begin(Action<string> status){starts++;status("正在录音");}
    public Task<byte[]> Stop(bool keepAudio){stops++;return Task.FromResult(keepAudio?new byte[]{1,2,3}:null);}
  }
  static BitmapSource Example() {
    var visual=new DrawingVisual();
    using(var dc=visual.RenderOpen()) {
      dc.DrawRectangle(Brushes.White,null,new Rect(0,0,500,220));
      dc.DrawRectangle(Brushes.LemonChiffon,null,new Rect(77,56,98,104));
      dc.DrawRectangle(Brushes.Aqua,null,new Rect(333,56,98,104));
      foreach(var mark in new[]{new {value="7",x=98.0},new {value="3",x=354.0}})
        dc.DrawText(new FormattedText(mark.value,CultureInfo.InvariantCulture,FlowDirection.LeftToRight,
          new Typeface("Arial"),76,Brushes.Black),new Point(mark.x,53));
    }
    var image=new RenderTargetBitmap(500,220,96,96,PixelFormats.Pbgra32);image.Render(visual);image.Freeze();return image;
  }
  static IEnumerable<T> Visuals<T>(DependencyObject root) where T:DependencyObject {
    if(root is T)yield return (T)root;
    for(int i=0;i<VisualTreeHelper.GetChildrenCount(root);i++)
      foreach(var child in Visuals<T>(VisualTreeHelper.GetChild(root,i)))yield return child;
  }
  static Window WindowNamed(string name){return Application.Current.Windows.Cast<Window>().FirstOrDefault(x=>x.Title==name&&x.IsVisible);}
  static Button Button(Window w,string name){return Visuals<Button>(w).Single(b=>AutomationProperties.GetName(b)==name);}
  static void Click(Button b){Check(b.IsEnabled&&b.IsVisible,"Unavailable "+AutomationProperties.GetName(b));b.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));}
  static async Task Wait(Func<bool> predicate,string message){
    for(int i=0;i<160;i++){if(predicate())return;await Task.Delay(20);}throw new Exception(message);
  }
  static Stroke Ring(InkCanvas surface,int x) {
    var points=new StylusPointCollection();
    for(int deg=0;deg<=360;deg+=7){
      double radians=deg*Math.PI/180.0;points.Add(new StylusPoint(x+75*Math.Cos(radians),109+67*Math.Sin(radians)));
    }
    return new Stroke(points,surface.DefaultDrawingAttributes.Clone());
  }
  static void FirstMouseContact(InkCanvas surface) {
    surface.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice,Environment.TickCount,MouseButton.Left) {
      RoutedEvent=Mouse.PreviewMouseDownEvent
    });
  }
  static byte[] Colors(BitmapSource image) {
    var bgr=new FormatConvertedBitmap(image,PixelFormats.Bgra32,null,0);
    var data=new byte[bgr.PixelWidth*bgr.PixelHeight*4];bgr.CopyPixels(data,bgr.PixelWidth*4,0);return data;
  }
  static void CheckImage(byte[] png,BitmapSource full) {
    var image=BitmapFrame.Create(new MemoryStream(png));
    Check(image.PixelWidth<245 && image.PixelHeight<205,"Unselected desktop area was included");
    var pixels=Colors(image);int dark=0,paper=0,ink=0,other=0;
    for(int i=0;i<pixels.Length;i+=4){
      int b=pixels[i],g=pixels[i+1],r=pixels[i+2];
      if(r<12&&g<12&&b<12)dark++;
      if(r==255&&g==250&&b==205)paper++;
      if(r>170&&g<90&&b<120)ink++;
      if(r==0&&g==255&&b==255)other++;
    }
    Check(dark>150&&paper>6000&&ink>650&&other==0,"Expected intact 7, paper, real stroke, and no second number");
    var original=Colors(full);int leftBlack=0;
    for(int y=45;y<162;y++)for(int x=77;x<175;x++){int i=(y*full.PixelWidth+x)*4;
      if(original[i]<12&&original[i+1]<12&&original[i+2]<12)leftBlack++;}
    Check(dark==leftBlack,"Cropped glyph differs from the unmarked target or contains extra controls");
  }
  static Dictionary<string,object> Reply(string id,string state,string text=null) {
    var r=new Dictionary<string,object>{{"id",id},{"state",state}};if(text!=null)r["text"]=text;return r;
  }
  static async Task Ui(string output) {
    var image=Example();int opened=0,submits=0,status=0;bool enabled=false;string draft=null;string payload=null;
    var sound=new Sound();var notes=new List<string>();
    var session=new PetAnnotation(data=>{
      string action=(string)data["action"];
      if(action=="available")return Task.FromResult(new Dictionary<string,object>{{"enabled",enabled}});
      string id=(string)data["id"];Guid.Parse(id);
      if(action=="status"){status++;Check(id==draft,"Wrong draft polled");return Task.FromResult(Reply(id,"done","圈里是 7。"));}
      Check(action=="submit","Unexpected annotation action");submits++;
      if(submits==1){draft=id;payload=(string)data["png"];Check(data.ContainsKey("wav")&&!data.ContainsKey("text"),"Expected synthetic audio");return Task.FromResult(Reply(id,"needs-text"));}
      Check(draft==id&&payload==(string)data["png"]&&(string)data["text"]=="圈的是几？"&&!data.ContainsKey("wav"),"Correction changed the crop, ID or speech choice");
      return Task.FromResult(Reply(id,"sent"));
    },bounds=>{opened++;return image;},id=>sound,msg=>notes.Add(msg));
    var screen=new Drawing.Rectangle(0,0,750,330);
    session.Open(screen);Check(opened==0&&notes.Count==1,"PEN06 captured while disabled");
    enabled=true;session.Open(screen);
    var w=WindowNamed("Reduction 圈画批注");Check(w!=null,"Drawing window missing");
    var canvas=Visuals<InkCanvas>(w).Single();FirstMouseContact(canvas);canvas.Strokes.Add(Ring(canvas,126));
    Check(sound.starts==1,"First mouse contact did not start local capture");
    Check(submits==0,"Unconfirmed draft sent");Click(Button(w,"取消圈画"));
    Check(!session.Active&&sound.stops==1&&submits==0,"Cancel did not discard");
    session.Open(screen);w=WindowNamed("Reduction 圈画批注");canvas=Visuals<InkCanvas>(w).Single();
    FirstMouseContact(canvas);canvas.Strokes.Add(Ring(canvas,126));FirstMouseContact(canvas);canvas.Strokes.Add(Ring(canvas,380));
    Click(Button(w,"撤销最后一笔"));Check(canvas.Strokes.Count==1&&sound.starts==2&&submits==0,"Undo or multistroke recording failed");
    var submit=Button(w,"确认并发送批注");Click(submit);submit.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
    await Wait(()=>WindowNamed("Reduction 圈旁批注")!=null,"No anchored response UI");
    var bubble=WindowNamed("Reduction 圈旁批注");var entry=Visuals<TextBox>(bubble).Single(x=>!x.IsReadOnly);
    await Wait(()=>entry.IsVisible,"PEN04 did not retain the image");
    Check(submits==1,"PEN02 sent duplicate confirmation");
    var bytes=Convert.FromBase64String(payload);CheckImage(bytes,image);
    var thumbnail=Visuals<Image>(bubble).Single(x=>AutomationProperties.GetName(x)=="本次提交的圈画截图");
    var sent=BitmapFrame.Create(new MemoryStream(bytes));
    Check(thumbnail.IsVisible&&Colors((BitmapSource)thumbnail.Source).SequenceEqual(Colors(sent)),
      "Reply thumbnail did not show the exact submitted synthetic crop");
    if(output!=null)File.WriteAllBytes(output,bytes);
    entry.Text="圈的是几？";Click(Button(bubble,"发送批注"));
    var response=Visuals<TextBox>(bubble).Single(x=>x.IsReadOnly);
    await Wait(()=>response.Text=="圈里是 7。","PEN03 did not show this draft's reply");
    Check(submits==2&&status==1&&response.IsVisible&&thumbnail.IsVisible,"Duplicate or missing model result/thumbnail");
    Click(Button(bubble,"关闭批注结果"));Check(!session.Active,"Result was not dismissed");
  }
  static async Task CheckRecorder(string exe) {
    var launched=new ManualResetEventSlim();int childId=0;bool held=false, released=false,closed=false;
    var serializer=new JavaScriptSerializer();string id=Guid.NewGuid().ToString();
    var audio=new PenLocalAudio((path,body,timeout)=>{
      var b=serializer.Deserialize<Dictionary<string,object>>(serializer.Serialize(body));
      if(path.EndsWith("/owners"))return new Dictionary<string,object>{{"epoch","test"},{"token","test"}};
      if(path.EndsWith("/renew"))return new Dictionary<string,object>{{"captures",new[]{new Dictionary<string,object>{{"id",id},{"state","Recording"}}}}};
      switch((string)b["action"]){
        case "Begin": Check((string)b["source"]=="NativeStream"&&(string)b["purpose"]=="Annotation","Wrong reservation");held=true;return new Dictionary<string,object>{{"capture",Reply(id,"Recording")}};
        case "Discard":Check(held&&childId!=0&&!IsRunning(childId),"Native reader still running at release");released=true;break;
        case "CloseOwner":Check(released,"Lease closed before discard");closed=true;break;
        default:throw new Exception("Unexpected capture upload or transcription");
      }
      return new Dictionary<string,object>();
    },id,()=>{
      Check(held,"Device started before reservation");var child=Process.Start(new ProcessStartInfo(exe,"--pcm"){UseShellExecute=false,
        CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardInput=true});childId=child.Id;launched.Set();return child;
    });
    audio.Begin(delegate{});await Wait(()=>launched.IsSet,"Synthetic PCM child failed to start");
    var bytes=await audio.Stop(true);Check(closed&&bytes!=null&&bytes.Length==6444&&BitConverter.ToInt32(bytes,24)==16000,"Synthetic recorder did not release canonical WAV");
  }
  static bool IsRunning(int pid){try{using(var p=Process.GetProcessById(pid))return !p.HasExited;}catch(ArgumentException){return false;}}
  static byte[] VendorReport(int x,int y,int pressure,int mode=0x80,int id=8) {
    return new[]{(byte)id,(byte)mode,(byte)x,(byte)(x>>8),(byte)y,(byte)(y>>8),
      (byte)pressure,(byte)(pressure>>8),(byte)(x>>16),(byte)(y>>16),(byte)0,(byte)0};
  }
  static void VendorContacts() {
    const string target=@"\\?\HID#VID_256C&PID_0064&MI_00&COL01#synthetic";
    Check(M6RawPen.MatchesVendor(0x256c,0x64,0xff00,1,target)
      && !M6RawPen.MatchesVendor(0x256c,0x64,0xff00,1,target.Replace("COL01","COL010"))
      && !M6RawPen.MatchesVendor(0x256c,0x64,0xff00,1,target.Replace("COL01","COL02"))
      && !M6RawPen.MatchesVendor(0x256c,0x64,0xff00,2,target)
      && !M6RawPen.MatchesVendor(0x256c,0x65,0xff00,1,target), "Unexpected M6 vendor interface matched");
    var decoder=new M6RawPen.Contacts();
    M6RawPen.Input result;
    var held=VendorReport(900,700,500,0x81);
    Check(!decoder.Accept(held,held.Length,out result),"A previously held pen started a stroke");
    foreach(var ignored in new[]{VendorReport(900,700,0,0xe0),VendorReport(900,700,0,0xf0),
               VendorReport(900,700,0,0x80,9),VendorReport(900,700,500,0x80),VendorReport(900,700,0,0x81),
               VendorReport(50801,700,0),VendorReport(900,31751,0),VendorReport(65536,700,0),
               VendorReport(900,65536,0),VendorReport(900,700,16384,0x81)}) {
      Check(!decoder.Accept(ignored,ignored.Length,out result) && !decoder.Accept(held,held.Length,out result),
        "An ineligible report armed the pen");
    }
    var hover=VendorReport(900,700,0);
    Check(!decoder.Accept(hover,11,out result) && !decoder.Accept(held,12,out result),"Short packet armed the pen");
    Check(decoder.Accept(hover,12,out result) && !result.contact && !decoder.Accept(hover,12,out result),"Hover manufactured repeated edges");
    var noPressure=VendorReport(899,699,0,0x81);
    Check(!decoder.Accept(noPressure,12,out result),"Zero pressure triggered annotation");
    Check(decoder.Accept(held,12,out result) && result.contact && result.first &&
      result.initialPosition==new Drawing.Point(899,699) && result.position==new Drawing.Point(900,700),
      "Missing first point after contact pressure was established");
    Check(!decoder.Accept(held,12,out result),"Duplicate contact escaped filtering");
    var badRelease=VendorReport(900,700,0,0x82);
    Check(!decoder.Accept(badRelease,12,out result),"A side-button report ended a stroke");
    var moved=VendorReport(901,701,510,0x81);
    Check(decoder.Accept(moved,12,out result) && result.contact && !result.first,"Movement began a second stroke");
    Check(decoder.Accept(hover,12,out result) && !result.contact,"Tip-up was lost");
    Check(decoder.Accept(held,12,out result) && result.first,"Following contact was not rearmed after lift");
  }
  static async Task AutoInk() {
    VendorContacts();
    var traces=new List<List<object>>();
    var trace=new List<object>();traces.Add(trace);
    var image=Example();var sound=new Sound();string submitted=null;
    int captures=0,remote=0;bool allow=true;
    TaskCompletionSource<Dictionary<string,object>> gate=null;
    Func<Dictionary<string,object>> caps=()=>new Dictionary<string,object>{{"enabled",true},{"autoStart",allow}};
    var session=new PetAnnotation(data=>{
      if((string)data["action"]=="available")return gate==null?Task.FromResult(caps()):gate.Task;
      Check((string)data["action"]=="submit","Unexpected remote action in auto draft");
      remote++;submitted=(string)data["png"];return Task.FromResult(Reply((string)data["id"],"done","七"));
    },bounds=>{captures++;return image;},id=>sound,msg=>{});
    var m6=new IntPtr(9);
    var screen=new Drawing.Rectangle(0,0,1000,440);
    var decoder=new M6RawPen.Contacts();
    Action<int,int,bool,int> reportWithPressure=(x,y,down,pressure)=>{
      int lx=(int)Math.Round(x*2*50800.0/(screen.Width-1));
      int ly=(int)Math.Round(y*2*31750.0/(screen.Height-1));
      var packet=VendorReport(lx,ly,pressure,down?0x81:0x80);
      M6RawPen.Input input;
      if(!decoder.Accept(packet,packet.Length,out input))return;
      Drawing.Point point;
      if(input.initialPosition.HasValue) {
        Drawing.Point initial=input.initialPosition.Value;
        Check(M6RawPen.Map(initial.X,initial.Y,0,50800,0,31750,screen,out point),"Synthetic first contact could not be mapped");
        session.M6Sample(m6,point,true,p=>screen);
      }
      Check(M6RawPen.Map(input.position.X,input.position.Y,0,50800,0,31750,screen,out point),"Synthetic vendor point failed mapping");
      session.M6Sample(m6,point,input.contact,p=>screen);
    };
    Action<int,int,bool> report=(x,y,down)=>reportWithPressure(x,y,down,down?3200:0);
    Func<string> observed=()=>WindowNamed("Reduction 圈画批注")!=null?"Draft":
      WindowNamed("Reduction 圈旁批注")!=null && remote>0?"Confirmed":!session.Active&&sound.stops>0?"Cancelled":"Ready";
    Action<string> mark=e=>trace.Add(new{@event=e,state=observed()});
    Drawing.Point mapped;
    Check(M6RawPen.Map(25400,15875,0,50800,0,31750,new Drawing.Rectangle(-3072,0,3072,1920),out mapped)
      && mapped==new Drawing.Point(-1536,960),"M6 physical-pixel mapping failed at 200%/negative origin");
    Check(!M6RawPen.Map(50801,15875,0,50800,0,31750,screen,out mapped),"Invalid tablet coordinate accepted");
    string path=@"\\?\HID#VID_256C&PID_0064&MI_01#synthetic";
    Check(M6RawPen.Matches(0x256c,0x64,13,2,path) && !M6RawPen.Matches(0x256c,0x64,13,4,path)
      && !M6RawPen.Matches(0x256c,0x64,1,2,path) && !M6RawPen.Matches(0x256c,0x64,1,6,path)
      && !M6RawPen.Matches(0x256c,0x64,13,2,path.Replace("MI_01","MI_02"))
      && !M6RawPen.Matches(0x256c,0x65,13,2,path),"Pen identity accepted touch, mouse, keyboard or another device");
    session.SetM6Enabled(true);report(14,19,true);report(15,20,false);
    Check(!session.Active && captures==0&&sound.starts==0&&remote==0,"Hover opened an M6 draft");mark("INK01");
    session.SetM6Enabled(false);report(15,20,true);report(15,20,false);
    Check(!session.Active&&captures==0&&sound.starts==0&&remote==0,"A disabled opt-in sampled the desktop");mark("INK02");
    // A recently cached true result must not authorize a new draft after the opt-in is revoked.
    session.SetM6Enabled(true);allow=false;report(15,20,true);report(15,20,false);
    Check(!session.Active&&captures==0&&sound.starts==0,"Stale cached permission opened a draft");allow=true;
    gate=new TaskCompletionSource<Dictionary<string,object>>();
    reportWithPressure(201,109,true,0);
    Check(!session.Active,"Pressureless tip started a draft");
    for(int deg=7;deg<=360;deg+=7) {
      double angle=deg*Math.PI/180;report((int)Math.Round(126+75*Math.Cos(angle)),(int)Math.Round(109+67*Math.Sin(angle)),true);
    }
    report(0,0,false);
    session.Open(screen); // Concurrent shortcut during the asynchronous automatic entry.
    Check(captures==0&&sound.starts==0&&remote==0,"Sampled before the live authorization reply");
    gate.SetResult(caps());gate=null;
    await Wait(()=>WindowNamed("Reduction 圈画批注")!=null,"Buffered M6 contact did not open the drawing window");
    var w=WindowNamed("Reduction 圈画批注");var canvas=Visuals<InkCanvas>(w).Single();
    Check(canvas.Strokes.Count==1&&canvas.Strokes[0].StylusPoints.Count>45
      &&canvas.Strokes[0].StylusPoints[0].X==201&&canvas.Strokes[0].StylusPoints[0].Y==109
      &&captures==1&&sound.starts==1&&remote==0,"First physical pen path missing, duplicated or sent");mark("INK03");
    report(70,90,true);report(71,97,true);report(0,0,false);
    Check(canvas.Strokes.Count==2&&sound.starts==1&&remote==0,"Second contact duplicated local recording");mark("INK04");
    Click(Button(w,"撤销最后一笔"));Check(canvas.Strokes.Count==1,"Undo failed for raw ink");
    var send=Button(w,"确认并发送批注");Click(send);send.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
    await Wait(()=>WindowNamed("Reduction 圈旁批注")!=null&&remote==1,"Confirmed raw ink did not deliver");
    Check(sound.stops==1&&remote==1,"M6 confirmation sent more than once");CheckImage(Convert.FromBase64String(submitted),image);mark("INK05");
    Click(Button(WindowNamed("Reduction 圈旁批注"),"关闭批注结果"));
    trace=new List<object>();traces.Add(trace);
    session.SetM6Enabled(true);report(125,100,true);report(126,101,true);
    w=WindowNamed("Reduction 圈画批注");
    Check(w!=null&&captures==2&&sound.starts==2&&remote==1,"M6 did not start a clean new draft");mark("INK03");
    Click(Button(w,"取消圈画"));report(127,102,true);
    Check(!session.Active&&captures==2&&sound.stops==2&&remote==1,"Cancelled contact restarted capture or sent content");mark("INK06");report(0,0,false);
    gate=new TaskCompletionSource<Dictionary<string,object>>();report(80,70,true);
    session.SetM6Enabled(false);gate.SetResult(caps());gate=null;await Task.Delay(40);
    Check(!session.Active&&captures==2&&sound.starts==2,"Late authorization revived a cancelled M6 entry");
    report(0,0,false);
    session.SetM6Enabled(true);report(80,70,true);
    Check(session.Active&&sound.starts==3,"M6 could not start before simulated unplug");
    session.M6Lost(m6);report(81,70,true);
    Check(!session.Active&&sound.stops==3&&remote==1,"Unplugged M6 reopened or submitted a draft");
    report(0,0,false);
    report(82,70,true);
    Check(session.Active&&sound.starts==4,"M6 could not start before permission was revoked");
    session.SetM6Enabled(false);report(83,70,true);
    Check(!session.Active&&sound.stops==4&&remote==1,"Revoking auto-start left the recorder active or sent a draft");
    report(0,0,false);
    Console.WriteLine("INK_TRACE "+new JavaScriptSerializer().Serialize(traces));
  }
  [STAThread] static int Main(string[] args) {
    if(args.Length==1&&args[0]=="--pcm"){
      var output=Console.OpenStandardOutput();var pcm=new byte[6400];for(int i=0;i<pcm.Length;i++)pcm[i]=(byte)(i%127);
      output.Write(pcm,0,pcm.Length);output.Flush();Console.OpenStandardInput().ReadByte();return 0;
    }
    string exe=Process.GetCurrentProcess().MainModule.FileName;
    if(args.Length==0||args[0]!="--isolated"){
      if(args.Length>1)throw new ArgumentException("Supply at most one output PNG");
      return NativeTestDesktop.Run(exe,"--isolated"+(args.Length==1?" \""+Path.GetFullPath(args[0])+"\"":""));
    }
    var app=new Application {ShutdownMode=ShutdownMode.OnExplicitShutdown};int result=1;
    app.Startup+=async delegate {
      try{await Ui(args.Length==2?args[1]:null);await AutoInk();await CheckRecorder(exe);result=0;Console.WriteLine("PASS PEN01–06: native crop, strokes, preview, correction, anchored reply, local audio lease and cleanup");}
      catch(Exception e){Console.Error.WriteLine(e);}finally{app.Shutdown();}
    };
    app.Run();return result;
  }
}
