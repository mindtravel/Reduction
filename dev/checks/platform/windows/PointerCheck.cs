using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Drawing=System.Drawing;

class PointerCheck {
  static void Check(bool b,string message){if(!b)throw new Exception(message);}
  sealed class Recording:IPenAudio {
    internal int leases;
    public void Begin(Action<string> status){leases++;}
    public Task<byte[]> Stop(bool keep){bool active=leases>0;leases=0;return Task.FromResult(keep&&active?new byte[]{1,2,3}:null);}
  }
  static IEnumerable<T> Visuals<T>(DependencyObject node) where T:DependencyObject {
    if(node is T)yield return (T)node;
    for(int i=0;i<VisualTreeHelper.GetChildrenCount(node);i++)
      foreach(var child in Visuals<T>(VisualTreeHelper.GetChild(node,i)))yield return child;
  }
  static Window Window(){return Application.Current.Windows.Cast<Window>().Single(w=>w.IsVisible);}
  static void Click(string name){
    var button=Visuals<Button>(Window()).Single(x=>AutomationProperties.GetName(x)==name);
    Check(button.IsVisible&&button.IsEnabled,name);
    button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
  }
  static void Test(){
    var area=new Drawing.Rectangle(-1600,-120,1600,900);
    var corner=new Drawing.Point(-1,-120);
    var crop=PenScreen.PointerCrop(area,corner,1.5);
    Check(crop.X==880&&crop.Y==0&&crop.Width==720&&crop.Height==450,"MP01 physical edge");
    var audio=new Recording();bool enabled=false;int sent=0,frozen=0;
    var session=new PetAnnotation(data=>{
      if((string)data["action"]=="available")return Task.FromResult(new Dictionary<string,object>{{"enabled",enabled}});
      sent++;
      var decoder=new PngBitmapDecoder(new MemoryStream(Convert.FromBase64String((string)data["png"])),BitmapCreateOptions.None,BitmapCacheOption.OnLoad);
      var frame=decoder.Frames[0];
      Check(frame.PixelWidth==210&&frame.PixelHeight==130&&(string)data["text"]=="test","MP06 sent wrong crop");
      return Task.FromResult(new Dictionary<string,object>{{"id",data["id"]},{"state","done"},{"text","ok"}});
    },r=>{
      frozen++;var pixels=new byte[r.Width*r.Height*4];
      return BitmapSource.Create(r.Width,r.Height,96,96,PixelFormats.Bgr32,null,pixels,r.Width*4);
    },id=>audio,s=>{});
    session.OpenPointer(area,corner);
    Check(!session.Active&&frozen==0,"MP02 disabled");
    Console.WriteLine("MP02 Idle");
    enabled=true;
    session.OpenPointer(area,corner);Check(session.PointerActive&&frozen==1,"MP01");
    Console.WriteLine("MP01 Select");
    session.FirstContact();session.ReleasePointer();
    Check(!session.PointerActive&&audio.leases==0&&sent==0&&Visuals<Image>(Window()).Any(),"MP07");
    Console.WriteLine("MP07 Preview");
    session.Close();Check(!session.Active&&sent==0,"MP05");
    Console.WriteLine("MP05 Idle");
    session.OpenPointer(area,corner);Check(session.PointerActive,"MP01");
    Console.WriteLine("MP01 Select");
    session.SelectPointer(new Point(220,180),new Point(10,50));
    Check(session.Selection.Width==210&&session.Selection.Height==130,"MP03");
    Console.WriteLine("MP03 Select");
    Click("预览截图");
    Check(!session.PointerActive&&audio.leases==0&&sent==0&&Visuals<Image>(Window()).Any(),"MP04");
    Console.WriteLine("MP04 Preview");
    Visuals<TextBox>(Window()).Single(t=>!t.IsReadOnly).Text="test";Click("发送批注");
    Check(sent==1&&Visuals<TextBox>(Window()).Any(t=>t.Text=="ok"),"MP06");
    Console.WriteLine("MP06 Reply");
    session.Close();Check(!session.Active&&Application.Current.Windows.Count==0,"MP08");
    Console.WriteLine("MP08 Idle");
  }
  [STAThread]static int Main(string[] args){
    if(args.Length==0)return NativeTestDesktop.Run(Process.GetCurrentProcess().MainModule.FileName,"--isolated");
    var app=new Application{ShutdownMode=ShutdownMode.OnExplicitShutdown};int result=1;
    app.Startup+=delegate{try{Test();result=0;}catch(Exception e){Console.Error.WriteLine(e);}finally{app.Shutdown();}};
    app.Run();return result;
  }
}
