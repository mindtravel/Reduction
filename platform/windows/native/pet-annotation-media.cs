using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Ink;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Drawing = System.Drawing;
using Imaging = System.Drawing.Imaging;

// Positions passed to Win32 and points in the frozen bitmap are physical pixels.
// The editing surface scales its WPF view to that exact bitmap.
static class PenScreen {
  [StructLayout(LayoutKind.Sequential)] struct Pixel { public int X,Y; }
  [StructLayout(LayoutKind.Sequential)] struct Bounds { public int Left,Top,Right,Bottom; }
  [StructLayout(LayoutKind.Sequential)] struct Monitor { public int Size; public Bounds Area,Work; public int Flags; }
  [DllImport("user32.dll")] static extern bool GetCursorPos(out Pixel point);
  [DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(Pixel point, uint flags);
  [DllImport("user32.dll", CharSet=CharSet.Auto)] static extern bool GetMonitorInfo(IntPtr handle, ref Monitor info);
  [DllImport("user32.dll")] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr dpi);
  [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr h, IntPtr z, int x,int y,int w,int height,uint flags);
  [DllImport("dwmapi.dll")] static extern int DwmFlush();

  static T Physical<T>(Func<T> operation) {
    IntPtr previous = IntPtr.Zero;
    try {
      try { previous = SetThreadDpiAwarenessContext(new IntPtr(-4)); } catch (EntryPointNotFoundException) { }
      return operation();
    } finally { if (previous != IntPtr.Zero) SetThreadDpiAwarenessContext(previous); }
  }
  public static Drawing.Rectangle AtPointer() {
    return Physical(delegate {
      Pixel point;if(!GetCursorPos(out point))throw new InvalidOperationException("找不到笔所在的显示器");
      return MonitorBounds(point,2);
    });
  }
  public static Drawing.Point Pointer() {
    return Physical(delegate {
      Pixel point;
      if(!GetCursorPos(out point))throw new InvalidOperationException("找不到鼠标位置");
      return new Drawing.Point(point.X,point.Y);
    });
  }
  public static Int32Rect PointerCrop(Drawing.Rectangle screen,Drawing.Point at,double scale) {
    if(!screen.Contains(at)||scale<=0)throw new ArgumentException("鼠标已离开目标屏幕");
    int w=Math.Min(screen.Width,(int)Math.Round(480*scale)),h=Math.Min(screen.Height,(int)Math.Round(300*scale));
    return new Int32Rect(Math.Max(0,Math.Min(screen.Width-w,at.X-screen.Left-w/2)),
      Math.Max(0,Math.Min(screen.Height-h,at.Y-screen.Top-h/2)),w,h);
  }
  static Drawing.Rectangle MonitorBounds(Pixel point,uint flags) {
    var screen=new Monitor{Size=Marshal.SizeOf(typeof(Monitor))};
    if(!GetMonitorInfo(MonitorFromPoint(point,flags),ref screen))throw new InvalidOperationException("找不到笔所在的显示器");
    return Drawing.Rectangle.FromLTRB(screen.Area.Left,screen.Area.Top,screen.Area.Right,screen.Area.Bottom);
  }
  public static Drawing.Rectangle AtPoint(Drawing.Point point) {
    return Physical(()=>MonitorBounds(new Pixel{X=point.X,Y=point.Y},0));
  }
  public static void Place(Window window, Drawing.Rectangle rect) {
    Physical(delegate {
      if (!SetWindowPos(new WindowInteropHelper(window).Handle, new IntPtr(-1),
          rect.X, rect.Y, rect.Width, rect.Height, 0x0010)) throw new InvalidOperationException("批注窗口定位失败");
      return true;
    });
  }
  public static BitmapSource Freeze(Drawing.Rectangle screen) {
    return Physical(delegate {
      DwmFlush();
      using (var bitmap = new Drawing.Bitmap(screen.Width, screen.Height, Imaging.PixelFormat.Format32bppRgb)) {
        using (var graphics = Drawing.Graphics.FromImage(bitmap))
          graphics.CopyFromScreen(screen.Location, Drawing.Point.Empty, screen.Size, Drawing.CopyPixelOperation.SourceCopy);
        var bits = bitmap.LockBits(new Drawing.Rectangle(0,0,screen.Width,screen.Height), Imaging.ImageLockMode.ReadOnly, bitmap.PixelFormat);
        try {
          var frame = BitmapSource.Create(screen.Width, screen.Height, 96,96, PixelFormats.Bgr32, null, bits.Scan0,
            checked(bits.Stride * screen.Height), bits.Stride);
          frame.Freeze(); return frame;
        } finally { bitmap.UnlockBits(bits); }
      }
    });
  }

