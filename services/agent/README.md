# CampusLife Hub (`services/agent`)

Windows 11 노트북에서 도는 CampusLife의 유일한 원천 저장소(Hub)입니다. 이 문서는 설치·업데이트·제거와 운영 방법을 적습니다. 설계는 [ARCHITECTURE §2·§6](../../docs/ARCHITECTURE.md)과 [DECISIONS](../../docs/DECISIONS.md)(D16, #2 Hub 코어 결정)을 봅니다.

보통은 설치 파일로 설치합니다(아래 "설치 파일로 설치"). git checkout으로 설치하는 것은 개발자의 방법입니다. 명령은 모두 `campuslife-hub`이고(checkout에서는 이 폴더에서 `uv run campuslife-hub …`, 설치 파일로 설치했으면 아래 "설치한 Hub의 명령"), `campuslife-hub --help`와 `campuslife-hub <명령> --help`가 옵션을 보여 줍니다. 아래 예시는 PowerShell 기준입니다. 괄호 안 번호는 DECISIONS의 결정이고, E·U 번호는 D21(#2 Hub 코어) 안의 번호입니다.

Hub의 버전은 저장소 루트의 `VERSION`에 있고 Android 앱과 함께 씁니다. 올리는 방법은 [루트 README의 "버전"](../../README.md#버전)에 있습니다. `hatch_version.py`가 빌드할 때 그 파일을 읽고, `uv sync`·`uv run`은 `VERSION`만 바뀌어도 새 버전으로 다시 설치합니다.

## 설치 파일로 설치

`CampusLife-Setup.exe` 하나로 설치와 업데이트를 합니다(#286, [D45](../../docs/DECISIONS.md)). x64 Windows가 필요합니다. git, Python, 관리자 권한은 필요 없고, 설치하는 동안 내려받는 것도 없습니다. 아직 게시한 릴리스가 없으므로(#290) 파일은 아래 ["설치 파일 만들기"](#설치-파일-만들기)대로 만듭니다.

1. 설치 파일을 실행하고 **설치**를 누릅니다. `%LOCALAPPDATA%\Programs\CampusLife`에 이 사용자만 쓰도록 설치하고, data root를 만들고, 로그온할 때 시작하도록 등록하고, Hub를 시작합니다.
2. 마지막 화면에서 **마침**을 누르면 브라우저로 로컬 UI가 열립니다. 그다음부터는 시작 메뉴의 **CampusLife**로 엽니다. 휴대폰과 태블릿은 [휴대폰 연결](#휴대폰-연결-d46) 화면에서 준비합니다.
3. 마지막 화면이 "설치를 마치지 못했습니다"이면 이유와 할 일이 그 화면에 있습니다. 설치 파일을 다시 실행하면 어디서 끊겼든 이어집니다.

- **서명이 없습니다.** [Microsoft의 문서](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation)에 따르면 서명이 없는 파일에는 SmartScreen의 "Windows protected your PC"가 나오고, "Run anyway"를 골라야 실행됩니다. 인터넷에서 받은 파일로 표시해 실행해 보니(CI의 Windows Server 2025) 이 창에는 처음에 "Don't run"과 "More info"만 보였습니다. Windows 11의 스마트 앱 컨트롤이 켜져 있으면 막히고, [이 앱만 허용하는 방법은 없습니다](https://support.microsoft.com/ko-kr/topic/스마트-앱-컨트롤-faq-285ea03d-fa88-4d56-882e-6698afdb7003).
- **업데이트:** 새 설치 파일을 실행합니다. 도는 Hub를 끝내고, 옛 프로그램을 통째로 치운 뒤 새 프로그램을 넣고, DB를 옮기고, 다시 시작합니다. 자료, `serve.json`, 꺼 둔 자동 시작은 그대로입니다. 먼저 [백업](#백업-u1-u3-e20)합니다. 설치해도 되는지는 무엇을 멈추거나 바꾸기 전에 확인하므로, 이때 거부하면 도는 Hub도 그대로입니다. Hub가 끝나지 않거나 폴더의 파일을 다른 프로그램이 쓰고 있으면 아무것도 지우지 않고 무엇을 닫을지 말합니다. 옛 설치 파일은 새 버전 위에 설치되지 않습니다. 자동 시작은 작업 스케줄러에서 **끕니다**. 작업을 지웠으면 업데이트가 다시 만들고, 마지막 화면이 그 사실과 끄는 방법을 말합니다.
- **폴더는 하나입니다.** `/DIR`로 다른 폴더를 주면 바꾸는 것 없이 거부합니다. 프로그램 폴더 안 어디에든 자료(data root, 백업, DB 사본, 그 일부)가 있으면 업데이트와 제거가 그것까지 지우게 되므로, 둘 다 무엇을 멈추기 전에 거부하고 옮길 폴더와 방법을 말합니다. 쓰는 자료는 통째로 옮기고, 옮긴 곳을 `CAMPUSLIFE_ROOT`에 적고, 다시 로그온한 뒤 설치 파일을 다시 실행합니다. 백업과 옛 자료는 통째로 옮기기만 합니다. 설치 파일이 자료를 대신 옮기지는 않습니다.
- **기본이 아닌 data root:** 사용자 환경 변수 `CAMPUSLIFE_ROOT`에 적고 다시 로그온합니다. 시작 메뉴의 CampusLife와 설치 파일은 `CAMPUSLIFE_ROOT`가 없으면 기본 폴더를 봅니다. 작업 `CampusLife Hub`가 다른 data root의 것이면 설치 파일은 아무것도 바꾸지 않고 멈춥니다. 다만 그 폴더에 남은 자료가 없고 `CAMPUSLIFE_ROOT`에 적은 곳에 DB가 있으면, 옵션을 이어 작업을 바꿔 쓰고 마지막 화면에서 말합니다. 그 폴더에 일부(`database`, `blobs`, 옮긴 곳에 없는 `serve.json`이나 `provider-keys`)가 남아 있으면 멈추고 남은 것을 말합니다. 명령으로 직접 켠 다른 data root의 Hub는 `stop --wait`로 끝내고, 다시 시작하지 않았다고 말합니다.
- **git checkout에서 옮기기:** 그대로 설치 파일을 실행합니다. checkout의 Hub를 끝내고, 같은 data root를 이어 쓰고, 작업 `CampusLife Hub`를 바꿔 쓰며 그 옵션을 `serve.json`으로 옮깁니다. 이름이 다른 작업은 지울지 묻습니다. 기본이 아닌 data root를 쓰면 먼저 `CAMPUSLIFE_ROOT`를 적습니다.
- **제거:** Windows 설정의 **설치된 앱**에서 CampusLife를 제거합니다. 이 프로그램으로 도는 Hub를 data root가 무엇이든 모두 끝내고, 이 프로그램을 실행하는 작업, 시작 메뉴, 프로그램 폴더를 지웁니다. data root는 남기고, 지운 작업들의 것까지 그 위치를 모두 말합니다. 끝나지 않는 Hub나 쓰는 중인 파일이 있으면 아무것도 지우지 않고 멈춥니다. 프로그램이 손상되어 실행되지 않아도 제거할 수 있습니다. 지우지 못한 작업이 있으면 직접 지우는 방법을 말합니다. `tailscale serve`는 남으므로 쓰지 않으면 `tailscale serve --https=443 off`로 끕니다.
- **되돌리기:** 옛 설치 파일은 새 버전을 거부하므로 먼저 제거하고 옛 설치 파일을 실행합니다. 새 버전이 DB를 옮겼으면 옛 버전은 `init`에서 멈춥니다. 자료는 아래 ["되돌리기"](#되돌리기)의 순서로 돌립니다.

### 설치한 Hub의 명령

이 문서의 `uv run campuslife-hub <명령>` 대신 PowerShell에서 다음을 씁니다.

```powershell
& "$env:LOCALAPPDATA\Programs\CampusLife\python\python.exe" -I -m campuslife_hub.cli <명령>
```

작업 디렉터리를 프로그램 폴더 안에 두지 않습니다. 그 창이 열려 있는 동안 업데이트할 수 없습니다.

### 조용히 설치하기

```powershell
(Start-Process -Wait -PassThru .\CampusLife-Setup.exe "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /LOG=`"$env:TEMP\campuslife-setup.log`"").ExitCode
```

| 종료 코드 | 뜻 |
|---|---|
| 0 | 설치했고 Hub가 답함 |
| 1 | 더 새 버전이 설치되어 있음. 바꾼 것이 없음 |
| 7 | 거부함. 옛 프로그램은 그대로임. Hub도 그대로인 예: 다른 설치 폴더, 프로그램 폴더 안의 자료, 이 PC에서 실행되지 않는 새 프로그램, 작업 스케줄러의 작업(다른 data root, 서로 다른 옵션, 답이 없음 등), 동기화 폴더의 data root. Hub는 멈췄을 수 있는 예: 끝나지 않는 Hub, 폴더를 쓰는 프로그램. 이유는 늘 로그에 있음 |
| 102~106 | 프로그램은 설치했으나 단계가 실패함: 102 옛 Hub 끝내기, 103 `init`, 104 작업 등록, 105 Hub 시작, 106 다른 작업 확인 |

이유는 로그에 한국어로 있습니다. 이름이 다른 작업은 지우지 않고 로그에만 적습니다. 제거는 `unins000.exe`에 같은 옵션을 주고, 거부하면 1로 끝납니다. `/LOG`를 주지 않은 로그는 `%TEMP%`의 `Setup Log …txt`와 `Uninstall Log …txt`입니다.

### 설치 파일 만들기

Windows에서 저장소 루트의 명령 하나입니다. 다른 준비는 uv뿐입니다.

```powershell
uv run --project packaging/windows --frozen python packaging/windows/build.py
```

`packaging\windows\dist\CampusLife-Setup.exe`가 생깁니다. Python과 Inno Setup은 sha256을 확인하고 `packaging\windows\build`에 받습니다. 둘을 올릴 때는 `build.py`의 URL과 sha256을 함께 바꿉니다. `--only-program`은 설치할 폴더만 만들고, 어느 OS에서나 됩니다. 시험은 `uv run --project packaging/windows --frozen pytest packaging/windows/tests`이고, `CAMPUSLIFE_TRY_SETUP=1`을 주면 Windows 사용자를 만들어 실제로 설치합니다(관리자 권한이 필요하고, 버릴 수 있는 PC에서만). 사람에게 주는 파일은 이렇게 만들지 않고 릴리스 실행이 시험한 그 파일을 씁니다([릴리스 내기](../../docs/RELEASE.md)).

## 준비물 (git checkout)

(선택)이라고 적은 것은 설치 파일로 설치했을 때도 같습니다. 나머지는 git checkout에만 필요합니다.

- Windows 11, Hub를 돌릴 사용자 계정 하나
- [Git](https://git-scm.com/)과 [uv](https://docs.astral.sh/uv/)
- Python 3.12: `uv python install 3.12`로 uv가 관리하는 Python을 설치합니다. python.org 설치본도 됩니다.
  - **Microsoft Store Python은 쓸 수 없습니다.** Store Python은 `%LOCALAPPDATA%` 아래 쓰기를 자기 패키지 폴더로 돌려보내므로, 모든 명령이 이유를 출력하고 거부합니다(E21).
  - Hub는 기동할 때 SQLite 3.35 이상과 FTS5·trigram·`json_extract`·generated column을 검사하고, `secure_delete`를 켜지 못하는 빌드도 포함해 맞지 않으면 이유와 함께 거부합니다(E2).
- (선택) Office·HWP 파일의 열람용 PDF 렌디션(D31). 없으면 이 파일들에 렌디션이 없을 뿐 Hub는 돕니다. Hub는 아래 것을 내려받거나 설치하지 않습니다.
  - [LibreOffice](https://www.libreoffice.org/): DOCX·PPTX·XLSX와 구형 DOC·PPT·XLS를 렌디션합니다. 설치한 뒤 `serve --libreoffice <LibreOffice의 program 폴더에 있는 soffice 경로>`로 가리킵니다. 늘 쓰려면 `settings set`으로 저장합니다(아래 "serve 설정"). Windows에서 `soffice.exe`와 `soffice.com` 가운데 어느 것을 가리켜야 하는지는 [사내] #60이 실제 설치에서 확인한 뒤 여기에 적습니다.
  - [H2Orestart](https://github.com/ebandal/H2Orestart): HWP·HWPX까지 렌디션하려면 이 LibreOffice 확장을 **모든 사용자용으로** 설치합니다(관리자 권한으로 LibreOffice `program` 폴더의 unopkg를 `unopkg add --shared <H2Orestart.oxt>`로 실행). 한 사용자에게만 설치한 확장은 변환에 쓰이지 않습니다. Hub는 시작할 때 soffice와 같은 폴더의 unopkg로 `unopkg list --shared`를 물어 H2Orestart를 찾습니다.
  - Java 런타임(JRE): H2Orestart는 Java 확장이라 LibreOffice가 찾을 수 있는 JRE가 있어야 합니다. Hub는 JRE를 확인하지 않고, 없으면 HWP job이 실패로 끝납니다.
  - 준비가 됐는지는 `campuslife-hub status`의 `tool libreoffice`·`tool h2orestart` 줄이 말합니다.
- (선택) 강의 녹음 전사(D36): [ffmpeg](https://ffmpeg.org/)를 설치하고 `serve --ffmpeg <ffmpeg 경로>`로 가리킵니다. 없으면 녹음이 전사되지 않을 뿐 Hub는 돕니다. AI provider의 키와 설정은 아래 "강의 노트와 AI provider"입니다.

## 설치 (git checkout)

```powershell
git clone https://github.com/jemings/CampusLife.git $HOME\src\CampusLife
cd $HOME\src\CampusLife\services\agent
uv python install 3.12
uv sync --frozen
uv run campuslife-hub init
uv run campuslife-hub autostart register
uv run campuslife-hub open
uv run campuslife-hub status
```

1. checkout은 OneDrive·Dropbox 같은 동기화 폴더 밖에 둡니다(`.venv`가 함께 동기화되지 않게).
2. `uv sync --frozen`은 `uv.lock`대로 `.venv`를 만들고, 그 안에 `campuslife-hub`(콘솔)를 둡니다. `campuslife-hubw`는 옛 버전이 등록한 작업을 위해 함께 들어갑니다.
3. `init`은 data root, DB, Hub 신원(`hub_id`)을 만듭니다. 다시 실행해도 바뀌는 것이 없습니다.
   - 기본 data root는 `%LOCALAPPDATA%\CampusLife`입니다. 다른 곳을 쓰려면 모든 명령에 `campuslife-hub --root D:\CampusLife <명령>`처럼 `--root`를 명령 앞에 주거나, 환경 변수 `CAMPUSLIFE_ROOT`를 둡니다.
   - 동기화 폴더(OneDrive·Dropbox) 아래와 `\\`로 시작하는 드라이브(네트워크 공유 등)는 거부합니다(D2, E23).
4. `autostart register`는 이 사용자가 로그온할 때 Hub를 시작하는 Task Scheduler 작업 `CampusLife Hub`를 등록합니다(E21, D44).
   - 작업은 `.venv\Scripts\pythonw.exe -I -m campuslife_hub.cli --root <data root> serve`를 실행합니다. 콘솔 창이 없으므로 Hub의 로그와, 기동을 거부한 이유(Store Python, 더 새 DB, 맞지 않는 SQLite, 이미 도는 Hub, 쓰고 있는 포트, 동기화 폴더 등)는 `<data root>\logs\hub.log`에 남습니다. 이유가 남는 것은 data root에 Hub(`database\campuslife.sqlite3`)가 있을 때뿐입니다. Hub가 없는 root에는 파일을 만들지 않습니다. 이 파일은 5 MiB가 차면 `hub.log.1`…`hub.log.5`로 밀려나 최대 6개(30 MiB)를 둡니다.
   - 작업이 곧바로 끝났는데 `hub.log`에 이유가 없으면(data root에 Hub가 없는 경우, 로그 폴더를 쓸 수 없는 경우 등) 콘솔에서 같은 명령 `uv run campuslife-hub --root <data root> serve`를 실행해 이유를 봅니다.
   - 시간 제한 없음, 배터리 사용 중에도 시작·유지, 이미 돌고 있으면 새 시작은 무시합니다.
   - 작업에는 등록 시점의 data root만 들어갑니다. serve 옵션은 data root의 `serve.json`에 있고(아래 "serve 설정"), register에 옵션을 주면 거기에 저장합니다. 주지 않은 옵션은 그대로입니다. 작업 이름은 `--name`으로 바꿀 수 있습니다.
   - 옛 버전이 등록한 작업의 옵션은 `serve.json`이 아직 없을 때 한 번 옮깁니다. `open`(Hub를 시작할 때), `settings`, `autostart register` 가운데 먼저 실행한 것이 옮기고, 작업 이름은 무엇이든 됩니다. 이 data root로 `serve`를 실행하는 작업만 봅니다. 작업 스케줄러의 맨 위 폴더에 있는 작업만 찾습니다.
   - `serve`가 받지 않는 옵션이 있거나 작업이 여럿인데 옵션이 서로 다르면(옵션이 없는 작업도 셉니다), 아무것도 바꾸거나 시작하지 않고 작업 이름과 할 일을 말합니다. 꺼 둔 작업의 옵션도 옮깁니다.
   - `serve.json`이 생긴 뒤에는 작업의 옵션을 옮기지 않습니다. `register`는 바꿔 쓴 작업의 옵션 가운데 `serve.json`에 없거나 값이 다른 것을 출력합니다.
   - 옵션이 든 작업이 켜진 채 남아 있으면, 그 작업이 시작한 Hub에서는 작업의 옵션이 `serve.json`보다 먼저입니다. `serve`가 받지 않는 옵션이 들어 있으면 그 작업은 Hub를 시작하지 못합니다. `settings`는 그런 작업이 있는 동안 매번 알려 주고, 끝내는 명령(`autostart register`)을 출력합니다. 꺼 둔 작업은 아무것도 시작하지 않으므로 말하지 않습니다. `register`로 바꿔 쓰면 작업이 켜지고 로그온할 때 Hub를 시작합니다.
   - 다른 data root를 실행하던 작업과 이름이 같으면 바꿔 쓰고, 그 작업이 이제 그 data root의 Hub를 시작하지 않는다고 말합니다.
   - 작업 스케줄러가 답하지 않는데 옵션을 주거나 `serve.json`이 이미 있으면 그대로 등록합니다. 이때 같은 이름의 작업이 있었으면 그 작업은 바뀌고, 준 옵션에도 `serve.json`에도 없던 옵션은 함께 사라진다고 말합니다.
   - 같은 data root를 실행하는 다른 이름의 작업이 있으면 `register`가 그 작업의 옵션과 함께 알려 주고, 지우는 명령을 출력합니다. 스스로 지우지는 않습니다. Hub를 실행하지 않는 작업과 이름이 같으면 덮어쓰지 않고 멈춥니다.
   - `uv run campuslife-hub autostart xml`은 등록할 작업 XML을 출력만 합니다(인코딩 선언 없음). `--out task.xml`을 주면 register가 schtasks에 넘기는 것과 같은 UTF-16 파일을 씁니다.
5. `open`은 도는 Hub가 없으면 시작하고, 답할 때까지 기다렸다가 브라우저로 로컬 UI(127.0.0.1의 admin 포트, 기본 8731)를 1회용 로그인 링크로 엽니다. 이 포트는 `tailscale serve`에 노출하지 않습니다(D5).
   - 시작한 Hub는 이 명령과 터미널을 닫아도 계속 돕니다. 콘솔 창은 없습니다.
   - 최대 180초를 기다립니다. LibreOffice·ffmpeg의 버전을 묻고 업데이트 뒤 DB를 옮기는 시간이 들어 있습니다. 시작하지 못하면 Hub가 말한 이유와 로그 위치를 출력하고 1로 끝납니다. 콘솔 없이(pythonw) 실행했으면 한국어 창으로 보여 줍니다.
   - `--no-browser`는 링크를 출력만 합니다. Hub는 똑같이 시작합니다. 이 옵션은 링크를 어떻게 받을지만 정하기 때문입니다.
6. 로그인은 12시간 뒤에 끝납니다. 그러면 `open`을 다시 실행합니다.
7. 휴대폰·태블릿이 Hub에 닿도록 로컬 UI의 [휴대폰 연결](#휴대폰-연결-d46)을 끝까지 마칩니다. 마치기 전에는 장치를 추가할 수 없습니다([장치](#장치-d6-d23)).

**한계(D16):** 재부팅 뒤 사용자가 로그인하기 전에는 Hub가 없습니다. 노트북이 잠자거나 꺼져 있는 동안에도 Hub는 멈추고, 각 클라이언트는 Outbox에 쌓았다가 Hub가 돌아오면 다시 보냅니다. 알림은 각 클라이언트가 로컬에서 예약하므로 Hub와 관계없이 울립니다(D19). 실기기에서의 로그온 자동 시작과 장시간 생존은 #14가 확인합니다.

## 업데이트 (git checkout)

```powershell
cd $HOME\src\CampusLife\services\agent
uv run campuslife-hub backup --to E:\CampusLifeBackup
uv run campuslife-hub stop --wait
git pull --ff-only
uv sync --frozen
uv run campuslife-hub autostart register
uv run campuslife-hub open
```

- 업데이트 전에 백업합니다. 새 코드는 Hub가 열 때 DB를 새 스키마로 옮기고(E3), DB가 코드보다 새로우면 옛 코드는 기동을 거부합니다. 되돌리는 방법은 아래 "되돌리기"에 있습니다.
- `stop --wait`를 먼저 합니다. 도는 Hub가 `.venv`의 파일을 쥐고 있어 Windows에서는 `uv sync`가 그 파일을 바꾸지 못합니다. 이 명령은 Hub와 Hub가 띄운 프로그램이 모두 끝난 뒤에 돌아오고, 60초 안에 끝나지 않으면 1로 끝납니다. `open`이 띄운 오류 창은 Hub가 아니라서 기다리지 않습니다. 창이 떠 있으면 먼저 닫습니다. `--wait`를 모르는 옛 버전에서 올릴 때는 `stop`을 하고, 작업 관리자에서 `campuslife-hubw.exe`가 사라진 뒤에 다음으로 갑니다.
- **Hub를 먼저, 휴대폰 앱을 나중에 올립니다.** 계약에 새로 생긴 값을 옛 Hub에 보내면 거절되고, Hub는 그 거절을 기억하므로 나중에 Hub를 올려도 같은 기록은 받지 않습니다. 예: 노트의 문제로 카드를 만드는 앱은 `forked_from_block`을 보내므로, 이 field를 아는 Hub가 돈 뒤에 설치합니다(#236, D41).
  - **필기와 필기 이월(#17, D42)도 같습니다.** Hub를 먼저, 이어서 두 앱을 올리고, 필기는 그다음에 시작합니다. 이월은 필기가 있어야 제안되므로, 그렇게 하면 이월을 모르는 앱에 제안이 가지 않습니다. 그런 앱(`6044f394`보다 오래된 것)은 기각만 할 수 있고, 기각한 쌍은 다시 나오지 않습니다. 이미 필기가 있고 `carry_ink`를 모르는 앱이 깔려 있으면 Hub를 `6044f394`로 올리고, 두 앱, 이 Hub의 순서로 합니다. `6044f394`는 이월을 제안하지 않고 수락만 압니다.
- `autostart register`는 옛 버전이 등록한 작업의 옵션을 `serve.json`으로 옮기고 작업에서 뺍니다(D44). 작업을 다른 이름으로 등록했으면 `--name <이름>`을 줍니다. 한 번 한 뒤에는 업데이트마다 할 필요가 없습니다. 하지 않아도 `open`이 옵션을 옮깁니다. 다만 옵션이 든 옛 작업이 켜진 채 남아 있으면 그 작업이 Hub를 시작할 때는 작업의 옵션이 `serve.json`보다 먼저이고, 그동안 `settings`가 매번 알려 줍니다.

### 되돌리기

새 버전이 DB를 옮기기 전에 Hub는 `<data root>\database\campuslife-schema-<N>.sqlite3`에 사본 하나를 둡니다(D44). `<N>`은 사본의 스키마 번호입니다. 이 사본을 여는 것은 마지막 migration 파일(`src\campuslife_hub\migrations`)의 번호가 `<N>`인 버전, 곧 업데이트하기 전 버전입니다. 사본을 만들 디스크 공간이 없으면 DB를 옮기지 않고 이유를 말하며 시작하지 않습니다.

**사본을 제자리에 놓고 바로 Hub를 켜지 않습니다.** 사본의 `epoch`는 업데이트한 Hub와 같습니다. 그 사이 동기화한 장치는 Hub가 옛 상태로 돌아간 것을 모르고, 앞으로 생기는 변경을 건너뜁니다(D3). 새 `epoch`를 주는 명령은 `restore`이고, `restore`는 백업 세대를 받습니다. 그래서 사본을 옛 버전으로 백업한 뒤 새 data root에 복원합니다.

```powershell
uv run campuslife-hub autostart unregister
uv run campuslife-hub stop --wait
git checkout <업데이트 전 커밋>
uv sync --frozen
cd $env:LOCALAPPDATA\CampusLife\database
mkdir ..\after-update
move campuslife.sqlite3* ..\after-update\
move campuslife-schema-<N>.sqlite3 campuslife.sqlite3
cd $HOME\src\CampusLife\services\agent
uv run campuslife-hub backup --to E:\CampusLifeBack
uv run campuslife-hub --root D:\CampusLife-back restore --from E:\CampusLifeBack
```

- `autostart unregister`는 로그온 작업이 옛 `epoch`의 Hub를 시작하지 않게 합니다. 같은 이유로 `backup` 전에는 `open`이나 `serve`를 실행하지 않습니다. 도는 Hub가 있으면 장치가 옛 `epoch`로 동기화합니다.
- `backup`의 폴더는 빈 새 폴더를 씁니다. 복원이 고르는 것은 그 폴더의 가장 최근 세대입니다.
- 그다음은 아래 "복원"과 같습니다. 장치를 다시 승인하고, serve 옵션을 다시 정하고, 새 data root로 작업을 등록합니다. 그 버전에 `settings` 명령이 없으면 `serve.json`도 읽지 않으므로, 옵션을 `autostart register`에 모두 줍니다. 업데이트 뒤에 한 purge는 되돌려지지 않습니다. purge가 사본도 지우므로 사본이 남아 있지 않습니다.
- 사본이 없으면(purge했거나 30일이 지남) 업데이트 전에 한 백업에서 같은 방법으로 복원합니다.
- 잘 돌아온 것을 확인한 뒤 옛 data root를 지웁니다. 개인 자료가 들어 있습니다.

## 제거 (git checkout)

```powershell
cd $HOME\src\CampusLife\services\agent
uv run campuslife-hub stop --wait
uv run campuslife-hub autostart unregister
```

- 그다음 checkout 폴더(`.venv` 포함)를 지웁니다.
- data root(기본 `%LOCALAPPDATA%\CampusLife`)에는 모든 원본 파일과 DB, admin 토큰이 있습니다. 지우면 되돌릴 수 없으니 먼저 백업하고, 데이터를 버릴 때만 지웁니다.
- 백업 드라이브의 세대는 암호화하지 않은 사본입니다(U1). 더 쓰지 않으면 그 폴더를 지우거나 드라이브를 안전한 곳에 둡니다.

## 운영

### 명령

| 명령 | 하는 일 |
|---|---|
| `init` | data root, DB, Hub 신원을 만듦 |
| `serve` | Hub 실행(sync 리스너 `127.0.0.1:8730`, 로컬 UI·admin API `127.0.0.1:8731`, job runner, 1시간마다 정리; `--public-url`, `--dormant-after-days`, `--trash-days`, `--libreoffice PATH`(DOCX·PPTX·XLSX·DOC·PPT·XLS를, H2Orestart가 모든 사용자용으로 설치돼 있으면 HWP·HWPX도 PDF 렌디션으로 바꿀 soffice. 기동 때 `--version`과 같은 폴더 unopkg의 `list --shared`로 확인하고, 없거나 답하지 않으면 그 변환기 없이 돌며 `status`와 로컬 UI가 이유를 한 줄씩 보임), `--ffmpeg PATH`(녹음 세그먼트를 디코드할 ffmpeg. 기동 때 버전을 묻고, 없으면 녹음을 전사하지 않음), `--no-web-snapshots`). 주지 않은 옵션은 `serve.json`에서 읽음. 보통은 작업이나 `open`이 실행함 |
| `open` | 로컬 UI를 1회용 로그인 링크로 엶. 도는 Hub가 없으면 시작함(`--no-browser`는 링크를 출력만) |
| `settings show\|set\|unset` | serve 옵션을 보고, 저장하고, 기본값으로 되돌림(아래 "serve 설정") |
| `import <파일…>` | 파일들을 Capture 하나로 가져옴(`--policy`, `--link item:<id>`) |
| `reprocess --capture <id>` \| `--all` | Capture 하나 또는 전체의 파일을 지금 Hub의 판별기·추출기로 다시 처리(원본은 그대로). 강의 세션에 이어진 녹음·사진은 provider로 다시 보내 전사·사진 읽기·노트의 비용이 다시 듦(확인·예산 적용) |
| `backup --to <폴더>` | 백업 세대 하나를 씀(`--keep N`) |
| `restore --from <폴더>` | 빈 data root에 백업 세대를 복원(`--generation NAME`) |
| `fsck` | 모든 Blob의 해시를 다시 계산하고 누락·손상·고아 Blob을 보고 |
| `status` | 도는 Hub의 job 수, runner 재시작, 마지막 백업과 경고, 장치에 주는 `public_url`, 도구(LibreOffice, H2Orestart, ffmpeg) 준비 여부와 그 이유 |
| `stop` | 도는 Hub를 멈춤. `--wait`는 Hub와 Hub가 띄운 프로그램이 모두 끝난 뒤에 돌아옴(최대 60초, 넘으면 1). `open`의 창은 기다리지 않음. 도는 Hub가 없으면 `--wait`는 성공, 없이는 실패 |
| `ls` | Capture와 Attachment 목록 |
| `autostart xml\|register\|unregister` | 로그온 자동 시작 작업 |
| `devices` | pairing한 장치 목록(id, 플랫폼, 상태, pairing 시각, 마지막 접속, 이름) |
| `revoke <id>` | 장치를 revoke(되돌릴 수 없음). 다음 요청부터 `device_revoked`이고 끝나지 않은 업로드를 지움 |
| `approve <id>` | dormant 장치를 다시 승인. 같은 id와 토큰으로 이어서 동기화함 |
| `provider-key set\|remove <provider>` | AI provider 키를 stdin으로 받아 이 Windows 사용자의 DPAPI로 봉인해 data root에 둠(백업하지 않음), 또는 지움. 잠그지 않으며 도는 Hub는 전송마다 이 파일을 읽음 |
| `tailscale-check` | `tailscale serve`가 sync 리스너만 노출하는지 확인하고 기대 `hub_url`을 출력. 포트와 `public_url`은 플래그(`--sync-port`, `--admin-port`, `--public-url`), 도는 Hub, `serve.json`, 기본값의 순서 |

Hub가 도는 동안 `init`·`import`·`reprocess`·`backup`·`devices`·`revoke`·`approve`는 그 Hub의 admin API를 거치고, Hub가 없으면 직접 data root를 잠그고 씁니다(E11). `restore`는 빈 data root를 잠그고 채우므로 그 root에서 도는 Hub가 없어야 합니다. `status`·`stop`은 도는 Hub가 있어야 합니다. `settings`는 잠그지 않습니다. `ls`·`fsck`는 잠그지 않고 읽기만 합니다(SQLite가 `-wal`·`-shm` 파일을 만들 수는 있음). `tailscale-check`는 data root의 데이터를 바꾸지 않습니다. `--sync-port`, `--admin-port`, `--public-url` 가운데 주지 않은 것은 그 root에서 도는 Hub에게 묻는데, 도는 Hub를 찾을 때 다른 명령처럼 `hub.lock`을 만들거나 멈춘 Hub가 남긴 `admin.port`를 지울 수 있습니다. Hub에게 묻지 못하면(admin 토큰을 읽을 수 없음 등) 그 이유를 `warning:` 한 줄로 알리고 `serve.json`의 값, 없으면 기본값으로 검사를 계속합니다. `serve.json`도 읽지 못하면 그것도 `warning:`으로 알립니다. `public_url`은 기본값이 없으므로 어디에도 없으면 비교하지 않습니다.

CLI 요청은 600초를 기다립니다. 그보다 오래 걸리는 큰 첫 백업이나 큰 import는 CLI가 시간 초과로 끝나도 Hub가 계속 처리합니다. 백업은 `status`의 `backup last`로, import는 `ls`로 끝났는지 확인합니다. 시간 초과 뒤 import를 다시 하면 같은 파일의 Capture가 둘 생깁니다.

### serve 설정 (D44)

serve 옵션 가운데 기본값과 다른 것은 data root의 `serve.json`에 있습니다. 비밀 값은 들어가지 않습니다.

```powershell
uv run campuslife-hub settings set --public-url https://<이름>.<tailnet>.ts.net --ffmpeg "C:\Program Files\ffmpeg\bin\ffmpeg.exe"
uv run campuslife-hub settings show
uv run campuslife-hub settings unset ffmpeg
```

- `set`은 `serve`와 같은 플래그를 받고 같은 검사로 거부합니다. `unset`은 플래그 이름에서 `--`를 뺀 이름(`admin-port`, `web-snapshots` 등)을 받습니다. **도는 Hub는 다음에 시작할 때 따릅니다**: `stop --wait` 뒤에 `open`. 옵션이 든 옛 작업이 켜진 채 남아 있으면 그 작업이 Hub를 시작할 때는 다르고, 명령이 그렇게 알려 줍니다.
- `serve`에 준 플래그는 그 실행에만 듣고 파일을 바꾸지 않습니다. `web-snapshots`를 꺼 두었으면 `serve --web-snapshots`로 한 번만 켭니다.
- `serve`를 직접 실행하면 작업을 보지 않습니다. `serve.json`이 없으면 준 플래그와 기본값으로 돕니다. 옛 작업의 옵션이 필요하면 먼저 `settings show`를 실행합니다.
- 파일을 읽을 수 없거나 플래그가 거부할 값이 있으면 `serve`는 파일, 옵션, 고치는 방법을 말하고 시작하지 않습니다. `settings unset <옵션>`으로 고치거나, 파일을 지웁니다. 파일을 지우면 거기에만 있던 옵션은 모두 사라지고 기본값으로 돌아갑니다. `trash-days`도 30일로 돌아가므로, 더 길게 정해 두었으면 지운 지 30일이 지난 Item이 휴지통에서 완전히 지워집니다. 이 data root를 실행하는 작업에 옵션이 적혀 있으면 `open`, `settings`, `autostart register`가 그 옵션만 다시 옮기고, 작업마다 옵션이 다르거나(옵션이 없는 작업도 셉니다) 읽을 수 없으면 고칠 때까지 멈춥니다. 이 버전이 모르는 옵션은 더 새 버전이 쓴 것으로 보고 그대로 둡니다.
- **백업에 들어가지 않습니다.** 포트, 경로, `public_url`은 이 PC의 것이기 때문입니다. 복원한 data root에는 다시 정합니다.

### 파일 처리 (D26)

- Capture가 들어오면 Hub가 파일마다 형식을 판별(identify)하고, 그 형식을 읽는 추출기(텍스트·Markdown의 `text`, CSV·TSV의 `delimited`, `docx`, `pptx`, `xlsx`, `pdf`, HTML·XHTML의 `html`, 한글 문서의 `hwpx`·`hwp`, 소스 코드·JSON·XML·YAML의 `code`, Jupyter Notebook의 `notebook`, SRT·WebVTT·SAMI 자막의 `subtitles`, MP4·M4A·MOV·AAC·MP3·WAV의 길이와 트랙을 읽는 `media`, ZIP의 멤버 목록과 텍스트 계열 멤버를 읽는 `archive`)로 extraction Artifact를 만듭니다. ZIP 안의 실행 파일(`MZ`·ELF·`#!`)은 목록에 표시만 하고 실행하지 않습니다. 오디오 전사와 영상 프레임은 추출이 아닙니다(#8). 구형 .doc·.ppt·.xls는 읽는 추출기가 없습니다(렌디션은 만듦). PDF는 쪽마다 블록 하나이고, 텍스트 층이 없는 쪽(스캔)은 글 없이 `no_text_layer` 경고와 함께 남아 OCR(#8)을 기다립니다. 열기 비밀번호가 있는 PDF는 `password_required`로 끝나고 비밀번호를 받지 않습니다. 빈 열기 비밀번호로 암호화했거나 권한 플래그만 있는 PDF는 읽습니다. Windows가 `.csv`를 `application/vnd.ms-excel`로 신고해도 CSV로 읽고 형식이 어긋났다고 하지 않습니다. 판별·추출은 Hub 밖 child 프로세스에서 상한 표(FILE-INGESTION §10) 안에서 돌고, 하나가 죽거나 멈춰도 Hub와 다른 파일 처리는 계속됩니다.
- **개발 기기의 core:** `core_pattern`이 파이프 수집기(WSL의 `|/wsl-capture-crash`)이면 core를 내는 신호로 죽는 child는 수집기에 쓰다가 멈춰 timeout으로 셉니다. Hub 자기 extractor child는 Linux에서 dumpable을 꺼 이를 피하지만, soffice·ffmpeg 같은 외부 프로그램은 막을 수 없습니다.
- **한글 문서(D32):**
  - HWPX와 HWP 5를 읽습니다. 개요 수준이 있는 문단만 제목이 되므로, 개요 스타일 없이 쓴 공지는 제목 없이 문단만 남습니다.
  - 표, 각주·미주, 수식(한컴 수식 스크립트), 글상자, 표·그림 캡션은 블록이 됩니다. 머리말·꼬리말·숨은 설명은 빠지고, 그림은 `objects_skipped` 경고로 남습니다.
  - FileHeader의 보호 비트는 공개 스펙에 따라 처리합니다(실제 한컴 저장본으로 하는 확인은 [사내] #60). 암호 문서와 배포용 문서는 `password_required`로 끝납니다. 어느 쪽인지는 실패 이유에 적힙니다. DRM·인증서로 보호한 문서는 `unsupported`입니다. 미리 보기 텍스트로 대신 읽지 않습니다.
  - **HWP 3.x(한글 97 등 옛 버전의 형식)는 읽지 않습니다. 한글에서 HWPX로 저장해 다시 넣으세요.** 실제 HWP 3 파일은 OLE 복합 파일이 아니므로 판별에서 걸러집니다. 그래서 identify job만 남고 extract·render job은 없습니다(렌디션도 없음). **Captures**에는 `its name or declared type says another kind of file than its bytes, which are application/octet-stream`와 `no extractor reads application/octet-stream`가 보입니다(화면 문구는 영어). 버전 3을 적은 OLE 파일은 `unsupported`이고, 실패 이유가 `… only HWP 5: save it as HWPX and add it again`으로 같은 안내를 적습니다.
- **렌디션(D31):** `serve --libreoffice`가 가리키는 LibreOffice가 PPTX·DOCX·XLSX·PPT·DOC·XLS를, H2Orestart가 있으면 HWP·HWPX도 열람용 PDF로 바꿔 rendition Artifact로 둡니다. 슬라이드는 숨김 슬라이드까지 쪽이 되어 슬라이드 N이 N쪽입니다. 매크로는 돌지 않습니다. 변환할 수 없는 파일은 `unsupported`, 도구가 사라졌으면 `needs_conversion`으로 멈추고 고친 뒤 **Jobs**의 Retry로 다시 합니다. LibreOffice나 H2Orestart를 설치·업그레이드하거나 `--libreoffice`를 바꾸면 Hub를 다시 시작해야 반영됩니다. 다시 시작하면 처음 생긴 변환기가 이미 가진 파일을 렌디션하고, 업그레이드로 버전만 바뀐 변환기는 이미 만든 렌디션을 재처리할 때만 새로 만듭니다(옛 렌디션도 남음).
- 로컬 UI의 **Captures**가 파일마다 판별 형식, job 상태와 `outcome_code`, 실패 이유를 보여 줍니다. 이름이 바이트와 다른 형식을 말하거나 읽는 추출기가 없으면 그것도 적습니다. 더 자세한 job 목록은 **Jobs**에 있습니다.
  - 브라우저가 보여 줄 수 있는 그림(JPEG, PNG, GIF, WebP)은 이름 옆의 **보기**로 열고, 이름을 누르면 원본을 내려받습니다. HEIC 같은 그 밖의 형식은 내려받기만 됩니다. 시각은 Asia/Seoul입니다.
  - **이름 없이 온 파일**(휴대폰으로 찍은 사진, 녹음)은 로컬 UI가 `사진 2026-12-30 14.12.33.jpg`처럼 부르고, 내려받는 이름도 같습니다. 무엇인지, 찍은 때(Asia/Seoul), 바이트에서 확인한 형식의 확장자입니다. 같은 초의 것은 찍은 순서로 `(2)`, `(3)`이 붙습니다. 형식을 모르거나 아직 판별하지 않았으면 확장자가 없습니다. 이 이름은 화면에만 있고 저장하거나 기기, provider, 검색 색인에 보내지 않으므로 검색해도 나오지 않습니다(D48).
- 파일의 바이트가 Hub 밖 provider로 나간 적이 있으면 정책 옆에 "N회 전송됨"이 붙습니다. 그 바이트 자체와 그것으로 만든 것(전사, 사진 설명, AI 노트, 추출 본문)을 보낸 외부 전송을 모두 세고, 실패한 전송도 셉니다. Hub 안 provider로 보낸 것은 세지 않습니다. 필기 그림과 읽은 필기의 글은 필기의 전송으로 따로 세고 PDF에는 세지 않습니다("필기 읽기"). 나간 적이 없으면 아무것도 붙지 않습니다(D36, D8).
- **클라우드 전송 막기:** Capture마다 `local_only`나 `blocked`를 골라 그 Capture의 파일 가운데 더 느슨한 것을 그 값으로 조입니다. 결과 화면은 조여진 파일마다 "이미 N회 전송됨(회수 불가)"을, 그 파일의 필기가 나갔으면 "필기는 이미 N회 전송됨(회수 불가)"도 보입니다. 결과 화면은 다시 열어도 같은 내용입니다(보낸 폼을 다시 적용하지 않음). 다만 막기 결과는 90일 동안만 보관되므로, 그보다 오래된 결과 화면이나 다른 화면의 주소는 파일을 지금 값으로만 읽어 "기록 없음"이나 "already"로 보입니다. 화면을 그린 뒤 purge된 파일은 "사라짐"으로 보이고 나머지 파일은 그대로 조여집니다. 이미 나간 것은 provider에서 회수되지 않습니다. 조인 뒤의 전송(그 파일과 그것으로 만든 것)은 gateway가 막고, job은 그대로 둡니다(막힌 job은 **Jobs**에서 `policy_blocked`로 보임). 이미 만든 전사와 AI 노트는 남습니다. 화면을 그린 뒤 다른 곳에서 정책이 바뀐 파일(그 뒤 느슨해진 파일 포함)은 바꾸지 않고 충돌로 남겨 **Conflicts**로 안내합니다. 충돌로 남은 더 엄격한 값은 그 사이에도 전송을 막습니다. 그 충돌을 정리한 뒤의 결과 화면은 충돌 안내 대신 파일의 지금 값을 보입니다. 같은 Capture의 다른 파일은 그대로 조여지고 결과 화면이 둘을 함께 보입니다. 느슨하게 하는 것은 여기서 하지 않습니다(강의 녹음·사진은 세션 화면의 **이 녹음 클라우드 처리 허용**).
- **클라우드 전송 허용:** 강의 세션이 읽는 녹음·사진·파일을 가지지 않은 Capture마다(강의에 이어진 파일 없는 링크도) `local_only`나 `cloud_allowed`를 골라 그 Capture의 파일 가운데 더 엄격한 것을 그 값으로 풉니다. 그 파일의 바이트에 정책이 막아 둔 job(`policy_blocked`)은 다시 돕니다. 다만 같은 바이트를 가진 다른 파일이나 열린 충돌이 더 엄격하거나, job이 계획된 provider가 그 정책을 받지 않거나(Hub 밖 provider는 `cloud_allowed`만) 허용 목록에 없으면 막힌 채 남고, 결과 화면이 파일마다 이유를 보입니다. 확인·설정·예산으로 막힌 job은 건드리지 않습니다. 강의 녹음·사진은 세션 화면의 **이 녹음 클라우드 처리 허용**으로 풉니다(노트를 다시 계획하기 때문). 화면을 그린 뒤 바뀐 파일은 막기와 같이 충돌로 남습니다.
- **과목 기본값:** Item 폼, Suggestion 수락, Conflicts 채택에서 과목의 `default_cloud_policy`를 `cloud_allowed`로 만들려면 **이 과목은 녹음 처리 허용을 확인함** 칸을 체크해야 합니다. 체크하지 않으면 저장되지 않습니다. Inbox의 일괄 수락은 그런 Suggestion을 수락하지 않고 그 화면으로 보냅니다. 같은 편집 화면을 다시 보내면 첫 저장만 남고 그렇다고 말합니다. 확인은 Hub에 남고 과목 화면에 시각이 보입니다. 기본값을 조이면 "기존 자료에는 적용되지 않습니다(D8). Captures에서 막으세요"가 나옵니다. 기본값은 새 파일의 정책, 과목과 강의의 이름, 자기 값이 없는 링크(이미 있는 것도)에 쓰입니다. 이미 있는 파일은 바뀌지 않으므로 Captures의 **클라우드 전송 막기**로 조입니다. 과목 기본값에 더 엄격한 값을 요구하는 충돌이 열려 있으면 정리할 때까지 그 엄격한 값을 씁니다(값을 지우는 것은 `local_only`를 요구한 것으로 봄). 과목과 강의의 이름, 자기 값이 없는 링크, 새로 가져오는 파일에 모두 그렇습니다. Captures는 그런 링크에 `(기본값, 과목 기본값의 열린 충돌)`을 붙입니다. 그 사이에 가져온 파일은 엄격한 값을 저장하므로, 충돌이 풀려도 필요하면 Captures에서 직접 풉니다. 충돌이 열린 동안 그런 링크를 막으면 고른 값과 지금 적용되는 값 가운데 더 엄격한 쪽을 그 링크의 값으로 저장하고, 충돌이 풀려도 그대로 둡니다. 휴대폰과 태블릿은 충돌을 세지 않고 저장된 기본값을 새 파일에 적습니다.
- purge 확인 화면과, 이미 나간 적 있는 바이트를 다시 가져왔을 때의 가져오기 결과도 "이미 N회 전송됨(회수 불가)"을 보입니다. purge는 이 컴퓨터에서만 지우고, 같은 바이트를 다시 들이면 예전 N이 다시 보입니다.
- 가져오기 폼에서 강의 세션을 고르면 가져온 파일이 모두 그 LectureSession에 연결됩니다. CLI는 `import --link item:<id>`입니다.
- **재처리:** Captures의 **Reprocess**(Capture 하나)나 **Reprocess every Capture**, 또는 `campuslife-hub reprocess --capture <id> | --all`. 판별부터 다시 하고 새 Artifact를 만들며, 원본과 옛 Artifact는 그대로 둡니다. **강의 세션에 이어진 Capture의 녹음·사진은 provider로 다시 보내므로 전사·사진 읽기·노트의 비용이 다시 듭니다**(확인과 예산은 그대로 적용, 아래 "강의 노트와 AI provider"). **Reprocess every Capture**와 `--all`은 그런 Capture 모두에 해당합니다. 같은 추출기 버전이면 block id가 같습니다. Hub를 업데이트해 추출기의 버전이 바뀌어도 자동으로 다시 처리하지 않으므로, 새 버전으로 읽히고 싶은 Capture는 재처리합니다. 업데이트로 새 추출기·변환기가 생기면 Hub가 시작할 때, 지금 identify 규칙으로 판별된 파일 가운데 그것이 읽는 파일에 job을 넣습니다(예: `pdf` 추출기가 생긴 업데이트 뒤 첫 시작은 이미 가진 PDF를 모두 읽음). `html` 추출기가 생긴 업데이트 뒤에는 이미 가진 HTML 첨부와 웹 스냅샷을 읽습니다. 그 전에 `text`로 읽혔던 `.xhtml` 첨부는 html extraction이 하나 더 생기고, 옛 text extraction도 남습니다. `hwpx`·`hwp` 추출기가 생긴 업데이트 뒤에는 이미 가진 HWPX·HWP를 읽습니다. `media`·`archive` 추출기가 생긴 업데이트(#13 PR4, 판별 규칙은 그대로) 뒤에는 이미 가진 오디오·비디오 파일과 ZIP을 읽습니다. 다만 루트 항목을 정규형이 아닌 대소문자로 쓴 HWP(`FILEHEADER` 등)를 이전 Hub가 이미 다른 형식(OLE 복합 파일)으로 판별했다면, 그 파일은 재처리해야 HWP로 읽힙니다. 같은 업데이트가 identify 규칙도 바꾸면(예: #6의 `sniff.VERSION` 2, #13의 3) 기존 파일은 이 조건에 들지 않으므로 재처리해야 새 추출기로 읽힙니다(D26). Hub가 돌지 않을 때 실행하면 job만 쌓이고 다음 `serve`에서 돕니다.
- 실패한 job은 **Jobs**의 Retry로 같은 job을 다시 시도합니다. 원본이 purge된 뒤의 job은 Retry가 없습니다.

### 웹 스냅샷 (D30)

- `url`이 있는 Capture(공유한 링크)가 들어오면 Hub가 그 페이지를 한 번 가져와 `web_snapshot` Artifact로 보관하고, 파일처럼 판별·추출합니다(HTML·XHTML은 `html`, 텍스트는 `text`, PDF는 `pdf`). 로컬 UI의 **Captures**는 Capture에 붙은 줄에 가져오기 job과 그 뒤의 판별·추출 job을 보여 줍니다.
- 가져오는 것은 그 URL 하나뿐입니다. 하위 리소스(이미지·CSS·스크립트), robots.txt, 주기적 재수집은 없고, 쿠키·인증 헤더 없이 GET만 보냅니다. 내부 주소(loopback, 사설, tailnet 등)로 가는 URL과 리다이렉트는 거부되고, 프록시 설정은 무시합니다. 자세한 규칙과 상한은 FILE-INGESTION §10입니다.
- 받은 페이지가 있으면 다시 가져오지 않습니다. 재처리는 보관한 페이지를 다시 추출하기만 합니다. 가져오기가 실패한 Capture는 재처리하면 한 번 더 가져옵니다. 스냅샷을 purge하면 그 추출 결과도 지워지고, 재처리해도 다시 가져오지 않습니다. v1에는 "새로 가져오기"가 없습니다.
- 연결 오류·시간 초과·5xx·429는 job runner가 재시도하므로, Hub가 오프라인이면 약 73분 뒤 failed가 됩니다. 허용하지 않는 형식(`application/octet-stream`으로 오는 PDF·HWP 링크 포함), 내부 주소, 32 MiB 초과는 재시도 없이 실패합니다.
- **끄기:** `serve --no-web-snapshots`로 실행하면 아무것도 가져오지 않습니다. 늘 끄려면 `settings set --no-web-snapshots`로 저장합니다. **주의:** GET만으로 소비되는 링크(일회용 로그인, 비밀번호 재설정, 구독 해지 링크)를 공유하면 Hub가 먼저 열어 그 링크가 쓰일 수 있습니다. 이런 링크는 공유하지 않거나 이 옵션으로 끕니다.

### Inbox와 Suggestion 검토 (D28)

- 로컬 UI의 **Inbox**는 열린 Suggestion과 미분류 Capture를 보여 줍니다. 저장된 목록이 아니라 열 때마다 계산하고, 읽음·보관 상태는 없습니다. 위의 all · suggestions · captures로 한쪽만 볼 수 있고, 각 부분은 최근 것부터 200개를 보여 줍니다.
- Suggestion마다 근거를 "p.2", "00:32:10–00:33:05"처럼 글로 적고 원본 내려받기 링크를 붙입니다. **Accept**·**Dismiss**는 그것 하나를, 고른 것들의 **Accept the chosen**·**Dismiss the chosen**은 고른 것 모두에 같은 결정을 하나씩 따로 내리고 다음 화면에 각각의 결과를 적습니다. 하나가 거부돼도 나머지는 결정됩니다.
- **Edit and accept**는 제안의 값을 고쳐 수락합니다. 새 Item이면 제안에 없던 열과 그 kind의 field도 채울 수 있고, 일정 변경이면 바꿀 값만 고칩니다. 비운 칸은 제안값을 그대로 둡니다(열을 지우는 것은 Item 편집 화면의 clear 칸). 계약이 글자로 정한 칸은 친 그대로 쓰고, 그 밖의 칸은 sync와 같은 엄격한 JSON(숫자, true, false, 객체, 목록)으로 읽히면 그 값으로 씁니다. `null`은 열을 지우지 않고 글자로 보내 거부됩니다. NaN·Infinity, double을 넘는 수, 같은 멤버를 두 번 쓴 객체, 64단보다 깊은 중첩은 글자로 보내 거부됩니다. 시각은 Asia/Seoul로 보이고 입력받아 UTC로 저장합니다. 친 시각의 초 이하는 버리고, 고치지 않으면 원래 값을 그대로 둡니다. 1908년 전 Seoul의 평균 태양시(+08:27:52)처럼 오프셋에 초가 있으면 저장한 UTC에도 그 초가 남아, 친 분이 그대로 다시 보입니다. Asia/Seoul로 바꾸면 10000년이 되는 값(`9999-12-31T15:00:00.000Z` 이후)은 UTC 원문 그대로 보이고 글자 칸으로 고칩니다. instant가 되지 않는 시각(없는 날짜, `0001-01-01T08:27`까지)은 거부되고 아무것도 쓰지 않습니다. all_day인 제안(일정 변경이면 그 변경이 정하는 all_day, 없으면 Item의 all_day)의 starts_at·ends_at·due_at은 날짜이므로 `2027-03-16`처럼 날짜만 치면 Asia/Seoul의 그날이고, 다른 시간대는 `{"date": "2027-03-16", "tz": "America/New_York"}` 같은 JSON으로 칩니다. 줄바꿈(CR 포함)이 든 글과 body는 여러 줄 칸으로 보입니다. 브라우저는 NUL을 U+FFFD(�)로 바꿔 보내므로, 그대로 둔 칸은 NUL이 든 원래 값을 그대로 둡니다. kind는 바꿀 수 없습니다. 다른 kind로 만들려면 새 Item 제안의 화면에서 **Make it as another kind**로 그 kind의 새 Item 폼을 엽니다. 제안값이 미리 채워지고(비운 칸은 넣지 않음), Item이 만들어진 뒤 그 근거 파일로 이은 다음 Suggestion을 기각합니다.
- 같은 폼을 다시 보내면(뒤로 가기 뒤 다른 값이어도) 아무것도 쓰지 않고 "이미 보낸 폼"이라고 처음 결과와 함께 적습니다. 다시 보내려면 그 화면을 새로 엽니다.
  - Tag 추가 폼은 Item에 Tag를 붙이는 Relation을 보낸 적이 있으면 아무것도 보내지 않습니다. 처음에 같은 이름의 Tag를 다시 썼더라도, 다른 이름으로 다시 보내 새 Tag가 생기지 않습니다. 처음 보낸 것이 Tag만 만들고 멈췄으면, 다시 보낼 때 그 Tag를 붙입니다.
  - 처음 보낸 것이 Item만 쓰고 멈춘 "항목으로 만들기" 폼은 다시 보내면 남은 근거 Relation을 쓰고 Item 화면으로 갑니다. 다시 보낼 때 고친 kind·제목은 쓰지 않습니다.
  - 일괄 결정은 행마다 결과를 적으므로, 이미 보낸 결정은 그 행에 "sent before"로 나옵니다.
- 수락하면 만든 Item 화면으로 갑니다. Item 화면은 근거와 Tag를 보여 주고, Tag를 더하거나(같은 이름의 Tag는 다시 씀) 뺍니다.
- **필기 이월 (`carry_ink`, D42):** 수락하면 옛 판 PDF의 필기를 새 판의 같은 쪽에 복사하고, 새 판의 필기 화면으로 가는 링크를 보입니다. 옛 판의 필기와 새 판에 이미 있던 필기는 바뀌지 않습니다. 획을 다 지운 필기는 옮기지 않습니다. 카드는 실제로 옮길 쪽 수와 그 가운데 새 판에 이미 필기가 있는 쪽 수를 지금 필기로 세어 말하고, 전에 옮겨 건너뛸 쪽이 있으면 그 수도 말합니다. 새 판의 필기는 전부터 있던 것까지 그 뒤로 옛 판의 정책도 따르고(아래 "필기 읽기"), 카드가 그렇게 말합니다. 쪽 번호만 맞추므로 쪽 안에서 밀린 내용은 알아차리지 못합니다. 고칠 값이 없어 **Edit and accept** 대신 **Open it**이 있습니다.
  - **제안이 뜨는 때:** 새 판이 옛 판의 개정판이라고 확정했고(`supersedes`), 옛 판이 바로 앞 판이며 필기가 있고, 두 문서에서 지금 열리는 PDF의 쪽 수와 모든 쪽의 크기가 같을 때입니다. PPTX와 HWP는 렌디션으로 봅니다. 하나라도 아니게 되면 열린 제안을 거둡니다. 기각한 쌍은 다시 제안하지 않습니다. 견주는 job은 `compare.pages`이고 외부로 보내는 것이 없습니다. 이 job이 끝내 실패하거나 취소되면 **Jobs**에서 Retry할 때까지 그 쌍은 제안하지 않습니다. 나머지 한계는 HARNESS "제안을 내는 때"에 있습니다.
- 미분류 Capture는 **Make an Item of it**으로 제목과 kind를 정해 Item을 만들면 그 Capture를 근거로 이어 Inbox에서 빠집니다. 어떤 Relation이든 Capture, 그 파일, 그 Blob에 닿으면 분류된 것으로 봅니다. 그래서 같은 파일을 가진 다른 Capture도 함께 빠집니다.
- **AI 제안(D36, #8 결정 11·12):** 미분류 Capture의 파일과 링크(가져온 페이지)는 판별·추출이 끝나면 `classify.inbox` job이 추출한 글을 **Providers**의 `generate` 모델로 보내 행사(event)·공지(announcement)·기회(opportunity)·마감을 Inbox 제안으로 냅니다. 스캔한 PDF는 먼저 텍스트 층 없는 쪽을 읽습니다(`ocr.pdf`). 과목을 모르는 마감은 할 일(task)로 제안합니다. 근거는 추출한 블록의 위치이고, 링크는 페이지 안의 문단 경로(`doc_path`)입니다. 제안은 수락하기 전에는 Item이 되지 않고, 기각한 제안은 재처리해도 다시 열리지 않습니다.
  - **정책:** 강의 밖에서 가져온 파일과 링크는 기본값 `local_only`라 Hub 밖 provider로 가지 않고, 그 job은 `blocked`(`policy_blocked`)로 남습니다. **Captures**의 **클라우드 전송 허용**으로 파일을 `cloud_allowed`로 바꾸면 막힌 job이 다시 돕니다. 파일 없는 링크 Capture는 Capture 자신의 정책을 같은 폼으로 바꿉니다(D38). 화면은 그 값이 사용자가 정한 것(명시값)인지 과목·전역 기본값(기본값)인지 보입니다. url과 파일을 함께 가진 Capture는 파일을 허용하면 가져온 페이지의 분류도 다시 돕니다. D8 기본값은 바꾸지 않았습니다.
  - 같은 바이트는 한 번만 보냅니다. 재처리하면 다시 추출한 뒤 한 번 더 보냅니다. 파일명과 URL은 보내지 않습니다.
  - 스캔한 쪽을 읽는 `ocr.pdf`가 막혀 있으면 분류는 그것이 끝날 때까지 기다리고, 허용 뒤 한 번만 나갑니다.
  - 막혀 있던 분류는 돌 때 다시 봅니다. 그 사이 파일을 강의나 과목에 넣었거나 재처리로 읽기가 바뀌었으면 아무것도 보내지 않고 `failed`로 끝나며, Jobs의 error에 까닭이 남습니다.
  - 링크에서 나온 제안을 수락하면 그 링크 Capture도 근거로 이어져 Inbox에서 빠집니다.
  - 그림·음성 메모는 읽지 않고, 단체(organization)·장소·대상 조건은 제안하지 않습니다. 프롬프트 상한(60,000자)과 출력 상한(2,048 토큰)은 측정하지 않은 값입니다([사내] #138).
- 파일을 purge하면 그 파일로 분류됐던 Capture가 Inbox로 돌아오고, 파일이 purge되었다고 적힙니다. Item을 휴지통에 넣어도 그 Item이 근거로 삼은 Capture는 분류된 채로 남습니다.
- 모든 결정과 편집은 sync와 같은 Mutation 적용기를 Hub 자신의 장치로 거칩니다. 같은 폼을 두 번 보내면 두 번째는 `duplicate`로 아무것도 바꾸지 않습니다.

### Item과 Planner (D35)

- **New Item**은 kind를 고른 뒤 그 kind의 폼을 엽니다. 칸은 계약 타입대로 그립니다.
  - 시각은 Asia/Seoul의 `datetime-local`로 받습니다. 폼의 **all day** 링크로 다시 그리면 날짜 칸이고, `2027-03-16`처럼 날짜만 쳐도 됩니다.
  - 알림(`reminders`)은 시각 칸 하나에 하나씩 치고, 빈 칸 하나가 늘 더 있습니다. `<kind>_id`는 그 kind의 Item에서 고르고, enum과 true/false는 고르며, 나머지 글은 친 그대로입니다.
  - 생성 폼에서 비운 칸은 넣지 않습니다. Suggestion에서 미리 채운 값도 지우면 빠집니다.
  - **반복**에 요일, 시작·끝 시각, 첫날과 마지막 날을 치면 회차마다 Item을 하나씩 만듭니다. 회차는 200개까지이고 시각 Item에만 둡니다. 반복과 함께 날짜 칸이나 알림을 치면 거부됩니다.
  - Asia/Seoul이 건너뛴 시각(1948–88년 서머타임 등)을 치면 실제로 저장한 시각을 알려 줍니다.
  - 같은 폼을 다시 보내면 아무것도 더 만들지 않습니다.
- Item 화면의 **Edit**은 바꾼 칸만 보냅니다.
  - 비운 칸은 그대로 두고, 값을 지우려면 그 칸의 clear 상자를 켭니다. 필수 칸과 제목에는 clear 상자가 없습니다.
  - 폼을 연 뒤 다른 기기가 같은 값을 바꿨으면 쓰지 않고 **Conflicts**로 안내합니다.
  - 마감을 옮기면 알림도 같이 옮기는 상자가 켜져 있습니다. 시각 마감은 옮긴 길이만큼, 종일 마감은 Asia/Seoul 날짜 차이만큼 옮깁니다. 종일과 시각 사이를 바꿔 옮길 길이가 없으면 옮기지 않았다고 적습니다.
  - 알림이 마감 뒤에 있으면(종일 마감은 다음 날 00:00부터) Item 화면이 경고합니다.
  - 휴지통에 있는 Item은 고칠 수 없습니다. 먼저 복원합니다.
- **Planner**는 Item의 날짜를 Asia/Seoul의 날짜에 놓아 보입니다. `15:00:00.000Z`는 다음 날이고, 종일 날짜는 tz와 상관없이 그 날짜입니다. Seoul 00:00에 끝나는 시각 일정(예: 22:00–24:00)은 그 전날에만 놓입니다. 날짜가 없는 Item은 나오지 않으므로 검색으로 찾습니다.
  - **Week**(월–일)과 **Month**는 앞뒤로 옮겨 다닙니다. **List**는 일정이 있는 날만 보이고, 기본은 오늘부터 28일, 최대 366일입니다(`/planner?view=list&from=2027-03-01&to=2027-06-30`).
  - 과목의 시간표는 수업마다 보입니다. 접수(opportunity의 시작)는 `opens`로 표시합니다.
  - Week·Month·List 화면 끝에 지금부터 14일 안의 마감과 알림을 보입니다. completed·cancelled인 Item은 뺍니다. Windows의 알림은 이 목록뿐이고 OS 알림은 띄우지 않습니다.
  - 폰과 iPad는 마지막으로 sync한 알림으로 울립니다. 여기서 바꾼 알림은 다음 sync 뒤에 반영됩니다.
  - **Trash**는 휴지통의 Item을 최근에 지운 것부터 200개 보이고, 하나씩 복원합니다.

### 충돌 해소 (D24)

- 로컬 UI의 **Handwriting**이 필기가 있는 PDF를 모두, 마지막에 저장한 것부터 보여 주고, 각각 그 쪽을 필기와 함께 엽니다. **Captures**에서도 필기가 있는 파일 옆의 **필기 N쪽**으로 엽니다. iPad가 꺼져 있어도 됩니다. 그리지 못한 필기나 쪽은 이유를 적고 **다시 그리기**를 둡니다. 필기를 그리는 job은 실패한 것만 **Jobs**에 나옵니다. 여러 장치의 필기는 모두 겹쳐 보이고, 충돌한 필기는 그렇다고 적고 하나씩 따로 볼 수 있습니다. 어느 쪽을 남길지는 iPad에서 고릅니다. 이 화면은 `tailscale serve` 쪽에는 없습니다.
- 로컬 UI의 **Conflicts**는 열린 ConflictRecord를 보여 줍니다. 장치가 보냈지만 Hub가 쓰지 않은 값입니다(그사이 값이 바뀌었거나 대상이 휴지통에 있었음). nav에 열린 수가 나오고, 목록은 최근에 바뀐 것부터 200개입니다.
- **Compare**는 키마다 Hub가 지금 가진 값과 제출된 값을 나란히 보입니다. 키마다 **Keep the Hub’s** 또는 **Take the submitted**를 고르고, Item 본문은 **Write it anew**로 새로 쓸 수도 있습니다. `all_day`·`starts_at`·`due_at`은 함께 고릅니다.
- **Resolve**는 화면을 그릴 때 본 값을 기준으로 씁니다. 그사이 다른 장치가 그 값을 바꿨으면 덮어쓰지 않고 새 충돌로 남기며, 결과 화면이 그 충돌을 링크합니다. 모두 유지하면 아무것도 쓰지 않고 기록만 닫습니다.
- 휴지통의 Item에 값을 채택하면 Item을 먼저 되돌린 뒤 씁니다. 채택한 값으로는 Item이 성립하지 않으면(예: 날짜 없이 `all_day`만) 아무것도 쓰지 않고 Item은 휴지통에 남습니다. 드물게 그사이 다른 변경으로 되돌린 뒤 값을 쓰지 못하면, 결과 화면이 그렇다고 알리고 충돌은 열린 채 남습니다. 모두 유지하면 Item은 휴지통에 남습니다. 대상이 없어졌으면 닫기만 할 수 있습니다.
- 해소도 sync와 같은 Mutation 적용기를 Hub 자신의 장치로 거치고, audit `conflict_resolved`(참조만)를 남깁니다. 같은 폼을 두 번 보내면 두 번째는 아무것도 바꾸지 않습니다.

### 필기 읽기 (D42, #17)

- 로컬 UI의 **Handwriting** 위쪽 **필기 읽기**에서 **읽지 않은 필기 N쪽 읽기**를 누르면 **Providers**의 `see` 모델이 필기를 읽고, 그 글을 **Search**와 **Ask**가 씁니다. 누르기 전의 필기는 검색되지 않습니다. AI 노트와 과제 제안은 필기를 읽지 않습니다.
- **보내는 것:** 필기만 검정으로 그린 그림을 필기마다 한 장, 한 번씩 보냅니다. 쪽의 내용은 보내지 않습니다. 형광펜은 읽지 않고, 형광펜뿐인 쪽은 보내지 않습니다. 충돌한 필기는 각각 읽습니다.
- **비용:** 누르기 전에 쪽 수, 그림 수, provider, 모델, 추정 비용, 이번 달에 쓴 금액을 보입니다. 실제 청구는 추정보다 많을 수 있습니다. 누르면 그 금액으로 그림마다 전송 한 번을 승인하므로 **Approvals**가 다시 묻지 않습니다. 이미 눌렀거나 보인 뒤에 필기나 비용, 정책, provider 설정이 달라졌으면 그 누름은 아무것도 보내지 않고 지금 것을 보입니다. 기다리는 동안 지웠거나 고쳐 쓴 필기도 보내지 않습니다.
- **다시 보내기:** 같은 필기는 저절로 다시 보내지 않습니다. 보냈지만 글을 받지 못한 필기는(글자 없이 그림만 그린 필기도) 까닭과 함께 **읽지 못한 필기 N쪽 다시 읽기**로 따로 보이고, 누르면 비용이 다시 듭니다. 글자 없이 그림만 그린 필기는 다시 보내도 글이 없습니다. 끝까지 읽지 못한 답은 읽은 데까지 남고 "잘린 글입니다"가 보입니다. 백업을 복원하면 백업에 든 필기의 승인을 지우므로, 기다리던 필기는 **Approvals**에서 다시 묻습니다. 백업한 뒤에 이미 보냈을 수 있기 때문이고, **Approvals**와 **Handwriting**이 그렇게 말합니다. 백업한 뒤에 처음 누른 필기는 백업에 기록이 없어 읽지 않은 필기로 보이고, 다시 누르면 비용이 또 듭니다.
- **정책:** Hub 밖 provider에는 필기, 그 PDF, 원본, 그것을 가진 모든 Capture가 `cloud_allowed`일 때만 보냅니다. 필기 이월을 받은 PDF면 옛 판도 그래야 합니다. 옛 판을 purge하면 그때의 정책이 새 판의 필기에 남고, 새 판에 필기가 있으면 purge 화면이 지우기 전에 그 값을 말합니다. 그 옛 판에 앞 판이 또 있으면 앞 판의 정책도 계속 따릅니다. 나중에 느슨하게 할 수 없습니다. 막힌 필기의 쪽 수를 화면이 말하고, provider가 허용 목록에 없어서면 **Providers**를 가리킵니다(키도 있어야 읽습니다). 나중에 정책을 조이면 읽은 글은 검색에 남고, 그 정책이 막는 provider로 보내는 질문에서는 빠집니다.
- **전송 횟수:** 필기가 나간 횟수는 **Handwriting**의 목록과 **Captures**의 "필기 N쪽" 옆, PDF나 그 원본의 purge 화면과 **클라우드 전송 막기**의 결과에 "N회 전송됨"으로 따로 보입니다. PDF의 횟수에는 넣지 않습니다.
- 지우거나 고쳐 쓴 필기의 글은 검색에서 빠지지만 Hub에는 purge할 때까지 남고, 고쳐 쓴 필기는 읽지 않은 필기로 다시 나옵니다. 필기나 PDF를 purge하면 읽은 글도 함께 지웁니다.

### 검색 (D27)

- 로컬 UI의 **Search**는 Item의 제목·본문, 파일명, 추출된 본문, 녹음 전사(transcript), 모델이 읽은 필기(위 "필기 읽기"), AI 노트(lecture_note)의 본문을 찾습니다. 한국어는 단어 안의 어느 부분이든 찾고("자료구조"로 "자료구조를"), 영어와 숫자는 단어 단위로 찾습니다. 대소문자와 라틴 글자의 악센트는 무시합니다. Apple 기기에서 온 NFD 파일명도 NFC 질의로 찾힙니다.
- 따옴표, `*`, `NEAR(`, `col:`, `^`, `AND`·`OR`·`NOT`은 연산자가 아니라 글자로 찾습니다. 질의는 256자, 16단어까지이고 넘으면 거부됩니다.
- 과목, 학기, Tag, kind(`file`은 파일만), 날짜(Asia/Seoul, 양 끝 포함)로 좁힐 수 있고, 여러 개를 고르면 모두 만족하는 것만 나옵니다. 파일은 그 파일이나 Capture가 과목·그 과목의 수업(lecture_session)·Tag가 붙은 Item에 `about`으로 이어져 있을 때 거기에 속합니다. 공유한 링크의 웹 스냅샷은 그 Capture나 함께 공유한 파일(스크린샷 등)이 이어진 곳에 속합니다. 두 과목에서 받은 같은 파일은 두 과목 모두에 나옵니다. 파일의 날짜는 촬영 시각, 없으면 Capture를 받은 시각이고, Item의 날짜는 시작·마감·수업 날짜입니다.
- 결과는 50개까지 보이고, Item 화면이나 원본 내려받기로 이어지며 추출 본문이면 위치(p.2, slide 3 등)를 적습니다. 휴지통의 Item과 purge한 파일은 나오지 않습니다.
- 바뀐 내용은 약 2초 안에 검색에 반영됩니다. 색인은 `<root>/cache/search.sqlite3`에 있는 cache라 백업하지 않습니다. Hub를 멈추고 이 파일을 지우면 다음 시작 때 처음부터 다시 만듭니다.

### 질문 (D27, D8)

- 로컬 UI의 **Ask**는 질문에 파일의 추출 본문, 녹음 전사, 읽은 필기의 글, AI 노트로 답합니다. **Search for**에 적은 낱말(비우면 질문)로 Search와 같이 찾고 같은 필터로 좁힙니다. Search는 모든 낱말이 든 것만 찾으므로, 질문에 조사가 붙은 낱말("연결리스트의")이 있으면 찾을 낱말을 따로 적습니다.
- **provider로 보내는 것:** 질문과, 찾은 결과 가운데 추출 본문·전사·읽은 필기·AI 노트의 블록만입니다. 전사와 AI 노트 블록은 그 녹음·사진의 정책(가장 엄격한 것)을 따르고, 다른 블록처럼 gateway의 판정·확인·예산을 거칩니다. 앞에서부터 8개, 블록마다 4,000자까지입니다. 파일명과 Item의 제목·본문은 보내지 않습니다. 보내는 곳은 generate에 정한 provider 하나이고, Hub 밖 provider의 키는 `provider-key set`으로 둡니다.
- **정책:** 블록마다 그 원본 파일의 `cloud_policy`(여러 파일이면 가장 엄격한 것)를 봅니다. 가져온 페이지의 블록은 그 링크 Capture의 정책을 보므로, Captures에서 링크를 허용하면 그 페이지 글도 보낼 수 있습니다(D38). Hub 밖 provider에는 `cloud_allowed`만, Hub 안 provider에는 `local_only`도 보내고, `blocked`는 어디에도 보내지 않습니다. 뺀 블록 수는 "n개 제외"로 보입니다. 보낼 블록이 하나도 없으면 provider를 부르지 않고 "자료에서 찾지 못함"으로 답합니다. 보내기 직전에 gateway가 정책을 다시 판정하고, audit log에 보낸 것(`provider_send`)과 받은 것(`provider_result`)을 질문의 요청 키 `qa:<uuid>`로 남깁니다.
- **확인과 예산:** 보내기 전에 확인하도록 했거나 이번 달 예산·한 질문의 상한을 넘으면, 확인 화면이 provider·모델·보낼 크기·추정 금액과 승인할 금액(그 질문의 지금까지 지출 + 이번 추정)을 보입니다. 승인하면 같은 질문을 다시 보냅니다. **승인은 그 질문 하나와 화면에 보인 금액에만 걸립니다.** 질문이나 찾을 낱말·필터를 바꾸면 다시 확인을 받고, 그사이 금액이 바뀌었으면 새 금액으로 다시 묻습니다. **Cancel**은 아무것도 보내거나 승인하지 않고 묻기 화면으로 돌아갑니다. provider를 정하지 않았으면 찾기 전에 그 이유를 보이고, 키가 없거나 정책·허용 목록이 막으면 이유만 보이고 끝납니다. 묻는 사이 자료가 purge되면 다시 물어 달라고 합니다. provider가 답하지 않으면 **Ask again**으로 같은 질문을 다시 보냅니다.
- **인용:** 답의 위첨자 번호는 보낸 블록이고, 아래에 그 파일과 위치(p.2, slide 3 등)를 적습니다. 보내지 않은 블록을 가리키는 표식과 모델이 쓴 각주 표식(`[^…]`)은 답에서 빼고 몇 개 뺐는지 적습니다.
- **답은 저장하지 않습니다.** **Note로 저장**을 누르면 질문을 제목, 답을 본문으로 하는 Note가 생기고, 본문의 `[^n]`마다 그 블록의 위치가 Note의 refs에 들어갑니다. 답을 쓸 때 보낸 자료의 목록(인용하지 않은 것도)이 Note에 함께 남아, 그 자료를 purge할 때 이 Note를 찾습니다. 같은 화면에서 두 번 눌러도 Note는 하나입니다. 답은 화면을 닫으면 사라집니다. **근거가 없는 답(확인된 인용이 0개)은 저장하지 않습니다**: "Hub가 확인한 근거가 없습니다"가 보이고 저장 버튼이 없습니다. Hub를 다시 시작하면 이전 답 화면의 저장 버튼은 듣지 않으므로 다시 묻습니다.
- **잘린 답:** 답이 출력 상한이나 provider의 내용 필터 때문에 중간에 끊기면 답 앞과 저장 버튼 앞에 "잘린 답입니다"와 이유가 나오고, 저장한 Note의 본문도 그 줄로 시작합니다. provider가 답하기를 거절했거나 글 없이 끝나도 그 이유를 말합니다. 저절로 다시 보내지 않습니다. 기간 요약도 같습니다. **Ask again**은 질문을 채운 새 질문 화면을 열고, 거기서 물으면 새로 보내므로 확인과 예산도 처음처럼 걸리고 비용도 다시 듭니다. 근거로 쓴 쪽이 잘린 글이면 인용 옆에 "잘린 글입니다"가 보입니다.

### 강의 노트와 AI provider (D36, D8)

강의 세션(lecture_session Item)에 `about`으로 이어진 녹음, 사진, 파일(슬라이드·PDF 같은 자료)로 Hub가 출처가 연결된 AI 노트를 만듭니다. 녹음 세그먼트와 세션에 가져온 오디오 파일(WAV·MP3·AAC·M4A)은 전사하고, 사진과 가져온 그림(JPEG·PNG)은 provider가 읽어 설명을 만들며, 파일은 추출한 본문을 씁니다. 동영상은 전사하지 않습니다. 그것으로 노트와 과제·시험 제안을 한 번에 씁니다. 파일을 다 읽기 전에는 노트를 쓰지 않습니다. 스캔한 PDF처럼 글자 층이 없는 쪽은 그 쪽 그림을 사진처럼 provider가 읽어(OCR, 한 파일에 100쪽까지) 노트와 검색, 근거 열기에 씁니다. 읽은 쪽은 다시 보내지 않습니다. 한 노트의 프롬프트에 들어가는 글에는 상한이 있어 녹음·사진이 먼저 들어가고, 넘친 블록은 노트에 "N개 블록이 들어가지 않음"으로 남습니다. 노트를 다시 만들어도 같은 과제·시험 제안은 하나만 열려 있고, 이미 수락하거나 기각한 것은 다시 제안하지 않습니다. 로컬 UI의 **Lectures**가 세션 목록이고, 세션 화면이 노트, 근거, 처리 상태를 보입니다.

**준비 (한 번)**
1. **ffmpeg:** 녹음을 디코드할 [ffmpeg](https://ffmpeg.org/)를 설치하고 `serve --ffmpeg <ffmpeg.exe 경로>`로 가리킵니다. 늘 쓰려면 `settings set --ffmpeg <경로>`로 저장합니다. Hub는 ffmpeg를 찾거나 내려받지 않고, 시작할 때 버전을 한 번 묻습니다. 준비가 됐는지는 `status`의 `tool ffmpeg` 줄이 말합니다. 없으면 세그먼트 job이 `needs_conversion`으로 멈춥니다. 설치한 뒤 Hub를 다시 시작하고 **Jobs**의 Retry로 다시 시도합니다. 사진에는 ffmpeg가 필요 없습니다. 디코드는 메모리 1 GiB, 스레드 1개, 300 s(측정하지 않은 값) 안에서 돌고, 1시간을 넘게 디코드되는 세그먼트는 거기서 멈추고 거부합니다.
2. **키:** `uv run campuslife-hub provider-key set openai`를 실행하고 키를 칩니다(터미널에서는 화면에 보이지 않고, 파이프로도 넣을 수 있음). 키는 이 Windows 사용자의 DPAPI로 봉인되어 data root의 `provider-keys\openai.key`에 있고, DB·로그·백업에 들어가지 않습니다. 그래서 복원한 Hub에는 키를 다시 넣습니다. 지우려면 `provider-key remove openai`입니다. 도는 Hub는 전송할 때마다 이 파일을 읽으므로 다시 시작하지 않아도 됩니다.
3. **설정:** 로컬 UI의 **Providers**에서 정합니다. 설정은 동기화하지 않는 Hub 로컬 표에 있고 audit하지 않습니다.
   - capability(`transcribe`, `see`, `generate`)마다 provider와 모델 id. 이 Hub의 provider는 `openai` 하나이고 Hub 밖 provider입니다.
   - allow-list: Hub 밖 provider는 여기에 올려야 보냅니다.
   - 단가: 모델마다 단위(`input_tokens`, `output_tokens`, `audio_seconds`, `images`)별 USD. 모르는 칸이 있으면 추정 금액이 "알 수 없음"이고, 그 job은 처음 보낼 때 한 번 확인을 받습니다. 승인한 뒤에는 같은 job의 가격 모르는 전송을 다시 묻지 않습니다(필기 읽기만은 전송마다 묻습니다). **가격 모르는 전송은 월 예산과 job 상한에 걸리지 않습니다.** 지출 합계에는 응답 usage로 계산한 금액이 들어가고(예: 토큰 단가만 채운 모델이 토큰 usage를 돌려줄 때), 그 금액도 모르면 0으로 들어갑니다. 예산을 믿으려면 단가를 모두 채웁니다.
   - 월 예산과 job 하나의 상한, 전역 "보내기 전에 묻기". **월 예산을 정하지 않으면 0으로 봅니다.** 금액이 드는 전송은 모두 승인을 기다립니다. 과목마다 묻게 하려면 그 과목 Item의 **Edit**에서 `confirm_each_send`를 true로 고릅니다(과목 Item 폼에만 있고 **Providers** 화면에는 없음. Android·iPad에는 이 칸이 없습니다).
   - 키 칸은 "저장됨/없음"만 보입니다.
   - **설정을 기다리는 job N개 다시 시도**는 설정이 없어 멈춘(`not_set_up`) job을 다시 시도합니다.

**보내는 것과 정책**
- **녹음과 가져온 오디오:** 세그먼트(약 5분)나 가져온 오디오 파일을 16 kHz mono로 디코드해 가장 조용한 곳에서 30–60초 조각으로 잘라 WAV로 보냅니다. 조각의 시작이 근거 시각의 해상도입니다. 같은 파일은 녹음이든 가져온 것이든 한 번만 보냅니다. 가져온 오디오는 디코드하기 전에 파일 길이로 전체 비용의 예산·확인을 받고, 한 번에 1시간을 넘지 않는 구간씩 디코드합니다. 승인 뒤 다시 돌면 다 들은 구간은 다시 디코드하거나 보내지 않습니다. 6시간(측정하지 않은 값, [사내] #138)보다 긴 파일은 보내지 않고 `unsafe_input`으로 끝나며 노트는 처리 못 한 입력으로 셉니다. 가져온 오디오의 근거는 녹음 위가 아니라 그 파일 안의 시각이고, 녹음 세그먼트와 같은 파일을 같은 세션에 가져오면 녹음으로 읽습니다.
- **사진과 가져온 그림:** 사진, 그리고 세션에 가져온 파일 가운데 바이트로 판별한 JPEG·PNG를 보냅니다. 같은 바이트는 한 번만 봅니다. JPEG은 보내기 전에 디코더가 읽는 JFIF(APP0)와 Adobe 색변환(APP14)만 남기고 APP1(EXIF·XMP·GPS 위치), APP13(IPTC: 도시·작성자), APP2(ICC 색 프로필), 그 밖의 APPn과 주석(COM)을 모두 지웁니다. 사진도 같습니다. 색 프로필이 없으므로 provider는 색을 sRGB로 봅니다. 회전 정보(Orientation)도 함께 사라져 provider가 옆으로 누운 사진을 볼 수 있습니다. PNG는 그림을 그리는 청크(IHDR·PLTE·tRNS·IDAT·IEND)만 남기고 글(tEXt·zTXt·iTXt)·시각(tIME)·EXIF(eXIf) 같은 나머지 청크를 지웁니다. 온전한 PNG가 아니면(CRC, 청크 순서, 픽셀 길이, 청크 65,536개 초과) `corrupt`로 보내지 않습니다. HEIC·HEIF·AVIF는 `needs_conversion`, WEBP는 `unsupported`, 20 MiB 넘는 그림은 `unsafe_input`으로 보내지 않습니다.
- **그림의 시각:** 노트를 쓸 때마다 그림이 찍힌 시각을 계산하고 저장하지 않습니다. 순서는 녹음 중 셔터의 단조 시각(같은 Capture), 기기가 적은 `captured_at`, JPEG EXIF의 `DateTimeOriginal`(오프셋이 없으면 Asia/Seoul)입니다. 녹음 중 찍은 사진은 그 녹음의 시계로 놓여, 녹음 중 벽시계가 바뀌어도 자리가 움직이지 않습니다. 그 밖의 그림은 시각이 세션 녹음 구간 안이면 노트 근거에 녹음 위 자리가 붙고, 밖이면 붙지 않습니다. 시각으로 읽을 수 없는 값(예: 0001년)은 시각이 없는 것으로 봅니다. EXIF나 `low`인 `captured_at`으로 자리가 붙은 그림은 세션 화면에 "시각이 부정확"과 그 파일을 보입니다(기기 화면에는 없음).
- **잘린 답:** 사진 설명이나 스캔한 쪽을 모델이 끝까지 읽지 못하면 읽은 데까지 기록하고, job이 `partial`로 끝나며, 노트에 "잘린 입력 N개"가, 근거와 검색 결과에 "잘린 글입니다"가 보입니다. 잘린 입력으로 쓴 노트가 검색 결과나 Ask의 인용이면 "잘린 입력으로 쓴 노트입니다"가 보입니다. 노트·분류·전사는 잘리면 기록하지 않고 이유와 함께 실패합니다.
- **글 없이 끝난 답(상한·필터·거절):** 저절로 다시 보내지 않습니다. 다시 하는 길은 종류마다 다르고, 모두 비용이 다시 듭니다.
  - **스캔 PDF의 일부 쪽:** 읽은 쪽은 기록합니다. **Captures**, 강의 세션, **Jobs** 화면이 못 읽은 쪽의 번호와 이유를 말하고, **못 읽은 쪽만 다시 읽기**가 그 쪽만 보냅니다(지금 정한 provider와 정책으로, 확인과 예산도 처음처럼). 새로 읽은 글은 앞서 읽은 글에 더해지고, 그때만 그 파일로 만든 노트나 분류가 지금 정한 모델로 다시 만들어집니다(비용). 빈 쪽이거나 읽지 못했거나 막히거나 건너뛰면 앞의 글이 그대로 남고 노트나 분류도 다시 보내지 않습니다. 이 job은 `succeeded`(`partial`)라 Retry가 없습니다. provider가 이어서 실패하면 멈추고 나머지는 보내지 않은 쪽으로 남깁니다(이어서 실패하면 한 번 누를 때 여섯 번까지이고, 읽히는 쪽 사이에 떨어져 있는 나쁜 쪽은 하나에 한 번씩 더 듭니다. 실패한 전송도 추정액으로 예산에 셉니다). 단추를 다시 누르면 보내지 않은 쪽을 먼저, 실패한 쪽을 나중에 보내므로, 나쁜 쪽이 여럿 이어 있으면 여러 번 누르면 됩니다.
    - 시도가 다하도록 답이 없는 쪽은, 같은 job이 다른 쪽을 읽었으면 못 읽은 쪽으로 남고 저절로 다시 보내지 않습니다.
    - 막힌 채로 설정을 바꿔 다시 누르면 앞의 청은 끝나고 새 청만 남습니다.
    - 100쪽을 넘어 보내지 않은 쪽은 "보내지 않은 쪽"으로 따로 보입니다. 보내는 단추는 없습니다.
    - **Reprocess**는 파일을 처음부터 새로 읽습니다. 다시 읽기로 얻은 쪽을 모델이 이번에 거절하면 그 글은 노트와 검색에서 빠지고 단추가 다시 나옵니다.
  - **사진, 모든 쪽을 못 읽은 PDF, 분류, 전사:** job이 이유와 함께 `failed`이고, **Jobs**의 **Retry**가 다시 보냅니다. 전사는 앞서 들은 조각도 다시 보냅니다.
  - **노트:** **Jobs**의 **Retry**나 세션 화면의 다시 만들기.
  - **Ask:** 답 화면의 **Ask again**. **기간 요약:** 요약 화면에서 다시 보냅니다.
- **노트:** 세션의 전사와 사진 설명을 블록마다 4,000자까지 보냅니다. 세션 제목과 과목 이름은 그 과목의 기본 `cloud_policy`가 노트가 가는 provider를 허용할 때만 함께 보내고, 아니면 강의 날짜만 보냅니다. 정하지 않은 과목은 `local_only`로 봅니다. 이름이 막혀도 노트는 쓰입니다. 전사나 파일의 글 안에 적힌 이름과 파일 이름은 그대로 갑니다. 기본값을 바꿔도 이미 만든 노트는 다시 만들지 않습니다.
- **Inbox 제안:** 강의 밖 미분류 Capture의 추출한 글을 보냅니다(위 "Inbox와 Suggestion 검토"의 **AI 제안**).
- **개정판:** 같은 과목의 세션에 가져온 두 파일이 같은 종류(identify)이고 이름이 비슷하며 추출한 글의 낱말 묶음이 절반 이상 겹치면, 처음 공유한 때가 나중인 파일이 앞 파일을 대체한다는(`supersedes`) 제안을 Inbox에 냅니다(같은 파일을 다시 공유해도 새것이 되지 않음). 두 파일을 같은 순간에 처음 공유했으면 어느 쪽이 새것인지 알 수 없으므로 견준 결과만 남기고 제안하지 않습니다. 파일을 다시 읽으면 다시 견주고, 이제 개정판이 아니면 아직 결정하지 않은 옛 제안을 거둡니다. provider로 보내지 않고 Hub 안에서 견줍니다. 문턱값은 측정하지 않은 값입니다([사내] #138).
- **날짜가 다른 같은 과제:** 같은 과목·제목의 과제·시험·행사·기회 제안이 날짜만 다르게 둘 이상 열려 있으면 서로를 짝(`conflicts_with`)으로 가리켜 하나를 고르게 합니다. 수락한 짝도 계속 가리키므로 "다른 쪽을 수락함"이 보입니다. 이미 수락한 항목이 있으면 그 항목의 지금 일정과 견줘, 다르면 짝 대신 일정(시작·끝·마감·종일)을 함께 고치는 제안을 냅니다. 같은 날짜의 열린 제안은 그것으로 대체하고, 사용자가 기각한 날짜는 다시 내지 않습니다. 한 항목을 서로 다른 날짜로 고치는 제안끼리도 짝입니다. 날짜 없는 제안은 짝이 되지 않고, 이미 수락했거나 날짜 있는 제안이 열려 있으면 새로 열지 않으며, 날짜 있는 제안이 오면 그것으로 대체됩니다.
- **정책(D8):** 입력마다 `cloud_policy`(같은 파일을 가진 Attachment가 여럿이면 가장 엄격한 것, 열린 충돌이 더 엄격한 값을 냈으면 그것)를 보내기 직전에 다시 봅니다. Hub 밖 provider에는 `cloud_allowed`만 갑니다. **이 Hub에는 로컬 STT가 없으므로 `local_only`·`blocked` 녹음은 전사되지 않습니다**(미결 O1). 노트에 넣지 못한 입력은 노트가 "n개 제외"로 적고, job이 결과 없이 끝난 입력도 그 수를 적습니다.
- **기록:** 보내기 전에 `provider_send`, 받은 뒤에 `provider_result`(usage, 금액 또는 실패)를 audit log에 남깁니다. 본문은 남기지 않습니다. 텍스트(노트·질문)와 사진 요청에는 `store: false`를 넣습니다. 녹음 전사 요청(전사 endpoint로 보내는 form)에는 그 매개변수가 없으므로, provider가 녹음을 보관하는지는 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)에서 확인합니다.

**세션 화면**
- 로컬 UI 메뉴(nav)에 **Lectures**, **Cards**, **Approvals**(승인을 기다리는 job이 있으면 그 수), **Costs**, **Providers**가 있습니다.
- AI 노트(current 판)와 옛 판 목록, 블록마다의 근거를 보입니다. 근거마다 녹음의 그 구간을 재생하는 플레이어나 사진을 펼칠 수 있습니다. 재생은 `GET /attachments/{id}/media`가 inline으로 보내고, 허용 목록 밖 형식은 415입니다. `/original`은 그대로 내려받기입니다. 실제 Edge에서 m4a·`#t=` 재생은 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)이 확인합니다.
- **Fork into a Note**는 노트를 내 Note로 복사합니다. 각주 `[^n]`마다 근거가 Note의 refs에 들어가고, 이후 편집은 그 Note에만 합니다. Note 화면의 **Cited** 절이 각주마다 그 근거(재생·사진·발췌)를 보입니다. AI 노트가 새로 만들어지면 Note 화면이 "새 버전 있음"과 링크를 보이고, 내 Note는 바뀌지 않습니다.
- **Make cards**는 노트의 질문·퀴즈 가운데 고른 것을 플래시카드로 만듭니다. provider를 부르지 않습니다. 이미 카드로 만든 것은 "already made"로 보이고 처음 선택에서 빠집니다(휴지통에 있는 카드는 세지 않음). 같은 노트의 같은 질문(선택지와 답 포함)이면 같은 카드로 보며, 만든 뒤에 카드를 고치거나 강의의 과목을 바꿔도 알아봅니다. 카드에는 노트의 어느 블록에서 나왔는지(`forked_from_block`)가 남고, 화면에는 나오지 않습니다. 일부러 고르면 하나 더 만듭니다. 화면을 연 뒤 다른 탭에서 만든 것은 건너뛰고 몇 개를 왜 건너뛰었는지 말합니다. 노트를 다시 만들면 새 노트로 보므로 같은 질문도 다시 고를 수 있습니다.
- **다시 만들기**는 노트 job만 다시 돌려 새 노트를 만듭니다. 전사와 사진 읽기는 다시 하지 않지만 노트 전송의 비용은 다시 듭니다. 노트 job이 아직 끝나지 않았거나 막혀 있으면 버튼 대신 그 상태와 할 일(승인, Retry)을 보입니다. 자료를 아직 읽는 중이면 새로 만들지 않고 409로 답합니다. 다 읽으면 노트가 저절로 나오므로, 나오지 않을 때만 다시 누릅니다. 누른 노트가 나가기 전에 자료를 다시 읽어 글이 바뀌거나 없어지면 그 노트는 보내지 않고 끝나고, 남은 글의 노트가 대신 한 번 나갑니다. 자료를 다 읽었는데 글이 하나도 없으면(빈 파일, 아무것도 없는 사진) 노트를 쓰지 않고 버튼 대신 그렇게 말합니다. 읽지 못한 쪽이 있으면 그 수를 말하고, **못 읽은 쪽만 다시 읽기**가 있는 곳을 가리킵니다. 다만 새 노트가 정책에 막혔는데 지금은 보낼 수 있고, 노트가 없거나 있는 노트에 빠진 자료가 있으면(아래 항목) 상태와 버튼이 함께 보입니다. 노트가 provider 설정(키)을 기다리며 막힌 사이 **Providers**에서 다른 provider로 바꿨을 때도 버튼이 함께 보이고, 누르면 지금 provider로 한 번 나갑니다. 누르지 않아도 이 세션에 다음 파일이 오면 지금 provider로 나가고 **비용이 듭니다**. 세션에서 기다리는 노트는 언제나 하나이고, 읽을 새 글이 오면 지금 자료의 노트가 그 자리를 대신합니다(승인을 기다리던 것이면 새 노트의 승인을 다시 묻습니다). 그래서 **Jobs**에서 옛 노트 job을 Retry해도 그 사이 다른 노트가 자리를 대신했으면 보내지 않고 끝납니다. 건너뛰거나 취소했거나 보낸 뒤 실패한 노트는 자리를 대신하지 않으므로, 그때는 Retry한 노트가 나갑니다.
- **노트가 세션보다 좁으면** 화면이 무엇 없이 쓰였는지 한 줄로 말합니다("The note was written without C.txt, which the session has now."). 노트가 읽은 파일 하나를 purge해 앞의 노트가 current가 되었거나, 휴대폰에서 정책을 풀었거나, 새 노트를 건너뛰었거나, 재처리로 다시 읽던 것을 **Jobs**에서 Cancel한 뒤입니다. 읽기가 막 끝나 결과가 기록된 job을 Cancel해도 같습니다(결과는 남고, 노트는 나가지 않음). Cancel은 노트를 보내지 않습니다. 저절로 보내지 않으므로 그 옆의 **다시 만들기**를 누릅니다. 노트가 하나도 남지 않았으면 까닭과 같은 버튼을 보입니다. 노트가 읽은 자료를 재처리했더니 글이 없어졌으면, 그 노트는 그대로 두고 앞의 읽기로 쓰였다고 말합니다("The note was written from a reading of a photo that a later one replaced, and the later one holds no text."). 아직 나가지 않은 노트(승인, 예산, 키, 재시도를 기다리는 것)는 앞의 읽기로 쓰지 않습니다. 재처리가 그 글을 바꾸거나 없애면 보내지 않고 끝납니다. 남은 글이 있으면 세션의 자료를 다 읽은 뒤 그 글의 노트가 대신 나갑니다. 읽던 마지막 자료를 purge해도 같습니다. 그 읽기를 **Jobs**에서 Cancel했거나 자료를 다른 세션으로 옮겼으면 저절로 나가지 않고, **다시 만들기**를 누르거나 이 세션에 다음 파일이 오면 나갑니다.
- **아무것도 읽지 못한 자료**는 노트가 있든 없든 이름과 까닭을 보입니다("Not read: B.txt (its reading was cancelled). To have one read, Reprocess its Capture on the Captures page."). 까닭은 취소, 실패, 건너뜀, 막힘, 읽을 reader가 없음 가운데 하나이고, PDF의 글은 읽었는데 스캔한 쪽만 못 읽었으면 그 쪽의 읽기라고 말합니다. 무엇이 그것을 읽게 하는지는 자료에 따라 다릅니다.
  - 대부분은 **Captures**에서 그 Capture를 Reprocess해야만 읽습니다. **Jobs**에서 읽기를 취소한 자료는 어느 단계에서 멈췄든 그렇습니다. 다시 만들기나 다음 파일은 그것을 읽지 않고, 노트는 그것 없이 나갑니다. Reprocess는 Capture 단위라 같은 Capture의 다른 파일도 다시 읽습니다. 노트가 기다리는데 읽는 것이 없으면(ingest가 실패한 파일) "No new note is written until then."을 덧붙입니다.
  - 나중에 세션에 넣어 아직 읽은 적이 없는 사진과 녹음은 이 세션에서 다음에 무엇이든 계획될 때(예: **다시 만들기**를 누르거나 다음 파일이 올 때) provider가 읽고, **비용이 듭니다**("Its provider reads it, which costs, once anything is planned for this session next (for example, …)"). 녹음은 처음부터 끝까지 전사합니다. 정책이나 **Providers** 설정이 막으면 나가지 않습니다. **다시 만들기** 옆의 설명도 이 비용을 함께 말합니다. 보내고 싶지 않으면 **Captures**에서 정책을 `local_only`나 `blocked`로 조입니다.

  지금 읽는 중이거나, 노트가 그 승인을 기다리거나, Held back이 말하는 것은 나오지 않습니다. 재처리한 읽기를 취소했는데 앞의 읽기가 아직 승인을 기다리면 **Approvals**를 가리킵니다.
- **Held back:** 다음 중 하나가 있을 때 나옵니다. 정책 때문에 provider로 가지 않는 녹음·사진·세션 파일(허용 버튼, 또는 그 파일이 이미 cloud_allowed인데 열린 충돌이 더 엄격한 정책을 묻거나 같은 바이트의 다른 Attachment가 더 엄격하면 "still held back"), provider 설정이 없어(`not_set_up`) 막힌 job, allow-list 밖 provider라서 `policy_blocked`로 막힌 job(이 둘은 **Providers** 안내). 허용 버튼과 "still held back"은 job이 막히기 전(대기 중)에도 보입니다. `needs_conversion`·`confirmation_required`·`budget_blocked`로 막힌 job은 이 절에 나오지 않습니다(Jobs와 Approvals에서 봄).
  - **클라우드 처리 허용**: 녹음·사진·세션 파일(슬라이드 등)이 정책 때문에 provider로 가지 못할 때 Capture마다 나옵니다. provider가 route되어 있고 Hub에 그 adapter가 있는데 실효 정책을 받지 않을 때입니다. 세션 파일의 글은 쪽 OCR 없이도 노트로 가므로, OCR에 쓸 provider가 없어도 노트의 provider가 그 정책을 받지 않으면 버튼이 나옵니다(OCR job은 아래처럼 **Providers**로 안내). 누르면 그 Capture의 녹음·사진·파일 `cloud_policy`를 `cloud_allowed`로 바꾸고(화면이 보인 값과 다르면 바꾸지 않고 **Conflicts**로 안내), 정책에 막혀 있던 job을 다시 돌리고, 지금 세션에 있는 것으로 노트를 계획합니다. 같은 파일을 다른 Capture로 가진 다른 강의 세션의 노트도 계획합니다. 그 세션에서 이미 보냈거나 건너뛴 노트는 다시 보내지 않고, 그 세션의 화면이 빠진 것을 말합니다. 앞서 막혔거나 기다리던 노트는 그 노트에 자리를 내주므로 노트는 한 번만 나갑니다. **허용한 녹음·사진·파일은 Hub 밖 provider로 가고 비용이 듭니다.** 다른 Capture나 열린 충돌이 같은 파일을 더 엄격하게 쥐고 있으면 "still held back"과 이유를 보이고 그 파일은 다시 돌리지 않습니다. 중간에 Hub가 멈췄으면 버튼을 다시 누릅니다.
  - provider가 없거나 adapter·키가 없어 막혔으면 버튼 대신 **Providers**로 안내합니다. 정책을 풀어도 보낼 곳이 없기 때문입니다. allow-list 밖 provider도 **Providers**로 안내합니다.
- **Hub 밖에서 바뀐 정책은 자동으로 다시 돌지 않습니다.** 지금은 기존 녹음·사진의 정책을 바꾸는 화면이 Android·iPad에 없습니다(Capture를 만들 때만 정함, D36). 다른 경로로 정책이 느슨해졌으면 **Jobs**에서 막힌(`policy_blocked`) job을 Retry합니다. 노트가 옛 판이면 세션 화면의 **다시 만들기**를 누릅니다.

**승인과 비용**
- **Approvals**(nav에 기다리는 수)는 확인(`confirmation_required`)이나 예산 초과(`budget_blocked`)로 멈춘 job마다 provider, 모델, 보낼 크기, 추정 금액과 승인할 금액을 보입니다. 승인할 금액은 그 job의 지금까지 지출 + 이번 추정입니다. 승인하면 그 job이 곧 다시 돕니다. 화면을 연 뒤 기다리는 금액이 바뀌었으면 아무것도 기록하지 않으므로, 목록을 다시 열어 새 금액으로 승인합니다. 한 세션에서 승인을 기다리는 노트는 하나입니다. 새 노트가 계획되면 앞의 것은 보내지 않고 끝납니다. 입력이 purge된 job은 목록에 나오지 않습니다.
- **Costs**는 Asia/Seoul 기준 한 달(`/costs?month=2027-03`)의 전송을 모델별, 세션별("제목 · 과목"), 질문, purge된 입력으로 묶고 최근 200건을 보입니다. 금액은 결과의 금액이고, 결과가 없거나(응답 전 Hub 정지) 실패했거나 결과가 사용량을 말하지 않는 전송은 추정 금액이며 `(estimate)`로 표시됩니다. 예산 판정도 같은 규칙입니다. 한 녹음이 여러 세션에 이어져 있으면 그 전송은 세션마다 모두 셉니다. 추정은 이미지 장 수·오디오 초 단위이고 usage는 토큰 단위라 둘이 맞지 않을 수 있습니다. 실제 키로 맞춰 보는 일은 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)입니다.

**다시 시도하면 다시 보내는 것과 비용**
- 결과(Artifact)가 기록된 job은 다시 시도해도 provider를 부르지 않습니다. 응답을 받은 뒤 기록하기 전에 Hub가 멈추면 그 호출은 다시 부르고 audit에 두 번 남습니다.
- 세그먼트 job은 조각마다 들은 텍스트를 `work\<job id>\heard\`에 두고, 막혀 있거나 재시도를 기다리는 동안에는 아직 듣지 못한 조각만 보냅니다. 다만 Hub를 다시 시작하면 이 텍스트가 모두 지워지므로, 그 뒤의 Retry는 모든 조각을 다시 보냅니다.
- **끝까지 실패한 세그먼트 job을 Retry하면 모든 조각을 다시 보내고 비용을 다시 냅니다.** 세그먼트 job이 도는 중에 Hub가 멈춘 경우도 같습니다. 조각 텍스트는 job이 끝날 때 지우기 때문입니다. 취소한 job은 Retry할 수 없습니다. 취소한 녹음을 다시 돌리려면 Capture를 재처리하고, 그러면 모든 조각을 다시 보내고 비용이 듭니다.
- 세그먼트 job은 아직 듣지 못한 조각 전부를 한 번에 판정합니다. 그래서 확인·예산 승인 화면의 금액은 조각 하나가 아니라 그 세그먼트의 남은 조각 전부입니다. 승인한 뒤에는 조각마다 그 승인 안에서 다시 판정합니다.
- **막힌 job을 Retry하면 계획할 때의 provider와 모델을 씁니다.** Providers에서 모델을 바꿔도 이미 계획된 job에는 반영되지 않습니다. 반영하려면 Captures의 **Reprocess**로 Capture를 재처리합니다. 재처리는 전사부터 다시 하므로 비용이 다시 듭니다. 설정 전에 계획된 job만은 시도할 때의 설정을 씁니다.
- 이 기능이 생기기 전에 들어온 녹음은 세션이 다시 계획될 때(그 세션에 새 Capture가 들어오거나 세션의 job이 끝나거나 재처리할 때) 전사됩니다.

실제 강의·실제 키로 보는 노트 품질, 비용, 예산 기본값, 로컬 STT, 노트 출력 상한(`max_output_tokens` 8192, 측정하지 않은 값)은 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)에서 확인합니다.

### 플래시카드 복습

- 로컬 UI의 **Cards**는 오늘 복습할 카드, 자주 틀린 카드(Again을 고른 횟수가 많은 순), 다가오는 시험을 보입니다. 과목으로 거를 수 있습니다. 오늘은 Asia/Seoul의 날짜이고, 한 번도 복습하지 않은 카드는 바로 복습 대상입니다. 복습할 카드가 없으면 카드 수와 가장 가까운 다음 복습일을 보입니다.
- **Start the review**는 카드를 하나씩 보입니다. **답 보기**를 펴면 답, 해설, 근거와 네 단추(Again, Hard, Good, Easy)가 나옵니다. 질문으로 만든 카드에는 적힌 답이 없고 근거만 있습니다. **Skip**한 카드는 복습 대상으로 남습니다.
- 한 번의 복습에서 카드 하나는 한 번만 셉니다. 두 번 누르거나 새로 고치거나 뒤로 가도 기록은 처음 것 하나입니다. 고른 평가는 바꿀 수 없습니다.
- **시험 전 복습(Review all):** 시험의 과목이나 고른 과목의 카드를 복습일과 상관없이 모두 돕니다. 복습일 전에 맞힌 것은 다음 복습일을 미루지 않고, Again은 언제나 셉니다.
- 다음 복습일은 저장하지 않고 기록에서 계산합니다. 카드 2,000장과 기록 40,000개에서 **Cards** 화면은 약 0.1초, 카드 한 장은 0.1초 안에 열립니다(로컬 합성 측정).
- 이 화면들은 로컬 UI에만 있고 `tailscale serve` 쪽에는 없습니다.

### 기간 요약

- 로컬 UI의 **Summary**에서 과목과 첫날·끝날을 고르면(Asia/Seoul의 날짜, 양 끝 포함) 그 기간 강의의 AI 노트를 모아 요약을 씁니다. 처음에는 오늘까지 7일이 채워져 있습니다.
- **Look**은 아무것도 보내지 않고 확인 화면을 보입니다. 보낼 노트, 정책 때문에 뺀 노트 수("n개 제외"), AI 노트가 없는 강의 수, provider와 모델, 추정 금액이 나옵니다. **Send**를 눌러야 보냅니다. 전송 전 확인을 꺼 두었어도 같습니다.
- **provider로 보내는 것:** 기간, 보내는 노트마다 강의 날짜와 노트의 글입니다. 퀴즈는 문제만 보내고 선택지와 답, 해설은 보내지 않습니다.
- **과목과 강의 이름**은 그 과목의 기본 `cloud_policy`가 그 provider를 허용할 때만 보냅니다. 정하지 않은 과목은 `local_only`로 봅니다. 허용하지 않으면 보내도 되는 노트만 날짜로 보내고, 확인 화면이 그렇게 말합니다. 과목 기본값의 열린 충돌만으로 막힌 것이면 그 충돌을 말합니다. 노트의 글 안에 적힌 이름은 그대로 가고, 화면도 그렇게 적습니다.
- 정책은 질문(**Ask**)과 같습니다. 노트는 바탕이 된 녹음·사진·파일의 `cloud_policy` 가운데 가장 엄격한 것을 따릅니다. 뺀 노트의 제목과 글은 어디에도 나오지 않습니다. 확인 화면을 본 뒤 정책, 노트, provider, 금액이 바뀌면 보내지 않고 새 확인 화면을 보입니다.
- 한 번에 보내는 양은 120,000자까지입니다(측정하지 않은 값, 실제 비용은 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)). 넘으면 늦은 강의의 블록부터 빠지고, 어느 노트가 몇 블록 빠지는지 보내기 전에 적습니다. 한 블록도 가지 않는 노트는 따로 모아 보입니다.
- 확인 한 번에 한 번만 보냅니다. 두 번 누르면 둘 다 같은 답을 보입니다. 예전 화면에서 다시 보내면 이미 보냈다고 말합니다. provider가 답하지 않았거나 Hub가 멈춰 답을 받았는지 모르는 전송도 저절로 다시 보내지 않습니다. **Try again**이나 **Look again**으로 새 확인 화면을 거치며, 비용이 다시 듭니다.
- 답은 저장하지 않습니다. **Note로 저장**하면 인용한 블록의 위치가 모두 Note의 refs에 들어갑니다. 확인된 인용이 없는 답은 저장할 수 없습니다.
- **한계:** 보냈는지는 `audit_log`로 압니다. 전송보다 앞선 백업으로 복원하면 그 기록이 없어, 예전 화면에서 다시 보낼 수 있고 비용이 다시 듭니다.
- 저장한 요약은 바탕이 된 녹음이나 파일을 나중에 purge할 때 "같이 지울까요?" 목록에 나옵니다. 인용하지 않은 강의의 것이어도 나옵니다. 남기면 근거를 잃었다고 표시됩니다. 자세한 것은 아래 purge 줄에 있습니다.

### 휴대폰 연결 (D46)

로컬 UI의 **휴대폰 연결**(첫 화면과 Devices에도 링크가 있음)이 휴대폰이 이 PC에 닿도록 준비합니다. 지금 할 일 하나를 보여 주고, 하고 나서 **다시 확인**을 누르면 다음 일이 나옵니다. 명령은 필요 없습니다.

1. Tailscale을 설치하고 로그인합니다.
2. **이 PC의 Tailscale 이름을 확인합니다.** HTTPS 인증서를 받으면 이름 전체가 공개 기록에 영구히 남습니다. 실명, 학교 이름, 학번이 들어 있으면 먼저 바꿉니다.
3. Tailscale 관리 콘솔에서 MagicDNS와 HTTPS 인증서를 켭니다.
4. **휴대폰 연결 켜기**를 누릅니다. `tailscale serve`에 sync 포트만 넘기고, 확인한 주소를 `serve.json`의 `public-url`로 저장합니다. Hub를 다시 시작하지 않아도 됩니다.
5. 휴대폰과 태블릿에 Tailscale을 설치해 같은 계정으로 로그인하고, **장치 추가**의 QR을 찍습니다.

- 이미 443에 다른 것을 내놓고 있거나, Funnel이 켜져 있거나, admin 포트가 나가 있으면 무엇인지 보여 주고 멈춥니다. 남의 설정을 바꾸거나 지우지 않습니다.
- 이 PC가 이미 Tailscale로 폴더를 내놓고 있으면 Tailscale이 어떤 변경에도 Windows 관리자 권한을 요구합니다. 그때는 관리자 터미널에 넣을 한 줄을 보여 줍니다.
- `serve`를 이름과 다른 `--public-url` 플래그로 시작했으면 플래그가 먼저이므로 저장하지 않고 그렇게 말합니다.
- PC의 Tailscale 이름을 바꾼 뒤 이 화면을 열면 전에 연결한 기기에 어떻게 되는지 말합니다. 이름을 되돌리거나, 새 이름으로 마친 뒤 기기마다 다시 추가하고 옛 항목을 Revoke합니다.
- 확인한 이름과 이 화면이 serve에 넣은 것은 data root의 `tailscale.json`에 있습니다. 지우면 이름을 다시 묻고, 이미 있는 serve 설정은 스스로 바꾸지 않습니다.
- `tailscale`은 이 화면을 열거나 단추를 누를 때만 실행합니다.

### sync 리스너와 tailscale serve (D5, D22)

위 화면 대신 명령으로 하는 방법과, 되었는지 확인하는 방법입니다.

`serve`는 sync 리스너를 `127.0.0.1:8730`(`--sync-port`)에만 엽니다. 휴대폰·태블릿은 `tailscale serve`를 거쳐 닿습니다. serve가 이 노트북의 MagicDNS 이름(`<이름>.<tailnet>.ts.net`)의 공인 인증서로 HTTPS를 종단하고, 443을 sync 리스너로 넘깁니다. admin 포트(8731)는 넘기지 않습니다.

```powershell
tailscale serve --bg http://127.0.0.1:8730
uv run campuslife-hub tailscale-check
uv run campuslife-hub settings set --public-url <tailscale-check가 출력한 hub_url>
```

마지막 명령은 Hub를 다시 시작해야 듣습니다.

1. 먼저 tailnet 관리 콘솔에서 MagicDNS와 HTTPS 인증서를 켭니다.
2. **인증서를 켜기 전에 이 노트북의 Tailscale 장치 이름을 실명이나 학교명이 들어가지 않은 것으로 바꿉니다.** HTTPS 인증서를 발급하면 장치 FQDN이 공개 Certificate Transparency 로그에 영구히 남습니다.
3. `tailscale serve --bg …`는 설정을 tailscale에 저장하므로 한 번만 하면 되고, 재부팅 뒤에도 남습니다. `--sync-port`를 바꿨으면 그 포트를 씁니다.
4. `tailscale-check`는 `tailscale serve status --json`과 `tailscale status --json`을 읽기만 하고 아무것도 바꾸지 않습니다. 다음을 확인합니다.
   - 443의 HTTPS가 경로 `/`로 `http://127.0.0.1:<sync 포트>`에만 갑니다. 지금의 MagicDNS 이름으로 낸 것만 셉니다. 이름을 바꾸기 전의 설정은 아무에게도 답하지 않으므로 `tailscale serve --bg …`를 다시 실행합니다.
   - 어느 포트·경로·TCP forward도 admin 포트로 가지 않습니다. 이 노트북이 내놓는 Tailscale Service의 설정도 봅니다.
   - Funnel이 꺼져 있습니다. Funnel은 Hub를 인터넷에 엽니다.
   - tailscale이 로그인되어 있고 MagicDNS 이름이 있습니다.
5. 모두 맞으면 `hub_url https://<이름>.<tailnet>.ts.net`과 `ok`를 출력합니다. 하나라도 틀리면 `problem:` 줄을 출력하고 0이 아닌 코드로 끝납니다. 확인할 포트와 `public_url`은 플래그, 그 data root에서 도는 Hub, `serve.json`, 기본값의 순서로 정하고, 어느 것을 썼는지 출력합니다(`sync_port 8730 (the serving Hub's)`).
   - pairing QR에 들어가는 `hub_url`은 `serve --public-url`의 값입니다(D23). `tailscale-check`는 그 값을 출력하고(`public_url …`), MagicDNS 이름과 다르면 `warning:`을 출력합니다. 노트북의 Tailscale 이름을 바꾼 뒤 옛 주소를 주고 있는 Hub를 이것으로 찾습니다.
   - Hub가 `public_url` 없이 돌고 있으면 장치를 추가할 수 없다는 `warning:`과 줄 값을 출력합니다. 도는 Hub도 `serve.json`의 값도 없으면 비교하지 않습니다.
   - 두 명령 모두 `hub_url`이 아닌 값(`http://`, 대문자 호스트, 경로나 끝의 `/`)과 `:443`을 붙인 값을 거부하고, 비교는 글자 그대로 합니다.
   - 두 JSON의 모양은 tailscale 소스에서 읽은 것이라, 실제 tailnet에서는 #39가 확인합니다.
6. 연결 확인: pairing한 장치의 토큰이 없는 요청은 sync 리스너가 400이나 401로 거절합니다. 그래도 응답에 `CampusLife-Hub-Id` 헤더가 있으면 serve를 거쳐 Hub까지 닿은 것입니다. Hub가 꺼져 있으면 serve가 이 헤더 없는 502로 답합니다.

- sync 리스너는 serve가 연결을 다시 쓰도록 유휴 연결을 120초 유지합니다(admin 리스너는 uvicorn 기본값).
- 노트북이 잠자는 동안에는 serve도 답하지 않습니다. 휴대폰에서 학교 VPN 등 다른 VPN을 켜면 Tailscale과 동시에 쓰지 못해 Hub에 닿지 못할 수 있습니다(D5).

### 장치 (D6, D23)

장치는 로컬 UI의 **Devices**에서 관리합니다. 같은 일을 CLI `devices`·`revoke <id>`·`approve <id>`로도 합니다.

1. 먼저 [휴대폰 연결](#휴대폰-연결-d46)을 마칩니다. 마치기 전에는 Devices 화면이 장치 추가 대신 그 화면으로 보냅니다. 마치면 그 화면의 **장치 추가**와 Devices의 **Add a device**가 같은 일을 합니다. 그 실행에만 다른 주소를 쓰려면 `serve --public-url …`을 줍니다.
2. Devices에서 **Add a device**를 누르면 QR과 수동 코드(`xxxx-xxxx-…`, 소문자 hex 4자 8묶음)가 뜹니다. 5분 동안 한 번만 쓸 수 있고, 새 코드를 만들면 이전 코드는 끝납니다. 앱으로 QR을 찍거나, 카메라 없이 `hub_url`과 수동 코드를 입력합니다.
3. 목록은 이름 옆에 장치 id 앞 8자와 pairing 시각을 보여 줍니다. 이름이 같아 보이는 장치는 이것으로 가립니다. 마지막 접속, 마지막 거부, 장치가 보낸 마지막 상태도 보입니다.
4. 분실한 장치는 **Revoke**합니다(되돌릴 수 없음). 그 장치의 다음 요청은 401 `device_revoked`이고 끝나지 않은 업로드는 지워집니다. 다른 장치와 데이터는 그대로입니다. 그 기기를 다시 쓰려면 새 장치로 pairing합니다.
5. dormant 장치는 **Approve**로 다시 승인합니다. 같은 id와 토큰으로 cursor에서 이어 동기화합니다. **손에 있는 장치만 승인합니다.** 분실한 장치를 승인하면 그 기기가 쥔 토큰으로 다시 동기화하므로, 분실한 장치는 revoke합니다.

- 장치는 sync 리스너의 `POST /v1/pair`로 pairing하고, 받은 토큰으로 모든 요청을 인증합니다. Hub는 토큰과 pairing secret의 SHA-256만 저장하고 로그에서 가립니다. secret은 Add a device의 응답 본문에만 있고 URL에는 없습니다.
- pair가 응답을 잃은 뒤 같은 코드를 다시 보내면 재사용으로 판정되어 거부되고, 그 코드로 등록된 장치도 revoke됩니다. 앱은 pair를 자동으로 다시 시도하지 않으니, 실패하면 새 코드를 만들어 다시 추가합니다.
- 틀린 secret이 10분에 10번 오면 그 뒤 pairing 시도는 `Retry-After`가 붙은 401입니다. 이 횟수는 메모리에만 있어 Hub를 다시 시작하면 지워집니다.
- 90일(`serve --dormant-after-days`, 1–36500일) 동안 인증하지 않은 장치는 dormant가 되어 재승인할 때까지 401 `device_dormant`를 받습니다. 인증할 때와 1시간마다 하는 정리 때 판정합니다.
- 장치가 보내는 상태(heartbeat)는 마지막 하나만 남깁니다.

### 백업 (U1, U3, E20)

- 백업은 수동입니다. 로컬 UI나 `campuslife-hub backup --to <폴더>`로 합니다. 마지막 백업에서 7일이 지나면 `status`와 로컬 UI가 경고합니다(`serve --backup-warn-days`).
- 한 세대는 DB 스냅샷과 그 스냅샷이 가리키는 Blob(Artifact 포함)입니다. Blob은 세대끼리 공유하므로 드라이브에 없는 것만 복사합니다. 드라이브에는 최근 5세대를 남기고 나머지는 지웁니다(`serve --backup-keep`, CLI `--keep`).
- **백업은 암호화하지 않습니다(U1).** 백업 드라이브를 잃으면 그 안의 강의 녹음·문서·DB가 그대로 드러납니다. 백업이 끝나면 드라이브를 노트북에서 분리해 따로 보관합니다.
- 백업 폴더에는 첫 백업 때 `campuslife-backup.json`(이 Hub의 `hub_id`)이 생깁니다. 이 파일 없이 `generations\`나 `blobs\`가 있는 폴더, 다른 Hub의 폴더, data root를 담거나 data root 안에 있는 폴더는 거부합니다. 백업은 자기가 쓴 파일만 지웁니다.
  - 이 marker가 생기기 전 버전으로 만든 백업 폴더는 거부되니 쓰지 말고 새 폴더에 백업합니다.
- Hub가 꺼진 상태의 CLI `backup`은 `--keep N`을 주지 않으면 세대를 지우지 않습니다("prune skipped"). 마지막에 돈 Hub가 `serve.json`과 다른 수를 플래그로 받았을 수 있기 때문입니다.
- 세대가 끝나면 그 세대가 처음 담은 Blob의 Attachment마다 `backed_up_at`이 한 번 찍히고 피드로 나갑니다. 클라이언트는 이것을 보고 원본을 정리할 수 있습니다(D14).
- 백업 세대에는 그 뒤에 purge한 파일도 남아 있습니다(U2).

### 복원 (E20)

```powershell
uv run campuslife-hub stop --wait
uv run campuslife-hub --root D:\CampusLife-restored restore --from E:\CampusLifeBackup
```

- 비어 있거나 없는 data root에만 복원합니다. 기본으로 가장 최근에 끝난 세대를 고릅니다. 복원한 root를 계속 쓰려면 `campuslife-hub --root D:\CampusLife-restored autostart register`로 작업을 다시 등록합니다.
- **설치 파일로 설치한 Hub는 여기에 더해 사용자 환경 변수 `CAMPUSLIFE_ROOT`에 복원한 root를 적고 다시 로그온해야 합니다.** 적지 않으면 시작 메뉴의 CampusLife가 기본 폴더의 Hub를 열고, 다음 설치 파일은 작업이 다른 data root의 것이라며 멈춥니다. PowerShell에서는 `[Environment]::SetEnvironmentVariable('CAMPUSLIFE_ROOT', 'D:\CampusLife-restored', 'User')`입니다.
- serve 옵션(포트, `public_url`, LibreOffice·ffmpeg 경로 등)은 백업에 없습니다. `campuslife-hub --root D:\CampusLife-restored settings set …`으로 다시 정합니다. 출력도 이 명령을 알려 줍니다.
- 복원하면 새 `epoch`를 발급합니다. 장치는 다시 승인한 뒤 첫 동기화에서 409 `epoch_changed`를 받고, 캐시를 비워 `since=0`부터 다시 받고, 보관한 Mutation을 처음 보낸 순서대로 다시 보냅니다(D24, MULTI-DEVICE §3.2). 복원한 Hub가 이미 가진 것은 `duplicate`이고, 백업 뒤에 ACK되어 잃은 편집·삭제·해소·ConflictRecord와 Capture가 이 재전송으로 돌아옵니다. Hub에 없는 Capture는 그 commit이 `retry{missing_blobs}`를 받아 장치가 원본을 다시 올립니다.
- 복원한 Hub는 복원 시각을 기억합니다. 복원 전에 휴지통에 있던 Item은 휴지통 기간이 지나도 복원 뒤 60일(`backup.RESEND_WINDOW`)까지 남습니다. 백업 뒤 장치에서 되살린 Item을, 그 장치가 재승인 뒤 다시 보내는 restore가 찾을 수 있게 하기 위해서입니다. 복원 뒤에 지운 Item은 평소대로 휴지통 기간만 따릅니다.
- **active였던 클라이언트 장치가 모두 dormant가 되어 다시 승인해야 합니다.** 출력이 그 장치들을 `device <id> <플랫폼> <이름> paired <시각> dormant`로 적고, 복원한 root를 넣은 승인·revoke 명령(`campuslife-hub --root <복원한 root> approve <id>`, `… revoke <id>`)을 알려 줍니다. 장치가 없으면 이 안내는 없습니다. 복원한 root로 Hub를 띄운 뒤, 손에 있는 장치는 승인하고 분실한 장치는 revoke합니다. `approve`는 승인한 장치의 플랫폼, 이름, 승인 전 마지막 접속·거부 시각을 출력합니다. 로컬 UI의 Devices에서도 됩니다. revoked 장치는 revoked로 남고 승인할 수 없습니다.
- 백업 뒤에 pairing한 장치는 복원한 Hub가 모르므로(401 `unauthorized`) 다시 pairing합니다.
- **백업 뒤에 한 purge는 복원으로 되돌려집니다.** 출력이 알려 주는 시각 뒤에 purge한 파일은 다시 purge합니다.
- 장치는 보낸 편집을 Hub가 정한 답을 받은 시각부터 60일(`SENT_RETENTION_DAYS`) 보관했다가 복원된 Hub에 다시 보냅니다(D24). 그래서 60일보다 오래된 세대로 복원하면 출력이 `warning: the generation is more than 60 days old`로 시작하는 경고를 냅니다. 되도록 가장 최근 세대로 복원하고, 장치를 곧바로 다시 승인합니다.
- 복원으로 되살릴 수 없는 것:
  - 백업 뒤에 했지만 복원보다 60일 넘게 먼저 보낸 편집. 장치가 이미 지웠습니다. 옛 세대로 복원할수록 이 범위가 넓어집니다.
  - Windows 로컬 UI에서 백업 뒤에 한 편집과 `/conflicts` 해소(Outbox가 없음).
  - 백업 뒤에 만든 카드의 복습 기록 가운데, 기기가 다시 보낼 때 카드가 Hub에 없는 것. Hub 화면에서 만든 카드는 카드도 돌아오지 않습니다. 다른 기기가 만든 카드는 그 기기가 먼저 동기화하면 기록도 돌아옵니다.
  - 백업 뒤에 다른 기기가 만든 Item을 지우거나 고친 것. 그 Item을 만든 기기가 먼저 동기화하지 않으면, 지운 Item은 되살아나고 고친 값은 충돌로 남습니다.
  - 백업 뒤에 다른 기기가 만든 연결을 지운 것. 어느 기기가 먼저 동기화하든 되살아날 수 있습니다. 복원한 Hub에 대상이 아직 없어 거부된 연결을, 그것을 만든 기기가 대상이 돌아온 뒤 다시 보내기 때문입니다(MULTI-DEVICE §3.3).
  - 백업 뒤 생긴 Suggestion의 수락. 다시 만든 Suggestion은 id가 달라 수락이 장치의 rejected 목록으로 갑니다.
  - 장치에서 정리하거나(D14 자동 정리, 또는 "공간 확보" 수동 정리) purge를 따라 지운 원본 가운데 복원한 세대에 없는 것. 파일이 여럿인 Capture에서 일부만 지웠으면 Capture는 남은 원본으로 돌아옵니다(MULTI-DEVICE §3.3). 모두 지웠으면 장치가 commit도 지웠으므로 Capture도 돌아오지 않습니다. 자동 정리는 `backed_up_at`이 찍힌 뒤에만 하므로 그 Blob을 담은 세대나 그 뒤 세대로 복원하면 남아 있습니다. 그보다 옛 세대로 복원하거나, `backed_up_at` 없이 "노트북에만 있음" 경고를 넘기고 수동 정리한 원본은 되살릴 수 없습니다.
- 세대의 Blob이 하나라도 드라이브에 없거나 손상됐으면 복원 전체를 거부합니다(부분 복원은 조용한 데이터 손실이라 그런 옵션은 없습니다). `--generation`으로 다른 세대를 고르거나 다른 백업 드라이브를 씁니다. 원래 Hub가 남아 있으면 `fsck`로 그 Blob을 확인하고 새 백업을 만듭니다.
- 복원이 DB를 놓은 뒤 끝나기 전에 끊기면(전원 차단 등) 그 세대의 백업 기록과 `backed_up_at`이 빠집니다. 데이터는 잃지 않고, 다음 백업이 `backed_up_at`을 다시 찍습니다.

### fsck

`campuslife-hub fsck`는 `blobs\`의 모든 파일의 해시를 다시 계산해 DB와 맞춰 봅니다. 파일이 없거나(missing) 손상됐거나(corrupt) DB가 모르는(orphan) Blob과 끝나지 않은 purge(unfinished_purge)를 보고하고, 발견이 있으면 0이 아닌 코드로 끝납니다. Hub가 도는 동안에는 그 사이 저장되거나 정리되는 Blob 때문에 거짓 양성이 날 수 있으니, 결과가 이상하면 `stop` 뒤에 다시 돌립니다.

### 보존 기간

| 대상 | 보존 |
|---|---|
| 원본 Blob | 무기한(읽기 전용). Attachment·Artifact·Relation·필기 어느 것도 가리키지 않게 된 Blob은 마지막으로 받은 지 7일 뒤 정리 |
| tombstone(삭제 표시) | 무기한. purge 뒤에도 남음 |
| 휴지통의 Item | 지운 지 30일(`serve --trash-days`, 1–3650일, `trash.DEFAULT_TRASH_AFTER`). 복원한 Hub에서 복원 전에 지운 Item은 복원 뒤 60일(`backup.RESEND_WINDOW`)도 지나야 함. 그동안은 restore로 되돌림. 지나면 1시간마다 하는 정리가 Item, 그 Item을 양끝 어느 쪽에 둔 Relation, 해소된 ConflictRecord를 함께 tombstone으로 만들고 audit `trash_expired`(참조만)를 남김. 그 Item과의 Relation으로만 분류됐던 Capture는 Inbox로 돌아옴. 열린 ConflictRecord가 있는 Item은 해소할 때까지 남음 |
| 필기(레이어) | PDF를 purge할 때까지 무기한. 앱에서 지운 획도 앞선 저장본(strokes와 그림)에 남고, 두 필기 가운데 하나를 골랐을 때 고르지 않은 쪽도 남음. 저장본을 하나씩 지우는 길은 없음. purge는 그 PDF의 필기를 저장본까지 모두 지우고 레이어 id와 그 PDF의 sha256, 그때의 정책만 무기한 기억함(늦게 온 필기를 거절하고, 그 사본에 옛 판의 정책을 이으려고). 모두 백업에 함께 들어감. 복원 뒤 Capture 없이 필기만 돌아온 PDF와, 필기가 있지만 문서에서 열리지 않는 옛 렌디션은 로컬 UI의 `/handwriting`에서 내려받거나 purge. Hub가 획을 그린 overlay PDF도 저장본마다 같은 기간 남고 백업에 들어감. 로컬 UI가 필기를 얹어 그린 쪽 그림은 메모리에만 있고(그리는 동안만 `work\`에 파일로 있으며, 그때 Hub가 죽으면 다음 기동이 지움) Hub를 끄거나 무엇이든 purge하면 사라짐 |
| 필기 이월의 짝(`carried_ink`, 새 판의 필기가 옛 판의 정책을 따르는 근거) | 새 판의 PDF를 purge할 때까지. 옛 판을 purge하면 그때의 정책이 함께 남고, 그 앞 판이 있으면 그것과 새 판의 짝을 더 적음(sha256과 정책만 담고 내용은 없음) |
| 복습 기록(recall) | 카드가 있는 동안 무기한. 하나씩 지우는 길은 없음. 카드가 휴지통에 있는 동안은 남고, 휴지통에서 만료되거나 purge로 지워질 때 함께 tombstone으로 만듦 |
| ConflictRecord | 열린 것은 해소할 때까지. 해소된 것은 대상 Item이 휴지통에서 만료되거나 대상이 purge될 때까지(그 전에는 같은 Mutation의 재전송이 기록을 다시 만들지 않도록 남김). purge는 열린 기록도 함께 지움 |
| purge | 즉시(다른 프로그램이 쓰는 중인 파일이나 실패한 hook이 있으면 그 부분은 다음 maintenance(1시간마다)에서): Blob, 그 Blob을 올리던 업로드와 받은 chunk(앱이 아직 그 파일을 보낼 것으로 갖고 있으면 새로 올려 Blob이 돌아옴. 다시 purge), 그때 job이 그것으로 만들고 있던 결과(전사, 사진 설명, 노트, 추출 등. 기록하지 않고 지움), 그것을 가리키는 Attachment, 파생 Artifact·Suggestion과 그 Relation, purge한 Attachment·fork Note·카드의 ConflictRecord(SQLite 파일과 WAL의 바이트까지. `secure_delete` 켬, purge 끝에 WAL 비움. 다른 연결이 읽는 중이면 다음 maintenance에서 끝나고, 이 수정 이전에 지운 페이지의 바이트는 지우지 않음). fork된 Note·카드와 저장한 답(Ask·기간 요약)은 남기고 근거가 지워졌다고 표시(U2, D41). 녹음을 세그먼트마다 하나씩 purge해도 매번 목록에 나옴(이 기능이 들어오기 전에 한 purge가 지운 AI 노트로 쓴 것은 인용한 근거로만 찾음). 확인 화면은 각각의 입력 몇 개 가운데 몇 개가 지워지고 앞서 몇 개가 지워졌는지 적고, Item 화면은 지금까지 몇 개가 지워졌는지 적음. 확인 화면에서 고르면 함께 지우고(Note는 전체), 카드는 복습 기록(recall)도 함께 지움. 입력 목록 없이 예전에 저장한 답은 인용한 근거로만 찾고, 그런 Note가 있으면 확인 화면이 수를 말함. 제안을 수락해 만든 Item은 표시 없이 남고, 그 제안이나 근거 Relation이 지워지는 purge의 확인 화면이 수를 말함. 백업 세대에는 남음. 그 파일을 담은 휴대폰과 iPad의 원본은 각 기기가 다음에 동기화한 뒤 지워짐(따로 저장한 파일과 아직 보내지 않은 Capture는 남음) |
| 끝나지 않은 업로드 세션 | 마지막으로 열거나 chunk를 받은 지 7일. 그사이 다른 장치가 같은 Blob을 올렸으면 다시 열 때 바로 끝남 |
| Mutation 결과(`applied_mutations`) | 90일(`mutations.RESULT_RETENTION`). 그보다 오래된 재전송은 create·patch는 다시 판정되어 해가 없고, delete·restore·Relation create는 다시 적용됨(수용). 필기 저장은 같은 획의 레이어를 하나 더 만들거나, 그 레이어가 이미 있으면 `id_reuse`로 거절됨. 어느 쪽이든 필기는 Hub에 남음 |
| 장치가 보낸 Mutation(클라이언트 Outbox) | Hub가 정한 답(`applied`·`conflict`·`rejected`)을 받은 지 60일(계약 상수 `SENT_RETENTION_DAYS`). 복원 뒤 다시 보내 새로 정한 답을 받으면 그때부터 다시 세고, `duplicate`는 시작점을 옮기지 않음. 답은 적용 뒤에 오고 보통 30일 안에 오므로, 장치가 보관 중이면 Hub(적용한 때부터 90일 결과를 기억)도 기억함. `capture.commit`은 원본을 보관하는 동안. 복원된 Hub에 다시 보내는 범위이므로, 60일보다 오래된 세대로 복원하면 그 사이 편집 일부는 되살릴 수 없음(위 "복원") |
| 백업 세대 | 드라이브마다 최근 N개(기본 5) |
| migration 전 DB 사본 `database\campuslife-schema-<N>.sqlite3` | 하나. 다음 migration이 새 사본으로 바꿈. 무엇이든 purge하면 함께 지우고, 만든 지 30일이 지나면 Hub가 시작할 때나 1시간마다 하는 정리 때 지움. 휴지통이 만료되어 없어진 Item은 그때까지 사본에 남아 있음. 백업에 없음 |
| serve 설정 `serve.json` | 지울 때까지. 백업에 없음 |
| 확인한 PC 이름과 이 Hub가 넣은 serve 설정 `tailscale.json` | 지울 때까지. 백업에 없음 |
| `audit_log`(pairing·revoke·재승인·dormant 전환·토큰 재발급, 충돌 해소 `conflict_resolved`, 휴지통 만료 `trash_expired` 기록) | 무기한, 지우지 않음(append-only). 토큰·secret은 담지 않음. 백업에 함께 들어감 |
| purge 기록(`purge_journal`) | 무기한. 지운 것의 id와 sha256, 지운 Artifact의 바탕이던 Blob과 그 내용이던 Blob의 sha256만 담고 글이나 파일명은 없음. 다음 purge가 근거를 잇는 데 씀. 동기화하지 않음. 백업에 함께 들어감 |
| 외부 전송이 닿은 Blob의 기록(`provider_send_blobs`, "N회 전송됨"의 근거) | 무기한, 지우지 않음(append-only). 파일을 purge해도 남음(sha256만 담고 내용은 없음). 동기화하지 않음. 백업에 함께 들어감 |
| 과목 기본값 저장 기록(`course_default_policy_saves`, "이 과목은 녹음 처리 허용을 확인함"의 근거) | 무기한, 지우지 않음(append-only). 과목 id·전후 값·확인 여부·시각만 담음. 과목을 purge해도 남음 |
| 장치 토큰 해시 | revoke된 장치도 남김(그 토큰에 `device_revoked`로 답하기 위해). 재발급으로 끝난 토큰은 새 토큰이 처음 성공할 때, 쓰이지 않은 새 토큰은 다시 재발급할 때 지움 |
| pairing secret 해시 | 쓴 것은 남김(Hub를 다시 시작해도 재사용을 잡기 위해). 쓰지 않은 것은 새 코드를 만들 때 지움 |
| 로그 `logs\hub.log` | 지금 파일과 이전 파일 5개(`hub.log.1`…`.5`), 각 5 MiB, 최대 30 MiB. 비밀 값과 강의 본문은 가림(E19) |
| `staging\`의 쓰다 만 파일 | 다음 기동 때 지움 |
| 판별·추출 결과(identify·extraction Artifact, Blob마다의 판별 형식) | 무기한. 원본을 purge하면 함께 지움. 추출기 버전이나 params가 바뀌거나 재처리해 새로 추출해도 옛 Artifact는 남음 |
| 렌디션(rendition Artifact와 그 PDF Blob. `serve --libreoffice`가 가리키는 LibreOffice가 Office 파일을, H2Orestart가 HWP·HWPX를 변환. 준비물은 위 "준비물") | 무기한. 원본을 purge하면 함께 지움. LibreOffice·H2Orestart 업그레이드로 변환기 버전이 바뀌어도 재처리할 때만 새로 만들고, 그때도 옛 렌디션은 남음 |
| 끝난 처리 job(`processing_jobs`) | 무기한. 입력 Blob이 purge·정리로 없어지면, 그때 끝나 있던 job은 행이 이력으로 남고 `job_key`만 `released:<id>`로 풀림(다시 시도할 수 없음). 그래서 같은 바이트가 다시 들어오면 판별·추출을 다시 함. 그때 아직 대기·실행 중이던 job은 key를 지킴 |
| `work\<job id>\`(job의 작업 디렉터리) | job이 끝날 때(성공·실패·취소) 지움. 막힌 job과 재시도를 기다리는 job은 남김. Hub가 멈춰 남은 것은 다음 기동 때 지움. 멈추라고 한 뒤 5초(stop grace) 안에 끝나지 않은 handler가 있으면 그 handler가 끝날 때까지 남음 |
| 질문(**Ask**)의 답 | 저장하지 않음. 화면을 닫으면 사라지고, **Note로 저장**한 것만 Note로 남음. 보낸 것과 받은 것의 기록(`provider_send`·`provider_result`, 요청 키·provider·모델·입력 ref·크기·금액, 본문 없음)은 `audit_log`에 무기한(강의 노트의 전송도 같음), 질문마다의 승인(`provider_approvals`)도 무기한 |
| 기간 요약(**Summary**)의 답 | 질문의 답과 같음: 저장하지 않고, **Note로 저장**한 것만 남음. 전송 기록과 승인의 키는 `summary:<uuid>` |
| 모델이 읽은 필기의 글(ocr Artifact, subject가 필기) | 무기한. 필기를 지우거나 고쳐 쓰면 검색과 질문에서 빠지지만 글은 남고, 그 필기나 PDF를 purge하면 함께 지움 |
| 전사·사진 설명·AI 노트(transcript·image_description·lecture_note Artifact) | 무기한. 그 녹음 세그먼트나 사진을 purge하면 함께 지움(AI 노트는 입력 하나만 purge돼도 지움, fork한 내 노트와 저장한 답은 표시하고 남김). 다시 만들기·재처리로 새 판이 생겨도 옛 판은 남음 |
| 세그먼트 job의 조각 텍스트 `work\<job id>\heard\` | 막혀 있거나 재시도를 기다리는 동안만. job이 끝날 때(성공·실패·취소), 그 녹음을 purge할 때, Hub가 시작할 때 지움 |
| 막힌 job의 Estimate(`processing_jobs.estimate`) | 그 job이 끝나거나 다시 시도될 때 지움 |
| 전송 승인(`provider_approvals`) | 무기한. 그 job의 입력을 purge하면 함께 지움 |
| AI provider 키 `provider-keys\<provider>.key` | `provider-key remove`까지. DPAPI로 봉인, DB·백업에 없음 |
| 검색 색인 `cache\search.sqlite3` | cache. 백업하지 않음. purge한 자료는 그때 색인에서도 지움. Hub를 멈추고 지우면 다음 기동 때 다시 만듦 |
