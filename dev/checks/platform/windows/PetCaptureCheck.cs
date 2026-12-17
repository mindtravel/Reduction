using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

// The native protocol client talks only to this synthetic loopback server; no microphone is opened.
static class PetCaptureCheck {
  sealed class Fixture : IDisposable {
    readonly TcpListener server = new TcpListener(IPAddress.Loopback,0);
    readonly JavaScriptSerializer json = new JavaScriptSerializer();
    readonly Dictionary<string,Dictionary<string,object>> captures = new Dictionary<string,Dictionary<string,object>>();
    volatile bool stopped;
    public readonly string Origin;
    public volatile int Owners, Beginnings, Commits, Closes, CloseRequests, Renews, Prepares;
    public volatile string LastPurpose, LastPreparePurpose;
    public volatile bool HoldPrepare, RejectClose, Opening, FailOnRenew, FailOnRelease, Streaming;
    public volatile string RejectBegin, FailReason = "SpeakerBusy";
    public readonly ManualResetEvent PrepareArrived = new ManualResetEvent(false);
    public readonly ManualResetEvent ReleasePrepare = new ManualResetEvent(false);
    int inOwner;
    bool closed;
    string owner;
    public Fixture() {
      server.Start(); Origin="http://127.0.0.1:"+((IPEndPoint)server.LocalEndpoint).Port;
      new Thread(delegate() {
        while(!stopped) try { using(var client=server.AcceptTcpClient()) Serve(client); }
        catch(SocketException) { if(!stopped)throw; }
      }) {IsBackground=true}.Start();
    }
    void Serve(TcpClient client) {
      client.ReceiveTimeout=client.SendTimeout=4000;
      using(var stream=client.GetStream()) using(var reader=new StreamReader(stream,Encoding.UTF8,false,1024,true)) {
        string first=reader.ReadLine(),line;int length=0;
        while(!String.IsNullOrEmpty(line=reader.ReadLine())) if(line.StartsWith("Content-Length:",StringComparison.OrdinalIgnoreCase))length=Int32.Parse(line.Substring(15).Trim());
        char[] chars=new char[length];int used=0;
        while(used<length){int n=reader.Read(chars,used,length-used);if(n<=0)throw new IOException("Short body");used+=n;}
        var body=json.Deserialize<Dictionary<string,object>>(new string(chars));
        string path=first.Split(' ')[1];
        object result;
        if(path=="/capture/v2/owners") {
          Owners++;inOwner=0;closed=false;captures.Clear();owner=(string)body["ownerId"];
          result=new {protocol=2,epoch="fixture-epoch",ownerId=owner,token="fixture-token",sources=new[]{"HostMicrophone","BrowserStream"}};
        } else {
          Dictionary<string,object> capture=null;
          if(body.ContainsKey("captureId"))captures.TryGetValue((string)body["captureId"],out capture);
          string action=body.ContainsKey("action")?(string)body["action"]:"Renew";
          if(action=="Renew") {
            Renews++;
            if(Opening && FailOnRenew) foreach(var active in captures.Values) {
              active["state"]="Released";active["decision"]="Discarded";active["reason"]=FailReason;
              active["error"]=FailReason;
            }
          }
          if(action=="Begin") {
            if(RejectBegin!=null){Write(stream,new {error=RejectBegin},400);return;}
            if(closed||++inOwner>128)throw new InvalidOperationException("Owner rotation was not performed");
            LastPurpose=(string)body["purpose"]; Beginnings++;
            capture=new Dictionary<string,object>{{"id",body["captureId"]},{"state",Opening?"Opening":"Recording"},{"decision","Undecided"},{"streaming",Streaming}};
            captures.Add((string)body["captureId"],capture);
          } else if(action=="PrepareSend") {
            if(HoldPrepare){PrepareArrived.Set();if(!ReleasePrepare.WaitOne(5000))throw new Exception("Prepare fixture was not released");}
            Prepares++; LastPreparePurpose=body.ContainsKey("purpose")?(string)body["purpose"]:null;
            capture["state"]="Released";capture["audioReady"]=true;
          }
          else if(action=="CommitSend") {
            if(!Object.Equals(capture["decision"],"Submitted")){Commits++;capture["decision"]="Submitted";capture["submissionId"]=Guid.NewGuid().ToString();}
          } else if(action=="Discard") {
            if(capture!=null) {
              capture["state"]="Released";capture["decision"]="Discarded";
              capture["reason"]=FailOnRelease?"SpeakerBusy":"UserCancelled";
            }
          }
          else if(action=="CloseOwner") {
            CloseRequests++;
            if(RejectClose){Write(stream,new {error="ServiceUnavailable"},503);return;}
            Closes++;closed=true;
            foreach(var item in captures.Values) if(!Object.Equals(item["decision"],"Submitted")){item["state"]="Released";item["decision"]="Discarded";}
          }
          result=new {epoch="fixture-epoch",ownerId=owner,closed=closed,released=closed,capture=capture,captures=new List<Dictionary<string,object>>(captures.Values)};
        }
        Write(stream,result,200);
      }
    }
    void Write(Stream stream,object value,int status) {
      byte[] data=Encoding.UTF8.GetBytes(json.Serialize(value));
      byte[] header=Encoding.ASCII.GetBytes("HTTP/1.1 "+status+" "+(status==200?"OK":"Unavailable")+"\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: "+data.Length+"\r\n\r\n");
      stream.Write(header,0,header.Length);stream.Write(data,0,data.Length);
    }
    public void Dispose(){stopped=true;ReleasePrepare.Set();server.Stop();}
  }
  static void Wait(Func<bool> ready,string why) {
    var timer=Stopwatch.StartNew();
    while(!ready()){if(timer.ElapsedMilliseconds>6000)throw new Exception(why);Thread.Sleep(2);}
  }
  static void CallFinish(Type type, object client, bool send, bool dictate) {
    type.GetMethod("Finish",new[]{typeof(bool),typeof(bool)}).Invoke(client,new object[]{send,dictate});
  }

