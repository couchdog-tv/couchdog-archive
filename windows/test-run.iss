; Checks run.iss (Setup's way of running a command) as Setup runs it: built and run by test-run.ps1 with /SILENT, it
; shows its wizard's progress page, runs the checks where archive.iss starts the connector (ssPostInstall), writes what
; it found to /RESULT=<file>, one "name: ok" or "name: FAILED ..." line per check, and ends.

[Setup]
AppName=Couchdog Run check
AppVersion=1
CreateAppDir=no
Uninstallable=no
PrivilegesRequired=lowest
; As archive.iss: run.iss's records are 64-bit Windows'.
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
OutputBaseFilename=test-run
; Named as the installer is: Defender took an anonymous one for Trojan:Win32/Cloxer.
AppPublisher=Couchdog
VersionInfoDescription=Couchdog Setup check
VersionInfoProductName=Couchdog
VersionInfoCompany=Couchdog
SetupIconFile=pictures\couchdog.ico

[Code]
#include "run.iss"

var
  Results: TArrayOfString;

procedure Check(const Name: String; Ok: Boolean; const Said: String);
var
  N: Integer;
begin
  N := GetArrayLength(Results);
  SetArrayLength(Results, N + 1);
  if Ok then
    Results[N] := Name + ': ok'
  else
    Results[N] := Name + ': FAILED ' + Said;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  Cmd, Folder: String;
  Code, I: Integer;
  Folders: array of String;
begin
  if CurStep <> ssPostInstall then
    Exit;
  Cmd := ExpandConstant('{cmd}');
  Code := Run(Cmd, '/c exit 3');
  Check('exit code', Code = 3, 'got ' + IntToStr(Code));
  Code := Run(Cmd, '/c exit 0');
  Check('exit code 0', Code = 0, 'got ' + IntToStr(Code));
  Code := Run(ExpandConstant('{sys}\no-such-program.exe'), '');
  Check('not started', Code = -1, 'got ' + IntToStr(Code));
  // Folders named as an account's profile can be (Setup's {tmp} is in it): given to icacls by that very name, % kept
  // rather than PATH's value put in its place, letters outside the ANSI code page kept, & and brackets inside quotes
  // (icacls answers 2 for a folder that isn't there).
  SetArrayLength(Folders, 4);
  Folders[0] := 'a%PATH%b';
  Folders[1] := 'Jos' + #$E9;
  Folders[2] := #$732B;
  Folders[3] := 'Tom & Jerry (Admin)';
  for I := 0 to GetArrayLength(Folders) - 1 do
  begin
    Folder := ExpandConstant('{tmp}\') + Folders[I];
    ForceDirectories(Folder);
    Code := Run(ExpandConstant('{sys}\icacls.exe'), '"' + Folder + '"');
    Check('folder ' + IntToStr(I + 1) + ' given to icacls', Code = 0, 'exit ' + IntToStr(Code));
  end;
  // The wizard stays enabled and answering while Setup waits on a command: Inno's own wait disables it, so it couldn't
  // be moved while the connector started (test-answers.ps1: 1 a window disabled, 3 one not answering, 2 none shown).
  Code := Run(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
    '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + ExpandConstant('{param:answers}') + '" -SetupPid ' +
    IntToStr(GetCurrentProcessId));
  Check('wizard enabled while waiting', Code = 0, 'exit ' + IntToStr(Code));
  SaveStringsToFile(ExpandConstant('{param:result}'), Results, False);
end;
