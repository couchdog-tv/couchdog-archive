# Checks the starter's own parts (starter\) without installing anything: that whatever happens to its log, what the program
# prints is read, and who listens on a port; and that building it twice gives the same file. Run by check.yml and the release's workflow.
#
# Listening on every address has Windows Firewall ask whoever is at the PC for permission. So that's only for a runner
# (-EveryAddress), which must do it; anywhere else it's left out, and said so.
param([switch]$EveryAddress)
$ErrorActionPreference = 'Stop'
$runner = $env:GITHUB_ACTIONS -eq 'true'
if ($EveryAddress -ne $runner) { throw 'A runner passes -EveryAddress, and nothing else does: on a PC, Windows Firewall would ask whoever is at it' }
$dir = Join-Path ([IO.Path]::GetTempPath()) ('starter-test-' + [guid]::NewGuid())
New-Item -ItemType Directory "$dir\1", "$dir\2" | Out-Null
try {
    $sources = Get-ChildItem (Join-Path $PSScriptRoot 'starter') -Recurse -Filter *.cs | Where-Object Name -ne 'Program.cs' | ForEach-Object FullName
    & "$env:SystemRoot\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:exe /platform:x64 /codepage:65001 "/out:$dir\test.exe" `
        /r:Microsoft.CSharp.dll /r:System.Core.dll /r:System.Xml.Linq.dll (Join-Path $PSScriptRoot 'starter-test.cs') $sources
    if ($LASTEXITCODE) { throw "The checks didn't compile" }
    & "$dir\test.exe" $dir $(if ($EveryAddress) { 'every-address' })
    if ($LASTEXITCODE) { throw "$LASTEXITCODE of the starter's checks failed" }
    if (-not $EveryAddress) { Write-Host 'SKIPPED: programs on every address. A runner checks them.' }
    foreach ($i in 1, 2) {
        & (Join-Path $PSScriptRoot 'build-starter.ps1') -Name Example -Icon (Join-Path $PSScriptRoot 'pictures\archive.ico') -Out "$dir\$i\Example.exe"
        Start-Sleep 2 # the compiler writes the second down
    }
    if ((Get-FileHash "$dir\1\Example.exe").Hash -ne (Get-FileHash "$dir\2\Example.exe").Hash) { throw 'Built twice, the starter is two different files' }
    Write-Host 'ok: the same source gives the same file'
} finally {
    Remove-Item -Recurse -Force $dir
}
