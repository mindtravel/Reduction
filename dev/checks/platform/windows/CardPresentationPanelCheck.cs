using System;
using System.IO;
using System.Reflection;
using System.Windows;
using System.Windows.Threading;

// Exercise the installed panel's WebView2 configuration using a disposable profile and loopback app.
class CardPresentationPanelCheck {
    [STAThread] static int Main(string[] args) {
        if (args.Length != 3) return 2;
        var address = new Uri(args[1]);
        if (!address.IsLoopback || address.Scheme != "http") return 2;
        string profile = Path.GetFullPath(args[2]);
        Directory.CreateDirectory(profile);
        var app = new Application();
        var type = Assembly.LoadFrom(Path.GetFullPath(args[0])).GetType("Panel",true);
        var panel = Activator.CreateInstance(type);
        var privateInstance = BindingFlags.Instance | BindingFlags.NonPublic;
        type.GetField("SizeFile").SetValue(panel,Path.Combine(profile,"size.txt"));
        type.GetField("Place").SetValue(panel,new Func<double,double,Point>((w,h) => new Point(-10000,-10000)));
        int status = 1;
        app.Startup += delegate {
            try {
                type.GetMethod("Build",privateInstance).Invoke(panel,new object[]{address.AbsoluteUri,profile});
                var window = (Window)type.GetField("host",privateInstance).GetValue(panel);
                window.Width = 1050; window.Height = 750; window.Left = -10000; window.Top = -10000;
                window.ShowActivated = false; window.ShowInTaskbar = false; window.Show();
                var timer = new DispatcherTimer {Interval=TimeSpan.FromMilliseconds(150)};
                timer.Tick += delegate {
                    if (!File.Exists(Path.Combine(profile,"done"))) return;
                    timer.Stop();status=0;type.GetMethod("Close").Invoke(panel,null);app.Shutdown();
                };
                timer.Start();
            } catch (Exception e) { Console.Error.WriteLine(e);app.Shutdown(); }
        };
        app.Run();
        return status;
    }
}
