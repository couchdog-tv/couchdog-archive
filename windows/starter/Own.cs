using System;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;

// What shared\ asks of this program: the connector's own answers. The connector updates itself, without its Setup; the one
// thing that starts this again is what puts back the version from before.
// Updated by: put-back.ps1
static class Own
{
    public static bool MayRun(Settings settings) { return true; }

    static DateTime repairNext;
    static TimeSpan repairWait = TimeSpan.FromSeconds(30);

    static DateTime unansweredSince = DateTime.UtcNow, looked = DateTime.UtcNow;
    static bool answered;

    // Before each start, and each minute it runs. An update that was cut off left its files half replaced, or the one before
    // is still kept and this one doesn't answer: it's put right, which stops this one. Asked for again while it's still like
    // that: in half a minute, then twice as long each time, to an hour.
    public static void Look(Settings settings)
    {
        // They had it stopped, or the PC slept: it had no chance to answer meanwhile.
        if (DateTime.UtcNow - looked > TimeSpan.FromMinutes(3)) unansweredSince = DateTime.UtcNow;
        looked = DateTime.UtcNow;
        if (DateTime.UtcNow < repairNext || !File.Exists(settings.Installing) && !NeverAnswers(settings)) return;
        Tasks.Update(settings);
        repairNext = DateTime.UtcNow + repairWait;
        repairWait = TimeSpan.FromSeconds(Math.Min(3600, repairWait.TotalSeconds * 2));
    }

    // The one before is there, and this one has had its time and a minute more, which is Setup's to put it back itself. While
    // something else has the port, it hasn't been tried.
    static bool NeverAnswers(Settings settings)
    {
        if (answered || !Directory.Exists(settings.Before)) return false;
        answered = Runner.Answers(settings);
        if (Runner.PortTaken(settings) != 0) unansweredSince = DateTime.UtcNow;
        return !answered && DateTime.UtcNow - unansweredSince > TimeSpan.FromSeconds(settings.StartWithin + 60);
    }

    // What keeps it from starting, for its icon's menu; null where nothing does.
    public static string WhyNot(Settings settings)
    {
        int taken = Runner.PortTaken(settings);
        return taken == 0 ? null : taken == 2 ? "Another Internet Archive connector is running" : Has(settings) + " is using port " + settings.Port;
    }

    // What has its port, as Task Manager names it. Java's own name for itself says nothing of what runs on it.
    static string Has(Settings settings)
    {
        foreach (int pid in Native.Listening(settings.Port).Where(pid => !Runner.IsFrom(settings.Base, pid)))
            try
            {
                using (Process process = Process.GetProcessById(pid))
                {
                    if (pid <= 4) return "Windows";
                    if (process.ProcessName.StartsWith("java", StringComparison.OrdinalIgnoreCase)) break;
                    try
                    {
                        string described = process.MainModule.FileVersionInfo.FileDescription;
                        if (!string.IsNullOrWhiteSpace(described)) return described.Trim();
                    }
                    catch (Win32Exception) { } // another person's, or Windows' own
                    return process.ProcessName;
                }
            }
            catch (ArgumentException) { } // gone meanwhile
            catch (InvalidOperationException) { }
        return "Another program";
    }
}
