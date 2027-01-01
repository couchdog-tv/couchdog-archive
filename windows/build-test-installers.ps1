<#
.SYNOPSIS
  Builds the two Setups install-test.ps1 needs beside the real one, from what build-installer.ps1 staged, hardly
  compressed: whole.exe, the same but for the key it checks updates with, which is the test's own (private.pem, made here),
  and broken.exe, whose connector never starts. Never published.
#>
param(
    [Parameter(Mandatory = $true)][string]$Stage,
    [Parameter(Mandatory = $true)][string]$OutDir,
    [Parameter(Mandatory = $true)][string]$Iscc
)
$ErrorActionPreference = 'Stop'
$Stage = (Resolve-Path -LiteralPath $Stage).Path
$OutDir = (New-Item -ItemType Directory -Force $OutDir).FullName
function Build([string]$Name, [string]$Version) {
    & $Iscc /Q "/DVersion=$Version" /DCompression=zip/1 "/DStage=$Stage" "/O$OutDir" "/F$Name" "$PSScriptRoot\archive.iss"
    if ($LASTEXITCODE) { throw "$Name.exe wasn't built ($LASTEXITCODE)" }
}
$version = ((Get-Content "$Stage\app\bundle.info") -match '^version=')[0] -replace '^version=', ''
$rsa = [Security.Cryptography.RSA]::Create(3072)
[IO.File]::WriteAllText("$Stage\update-key.pem", $rsa.ExportSubjectPublicKeyInfoPem() + "`n")
[IO.File]::WriteAllText("$OutDir\private.pem", $rsa.ExportPkcs8PrivateKeyPem())
Build 'whole' $version
Set-Content "$Stage\app\run.args" 'no.such.Class'
Set-Content "$Stage\app\the-new-one" ''
$xml = "$Stage\Couchdog Internet Archive.xml"
(Get-Content -Raw $xml) -replace '<startwithin>180<', '<startwithin>25<' | Set-Content $xml
Build 'broken' "$version.9"
