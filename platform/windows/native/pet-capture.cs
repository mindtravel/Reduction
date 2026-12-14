using System;
using System.Collections;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

enum PetCapturePhase { Idle, Opening, Recording, Finalizing, Failed, Quitting }

// A dedicated control thread owns protocol state. It never uses the general request ThreadPool.
sealed class PetCaptureClient : IDisposable {
  readonly string api;
  readonly Action<Action> dispatch;
  readonly Action<string> status;
  readonly BlockingCollection<Action> commands = new BlockingCollection<Action>();
  readonly JavaScriptSerializer json = new JavaScriptSerializer();
  readonly Thread control;
  volatile bool disposed, quitting, discardRequested, uncertainRelease;
  volatile PetCapturePhase phase;
  volatile string captureId;
  volatile bool streamingMode;
  string ownerId, epoch, token, mode;
  bool renewEnabled;
  long sequence;
  int ownerCaptures;
  DateTime lastRenew;

  public PetCaptureClient(string api, Action<Action> dispatch, Action<string> status) {
    this.api = api; this.dispatch = dispatch; this.status = status;
    control = new Thread(Work) { IsBackground = true, Name = "Reduction capture control" };
    control.Start();
  }
  public bool Active { get { return phase == PetCapturePhase.Opening || phase == PetCapturePhase.Recording || phase == PetCapturePhase.Finalizing; } }
  public bool Listening { get { return phase == PetCapturePhase.Recording; } }
  void Say(string text) { if (!disposed) dispatch(delegate { status(text); }); }
  void Queue(Action action) { if (!disposed) commands.Add(action); }

  public void Begin(bool dictate) {
    if (quitting || Active) return;
    string id = captureId = Guid.NewGuid().ToString();
    mode = dictate ? "Dictation" : "Chat";
    streamingMode = false;
    discardRequested = false;
    phase = PetCapturePhase.Opening;
    Queue(delegate {
      if (ownerId != null && ownerCaptures >= 100) {
        var closed = Command("CloseOwner",null,null);
        if (!Flag(closed,"released")) throw new InvalidOperationException("上一组录音资源未能释放");
        renewEnabled = false;
        ownerId = epoch = token = null;
      }
      Connect();
      Command("Begin", id, new Dictionary<string,object> { { "source", "HostMicrophone" }, { "purpose", mode } });
      ownerCaptures++;
      Observe(Renew());
    });
  }

  public void Finish(bool send) {
    if (quitting || !Active) return;
    if (send && phase == PetCapturePhase.Finalizing) return;
    string id = captureId;
    if (!send || phase != PetCapturePhase.Recording) discardRequested = true;
    phase = PetCapturePhase.Finalizing;
    Queue(delegate {
      if (id != captureId || ownerId == null) return;
      string receipt;
      var response = Command(discardRequested ? "Discard" : "PrepareSend", id, null, out receipt);
      var until = DateTime.UtcNow.AddSeconds(4);
      while (DateTime.UtcNow < until) {
        var item = Capture(response, id);
        string state = Value(item,"state"), decision = Value(item,"decision");
        if (state == "ReleaseFailed") throw new InvalidOperationException("录音资源未能释放");
        if (state == "Released") {
          if (decision == "Discarded") { Complete(id); return; }
          if (discardRequested) Command("Discard",id,null);
          else { Command("CommitSend",id,null); if (!streamingMode) Say("识别中…"); }
          Complete(id); return;
        }
        if (discardRequested && decision != "Discarded") Command("Discard",id,null);
        Thread.Sleep(100);
        response = quitting ? Request("/capture/v2/commands", Identity("GetReceipt",null).AddValue("receiptFor",receipt)) : Renew();
      }
      throw new InvalidOperationException("录音清理未确认，请稍后重试");
    });
  }

