using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using Microsoft.Win32.SafeHandles;

// The trusted caller provisions a private junction tree for one stable workspace identity.
// This executable creates or reuses that AppContainer profile and never changes host ACLs.
internal static class WorkspaceCommand {
    const uint Infinite = 0xffffffff, WaitObject = 0, WaitTimeout = 258;
    const uint StartFlags = 0x00080000 | 0x00000400 | 0x08000000; // extended startup, Unicode environment, no window
    const uint KillOnClose = 0x2000, JobMemory = 0x200, ActiveProcess = 0x8;
    const int JobAccounting = 1, JobProcessIds = 3, JobLimits = 9, MaxWorkers = 32;
    const int HandleList = 0x20002, SecurityCapabilities = 0x20009, JobList = 0x2000d;
    const int AlreadyExists = unchecked((int)0x800700B7);
    static readonly IntPtr Invalid = new IntPtr(-1);

    [StructLayout(LayoutKind.Sequential)] struct Sa { public int size; public IntPtr descriptor; public int inherit; }
    [StructLayout(LayoutKind.Sequential)] struct Caps { public IntPtr sid, capabilities; public uint count, reserved; }
    [StructLayout(LayoutKind.Sequential)] struct Startup {
        public int size;
        public IntPtr reserved, desktop, title;
        public uint x, y, width, height, cols, rows, fill, flags;
        public ushort show, reservedCount;
        public IntPtr reservedBytes, input, output, error;
    }
    [StructLayout(LayoutKind.Sequential)] struct StartupEx { public Startup std; public IntPtr attributes; }
    [StructLayout(LayoutKind.Sequential)] struct Child { public IntPtr process, thread; public int pid, tid; }
    [StructLayout(LayoutKind.Sequential)] struct BasicLimits {
        public long processTime, jobTime;
        public uint flags;
        public UIntPtr minWorking, maxWorking;
        public uint maxProcesses;
        public UIntPtr affinity;
        public uint priority, scheduling;
    }
    [StructLayout(LayoutKind.Sequential)] struct IoCounters { public ulong ro, wo, oo, rb, wb, ob; }
    [StructLayout(LayoutKind.Sequential)] struct Limits {
        public BasicLimits basic;
        public IoCounters io;
        public UIntPtr processMemory, jobMemory, peakProcessMemory, peakJobMemory;
    }
    [StructLayout(LayoutKind.Sequential)] struct Accounting {
        public long user, kernel, periodUser, periodKernel;
        public uint faults, total, active, terminated;
    }
    [DllImport("userenv.dll", CharSet=CharSet.Unicode)] static extern int DeriveAppContainerSidFromAppContainerName(string name, out IntPtr sid);
    [DllImport("userenv.dll", CharSet=CharSet.Unicode)] static extern int CreateAppContainerProfile(string name, string displayName, string description, IntPtr capabilities, uint count, out IntPtr sid);
    [DllImport("userenv.dll", CharSet=CharSet.Unicode)] static extern int DeleteAppContainerProfile(string name);
    [DllImport("advapi32.dll")] static extern IntPtr FreeSid(IntPtr sid);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern IntPtr CreateJobObject(IntPtr sa, string name);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool SetInformationJobObject(IntPtr job, int info, ref Limits value, int size);
    [DllImport("kernel32.dll", SetLastError=true, EntryPoint="QueryInformationJobObject")] static extern bool AccountingInfo(IntPtr job, int info, out Accounting value, int size, IntPtr used);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool QueryInformationJobObject(IntPtr job, int info, IntPtr value, int size, IntPtr used);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool TerminateJobObject(IntPtr job, uint code);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool InitializeProcThreadAttributeList(IntPtr p, int count, uint flags, ref IntPtr bytes);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool UpdateProcThreadAttribute(IntPtr p, uint flags, IntPtr attribute, IntPtr value, IntPtr size, IntPtr prev, IntPtr used);
    [DllImport("kernel32.dll")] static extern void DeleteProcThreadAttributeList(IntPtr p);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool CreateProcessW(string app, StringBuilder line, IntPtr processSa, IntPtr threadSa, bool inherit, uint flags, IntPtr env, string cwd, ref StartupEx startup, out Child child);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool CreatePipe(out IntPtr read, out IntPtr write, ref Sa sa, int size);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool SetHandleInformation(IntPtr handle, uint mask, uint flags);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern IntPtr CreateFileW(string name, uint access, uint share, ref Sa sa, uint disposition, uint flags, IntPtr template);
    [DllImport("kernel32.dll", SetLastError=true)] static extern uint WaitForSingleObject(IntPtr h, uint timeout);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool GetExitCodeProcess(IntPtr h, out uint code);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool CloseHandle(IntPtr h);