  static void VerifyTerminalFeedback(Type type) {
    using(var server=new Fixture { Opening=true, FailOnRenew=true, FailReason="SpeakerBusy" }) {
      int messages=0; string last=null;
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{Interlocked.Increment(ref messages);last=m;})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>messages>0,"SpeakerBusy on renew gave no feedback");
        Thread.Sleep(200);
        if(messages!=1 || String.IsNullOrEmpty(last) || !last.Contains("扬声器") || last.Contains("SpeakerBusy"))
          throw new Exception("SpeakerBusy on renew must be shown once in plain words: messages="+messages+" last="+last);
        if(server.Commits!=0) throw new Exception("SpeakerBusy on renew submitted audio");
      }
    }
    using(var server=new Fixture { Opening=true, FailOnRelease=true }) {
      int messages=0; string last=null;
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{Interlocked.Increment(ref messages);last=m;})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>server.Beginnings>0,"Opening capture did not send Begin");
        CallFinish(type,client,true,false);
        Wait(()=>messages>0,"SpeakerBusy on release gave no feedback");
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"SpeakerBusy on release stayed active");
        Thread.Sleep(200);
        if(messages!=1 || String.IsNullOrEmpty(last) || !last.Contains("扬声器") || last.Contains("SpeakerBusy"))
          throw new Exception("SpeakerBusy on release must use the same single plain feedback: messages="+messages+" last="+last);
        if(server.Commits!=0) throw new Exception("SpeakerBusy on release submitted audio");
      }
    }
    using(var server=new Fixture { Opening=true, FailOnRenew=true, FailReason="OpenFailed" }) {
      int messages=0; string last=null;
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{Interlocked.Increment(ref messages);last=m;})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>messages>0,"OpenFailed gave no feedback");
        Thread.Sleep(150);
        if(messages!=1 || String.IsNullOrEmpty(last) || !last.Contains("麦克风") || last.Contains("OpenFailed"))
          throw new Exception("OpenFailed must be shown once in plain words: messages="+messages+" last="+last);
      }
    }
    using(var server=new Fixture { RejectBegin="Busy" }) {
      int messages=0; string last=null;
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{Interlocked.Increment(ref messages);last=m;})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>messages>0,"Busy rejection gave no feedback");
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"Busy rejection stayed active");
        Thread.Sleep(150);
        if(messages!=1 || String.IsNullOrEmpty(last) || !last.Contains("录音") || last.Contains("Busy"))
          throw new Exception("Busy rejection must be shown once in plain words: messages="+messages+" last="+last);
        if(server.Beginnings!=0 || server.Commits!=0) throw new Exception("Busy rejection created or submitted a capture");
      }
    }
    using(var server=new Fixture { Opening=true }) {
      int messages=0;
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{Interlocked.Increment(ref messages);})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>server.Beginnings>0,"Opening capture did not send Begin");
        CallFinish(type,client,true,false);
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"early release stayed active");
        Thread.Sleep(200);
        if(messages!=0 || server.Commits!=0) throw new Exception("early release must cancel quietly without committing");
      }
    }
    using(var server=new Fixture()) {
      var messages=new List<string>();
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{lock(messages)messages.Add(m);})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>(bool)type.GetProperty("Listening").GetValue(client,null),"PrepareSend fixture did not start recording");
        server.HoldPrepare=true;
        CallFinish(type,client,true,false);
        if(!server.PrepareArrived.WaitOne(3000))throw new Exception("PrepareSend was not pending");
        int before; lock(messages)before=messages.Count;
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        int after; string reason=null; lock(messages){after=messages.Count;if(after>0)reason=messages[messages.Count-1];}
        if(after!=before+1 || String.IsNullOrEmpty(reason) || !reason.Contains("收尾") || reason.Contains("Active"))
          throw new Exception("A new press while the previous round is closing must give one plain reason: before="+before+" after="+after+" reason="+reason);
        if(server.Beginnings!=1)throw new Exception("A new press while closing started a second capture");
        server.ReleasePrepare.Set();
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"Closing capture did not finish");
        if(server.Commits!=1 || server.Beginnings!=1)throw new Exception("Second press changed the closing round's single submission");
      }
    }
    Console.WriteLine("PASS capture rejections, startup failures and release receipts share one plain single notice; slow closing gives a reason; early cancel is quiet");
  }
  static void VerifyBothVoiceModes(Type type) {
    using(var server=new Fixture()) {
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{})})) {
        foreach(bool dictate in new[]{true,false}) {
          type.GetMethod("Begin").Invoke(client,new object[]{dictate});
          Wait(()=>(bool)type.GetProperty("Listening").GetValue(client,null),"Voice mode did not start");
          if(server.LastPurpose!=(dictate?"Dictation":"Chat"))throw new Exception("Wrong capture destination for "+(dictate?"dictation":"talk"));
          CallFinish(type,client,true,dictate);
          CallFinish(type,client,true,dictate);
          Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"Voice mode did not finish");
          if(server.LastPreparePurpose!=(dictate?"Dictation":"Chat"))
            throw new Exception("Finish lost the voice destination: "+server.LastPreparePurpose);
        }
        Thread.Sleep(100);
        if(server.Beginnings!=2 || server.Commits!=2 || server.Owners<1)throw new Exception("Each voice mode must start once and commit once");
      }
    }
    Console.WriteLine("PASS talk and dictate each start once, commit once and keep their own destination");
    VerifyPurposeOnFinish(type);
  }
  static void VerifyPurposeOnFinish(Type type) {
    using(var server=new Fixture { Streaming=true }) {
      var messages=new List<string>();
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{lock(messages)messages.Add(m);})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{false});
        Wait(()=>(bool)type.GetProperty("Listening").GetValue(client,null),"Purpose fixture did not start recording");
        if(server.LastPurpose!="Chat")throw new Exception("Unexpected Begin purpose "+server.LastPurpose);
        type.GetMethod("SetDictate").Invoke(client,new object[]{true});
        lock(messages) {
          if(messages.Count==0 || !messages[messages.Count-1].Contains("放进剪贴板") || messages[messages.Count-1].Contains("整理成文字"))
            throw new Exception("Switching to dictation did not show the streaming clipboard notice: "+(messages.Count==0?"":messages[messages.Count-1]));
        }
        type.GetMethod("SetDictate").Invoke(client,new object[]{false});
        lock(messages) {
          if(messages.Count==0 || !messages[messages.Count-1].Contains("松开发送"))
            throw new Exception("Switching back to talk did not show the send notice: "+(messages.Count==0?"":messages[messages.Count-1]));
        }
        if(server.Beginnings!=1 || server.Prepares!=0 || server.Commits!=0)
          throw new Exception("Visible mode switch sent a backend command");
        CallFinish(type,client,true,true);
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"Purpose fixture did not finish");
        if(server.LastPreparePurpose!="Dictation")
          throw new Exception("Finish did not send the final dictation purpose: "+server.LastPreparePurpose);
        if(server.Commits!=1 || server.Beginnings!=1)throw new Exception("Purpose finish did not commit exactly once");
      }
    }
    using(var server=new Fixture()) {
      using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(a=>a()),new Action<string>(m=>{})})) {
        type.GetMethod("Begin").Invoke(client,new object[]{true});
        Wait(()=>(bool)type.GetProperty("Listening").GetValue(client,null),"Dictation fixture did not start recording");
        CallFinish(type,client,true,false);
        Wait(()=>!(bool)type.GetProperty("Active").GetValue(client,null),"Dictation fixture did not finish");
        if(server.LastPreparePurpose!="Chat")
          throw new Exception("Finish did not send the final talk purpose: "+server.LastPreparePurpose);
        if(server.Commits!=1 || server.Beginnings!=1)throw new Exception("Purpose switch did not commit exactly once");
      }
    }
    Console.WriteLine("PASS visible mode switches stay local and Finish settles the final purpose in PrepareSend");
  }

  static int Main(string[] args) {
    try {
      var assembly=Assembly.LoadFrom(Path.GetFullPath(args[0]));var type=assembly.GetType("PetCaptureClient",true);
      var errors=new List<string>();
      using(var server=new Fixture()) {
        var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(action=>action()),new Action<string>(message=>{lock(errors)errors.Add(message);})});
        using(client) {
          Action begin=()=>type.GetMethod("Begin").Invoke(client,new object[]{false});
          Action finish=()=>CallFinish(type,client,true,false);
          Func<bool> listening=()=> (bool)type.GetProperty("Listening").GetValue(client,null);
          Func<bool> active=()=> (bool)type.GetProperty("Active").GetValue(client,null);
          for(int i=0;i<140;i++){
            begin();Wait(listening,"Native capture did not become ready at round "+i);finish();finish();
            Wait(()=>!active(),"Native capture did not finish at round "+i);
          }
          if(server.Beginnings!=140||server.Commits!=140||server.Owners<2)throw new Exception("Native owner rotation or exactly-once submission failed");
          Console.WriteLine("PASS 140 native captures; owner rotated before capacity and duplicate release did not duplicate submission");
          begin();Wait(listening,"Final synthetic recording did not start");
          server.HoldPrepare=true;
          finish();
          if(!server.PrepareArrived.WaitOne(3000))throw new Exception("PrepareSend was not pending");
          var blocked=new ManualResetEvent(false);var release=new ManualResetEvent(false);
          int workerMax,ioMax,workerMin,ioMin;
          ThreadPool.GetMaxThreads(out workerMax,out ioMax);ThreadPool.GetMinThreads(out workerMin,out ioMin);
          if(!ThreadPool.SetMinThreads(1,1)||!ThreadPool.SetMaxThreads(1,1))throw new Exception("Cannot constrain test worker pool");
          ThreadPool.QueueUserWorkItem(delegate{blocked.Set();release.WaitOne();});
          if(!blocked.WaitOne(3000))throw new Exception("Test ThreadPool did not block");
          var done=new ManualResetEvent(false);bool acknowledged=false;
          type.GetMethod("Quit").Invoke(client,new object[]{new Action<bool>(value=>{acknowledged=value;done.Set();})});
          server.ReleasePrepare.Set();
          if(!done.WaitOne(3000)||!acknowledged||server.Closes<2)throw new Exception("Dedicated native control failed to close its owner");
          if(server.Commits!=140)throw new Exception("Exiting sent uncommitted audio");
          release.Set();
          ThreadPool.SetMaxThreads(workerMax,ioMax);ThreadPool.SetMinThreads(workerMin,ioMin);
          Console.WriteLine("PASS native quit interrupts pending PrepareSend with the ordinary ThreadPool blocked; no late CommitSend and owner release confirmed");
        }
      }
      using(var server=new Fixture {RejectClose=true}) {
        using(var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(action=>action()),new Action<string>(message=>{})})) {
          type.GetMethod("Begin").Invoke(client,new object[]{false});
          Wait(()=>(bool)type.GetProperty("Listening").GetValue(client,null),"Failed-close fixture did not start recording");
          int renewals=server.Renews;
          var done=new ManualResetEvent(false);bool acknowledged=true;var elapsed=Stopwatch.StartNew();
          type.GetMethod("Quit").Invoke(client,new object[]{new Action<bool>(value=>{acknowledged=value;done.Set();})});
          if(!done.WaitOne(10000)||acknowledged||server.CloseRequests!=1||server.Renews!=renewals||server.Commits!=0)
            throw new Exception("Failed close did not stop renewal and report unconfirmed resource release");
          if(elapsed.ElapsedMilliseconds<7500)throw new Exception("Failed close skipped its lease cleanup budget");
          Console.WriteLine("PASS failed close stops renewal, discards send intent and reports unconfirmed release after {0} ms",elapsed.ElapsedMilliseconds);
        }
      }
      VerifyBothVoiceModes(type);
      VerifyTerminalFeedback(type);
      return 0;
    } catch(Exception error){Console.Error.WriteLine(error);return 1;}
  }
}
