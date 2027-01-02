# Setup's own windows, for install-test.ps1: reads what they say, clicks their buttons, and takes their pictures.
Add-Type -AssemblyName System.Drawing.Common -ErrorAction SilentlyContinue
Add-Type @'
using System; using System.Text; using System.Collections.Generic; using System.Runtime.InteropServices;
public static class SetupWindow {
    delegate bool Each(IntPtr window, IntPtr x);
    public struct Rect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] static extern bool EnumWindows(Each each, IntPtr x);
    [DllImport("user32.dll")] static extern bool EnumChildWindows(IntPtr window, Each each, IntPtr x);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] static extern bool IsWindowEnabled(IntPtr window);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr window, StringBuilder text, int most);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr SendMessageTimeout(IntPtr window, uint message, IntPtr w, StringBuilder l, uint how, uint ms, out IntPtr result);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern IntPtr GetParent(IntPtr window);
    [DllImport("user32.dll")] static extern int GetDlgCtrlID(IntPtr window);
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr window, IntPtr dc, uint how);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr window, out Rect rect);
    static string Class(IntPtr window) { var s = new StringBuilder(200); GetClassName(window, s, 200); return s.ToString(); }
    public static string Text(IntPtr window) { var s = new StringBuilder(4000); IntPtr r; SendMessageTimeout(window, 0x0D, new IntPtr(4000), s, 2, 2000, out r); return s.ToString(); }
    // Setup's own: its wizard (TWizardForm), or what it or the uninstaller asks (#32770); not another program's.
    public static IntPtr Find(string kind) {
        IntPtr found = IntPtr.Zero;
        EnumWindows((w, x) => { if (IsWindowVisible(w) && Class(w) == kind && (Text(w).Contains("Setup") || Text(w).Contains("Couchdog"))) { found = w; return false; } return true; }, IntPtr.Zero);
        return found;
    }
    public static IntPtr Button(IntPtr window, string text) {
        IntPtr found = IntPtr.Zero;
        EnumChildWindows(window, (w, x) => { if (IsWindowVisible(w) && IsWindowEnabled(w) && Text(w).Replace("&", "") == text) { found = w; return false; } return true; }, IntPtr.Zero);
        return found;
    }
    // As the button tells its window it was clicked: BM_CLICK does nothing in a window that isn't in front.
    public static void Click(IntPtr button) {
        if (button == IntPtr.Zero) throw new Exception("FAILED: that button isn't there");
        PostMessage(GetParent(button), 0x111, new IntPtr(GetDlgCtrlID(button) & 0xFFFF), button);
    }
    // A question's button, by what it's for (OK 1, Yes 6): a question that isn't in front takes no click.
    public static void Answer(IntPtr question, int with) { PostMessage(question, 0x111, new IntPtr(with), IntPtr.Zero); }
    // Its X, as the title bar sends it; nothing where that's turned off.
    public static void X(IntPtr window) { PostMessage(window, 0x112, new IntPtr(0xF060), IntPtr.Zero); }
    public static string Says(IntPtr window, string kind) {
        var all = new List<string>();
        EnumChildWindows(window, (w, x) => { if (IsWindowVisible(w) && (string.IsNullOrEmpty(kind) || Class(w) == kind) && Text(w) != "") all.Add(Text(w)); return true; }, IntPtr.Zero);
        return string.Join("\n", all);
    }
}
'@

function Save-Picture([IntPtr]$Window, [string]$Name) {
    $rect = New-Object SetupWindow+Rect
    [void][SetupWindow]::GetWindowRect($Window, [ref]$rect)
    $picture = New-Object Drawing.Bitmap ($rect.Right - $rect.Left), ($rect.Bottom - $rect.Top)
    $graphics = [Drawing.Graphics]::FromImage($picture)
    $dc = $graphics.GetHdc()
    [void][SetupWindow]::PrintWindow($Window, $dc, 2)
    $graphics.ReleaseHdc($dc)
    New-Item -ItemType Directory -Force pictures | Out-Null
    $picture.Save((Join-Path (Get-Location) "pictures\$Name.png"))
}

# Goes through Setup as someone would, clicking the button that goes on, and taking each page's picture; AT, a page's words
# and what to do on it before going on. Ends at the last page, which it gives the words of; -Finish clicks its button too,
# and -Close its X.
function Step-Through([string]$Setup, [string]$Name, [hashtable]$At = @{}, [switch]$Finish, [switch]$Close) {
    $running = Start-Process $Setup -PassThru
    $page = 0
    $script:pages = @()
    $done = @{}
    $until = (Get-Date).AddMinutes(8)
    while ((Get-Date) -lt $until) {
        Start-Sleep -Milliseconds 700
        $window = [SetupWindow]::Find('TWizardForm')
        if ($window -eq [IntPtr]::Zero) { if ($running.HasExited) { throw "FAILED: Setup ended by itself ($($running.ExitCode))" }; continue }
        $button = 'Install', 'Next', 'Show the code', 'Close' | ForEach-Object { [SetupWindow]::Button($window, $_) } | Where-Object { $_ -ne [IntPtr]::Zero } | Select-Object -First 1
        if (-not $button) { continue }
        Start-Sleep 1
        $page++
        $words = [SetupWindow]::Says($window, $null)
        $script:pages += $words
        Save-Picture $window "$Name-$page"
        Write-Host "== $Name, page $page`n$words"
        $last = [SetupWindow]::Text($button) -in 'Show the code', 'Close'
        foreach ($key in $At.Keys) { if ($words -match $key -and -not $done[$key]) { $done[$key] = $true; & $At[$key] $window } }
        if ($last -and $Close) { [SetupWindow]::X($window); if (-not $running.WaitForExit(20000)) { throw 'FAILED: its X does nothing' }; return $words }
        if ($last -and -not $Finish) { Get-Process | Where-Object MainWindowHandle -eq $window | Stop-Process -Force; $running.WaitForExit(); return $words }
        [SetupWindow]::Click($button)
        if ($last) { $running.WaitForExit(); return $words }
        Start-Sleep 1
    }
    throw 'FAILED: Setup never finished'
}
