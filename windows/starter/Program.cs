using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Runtime.Versioning;
using System.Security.Principal;
using System.Windows.Forms;

// .NET Framework as Windows 10 1809 has it: paths past 260 characters, and TLS as Windows has it.
[assembly: TargetFramework(".NETFramework,Version=v4.7.2")]

// The starter: runs a program as the person who installed it, from when they sign in, with no window. No Windows service,
// and no administrator. Built by build-starter.ps1 with the C# compiler Windows comes with, for the .NET Framework it also
// comes with. It began as the one Couchdog's own installer has, less what only Couchdog needs.
//
//   run         runs it until they sign out, with its icon in the system tray; what its task starts
//   start, stop, restart, open     restart and open show it in the browser, for the Start menu
//   register, unregister           the person's own tasks
//   wait FILE   waits until it answers, and writes this PC's address on its network in FILE, then its port
//   port FILE   0 when its port is free or its own, 1 when another program has it, 2 when it's someone else's here; FILE: the port
static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        Settings settings = Settings.Mine();
        string command = args.Length > 0 ? args[0] : "open";
        switch (command)
        {
            case "run": return Running.Run(settings);
            case "start": Running.LetStart(settings); Tasks.Start(settings); return 0;
            case "stop": return Runner.StopRunning(settings) ? 0 : 1;
            case "restart": Runner.StopRunning(settings); return Open(settings);
            case "open": return Open(settings);
            case "register": return Tasks.Register(settings) ? 0 : 1;
            case "unregister": Tasks.Unregister(settings); Stopped.Clear(settings); return 0;
            case "port":
                File.WriteAllText(args[1], settings.Port.ToString());
                return Runner.PortTaken(settings);
            case "wait":
                File.WriteAllText(args[1], Runner.Address() + Environment.NewLine + settings.Port);
                return Runner.WaitUntil(() => Runner.Answers(settings), settings.StartWithin) ? 0 : 1;
            default: return 64;
        }
    }

    static int Open(Settings settings)
    {
        if (!Runner.Answers(settings))
        {
            Running.LetStart(settings);
            try { Tasks.Start(settings); }
            catch (FileNotFoundException) { return NotStarted(settings); }
            if (!Runner.WaitUntil(() => Runner.Answers(settings) || Runner.PortTaken(settings) != 0, 120) || !Runner.Answers(settings)) return NotStarted(settings);
        }
        Process.Start(new ProcessStartInfo("http://localhost:" + settings.Port + "/") { UseShellExecute = true });
        return 0;
    }

    static int NotStarted(Settings settings)
    {
        int taken = Runner.PortTaken(settings);
        MessageBox.Show(settings.Id + (taken == 2 ? " can't start. Another one is already running on this PC. Stop that one, then try again."
            : taken == 1 ? " can't start. Another program on this PC is using its port, " + settings.Port + ". Quit that program, then try again."
            : " didn't start. Restart this PC, then try again."), settings.Id, MessageBoxButtons.OK, MessageBoxIcon.Warning);
        return 1;
    }
}