  public static Int32Rect Crop(BitmapSource frame, StrokeCollection ink) {
    if (ink.Count == 0) throw new InvalidOperationException("请先圈出要看的内容");
    var box = ink.GetBounds();
    box.Inflate(18,18); box.Intersect(new Rect(0,0,frame.PixelWidth,frame.PixelHeight));
    if (box.IsEmpty || box.Width < 1 || box.Height < 1) throw new InvalidOperationException("圈画在截图之外");
    int x = (int)Math.Floor(box.Left), y = (int)Math.Floor(box.Top);
    return new Int32Rect(x,y, (int)Math.Ceiling(box.Right)-x, (int)Math.Ceiling(box.Bottom)-y);
  }
  public static byte[] Compose(BitmapSource frame, StrokeCollection ink, Int32Rect crop) {
    double scale = Math.Min(1.0, 1600.0 / Math.Max(crop.Width,crop.Height));
    while (true) {
      int width = Math.Max(1,(int)Math.Ceiling(crop.Width*scale)), height = Math.Max(1,(int)Math.Ceiling(crop.Height*scale));
      var visual = new DrawingVisual();
      using (var dc = visual.RenderOpen()) {
        dc.PushTransform(new MatrixTransform(scale,0,0,scale,-crop.X*scale,-crop.Y*scale));
        dc.DrawImage(frame,new Rect(0,0,frame.PixelWidth,frame.PixelHeight));
        ink.Draw(dc); dc.Pop();
      }
      var rendered = new RenderTargetBitmap(width,height,96,96,PixelFormats.Pbgra32);
      rendered.Render(visual);
      var png = new PngBitmapEncoder(); png.Frames.Add(BitmapFrame.Create(rendered));
      using (var output = new MemoryStream()) {
        png.Save(output); if (output.Length <= 4 * 1024 * 1024) return output.ToArray();
      }
      scale *= .75;
    }
  }
}

sealed class PenAnnotationServer {
  readonly Uri root;
  public PenAnnotationServer(string service) {
    Uri.TryCreate(service,UriKind.Absolute,out root);
  }
  public Dictionary<string,object> Post(string path, object data, int timeout) {
    if (root==null || !root.IsLoopback || root.Scheme!="http") throw new InvalidOperationException("批注需要本机 Reduction 服务");
    var json = new JavaScriptSerializer { MaxJsonLength = 16 * 1024 * 1024 };
    var req = (HttpWebRequest)WebRequest.Create(new Uri(root,path));
    req.Method = "POST"; req.Proxy = null; req.AllowAutoRedirect = false;
    req.Timeout = req.ReadWriteTimeout = timeout; req.ContentType = "application/json; charset=utf-8";
    req.Headers["X-Reduction"]="1";
    byte[] bytes = Encoding.UTF8.GetBytes(json.Serialize(data)); req.ContentLength=bytes.Length;
    try {
      using (var stream=req.GetRequestStream()) stream.Write(bytes,0,bytes.Length);
      using (var response=req.GetResponse())
      using (var stream=new StreamReader(response.GetResponseStream())) return json.Deserialize<Dictionary<string,object>>(stream.ReadToEnd());
    } catch(WebException error) {
      using (var response=error.Response as HttpWebResponse) {
        if (response!=null && response.StatusCode==HttpStatusCode.Forbidden)
          throw new UnauthorizedAccessException("请在插件设置中启用屏幕圈画输入和圈画批注");
        if (response!=null && (int)response.StatusCode==409) throw new InvalidOperationException("麦克风正忙或批注状态已变化");
      }
      throw;
    }
  }
  public Task<Dictionary<string,object>> Annotation(Dictionary<string,object> data) {
    return Task.Run(()=>Post("/pet/annotation",data,12000));
  }
}

interface IPenAudio {
  void Begin(Action<string> status);
  Task<byte[]> Stop(bool keepAudio);
}

sealed class PenRecorderNotReleased : IOException {
  public PenRecorderNotReleased(Exception cause) : base("本地录音未确认停止",cause) { }
}

