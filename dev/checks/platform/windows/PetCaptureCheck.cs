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
    public volatile int Owners, Beginnings, Commits, Closes, CloseRequests, Renews;
    public volatile bool HoldPrepare, RejectClose;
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
          if(action=="Renew")Renews++;
          if(action=="Begin") {
            if(closed||++inOwner>128)throw new InvalidOperationException("Owner rotation was not performed");
            Beginnings++;
            capture=new Dictionary<string,object>{{"id",body["captureId"]},{"state","Recording"},{"decision","Undecided"}};
            captures.Add((string)body["captureId"],capture);
          } else if(action=="PrepareSend") {
            if(HoldPrepare){PrepareArrived.Set();if(!ReleasePrepare.WaitOne(5000))throw new Exception("Prepare fixture was not released");}
            capture["state"]="Released";capture["audioReady"]=true;
          }
          else if(action=="CommitSend") {
            if(!Object.Equals(capture["decision"],"Submitted")){Commits++;capture["decision"]="Submitted";capture["submissionId"]=Guid.NewGuid().ToString();}
          } else if(action=="Discard") { capture["state"]="Released";capture["decision"]="Discarded"; }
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
  static int Main(string[] args) {
    try {
      var assembly=Assembly.LoadFrom(Path.GetFullPath(args[0]));var type=assembly.GetType("PetCaptureClient",true);
      var errors=new List<string>();
      using(var server=new Fixture()) {
        var client=(IDisposable)Activator.CreateInstance(type,new object[]{server.Origin,new Action<Action>(action=>action()),new Action<string>(message=>{lock(errors)errors.Add(message);})});
        using(client) {
          Action begin=()=>type.GetMethod("Begin").Invoke(client,new object[]{false});
          Action finish=()=>type.GetMethod("Finish").Invoke(client,new object[]{true});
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
      return 0;
    } catch(Exception error){Console.Error.WriteLine(error);return 1;}
  }
}
