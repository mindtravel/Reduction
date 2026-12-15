using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using Microsoft.Win32.SafeHandles;

// The one trusted Windows workspace helper. It derives a stable capability SID from each
// authorized folder, records the folder's write grant once when the settings authorize it,
// and runs each command under a restricted token that carries the SIDs of the writable
// folders for that command. Reads and the network are the signed-in user's; the terminal
// only fails when it writes outside a writable folder. The host sends one request per
// command (execute) or settings change (reconcile); a command's stdout/stderr are this
// process's pipes and its exit code is this process's exit code.
internal static class WorkspaceCommand {
    const uint WaitObject = 0, WaitTimeout = 258;
    const uint StartFlags = 0x00080000 | 0x00000400 | 0x08000000 | 0x00000100; // extended startup, Unicode, no window, std handles
    const uint KillOnClose = 0x2000, JobMemory = 0x200, ActiveProcess = 0x8;
    const int JobAccounting = 1, JobProcessIds = 3, JobLimits = 9, MaxWorkers = 32;
    const int HandleList = 0x20002, JobList = 0x2000d;
    const int TokenQuery = 0x0008, TokenDuplicate = 0x0002, TokenAssignPrimary = 0x0001;
    const uint TokenAll = 0xF01FF;
    const int TokenGroups = 2, TokenDefaultDaclClass = 6;
    const uint DisableMaxPrivilege = 0x01, LuaToken = 0x04, WriteRestricted = 0x08;
    const int WinWorldSid = 1;
    const uint GenericAll = 0x10000000, ReadControlRight = 0x00020000;
    const int AlreadyExists = unchecked((int)0x800700B7), FileNotFound = unchecked((int)0x80070002);
    const int PathNotFound = unchecked((int)0x80070003), NotFound = unchecked((int)0x80070490);
    const int PrepareExit = 125, CommandStartedFailureExit = 126, HelperTimeoutExit = 124;
    const int DefaultOutputLimit = 1048576;
    static readonly IntPtr Invalid = new IntPtr(-1);
    static readonly string HERE = AppDomain.CurrentDomain.BaseDirectory;
    static readonly Guid LegacyIdentityNamespace = new Guid("6c5b7f43-0f0e-4f0b-9d0f-1d7a0a7d8e11");
    static readonly string[] DroppedEnvironment = { "KEY", "PASSWORD", "SECRET", "TOKEN" };

    [StructLayout(LayoutKind.Sequential)] struct Sa { public int size; public IntPtr descriptor; public int inherit; }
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
    [StructLayout(LayoutKind.Sequential)] struct SIDAndAttributes { public IntPtr sid; public uint attributes; }
    [StructLayout(LayoutKind.Sequential)] struct Trustee {
        public IntPtr multipleTrustee; public int multipleTrusteeOperation;
        public int trusteeForm; public int trusteeType; public IntPtr name;
    }
    [StructLayout(LayoutKind.Sequential)] struct ExplicitAccess {
        public uint access; public int mode; public int inheritance; public Trustee trustee;
    }
    [StructLayout(LayoutKind.Sequential)] struct TokenDefaultDacl { public IntPtr acl; }
    [StructLayout(LayoutKind.Sequential)] struct Luid { public uint low; public int high; }
    [StructLayout(LayoutKind.Sequential)] struct TokenPrivileges { public uint count; public Luid luid; public uint attributes; }

