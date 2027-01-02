using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;

// What it's asked of the program that runs (shared\Running.cs): to stop, whether it answers, and what has its port.
static class Runner
{
    // Asks the one running to stop and waits until it has; true once none is.
    public static bool StopRunning(Settings settings)
    {
        EventWaitHandle stop;
        if (EventWaitHandle.TryOpenExisting(settings.StopEvent, out stop)) using (stop) stop.Set();
        bool stopped = WaitUntilStopped(settings, Running.StopWithin + TimeSpan.FromSeconds(10));
        EndLeftovers(settings);
        return stopped;
    }

    static bool WaitUntilStopped(Settings settings, TimeSpan wait)
    {
        Mutex only;
        if (!Mutex.TryOpenExisting(settings.Lock, out only)) return true;
        using (only)
        {
            try { if (!only.WaitOne(wait)) return false; } catch (AbandonedMutexException) { }
            only.ReleaseMutex();
            return true;
        }
    }

    // Anything still running from this install (a crash's leftovers) would hold its files and the port.
    public static void EndLeftovers(Settings settings) { EndLeftovers(settings.Base); }

    public static void EndLeftovers(string program)
    {
        string runtime = Path.Combine(program, "runtime") + "\\";
        foreach (Process process in Process.GetProcesses())
        {
            try
            {
                if (!process.MainModule.FileName.StartsWith(runtime, StringComparison.OrdinalIgnoreCase)) continue;
                process.Kill();
                process.WaitForExit(5000);
            }
            catch (System.ComponentModel.Win32Exception) { } // another person's, or Windows' own
            catch (InvalidOperationException) { } // gone meanwhile
            finally { process.Dispose(); }
        }
    }

    public static bool Healthy(Settings settings) { return Healthy(settings, settings.Port); }
    public static bool Healthy(Settings settings, int port)
    {
        try
        {
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + port + "/health");
            request.Proxy = null;
            request.Timeout = request.ReadWriteTimeout = 3000;
            using (WebResponse response = request.GetResponse())
            using (StreamReader reader = new StreamReader(response.GetResponseStream()))
                return reader.ReadToEnd().Contains("\"" + settings.HealthField + "\"");
        }
        catch (WebException) { return false; }
        catch (IOException) { return false; }
    }

    // Whether it's this install's own program that answers, and nothing else has the port beside it.
    public static bool Answers(Settings settings)
    {
        var listening = Native.Listening(settings.Port);
        return listening.Count > 0 && listening.All(pid => IsFrom(settings.Base, pid)) && Healthy(settings);
    }

    public static bool IsFrom(string program, int pid)
    {
        try { using (Process process = Process.GetProcessById(pid)) return process.MainModule.FileName.StartsWith(program + "\\", StringComparison.OrdinalIgnoreCase); }
        catch (System.ComponentModel.Win32Exception) { return false; } // another person's, or Windows' own
        catch (ArgumentException) { return false; } // gone meanwhile
        catch (InvalidOperationException) { return false; }
    }

    public static bool WaitUntil(Func<bool> holds, int seconds)
    {
        Stopwatch waited = Stopwatch.StartNew();
        while (!holds())
        {
            if (waited.Elapsed.TotalSeconds > seconds) return false;
            Thread.Sleep(500);
        }
        return true;
    }

    // What answers on the port: nothing, or this install's own (0), another program (1), or the same one for someone else on this PC (2).
    public static int PortTaken(Settings settings)
    {
        if (Answers(settings)) return 0;
        try { using (TcpClient client = new TcpClient()) client.Connect(IPAddress.Loopback, settings.Port); }
        catch (SocketException) { return 0; }
        var listening = Native.Listening(settings.Port);
        if (listening.Count > 0 && listening.All(pid => IsFrom(settings.Base, pid))) return 0; // its own, still starting
        return Healthy(settings) ? 2 : 1;
    }

    // This PC's address on its network, for other devices: where a packet to the outside would leave from (none is sent).
    public static string Address()
    {
        try
        {
            using (Socket socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
            {
                socket.Connect("192.0.2.1", 9);
                return ((IPEndPoint)socket.LocalEndPoint).Address.ToString();
            }
        }
        catch (SocketException) { return Environment.MachineName; }
    }
}
