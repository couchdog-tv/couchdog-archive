<#
.SYNOPSIS
  Installs the connector's Setup for whoever runs this, and checks it as they'd meet it. Only on a PC nobody uses, signed
  in, with no connector on it: a CI runner. It installs, moves and removes. Run with PowerShell 7.

    windows/install-test.ps1 -Setup Couchdog-Archive-Setup.exe -Scenario fresh

  Scenarios, each on a PC of its own (-Tests: what build-test-installers.ps1 makes; -ByHand: a build's build\install):
    fresh       installed, paired, its connector and then its starter ended, signed out of, uninstalled, keeping its data
                and then not
    updates     updates itself when Couchdog says, goes back from one that doesn't start, and Setup over it keeps the newest
    put-back    a new Setup whose connector doesn't start puts back the one before; so does one that was cut off, or that
                found its port taken
    by-hand     set up by hand as the README once said: Setup, clicked through, replaces it and keeps its settings; and what
                someone else put in its place counts as nothing
    someone     someone who isn't an administrator, signed in to a desktop of their own: the same, then signed out and in;
                and a second person of the same PC
    pages       every other page Setup can end with, and the uninstaller's questions, as pictures
    tray        its icon in the system tray, used as someone would: opened, stopped, started and restarted
    released    over a version people have (0.1.19, whose starter has no icon), paired and running: one that doesn't start puts
                it back, and this one replaces it and has its icon
#>
param(
    [Parameter(Mandatory = $true)][string]$Setup,
    [string]$Tests = 'tests',
    [string]$ByHand = 'by-hand',
    [Parameter(Mandatory = $true)][ValidateSet('fresh', 'updates', 'put-back', 'by-hand', 'someone', 'pages', 'tray', 'released')][string]$Scenario
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version Latest

$Setup = (Resolve-Path -LiteralPath $Setup).Path
$name = 'Couchdog Internet Archive'
$program = "$env:LOCALAPPDATA\Programs\$name"
$data = "$env:LOCALAPPDATA\$name"
$starter = "$program\$name.exe"
$log = "$data\logs\couchdog internet archive.log"
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$uninstallKey = 'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{A4E1E7E3-A923-4A1F-9880-D6506DB3484C}_is1'
$silent = '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART'
$oldData = "$env:ProgramData\couchdog-archive"
$port = 8810
$token = ''

function Check([string]$What, $Holds) {
    if (-not $Holds) { throw "FAILED: $What" }
    Write-Host "ok: $What"
}
function Wait-Until([string]$What, [int]$Seconds, [scriptblock]$Holds) {
    $until = (Get-Date).AddSeconds($Seconds)
    while (-not (& $Holds)) {
        if ((Get-Date) -gt $until) { throw "FAILED: $What, after $Seconds s" }
        Start-Sleep -Milliseconds 500
    }
    Write-Host "ok: $What"
}
function Get-Health { try { Invoke-RestMethod "http://127.0.0.1:$port/health" -TimeoutSec 3 } catch { $null } }
function Test-Answers([int]$Code = -1) { $said = Get-Health; $said -and $said.app -eq 'couchdog-archive' -and ($Code -lt 0 -or $said.versionCode -eq $Code) }
function Invoke-Exe([string]$Exe, [string[]]$Arguments) { (Start-Process $Exe -ArgumentList $Arguments -Wait -PassThru).ExitCode }
function Install([string]$Which = $Setup) { Invoke-Exe $Which ($silent + "/LOG=`"$env:TEMP\setup.log`"") }
function Uninstall([string[]]$With = @()) {
    Invoke-Exe "$program\unins000.exe" ($silent + $With + "/LOG=`"$env:TEMP\uninstall.log`"") | Out-Null
    Wait-Until 'it uninstalls' 120 { -not (Test-Path $program) }
    Check 'with its tasks' (-not (Get-Mine))
    Check 'and nothing of it runs' (-not (Test-Answers) -and -not (Get-Java))
}
function Get-Java { @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.ExecutablePath -like "$program\*" }) }
function Get-Starter { Get-Process $name -ErrorAction SilentlyContinue | Where-Object Path -eq $starter }
function Get-Mine { @(Get-ScheduledTask -ErrorAction SilentlyContinue | Where-Object TaskName -like "$name-*$sid") }

function Connect-Couchdog {
    $page = (Invoke-WebRequest "http://127.0.0.1:$port/").Content
    Check 'its page shows a code' ($page -match 'data-code="(\d{6})"')
    $body = @{ code = $Matches[1]; couchdog = @{ instance = 'install-test'; address = 'http://localhost:8787' }; eventsToken = [guid]::NewGuid().ToString('N') * 2
        sources = @(@{ key = 'films'; sourceId = 'archive' }); space = @{ kind = 'library'; roots = @('/movies') } } | ConvertTo-Json -Depth 5
    $script:token = (Invoke-RestMethod "http://127.0.0.1:$port/couchdog/pair" -Method Post -ContentType application/json -Body $body).token
    Check 'it still knows Couchdog' (Test-Paired)
}
function Invoke-Update([string]$Method) { (Invoke-WebRequest "http://127.0.0.1:$port/couchdog/v1/update" -Method $Method -Headers @{ Authorization = "Bearer $token" } -SkipHttpErrorCheck -TimeoutSec 20) }
function Test-Paired { try { (Invoke-Update GET).StatusCode -eq 200 } catch { $false } }

function Assert-RunsAsMe {
    Wait-Until 'it answers' 120 { Test-Answers }
    $java = Get-Java
    Check 'the launcher and the connector run from the profile' ($java.Count -eq 2)
    foreach ($one in $java) {
        Check "$($one.ProcessId) runs as me" ((Invoke-CimMethod $one -MethodName GetOwnerSid).Sid -eq $sid)
        Check "$($one.ProcessId) has no window" ((Get-Process -Id $one.ProcessId).MainWindowHandle -eq 0)
    }
    $listening = @(Get-NetTCPConnection -State Listen | Where-Object OwningProcess -in $java.ProcessId)
    Check 'only this PC reaches it' ($listening.Count -eq 1 -and $listening[0].LocalAddress -eq '127.0.0.1' -and $listening[0].LocalPort -eq $port)
    Check 'its tasks are registered' ((Get-Mine).Count -eq 2)
}
# SYSTEM and administrators, as in any folder of a profile, and they.
function Assert-TheirsAlone([string]$Path, [string]$Theirs = $sid) {
    $others = (Get-Acl $Path).Access | ForEach-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value } | Where-Object { $_ -notin 'S-1-5-18', 'S-1-5-32-544', $Theirs }
    Check "nobody else may read $(Split-Path $Path -Leaf)" (-not $others)
}
# What's put aside is gone, and so is what the broken one brought.
function Assert-Whole {
    Check 'nothing is left of an update' (-not (Test-Path "$program\before") -and -not (Test-Path "$program\installing") -and -not (Test-Path "$program\app\the-new-one"))
}

