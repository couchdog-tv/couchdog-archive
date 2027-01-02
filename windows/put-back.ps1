# Puts back the program a Setup replaced (archive.iss), from before\ in the install folder, and starts it: when the new one
# doesn't answer, when Setup fails part way, and when it was cut off (a power cut), which the starter sees by the file
# "installing" and runs this for, as a task of the person's. All of it is theirs: it needs no administrator. Safe to cut off
# and run again: each thing goes back whole. One they stopped from its icon stays stopped. Its log: logs\put-back.log in the install folder.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$name = 'Couchdog Internet Archive'
$starter = Join-Path $PSScriptRoot "$name.exe"
$before = Join-Path $PSScriptRoot 'before'
$installing = Join-Path $PSScriptRoot 'installing'
$logs = Join-Path $PSScriptRoot 'logs'
New-Item -ItemType Directory -Force $logs | Out-Null
function Say([string]$Text) { Add-Content -LiteralPath (Join-Path $logs 'put-back.log') -Value "$(Get-Date -Format s) $Text" }

# Something may still hold a file for a moment (an antivirus reading it).
function Again([scriptblock]$Do) {
    for ($try = 1; ; $try++) {
        try { & $Do; return } catch { if ($try -eq 20) { throw }; Start-Sleep -Milliseconds 500 }
    }
}

$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$lock = New-Object Threading.Mutex $false, "Global\$name-$sid"
$held = $false
try {
    # Stopped, and kept from starting meanwhile: its task may have started it again just then.
    for ($try = 1; -not $held; $try++) {
        if ($try -gt 3) { throw "The connector doesn't stop." }
        Start-Process $starter -ArgumentList 'stop' -Wait
        try { $held = $lock.WaitOne(2000) } catch [Threading.AbandonedMutexException] { $held = $true }
    }
    if (Test-Path -LiteralPath $before) {
        # A copy that was cut off as it was made (.part): what it's of is still in its place.
        foreach ($one in Get-ChildItem -LiteralPath $before -Force | Where-Object { $_.Name -notlike '*.part' }) {
            $place = Join-Path $PSScriptRoot $one.Name
            Again { if (Test-Path -LiteralPath $place) { Remove-Item -LiteralPath $place -Recurse -Force } }
            Again { Move-Item -LiteralPath $one.FullName -Destination $place }
        }
        Again { Remove-Item -LiteralPath $before -Recurse -Force }
        Say 'The version from before is back in its place.'
    }
    if (Test-Path -LiteralPath $installing) { Remove-Item -LiteralPath $installing -Force }
} catch {
    Say "Couldn't put back the version from before: $($_.Exception.Message)"
    exit 1
} finally {
    if ($held) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
# Its task alone brings back its icon, and leaves it stopped; the starter's own start would start it.
if (Test-Path 'HKCU:\Software\Couchdog Internet Archive-Stopped') { Start-ScheduledTask "$name-$sid" }
else { Start-Process $starter -ArgumentList 'start' -Wait }
