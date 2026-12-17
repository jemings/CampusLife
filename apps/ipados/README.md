# CampusLife iPadOS Companion

이 디렉터리는 iPad Pro 13을 위한 네이티브 Study Client의 프로젝트 시작점입니다.

## 역할
- 강의별 PDF/PPT/문서 열람
- AI 요약과 원본 자료를 나란히 비교
- Apple Pencil로 PDF 페이지에 필기/주석
- Files/Share Extension으로 자료를 CampusLife Inbox에 수집
- 오프라인 자료 열람과 pending annotation 저장
- Windows Hub와 공통 HTTPS Sync API로 동기화

## 기술 선택
- SwiftUI: navigation과 adaptive multi-column workspace
- PencilKit: Apple Pencil drawing 및 PKDrawing source 보존
- PDFKit: PDF rendering과 page navigation
- Share Extension / fileImporter: 자료 수집
- URLSession background configuration: 파일 transfer. 백그라운드 세션은 파일 기반 업로드만 지원하므로 큰 파일은 chunk 임시 파일 단위로 task를 만든다
- Keychain: 장치 토큰 (만료 없는 불투명 토큰, revoke로 무효화 — DECISIONS D6)
- SQLite(GRDB 등): `packages/api-contracts`의 sync 테이블 DDL을 따르는 offline cache와 outbox
- App Group: Share Extension과 본 앱이 공유하는 outbox 컨테이너. Extension은 사본만 기록하고 업로드는 본 앱이 한다
- API client: `packages/api-contracts`의 JSON Schema와 golden fixture로 검증 (코드 생성은 선택)

