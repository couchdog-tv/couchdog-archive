using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Principal;
using System.Xml.Linq;

// What the starter runs and where, read from the .xml beside it, named as it is (Name.exe, Name.xml). Nothing in
// the code names the program, so another one installed the same way takes it with its own xml.
sealed class Settings
{
    public readonly string Sid;
    readonly string localAppData;
    readonly string baseFolder;
    readonly XElement root;

    Settings(string baseFolder, XElement root, string sid, string localAppData)
    {
        this.baseFolder = baseFolder;
        this.root = root;
        this.localAppData = localAppData;
        Sid = sid;
    }

    public static Settings Mine()
    {
        string exe = System.Reflection.Assembly.GetExecutingAssembly().Location;
        using (WindowsIdentity me = WindowsIdentity.GetCurrent())
            return new Settings(Path.GetDirectoryName(exe), XDocument.Load(Path.ChangeExtension(exe, ".xml")).Root, me.User.Value,
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData));
    }

    // For a test.
    public static Settings For(string folder, string xml) { return new Settings(folder, XElement.Parse(xml), "S-1-5-0", folder); }

    public string Id { get { return Text("id"); } }
    // What people call it, where that isn't its id.
    public string Name { get { return root.Element("name") == null ? Id : Text("name"); } }
    public string Description { get { return Text("description"); } }
    public string Base { get { return baseFolder; } }
    public string Executable { get { return Text("executable"); } }
    public string Arguments { get { return Text("arguments"); } }
    public string WorkingDirectory { get { return Text("workingdirectory"); } }
    public string Logs { get { return Text("logpath"); } }
    public string Data { get { return Text("data"); } }
    public string UpdateScript { get { return Text("updatescript"); } }

    // Each person's tasks are their own, in the one list Windows keeps of everyone's, so their names say whose.
    public string Task { get { return Id + "-" + Sid; } }
    public string UpdateTask { get { return Id + "-Update-" + Sid; } }
    public string Lock { get { return "Global\\" + Id + "-" + Sid; } }
    public string StopEvent { get { return "Global\\" + Id + "-" + Sid + "-stop"; } }
    public string StartEvent { get { return "Global\\" + Id + "-" + Sid + "-start"; } }

    public IEnumerable<KeyValuePair<string, string>> Env
    {
        get
        {
            return root.Elements("env").Select(e => new KeyValuePair<string, string>(e.Attribute("name").Value, Expand(e.Attribute("value").Value)));
        }
    }

    // The port, where the PC's environment or its settings file names another, as the server reads it: the environment
    // first. What the person set for their own work isn't in it (Running.Start).
    public int Port { get { return PortIn(Text("settingsfile")); } }
    int PortIn(string file)
    {
        int port = int.Parse(Text("port")), set;
        if (int.TryParse(Environment.GetEnvironmentVariable("PORT", EnvironmentVariableTarget.Machine), out set)) return set;
        try
        {
            foreach (string said in File.ReadAllLines(file))
            {
                string line = said.Trim();
                int at = line.IndexOf('=');
                int named;
                if (at > 0 && line.Substring(0, at).Trim() == "PORT" && int.TryParse(line.Substring(at + 1).Trim().Trim('"', '\''), out named)) port = named;
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        return port;
    }

    // What Windows shows as someone signs out or shuts down, should it take more than a few seconds.
    public string Saving { get { return Text("saving"); } }
    // Only where the PC should stay awake for it.
    public bool KeepsAwake { get { return root.Element("keepawake") != null; } }
    // There while Setup puts files in place, so there after it only when it was cut off.
    public string Installing { get { return Path.Combine(Base, "installing"); } }

    // The program a Setup replaced, until the new one has answered.
    public string Before { get { return Path.Combine(Base, "before"); } }

    public string HealthField { get { return Text("healthfield"); } }
    // How long a first start may take before it's said not to have started.
    public int StartWithin { get { return int.Parse(Text("startwithin")); } }

    string Text(string name)
    {
        XElement e = root.Element(name);
        if (e == null) throw new InvalidDataException("The starter's xml has no " + name);
        return Expand(e.Value.Trim());
    }

    string Expand(string text)
    {
        text = text.Replace("%BASE%", baseFolder).Replace("%LOCALAPPDATA%", localAppData)
            .Replace("%UPDATETASK%", "\\" + root.Element("id").Value.Trim() + "-Update-" + Sid);
        return Environment.ExpandEnvironmentVariables(text);
    }
}
