// Part of ReductionPet.exe (--read). Kept in its own file because it alone needs the Windows Runtime
// references; pet.cs finds it by name.
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

partial class Pet {
  // The words a window shows and where each line sits, read from its picture on this computer.
  // For windows that describe none of their controls, this is what there is to go by: what is
  // written and where, not what can be pressed.
  //   ReductionPet.exe --read --window <id> [--left <n> --top <n> --scale <n>]
  // Prints one line per line of writing: "x y text", x and y being the middle of the line in the
  // picture the caller was shown (--left --top say where that picture starts on the screen and
  // --scale how much it was shrunk). Values are base64 of their UTF-8 text.
  static class WindowText {
    [StructLayout(LayoutKind.Sequential)] struct Box { public int L, T, R, B; }
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr h, out Box r);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr h, IntPtr dc, uint flags);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    static T Wait<T>(global::Windows.Foundation.IAsyncOperation<T> work) {
      while (work.Status == global::Windows.Foundation.AsyncStatus.Started) Thread.Sleep(2);
      return work.GetResults();
    }
    public static int Run(string[] args) {
      SetProcessDPIAware();
      var given = new Dictionary<string, string>();
      try { for (int i = 1; i + 1 < args.Length; i += 2) given[args[i]] = Encoding.UTF8.GetString(Convert.FromBase64String(args[i + 1])); }
      catch (FormatException) { return 2; }
      Func<string, double, double> number = (name, otherwise) => { string v; double n; return given.TryGetValue(name, out v) && double.TryParse(v, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out n) ? n : otherwise; };
      IntPtr window = (IntPtr)(long)number("--window", 0);
      Box frame;
      if (window == IntPtr.Zero || !IsWindow(window) || !GetWindowRect(window, out frame) || frame.R - frame.L < 8 || frame.B - frame.T < 8) return 2;
      int width = frame.R - frame.L, height = frame.B - frame.T;
      byte[] pixels;
      using (var bitmap = new System.Drawing.Bitmap(width, height, System.Drawing.Imaging.PixelFormat.Format32bppPArgb)) {
        using (var g = System.Drawing.Graphics.FromImage(bitmap)) { IntPtr dc = g.GetHdc(); PrintWindow(window, dc, 2); g.ReleaseHdc(dc); }
        var data = bitmap.LockBits(new System.Drawing.Rectangle(0, 0, width, height), System.Drawing.Imaging.ImageLockMode.ReadOnly, System.Drawing.Imaging.PixelFormat.Format32bppPArgb);
        pixels = new byte[data.Stride * height]; Marshal.Copy(data.Scan0, pixels, 0, pixels.Length); bitmap.UnlockBits(data);
      }
      var engine = global::Windows.Media.Ocr.OcrEngine.TryCreateFromUserProfileLanguages();
      if (engine == null) return 3;
      var writer = new global::Windows.Storage.Streams.DataWriter(); writer.WriteBytes(pixels);
      var picture = global::Windows.Graphics.Imaging.SoftwareBitmap.CreateCopyFromBuffer(writer.DetachBuffer(),
        global::Windows.Graphics.Imaging.BitmapPixelFormat.Bgra8, width, height, global::Windows.Graphics.Imaging.BitmapAlphaMode.Premultiplied);
      var read = Wait(engine.RecognizeAsync(picture));
      double left = number("--left", frame.L), top = number("--top", frame.T), scale = number("--scale", 1); if (scale <= 0) scale = 1;
      var found = new List<KeyValuePair<long, string>>();
      foreach (var line in read.Lines) {
        double l = double.MaxValue, t = double.MaxValue, r = 0, b = 0;
        foreach (var word in line.Words) { var at = word.BoundingRect; l = Math.Min(l, at.X); t = Math.Min(t, at.Y); r = Math.Max(r, at.X + at.Width); b = Math.Max(b, at.Y + at.Height); }
        if (r <= l) continue;
        // This engine puts a space between every Chinese character; spaces between Latin words stay.
        var text = new StringBuilder();
        foreach (var word in line.Words) { if (text.Length > 0 && word.Text.Length > 0 && word.Text[0] < 0x2E80 && text[text.Length - 1] < 0x2E80) text.Append(' '); text.Append(word.Text); }
        int x = (int)Math.Round((frame.L + (l + r) / 2 - left) * scale), y = (int)Math.Round((frame.T + (t + b) / 2 - top) * scale);
        found.Add(new KeyValuePair<long, string>((long)y * 100000 + x, x + " " + y + " " + text));
      }
      found.Sort((one, other) => one.Key.CompareTo(other.Key));
      var output = new StringBuilder();
      foreach (var line in found) output.Append(line.Value).Append('\n');
      using (var stdout = Console.OpenStandardOutput()) { byte[] bytes = Encoding.UTF8.GetBytes(output.ToString()); stdout.Write(bytes, 0, bytes.Length); }
      return 0;
    }
  }
}