  public void Quit(Action<bool> complete) {
    if (quitting) return;
    discardRequested = true;
    if (captureId != null) uncertainRelease = true;
    quitting = true;
    renewEnabled = false;
    phase = PetCapturePhase.Quitting;
    var deadline = DateTime.UtcNow.AddSeconds(8);
    Queue(delegate {
      bool released = ownerId == null && !uncertainRelease;
      try {
        if (ownerId != null) {
          string receipt;
          var response = Command("CloseOwner",null,null,out receipt);
          while (!(released = Flag(response,"released")) && DateTime.UtcNow < deadline) {
            Thread.Sleep(100);
            response = Request("/capture/v2/commands", Identity("GetReceipt",null).AddValue("receiptFor",receipt));
          }
        } else if (uncertainRelease) while (DateTime.UtcNow < deadline && !disposed) Thread.Sleep(100);
      } catch { // Stop renewing even when the control response is lost; the backend lease owns recovery.
        while (DateTime.UtcNow < deadline && !disposed) Thread.Sleep(100);
      }
      if (!disposed) dispatch(delegate { complete(released); });
    });
  }

  void Complete(string id) {
    if (captureId != id) return;
    captureId = null;
    uncertainRelease = false;
    if (!quitting) phase = PetCapturePhase.Idle;
  }
  void Work() {
    while (!disposed) {
      try {
        Action action;
        if (commands.TryTake(out action,100)) action();
        if (renewEnabled && !quitting && DateTime.UtcNow-lastRenew >= TimeSpan.FromMilliseconds(phase == PetCapturePhase.Opening ? 100 : 1000)) Observe(Renew());
      } catch (Exception error) {
        bool hadCapture = captureId != null;
        // A confirmed failure must not leave an owned capture behind on the server.
        if (hadCapture && ownerId != null) {
          try { Command("Discard",captureId,null); } catch { }
        }
        renewEnabled = false;
        captureId = null;
        if (hadCapture) uncertainRelease = true;
        if (!quitting) { phase = PetCapturePhase.Failed; Say(Message(error.Message)); }
      }
    }
  }
  void Connect() {
    if (ownerId != null) {
      if (renewEnabled) return;
      // Reuse the still-leased owner after a failure; register anew only if the lease is gone.
      try { Renew(); renewEnabled = true; return; }
      catch { ownerId = epoch = token = null; }
    }
    ownerId = Guid.NewGuid().ToString(); sequence = 0; ownerCaptures = 0;
    var response = Request("/capture/v2/owners",new Dictionary<string,object> { {"protocol",2}, {"ownerId",ownerId}, {"kind","Pet"} });
    epoch = Value(response,"epoch"); token = Value(response,"token");
    if (String.IsNullOrEmpty(epoch) || String.IsNullOrEmpty(token)) throw new InvalidOperationException("录音协议响应无效");
    renewEnabled = true; lastRenew = DateTime.UtcNow;
  }
  Dictionary<string,object> Renew() {
    var response = Request("/capture/v2/owners/" + ownerId + "/renew",new Dictionary<string,object> { {"epoch",epoch}, {"token",token} });
    lastRenew = DateTime.UtcNow;
    return response;
  }
  void Observe(Dictionary<string,object> response) {
    if (captureId == null || quitting) return;
    var item = Capture(response,captureId);
    if (item == null) return;
    if (Flag(item,"streaming")) streamingMode = true;
    if (Value(item,"decision") == "Discarded" && Value(item,"state") == "Released") {
      string reason = Value(item,"reason");
      Complete(captureId);
      if (reason != "UserCancelled" && reason != "OwnerClosed") Say(Message(reason));
    } else if (Value(item,"state") == "Recording" && phase == PetCapturePhase.Opening) {
      phase = PetCapturePhase.Recording;
      if (streamingMode) Say(mode == "Dictation" ? "在听…松开后放进剪贴板" : "在听…松开发送");
      else Say(mode == "Dictation" ? "在听…松开后整理成文字，放进剪贴板" : "在听…松开发送");
    } else if (Value(item,"state") == "ReleaseFailed") throw new InvalidOperationException("录音资源未能释放");
  }
  Dictionary<string,object> Identity(string action, string id) {
    var body = new Dictionary<string,object> { {"ownerId",ownerId}, {"epoch",epoch}, {"token",token}, {"action",action} };
    if (id != null) body.Add("captureId",id);
    return body;
  }
  Dictionary<string,object> Command(string action,string id,Dictionary<string,object> fields) {
    string receipt; return Command(action,id,fields,out receipt);
  }
  Dictionary<string,object> Command(string action,string id,Dictionary<string,object> fields,out string receipt) {
    receipt = Guid.NewGuid().ToString();
    var body = Identity(action,id).AddValue("commandId",receipt).AddValue("sequence",++sequence);
    if (fields != null) foreach(var field in fields) body.Add(field.Key,field.Value);
    // A retry keeps the exact command identity; it cannot dispatch a second recording or submission.
    try { return Request("/capture/v2/commands",body); }
    catch (WebException) {
      try { return Request("/capture/v2/commands",body); }
      catch (WebException) {
        // Both attempts timed out. The command may have committed anyway, so ask for its receipt
        // instead of assuming failure. A missing receipt proves it never committed.
        try { return Request("/capture/v2/commands",Identity("GetReceipt",null).AddValue("receiptFor",receipt)); }
        catch (InvalidOperationException missing) {
          if (missing.Message == "ReceiptExpired") throw new InvalidOperationException("CommandNotCommitted",missing);
          throw;
        }
      }
    }
  }
  Dictionary<string,object> Request(string path, Dictionary<string,object> body) {
    var request = (HttpWebRequest)WebRequest.Create(api+path);
    request.Proxy = null; request.Method = "POST"; request.Timeout = request.ReadWriteTimeout = 1500;
    request.Headers.Add("X-Reduction","1"); request.ContentType = "application/json; charset=utf-8";
    byte[] data = Encoding.UTF8.GetBytes(json.Serialize(body)); request.ContentLength = data.Length;
    try {
      using(var stream=request.GetRequestStream()) stream.Write(data,0,data.Length);
      using(var response=request.GetResponse()) using(var reader=new StreamReader(response.GetResponseStream()))
        return json.Deserialize<Dictionary<string,object>>(reader.ReadToEnd());
    } catch(WebException error) {
      if(error.Response == null) throw;
      using(var response=error.Response) using(var reader=new StreamReader(response.GetResponseStream())) {
        var value=json.Deserialize<Dictionary<string,object>>(reader.ReadToEnd());
        throw new InvalidOperationException(Value(value,"error"));
      }
    }
  }
  static Dictionary<string,object> Capture(Dictionary<string,object> body,string id) {
    object value;
    if(body.TryGetValue("capture",out value)) { var item=value as Dictionary<string,object>; if(Value(item,"id")==id)return item; }
    if(body.TryGetValue("captures",out value)) foreach(var row in (IEnumerable)value) {
      var item=row as Dictionary<string,object>; if(Value(item,"id")==id)return item;
    }
    return null;
  }
  static string Value(Dictionary<string,object> body,string key) { object value; return body!=null && body.TryGetValue(key,out value) ? value as string : null; }
  static bool Flag(Dictionary<string,object> body,string key) { object value; return body.TryGetValue(key,out value) && Object.Equals(value,true); }
  static string Message(string code) {
    switch(code) {
      case "Busy": return "已有录音正在进行";
      case "NotConfigured": return "先点我一下，在面板的设置里填 API Key";
      case "RealtimeCredentialRequired": return "先在设置里填豆包 API 密钥";
      case "OpenFailed": case "UnsupportedSource": return "用不了麦克风";
      case "MicrophoneDisconnected": return "所选麦克风未连接";
      case "EmptyAudio": return "没有录到声音";
      case "SpeakerBusy": return "扬声器没能停下，请稍后再试";
      case "AlreadySubmitted": return "录音已发送";
      default: return "录音服务未能完成操作：" + code;
    }
  }
  public void Dispose() { disposed = true; renewEnabled = false; }
}

static class CaptureFields {
  public static Dictionary<string,object> AddValue(this Dictionary<string,object> fields,string key,object value) { fields.Add(key,value); return fields; }
}
