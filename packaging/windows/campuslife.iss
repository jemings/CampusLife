; The Windows setup of the Hub (#286). build.py compiles it and gives it Version, Program (the folder to install) and Pictures.
;
; It installs for the user who runs it, without administrator rights. Before it changes anything it asks with the new program,
; unpacked to a temporary folder, whether it may: the old one may be broken, older than the question, or not there. An update
; then takes the whole old program away and copies the new one, so that no module of the old version is left; the data root is
; touched by the Hub's own commands only. Exit codes beside Inno Setup's: 1 an older setup over a newer version, 7 refused, with
; the program there was left as it was, FirstStepFailed and on the step of DoSteps that failed.

#ifndef Version
  #error build.py compiles this script
#endif

[Setup]
AppId=CampusLife
AppName=CampusLife
AppVersion={#Version}
AppVerName=CampusLife {#Version}
VersionInfoVersion={#Version}
VersionInfoDescription=CampusLife 설치
UninstallDisplayName=CampusLife
UninstallDisplayIcon={app}\campuslife.ico
SetupIconFile={#Program}\campuslife.ico
WizardStyle=modern
WizardImageFile={#Pictures}\panel.png
WizardSmallImageFile={#Pictures}\small.png
DefaultDirName={localappdata}\Programs\CampusLife
DisableDirPage=yes
UsePreviousAppDir=no
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
; A cancelled copy would leave no program at all.
AllowCancelDuringInstall=no
; What runs from the folder is looked for in [Code], before anything is deleted.
CloseApplications=no
SetupMutex=CampusLifeSetup
SetupLogging=yes
; Without a log Inno Setup shows the console of a program it runs, too.
UninstallLogging=yes
Compression=lzma2/max
SolidCompression=yes

[Languages]
Name: ko; MessagesFile: "compiler:Languages\Korean.isl"

[Messages]
SetupWindowTitle=%1 설치
WizardReady=CampusLife 설치
ReadyLabel1=이 PC에 CampusLife를 설치합니다.
ReadyLabel2a='설치'를 누르면 시작합니다.
ReadyLabel2b='설치'를 누르면 시작합니다.
WizardPreparing=설치 준비
PreparingDesc=설치할 수 있는지 확인합니다.
CannotContinue=설치를 끝내려면 '취소'를 누르세요.
WizardInstalling=설치하는 중
InstallingLabel=CampusLife를 설치하고 있습니다. 1~2분 걸릴 수 있습니다.
FinishedHeadingLabel=CampusLife를 설치했습니다
ConfirmUninstall=CampusLife를 제거할까요?%n%n저장한 자료는 지우지 않습니다.
UninstalledAll=CampusLife를 제거했습니다.

[InstallDelete]
Type: filesandordirs; Name: "{app}\licenses"

[Files]
Source: "{#Program}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{userprograms}\CampusLife"; Filename: "{app}\python\pythonw.exe"; Parameters: "-I -m campuslife_hub.cli open"; WorkingDir: "{%USERPROFILE}"; IconFilename: "{app}\campuslife.ico"; Comment: "CampusLife 열기"

[Run]
Filename: "{app}\python\pythonw.exe"; Parameters: "-I -m campuslife_hub.cli open"; WorkingDir: "{%USERPROFILE}"; Description: "CampusLife 열기"; Flags: postinstall nowait skipifsilent; Check: AllStepsDone

[Code]
const
  UninstallKey = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\CampusLife_is1';
  AskAgainMs = 500;
  AskTimes = 20;
  FirstStepFailed = 102;
  LogonTaskName = 'CampusLife Hub';
  LinkAttribute = $400;
  { Whatever holds one of these folders, the marker or a database is a data root, a backup, or what is left of one. }
  DataFolders = 'database,blobs,generations';
  BackupMarker = 'campuslife-backup.json';
  { All that the Hub puts directly into a data root or a backup (data_root.Layout, backup.py; test_build.py compares them). }
  PutThereByTheHub = 'admin.port,admin.token,blobs,cache,campuslife-backup.json,database,generations,hub.lock,logs,provider-keys,serve.json,staging,uploads,work';

type
  TRunning = record
    Pid: Integer;
    Path: String;
    Command: String;
  end;
  TRunningList = array of TRunning;
  TTask = record
    Name: String;
    Arguments: String;
  end;
  TTaskList = array of TTask;
  TData = record
    Place: String;
    { What in Place is to be moved, by name, where the rest of it is the program; empty for all of it. }
    Parts: String;
    { Whether a Hub can open it as it is: it has a folder for the database. A backup or a copy has none. }
    IsARoot: Boolean;
  end;
  TDataList = array of TData;

var
  Failure: String;
  FailureCode: Integer;
  Notes: String;
  { What the look before the installation has the last page say once the task is registered. }
  OnceRegistered: String;
  { What was ended with the old program. }
  Ended: String;
  Goodbye: String;
  NotesMemo: TNewMemo;

function AllStepsDone: Boolean;
begin
  Result := FailureCode = 0;
end;

function NewLines(const Count: Integer): String;
begin
  Result := StringOfChar(#13, Count);
  StringChangeEx(Result, #13, #13#10, True);
end;

procedure AddTo(var Text: String; const More: String);
begin
  if More <> '' then begin
    if Text <> '' then
      Text := Text + NewLines(2);
    Text := Text + More;
  end;
end;

{ ---- what runs from the program's folder ---- }

function ProgramFolder: String;
begin
  Result := ExpandConstant('{app}\python');
end;

function Interpreter: String;
begin
  Result := ProgramFolder + '\python.exe';
end;

{ False when Windows does not say what runs. What Copy or Lowercase gives is kept in a String before it is used: passed on as
  it is, it loses every letter that the code page of the PC does not have. }
function RunningFromTheFolder(var Running: TRunningList): Boolean;
var
  Locator, Service, Listed, Each: Variant;
  I, Count, Total: Integer;
  Folder, Path, Start: String;
begin
  Count := 0;
  SetArrayLength(Running, 0);
  Folder := ProgramFolder + '\';
  try
    Locator := CreateOleObject('WbemScripting.SWbemLocator');
    Service := Locator.ConnectServer('.', 'root\CIMV2');
    Listed := Service.ExecQuery('SELECT ProcessId, ExecutablePath, CommandLine FROM Win32_Process WHERE ExecutablePath IS NOT NULL');
    Total := Listed.Count;
    for I := 0 to Total - 1 do begin
      Each := Listed.ItemIndex(I);
      Path := Each.ExecutablePath;
      Start := Copy(Path, 1, Length(Folder));
      if SameText(Start, Folder) then begin
        SetArrayLength(Running, Count + 1);
        Running[Count].Pid := Each.ProcessId;
        Running[Count].Path := Path;
        if not VarIsNull(Each.CommandLine) then
          Running[Count].Command := Each.CommandLine;
        Running[Count].Command := Trim(Running[Count].Command);
        Count := Count + 1;
      end;
    end;
    Result := True;
    Log(Format('%d programs listed, %d of them from the folder', [Total, Count]));
  except
    Log('What runs from the folder is not known: ' + GetExceptionMessage);
    Result := False;
  end;
end;

function EndsWith(const Text, Ending: String): Boolean;
begin
  Result := Copy(Text, Length(Text) - Length(Ending) + 1, Length(Ending)) = Ending;
end;

{ An `open` waits for a Hub or shows why there is none, and what a Hub started to read a file has nobody to give its answer
  to once the Hub ended. Nothing is lost with either. }
function MayBeEnded(const Program_: TRunning): Boolean;
begin
  Result :=
    ((Pos('-m campuslife_hub.cli ', Program_.Command) > 0) and
      (EndsWith(Program_.Command, ' open') or EndsWith(Program_.Command, ' open --no-browser'))) or
    (Pos('-m campuslife_hub.extract.child', Program_.Command) > 0) or (Pos('-m campuslife_hub.strokes_file', Program_.Command) > 0);
end;

function IsAHub(const Program_: TRunning): Boolean;
begin
  Result := (Pos('-m campuslife_hub.cli ', Program_.Command) > 0) and (Pos(' serve', Program_.Command) > 0) and not MayBeEnded(Program_);
end;

procedure EndProgram(const Pid: Integer);
var
  Code: Integer;
begin
  Log(Format('Ending program %d, which has nothing to lose', [Pid]));
  Exec(ExpandConstant('{sys}\taskkill.exe'), Format('/F /PID %d', [Pid]), '', SW_HIDE, ewWaitUntilTerminated, Code);
end;

function Described(const Running: TRunningList): String;
var
  I: Integer;
  Arguments: String;
begin
  Result := '';
  for I := 0 to GetArrayLength(Running) - 1 do begin
    Arguments := Copy(Running[I].Command, Pos('.exe', Running[I].Command) + 5, 160);
    Result := Result + Format('%s (PID %d) %s', [ExtractFileName(Running[I].Path), Running[I].Pid, Arguments]) + NewLines(1);
  end;
end;

function MovedFolder: String;
begin
  Result := ProgramFolder + '.old';
end;

{ Windows lets nobody write to a program while it runs, whoever runs it and whether or not RunningFromTheFolder heard of it. }
function Runs(const FileName: String): Boolean;
var
  Opened: TFileStream;
begin
  Result := False;
  if FileExists(FileName) then
    try
      Opened := TFileStream.Create(FileName, fmOpenReadWrite or fmShareExclusive);
      Opened.Free;
    except
      Log(GetExceptionMessage);
      Result := True;
    end;
end;

{ ---- the steps the Hub does (campuslife_hub.setup_steps) ---- }

function LoadText(const FileName: String): String;
var
  Lines: TArrayOfString;
  I: Integer;
begin
  Result := '';
  if LoadStringsFromFile(FileName, Lines) then
    for I := 0 to GetArrayLength(Lines) - 1 do begin
      if I > 0 then
        Result := Result + NewLines(1);
      Result := Result + Lines[I];
    end;
end;

{ Whether the step was done; Said is what the user is to know, or why it failed, and empty when Python did not get to run it. }
function StepDone(const Python, Step: String; var Said: String): Boolean;
var
  SayTo: String;
  Code: Integer;
  Ran: Boolean;
begin
  SayTo := ExpandConstant('{tmp}\said.txt');
  DeleteFile(SayTo);
  Log('Step ' + Step);
  try
    Ran := ExecAndLogOutput(Python, Format('-I -X utf8 -m campuslife_hub.setup_steps %s --say "%s"', [Step, SayTo]), ExpandConstant('{tmp}'),
      SW_HIDE, ewWaitUntilTerminated, Code, nil);
  except
    Ran := False;
    Log(GetExceptionMessage);
  end;
  Said := LoadText(SayTo);
  Result := Ran and (Code = 0) and FileExists(SayTo);
  if not Result then
    Log(Format('It failed: %s, code %d', [Python, Code]));
  if Said <> '' then
    Log(Said);
end;

{ ---- the old program goes ---- }

{ The data root a command without --root is for. }
function DataRoot: String;
begin
  Result := GetEnv('CAMPUSLIFE_ROOT');
  if Result = '' then
    Result := ExpandConstant('{localappdata}\CampusLife');
end;

function InTheFolder(const Path: String): Boolean;
var
  Folder, Start: String;
begin
  Folder := AddBackslash(ExpandConstant('{app}'));
  Start := Copy(Path, 1, Length(Folder));
  Result := SameText(Start, Folder);
end;

{ The tasks that run this program, for a removal whose Python does not run. False when Task Scheduler does not say. }
function TasksOfThisProgram(var Tasks: TTaskList): Boolean;
var
  Shell, Service, Folder, Listed, Task, Action: Variant;
  I, Count, Total: Integer;
  Program_, Arguments: String;
begin
  Count := 0;
  SetArrayLength(Tasks, 0);
  try
    Shell := CreateOleObject('WScript.Shell');
    Service := CreateOleObject('Schedule.Service');
    Service.Connect;
    Folder := Service.GetFolder('\');
    Listed := Folder.GetTasks(1);
    Total := Listed.Count;
    Result := True;
  except
    Log('Task Scheduler: ' + GetExceptionMessage);
    Result := False;
    Exit;
  end;
  for I := 1 to Total do
    try
      Task := Listed.Item(I);
      Action := Task.Definition.Actions.Item(1);
      Program_ := Shell.ExpandEnvironmentStrings(Action.Path);
      Arguments := Action.Arguments;
      StringChangeEx(Program_, '"', '', True);
      if InTheFolder(Program_) and (Pos('-m campuslife_hub.cli', Arguments) > 0) then begin
        SetArrayLength(Tasks, Count + 1);
        Tasks[Count].Name := Task.Name;
        Tasks[Count].Arguments := Arguments;
        Count := Count + 1;
      end;
    except
      { A task that runs no program, or that this user may not read. }
    end;
end;

function TaskDeleted(const Name: String): Boolean;
var
  Service, Folder: Variant;
begin
  try
    Service := CreateOleObject('Schedule.Service');
    Service.Connect;
    Folder := Service.GetFolder('\');
    Folder.DeleteTask(Name, 0);
    Result := True;
  except
    Log('Task ' + Name + ': ' + GetExceptionMessage);
    Result := False;
  end;
end;

{ ---- the data stays ---- }

function NothingDeleted: String;
begin
  Result := '아무것도 지우지 않았습니다. 지금 있는 프로그램은 그대로이고, CampusLife가 꺼졌으면 다시 열면 됩니다.' + NewLines(2) +
    '폴더: ' + ExpandConstant('{app}');
end;

function IsOneOf(const Name, Names: String): Boolean;
var
  Each: TArrayOfString;
  I: Integer;
begin
  Result := False;
  Each := StringSplit(Names, [','], stAll);
  for I := 0 to GetArrayLength(Each) - 1 do
    Result := Result or SameText(Name, Each[I]);
end;

function IsADatabase(const Name: String): Boolean;
var
  Start, Ending: String;
begin
  Start := Copy(Name, 1, 10);
  Ending := Copy(Name, Length(Name) - 7, 8);
  Result := SameText(Start, 'campuslife') and SameText(Ending, '.sqlite3');
end;

{ Adds to Found each outermost folder in Folder, or Folder itself, that the Hub keeps data in, and does not look below it: a
  part of a data root or a backup is worth nothing without the rest. Adds to Unseen each that could not be looked into. A link
  is not followed, as DelTree deletes only the link (Inno Setup 6.7.4, Setup.InstFunc.pas, IsDirectoryAndNotReparsePointRedir). }
procedure LookForData(const Folder: String; var Found: TDataList; var Unseen: String);
var
  Each: TFindRec;
  Below: TArrayOfString;
  Data: TData;
  Name: String;
  IsFolder, Holds, IsTheProgram: Boolean;
  I: Integer;
begin
  if not FindFirst(AddBackslash(Folder) + '*', Each) then begin
    Unseen := Unseen + Folder + NewLines(1);
    Exit;
  end;
  IsTheProgram := SameText(Folder, ExpandConstant('{app}')) or SameText(Folder, ProgramFolder) or SameText(Folder, MovedFolder);
  Holds := False;
  Data.Parts := '';
  Data.IsARoot := False;
  try
    repeat
      Name := Each.Name;
      IsFolder := Each.Attributes and FILE_ATTRIBUTE_DIRECTORY <> 0;
      if (Name <> '.') and (Name <> '..') then begin
        if IsFolder then
          Holds := Holds or IsOneOf(Name, DataFolders)
        else
          Holds := Holds or SameText(Name, BackupMarker) or IsADatabase(Name);
        if IsFolder and SameText(Name, 'database') then
          Data.IsARoot := True;
        if IsOneOf(Name, PutThereByTheHub) or (IsADatabase(Name) and not IsFolder) then begin
          if IsTheProgram then begin
            if Data.Parts <> '' then
              Data.Parts := Data.Parts + ', ';
            Data.Parts := Data.Parts + Name;
          end;
        end;
        if IsFolder and (Each.Attributes and LinkAttribute = 0) then begin
          SetArrayLength(Below, GetArrayLength(Below) + 1);
          Below[GetArrayLength(Below) - 1] := Name;
        end;
      end;
    until not FindNext(Each);
  finally
    FindClose(Each);
  end;
  if Holds then begin
    Data.Place := Folder;
    SetArrayLength(Found, GetArrayLength(Found) + 1);
    Found[GetArrayLength(Found) - 1] := Data;
    if not IsTheProgram then
      Exit;
  end;
  for I := 0 to GetArrayLength(Below) - 1 do
    if not (Holds and IsOneOf(Below[I], PutThereByTheHub)) then
      LookForData(AddBackslash(Folder) + Below[I], Found, Unseen);
end;

{ Whether a command that starts a Hub names Place, or a folder in it. }
function Names(const Arguments, Place: String): Boolean;
var
  Text, Sought, Next: String;
  At: Integer;
begin
  Text := Lowercase(Arguments);
  Sought := Lowercase(Place);
  At := Pos(Sought, Text);
  Next := Copy(Text, At + Length(Sought), 1);
  Result := (At > 0) and ((Next = '') or (Pos(Next, '"\ ') > 0));
end;

{ What to do with Data, so that whoever does just that can go on and finds the same data again. }
function HowToMove(const Data: TData; const Tasks: TTaskList): String;
var
  Of_, Root: String;
  I: Integer;
begin
  Root := DataRoot;
  for I := 0 to GetArrayLength(Tasks) - 1 do
    if Names(Tasks[I].Arguments, Data.Place) then begin
      if Of_ <> '' then
        Of_ := Of_ + ', ';
      Of_ := Of_ + '''' + Tasks[I].Name + '''';
    end;
  if Data.Parts = '' then
    Result := Data.Place + NewLines(1) + '이 폴더를 통째로 프로그램 폴더 밖으로 옮겨 주세요.'
  else
    Result := Data.Place + ' 안의' + NewLines(1) + Data.Parts + NewLines(1) + '프로그램 폴더 밖에 새 폴더를 하나 만들어, 적힌 것을 모두 그 안으로 옮겨 주세요. 다른 것은 프로그램이므로 그대로 둡니다.';
  if not Data.IsARoot then
    Result := Result + ' 백업이나 사본이므로 옮기기만 하면 됩니다. 일부를 이미 옮겼으면, 나머지도 그것과 함께 원래 모양대로 한 폴더에 두세요. 그래야 복원할 수 있습니다.'
  else begin
    Result := Result + ' 옮겨지지 않으면 CampusLife가 쓰고 있는 것입니다. 작업 스케줄러에서 CampusLife를 시작하는 작업을 ''사용 안 함''으로 바꾸고 PC를 다시 시작한 뒤 옮겨 주세요.';
    if not IsUninstaller then begin
      if (Of_ <> '') or Names(Root, Data.Place) then
        Result := Result + NewLines(1) + '지금 CampusLife가 쓰는 자료이므로, 옮긴 뒤 이어서 다음을 해 주세요.'
      else
        Result := Result + NewLines(1) + '쓰지 않는 옛 자료이면 옮기기만 하면 됩니다. CampusLife를 열면 나오던 자료이면, 옮긴 뒤 이어서 다음을 해 주세요.';
      Result := Result + NewLines(1) + '1. Windows의 사용자 환경 변수 CAMPUSLIFE_ROOT에 옮긴 폴더를 적기' + NewLines(1) + '2. 작업 스케줄러에서, 옛 위치의 자료로 CampusLife를 시작하는 작업';
      if Of_ <> '' then
        Result := Result + ' ' + Of_ + ' 지우기'
      else
        Result := Result + '이 있으면 지우기';
      Result := Result + NewLines(1) + '3. 다시 로그온한 뒤 설치 프로그램을 다시 실행하기';
    end;
  end;
end;

{ Asked before anything is stopped, and again before anything is moved or deleted: no data is in the folder that goes, whatever
  points to it. }
function NoDataInTheFolder(var Why: String): Boolean;
var
  Found: TDataList;
  Tasks: TTaskList;
  Unseen: String;
  I: Integer;
begin
  if DirExists(ExpandConstant('{app}')) then
    LookForData(ExpandConstant('{app}'), Found, Unseen);
  Result := (GetArrayLength(Found) = 0) and (Unseen = '');
  if Result then
    Log('No data is in the folder of the program')
  else begin
    if GetArrayLength(Found) > 0 then begin
      TasksOfThisProgram(Tasks);
      Why := 'CampusLife의 프로그램 폴더 안에 저장한 자료가 있습니다. 계속하면 자료까지 지워지므로 멈췄습니다. 아래대로 옮긴 뒤 다시 시도해 주세요.';
      for I := 0 to GetArrayLength(Found) - 1 do
        AddTo(Why, HowToMove(Found[I], Tasks));
    end else begin
      Unseen := Trim(Unseen);
      Why := '프로그램 폴더 안에 저장한 자료가 있는지 확인하지 못해 멈췄습니다. 아래 폴더를 열 수 있게 하거나 프로그램 폴더 밖으로 옮긴 뒤 다시 시도해 주세요. 그래도 안 되면 PC를 다시 시작한 뒤 다시 해 주세요.' +
        NewLines(2) + Unseen;
    end;
    AddTo(Why, NothingDeleted);
    AddTo(Why, Ended);
  end;
end;

{ Ends each Hub in Running by its own command, never by force. If those are not Known it ends the Hub of the data root. }
function HubsEnded(const Python: String; const Running: TRunningList; const Known, Hub: Boolean; var Why: String): Boolean;
var
  Commands: TArrayOfString;
  I, Count: Integer;
  Step, Said: String;
begin
  Count := 0;
  for I := 0 to GetArrayLength(Running) - 1 do
    if IsAHub(Running[I]) then begin
      SetArrayLength(Commands, Count + 1);
      Commands[Count] := Running[I].Command;
      Count := Count + 1;
    end;
  Step := 'end --program "' + ExpandConstant('{app}') + '"';
  if Known then begin
    SaveStringsToUTF8File(ExpandConstant('{tmp}\hubs.txt'), Commands, False);
    Step := Step + ' --commands "' + ExpandConstant('{tmp}\hubs.txt') + '"';
  end;
  Result := StepDone(Python, Step, Said);
  { A Hub runs with pythonw.exe, so that one works though python.exe may not. }
  if Hub and not Result and (Said = '') then
    Result := StepDone(ProgramFolder + '\pythonw.exe', Step, Said);
  if Result then
    AddTo(Ended, Said)
  else if Said <> '' then
    Why := Said
  else if not Hub then
    { Python does not run, so it may not be a Hub's either; one that runs all the same keeps the folder from being moved. }
    Result := True
  else
    Why := 'CampusLife가 돌고 있는데, 프로그램이 손상되었거나 실행이 막혀 끝내라고 전할 수 없습니다. 작업 스케줄러에서 ''' + LogonTaskName + '''를 ''사용 안 함''으로 바꾸고 PC를 다시 시작한 뒤 다시 시도해 주세요.';
  if not Result then begin
    AddTo(Why, NothingDeleted);
    AddTo(Why, Ended);
  end;
end;

{ Moves the folder of the old program to MovedFolder, whole. Windows does not rename a folder while a file in it is open, but
  it does while a program runs from it, so that is asked first. If the folder cannot be moved nothing is changed but a Hub
  that was stopped, and Why says what to do. }
function MovedAway(const Python: String; var Why: String): Boolean;
var
  Running: TRunningList;
  Attempt, I: Integer;
  Known, Hub, Other, Hidden, Asked: Boolean;
begin
  Result := not DirExists(ProgramFolder);
  if Result then
    Exit;
  Asked := False;
  for Attempt := 1 to AskTimes do begin
    if Attempt > 1 then
      Sleep(AskAgainMs);
    Known := RunningFromTheFolder(Running);
    Hub := False;
    Other := False;
    Hidden := False;
    for I := 0 to GetArrayLength(Running) - 1 do
      if IsAHub(Running[I]) then
        Hub := True
      else if not MayBeEnded(Running[I]) then
        Other := True;
    for I := 0 to GetArrayLength(Running) - 1 do
      if Running[I].Command = '' then
        Hidden := True;
    if (Hub or (Attempt = 1)) and not HubsEnded(Python, Running, Known, Hub, Why) then
      Exit;
    if not Hub and not Other then begin
      for I := 0 to GetArrayLength(Running) - 1 do
        EndProgram(Running[I].Pid);
      Other := Runs(Interpreter) or Runs(ProgramFolder + '\pythonw.exe');
      Hidden := Other;
      if not Other then begin
        if not NoDataInTheFolder(Why) then
          Exit;
        { Left when an earlier run was cut off after the move; that program is in ProgramFolder again. }
        if DirExists(MovedFolder) then
          DelTree(MovedFolder, True, True, True);
        Result := RenameFile(ProgramFolder, MovedFolder);
        if Result then
          Exit;
      end;
    end;
    { Windows does not say what a program is that runs with more rights, as a Hub does that an administrator's setup started. }
    if Hidden and not Asked then begin
      Asked := True;
      if not HubsEnded(Python, Running, False, False, Why) then
        Exit;
    end;
  end;
  if Hub then
    Why := 'CampusLife가 아직 돌고 있습니다. 명령으로 직접 켠 CampusLife면 그 창에서 끝내고 다시 시도해 주세요.'
  else if Other then
    Why := 'CampusLife 폴더의 프로그램이 아직 돌고 있습니다. 직접 실행한 프로그램이면 끝내고 다시 시도해 주세요.'
  else
    Why := '다른 프로그램이 CampusLife 폴더의 파일을 쓰고 있습니다. 이 폴더를 연 파일 탐색기나 터미널 창이 있으면 닫고 다시 시도해 주세요.';
  Why := Why + ' 그래도 안 되면 PC를 다시 시작한 뒤 다시 해 주세요.';
  AddTo(Why, NothingDeleted);
  AddTo(Why, Ended);
  if GetArrayLength(Running) > 0 then
    Why := Why + NewLines(1) + '돌고 있는 프로그램:' + NewLines(1) + Described(Running);
end;

procedure DeleteMovedFolder;
var
  Attempt: Integer;
begin
  for Attempt := 1 to AskTimes do begin
    if not DirExists(MovedFolder) or DelTree(MovedFolder, True, True, True) then
      Exit;
    Sleep(AskAgainMs);
  end;
  Log('Something is left in ' + MovedFolder);
end;

function AskedToRetry(const Why: String): Boolean;
begin
  Log('Refused: ' + Why);
  Result := SuppressibleMsgBox(Why, mbError, MB_RETRYCANCEL, IDCANCEL) = IDRETRY;
end;

procedure OfferToRemoveOtherTasks(const Listed: String);
var
  Lines, Parts: TArrayOfString;
  I: Integer;
  Said: String;
begin
  Lines := StringSplit(Listed, [#13#10], stExcludeEmpty);
  for I := 0 to GetArrayLength(Lines) - 1 do begin
    Parts := StringSplit(Lines[I], [#9], stAll);
    if SuppressibleMsgBox(Parts[1], mbConfirmation, MB_YESNO, IDNO) = IDYES then begin
      if not StepDone(Interpreter, 'remove-task --name "' + Parts[0] + '"', Said) then
        AddTo(Notes, Said);
    end else
      AddTo(Notes, '작업 스케줄러의 ''' + Parts[0] + ''' 작업은 그대로 두었습니다. 이 작업도 CampusLife를 시작하므로, 필요 없으면 작업 스케줄러에서 지우세요.');
  end;
end;

function SaidOfStep(const Step: String): String;
begin
  case Step of
    'stop': Result := '돌고 있는 CampusLife를 끝내는 중입니다.';
    'init': Result := '자료 폴더를 준비하는 중입니다.';
    'register': Result := '로그온할 때 시작하도록 등록하는 중입니다.';
    'start': Result := 'CampusLife를 시작하는 중입니다.';
  else
    Result := '옛 버전이 남긴 작업을 확인하는 중입니다.';
  end;
end;

function BlockedWords: String;
begin
  Result := '백신이나 Windows의 스마트 앱 컨트롤이 막았을 수 있습니다. PC를 다시 시작한 뒤 설치 프로그램을 다시 실행해 주세요.';
end;

procedure DoSteps;
var
  Steps: TArrayOfString;
  I: Integer;
  Said: String;
begin
  Steps := StringSplit('stop,init,register,start,others', [','], stAll);
  AddTo(Notes, Ended);
  WizardForm.FilenameLabel.Caption := '';
  WizardForm.ProgressGauge.Style := npbstMarquee;
  for I := 0 to GetArrayLength(Steps) - 1 do begin
    WizardForm.StatusLabel.Caption := SaidOfStep(Steps[I]);
    if not StepDone(Interpreter, Steps[I], Said) then begin
      Failure := Said;
      if Failure = '' then
        Failure := '설치한 프로그램이 실행되지 않습니다. ' + BlockedWords;
      FailureCode := FirstStepFailed + I;
      Break;
    end;
    if Steps[I] = 'others' then
      OfferToRemoveOtherTasks(Said)
    else
      AddTo(Notes, Said);
    if Steps[I] = 'register' then
      AddTo(Notes, OnceRegistered);
  end;
  WizardForm.ProgressGauge.Style := npbstNormal;
  if Notes <> '' then
    Log('For the last page: ' + Notes);
  if (FailureCode <> 0) and WizardSilent then
    SuppressibleMsgBox(Failure, mbError, MB_OK, IDOK);
end;

{ ---- Setup ---- }

function InitializeSetup: Boolean;
var
  Installed: String;
  There, Here: Int64;
begin
  Result := True;
  if RegQueryStringValue(HKCU, UninstallKey, 'DisplayVersion', Installed) and StrToVersion(Installed, There) and
    StrToVersion('{#Version}', Here) and (ComparePackedVersion(There, Here) > 0) then begin
    Result := False;
    SuppressibleMsgBox('이 PC에는 더 새로운 CampusLife(' + Installed + ')가 설치되어 있습니다. 이 파일은 옛 버전({#Version})이라 설치하지 않습니다.' + NewLines(2) +
      '새 버전이 바꾼 자료는 옛 버전에서 열 수 없습니다. 지금 버전을 그대로 쓰거나, 더 새로운 설치 파일을 받아 주세요.', mbError, MB_OK, IDOK);
  end;
end;

function UpdateReadyMemo(Space, NewLine, MemoUserInfoInfo, MemoDirInfo, MemoTypeInfo, MemoComponentsInfo, MemoGroupInfo, MemoTasksInfo: String): String;
begin
  Result :=
    '- 이 Windows 사용자에게만 설치합니다. 관리자 권한은 필요 없습니다.' + NewLine +
    '- Windows에 로그온하면 CampusLife가 저절로 시작합니다.' + NewLine +
    '- 저장한 자료가 있으면 그대로 이어서 씁니다.' + NewLine + NewLine +
    '설치 위치:' + NewLine + Space + ExpandConstant('{app}');
end;

{ Where Inno Setup unpacks what goes to the program's folder: the name of the folder stays as it is written in [Files]. }
function NewProgram: String;
begin
  Result := ExpandConstant('{tmp}') + '\{app}\python';
end;

procedure SayWhilePreparing(const Text: String);
begin
  WizardForm.PreparingLabel.Caption := Text;
  WizardForm.PreparingLabel.Visible := True;
  WizardForm.Refresh;
end;

{ Asks with the new program whether what is on this PC lets the installation go on. Changes nothing. }
function MayGoOn(var Why: String): Boolean;
begin
  Result := False;
  SayWhilePreparing('설치할 수 있는지 확인하는 중입니다. 1분쯤 걸릴 수 있습니다.');
  if not FileExists(NewProgram + '\unpacked') then
    try
      Log(Format('%d files unpacked', [ExtractTemporaryFiles('{app}\python\*')]));
      SaveStringToFile(NewProgram + '\unpacked', '', False);
    except
      Why := '설치 파일을 임시 폴더에 풀지 못했습니다. 아무것도 바꾸지 않았습니다. 디스크에 빈 자리가 있는지 확인한 뒤 다시 시도해 주세요. 그래도 안 되면 설치 파일을 다시 받아 주세요.' +
        NewLines(2) + '이유: ' + GetExceptionMessage;
      DelTree(NewProgram, True, True, True);
      Exit;
    end;
  Result := StepDone(NewProgram + '\python.exe', 'look --program "' + ExpandConstant('{app}') + '"', Why);
  if Result then
    OnceRegistered := Why
  else if Why = '' then
    Why := '설치할 프로그램이 이 PC에서 실행되지 않아 설치하지 않았습니다. 아무것도 바꾸지 않았습니다. ' + BlockedWords;
end;

function OldProgramGone(var Why: String): Boolean;
begin
  if DirExists(ProgramFolder) then
    SayWhilePreparing('돌고 있는 CampusLife를 끝내는 중입니다. 1분 넘게 걸릴 수 있습니다.');
  Result := MovedAway(NewProgram + '\python.exe', Why);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  if not SameText(ExpandConstant('{app}'), ExpandConstant('{localappdata}\Programs\CampusLife')) then begin
    Result := 'CampusLife는 정해진 폴더에만 설치합니다. 설치 폴더를 정하는 옵션(/DIR) 없이 다시 실행해 주세요. 아무것도 바꾸지 않았습니다.' + NewLines(2) +
      '정해진 폴더: ' + ExpandConstant('{localappdata}\Programs\CampusLife');
    Log('Refused: ' + Result);
    Exit;
  end;
  while not (NoDataInTheFolder(Result) and MayGoOn(Result) and OldProgramGone(Result)) do
    if not AskedToRetry(Result) then
      Exit;
  Result := '';
  DeleteMovedFolder;
  DelTree(NewProgram, True, True, True);
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
    DoSteps;
end;

procedure ShowOnTheLastPage(const Text: String; const Height: Integer);
begin
  NotesMemo := TNewMemo.Create(WizardForm);
  NotesMemo.Parent := WizardForm.FinishedPage;
  NotesMemo.Left := WizardForm.FinishedLabel.Left;
  NotesMemo.Top := WizardForm.FinishedLabel.Top + WizardForm.FinishedLabel.Height + ScaleY(8);
  NotesMemo.Width := WizardForm.FinishedLabel.Width;
  NotesMemo.Height := Height;
  NotesMemo.ReadOnly := True;
  NotesMemo.WordWrap := True;
  NotesMemo.ScrollBars := ssVertical;
  NotesMemo.Text := Text;
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if CurPageID <> wpFinished then
    Exit;
  if FailureCode <> 0 then begin
    WizardForm.FinishedHeadingLabel.Caption := '설치를 마치지 못했습니다';
    WizardForm.FinishedLabel.Caption := '저장한 자료는 지우지 않았습니다. 아래를 읽고 그대로 해 주세요.';
    WizardForm.FinishedLabel.AdjustHeight;
    AddTo(Failure, Notes);
    ShowOnTheLastPage(Failure, WizardForm.FinishedPage.Height - WizardForm.FinishedLabel.Top - WizardForm.FinishedLabel.Height - ScaleY(24));
    Exit;
  end;
  if Notes = '' then
    WizardForm.FinishedLabel.Caption := 'Windows에 로그온하면 저절로 시작합니다. 화면은 시작 메뉴의 CampusLife로 언제든지 열 수 있습니다.'
  else
    WizardForm.FinishedLabel.Caption := '화면은 시작 메뉴의 CampusLife로 언제든지 열 수 있습니다.';
  WizardForm.FinishedLabel.AdjustHeight;
  WizardForm.RunList.Top := WizardForm.FinishedLabel.Top + WizardForm.FinishedLabel.Height + ScaleY(16);
  if Notes <> '' then begin
    ShowOnTheLastPage(Notes, ScaleY(170));
    WizardForm.RunList.Top := NotesMemo.Top + NotesMemo.Height + ScaleY(12);
  end;
end;

function GetCustomSetupExitCode: Integer;
begin
  Result := FailureCode;
end;

{ ---- Uninstall ---- }

{ What the step `leave` does and says, where Python does not run. }
procedure LeaveWithoutTheProgram;
var
  Tasks: TTaskList;
  Commands, Kept: String;
  I: Integer;
begin
  if not TasksOfThisProgram(Tasks) then
    Kept := '''' + LogonTaskName + '''';
  for I := 0 to GetArrayLength(Tasks) - 1 do begin
    { The two ways in which the Hub writes the folder that is named anyhow. }
    if (Pos('--root', Tasks[I].Arguments) > 0) and (Pos('--root "' + DataRoot + '" serve', Tasks[I].Arguments) = 0) and
      (Pos('--root ' + DataRoot + ' serve', Tasks[I].Arguments) = 0) then
      Commands := Commands + NewLines(1) + Tasks[I].Arguments;
    if not TaskDeleted(Tasks[I].Name) then begin
      if Kept <> '' then
        Kept := Kept + ', ';
      Kept := Kept + '''' + Tasks[I].Name + '''';
    end;
  end;
  AddTo(Goodbye, '저장한 자료는 지우지 않았습니다. 보통 다음 폴더에 있습니다.' + NewLines(1) + DataRoot);
  if Commands <> '' then
    AddTo(Goodbye, '다음 명령의 --root 뒤에 적힌 폴더에도 자료가 있을 수 있습니다.' + Commands);
  if Kept <> '' then
    AddTo(Goodbye, '로그온할 때 CampusLife를 시작하는 작업을 지우지 못했습니다. 시작 메뉴에서 ''작업 스케줄러''를 열고, 작업 스케줄러 라이브러리에 ' + Kept + '가 있으면 지워 주세요.');
  AddTo(Goodbye, '휴대폰이나 태블릿을 연결하려고 Tailscale을 켜 두었다면, 그 연결은 Tailscale에 남아 있습니다. 끄려면 시작 메뉴에서 ''터미널''을 열고 다음 한 줄을 넣은 뒤 Enter를 누르세요.' +
    NewLines(1) + 'tailscale serve --https=443 off');
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  Why, Said: String;
begin
  if CurUninstallStep = usUninstall then begin
    while not (NoDataInTheFolder(Why) and MovedAway(Interpreter, Why)) do
      if not AskedToRetry('CampusLife를 제거하지 못했습니다.' + NewLines(2) + Why) then
        Abort;
    if StepDone(MovedFolder + '\python.exe', 'leave --program "' + ExpandConstant('{app}') + '"', Said) then
      AddTo(Goodbye, Said)
    else
      LeaveWithoutTheProgram;
    AddTo(Goodbye, Ended);
    Log(Goodbye);
    DeleteMovedFolder;
  end;
  if (CurUninstallStep = usDone) and (Goodbye <> '') then
    SuppressibleMsgBox(Goodbye, mbInformation, MB_OK, IDOK);
end;
