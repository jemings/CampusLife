# 보안·개인정보·데이터 수명주기

## 기본 원칙

CampusLife는 강의 녹음, 학생 정보, 성적, 행정 문서, 개인 일정 등 민감할 수 있는 데이터를 다룹니다.

- 자료는 주인인 Fold8의 앱 전용 저장소에 있고, 사용자가 연결하면 기록의 사본이 사용자의 비공개 GitHub 저장소에 있습니다(D50, D51, D58). 앱이 네트워크를 쓰는 곳은 GitHub 연결 하나이고, 사용자가 "GitHub 연결"을 누른 뒤에만 `github.com`과 `api.github.com`에, 백업을 복원할 때는 `codeload.github.com`에도 TLS로 요청합니다(D56, D60). 승인은 `api.github.com`에만 보냅니다. 저장소를 정하면 바뀐 기록을 저절로 올리고, 쓰는 요청마다 바로 앞에서 그 저장소가 아직 비공개인지 묻습니다. 묻지 않고 쓰는 길은 코드에 없습니다(`GitDatabase.mayWrite`). 원본은 올리지 않습니다. 지운 기록은 저장소의 앞선 commit에 남고, 연결을 끊거나 앱을 지워도 저장소의 것은 사용자가 GitHub에서 지울 때까지 남습니다. GitHub의 승인은 Keystore 키로 봉인해 백업되지 않는 곳에 두고, 연결을 끊으면 GitHub에도 무효로 해 달라고 한 뒤 지웁니다. 백업은 저장소에 암호화하지 않고 올라가며 "AI로 보내지 않음"인 자료도 들어갑니다. 연결하기 전에 화면이 그것을 말합니다. 원본은 사용자가 "저장"이나 "다른 앱으로 열기"를 누를 때, 그 파일 하나만 앱 밖으로 나갑니다(D52). 원본을 영구 삭제하면 앱이 관리하는 모든 자리(행, Outbox, 파일, 데이터베이스의 빈자리)에서 없어지고, 손상되어 옮겨 둔 기록, 복원하거나 되돌릴 때 따로 둔 기록(D60), 앱 밖의 사본은 남습니다(D53). **원본은 다른 사본이 없습니다**(#312). 이 문서에서 Hub와 pairing, 토큰을 말하는 곳은 Windows Hub 프로그램과, PC·iPad를 더하는 #316의 것입니다.
- 외부 AI API 전송은 유형별 허용 설정과 사용자 제어를 따릅니다.
- 학교/교수자의 녹음·촬영 정책과 참여자 동의를 확인합니다.
- 다른 학생의 음성/얼굴 등 불필요한 개인정보를 수집하거나 분석하지 않습니다.
- 자료 공유 기능은 기본 비활성화합니다.
- API key와 인증 정보는 절대 Git에 커밋하지 않습니다.

## 데이터 분류와 AI 처리 정책 (D8)

필드 이름은 `cloud_policy` 하나입니다. Attachment에 두고, Capture에도 사용자가 정하는 선택 열로 둡니다(아래). Capture를 만들 때 클라이언트가 `명시값 → 과목(Course)의 default_cloud_policy → 전역 기본 local_only` 순서로 해석해 기록합니다.

Capture 자신의 선택 열 `cloud_policy`는 Mutation `patch`로만 씁니다(D38). Hub의 Captures 화면이 hub device로 쓰는 patch도, 기기나 스크립트가 Mutation API로 보내는 patch도 이 열을 씁니다. 파일 없는 링크 Capture는 이 열이 정책이고, 없으면 과목 기본값, 그다음 전역 기본 `local_only`입니다. 파일이 있는 Capture의 정책은 min(파일들, 이 열)이고, 그 min이 파일 바이트와 가져온 페이지에 모두 걸립니다. 파일이 있는 Capture의 이 열은 지금 API patch로만 생깁니다. 생기면 Captures 화면이 파일 줄 아래에 `Capture: <값> (명시값)`으로 보이고, 같은 막기·허용 폼이 파일과 함께 바꿉니다(#195). 강의 세션이 읽는 녹음·사진·파일을 가진 강의 Capture의 이 값은 Captures 화면이 아니라 그 강의 세션 화면의 클라우드 처리 허용이 같은 폼으로 풉니다. 풀면 그 Capture의 녹음·사진·파일과 노트가 다시 처리됩니다(#197). 그런 입력이 없는 강의 Capture(파일 없는 링크, 웹 스냅샷만 가진 Capture)는 노트를 먹이지 않으므로 Captures 화면에서 풀고, 노트는 다시 처리하지 않습니다(#200). 화면에서 링크를 막거나 허용하면 그 값이 기본값과 같아도 링크 자신의 값으로 남아, 나중에 과목 기본값이 바뀌어도 따라 바뀌지 않습니다. 링크를 `cloud_allowed`로 허용하면 가져온 페이지의 글이 Inbox 분류와 Q&A(Ask)로 Hub 밖 provider에 갈 수 있습니다.

| 정책 | 의미 |
|---|---|
| blocked | 보존·해시·형식 검증·텍스트 추출·PDF 렌디션·FTS만. 로컬이든 클라우드든 모델 추론은 하지 않음(렌디션은 모델 추론이 아님, D31) |
| local_only | Hub 안의 로컬 provider만 사용 |
| cloud_allowed | 설정의 provider allow-list로 전송 가능 |

순서는 `blocked < local_only < cloud_allowed`입니다. 과목 기본값을 `cloud_allowed`로 바꿀 때는 "이 과목은 녹음 처리 허용을 확인함"을 한 번 받고 기록합니다. Hub 화면에서는 Item 폼, Suggestion 수락, Conflicts 채택이 칸을 받고 기록합니다. Inbox 일괄 수락은 그런 Suggestion을 수락하지 않고 Suggestion 화면으로 보냅니다. 다른 장치가 sync로 바꾼 기본값은 확인 없이 적용되고 과목 화면이 그렇다고 말합니다(DECISIONS.md D36 "D8 나머지"). 수업 녹음은 교수자/학교 정책을 확인하고 사용자가 허용한 경우에만 cloud 처리를 합니다.

- **파생 데이터 상속:** transcript, 요약, Suggestion, 필기(AnnotationLayer), 필기 OCR처럼 다른 자료에서 나온 데이터의 유효 정책은 `min(입력들)`입니다. 같은 Blob을 가리키는 Attachment가 여럿이면 그중 가장 엄격한 값입니다. 계산은 호출 시점에 하므로 정책을 엄격하게 바꾸면 그 뒤 호출부터 막힙니다. 필기 이월을 받은 PDF의 필기는 옛 판의 정책도 따르고, 옛 판을 purge하면 그때의 값이 남습니다(D42).
- **과목과 강의의 이름:** 어느 파일의 정책에도 걸리지 않으므로 과목의 `default_cloud_policy`(없으면 `local_only`)가 정합니다. 허용하지 않으면 강의 노트와 기간 요약의 요청에 날짜만 붙습니다. 자료의 글에 적힌 이름은 그 자료의 정책을 따릅니다. 과목 기본값에 열린 충돌이 있으면 Hub는 더 엄격한 쪽을 씁니다. 기기의 앱은 충돌을 세지 않고 저장된 기본값을 새 파일에 적습니다.
- **단일 검사 지점:** 모든 provider 호출은 `ProviderGateway.call()`을 거칩니다. adapter를 gateway 밖에서 import할 수 없도록 테스트로 강제합니다.
- **동의 방식은 정책이 아니라 설정입니다:** `confirm_each_send`(전역 또는 과목)를 켜면 전송 전에 provider, 모델, 입력 종류·크기, 예상 비용, 취소 방법을 보여 줍니다. 월 예산·job당 상한을 넘으면 job이 `budget_blocked`로 사용자 승인을 기다립니다. 가격을 모르는 전송은 job마다 한 번 확인을 받고(승인한 뒤 같은 job의 가격 모르는 전송은 다시 묻지 않음), 월 예산·job 상한에 걸리지 않습니다. 지출 합계에는 응답 usage로 계산한 금액이 들어가고, 그 금액도 모르면 0으로 들어갑니다. 월 예산을 정하지 않으면 0으로 봅니다. 승인은 그 job의 지금까지 지출 + 이번 추정 금액에 걸립니다(D36).
- **누를 때만 보내는 필기(D42):** 필기 OCR은 `confirm_each_send`와 상관없이 사용자가 Hub의 `/handwriting`에서 누른 뒤에만 보냅니다. 승인 하나는 전송 하나이고, 복원은 백업에 든 필기의 승인을 지웁니다. 필기만 그린 그림이 가며 쪽의 내용은 가지 않습니다. 정책은 필기, 그 PDF, 원본, 그것을 가진 모든 Capture의 최솟값입니다. "N회 전송됨"은 필기에 따로 세고 PDF에는 세지 않습니다.
- **전송 기록:** 외부 호출마다 네트워크 전에 audit_log `provider_send`(시각, job·요청 키, provider, model, 입력 ref, 바이트, 정책 스냅샷, 확인·예산 승인 여부, 추정 금액)를, 응답 뒤에 `provider_result`(usage, 금액 또는 실패)를 남깁니다. 보낸 본문은 남기지 않습니다(D36). 정책을 엄격하게 바꾸면 "이미 N회 전송됨(회수 불가)"을 표시합니다. Hub의 Captures 화면이 파일마다 외부로 나간 횟수를 정책 옆에 보이고, **클라우드 전송 막기**로 조인 결과와 purge 확인·가져오기 결과에 이 문장을 보입니다. 횟수는 보낼 때 기록한 "닿은 Blob"으로 세므로 나중에 purge해도 줄지 않습니다(D36).
- **`cloud_redacted`는 v1에 없습니다.** 한국어 PII 탐지 재현율이 검증되면(DECISIONS O5) 추가합니다.

## 네트워크 및 인증

- Tailscale tailnet에는 본인 소유 장치만 등록합니다.
- Tailscale ACL/grants의 최소 권한 모델을 검토합니다.
- 인터넷 공유기 포트 포워딩을 하지 않습니다.
- 제품 API는 Agent가 `127.0.0.1`에만 바인딩하고 `tailscale serve`가 HTTPS를 종단합니다(D5). Windows 방화벽에 CampusLife inbound 규칙을 열지 않습니다.
- `tailscale serve`를 거친 요청은 localhost 출처로 보이므로 출처로 권한을 판단하지 않습니다. pairing secret 발급·장치 목록·revoke·재승인 등 관리 기능은 serve에 노출하지 않는 별도 localhost 포트에만 둡니다. 장치 토큰으로는 admin 포트의 어떤 경로도 열리지 않고, sync 포트에는 장치 관리 경로가 없습니다(D23).
- serve가 붙이는 `Tailscale-User-Login` 신원 헤더는 인증 근거로 쓰지 않고 pairing 감사 기록에만 남깁니다(tag가 붙은 장치에서 온 요청에는 채워지지 않음). 한 줄 규칙 밖 문자는 U+FFFD로 바꾸고 256자로 자릅니다.
- Tailscale HTTPS 인증서를 켜면 장치·tailnet 이름이 공개 Certificate Transparency 로그에 남으므로 노트북 장치 이름에 실명·학교명을 쓰지 않습니다.
- SFTP·FolderSync·OpenSSH는 쓰지 않습니다. 해시와 ACK를 우회하는 두 번째 수집 경로가 되기 때문입니다(D5).
- 제품 API는 장치별 토큰으로 모든 요청을 인증합니다(D6).
- 전송은 sha256 검증, 생성자 ID 멱등(D4), `capture.commit` ACK를 사용합니다.
- AI provider 키는 Hub를 돌리는 Windows 사용자의 DPAPI로 봉인한 파일(`provider-keys\<provider>.key`)에 두고, CLI `provider-key set`이 stdin으로 받습니다. DB·로그·백업에는 넣지 않고, 정책과 allow-list를 통과한 전송에서만 읽습니다(D36).
- 로그에 access token, API key, 전체 강의 텍스트를 기록하지 않습니다. Hub는 자기가 발급한 장치 토큰과 pairing secret, 인증에 성공한 Bearer를 로그 redaction에 등록해 지웁니다.
- 로컬 UI는 127.0.0.1 admin 포트에서 12시간짜리 HttpOnly·SameSite=Strict 세션 쿠키로 인증합니다. 쿠키는 포트를 가리지 않으므로, 같은 PC의 다른 포트에서 도는 웹 앱을 브라우저로 열면 그 앱에도 이 쿠키가 전송되고, 그 앱이 같은 이름의 쿠키를 심을 수도 있습니다(잔여 위험). Hub는 다른 앱이 남긴 형식 어긋난 쿠키가 있어도 세션을 읽지만, 쿠키를 가로챈 로컬 앱은 막지 못합니다. 신뢰하지 않는 로컬 웹 앱을 같은 브라우저로 열지 않고, 다 쓰면 로그아웃합니다.

## 웹 스냅샷 (D30)

링크를 공유하거나 가져오면(`url`이 있는 Capture) Hub가 그 페이지를 한 번 가져와 보관합니다. 공지가 바뀌거나 사라져도 근거가 남게 하려는 것입니다. 사용자가 준 URL을 가져오는 일이고 외부 AI 호출이 아니므로 `cloud_policy`와 무관하며 audit_log에 남지 않습니다. job 행과 `web_snapshot` Artifact가 기록입니다.

- **SSRF 차단:** Hub는 127.0.0.1의 admin 포트와 tailnet 장치 가까이에서 돕니다. 페이지는 주소 관문(`webfetch`)으로만 가져옵니다. 관문은 연결하는 자리에서 이름을 풀고, 받은 주소를 모두 거부 표로 판정한 뒤 판정한 주소로만 연결합니다. loopback, 사설, link-local, CGNAT·tailnet 두 범위(100.64.0.0/10, fd7a:115c:a1e0::/48), IPv6 ULA, 멀티캐스트 등이 거부되고, 답 가운데 하나라도 거부 주소면 전부 거부합니다. 리다이렉트마다 다시 풀고 판정하므로 두 번째 해석이 사설 주소를 주는 DNS rebinding도 막힙니다. 규칙과 표는 FILE-INGESTION §10에 있습니다.
- **프록시를 쓰지 않습니다.** `HTTP_PROXY` 같은 환경 변수를 무시하고 직결합니다. 프록시가 이름을 풀면 주소 판정이 의미를 잃기 때문입니다. 프록시가 있어야 밖으로 나가는 네트워크에서는 스냅샷이 실패합니다.
- **보내는 것:** GET 하나와 `User-Agent: CampusLife-Hub/<버전>`, `Accept`, `Accept-Encoding: identity`뿐입니다. 쿠키, 인증 헤더, Referer는 보내지 않고, URL에 사용자 정보(`user:pass@`)가 있으면 가져오지 않습니다. 페이지의 이미지·CSS·스크립트 같은 하위 리소스는 받지 않으므로 추적 픽셀이 Hub의 IP를 알리지 않습니다. 사이트는 Hub의 공인 IP와 그 시각은 봅니다.
- **주의(일회용 링크):** GET만 해도 소비되는 링크가 있습니다. 일회용 로그인 링크, 비밀번호 재설정, 구독 해지, 초대 수락 같은 링크를 공유하면 Hub가 먼저 열어 그 링크가 쓰일 수 있습니다. 이런 링크는 공유하지 않거나 `serve --no-web-snapshots`로 끕니다(전역 설정, Capture별 스위치 없음). 끄면 링크 Capture는 URL만 남고 아무것도 가져오지 않습니다.
- **보관과 삭제:** 받은 본문은 바이트 그대로 Blob 하나로 두고, 원본처럼 attachment·nosniff·CSP sandbox로만 내보냅니다. 페이지를 다시 가져오지 않으며, 스냅샷을 purge하면 그 추출 결과와 함께 지워지고 재처리해도 다시 가져오지 않습니다. 실패해도 재처리하면 한 번 더 가져옵니다.

## 문서 렌디션 (D31)

`serve --libreoffice`를 켜면 Hub가 Office·HWP 파일의 열람용 PDF를 사용자가 설치한 LibreOffice(HWP·HWPX는 그 확장 H2Orestart)로 만듭니다. 모델 추론이나 provider 호출이 아니므로 `cloud_policy`와 상관없이(`blocked` 자료도) 하고, gateway와 `audit_log`를 거치지 않습니다. job 행과 rendition Artifact가 기록입니다.

- **격리:** soffice는 추출 child가 띄우므로 child의 시간·메모리 상한 안에서 돕니다. job마다 새 LibreOffice 프로필을 쓰고 끝나면 지우므로, 사용자가 쓰는 LibreOffice 프로필과 열린 창에 닿지 않습니다. 도구에는 Hub의 환경 변수(토큰 등)를 넘기지 않습니다.
- **문서 안의 활성 내용:** 프로필에 매크로 실행 끔, 액티브 콘텐츠 끔, 신뢰하지 않는 referer 링크 차단, Writer·Calc 링크 갱신 안 함, Calc 재계산 안 함을 먼저 써 둡니다. 구형 .doc·.ppt·.xls는 VBA를 담을 수 있어 이 설정이 전제입니다.
- **남은 위험(soffice의 네트워크):** child의 네트워크 모듈 차단(D29)은 Python child에만 걸립니다. soffice는 별도 프로그램이라 그 네트워크는 Hub가 막지 못합니다. 위 설정이 링크 갱신을 끄지만, 문서가 가리키는 원격 이미지·링크된 개체 같은 자원을 soffice가 여는 경로가 모두 닫혔다고 확인하지는 않았습니다. 열리면 문서를 만든 쪽이 그 문서를 Hub가 연 시각과 Hub의 IP를 알 수 있습니다. 실도구 시험은 soffice의 네트워크 접속을 관찰하지 않습니다. 막으려면 운영체제 방화벽에서 LibreOffice 프로그램의 바깥 연결을 막습니다(Hub가 하지 않음).
- **도구 신뢰:** Hub는 LibreOffice·H2Orestart·Java를 내려받거나 갱신하지 않습니다. 보안 갱신은 사용자가 설치본으로 합니다. 갱신 뒤 Hub를 다시 시작하면 새 버전으로 렌디션합니다.

## 데이터 무결성

- 원본 파일은 불변 저장을 기본으로 합니다.
- 파일마다 SHA-256, 크기, MIME type, 생성/수집 시각을 기록합니다.
- 임시 파일을 검증한 후에만 최종 위치로 atomic move합니다.
- 중복 전송은 같은 ID·같은 내용이면 이전 결과를 돌려주고, 다른 내용이면 `409 id_reuse`로 거부합니다.
- ACK 전 모바일 원본을 자동 삭제하지 않습니다. ACK 후에도 Hub 백업에 포함된 것이 확인되고(`backed_up_at`) 보존 기간이 지난 뒤에만 정리합니다(D14). 예외는 Hub가 즉시 purge한 파일입니다. 그 원본은 백업과 보존 기간을 보지 않고 지웁니다(D25). 주인인 휴대폰은 어떤 경우에도 원본을 저절로 지우지 않습니다. 사용자가 완전히 지울 때만 지웁니다(D51).
- 사용자 삭제는 휴지통(기본 30일)을 거칩니다. 교수자·참여자 삭제 요청은 휴지통을 건너뛰는 즉시 purge로 Blob·파생물·인덱스를 지우고, 백업 세대에는 남아 있음을 알립니다. 그 파일을 담은 휴대폰과 iPad의 원본도 각 기기가 다음에 동기화한 뒤 지워지고, 확인 화면이 그렇게 말합니다. 사용자가 앱 밖에 저장한 파일, 아직 보내지 않은 Capture, 다른 Hub로 옮기기 전에 이전 Hub로 보낸 원본, 앱 데이터베이스를 잃어 이름만 적어 둔 사본은 남고, 동기화하지 않는 기기의 원본도 남습니다(D25). purge는 Blob 단위이고, 그 파일에서 fork한 Note와 카드, 그 파일이 입력이던 저장한 답은 지우지 않고 근거가 지워졌다고 표시합니다(확인 화면에서 함께 지울 수 있음, D21 U2. 카드는 복습 기록과 함께 지워짐, D41). 입력 목록 없이 예전에 저장한 답은 인용한 근거로만 찾으므로, 그런 Note가 있으면 확인 화면이 그 수를 알립니다. 그 PDF나 그 문서의 렌디션에 쓴 필기는 지웠던 획과 이전 revision까지 함께 지우고, 확인 화면이 필기가 있던 쪽 수를 알립니다. 지운 레이어의 id를 기억해, 다른 기기가 늦게 보낸 필기가 되살리지 못하게 합니다(D42). purge 기록(`purge_journal`)은 지운 것의 id와 sha256, 지운 Artifact의 바탕이던 Blob과 그 내용이던 Blob의 sha256만 남기고 글이나 파일명은 남기지 않습니다. 이 기록은 지우지 않고, 백업에도 들어갑니다.
- AI 산출물은 원본과 구분하고 model/prompt/version을 기록합니다. 재실행 결과가 같다고 보장할 수 없으므로 Artifact는 백업 대상입니다(D9).

## 백업과 복구

노트북 단일 저장만으로 장기 보존이 충분하지 않습니다. NAS를 상시 운영하지 않더라도 다음을 권장합니다.

- Windows BitLocker 활성화
- 정기적인 외장 SSD 백업. 백업은 사용자가 로컬 UI나 CLI로 직접 하고, 마지막 백업에서 7일이 지나면 Hub가 경고하며, 드라이브에는 최근 5세대를 남깁니다(D21 U3)
- **Hub는 백업을 암호화하지 않습니다(D21 U1).** 백업 드라이브를 잃으면 그 안의 강의 녹음·문서·DB가 그대로 드러납니다. 백업 드라이브는 백업 후 노트북에서 분리해 따로 보관합니다
- SQLite 일관성 백업
- 원본과 DB를 같은 백업 세대에 포함
- 최소 분기별 복원 테스트. 복원하면 Hub가 새 `epoch`를 발급하고, 다시 승인한 클라이언트가 409 `epoch_changed`를 받아 `since=0`부터 다시 받고 보관한 Mutation을 다시 보냅니다. Hub에 없는 Capture는 그 재전송을 따라 다시 올라갑니다(D24)
- **복원하면 active였던 클라이언트 장치가 모두 `dormant`가 되어 다시 승인해야 합니다(D21 U6).** 복원 안내가 장치마다 id와, 복원한 root를 넣은 명령(`campuslife-hub --root <복원한 root> approve <id>`)을 적습니다. 손에 있는 장치만 그 명령이나 로컬 UI "Devices"로 승인합니다. 분실한 장치는 승인하지 말고 같은 `--root`로 `revoke <id>`합니다. 승인하면 그 장치가 쥔 토큰으로 다시 동기화하기 때문입니다. revoked 장치는 revoked로 남고 승인할 수 없습니다. 그래서 백업 뒤에 revoke한 장치도 다시 active가 되지 않습니다. 반대로 백업 뒤에 pairing한 장치는 복원된 Hub가 모르므로 다시 pairing합니다
- **백업 뒤에 한 purge는 복원으로 되돌려집니다.** 복원 뒤에는 백업 시각 이후 purge한 파일을 다시 purge합니다(Hub의 복원 안내가 그 시각을 알려 줌)
- 백업이 한 번도 돌지 않았으면 모바일 원본 자동 정리가 일어나지 않습니다(D14)
- 학기 종료 시 portable export 생성

절차와 주의 사항은 [`services/agent/README.md`](../services/agent/README.md)의 "백업"·"복원"에 있습니다.

OneDrive 등 동기화 클라우드를 추가하는 경우 암호화, 공유 링크, 보존 정책과 삭제 동작을 별도로 검토합니다. 동기화와 백업은 동일하지 않습니다.

## 외부 AI provider

OpenAI API 공식 정책 안내에 따르면 API 입력과 출력은 명시적으로 opt-in하지 않는 한 모델 학습에 사용되지 않습니다. 다만 기본 abuse monitoring 로그에 고객 콘텐츠가 포함될 수 있고 일반적으로 최대 30일 보관될 수 있으며 endpoint별 application state 정책도 다릅니다. Zero Data Retention 등은 자격 및 별도 승인 조건이 있습니다.

참고: https://developers.openai.com/api/docs/guides/your-data

"학습에 사용되지 않는다"를 "어떤 데이터도 저장되지 않는다"와 혼동하지 않습니다. 사용 시점의 provider 정책과 endpoint별 저장·보존 정책을 확인합니다.

## 학교 정책 및 동의

- 강의 녹음·사진 촬영 전에 강의계획서, 학교 규정, 교수자 안내를 확인합니다.
- 허용되지 않는 강의의 자동 녹음/촬영은 사용하지 않습니다.
- 다른 학생이 포함된 음성·이미지의 외부 전송과 공유를 최소화합니다.
- 교수자/참여자의 요청이 있으면 해당 Capture를 중단하거나 삭제할 수 있어야 합니다.
- 학교 자료 및 저작물은 개인 학습 목적의 허용 범위와 이용 약관을 준수합니다.

## 위협 모델 최소 요구사항

| 위협 | 요구사항 |
|---|---|
| 노트북 분실/도난 | BitLocker, 계정 잠금, API key 보호 |
| Fold8/iPad 분실 | 화면 잠금, 앱 로컬 파일 최소 노출, 장치 revoke(되돌릴 수 없음), dormant가 된 분실 장치는 승인하지 않음 |
| pairing 화면을 엿보거나 찍음 | QR·수동 코드는 5분·1회용, 새 코드가 이전 코드를 끝냄, 재사용되면 거부하고 처음 등록된 장치도 revoke, pair 실패 rate limit |
| tailnet 내부 다른 장치의 접근 | Tailscale ACL/grants, 장치 토큰, admin 기능은 localhost 전용 |
| 임의 네트워크 접근 | Tailscale 인증, 방화벽 제한, 서비스 인증 |
| 중간에 끊긴 업로드 | checksum, temp path, ACK, retry |
| 중복 작업/AI 비용 증가 | idempotency, job state, budget guard |
| AI 환각 | source provenance, uncertainty, review |
| 원본 우발 삭제 | ACK 후에도 보존, 휴지통, 별도 백업 |
| 백업 드라이브 분실 | 백업은 암호화하지 않음(U1): 분리 보관, 복원 뒤 모든 장치 재승인 |
| 렌디션할 문서의 매크로·링크·원격 자원 | job마다 새 프로필에 매크로·액티브 콘텐츠·링크 갱신을 끄는 설정, 도구 env 최소화, child 상한. soffice 자신의 네트워크는 막지 않음(남은 위험, D31) |
| Hub가 가져오는 URL로 내부망 접근(SSRF) | 주소 관문 한 곳에서 해석한 주소를 판정하고 판정한 주소로 연결, 리다이렉트마다 재판정, 프록시 무시, 쿠키·인증 헤더 없음(D30) |
| 민감 정보 외부 전송 | 자료별 cloud_policy, ProviderGateway 단일 검사, confirm_each_send, audit_log |


## Multi-device Security

- 각 Android/iPadOS 설치는 독립적인 Device ID와 토큰을 갖는다. Windows 로컬 UI는 localhost admin 포트를 쓰며 장치 토큰이 필요 없다.
- 신규 장치는 Windows Hub 로컬 UI "Devices"에 띄운 일회성 QR 또는 수동 코드(유효 5분, 128-bit secret)로 등록한다. 화면에 띄우는 행위가 물리적 승인이므로 별도 승인 단계는 없다. 실패 시도는 rate limit을 걸고(`POST /v1/pair`만, 10분에 10회), 이미 쓴 secret이 다시 오면 그 secret으로 발급된 장치도 revoke한다.
- pairing secret은 POST 응답 본문에만 담기고 URL에 두지 않는다. admin 페이지는 `Cache-Control: no-store`이고, QR은 서버가 그린 인라인 SVG라 CSP가 막는 script나 inline style이 없다. 장치 이름과 앱 버전은 escape하고, 같아 보이는 이름은 이름 옆의 장치 id 앞 8자와 pairing 시각으로 가린다.
- 장치 토큰은 256-bit 무작위 불투명 토큰이다. 토큰과 pairing secret은 Hub DB에 SHA-256 hex로만 저장하고, 로그와 `audit_log`에도 남기지 않는다. 클라이언트는 Android Keystore 기반 암호화 저장소, iPadOS Keychain(`AfterFirstUnlockThisDeviceOnly`, 앱만 씀)에 보관한다. Share Extension(#167)은 토큰이 필요 없어 access group을 두지 않는다(D6, D37, MULTI-DEVICE §4).
- 토큰은 만료 없이 장치별로 재발급·폐기할 수 있다. 짧은 만료를 두지 않는 이유는 오프라인 복귀 후 잠김과 iPadOS 백그라운드 전송 401을 피하기 위해서다. 재발급 중에는 새 토큰이 처음 성공할 때까지 옛 토큰이 유효하다. 기본 90일(`serve --dormant-after-days`) 동안 접속이 없으면 `dormant`가 되어 재승인이 필요하다.
- 분실한 iPad/Fold8을 로컬 UI "Devices"나 `campuslife-hub revoke <id>`로 revoke하면 다음 요청부터 `device_revoked`로 거부하고 열린 업로드 세션을 지운다. 이미 인증된 요청은 끝까지 간다. 다른 장치와 데이터는 영향받지 않는다.
- 재승인은 같은 device_id와 토큰을 되살리므로, 승인 화면은 마지막 접속·거부 시각을 보여 주고 "손에 있는 장치만 승인하라"고 경고한다.
- pairing(성공·실패), revoke, 재승인, dormant 전환, 토큰 재발급과 옛 토큰 폐기는 `audit_log`에 남는다. append-only이고 Hub가 지우지 않는다(백업에 함께 들어감).
- 로컬 cache와 offline Outbox에도 민감한 자료가 남는다. 앱은 따로 암호화하지 않고 OS의 저장소 암호화(Android는 credential-encrypted 저장소)에 맡기며, 앱 잠금은 두지 않는다(D25). 앱 잠금은 빠른 캡처를 막고, 사용자 인증에 묶인 키는 잠긴 기기의 백그라운드 업로드를 깨기 때문이다. iPadOS(#16)도 같은 결정을 따른다.
  - OS 암호화는 화면 잠금이 있어야 뜻이 있으므로, Android 앱은 화면 잠금이 없으면 모든 목적지 위에 경고한다.
  - Android 앱 데이터는 클라우드 백업과 기기 이전에서 모두 빠진다(`allowBackup=false`, `dataExtractionRules`의 전 도메인). Android 앱에는 장치 토큰이 없다(D51). 자세한 위치와 없어지는 때는 `apps/android/README.md`에 있다.
- iPadOS background URLSession task는 인증 만료/작업 복구 상황을 고려하고 로그에 credential이나 문서 내용을 남기지 않는다.
- Tailscale 연결 여부만으로 앱 사용자를 인증된 것으로 취급하지 않는다. Tailscale network policy와 CampusLife application auth를 함께 적용한다.
- 각 자료의 `cloud_policy`는 장치가 바뀌어도 동일하게 적용한다.
- 충돌로 제출이 거부된 값은 ConflictRecord로 보존하고, 사용자 결정 전 삭제하지 않는다(D18).