    [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern IntPtr CreateJobObject(IntPtr sa, string name);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool SetInformationJobObject(IntPtr job, int info, ref Limits value, int size);
    [DllImport("kernel32.dll", SetLastError=true, EntryPoint="QueryInformationJobObject")] static extern bool AccountingInfo(IntPtr job, int info, out Accounting value, int size, IntPtr used);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool QueryInformationJobObject(IntPtr job, int info, IntPtr value, int size, IntPtr used);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool TerminateJobObject(IntPtr job, uint code);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool InitializeProcThreadAttributeList(IntPtr p, int count, uint flags, ref IntPtr bytes);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool UpdateProcThreadAttribute(IntPtr p, uint flags, IntPtr attribute, IntPtr value, IntPtr size, IntPtr prev, IntPtr used);
    [DllImport("kernel32.dll")] static extern void DeleteProcThreadAttributeList(IntPtr p);
    [DllImport("advapi32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool CreateProcessAsUserW(IntPtr token, string app, StringBuilder line, IntPtr processSa, IntPtr threadSa, bool inherit, uint flags, IntPtr env, string cwd, ref StartupEx startup, out Child child);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool CreateProcessW(string app, StringBuilder line, IntPtr processSa, IntPtr threadSa, bool inherit, uint flags, IntPtr env, string cwd, ref StartupEx startup, out Child child);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool CreatePipe(out IntPtr read, out IntPtr write, ref Sa sa, int size);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool SetHandleInformation(IntPtr handle, uint mask, uint flags);
    [DllImport("kernel32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern IntPtr CreateFileW(string name, uint access, uint share, ref Sa sa, uint disposition, uint flags, IntPtr template);
    [DllImport("kernel32.dll", SetLastError=true)] static extern uint WaitForSingleObject(IntPtr h, uint timeout);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool GetExitCodeProcess(IntPtr h, out uint code);
    [DllImport("kernel32.dll", SetLastError=true)] static extern bool CloseHandle(IntPtr h);

    [DllImport("advapi32.dll", SetLastError=true)] static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool GetTokenInformation(IntPtr token, int info, IntPtr buffer, int length, out int needed);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool CreateRestrictedToken(IntPtr token, uint flags, uint disableCount, [In] SIDAndAttributes[] disableSids, uint deleteCount, IntPtr deleteSids, uint restrictCount, [In] SIDAndAttributes[] restrictSids, out IntPtr newToken);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool CreateWellKnownSid(int type, IntPtr domain, IntPtr sid, ref int size);
    [DllImport("advapi32.dll", SetLastError=true)] static extern int GetLengthSid(IntPtr sid);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool CopySid(int length, IntPtr target, IntPtr source);
    [DllImport("advapi32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool ConvertStringSidToSid(string value, out IntPtr sid);
    [DllImport("advapi32.dll")] static extern int SetEntriesInAclW(uint count, [In] ExplicitAccess[] entries, IntPtr old, out IntPtr newAcl);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool SetTokenInformation(IntPtr token, int cls, ref TokenDefaultDacl info, int size);
    [DllImport("advapi32.dll", SetLastError=true, CharSet=CharSet.Unicode)] static extern bool LookupPrivilegeValue(string system, string name, out Luid luid);
    [DllImport("advapi32.dll", SetLastError=true)] static extern bool AdjustTokenPrivileges(IntPtr token, bool disableAll, ref TokenPrivileges state, int length, IntPtr previous, IntPtr used);
    [DllImport("kernel32.dll")] static extern IntPtr LocalFree(IntPtr memory);
    [DllImport("userenv.dll", CharSet=CharSet.Unicode)] static extern int DeriveAppContainerSidFromAppContainerName(string name, out IntPtr sid);
    [DllImport("userenv.dll", CharSet=CharSet.Unicode)] static extern int DeleteAppContainerProfile(string name);
    [DllImport("advapi32.dll")] static extern IntPtr FreeSid(IntPtr sid);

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
        public void Dispose() {
            if (initialized) DeleteProcThreadAttributeList(Address);
            if (Address != IntPtr.Zero) Marshal.FreeHGlobal(Address);
            foreach (IntPtr p in values) Marshal.FreeHGlobal(p);
        }
    }
    sealed class Capture : IDisposable {
        internal IntPtr writer;
        readonly FileStream input;
        readonly Stream forward;
        Thread drain;
        Exception failure;
        public Capture(ref Sa sa, Stream forward) {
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
                    while ((n = input.Read(buffer, 0, buffer.Length)) > 0) { forward.Write(buffer, 0, n); forward.Flush(); }
                } catch (Exception e) { failure = e; }
            });
            drain.IsBackground = true; drain.Start();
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

    // ---- capability SIDs and the restricted token ----

    static string SidForKey(string key) {
        byte[] hash;
        using (var sha = SHA256.Create()) hash = sha.ComputeHash(Encoding.UTF8.GetBytes(key.ToLowerInvariant()));
        return "S-1-5-21-" + BitConverter.ToUInt32(hash, 0) + "-" + BitConverter.ToUInt32(hash, 4) + "-"
            + BitConverter.ToUInt32(hash, 8) + "-" + BitConverter.ToUInt32(hash, 12);
    }
    static string SidFor(string path) { return SidForKey(FullLocal(path)); }
    static IntPtr LogonSid(IntPtr token) {
        int needed;
        GetTokenInformation(token, TokenGroups, IntPtr.Zero, 0, out needed);
        IntPtr buffer = Marshal.AllocHGlobal(needed);
        try {
            Check(GetTokenInformation(token, TokenGroups, buffer, needed, out needed), "GetTokenInformation(TokenGroups)");
            int count = Marshal.ReadInt32(buffer, 0);
            int start = IntPtr.Size == 8 ? 8 : 4, stride = IntPtr.Size == 8 ? 16 : 8;
            for (int i = 0; i < count; i++) {
                uint attributes = (uint)Marshal.ReadInt32(buffer, start + i * stride + IntPtr.Size);
                if ((attributes & 0xC0000000) != 0xC0000000) continue;
                IntPtr source = Marshal.ReadIntPtr(buffer, start + i * stride);
                int length = GetLengthSid(source);
                IntPtr copy = Marshal.AllocHGlobal(length);
                Check(CopySid(length, copy, source), "CopySid");
                return copy;
            }
            throw new Exception("no logon SID in the token");
        } finally { Marshal.FreeHGlobal(buffer); }
    }
    static IntPtr WorldSid() {
        int size = 0;
        CreateWellKnownSid(WinWorldSid, IntPtr.Zero, IntPtr.Zero, ref size);
        IntPtr sid = Marshal.AllocHGlobal(size);
        Check(CreateWellKnownSid(WinWorldSid, IntPtr.Zero, sid, ref size), "CreateWellKnownSid");
        return sid;
    }
    static void SetDefaultDacl(IntPtr token, IntPtr logon) {
        IntPtr owner;
        Check(ConvertStringSidToSid("S-1-3-4", out owner), "owner rights SID");
        var entries = new ExplicitAccess[2];
        entries[0].access = GenericAll;
        entries[0].mode = 1;
        entries[0].trustee.name = logon;
        entries[1].access = ReadControlRight;
        entries[1].mode = 1;
        entries[1].trustee.name = owner;
        IntPtr acl;
        int result = SetEntriesInAclW(2, entries, IntPtr.Zero, out acl);
        if (result != 0) throw new Win32Exception(result, "SetEntriesInAcl");
        var info = new TokenDefaultDacl();
        info.acl = acl;
        Check(SetTokenInformation(token, TokenDefaultDaclClass, ref info, Marshal.SizeOf(typeof(TokenDefaultDacl))), "SetTokenInformation(TokenDefaultDacl)");
        LocalFree(owner);
    }
    static void EnableChangeNotify(IntPtr token) {
        Luid luid;
        Check(LookupPrivilegeValue(null, "SeChangeNotifyPrivilege", out luid), "LookupPrivilegeValue");
        var state = new TokenPrivileges();
        state.count = 1;
        state.luid = luid;
        state.attributes = 2;
        Check(AdjustTokenPrivileges(token, false, ref state, 0, IntPtr.Zero, IntPtr.Zero), "AdjustTokenPrivileges");
    }
    static IntPtr CreateTokenForSids(List<string> sids) {
        IntPtr baseToken = IntPtr.Zero, logon = IntPtr.Zero, world = IntPtr.Zero, token = IntPtr.Zero;
        var capabilitySids = new List<IntPtr>();
        try {
            Check(OpenProcessToken(GetCurrentProcess(), TokenAll, out baseToken), "OpenProcessToken");
            logon = LogonSid(baseToken);
            world = WorldSid();
            var entries = new List<SIDAndAttributes>();
            foreach (string value in sids) {
                IntPtr sid;
                Check(ConvertStringSidToSid(value, out sid), "ConvertStringSidToSid");
                capabilitySids.Add(sid);
                entries.Add(new SIDAndAttributes { sid = sid });
            }
            entries.Add(new SIDAndAttributes { sid = logon });
            entries.Add(new SIDAndAttributes { sid = world });
            // The account directory grants the current user access only with an enabled LOCAL SID.
            // Keep the normal user's read access elsewhere, but never carry this group into tickets.
            IntPtr local;
            Check(ConvertStringSidToSid("S-1-2-0", out local), "ConvertStringSidToSid");
            capabilitySids.Add(local);
            Check(CreateRestrictedToken(baseToken, DisableMaxPrivilege | LuaToken | WriteRestricted,
                1, new[] { new SIDAndAttributes { sid = local } }, 0, IntPtr.Zero, (uint)entries.Count, entries.ToArray(), out token), "CreateRestrictedToken");
            SetDefaultDacl(token, logon);
            EnableChangeNotify(token);
            return token;
        } catch {
            if (token != IntPtr.Zero) CloseHandle(token);
            throw;
        } finally {
            foreach (IntPtr sid in capabilitySids) LocalFree(sid);
            if (logon != IntPtr.Zero) Marshal.FreeHGlobal(logon);
            if (world != IntPtr.Zero) Marshal.FreeHGlobal(world);
            if (baseToken != IntPtr.Zero) CloseHandle(baseToken);
        }
    }
    // ---- ACL grants, recorded once per authorization ----

    static bool IsDirectory(string path) { return Directory.Exists(path); }
    static DirectorySecurity DirectoryAcl(string path) { return new DirectoryInfo(path).GetAccessControl(); }
    static void SaveDirectoryAcl(string path, DirectorySecurity security) { new DirectoryInfo(path).SetAccessControl(security); }
    static FileSecurity FileAcl(string path) { return new FileInfo(path).GetAccessControl(); }
    static void SaveFileAcl(string path, FileSecurity security) { new FileInfo(path).SetAccessControl(security); }
    static bool RemoveExplicit(FileSystemSecurity security, string sid) {
        bool removed = false;
        foreach (FileSystemAccessRule rule in security.GetAccessRules(true, false, typeof(SecurityIdentifier))) {
            if (!String.Equals(rule.IdentityReference.Value, sid, StringComparison.OrdinalIgnoreCase)) continue;
            security.RemoveAccessRuleSpecific(rule);
            removed = true;
        }
        return removed;
    }
    static void Revoke(string path, string sid) {
        if (Directory.Exists(path)) {
            var security = DirectoryAcl(path);
            if (RemoveExplicit(security, sid)) SaveDirectoryAcl(path, security);
        } else if (File.Exists(path)) {
            var security = FileAcl(path);
            if (RemoveExplicit(security, sid)) SaveFileAcl(path, security);
        }
    }
    // Only legacy AppContainer grants could have explicit entries on immediate children.
    // Current grants are inherited from the root. Reading a drive's children here can
    // abort unrelated registrations on protected system files.
    static void RevokeLegacy(string path, string sid) {
        Revoke(path, sid);
        if (!Directory.Exists(path)) return;
        foreach (string child in Children(path))
            if (!IsReparse(child)) Revoke(child, sid);
    }
    // Compare the exact rule the framework will persist. An Allow rule for Modify also
    // carries Synchronize. Rewriting an unchanged inheritable rule walks the entire tree.
    static void EnsureRule(string path, string sid, AccessControlType access, bool protect = false) {
        var security = DirectoryAcl(path);
        var desired = new FileSystemAccessRule(new SecurityIdentifier(sid), FileSystemRights.Modify,
            InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, access);
        bool detach = protect && !security.AreAccessRulesProtected;
        if (detach) security.SetAccessRuleProtection(true, true);
        var existing = security.GetAccessRules(true, false, typeof(SecurityIdentifier))
            .Cast<FileSystemAccessRule>().Where(rule => rule.IdentityReference.Equals(desired.IdentityReference)).ToList();
        if (!detach && existing.Count == 1) {
            var rule = existing[0];
            if (rule.AccessControlType == desired.AccessControlType && rule.FileSystemRights == desired.FileSystemRights &&
                rule.InheritanceFlags == desired.InheritanceFlags && rule.PropagationFlags == desired.PropagationFlags) return;
        }
        foreach (var rule in existing) security.RemoveAccessRuleSpecific(rule);
        security.AddAccessRule(desired);
        SaveDirectoryAcl(path, security);
    }
    static bool SameRights(FileSystemRights left, FileSystemRights right) {
        return (left & ~FileSystemRights.Synchronize) == (right & ~FileSystemRights.Synchronize);
    }
    static void EnsureDeny(string path, string sid, FileSystemRights rights) {
        var security = DirectoryAcl(path);
        var desired = new FileSystemAccessRule(new SecurityIdentifier(sid), rights,
            InheritanceFlags.None, PropagationFlags.None, AccessControlType.Deny);
        var matching = security.GetAccessRules(true, false, typeof(SecurityIdentifier))
            .Cast<FileSystemAccessRule>()
            .Where(rule => rule.IdentityReference.Equals(desired.IdentityReference) &&
                           rule.AccessControlType == AccessControlType.Deny && SameRights(rule.FileSystemRights, rights))
            .ToList();
        if (matching.Count == 1 && matching[0].InheritanceFlags == desired.InheritanceFlags &&
            matching[0].PropagationFlags == desired.PropagationFlags) return;
        foreach (var rule in matching) security.RemoveAccessRuleSpecific(rule);
        security.AddAccessRule(desired);
        SaveDirectoryAcl(path, security);
    }
    static void RemoveDenyRights(string path, string sid, FileSystemRights rights) {
        if (!Directory.Exists(path)) return;
        var security = DirectoryAcl(path);
        bool removed = false;
        foreach (FileSystemAccessRule rule in security.GetAccessRules(true, false, typeof(SecurityIdentifier))) {
            if (!String.Equals(rule.IdentityReference.Value, sid, StringComparison.OrdinalIgnoreCase)) continue;
            if (rule.AccessControlType != AccessControlType.Deny) continue;
            if (!SameRights(rule.FileSystemRights, rights)) continue;
            security.RemoveAccessRuleSpecific(rule);
            removed = true;
        }
        if (removed) SaveDirectoryAcl(path, security);
    }
    static void ApplyGitProtection(List<Root> roots, Manifest previous) {
        var desired = new Dictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        foreach (var root in roots) {
            if (!root.writable || !root.protectGit || !Directory.Exists(root.path)) continue;
            string git = Path.Combine(root.path, ".git");
            if (Directory.Exists(git) && !IsReparse(git)) desired[root.path] = git;
        }
        if (previous != null && previous.roots != null) {
            foreach (var old in previous.roots) {
                if (old == null || String.IsNullOrEmpty(old.path) || desired.ContainsKey(old.path)) continue;
                string git = Path.Combine(old.path, ".git");
                foreach (string sid in new[] { SidFor(old.path), "S-1-1-0" }) {
                    RemoveDenyRights(old.path, sid, FileSystemRights.DeleteSubdirectoriesAndFiles);
                    if (Directory.Exists(git) && !IsReparse(git)) RemoveDenyRights(git, sid, FileSystemRights.Delete);
                }
            }
        }
        foreach (var pair in desired) {
            // DELETE is not checked against the restricting SID by a write-restricted token, so the
            // capability SID deny is paired with Everyone; neither inherits into .git contents.
            foreach (string sid in new[] { SidFor(pair.Key), "S-1-1-0" }) {
                EnsureDeny(pair.Key, sid, FileSystemRights.DeleteSubdirectoriesAndFiles);
                EnsureDeny(pair.Value, sid, FileSystemRights.Delete);
            }
        }
    }
    static List<string> Children(string path) {
        try { return Directory.GetFileSystemEntries(path).ToList(); }
        catch (Exception) { return new List<string>(); }
    }
    static bool IsReparse(string path) {
        try { return (File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0; }
        catch (Exception) { return true; }
    }
    static bool Within(string path, string root) {
        string p = path.TrimEnd('\\'), r = root.TrimEnd('\\');
        return String.Equals(p, r, StringComparison.OrdinalIgnoreCase) ||
            p.StartsWith(r + "\\", StringComparison.OrdinalIgnoreCase);
    }
    // Application-owned paths live outside every ticket's reach: only SYSTEM and the current
    // user with the LOCAL logon group (which the workspace restricted token disables) may open
    // them. The protected DACL keeps existing non-sandbox user folders untouched elsewhere.
    static void ProtectPrivate(string path) {
        bool directory = Directory.Exists(path);
        if (!directory && !File.Exists(path)) return;
        string user = WindowsIdentity.GetCurrent().User.Value;
        string flags = directory ? "OICI" : "";
        string desired = "D:P(A;" + flags + ";FA;;;SY)(XA;" + flags + ";FA;;;" + user + ";(Member_of {SID(S-1-2-0)}))";
        if (directory) {
            var security = DirectoryAcl(path);
            if (security.AreAccessRulesProtected &&
                security.GetSecurityDescriptorSddlForm(AccessControlSections.Access).Contains("(Member_of {SID(S-1-2-0)})")) return;
            security.SetSecurityDescriptorSddlForm(desired, AccessControlSections.Access);
            SaveDirectoryAcl(path, security);
        } else {
            var security = FileAcl(path);
            if (security.AreAccessRulesProtected &&
                security.GetSecurityDescriptorSddlForm(AccessControlSections.Access).Contains("(Member_of {SID(S-1-2-0)})")) return;
            security.SetSecurityDescriptorSddlForm(desired, AccessControlSections.Access);
            SaveFileAcl(path, security);
        }
    }
    static List<Block> ApplyAccess(Dictionary<string,int> roots, HashSet<string> holes, List<Block> previousBlocks) {
        // One writable root keeps one inheritable Modify entry; a read-only root keeps none.
        // The root is never downgraded, so files and folders created below it inherit the SID.
        foreach (var root in roots.Keys.OrderBy(p => p.Split('\\').Length)) {
            if (!Directory.Exists(root)) continue;
            string sid = SidFor(root);
            if (roots[root] >= 3) EnsureRule(root, sid, AccessControlType.Allow);
            else Revoke(root, sid);
        }
        // The shared protected-root list is the same on both platforms. Mask every application
        // path from the restricted token; a writable root may not be hidden by its own ancestor.
        foreach (string hole in holes.OrderBy(p => p.Split('\\').Length)) ProtectPrivate(hole);
        // A folder the person registered as read-only inside a writable root would otherwise be
        // writable through the parent's inherited SID. Keep every inherited rule as it is and add
        // one explicit write deny for each writable ancestor's SID; reads are unaffected because
        // the token is write-restricted. Removing the read-only registration removes the deny.
        var desired = new List<Block>();
        foreach (var root in roots.Keys.OrderBy(p => p.Split('\\').Length)) {
            if (roots[root] >= 3 || !Directory.Exists(root)) continue;
            foreach (var ancestor in roots
                         .Where(row => row.Value >= 3 && !String.Equals(row.Key, root, StringComparison.OrdinalIgnoreCase)
                                       && Within(root, row.Key))
                         .OrderBy(row => row.Key.Split('\\').Length)) {
                desired.Add(new Block { path = root, sid = SidFor(ancestor.Key) });
            }
        }
        var keep = new HashSet<string>(desired.Select(block => Key(block.path, block.sid)), StringComparer.OrdinalIgnoreCase);
        if (previousBlocks != null) {
            foreach (var old in previousBlocks) {
                if (old == null || String.IsNullOrEmpty(old.path) || String.IsNullOrEmpty(old.sid)) continue;
                if (keep.Contains(Key(old.path, old.sid))) continue;
                RemoveBlock(old.path, old.sid);
            }
        }
        foreach (var block in desired) EnsureRule(block.path, block.sid, AccessControlType.Deny);
        return desired;
    }
    static string Key(string path, string sid) { return (path ?? "") + "|" + (sid ?? ""); }
    static void RemoveBlock(string path, string sid) {
        if (!Directory.Exists(path)) return;
        var security = DirectoryAcl(path);
        bool removed = false;
        foreach (FileSystemAccessRule rule in security.GetAccessRules(true, false, typeof(SecurityIdentifier))) {
            if (!String.Equals(rule.IdentityReference.Value, sid, StringComparison.OrdinalIgnoreCase)) continue;
            if (rule.AccessControlType != AccessControlType.Deny) continue;
            security.RemoveAccessRuleSpecific(rule);
            removed = true;
        }
        if (removed) SaveDirectoryAcl(path, security);
    }
    // ---- request shapes ----

    private sealed class Root {
        public string path { get; set; }
        public bool writable { get; set; }
        public bool protectGit { get; set; }
    }
    private sealed class Block { public string path { get; set; } public string sid { get; set; } }
    private sealed class Callback { public string url { get; set; } public string token { get; set; } }
    private sealed class Request {
        public string op { get; set; }
        public string cwd { get; set; }
        public string[] argv { get; set; }
        public Dictionary<string,string> environment { get; set; }
        public int? timeoutMs { get; set; }
        public int outputLimitBytes { get; set; }
        public List<string> writable { get; set; }
        public Callback callback { get; set; }
        public string stateRoot { get; set; }
        public string bin { get; set; }
        public string scratch { get; set; }
        public bool unrestricted { get; set; }
        public List<Root> roots { get; set; }
        public List<string> privatePaths { get; set; }
    }
    private sealed class Manifest {
        public int schema { get; set; }
        public List<Root> roots { get; set; }
        public List<string> privatePaths { get; set; }
        public List<string> verified { get; set; }
        public List<Block> blocks { get; set; }
    }
    private sealed class LegacyManifest { public int schema { get; set; } public string workspace { get; set; } public Dictionary<string,int> grants { get; set; } }
    sealed class PrepareException : Exception {
        public readonly string code, path;
        public PrepareException(string code, string message, string path = null) : base(message) { this.code = code; this.path = path; }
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
    static Dictionary<string,string> FilteredEnvironment(Dictionary<string,string> source) {
        var filtered = new Dictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        if (source == null) return filtered;
        foreach (var pair in source) {
            if (String.IsNullOrEmpty(pair.Key) || String.IsNullOrEmpty(pair.Value)) continue;
            if (!System.Text.RegularExpressions.Regex.IsMatch(pair.Key, "^[A-Za-z_][A-Za-z0-9_]*$")) continue;
            if (DroppedEnvironment.Any(word => pair.Key.IndexOf(word, StringComparison.OrdinalIgnoreCase) >= 0)) continue;
            if (pair.Value.IndexOf('\0') >= 0) continue;
            filtered[pair.Key] = pair.Value;
        }
        return filtered;
    }

    // ---- packaged runtimes ----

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

    // ---- command execution ----

    static List<string> WritableRoots(Request request) {
        var paths = new List<string>();
        if (request.writable != null) {
            foreach (string raw in request.writable) {
                if (String.IsNullOrEmpty(raw)) continue;
                string path = FullLocal(raw);
                if (!Directory.Exists(path)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + path, path);
                if (!paths.Contains(path, StringComparer.OrdinalIgnoreCase)) paths.Add(path);
            }
        }
        return paths;
    }
    static string Scratch(Request request, List<string> writable) {
        string scratch = !String.IsNullOrEmpty(request.scratch) ? FullLocal(request.scratch) : null;
        if (scratch == null && writable.Count > 0) scratch = Path.Combine(writable[0], ".reduction-tmp");
        if (scratch == null) throw new PrepareException("invalid_request", "The command has no writable folder");
        if (!writable.Any(path => Within(scratch, path)))
            throw new PrepareException("invalid_request", "The command scratch folder is not writable", scratch);
        Directory.CreateDirectory(scratch);
        return scratch;
    }
    static string[] ResolveArgv(Request request, string scratch) {
        var argv = request.argv;
        if (argv == null || argv.Length == 0) throw new PrepareException("invalid_request", "The command has no program");
        if (argv[0] == "/bin/sh") {
            var tail = argv.Skip(1).ToList();
            string script;
            if (tail.Count >= 2 && tail[0].StartsWith("-") && tail[0].Contains("c")) script = tail[1];
            else script = String.Join(" ", tail);
            return new[] { Busybox(), "sh", "-c", script };
        }
        if (argv[0] == "git") return new[] { GitRuntime() }.Concat(argv.Skip(1)).ToArray();
        return argv;
    }
    static Dictionary<string,string> CommandEnvironment(Request request, string scratch) {
        var env = FilteredEnvironment(request.environment);
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        string windows = Path.GetDirectoryName(system);
        string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        string userProfile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var path = new List<string>();
        if (!String.IsNullOrEmpty(request.bin)) path.Add(FullLocal(request.bin));
        // Schannel cannot acquire credentials under a write-restricted token.
        // Only the ticket's curl uses the packaged TLS client. Keep the host PATH intact.
        string curl = Path.Combine(HERE, "curl");
        if (File.Exists(Path.Combine(curl, "curl.exe"))) path.Add(curl);
        string configured;
        env.TryGetValue("PATH", out configured);
        // Preserve program lookup without inheriting credentials, profile scripts or a relative search root.
        foreach (string source in new[] { configured, Environment.GetEnvironmentVariable("PATH") }) {
            if (String.IsNullOrEmpty(source)) continue;
            foreach (string entry in source.Split(';')) {
                string dir = entry.Trim().Trim('"');
                if (dir.Length >= 3 && Char.IsLetter(dir[0]) && dir[1] == ':' && (dir[2] == '\\' || dir[2] == '/'))
                    path.Add(dir);
            }
        }
        path.Add(system);
        path.Add(Path.Combine(system, "WindowsPowerShell", "v1.0"));
        path.Add(Path.GetDirectoryName(Busybox()));
        path.Add(Path.GetDirectoryName(GitRuntime()));
        string bundle = Directory.GetParent(HERE.TrimEnd(Path.DirectorySeparatorChar)).FullName;
        string runtime = Path.Combine(bundle, "card-runtime");
        if (Directory.Exists(runtime))
            path.AddRange(Directory.GetDirectories(runtime).Where(dir => File.Exists(Path.Combine(dir, Path.GetFileName(dir) + ".exe"))));
        env["PATH"] = String.Join(";", path.Distinct(StringComparer.OrdinalIgnoreCase));
        env["ComSpec"] = Path.Combine(system, "cmd.exe");
        env["HOSTNAME"] = "workspace";
        env["LOCALAPPDATA"] = local;
        env["USERPROFILE"] = userProfile;
        env["SystemRoot"] = env["WINDIR"] = windows;
        env["HOME"] = scratch;
        env["TMP"] = env["TEMP"] = scratch;
        if (request.callback != null) {
            if (String.IsNullOrEmpty(request.callback.url) || String.IsNullOrEmpty(request.callback.token))
                throw new PrepareException("invalid_request", "The card callback is incomplete");
            env["REDUCTION_CARD_URL"] = request.callback.url;
            env["REDUCTION_CARD_TOKEN"] = request.callback.token;
        }
        return env;
    }
    static SortedDictionary<string,string> EnvironmentBlock(Dictionary<string,string> source) {
        var env = new SortedDictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        foreach (var pair in source) env[pair.Key] = pair.Value;
        return env;
    }
    static string EnvironmentText(SortedDictionary<string,string> env) {
        return String.Join("\0", env.Select(pair => pair.Key + "=" + pair.Value)) + "\0\0";
    }

    static int RunForward(IntPtr token, string cwd, string[] argv, Dictionary<string,string> environment, int? timeoutMs) {
        var env = EnvironmentBlock(environment);
        string exe = argv[0];
        string commandLine = argv[0] == exe && !exe.Contains(" ") ? String.Join(" ", argv.Select(Quote)) : String.Join(" ", argv.Select(Quote));
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        Check(job != IntPtr.Zero, "CreateJobObject");
        IntPtr environmentPtr = IntPtr.Zero, nul = IntPtr.Zero, list = IntPtr.Zero;
        var child = new Child();
        var output = Console.OpenStandardOutput();
        var error = Console.OpenStandardError();
        try {
            var limits = new Limits { basic = new BasicLimits { flags = ActiveProcess | JobMemory | KillOnClose, maxProcesses = MaxWorkers }, jobMemory = new UIntPtr(384U << 20) };
            Check(SetInformationJobObject(job, JobLimits, ref limits, Marshal.SizeOf(limits)), "Set job limits");
            var sa = new Sa { size = Marshal.SizeOf(typeof(Sa)), inherit = 1 };
            nul = CreateFileW("NUL", 0x80000000, 3, ref sa, 3, 0, IntPtr.Zero);
            Check(nul != Invalid, "Open worker stdin");
            using (var stdout = new Capture(ref sa, output))
            using (var stderr = new Capture(ref sa, error))
            using (var attributes = new Attributes(2)) {
                attributes.Handles(JobList, job);
                attributes.Handles(HandleList, nul, stdout.writer, stderr.writer);
                var startup = new StartupEx {
                    attributes = attributes.Address,
                    std = new Startup {
                        size = Marshal.SizeOf(typeof(StartupEx)), flags = 0x100,
                        desktop = Marshal.StringToHGlobalUni("winsta0\\default"), input = nul, output = stdout.writer, error = stderr.writer
                    }
                };
                try {
                    environmentPtr = Marshal.StringToHGlobalUni(EnvironmentText(env));
                    if (token == IntPtr.Zero)
                        Check(CreateProcessW(null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, true,
                            StartFlags, environmentPtr, cwd, ref startup, out child), "CreateProcess");
                    else
                        Check(CreateProcessAsUserW(token, null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, true,
                            StartFlags, environmentPtr, cwd, ref startup, out child), "CreateProcessAsUser");
                } finally {
                    if (startup.std.desktop != IntPtr.Zero) Marshal.FreeHGlobal(startup.std.desktop);
                }
                Close(ref child.thread);
                stdout.Start(); stderr.Start();
                var stopRequested = new ManualResetEvent(false);
                WorkerThread(delegate { try { Console.OpenStandardInput().ReadByte(); } finally { stopRequested.Set(); } });
                bool finished = false;
                var elapsed = Stopwatch.StartNew();
                long? hard = timeoutMs.HasValue ? (long)Math.Max(timeoutMs.Value, 1) + 30000 : (long?)null;
                while (true) {
                    uint waited = WaitForSingleObject(child.process, 10);
                    if (waited == WaitObject) { finished = true; break; }
                    Check(waited == WaitTimeout, "Wait for restricted process");
                    if (stopRequested.WaitOne(0) || (hard.HasValue && elapsed.ElapsedMilliseconds >= hard.Value)) break;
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
            if (environmentPtr != IntPtr.Zero) Marshal.FreeHGlobal(environmentPtr);
        }
    }

    // The reconcile self-check runs one real write under the root's restricted token and
    // reads only its exit code; the command's own output stays untouched.
    static int RunQuiet(IntPtr token, string cwd, string[] argv, Dictionary<string,string> environment, int timeoutMs) {
        var env = EnvironmentBlock(environment);
        string commandLine = String.Join(" ", argv.Select(Quote));
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        Check(job != IntPtr.Zero, "CreateJobObject");
        IntPtr environmentPtr = IntPtr.Zero, nul = IntPtr.Zero;
        var child = new Child();
        try {
            var limits = new Limits { basic = new BasicLimits { flags = ActiveProcess | JobMemory | KillOnClose, maxProcesses = MaxWorkers }, jobMemory = new UIntPtr(384U << 20) };
            Check(SetInformationJobObject(job, JobLimits, ref limits, Marshal.SizeOf(limits)), "Set job limits");
            var sa = new Sa { size = Marshal.SizeOf(typeof(Sa)), inherit = 1 };
            nul = CreateFileW("NUL", 0x80000000, 3, ref sa, 3, 0, IntPtr.Zero);
            Check(nul != Invalid, "Open self-check stdin");
            using (var stdout = new Capture(ref sa, Stream.Null))
            using (var stderr = new Capture(ref sa, Stream.Null))
            using (var attributes = new Attributes(2)) {
                attributes.Handles(JobList, job);
                attributes.Handles(HandleList, nul, stdout.writer, stderr.writer);
                var startup = new StartupEx {
                    attributes = attributes.Address,
                    std = new Startup {
                        size = Marshal.SizeOf(typeof(StartupEx)), flags = 0x100,
                        desktop = Marshal.StringToHGlobalUni("winsta0\\default"), input = nul, output = stdout.writer, error = stderr.writer
                    }
                };
                try {
                    environmentPtr = Marshal.StringToHGlobalUni(EnvironmentText(env));
                    if (token == IntPtr.Zero)
                        Check(CreateProcessW(null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, true,
                            StartFlags, environmentPtr, cwd, ref startup, out child), "CreateProcess");
                    else
                        Check(CreateProcessAsUserW(token, null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, true,
                            StartFlags, environmentPtr, cwd, ref startup, out child), "CreateProcessAsUser");
                } finally {
                    if (startup.std.desktop != IntPtr.Zero) Marshal.FreeHGlobal(startup.std.desktop);
                }
                Close(ref child.thread);
                stdout.Start(); stderr.Start();
                bool finished = false;
                var elapsed = Stopwatch.StartNew();
                long hard = (long)Math.Max(timeoutMs, 1) + 30000;
                while (true) {
                    uint waited = WaitForSingleObject(child.process, 10);
                    if (waited == WaitObject) { finished = true; break; }
                    Check(waited == WaitTimeout, "Wait for self-check process");
                    // Reconciliation has no cancel channel; only the hard deadline stops it.
                    if (elapsed.ElapsedMilliseconds >= hard) break;
                }
                StopAndConfirm(job, finished ? PrepareExit : HelperTimeoutExit);
                uint exitCode;
                Check(WaitForSingleObject(child.process, 5000) == WaitObject, "Confirm self-check exit");
                Check(GetExitCodeProcess(child.process, out exitCode), "Read self-check exit code");
                stdout.Join(); stderr.Join();
                return finished ? unchecked((int)exitCode) : HelperTimeoutExit;
            }
        } finally {
            Close(ref job); Close(ref child.thread); Close(ref child.process); Close(ref nul);
            if (environmentPtr != IntPtr.Zero) Marshal.FreeHGlobal(environmentPtr);
        }
    }

    static Dictionary<string,string> SelfCheckEnvironment(string cwd) {
        var env = new Dictionary<string,string>(StringComparer.OrdinalIgnoreCase);
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        string windows = Path.GetDirectoryName(system);
        env["PATH"] = Path.GetDirectoryName(Busybox()) + ";" + system;
        env["SystemRoot"] = env["WINDIR"] = windows;
        env["HOME"] = env["TMP"] = env["TEMP"] = cwd;
        return env;
    }
    static string AclEvidence(string path, string sid) {
        try {
            return String.Join(" | ", DirectoryAcl(path).GetAccessRules(true, true, typeof(SecurityIdentifier))
                .Cast<FileSystemAccessRule>()
                .Select(rule => rule.IdentityReference.Value + ":" + rule.FileSystemRights + ":" + rule.AccessControlType
                    + (rule.IsInherited ? ":inherited" : ":explicit")));
        } catch (Exception error) { return error.Message; }
    }
    static void VerifyWritableRoot(string root) {
        string sid = SidFor(root);
        if (!Directory.Exists(root)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + root, root);
        IntPtr token = CreateTokenForSids(new List<string> { sid });
        try {
            // The check runs inside the root, so it names its marker relative to it: a deep root plus a
            // long absolute name would pass the 260-character path limit and read as a denied write.
            string name = ".rwc-" + Guid.NewGuid().ToString("N").Substring(0, 8);
            string marker = Path.Combine(root, name);
            if (marker.Length >= 248)
                throw new PrepareException("path_too_long",
                    "The folder path is too long for a command to create files in it (" + marker.Length + " characters): " + root, root);
            string script = "printf ok > " + name + " && rm -f " + name;
            int code = RunQuiet(token, root, new[] { Busybox(), "sh", "-c", script }, SelfCheckEnvironment(root), 30000);
            if (code != 0 || File.Exists(marker) || Directory.Exists(marker))
                throw new PrepareException("sandbox_write_denied",
                    "sandbox_write_denied root=" + root + " sid=" + sid + " acl=" + AclEvidence(root, sid), root);
        } finally { CloseHandle(token); }
    }

    static List<string> WritableSids(Request request, List<string> writable) {
        Manifest manifest = !String.IsNullOrEmpty(request.stateRoot) ? ReadManifest(FullLocal(request.stateRoot)) : null;
        var sids = new List<string>();
        foreach (string path in writable) {
            string owner = path;
            if (manifest != null && manifest.roots != null) {
                var match = manifest.roots
                    .Where(root => root != null && root.writable && Within(path, root.path))
                    .OrderByDescending(root => root.path.Split('\\').Length)
                    .FirstOrDefault();
                if (match != null) owner = match.path;
            }
            string sid = SidFor(owner);
            if (!sids.Contains(sid, StringComparer.OrdinalIgnoreCase)) sids.Add(sid);
        }
        return sids;
    }

    static int Execute(Request request) {
        if (request.timeoutMs.HasValue && request.timeoutMs.Value <= 0)
            throw new PrepareException("invalid_request", "timeoutMs must be a positive integer");
        if (String.IsNullOrEmpty(request.cwd)) throw new PrepareException("invalid_request", "The command has no working directory");
        string cwd = FullLocal(request.cwd);
        if (!Directory.Exists(cwd)) throw new PrepareException("folder_missing", "Workspace folder is no longer available: " + cwd, cwd);
        var writable = WritableRoots(request);
        string scratch = Scratch(request, writable);
        string[] argv;
        Dictionary<string,string> environment;
        try {
            argv = ResolveArgv(request, scratch);
            environment = CommandEnvironment(request, scratch);
        } catch (PrepareException) { throw; }
        catch (Exception error) { throw new PrepareException("prepare_failed", error.Message); }
        IntPtr token = IntPtr.Zero;
        try {
            if (!request.unrestricted) token = CreateTokenForSids(WritableSids(request, writable));
            try {
                return RunForward(token, cwd, argv, environment, request.timeoutMs);
            } catch (PrepareException) { throw; }
            catch (Exception error) {
                WriteStderr("Workspace command failed after start: " + error.Message);
                return CommandStartedFailureExit;
            }
        } finally { if (token != IntPtr.Zero) CloseHandle(token); }
    }

    static void WriteStderr(string text) {
        byte[] bytes = Encoding.UTF8.GetBytes(text + "\n");
        var error = Console.OpenStandardError();
        error.Write(bytes, 0, bytes.Length);
        error.Flush();
    }
    static int FailPrepare(PrepareException error) {
        var row = new Dictionary<string,object> { { "stage", "prepare" }, { "code", error.code }, { "message", error.Message } };
        if (!String.IsNullOrEmpty(error.path)) row["path"] = error.path;
        WriteStderr(new JavaScriptSerializer().Serialize(row));
        return PrepareExit;
    }
    // A reconcile that proves some roots unwritable still tells the sandbox exactly which ones,
    // so it can refuse every later command that names one of them before any process starts.
    static void WriteDenied(List<PrepareException> denied) {
        var rows = new List<object>();
        foreach (var failure in denied)
            rows.Add(new Dictionary<string,object> { { "path", failure.path }, { "message", failure.Message } });
        var row = new Dictionary<string,object> {
            { "stage", "prepare" }, { "code", "sandbox_write_denied" },
            { "message", denied[0].Message }, { "denied", rows }
        };
        if (!String.IsNullOrEmpty(denied[0].path)) row["path"] = denied[0].path;
        WriteStderr(new JavaScriptSerializer().Serialize(row));
    }

    // ---- settings reconciliation and legacy cleanup ----

    static string ManifestPath(string state) { return Path.Combine(state, "grants.json"); }
    static Manifest ReadManifest(string state) {
        string target = ManifestPath(state);
        try { return new JavaScriptSerializer().Deserialize<Manifest>(File.ReadAllText(target, Encoding.UTF8)); }
        catch (Exception) { return null; }
    }
    static void WriteManifest(string state, Manifest row) {
        Directory.CreateDirectory(state);
        string target = ManifestPath(state);
        string temporary = target + "." + Process.GetCurrentProcess().Id + ".tmp";
        File.WriteAllText(temporary, new JavaScriptSerializer().Serialize(row), new UTF8Encoding(false));
        if (File.Exists(target)) File.Replace(temporary, target, null); else File.Move(temporary, target);
    }
    static byte[] LegacyNamespaceBytes() {
        byte[] bytes = LegacyIdentityNamespace.ToByteArray();
        return new byte[] { bytes[3], bytes[2], bytes[1], bytes[0], bytes[5], bytes[4], bytes[7], bytes[6],
            bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15] };
    }
    static Guid LegacyIdentityGuid(string key) {
        byte[] name = Encoding.UTF8.GetBytes(key.Replace('/', '\\').ToLowerInvariant());
        byte[] seed = LegacyNamespaceBytes();
        byte[] input = new byte[seed.Length + name.Length];
        Buffer.BlockCopy(seed, 0, input, 0, seed.Length);
        Buffer.BlockCopy(name, 0, input, seed.Length, name.Length);
        byte[] hash;
        using (var sha = SHA1.Create()) hash = sha.ComputeHash(input);
        byte[] g = new byte[16];
        Array.Copy(hash, g, 16);
        g[6] = (byte)((g[6] & 0x0F) | 0x50);
        g[8] = (byte)((g[8] & 0x3F) | 0x80);
        return Guid.ParseExact(BitConverter.ToString(g).Replace("-", "").ToLowerInvariant(), "N");
    }
    static string LegacyProfile(Guid id) { return "Reduction.Workspace." + id.ToString("N"); }
    static void CleanupLegacy(string state) {
        foreach (string target in Directory.GetFiles(state, "grants-*.json").OrderBy(path => path)) {
            LegacyManifest row = null;
            try { row = new JavaScriptSerializer().Deserialize<LegacyManifest>(File.ReadAllText(target, Encoding.UTF8)); }
            catch (Exception) { }
            if (row != null && !String.IsNullOrEmpty(row.workspace)) {
                string profile = LegacyProfile(LegacyIdentityGuid(row.workspace));
                IntPtr sid;
                if (DeriveAppContainerSidFromAppContainerName(profile, out sid) == 0) {
                    string value = new SecurityIdentifier(sid).Value;
                    if (row.grants != null) foreach (string path in row.grants.Keys) RevokeLegacy(path, value);
                    FreeSid(sid);
                }
                int deleted = DeleteAppContainerProfile(profile);
                if (deleted != 0 && deleted != FileNotFound && deleted != PathNotFound && deleted != NotFound) {
                    // Leave the manifest in place so the next reconcile retries the cleanup.
                    continue;
                }
            }
            try { File.Delete(target); } catch (Exception) { }
        }
    }
    static void EnsureCardBin(string state) {
        string bin = Path.Combine(state, "bin");
        Directory.CreateDirectory(bin);
        string helper = System.Reflection.Assembly.GetExecutingAssembly().Location;
        string shell = "#!/bin/sh\nexec \"" + helper.Replace('\\', '/') + "\" card-cli \"$@\"\n";
        string command = "@echo off\r\n\"" + helper + "\" card-cli %*\r\n";
        WriteIfChanged(Path.Combine(bin, "reduction"), shell);
        WriteIfChanged(Path.Combine(bin, "reduction.cmd"), command);
    }
    static void WriteIfChanged(string path, string text) {
        if (File.Exists(path) && File.ReadAllText(path) == text) return;
        File.WriteAllText(path, text, new UTF8Encoding(false));
    }
    static int Reconcile(Request request) {
        if (String.IsNullOrEmpty(request.stateRoot)) throw new PrepareException("invalid_request", "Reconciliation needs a state root");
        string state = FullLocal(request.stateRoot);
        Directory.CreateDirectory(state);
        CleanupLegacy(state);
        var roots = new List<Root>();
        var levels = new Dictionary<string,int>(StringComparer.OrdinalIgnoreCase);
        if (request.roots != null) {
            foreach (var row in request.roots) {
                if (row == null || String.IsNullOrEmpty(row.path)) continue;
                string path = FullLocal(row.path);
                if (levels.ContainsKey(path)) continue;
                roots.Add(new Root { path = path, writable = row.writable, protectGit = row.protectGit });
                levels[path] = row.writable ? 3 : 2;
            }
        }
        var privatePaths = new List<string>();
        if (request.privatePaths != null) foreach (string raw in request.privatePaths) if (!String.IsNullOrEmpty(raw)) privatePaths.Add(FullLocal(raw));
        var previous = ReadManifest(state);
        if (previous != null && previous.roots != null)
            foreach (var old in previous.roots)
                if (old != null && !levels.ContainsKey(old.path)) Revoke(old.path, SidFor(old.path));
        var blocks = ApplyAccess(levels, new HashSet<string>(privatePaths, StringComparer.OrdinalIgnoreCase),
            previous != null ? previous.blocks : null);
        // Prove each writable root once, now that its grant exists: create, write and delete a
        // real file under the same restricted token a command will get. Command paths never repeat it.
        // One failing root must not hide the others: verify every root, then report the failures.
        var verified = new List<string>();
        var denied = new List<PrepareException>();
        foreach (var root in roots.Where(row => row.writable)) {
            try {
                VerifyWritableRoot(root.path);
                verified.Add(root.path);
            } catch (PrepareException failure) {
                denied.Add(failure);
            }
        }
        if (denied.Count > 0) {
            var failed = new HashSet<string>(denied.Select(failure => failure.path).Where(path => !String.IsNullOrEmpty(path)),
                StringComparer.OrdinalIgnoreCase);
            foreach (string path in failed) {
                Revoke(path, SidFor(path));
                levels.Remove(path);
            }
            roots.RemoveAll(row => row.writable && failed.Contains(row.path));
            blocks = ApplyAccess(levels, new HashSet<string>(privatePaths, StringComparer.OrdinalIgnoreCase), blocks);
        }
        ApplyGitProtection(roots, previous);
        var manifest = new Manifest { schema = 7, roots = roots, privatePaths = privatePaths,
            verified = verified, blocks = blocks };
        WriteManifest(state, manifest);
        EnsureCardBin(state);
        if (denied.Count > 0) {
            WriteDenied(denied);
            return PrepareExit;
        }
        return 0;
    }

    // ---- card CLI over the host's one-time loopback endpoint ----

    static int CardCli(string[] args) {
        string url = Environment.GetEnvironmentVariable("REDUCTION_CARD_URL");
        string token = Environment.GetEnvironmentVariable("REDUCTION_CARD_TOKEN");
        if (String.IsNullOrEmpty(url)) { Console.Error.WriteLine("reduction: no card channel"); return 2; }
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
            var request = (HttpWebRequest)WebRequest.Create(url);
            request.Method = "POST";
            request.ContentType = "application/json";
            request.Timeout = 15000;
            byte[] body = Encoding.UTF8.GetBytes(new JavaScriptSerializer().Serialize(frame));
            request.ContentLength = body.Length;
            using (var stream = request.GetRequestStream()) stream.Write(body, 0, body.Length);
            using (var response = (HttpWebResponse)request.GetResponse())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) {
                string line = reader.ReadToEnd();
                var reply = new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(line);
                object ok, text;
                reply.TryGetValue("ok", out ok);
                reply.TryGetValue("text", out text);
                string content = text == null ? "" : text.ToString();
                if (ok is bool && (bool)ok) { Console.Out.Write(content); Console.Out.Write("\n"); return 0; }
                Console.Error.Write(content); Console.Error.Write("\n");
                return 1;
            }
        } catch (Exception error) {
            Console.Error.WriteLine("reduction: " + error.Message);
            return 2;
        }
    }

    public static int Main(string[] args) {
        try {
            if (IntPtr.Size != 8) throw new ArgumentException("Expected a 64-bit supervisor");
            if (args.Length > 0) {
                if (args[0] == "card-cli") return CardCli(args);
                if (args[0] == "card") return CardCli(new[] { "card-cli" }.Concat(args).ToArray());
                try {
                    if (args[0] == "reconcile") return Reconcile(ReadRequest());
                    if (args[0] == "execute") return Execute(ReadRequest());
                } catch (PrepareException error) { return FailPrepare(error); }
                throw new ArgumentException("Unsupported workspace supervisor operation");
            }
            Request request;
            try { request = ReadRequest(); }
            catch (Exception error) { throw new ArgumentException("Invalid workspace request: " + error.Message); }
            try {
                if (request.op == "execute") return Execute(request);
                if (request.op == "reconcile") return Reconcile(request);
                throw new ArgumentException("Unsupported workspace request");
            } catch (PrepareException error) { return FailPrepare(error); }
            catch (Exception error) { return FailPrepare(new PrepareException("prepare_failed", error.Message)); }
        } catch (Exception e) { Console.Error.WriteLine("Windows workspace supervisor: " + e.Message); return PrepareExit; }
    }
}
