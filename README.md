# CampusLife

**대학 생활의 모든 정보를 모으고, 이해하고, 실행 가능한 지식으로 바꾸는 개인 캠퍼스 라이프 허브**

CampusLife는 강의 녹음·정리만을 위한 앱이 아닙니다. 수업, 과제, 시험, 시간표뿐 아니라 공지, 행사, 동아리, 장학금, 인턴십, 행정 문서, 개인 일정, 메모, 사진, PDF, 웹 링크 등 대학 생활에서 접하는 정보를 한곳에 모아 관리하는 **local-first 개인 캠퍼스 라이프 허브**입니다.

> 휴대폰 하나로 기록하고 자료를 모읍니다. PC도, 계정도, 네트워크도 필요 없습니다. 모은 것은 과목·날짜·주제·출처를 기준으로 다시 찾고 활용합니다.

## 제품 원칙

1. **대학 생활 전체가 대상:** 강의는 첫 번째 대표 사용 사례이며 데이터 모델은 수업에 종속되지 않습니다.
2. **Local-first:** 원본과 사용자 데이터의 주인은 Galaxy Z Fold8입니다([D50](docs/DECISIONS.md)). 모든 쓰기는 휴대폰에서 바로 끝나고 다른 기기를 기다리지 않습니다. PC와 iPad는 나중에 더하는 기기입니다(#316).
3. **사용자 통제:** 녹음·촬영은 사용자가 시작합니다. AI 전송, 일정 등록, 공유는 명시적 설정 또는 확인을 거칩니다.
4. **원본과 파생 결과 분리:** 원본은 보존하고 transcript, 요약, 분류, 퀴즈는 불변 파생 결과로 둡니다. 기록된 입력으로 다시 만들 수 있지만 결과가 같다고 보장하지 않으므로 백업합니다(D9).
5. **AI provider 교체 가능:** STT, Vision, LLM, embedding은 provider interface 뒤에 둡니다.
6. **출처 보존:** AI가 만든 노트와 일정에는 원본 파일, 페이지, 이미지, 녹음 구간 등 근거를 연결합니다.
7. **실패해도 데이터 보호:** 하나뿐일 수 있는 원본을 앱이 저절로 지우지 않습니다. 체크섬, 재시도, 멱등 처리, 백업을 기본 설계에 포함합니다.

> **지금 되는 것과 안 되는 것(2026-12-31, [D50·D51](docs/DECISIONS.md)):** Android 앱은 PC 없이 혼자 일합니다. GitHub를 연결하면 기록(과목, 할 일, 메모, 카드)을 내 비공개 저장소에 백업합니다([D56·D58](docs/DECISIONS.md)). 백업은 새 휴대폰이나 다시 설치한 앱에 복원할 수 있습니다([D60](docs/DECISIONS.md)). **녹음, 사진, 파일의 원본은 그 휴대폰에만 있습니다**(#312). 휴대폰의 AI(#315), PC와 iPad를 더하는 일(#316)은 그 뒤입니다. 아래에서 Hub가 휴대폰의 자료를 받아 처리한다고 적은 것은 그때까지 이어지지 않습니다. Windows Hub 프로그램은 얼려 두었고, 주인 기기가 지킬 규칙의 정답지로 씁니다.

## 초기 사용자 환경

| 장치 | 역할 | 앱 |
|---|---|---|
| Galaxy Z Fold8 | **데이터의 주인.** 강의 녹음·사진·자료 수집, 할 일, 카드 복습 | Android / Kotlin / Compose |
| iPad Pro 13 | PDF 학습, Apple Pencil 필기(#17), 자료 비교, AI 노트 검토. #316까지 연결할 곳이 없습니다 | iPadOS / SwiftUI / PDFKit, PencilKit(#17) |
| Windows 11 노트북 | Hub 프로그램(파일 저장, AI 처리, 검색 API). #316까지 휴대폰과 이어지지 않습니다 | Python Agent / FastAPI / SQLite |

- 저장: 휴대폰의 앱 전용 저장소에 내용 주소 Blob과 SQLite
- 네트워크: 앱은 사용자가 연결한 GitHub에만 요청합니다. 연결하지 않아도 나머지는 모두 됩니다([D56](docs/DECISIONS.md)). PC와 iPad를 더할 때(#316)는 Tailscale 사설 연결과 공통 HTTPS Sync API(Blob 업로드 + Mutation + 변경 피드)를 씁니다. SFTP·FolderSync는 쓰지 않습니다
- AI: OpenAI API를 첫 provider로 지원하되 교체 가능하게 설계. 지금은 Windows Hub 프로그램에만 있습니다
- NAS 또는 상시 서버: 필요 없음

**운영 한계:** 휴대폰을 잃거나 앱을 지우면 원본도 없어집니다. GitHub에 백업한 기록은 남고, 새로 설치한 앱에 복원할 수 있습니다(D60). 알림은 휴대폰이 스스로 예약하므로 네트워크가 없어도 울립니다. 무엇이 어디에 남고 언제 없어지는지는 [Android](apps/android/README.md#자료가-없어지는-때-d50-d51)에 있습니다.

## Hub 설치

Windows 11 노트북에서 설치 파일 `CampusLife-Setup.exe`를 실행하고 **설치**를 누릅니다. git, Python, 관리자 권한은 필요 없습니다. 업데이트는 새 설치 파일을 실행하는 것이고, 제거해도 자료는 남습니다. 아직 게시한 릴리스가 없어(#290) 지금은 저장소에서 만들어 씁니다. 로컬 UI의 **휴대폰 연결** 화면은 남아 있지만, 지금의 앱에는 연결하는 화면이 없습니다(#316). 만드는 명령, 서명이 없어 Windows가 보이는 경고, 개발자를 위한 git checkout 설치는 [Windows Hub](services/agent/README.md#설치-파일로-설치)에 있습니다.

## 첫 사용 안내

컴퓨터가 익숙하지 않은 사람을 위해 두 앱의 설치부터 첫 사진까지 한 단계씩 보여 주는 페이지가 [`apps/guide/index.html`](apps/guide/index.html)에 있습니다. 첫 릴리스를 게시하면(#290) `https://jemings.github.io/CampusLife/`로 나갑니다. **지금은 이 주소도, 페이지의 두 받기 단추도 열리지 않습니다.** 언제 나가는지는 [릴리스 내기](docs/RELEASE.md#안내-페이지)에, 왜 이렇게 했는지는 [D49](docs/DECISIONS.md)에 있습니다.

**페이지는 아직 전의 앱을 설명합니다.** PC에 연결하고 QR을 찍는 단계가 남아 있고, 휴대폰만으로 쓰는 안내로 바꾸는 일은 #313입니다. 첫 릴리스 전에 끝나야 합니다.

- 보기: 저장소를 받아 `apps/guide/index.html`을 브라우저로 엽니다. 서버도 인터넷도 필요 없습니다.
- 시험: `python3 -m unittest tools/test_guide.py`. 안내에 적힌 화면의 말이 앱의 말과 같은지도 봅니다. 앱의 말을 바꾸면 안내도 함께 고칩니다. 앱에서 없어졌는데 페이지에 아직 남은 말은 시험의 `DROPPED`에 적혀 있고, #313이 비웁니다. CI의 `guide`는 Chrome으로 열어 보고 그림을 artifact `guide-pictures`로 남깁니다.

## 기능 영역

| 영역 | 관리 대상 |
|---|---|
| Academic | 학기, 과목, 강의, 시간표, 녹음, 슬라이드, 강의 노트 |
| Planner | 과제, 시험, 마감일, 일정, 할 일, 알림 |
| Campus | 학교 공지, 행사, 동아리, 스터디, 시설, 학사 일정 |
| Opportunities | 장학금, 공모전, 인턴십, 채용, 대외활동 |
| Documents | 강의자료, PDF, 양식, 행정 문서, 영수증 |
| Personal | 메모, 사진, 음성 메모, 북마크, 아이디어 |
| Knowledge | 전문 검색, AI 질의, 요약, 플래시카드, 퀴즈 |

## 목표 저장소 구조

    CampusLife/
    ├── apps/
    │   ├── android/          # Kotlin + Jetpack Compose (Fold8)
    │   ├── guide/            # 첫 사용 안내 페이지 (HTML 하나, GitHub Pages로 게시)
    │   ├── ipados/           # SwiftUI + PDFKit (iPad Pro), PencilKit은 #17
    │   ├── windows/          # (선택) Windows 로컬 UI — Agent의 localhost admin API만 사용
    │   └── prototype/        # Responsive web design prototype
    ├── packages/
    │   └── api-contracts/    # 도메인 엔터티·Locator·Sync API의 JSON Schema/OpenAPI + golden fixture (단일 계약)
    ├── services/
    │   └── agent/            # Windows Hub: Sync/admin API, 저장, 작업 큐, AI orchestration
    ├── packaging/
    │   ├── android/          # CampusLife.apk에 서명한 인증서의 지문
    │   └── windows/          # Hub의 설치 파일 CampusLife-Setup.exe를 만드는 명령과 그 시험
    ├── docs/
    ├── examples/              # synthetic data only
    └── scripts/

이 구조는 목표 구조이며, 실제 디렉터리와 기술 스택은 단계별 이슈에서 검증한 뒤 추가합니다.

## 문서

| 문서 | 내용 |
|---|---|
| [설계 결정 기록](docs/DECISIONS.md) | 상태 소유권, Blob 저장, 동기화 모델, ID·멱등, 네트워크 노출, 토큰, cloud policy 등 확정된 구조 결정 — 다른 문서와 다르면 이 문서가 우선 |
| [제품 비전 및 범위](docs/PRODUCT-SCOPE.md) | 관리 대상, 사용자 흐름, 비목표 |
| [시스템 아키텍처](docs/ARCHITECTURE.md) | 실행 단위와 책임, Hub 내부 모듈, 저장 레이아웃 |
| [멀티디바이스 아키텍처](docs/MULTI-DEVICE-ARCHITECTURE.md) | Sync API, 업로드 프로토콜, pairing, 충돌 정책 |
| [도메인 모델](docs/DOMAIN-MODEL.md) | 엔터티, 상태, 시간·출처 규칙 |
| [강의·문서 파일 수집](docs/FILE-INGESTION.md) | 형식별 extractor, Locator, 파일 안전성 |
| [보안·개인정보·데이터 수명주기](docs/PRIVACY-SECURITY.md) | cloud policy, 인증, 백업, 위협 모델 |
| [구현 로드맵](docs/ROADMAP.md) | 단일 MVP 정의, Phase, 이슈 의존성 |
| [릴리스 내기](docs/RELEASE.md) | 소유자가 새 버전을 내는 순서, 서명 키, 저장소 설정, 안내 페이지의 게시, 멈췄을 때와 되돌리기 |
| [UX/UI 디자인 기준](docs/UX-DESIGN.md) | Fold8 Cover/Inner, iPad Study Workspace |
| [Windows Hub](services/agent/README.md) | Hub 설치·업데이트·제거, 파일 처리 상태·재처리, 강의 노트와 AI provider(ffmpeg·키·비용·정책), 백업·복원 운영 |
| [Android](apps/android/README.md) | Android 앱 빌드, 이 휴대폰에 남는 데이터, 설정과 보존 동작 |
| [iPadOS](apps/ipados/README.md) | iPad 앱 빌드, 이 iPad에 남는 데이터, 설정과 보존 동작 |
| [AI 코딩 에이전트 지침](AGENTS.md) | 구현 시 지켜야 할 경계 |

## 첫 MVP 완료 기준

[ROADMAP.md의 MVP 정의](docs/ROADMAP.md#mvp-정의-단일-기준)를 따릅니다. *(D50으로 바뀜: 휴대폰은 PC 없이 혼자 일합니다. 아래는 처음에 정한 기준입니다)* 요약하면 Fold8에서 강의 녹음·사진을 손실 없이 수집해 노트북이 온라인일 때 HTTPS로 업로드하고, 출처가 연결된 강의 노트를 만들며, 비강의 자료도 같은 Capture 경로로 저장하는 것까지입니다. 다중 형식 추출, Inbox 분류, Planner, iPad는 MVP 이후입니다. 그중 Hub 로컬 UI의 Inbox와 Suggestion 검토(#9, [D28](docs/DECISIONS.md))는 이미 있고, 녹음·사진으로 강의 노트와 과제·시험 제안을 만드는 것은 #8([D36](docs/DECISIONS.md))입니다. 실제 강의와 실제 키로 보는 품질·비용 확인은 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)입니다.

## 개인정보 주의

강의 녹음·촬영은 학교 및 교수자의 정책과 참여자 동의를 먼저 확인해야 합니다. 강의 자료, 학생 정보, 성적, 행정 문서는 민감할 수 있으므로 기본값은 로컬 보관이며 외부 AI API 전송은 자료별 `cloud_policy`로 제어합니다. 실제 사용자 데이터나 API 키를 Git에 커밋하지 않습니다.

Hub의 질문(로컬 UI **Ask**)은 검색으로 찾은 파일의 추출 본문, 녹음 전사, 읽은 필기의 글, AI 노트의 블록과 질문만 AI provider로 보냅니다. 외부 provider에는 `cloud_allowed` 블록만, Hub 안 provider에는 `local_only` 블록도 보내고 `blocked` 블록은 보내지 않습니다. 보낼 블록이 없으면 provider를 부르지 않습니다. 답은 저장하지 않으며, 사용자가 Note로 저장할 때만 남습니다(Hub가 확인한 근거가 없는 답은 저장하지 않음). 전송 확인의 승인은 그 질문 하나와 화면에 보인 금액에만 걸립니다. 검색 색인은 `<root>/cache/search.sqlite3`의 cache라 백업하지 않고, Hub를 멈추고 지우면 다음 시작 때 다시 만듭니다. 자세한 것은 [`services/agent/README.md`](services/agent/README.md)의 "검색"과 "질문"입니다.

강의 노트(D36)는 세션에 이어진 녹음 조각과 사진(APP1의 EXIF·XMP·GPS만 지운 JPEG), 그 전사·설명 텍스트를 provider로 보냅니다. 이 Hub의 provider는 Hub 밖 OpenAI 하나이고 로컬 STT가 없으므로, `cloud_allowed`인 녹음·사진만 처리되고 `local_only`·`blocked`는 보내지 않습니다. 키는 DPAPI로 봉인해 data root에 두고 백업하지 않습니다. 월 예산을 정하지 않으면 금액이 드는 전송은 모두 승인을 기다립니다. 실패한 전사를 다시 시도하거나 강의 Capture를 재처리하면 녹음 조각을 다시 보내고 비용을 다시 냅니다. 자세한 것은 [`services/agent/README.md`](services/agent/README.md)의 "강의 노트와 AI provider"입니다.

필기는 사용자가 로컬 UI **Handwriting**에서 누를 때만 provider로 보냅니다(D42). 필기만 검정으로 그린 그림이 가고 쪽의 내용은 가지 않습니다. 누르기 전에 보낼 쪽 수, provider, 모델, 추정 비용을 보이고(실제 청구는 이보다 많을 수 있음), `cloud_allowed`인 문서의 필기만 Hub 밖으로 보냅니다. 자세한 것은 [`services/agent/README.md`](services/agent/README.md)의 "필기 읽기"입니다.

링크를 공유하면 Hub가 그 페이지를 한 번 가져와 보관합니다(D30). 일회용 로그인·구독 해지 링크는 GET만으로 소비될 수 있으므로 공유하지 않거나 Hub를 `serve --no-web-snapshots`로 실행해 끕니다([Windows Hub](services/agent/README.md)의 "웹 스냅샷").

### 강의 제공 자료 지원

강의 Capture는 녹음·사진만이 아니라 교수자/조교가 제공한 PDF, PPT/PPTX, DOCX, XLSX/CSV, HWP/HWPX, 이미지, 오디오·동영상, 자막, 코드·압축 파일, 웹 링크를 여러 개의 첨부 자료로 함께 수집합니다. 원본은 변경 없이 보존하며 파일별 추출기와 출처/페이지/슬라이드/시트/시간 정보가 있는 파생 결과를 생성합니다.

## GitHub Issues

제품 전체 Epic: [#1 CampusLife 통합 대학생활 허브](https://github.com/jemings/CampusLife/issues/1). 의존 관계는 [ROADMAP.md](docs/ROADMAP.md#의존성)에 있습니다.

| 영역 | 이슈 | 선행 |
|---|---|---|
| Contracts | [#20 공통 도메인·Sync API 계약: JSON Schema/OpenAPI 및 golden fixture](https://github.com/jemings/CampusLife/issues/20) | — |
| MVP | [#2 Windows Hub 코어](https://github.com/jemings/CampusLife/issues/2) | #20 |
| MVP | [#4 Sync 전송: Tailscale serve + HTTPS 업로드/다운로드](https://github.com/jemings/CampusLife/issues/4) | #2, #20 |
| MVP | [#19 Device pairing·장치 토큰·revoke](https://github.com/jemings/CampusLife/issues/19) | #2 |
| MVP | [#3 Android Capture](https://github.com/jemings/CampusLife/issues/3) | #4, #19 |
| MVP | [#8 강의 녹음·사진·배포 문서 AI 노트](https://github.com/jemings/CampusLife/issues/8) | #2, #3 (다중 문서 부분은 #5) |
| Ingestion | [#5 다중 파일 강의 자료 연결 및 Extractor Framework](https://github.com/jemings/CampusLife/issues/5) | #2 |
| Ingestion | [#6 PDF·PPTX·DOCX·XLSX/CSV](https://github.com/jemings/CampusLife/issues/6) | #5 |
| Ingestion | [#7 HWP·HWPX](https://github.com/jemings/CampusLife/issues/7) | #5 |
| Ingestion | [#13 ZIP·코드·Jupyter·동영상·자막](https://github.com/jemings/CampusLife/issues/13) | #5 |
| Campus | [#9 통합 Inbox·Suggestion 검토](https://github.com/jemings/CampusLife/issues/9) | #2, #5 |
| Planner | [#10 과제·시험·행사·기회 관리](https://github.com/jemings/CampusLife/issues/10) | #9 |
| Search | [#11 검색·AI 질의·복습](https://github.com/jemings/CampusLife/issues/11) | #2, #5 |
| Sync | [#18 충돌 보존·해소와 Hub 복원 처리](https://github.com/jemings/CampusLife/issues/18) | #4, #19 |
| iPadOS | [#16 Native Study Companion](https://github.com/jemings/CampusLife/issues/16) | #18 |
| iPadOS | [#17 Apple Pencil·PDF Annotation](https://github.com/jemings/CampusLife/issues/17) | #16 |
| UI | [#15 Fold8 적응형 UX](https://github.com/jemings/CampusLife/issues/15) | #3 |
| UI | [#178 iPad 3-pane 학습 화면·키보드·접근성](https://github.com/jemings/CampusLife/issues/178) | #16 |
| Security | [#12 파일 안전·cloud policy·백업](https://github.com/jemings/CampusLife/issues/12) | 각 Phase와 병행 |
| Quality | [#14 E2E 테스트·운영 가이드](https://github.com/jemings/CampusLife/issues/14) | 각 Phase와 병행 |

## 개발

커밋 전에 비밀·개인 자료가 추적되지 않는지 확인합니다: `python3 tools/repo_guard.py` (CI의 `guard` 워크플로가 같은 검사를 돌립니다.)

### 버전

루트의 `VERSION` 한 줄(`M.m.p`)이 Hub와 Android 앱의 버전입니다. 올릴 때는 이 파일만 고칩니다. 새 버전을 내는 순서는 [릴리스 내기](docs/RELEASE.md)에 있습니다. lock 파일이나 빌드 파일에 따로 적힌 버전은 없습니다.

- Hub의 wheel 버전과 Android의 `versionName`은 `VERSION`과 같고, `versionCode`는 `M*1_000_000 + m*1_000 + p`입니다.
- `m`과 `p`는 999까지, 전체는 `0.0.1`부터 `2100.0.0`까지입니다. 숫자 앞의 0이나 `-rc1` 같은 꼬리는 쓸 수 없습니다. 맞지 않으면 두 빌드가 이 파일을 가리키며 멈춥니다.
- `packages/api-contracts`의 버전은 따로입니다. 배포하는 제품이 아니라 저장소 안에서만 쓰는 패키지이고, 그 버전을 읽는 곳이 없습니다. iPadOS 앱도 아직 이 파일을 읽지 않습니다.

## 디자인 프로토타입

[인터랙티브 웹 프로토타입](apps/prototype/index.html) — 브라우저에서 열어 PC / Fold8 접은 화면 / Fold8 펼친 4:3 화면 / iPad Pro 13을 전환해 볼 수 있습니다. 디자인 검토용이며 실제 녹음·동기화·AI와 연결되어 있지 않습니다.
