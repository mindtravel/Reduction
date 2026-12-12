using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

// Start the probe and its synthetic backdrop on a private desktop. Other topmost windows
// cannot intercept the probe's hit tests. Never switch the desktop used for user input.
static class NativeTestDesktop {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct StartupInfo {
        public int Size;
        public string Reserved, Desktop, Title;
        public int X, Y, Width, Height, XChars, YChars, FillAttribute, Flags;
        public short ShowWindow, ReservedLength;
        public IntPtr ReservedBuffer, StdInput, StdOutput, StdError;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct ProcessInfo { public IntPtr Process, Thread; public int ProcessId, ThreadId; }

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr CreateDesktop(string name, IntPtr device, IntPtr mode, int flags, uint access, IntPtr security);
    [DllImport("user32.dll")] static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool CreateProcess(string exe, StringBuilder command, IntPtr processSecurity, IntPtr threadSecurity,
        bool inheritHandles, uint flags, IntPtr environment, string directory, ref StartupInfo startup, out ProcessInfo child);
    [DllImport("kernel32.dll")] static extern IntPtr GetStdHandle(int which);
    [DllImport("kernel32.dll", SetLastError = true)] static extern uint WaitForSingleObject(IntPtr handle, uint ms);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool GetExitCodeProcess(IntPtr process, out int code);
    [DllImport("kernel32.dll")] static extern bool TerminateProcess(IntPtr process, uint code);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);

    public static int Run(string exe, string argument) {
        string name = "ReductionGazeTest-" + Guid.NewGuid().ToString("N");
        IntPtr desktop = CreateDesktop(name, IntPtr.Zero, IntPtr.Zero, 0, 0x01ff, IntPtr.Zero);
        if (desktop == IntPtr.Zero) throw new Win32Exception();
        try {
            var startup = new StartupInfo { Size = Marshal.SizeOf(typeof(StartupInfo)), Desktop = name,
                Flags = 0x100, StdInput = GetStdHandle(-10), StdOutput = GetStdHandle(-11), StdError = GetStdHandle(-12) };
            ProcessInfo child;
            if (!CreateProcess(exe, new StringBuilder("\"" + exe + "\" " + argument), IntPtr.Zero, IntPtr.Zero,
                true, 0x08000000, IntPtr.Zero, null, ref startup, out child)) throw new Win32Exception();
            CloseHandle(child.Thread);
            try {
                if (WaitForSingleObject(child.Process, 20000) != 0) {
                    TerminateProcess(child.Process, 1);
                    throw new TimeoutException("The native gaze probe did not finish.");
                }
                int code;
                if (!GetExitCodeProcess(child.Process, out code)) throw new Win32Exception();
                return code;
            } finally { CloseHandle(child.Process); }
        } finally { CloseDesktop(desktop); }
    }
}
