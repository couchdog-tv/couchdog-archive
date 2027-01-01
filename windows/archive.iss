; Setup for the Internet Archive connector on Windows: the connector in the profile of whoever runs it, as them, from when
; they sign in, on a Java of its own. Built by build-installer.ps1, which stages what goes in (the Java, the starter, the
; launcher and its key, and the connector, in app\) and passes Version and Stage. What it installs is the runtime: the
; starter runs the launcher, which runs the connector in app\ or a newer one it updated itself to, so Setup is opened again
; only for a release that needs a newer runtime (archive.xml).
;
; What it does, in order:
;   1. Where the connector was set up by hand, as the README once said (a scheduled task of SYSTEM's, its data in
;      C:\ProgramData\couchdog-archive), it says what to do first, as only an administrator may: then it takes that
;      one's pairing and data along.
;   2. Stops the connector if it's there (an update), puts that one aside (before\), and puts the program in
;      %LOCALAPPDATA%\Programs\Couchdog Internet Archive.
;   3. Registers the person's own task, which starts it as they sign in, starts it, and waits until it answers. A new one
;      that doesn't goes, and the one from before is back (put-back.ps1).
;   4. Says how to have Windows sign them in automatically, and what that means. It never turns it on.
;   5. Says how to pair it, and opens its page, which shows the code.
; Nothing needs an administrator: only this PC reaches it. Uninstalling keeps its data, %LOCALAPPDATA%\Couchdog Internet
; Archive, unless they choose otherwise (silently: /DATA deletes it).
;
; Silently: /VERYSILENT /SUPPRESSMSGBOXES /NORESTART. It ends with 0 only once the connector it installed answers.

#ifndef Version
  #error Pass the version: ISCC /DVersion=0.1.50 /DStage=<staged folder> archive.iss
#endif
#ifndef Stage
  #error Pass the staged folder: ISCC /DVersion=0.1.50 /DStage=<staged folder> archive.iss
#endif

; A test's Setup, made in seconds.
#ifndef Compression
  #define Compression "lzma2/max"
#endif

#define Name "Couchdog Internet Archive"