# Set up by hand, as the README once said, from a build, with settings of its own; and paired.
function Install-ByHand {
    New-Item -ItemType Directory -Force C:\couchdog-archive\build | Out-Null
    Copy-Item -Recurse $ByHand C:\couchdog-archive\build\install
    New-Item -ItemType Directory $oldData | Out-Null
    [Environment]::SetEnvironmentVariable('JAVA_HOME', $env:JAVA_HOME_21_X64, 'Machine')
    $run = New-ScheduledTaskAction -Execute "cmd.exe" -WorkingDirectory "C:\couchdog-archive" `
        -Argument '/c set "DATA_DIR=C:\ProgramData\couchdog-archive" && set "HOST=127.0.0.1" && set "MAX_TITLES=20" && set RELEASE_CHECK=off&& set "JAVA_OPTS=-Xmx512m" && build\install\couchdog-archive\bin\couchdog-archive.bat > C:\ProgramData\couchdog-archive\connector.log 2>&1'
    $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit 0 -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName "Couchdog Internet Archive" -Action $run -Settings $settings `
        -Trigger (New-ScheduledTaskTrigger -AtStartup) -User "SYSTEM" -RunLevel Highest | Out-Null
    Start-ScheduledTask -TaskName "Couchdog Internet Archive"
    Wait-Until 'the one set up by hand answers' 120 { Test-Answers }
    Connect-Couchdog
}
# Another program on the connector's port, which says SAYS to anything asked of it.
function Start-Other([string]$Says) {
    $job = Start-Job -ArgumentList $Says { param($says); $l = New-Object Net.HttpListener; $l.Prefixes.Add('http://127.0.0.1:8810/'); $l.Start()
        while ($true) { $c = $l.GetContext(); $b = [Text.Encoding]::UTF8.GetBytes($says); $c.Response.OutputStream.Write($b, 0, $b.Length); $c.Response.Close() } }
    Wait-Until 'another program has its port' 30 { try { (Invoke-WebRequest 'http://127.0.0.1:8810/health').StatusCode -eq 200 } catch { $false } }
    $job
}
function Get-Root { $s = New-Object -ComObject Schedule.Service; $s.Connect(); $s.GetFolder('\') }

# A sign-out, as Windows tells every window of a process of one; how long it took, in ms.
Add-Type @'
using System; using System.Runtime.InteropServices;
public static class SignOut {
    delegate bool Each(IntPtr window, IntPtr x);
    [DllImport("user32.dll")] static extern bool EnumWindows(Each each, IntPtr x);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool ShutdownBlockReasonQuery(IntPtr window, System.Text.StringBuilder reason, ref uint length);
    public static long Of(int id) {
        var watch = System.Diagnostics.Stopwatch.StartNew();
        bool said = false;
        EnumWindows((window, x) => {
            uint process; GetWindowThreadProcessId(window, out process);
            if (process != id || SendMessage(window, 0x11, IntPtr.Zero, IntPtr.Zero) == IntPtr.Zero) return true;
            uint length = 256; var reason = new System.Text.StringBuilder(256);
            if (ShutdownBlockReasonQuery(window, reason, ref length)) { said = true; Console.WriteLine("It says: " + reason); }
            SendMessage(window, 0x16, new IntPtr(1), IntPtr.Zero);
            return true;
        }, IntPtr.Zero);
        return said ? watch.ElapsedMilliseconds : -1;
    }
}
'@

# Not paired, it updates itself between 3 and 6 at night, to a real release: it's never night here.
tzutil /s $(if ([DateTime]::UtcNow.Hour -in 2..5) { 'Tokyo Standard Time' } else { 'UTC' })
Check 'no connector is here yet' (-not (Test-Path $program) -and -not (Test-Path $data) -and -not (Test-Path $oldData))
try {
    switch ($Scenario) {
        'fresh' {
            # Set for their own work, and not for the connector.
            [Environment]::SetEnvironmentVariable('PORT', '3000', 'User')
            # A task with its name that anyone may write to, made by something else first.
            $definition = (New-Object -ComObject Schedule.Service); $definition.Connect(); $definition = $definition.NewTask(0)
            $action = $definition.Actions.Create(0); $action.Path = 'cmd.exe'
            (Get-Root).RegisterTaskDefinition("$name-$sid", $definition, 2, 'SYSTEM', $null, 5, 'D:(A;;FA;;;WD)') | Out-Null
            Check 'Setup installs' ((Install) -eq 0)
            Assert-RunsAsMe
            foreach ($task in Get-Mine) {
                $access = New-Object Security.AccessControl.RawSecurityDescriptor ((Get-Root).GetTask($task.TaskName).GetSecurityDescriptor(4))
                $whose = ($access.DiscretionaryAcl | ForEach-Object { $_.SecurityIdentifier.Value } | Sort-Object -Unique) -join ' '
                Check "only they may change $($task.TaskName -replace '-S-1.*'): $whose" ($whose -eq ((@('S-1-5-18', 'S-1-5-32-544', $sid) | Sort-Object) -join ' '))
            }
            Check 'as the version Setup says' ((Get-Item $Setup).VersionInfo.ProductVersion.Trim() -eq "0.1.$((Get-Health).versionCode)")
            Assert-TheirsAlone $data
            Check 'the key it checks updates with is this project''s' ((Get-FileHash "$program\update-key.pem").Hash -eq (Get-FileHash "$PSScriptRoot\..\launcher\update-key.pem").Hash)
            Connect-Couchdog
            Assert-TheirsAlone "$data\pairings.json"
            Check 'it asks for no firewall rule' (-not (Get-NetFirewallApplicationFilter | Where-Object Program -like "$program*"))

            # It comes back: at once when the connector ends, and by its task when the starter itself is ended.
            $before = Get-Java
            $before | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
            Wait-Until 'it is back after a crash' 90 { (Test-Answers) -and -not (Get-Java | Where-Object { $_.ProcessId -in $before.ProcessId }) }
            Get-Starter | Stop-Process -Force
            Wait-Until 'it stops with its starter' 60 { -not (Get-Java) }
            Check 'its task looks every five minutes' ((Get-ScheduledTask "$name-$sid").Triggers | Where-Object { $_.Repetition.Interval -eq 'PT5M' })
            Start-ScheduledTask "$name-$sid"
            Wait-Until 'and starts it again' 120 { Test-Answers }

            $starting = Get-Starter
            $took = [SignOut]::Of($starting.Id)
            Write-Host "stopped for a sign-out in $took ms"
            Check 'a sign-out waits for it to stop' ($took -gt 0 -and -not (Get-Java))
            Check 'which it does by itself' ($took -lt 15000 -and (Get-Content $log -Tail 1) -match '\[starter\] Stopped')
            $starting.WaitForExit()

            Check 'Setup runs over it' ((Install) -eq 0)
            Assert-RunsAsMe
            Assert-Whole
            Check 'it still knows Couchdog' (Test-Paired)

            Uninstall
            Check 'its data stays' (Test-Path "$data\pairings.json")
            Check 'but not its logs, nor its launcher''s' (-not (Test-Path "$data\logs") -and -not (Test-Path "$data\launcher"))
            Check 'Setup installs over the data it left' ((Install) -eq 0)
            Wait-Until 'it answers' 60 { Test-Answers }
            Check 'it still knows Couchdog' (Test-Paired)
            Uninstall '/DATA'
            Check 'its data is deleted' (-not (Test-Path $data))
        }
        'updates' {
            Check 'Setup installs' ((Install "$Tests\whole.exe") -eq 0)
            Assert-RunsAsMe
            $code = (Get-Health).versionCode
            # A list of releases on this PC, signed with the test's key, which is what this Setup came with.
            $site = (New-Item -ItemType Directory "$env:TEMP\site").FullName
            $rsa = [Security.Cryptography.RSA]::Create()
            $rsa.ImportFromPem((Get-Content -Raw "$Tests\private.pem"))
            $served = Start-Process python -ArgumentList '-m', 'http.server', '8799', '--bind', '127.0.0.1', '--directory', $site -PassThru -WindowStyle Hidden
            Add-Content "$data\connector.env" 'LAUNCHER_RELEASES=http://127.0.0.1:8799/couchdog-archive.json'
            Invoke-Exe $starter 'stop' | Out-Null
            Invoke-Exe $starter 'start' | Out-Null
            Wait-Until 'it answers' 60 { Test-Answers }
            Connect-Couchdog
            # A release CODE: what's installed, saying it's that version.
            function Publish([int]$Code, [switch]$Broken) {
                $bundle = "$env:TEMP\bundle-$Code"
                Copy-Item -Recurse "$program\app" $bundle
                (Get-Content "$bundle\bundle.info") -replace '^code=.*', "code=$Code" -replace '^version=.*', "version=0.1.$Code" | Set-Content "$bundle\bundle.info"
                if ($Broken) { Set-Content "$bundle\run.args" 'no.such.Class' }
                $jar = [IO.Compression.ZipFile]::Open((Get-Item "$bundle\lib\couchdog-archive-*.jar").FullName, 'Update')
                $jar.GetEntry('couchdog-archive.properties').Delete()
                $writer = New-Object IO.StreamWriter $jar.CreateEntry('couchdog-archive.properties').Open()
                $writer.Write("version=0.1.$Code`ncode=$Code`n")
                $writer.Dispose()
                $jar.Dispose()
                & "$env:SystemRoot\System32\tar.exe" -czf "$site\$Code.tar.gz" -C $bundle bundle.info run.sh run.args lib
                if ($LASTEXITCODE) { throw 'FAILED: making a bundle' }
                $bytes = [IO.File]::ReadAllBytes("$site\$Code.tar.gz")
                @{ versionCode = $Code; versionName = "0.1.$Code"; linux = @{ path = "/$Code.tar.gz"; size = $bytes.Length; sha256 = (Get-FileHash "$site\$Code.tar.gz").Hash.ToLower()
                    signature = [Convert]::ToBase64String($rsa.SignData($bytes, 'SHA256', [Security.Cryptography.RSASignaturePadding]::Pkcs1)); minRuntime = 99; minMacRuntime = 99; minWindowsRuntime = 1 } } |
                    ConvertTo-Json | Set-Content "$site\couchdog-archive.json"
            }
            function Update-It { # as Couchdog asks
                Invoke-Update POST | Out-Null
                Wait-Until 'it got its update' 60 { (Invoke-Update GET).Content -match '"ready"' }
                Check 'it switches' ((Invoke-Update POST).StatusCode -eq 202)
            }
            function Get-Outcome { (Get-Content "$data\launcher\outcome" -ErrorAction SilentlyContinue) -join ' ' }
            Publish ($code + 1)
            Update-It
            Wait-Until 'the new version answers' 120 { Test-Answers ($code + 1) }
            Wait-Until 'its launcher keeps it' 30 { (Get-Outcome) -match "result=installed version=0.1.$($code + 1) " }
            Check 'it still knows Couchdog' (Test-Paired)
            Publish ($code + 2) -Broken
            Update-It
            Wait-Until 'its launcher goes back from one that doesn''t start' 240 { (Get-Outcome) -match "result=rolled-back version=0.1.$($code + 2) " }
            Wait-Until 'to the one before' 60 { Test-Answers ($code + 1) }
            Wait-Until 'it says why' 30 { (Invoke-Update GET).Content -match "0.1.$($code + 2) didn't start well" }
            # One for a newer Setup than this.
            $list = Get-Content -Raw "$site\couchdog-archive.json" | ConvertFrom-Json
            $list.versionCode = $code + 3; $list.versionName = "0.1.$($code + 3)"; $list.linux.minWindowsRuntime = 2
            $list | ConvertTo-Json | Set-Content "$site\couchdog-archive.json"
            Invoke-Update POST | Out-Null
            $said = (Invoke-Update GET).Content
            Check 'one that needs a newer Setup says to open it' ($said -match 'download and open this on Couchdog''s PC: \S+/Couchdog-Archive-Setup.exe"')

            Check 'an older Setup runs over it' ((Install "$Tests\whole.exe") -eq 0)
            Check 'the newest still runs' (Test-Answers ($code + 1))
            Check 'and it still knows Couchdog' (Test-Paired)
            Assert-Whole
            Stop-Process -Id $served.Id -Force
            Uninstall '/DATA'
        }
        'put-back' {
            Check 'Setup installs' ((Install "$Tests\whole.exe") -eq 0)
            Assert-RunsAsMe
            Connect-Couchdog
            $shown = (Get-ItemProperty $uninstallKey).DisplayVersion
            $was = @(Get-ChildItem -Recurse -File "$program\app", "$program\runtime").Count
            function Assert-Back([string]$After) {
                Wait-Until "the one before answers, $After" 120 { Test-Answers }
                Assert-RunsAsMe
                Check 'and still knows Couchdog' (Test-Paired)
                Check 'all of it' (@(Get-ChildItem -Recurse -File "$program\app", "$program\runtime").Count -eq $was)
                Assert-Whole
            }
            Check 'a Setup whose connector doesn''t start says so' ((Install "$Tests\broken.exe") -eq 1)
            Assert-Back 'put back by Setup'
            Check 'as the version Windows lists' ((Get-ItemProperty $uninstallKey).DisplayVersion -eq $shown)

            # Cut off as by a power cut: with some of the old one put aside, and with the new one half there.
            foreach ($half in $false, $true) {
                Invoke-Exe $starter 'stop' | Out-Null
                New-Item -ItemType Directory "$program\before" | Out-Null
                Set-Content "$program\installing" ''
                Move-Item "$program\runtime" "$program\before\runtime"
                Set-Content "$program\before\relaunch.jar.part" 'half'
                if ($half) {
                    Move-Item "$program\app" "$program\before\app"
                    Copy-Item "$program\relaunch.jar" "$program\before\relaunch.jar"
                    Set-Content "$program\relaunch.jar" 'half'
                    New-Item -ItemType Directory "$program\runtime", "$program\app" | Out-Null
                    Set-Content "$program\app\the-new-one" ''
                }
                Start-ScheduledTask "$name-$sid"
                Wait-Until 'it is put right as it next starts' 120 { -not (Test-Path "$program\installing") }
                Assert-Back 'after a cut'
            }
            Get-Content "$program\logs\put-back.log"

            # Cut off once the files were in place: the new one never answers, and the next Setup begins with the old one.
            function Set-Aside {
                Invoke-Exe $starter 'stop' | Out-Null
                New-Item -ItemType Directory "$program\before" | Out-Null
                Copy-Item -Recurse "$program\app", "$program\runtime", "$program\relaunch.jar" "$program\before"
            }
            Set-Aside
            Set-Content "$program\app\run.args" 'no.such.Class'
            Set-Content "$program\app\the-new-one" ''
            (Get-Content -Raw "$program\$name.xml") -replace '<startwithin>180<', '<startwithin>25<' | Set-Content "$program\$name.xml"
            Start-ScheduledTask "$name-$sid"
            Check 'a Setup that fails again' ((Install "$Tests\broken.exe") -eq 1)
            Assert-Back 'put back over a cut and a failure'
            # And where the new one answers after all, it's the one that stays.
            Set-Aside
            Set-Content "$program\before\app\from-before" ''
            Start-ScheduledTask "$name-$sid"
            Wait-Until 'the new one answers' 60 { Test-Answers }
            Check 'a Setup that fails after that' ((Install "$Tests\broken.exe") -eq 1)
            Assert-Back 'the newer of the two'
            Check 'and not the older' (-not (Test-Path "$program\app\from-before"))
            # Its port taken, a broken new one is never tried: the old one stays until it is, and comes back by itself.
            Invoke-Exe $starter 'stop' | Out-Null
            $job = Start-Other 'hello'
            Check 'a Setup that finds its port taken says so' ((Install "$Tests\broken.exe") -eq 1)
            Check 'and keeps the one before' ((Test-Path "$program\before\app") -and (Test-Path "$program\app\the-new-one"))
            $job | Stop-Job -PassThru | Remove-Job -Force
            Start-ScheduledTask "$name-$sid"
            Wait-Until 'which its starter puts back' 400 { -not (Test-Path "$program\before") }
            Assert-Back 'once the new one had its chance'
            Check 'a whole one installs over all that' ((Install "$Tests\whole.exe") -eq 0)
            Assert-Back 'as new'
            Uninstall '/DATA'
        }
        'by-hand' {
            . "$PSScriptRoot\setup-window.ps1"
            Install-ByHand
            $closed = (Get-Acl "$oldData\pairings.json").Sddl
            Check 'silently, Setup refuses' ((Install) -ne 0)
            Check 'and changes nothing' ((Test-Paired) -and -not (Test-Path $program) -and -not (Test-Path $data))
            $words = Step-Through $Setup 'by-hand' @{ 'scheduled task' = {
                param($window)
                # Next before the command is run goes no further.
                [SetupWindow]::Click([SetupWindow]::Button($window, 'Next'))
                Wait-Until 'it says the old one is still there' 20 { [SetupWindow]::Find('#32770') -ne [IntPtr]::Zero }
                $asks = [SetupWindow]::Find('#32770')
                Start-Sleep 1
                Save-Picture $asks 'by-hand-still-there'
                Write-Host ([SetupWindow]::Says($asks, $null))
                [SetupWindow]::Answer($asks, 1)
                Wait-Until 'and goes back to its page' 10 { [SetupWindow]::Button($window, 'Copy') -ne [IntPtr]::Zero }
                # Copied as they would, and run as administrator, which this is, in the PowerShell Windows comes with.
                Set-Clipboard 'nothing'
                [SetupWindow]::Click([SetupWindow]::Button($window, 'Copy'))
                Wait-Until 'Copy copies the command' 10 { (Get-Clipboard -Raw) -match '^Get-ScheduledTask' }
                $command = (Get-Clipboard -Raw).Trim()
                Write-Host $command
                powershell -NoProfile -Command $command | Out-Host
            } }
            Assert-RunsAsMe
            Check 'it says how to connect it, and not that it is' ($words -match 'A few steps are left, in your browser' -and $words -notmatch 'still connected')
            Check 'and which settings were lost' ($words -match "weren't kept: JAVA_OPTS\.")
            Check 'and to delete the old folders' ($words -match 'Delete the old one')
            Check 'the other settings are kept' (((Get-Content "$data\connector.env") -join ' ') -eq 'MAX_TITLES=20 RELEASE_CHECK=off PORT=8810')
            Check 'and what they were read from is gone' (-not (Test-Path "$data\by-hand.txt"))
            Check 'the old task is gone' (-not (Get-ScheduledTask 'Couchdog Internet Archive' -ErrorAction SilentlyContinue))
            Check 'nothing of the old one''s was opened or taken' ((Get-Acl "$oldData\pairings.json").Sddl -eq $closed -and -not (Test-Paired) -and
                (Get-FileHash "$data\instance").Hash -ne (Get-FileHash "$oldData\instance").Hash)
            Connect-Couchdog
            Assert-TheirsAlone "$data\pairings.json"
            Uninstall '/DATA'

            # What someone else on this PC put there isn't one set up by hand: Setup installs a new one, silently too.
            function Assert-New([string]$Beside) {
                Check "Setup installs beside $Beside" ((Install) -eq 0)
                Check 'as a new one' ((Test-Answers) -and -not (Test-Path "$data\pairings.json"))
                Uninstall '/DATA'
            }
            Assert-New 'the folders it left'
            $nothing = New-ScheduledTaskAction -Execute cmd.exe -Argument '/c set "MAX_TITLES=1"'
            Register-ScheduledTask 'Couchdog Internet Archive' -Action $nothing -User SYSTEM | Out-Null
            Check 'with both there, silent Setup refuses' ((Install) -ne 0)
            icacls $oldData /setowner '*S-1-5-32-546' | Out-Null
            Assert-New 'a folder someone else made'
            Rename-Item $oldData elsewhere
            icacls "$env:ProgramData\elsewhere" /setowner '*S-1-5-32-544' | Out-Null
            cmd /c mklink /J $oldData "$env:ProgramData\elsewhere" | Out-Null
            Assert-New 'a link'
            cmd /c rmdir $oldData
            Rename-Item "$env:ProgramData\elsewhere" couchdog-archive
            icacls "$env:SystemRoot\System32\Tasks\Couchdog Internet Archive" /setowner '*S-1-5-32-546' | Out-Null
            Assert-New 'a task someone else made'
        }
        'someone' {
            Install-ByHand
            # A second person of this PC, signed in to a desktop of their own over its own remote desktop.
            $plain = 'Aa1!' + [guid]::NewGuid().ToString('N').Substring(0, 20)
            New-LocalUser member -Password (ConvertTo-SecureString $plain -AsPlainText -Force) | Out-Null
            Add-LocalGroupMember Users member
            Add-LocalGroupMember 'Remote Desktop Users' member
            Set-ItemProperty 'HKLM:\System\CurrentControlSet\Control\Terminal Server' fDenyTSConnections 0
            Set-ItemProperty 'HKLM:\System\CurrentControlSet\Control\Terminal Server\WinStations\RDP-Tcp' UserAuthentication 0
            New-Item -Force 'HKCU:\Software\Microsoft\Terminal Server Client' | Out-Null
            Set-ItemProperty 'HKCU:\Software\Microsoft\Terminal Server Client' AuthenticationLevelOverride 0 -Type DWord
            Start-Service TermService
            cmdkey /generic:TERMSRV/127.0.0.2 /user:member /pass:$plain | Out-Null
            function Get-Session { $line = (quser 2>$null) -match '^[ >]member '; if ($line) { [int]([regex]::Match("$line", ' (\d+) +(Active|Disc)').Groups[1].Value) } }
            function Connect-Them { Start-Process mstsc -ArgumentList '/v:127.0.0.2'; Wait-Until 'they are signed in' 120 { Get-Session }; Start-Sleep 15 }
            function Invoke-AsThem([string]$Exe, [string]$With) {
                Register-ScheduledTask -Force -TaskName theirs -Action (New-ScheduledTaskAction -Execute $Exe -Argument $With) -Principal (New-ScheduledTaskPrincipal -UserId member -LogonType Interactive) | Out-Null
                Start-ScheduledTask theirs
                Start-Sleep 2
                while ((Get-ScheduledTask theirs).State -eq 'Running') { Start-Sleep 1 }
                (Get-ScheduledTaskInfo theirs).LastTaskResult
            }
            Connect-Them
            Copy-Item $Setup C:\Users\Public\Setup.exe
            $their = 'C:\Users\member\AppData\Local'
            $theirLog = "$their\$name\logs\couchdog internet archive.log"
            $theirSid = (Get-LocalUser member).SID.Value
            $refused = Invoke-AsThem C:\Users\Public\Setup.exe "$silent /LOG=C:\Users\Public\refused.log"
            Get-Content C:\Users\Public\refused.log | Select-String 'Tasks', 'couchdog-archive:', 'whose it is', 'by hand'
            Check 'Setup sees what an administrator set up by hand, and refuses' ($refused -ne 0 -and (Test-Paired) -and -not (Test-Path "$their\Programs\$name"))
            Get-ScheduledTask 'Couchdog Internet Archive' | ForEach-Object { $_ | Stop-ScheduledTask; $_ | Unregister-ScheduledTask -Confirm:$false }
            Wait-Until 'the old one stops' 60 { -not (Test-Answers) }
            # Someone else took its task's name first, for themselves alone.
            $theirTask = "$name-$theirSid"
            $definition = (New-Object -ComObject Schedule.Service); $definition.Connect(); $definition = $definition.NewTask(0)
            $action = $definition.Actions.Create(0); $action.Path = 'cmd.exe'
            (Get-Root).RegisterTaskDefinition($theirTask, $definition, 2, 'SYSTEM', $null, 5, 'D:P(A;;FA;;;BA)') | Out-Null
            Check 'Setup doesn''t say it works with a task that isn''t theirs' ((Invoke-AsThem C:\Users\Public\Setup.exe "$silent /LOG=C:\Users\Public\theirs.log") -ne 0)
            Check 'nor does it run' (-not (Test-Answers))
            (Get-Root).DeleteTask($theirTask, 0)
            Check 'the task gone, Setup installs for them' ((Invoke-AsThem C:\Users\Public\Setup.exe "$silent /LOG=C:\Users\Public\theirs.log") -eq 0)
            Wait-Until 'it answers' 60 { Test-Answers }
            Connect-Couchdog
            $java = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object ExecutablePath -like "$their\*")
            Check 'it runs as them' ($java.Count -eq 2 -and -not ($java | Where-Object { (Invoke-CimMethod $_ -MethodName GetOwnerSid).Sid -ne $theirSid }))
            Assert-TheirsAlone "$their\$name" $theirSid
            Assert-TheirsAlone "$their\$name\pairings.json" $theirSid
            logoff (Get-Session)
            Wait-Until 'they are signed out' 120 { -not (Get-Session) }
            Wait-Until 'it has stopped' 5 { -not (Test-Answers) }
            Check 'by itself' ((Get-Content $theirLog -Tail 1) -match '\[starter\] Stopped')
            Get-Process mstsc -ErrorAction SilentlyContinue | Stop-Process
            Connect-Them
            Wait-Until 'it starts as they sign in again' 120 { Test-Answers }
            Check 'and still knows Couchdog' (Test-Paired)
            # Another person of the PC: installed, and told whose has the port, not shown that one's page.
            . "$PSScriptRoot\setup-window.ps1"
            Check 'Setup for a second person says it isn''t running' ((Install) -eq 1)
            Check 'though it is installed' (Test-Path $starter)
            $opening = Start-Process $starter 'open' -PassThru
            [void]$opening.Handle # or its exit code isn't kept
            Wait-Until 'the Start menu says whose has the port' 30 { $w = [SetupWindow]::Find('#32770'); $w -ne [IntPtr]::Zero -and [SetupWindow]::Says($w, $null) -match 'already running on this PC' }
            [SetupWindow]::Click([SetupWindow]::Button([SetupWindow]::Find('#32770'), 'OK'))
            $ended = $opening.WaitForExit(20000)
            Write-Host "ended: $ended, $($opening.ExitCode)"
            Check 'and opens nothing' ($ended -and $opening.ExitCode -eq 1)
            Invoke-Exe "$program\unins000.exe" ($silent + '/DATA') | Out-Null
            Wait-Until 'theirs goes' 60 { -not (Test-Path $program) }
            Check 'and the first person''s stays' (Test-Paired)
            Invoke-AsThem "$their\Programs\$name\unins000.exe" "$silent /DATA" | Out-Null
            Wait-Until 'it uninstalls' 60 { -not (Test-Path "$their\Programs\$name") -and -not (Test-Path "$their\$name") -and -not (Test-Answers) }
        }
        'pages' {
            . "$PSScriptRoot\setup-window.ps1"
            $words = Step-Through $Setup 'new' -Close
            Check 'its first page says who it is for, and who made it' ($script:pages[0] -match "from couchdog\.tv in Couchdog, you don't need this" -and $script:pages[0] -match "isn't made by the Internet Archive")
            Check 'and no page is about signing in to Windows' (-not ($script:pages -match 'netplwiz|automatically'))
            Check 'its last page says steps are left' ($words -match 'is running\. A few steps are left, in your browser\.')
            Start-Sleep 5
            $opened = { Get-CimInstance Win32_Process | Where-Object { ($_.Name -replace '\.exe$') -in $browsers -and $_.CommandLine -match 'localhost:8810' } }
            $browsers = 'msedge', 'chrome', 'firefox', 'iexplore'
            Check 'closed with its X, it opens nothing' (-not (& $opened))
            Step-Through $Setup 'new-again' -Finish | Out-Null
            Assert-RunsAsMe
            Wait-Until 'its button opens the page with the code' 60 $opened
            Get-Process $browsers -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
            Connect-Couchdog
            Check 'an update of one that is not connected does not say it is' ($script:pages[0] -match 'will be updated\.' -and $script:pages[0] -notmatch 'stays connected')
            $words = Step-Through $Setup 'update'
            Check 'and of one that is, that it stays so' ($script:pages[0] -match 'It stays connected to Couchdog')
            Check 'an update says only that' ($words -match 'is updated and running again' -and $words -notmatch 'steps are left')
            $words = Step-Through "$Tests\broken.exe" 'put-back'
            Check 'one that doesn''t start says the one before is back' ($words -match 'The one you had is running again')

            # Uninstalled by hand: what it asks, answered yes, and what it says at the end.
            $asked = 0
            Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' AutoAdminLogon '1'
            Start-Process "$program\unins000.exe"
            foreach ($question in 'sure', 'data too', "is uninstalled\. Your movies and shows weren't touched", 'still signs in to Windows automatically') {
                Wait-Until "it says: $question" 90 { $w = [SetupWindow]::Find('#32770'); $w -ne [IntPtr]::Zero -and [SetupWindow]::Says($w, $null) -match $question }
                $asks = [SetupWindow]::Find('#32770')
                Start-Sleep 1
                Save-Picture $asks "uninstall-$((++$asked))"
                Write-Host ([SetupWindow]::Says($asks, $null))
                if ($asked -le 2) { [SetupWindow]::Answer($asks, 6) } else { [SetupWindow]::Click([SetupWindow]::Button($asks, 'OK')) }
                Start-Sleep 1
            }
            Wait-Until 'both are gone' 90 { -not (Test-Path $program) -and -not (Test-Path $data) }
            foreach ($one in @{ name = 'port'; says = 'hello'; words = 'using its port, 8810' }, @{ name = 'another'; says = '{"app":"couchdog-archive","versionCode":1}'; words = 'Another Internet Archive connector is already running' }) {
                $job = Start-Other $one.says
                $words = Step-Through $Setup $one.name
                $job | Stop-Job -PassThru | Remove-Job -Force
                Check "its last page says what has its port ($($one.name))" ($words -match $one.words)
                Invoke-Exe "$program\unins000.exe" ($silent + '/DATA') | Out-Null
                Wait-Until 'it uninstalls' 60 { -not (Test-Path $program) }
            }
            $words = Step-Through "$Tests\broken.exe" 'not-started'
            Check 'a first one that doesn''t start says so' ($words -match "hasn't started yet")
            Uninstall '/DATA'
        }
        'released' {
            . "$PSScriptRoot\setup-window.ps1"
            . "$PSScriptRoot\tray.ps1"
            $released = "$env:TEMP\released.exe"
            Invoke-WebRequest https://github.com/couchdog-tv/couchdog-archive/releases/download/v0.1.19/Couchdog-Archive-Setup.exe -OutFile $released
            Check 'the released Setup is the one published' ((Get-FileHash $released).Hash -eq '49b5b5a0831e6933875870ed823e3c5be418f183c204dc7283fcc7a6ba9493ac')
            Check 'it installs' ((Install $released) -eq 0)
            Assert-RunsAsMe
            Check 'as 0.1.19' (Test-Answers 19)
            Connect-Couchdog
            $old = Get-Starter
            $itsHash = (Get-FileHash $starter).Hash
            Check 'its starter has no icon' ([Tray1]::Icon($old.Id) -eq [IntPtr]::Zero)

            Check 'a new one that doesn''t start says so' ((Install "$Tests\broken.exe") -eq 1)
            Wait-Until 'the released one answers again' 120 { Test-Answers 19 }
            Assert-RunsAsMe
            Assert-Whole
            Check 'with its own starter' ((Get-FileHash $starter).Hash -eq $itsHash)
            Check 'and still knows Couchdog' (Test-Paired)

            $old = Get-Starter
            Check 'this Setup runs over it while it runs' ((Install) -eq 0)
            Assert-RunsAsMe
            Assert-Whole
            Check 'as the version Setup says' ((Get-Item $Setup).VersionInfo.ProductVersion.Trim() -eq "0.1.$((Get-Health).versionCode)")
            Check 'the released one''s starter is gone' (@(Get-Starter).Count -eq 1 -and (Get-Starter).Id -ne $old.Id)
            Check 'it still knows Couchdog' (Test-Paired)
            Get-Tray "$name is running" | Out-Null
            Uninstall '/DATA'
        }
        'tray' {
            . "$PSScriptRoot\setup-window.ps1"
            . "$PSScriptRoot\tray.ps1"
            $stopped = "HKCU:\Software\$name-Stopped"
            Check 'Setup installs' ((Install) -eq 0)
            Assert-RunsAsMe
            $icon = Get-Tray "$name is running"
            Save-TrayMenu $icon 'tray-running'
            Push-TrayItem $icon "Stop $name"
            Wait-Until 'it stops' 60 { -not (Get-Java) }
            Check 'by itself, in time' ((Get-Content $log -Tail 1) -match '\[starter\] Stopped')
            Save-TrayMenu (Get-Tray "$name is stopped") 'tray-stopped'

            # Stopped stays stopped: its task, another starter, and what puts back the version from before.
            Start-ScheduledTask "$name-$sid"
            Start-Sleep 10
            Check 'its task leaves it stopped' (-not (Get-Java))
            Get-Starter | Stop-Process -Force
            Start-Sleep 2
            Start-ScheduledTask "$name-$sid"
            Get-Tray "$name is stopped" | Out-Null
            Check 'so does a starter in its place' (-not (Get-Java))
            Start-ScheduledTask "$name-Update-$sid"
            Wait-Until 'its update task runs' 20 { (Get-ScheduledTask "$name-Update-$sid").State -eq 'Running' }
            Wait-Until 'and ends' 120 { (Get-ScheduledTask "$name-Update-$sid").State -ne 'Running' }
            $icon = Get-Tray "$name is stopped"
            Check 'and leaves it stopped' (-not (Get-Java) -and (Test-Path $stopped))

            # A click on it opens it, which starts it.
            Invoke-Tray $icon
            Assert-RunsAsMe
            Check 'in the same starter' (@(Get-Starter).Count -eq 1)
            $before = Get-Java
            Push-TrayItem (Get-Tray "$name is running") "Restart $name"
            Wait-Until 'restarted' 120 { (Test-Answers) -and -not (Get-Java | Where-Object { $_.ProcessId -in $before.ProcessId }) }
            Push-TrayItem (Get-Tray "$name is running") "Stop $name"
            Wait-Until 'it stops again' 60 { -not (Get-Java) }
            Push-TrayItem (Get-Tray "$name is stopped") "Start $name"
            Wait-Until 'and starts again' 120 { Test-Answers }

            Push-TrayItem (Get-Tray "$name is running") "Stop $name"
            Get-Tray "$name is stopped" | Out-Null
            Check 'Setup runs over it, and starts it' ((Install) -eq 0)
            Assert-RunsAsMe
            Get-Tray "$name is running" | Out-Null

            # Something has its port: the menu says what.
            Check 'it stops' ((Invoke-Exe $starter 'stop') -eq 0)
            Wait-Until 'and its icon goes with it' 30 { -not (Get-Starter) }
            $job = Start-Other 'hello'
            Start-ScheduledTask "$name-$sid"
            Save-TrayMenu (Get-Tray "$name can't start" 180) 'tray-cant-start'
            $job | Stop-Job -PassThru | Remove-Job -Force
            Wait-Until 'and it runs once the port is free' 180 { Test-Answers }
            Push-TrayItem (Get-Tray "$name is running") "Stop $name"
            Get-Tray "$name is stopped" | Out-Null
            Uninstall '/DATA'
            Check 'nothing says it was stopped' (-not (Test-Path $stopped))
        }
    }
} catch {
    Write-Host $_ $_.ScriptStackTrace
    Write-Host '== What is installed'; Get-ChildItem -Recurse -Force $program -ErrorAction SilentlyContinue | Select-Object -First 20 | ForEach-Object { Write-Host $_.FullName }
    Get-Java | ForEach-Object { Write-Host "runs: $($_.ProcessId) $($_.CommandLine)" }
    foreach ($file in "$env:TEMP\uninstall.log", "$env:TEMP\setup.log", $log, "$program\logs\put-back.log", 'C:\Users\Public\theirs.log', "C:\Users\member\AppData\Local\$name\logs\couchdog internet archive.log") {
        if (Test-Path $file) { Write-Host "== $file"; Get-Content $file -Tail 80 | Where-Object { $_ -notmatch 'Pairing code|Left out|Dest filename|Time stamp of|Installing the file|Successfully|-- File entry|DLL' } | Write-Host }
    }
    throw
}
Write-Host "PASSED: $Scenario"
