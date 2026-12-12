using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Interop;
using System.Windows.Threading;
using Microsoft.Win32.SafeHandles;

// Only the GAOMON M6 vendor collection supplies contact. MI_01 supplies the screen mapping.
internal sealed class M6RawPen : IDisposable
{
    const ushort Digitizer = 0x0d, Pen = 2, VendorPage = 0xff00, VendorUsage = 1;
    const int ReportSize = 12, MaxX = 50800, MaxY = 31750, MaxPressure = 16383;
    const uint Invalid = uint.MaxValue, DeviceName = 0x20000007, DeviceInfo = 0x2000000b, Preparsed = 0x20000005;
    const int HidSuccess = 0x00110000;
    const string VendorPath = "VID_256C&PID_0064&MI_00&COL01", PenPath = "VID_256C&PID_0064&MI_01";
    static readonly Guid HidDeviceClass = new Guid("4d1e55b2-f16f-11cf-88cb-001111000030");
    static readonly PropertyKey InstanceKey = new PropertyKey("78c34fc8-104a-4aca-9ea4-524d52996e57", 256);
    static readonly PropertyKey ContainerKey = new PropertyKey("8c7ed206-3f8a-4827-b3ab-ae9e1faefc6c", 2);

    readonly HwndSource target;
    readonly Action<IntPtr, Point, bool> sample;
    readonly Action<IntPtr> lost;
    readonly Action unavailable;
    readonly DispatcherTimer authorizationTimeout;
    IntPtr notification;
    Reader current, retiring;
    bool discover;
    long retryAfter;
    int retrySeconds;