[Setup]
; Never change: Windows knows an installed connector by it, so a new version updates it rather than installing beside it.
AppId={{A4E1E7E3-A923-4A1F-9880-D6506DB3484C}
AppName={#Name}
AppVersion={#Version}
AppVerName={#Name} {#Version}
AppPublisher=Couchdog
AppPublisherURL=https://github.com/couchdog-tv/couchdog-archive
AppSupportURL=https://github.com/couchdog-tv/couchdog-archive/issues
VersionInfoVersion={#Version}
VersionInfoDescription={#Name} Setup
VersionInfoProductName={#Name}
VersionInfoProductVersion={#Version}
VersionInfoCompany=Couchdog
DefaultDirName={userpf}\{#Name}
DisableProgramGroupPage=yes
DisableDirPage=yes
PrivilegesRequired=lowest
UsePreviousAppDir=no
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
; Windows 10 1809 and Windows Server 2019, or later.
MinVersion=10.0.17763
SetupIconFile=pictures\couchdog.ico
WizardImageFile=pictures\wizard-100.png,pictures\wizard-125.png,pictures\wizard-150.png,pictures\wizard-200.png
WizardSmallImageFile=pictures\wizard-small-100.png,pictures\wizard-small-125.png,pictures\wizard-small-150.png,pictures\wizard-small-200.png
UninstallDisplayIcon={app}\couchdog.ico
UninstallDisplayName={#Name}
WizardStyle=modern
Compression={#Compression}
SolidCompression=yes
; The connector is stopped by PrepareToInstall below, not by Restart Manager.
CloseApplications=no
; The same name in every release, so one address is always the newest's.
OutputBaseFilename=Couchdog-Archive-Setup

[Messages]
; The one page before installing: SayWhatItWillDo says what Setup will do.
ReadyLabel1=Setup is ready to install the Internet Archive connector on this PC.

[Dirs]
; Made before Inno does (PutAside), so it's told to take it away again.
Name: "{app}"; Flags: uninsalwaysuninstall

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{autoprograms}\{#Name}"; Filename: "{app}\{#Name}.exe"; Parameters: "open"
Name: "{autoprograms}\Restart {#Name}"; Filename: "{app}\{#Name}.exe"; Parameters: "restart"

[UninstallDelete]
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"
Type: filesandordirs; Name: "{app}\before"
Type: filesandordirs; Name: "{app}\logs"
Type: files; Name: "{app}\installing"
; The versions it updated itself to, and its logs: none of it is anyone's.
Type: filesandordirs; Name: "{localappdata}\{#Name}\launcher"
Type: filesandordirs; Name: "{localappdata}\{#Name}\logs"

[Run]
Filename: "{app}\{#Name}.exe"; Parameters: "open"; Description: "Show the code"; Flags: postinstall nowait skipifsilent; Check: ToPair

[Code]
{ Run: every command Setup waits for, with its wizard still movable meanwhile (never Exec's ewWaitUntilTerminated). }
#include "run.iss"

const
  AppName = '{#Name}';
  UninstallKey = 'SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{A4E1E7E3-A923-4A1F-9880-D6506DB3484C}_is1';
  WinlogonKey = 'SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon';
  { The scheduled task of one set up by hand, as the README once said to name it. }
  HandTask = 'Couchdog Internet Archive';
  EM_SETSEL = $B1;
  WM_COPY = $301;

var
  { Installed for them already, so this is an update; and the version Windows has for it. }
  Update: Boolean;
  VersionBefore: String;
  { Stopped by this Setup for an update, and so started again however Setup ends. }
  Stopped: Boolean;
  { The one from before is in before\, to put back unless the new one answers. }
  Aside: Boolean;
  Installed: Boolean;
  Started: Boolean;
  { The new one didn't answer: whether the one from before does again. }
  PutBackOld: Boolean;
  { 1: another program has its port. 2: another of this connector has. }
  PortTaken: Integer;
  Port: String;
  { The pairing and data of one set up by hand were taken along. }
  Took: Boolean;
  { They've said to go on without the pairing of one set up by hand, which they can't read. }
  LeaveOld: Boolean;
  HandPage: TWizardPage;
  HandCommand: TNewMemo;
  SignInPage: TOutputMsgWizardPage;
  { The starter's own lock, held while files are put in place: its task's five-minute look does nothing meanwhile, and
    Windows lets go of it however Setup ends. }
  StarterLock: Int64;
  DeleteData: Boolean;

function OpenProcessToken(Process: Int64; Access: Cardinal; var Token: Int64): Boolean;
  external 'OpenProcessToken@advapi32.dll stdcall';
function GetTokenInformation(Token: Int64; What: Integer; var Value: Cardinal; Length: Cardinal; var Returned: Cardinal): Boolean;
  external 'GetTokenInformation@advapi32.dll stdcall';
function OpenMutex(Attributes: Int64; Owned: Boolean; Name: String): Int64;
  external 'CreateMutexW@kernel32.dll stdcall';
function ReleaseMutex(Mutex: Int64): Boolean;
  external 'ReleaseMutex@kernel32.dll stdcall';

function Starter(const Params: String): Integer;
begin
  Result := Run(ExpandConstant('{app}\') + AppName + '.exe', Params);
end;

function DataDir: String;
begin
  Result := ExpandConstant('{localappdata}\') + AppName;
end;

{ Where one set up by hand keeps its data. }
function HandData: String;
begin
  Result := ExpandConstant('{commonappdata}\couchdog-archive');
end;

{ Their SID, as the starter's lock is named by it. }
function GetSidOfMe: String;
var
  Output: TExecOutput;
  Code, At: Integer;
begin
  Result := '';
  if ExecAndCaptureOutput(ExpandConstant('{sys}\whoami.exe'), '/user /fo csv /nh', '', SW_HIDE, ewWaitUntilTerminated, Code, Output) then
  begin
    Result := Trim(StringJoin('', Output.StdOut));
    At := Pos('"S-1-', Result);
    Result := Copy(Result, At + 1, Length(Result) - At - 1);
  end;
end;

{ Run with "Run as administrator", or from an administrator's window: it would install for whoever said yes, who may not
  be who's signed in, and run there as an administrator. Not so where Windows asks nothing (UAC off): that's just them. }
function Elevated: Boolean;
var
  Token: Int64;
  Kind, Returned: Cardinal;
begin
  Result := False;
  if OpenProcessToken(-1, 8, Token) then
  begin
    { TokenElevationType: 2, the whole half of an administrator's two. }
    Result := GetTokenInformation(Token, 18, Kind, 4, Returned) and (Kind = 2);
    CloseHandle(Token);
  end;
end;

function InitializeSetup: Boolean;
begin
  Result := True;
  Update := FileExists(ExpandConstant('{userpf}\') + AppName + '\' + AppName + '.exe');
  if Elevated then
  begin
    SuppressibleMsgBox('Open Setup without "Run as administrator". The connector installs for the person who opens it.', mbError, MB_OK, IDOK);
    Result := False;
  end;
end;

{ One set up by hand -------------------------------------------------------------------------------------------------- }

{ Whether its task is there. Windows may not let them see an administrator's task, which isn't the same as there being
  none: only "can't find it", in Windows' own words, is that. }
function HasHandTask: Boolean;
var
  Scheduler, Folder, Task: Variant;
begin
  try
    Scheduler := CreateOleObject('Schedule.Service');
    Scheduler.Connect;
    Folder := Scheduler.GetFolder('\');
    Task := Folder.GetTask(HandTask);
    Result := True;
  except
    Log('Its task by hand: ' + GetExceptionMessage);
    Result := Pos(SysErrorMessage(2), GetExceptionMessage) = 0;
  end;
end;

function IsPaired(const Folder: String): Boolean;
var
  Pairings: AnsiString;
begin
  Result := LoadStringFromFile(Folder + '\pairings.json', Pairings) and (Pos('"token"', String(Pairings)) > 0);
end;

{ It has pairings that only an administrator may read, and they have none of their own. }
function HandPairingsLocked: Boolean;
var
  Pairings: AnsiString;
begin
  Result := not LeaveOld and not FileExists(DataDir + '\pairings.json') and FileExists(HandData + '\pairings.json')
    and not LoadStringFromFile(HandData + '\pairings.json', Pairings);
end;

function SetUpByHand: Boolean;
begin
  Result := not Update and DirExists(HandData) and (HasHandTask or HandPairingsLocked);
end;

{ What only an administrator may do: stop it, take its task away, and let this person read its data. Its pairings name
  only Windows' own account, so even an administrator has to own them first. }
function CommandForHand: String;
begin
  Result := 'Stop-ScheduledTask ''' + HandTask + '''; Unregister-ScheduledTask ''' + HandTask + ''' -Confirm:$false; ' +
    'takeown /A /F ''' + HandData + '\pairings.json''; icacls ''' + HandData + ''' /grant ''*' + GetSidOfMe + ':(OI)(CI)F'' /T';
end;

procedure CopyCommand(Sender: TObject);
begin
  SendMessage(HandCommand.Handle, EM_SETSEL, 0, -1);
  SendMessage(HandCommand.Handle, WM_COPY, 0, 0);
end;

procedure MakeHandPage;
var
  Steps: TNewStaticText;
  CopyButton: TNewButton;
begin
  HandPage := CreateCustomPage(wpWelcome, 'Remove the one you set up by hand',
    'The Internet Archive connector already runs on this PC, as a scheduled task.');
  Steps := TNewStaticText.Create(HandPage);
  Steps.Parent := HandPage.Surface;
  Steps.Width := HandPage.SurfaceWidth;
  Steps.AutoSize := False;
  Steps.WordWrap := True;
  Steps.Caption := 'Setup replaces it, and keeps its connection to Couchdog.' + #13#10#13#10 +
    '1. Right-click Start. Choose Terminal (Admin) or Windows PowerShell (Admin).' + #13#10 +
    '2. Click Copy, then paste the command in that window and press Enter.' + #13#10 +
    '3. Click Next here.';
  Steps.AdjustHeight;
  HandCommand := TNewMemo.Create(HandPage);
  HandCommand.Parent := HandPage.Surface;
  HandCommand.Top := Steps.Top + Steps.Height + ScaleY(12);
  HandCommand.Width := HandPage.SurfaceWidth;
  HandCommand.Height := ScaleY(76);
  HandCommand.ReadOnly := True;
  HandCommand.Text := CommandForHand;
  CopyButton := TNewButton.Create(HandPage);
  CopyButton.Parent := HandPage.Surface;
  CopyButton.Top := HandCommand.Top + HandCommand.Height + ScaleY(8);
  CopyButton.Width := ScaleX(90);
  CopyButton.Height := WizardForm.NextButton.Height;
  CopyButton.Caption := 'Copy';
  CopyButton.OnClick := @CopyCommand;
end;

{ The port it listened on, as its log says, where Couchdog knows it: one paired long ago is on 8789. }
function HandPort: String;
var
  Lines: TArrayOfString;
  I, At: Integer;
begin
  Result := '8810';
  if LoadStringsFromFile(HandData + '\connector.log', Lines) then
    for I := 0 to GetArrayLength(Lines) - 1 do
    begin
      At := Pos(' at http://127.0.0.1:', Lines[I]);
      if At > 0 then
      begin
        Result := Copy(Lines[I], At + 21, 5);
        Result := IntToStr(StrToIntDef(Trim(Result), StrToIntDef(Trim(Copy(Result, 1, 4)), 8810)));
      end;
    end;
end;

{ Takes its data along, once: its pairing last, as having that is what says the rest is here. False when it can't be copied. }
function TakeHandData: Boolean;
begin
  Result := True;
  if Update or FileExists(DataDir + '\pairings.json') or FileExists(HandData + '\taken.txt') or not IsPaired(HandData) then
    Exit;
  ForceDirectories(DataDir);
  { robocopy: 8 and over is a failure. }
  Result := Run(ExpandConstant('{sys}\robocopy.exe'), '"' + HandData + '" "' + DataDir + '" /E /XJ /R:3 /W:1 /XF pairings.json pairings.json.writing connector.log') < 8;
  if Result then
    Result := SaveStringToFile(DataDir + '\connector.env', 'PORT=' + HandPort + #13#10, False)
      and CopyFile(HandData + '\pairings.json', DataDir + '\pairings.json', False);
  Took := Result;
end;

{ The pages ------------------------------------------------------------------------------------------------------------ }

procedure InitializeWizard;
var
  Steps: String;
  HelloOnly: Cardinal;
  N: Integer;
begin
  { The files' names aren't shown as they're copied: they mean nothing to whoever is installing. The bar shows it's moving. }
  WizardForm.FilenameLabel.Visible := False;
  MakeHandPage;

  N := 1;
  { Windows leaves netplwiz's box out while it takes only Windows Hello for Microsoft accounts. }
  if RegQueryDWordValue(HKLM, 'SOFTWARE\Microsoft\Windows NT\CurrentVersion\PasswordLess\Device', 'DevicePasswordLessBuildVersion', HelloOnly) and (HelloOnly = 2) then
  begin
    Steps := '1. Open Settings > Accounts > Sign-in options. Turn off "For improved security, only allow Windows Hello sign-in for Microsoft accounts on this device".' + #13#10;
    N := 2;
  end;
  Steps := Steps + IntToStr(N) + '. Press Windows+R, type netplwiz, then press Enter.' + #13#10 +
    IntToStr(N + 1) + '. Choose your name. Clear "Users must enter a user name and password to use this computer", then click Apply.' + #13#10 +
    IntToStr(N + 2) + '. Type your password, not your PIN, then click OK.';
  SignInPage := CreateOutputMsgPage(wpInstalling, 'Sign in automatically',
    'The connector starts when you sign in to this PC.',
    'After a restart or a power cut, the connector is off until you sign in. Windows can sign you in automatically.' + #13#10#13#10 +
    'Anyone who can get to this PC can then use it without a password.' + #13#10#13#10 +
    'To turn it on:' + #13#10 + Steps + #13#10#13#10 +
    'If you don''t see that box, sign in after each restart.');
end;

{ Whether Windows signs them in automatically already. }
function SignsInAutomatically: Boolean;
var
  On, Name: String;
begin
  Result := RegQueryStringValue(HKLM, WinlogonKey, 'AutoAdminLogon', On) and (On = '1')
    and RegQueryStringValue(HKLM, WinlogonKey, 'DefaultUserName', Name)
    and (CompareText(Name, GetUserNameString) = 0);
end;

{ Running, and no Couchdog is paired with it yet: there's a code to enter. }
function ToPair: Boolean;
begin
  Result := Started and not IsPaired(DataDir);
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := False;
  if PageID = HandPage.ID then
    Result := not SetUpByHand
  else if PageID = SignInPage.ID then
    Result := not Started or Update or SignsInAutomatically;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if CurPageID <> HandPage.ID then
    Exit;
  if HasHandTask then
  begin
    SuppressibleMsgBox('The one you set up by hand is still there. Run the command in a window opened as administrator, then click Next.', mbError, MB_OK, IDOK);
    Result := False;
  end
  else if HandPairingsLocked then
  begin
    { Its task is gone already; its connection to Couchdog is theirs to leave. }
    LeaveOld := SuppressibleMsgBox('Setup can''t read the old connector''s connection to Couchdog. To keep it, choose No and run the command.' + #13#10#13#10 +
      'Install without it? You''ll connect to Couchdog again.', mbConfirmation, MB_YESNO or MB_DEFBUTTON2, IDNO) = IDYES;
    Result := LeaveOld;
  end;
end;

{ The one before ------------------------------------------------------------------------------------------------------- }

function RenameSoon(const Was, Name: String): Boolean;
var
  Tries: Integer;
begin
  { Something may hold a file of it for a moment (an antivirus reading it). }
  for Tries := 1 to 20 do
  begin
    Result := RenameFile(Was, Name);
    if Result then
      Exit;
    Sleep(500);
  end;
end;

{ Puts the program that's there in before\: its folders moved, its files copied, as the starter and put-back.ps1 stay to be
  run if this is cut off. From the first step "installing" says it isn't whole (Runner.cs). }
function PutAside: Boolean;
var
  Found: TFindRec;
  App, Before, Lower: String;
begin
  Result := True;
  App := ExpandConstant('{app}');
  Before := App + '\before';
  ForceDirectories(App);
  SaveStringToFile(App + '\installing', '', False);
  if not Update then
    Exit;
  Aside := True;
  ForceDirectories(Before);
  if FindFirst(App + '\*', Found) then
  try
    repeat
      Lower := Lowercase(Found.Name);
      if (Lower = '.') or (Lower = '..') or (Lower = 'before') or (Lower = 'logs') or (Lower = 'installing') or (Pos('unins', Lower) = 1) then
        Continue;
      if Found.Attributes and FILE_ATTRIBUTE_DIRECTORY <> 0 then
        Result := RenameSoon(App + '\' + Found.Name, Before + '\' + Found.Name)
      else
        Result := CopyFile(App + '\' + Found.Name, Before + '\' + Found.Name + '.part', False)
          and RenameSoon(Before + '\' + Found.Name + '.part', Before + '\' + Found.Name);
    until not Result or not FindNext(Found);
  finally
    FindClose(Found);
  end;
end;

procedure LetItRun;
begin
  if StarterLock <> 0 then
  begin
    ReleaseMutex(StarterLock);
    CloseHandle(StarterLock);
    StarterLock := 0;
  end;
end;

{ Puts the one from before back, and starts it. }
function PutBack: Boolean;
begin
  LetItRun;
  Result := Run(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
    '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + ExpandConstant('{app}\put-back.ps1') + '"') = 0;
  if Result then
    Aside := False;
end;

{ An update stops the connector first, so its files can be replaced; one that won't stop stops the update before anything
  changes. Then it's kept from starting until they're in place. }
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Tries: Integer;
  Held: Boolean;
begin
  Result := '';
  if SetUpByHand then
  begin
    { Only silently: the page before has seen to it. }
    Result := 'The connector you set up by hand is still there. Open Setup to see how to replace it.';
    Exit;
  end;
  { Left by a Setup that was cut off: the new one may be half there, or never have answered. }
  if Update and DirExists(ExpandConstant('{app}\before')) then
  begin
    if FileExists(ExpandConstant('{app}\installing')) or (Starter('wait "' + ExpandConstant('{tmp}\address.txt') + '"') <> 0) then
      PutBack
    else
      DelTree(ExpandConstant('{app}\before'), True, True, True);
  end;
  StarterLock := OpenMutex(0, False, 'Global\' + AppName + '-' + GetSidOfMe);
  Held := False;
  for Tries := 1 to 3 do
  begin
    if Update then
    begin
      Stopped := True;
      Starter('stop');
    end;
    { Its task may have started it again just then. Left behind by one that was ended (128), it's free. }
    case WaitForSingleObject(StarterLock, 2000) of
      0, 128: Held := True;
    end;
    if Held then
      Break;
  end;
  if not Held then
    Result := 'Couldn''t stop the connector to update it. Restart this PC, then try again.'
  else if not TakeHandData then
    Result := 'Couldn''t copy the old connector''s data from ' + HandData + '. Check that this PC has enough free space, then try again.'
  else if not PutAside then
    Result := 'Couldn''t replace the connector''s files. Restart this PC, then try again.';
end;

procedure StartIt;
var
  AddressFile: String;
  Lines: TArrayOfString;
begin
  { Starting can take a while: the bar moves meanwhile, and Run keeps the wizard movable, so it doesn't look stuck. }
  WizardForm.StatusLabel.Caption := 'Starting the connector. This can take a minute...';
  AddressFile := ExpandConstant('{tmp}\address.txt');
  PortTaken := Starter('port "' + AddressFile + '"');
  if LoadStringsFromFile(AddressFile, Lines) and (GetArrayLength(Lines) > 0) then
    Port := Trim(Lines[0]);
  { Where it's taken, its task tries again by itself. }
  if (PortTaken <> 0) or (Starter('start') <> 0) then
    Exit;
  Started := Starter('wait "' + AddressFile + '"') = 0;
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssInstall then
    RegQueryStringValue(HKCU, UninstallKey, 'DisplayVersion', VersionBefore);
  if CurStep <> ssPostInstall then
    Exit;
  Installed := True;
  { Its port is always said: without one, a connector that's paired listens where its earliest versions did (Config.kt). }
  if not FileExists(DataDir + '\connector.env') then
  begin
    ForceDirectories(DataDir);
    SaveStringToFile(DataDir + '\connector.env', 'PORT=8810' + #13#10, False);
  end;
  Starter('register');
  DeleteFile(ExpandConstant('{app}\installing'));
  LetItRun;
  WizardForm.ProgressGauge.Style := npbstMarquee;
  StartIt;
  if Aside and not Started and (PortTaken = 0) then
  begin
    WizardForm.StatusLabel.Caption := 'Couldn''t start the new version. Putting back the one you had...';
    if PutBack then
    begin
      if VersionBefore <> '' then
        RegWriteStringValue(HKCU, UninstallKey, 'DisplayVersion', VersionBefore);
      PutBackOld := Starter('wait "' + ExpandConstant('{tmp}\address.txt') + '"') = 0;
    end;
  end
  else
    DelTree(ExpandConstant('{app}\before'), True, True, True);
  Aside := False;
  if Took and Started then
    SaveStringToFile(HandData + '\taken.txt', 'The Internet Archive connector is now in ' + DataDir + ', with this data. You can delete this folder.' + #13#10, False);
  WizardForm.ProgressGauge.Style := npbstNormal;
  Log(Format('Answering: %d', [Ord(Started)]));
end;

{ Ends as it began where it didn't get there: an update that was cancelled, or failed part way, puts back and starts the
  one it stopped. }
procedure DeinitializeSetup;
begin
  LetItRun;
  if Aside then
    PutBack
  else if Stopped and not Installed then
    Starter('start');
end;

function GetCustomSetupExitCode: Integer;
begin
  Result := Ord(Installed and not Started);
end;

{ The one page before installing: what Setup will do. Said as it opens, when Inno puts its own words there. }
procedure SayWhatItWillDo;
begin
  if Update then
    WizardForm.ReadyLabel.Caption := 'The Internet Archive connector will be updated. It stays connected to Couchdog.' + #13#10#13#10 + 'Click Install to continue.'
  else
    WizardForm.ReadyLabel.Caption :=
      'The Internet Archive connector adds free films and shows from the Internet Archive to Couchdog. Install it on the PC that runs Couchdog.' + #13#10#13#10 +
      'It runs in the background while you''re signed in, and keeps itself up to date.' + #13#10#13#10 +
      'Click Install to continue.';
  WizardForm.ReadyLabel.AutoSize := False;
  WizardForm.ReadyLabel.Height := ScaleY(200);
end;

procedure CurPageChanged(CurPageID: Integer);
var
  Words: String;
  Below: Integer;
begin
  if CurPageID = wpReady then
    SayWhatItWillDo;
  if CurPageID <> wpFinished then
    Exit;
  if PutBackOld then
    Words := 'Couldn''t start the new version. The one you had is running again.' + #13#10#13#10 + 'The log is in ' + DataDir + '\logs.'
  else if PortTaken = 2 then
    Words := 'The connector is installed, but it can''t start. Another Internet Archive connector is already running on this PC.' + #13#10#13#10 +
      'Stop that one. Then open ' + AppName + ' from the Start menu.'
  else if PortTaken <> 0 then
    Words := 'The connector is installed, but it can''t start. Another program on this PC is using its port, ' + Port + '.' + #13#10#13#10 +
      'Quit that program. Then open ' + AppName + ' from the Start menu.'
  else if not Started then
    Words := 'The connector is installed, but it hasn''t started yet. Restart this PC.' + #13#10#13#10 + 'The log is in ' + DataDir + '\logs.'
  else if Update then
    Words := 'The Internet Archive connector is updated and running again.'
  else
    Words := 'The Internet Archive connector is running.';
  if ToPair then
    Words := Words + #13#10#13#10 + 'To connect it to Couchdog:' + #13#10 +
      '1. In Couchdog, go to You > This Couchdog > Sources.' + #13#10 +
      '2. Choose Add a source, then Internet Archive.' + #13#10 +
      '3. Enter the code from http://localhost:' + Port + ', then choose Connect.'
  else if Took and Started then
    Words := Words + #13#10#13#10 + 'It''s still connected to Couchdog.' + #13#10#13#10 +
      'You can delete the old one''s folders, ' + HandData + ' and C:\couchdog-archive.';
  WizardForm.FinishedLabel.Caption := Words;
  { Inno made room for its own words: the box goes below these, however long. }
  WizardForm.FinishedLabel.AdjustHeight;
  Below := WizardForm.FinishedLabel.Top + WizardForm.FinishedLabel.Height + ScaleY(12);
  WizardForm.RunList.Height := WizardForm.RunList.Height + WizardForm.RunList.Top - Below;
  WizardForm.RunList.Top := Below;
end;

{ Uninstalling --------------------------------------------------------------------------------------------------------- }

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
  begin
    { Asked before anything goes, and kept unless they say otherwise. }
    DeleteData := Pos('/DATA', Uppercase(GetCmdTail)) > 0;
    if not DeleteData and DirExists(DataDir) then
      DeleteData := SuppressibleMsgBox('Delete the connector''s data too?' + #13#10#13#10 +
        'If you keep it, the connector is still connected to Couchdog when you install it again.', mbConfirmation, MB_YESNO or MB_DEFBUTTON2, IDNO) = IDYES;
    { Its tasks first, or one would start it again. }
    Starter('unregister');
    Starter('stop');
  end;
  if (CurUninstallStep = usPostUninstall) and DeleteData then
    DelTree(DataDir, True, True, True);
end;
