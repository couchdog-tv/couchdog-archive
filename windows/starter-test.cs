using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;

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

    // What the starter runs in the checks below: it says it started, and that it was asked to stop.
    static int Serve()
    {
        ManualResetEvent asked = new ManualResetEvent(false);
        Console.CancelKeyPress += delegate(object sender, ConsoleCancelEventArgs e) { e.Cancel = true; asked.Set(); };
        Console.WriteLine("serving");
        asked.WaitOne();
        Console.WriteLine("heard");
        return 0;
    }

    static int Count(string file, string words)
    {
        if (!File.Exists(file)) return 0;
        using (StreamReader reader = new StreamReader(new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete)))
            return reader.ReadToEnd().Split(new[] { words }, StringSplitOptions.None).Length - 1;
    }
    static bool Within(int seconds, Func<bool> holds) { return Runner.WaitUntil(holds, seconds); }

    // Stopped, started and restarted as from the icon, without one. In a process of its own, as it lets go of its console.
    static int Keep(string folder)
    {
        string log = Path.Combine(folder, "keep", "couchdogstartertest.log"), exe = System.Reflection.Assembly.GetExecutingAssembly().Location;
        Settings its = Settings.For(folder, "<starter><id>CouchdogStarterTest</id><executable>" + exe + "</executable><arguments>serve</arguments><workingdirectory>" + folder +
            "</workingdirectory><logpath>" + Path.Combine(folder, "keep") + "</logpath></starter>");
        Stopped.Clear(its);
        using (ManualResetEvent stop = new ManualResetEvent(false))
        {
            using (Asked asked = new Asked(its))
            {
                Thread keeps = new Thread(() => Running.KeepRunning(its, stop, asked));
                keeps.Start();
                Check("it's started", Within(20, () => Count(log, "serving") == 1) && !Stopped.Is(its));
                asked.Stop.Set();
                Check("stopped from its icon, it's asked to, and ends", Within(10, () => asked.Now == Doing.Stopped && Count(log, "heard") == 1) && Stopped.Is(its));
                Check("and stays stopped", !Within(7, () => Count(log, "serving") > 1));
                Running.LetStart(its);
                Check("the Start menu starts it", Within(20, () => Count(log, "serving") == 2) && !Stopped.Is(its));
                asked.Stop.Set();
                Check("stopped again", Within(10, () => asked.Now == Doing.Stopped && Count(log, "heard") == 2));
                asked.Stop.Set(); // pressed twice
                Running.LetStart(its);
                Check("a second press of Stop doesn't stop what's started after", Within(20, () => Count(log, "serving") == 3) && !Within(4, () => Stopped.Is(its) || Count(log, "heard") > 2));
                asked.Again.Set();
                Check("restarted, the second one hears it's asked to stop too", Within(10, () => Count(log, "heard") == 3));
                Check("and it starts at once", Within(4, () => Count(log, "serving") == 4));
                Running.LetStart(its); // opened while it runs
                Thread.Sleep(500);
                asked.Stop.Set();
                Check("one that was let start before stays stopped after", Within(10, () => asked.Now == Doing.Stopped) && !Within(3, () => Count(log, "serving") > 4));
                stop.Set();
                Check("Setup can stop one that's stopped", keeps.Join(5000));
            }
            stop.Reset();
            using (Asked asked = new Asked(its))
            {
                Thread keeps = new Thread(() => Running.KeepRunning(its, stop, asked));
                keeps.Start();
                Check("another in its place stays stopped", Within(5, () => asked.Now == Doing.Stopped) && !Within(3, () => Count(log, "serving") > 4));
                asked.Start.Set();
                Check("until it's started from the icon", Within(20, () => Count(log, "serving") == 5));
                stop.Set();
                Check("and Setup stops it", keeps.Join(10000) && Within(2, () => Count(log, "heard") == 5) && !Stopped.Is(its));
            }
        }
        return failed;
    }

    // ARGS: a folder of its own, then "every-address" where it may listen beyond this PC (starter-test.ps1).
    static int Main(string[] args)
    {
        if (args[0] == "serve") return Serve();
        if (args[0] == "keep") return Keep(args[1]);
        ProcessStartInfo keep = new ProcessStartInfo(System.Reflection.Assembly.GetExecutingAssembly().Location, "keep \"" + args[0] + "\"");
        keep.UseShellExecute = false;
        keep.CreateNoWindow = true;
        keep.RedirectStandardOutput = true;
        using (Process keeps = Process.Start(keep))
        {
            Console.Write(keeps.StandardOutput.ReadToEnd());
            keeps.WaitForExit();
            failed += keeps.ExitCode;
        }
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

        foreach (IPAddress address in args.Contains("every-address") ? new[] { IPAddress.Loopback, IPAddress.Any, IPAddress.IPv6Any } : new[] { IPAddress.Loopback })
        {
            TcpListener listener = new TcpListener(address, 0);
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            var pids = Native.Listening(port);
            Check("who listens on " + address + " is known", pids.Count == 1 && pids.Single() == Process.GetCurrentProcess().Id);
            listener.Stop();
            Check("and that nobody does", Native.Listening(port).Count == 0);
        }

        // The settings file, read as the connector reads it.
        string file = Path.Combine(args[0], "a.env");
        Settings settings = Settings.For(args[0], "<s><id>a</id><port>8810</port><settingsfile>" + file + "</settingsfile></s>");
        Check("with no settings file, the port is the usual one", settings.Port == 8810);
        foreach (string line in new[] { "PORT=8820", "PORT = 8820", "  PORT=\"8820\" ", "\uFEFFPORT=8820" })
        {
            File.WriteAllText(file, "A=1\r\n" + line + "\r\n");
            if (line[0] == '\uFEFF') File.WriteAllText(file, line);
            Check("it's 8820 by '" + line.Trim('\uFEFF') + "'", settings.Port == 8820);
        }
        File.WriteAllText(file, "# PORT=8820\r\nMY_PORT=8820\r\n");
        Check("and not by another line", settings.Port == 8810);

        // What has its port, by name, for its icon's menu.
        TcpListener other = new TcpListener(IPAddress.Loopback, 0);
        other.Start();
        int its = ((IPEndPoint)other.LocalEndpoint).Port;
        File.WriteAllText(file, "PORT=" + its);
        Settings elsewhere = Settings.For(Path.Combine(args[0], "other"), "<s><id>a</id><port>1</port><healthfield>h</healthfield><settingsfile>" + file + "</settingsfile></s>");
        string why = Own.WhyNot(elsewhere);
        Check("what has its port is said: " + why, why == "test is using port " + its || why == "test.exe is using port " + its);
        other.Stop();
        Check("and nothing once it's free", Own.WhyNot(elsewhere) == null);
        return failed;
    }
}
