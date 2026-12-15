using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Ink;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Drawing = System.Drawing;

sealed class PetAnnotation {
  readonly Func<Dictionary<string,object>,Task<Dictionary<string,object>>> request;
  readonly Func<Drawing.Rectangle,BitmapSource> freeze;
  readonly Func<string,IPenAudio> recorder;
  readonly Action<string> notice;
  volatile Window drawing, reply;
  InkCanvas ink;
  Grid layout;
  Border controls;
  Button confirm, undo, retry;
  TextBox correction, response;
  TextBlock recordingHint;
  BitmapSource frame;
  Drawing.Rectangle screen, replyBounds;
  Drawing.Point? pointer;
  Border selectionBox;
  Point? dragStart;
  internal Int32Rect Selection {get;private set;}
  internal bool PointerActive {get{return pointerActive&&!confirming;}}
  IPenAudio audio;
  byte[] png, wav;
  string id, submittedText;
  int generation;
  volatile bool entering, confirming, pointerActive;
  bool started, sending, editBeforeRetry, pollOnly;
  readonly HashSet<IntPtr> heldPens=new HashSet<IntPtr>();
  struct InkSample { public Drawing.Point point; public bool down; }
  readonly List<InkSample> pendingInk=new List<InkSample>();
  IntPtr rawOwner;
  Stroke rawStroke;
  bool ignoreStroke;
  DateTime automaticUntil;
  internal Func<bool> MayStartM6=()=>true;

