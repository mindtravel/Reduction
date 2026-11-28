using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Security.Cryptography;
using System.Web.Script.Serialization;
using System.Collections.Generic;

// Implements only the package launch probes; never loads application data or devices.
class WindowsBackendFixture {
  static string Hash(byte[] bytes) { using (var sha = SHA256.Create()) return BitConverter.ToString(sha.ComputeHash(bytes)).Replace("-", "").ToLowerInvariant(); }
  static void Main(string[] args) {
    int port = Int32.Parse(args[args.Length - 1]);
    string bundle = Path.GetFullPath(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "../../../.."));
    var json = new JavaScriptSerializer();
    byte[] bytes = File.ReadAllBytes(Path.Combine(bundle, "release-manifest.json"));
    var manifest = json.Deserialize<Dictionary<string, object>>(Encoding.UTF8.GetString(bytes));
    string identity = json.Serialize(new {
      releaseId = manifest["releaseId"], sourceVersion = manifest["sourceVersion"],
      desktopJarSha256 = Hash(File.ReadAllBytes(Path.Combine(bundle, "lib/desktop.jar"))), manifestSha256 = Hash(bytes)
    });
    var listener = new TcpListener(IPAddress.Loopback, port);
    listener.Start();
    for (;;) using (var client = listener.AcceptTcpClient()) {
      client.ReceiveTimeout = 5000;
      using (var stream = client.GetStream()) {
        var reader = new StreamReader(stream, Encoding.ASCII, false, 1024, true);
        string first = reader.ReadLine();
        if (first == null) continue;
        string path = first.Split(' ')[1];
        string line; bool opaque = false;
        while (!String.IsNullOrEmpty(line = reader.ReadLine())) if (line.Equals("Origin: null", StringComparison.OrdinalIgnoreCase)) opaque = true;
        bool vendor = path.StartsWith("/gaze-webgazer/vendor/", StringComparison.Ordinal);
        bool denied = opaque && !vendor;
        string body = denied ? "denied" : path == "/runtime-identity.json" ? identity : "<html id='settingsSheet'>fixture</html>";
        byte[] content = Encoding.UTF8.GetBytes(body);
        string header = "HTTP/1.1 " + (denied ? "403 Forbidden" : "200 OK") + "\r\nContent-Type: " + (path.EndsWith(".json") ? "application/json" : "text/html") +
          "\r\nContent-Length: " + content.Length + "\r\nConnection: close\r\n" + (vendor ? "Access-Control-Allow-Origin: *\r\n" : "") + "\r\n";
        byte[] head = Encoding.ASCII.GetBytes(header);
        stream.Write(head, 0, head.Length); stream.Write(content, 0, content.Length);
      }
    }
  }
}
