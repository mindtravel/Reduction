using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using Microsoft.Win32.SafeHandles;

// The one trusted Windows workspace helper. It owns the AppContainer identity, the
// grant manifests, the private junction/drive tree and the job object. The host
// sends one request per control operation (authorize/reconcile) or per command
// (execute); a command's stdout/stderr are this process's pipes and its exit code
// is this process's exit code. A command that never started is reported with the
// reserved exit code 125 and one structured JSON line on stderr.
internal static class WorkspaceCommand {
    const uint Infinite = 0xffffffff, WaitObject = 0, WaitTimeout = 258;
    const uint StartFlags = 0x00080000 | 0x00000400 | 0x08000000; // extended startup, Unicode environment, no window
    const uint KillOnClose = 0x2000, JobMemory = 0x200, ActiveProcess = 0x8;
    const int JobAccounting = 1, JobProcessIds = 3, JobLimits = 9, MaxWorkers = 32;
    const int HandleList = 0x20002, SecurityCapabilities = 0x20009, JobList = 0x2000d;
    const int AlreadyExists = unchecked((int)0x800700B7), FileNotFound = unchecked((int)0x80070002);
    const int PathNotFound = unchecked((int)0x80070003), NotFound = unchecked((int)0x80070490);
    const int PrepareExit = 125, CommandStartedFailureExit = 126, HelperTimeoutExit = 124;
    const int DefaultOutputLimit = 1048576;
    static readonly IntPtr Invalid = new IntPtr(-1);
    static readonly string HERE = AppDomain.CurrentDomain.BaseDirectory;
    static readonly Guid IdentityNamespace = new Guid("6c5b7f43-0f0e-4f0b-9d0f-1d7a0a7d8e11");
    static readonly string[] DroppedEnvironment = { "KEY", "PASSWORD", "SECRET", "TOKEN" };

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
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool DefineDosDeviceW(uint flags, string name, string target);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern uint QueryDosDeviceW(string name, StringBuilder target, uint maximum);
    [DllImport("kernel32.dll", SetLastError=true)] static extern uint GetLogicalDrives();
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern IntPtr CreateMutexW(IntPtr attributes, bool owner, string name);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool ReleaseMutex(IntPtr h);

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
        readonly Stream forward;
        readonly int maximum;
        Thread drain;
        Exception failure;
        public bool truncated;
        public Capture(ref Sa sa, int limit, Stream forward = null) {
            maximum = limit;
            this.forward = forward;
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
                        if (forward != null) { forward.Write(buffer, 0, n); forward.Flush(); }
                        else { int keep = Math.Min(n, maximum - (int)kept.Length); kept.Write(buffer, 0, keep); truncated |= keep < n; }
                    }
                } catch (Exception e) { failure = e; }
            });
            drain.IsBackground = true; drain.Start();
        }
        public string Result() {
            if (!drain.Join(10000)) throw new IOException("Output pipe remained open after job exit");
            if (failure != null) throw new IOException("Output collection failed", failure);
            return Convert.ToBase64String(kept.ToArray());
        }
        public void Join() {
            if (!drain.Join(10000)) throw new IOException("Output pipe remained open after job exit");
            if (failure != null) throw new IOException("Output forwarding failed", failure);
        }
        public void Dispose() { Close(ref writer); input.Dispose(); }
    }
    static void Observe(IntPtr job, IntPtr buf, int size, HashSet<int> pids) {
        Check(QueryInformationJobObject(job, JobProcessIds, buf, size, IntPtr.Zero), "Query job process list");
        int count = Marshal.ReadInt32(buf, 4);
        for (int i = 0; i < count; i++) pids.Add(Marshal.ReadIntPtr(buf, 8 + i * IntPtr.Size).ToInt32());
    }
    static void StopAndConfirm(IntPtr job) { StopAndConfirm(job, PrepareExit); }
    static void StopAndConfirm(IntPtr job, int code) {
        Check(TerminateJobObject(job, (uint)code), "Terminate job");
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
        var env = EnvironmentVariables(approvedEnvironment);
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
                environment = Marshal.StringToHGlobalUni(EnvironmentBlock(env));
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
            Close(ref job); Close(ref child.thread); Close(ref child.process); Close(ref nul);
            if (environment != IntPtr.Zero) Marshal.FreeHGlobal(environment);
            if (list != IntPtr.Zero) Marshal.FreeHGlobal(list);
        }
    }
    // Run the command with its own stdout/stderr forwarded to this process's pipes and
    // return the command's exit code. The host kills this process on timeout/cancel; the
    // job object's KillOnClose tears down the whole tree when that happens.
    static int RunForward(IntPtr sid, string cwd, string[] args, Dictionary<string,string> approvedEnvironment, int timeoutMs) {
        string exe = FullLocal(args[0]);
        var env = EnvironmentVariables(approvedEnvironment);
        var command = new StringBuilder(String.Join(" ", args.Select(Quote)));
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        Check(job != IntPtr.Zero, "CreateJobObject");
        IntPtr environment = IntPtr.Zero, nul = IntPtr.Zero;
        var child = new Child();
        var output = Console.OpenStandardOutput();
        var error = Console.OpenStandardError();
        try {
            var limits = new Limits { basic = new BasicLimits { flags = ActiveProcess | JobMemory | KillOnClose, maxProcesses = MaxWorkers }, jobMemory = new UIntPtr(384U << 20) };
            Check(SetInformationJobObject(job, JobLimits, ref limits, Marshal.SizeOf(limits)), "Set job limits");
            var sa = new Sa { size = Marshal.SizeOf(typeof(Sa)), inherit = 1 };
            nul = CreateFileW("NUL", 0x80000000, 3, ref sa, 3, 0, IntPtr.Zero);
            Check(nul != Invalid, "Open worker stdin");
            using (var stdout = new Capture(ref sa, DefaultOutputLimit, output))
            using (var stderr = new Capture(ref sa, DefaultOutputLimit, error))
            using (var attributes = new Attributes(4)) {
                attributes.RestrictedContainer(sid);
                attributes.Handles(JobList, job);
                attributes.Handles(HandleList, nul, stdout.writer, stderr.writer);
                var startup = new StartupEx { attributes = attributes.Address, std = new Startup { size = Marshal.SizeOf(typeof(StartupEx)), flags = 0x100, input = nul, output = stdout.writer, error = stderr.writer } };
                environment = Marshal.StringToHGlobalUni(EnvironmentBlock(env));
                Check(CreateProcessW(exe, command, IntPtr.Zero, IntPtr.Zero, true, StartFlags, environment, cwd, ref startup, out child), "Create restricted process");
                Close(ref child.thread);
                stdout.Start(); stderr.Start();
                // The host keeps stdin open for the command's lifetime. A closed stdin means the
                // host wants this command stopped; clean up the drive/tree before exiting.
                var stopRequested = new ManualResetEvent(false);
                WorkerThread(delegate { try { Console.OpenStandardInput().ReadByte(); } finally { stopRequested.Set(); } });
                bool finished = false;
                var elapsed = Stopwatch.StartNew();
                long hard = (long)timeoutMs + 30000;
                while (true) {
                    uint waited = WaitForSingleObject(child.process, 10);
                    if (waited == WaitObject) { finished = true; break; }
                    Check(waited == WaitTimeout, "Wait for restricted process");
                    if (stopRequested.WaitOne(0) || elapsed.ElapsedMilliseconds >= hard) break;
                }
                StopAndConfirm(job, finished ? PrepareExit : HelperTimeoutExit);
                uint exitCode;
                Check(WaitForSingleObject(child.process, 5000) == WaitObject, "Confirm root process exit");
                Check(GetExitCodeProcess(child.process, out exitCode), "Read worker exit code");
                stdout.Join(); stderr.Join();
                return finished ? unchecked((int)exitCode) : HelperTimeoutExit;
            }
        } finally {
            Close(ref job); Close(ref child.thread); Close(ref child.process); Close(ref nul);
            if (environment != IntPtr.Zero) Marshal.FreeHGlobal(environment);
        }
    }
    static SortedDictionary<string,string> EnvironmentVariables(Dictionary<string,string> approved) {
        var env = new SortedDictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        if (approved != null) foreach (var pair in approved) env[pair.Key] = pair.Value;
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        string windows = Path.GetDirectoryName(system);
        string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        env["ComSpec"] = Path.Combine(system, "cmd.exe");
        env["HOSTNAME"] = "workspace";
        env["LOCALAPPDATA"] = local;
        if (!env.ContainsKey("PATH")) env["PATH"] = system;
        env["SystemRoot"] = env["WINDIR"] = windows;
        return env;
    }
    static string EnvironmentBlock(SortedDictionary<string,string> env) {
        return String.Join("\0", env.Select(pair => pair.Key + "=" + pair.Value)) + "\0\0";
    }

    // ---- identity, ACLs and grant manifests ----

    static byte[] NamespaceBytes() {
        byte[] bytes = IdentityNamespace.ToByteArray();
        // Guid.ToByteArray lays out the first three fields little-endian; RFC 4122 needs big-endian.
        return new byte[] { bytes[3], bytes[2], bytes[1], bytes[0], bytes[5], bytes[4], bytes[7], bytes[6],
            bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15] };
    }
    static Guid IdentityGuid(string key) {
        string folded = key.Replace('/', '\\').ToLowerInvariant();
        byte[] name = Encoding.UTF8.GetBytes(folded);
        byte[] seed = NamespaceBytes();
        byte[] input = new byte[seed.Length + name.Length];
        Buffer.BlockCopy(seed, 0, input, 0, seed.Length);
        Buffer.BlockCopy(name, 0, input, seed.Length, name.Length);
        byte[] hash;
        using (var sha = System.Security.Cryptography.SHA1.Create()) hash = sha.ComputeHash(input);
        byte[] g = new byte[16];
        Array.Copy(hash, g, 16);
        g[6] = (byte)((g[6] & 0x0F) | 0x50);
        g[8] = (byte)((g[8] & 0x3F) | 0x80);
        return Guid.ParseExact(BitConverter.ToString(g).Replace("-", "").ToLowerInvariant(), "N");
    }
    static string ProfileName(Guid id) { return "Reduction.Workspace." + id.ToString("N"); }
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
    static string SidValue(IntPtr sid) { return new SecurityIdentifier(sid).Value; }
    static ProcessResult Exec(string exe, IEnumerable<string> args) {
        var info = new ProcessStartInfo(exe) { UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true, CreateNoWindow = true, Arguments = String.Join(" ", args.Select(Quote)) };
        using (var process = Process.Start(info)) {
            string output = process.StandardOutput.ReadToEnd();
            string error = process.StandardError.ReadToEnd();
            process.WaitForExit();
            return new ProcessResult { code = process.ExitCode, stdout = output, stderr = error };
        }
    }
    static ProcessResult Icacls(params string[] args) { return Exec("icacls.exe", args); }
    sealed class ProcessResult { public int code; public string stdout; public string stderr; }
    static void Acl(string path, params string[] args) {
        var all = new List<string> { path };
        all.AddRange(args);
        var result = Icacls(all.ToArray());
        if (result.code != 0) throw new IOException("icacls failed for " + path + ": " + result.stderr.Trim());
    }
    static HashSet<HashSet<string>> ExplicitAces(string path, string sid) {
        var result = Icacls(path);
        var found = new HashSet<HashSet<string>>(new SetComparer());
        if (result.code != 0) return found;
        foreach (string line in result.stdout.Split(new[] { '\n' }, StringSplitOptions.None)) {
            if (line.IndexOf(sid, StringComparison.OrdinalIgnoreCase) < 0) continue;
            var flags = new HashSet<string>();
            int index = 0;
            while ((index = line.IndexOf('(', index)) >= 0) {
                int close = line.IndexOf(')', index);
                if (close < 0) break;
                string flag = line.Substring(index + 1, close - index - 1);
                if (flag.All(c => c >= 'A' && c <= 'Z')) flags.Add(flag);
                index = close + 1;
            }
            if (!flags.Contains("I")) found.Add(flags);
        }
        return found;
    }
    sealed class SetComparer : IEqualityComparer<HashSet<string>> {
        public bool Equals(HashSet<string> a, HashSet<string> b) { return a.SetEquals(b); }
        public int GetHashCode(HashSet<string> set) { int h = 0; foreach (string value in set.OrderBy(v => v)) h = h * 31 + value.GetHashCode(); return h; }
    }
    static bool GrantEntry(string path, string sid, bool writable) {
        bool directory = Directory.Exists(path);
        var wanted = new HashSet<string>();
        if (directory) { wanted.Add("OI"); wanted.Add("CI"); }
        wanted.Add(writable ? "M" : "RX");
        if (ExplicitAces(path, sid).Contains(wanted)) return false;
        string mask = (directory ? "(OI)(CI)" : "") + (writable ? "M" : "RX");
        Acl(path, "/grant:r", "*" + sid + ":" + mask);
        return true;
    }
    static bool GrantLocal(string path, string sid, bool writable) {
        var wanted = new HashSet<string> { writable ? "M" : "RX" };
        if (ExplicitAces(path, sid).Contains(wanted)) return false;
        // Removing the explicit ACE also withdraws the copies descendants inherited from it.
        Icacls(path, "/remove:g", "*" + sid);
        Acl(path, "/grant:r", "*" + sid + (writable ? ":M" : ":RX"));
        return true;
    }
    static void Revoke(string path, string sid, bool recursive) {
        if (!Directory.Exists(path) && !File.Exists(path)) return;
        var args = new List<string> { path, "/remove:g", "*" + sid };
        if (recursive) args.Add("/T");
        Icacls(args.ToArray());
    }
    static List<string> Children(string path) {
        try { return Directory.GetFileSystemEntries(path).ToList(); }
        catch (Exception) { return new List<string>(); }
    }
    static bool Within(string path, string root) {
        string p = path.TrimEnd('\\'), r = root.TrimEnd('\\');
        return String.Equals(p, r, StringComparison.OrdinalIgnoreCase) ||
            p.StartsWith(r + "\\", StringComparison.OrdinalIgnoreCase);
    }
    static void ApplyAccess(Dictionary<string,int> roots, HashSet<string> holes, string sid) {
        foreach (var root in roots.Keys.OrderBy(p => p.Split('\\').Length)) {
            if (!Directory.Exists(root) && !File.Exists(root)) continue;
            int level = roots[root];
            bool writable = level >= 3;
            var inside = holes.Where(hole => !Within(root, hole) && Within(hole, root)).ToList();
            var stricter = roots.Where(other => other.Key != root && Within(other.Key, root) && other.Value < level).Select(other => other.Key).ToList();
            if (inside.Count == 0 && stricter.Count == 0) { GrantEntry(root, sid, writable); continue; }
            GrantLocal(root, sid, writable);
            foreach (string child in Children(root)) {
                if (inside.Any(hole => Within(hole, child)) || stricter.Any(other => Within(other, child))) {
                    if (!roots.ContainsKey(child)) Revoke(child, sid, true);
                    continue;
                }
                GrantEntry(child, sid, writable);
            }
        }
    }
    static string ManifestPath(string state, Guid id) { return Path.Combine(state, "grants-" + id.ToString("N") + ".json"); }
    sealed class ManifestRow { public int schema { get; set; } public string workspace { get; set; } public Dictionary<string,int> grants { get; set; } }
    static ManifestRow ReadManifest(string target) {
        try {
            var row = new JavaScriptSerializer().Deserialize<ManifestRow>(File.ReadAllText(target, Encoding.UTF8));
            if (row != null && row.grants != null) return row;
        } catch (Exception) { }
        return null;
    }
    static void WriteManifest(string target, string workspace, Dictionary<string,int> grants) {
        var row = new ManifestRow { schema = 3, workspace = workspace, grants = grants };
        string payload = new JavaScriptSerializer().Serialize(row);
        string temporary = target + "." + Process.GetCurrentProcess().Id + ".tmp";
        File.WriteAllText(temporary, payload, Encoding.UTF8);
        if (File.Exists(target)) File.Replace(temporary, target, null); else File.Move(temporary, target);
    }
    static Dictionary<string,int> LoadManifest(string state, Guid id) {
        var row = ReadManifest(ManifestPath(state, id));
        if (row == null || row.grants == null) return new Dictionary<string,int>();
        return new Dictionary<string,int>(row.grants, StringComparer.OrdinalIgnoreCase);
    }
    static void SaveManifest(string state, Guid id, string workspace, Dictionary<string,int> grants) {
        Directory.CreateDirectory(state);
        WriteManifest(ManifestPath(state, id), workspace, grants);
    }

    // ---- private staging tree and drive ----

    static readonly object DriveLock = new object();
    static string Busybox() {
        string candidate = Path.Combine(HERE, "busybox.exe");
        if (File.Exists(candidate)) return candidate;
        throw new PrepareException("missing_runtime", "The packaged busybox.exe is missing", candidate);
    }
    static string GitRuntime() {
        string configured = Environment.GetEnvironmentVariable("REDUCTION_GIT");
        if (!String.IsNullOrEmpty(configured)) {
            string exe = FullLocal(configured);
            if (!File.Exists(exe)) throw new PrepareException("missing_git", "The configured Git executable is missing", exe);
            return exe;
        }
        string gitRoot = Path.Combine(HERE, "git");
        string manifest = Path.Combine(gitRoot, "manifest.json");
        if (!File.Exists(manifest)) throw new PrepareException("missing_git", "The packaged Git manifest is missing", manifest);
        var data = new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(File.ReadAllText(manifest, Encoding.UTF8));
        object entryValue;
        if (data == null || !data.TryGetValue("entry", out entryValue) || !(entryValue is string))
            throw new PrepareException("missing_git", "The packaged Git manifest lacks an executable entry", manifest);
        string entry = ((string)entryValue).Replace('/', '\\');
        string exePath = Path.Combine(gitRoot, entry);
        if (!File.Exists(exePath)) throw new PrepareException("missing_git", "The packaged Git executable is missing", exePath);
        string root = Directory.GetParent(Directory.GetParent(exePath).FullName).FullName;
        string name = Path.GetFileName(exePath);
        foreach (var folder in new[] { Path.Combine(root, "mingw64", "bin"), Path.Combine(root, "ucrt64", "bin"), Path.GetDirectoryName(exePath) }) {
            string binary = Path.Combine(folder, name);
            if (File.Exists(binary) && Directory.GetFiles(folder, "*.dll").Length > 0) return binary;
        }
        throw new PrepareException("missing_git", "The configured Windows Git runtime lacks its native DLLs", exePath);
    }
    static void CopyRuntimeInto(string bin) {
        Directory.CreateDirectory(bin);
        string busybox = Busybox();
        foreach (string name in new[] { "busybox.exe", "sh.exe", "bash.exe" }) File.Copy(busybox, Path.Combine(bin, name), true);
        string git = GitRuntime();
        string folder = Path.GetDirectoryName(git);
        File.Copy(git, Path.Combine(bin, Path.GetFileName(git)), true);
        foreach (string dll in Directory.GetFiles(folder, "*.dll")) File.Copy(dll, Path.Combine(bin, Path.GetFileName(dll)), true);
    }
    static void Junction(string link, string target) {
        Directory.CreateDirectory(Path.GetDirectoryName(link));
        var result = Exec("cmd.exe", new[] { "/c", "mklink", "/J", link, target });
        if (result.code != 0) throw new PrepareException("mount_failed", "Could not mount a workspace folder: " + (result.stdout + result.stderr).Trim(), target);
    }
    sealed class Drive : IDisposable {
        public string Root;
        IntPtr mutex;
        string name, target;
        public Drive(string tree) {
            mutex = CreateMutexW(IntPtr.Zero, false, "Local\\ReductionWorkspaceDrive");
            if (mutex == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateMutex");
            uint waited = WaitForSingleObject(mutex, 15000);
            if (waited != 0 && waited != 0x80) throw new TimeoutException("Temporary workspace drive is busy");
            try {
                target = "\\??\\" + tree;
                RemoveStaleMappings();
                uint used = GetLogicalDrives();
                for (int i = 25; i > 2; i--) {
                    if ((used & (1u << i)) != 0) continue;
                    string candidate = ((char)('A' + i)) + ":";
                    if (DefineDosDeviceW(9, candidate, target)) { name = candidate; break; }
                }
            } finally { ReleaseMutex(mutex); }
            if (name == null) throw new PrepareException("mount_failed", "No temporary Windows drive is available", tree);
            Root = name + "\\";
        }
        static void RemoveStaleMappings() {
            // A helper killed without cleanup leaves its drive letter pointing at a temp tree.
            for (int i = 25; i > 2; i--) {
                string candidate = ((char)('A' + i)) + ":";
                var target = new StringBuilder(1024);
                if (QueryDosDeviceW(candidate, target, (uint)target.Capacity) == 0) continue;
                string value = target.ToString();
                if (value.IndexOf("\\reduction-command-", StringComparison.OrdinalIgnoreCase) < 0) continue;
                string path = value.StartsWith("\\??\\") ? value.Substring(4) : value;
                if (Directory.Exists(path)) continue;
                DefineDosDeviceW(15, candidate, value);
            }
        }
        public void Dispose() {
            if (name != null) DefineDosDeviceW(15, name, target);
            Close(ref mutex);
        }
    }
    static string MapValue(string value, List<KeyValuePair<string,string>> mounts) {
        if (String.IsNullOrEmpty(value) || value.Length < 3 || !Char.IsLetter(value[0]) || value[1] != ':') return value;
        foreach (var mount in mounts) {
            if (!Within(value, mount.Key)) continue;
            string relative = value.Substring(mount.Key.TrimEnd('\\').Length).TrimStart('\\');
            return relative.Length == 0 ? mount.Value : mount.Value.TrimEnd('/') + "/" + relative.Replace('\\', '/');
        }
        return value;
    }
    // ---- request shapes ----

    private sealed class Request {
        public string op { get; set; }
        public string identity { get; set; }
        public List<Mount> mounts { get; set; }
        public List<string> excluded { get; set; }
        public string cwd { get; set; }
        public string[] argv { get; set; }
        public Dictionary<string,string> environment { get; set; }
        public int timeoutMs { get; set; }
        public int outputLimitBytes { get; set; }
        public Callback callback { get; set; }
        public string stateRoot { get; set; }
        public List<Mount> roots { get; set; }
        public List<string> privatePaths { get; set; }
    }
    private sealed class Mount { public string path { get; set; } public string source { get; set; } public bool writable { get; set; } }
    private sealed class Callback { public string kind { get; set; } public string name { get; set; } public string token { get; set; } }
    sealed class PrepareException : Exception {
        public readonly string code, path;
        public PrepareException(string code, string message, string path = null) : base(message) { this.code = code; this.path = path; }
    }
    sealed class Sandbox : IDisposable {
        public string Cwd;
        public string[] Argv;
        public Dictionary<string,string> Environment = new Dictionary<string,string>();
        public string Root;
        public Drive Drive;
        public void Dispose() {
            if (Drive != null) Drive.Dispose();
            if (Root != null) { try { Directory.Delete(Root, true); } catch (Exception) { } }
        }
    }
    static string ReadRequestLine() {
        var buffer = new MemoryStream();
        var input = Console.OpenStandardInput();
        int value;
        while ((value = input.ReadByte()) >= 0) {
            if (value == 10) break;
            buffer.WriteByte((byte)value);
        }
        return Encoding.UTF8.GetString(buffer.ToArray());
    }
    static Request ReadRequest() {
        var serializer = new JavaScriptSerializer { MaxJsonLength = 32 << 20 };
        return serializer.Deserialize<Request>(ReadRequestLine());
    }
    static Dictionary<string,string> FilteredEnvironment(Dictionary<string,string> environment) {
        var filtered = new Dictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        if (environment == null) return filtered;
        foreach (var pair in environment) {
            if (String.IsNullOrEmpty(pair.Key) || String.IsNullOrEmpty(pair.Value)) continue;
            if (!System.Text.RegularExpressions.Regex.IsMatch(pair.Key, "^[A-Za-z_][A-Za-z0-9_]*$")) continue;
            if (DroppedEnvironment.Any(word => pair.Key.IndexOf(word, StringComparison.OrdinalIgnoreCase) >= 0)) continue;
            if (pair.Value.IndexOf('\0') >= 0) continue;
            filtered[pair.Key] = pair.Value;
        }
        return filtered;
    }
    static bool IsLogical(string path) { return !String.IsNullOrEmpty(path) && path[0] == '/'; }
    static string LogicalRelative(string path) { return path.TrimStart('/').Replace('/', '\\'); }

    static Guid RequireIdentity(Request request) {
        if (String.IsNullOrEmpty(request.identity)) throw new PrepareException("invalid_request", "The workspace identity is missing");
        return IdentityGuid(request.identity);
    }
    static List<Mount> RequireMounts(Request request) {
        if (request.mounts == null || request.mounts.Count == 0) throw new PrepareException("invalid_request", "The command has no authorized folder");
        foreach (var mount in request.mounts)
            if (mount == null || String.IsNullOrEmpty(mount.path) || String.IsNullOrEmpty(mount.source))
                throw new PrepareException("invalid_request", "A command mount is incomplete");
        return request.mounts;
    }
    static HashSet<string> Holes(Request request) {
        var holes = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (request.excluded != null)
            foreach (string raw in request.excluded)
                if (!String.IsNullOrEmpty(raw)) holes.Add(FullLocal(raw));
        return holes;
    }

    static int Authorize(Request request) {
        Guid id = RequireIdentity(request);
        var mounts = RequireMounts(request);
        IntPtr sid = EnsureProfile(ProfileName(id));
        try {
            var roots = new Dictionary<string,int>(StringComparer.OrdinalIgnoreCase);
            foreach (var mount in mounts) {
                string source;
                try { source = FullLocal(mount.source); }
                catch (Exception) { throw new PrepareException("invalid_request", "The workspace folder is not a local path", mount.source); }
                if (!Directory.Exists(source)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + source, source);
                roots[source] = mount.writable ? 3 : 2;
            }
            var holes = Holes(request);
            ApplyAccess(roots, holes, SidValue(sid));
            if (!String.IsNullOrEmpty(request.stateRoot)) {
                string state = FullLocal(request.stateRoot);
                Guid manifestId = id;
                var previous = LoadManifest(state, manifestId);
                foreach (string path in previous.Keys)
                    if (!roots.ContainsKey(path)) Revoke(path, SidValue(sid), true);
                SaveManifest(state, manifestId, request.identity, roots);
            }
            return 0;
        } finally { FreeSid(sid); }
    }

    static int Reconcile(Request request) {
        if (String.IsNullOrEmpty(request.stateRoot)) throw new PrepareException("invalid_request", "Reconciliation needs a state root");
        string state = FullLocal(request.stateRoot);
        Directory.CreateDirectory(state);
        var roots = new Dictionary<string,int>(StringComparer.OrdinalIgnoreCase);
        if (request.roots != null)
            foreach (var row in request.roots) {
                if (row == null || String.IsNullOrEmpty(row.path)) continue;
                string path = FullLocal(row.path);
                roots[path] = row.writable ? 3 : 2;
            }
        var holes = Holes(request);
        if (request.privatePaths != null)
            foreach (string raw in request.privatePaths)
                if (!String.IsNullOrEmpty(raw)) holes.Add(FullLocal(raw));
        int revoked = 0;
        foreach (string target in Directory.GetFiles(state, "grants-*.json").OrderBy(p => p)) {
            var row = ReadManifest(target);
            if (row == null || row.grants == null) continue;
            Guid id;
            string name = Path.GetFileNameWithoutExtension(target).Substring("grants-".Length);
            if (!Guid.TryParseExact(name, "N", out id)) continue;
            IntPtr sid;
            int derived = DeriveAppContainerSidFromAppContainerName(ProfileName(id), out sid);
            if (derived != 0) continue;
            try {
                string value = SidValue(sid);
                var remaining = new Dictionary<string,int>(StringComparer.OrdinalIgnoreCase);
                foreach (var grant in row.grants) {
                    if (!roots.ContainsKey(grant.Key)) { Revoke(grant.Key, value, true); revoked++; }
                    else remaining[grant.Key] = roots[grant.Key];
                }
                string workspace = row.workspace;
                if (String.IsNullOrEmpty(workspace) || !roots.ContainsKey(workspace)) {
                    foreach (string path in remaining.Keys) { Revoke(path, value, true); revoked++; }
                    int deleted = DeleteAppContainerProfile(ProfileName(id));
                    if (deleted == 0 || deleted == FileNotFound || deleted == PathNotFound) File.Delete(target);
                    else WriteManifest(target, workspace, new Dictionary<string,int>());
                    continue;
                }
                ApplyAccess(remaining, holes, value);
                WriteManifest(target, workspace, remaining);
            } finally { FreeSid(sid); }
        }
        return 0;
    }

    static Sandbox Build(Request request, string sid, Guid id) {
        var mounts = RequireMounts(request);
        bool logical = mounts.Any(mount => IsLogical(mount.path));
        var sandbox = new Sandbox();
        var java = new List<KeyValuePair<string,string>>();
        try {
            string baseDir = Path.Combine(Path.GetTempPath(), "reduction-command-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(baseDir);
            sandbox.Root = baseDir;
            string tree = Path.Combine(baseDir, "tree");
            string bin = Path.Combine(tree, "bin");
            string scratch = Path.Combine(tree, "tmp");
            Directory.CreateDirectory(scratch);
            CopyRuntimeInto(bin);
            Acl(tree, "/grant", "*" + sid + ":(OI)(CI)RX");
            Acl(bin, "/grant", "*" + sid + ":(OI)(CI)RX");
            Acl(scratch, "/grant", "*" + sid + ":(OI)(CI)M");
            string cwd = request.cwd;
            if (logical) {
                foreach (var mount in mounts) {
                    if (!IsLogical(mount.path)) throw new PrepareException("invalid_request", "Mixed logical and absolute mounts are not supported", mount.path);
                    string source = FullLocal(mount.source);
                    if (!Directory.Exists(source)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + source, source);
                    string link = Path.Combine(tree, LogicalRelative(mount.path));
                    Junction(link, source);
                    java.Add(new KeyValuePair<string,string>(source, "/" + LogicalRelative(mount.path).Replace('\\', '/')));
                }
                if (!IsLogical(cwd)) throw new PrepareException("invalid_request", "A logical command needs a logical working directory", cwd);
                if (cwd == "/workspace" || cwd.StartsWith("/workspace/")) {
                    sandbox.Drive = new Drive(tree);
                    sandbox.Cwd = sandbox.Drive.Root + LogicalRelative(cwd);
                } else throw new PrepareException("invalid_request", "The command must start in /workspace", cwd);
            } else {
                cwd = FullLocal(request.cwd);
                if (!Directory.Exists(cwd)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + cwd, cwd);
                sandbox.Cwd = cwd;
            }
            var env = FilteredEnvironment(request.environment);
            string path = bin;
            env["PATH"] = path;
            env["HOME"] = scratch;
            env["TMP"] = env["TEMP"] = scratch;
            env["PWD"] = "/workspace";
            env["GIT_CONFIG_NOSYSTEM"] = "1";
            env["GIT_CONFIG_GLOBAL"] = "NUL";
            if (logical) {
                foreach (var pair in env.ToList()) env[pair.Key] = MapValue(pair.Value, java);
            }
            if (request.callback != null) {
                if (!String.Equals(request.callback.kind, "pipe", StringComparison.OrdinalIgnoreCase) || String.IsNullOrEmpty(request.callback.name))
                    throw new PrepareException("invalid_request", "Unsupported card callback");
                string self = System.Reflection.Assembly.GetExecutingAssembly().Location;
                File.Copy(self, Path.Combine(bin, "reduction-card.exe"), true);
                File.WriteAllText(Path.Combine(bin, "reduction"), "#!/bin/sh\nexec reduction-card.exe card-cli \"$@\"\n", new UTF8Encoding(false));
                env["REDUCTION_CARD_PIPE"] = request.callback.name;
                env["REDUCTION_CARD_TOKEN"] = request.callback.token ?? "";
            }
            sandbox.Environment = env;
            var argv = request.argv;
            if (argv == null || argv.Length == 0) throw new PrepareException("invalid_request", "The command has no program");
            if (argv[0] == "/bin/sh") {
                // A script file avoids the single-command `sh -c` edge cases on Windows.
                string scriptFile = Path.Combine(scratch, "task");
                string script;
                var tail = argv.Skip(1).ToList();
                if (tail.Count >= 2 && tail[0].StartsWith("-") && tail[0].Contains("c")) script = tail[1];
                else script = String.Join(" ", tail);
                File.WriteAllText(scriptFile, script, new UTF8Encoding(false));
                sandbox.Argv = new[] { Path.Combine(bin, "busybox.exe"), "sh", scriptFile };
            } else if (argv[0] == "git") {
                sandbox.Argv = new[] { Path.Combine(bin, "git.exe") }.Concat(argv.Skip(1)).ToArray();
            } else if (argv[0] == "reduction-verify-git") {
                throw new PrepareException("unsupported", "Git verification is not a command operation");
            } else {
                var resolved = new List<string>();
                foreach (string arg in argv) resolved.Add(logical && arg.Length >= 3 && Char.IsLetter(arg[0]) && arg[1] == ':' ? MapValue(arg, java) : arg);
                sandbox.Argv = resolved.ToArray();
            }
            return sandbox;
        } catch {
            sandbox.Dispose();
            throw;
        }
    }

    static int Execute(Request request) {
        Guid id = RequireIdentity(request);
        IntPtr sid = EnsureProfile(ProfileName(id));
        try {
            string sidValue = SidValue(sid);
            Sandbox sandbox;
            try { sandbox = Build(request, sidValue, id); }
            catch (PrepareException) { throw; }
            catch (Exception error) { throw new PrepareException("prepare_failed", error.Message); }
            try {
                try {
                    int code = RunForward(sid, sandbox.Cwd, sandbox.Argv, sandbox.Environment,
                        request.timeoutMs > 0 ? request.timeoutMs : 600000);
                    return code;
                } catch (PrepareException) { throw; }
                catch (Exception error) {
                    // The command may have started; do not claim a prepare failure.
                    WriteStderr("Workspace command failed after start: " + error.Message);
                    return CommandStartedFailureExit;
                }
            } finally { sandbox.Dispose(); }
        } finally { FreeSid(sid); }
    }
    static void WriteStderr(string text) {
        byte[] bytes = Encoding.UTF8.GetBytes(text + "\n");
        var error = Console.OpenStandardError();
        error.Write(bytes, 0, bytes.Length);
        error.Flush();
    }
    static int FailPrepare(PrepareException error) {
        var row = new Dictionary<string,object> {
            { "stage", "prepare" }, { "code", error.code }, { "message", error.Message }
        };
        if (!String.IsNullOrEmpty(error.path)) row["path"] = error.path;
        string payload = new JavaScriptSerializer().Serialize(row);
        byte[] bytes = Encoding.UTF8.GetBytes(payload + "\n");
        var stderr = Console.OpenStandardError();
        stderr.Write(bytes, 0, bytes.Length);
        stderr.Flush();
        return PrepareExit;
    }

    static int CardCli(string[] args) {
        string pipe = Environment.GetEnvironmentVariable("REDUCTION_CARD_PIPE");
        string token = Environment.GetEnvironmentVariable("REDUCTION_CARD_TOKEN");
        if (String.IsNullOrEmpty(pipe)) { Console.Error.WriteLine("reduction: no card channel"); return 2; }
        var argv = args.Skip(1).ToArray();
        if (argv.Length == 0 || argv[0] != "card") {
            Console.Write("reduction card read NAME_OR_ID\nreduction card create NAME < document\nreduction card edit NAME_OR_ID < document\nreduction card move NAME_OR_ID --to FULL_NAME\nreduction card delete NAME_OR_ID\nreduction card restore TRASH_ID_OR_RECEIPT [--to FULL_NAME]\n");
            return 0;
        }
        var frame = new Dictionary<string,object> { { "argv", argv }, { "token", token ?? "" } };
        if (argv.Length >= 2 && (argv[1] == "create" || argv[1] == "edit")) {
            string input = new StreamReader(Console.OpenStandardInput(), Encoding.UTF8).ReadToEnd();
            if (input.Length > 4 * 1024 * 1024) { Console.Error.WriteLine("CLI input exceeds 4 MiB; split the operation"); return 2; }
            frame["input"] = input;
        }
        try {
            using (var client = new NamedPipeClientStream(".", pipe, PipeDirection.InOut)) {
                client.Connect(15000);
                byte[] request = Encoding.UTF8.GetBytes(new JavaScriptSerializer().Serialize(frame) + "\n");
                client.Write(request, 0, request.Length);
                client.Flush();
                var reader = new StreamReader(client, Encoding.UTF8);
                string line = reader.ReadLine();
                if (String.IsNullOrEmpty(line)) { Console.Error.WriteLine("reduction: no card reply"); return 2; }
                var reply = new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(line);
                object ok, text;
                reply.TryGetValue("ok", out ok);
                reply.TryGetValue("text", out text);
                string body = text == null ? "" : text.ToString();
                if (ok is bool && (bool)ok) { Console.Out.Write(body); Console.Out.Write("\n"); return 0; }
                Console.Error.Write(body); Console.Error.Write("\n");
                return 1;
            }
        } catch (Exception error) {
            Console.Error.WriteLine("reduction: " + error.Message);
            return 2;
        }
    }

    // A card bridge: this process owns the sandbox-side pipe and relays each one-shot
    // request to the host over its own stdin/stdout, which the host reads reliably.
    static int CardServer(string name, string identity) {
        if (String.IsNullOrEmpty(name) || String.IsNullOrEmpty(identity)) throw new ArgumentException("card-server NAME IDENTITY");
        Guid id = IdentityGuid(identity);
        IntPtr sid = EnsureProfile(ProfileName(id));
        try {
            var security = new PipeSecurity();
            security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(sid), PipeAccessRights.FullControl, AccessControlType.Allow));
            var user = WindowsIdentity.GetCurrent().User;
            if (user != null) security.AddAccessRule(new PipeAccessRule(user, PipeAccessRights.FullControl, AccessControlType.Allow));
            var stdin = Console.OpenStandardInput();
            var stdout = Console.OpenStandardOutput();
            using (var server = new NamedPipeServerStream(name, PipeDirection.InOut, 1,
                PipeTransmissionMode.Byte, PipeOptions.None, 1 << 16, 1 << 16, security)) {
                // The pipe exists before READY, so a command started after this line can connect at once.
                Console.Out.WriteLine("READY"); Console.Out.Flush();
                while (true) {
                    server.WaitForConnection();
                    byte[] request = ReadLine(server);
                    if (request == null) { server.Disconnect(); continue; }
                    WriteLine(stdout, request);
                    byte[] reply = ReadLine(stdin);
                    if (reply == null) return 0;
                    WriteLine(server, reply);
                    server.Disconnect();
                }
            }
        } finally { FreeSid(sid); }
    }
    static byte[] ReadLine(Stream stream) {
        var buffer = new MemoryStream();
        int value;
        while ((value = stream.ReadByte()) >= 0) {
            if (value == 10) return buffer.ToArray();
            buffer.WriteByte((byte)value);
        }
        return null;
    }
    static void WriteLine(Stream stream, byte[] line) {
        stream.Write(line, 0, line.Length);
        stream.WriteByte((byte)10);
        stream.Flush();
    }

    public static int Main(string[] args) {
        IntPtr sid = IntPtr.Zero;
        try {
            if (IntPtr.Size != 8) throw new ArgumentException("Expected a 64-bit supervisor");
            if (args.Length == 0) {
                Request first;
                try { first = ReadRequest(); }
                catch (Exception error) { throw new ArgumentException("Invalid workspace request: " + error.Message); }
                try {
                    if (first.op == "card-server") {
                        if (first.callback == null) throw new ArgumentException("A card server needs a channel name");
                        return CardServer(first.callback.name, first.identity);
                    }
                    if (first.op == "authorize") return Authorize(first);
                    if (first.op == "reconcile") return Reconcile(first);
                    if (first.op == "execute") return Execute(first);
                    throw new ArgumentException("Unsupported workspace request");
                } catch (PrepareException error) { return FailPrepare(error); }
                catch (Exception error) { return FailPrepare(new PrepareException("prepare_failed", error.Message)); }
            }
            if (args[0] == "card-cli") return CardCli(args);
            if (args[0] == "card") return CardCli(new[] { "card-cli" }.Concat(args).ToArray());
            if (args[0] == "authorize") {
                try { return Authorize(ReadRequest()); }
                catch (PrepareException error) { return FailPrepare(error); }
                catch (Exception error) { return FailPrepare(new PrepareException("prepare_failed", error.Message)); }
            }
            if (args[0] == "reconcile") {
                try { return Reconcile(ReadRequest()); }
                catch (PrepareException error) { return FailPrepare(error); }
                catch (Exception error) { return FailPrepare(new PrepareException("prepare_failed", error.Message)); }
            }
            if (args[0] == "execute") {
                try { return Execute(ReadRequest()); }
                catch (PrepareException error) { return FailPrepare(error); }
                catch (Exception error) { return FailPrepare(new PrepareException("prepare_failed", error.Message)); }
            }
            if (args[0] == "--identity" && args.Length == 2) {
                Console.WriteLine(IdentityGuid(args[1]).ToString());
                return 0;
            }
            if (args[0] == "--sid" && args.Length == 2) {
                sid = EnsureProfile(ProfileName(IdentityFromValue(args[1])));
                Console.WriteLine(SidValue(sid));
                return 0;
            }
            Guid id;
            if (args.Length < 2 || (!Guid.TryParseExact(args[1], "D", out id) && !Guid.TryParseExact(args[1], "N", out id)))
                throw new ArgumentException("Expected a workspace identity");
            string profile = ProfileName(id);
            if (args[0] == "--derive" && args.Length == 2) {
                // Read-only lookup for reconciliation; never creates or changes the profile.
                Marshal.ThrowExceptionForHR(DeriveAppContainerSidFromAppContainerName(profile, out sid));
                Console.WriteLine(SidValue(sid));
            } else if (args[0] == "--delete" && args.Length == 2) {
                int deleted = DeleteAppContainerProfile(profile);
                // Deleting an already absent profile is the desired end state.
                if (deleted != 0 && deleted != FileNotFound && deleted != NotFound)
                    Marshal.ThrowExceptionForHR(deleted);
            } else if (args[0] == "run" || args[0] == "run-spec") {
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
            } else throw new ArgumentException("Unsupported workspace supervisor operation");
            return 0;
        } catch (Exception e) { Console.Error.WriteLine("Windows workspace supervisor: " + e.Message); return PrepareExit; }
        finally { if (sid != IntPtr.Zero) FreeSid(sid); }
    }
    static Guid IdentityFromValue(string value) {
        Guid id;
        if (Guid.TryParseExact(value, "D", out id)) return id;
        if (Guid.TryParseExact(value, "N", out id)) return id;
        return IdentityGuid(value);
    }
}
