# Its icon in the system tray, for install-test.ps1, which has Get-Starter; pictures are setup-window.ps1's.
# Its icon in the system tray, and its menu. Windows 11's taskbar is no help to a script, so what the icon's own window is
# told as it's clicked is sent to it: WinForms' NotifyIcon listens there (message 0x800).
Add-Type @'
using System; using System.Collections.Generic; using System.Runtime.InteropServices; using System.Text;
public static class Tray1 {
    delegate bool Each(IntPtr window, IntPtr x);
    [StructLayout(LayoutKind.Sequential)] struct Identifier { public int Size; public IntPtr Window; public int Id; public Guid Guid; }
    [StructLayout(LayoutKind.Sequential)] struct Box { public int Left, Top, Right, Bottom; }
    [DllImport("shell32.dll")] static extern int Shell_NotifyIconGetRect(ref Identifier which, out Box box);
    [DllImport("user32.dll")] static extern bool EnumWindows(Each each, IntPtr x);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr window, StringBuilder name, int length);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern int GetMenuItemCount(IntPtr menu);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetMenuString(IntPtr menu, uint item, StringBuilder text, int length, uint flags);
    static List<IntPtr> Of(int process, Predicate<IntPtr> which) {
        var found = new List<IntPtr>();
        EnumWindows((window, x) => { uint of; GetWindowThreadProcessId(window, out of); if (of == process && which(window)) found.Add(window); return true; }, IntPtr.Zero);
        return found;
    }
    // The window Windows knows an icon of PROCESS by; none where it has no icon there.
    public static IntPtr Icon(int process) {
        foreach (IntPtr window in Of(process, w => true)) for (int id = 0; id < 8; id++) {
            var which = new Identifier { Window = window, Id = id }; which.Size = Marshal.SizeOf(which); Box box;
            if (Shell_NotifyIconGetRect(ref which, out box) == 0) return window;
        }
        return IntPtr.Zero;
    }
    public static void Tell(IntPtr icon, int what) { PostMessage(icon, 0x800, IntPtr.Zero, new IntPtr(what)); }
    public static IntPtr Menu(int process) {
        var menus = Of(process, w => { var name = new StringBuilder(50); GetClassName(w, name, 50); return name.ToString() == "#32768" && IsWindowVisible(w); });
        return menus.Count == 0 ? IntPtr.Zero : menus[0];
    }
    public static string[] Items(IntPtr window) {
        IntPtr menu = SendMessage(window, 0x1E1, IntPtr.Zero, IntPtr.Zero); // MN_GETHMENU
        var items = new List<string>();
        for (uint i = 0; i < GetMenuItemCount(menu); i++) { var text = new StringBuilder(200); GetMenuString(menu, i, text, 200, 0x400); items.Add(text.ToString()); }
        return items.ToArray();
    }
    public static void Choose(IntPtr window, int item) {
        SendMessage(window, 0x1E5, new IntPtr(item), IntPtr.Zero); // MN_SELECTITEM
        PostMessage(window, 0x100, new IntPtr(13), IntPtr.Zero); // Enter
    }
    public static void Close(IntPtr window) { PostMessage(window, 0x100, new IntPtr(27), IntPtr.Zero); } // Esc
}
'@

function Open-TrayMenu([int]$Of) {
    $icon = [Tray1]::Icon($Of)
    if ($icon -eq [IntPtr]::Zero) { return [IntPtr]::Zero }
    [Tray1]::Tell($icon, 0x204); [Tray1]::Tell($icon, 0x205) # the right button, down and up
    foreach ($i in 1..40) { $menu = [Tray1]::Menu($Of); if ($menu -ne [IntPtr]::Zero) { break }; Start-Sleep -Milliseconds 100 }
    $menu
}
# The starter whose icon's menu says WORDS, once it does.
function Get-Tray([string]$Words, [int]$Seconds = 60) {
    $until = (Get-Date).AddSeconds($Seconds)
    while ($true) {
        $items = @()
        foreach ($one in @(Get-Starter)) {
            $menu = Open-TrayMenu $one.Id
            if ($menu -eq [IntPtr]::Zero) { continue }
            $items = [Tray1]::Items($menu)
            [Tray1]::Close($menu)
            Start-Sleep -Milliseconds 300
            if ($items[0] -eq $Words) { Write-Host "ok: its icon says: $(($items | Where-Object { $_ }) -join ' | ')"; return $one.Id }
        }
        if ((Get-Date) -gt $until) { throw "FAILED: no icon says '$Words' after $Seconds s, but: $($items -join ' | ')" }
        Start-Sleep 1
    }
}
function Push-TrayItem([int]$Of, [string]$Named) {
    $menu = Open-TrayMenu $Of
    $at = [array]::IndexOf([Tray1]::Items($menu), $Named)
    if ($at -lt 0) { throw "FAILED: no $Named in its menu" }
    [Tray1]::Choose($menu, $at)
    Write-Host "chose $Named"
}
function Invoke-Tray([int]$Of) { $icon = [Tray1]::Icon($Of); [Tray1]::Tell($icon, 0x201); [Tray1]::Tell($icon, 0x202); Write-Host 'clicked its icon' }
function Save-TrayMenu([int]$Of, [string]$Name) {
    $menu = Open-TrayMenu $Of
    Start-Sleep 1 # drawn
    Save-Picture $menu $Name
    [Tray1]::Close($menu)
    Start-Sleep -Milliseconds 300
}