  public PetAnnotation(PenAnnotationServer server, Func<Drawing.Rectangle,BitmapSource> capture, Action<string> notify)
    : this(server.Annotation,capture,draft=>new PenLocalAudio(server,draft),notify) { }
  internal PetAnnotation(Func<Dictionary<string,object>,Task<Dictionary<string,object>>> request,
      Func<Drawing.Rectangle,BitmapSource> freeze,Func<string,IPenAudio> recorder,Action<string> notice) {
    this.request=request;this.freeze=freeze;this.recorder=recorder;this.notice=notice;
  }
  public bool Active { get { return entering || drawing!=null || reply!=null; } }
  static bool Flag(Dictionary<string,object> data,string name) {
    object value;return data!=null&&data.TryGetValue(name,out value)&&Object.Equals(value,true);
  }
  internal async Task<bool> AutoAvailable() {
    var cap=await request(new Dictionary<string,object>{{"action","available"}});
    return Flag(cap,"enabled")&&Flag(cap,"autoStart");
  }
  internal void SetM6Enabled(bool active) {
    automaticUntil=active?DateTime.UtcNow.AddSeconds(5):DateTime.MinValue;
    if(!active){heldPens.Clear();if(rawOwner!=IntPtr.Zero && (entering||drawing!=null))Close();}
  }
  internal void M6Lost(IntPtr device) {
    // Block the rest of this contact until a genuine tip-up, even if a later coordinate looks valid.
    heldPens.Add(device);
    if(rawOwner==device && (entering||drawing!=null))Close();
  }
  internal void M6Sample(IntPtr device,Drawing.Point at,bool down,Func<Drawing.Point,Drawing.Rectangle> monitorAt) {
    if(device==IntPtr.Zero)return;
    bool edge=down?heldPens.Add(device):heldPens.Remove(device);
    if(!down&&!edge)return;
    if(rawOwner==IntPtr.Zero) {
      if(!edge||!down||Active||DateTime.UtcNow>=automaticUntil||!MayStartM6())return;
      Drawing.Rectangle monitor;
      try{monitor=monitorAt(at);}catch{notice("找不到笔所在的显示器，可从桌宠打开圈画批注");return;}
      if(!monitor.Contains(at))return;
      rawOwner=device;
      pendingInk.Add(new InkSample{point=at,down=true});
      OpenCore(monitor,true);return;
    }
    if(device!=rawOwner || confirming || reply!=null)return;
    if(entering) {
      if(pendingInk.Count==8192){Close();notice("圈画窗口未就绪，请重新落笔");return;}
      pendingInk.Add(new InkSample{point=at,down=down});return;
    }
    if(drawing!=null)AddRaw(at,down,false);
  }
  void AddRaw(Drawing.Point at,bool down,bool buffered) {
    if(!down){rawStroke=null;ignoreStroke=false;PlaceControls();return;}
    if(!screen.Contains(at)){rawStroke=null;ignoreStroke=true;return;}
    if(ignoreStroke)return;
    if(rawStroke==null && !buffered && controls.IsLoaded) {
      var hit=controls.PointFromScreen(new Point(at.X,at.Y));
      if(new Rect(controls.RenderSize).Contains(hit)){ignoreStroke=true;return;}
    }
    var p=new StylusPoint(((double)at.X-screen.Left)*frame.PixelWidth/screen.Width,
                          ((double)at.Y-screen.Top)*frame.PixelHeight/screen.Height);
    if(rawStroke==null) {
      FirstContact();
      rawStroke=new Stroke(new StylusPointCollection{p},ink.DefaultDrawingAttributes.Clone());ink.Strokes.Add(rawStroke);
    } else if(rawStroke.StylusPoints[rawStroke.StylusPoints.Count-1]!=p) rawStroke.StylusPoints.Add(p);
  }
  public void Open(Drawing.Rectangle monitor) { OpenCore(monitor,false); }
  internal void OpenPointer(Drawing.Rectangle monitor,Drawing.Point at) {
    if(Active||!monitor.Contains(at))return;
    pointer=at; pointerActive=true;
    OpenCore(monitor,false);
  }
  internal void ReleasePointer(){if(PointerActive&&started)Confirm();}
  internal void SelectPointer(Point a,Point b) {
    var box=new Rect(a,b);box.Intersect(new Rect(0,0,screen.Width,screen.Height));
    if(!PointerActive||box.IsEmpty||box.Width<6||box.Height<6)return;
    SetSelection(new Int32Rect((int)box.X,(int)box.Y,(int)box.Width,(int)box.Height));
  }
  void SetSelection(Int32Rect box) {
    Selection=box;
    selectionBox.Width=box.Width;selectionBox.Height=box.Height;
    InkCanvas.SetLeft(selectionBox,box.X);InkCanvas.SetTop(selectionBox,box.Y);
    PlaceControls();
  }
  void SetupPointer() {
    var anchor=pointer.Value;
    ink.EditingMode=ink.EditingModeInverted=InkCanvasEditingMode.None;
    selectionBox=new Border{BorderBrush=Brushes.DodgerBlue,BorderThickness=new Thickness(3),IsHitTestVisible=false};
    ink.Children.Add(selectionBox);
    var dot=new System.Windows.Shapes.Ellipse{Width=12,Height=12,Fill=Brushes.Crimson,Stroke=Brushes.White,IsHitTestVisible=false};
    ink.Children.Add(dot);
    InkCanvas.SetLeft(dot,anchor.X-screen.X-6);InkCanvas.SetTop(dot,anchor.Y-screen.Y-6);
    double scale=screen.Width/Math.Max(1,layout.ActualWidth);
    SetSelection(PenScreen.PointerCrop(screen,anchor,scale));
    ink.PreviewMouseWheel+=delegate(object sender,MouseWheelEventArgs e){
      if(!PointerActive)return;
      scale=Math.Max(.25,Math.Min(8,scale*(e.Delta>0?1.15:1/1.15)));
      SetSelection(PenScreen.PointerCrop(screen,anchor,scale));e.Handled=true;
    };
    ink.PreviewMouseLeftButtonDown+=delegate(object sender,MouseButtonEventArgs e){
      if(ink.CaptureMouse())dragStart=e.GetPosition(ink);
      e.Handled=true;
    };
    ink.PreviewMouseMove+=delegate(object sender,MouseEventArgs e){
      if(dragStart.HasValue)SelectPointer(dragStart.Value,e.GetPosition(ink));
    };
    ink.PreviewMouseLeftButtonUp+=delegate(object sender,MouseButtonEventArgs e){
      if(dragStart.HasValue)SelectPointer(dragStart.Value,e.GetPosition(ink));
      dragStart=null;ink.ReleaseMouseCapture();e.Handled=true;
    };
    ink.LostMouseCapture+=delegate{dragStart=null;};
    recordingHint.Text="滚轮缩放，拖动重选。按住说话键或点预览，Esc 取消。";
  }
  async void OpenCore(Drawing.Rectangle monitor,bool automatic) {
    if(Active) { var existing=reply??drawing;if(existing!=null)existing.Activate();return; }
    int revision=++generation;entering=true;
    DateTime contactDeadline=DateTime.UtcNow.AddSeconds(3);
    try {
      var cap=await request(new Dictionary<string,object>{{"action","available"}});
      if(revision!=generation)return;
      if(automatic && (!Flag(cap,"enabled")||!Flag(cap,"autoStart")||DateTime.UtcNow>=automaticUntil||
                       DateTime.UtcNow>=contactDeadline||!MayStartM6())) {
        Close();return;
      }
      if(!Flag(cap,"enabled")) {
        pointer=null; pointerActive=false; notice("请在设置的插件页启用屏幕圈画输入和圈画批注");return;
      }
      screen=monitor;frame=freeze(monitor);id=Guid.NewGuid().ToString();
      audio=recorder(id);started=false;confirming=false;sending=false;submittedText=null;
      BuildDrawing();
      if(automatic){foreach(var s in pendingInk)AddRaw(s.point,s.down,true);pendingInk.Clear();}
    } catch(Exception) {if(revision==generation){Close();notice("无法打开圈画批注，请检查桌面服务与显示器");}}
    finally {if(revision==generation)entering=false;}
  }
  static Button ActionButton(string label,string name,Action action) {
    var b=new Button{Content=label,ToolTip=name,MinHeight=30,MinWidth=32,Padding=new Thickness(6,2,6,2),Margin=new Thickness(2)};
    AutomationProperties.SetName(b,name);b.Click+=delegate{action();};return b;
  }
  static Window Floating(string title) {
    return new Window{Title=title,WindowStyle=WindowStyle.None,ResizeMode=ResizeMode.NoResize,
      ShowInTaskbar=false,Topmost=true,WindowStartupLocation=WindowStartupLocation.Manual,
      Background=Brushes.White};
  }
  void BuildDrawing() {
    var w=drawing=Floating("Reduction 圈画批注");
    layout=new Grid();
    // One drawing unit is one pixel in the frozen frame, independent of monitor DPI.
    ink=new InkCanvas{Width=frame.PixelWidth,Height=frame.PixelHeight,Background=new ImageBrush(frame){Stretch=Stretch.Fill},
      EditingMode=rawOwner==IntPtr.Zero?InkCanvasEditingMode.Ink:InkCanvasEditingMode.None,
      EditingModeInverted=rawOwner==IntPtr.Zero?InkCanvasEditingMode.EraseByStroke:InkCanvasEditingMode.None};
    ink.DefaultDrawingAttributes=new DrawingAttributes{Color=Color.FromRgb(216,42,65),Width=4,Height=4,IgnorePressure=false};
    if(rawOwner==IntPtr.Zero&&!pointer.HasValue) {
      ink.PreviewStylusDown+=delegate{FirstContact();};
      ink.PreviewMouseLeftButtonDown+=delegate{FirstContact();};
    }
    var sized=new Viewbox{Stretch=Stretch.Fill,Child=ink};layout.Children.Add(sized);
    var tools=new StackPanel{Orientation=Orientation.Horizontal};
    confirm=pointer.HasValue?ActionButton("预览","预览截图",Confirm):ActionButton("✓","确认并发送批注",Confirm);
    undo=ActionButton("↶","撤销最后一笔",Undo);
    if(pointer.HasValue)undo.Visibility=Visibility.Collapsed;
    tools.Children.Add(confirm);tools.Children.Add(undo);tools.Children.Add(ActionButton("×","取消圈画",Close));
    controls=new Border{Child=tools,HorizontalAlignment=HorizontalAlignment.Left,VerticalAlignment=VerticalAlignment.Top,
      Padding=new Thickness(3),Background=Brushes.White,BorderBrush=Brushes.DimGray,BorderThickness=new Thickness(1)};
    layout.Children.Add(controls);
    recordingHint=new TextBlock{Text="圈出内容后点 ✓ 发送。落笔开始录音，Esc 取消。",Background=Brushes.White,
      Foreground=Brushes.Black,Margin=new Thickness(10),Padding=new Thickness(6,3,6,3),
      HorizontalAlignment=HorizontalAlignment.Left,VerticalAlignment=VerticalAlignment.Bottom,IsHitTestVisible=false};
    layout.Children.Add(recordingHint);
    ink.Strokes.StrokesChanged+=delegate {PlaceControls();};
    w.SizeChanged+=delegate{PlaceControls();};controls.SizeChanged+=delegate{PlaceControls();};
    w.Closed+=delegate{if(drawing==w){drawing=null;Close();}};
    w.PreviewKeyDown+=delegate(object sender,KeyEventArgs e){
      if(e.Key==Key.Escape){e.Handled=true;Close();}
      else if(e.Key==Key.Z && Keyboard.Modifiers==ModifierKeys.Control){e.Handled=true;Undo();}
    };
    w.Content=layout;w.SourceInitialized+=delegate{PenScreen.Place(w,screen);};
    w.Show();PenScreen.Place(w,screen);w.Activate();ink.Focus();
    if(pointer.HasValue)SetupPointer();
    PlaceControls();
  }
  internal void FirstContact() {
    if(drawing==null || started || confirming)return;
    started=true;
    int revision=generation;
    var dispatcher=drawing.Dispatcher;
    recordingHint.Text="正在准备本地录音…";
    audio.Begin(delegate(string status) {
      if(!dispatcher.HasShutdownStarted)dispatcher.BeginInvoke(new Action(delegate {
        if(generation==revision && drawing!=null)recordingHint.Text=status;
      }));
    });
  }
  void Undo(){if(!confirming&&ink!=null&&ink.Strokes.Count>0)ink.Strokes.RemoveAt(ink.Strokes.Count-1);}
  void PlaceControls() {
    if(drawing==null||ink==null||confirm==null||controls==null)return;
    bool any=pointer.HasValue||ink.Strokes.Count>0;confirm.IsEnabled=undo.IsEnabled=any&&!confirming;
    var b=pointer.HasValue?new Rect(Selection.X,Selection.Y,Selection.Width,Selection.Height):
      any?ink.Strokes.GetBounds():new Rect(0,0,0,0);
    double sx=layout.ActualWidth/frame.PixelWidth,sy=layout.ActualHeight/frame.PixelHeight;
    double x=Math.Max(5,Math.Min(layout.ActualWidth-controls.ActualWidth-5,b.Right*sx+8));
    double y=b.Bottom*sy+8;
    if(y+controls.ActualHeight>layout.ActualHeight)y=b.Top*sy-controls.ActualHeight-8;
    controls.Margin=new Thickness(x,Math.Max(5,y),0,0);
  }
  async void Confirm() {
    if(confirming || drawing==null || (!pointer.HasValue&&ink.Strokes.Count==0))return;
    confirming=true;ink.EditingMode=InkCanvasEditingMode.None;confirm.IsEnabled=undo.IsEnabled=false;
    int revision=generation;
    try {
      var stop=audio.Stop(true);audio=null;
      var crop=pointer.HasValue?Selection:PenScreen.Crop(frame,ink.Strokes);
      if(pointer.HasValue) {
        var at=pointer.Value;
        var dots=new StylusPointCollection();
        dots.Add(new StylusPoint(at.X-screen.X,at.Y-screen.Y));
        ink.Strokes.Add(new Stroke(dots,new DrawingAttributes{Color=Colors.Crimson,Width=10,Height=10}));
      }
      png=PenScreen.Compose(frame,ink.Strokes,crop);
      double sx=screen.Width/Math.Max(1,layout.ActualWidth),sy=screen.Height/Math.Max(1,layout.ActualHeight);
      int width=Math.Min(screen.Width,(int)Math.Ceiling(330*sx)),height=Math.Min(screen.Height,(int)Math.Ceiling(170*sy));
      int left=screen.Left+crop.X+crop.Width+8,top=screen.Top+crop.Y+crop.Height+8;
      replyBounds=new Drawing.Rectangle(Math.Max(screen.Left,Math.Min(screen.Right-width,left)),
        Math.Max(screen.Top,Math.Min(screen.Bottom-height,top)),width,height);
      var old=drawing;drawing=null;old.Content=null;old.Close();ink=null;frame=null;controls=null;layout=null;
      confirm=undo=null;recordingHint=null;
      BuildReply(crop.Width);
      byte[] recorded;
      try{recorded=await stop;}
      catch(PenRecorderNotReleased){
        if(revision==generation){response.Text="本地录音未确认停止，未发送此次批注。";png=null;}return;
      }
      catch{recorded=null;}
      if(revision!=generation)return;
      wav=recorded;
      if(pointer.HasValue){
        OfferRetry(wav!=null&&wav.Length>0?"已录音。确认发送截图和语音，或输入文字替换语音。":"请核对截图，填写问题后发送。",true);
        return;
      }
      if(wav==null||wav.Length==0){OfferRetry("没有可用的录音，可以补写问题后发送。",true);return;}
      Send();
    } catch(Exception) {if(revision==generation){Close();notice("圈画图像无法生成，请重新圈画");}}
  }
  void BuildReply(int cropWidth) {
    var w=reply=Floating("Reduction 圈旁批注");
    var rows=new DockPanel{Margin=new Thickness(8)};
    var close=ActionButton("×","关闭批注结果",Close);close.HorizontalAlignment=HorizontalAlignment.Right;
    DockPanel.SetDock(close,Dock.Top);rows.Children.Add(close);
    var row=new DockPanel();DockPanel.SetDock(row,Dock.Bottom);rows.Children.Add(row);
    retry=ActionButton("发送","发送批注",Send);retry.Visibility=Visibility.Collapsed;
    DockPanel.SetDock(retry,Dock.Right);row.Children.Add(retry);
    correction=new TextBox{Visibility=Visibility.Collapsed,MaxLength=8192,MinWidth=100,VerticalContentAlignment=VerticalAlignment.Center};
    AutomationProperties.SetName(correction,"补充或修正问题");row.Children.Add(correction);
    var thumbnail=new BitmapImage();
    using(var buffer=new MemoryStream(png,false)) {
      thumbnail.BeginInit();thumbnail.CacheOption=BitmapCacheOption.OnLoad;
      thumbnail.DecodePixelWidth=Math.Min(192,cropWidth);thumbnail.StreamSource=buffer;thumbnail.EndInit();thumbnail.Freeze();
    }
    var preview=new Image{Source=thumbnail,Width=92,MaxHeight=100,Margin=new Thickness(0,0,8,0),Stretch=Stretch.Uniform};
    AutomationProperties.SetName(preview,"本次提交的圈画截图");DockPanel.SetDock(preview,Dock.Left);rows.Children.Add(preview);
    response=new TextBox{Text="正在准备批注…",IsReadOnly=true,TextWrapping=TextWrapping.Wrap,BorderThickness=new Thickness(0),
      VerticalScrollBarVisibility=ScrollBarVisibility.Auto,Background=Brushes.White,Foreground=Brushes.Black};
    AutomationProperties.SetName(response,"本次圈画批注结果");rows.Children.Add(response);
    w.Content=rows;w.Closed+=delegate{if(reply==w){reply=null;Close();}};
    w.PreviewKeyDown+=delegate(object sender,KeyEventArgs e){if(e.Key==Key.Escape){e.Handled=true;Close();}};
    w.SourceInitialized+=delegate{PenScreen.Place(w,replyBounds);};w.Show();PenScreen.Place(w,replyBounds);
  }
  void OfferRetry(string message,bool allowEdit) {
    response.Text=message;editBeforeRetry=allowEdit;
    correction.Visibility=allowEdit?Visibility.Visible:Visibility.Collapsed;
    retry.Content=allowEdit?"发送":"重试";retry.Visibility=Visibility.Visible;
    if(allowEdit)correction.Focus();
  }
  static string Field(Dictionary<string,object> obj,string key) {
    object value;return obj.TryGetValue(key,out value)?value as string:null;
  }
  async void Send() {
    if(sending||reply==null||png==null)return;
    if(editBeforeRetry) {
      string edited=correction.Text.Trim();
      if(edited.Length>0){submittedText=edited;wav=null;}
      else if(!pointer.HasValue||wav==null||wav.Length==0){response.Text="请输入要问的问题";correction.Focus();return;}
    }
    sending=true;editBeforeRetry=false;retry.Visibility=correction.Visibility=Visibility.Collapsed;
    int revision=generation;response.Text="正在发送圈画批注…";
    try {
      var data=new Dictionary<string,object>{{"action",pollOnly?"status":"submit"},{"id",id}};
      if(!pollOnly) {
        data.Add("png",Convert.ToBase64String(png));
        if(submittedText!=null)data.Add("text",submittedText);
        else data.Add("wav",Convert.ToBase64String(wav));
      }
      var answer=await request(data);
      while(revision==generation && reply!=null) {
        if(Field(answer,"id")!=id)throw new InvalidOperationException("批注回执不匹配");
        var state=Field(answer,"state");
        if(state=="done"){response.Text=Field(answer,"text")??"";wav=null;png=null;return;}
        if(state=="needs-text"){
          pollOnly=false;correction.Text=Field(answer,"text")??"";
          OfferRetry(Field(answer,"message")??"语音未能识别，可补写问题后发送。",true);return;
        }
        if(state=="error"){response.Text=Field(answer,"message")??"批注未完成";return;}
        if(state!="processing"&&state!="sent")throw new InvalidOperationException("批注状态无法识别");
        pollOnly=true;
        response.Text=state=="sent"?"已发送，正在等待回答…":"正在处理圈画批注…";
        await Task.Delay(750);
        if(revision!=generation || reply==null)return;
        answer=await request(new Dictionary<string,object>{{"action","status"},{"id",id}});
      }
    } catch(UnauthorizedAccessException e) {if(revision==generation && reply!=null)response.Text=e.Message;}
    catch(Exception) {if(revision==generation && reply!=null)OfferRetry("未能取得批注回执，请重试。",false);}
    finally {if(revision==generation)sending=false;}
  }
  public void Close() {
    ++generation;entering=false;started=false;confirming=false;sending=false;editBeforeRetry=false;pollOnly=false;
    rawOwner=IntPtr.Zero;rawStroke=null;ignoreStroke=false;pendingInk.Clear();
    pointer=null; pointerActive=false; selectionBox=null;dragStart=null;Selection=Int32Rect.Empty;
    if(audio!=null) {
      var pending=audio.Stop(false);
      pending.ContinueWith(task=>{var ignored=task.Exception;},TaskContinuationOptions.OnlyOnFaulted);
      audio=null;
    }
    var d=drawing;drawing=null;if(d!=null){d.Content=null;d.Close();}
    var w=reply;reply=null;if(w!=null){w.Content=null;w.Close();}
    confirm=undo=retry=null;correction=response=null;recordingHint=null;
    frame=null;ink=null;png=null;wav=null;submittedText=null;id=null;controls=null;layout=null;
  }
}
