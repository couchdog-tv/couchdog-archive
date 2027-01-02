; Setup for the Internet Archive connector on Windows: the connector in the profile of whoever runs it, as them, from when
; they sign in, on a Java of its own. Built by build-installer.ps1, which stages what goes in (the Java, the starter, the
; launcher and its key, and the connector, in app\) and passes Version and Stage. What it installs is the runtime: the
; starter runs the launcher, which runs the connector in app\ or a newer one it updated itself to, so Setup is opened again
; only for a release that needs a newer runtime (archive.xml).
;
; What it does, in order:
;   1. Where the connector was set up by hand, as the README once said (a scheduled task of SYSTEM's, its data in
;      C:\ProgramData\couchdog-archive), it says what to do first, as only an administrator may. The settings in its
;      task come along. Its data never does, and nothing there is read: anyone on the PC may write in C:\ProgramData, and
;      the address Couchdog paired that one at can't be told. It's paired again.
;   2. Stops the connector if it's there (an update), puts that one aside (before\), and puts the program in
;      %LOCALAPPDATA%\Programs\Couchdog Internet Archive.
;   3. Registers the person's own task, which starts it as they sign in, starts it, and waits until it answers. A new one
;      that doesn't goes, and the one from before is back (put-back.ps1).
;   4. Its last page's one button opens the connector's page, which shows the code that connects it to Couchdog, and the steps.
;      Nothing here changes how Windows signs anyone in, or says to.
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
SetupIconFile=pictures\archive.ico
WizardImageFile=pictures\wizard-100.png,pictures\wizard-125.png,pictures\wizard-150.png,pictures\wizard-200.png
WizardSmallImageFile=pictures\wizard-small-100.png,pictures\wizard-small-125.png,pictures\wizard-small-150.png,pictures\wizard-small-200.png
UninstallDisplayIcon={app}\archive.ico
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
; The same whether they kept its data or not, which these can't know.
UninstalledAll=The Internet Archive connector is uninstalled. Your movies and shows weren't touched.%n%nIf you kept its data, it's in AppData\Local\Couchdog Internet Archive, in your user folder.
UninstalledMost=The Internet Archive connector is uninstalled, but some of its files couldn't be deleted. Your movies and shows weren't touched.%n%nIf you kept its data, it's in AppData\Local\Couchdog Internet Archive, in your user folder.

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
; Setup's icon before it had its own.
Type: files; Name: "{app}\couchdog.ico"
; The versions it updated itself to, and its logs: none of it is anyone's.
Type: filesandordirs; Name: "{localappdata}\{#Name}\launcher"
Type: filesandordirs; Name: "{localappdata}\{#Name}\logs"