## 데이터 원칙
- 원본 Attachment를 수정하지 않습니다.
- PencilKit drawing은 (Blob, page, 이 장치) 단위 AnnotationLayer로 별도 저장합니다. 다른 장치의 레이어는 겹쳐 그리되 읽기 전용입니다(DECISIONS D12).
- 레이어는 `drawing.pkd`(PencilKit 원본)와 `strokes.v1.json`(표시 방향 페이지 기준 0–1 정규화 좌표)을 함께 가집니다. PDFKit의 0-based 페이지는 경계에서 1-based로 바꿉니다.
- PPT/DOCX/HWP 등은 Hub가 만든 PDF 렌디션 Blob으로 표시하고, 필기는 그 렌디션에 고정됩니다.
- Windows/Android용 PDF overlay는 Hub가 `strokes.v1.json`으로 렌더링합니다. iPad는 overlay를 만들지 않습니다.
- Hub ACK 전 pending changes와 원본 파일을 자동 삭제하지 않습니다.
- 충돌이 발생하면 last-write-wins로 덮어쓰지 않습니다. 레이어 rev 불일치는 형제 레이어로, Note 본문 충돌은 ConflictRecord로 보존합니다.
- 마감·일정 알림은 동기화된 Item의 `fields.reminders[]`로 `UNUserNotificationCenter`에 로컬 예약합니다. 모든 kind의 리마인더와(진행 상태로 거르지 않음), 켜 두었으면 과목 `schedule_slots`의 수업 시작 리드 전 알림을 30일 안에서 가까운 64개까지 둡니다(iOS 대기 알림 상한).
- 수업 전 알림은 이 기기만의 설정이고 처음에는 꺼져 있습니다(휴대폰이 울림). 리드는 0–120분, 기본 10분이며 UserDefaults에 둡니다. 알림 권한은 "알림" 화면의 "알림 허용"에서만 묻습니다. 앱이 앞으로 올 때마다(실행할 때 포함) 권한 상태를 묻지 않고 읽고, 권한이 없어 알림이 울리지 않으면 이 화면이 그렇게 알립니다.
- 예약은 쓰기(무언가 넣었을 때), 동기화 pass 뒤, 앱이 앞으로 올 때, 알림 설정을 바꿀 때, 시스템 시간대가 바뀔 때 다시 맞춥니다. 계획에 없는 대기 알림은 지웁니다. 백그라운드에서는 파일 전송이 끝나 시스템이 앱을 깨웠을 때의 pass 뒤에만 다시 맞추므로, 앱을 열지 않으면 늦게 바뀐 일정이 반영되지 않을 수 있습니다(D19).
- Inbox는 열린 Suggestion 카드와 아직 분류되지 않은 Capture를 보여 줍니다. AI 제안은 사용자가 "수락"해야 Item이 되고(D9, D10), "수락"·"고쳐서 수락"·"거절"은 Mutation으로 Outbox에 쌓여 Hub가 판정합니다. Hub가 받지 않은 카드는 "다시 결정"을 누른 뒤에 다시 결정합니다. 이 기기가 결정한 카드는 마지막 결정 순으로 200개까지만 남겨 보입니다. 근거 발췌는 추출 본문에서 500자(UTF-16)까지 읽어 메모리에 최근 256개만 두며, "내려받은 자료 지우기"를 하면 함께 잊습니다. 받지 못한 발췌는 근거가 다시 보일 때나 "다시 시도"로 다시 받습니다. 근거 중 `pdf_page`만 자료 뷰어의 그 쪽을 엽니다.
- "강의"는 Hub가 보낸 강의 세션을 과목별로 보여 주고, 강의 상세에서 그 세션의 AI 노트(Hub의 current lecture_note), 이전 노트, 그 노트에서 가져온 내 노트, 자료, 녹음을 보입니다. 노트와 녹음 세그먼트의 전사는 열 때 Hub에서 받아 "Hub의 자료"와 같은 사본 LRU 캐시에 두므로, 열어 본 적 없는 노트·전사는 오프라인에서 열리지 않고 "내려받은 자료 지우기"를 하면 함께 지워집니다. 미리 받거나 보관하지 않습니다. AI가 쓴 글은 Markdown으로 읽지 않고 쓴 그대로 보입니다. 노트가 없거나 새로 만드는 중인지는 Hub가 계산한 세션의 처리 요약만 보고 말하며, 다시 만들기·보내기 승인은 노트북의 Hub 화면에서 합니다.
- 근거는 Hub와 같은 자리를 엽니다. 녹음 근거는 Hub와 같은 규칙(타임라인과 남아 있는 세그먼트의 seq)으로 세그먼트와 위치를 찾고, 찾지 못하면(타임라인이 없거나 그 세그먼트가 지워짐) 처음부터 열지 않고 "녹음에서 이 자리를 찾지 못함"이라고 말합니다. 사진 근거는 사진 전체를 보이고 영역 상자는 그리지 않습니다. 녹음은 그 세그먼트의 전사 옆에서 재생되고, 지금 들리는 줄이 표시되며 줄을 누르면 그 시각부터 재생합니다.
- "수집"은 최근에 담은 50개를 어디서 왔는지(가져오기·공유·붙여넣기), 언제, 전송 상태(보낼 차례·올리는 중·다시 시도 대기·보냄·확인 필요·이전 Hub에 보냄)와 함께 보입니다. "파일 가져오기"는 고른 파일 여러 개를 한 Capture로 담고, 넣을 곳은 "Inbox에만"(기본) 또는 과목의 그날 강의(날짜 기본값은 Asia/Seoul의 오늘)입니다. 강의를 고르면 그날의 강의 세션을 찾거나 만들어 그 세션에 대한(about) 자료로 보내고, 파일은 그 과목의 기본 클라우드 정책을 따릅니다. 그 밖의 파일은 로컬 전용입니다. 폴더는 가져오지 않습니다.
- 다른 앱의 "다음으로 열기"로 받은 파일은 하나씩 "공유" Capture가 됩니다. 시스템이 `Documents/Inbox`에 둔 사본은 담은 뒤 지우고, 담기 전에 앱이 끝났으면 다음 실행 때 담습니다. 담을 수 없는 폴더는 지우고, 담지 못한 다른 파일은 남겨 다음 실행 때 다시 담으며, 그 뒤의 파일은 그대로 담습니다. "붙여넣기"는 글이 URL 하나뿐이면 그 URL을, 아니면 글을 텍스트 파일로 담습니다.
- 담는 파일은 이 기기 저장소의 `blobs/`에 복사하고 해시합니다. 같은 내용은 사본 하나를 여러 Capture가 함께 씁니다. 보낸 뒤에도 사본은 지우지 않습니다(정리는 #168). 복사하다 끝난 임시 파일(`incoming-*.part`)은 다음 실행 때 지웁니다. Capture 기록이 실패하면 그때 `blobs/`에 둔 사본 중 다른 Capture가 쓰지 않는 것을 지웁니다. 사본을 둔 뒤 기록을 마치기 전에 앱이 죽으면 그 사본은 남습니다(정리는 #168). Hub가 받지 않은 Capture("확인 필요")는 그 행의 "버리기"로 지우고, 그때 다른 Capture가 쓰지 않는 사본도 함께 지웁니다.
- 파일은 시스템의 백그라운드 전송 task가 보냅니다. 앱을 떠나거나 닫아도 맡긴 chunk는 계속 가고, 모두 끝나면 시스템이 앱을 깨워 앞에서와 같은 동기화 pass를 한 번 돌립니다. 그 밖에 백그라운드에서 스스로 도는 동기화는 없습니다. 보낼 chunk는 저장소 폴더의 `upload-chunks/`에 한 번에 4개까지 임시 파일로 두고 task가 끝나면 지웁니다. 한 chunk로 끝나는 파일은 원본에서 바로 보냅니다.
- 50 MB가 넘는 파일은 Wi-Fi처럼 비싸지 않은 망을 기다려 보냅니다. "동기화" 화면의 "비싼 망에서도 큰 파일 보내기"(이 기기만의 설정, 처음에는 꺼짐)를 켜면 셀룰러에서도 보냅니다.
- 앱이 앞에 있을 때 울릴 시각이 된 알림도 배너·소리로 보이고 알림 목록에 남습니다. 알림을 누르면 앱이 열릴 뿐 Item 화면으로 가지 않습니다.

## 구현 순서
0. 배포·서명 방식 확정 (무료 계정의 App Group·Background Modes·Share Extension 가능 여부, DECISIONS O7)
1. Xcode project, SwiftUI shell, device enrollment
2. common API client와 offline data store
3. 강의 세션별 자료 목록 및 PDFKit viewer
4. PencilKit page annotation layer
5. annotation sync와 Hub overlay 확인
6. Share Extension, file import, background URLSession
7. Stage Manager, Split View, orientation, external keyboard 접근성 테스트

상세 계약은 [Multi-device Architecture](../../docs/MULTI-DEVICE-ARCHITECTURE.md), 화면 정책은 [UX Design](../../docs/UX-DESIGN.md)을 참고합니다.

실제 iPadOS 앱 소스와 Xcode project는 구현 이슈에서 생성합니다. 이 디렉터리 README만으로 빌드 가능한 앱을 의미하지 않습니다.