    static void Check(bool success, string name) {
        if (!success) throw new Win32Exception(Marshal.GetLastWin32Error(), name + ": " + new Win32Exception(Marshal.GetLastWin32Error()).Message);
    }
    static void Close(ref IntPtr h) {
        if (h != IntPtr.Zero && h != Invalid) CloseHandle(h);
        h = IntPtr.Zero;
    }
    static void WorkerThread(ThreadStart start) { var thread = new Thread(start); thread.IsBackground = true; thread.Start(); }
    static string Quote(string arg) {
        if (arg.Length != 0 && arg.All(c => !Char.IsWhiteSpace(c) && c != '"')) return arg;
        var line = new StringBuilder("\"");
        int slashes = 0;
        foreach (char c in arg) {
            if (c == '\\') { slashes++; continue; }
            line.Append('\\', c == '"' ? 2 * slashes + 1 : slashes).Append(c);
            slashes = 0;
        }
        return line.Append('\\', 2 * slashes).Append('"').ToString();
    }
    static string FullLocal(string path) {
        string canonical = Path.GetFullPath(path);
        if (!String.Equals(canonical, path, StringComparison.OrdinalIgnoreCase) ||
            path.Length < 3 || !Char.IsLetter(path[0]) || path[1] != ':' || path[2] != '\\')
            throw new ArgumentException("Expected a fully qualified local path");
        return canonical;
    }
    sealed class Attributes : IDisposable {
        public IntPtr Address;
        readonly List<IntPtr> values = new List<IntPtr>();
        bool initialized;
        public Attributes(int count) {
            IntPtr size = IntPtr.Zero;
            InitializeProcThreadAttributeList(IntPtr.Zero, count, 0, ref size);
            if (size == IntPtr.Zero) throw new Win32Exception();
            Address = Marshal.AllocHGlobal(size);
            try { Check(InitializeProcThreadAttributeList(Address, count, 0, ref size), "InitializeProcThreadAttributeList"); initialized = true; }
            catch { Dispose(); throw; }
        }
        IntPtr AddBuffer(int size) { IntPtr item = Marshal.AllocHGlobal(size); values.Add(item); return item; }
        void Set(int attribute, IntPtr buffer, int size) {
            Check(UpdateProcThreadAttribute(Address, 0, new IntPtr(attribute), buffer, new IntPtr(size), IntPtr.Zero, IntPtr.Zero),
                "UpdateProcThreadAttribute " + attribute.ToString("x"));
        }
        public void Handles(int attribute, params IntPtr[] handles) {
            int size = handles.Length * IntPtr.Size;
            IntPtr p = AddBuffer(size);
            Marshal.Copy(handles, 0, p, handles.Length); Set(attribute, p, size);
        }
        public void RestrictedContainer(IntPtr sid) {
            Caps caps = new Caps { sid = sid };
            int size = Marshal.SizeOf(caps);
            IntPtr p = AddBuffer(size);
            Marshal.StructureToPtr(caps, p, false);
            Set(SecurityCapabilities, p, size);
        }
        public void Dispose() {
            if (initialized) DeleteProcThreadAttributeList(Address);
            if (Address != IntPtr.Zero) Marshal.FreeHGlobal(Address);
            foreach (IntPtr p in values) Marshal.FreeHGlobal(p);
        }
    }
    sealed class Capture : IDisposable {
        internal IntPtr writer;
        readonly FileStream input;
        readonly MemoryStream kept = new MemoryStream();
        readonly int maximum;
        Thread drain;
        Exception failure;
        public bool truncated;
        public Capture(ref Sa sa, int limit) {
            maximum = limit;
            IntPtr reader;
            Check(CreatePipe(out reader, out writer, ref sa, 0), "CreatePipe");
            var handle = new SafeFileHandle(reader, true);
            try {
                Check(SetHandleInformation(reader, 1, 0), "Protect pipe reader");
                input = new FileStream(handle, FileAccess.Read);
            } catch { handle.Dispose(); Close(ref writer); throw; }
        }
        public void Start() {
            Close(ref writer);
            drain = new Thread(delegate() {
                try {
                    var buffer = new byte[8192];
                    int n;
                    while ((n = input.Read(buffer, 0, buffer.Length)) > 0) {
                        int keep = Math.Min(n, maximum - (int)kept.Length);
                        kept.Write(buffer, 0, keep); truncated |= keep < n;
                    }
                } catch (Exception e) { failure = e; }
            });
            drain.IsBackground = true; drain.Start();
        }
        public string Result() {
            if (!drain.Join(5000)) throw new IOException("Output pipe remained open after job exit");
            if (failure != null) throw new IOException("Output collection failed", failure);
            return Convert.ToBase64String(kept.ToArray());
        }
        public void Dispose() { Close(ref writer); input.Dispose(); }
    }
    static void Observe(IntPtr job, IntPtr buf, int size, HashSet<int> pids) {
        Check(QueryInformationJobObject(job, JobProcessIds, buf, size, IntPtr.Zero), "Query job process list");
        int count = Marshal.ReadInt32(buf, 4);
        for (int i = 0; i < count; i++) pids.Add(Marshal.ReadIntPtr(buf, 8 + i * IntPtr.Size).ToInt32());
    }
    static void StopAndConfirm(IntPtr job) {
        Check(TerminateJobObject(job, 125), "Terminate job");
        var elapsed = Stopwatch.StartNew();
        while (true) {
            Accounting info;
            Check(AccountingInfo(job, JobAccounting, out info, Marshal.SizeOf(typeof(Accounting)), IntPtr.Zero), "Query active process count");
            if (info.active == 0) return;
            if (elapsed.ElapsedMilliseconds >= 5000) throw new IOException("Job still owns active processes");
            Thread.Sleep(5);
        }
    }
    static object Run(IntPtr sid, string[] args, Dictionary<string,string> approvedEnvironment) {
        int timeout;
        if (args.Length < 5 || !Int32.TryParse(args[2], out timeout) || timeout <= 0) throw new ArgumentException("run GUID TIMEOUT_MS CWD EXE [ARG...]");
        string cwd = FullLocal(args[3]), exe = FullLocal(args[4]);
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        string windows = Path.GetDirectoryName(system);
        string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var envVars = new SortedDictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        if (approvedEnvironment != null)
            foreach (var pair in approvedEnvironment) envVars.Add(pair.Key, pair.Value);
        envVars["ComSpec"] = Path.Combine(system, "cmd.exe");
        envVars["HOSTNAME"] = "workspace";
        envVars["LOCALAPPDATA"] = local;
        if (!envVars.ContainsKey("PATH")) envVars["PATH"] = system;
        envVars["SystemRoot"] = envVars["WINDIR"] = windows;
        string env = String.Join("\0", envVars.Select(pair => pair.Key + "=" + pair.Value)) + "\0\0";
        var command = new StringBuilder(String.Join(" ", args.Skip(4).Select(Quote)));
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        Check(job != IntPtr.Zero, "CreateJobObject");
        IntPtr environment = IntPtr.Zero, nul = IntPtr.Zero, list = IntPtr.Zero;
        var child = new Child();
        try {
            var limits = new Limits { basic = new BasicLimits { flags = ActiveProcess | JobMemory | KillOnClose, maxProcesses = MaxWorkers }, jobMemory = new UIntPtr(384U << 20) };
            Check(SetInformationJobObject(job, JobLimits, ref limits, Marshal.SizeOf(limits)), "Set job limits");
            var sa = new Sa { size = Marshal.SizeOf(typeof(Sa)), inherit = 1 };
            nul = CreateFileW("NUL", 0x80000000, 3, ref sa, 3, 0, IntPtr.Zero);
            Check(nul != Invalid, "Open worker stdin");
            using (var output = new Capture(ref sa, 1 << 20))
            using (var error = new Capture(ref sa, 1 << 16))
            using (var attributes = new Attributes(4)) {
                attributes.RestrictedContainer(sid);
                attributes.Handles(JobList, job);
                attributes.Handles(HandleList, nul, output.writer, error.writer);
                var startup = new StartupEx { attributes = attributes.Address, std = new Startup { size = Marshal.SizeOf(typeof(StartupEx)), flags = 0x100, input = nul, output = output.writer, error = error.writer } };
                environment = Marshal.StringToHGlobalUni(env);
                Check(CreateProcessW(exe, command, IntPtr.Zero, IntPtr.Zero, true, StartFlags, environment, cwd, ref startup, out child), "Create restricted process");
                Close(ref child.thread);
                output.Start(); error.Start();
                var control = new ManualResetEvent(false);
                WorkerThread(delegate { try { Console.OpenStandardInput().ReadByte(); } finally { control.Set(); } });
                var pids = new HashSet<int> { child.pid };
                int size = 8 + IntPtr.Size * MaxWorkers;
                list = Marshal.AllocHGlobal(size);
                var elapsed = Stopwatch.StartNew();
                bool cancelled = false;
                while (true) {
                    Observe(job, list, size, pids);
                    uint waited = WaitForSingleObject(child.process, 10);
                    if (waited == WaitObject) break;
                    Check(waited == WaitTimeout, "Wait for restricted process");
                    if (control.WaitOne(0) || elapsed.ElapsedMilliseconds >= timeout) { cancelled = true; break; }
                }
                Observe(job, list, size, pids);
                StopAndConfirm(job);
                uint exitCode;
                Check(WaitForSingleObject(child.process, 5000) == WaitObject, "Confirm root process exit");
                Check(GetExitCodeProcess(child.process, out exitCode), "Read worker exit code");
                return new { pid = Process.GetCurrentProcess().Id, pids = pids.OrderBy(i => i).ToArray(),
                    exitCode = unchecked((int)exitCode), cancelled, treeExited = true,
                    stdout = output.Result(), stderr = error.Result(), stdoutTruncated = output.truncated, stderrTruncated = error.truncated };
            }
        } finally {
            // The kernel terminates the entire job even if the trusted supervisor is forcibly killed.
            Close(ref job); Close(ref child.thread); Close(ref child.process); Close(ref nul);
            if (environment != IntPtr.Zero) Marshal.FreeHGlobal(environment);
            if (list != IntPtr.Zero) Marshal.FreeHGlobal(list);
        }
    }
    private sealed class Request {
        public string[] argv { get; set; }
        public string cwd { get; set; }
        public int timeoutMs { get; set; }
        public Dictionary<string,string> environment { get; set; }
    }
    // One profile per workspace path. The trusted caller derives the GUID from the
    // directory, so every command reuses the same AppContainer SID and its ACL grants.
    static IntPtr EnsureProfile(string profile) {
        IntPtr sid;
        int created = CreateAppContainerProfile(profile, profile, profile, IntPtr.Zero, 0, out sid);
        if (created == AlreadyExists) {
            Marshal.ThrowExceptionForHR(DeriveAppContainerSidFromAppContainerName(profile, out sid));
        } else if (created != 0) {
            Marshal.ThrowExceptionForHR(created);
        }
        return sid;
    }
    public static int Main(string[] args) {
        IntPtr sid = IntPtr.Zero;
        try {
            Guid id;
            if (IntPtr.Size != 8 || args.Length < 2 || !Guid.TryParseExact(args[1], "D", out id)) throw new ArgumentException("Expected a 64-bit supervisor and a session GUID");
            string profile = "Reduction.Workspace." + id.ToString("N");
            if (args[0] == "--sid" && args.Length == 2) {
                sid = EnsureProfile(profile);
                Console.WriteLine(new SecurityIdentifier(sid).Value);
            }
            else if (args[0] == "--derive" && args.Length == 2) {
                // Read-only lookup for reconciliation; never creates or changes the profile.
                Marshal.ThrowExceptionForHR(DeriveAppContainerSidFromAppContainerName(profile, out sid));
                Console.WriteLine(new SecurityIdentifier(sid).Value);
            }
            else if (args[0] == "--delete" && args.Length == 2) {
                int deleted = DeleteAppContainerProfile(profile);
                // Deleting an already absent profile is the desired end state.
                if (deleted != 0 && deleted != unchecked((int)0x80070002) && deleted != unchecked((int)0x80070490))
                    Marshal.ThrowExceptionForHR(deleted);
            }
            else if (args[0] == "run" || args[0] == "run-spec") {
                Dictionary<string,string> environment = null;
                if (args[0] == "run-spec") {
                    if (args.Length != 3) throw new ArgumentException("Expected a private request file");
                    var request = new JavaScriptSerializer().Deserialize<Request>(File.ReadAllText(FullLocal(args[2]), Encoding.UTF8));
                    environment = request.environment;
                    args = new[] { "run", id.ToString(), request.timeoutMs.ToString(), request.cwd }.Concat(request.argv).ToArray();
                }
                sid = EnsureProfile(profile);
                object result = Run(sid, args, environment);
                Console.WriteLine(new JavaScriptSerializer { MaxJsonLength = 2 << 20 }.Serialize(result));
            }
            else throw new ArgumentException("Unsupported workspace supervisor operation");
            return 0;
        } catch (Exception e) { Console.Error.WriteLine("Windows workspace supervisor: " + e.Message); return 125; }
        finally { if (sid != IntPtr.Zero) FreeSid(sid); }
    }
}
