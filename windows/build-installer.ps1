<#
.SYNOPSIS
  Builds the connector's Setup for Windows, build\windows\Couchdog-Archive-Setup.exe, from the built connector.

.DESCRIPTION
  From build\bundle (./gradlew bundleDir): stages what Setup installs, which is the runtime (the connector's own Java, the
  starter and its xml, relaunch.jar and the key bundles are checked with) and the connector it was built with, in app\;
  compiles the starter (starter\) with the C# compiler every Windows has, and archive.iss with Inno Setup 7.

    ./gradlew bundleDir; windows/build-installer.ps1

.PARAMETER Iscc
  Inno Setup's compiler, ISCC.exe. Defaults to one on PATH, then Inno Setup 7's usual folders.
#>
param(
    [string]$Bundle = (Join-Path $PSScriptRoot '..\build\bundle'),
    [string]$OutDir = (Join-Path $PSScriptRoot '..\build\windows'),
    [string]$Iscc
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version Latest

# Its Java: Eclipse Temurin's own build for Windows, as Eclipse signed it, of the kind the image and a Mac's package run on
# (a JRE of the same Java, with the same modules), so a release that runs there runs here. People who have the connector get
# a newer one only by opening Setup again. To have Couchdog tell them to (a security fix, or a release that needs it), raise
# LAUNCHER_RUNTIME (archive.xml) and minWindowsRuntime (build.gradle.kts) together: nobody else hears anything.
$java = 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jre_x64_windows_hotspot_21.0.13.1_2.zip'
$javaSha256 = 'e15ee1e54a5a3b38027a09cedfa87bc3348d7dd3ce50866dd3d9671d7fffc6c1'
# The launcher: relaunch's release, checked against its SHA256SUMS, which is kept here (launcher/relaunch.SHA256SUMS).
$relaunch = 'https://github.com/couchdog-tv/relaunch/releases/download/v1.0.0/relaunch.jar'
$relaunchSha256 = ((Get-Content (Join-Path $PSScriptRoot '..\launcher\relaunch.SHA256SUMS')) -match '  relaunch\.jar$' -split ' ')[0]

# Every path whole: ISCC reads a relative one from the .iss file's folder.
function Get-FullPath([string]$Path) { $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path) }
$Bundle = Get-FullPath $Bundle
$OutDir = Get-FullPath $OutDir
function Get-Pinned([string]$Url, [string]$Sha256, [string]$File) {
    if (-not (Test-Path $File) -or (Get-FileHash $File).Hash -ne $Sha256) { Invoke-WebRequest -UseBasicParsing $Url -OutFile $File }
    $hash = (Get-FileHash $File).Hash
    if ($hash -ne $Sha256) { throw "$Url isn't the one pinned here: its sha256 is $hash" }
}

if (-not (Test-Path "$Bundle\bundle.info") -or -not (Test-Path "$Bundle\run.args")) { throw "No built connector in $Bundle (./gradlew bundleDir)" }
$info = @{}
foreach ($line in Get-Content "$Bundle\bundle.info") { $key, $value = $line -split '=', 2; $info[$key] = $value }
$runtime = ([xml](Get-Content -Raw (Join-Path $PSScriptRoot 'archive.xml'))).starter.env | Where-Object name -eq 'LAUNCHER_RUNTIME' | ForEach-Object value
if ([int]$info['minWindowsRuntime'] -gt [int]$runtime) { throw "The connector needs Windows runtime $($info['minWindowsRuntime']), and archive.xml's is $runtime" }
if (-not $Iscc) {
    $found = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $Iscc = if ($found) { $found.Source } else {
        @("$env:LOCALAPPDATA\Programs\Inno Setup 7\ISCC.exe", "$env:ProgramFiles\Inno Setup 7\ISCC.exe") | Where-Object { Test-Path $_ } | Select-Object -First 1
    }
    if (-not $Iscc) { throw 'No Inno Setup 7 (ISCC.exe): pass -Iscc' }
}

$stage = Join-Path $OutDir 'stage'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force $stage | Out-Null
Get-Pinned $java $javaSha256 "$OutDir\jre.zip"
Get-Pinned $relaunch $relaunchSha256 "$OutDir\relaunch.jar"

Copy-Item -Recurse $Bundle "$stage\app"
Expand-Archive "$OutDir\jre.zip" "$stage\java"
Move-Item (Get-ChildItem "$stage\java").FullName "$stage\runtime"
Remove-Item "$stage\java"
$launcher = Join-Path $PSScriptRoot '..\launcher'
Copy-Item "$OutDir\relaunch.jar", "$launcher\relaunch.LICENSE", "$launcher\update-key.pem", "$PSScriptRoot\put-back.ps1", "$PSScriptRoot\pictures\couchdog.ico" $stage
Copy-Item "$PSScriptRoot\archive.xml" "$stage\Couchdog Internet Archive.xml"
& "$PSScriptRoot\build-starter.ps1" -Name 'Couchdog Internet Archive' -Icon "$PSScriptRoot\pictures\couchdog.ico" -Out "$stage\Couchdog Internet Archive.exe"

& $Iscc /Q "/DVersion=$($info['version'])" "/DStage=$stage" "/O$OutDir" "$PSScriptRoot\archive.iss"
if ($LASTEXITCODE) { throw "Setup wasn't built ($LASTEXITCODE)" }
$setup = Get-Item "$OutDir\Couchdog-Archive-Setup.exe"
Write-Host ('{0} {1} ({2:N0} MB)' -f $setup, $info['version'], ($setup.Length / 1MB))