[Code]
{ Run: every command Setup waits for, with its wizard still movable meanwhile (never Exec's ewWaitUntilTerminated). }
#include "run.iss"

const
  AppName = '{#Name}';
  UninstallKey = 'SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{A4E1E7E3-A923-4A1F-9880-D6506DB3484C}_is1';
  WinlogonKey = 'SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon';
  { The settings of one set up by hand that this one takes: the README's, but for where its data is and who reaches it. }
  HandSettings = ' PORT ANNOUNCE COUCHDOG_ADDRESSES BEHIND_FORWARDING ARCHIVE_QUERY ARCHIVE_SORT MAX_TITLES MAX_CANDIDATES ' +
    'REFRESH_HOURS METADATA_MAX_AGE_DAYS MIN_MINUTES IMDB_FROM_DESCRIPTION ARCHIVE_TV_QUERY MAX_SHOWS MAX_SHOW_CANDIDATES ' +
    'MIN_EPISODE_MINUTES RELEASE_CHECK CATALOGUE PICTURES_BASE HOSTED ';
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
  { One set up by hand was removed for this; and the settings it had that this one doesn't take. }
  Replaced: Boolean;
  NotKept: String;
  { Windows has the person's own tasks, which start it. }
  Registered: Boolean;
  HandPage: TWizardPage;
  HandCommand: TNewMemo;
  { The starter's own lock, held while files are put in place: its task's five-minute look does nothing meanwhile, and
    Windows lets go of it however Setup ends. }
  StarterLock: Int64;
  DeleteData: Boolean;
  { The last page was closed with its X: nothing is opened. }
  JustClose: Boolean;

function OpenProcessToken(Process: Int64; Access: Cardinal; var Token: Int64): Boolean;
  external 'OpenProcessToken@advapi32.dll stdcall';
function GetTokenInformation(Token: Int64; What: Integer; var Value: Cardinal; Length: Cardinal; var Returned: Cardinal): Boolean;
  external 'GetTokenInformation@advapi32.dll stdcall';
function OpenMutex(Attributes: Int64; Owned: Boolean; Name: String): Int64;
  external 'CreateMutexW@kernel32.dll stdcall';
function ReleaseMutex(Mutex: Int64): Boolean;
  external 'ReleaseMutex@kernel32.dll stdcall';

function GetSystemMenu(Window: HWND; Revert: Boolean): Int64;
  external 'GetSystemMenu@user32.dll stdcall';
function EnableMenuItem(Menu: Int64; Item, How: Cardinal): Integer;
  external 'EnableMenuItem@user32.dll stdcall';

function GetNamedSecurityInfo(Name: String; Kind: Integer; What: Cardinal; var Owner: Int64; Group, Dacl, Sacl: Int64; var All: Int64): Cardinal;
  external 'GetNamedSecurityInfoW@advapi32.dll stdcall';
function ConvertStringSidToSid(Text: String; var Sid: Int64): Boolean;
  external 'ConvertStringSidToSidW@advapi32.dll stdcall';
function EqualSid(One, Other: Int64): Boolean;
  external 'EqualSid@advapi32.dll stdcall';
function GetFileAttributes(Name: String): Cardinal;
  external 'GetFileAttributesW@kernel32.dll stdcall';
function LocalFree(What: Int64): Int64;
  external 'LocalFree@kernel32.dll stdcall';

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

{ Whether Name is there, belongs to Windows' own account, administrators or this person, and is no link to elsewhere.
  Hidden: what it is where Windows won't tell them whose it is. }
function IsOurs(const Name: String; const Hidden: Boolean): Boolean;
var
  Attributes: Cardinal;
  Owner, All, Sid: Int64;
  Whose: TArrayOfString;
  I: Integer;
  Error: Cardinal;
begin
  Result := False;
  { $FFFFFFFF: not there, or hidden from them (5, access denied). $400: a link of any kind. }
  Attributes := GetFileAttributes(Name);
  if Attributes = $FFFFFFFF then
  begin
    Error := DLLGetLastError;
    Log(Format('%s: %d', [Name, Error]));
    Result := Hidden and (Error = 5);
    Exit;
  end;
  if Attributes and $400 <> 0 then
    Exit;
  { 1, 1: a file's or a folder's, its owner. }
  Error := GetNamedSecurityInfo(Name, 1, 1, Owner, 0, 0, 0, All);
  if Error <> 0 then
  begin
    Log(Format('%s, whose it is: %d', [Name, Error]));
    Result := Hidden and (Error = 5);
    Exit;
  end;
  Whose := ['S-1-5-18', 'S-1-5-32-544', GetSidOfMe];
  for I := 0 to GetArrayLength(Whose) - 1 do
    if ConvertStringSidToSid(Whose[I], Sid) then
    begin
      Result := Result or EqualSid(Owner, Sid);
      LocalFree(Sid);
    end;
  LocalFree(All);
end;

{ Its task is looked for by its file: Task Scheduler says nothing of an administrator's task to anyone else, not even that
  it's there, nor may they see whose it is. Its folder's owner anyone may see. One that someone else on this PC made, or
  made the folder of, counts as none. }
function SetUpByHand: Boolean;
begin
  Result := not Update and IsOurs(ExpandConstant('{sys}\Tasks\') + HandTask, True)
    and IsOurs(HandData, False);
end;

function IsPaired(const Folder: String): Boolean;
var
  Pairings: AnsiString;
begin
  Result := LoadStringFromFile(Folder + '\pairings.json', Pairings) and (Pos('"token"', String(Pairings)) > 0);
end;

{ Where the command below leaves what its task ran, in their own folder, which nobody else may write in. }
function HandLine: String;
begin
  Result := DataDir + '\by-hand.txt';
end;

{ What only an administrator may do: keep what its task ran, for its settings, stop it, and take its task away. Run again,
  it finds no task and changes nothing. }
function CommandForHand: String;
var
  Kept: String;
begin
  Kept := HandLine;
  StringChangeEx(Kept, '''', '''''', True);
  Result := 'Get-ScheduledTask ''' + HandTask + ''' | ForEach-Object { $_.Actions.Arguments | Set-Content -Encoding utf8 ''' + Kept + '''; ' +
    '$_ | Stop-ScheduledTask; $_ | Unregister-ScheduledTask -Confirm:$false }';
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
  Steps.Caption := 'Setup replaces it with a new one, which you connect to Couchdog again. Its settings are kept.' + #13#10#13#10 +
    '1. In Couchdog, go to You > This Couchdog > Sources. Choose Disconnect beside Internet Archive.' + #13#10 +
    '2. Right-click Start. Choose Terminal (Admin) or Windows PowerShell (Admin).' + #13#10 +
    '3. Click Copy, then paste the command in that window and press Enter.' + #13#10 +
    '4. Click Next here.';
  Steps.AdjustHeight;
  HandCommand := TNewMemo.Create(HandPage);
  HandCommand.Parent := HandPage.Surface;
  HandCommand.Top := Steps.Top + Steps.Height + ScaleY(12);
  HandCommand.Width := HandPage.SurfaceWidth;
  HandCommand.Height := ScaleY(92);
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

{ Whether its settings file says NAME, read as the connector reads it (Config.kt). }
function HasSetting(const Lines: TArrayOfString; const Name: String): Boolean;
var
  I, At: Integer;
begin
  Result := False;
  for I := 0 to GetArrayLength(Lines) - 1 do
  begin
    At := Pos('=', Lines[I]);
    Result := Result or ((At > 0) and (Trim(Copy(Lines[I], 1, At - 1)) = Name));
  end;
end;

{ One of the old one's: kept, unless this one's settings say it already, or said to be lost. }
procedure TakeSetting(const Said: String; const Lines: TArrayOfString; var New: TArrayOfString);
var
  Name, Value: String;
  At: Integer;
begin
  At := Pos('=', Said);
  Name := Uppercase(Trim(Copy(Said, 1, At - 1)));
  Value := Trim(Copy(Said, At + 1, Length(Said)));
  { This one's own: it has a folder of its own, and only this PC reaches it. }
  if (Name = '') or (Name = 'DATA_DIR') or ((Name = 'HOST') and ((Value = '127.0.0.1') or (Value = 'localhost'))) then
    Exit;
  if (Pos(' ' + Name + ' ', HandSettings) = 0) or (Pos('"', Value) > 0) or (Pos('%', Value) > 0) then
  begin
    if NotKept <> '' then
      NotKept := NotKept + ', ';
    NotKept := NotKept + Name;
  end
  else if not HasSetting(Lines, Name) and not HasSetting(New, Name) then
  begin
    SetArrayLength(New, GetArrayLength(New) + 1);
    New[GetArrayLength(New) - 1] := Name + '=' + Value;
  end;
end;

{ What the old one's task set: each "set NAME=value" of its line, with quotes round it or not, apart by &. }
procedure TakeSettings(const Line: String; const Lines: TArrayOfString; var New: TArrayOfString);
var
  I, At: Integer;
  Part: String;
  Quoted: Boolean;
begin
  Part := '';
  Quoted := False;
  for I := 1 to Length(Line) + 1 do
  begin
    if (I <= Length(Line)) and (Quoted or (Line[I] <> '&')) then
    begin
      if Line[I] = '"' then
        Quoted := not Quoted;
      Part := Part + Line[I];
      Continue;
    end;
    At := Pos(' set ', Lowercase(' ' + Part));
    if At > 0 then
    begin
      Part := Trim(Copy(Part, At + 4, Length(Part)));
      if (Length(Part) > 1) and (Part[1] = '"') and (Part[Length(Part)] = '"') then
        Part := Copy(Part, 2, Length(Part) - 2);
      if Pos('=', Part) > 0 then
        TakeSetting(Part, Lines, New);
    end;
    Part := '';
  end;
end;

{ The connector's settings file: the old one's settings where there was one, and always its port. Without one, a connector
  that's paired listens where its earliest versions did (Config.kt). }
procedure WriteSettings;
var
  Settings: String;
  Lines, Old, New: TArrayOfString;
  I: Integer;
begin
  Settings := DataDir + '\connector.env';
  ForceDirectories(DataDir);
  LoadStringsFromFile(Settings, Lines);
  if LoadStringsFromFile(HandLine, Old) then
  begin
    Replaced := True;
    for I := 0 to GetArrayLength(Old) - 1 do
      TakeSettings(Old[I], Lines, New);
  end;
  if not HasSetting(Lines, 'PORT') and not HasSetting(New, 'PORT') then
  begin
    SetArrayLength(New, GetArrayLength(New) + 1);
    New[GetArrayLength(New) - 1] := 'PORT=8810';
  end;
  if GetArrayLength(New) = 0 then
    Exit;
  { Its last line may have no end. }
  if GetArrayLength(Lines) > 0 then
    SaveStringToFile(Settings, #13#10, True);
  if SaveStringsToUTF8FileWithoutBOM(Settings, New, True) then
    DeleteFile(HandLine);
end;

{ The pages ------------------------------------------------------------------------------------------------------------ }

procedure InitializeWizard;
begin
  { The files' names aren't shown as they're copied: they mean nothing to whoever is installing. The bar shows it's moving. }
  WizardForm.FilenameLabel.Visible := False;
  MakeHandPage;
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
    Result := not SetUpByHand;
end;

{ Setup's own does nothing with it on the last page. }
procedure LastPageClosed(Sender: TObject; var Action: TCloseAction);
begin
  Action := caNone;
  JustClose := True;
  WizardForm.NextButton.OnClick(WizardForm.NextButton);
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  Code: Integer;
begin
  Result := True;
  { The last page's one button: its page, with the code, while there's one to enter. }
  if (CurPageID = wpFinished) and ToPair and not JustClose and not WizardSilent then
    Exec(ExpandConstant('{app}\') + AppName + '.exe', 'open', '', SW_SHOWNORMAL, ewNoWait, Code);
  if CurPageID <> HandPage.ID then
    Exit;
  if SetUpByHand then
  begin
    SuppressibleMsgBox('The one you set up by hand is still there. Run the command in a window opened as administrator, then click Next.', mbError, MB_OK, IDOK);
    Result := False;
  end
  else
    Replaced := True;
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
  run if this is cut off. From the first step "installing" says it isn't whole (Own.cs). }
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
    { One they stopped from its icon hasn't been tried. }
    if not FileExists(ExpandConstant('{app}\installing')) then
      Starter('start');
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
  WriteSettings;
  Registered := Starter('register') = 0;
  DeleteFile(ExpandConstant('{app}\installing'));
  LetItRun;
  WizardForm.ProgressGauge.Style := npbstMarquee;
  if Registered then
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
  else if Started then
    DelTree(ExpandConstant('{app}\before'), True, True, True);
  { Where its port is taken, the new one wasn't tried: the one from before stays in before\ until it has answered, for the
    starter, the next Setup or the connector itself to see to (Own.cs, PrepareToInstall, Launcher.kt). }
  Aside := False;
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
  { Made for the page of one set up by hand, and nothing came of it: only an empty folder goes. }
  if not Installed then
    RemoveDir(DataDir);
end;

function GetCustomSetupExitCode: Integer;
begin
  Result := Ord(Installed and not Started);
end;

{ The one page before installing: what Setup will do. Said as it opens, when Inno puts its own words there. }
procedure SayWhatItWillDo;
begin
  if Update and IsPaired(DataDir) then
    WizardForm.ReadyLabel.Caption := 'The Internet Archive connector will be updated. It stays connected to Couchdog.' + #13#10#13#10 + 'Click Install to continue.'
  else if Update then
    WizardForm.ReadyLabel.Caption := 'The Internet Archive connector will be updated.' + #13#10#13#10 + 'Click Install to continue.'
  else
    WizardForm.ReadyLabel.Caption :=
      'The Internet Archive connector adds free movies and shows from the Internet Archive to Couchdog. It isn''t made by the Internet Archive.' + #13#10#13#10 +
      'If you''ve added Internet Archive from couchdog.tv in Couchdog, you don''t need this. It''s for people who want to run it themselves, on the PC that runs Couchdog.' + #13#10#13#10 +
      'It runs while you''re signed in, with an icon in the system tray, and keeps itself up to date.' + #13#10#13#10 +
      'Click Install to continue.';
  WizardForm.ReadyLabel.AutoSize := False;
  WizardForm.ReadyLabel.Height := ScaleY(200);
end;

procedure CurPageChanged(CurPageID: Integer);
var
  Words: String;
begin
  if CurPageID = wpReady then
    SayWhatItWillDo;
  { The command writes there. }
  if CurPageID = HandPage.ID then
    ForceDirectories(DataDir);
  if CurPageID <> wpFinished then
    Exit;
  if PutBackOld then
    Words := 'Couldn''t start the new version. The one you had is running again.' + #13#10#13#10 + 'The log is in ' + DataDir + '\logs.'
  else if not Registered then
    Words := 'The connector is installed, but Windows didn''t let Setup have it start when you sign in. Someone else on this PC may have made a task with its name.' + #13#10#13#10 +
      'Ask an administrator to delete the tasks in Task Scheduler that start with "' + AppName + '-" and end with ' + GetSidOfMe + '. Then open Setup again.'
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
    Words := Words + ' A few steps are left, in your browser.' + #13#10#13#10 + 'They connect it to Couchdog, with the code the page shows.';
  if NotKept <> '' then
    Words := Words + #13#10#13#10 + 'These settings of the old one weren''t kept: ' + NotKept + '.';
  if Replaced then
    Words := Words + #13#10#13#10 + 'Delete the old one''s folders, ' + HandData + ' and C:\couchdog-archive. They still hold its key to Couchdog.';
  WizardForm.FinishedLabel.Caption := Words;
  WizardForm.FinishedLabel.AdjustHeight;
  if not Started then
    WizardForm.FinishedHeadingLabel.Caption := 'Setup didn''t finish'
  else if Update then
    WizardForm.FinishedHeadingLabel.Caption := 'The Internet Archive connector is updated'
  else
    WizardForm.FinishedHeadingLabel.Caption := 'The Internet Archive connector is installed';
  WizardForm.BackButton.Visible := False;
  if ToPair then
  begin
    WizardForm.NextButton.Caption := 'Show the code';
    WizardForm.NextButton.Width := ScaleX(110);
  end
  else
    WizardForm.NextButton.Caption := 'Close';
  { Where Cancel was, which this page doesn't have. }
  WizardForm.NextButton.Left := WizardForm.CancelButton.Left + WizardForm.CancelButton.Width - WizardForm.NextButton.Width;
  { Inno turns the X off on this page (SC_CLOSE). }
  WizardForm.OnClose := @LastPageClosed;
  EnableMenuItem(GetSystemMenu(WizardForm.Handle, False), $F060, 0);
end;

{ Uninstalling --------------------------------------------------------------------------------------------------------- }

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  Tries: Integer;
  On: String;
begin
  { They may have set it for the connector, and it lets in anyone who walks up. }
  if (CurUninstallStep = usDone) and not UninstallSilent and RegQueryStringValue(HKLM, WinlogonKey, 'AutoAdminLogon', On) and (On = '1') then
    MsgBox('This PC still signs in to Windows automatically.' + #13#10#13#10 +
      'To have it ask for a password again, press Windows+R, type netplwiz, then press Enter. Select "Users must enter a user name and password to use this computer", then click OK.', mbInformation, MB_OK);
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
    { Windows may hold a program's file for a moment after it ends, and would leave it and its folder behind. }
    for Tries := 1 to 60 do
    begin
      if DeleteFile(ExpandConstant('{app}\') + AppName + '.exe') then
        Break;
      Sleep(500);
    end;
  end;
  if (CurUninstallStep = usPostUninstall) and DeleteData then
    DelTree(DataDir, True, True, True);
end;
