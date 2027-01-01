using System;
using System.ComponentModel;
using System.Runtime.InteropServices;

// Windows' own functions that .NET Framework has no class for.
static class Native
{
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool AttachConsole(int pid);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool FreeConsole();
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool GenerateConsoleCtrlEvent(uint ctrlEvent, uint group);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetProcessShutdownParameters(uint level, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] public static extern bool ShutdownBlockReasonCreate(IntPtr window, string reason);
    [DllImport("user32.dll", SetLastError = true)] public static extern bool ShutdownBlockReasonDestroy(IntPtr window);

    // Who listens ------------------------------------------------------------------------------------------------------

    [DllImport("iphlpapi.dll")] static extern uint GetExtendedTcpTable(IntPtr table, ref int size, bool order, int family, int what, uint reserved);

    // The programs listening on PORT, by their process's number, on any of the PC's addresses.
    public static System.Collections.Generic.List<int> Listening(int port) { return Listeners().FindAll(l => l.Key == port).ConvertAll(l => l.Value); }

    // Every port listened on, and by which process.
    public static System.Collections.Generic.List<System.Collections.Generic.KeyValuePair<int, int>> Listeners()
    {
        var found = new System.Collections.Generic.List<System.Collections.Generic.KeyValuePair<int, int>>();
        // Each family's rows: how long one is, and where its port and process are in it.
        foreach (int[] rows in new[] { new[] { 2, 24, 8, 20 }, new[] { 23, 56, 20, 52 } })
        {
            int size = 0;
            GetExtendedTcpTable(IntPtr.Zero, ref size, false, rows[0], 3, 0);
            IntPtr table = Marshal.AllocHGlobal(size += 4096); // a few more may come meanwhile
            try
            {
                uint result = GetExtendedTcpTable(table, ref size, false, rows[0], 3, 0); // TCP_TABLE_OWNER_PID_LISTENER
                if (result != 0) throw new Win32Exception((int)result);
                for (int i = 0, count = Marshal.ReadInt32(table); i < count; i++)
                {
                    int row = 4 + i * rows[1];
                    int its = Marshal.ReadByte(table, row + rows[2]) << 8 | Marshal.ReadByte(table, row + rows[2] + 1);
                    found.Add(new System.Collections.Generic.KeyValuePair<int, int>(its, Marshal.ReadInt32(table, row + rows[3])));
                }
            }
            finally { Marshal.FreeHGlobal(table); }
        }
        return found;
    }
}