    [StructLayout(LayoutKind.Sequential)]
    struct RawDevice { public IntPtr handle; public uint kind; }
    [StructLayout(LayoutKind.Sequential)]
    struct Rect { public int left, top, right, bottom; }
    [StructLayout(LayoutKind.Sequential)]
    struct DeviceBroadcast { public uint size, type, reserved; public Guid deviceClass; public ushort name; }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct PointerDevice {
        public uint orientation;
        public IntPtr handle;
        public int kind;
        public IntPtr monitor;
        public uint firstCursor;
        public ushort contacts;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 520)] public string product;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct PropertyKey {
        public Guid format;
        public uint id;
        public PropertyKey(string format, uint id) { this.format = new Guid(format); this.id = id; }
    }
    [StructLayout(LayoutKind.Sequential)]
    struct Overlap { public IntPtr status, count; public uint low, high; public IntPtr signal; }
    [StructLayout(LayoutKind.Explicit, Size = 72)]
    struct ValueCap {
        [FieldOffset(0)] public ushort page;
        [FieldOffset(2)] public byte report;
    }
    sealed class Device {
        public string path;
        public IntPtr pointer;
    }
    internal struct Input {
        public Point position;
        public Point? initialPosition;
        public bool contact;
        public bool first;
    }
    struct Delivery {
        public Point point;
        public bool down, badMapping;
    }

    [DllImport("user32.dll")] static extern uint GetRawInputDeviceList([Out] RawDevice[] devices, ref uint count, uint size);
    [DllImport("user32.dll", EntryPoint = "GetRawInputDeviceInfoW")] static extern uint GetDeviceInfo(IntPtr handle, uint command, [In, Out] byte[] data, ref uint size);
    [DllImport("user32.dll", EntryPoint = "GetRawInputDeviceInfoW", CharSet = CharSet.Unicode)] static extern uint GetDeviceName(IntPtr handle, uint command, StringBuilder value, ref uint size);
    [DllImport("user32.dll")] static extern bool GetPointerDevice(IntPtr handle, out PointerDevice info);
    [DllImport("user32.dll")] static extern bool GetPointerDeviceRects(IntPtr handle, out Rect tablet, out Rect display);
    [DllImport("user32.dll")] static extern bool GetPhysicalCursorPos(out Point point);
    [DllImport("user32.dll")] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr RegisterDeviceNotification(IntPtr recipient, ref DeviceBroadcast filter, uint flags);
    [DllImport("user32.dll")] static extern bool UnregisterDeviceNotification(IntPtr handle);
    [DllImport("cfgmgr32.dll", CharSet = CharSet.Unicode)] static extern uint CM_Get_Device_Interface_PropertyW(string path, ref PropertyKey key, out uint type, [Out] byte[] value, ref uint bytes, uint flags);
    [DllImport("cfgmgr32.dll", CharSet = CharSet.Unicode)] static extern uint CM_Locate_DevNodeW(out uint node, string instance, uint flags);
    [DllImport("cfgmgr32.dll", CharSet = CharSet.Unicode)] static extern uint CM_Get_DevNode_PropertyW(uint node, ref PropertyKey key, out uint type, [Out] byte[] value, ref uint bytes, uint flags);
    [DllImport("hid.dll")] static extern int HidP_GetCaps(byte[] prep, [Out] byte[] caps);
    [DllImport("hid.dll")] static extern int HidP_GetValueCaps(int kind, [Out] ValueCap[] caps, ref ushort count, byte[] prep);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern SafeFileHandle CreateFile(string path, uint access, uint share, IntPtr security, uint disposition, uint flags, IntPtr template);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool ReadFile(SafeFileHandle file, IntPtr data, uint length, out uint bytes, IntPtr overlap);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool GetOverlappedResult(SafeFileHandle file, IntPtr overlap, out uint bytes, bool wait);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool CancelIoEx(SafeFileHandle file, IntPtr overlap);

    internal M6RawPen(HwndSource window, Action<IntPtr, Point, bool> onSample, Action<IntPtr> onLost, Action onUnavailable)
    {
        target = window;
        sample = onSample;
        lost = onLost;
        unavailable = onUnavailable;
        authorizationTimeout = new DispatcherTimer(DispatcherPriority.Input, target.Dispatcher) { Interval = TimeSpan.FromSeconds(5) };
        authorizationTimeout.Tick += delegate { Dispose(); };
    }

    internal bool Start()
    {
        if (notification == IntPtr.Zero) {
            var filter = new DeviceBroadcast {
                size = (uint)Marshal.SizeOf(typeof(DeviceBroadcast)), type = 5, deviceClass = HidDeviceClass
            };
            notification = RegisterDeviceNotification(target.Handle, ref filter, 0);
            if (notification == IntPtr.Zero) return false;
            target.AddHook(HandleDeviceChange);
            DiscoverNow();
        }
        authorizationTimeout.Stop();
        authorizationTimeout.Start();
        if (current == null && retiring == null && discover && Stopwatch.GetTimestamp() >= retryAfter) {
            discover = false;
            Device device = FindDevice();
            if (device != null) {
                current = new Reader(this, device);
                current.Start();
            } else RetryDiscovery();
        }
        return current != null;
    }

    public void Dispose()
    {
        authorizationTimeout.Stop();
        if (notification != IntPtr.Zero) {
            UnregisterDeviceNotification(notification);
            notification = IntPtr.Zero;
            if (!target.IsDisposed) target.RemoveHook(HandleDeviceChange);
        }
        discover = false;
        StopReader();
    }

    void StopReader()
    {
        if (current == null) return;
        retiring = current;
        current = null;
        retiring.Stop();
        lost(retiring.Device.pointer);
    }

    IntPtr HandleDeviceChange(IntPtr hwnd, int message, IntPtr wparam, IntPtr lparam, ref bool handled)
    {
        const int DeviceChange = 0x219, DisplayChange = 0x7e;
        long reason = wparam.ToInt64();
        if (message == DisplayChange ||
            (message == DeviceChange && (reason == 0x8000 || reason == 0x8001 || reason == 0x8004) && IsM6Change(lparam))) {
            DiscoverNow();
            StopReader();
        }
        return IntPtr.Zero;
    }

    void DiscoverNow()
    {
        discover = true;
        retryAfter = 0;
        retrySeconds = 0;
    }

    void RetryDiscovery()
    {
        discover = true;
        retrySeconds = retrySeconds == 0 ? 2 : Math.Min(retrySeconds * 2, 30);
        retryAfter = Stopwatch.GetTimestamp() + retrySeconds * Stopwatch.Frequency;
    }

    static bool IsM6Change(IntPtr data)
    {
        const int NameOffset = 28;
        if (data == IntPtr.Zero) return false;
        int size = Marshal.ReadInt32(data);
        if (size < NameOffset + 2 || size > 4096 || Marshal.ReadInt32(data, 4) != 5) return false;
        string path = Marshal.PtrToStringUni(IntPtr.Add(data, NameOffset), (size - NameOffset) / 2).TrimEnd('\0');
        return HasPath(path, VendorPath) || HasPath(path, PenPath);
    }

    void Dispatch(Action action)
    {
        if (!target.Dispatcher.HasShutdownStarted) target.Dispatcher.BeginInvoke(DispatcherPriority.Input, action);
    }

    void Ended(Reader reader)
    {
        if (ReferenceEquals(retiring, reader)) retiring = null;
        if (!ReferenceEquals(current, reader)) return;
        current = null;
        if (reader.Lifetime.Elapsed.TotalSeconds >= 30) retrySeconds = 0;
        RetryDiscovery();
        lost(reader.Device.pointer);
        unavailable();
    }

    void Deliver(Reader reader)
    {
        foreach (var item in reader.Take()) {
            if (!ReferenceEquals(current, reader)) break;
            if (item.badMapping) {
                lost(reader.Device.pointer);
                if (!reader.Warned) { reader.Warned = true; unavailable(); }
            } else sample(reader.Device.pointer, item.point, item.down);
        }
    }

    static bool HasPath(string path, string identity)
    {
        if (path == null) return false;
        int start = path.IndexOf(identity, StringComparison.OrdinalIgnoreCase);
        if (start < 0) return false;
        int end = start + identity.Length;
        return (start == 0 || path[start - 1] == '#') &&
            (end == path.Length || path[end] == '&' || path[end] == '#');
    }

    internal static bool Matches(uint vid, uint pid, ushort page, ushort usage, string path)
    {
        return vid == 0x256c && pid == 0x0064 && page == Digitizer && usage == Pen && HasPath(path, PenPath);
    }

    internal static bool MatchesVendor(uint vid, uint pid, ushort page, ushort usage, string path)
    {
        return vid == 0x256c && pid == 0x0064 && page == VendorPage && usage == VendorUsage && HasPath(path, VendorPath);
    }

    static string CachedName(IntPtr handle)
    {
        uint chars = 0;
        if (GetDeviceName(handle, DeviceName, null, ref chars) == Invalid || chars == 0 || chars > 2048) return null;
        var value = new StringBuilder((int)chars + 1);
        return GetDeviceName(handle, DeviceName, value, ref chars) == Invalid ? null : value.ToString();
    }

    static bool VendorDescriptor(IntPtr handle)
    {
        uint bytes = 0;
        if (GetDeviceInfo(handle, Preparsed, null, ref bytes) != 0 || bytes == 0 || bytes > 65536) return false;
        var prep = new byte[bytes];
        var caps = new byte[64];
        if (GetDeviceInfo(handle, Preparsed, prep, ref bytes) == Invalid || HidP_GetCaps(prep, caps) != HidSuccess ||
            BitConverter.ToUInt16(caps, 0) != VendorUsage || BitConverter.ToUInt16(caps, 2) != VendorPage ||
            BitConverter.ToUInt16(caps, 4) != ReportSize || BitConverter.ToUInt16(caps, 8) != 0) return false;
        ushort count = BitConverter.ToUInt16(caps, 48);
        if (count == 0 || count > 64) return false;
        var values = new ValueCap[count];
        if (HidP_GetValueCaps(0, values, ref count, prep) != HidSuccess) return false;
        for (int i = 0; i < count; i++) if (values[i].page == VendorPage && values[i].report == 8) return true;
        return false;
    }

    static Guid Container(string path)
    {
        var instanceKey = InstanceKey;
        uint type, size = 0;
        const uint BufferSmall = 0x1a, PropertyString = 0x12, PropertyGuid = 0x0d;
        if (CM_Get_Device_Interface_PropertyW(path, ref instanceKey, out type, null, ref size, 0) != BufferSmall ||
            size < 4 || size > 4096 || size % 2 != 0) return Guid.Empty;
        var instance = new byte[size];
        if (CM_Get_Device_Interface_PropertyW(path, ref instanceKey, out type, instance, ref size, 0) != 0 ||
            type != PropertyString) return Guid.Empty;
        uint node;
        if (CM_Locate_DevNodeW(out node, Encoding.Unicode.GetString(instance).TrimEnd('\0'), 0) != 0) return Guid.Empty;
        var key = ContainerKey;
        var identity = new byte[16];
        size = (uint)identity.Length;
        return CM_Get_DevNode_PropertyW(node, ref key, out type, identity, ref size, 0) == 0 &&
            type == PropertyGuid && size == identity.Length ? new Guid(identity) : Guid.Empty;
    }

    static Device FindDevice()
    {
        uint count = 0, size = (uint)Marshal.SizeOf(typeof(RawDevice));
        if (GetRawInputDeviceList(null, ref count, size) == Invalid || count == 0 || count > 4096) return null;
        var devices = new RawDevice[count];
        if (GetRawInputDeviceList(devices, ref count, size) == Invalid || count > devices.Length) return null;
        string stream = null, pointerPath = null;
        IntPtr pointerHandle = IntPtr.Zero;
        for (int i = 0; i < count; i++) {
            RawDevice device = devices[i];
            if (device.kind != 2) continue;
            uint bytes = 32;
            var info = new byte[bytes];
            info[0] = 32;
            if (GetDeviceInfo(device.handle, DeviceInfo, info, ref bytes) != 32 || BitConverter.ToUInt32(info, 4) != 2) continue;
            uint vid = BitConverter.ToUInt32(info, 8), pid = BitConverter.ToUInt32(info, 12);
            if (vid != 0x256c || pid != 0x0064) continue;
            var path = CachedName(device.handle);
            ushort page = BitConverter.ToUInt16(info, 20), usage = BitConverter.ToUInt16(info, 22);
            if (MatchesVendor(vid, pid, page, usage, path)) {
                if (stream != null || !VendorDescriptor(device.handle)) return null;
                stream = path;
            }
            if (Matches(vid, pid, page, usage, path)) {
                if (pointerPath != null) return null;
                pointerPath = path;
                pointerHandle = device.handle;
            }
        }
        if (stream == null || pointerPath == null) return null;
        Guid container = Container(stream);
        if (container == Guid.Empty || container != Container(pointerPath)) return null;
        Rectangle display;
        if (!Display(pointerHandle, out display)) return null;
        return new Device { path = stream, pointer = pointerHandle };
    }

    static bool Display(IntPtr handle, out Rectangle screen)
    {
        screen = Rectangle.Empty;
        IntPtr before = SetThreadDpiAwarenessContext(new IntPtr(-4));
        if (before == IntPtr.Zero) return false;
        try {
            PointerDevice device;
            Rect tablet, display;
            if (!GetPointerDevice(handle, out device) || device.handle != handle || device.orientation != 1 ||
                (device.kind != 1 && device.kind != 2) || !GetPointerDeviceRects(handle, out tablet, out display)) return false;
            screen = Rectangle.FromLTRB(display.left, display.top, display.right, display.bottom);
            return screen.Width > 0 && screen.Height > 0;
        } finally { SetThreadDpiAwarenessContext(before); }
    }

    internal static bool Map(int x, int y, int minX, int maxX, int minY, int maxY, Rectangle display, out Point point)
    {
        point = Point.Empty;
        if (minX >= maxX || minY >= maxY || x < minX || x > maxX || y < minY || y > maxY || display.Width <= 0 || display.Height <= 0) return false;
        point = new Point(display.Left + (int)Math.Round(((double)x - minX) / ((double)maxX - minX) * (display.Width - 1)),
                          display.Top + (int)Math.Round(((double)y - minY) / ((double)maxY - minY) * (display.Height - 1)));
        return true;
    }

    internal sealed class Contacts
    {
        bool armed, touching;
        Point previous;
        Point? pendingTip;
        long pendingSince;
        internal bool Accept(byte[] report, int length, out Input result, bool allowRepeatedPosition = false)
        {
            result = new Input();
            if (length != ReportSize || report == null || report.Length < length || report[0] != 8) return false;
            int mode = report[1];
            if ((mode & 0x3e) != 0) return false;
            int x = report[2] | (report[3] << 8) | (report[8] << 16);
            int y = report[4] | (report[5] << 8) | (report[9] << 16);
            int pressure = report[6] | (report[7] << 8);
            bool tip = (mode & 1) != 0;
            if (x > MaxX || y > MaxY || pressure > MaxPressure || (!tip && pressure != 0)) return false;
            if (!tip) {
                bool release = !armed || touching;
                armed = true;
                touching = false;
                pendingTip = null;
                return release;
            }
            if (!armed) return false;
            var point = new Point(x, y);
            if (pressure == 0) {
                if (!touching && !pendingTip.HasValue) {
                    pendingTip = point;
                    pendingSince = Stopwatch.GetTimestamp();
                }
                return false;
            }
            if (touching && previous == point && !allowRepeatedPosition) return false;
            result = new Input { position = point, contact = true, first = !touching };
            if (result.first && pendingTip.HasValue && Stopwatch.GetTimestamp() - pendingSince < Stopwatch.Frequency * 80 / 1000)
                result.initialPosition = pendingTip;
            pendingTip = null;
            touching = true;
            previous = point;
            return true;
        }
    }

    sealed class Reader
    {
        const int PendingError = 997, QueueLimit = 4096;
        readonly M6RawPen owner;
        readonly object sync = new object();
        readonly ManualResetEvent stop = new ManualResetEvent(false);
        readonly Queue<Delivery> deliveries = new Queue<Delivery>();
        readonly Contacts contacts = new Contacts();
        readonly List<Point> initial = new List<Point>();
        readonly Stopwatch unanchored = new Stopwatch();
        Rectangle display;
        SafeFileHandle live;
        bool posted, finished, anchored, rejected;

        public readonly Device Device;
        public readonly Stopwatch Lifetime = Stopwatch.StartNew();
        public bool Warned;
        public Reader(M6RawPen owner, Device device) { this.owner = owner; Device = device; }

        public void Start() { new Thread(Run) { IsBackground = true, Name = "Reduction M6 pen" }.Start(); }

        public void Stop()
        {
            lock (sync) {
                if (finished) return;
                stop.Set();
                deliveries.Clear();
                if (live != null) CancelIoEx(live, IntPtr.Zero);
            }
        }

        public Delivery[] Take()
        {
            lock (sync) {
                Delivery[] batch = deliveries.ToArray();
                deliveries.Clear();
                posted = false;
                return batch;
            }
        }

        bool Queue(Delivery delivery)
        {
            lock (sync) {
                if (stop.WaitOne(0) || deliveries.Count >= QueueLimit) return false;
                deliveries.Enqueue(delivery);
                if (!posted) {
                    posted = true;
                    owner.Dispatch(() => owner.Deliver(this));
                }
                return true;
            }
        }

        bool Reject()
        {
            rejected = true;
            initial.Clear();
            return Queue(new Delivery { badMapping = true });
        }

        bool NearCursor(Point point)
        {
            Point cursor;
            return GetPhysicalCursorPos(out cursor) && Math.Abs((long)point.X - cursor.X) <= 24 &&
                Math.Abs((long)point.Y - cursor.Y) <= 24;
        }

        bool ReplayInitial()
        {
            anchored = true;
            foreach (Point first in initial) if (!Queue(new Delivery { point = first, down = true })) return false;
            initial.Clear();
            return true;
        }

        bool DeliverInput(Input input)
        {
            if (!input.contact) {
                if (initial.Count != 0) {
                    if (unanchored.ElapsedMilliseconds < 80 && NearCursor(initial[initial.Count - 1])) {
                        if (!ReplayInitial()) return false;
                    } else if (!Reject()) return false;
                }
                return Queue(new Delivery());
            }
            if (input.first) {
                anchored = rejected = false;
                unanchored.Restart();
                if (!Display(Device.pointer, out display)) return Reject();
                if (input.initialPosition.HasValue) {
                    Point before = input.initialPosition.Value, first;
                    if (Map(before.X, before.Y, 0, MaxX, 0, MaxY, display, out first)) initial.Add(first);
                }
            }
            if (rejected) return true;
            Point where;
            if (!Map(input.position.X, input.position.Y, 0, MaxX, 0, MaxY, display, out where)) return Reject();
            if (anchored) return Queue(new Delivery { point = where, down = true });
            if (initial.Count == 0 || initial[initial.Count - 1] != where) initial.Add(where);
            if (NearCursor(where)) return ReplayInitial();
            return initial.Count < 32 && unanchored.ElapsedMilliseconds < 80 || Reject();
        }

        void Run()
        {
            try {
                if (!stop.WaitOne(0)) Read();
            } catch (Exception error) {
                Trace.TraceWarning("M6 pen stream ended: {0}", error.GetType().Name);
            } finally {
                lock (sync) {
                    finished = true;
                    stop.Dispose();
                }
                owner.Dispatch(() => owner.Ended(this));
            }
        }

        void Read()
        {
            const uint GenericRead = 0x80000000, SharedReadWrite = 3, OpenExisting = 3, Overlapped = 0x40000000;
            using (var handle = CreateFile(Device.path, GenericRead, SharedReadWrite, IntPtr.Zero, OpenExisting, Overlapped, IntPtr.Zero)) {
                if (handle.IsInvalid) return;
                lock (sync) {
                    if (stop.WaitOne(0)) return;
                    live = handle;
                }
                try { ReadReports(handle); }
                finally { lock (sync) { live = null; } }
            }
        }

        void ReadReports(SafeFileHandle handle)
        {
            using (var signal = new ManualResetEvent(false)) {
                var waits = new WaitHandle[] { stop, signal };
                var report = new byte[ReportSize];
                IntPtr overlap = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(Overlap)));
                IntPtr buffer = Marshal.AllocHGlobal(ReportSize);
                try {
                    while (!stop.WaitOne(0)) {
                        signal.Reset();
                        Marshal.StructureToPtr(new Overlap { signal = signal.SafeWaitHandle.DangerousGetHandle() }, overlap, false);
                        uint bytes;
                        if (!ReadFile(handle, buffer, ReportSize, out bytes, overlap)) {
                            if (Marshal.GetLastWin32Error() != PendingError) break;
                            if (WaitHandle.WaitAny(waits) == 0) {
                                CancelIoEx(handle, overlap);
                                GetOverlappedResult(handle, overlap, out bytes, true);
                                break;
                            }
                            if (!GetOverlappedResult(handle, overlap, out bytes, false)) break;
                        }
                        if (stop.WaitOne(0)) break;
                        if (bytes != ReportSize) continue;
                        Marshal.Copy(buffer, report, 0, ReportSize);
                        Input input;
                        if (contacts.Accept(report, (int)bytes, out input, !anchored && !rejected) && !DeliverInput(input)) break;
                    }
                } finally {
                    Array.Clear(report, 0, report.Length);
                    Marshal.FreeHGlobal(buffer);
                    Marshal.FreeHGlobal(overlap);
                }
            }
        }
    }
}
