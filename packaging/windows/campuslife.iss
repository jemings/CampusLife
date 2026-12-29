; The Windows setup of the Hub (#286). build.py compiles it and gives it Version, Program (the folder to install) and Pictures.
;
; It installs for the user who runs it, without administrator rights. An update takes the whole old program away first and
; then copies the new one, so that no module of the old version is left; the data root is touched by the Hub's own commands
; only. Exit codes beside Inno Setup's: 1 an older setup over a newer version, 7 the old program could not be taken away and
; nothing was changed, 101 and on the step of Steps() that failed.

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
  FirstStepFailed = 101;

type
  TRunning = record
    Pid: Integer;
    Path: String;
    Command: String;
  end;
  TRunningList = array of TRunning;

var
  Failure: String;
  FailureCode: Integer;
  Notes: String;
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
  Result := (Pos('-m campuslife_hub.cli ', Program_.Command) > 0) and (Pos(' serve', Program_.Command) > 0);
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

{ Moves the folder of the old program to MovedFolder, whole. Windows does not rename a folder while a file in it is open, but
  it does while a program runs from it, so that is asked first. If the folder cannot be moved nothing is changed but a Hub
  that was stopped, and Why says what to do. }
function MovedAway(var Why: String): Boolean;
var
  Running: TRunningList;
  Attempt, I, Code: Integer;
  Hub, Other: Boolean;
begin
  Result := not DirExists(ProgramFolder);
  if Result then
    Exit;
  if FileExists(Interpreter) then begin
    if ExecAndLogOutput(Interpreter, '-I -m campuslife_hub.cli stop --wait', ExpandConstant('{tmp}'), SW_SHOWNORMAL, ewWaitUntilTerminated, Code, nil) then
      Log(Format('stop --wait exited %d', [Code]))
    else
      Log('stop --wait did not run: ' + SysErrorMessage(Code));
  end;
  { Left when an earlier run was cut off after the move; that program is in ProgramFolder again. }
  if DirExists(MovedFolder) then
    DelTree(MovedFolder, True, True, True);
  for Attempt := 1 to AskTimes do begin
    if Attempt > 1 then
      Sleep(AskAgainMs);
    RunningFromTheFolder(Running);
    Hub := False;
    Other := False;
    for I := 0 to GetArrayLength(Running) - 1 do
      if IsAHub(Running[I]) then
        Hub := True
      else if not MayBeEnded(Running[I]) then
        Other := True;
    if not Hub and not Other then begin
      for I := 0 to GetArrayLength(Running) - 1 do
        EndProgram(Running[I].Pid);
      Other := Runs(Interpreter) or Runs(ProgramFolder + '\pythonw.exe');
      Result := not Other and RenameFile(ProgramFolder, MovedFolder);
      if Result then
        Exit;
    end;
  end;
  if Hub then
    Why := '돌고 있는 CampusLife가 끝나지 않습니다. 하던 일을 마치는 중일 수 있습니다. 잠시 뒤 다시 시도해 주세요.'
  else if Other then
    Why := 'CampusLife 폴더의 프로그램이 아직 돌고 있습니다. 직접 실행한 프로그램이면 끝내고 다시 시도해 주세요.'
  else
    Why := '다른 프로그램이 CampusLife 폴더의 파일을 쓰고 있습니다. 이 폴더를 연 파일 탐색기나 터미널 창이 있으면 닫고 다시 시도해 주세요.';
  Why := Why + ' 그래도 안 되면 PC를 다시 시작한 뒤 다시 해 주세요.' + NewLines(2) +
    '아무것도 지우지 않았습니다. 지금 있는 CampusLife는 그대로이고, 시작 메뉴에서 열어 계속 쓸 수 있습니다.' + NewLines(2) +
    '폴더: ' + ExpandConstant('{app}');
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

{ ---- the steps the installed Hub does (campuslife_hub.setup_steps) ---- }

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

{ Whether the step was done; Said is what the user is to know, or why it failed. }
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
      SW_SHOWNORMAL, ewWaitUntilTerminated, Code, nil);
  except
    Ran := False;
    Log(GetExceptionMessage);
  end;
  Said := LoadText(SayTo);
  Result := Ran and (Code = 0) and FileExists(SayTo);
  if not Result and (Said = '') then
    Said := '설치한 프로그램이 실행되지 않습니다. 백신이나 Windows의 스마트 앱 컨트롤이 막았을 수 있습니다. PC를 다시 시작한 뒤 설치 프로그램을 다시 실행해 주세요.' +
      NewLines(2) + Format('이유: %s, 단계 %s, 코드 %d', [Python, Step, Code]);
  if Said <> '' then
    Log(Said);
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
    'look': Result := '지금 있는 설정을 확인하는 중입니다.';
    'stop': Result := '돌고 있는 CampusLife를 끝내는 중입니다.';
    'init': Result := '자료 폴더를 준비하는 중입니다.';
    'register': Result := '로그온할 때 시작하도록 등록하는 중입니다.';
    'start': Result := 'CampusLife를 시작하는 중입니다.';
  else
    Result := '옛 버전이 남긴 작업을 확인하는 중입니다.';
  end;
end;

procedure DoSteps;
var
  Steps: TArrayOfString;
  I: Integer;
  Said: String;
begin
  Steps := StringSplit('look,stop,init,register,start,others', [','], stAll);
  WizardForm.FilenameLabel.Caption := '';
  WizardForm.ProgressGauge.Style := npbstMarquee;
  for I := 0 to GetArrayLength(Steps) - 1 do begin
    WizardForm.StatusLabel.Caption := SaidOfStep(Steps[I]);
    if not StepDone(Interpreter, Steps[I], Said) then begin
      Failure := Said;
      FailureCode := FirstStepFailed + I;
      Break;
    end;
    if Steps[I] = 'others' then
      OfferToRemoveOtherTasks(Said)
    else
      AddTo(Notes, Said);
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

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  if DirExists(ProgramFolder) then begin
    WizardForm.PreparingLabel.Caption := '돌고 있는 CampusLife를 끝내는 중입니다. 1분 넘게 걸릴 수 있습니다.';
    WizardForm.PreparingLabel.Visible := True;
    WizardForm.Refresh;
  end;
  while not MovedAway(Result) do
    if not AskedToRetry(Result) then
      Exit;
  Result := '';
  DeleteMovedFolder;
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

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  Python, Why, Said: String;
begin
  if CurUninstallStep = usUninstall then begin
    while not MovedAway(Why) do
      if not AskedToRetry('CampusLife를 제거하지 못했습니다.' + NewLines(2) + Why) then
        Abort;
    Python := MovedFolder + '\python.exe';
    if FileExists(Python) then begin
      if not StepDone(Python, 'unregister --launcher "' + ProgramFolder + '\pythonw.exe"', Said) then
        AddTo(Goodbye, Said);
      if StepDone(Python, 'goodbye', Said) then
        AddTo(Goodbye, Said);
    end;
    if Goodbye = '' then
      Goodbye := '저장한 자료는 지우지 않았습니다. 보통 다음 폴더에 있습니다.' + NewLines(1) + ExpandConstant('{localappdata}\CampusLife');
    DeleteMovedFolder;
  end;
  if (CurUninstallStep = usDone) and (Goodbye <> '') then
    SuppressibleMsgBox(Goodbye, mbInformation, MB_OK, IDOK);
end;
