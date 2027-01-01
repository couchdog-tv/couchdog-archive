using System;
using System.IO;
using System.Runtime.InteropServices;

// The person's own scheduled tasks, which they need no administrator for: one starts the starter as they sign in, and
// one, started only by the program itself, runs its update.
static class Tasks
{
    static dynamic Root()
    {
        dynamic scheduler = Activator.CreateInstance(Type.GetTypeFromProgID("Schedule.Service"));
        scheduler.Connect();
        return scheduler.GetFolder("\\");
    }

    static dynamic New(Settings settings, string description)
    {
        dynamic scheduler = Activator.CreateInstance(Type.GetTypeFromProgID("Schedule.Service"));
        scheduler.Connect();
        dynamic task = scheduler.NewTask(0);
        task.RegistrationInfo.Description = description;
        task.Principal.UserId = settings.Sid;
        task.Principal.LogonType = 3; // in their session, with no password kept
        task.Principal.RunLevel = 0; // never as an administrator
        task.Settings.MultipleInstances = 2; // one at a time
        task.Settings.DisallowStartIfOnBatteries = false;
        task.Settings.StopIfGoingOnBatteries = false;
        task.Settings.Priority = 4; // as a program they start: a task's usual 7 is below normal, and slow on the disk
        return task;
    }

    // On from now: while Setup still puts files in place it holds the starter's lock, so what this starts ends at once.
    // False where Windows doesn't let them: anyone on the PC may have made a task of either name first, which only its maker
    // or an administrator can delete.
    public static bool Register(Settings settings)
    {
        try { Make(settings); return true; }
        catch (COMException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
        catch (IOException) { return false; }
    }

    static void Make(Settings settings)
    {
        dynamic task = New(settings, settings.Description);
        task.Settings.ExecutionTimeLimit = "PT0S"; // for as long as they're signed in
        dynamic signIn = task.Triggers.Create(9);
        signIn.UserId = settings.Sid;
        // Every five minutes, ignored while it runs: back after something ended the starter itself.
        dynamic again = task.Triggers.Create(1);
        again.StartBoundary = DateTime.Now.ToString("s");
        again.Repetition.Interval = "PT5M";
        dynamic action = task.Actions.Create(0);
        action.Path = Path.Combine(settings.Base, settings.Id + ".exe");
        action.Arguments = "run";
        Put(settings, settings.Task, task);

        dynamic update = New(settings, settings.Description);
        update.Settings.ExecutionTimeLimit = "PT1H";
        dynamic run = update.Actions.Create(0);
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        run.Path = Path.Combine(system, "conhost.exe"); // so PowerShell shows no window
        run.Arguments = "--headless \"" + Path.Combine(system, @"WindowsPowerShell\v1.0\powershell.exe") +
            "\" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"" + settings.UpdateScript + "\"";
        Put(settings, settings.UpdateTask, update);
    }

    // Made afresh (2), never written over one that's there, for this person, Windows' own account and administrators alone.
    static void Put(Settings settings, string name, dynamic task)
    {
        Delete(name);
        Root().RegisterTaskDefinition(name, task, 2, null, null, 3, "D:P(A;;FA;;;" + settings.Sid + ")(A;;FA;;;SY)(A;;FA;;;BA)");
    }

    public static void Unregister(Settings settings)
    {
        foreach (string name in new[] { settings.Task, settings.UpdateTask }) Delete(name);
    }

    static void Delete(string name) { try { Root().DeleteTask(name, 0); } catch (FileNotFoundException) { } catch (DirectoryNotFoundException) { } }

    public static void Start(Settings settings) { Root().GetTask(settings.Task).Run(null); }

    public static void Update(Settings settings)
    {
        try { Root().GetTask(settings.UpdateTask).Run(null); }
        catch (FileNotFoundException) { }
        catch (COMException) { }
    }
}
