using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;

// The starter's own parts, checked without installing anything (starter-test.ps1).
static class Test
{
    static int failed;
    static void Check(string what, bool holds) { Console.WriteLine((holds ? "ok: " : "FAILED: ") + what); if (!holds) failed++; }

    // A program that prints LINES, as RollingLog reads one: whether all of it was read.
    static bool Prints(RollingLog log, int lines)
    {
        using (Process cmd = Process.Start(new ProcessStartInfo("cmd.exe", "/d /c for /l %i in (1,1," + lines + ") do @echo " + new string('x', 200)) { UseShellExecute = false, RedirectStandardOutput = true, CreateNoWindow = true }))
        {
            log.Keep(cmd.StandardOutput.BaseStream);
            if (cmd.WaitForExit(60000)) return true;
            cmd.Kill();
            return false;
        }
    }

    static int Main(string[] args)
    {
        string path = Path.Combine(args[0], "logs", "a.log");
        using (RollingLog log = new RollingLog(path))
        {
            Check("a program's output is read", Prints(log, 12000));
            Check("and kept small", new FileInfo(path).Length <= 1 << 20 && File.Exists(path + ".1") && File.Exists(path + ".2"));
            // An older one open in something that won't share it, which stopped everything for good once.
            using (new FileStream(path + ".1", FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                Check("it's read on with an older log held open", Prints(log, 12000));
                Check("and still kept small", new FileInfo(path).Length <= 1 << 20);
            }
            using (new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                Check("and with this one held open too", Prints(log, 12000));
            log.Say("After.");
        }
        Check("and written again after", File.ReadAllText(path).Contains("[starter] After."));

        foreach (IPAddress address in new[] { IPAddress.Loopback, IPAddress.Any, IPAddress.IPv6Any })
        {
            TcpListener listener = new TcpListener(address, 0);
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            var pids = Native.Listening(port);
            Check("who listens on " + address + " is known", pids.Count == 1 && pids.Single() == Process.GetCurrentProcess().Id);
            listener.Stop();
            Check("and that nobody does", Native.Listening(port).Count == 0);
        }
        return failed;
    }
}