// Reserve the existing capture/v2 device before opening the existing WindowsPcm reader.
// Audio stays in memory here. No PrepareSend, upload, or CommitSend command is used.
sealed class PenLocalAudio : IPenAudio {
  // A memory guard, not a duration limit: about 35 minutes at 16 kHz mono 16-bit.
  const int MaxPcm = 64 * 1024 * 1024;
  readonly Func<string,object,int,Dictionary<string,object>> post;
  readonly string captureId, ownerId = Guid.NewGuid().ToString();
  readonly Func<Process> launch;
  readonly ManualResetEventSlim stopping = new ManualResetEventSlim(false);
  readonly object captureGate = new object();
  volatile bool discard;
  Process activeRecorder;
  Task<byte[]> reading;
  public PenLocalAudio(PenAnnotationServer server,string id) : this(server.Post,id,LaunchPackagedRecorder) {}
  internal PenLocalAudio(Func<string,object,int,Dictionary<string,object>> post,string id,Func<Process> launch) {
    this.post=post; captureId=id; this.launch=launch;
  }
  public void Begin(Action<string> status) {
    if(reading!=null)return;
    reading=Task.Run(delegate {
      try {return Record(status);}
      catch(PenRecorderNotReleased){throw;}
      catch(Exception){if(!stopping.IsSet)status("麦克风不可用，确认后可输入问题。");return null;}
    });
  }
  public Task<byte[]> Stop(bool keepAudio) {
    if(!keepAudio)discard=true;
    stopping.Set();
    lock(captureGate) { if(activeRecorder!=null) CloseInput(activeRecorder); }
    return reading ?? Task.FromResult<byte[]>(null);
  }
  static void CloseInput(Process child) {
    try {child.StandardInput.Close();} catch(IOException) {} catch(InvalidOperationException) {}
  }
  static Process LaunchPackagedRecorder() {
    var receipt=Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"installation.json");
    var settings=new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(File.ReadAllText(receipt));
    string java=(string)settings["Java"],lib=(string)settings["Library"];
    var start=new ProcessStartInfo(java, "-cp \""+Path.Combine(lib,"*")+"\" com.mindtravel.reduction.platform.windows.WindowsPcm record") {
      UseShellExecute=false,CreateNoWindow=true,RedirectStandardInput=true,RedirectStandardOutput=true
    };
    return Process.Start(start);
  }
  byte[] Record(Action<string> status) {
    Dictionary<string,object> lease=null; int sequence=0; Process recorder=null; Task reader=null;
    using(var pcm=new MemoryStream()) {
      try {
        if(stopping.IsSet)return null;
        lease=post("/capture/v2/owners",new {protocol=2,ownerId=ownerId,kind="Pet"},1500);
        var begin=post("/capture/v2/commands", new {action="Begin",ownerId=ownerId,epoch=lease["epoch"],token=lease["token"],
          commandId=Guid.NewGuid().ToString(),sequence=++sequence,captureId=captureId,source="NativeStream",purpose="Annotation"},1500);
        object item;var capture=begin.TryGetValue("capture",out item)?item as Dictionary<string,object>:null;
        if (capture==null || !Object.Equals(capture["state"],"Recording") || stopping.IsSet) return null;
        lock(captureGate) {
          if(stopping.IsSet)return null;
          activeRecorder=recorder=launch();
        }
        var stream=recorder.StandardOutput.BaseStream;
        reader=Task.Run(delegate {
          var block=new byte[8192]; int n;
          while ((n=stream.Read(block,0,block.Length))>0) {
            if(pcm.Length==0)status("正在录音，抬笔后可以继续说。");
            int count=(int)Math.Min(n,MaxPcm-pcm.Length);
            pcm.Write(block,0,count);
            if(pcm.Length==MaxPcm){stopping.Set();status("录音过长，已停止，可继续圈画或确认发送。");break;}
          }
        });
        while(!stopping.Wait(750) && !reader.IsCompleted) {
          var state=post("/capture/v2/owners/"+ownerId+"/renew",new {epoch=lease["epoch"],token=lease["token"]},1500);
          object rows; bool active=false;
          if (state.TryGetValue("captures",out rows)) foreach(var entry in (System.Collections.IEnumerable)rows) {
            var row=entry as Dictionary<string,object>;
            if (row!=null && Object.Equals(row["id"],captureId) && Object.Equals(row["state"],"Recording")) active=true;
          }
          if (!active){status("麦克风已释放，确认后可输入问题。");return null;}
        }
      } finally {
        bool released=recorder==null;
        try {
          if(recorder!=null) {
            try {
              lock(captureGate) { activeRecorder=null; CloseInput(recorder); }
              try {
                if(!recorder.WaitForExit(500)){recorder.Kill(); if(!recorder.WaitForExit(2000)) throw new IOException("录音未能停止");}
              } catch(Exception e) {if(!recorder.HasExited)throw new PenRecorderNotReleased(e);}
              released=true;
              if(reader!=null && !reader.Wait(1500))throw new IOException("录音数据尚未释放");
            } finally {recorder.Dispose();}
          }
        } finally {
          if(lease!=null && released) {
            try {
              post("/capture/v2/commands",new {action="Discard",ownerId=ownerId,epoch=lease["epoch"],token=lease["token"],
                commandId=Guid.NewGuid().ToString(),sequence=++sequence,captureId=captureId},1500);
            } finally {
              post("/capture/v2/commands",new {action="CloseOwner",ownerId=ownerId,epoch=lease["epoch"],token=lease["token"],
                commandId=Guid.NewGuid().ToString(),sequence=++sequence},1500);
            }
          }
        }
      }
      int length=(int)pcm.Length & ~1;
      if(discard||length<3200)return null;
      using(var wav=new MemoryStream()) using(var writer=new BinaryWriter(wav)) {
        writer.Write(Encoding.ASCII.GetBytes("RIFF"));writer.Write(36+length);writer.Write(Encoding.ASCII.GetBytes("WAVEfmt "));
        writer.Write(16);writer.Write((short)1);writer.Write((short)1);writer.Write(16000);writer.Write(32000);writer.Write((short)2);writer.Write((short)16);
        writer.Write(Encoding.ASCII.GetBytes("data"));writer.Write(length);pcm.Position=0;writer.Write(pcm.GetBuffer(),0,length);
        return wav.ToArray();
      }
    }
  }
}
