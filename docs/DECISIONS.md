# CampusLife 설계 결정 기록

구현 전에 확정해 두는 구조 결정입니다. 다른 문서와 이 문서가 다르면 이 문서가 우선합니다. 결정을 바꿀 때는 새 항목을 추가하고 기존 항목을 `대체됨`으로 표시합니다.

각 항목은 **문제 → 검토한 안 → 결정 → 결과** 순서로 적습니다.

**불변식.** 아래 결정들은 모두 이 다섯 규칙을 지킵니다.
1. Hub는 모든 공유 상태가 직렬화되는 유일한 지점입니다. 클라이언트가 Hub에 보내는 것은 Blob과 Mutation뿐입니다. *(D50으로 대체됨: 그 지점은 주인 기기 하나이고, 주인은 휴대폰입니다)*
2. 모든 바이트는 sha256으로 식별되는 불변 Blob입니다. 파일명, 경로, "버전"은 Blob을 가리키는 메타데이터입니다.
3. 모든 상태는 소유자가 정확히 하나입니다.
4. AI 산출물은 불변이고, AI 제안은 엔터티가 아닙니다. 엔터티는 사용자의 확정으로만 생깁니다.
5. 외부 AI 호출은 Hub의 단일 검사 지점을 통과해야만 나갑니다. *(D50으로 대체됨: 호출하는 기기의 단일 검사 지점입니다. 휴대폰의 것은 #315에서 만들고, 그 전에는 휴대폰이 외부 AI를 호출하지 않습니다)*

---

## D1. 상태는 소유자별로 분리하고, 사용자 데이터의 쓰기 경로는 Mutation 하나다

**문제:** Capture 상태 필드 하나에 모바일 전송, Hub 수신, AI 처리, 사용자 검토 상태가 섞여 있었습니다. 문서마다 목록도 달랐습니다(ARCHITECTURE `LOCAL_READY → … → COMPLETED`, DOMAIN-MODEL Capture 상태, FILE-INGESTION 처리 상태 14개). 한 필드를 Android와 Hub가 둘 다 쓰는 구조였습니다. 또한 SyncCursor는 Hub 엔터티로 적혀 있었지만 실제로 cursor를 아는 쪽은 클라이언트입니다. Windows UI가 DB에 직접 쓰는 두 번째 쓰기 경로가 생길 여지도 있었습니다.

**검토한 안:**
- A. 엔터티마다 상태 필드를 두고 클라이언트와 Hub가 각자 갱신한다.
- B. 상태를 소유자별로 나누고, 남이 소유한 상태는 읽기 전용 사본으로만 갖는다.

**결정:** B.

| 소유자 | 상태 | 쓰기 경로 |
|---|---|---|
| Hub (시스템) | Attachment 메타(blob, 감지 MIME), Artifact, Suggestion, ProcessingJob, `change_seq`, `backed_up_at`, 계산된 `processing_summary` | Hub 내부 코드만 씁니다. 클라이언트에는 변경 피드로 읽기 전용 전달합니다 |
| 사용자 (어느 장치에서든) | Item, Relation, Tag, AnnotationLayer, `cloud_policy`, Suggestion 수락·기각, ConflictRecord 해소 | **오직 Mutation**으로만 씁니다. Windows 로컬 UI도 같은 Mutation 적용 함수를 호출합니다 |
| 클라이언트 로컬 | Capture 봉인 상태(`open / sealed`), 전송 상태(`pending, uploading, committed, retry_wait, needs_attention`), sync cursor, 캐시 | 해당 클라이언트만 씁니다. Hub에는 진단용 heartbeat로만 보고합니다 |

*(D50으로 대체됨: `change_seq`, Mutation의 적용, Attachment 메타는 주인 기기의 것이고, 사용자 데이터의 유일한 쓰기 경로는 주인의 적용기입니다. 주인에게는 sync cursor와 캐시가 없습니다. ProcessingJob, Artifact, Suggestion은 #315까지 Windows Hub 프로그램에만 있습니다)* *(D51로 보충: 주인에게는 전송 상태도 없습니다. `open`인 Capture만 따로 있고, 봉인하면 행이 됩니다)*

- 처리 상태는 `ProcessingJob.state`(`pending, running, retry_wait, succeeded, failed, blocked, cancelled`)에만 저장합니다. 실패·부분 성공의 이유는 `outcome_code`(`unsupported, password_required, corrupt, needs_conversion, partial, policy_blocked, budget_blocked`)로 남깁니다. *(D20으로 대체됨: `unsafe_input`이 더해짐(U3))*
- 화면의 "처리 중 / 일부 실패 / 완료"는 job을 집계한 계산값입니다. Hub가 이 값을 `processing_summary`로 피드에 실어 보냅니다.

**결과:**
- Hub DB에 쓰는 경로는 "Mutation 적용기"와 "파이프라인" 두 개뿐이고, 충돌 판정 지점은 하나입니다.
- Capture·Attachment에는 상태 필드가 없습니다.
- SyncCursor는 Hub 엔터티가 아닙니다. Hub는 관측용 `last_pulled_seq`만 기록합니다.

---

## D2. 원본은 sha256 Blob 저장소에 한 번만 두고, 문서·묶음 개념은 Blob·Capture·Relation으로 표현한다

**문제:**
- 저장 레이아웃 `originals/YYYY/<capture-id>/`는 같은 PDF를 두 번 공유하면 사본이 두 개 생기는 구조였습니다. "원본 복제 없이 Relation 사용"이라는 규칙을 보장하지 못했습니다.
- 같은 대상을 가리키는 엔터티가 여러 개 겹쳐 있었습니다. Document, DocumentVersion, DocumentRevision이 하나의 대상이었고, CourseMaterialSet은 Capture(첨부 묶음)·LectureSession(강의 단위)과 역할이 겹쳤습니다.
- 데이터 루트 기본값 `D:\`는 D: 드라이브가 없는 노트북에서 동작하지 않습니다.

**검토한 안:**
- A. Capture별 경로 + DB 중복 검사, 문서 엔터티 유지.
- B. 내용 주소(content-addressed) Blob 저장 + "bytes 정체성 = Blob, 수집 경위 = Capture, 무엇에 관한 것인가 = Item + Relation"의 세 축.

**결정:** B.
- 원본은 `blobs/<sha[0:2]>/<sha[2:4]>/<sha256>`에 확장자 없이 읽기 전용으로 저장합니다. 임시 업로드 디렉터리는 같은 볼륨에 둡니다. 그래야 이동(rename)이 원자적입니다.
- Attachment는 `(attachment_id, capture_id, blob_sha256, original_filename, declared_mime, captured_at, cloud_policy?)` 참조 행입니다. 서로 다른 Capture의 Attachment가 같은 Blob을 공유합니다.
- 없앤 엔터티와 대체 방식:
  - **Document·DocumentRevision 삭제.** 개정판은 새 Blob입니다. "B가 A의 개정판"은 Attachment 간 Relation `supersedes`로 표현합니다. AI가 감지하면 Suggestion, 사용자가 확정하면 Relation입니다. *(D28로 대체됨: `supersedes`는 blob↔blob Relation이고, #8 PR7a가 결정적 감지로 Suggestion을 냅니다(D36))*
  - **CourseMaterialSet 삭제.** 배포 정보(`distributed_by`, `distributed_at`, 설명)는 그 자료를 들여온 Capture의 `origin`에 들어갑니다. "4주차 강의 자료"는 Relation(attachment → LectureSession Item)입니다.
  - **Source 삭제.** `Capture.origin`으로 흡수합니다.
  - **ExtractorRun 삭제.** ProcessingJob이 대신합니다.
- 추출 결과(ContentBlock), PDF 렌디션, 필기는 모두 Blob 해시에 고정합니다. 그래서 같은 파일은 추출도 한 번만 합니다.
- 데이터 루트는 설치 시 선택하며 기본값은 `%LOCALAPPDATA%\CampusLife`입니다. OneDrive·Dropbox 같은 동기화 폴더 아래면 거부합니다. SQLite가 동기화 클라이언트와 충돌하기 때문입니다.
- 삭제와 정리:
  - Attachment를 tombstone 처리한 뒤 휴지통(기본 30일)을 거칩니다. 그다음 어떤 Attachment·Artifact·AnnotationLayer도 참조하지 않는 Blob만 정리합니다.
  - commit되지 않은 업로드 Blob은 7일 뒤 정리합니다.
  - 교수자·참여자가 삭제를 요청하면 휴지통을 건너뛰는 즉시 purge 경로를 씁니다. Blob과 파생물, 인덱스까지 지우고, 백업 세대에는 남아 있음을 UI에 알립니다.
- 사람이 읽을 수 있는 `과목/날짜/원래파일명` 트리는 export 기능으로 생성합니다.

**결과:**
- 클라이언트가 몰라도 되는 엔터티가 다섯 개 줄었습니다.
- 파일 하나를 여러 강의에 연결하는 일은 Relation 행을 하나 추가하는 것뿐입니다.
- 교차 문서 분석의 범위는 "한 LectureSession Item에 Relation으로 연결된 모든 Attachment"입니다.

---

## D3. 동기화는 상태 기반 변경 피드이며, 복원은 `epoch`로 감지한다

**문제:**
- SyncEvent(operation), stream_id, 서버 쪽 SyncCursor, "retention을 벗어나면 full reconcile"이 따로 정의되어 있었습니다. 이벤트 로그를 보관하고 만료시키는 별도 체계가 필요한 설계였습니다.
- Hub를 백업에서 복원하면 sequence가 되감기는데, 클라이언트가 이를 감지할 방법이 없었습니다. 그러면 클라이언트 cursor가 Hub보다 앞서서 이후 변경을 영원히 놓칩니다.

**검토한 안:**
- A. append-only 연산 로그를 재생한다.
- B. 행마다 `rev`(마지막 쓰기 시점의 전역 `change_seq`)를 두고, cursor 이후 바뀐 행의 **현재 상태**를 내려준다.
- C. CRDT 복제.

**결정:** B.
- Hub에는 SQLite 전역 카운터 `change_seq`가 하나 있습니다. 동기화 대상 테이블의 쓰기는 같은 트랜잭션에서 `change_seq += 1`을 하고 그 값을 행의 `rev`에 넣습니다.
- `GET /v1/changes?since=<seq>&limit=500`은 다음을 돌려줍니다: `{hub_id, epoch, changes:[{type, id, rev, deleted, data}], next_since, has_more}`. 스트림은 하나입니다. *(D20으로 대체됨: 항목 구분 키는 `type`이 아니라 `entity`(E18))*
- cursor는 클라이언트가 저장합니다. 같은 페이지를 다시 받아도 행을 덮어쓰기만 하므로 멱등입니다. full reconcile은 `since=0`과 같은 경로입니다.
- tombstone은 휴지통 purge 후에도 `(id, deleted)` 행으로 남깁니다. 작아서 무기한 보존할 수 있으므로 "retention 초과" 상황이 없습니다.
- **`hub_id`와 `epoch`:** 모든 응답에 싣습니다. `epoch`은 복원하거나 새 노트북으로 이전할 때 새로 발급합니다. *(D50으로 대체됨: 첫 실행에 주인 기기가 `hub_id`와 함께 발급하고, 되살리거나 주인을 다른 기기로 옮길 때만 새로 발급합니다)* 클라이언트는 epoch가 바뀐 것을 보면 다음을 합니다. *(D24로 대체됨: 클라이언트는 응답의 epoch을 비교하지 않습니다. `GET /v1/changes`·`POST /v1/mutations`에 기준 epoch(`CampusLife-Epoch`)을 싣고, Hub가 409 `epoch_changed`로 답하면 캐시를 비우고 `since=0`부터 받고 보관한 Mutation을 미전송 Mutation 앞에 처음 순서대로 다시 보냅니다. Hub에 없는 Capture는 그 재전송의 `retry{missing_blobs}`를 따라 다시 올립니다)*
  1. 로컬 캐시를 버리고 `since=0`부터 다시 받습니다.
  2. ACK를 받았지만 Hub에 없는 Capture를 다시 올립니다. D14의 보존 규칙 덕분에 원본이 아직 남아 있습니다.
  3. 미전송 Mutation을 다시 보냅니다.
- 클라이언트는 pairing 때 저장한 `hub_id`와 응답의 `hub_id`가 다르면 동기화를 중단합니다.
- 피드에 넣지 않는 것: ContentBlock, ProcessingJob 상세, FTS. 파생 콘텐츠는 Artifact Blob으로 필요할 때 받습니다. Artifact·Suggestion의 메타데이터 행은 피드에 포함합니다.
- 감사가 필요한 사건(외부 AI 전송, 삭제, revoke, 충돌 해소)은 Hub 전용 append-only `audit_log`에 기록하고 동기화하지 않습니다.
- CRDT는 쓰지 않습니다. Hub가 유일한 권위이고 모바일끼리 직접 동기화하지 않는 구조라 이득이 없습니다. 같은 Note를 두 기기에서 자주 충돌시키는 사용 패턴이 관측되면 재검토합니다.

**결과:** 클라이언트 sync 엔진은 "cursor 하나 + 페이지 루프 + upsert"가 전부입니다.

---

## D4. ID는 생성자가 만드는 UUIDv4이며, 그 ID가 곧 멱등 키다

**문제:** "capture_id/attachment_id 및 idempotency key"처럼 ID와 멱등 키가 별개 개념인 것처럼 적혀 있었습니다.

**검토한 안:** UUIDv4 / UUIDv7 / ULID, 그리고 별도 `Idempotency-Key` 헤더.

**결정:**
- 엔터티, Mutation, Capture, Attachment ID는 생성한 쪽(클라이언트 또는 Hub)이 만드는 소문자 UUIDv4입니다.
  - 순서는 ID가 아니라 Hub의 `change_seq`가 정합니다.
  - UUIDv7은 Kotlin·Swift 표준 라이브러리에 생성기가 없어 세 언어에 같은 구현을 따로 넣어야 하므로 택하지 않았습니다.
- 같은 것을 나중에 다시 만들 수 있는 자리에서는 ID를 새로 뽑지 않고 파생합니다: Hub의 수락(D24)과 Item 폼(D35), iPad의 "새 항목" 폼(D39). sha256의 앞 16바이트를 UUIDv4로 적습니다. 두 폼은 `<seed>/<역할>/<순서>`의, 수락은 그 Mutation id의 sha256입니다. iPad 폼의 Mutation은 역할에 내용의 해시도 넣어, 한 폼이 만든 것과 다른 내용을 이 기기에서 가립니다(D39). *(#176, 2026-12-23. 그 전에는 Hub의 코드에만 있었습니다.)*
- Blob ID는 sha256 소문자 hex입니다.
- 같은 ID + 같은 내용이 다시 오면 이전 결과를 그대로 돌려줍니다. 같은 ID + 다른 내용이면 `409 id_reuse`로 거부합니다. *(D20으로 대체됨: Mutation 배치 안에서는 HTTP 200 안의 `rejected{reason: id_reuse}`(E12))*
- ProcessingJob은 `job_key = hash(job_type, 입력 blob/artifact 해시 목록, pipeline_version, provider, model, prompt_version, params)`에 UNIQUE를 겁니다. 같은 키면 기존 Artifact를 재사용합니다. 사용자가 명시적으로 "다시 생성"을 누를 때만 params에 nonce를 넣어 새 키를 만듭니다.

**결과:** 별도 멱등 헤더가 없습니다. 재전송 안전성이 ID 규칙 하나로 설명됩니다.

---

## D5. 네트워크 노출은 `tailscale serve`가 맡고, Agent는 localhost에만 바인딩한다

**문제:** "HTTPS API"라고만 적혀 있고 인증서를 어떻게 얻는지가 없었습니다.
- iPadOS ATS와 Android(targetSdk 28+의 cleartext 차단)는 신뢰된 인증서의 HTTPS를 기본으로 요구합니다.
- 자체 서명 인증서를 쓰면 클라이언트마다 신뢰 설정이나 pinning을 구현해야 합니다. iOS 백그라운드 URLSession에서는 서버 신뢰 확인을 위해 앱을 깨워야 하는 부담도 생깁니다.
- ATS 예외(`NSAllowsLocalNetworking`)가 tailnet 주소나 `*.ts.net`에 적용되는지는 확인하지 못했으므로 여기에 기대지 않습니다.

**검토한 안:**
- A. 자체 서명 인증서 + 클라이언트 pinning.
- B. 평문 HTTP + ATS·cleartext 예외.
- C. `tailscale cert`로 받은 인증서를 Agent가 직접 로드.
- D. Agent는 `127.0.0.1`에만 바인딩하고, `tailscale serve`가 `<machine>.<tailnet>.ts.net`의 공인 인증서로 HTTPS를 종단한다.

**결정:** D. C는 측정 결과 serve에 문제가 있을 때 쓰는 대체안입니다(미결 O8).
- **listener를 둘로 나눕니다.**
  - sync 포트(`127.0.0.1:P1`)만 serve로 노출합니다. 모든 요청에 장치 토큰이 필요하며, pairing 엔드포인트도 여기 있습니다.
  - admin 포트(`127.0.0.1:P2`)는 serve에 연결하지 않습니다. 로컬 웹 UI, pairing 코드 발급, revoke가 여기 있습니다. 인증은 DPAPI로 보호한 로컬 admin 토큰으로 합니다. 장치 토큰으로는 admin 경로에 접근할 수 없습니다.
- serve를 거친 요청은 Agent에서 출발지가 127.0.0.1로 보이므로 **출처로 권한을 판단하지 않습니다.**
- serve는 요청에 `Tailscale-User-Login` 등 신원 헤더를 붙이고, 외부에서 넣은 같은 이름의 헤더는 지웁니다. 하지만 tag가 붙은 장치에서 온 요청에는 이 헤더가 채워지지 않습니다. 그래서 인증 근거로는 쓰지 않고 감사 기록에만 남깁니다.
- Tailscale HTTPS 인증서를 켜면 장치 FQDN이 공개 Certificate Transparency 로그에 기록됩니다(Tailscale 공식 문서로 확인). 노트북 장치 이름에 실명이나 학교명을 쓰지 않습니다.
- Funnel은 쓰지 않으며 꺼져 있음을 테스트로 확인합니다. *(D22로 대체됨: Funnel이 꺼져 있는지는 읽기 전용 `campuslife-hub tailscale-check`가 serve 설정에서 확인합니다(#4 결정 9))* Tailscale ACL은 "내 기기 → Hub:443"만 허용합니다.
- SFTP·FolderSync·OpenSSH는 제품과 PoC 모두에서 쓰지 않습니다. 해시와 ACK를 우회하는 두 번째 수집 경로이기 때문입니다.
- 운영 한계로 문서화할 것:
  - Android와 iOS는 VPN을 동시에 하나만 쓰는 것으로 알고 있습니다(확인 필요). 학교 VPN을 켜면 Hub에 닿지 못할 수 있으므로, 앱이 그 사유를 표시합니다.
  - 노트북이 sleep 상태면 serve도 응답하지 않습니다.

---

## D6. 장치 인증은 QR 한 번의 pairing과 만료 없는 불투명 토큰이다

**문제:**
- "token rotation/expiry", DeviceSession, `reauthentication_required` 같은 개념이 나열만 되어 있었습니다.
- 짧은 만료는 두 가지와 충돌합니다. 며칠 쌓인 오프라인 Outbox가 만료 토큰 때문에 통째로 401이 되고, 요청 헤더가 task 생성 시점에 고정되는 iOS 백그라운드 URLSession도 실패합니다.
- pairing 절차는 "코드 발급 → 장치 스캔 → Hub UI에서 다시 승인"이었습니다. Hub 화면에 코드를 띄우는 행위 자체가 이미 물리적 승인이므로 승인 단계가 중복이었습니다.

**검토한 안:**
- A. 단기 access token + refresh token.
- B. 장치 키쌍 서명 요청 또는 mTLS.
- C. 장치별 256-bit 불투명 토큰. 만료 없이 revoke와 수동 재발급만 둔다.

**결정:** C.
- **Pairing:**
  1. Hub admin UI에서 "장치 추가"를 누르면 QR이 뜹니다. QR에는 `{hub_url, hub_id, 128-bit pairing secret}`이 담기고, 유효 5분·1회용입니다. 수동 입력용 코드도 함께 보여 줍니다.
  2. 장치가 `POST /v1/pair {secret, platform, device_name, app_version}`를 보냅니다.
  3. Hub가 `{device_id, token}`을 한 번만 반환합니다.
  - 실패 시도에는 rate limit을 겁니다. 이미 쓴 secret이 다시 오면 거부하고, 그 secret으로 발급된 장치도 revoke합니다(재사용 탐지).
- **저장:** Hub는 `SHA-256(token)`만 저장합니다.
  - Android는 Keystore 키로 감싼 저장소에 둡니다.
  - iOS는 Keychain에 `AfterFirstUnlockThisDeviceOnly`로 둡니다. 잠금 상태에서도 백그라운드 전송이 토큰을 읽을 수 있어야 하기 때문입니다. 앱과 Share Extension은 access group으로 같은 토큰을 씁니다. *(D37로 대체됨: Share Extension(#167)은 DB에도 Hub에도 닿지 않고 공유 인계 폴더에 사본만 쓰므로 토큰이 필요 없습니다. 토큰은 앱만 쓰고 access group을 두지 않습니다)*
- **장치 상태:** `active | dormant | revoked` 셋입니다.
  - 설정한 기간(기본 90일) 동안 접속이 없으면 `dormant`가 되어 재승인이 필요합니다. 데이터·cursor·Outbox는 보존합니다.
  - 사용자가 "토큰 재발급"을 누르면 새 토큰을 발급합니다. 이전 토큰은 클라이언트가 새 토큰 저장을 확인한 뒤에 폐기합니다. *(D20으로 대체됨: 재발급은 클라이언트 앱이 `POST /v1/devices/me/token`으로 시작하고, 이전 토큰은 새 토큰의 첫 인증 성공 때 폐기됨)*
- **revoke:** 해당 토큰 요청은 401 `device_revoked`가 되고 열린 업로드 세션도 폐기합니다.
  - 그 장치의 미전송 데이터는 재pairing 후 다시 올릴 수 있습니다. Capture는 ID로 멱등이고, Mutation은 CAS로 재판정되기 때문입니다.
- **Windows UI·CLI는 Device가 아닙니다.** admin 포트를 씁니다. 로컬 import의 출처 표기에만 `hub` pseudo-device를 씁니다. *(D21로 대체됨: 출처는 Hub 자신의 `windows_hub` Device 행입니다(E15, #20 A7). 복원하면 Hub 자신을 뺀 active 장치가 모두 dormant가 됩니다(U6))*

---

## D7. 업로드는 Blob을 먼저 올린 뒤 봉인된 Capture를 commit한다

**문제:**
- 수신 방식이 두 가지였습니다. ARCHITECTURE의 디렉터리 + READY 마커 방식과 MULTI-DEVICE의 첨부별 upload session 방식이 공존했습니다.
- ACK의 의미가 정의되어 있지 않았고, 파일 일부만 도착한 Capture를 Hub가 어떻게 다룰지도 없었습니다.
- iOS 백그라운드 URLSession은 파일 기반 upload task만 지원하고 실행 순서를 시스템이 정합니다. 따라서 순서대로 이어 붙이는 방식(tus 식 append)과 맞지 않습니다.

**검토한 안:**
- A. manifest 먼저 → Capture별 upload session.
- B. Blob을 먼저 올리고(sha256이 세션 키, 순서 무관 chunk), 모든 Blob이 있으면 Capture를 commit한다.
- C. tus·IETF Resumable Uploads 같은 표준 프로토콜. Python 서버 구현이 성숙하지 않았고 두 클라이언트에 대응 구현이 고르지 않아 택하지 않았습니다.

**결정:** B.

```
POST /v1/blobs/uploads            {sha256, size, chunk_size} → 200 exists | 201 {received:[i…]}   ← D20으로 대체됨: 요청은 {sha256, size}, chunk_size는 세션 응답이 정함(E19)
PUT  /v1/blobs/uploads/{sha}/chunks/{i}   (순서 무관, 같은 바이트 재전송은 no-op)
POST /v1/blobs/uploads/{sha}/finalize     → 200 stored | 409 hash_mismatch (chunk 폐기)
POST /v1/mutations  [{type: capture.commit, capture_id, origin, links[], attachments[], timeline?}]
     → applied | retry{missing_blobs[]} | conflict(id_reuse)   ← D20으로 대체됨: 봉투는 {mutation_id, op: capture.commit, capture}(E11), id_reuse는 rejected의 reason(E12)
GET  /v1/blobs/{sha}              Range 지원, ETag = sha256
```

- finalize 순서: 각 chunk fsync → 결합 → 전체 sha256·size 검증 → 같은 볼륨 원자 이동 → DB 등록. Windows Defender 등이 파일을 잠깐 잠그면 짧게 재시도합니다.
- **ACK = `capture.commit`의 applied 응답입니다.** "모든 Blob이 최종 경로에 있고, Capture·Attachment 행과 초기 ProcessingJob이 한 트랜잭션(`synchronous=FULL`)으로 커밋되었다"는 뜻입니다. 따라서 Hub에는 반쯤 도착한 Capture가 없습니다. *(D51로 보충: 주인인 휴대폰은 보내지 않고 자기 적용기로 바로 commit합니다. 이 절의 업로드와 ACK는 주인이 아닌 기기의 것이고 #316에서 다시 씁니다)*
- **Capture 봉인:** Capture는 클라이언트에서 `open → sealed`로 바뀌며 commit은 sealed에서만 합니다.
  - 녹음 중에도 닫힌 세그먼트·사진 Blob은 미리 올릴 수 있습니다.
  - 봉인 후 생긴 자료는 새 Capture로 만들고, Relation으로 같은 LectureSession에 묶습니다.
- `links[]`는 사용자가 직접 고른 연결(녹음 화면에서 고른 과목·강의 세션)입니다. 사용자의 선택이므로 Suggestion이 아니라 확정 Relation으로 들어갑니다.
- **클라이언트 저장 위치:** manifest 파일과 READY 마커는 없앱니다. 클라이언트 상태는 로컬 DB(Room/SQLite) 한 곳에 둡니다.
- **Share Extension(iPad)·Share Intent(Android):** 수신 즉시 파일을 앱 Outbox(iPad는 App Group 공유 컨테이너)로 복사하면서 sha256을 스트리밍으로 계산합니다. 업로드는 본 앱의 sync 엔진이 합니다. Extension에서 업로드를 끝까지 하지 않습니다. *(D37로 대체됨: iPad Share Extension은 #167입니다. Extension은 App Group의 공유 인계 폴더에 사본과 `capture.commit` 초안만 쓰고, 본 앱이 같은 id로 들이며 해시합니다. 지금 iPad의 수집은 파일 가져오기·"다음으로 열기"·붙여넣기입니다)*
- **Windows 로컬 import:** 드래그앤드롭도 같은 함수(Blob 저장 + `capture.commit`, device=`hub`)를 호출합니다.
- **기본 chunk 크기:** 8 MiB입니다(미결 O8). 50 MB를 넘는 Blob은 기본적으로 unmetered 네트워크에서만 보내며, 사용자가 바꿀 수 있습니다.

---

## D8. cloud policy는 3단계 전순서 enum이며, 파생 데이터는 가장 엄격한 입력을 따른다

**문제:**
- 정책 표현이 셋이었습니다. Capture의 `cloud_policy`, manifest의 boolean `cloud_processing_allowed`, Attachment의 `cloud_processing_policy`.
- 5개 값이 한 축이 아니었습니다.
  - `manual_review`는 데이터 등급이 아니라 동의 방식입니다.
  - `cloud_redacted`는 redactor가 없어서 구현할 수 없습니다.
  - `blocked`가 로컬 처리까지 막는지 모호했습니다.
- 여러 원본에서 나온 데이터의 정책 규칙이 없었습니다. 예: `local_only` 녹음을 로컬 STT로 받아 적은 transcript가 cloud LLM 요약으로 가는 것을 막는 규칙이 없었습니다.

**검토한 안:**
- A. 5값을 유지하고 문서화한다.
- B. 처리 위치를 3단계 전순서 값으로 두고, 동의 방식은 별도 설정으로 분리한다.

**결정:** B.
- **값:** `blocked < local_only < cloud_allowed`. 필드 이름은 `cloud_policy` 하나입니다.
  - `blocked`: 보존, 해시, 형식 검증, 텍스트 추출, FTS만 합니다. 모델 추론은 로컬이든 클라우드든 하지 않습니다.
  - 렌디션은 모델 추론이 아닙니다. LibreOffice로 PDF 렌디션을 만드는 일은 `blocked` 자료에도 하고, provider 호출이 아니므로 gateway와 `audit_log`를 거치지 않습니다(D31).
  - `local_only`: Hub 안의 로컬 provider만 씁니다.
  - `cloud_allowed`: 설정의 provider allow-list로 전송할 수 있습니다.
- **부착 위치:** Attachment에 둡니다. Capture를 만들 때 클라이언트가 해석한 값을 기록하므로 오프라인에서도 가능합니다. *(D38로 더해짐: Capture에도 사용자가 patch로만 쓰는 선택 열 `cloud_policy`가 있습니다. Attachment 없는 링크 Capture에서는 이것이 정책이고, Attachment가 있는 Capture에서는 Attachment들과의 min으로 조입니다(#195로 고침).)*
  - 해석 순서: 명시값 → 연결된 Course Item의 `default_cloud_policy` → 전역 기본 `local_only`.
  - 과목 기본값에 열린 충돌이 있으면 Hub는 더 엄격한 쪽을 씁니다(#228, 2026-12-22). 규칙은 D38 결정 3과 같습니다. 충돌이 요구한 더 엄격한 값을 세고, 더 느슨한 값은 세지 않으며, 값을 지우는 `null`은 전역 기본 `local_only`를 요구한 것으로 셉니다. `policy.py`가 과목 기본값을 읽는 한 곳에서 세므로 과목·강의 이름, 자기 값이 없는 링크 Capture, Hub 가져오기에 모두 닿습니다. 버린 안: 이름에만 적용(링크는 내용이 나감). 단점: 그 사이에 가져온 파일은 엄격한 값을 저장하므로, 충돌이 풀려도 사용자가 Captures에서 풀어야 합니다. 한계: Hub만 셉니다. 기기의 앱은 저장된 기본값을 새 파일의 `cloud_policy`에 적고 열린 충돌을 세지 않으므로, 충돌이 `blocked`를 요구하는 동안 시작한 녹음도 저장된 기본값대로 올라옵니다.
  - 과목 기본값을 `cloud_allowed`로 바꿀 때는 "이 과목은 녹음 처리 허용을 확인함"을 한 번 받고 그 사실을 기록합니다. D36 "D8 나머지"의 (b)가 Hub의 경로를 정합니다. Item 폼, Suggestion 화면의 수락, Conflicts 채택은 칸을 받고 기록합니다. Inbox 일괄 수락은 칸을 받지 않으므로 그런 Suggestion을 수락하지 않고 그 Suggestion 화면으로 보냅니다.
- **파생 규칙:** Artifact, Suggestion, AnnotationLayer, Note 요약의 유효 정책은 `min(입력들)`입니다.
  - 같은 Blob을 가리키는 여러 Attachment의 정책도 min입니다.
  - 계산은 저장하지 않고 provider 호출 시점에 입력의 현재 정책으로 합니다. 그래서 정책을 엄격하게 바꾸면 그 뒤의 호출부터 막힙니다.
- **단일 검사 지점:** 모든 provider 호출은 `ProviderGateway.call(capability, inputs, payload)`를 거칩니다. 판정은 `allow | deny(reason) | needs_confirmation`입니다. adapter를 gateway 밖에서 import할 수 없도록 테스트로 강제합니다. *(D36으로 대체됨: 결과는 `Answered`·`Denied(reason, estimate)`·`AlreadyMade`이고, 확인은 거절 사유 `confirmation_required`입니다)*
  - **과목과 강의의 이름(#228, 2026-12-22):** Hub가 요청에 과목이나 강의의 이름을 붙이면 그 과목과 세션도 입력(`item:<id>`)으로 넘깁니다. 이름은 어느 파일의 정책에도 걸리지 않으므로 과목의 기본값이 이름의 정책이고, 기본값이 없으면 `local_only`입니다. 세션 제목은 그 세션이 보내는 순간에 속한 과목으로 판정합니다. gateway가 파일과 함께 전송을 기록하는 트랜잭션에서 판정하므로, 확인과 전송 사이에 기본값이 좁혀지거나 세션이 막은 과목으로 옮겨지거나 사라져도 이름이 나가지 않습니다. 감사 기록에는 id만 남습니다. 버린 안: 틈을 문서에만 적기.
  - 이름을 넣을지는 그 호출이 가는 route로 미리 봅니다(`ProviderGateway.names_go`, 강의 노트와 기간 요약이 함께 씀). job은 job에 고정된 route입니다. 지금 설정으로 보면 옛 외부 route로 이름이 나갈 수 있습니다.
  - 허용하지 않으면 강의 노트는 과목 줄 없이 강의 날짜만 보냅니다. **이름 때문에 노트가 막히지는 않습니다.** 이름을 넣은 호출을 gateway가 정책으로 거절하면 이름 없이 한 번 더 부르고, 그것도 거절되면 파일이 막힌 것이므로 `policy_blocked`입니다. 거절은 전송을 기록하기 전이라 두 번 보내지 않습니다. 버린 안: 거절 뒤 이름의 정책을 다시 읽어 판단하기(그 사이에 기본값이 풀리면 노트가 막힌 채 남음). 기간 요약은 보내지 않고 새 확인 화면을 보입니다(D41).
  - `job_key`는 이름을 덮지 않고 `prompt_version`도 올리지 않았습니다. 이미 만든 노트는 다시 만들지 않습니다(비용).
- **동의 방식:** 정책이 아니라 설정입니다.
  - `confirm_each_send`(전역 또는 과목, 기본 false): true면 전송 전에 provider, 모델, 입력 종류·크기, 예상 비용, 취소 방법을 보여 줍니다.
  - budget guard: 월 예산이나 job당 상한을 넘으면 job이 `budget_blocked`가 되어 사용자 승인을 기다립니다.
- **전송 기록:** 외부 호출마다 `audit_log`에 `{시각, provider, model, 입력 id, 바이트, 정책 스냅샷, 확인 여부, 비용}`을 남깁니다. 정책을 엄격하게 바꾸면 "이미 N회 전송됨(회수 불가)"을 UI에 표시합니다. *(D36: Hub Captures의 "클라우드 전송 막기"와 purge 확인·가져오기 결과에 보입니다. N은 보낼 때 기록한 `provider_send_blobs`로 셉니다.)*
- `cloud_redacted`는 v1에 없습니다. 한국어 PII 탐지기의 재현율이 검증되면(미결 O5) `local_only`와 `cloud_allowed` 사이 값으로 추가합니다. *(D20으로 대체됨: `cloud_policy`는 닫힌 enum이라 첫 클라이언트 배포 뒤에는 값을 더할 수 없음. 첫 배포 전에 넣거나 계약 버전을 올려야 함)*

**결과:**
- 세 클라이언트가 알아야 할 것은 "값 3개와 min"뿐입니다.
- 로컬 STT가 없으면 `local_only` 녹음의 STT는 `blocked` 상태로 남습니다(미결 O1).

---

## D9. AI 산출물은 불변 버전이고, 사용자 편집은 Note로 fork한다

**문제:**
- "파생 결과는 재생성 가능"과 "사용자 수정 이력 보존"이 같은 Artifact에 걸려 있었습니다.
- LLM 출력은 같은 입력으로도 결정적이지 않으므로 "재생성 가능"은 사실이 아닙니다. 이 문구 때문에 Artifact를 캐시로 착각해 백업에서 빠뜨릴 위험이 있습니다.

**검토한 안:**
- A. Artifact를 편집 가능하게 하고 재실행 시 병합한다.
- B. Artifact는 불변이고, 사용자 편집은 별도 Note로 만든다.

**결정:** B.
- `Artifact{id, artifact_type, subject_ref, job_key, provider, model, prompt_version, pipeline_version, input_hashes[], content_blob, created_at}`. *(D20으로 대체됨: provider·model·prompt_version은 모델을 쓴 job에만 있는 선택 열, `artifact_type`은 열린 값)*
- 재실행은 새 Artifact를 만듭니다. `(subject_ref, artifact_type)`별 `current` 포인터는 Hub가 소유합니다. *(D36으로 대체됨: current는 저장한 포인터가 아니라 `(created_at, id)`가 가장 큰 것을 고르는 계약 규칙이고, Hub와 클라이언트가 같은 규칙으로 고릅니다)*
- "AI 노트 편집"을 누르면 `Note` Item(`fields.forked_from_artifact`)이 생기고, 본문과 인용이 복사됩니다. 이후 편집은 Note의 Mutation입니다.
- 새 AI 버전이 나오면 UI는 "새 버전 있음(비교)"만 보여 주고 Note를 바꾸지 않습니다. *(D36: 비교는 두지 않고 "새 버전 있음"과 새 노트 링크만 보입니다)*
- 문서 표현을 "**기록된 입력으로 재실행 가능**(결과는 달라질 수 있음)"으로 고칩니다.
  - Artifact는 백업 대상입니다.
  - 캐시로 취급하는 것은 FTS 인덱스, 썸네일, overlay 렌더링뿐입니다.

---

## D10. Item은 kind와 kind별 fields를 가진 단일 엔터티이고, AI 제안은 별도 Suggestion이다

**문제:**
- 범용 Item과 유형 엔터티 16개(Course, Assignment, CampusEvent…)의 관계가 정의되지 않았습니다. 독립 테이블이라면 세 언어가 각각 16개 모델과 충돌 규칙을 구현해야 합니다.
- AI 결과를 `review_state=suggested`인 Item으로 저장하는 구조도 문제였습니다. Item을 읽는 쿼리 중 하나만 `confirmed` 필터를 빠뜨려도 미확정 AI 날짜가 일정·알림에 섞입니다. 재처리 때마다 같은 후보가 중복으로 생기고, 기각한 후보가 다시 살아나는 문제도 있었습니다.

**검토한 안:**
- A. 타입별 테이블과 API.
- B. Item 상위 타입 + 유형별 1:1 상세 테이블.
- C. 단일 Item(공통 열 + kind별 JSON Schema로 검증하는 `fields`), AI 제안은 Suggestion 엔터티로 분리.

**결정:** C.
- **Item 구조:** `Item{id, kind, schema_version, title, body?, status?, starts_at?, due_at?, all_day?, fields{…}, rev, deleted_at?}`. *(D20으로 대체됨: `status`는 없음, task 상태는 `fields.progress`(U4))*
  - 일정 로직에 필요한 날짜·상태는 공통 열에 둡니다. 질의가 필요한 fields는 Hub에서 generated column으로 승격합니다.
  - MVP kind: `term, course, lecture_session, note, task, assignment, exam`.
  - 후속 kind: `event, announcement, opportunity, organization, place, person`.
  - 시간표 슬롯은 `course.fields.schedule_slots[]`이고, 반복 일정은 D11의 `local_time_rule` 타입입니다.
- **LectureSession 생성:** 사용자가 녹음을 시작할 때 생깁니다. Android가 (course, 날짜)로 기존 세션을 찾고, 없으면 create Mutation을 보냅니다. 두 장치가 같은 강의에 세션을 각각 만들면 Item 병합 액션(Relation 이전 + 하나 삭제)으로 정리합니다.
- **Suggestion:** `Suggestion{id, source_artifact_id, action: create_item|patch_item|add_relation, proposed{…}, evidence[](Locator), fingerprint, state: open|accepted|dismissed|superseded}`. *(D20으로 대체됨: `action`은 열린 값이고 알려진 값이 `create_item|patch_item|add_relation`(E21))*
  - 수락은 `suggestion.accept{id, edits?}` Mutation입니다. *(D20으로 대체됨: `{mutation_id, op: suggestion.accept, suggestion_id, edits?}`(E11))* Hub가 한 트랜잭션으로 Item을 만들고 근거를 Relation으로 복사합니다.
  - `fingerprint = hash(action, kind, 정규화한 핵심 필드)`입니다. 기각된 fingerprint는 재처리해도 다시 열리지 않습니다. *(D28로 대체됨: Hub의 `propose`가 action마다 정한 키로 계산합니다)*
  - 상충하는 날짜·지시는 서로 `conflicts_with`로 참조하는 Suggestion 쌍이며, 사용자가 하나를 고릅니다. *(D28: Hub는 쌍을 추론하지 않고, UI가 짝이 수락된 것을 보여 줍니다 — D36(#8 PR7a)으로 대체됨: 짝은 Hub producer 규칙(`suggestions.propose`의 그룹 규칙)이 정합니다)*
- **클라이언트 호환 규칙:** 모르는 kind는 제목·날짜·본문만으로 일반 렌더링합니다. patch는 바꾼 필드만 보내므로, 모르는 필드를 보존할 필요가 없습니다.

**결과:**
- Item 테이블에는 사용자가 확정한 사실만 있습니다. Planner·알림·검색에서 예외 처리가 필요 없습니다.
- 세 클라이언트의 모델은 다음이 전부입니다.
  - 편집 가능: Item, Relation, Tag, AnnotationLayer, ConflictRecord
  - 읽기 전용: Capture, Attachment, Artifact, Suggestion

---

## D11. 시간은 세 타입으로 구분하고, 모든 문자열은 NFC로 정규화한다

**문제:**
- "UTC로 저장, Asia/Seoul로 표시"를 모든 경우에 적용하는 규칙은 맞지 않는 곳이 있습니다. 종일 마감("10월 3일까지")은 순간이 아니라 날짜이고, 매주 반복되는 시간표는 현지 시각 규칙입니다.
- EXIF `DateTimeOriginal`은 시간대가 없을 수 있습니다.
- Apple 기기에서 온 파일명·텍스트는 한글이 NFD(자모 분해)로 들어올 수 있습니다. 그러면 NFC로 입력한 검색어와 일치하지 않습니다.

**결정:**
- `instant`(UTC, RFC 3339 `Z`): 생성·수정·촬영·녹음처럼 **이미 일어난 일**.
- `local_date`(+ IANA tz): 종일 일정, 날짜 마감.
- `local_time_rule`(`HH:MM` + IANA tz + 요일·기간): 시간표 반복. 표시할 때 전개합니다.
- "23:59까지" 같은 마감은 `instant`로 저장하고, 원문 표현은 `fields.due_text`에 보존합니다. "자정"처럼 모호한 표현은 Suggestion으로 확인을 받습니다.
- 저장·비교하는 모든 문자열(파일명, 제목, 본문, 검색어)은 NFC로 정규화하고 원문 문자열을 함께 보존합니다. Blob 바이트는 건드리지 않습니다. *(D20으로 대체됨: wire 문자열은 NFC여야 하고 아니면 `not_canonical`로 거부, 원문 보존은 파일명만(U2))*

---

## D12. Annotation은 (Blob, page, device) 단위의 작성자 하나짜리 레이어다

**문제:**
- Annotation과 AnnotationLayer가 공존해서 동기화 단위가 레이어인지, 개별 주석인지, stroke인지 정해지지 않았습니다.
- overlay PDF를 iPad의 PDFKit으로 만들면 iPad가 꺼져 있을 때 Windows·Android에서 필기를 볼 수 없습니다.
- PDFKit은 PPTX·DOCX·HWP를 렌더링하지 못하므로 PDF 렌디션이 필요합니다. 그런데 렌디션이 다시 만들어지면 필기 위치가 어긋나는 문제를 어느 문서도 다루지 않았습니다.

**검토한 안:**
- 레이어 크기: 문서당 하나 / 페이지당 하나 / stroke 이벤트.
- 작성자: 여러 장치가 공유하는 레이어 / 장치별 레이어.

**결정:**
- **레이어 단위:** `AnnotationLayer(target_blob_sha256, page_number(1-based), author_device_id)`.
  - 각 레이어는 작성자가 하나이므로 정상 경로에서는 충돌이 없습니다.
  - 화면에서는 같은 (Blob, page)의 모든 레이어를 겹쳐 그립니다. 다른 장치의 레이어는 읽기 전용입니다. *(D42로 좁힘: adopt된 원본은 그리지 않음)*
  - 기기를 바꾸거나 앱을 재설치하면 `layer.adopt`로 기존 레이어를 복사해 새 장치 소유로 이어 씁니다. 원본 레이어는 보존합니다.
  - 복원 같은 예외 상황에서 `rev`가 맞지 않으면, 제출본을 `conflict_of`가 붙은 형제 레이어로 저장하고 사용자가 "둘 다 유지 / 하나 선택"을 고릅니다. stroke 단위 자동 병합은 하지 않습니다. *(D42로 대체됨: `rev`가 아니라 `base_strokes`를 지금 strokes와 비교함)*
- **payload:** 레이어 revision마다 Blob 두 개를 둡니다.
  - `drawing.pkd`: PKDrawing 원본. 불투명하며 iPad만 편집합니다.
  - `strokes.v1.json`: 표준 표현. ink stroke(points, 잉크 종류·색·굵기), highlight, text note를 담습니다. *(D42로 좁힘: `strokes.v1`은 ink stroke만 담고 형광펜은 `marker` 잉크임. text note와 글 선택 형광은 뒤에 additive로 더함)*
  - 좌표는 회전·CropBox를 적용한 표시 방향 페이지 기준 `[0,1]` 정규화 좌표입니다. 원점은 좌상단이고, `page_box{w, h, rotation}`을 함께 기록합니다.
  - Hub는 PKDrawing을 해석하지 않습니다.
- **overlay 렌더링:** overlay PDF·PNG는 **Hub가** `strokes.v1.json`으로 렌더링합니다. Artifact이며 캐시입니다. *(D20으로 대체됨: `artifact_type: overlay`인 Artifact 행으로 동기화되고, 같은 입력이면 다시 만들 수 있음. 백업 여부는 Artifact와 같음)* Android와 Windows는 이것을 엽니다. 렌더러는 Hub 하나입니다.
- **렌디션 고정:** PPTX·DOCX·HWP는 Hub가 PDF 렌디션 Blob을 만들고 `Relation(rendition_of)`로 원본에 연결합니다. *(D26으로 대체됨: Relation을 쓰지 않음. 렌디션은 `artifact_type: rendition`, subject `blob:<원본>`인 Artifact이고 그 `content_blob`이 PDF 자체임. `rendition_of`는 사용자가 수동으로 잇는 Relation으로 남음)* 필기는 **렌디션 Blob에 고정**됩니다.
  - 렌디션에 레이어가 하나라도 생기면 그 렌디션 Blob은 pin되어 재생성·정리 대상에서 빠집니다. *(D42로 대체됨: 그리는 레이어 가운데 `has_ink`가 참인 것이 있는 동안 그 렌디션을 먼저 고름. 저장하는 표시는 없음)*
  - 변환기 버전이 바뀌면 새 렌디션은 새 Blob이 되므로 기존 필기가 어긋나지 않습니다.
- **개정판 처리:** 개정판(새 Blob)으로 필기를 자동 이동하지 않습니다. `supersedes` Relation이 있고 페이지 수가 같으면 "필기 이월" Suggestion을 냅니다. *(D42로 보충, #17 결정 17: 견주는 것은 두 문서에서 지금 열리는 PDF이고, 쪽 수와 모든 쪽의 표시 크기가 같아야 합니다. 수락하면 옛 판의 필기를 새 판에 복사하고 옛 판의 필기는 남깁니다)*
- **저장과 업로드 주기:** 펜을 떼고 잠시 뒤, 페이지를 넘길 때, 앱이 백그라운드로 갈 때 로컬 revision을 저장합니다. 업로드는 아직 못 올린 최신 revision 하나만 합니다.
- **AI 처리:** 필기 OCR·AI 입력은 strokes를 이미지로 렌더링한 뒤 gateway를 거칩니다. 정책은 대상 문서에서 상속합니다(D8). *(D42로 보충, #17 PR7a: 필기 OCR은 사용자가 누를 때만 하고, 읽은 글은 검색과 질문에만 씁니다. AI 노트와 과제 제안은 필기를 읽지 않습니다)*

---

## D13. 원본 위치(Locator)는 하나의 스키마로 정의하고, AI 인용은 block id로만 한다

**문제:**
- 원본 위치 표현이 다섯 곳에 서로 다른 필드 이름으로 정의되어 있었습니다.
- 페이지 기준이 없었습니다. PDFKit은 0-based이고 사용자 표시는 1-based입니다.
- 오디오 오프셋을 처리용 STT chunk 기준으로 저장하면, chunk 분할 방식이 바뀌는 순간 근거가 틀어집니다.
- LLM에게 페이지 번호를 직접 쓰게 하면 근거를 꾸며낼 수 있습니다.

**결정:** `packages/api-contracts`의 JSON Schema에 `Locator` 하나를 정의하고, 앵커는 Blob 해시입니다. *(D33으로 대체됨: `media_time`은 `capture`나 `blob` 가운데 정확히 하나를 앵커로 가집니다)*

```json
{ "v": 1, "blob": "<sha256>", "kind": "pdf_page", "page": 12, "box": [0.1, 0.2, 0.5, 0.3] }
{ "v": 1, "blob": "<sha256>", "kind": "slide", "slide": 7, "shape": 3 }
{ "v": 1, "blob": "<sha256>", "kind": "doc_path", "heading_path": ["2. 제출 일정"], "block_index": 4 }
{ "v": 1, "blob": "<sha256>", "kind": "sheet_range", "sheet": "Result", "a1": "B4:B18" }
{ "v": 1, "capture": "<id>", "kind": "media_time", "start_ms": 1930000, "end_ms": 1985000 }
{ "v": 1, "blob": "<sha256>", "kind": "image_region", "box": [0, 0, 1, 1] }
{ "v": 1, "blob": "<snapshot sha256>", "kind": "web_snapshot", "url": "https://…", "anchor": "section-2" }
{ "v": 1, "layer": "<id>", "rev": 5, "kind": "annotation", "box": [0.2, 0.4, 0.3, 0.1] }   ← D20으로 대체됨: annotation kind는 #17이 추가, box는 [x, y, w, h](E17)
{ "v": 1, "blob": "<sha256>", "kind": "document" }
```

- **좌표·번호 규약:**
  - page와 slide는 1-based이고, PDFKit 0-based는 클라이언트 경계에서 변환합니다.
  - `box`는 D12와 같은 정규화 좌표입니다.
  - 시간은 정수 ms입니다.
- **녹음 시간:** `media_time`은 Capture 녹음 타임라인(D15의 세그먼트를 이어 붙인 절대 시각) 기준입니다. 처리 chunk 오프셋은 Artifact를 만들기 전에 반드시 이 절대 시각으로 변환합니다. *(D33으로 대체됨: `blob` 앵커의 `media_time`은 그 Blob 자신의 타임라인입니다. Capture 녹음 타임라인과 chunk 오프셋 규칙은 `capture` 앵커에 그대로입니다)*
- **URL:** 앵커는 저장한 스냅샷 Blob입니다. 스냅샷이 없는 URL은 `document` 수준 근거만 가집니다.
- **정밀 위치를 모를 때:** `document`를 쓰고 추정하지 않습니다.
- **ContentBlock:** `ContentBlock.id = hash(blob_sha256, extractor_id, extractor_version, ordinal)`이므로 결정적입니다.
- **인용 생성:**
  1. LLM 입력에는 `[B:<block_id>]` 태그를 붙인 블록만 넣고, 출력에서 그 id만 인용하게 합니다.
  2. Hub는 인용된 id를 검증합니다. 모르는 id는 제거하고, 해당 주장은 "근거 없음"으로 표시합니다.
  3. 남은 id를 Locator로 치환합니다.
  - 이렇게 하면 LLM이 페이지 번호나 시각을 직접 만드는 경로가 없습니다.
  - *(#8 결정 6)* 프롬프트에는 64자리 block id 대신 프롬프트마다 짧은 별칭(`[B:12]`)을 쓰고, Hub `citations`가 별칭을 실제 block id로 사상한 뒤 검증합니다. LLM이 인용하는 것은 여전히 입력 블록뿐이고, Locator로 바꾸는 것은 Hub입니다.
- **Artifact 본문:** 구조화 JSON(`blocks[{text, refs:[ref_id]}]`)이며 Markdown은 렌더링 결과입니다. Note로 fork할 때 refs도 복사됩니다.
  - *(#8 결정 5)* 블록의 refs는 Locator 배열이고, Note로 옮긴 근거는 Note `fields.refs` `[{key, locators}]`에 둡니다. 본문의 `[^key]` 표식이 key를 가리킵니다(계약 `item/fields/note`).

---

## D14. 모바일 원본은 Hub 백업 확인 후에만 자동 정리한다

**문제:** "보존 정책이 정해지기 전까지 삭제하지 않는다"만 있어 폰 저장 공간이 계속 찼습니다. 반대로 ACK 직후 지우면 원본이 노트북 한 대에만 남고, Hub를 복원할 때(D3) 다시 올릴 원천도 없습니다. *(D51로 대체됨: 주인인 휴대폰에는 이 항목의 정리가 하나도 없습니다. 원본은 하나뿐일 수 있으므로 사용자의 완전한 삭제만 지웁니다. iPad 앱의 코드는 #316까지 이 규칙 그대로입니다)*

**결정:**
- Hub는 백업 세대가 완료되면 해당 Blob을 참조하는 Attachment의 `backed_up_at`을 갱신해 피드로 보냅니다. *(D21로 대체됨: 그 Blob을 처음 담은 세대가 끝날 때 한 번 찍습니다)*
- **자동 삭제 조건:** `committed ∧ backed_up_at 존재 ∧ 보존 기간(기본 7일, 설정) 경과`. ACK 전 삭제는 어떤 설정으로도 허용하지 않습니다. *(D25로 보충, #218: Hub가 즉시 purge한 파일의 원본 사본은 보존 기간과 백업을 보지 않고 다음 정리에서 지웁니다)*
- **수동 정리:** 사용자가 "공간 확보"를 누르면 committed 항목만 대상입니다. `backed_up_at`이 없으면 "노트북에만 있음" 경고를 거칩니다. *(D25로 보충: 다른 Hub로 다시 pairing하기 전 이전 Hub가 받은 commit(`previous_hub`)도 대상이고 "이전 Hub에만 있음" 경고를 거침. 물은 뒤 다른 경고가 필요해진 원본은 지우지 않고 다시 물음(#218). 자동 정리의 N일은 `backed_up_at`부터 셈)*
- **백업이 없을 때:** 백업이 한 번도 돌지 않았으면 자동 삭제가 일어나지 않고 Hub와 앱이 경고합니다.
- **iPad 캐시:** 다운로드 캐시는 LRU로 정리합니다. 사용자가 "오프라인 보관"으로 고정한 자료와 미전송 레이어는 제외합니다. *(D37로 보충, #76·#16 PR7: 상한은 500 MB이고 받을 때 볼륨에 200 MB를 남깁니다. 둘 다 Android와 같은 값이고 측정한 값이 아닙니다(실기기 판단은 [사내] #115). 보관한 사본도 캐시된 행이 그 sha256을 하나도 가리키지 않게 되면 지우고, 사용자의 "내려받은 자료 지우기"와 다른 Hub로 옮기기는 보관한 사본까지 지웁니다. 원본 사본은 이 캐시와 따로 위 자동·수동 조건으로 정리합니다(#168))*

---

## D15. 녹음은 크래시에 견디는 세그먼트와 단조 시계 타임라인으로 기록한다

**문제:**
- 녹음 방식이 MediaRecorder와 AudioRecord 사이에서 미정이었고, 문서는 단일 `audio.m4a`를 전제했습니다.
- MPEG-4 파일은 녹음을 끝낼 때 파일 끝에 인덱스(moov)를 씁니다. 그래서 프로세스 강제 종료, 방전, 저장 공간 부족 시 60분 녹음 전체를 재생하지 못하게 됩니다.
- 사진–녹음 연결 기준도 없었습니다.
  - EXIF는 1초 해상도이고 시간대가 없을 수 있습니다.
  - 벽시계는 NTP 보정으로 갑자기 바뀔 수 있습니다.
  - 일시정지하면 녹음 위치와 실제 경과 시간이 달라집니다.

**결정 (계약, 확정):**
- **세그먼트:** 녹음 산출물은 세그먼트 목록입니다. 각 세그먼트는 5분 이하이고, 닫히면 단독으로 재생할 수 있습니다. 크래시로 잃는 범위는 열려 있던 세그먼트 하나입니다.
  - 각 세그먼트는 Attachment(`role=audio_segment`, `seq`)입니다.
- **`timeline`:** `capture.commit`에 포함되는 녹음 타임라인입니다.
  - 이벤트 목록: `start, pause, resume, stop, interrupted, silenced, segment_open, segment_close`. 각 이벤트에 `mono_ns`, `wall_ms`, `media_pos_ms`를 기록합니다. *(D20으로 대체됨: 이벤트는 `{type, mono_ns, media_pos_ms}`이고 wall clock은 anchor에만(E15))*
  - `mono_ns = SystemClock.elapsedRealtimeNanos()`입니다. 기기가 절전 중에도 계속 가는 단조 시계입니다.
  - wall clock은 anchor 한 쌍 `(wall_ms, mono_ns)`과 `boot_id`만 기록합니다. *(D20으로 대체됨: `anchors:[{wall_ms, mono_ns}]`는 1개 이상이며, 재부팅 없이 시계가 바뀌면 anchor를 더함(E15))*
- **사진 연결:** 앱 안에서 찍은 사진은 셔터 시점의 `mono_ns`를 기록합니다.
  - 녹음 시작 앵커는 `AudioRecord.getTimestamp`로 얻을 수 있으면 그 값을 씁니다. MediaRecorder를 쓰면 시작 호출 시각과 `start_uncertainty_ms`를 함께 기록하고, 정밀한 척하지 않습니다.
  - 외부 사진은 EXIF 시각을 쓰되 정확도를 낮게 표시합니다.
- **Hub 처리:** Hub는 타임라인으로 세그먼트를 이어 붙여 정규 녹음 타임라인을 만들고, 사진의 `mono_ns`를 `media_time` Locator로 변환합니다.
  - provider가 세그먼트 형식(예: ADTS)을 받지 않으면, 원본은 그대로 두고 FFmpeg로 remux한 파생 파일을 보냅니다.
- **시작과 복구:**
  - 녹음 시작은 항상 포그라운드 Activity에서 사용자가 한 번 누르는 것으로 합니다. 화면을 누르든 키보드로 누르든 같습니다(D59). 수업 전 알림은 Activity를 직접 여는 PendingIntent입니다.
  - 앱이 다시 시작되면 `open` Capture를 찾아 마지막 세그먼트를 복구하고 봉인한 뒤 "복구된 녹음"으로 표시합니다.
  - 통화·오디오 포커스 상실·마이크 무음은 `interrupted`/`silenced` 이벤트로 기록합니다.

**구현 수단 (미결 O3):** 후보는 셋입니다.
- (a) `MediaRecorder` + `setNextOutputFile`(API 26+)로 MPEG-4 세그먼트를 회전
- (b) `MediaRecorder` `AAC_ADTS` 출력
- (c) `AudioRecord → MediaCodec → ADTS` 직접 프레이밍. 잃는 범위가 수 초로 줄지만 코드가 가장 많습니다.

기본 출발점은 (a)이며, 실기기 측정 결과로 확정합니다.

---

## D16. Hub 프로세스와 백업

**결정:**
- **프로세스 구성:** 단일 Hub 프로세스(FastAPI + asyncio job runner)로 시작합니다.
  - 상주 방식: Windows 로그온 시 Task Scheduler로 시작합니다. 재부팅 후 로그인 전에는 Hub가 없다는 한계를 문서화하고, Windows 서비스로 바꿀지는 미결 O8에서 판단합니다.
  - SQLite는 WAL 모드로 쓰고 ACK 경로는 `synchronous=FULL`입니다. 쓰기는 연결 하나로 직렬화합니다.
  - 기동 시 `sqlite_version() ≥ 3.34`와 FTS5 컴파일 여부를 검사하고, 조건이 맞지 않으면 기동을 거부합니다. *(D21로 대체됨: 하한 3.35(RETURNING)와 fts5·trigram·json_extract·generated column 기능 probe(E2))*
- **외부 도구 격리:** extractor, FFmpeg, LibreOffice는 subprocess로 실행합니다(LibreOffice는 추출 child가 띄움, D31). 실행 시간 제한, Windows Job Object 메모리 상한을 두고, 결과는 stdout JSON으로 받습니다. parser가 크래시하거나 멈춰도 Hub는 살아 있습니다.
- **백업 순서:**
  1. SQLite Online Backup API로 DB 스냅샷을 만듭니다.
  2. 스냅샷이 참조하는 Blob 중 백업 대상에 없는 것만 복사합니다. 내용 주소 저장이라 증분 판단이 자명합니다.
  3. 세대 manifest를 기록합니다.
  4. 해당 Attachment의 `backed_up_at`을 갱신합니다. *(D21로 대체됨: 그 세대가 처음 담은 Blob의 Attachment에만 한 번)*
  - 백업에서 복원하면 새 `epoch`를 발급합니다.
- **무결성 점검:** `hub fsck` 명령으로 해시를 재계산하고 고아·누락 Blob을 탐지합니다.

---

## D17. 계약 패키지는 JSON Schema가 원천이고, golden fixture로 세 언어를 검증한다

**문제:** README에 `packages/domain`과 `packages/api-contracts`가 따로 있었고, 무엇이 원천인지 정해지지 않았습니다.

**검토한 안:**
- A. OpenAPI에서 세 언어 코드를 생성한다.
- B. JSON Schema(+ 이를 참조하는 OpenAPI)를 원천으로 하고, 공유 golden JSON fixture로 세 언어의 직렬화·역직렬화를 CI에서 검증한다. 코드 생성은 선택이다.

**결정:** B. Swift 생성기 품질과 생성 코드 유지 부담이 크고, D7·D10 덕분에 계약 면적이 작습니다.
- `packages/api-contracts/`에 다음을 둡니다.
  - `schemas/`: manifest·commit, Item kind, Locator, Mutation, changes, AnnotationLayer payload, error *(D20으로 대체됨: manifest는 없음(D7), AnnotationLayer payload는 #17)*
  - `openapi.yaml` *(D20으로 대체됨: `openapi/sync.yaml`)*
  - 클라이언트 로컬 sync 테이블 DDL: `entity_cache`, `mutation_outbox`, `blob_transfer`, `meta(cursor, hub_id, epoch)` *(D20으로 대체됨: 클라이언트 DDL은 계약 패키지가 아니라 각 앱 이슈(#3, #16)가 만듦(U1))* *(D25로 대체됨, #3 결정 17: 참조 DDL은 다시 계약 패키지의 `ddl/client.sql`이고, Room과 iPad 저장소가 그것을 따름)*
  - `fixtures/`
- 버전 규칙: 경로는 `/v1`입니다. 스키마는 추가하는 변경만 하위 호환으로 허용합니다. Hub는 `GET /v1/hub`로 `min_client_version`을 알립니다. *(D20으로 대체됨: `contract_version`·`min_contract_version` 정수와 요청 헤더 `CampusLife-Contract`(E18), 첫 클라이언트 배포 전까지는 깨는 변경 허용(E21))*

---

## D18. 충돌은 필드 단위 compare-and-set으로 판정하고, 클라이언트에는 병합 로직이 없다

**문제:**
- 문서는 "서로 다른 필드는 자동 병합, 같은 note body는 사용자 선택"을 요구했습니다. 하지만 엔터티 revision 하나(`base_revision`)만으로는 어느 필드가 바뀌었는지 판단할 수 없습니다.
- 삭제 대 편집 충돌, Relation·Tag 같은 집합 연산도 정의되어 있지 않았습니다.

**검토한 안:**
- A. 엔터티 단위 `base_rev`가 다르면 무조건 충돌로 본다. 오탐이 지나치게 많습니다.
- B. Hub가 필드별 rev를 저장한다.
- C. patch가 필드마다 이전 값(긴 텍스트는 이전 값의 해시)을 함께 보내는 compare-and-set.

**결정:** C.
- **Mutation 형식:** `{mutation_id, entity, id, op: create|patch|delete|restore|suggestion.accept|…, set:{field:{from, to}}}`. *(D20으로 대체됨: `op`로 구분하는 union 하나, 결과는 E12)*
  - 긴 텍스트 필드(스키마에 `x-text: true`)는 `from` 대신 `from_hash`를 보냅니다.
- **적용 규칙:** Hub의 현재 값이 `from`과 같으면 그 필드를 적용하고, 다르면 그 필드만 충돌입니다.
  - 스칼라 필드: 같은 필드를 동시에 바꾼 경우만 충돌이고, 나머지 필드는 적용합니다.
  - 텍스트 본문(Note body): 충돌하면 Hub 값을 유지하고, 제출된 값은 `ConflictRecord{entity_ref, field, theirs_rev, mine_value_blob, state}`로 보존합니다. 사용자가 비교 UI에서 고르거나 직접 합친 결과를 일반 patch로 보내면 해소됩니다. 자동 텍스트 병합은 하지 않습니다. *(D24로 대체됨: 스칼라와 날짜 묶음을 포함해 진 키 전부를 Mutation 하나당 기록 하나 `{id = mutation_id, entity_ref, set | resolved}`에 inline으로 보존하고, 해소는 전용 원자 op `conflict.resolve`입니다)*
  - Relation·Tag: 각각 독립 행이고 추가·삭제가 멱등이라 충돌이 없습니다. Relation ID는 `"{from}|{type}|{to}"`입니다. *(D24로 대체됨: Relation은 patch가 없어 충돌이 없지만, Tag `name`·`color`와 Attachment `cloud_policy`는 patch 대상이라 스칼라 필드처럼 충돌하고 진 값은 ConflictRecord에 남습니다)*
  - delete: 소프트 삭제라 항상 적용됩니다. 삭제된 엔터티에 patch가 오면 거부하되 제출 값은 ConflictRecord로 보존합니다. *(D24로 대체됨: 즉시 purge한 엔터티에 온 patch는 기록하지 않습니다)*
- **재전송:** `mutation_id`는 Hub `applied_mutations`의 PK이고 90일 보관합니다. 그보다 오래된 재전송이 와도 CAS가 다시 판정하므로 두 번 적용되지 않습니다. *(D21로 대체됨: create·patch만 그렇습니다. CAS가 없는 delete·restore·Relation create는 90일 넘은 재전송이 다시 적용됩니다(수용))*
- **클라이언트 동작:** 로컬에 낙관적으로 먼저 반영합니다. conflict 응답을 받으면 Hub 상태로 덮어쓰고 ConflictRecord(동기화 대상)를 표시합니다.
- last-write-wins는 어디에도 없습니다. 결과가 같은 값으로 모이는 경우는 충돌이 아닙니다.

**결과:** 충돌 판정 코드는 Hub(Python) 한 곳에만 있고, Hub가 필드별 rev를 저장할 필요도 없습니다. *(D50으로 대체됨: 판정하는 기기는 여전히 주인 하나이지만 코드는 Python과 Kotlin 두 벌이고, 같은 vector가 둘을 묶습니다)*

---

## D19. 알림은 각 클라이언트가 로컬에서 예약한다

**문제:** Reminder가 Hub 엔터티처럼 적혀 있었습니다. 하지만 노트북이 꺼지면 Hub는 동작하지 않고, 푸시 서버(클라우드)도 두지 않으므로 Hub가 폰에 알림을 보낼 방법이 없습니다.

**결정:**
- 알림 시각은 Item 필드 `fields.reminders[]`입니다. 각 클라이언트가 동기화된 사본으로 OS 로컬 알림을 예약합니다.
  - Android: 정확한 시각 알람에는 권한이 필요할 수 있으므로, 권한이 없으면 근사 알람으로 대체합니다. *(D25로 보충: 수업 전 알림은 시간표와 장치 로컬 리드 시간(계약 필드 아님)에서 나오고, 근사 알람은 두 개를 걺)*
  - iPad: `UNUserNotificationCenter`로 예약합니다. 앱당 대기 알림 개수 제한을 고려해 가까운 것부터 예약합니다. *(D37로 보충: 30일 안에서 가까운 64개이고, 수업 전 알림은 iPad에서 기본 꺼짐. 백그라운드 재계획은 전송이 끝나 깨어난 pass 뒤뿐)*
  - *(D39로 보충: 완료한 Item(`progress`가 completed·cancelled)의 리마인더는 두 앱 모두 예약하지 않습니다. 값은 지우지 않아 완료를 풀면 다시 울립니다. Windows의 리마인더인 D35 다가오는 구역과 같은 규칙입니다)*
- Reminder 엔터티는 없앱니다.

**결과:** 노트북 상태와 관계없이 알림이 울립니다. 단, 마지막 동기화 이후 바뀐 일정은 반영되지 않습니다.

---

## D20. 계약 정리 (2026-11-26)

**문제:** `packages/api-contracts`(#20)를 만들면서 문서끼리, 또는 문서와 구현 가능성이 어긋난 곳이 드러났습니다. 봉투가 두 가지(D7 `{type: capture.commit,…}`, D18 `{mutation_id, entity, id, op, set}`)였고, `id_reuse`가 D4에서는 409, D7에서는 conflict였습니다. D15는 이벤트마다 `wall_ms`를 적으면서 wall clock은 anchor에만 둔다고 했습니다. D13의 annotation box 예시는 모서리 좌표로는 성립하지 않았고, D17은 없앤 manifest를 적고 있었습니다. Item `status?`에는 값 목록이 없었습니다.

**결정:** 스키마가 규범입니다(E22). 필드를 더하거나 바꾸는 PR은 같은 PR에서 DOMAIN-MODEL을 고칩니다. 아래가 이 정리에서 바뀐 것이며, 앞 항목의 해당 문장에 `D20으로 대체됨`을 달았습니다.

- **U1. 언어별 검증:** Kotlin·Swift 왕복 검사는 각 앱 이슈(#3, #16)가 앱 모델과 함께 만듭니다. #20은 Python 왕복, 하네스 프로토콜(`HARNESS.md`), 비교기를 냅니다. macOS runner는 쓰지 않습니다. *(D37로 대체됨: 이 문장은 "계약 왕복 검사가 macOS runner에 기대지 않는다"는 뜻으로만 남습니다. Swift 왕복 검사의 판정은 Linux job이 하고, iPad 앱 job이 같은 하네스를 macOS에서 한 번 더 돌립니다. iPad 앱 빌드와 시뮬레이터 시험은 macOS runner에서 돕니다)*
- **U2. NFC:** wire의 모든 문자열은 NFC여야 합니다. 아니면 Hub가 `rejected{reason: not_canonical}`으로 거부하고 조용히 고치지 않습니다(조용히 고치면 CAS가 가짜로 충돌합니다). 원문 보존은 파일명만 합니다: Attachment `original_filename_raw`는 받은 원문이 NFC와 다를 때만 둡니다. D11을 대체합니다.
- **U3. `outcome_code`:** `unsafe_input`(위험한 구조, 상한 초과)을 더합니다. 세부 사유는 동기화하지 않는 job error에 남깁니다. D1을 대체합니다.
- **U4. Item `status`:** 공통 열에서 뺍니다. task 상태는 `fields.progress` 하나입니다. D10을 대체합니다.
- **E11. Mutation 봉투:** `op`로 구분하는 union 하나입니다. 공통은 `{mutation_id, op}`입니다.
  - `capture.commit {capture}`, `create {entity, id, data}`, `patch {entity, id, set:{key: {from, to} | {from_hash, to}}}`, `delete`·`restore {entity, id}`, `suggestion.accept {suggestion_id, edits?}`, `suggestion.dismiss {suggestion_id}`. MVP op는 이 일곱 개이고, 뒤의 op(`layer.adopt`은 #17, ConflictRecord 해소는 #18)는 갈래로 더합니다.
  - `set`의 키는 공통 열 이름이나 `fields.<key>`(한 단계)입니다. patch는 `x-owner: user` 열만 쓰고, `fields`를 통째로 쓰지 않습니다. 배열은 통째로 비교·교체하고, `from: null`은 없던 열, `to: null`은 선택 열 삭제입니다.
  - `x-text: true` 열은 `from` 대신 `from_hash`(NFC + LF로 정규화한 UTF-8 바이트의 sha256)를 보냅니다. 빈 문자열도 해시하고, `null`은 열이 없었다는 뜻입니다.
  - `edits`는 patch의 set처럼 키를 쓰고, 값은 제안 대신 쓸 값입니다. 대상은 늘 Item이므로 공통 열 키는 patch처럼 규칙 `owner`·`set_type`으로 검사합니다. `fields.<key>`의 타입과 "제안에 있는 키인가"는 Suggestion을 봐야 하므로 Hub 적용기(#2)가 판정합니다. *(D28로 대체됨: `create_item`의 edits는 제안에 없던 사용자 열과 그 kind의 `fields.<key>`도 받고, 결과를 닫힌 create로 판정합니다. 제안에 있는 키로 제한하는 것은 `patch_item`뿐입니다. `kind`는 edits로 바꿀 수 없습니다(owner))*
  - D7·D10·D18의 봉투를 대체합니다.
- **E12. Mutation 결과:** `{mutation_id, result: applied|duplicate|conflict|rejected|retry|not_attempted, reason?, applied_fields?, conflicted_fields?, conflict_record_ids?, missing_blobs?, original?}`.
  - `reason`은 `id_reuse, not_canonical, owner, schema, deleted, link_target_missing, unsupported_entity`입니다(A4). `id_reuse`(같은 id, 다른 내용)는 rejected입니다.
  - `duplicate`는 이미 처리한 `mutation_id`의 재전송이며 `original`에 처음 결과를 담습니다.
  - 배치는 순서대로 처리하고 첫 `retry` 뒤는 `not_attempted`입니다. 배치가 형식에 맞으면 HTTP 200입니다. HTTP 409는 업로드 세션 같은 단일 자원에만 씁니다. *(D24로 대체됨: 기준 epoch이 Hub와 다른 배치는 Hub가 본문을 읽기 전에 409 `epoch_changed`로 통째로 거절합니다)*
  - D4·D7의 `id_reuse` 응답과 D18의 결과 표현을 대체합니다.
- **E13. 시간 표기:** `instant`는 정확히 `YYYY-MM-DDTHH:MM:SS.sssZ`(UTC, 밀리초 3자리)입니다. `local_date`는 `{date, tz}`, `local_time_rule`은 `{weekdays(ISO, 월=1), start, end, tz, from_date, until_date}`(end > start)입니다. Item `starts_at`·`ends_at`·`due_at`은 `all_day`가 true면 local_date, 아니면 instant입니다(`ends_at`은 D35로 더해짐). 날짜 부분은 실제 달력 날짜여야 합니다(규칙 `calendar`).
- **E15. 녹음 타임라인:** 이벤트는 `{type, mono_ns, media_pos_ms}`이고 wall clock은 timeline의 `boot_id`, `anchors:[{wall_ms, mono_ns}]`(1개 이상), `start_uncertainty_ms?`에만 둡니다. `mono_ns`는 2^53을 넘을 수 있는 int64입니다. D15의 이벤트 문장을 대체합니다.
- **E17. Locator:** `locator/locator` 하나이고 kind는 `pdf_page, slide, doc_path, sheet_range, media_time, image_region, web_snapshot, document`입니다. 이 계약의 `v`는 1이고, 1 이상으로 늘 수 있습니다. *(D33으로 더해짐: `line_range`, `archive_member`)*
  - page·slide·shape는 1부터, `block_index`는 0부터 셉니다.
  - `box`는 `[x, y, w, h]`이고, 각 원소는 `[0,1]`, x+w ≤ 1, y+h ≤ 1입니다(규칙 `box_extent`). 표시 방향 기준이며, `image_region`은 EXIF 회전을 적용한 뒤 기준입니다.
  - `media_time`은 Capture 녹음 타임라인 기준 `start_ms` ≤ `end_ms`입니다. *(D33으로 대체됨: 앵커는 `capture`나 `blob` 가운데 정확히 하나이고, `blob`이면 그 Blob 자신의 타임라인입니다. `start_ms` ≤ `end_ms`는 그대로입니다)*
  - kind는 Hub가 보내는 쪽에서 열려 있고 `v`는 1 이상입니다(아래 값을 더하는 규칙). `annotation` kind는 #17이 더합니다. D13의 예시 목록과 box 예시를 대체합니다.
  - evidence Relation의 근거 위치는 `locators: [Locator]`(1개 이상, 중복 없음, Hub 소유)입니다. 수락하면 Hub가 evidence의 anchor(blob 또는 capture)마다 `item:<id> —evidence→ blob:<sha> | capture:<id>`를 하나씩 만들고 locators를 합집합으로 모읍니다. add_relation은 만든 Relation의 locators에 둡니다. *(D21로 대체됨: 만든 Relation이 evidence type이면 anchor가 `to`인 Locator만 넣고, 다른 type은 locators 없이 만듭니다. 근거는 accepted Suggestion의 `evidence`에 남습니다. patch_item은 결과가 키를 하나라도 적용할 때만 근거 Relation을 만듭니다)* 각 locator의 anchor는 `to`와 같고, 다른 알려진 type에는 locators가 없습니다(규칙 `locator_anchor`).
- **토큰 재발급:** 클라이언트 앱이 `POST /v1/devices/me/token`(지금 토큰으로 인증, 본문 없음)으로 시작합니다. 이전 토큰은 새 토큰이 처음 인증에 성공할 때 폐기됩니다. 그 첫 사용이 "새 토큰을 저장했다"는 확인을 대신하고, 그전까지는 두 토큰이 모두 유효합니다. 같은 요청을 다시 보내면 아직 쓰이지 않은 같은 새 토큰을 돌려줍니다. *(D23으로 대체됨: 다시 요청하면 또 다른 새 토큰을 내고, 아직 쓰이지 않은 앞의 새 토큰은 무효가 됩니다)* D6의 재발급 문장을 대체합니다.
- **sync 포트:** 경로, 상태 코드, 헤더는 `openapi/sync.yaml`(OpenAPI 3.1)이 적고, 본문·파라미터·헤더 모양은 모두 JSON Schema를 `$ref`합니다.
  - 모든 응답에 `CampusLife-Hub-Id`·`CampusLife-Epoch`이 붙고, 요청은 `CampusLife-Contract`를 보냅니다.
  - 모든 operation이 400을 가지지만 `GET /v1/hub`는 `contract_too_old`를 내지 않습니다. 너무 오래된 클라이언트도 거기서 `min_contract_version`을 읽고 스스로 멈춥니다.
  - 업로드 세션의 키는 (Device, sha256)이고 chunk 번호는 0부터이며, chunk 크기는 세션 응답이 정합니다. 이미 저장된 Blob의 finalize는 세션이 없어도 200입니다.
  - D7·D17의 해당 문장을 대체합니다.

**값을 더하는 규칙 (첫 클라이언트 배포 뒤):**
- 첫 클라이언트 배포(#3 릴리스) 전까지는 깨는 변경을 허용하고, 그 뒤에는 additive-only입니다(E21).
- Hub가 보내는 모양은 안쪽까지 열려 있습니다. 모르는 멤버는 무시하고, 모르는 entity의 행은 건너뜁니다. Suggestion `proposed`도 마찬가지입니다.
- 값이 늘 수 있는 열거값은 `^[a-z][a-z_]*$`인 모르는 값도 받습니다. Relation `type`, Attachment `role`, Capture `origin.type`, changes `entity`, Artifact `artifact_type`, Locator `kind`, Suggestion `action`, 오류 `code`는 `x-open: true`와 알려진 값 `examples`로 표시합니다. *(D26으로 더해짐: Artifact 본문 block의 `block_type`, extraction 본문 warning의 `code`)* *(D33으로 더해짐: `media_info` payload 트랙의 `type`)* Item `kind`도 같은 pattern으로 열려 있고, 모르는 kind는 제목·날짜·본문만으로 렌더링합니다.
- **feed union은 열려 있습니다.** Locator `kind`와 Suggestion `action`은 알려진 값이면 그 갈래로 검사하고, 모르는 값이면 멤버째 받습니다.
  - 모르는 Locator kind는 `blob`이 있으면 문서 수준 근거로, 없으면 "근거 위치 모름"으로 표시합니다. Locator `v`는 1 이상이고 늘 수 있습니다.
  - 모르는 kind도 `blob`(sha256), `capture`(UUID), `box`(정규화 `[x, y, w, h]`(D12·E17), `box_extent` 규칙도 적용)라는 이름은 타입을 지킵니다. 알려진 kind가 쓰는 공유 멤버라서 Locator 최상위가 예약하고, 클라이언트는 `blob`을 문자열로 읽어도 됩니다. 그 밖의 멤버는 열려 있습니다.
  - 모르는 action은 표시만 하고 수락할 수 없게 합니다.
  - 규칙 `locator_anchor`는 **모르는** Relation `type`의 `locators`를 허용합니다(feed 열림 원칙). 알려진 type인지는 Relation `type`의 `examples`로 판정합니다. `x-open` 필드의 `examples`는 문서용이 아니라 그 열린 enum의 알려진 값 목록(규범)입니다. 규칙 `locator_anchor`와 `set_type`이 이것을 읽으므로, 목록을 바꾸면 규칙 판정이 함께 바뀌고 fixture와 변이 시험이 그 목록을 고정합니다.
  - Suggestion `patch_item.proposed.set`의 키는 같은 계약의 열 이름이라 열려 있지 않습니다. 새 열을 제안하는 patch는 계약 버전이 같은 Hub만 보냅니다. 열림 시험의 `FREE_FORM_IN_FEED`가 이 자리를 면제합니다.
  - 그래서 `annotation` Locator(#17)나 새 action은 첫 배포 뒤에도 더할 수 있습니다.
- **입력 union은 Hub가 먼저 받아들이면 갈래를 더할 수 있습니다.** Mutation `op`가 그렇습니다(E11의 `layer.adopt`, ConflictRecord 해소). 클라이언트가 보내는 쪽의 Locator는 닫힌 view(`locator/locator#/$defs/input`, 알려진 kind, `v` = 1)를 씁니다. 이 view는 `kind`와 `v`만 닫으므로, 멤버는 Locator를 싣는 입력 스키마가 닫습니다(지금 Locator를 싣는 Mutation 입력은 없고, 처음 싣는 것은 #17입니다).
- **닫힌 값 타입은 첫 배포 뒤 멤버를 더할 수 없습니다.** 옛 클라이언트가 디코드에 실패하기 때문입니다.
  - 대상: 닫힌 enum(Suggestion `state`, task `progress`, `cloud_policy`, `semester`, Attachment `captured_at_precision` 등)과 닫힌 객체 값(`local_date`, `local_time_rule`).
  - 이런 값을 더하려면 첫 배포 전에 넣거나, 새 필드·새 엔터티로 내거나, 계약 버전(`min_contract_version`)을 올립니다.
- 들어오는 입력(Mutation, pair 요청, status, 업로드 요청, changes 쿼리)은 닫혀 있어 모르는 멤버를 거부합니다. 입력에 멤버를 더하는 것은 Hub가 먼저 받아들인 뒤 클라이언트가 보내는 순서로만 할 수 있습니다.

**결과:**
- 세 언어가 같은 fixture로 같은 판정을 하고, 규칙(`nfc`, `calendar`, `tz_exists`, `range_order`, `box_extent`, `owner`, `set_type`, `locator_anchor`, `a1_order`, `conflict_self` 등)은 Python 검증기 `validate()` 한 곳에 있습니다.
- D1·D3·D4·D6·D7·D8·D9·D10·D11·D12·D13·D15·D17·D18의 해당 문장과 미결 O5는 이 항목을 따릅니다.

---

## D21. Windows Hub 코어 (#2, 2026-11-26 ~ 2026-11-27)

**문제:** Hub 코어(#2)를 PR 여덟 개로 구현하면서 D1–D4·D14·D16·D18이 정하지 않았거나 구현과 맞지 않는 곳이 드러났습니다. 배치와 도구, 기동 검사, 쓰기 직렬화, 변경 피드 저장층, 멱등 단위, 업로드 세션, 작업 큐와 격리, 프로세스 host와 admin 인증, 백업·복원·purge의 범위, 설치가 그렇습니다. 각 결정의 근거와 재현은 #2 본문의 해당 절(괄호 안 이름)에 있습니다.

**결정:** 사용자가 정한 것과 오케스트레이터가 근거로 정한 것을 나눠 적습니다. 오케스트레이터 결정에는 구현자가 제안하고 리뷰가 받아들인 것도 들어 있습니다. 앞 항목에서 이 결정과 어긋나는 문장에는 `D21로 대체됨`을 달았습니다. U·E 번호는 #2 본문의 번호입니다(D20의 같은 번호와 별개).

**사용자 결정**
- **U1. 백업은 암호화하지 않습니다** (2026-11-26, "결정"). 설치·운영 문서(`services/agent/README.md`)와 PRIVACY-SECURITY에 백업 드라이브 분리 보관과 분실 위험을 적습니다.
- **U2. 즉시 purge는 Blob 단위입니다** (2026-11-26, "결정").
  - 그 Blob을 가리키는 모든 Attachment, 거기서 파생된 Artifact·Suggestion(전이 폐쇄), 인덱스·렌디션을 지웁니다. 지운 행의 텍스트가 SQLite 파일 바이트(DB 파일과 WAL)에도 남지 않게, Hub는 쓰기 연결에서 `secure_delete`를 켜고 purge 끝에 WAL을 비웁니다. 다른 연결이 WAL을 읽고 있으면 다음 maintenance에서 끝납니다. 이 수정 이후의 삭제부터 적용되며, 그 전에 지운 페이지에 남은 바이트는 지우지 않습니다(VACUUM 없음).
  - 그 Artifact에서 fork된 Note(사용자 데이터)는 지우지 않고 근거 링크가 사라졌다고 표시합니다. purge 확인 화면에 "이 Note들도 지울까요?"를 함께 보여 줍니다.
  - 백업 세대에는 남아 있음을 알립니다.
- **U3. 백업은 수동입니다** (2026-11-26, "결정"). 로컬 UI와 CLI로 하고, 마지막 백업에서 7일이 지나면 경고하며, 드라이브에는 최근 5세대를 남깁니다. 둘 다 설정값(`serve --backup-warn-days`, `--backup-keep`)입니다.
- **U4. CI는 ubuntu에서 항상, windows-latest에서는 path filter(`services/agent/**`, `packages/api-contracts/**`)로 전체 pytest를 돌립니다** (2026-11-26, "결정").
- **U5. 웹 계층은 D16대로 FastAPI입니다** (2026-11-27, "PR #32 1차 리뷰 반영"). uvicorn은 그대로 쓰고, 계약 검증은 `validate()` 한 곳에 둡니다(FastAPI 모델층으로 두 번째 스키마를 만들지 않음). 자동 OpenAPI 문서(`/docs`, `/redoc`)는 끕니다.
- **U6. 복원하면 Hub 자신을 뺀 active 장치가 모두 dormant가 됩니다** (2026-11-27, "PR #37 1차 리뷰 반영"). D6대로 재승인이 필요하고 데이터·cursor·Outbox는 남습니다. revoked는 revoked로 둡니다. 재승인 흐름은 #19입니다.

**오케스트레이터 결정: 배치와 기동** (2026-11-26, "결정")
- **E1. 배치:** `services/agent/`(패키지 `campuslife_hub`), `.python-version` 3.12, `uv.lock` 커밋. 계약 패키지는 editable path 의존입니다(non-editable이면 패키지 밖 `schemas/`를 찾지 못함 *(D44로 대체됨: wheel에 스키마를 넣어 non-editable 설치도 찾음)*). 루트 uv workspace는 쓰지 않습니다(#20의 패키지별 lock·CI와 충돌).
- **E2. SQLite 기동 검사:** 하한 3.35(RETURNING)와 기능 probe(fts5, trigram, json_extract, generated column, FTS5 `contentless_delete`(3.43), D27). 실패하면 이유를 출력하고 기동을 거부합니다. 빌드의 버전 번호만으로는 어떤 모듈을 넣고 빌드했는지 알 수 없어서 실제로 시도해 봅니다. WAL, `synchronous=FULL`은 항상입니다. `secure_delete`를 켜지 못하는 빌드도 기동을 거부합니다.
- **E3. 마이그레이션:** 번호 붙인 SQL 파일과 `PRAGMA user_version`. DB가 코드보다 새로우면 기동을 거부합니다. alembic·ORM은 쓰지 않습니다. *(D44로 넓힘: migration 전에 DB 사본 하나를 둠)*
- **E11. 단일 인스턴스:** `<root>/hub.lock`(`msvcrt.locking`/`fcntl.flock`). 두 번째 실행은 메시지와 함께 0이 아닌 코드로 끝납니다. 쓰기 CLI는 서빙 중인 Hub의 admin API를 거치고, Hub가 없으면 lock을 직접 잡습니다. restore는 채울 빈 root의 lock을 잡습니다.
  - 읽기 명령(`ls`, `fsck`)은 DB에 쓰지 않습니다(2026-11-26, "PR #28 1차"). migrate·신원 발급을 하지 않고, 스키마가 코드와 다르면 거부합니다. 근거: lock을 쥔 옛 Hub가 있는데 새 checkout의 읽기 명령이 DB를 새 버전으로 올리면 옛 Hub가 깨집니다.
- **E23. data root 검사:** 경로와 알려진 동기화 루트 목록을 받는 순수 함수로 판정하고, 동기화 루트 탐지(`OneDrive*` 환경 변수, Dropbox `info.json`)는 얇은 진입부에 둡니다. `\\`로 시작하는 드라이브(UNC 공유 등)도 거부합니다(2026-11-26, "PR #28 2차": SQLite가 file URI의 authority를 거부함). `\\?\C:\…`는 `C:\…`로 판정합니다.
- **E21. 설치:** git checkout + `uv sync --frozen` + venv의 gui-script 런처(pythonw)를 Task Scheduler XML로 등록합니다. 로그온 트리거, `ExecutionTimeLimit PT0S`, 배터리 시작·중지 조건 끔, `MultipleInstancesPolicy IgnoreNew`입니다. MS Store Python(`WindowsApps` 경로)은 `%LOCALAPPDATA%` 쓰기를 가상화하므로 거부합니다. *(D44로 대체됨: 런처는 python 옆의 `pythonw.exe -I -m campuslife_hub.cli`. 사용자의 설치는 D45의 설치 파일이고, git checkout은 개발자의 방법)*
  - 구현자 결정, PR #38 리뷰에서 받아들임(2026-11-27): 런처는 `campuslife-hubw`, 작업은 이 사용자로 `InteractiveToken`·`LeastPrivilege`, 이름은 `CampusLife Hub`이고 `campuslife-hub autostart xml|register|unregister`가 다룹니다. 작업 인자에는 등록 시점의 data root와 준 serve 옵션만 들어갑니다. *(D44로 대체됨: 작업에는 data root만 있고 옵션은 `serve.json`에 있음)* Store Python 거부는 기동만이 아니라 모든 CLI 명령에서 합니다(어느 명령이든 data root를 가상화된 곳에 읽고 쓰게 되므로).
  - pythonw로 뜬 Hub에는 stderr가 없으므로 기동 거부 이유를 `<root>/logs/hub.log`에 남깁니다(2026-11-27, PR #38 리뷰, 오케스트레이터 결정). `run_hub`은 Hub가 있는 data root에서는 로그 파일을 붙인 뒤 Hub를 끝낸 오류를 기록하고, CLI는 stderr가 없을 때 그보다 앞선 실패(Store Python 거부 등)를 같은 파일에 덧붙입니다.
    - `run_hub`의 그 기록은 파일에만 갑니다. 콘솔이 있으면 CLI의 한 줄만 보입니다. `run_hub`과 CLI는 같은 판정(`host.holds_hub`)으로 Hub가 있는 data root(DB 파일이 있는 곳)에만 로그 파일을 붙이거나 덧붙이고, 없으면 `run_hub`은 콘솔 handler만 두어 `open_core`가 거부하게 둡니다. 실패한 init이 root를 남기거나, 거부된 serve·restore가 root를 비어 있지 않게 만들지 않기 위해서입니다(2026-11-27, PR #38 재리뷰, 오케스트레이터 결정. `run_hub`에 적용: #40).
  - 재부팅 뒤 로그인 전에는 Hub가 없다는 D16의 한계는 그대로이고, 알림은 Hub와 상관없습니다(D19). 실기기의 로그온 자동 시작·장시간 생존은 #14가 확인합니다.

**오케스트레이터 결정: 저장과 쓰기 경로** (2026-11-26, "결정")
- **E4. 쓰기 직렬화:** 쓰기 연결 하나를 전용 스레드가 소유하고(`await db.write(fn)` → `BEGIN IMMEDIATE`), 읽기는 별도 연결입니다.
- **E5. 변경 피드 저장층 `store`:** `store.write(tx, ref, data | None) -> rev`가 `change_seq`를 올리고 `sync_index(entity, id, rev UNIQUE, deleted)`를 갱신하는 유일한 함수입니다. Mutation 적용기, 백업(`backed_up_at`), purge, jobs(Artifact·Suggestion, `processing_summary`를 다시 보내는 `store.touch`)가 모두 이것을 부릅니다. 행마다 고유 rev입니다. 근거: 한 트랜잭션의 여러 행이 같은 rev면 changes 페이지 경계에서 행을 건너뜁니다(grilling 재현). tombstone은 purge 뒤에도 남습니다.
- **E6. Mutation 적용기 `apply(batch, device)`:** 출처(sync·로컬 UI·import)와 상관없이 모든 Mutation에 `validate()`를 부릅니다. 규칙 매핑은 `nfc`→`not_canonical`, `owner`→`owner`, 그 밖은 표에 없으면 `schema`입니다. Mutation마다 트랜잭션이고 첫 `retry` 뒤는 `not_attempted`입니다.
  - 위반 우선순위는 schema > owner > not_canonical입니다(2026-11-26, "PR #28 1차", 구현자 결정 받아들임).
  - 적용기가 아직 처리하지 않는 계약 op가 배치에 있으면 아무것도 쓰기 전에 배치 전체를 거부합니다(배치 일부만 commit되고 결과가 사라지지 않게). op가 문자열이 아니거나 계약에 없으면 지금처럼 `rejected{schema}`입니다(2026-11-26, "PR #28 1차·2차").
- **E7. 멱등 단위:** capture.commit·create는 엔터티 id 기준이고, 처음 payload의 `canonical_json` sha256을 행에 저장해 비교합니다(현재 행과 비교하면 뒤의 patch 때문에 거짓 `id_reuse`가 남). mutation_id가 달라도 내용이 같으면 `applied`(no-op)입니다. `from_hash`는 `text_hash()` 하나로 계산합니다.
- **E8. #18 전의 x-text 충돌값:** 제출값을 동기화하지 않는 내부 `conflict_stash`에 보존합니다. #18이 ConflictRecord로 옮깁니다. *(D24로 대체됨: `0011_conflict_records.sql`이 stash를 Mutation당 ConflictRecord 하나로 옮기고 테이블을 지웠습니다)*
- **CAS가 먼저, schema는 마지막** (2026-11-27, "PR #30 1차"): patch는 키마다 CAS를 먼저 판정합니다. `rejected{schema}`는 모든 키의 `from`이 맞는데 결과 행이 계약을 깰 때만입니다. 행 적합성이 함께 걸린 키 묶음(`all_day`·`starts_at`·`due_at`)은 한 단위로 판정하고, 묶음 밖 키는 각자의 CAS대로 적용합니다. 진 키가 있는 patch에서 묶음 밖의 이긴 키가 혼자 행을 깨면 그 키만 충돌로 돌립니다(구현자 결정 받아들임).
- **E15. 로컬 import:** NFC 파일명(다르면 `original_filename_raw`), cloud_policy 해석, Hub 자신의 `windows_hub` Device 행으로 payload를 만들고 같은 `apply()`를 부릅니다(#20 A7). import 한 번이 Capture 하나입니다. 파일명이 UTF-8로 인코딩되지 않으면 Blob을 저장하기 전에 그 파일을 거부합니다(2026-11-26, "PR #28 1차").
- **E22.** `suggestion.accept`·`dismiss`는 이 적용기가 구현합니다(판정 지점 하나). `edits`의 `fields.<key>`가 kind 스키마에 맞는지, 제안에 있는 키인지는 적용기가 Suggestion을 읽고 판정해 `rejected{schema}`로 답합니다. *(D28로 대체됨: 적용기는 `create_item`이면 edits를 얹은 결과를 닫힌 create로, `patch_item`이면 제안한 키인지와 닫힌 patch로 판정합니다. 이 "수락 가능" 판정은 `propose`와 같은 함수 하나입니다)*

**적용기 판정 (받아들인 구현자 결정)** — 클라이언트가 결과로 보는 것
- Relation의 끝이나 commit `links[]`의 대상이 없거나 tombstone이면 `rejected{link_target_missing}`입니다. soft-delete된 Item은 있는 것으로 봅니다(2026-11-26 "PR #28 1차", Relation create까지 넓힌 것은 2026-11-27 "PR #30 1차").
- 계약이 fields를 정하지 않은 kind의 Item create는 `rejected{schema}`입니다(2026-11-27, "PR3(#30) 범위 메모"에서 제안, "PR #30 1차"에서 받아들임). 이 아래 넷의 출처도 같습니다.
- 지울 것이 없는 delete(이미 지워졌거나 없는 대상)는 `applied`입니다. 대상은 결국 없는 상태가 됩니다.
- 없거나 soft-delete된 Item에 온 patch는 `rejected{deleted}`이고 제출값은 `conflict_stash`에 남깁니다. 없는 Item의 restore도 `rejected{deleted}`이며, 남길 값이 없으므로 stash하지 않습니다. *(D24로 대체됨: 제출값은 그 Mutation의 ConflictRecord에 남고 결과의 `conflict_record_ids`가 가리킵니다. `suggestion.accept`의 `rejected{deleted}`와 purge한 Item에 온 patch는 기록하지 않습니다)*
- Tag를 지우면 그 Tag를 끝으로 가진 Relation도 tombstone이 됩니다.
- 이미 `to` 값을 가진 키는 수렴으로 보고 `applied`로 답하며 아무것도 쓰지 않습니다(D18).
- 한 commit 안에서 Attachment id가 겹치면 `rejected{schema}`입니다(2026-11-26, "PR #28 1차").
- 로컬 import가 링크한 과목의 기본 `cloud_policy`가 여럿이면 가장 엄격한 값(min)을 씁니다(2026-11-26, "PR #28 1차", D8).
- 이미 저장된 Blob을 다른 size로 열면 업로드를 거부합니다. HTTP에서는 400 `invalid_request`이고 매핑은 #4가 합니다(2026-11-26, "PR #29 1차"·"#20 종료 뒤 반영" E10).

**오케스트레이터 결정: Blob과 업로드** (2026-11-26, "결정"·"PR #29 1차"·"PR3 첫 할 일")
- **E9. Blob 저장:** `staging/`(같은 볼륨)에 쓰기 → fsync → sha256 → 최종 경로가 이미 있으면 staging만 버리고, 없으면 `os.replace` → 읽기 전용 → `blobs` 행. Windows 잠금(WinError 5/32)은 상한 있는 재시도입니다. 기동 때 lock을 쥔 쪽이 `staging/`의 잔여물을 지우고, 지우지 못한 것은 기록하고 건너뜁니다.
- **E10. 업로드 세션:** 키는 `(device_id, sha256)`, 디렉터리는 `uploads/<session uuid>/<index>`입니다. 같은 sha의 중복 제거는 finalize에서 합니다. revoke하면 그 장치의 세션을 지웁니다. 7일 동안 건드리지 않은 세션과, 어떤 참조도 없고 마지막으로 받은 지 7일이 지난 Blob은 정리합니다. 참조 테이블 목록은 `BLOB_REFERENCES` 한 곳입니다(Attachment, Artifact, Relation 끝; 뒤에 AnnotationLayer).
  - 세션을 열 때 `2 × size`가 data root 볼륨의 남은 공간보다 크면 `invalid_request`입니다. *(D22로 대체됨: 요청의 잘못이 아니라 나중에 다시 열 일이므로 400 `hub_storage_full`(#4 결정 5))* 근거: 아무 size나 받으면 `size=2**63-1` 한 번으로 finalize가 `MemoryError`를 냅니다. finalize는 chunk를 둔 채 결합본을 써서 약 두 배가 필요합니다.
  - 같은 index의 chunk는 배타적으로 만듭니다. 같은 바이트면 no-op, 다르면 `chunk_mismatch`입니다. "이미 저장됨"(200)을 답할 때도 7일 시계를 다시 시작합니다.

**오케스트레이터 결정: 작업 큐와 격리** (2026-11-26 "결정", 2026-11-27 "PR #31 1차"·"PR5 첫 할 일")
- **E12. jobs:** 상태는 D1의 일곱 개, `outcome_code`는 `unsafe_input`을 더한 여덟 개입니다. `enqueue(tx, JobSpec)`이 handler 설정과 합쳐 job_key를 내부에서 계산합니다. 허용 전이는 표 하나이고 `UPDATE … WHERE state IN (이전 상태)`로 적용해, 취소된 job을 끝난 handler가 덮지 않습니다. 시도는 시작할 때 세고 backoff는 30초·2분·10분·1시간, 최대 5회입니다. 기동 때 running은 retry_wait(상한을 넘으면 failed)로 돌립니다.
  - runner는 죽지 않습니다: 계약 밖 결과, 기록 실패, handler 예외, handler 시간 상한(기본 30분) 초과는 모두 defer로 처리합니다. 취소를 무시하는 handler는 배경에 두고 다음 job으로 가며, 그 job은 다시 claim하지 않습니다.
  - **허용 전이(`jobs.TRANSITIONS`, 갈 상태 ← 올 수 있는 상태):** running ← pending·retry_wait, retry_wait ← running, succeeded·failed·blocked ← running, succeeded ← pending·retry_wait(결과가 기록된 job의 Cancel, `keep`, E16), pending ← failed·blocked(`retry`), cancelled ← pending·retry_wait·running(`cancel`)과 blocked. blocked → cancelled는 승인 대기(`outcome_code`가 `confirmation_required`·`budget_blocked`이고 키가 `released:`가 아닌 job, `jobs.awaiting_approval`)에서만 열리며(`jobs.GUARDED`), 그 길은 Approvals 화면의 건너뛰기(`jobs.skip`) 하나입니다(#189 결정 3, D36). 예외는 뒤의 job이 자리를 대신한 job을 끝내는 `jobs.supersede`(#233)로, 막힌 까닭을 묻지 않고 end hook을 돌리지 않습니다. running은 그 job의 handler가 보내기 전에 스스로 끝낼 때만(`itself`) 이 길로 끝납니다. 같은 `UPDATE … WHERE`가 이 조건까지 봅니다.
- **E13. `isolate.run`:** Windows는 ctypes Job Object(`KILL_ON_JOB_CLOSE`, 메모리 상한), POSIX는 `setrlimit`입니다. stdout도 상한(기본 16 MiB)을 넘으면 트리를 죽입니다. 근거: 메모리 상한 256 MiB인 자식이 끝없이 쓰면 Hub RSS가 1.8 GiB까지 올랐습니다(재현). 세션·Job 밖으로 나간 프로세스는 죽이지 못합니다.
- **E14. 초기 job:** `capture.commit` 트랜잭션은 `capture.ingest` job 하나만 등록하고, 그 handler가 트랜잭션 밖에서 #5·#8의 planner로 fan-out합니다(남의 코드 실패가 ACK를 깨지 않게).
  - planner마다 spec 검사(저장 경로와 같은 직렬화)를 그 planner 안에서 합니다. 예외를 냈거나, handler가 없는 job, 저장할 수 없는 job, Hub에 한 번도 없던 subject의 job을 낸 planner는 자기 job만 빠지고 ingest는 `PlanningFailed`로 다시 시도합니다(2026-11-27, "PR #31 1차"·"PR8 첫 할 일").
    - "한 번도 없던 subject"는 행도 tombstone도 없는 엔터티이고, Blob이면 `blobs` 행도 없고 그 Blob을 지운 purge 기록도 없는 것입니다. 그런 spec을 하나라도 낸 planner는 job 전부가 빠집니다(구현자 결정, PR #38 리뷰에서 받아들임, 2026-11-27). 참조 없는 Blob 정리는 기록을 남기지 않으므로 그렇게 지운 Blob도 여기에 듭니다.
  - 계획하는 동안 purge가 subject(tombstone이 남음)나 입력 Blob을 지운 spec은 버리고 warning으로 남깁니다(2026-11-27, "PR #37 2차"·"PR8 첫 할 일").

**오케스트레이터 결정: host와 admin** (2026-11-26 "결정", 2026-11-27 "PR #32 1차·2차"·"PR6 첫 할 일")
- **E17. 프로세스 host `serve`:** admin·로컬 UI 리스너와 job runner를 한 프로세스에서 돌리고, 1시간마다 세션 만료·Blob 정리·Mutation 결과 정리·끝나지 않은 purge 마무리를 합니다. sync 리스너는 #4가 `create_sync_app`으로 끼웁니다. 포트는 설정값입니다(admin 8731, sync 8730).
- **E18. admin 인증:** DPAPI로 보호한 admin 토큰(POSIX 시험 환경은 0600 파일), CLI가 여는 1회용 로그인 URL, HttpOnly·SameSite=Strict 쿠키, Host·Origin 검사(DNS rebinding)입니다. 출발지 주소로 인가하지 않습니다. 원본은 `Content-Disposition: attachment`, `nosniff`, `CSP: sandbox`로 보냅니다.
  - CLI는 토큰을 보내기 전에 Hub가 자기를 증명하게 합니다(nonce에 대한 토큰 키 HMAC). 증명과 요청 서명에는 대상 Host(`127.0.0.1:<port>`)가 들어가고 Hub는 자기 실제 listen 주소로 검증합니다. 근거: 남은 `admin.port`를 믿으면 그 포트의 아무 프로세스에나 토큰을 보내고(재현), Host를 묶지 않으면 중계 가짜가 진짜 Hub의 로그인 코드를 씁니다(재현).
  - lock을 잡은 Hub는 즉시 옛 `admin.port`를 지우고, CLI는 lock을 쥔 채 stale `admin.port`를 지웁니다. 인증 전 경로의 본문은 1 KiB로 제한합니다.
- **E19. 로그 redaction:** 등록된 비밀 값(admin 토큰, #19가 장치 토큰·pairing secret 추가)과 강의 본문 필드를 로그에서 가립니다.

**오케스트레이터 결정: Artifact와 Suggestion** (2026-11-27, "PR6(#36) 계약 어긋남 판정"·"PR #36 1차")
- add_relation을 수락할 때 만든 Relation이 evidence type이면 anchor가 `to`인 Locator만 그 locators에 넣고, 다른 type은 locators 없이 만듭니다. 근거는 accepted Suggestion의 `evidence`에 그대로 남습니다. 근거: 검증기(`relation.json`, 규칙 `locator_anchor`)가 강제하는 쪽이고 되돌리기 쉽습니다.
- patch_item은 결과가 키를 하나라도 적용할 때만 근거 Relation을 만듭니다(`applied_fields`가 빈 `conflict`면 만들지 않음).
- 옛 Artifact의 재실행은 더 나중에 만든 Artifact의 open Suggestion을 덮지 않습니다. `propose`는 x-text 열을 LF로 바꿔 저장하고, Hub에 없는 anchor의 제안은 거부합니다. 근거 Locator는 합칠 때 중복을 거릅니다.

**오케스트레이터 결정: 백업·복원·purge·fsck** (2026-11-26 "결정", 2026-11-27 "PR #37 1차·2차")
- **E20. 백업:** SQLite Online Backup API 스냅샷, 참조 Blob(Artifact 포함) 증분 복사, 세대 manifest(마지막에 씀), `backed_up_at`을 `store.write`로 찍기 순서입니다. 백업은 스냅샷부터 끝까지 Blob 제거를 막습니다.
  - 백업 폴더에는 첫 백업 때 marker `campuslife-backup.json`(hub_id)을 둡니다. marker 없이 `generations/`·`blobs/`가 있거나 다른 hub_id면 거부하고, data root와 백업 폴더가 어느 방향으로든 서로를 담으면 거부합니다. prune은 자기가 쓴 이름의 파일만 지웁니다. 근거: 남의 파일과 data root 안의 live DB까지 지웠습니다(재현).
  - Hub가 꺼진 CLI `backup`은 `--keep`을 주지 않으면 prune하지 않습니다. 유지 세대 수를 data root에 저장하지 않아서 사용자가 정한 세대를 기본값 5로 지울 수 있기 때문입니다. *(D44: 이제 `serve.json`에 있지만, Hub가 플래그로 다른 값을 받아 돌았을 수 있어 규칙은 그대로)*
  - 큰 첫 백업이 CLI 요청 시간(600초)을 넘을 수 있습니다. 배경 작업으로 바꾸지 않고 문서에 적습니다.
- **복원:** 빈 data root에, 그 lock을 잡은 뒤 비었는지 다시 확인하고 합니다. 스냅샷이 DB 자리에 놓이기 전에 `.part`에서 새 epoch(UUIDv4)를 쓰고 장치를 dormant로 바꿉니다(U6). 그래서 놓인 DB는 언제나 새 epoch입니다(D3). 근거: 놓은 뒤 크래시하면 옛 epoch로 serve했습니다(재현).
  - 세대의 Blob 하나라도 없거나 손상됐으면 전체를 거부합니다. `--allow-missing`은 만들지 않습니다(부분 복원은 조용한 데이터 손실). 다른 세대·다른 드라이브를 씁니다.
  - DB를 놓은 뒤 기록 전에 크래시하면 그 세대의 `backups` 행과 `backed_up_at`이 빠집니다. 다음 백업이 다시 찍고 데이터는 잃지 않으므로 받아들입니다.
  - 복원 안내는 "모든 장치를 다시 승인, 분실·revoke한 장치는 승인하지 말 것"과 "백업 뒤에 한 purge는 되돌려졌으니 다시 purge"를 출력합니다.
- **E16. purge:** durable `purge_journal`과 `PurgeHooks.register(name, fn)` 훅입니다. 훅 모음은 Core마다 있고, `purge_blob`·`finish_unfinished`는 그것을 꼭 받습니다(기본값 없음, D27). 행 삭제와 journal 행을 한 트랜잭션에 commit하고, 그 뒤 훅과 파일 삭제를 멱등으로 실행하며, 기동 때 끝나지 않은 것을 재개합니다(FTS는 별도 DB라 한 트랜잭션에 묶을 수 없음).
  - 지워지는 Blob·Attachment·Artifact·Suggestion과 고른 fork Note를 끝으로 가진 Relation도 함께 지웁니다(2026-11-27, "PR #36 1차" 경계 메모·"PR7 첫 할 일").
  - 폐쇄는 실제로 지워질 content Blob만 따라가는 고정점입니다. 남는 계보와 바이트를 공유하는 Artifact에서 만든 것은 남습니다.
  - 지워지는 것을 subject로 가진 job과, 지워지는 Blob을 입력으로 가진 job은 취소합니다. `capture.ingest`는 취소하지 않습니다. 실행할 때 live 상태를 다시 읽고, Attachment 없는 Capture도 ingest 대상이기 때문입니다.
  - **지운 자료로 만든 결과를 남기지 않음(#245, 2026-12-23):** job의 결과를 저장하고 Artifact로 기록하는 길은 `results.keep` 하나입니다(전사, 사진 설명, 쪽 읽기, 노트, 분류, 추출, 렌디션, overlay, 웹 스냅숏). 결과를 만드는 사이에 purge가 끝나거나 job이 취소되면 기록은 거절되고 그 파일은 바로 지워집니다. 같은 바이트를 다른 것이 가리키거나, 다른 job이 그때 기록하고 있거나, 앱이 이미 올렸으면 남습니다. 앱이 아직 올리는 중이면 파일은 지워지고, 그 업로드가 끝날 때 같은 바이트로 다시 놓입니다. 결과는 기록되기 전까지 주인이 없는 것으로 저장하므로, 저장과 기록 사이에 Hub가 죽으면 다음 기동의 정리가 7일을 기다리지 않고 지웁니다. 취소한 job은 기록하지 않습니다. Jobs의 Cancel은 DB를 기다리기 전에 handler부터 멈춥니다. 취소보다 기록이 먼저 되었으면 끝나지 않은 job이 어느 상태든(running, retry_wait, pending) 기록을 남기고 그 자리에서 succeeded로 끝납니다(`jobs.keep`). 다시 돌지 않고 end hook도 없으므로, 거기서 더 계획되는 것이 없습니다. 기록과 같은 트랜잭션에서 queue에 넣은 job(identify 다음의 추출, 웹 스냅숏 다음의 identify)은 그대로 돌고, job의 error도 그렇게 말합니다. 기록한 결과가 일부뿐이면 outcome은 `partial`로 남습니다(기록할 때 함께 적음, `jobs.partly_made`). succeeded인 까닭은 결과를 읽는 곳이 모두 그 상태를 찾기 때문이고, 취소했다는 것은 job의 error가 말합니다. 값: 읽기가 막 끝날 때 누른 Cancel은 노트를 사용자에게 맡깁니다(D36). 아직 분류하지 않은 Capture의 분류도 계획되지 않고, 그 Capture의 재처리가 다시 읽은 뒤 한 번 계획합니다(#263). 버린 안: 곳마다 따로 치우기, 기록된 job을 다시 돌려 끝을 말하게 하기(그 끝이 노트를 보냄).
    - 한계: 파일이 놓이고 `blobs` 행이 쓰이기 전에 Hub가 죽으면 그 파일을 아는 행이 없어 정리가 지우지 못합니다. `fsck`가 orphan으로 말합니다(원본을 받을 때도 전부터 같음).
    - 한계: 거절된 결과의 파일을 그때 다른 프로그램이 열고 있으면 Windows에서는 옮길 수 없어 남습니다. Hub 로그에 적고, 다음 정리(한 시간마다)가 지웁니다.
  - 앞선 purge가 "무엇으로 만들었는지" 적어 둔 줄(`made_of`, `content_left`)은 뒤의 purge가 그 Blob을 가져가면 끝납니다(#246, #245). 같은 바이트가 나중에 다른 파일에서 다시 만들어져도, 그 파일의 purge 화면이 무관한 노트를 함께 지울 것으로 내놓지 않습니다.
    - 한계: #246 전의 버전이 쓴 purge 기록에는 `content_left`가 없습니다. 그 기록이 있는 Hub에서는, 그때 남은 바이트에 근거한 노트를 purge 화면이 빠뜨릴 수 있습니다.
  - fork Note의 표시는 hub 소유 계약 열 `evidence_purged_at`(purge 시각)입니다. 확인 화면에서 고른 fork Note는 휴지통 없이 tombstone이 됩니다. 수락으로 생긴 Item은 표시 없이 근거 Relation만 잃습니다(셋 다 구현자 판단, 2026-11-27 "PR #37 1차"에서 받아들임).
  - purge 뒤에 오프라인 fork Note가 create로 오면 Hub가 `evidence_purged_at`을 찍습니다(2026-11-27, "PR #37 1차" 6, 오케스트레이터 결정). *(D41로 넓힘: 위의 표시·선택·늦은 create는 fork한 카드와 저장한 답에도 같습니다. 표시는 마지막으로 purge된 시각이고, 확인 화면은 수락으로 생겨 표시 없이 남는 Item의 수를 말합니다. journal은 지워진 Artifact가 무엇으로 만들어졌는지도 id와 sha256으로 남겨, 다음 purge가 같은 Note를 찾습니다(#226).)*
- **fsck:** 해시를 다시 계산하고 missing·corrupt·orphan Blob과 끝나지 않은 purge를 보고합니다. 잠그지 않으므로 Hub가 도는 동안에는 그 사이 저장·정리되는 Blob이 거짓 양성으로 보일 수 있습니다.

**보존**
- `applied_mutations`는 90일 보관합니다(E6). create·patch는 그보다 오래된 재전송도 CAS·내용 비교로 다시 판정되어 해가 없습니다. **delete·restore·Relation create는 CAS가 없어서 90일 넘은 재전송이 다시 적용됩니다.** 단일 사용자 Hub에서 90일 넘게 보내지 못한 Outbox는 드물어 받아들입니다(2026-11-27, "PR #30 1차").
- **`backed_up_at`은 그 Blob을 처음 담은 세대가 끝날 때 한 번 찍습니다** (2026-11-27, "PR #37 1차", 구현자 결정 받아들임). 뒤 세대도 무엇이 가리키는 동안은 그 Blob을 담기 때문입니다.
- 업로드 세션 7일, 참조 없는 Blob 7일, tombstone 무기한, 백업 세대는 드라이브마다 최근 N개(기본 5), `logs/hub.log`는 지금 파일과 이전 파일 5개(각 5 MiB, 최대 30 MiB)입니다.

**클라이언트 규칙(#3·#16이 구현)**
- `starts_at`·`due_at` patch에는 `all_day`를 함께 싣습니다(2026-11-27, "PR4 첫 할 일"). 싣지 않으면 그사이 바뀐 `all_day`를 CAS가 보지 못해, `from`이 다 맞는데 행이 깨지는 patch가 `conflict`가 아니라 `rejected{schema}`가 됩니다.
- 복원 뒤에는 epoch가 바뀌고(D3) 장치가 dormant가 됩니다(U6). 앱은 재승인을 안내합니다(#19).

**결과:**
- Hub 코어는 `services/agent`에 있고, 설치·업데이트·제거와 운영은 `services/agent/README.md`가 적습니다.
- `change_seq`를 쓰는 곳(Mutation, 백업, purge, jobs)은 모두 `store.write` 하나를 거칩니다.
- D2·D6·D14·D16·D18·D20의 해당 문장은 이 항목을 따릅니다. 범위 밖은 #4(sync HTTP), #19(pairing·토큰·재승인), #18(ConflictRecord·휴지통), #5·#8(extractor·provider), #11(FTS), #9(Suggestion 화면), #14(실기기 확인)입니다.

---

## D22. Sync 리스너 (#4, 2026-11-27)

**문제:** D5·D6·D7·E19가 정한 sync API를 HTTP로 열려면 정하지 않은 것이 넷 있었습니다. 장치 인증 상태를 누가 소유하는지, 오류·404·500을 포함한 모든 응답이 어떤 모양인지, 요청 본문의 상한, 계약 버전 번호를 누가 소유하는지입니다. 각 결정의 근거와 버린 안, 재현은 #4 본문의 "결정"과 착륙 기록에 있습니다.

**검토한 안:** 결정마다 #4 본문에 있습니다. 인증은 #4가 `token_hash`를 직접 읽는 안, 응답 모양은 `@app.middleware`, 이른 거절은 앱이 상한까지 본문을 읽어 버리는 안을 버렸습니다.

**결정** (오케스트레이터 결정, 2026-11-27, 사용자가 결정을 위임)
- **인증 seam (#4 결정 1):** `create_sync_app(hosted, authenticate, routers=())`입니다. `authenticate(bearer) -> DeviceId | Refusal`은 비동기이고, authenticator와 장치 상태(`token_hash`, dormant, revoked, `last_seen`)는 #19 `devices`가 소유합니다.
  - 앱 바깥 래퍼가 OpenAPI `security: []`가 아닌 모든 경로에서 authenticator를 부릅니다(fail-closed). 공개 경로는 `POST /v1/pair`뿐입니다.
  - 라우트는 `device_of(request)`로 DeviceId만 압니다.
  - #19가 붙기 전의 `serve`는 모든 토큰을 401로 거절합니다. 지금은 `devices.authenticate`가 판정합니다(D23).
  - 근거: 상태마다 소유자가 하나여야 합니다(D1). 버린 안은 #4가 `token_hash`를 직접 읽는 것으로, 소유자가 둘이 됩니다.
- **판정 순서 (#4 결정 3):** 앱 바깥의 ASGI 래퍼 하나가 404·405·500을 포함한 모든 응답에 Hub 헤더와 `common/error` 모양을 씌우고, 요청은 다음 순서로 판정합니다.
  1. `CampusLife-Contract`가 없거나 형식이 틀리면 400 `invalid_request`
  2. 인증 실패는 401(`WWW-Authenticate: Bearer`)
  3. `contract_too_old`(GET `/v1/hub`는 제외) *(D24로 대체됨: 3과 4 사이에 `GET /v1/changes`·`POST /v1/mutations`의 기준 epoch 판정이 들어갑니다. 헤더가 없거나 틀리면 400 `invalid_request`, Hub와 다르면 409 `epoch_changed`)*
  4. 본문: `loads_strict`로 읽고, JSON 본문은 `Content-Type: application/json`이어야 합니다. 위반이 NFC뿐이면 `not_canonical`, 그 밖은 `invalid_request`입니다.
  5. 처리하지 못한 예외는 500 `internal_error`이고, 본문에 내부 정보를 싣지 않습니다.
  - 405는 `invalid_request`에 `Allow`를 붙입니다. 끝에 붙은 슬래시는 redirect하지 않고 404입니다(sync.yaml에 3xx가 없음).
  - 결과 행에 실을 `mutation_id`가 없는 항목이나 Hub가 아직 적용하지 않는 op의 항목이 든 배치는 전체가 400이고, 아무것도 적용하지 않습니다.
  - 버린 안: `@app.middleware`는 500·404·405·422에 헤더를 씌우지 못합니다.
- **한도 (#4 결정 5):**
  - chunk 본문은 정확히 그 chunk의 길이입니다. Content-Length가 다르면 본문을 읽기 전에 400이고, Content-Length가 없으면 길이+1 바이트까지만 읽습니다.
  - 일찍 거절할 때 앱은 본문을 비우지 않고 바로 답합니다. 남은 본문은 uvicorn(h11)이 읽어 버리고 연결을 유지합니다.
    - 근거: 실제 `host.serve`에서 64 MiB를 보낸 401·400·404가 모두 reset 없이 응답을 읽고 같은 연결을 다시 썼습니다(로컬 실측, PR #43 리뷰).
    - 버린 안: 앱이 상한까지 읽어 버리면 결과는 같고 읽는 바이트만 늘어납니다.
  - `Expect: 100-continue`로 보낸 요청이 그렇게 거절되면, 클라이언트는 그 연결에 선언한 본문을 보내거나 연결을 닫습니다(#3·#16).
  - JSON 본문은 8 MiB, 배치는 Mutation 200개(`maxItems`)가 상한입니다.
  - 업로드를 열 공간이 없으면 400 `hub_storage_full`이고, 클라이언트는 나중에 다시 엽니다.
  - 동시 업로드 세션 수에는 상한을 두지 않습니다(단일 사용자).
  - `tailscale serve`를 거친 동작은 #39가 확인합니다.
- **계약 버전 (#4 결정 8):** `campuslife_contracts.CONTRACT_VERSION = 1`과 `MIN_CONTRACT_VERSION = 1`을 계약 패키지에 두고 Hub가 import합니다(D17, 소유자 하나).
- **#4의 그 밖의 결정:**
  - keep-alive는 sync 리스너만 120초입니다(`HostConfig.sync_keep_alive`, 결정 6).
  - 장치마다 Mutation 배치를 하나씩 적용합니다(결정 7).
  - chunk 번호는 `0|[1-9][0-9]{0,18}`만 받습니다(결정 11).
  - 다운로드의 Range 하나, ETag `"<sha256>"`, 304, 416 `bytes */<size>`, 빈 Blob은 직접 구현합니다. 근거: Starlette `FileResponse`는 ETag가 md5이고, 범위 둘에 multipart로 답하며, 304를 내지 않습니다.
  - `campuslife-hub tailscale-check`(결정 9)는 `tailscale serve status --json`과 `tailscale status --json`을 읽기만 하고 다음을 판정합니다.
    - 443의 HTTPS를 serve가 종단하고, 경로 `/`로 `http://127.0.0.1:<sync 포트>`에만 보냅니다.
    - 이 노트북의 serve 설정(foreground 세션 포함)과 그것이 내놓는 Tailscale Service(`ServeConfig.Services`) 어디서도 사이트·경로·TCP forward가 admin 포트로 가지 않습니다. loopback은 주소로 판정합니다(`localhost`, 127/8, `::1`, IPv4-mapped). Service가 그 밖에 무엇을 내놓는지는 판정하지 않습니다.
    - Funnel이 꺼져 있습니다.
    - tailnet이 Running이고 MagicDNS 이름이 있습니다.
    - 하나라도 어기면 problem이고 0이 아닌 코드로 끝납니다. `--public-url`이 MagicDNS 이름과 다르면 경고만 합니다. `--public-url`을 주지 않으면 도는 Hub의 값과 비교합니다(D23). *(D46으로 보완됨: 443의 사이트는 지금의 MagicDNS 이름일 때만 셉니다. 포트와 `public_url`은 플래그, 도는 Hub, `serve.json`, 기본값의 순서로 정하고 어느 것을 썼는지 출력합니다)*
- **업로드를 열 때 "이미 저장됨"(200)을 답하면 그 장치의 그 sha256 세션을 끝냅니다** (2026-11-27, PR #43 리뷰, 오케스트레이터 결정). finalize의 같은 갈래와 같습니다. 근거: 다른 장치가 먼저 올리면 내 세션과 chunk가 7일 동안 남아 공간 판정에도 셉니다.

**결과:**
- sync 앱은 `services/agent/src/campuslife_hub/sync*.py`에 있습니다. serve 설정, `tailscale-check`, 인증서 공개 같은 운영 절차는 `services/agent/README.md`가 적습니다.
- D5·D21 E10의 해당 문장은 이 항목을 따릅니다. 실기기 연결성은 #39, pairing·토큰은 #19, 충돌·복원 처리는 #18입니다.

---

## D23. 장치 pairing과 토큰 (#19, 2026-11-27)

**문제:** D6의 pairing과 토큰을 구현하려고 보니(#19) 계약에 빈 곳과 모순이 있었습니다.
- QR에 담을 pairing offer `{hub_url, hub_id, secret}`에 스키마가 없었습니다.
- `app_version`에는 패턴이 없어 개행도 통과했습니다.
- D20은 토큰 재발급을 다시 요청하면 "아직 쓰이지 않은 같은 새 토큰"을 돌려준다고 했습니다. Hub가 토큰의 SHA-256만 저장하는 D6와 함께 지킬 수 없는 문장이고, D20을 정할 때 이 충돌을 보지 못했습니다.
- 장치 저장, 감사 기록, `hub_url`의 출처, #4 sync 앱과의 경계, 재승인, 관리 화면이 정해져 있지 않았습니다(#19 결정 3–7).

각 결정의 근거와 버린 안은 #19 본문의 "결정"에 있습니다.

**검토한 안:**
- pairing offer: A. `packages/api-contracts`의 JSON Schema. B. `campuslife://` URI.
- 반복 재발급: A. 다시 요청하면 새 토큰을 내고 쓰이지 않은 앞의 새 토큰을 대체한다. B. HMAC으로 같은 토큰을 다시 유도한다. C. 대기 토큰의 평문을 메모리에 둔다.
- `hub_url` 출처: A. `serve --public-url`. B. 실행 중 `tailscale status`로 탐지. C. DB에 저장.
- `tailscale-check`가 비교할 값: A. 인자로만 받는다. B. 인자가 없으면 도는 Hub가 내주는 값. C. Task Scheduler 작업의 인자를 읽는다.
- #4와의 경계: A. #4의 바깥 래퍼가 `authenticate`를 부른다. B. #19가 별도 guard로 헤더까지 붙인다. C. 라우트마다 의존성으로 인증한다.
- pairing 실패 rate limit: A. `POST /v1/pair`에만. B. bearer 인증 실패도 센다.

**결정** (오케스트레이터 결정, 2026-11-27, 사용자가 결정을 위임)
- **pairing offer (#19 결정 1):** QR에 담기는 JSON은 `device/pairing_offer {hub_url, hub_id, secret}`(열린 모양)입니다.
  - `hub_url`은 경로 없는 https origin입니다. `secret`과 `hub_id`는 pair 요청의 secret과 `GET /v1/hub`의 hub_id를 `$ref`합니다.
  - `hub_url`의 호스트는 소문자(MagicDNS 이름), 포트는 1–65535, 길이는 267자 이하(`https://` 8 + DNS 이름 253 + `:65535` 6)입니다(2026-11-27, PR #45 리뷰). Hub는 `:443`을 쓰지 않고, 클라이언트는 `hub_url`이 아니라 `hub_id`로 Hub를 가립니다. 버린 안: `:443` 거부는 정당한 같은 origin을 계약 밖으로 만듭니다.
  - 수동 코드는 secret만 담습니다. Hub는 소문자 hex 4자 묶음 여덟을 `-`로 잇고, 클라이언트는 입력에서 공백과 `-`를 빼고 소문자로 바꿔 보냅니다(2026-11-27, PR #45 리뷰). `hub_url`은 따로 입력받고, `hub_id`는 pair 응답의 `CampusLife-Hub-Id`에서 얻습니다.
  - 근거: Hub가 쓰고 Kotlin·Swift가 읽는 wire라 D17을 따릅니다.
  - 버린 안: `campuslife://` URI는 스키마로 적을 수 없습니다. 단점은 OS 카메라 앱의 딥링크가 없다는 것입니다.
- **`app_version` (#19 결정 1):** `device_name`과 같은 한 줄 규칙(제어문자, 줄·문단 구분자, 양방향 서식 문자 금지)과 길이 상한 64를 겁니다. 두 필드와 heartbeat의 `last_error`가 pair 요청의 `$defs/one_line` 하나를 가리킵니다. 첫 배포 전이라 깨는 변경을 허용합니다(E21).
- **반복 재발급 (#19 결정 2):** `POST /v1/devices/me/token`을 다시 요청하면 또 다른 새 토큰을 내고, 아직 쓰이지 않은 앞의 새 토큰은 그때 무효가 됩니다.
  - 이전(지금) 토큰은 그대로 새 토큰의 첫 인증 성공 때 폐기됩니다.
  - 이렇게 끝난 토큰은 그 뒤 401 `unauthorized`이고 `device_revoked`가 아닙니다. Device를 revoke한 것이 아니기 때문입니다.
  - 근거: 같은 토큰을 다시 주려면 평문이나 유도 키가 있어야 해서 해시만 저장하는 D6와 충돌합니다. 응답을 잃어도 클라이언트는 새 토큰이 성공할 때까지 지금 토큰을 쥐고 있으므로 여전히 손해가 없습니다.
  - 버린 안: HMAC 유도는 키 파일과 그 백업 처리가 늘어납니다. 대기 토큰의 평문을 메모리에 두면 Hub를 재시작했을 때 계약을 어깁니다.
  - D20의 토큰 재발급 문장 가운데 반복 요청을 대체합니다.
- **`audit_log` (#19 결정 3):** `audit_log(seq, at, event, subject, details_json)`를 두고 `audit.record()`로만 씁니다. 트리거가 UPDATE·DELETE를 막는 append-only입니다.
  - 이벤트는 `pair`, `pair_failed`(사유 `unknown_secret`·`expired_secret`·`secret_reused`), `revoke`(사유 `user`·`pairing_secret_reused`), `approve`, `dormant`(사유 `inactive`·`restore`), `reissue`, `token_retired`입니다.
  - 토큰과 secret은 넣지 않습니다.
  - pair 요청에 `Tailscale-User-Login`이 있으면 `tailscale_user`로 남깁니다. 인증 근거로는 쓰지 않습니다. `one_line` 밖 문자는 U+FFFD로 바꾸고 256자로 자릅니다(2026-11-27, PR #46 리뷰). 버린 안: 거부는 serve가 넣는 헤더 때문에 pair를 막게 되고, 그대로 저장하면 지울 수 없는 로그에 무제한 값이 남습니다.
  - 근거: D3가 revoke 기록을 요구하고, #19가 주 소비자 #8보다 먼저 착륙합니다. #8은 이벤트를 더해 이어 씁니다.
- **`hub_url` 출처 (#19 결정 4):** `serve --public-url`(`DeviceSettings.public_url`)입니다. 없으면 "장치 추가"가 offer를 만들지 않고 설정 방법을 보여 줍니다. *(D46으로 대체됨: "휴대폰 연결" 화면이 `serve.json`에 저장하고 도는 Hub도 바로 씁니다. 값이 없으면 그 화면으로 보냅니다)*
  - CLI 경계(`serve`·`tailscale-check`)에서 `device/pairing_offer`의 `hub_url` 스키마로 검사하고, `:443`으로 끝나는 값은 거부합니다(2026-11-28, PR #49 리뷰). 스키마는 클라이언트를 위해 `:443`을 계속 받습니다.
  - 버린 안: 실행 중 `tailscale status` 탐지(외부 명령에 기대고 포트를 모름) *(D46에서도 Hub가 시작할 때는 묻지 않습니다. 사용자가 "휴대폰 연결"을 열거나 그 단추를 누를 때만 묻습니다)*, DB 저장 *(D44로 대체됨: data root의 `serve.json`에 저장하고 플래그가 그 실행만 덮어씀)*, `:443`을 조용히 떼어 냄(출처가 둘이 됨).
- **`tailscale-check`가 비교할 값** (2026-11-28, #19 PR4, 구현자 판단 — #19가 PR4에 맡김): admin `/api/status`가 `devices.public_url`과 `dormant_after_days`를 내보냅니다. `tailscale-check`는 `--public-url`을 주지 않으면 data root를 서빙하는 Hub에게 그 값을 묻고, MagicDNS 이름과 비교합니다.
  - Hub가 `--public-url` 없이 돌고 있으면 장치를 추가할 수 없다고 경고합니다. 도는 Hub가 없으면 비교하지 않고 그렇다고 출력합니다. 인자를 주면 인자가 이깁니다(serve 전에 확인할 때). *(D46으로 대체됨: 도는 Hub가 없으면 `serve.json`의 값과 비교합니다)*
  - 근거: 비교할 것은 장치가 실제로 받는 값입니다. 인자만 받으면 사용자가 같은 URL을 두 번 적어야 하고, 틀려도 알 수 없습니다. 노트북의 Tailscale 이름이 바뀐 뒤 QR이 옛 주소를 주는 것과, `--public-url` 없이 도는 Hub를 같은 명령 한 번으로 잡습니다.
  - 버린 안: 인자로만 비교(위 이유), Task Scheduler 작업 인자 읽기(Windows 전용이고, 작업 없이 띄운 serve는 못 봄).
  - 단점: `tailscale-check`가 Hub가 돌 때 data root의 admin 토큰을 읽습니다.
  - Hub에게 묻다가 Hub가 없다는 것 밖의 이유(admin 토큰을 읽을 수 없음, 응답 없음, 거절)로 실패하면 `warning:` 한 줄로 알리고 비교 없이 노출 검사를 계속합니다. exit 코드는 노출 검사가 정합니다(2026-11-28, PR #51 리뷰, 오케스트레이터 결정). 이 명령의 본업인 admin 포트 노출 검사가 부수 질의에 막히면 안 되기 때문입니다.
- **#4와의 경계 (#19 결정 5):** #4의 바깥 래퍼가 봉투를 소유하고, `security: []`가 아닌 모든 경로에서 `authenticate`를 부릅니다(fail-closed, 공개 경로는 `POST /v1/pair`뿐).
  - #19는 `devices.authenticate(core, bearer, *, now, redactor, dormant_after)`와 `sync_devices.DeviceSync`를 냅니다. `DeviceSync`는 요청마다 시계를 읽는 `authenticate`와 라우터(`POST /v1/pair`, `/v1/devices/me/token`, `/v1/devices/me/status`)를 갖습니다. 둘은 시계 하나와 프로세스당 `PairingLimiter` 하나를 함께 씁니다(PR #46·#49 리뷰).
  - 라우트는 `device_of(request)`로 DeviceId만 압니다.
  - 버린 안: #19의 별도 guard(봉투 소유자가 둘), 라우트마다 의존성(하나 빠뜨리면 fail-open), 모듈 수준 라우터(limiter가 모듈 전역).
- **재승인 (#19 결정 6):** 로컬 UI와 CLI의 승인은 dormant → active로 바꾸고 같은 device_id와 토큰을 유지하며, `last_seen_at = now`로 비활동 시계를 다시 시작합니다.
  - 승인 화면은 마지막 접속과 마지막 거부 시각을 보여 줍니다. revoked는 승인할 수 없고, 다시 pairing하면 새 device_id입니다.
  - 근거: cursor·Outbox와 D12 레이어 작성자가 device_id에 묶여 있고, 사용자 결정은 "복원 뒤 재승인"입니다.
  - 단점: 회수하지 못한 분실 장치를 승인하면 되살아납니다. 승인 화면, `devices` 출력, 복원 안내가 이를 경고하고 revoke를 가리킵니다.
- **그 밖의 규칙 (#19 결정 7, 리뷰 반영 포함):**
  - 저장:
    - `device_tokens(token_sha256, device_id, status current|pending, created_at)`. 장치마다 current 하나, pending 하나까지입니다.
    - `pairing_secrets(secret_sha256, created_at, expires_at, device_id?, used_at?)`. 쓴 secret을 남겨서 Hub를 재시작해도 재사용을 잡습니다. 열린 offer는 하나이고, 새 offer가 이전 것을 끝냅니다.
    - 토큰과 secret은 SHA-256 hex로만 저장하고 찾습니다. 그래서 저장값과 받은 글자를 비교하는 곳이 없습니다.
  - 판정표는 `authenticate` 한 곳에 있습니다. 읽기로 판정하고, 써야 할 때 쓰기 트랜잭션 안에서 다시 판정한 결과를 돌려줍니다(PR #46).
    - 헤더 없음, 형식 불량, 모르는 해시, 끝나거나 대체된 토큰 → `unauthorized`
    - revoked → `device_revoked`
    - dormant, 또는 `coalesce(last_seen_at, created_at)`이 기간보다 오래됨 → 그 자리에서 dormant로 바꾸고 `device_dormant`
    - pending 토큰의 첫 성공 → current로 올리고, 옛 토큰을 끝냄
  - `last_seen_at`과 `last_rejected_at`은 1시간 넘게 지났을 때만 씁니다(로컬 WSL 합성 측정 commit 4.0 ms).
  - dormant:
    - 기간은 기본 90일이고 `serve --dormant-after-days`로 바꿉니다. 1–36500일만 받습니다(PR #49: 그보다 크면 `now - dormant_after`가 넘쳐 모든 인증이 500).
    - 인증할 때 바로 바꾸고, host 정리 작업도 매 회차 일괄로 바꿉니다. 정리 작업에서는 purge 마무리와 다른 `try`라 한쪽 실패가 다른 쪽을 막지 않습니다.
    - dormant로 바꿀 때 업로드 세션은 지우지 않습니다. 같은 id로 승인되면 이어 올리고, 아니면 7일 만료가 치웁니다. `windows_hub`는 dormant 전환·revoke·승인 대상이 아닙니다.
  - pairing rate limit은 `POST /v1/pair`에만 겁니다(PR #46).
    - 키는 전역입니다. serve를 거친 출처가 모두 127.0.0.1이기 때문입니다.
    - 실패가 10분에 10회이면 secret을 판정하지 않고 401 + `Retry-After`입니다.
    - 횟수는 메모리에만 두고 단조 시계로 셉니다. 프로세스당 lock 하나 아래에서 검사·판정·실패 기록을 하므로, 동시에 온 시도도 하나씩 판정됩니다. 판정하지 않은 시도는 세지 않습니다.
    - 버린 안: bearer 실패도 세면 낡은 장치 하나가 모든 장치를 막습니다.
  - pair 경계: 본문은 4 KiB까지 읽습니다. secret보다 `device/pair_request` 스키마를 먼저 판정합니다(NFC만 어기면 400 `not_canonical`).
  - reissue는 `windows_hub`와 revoked 장치에 토큰을 내지 않습니다.
  - revoke:
    - 상태를 commit한 뒤 그 장치의 업로드 세션을 지웁니다. 이미 인증된 요청은 끝까지 갑니다.
    - 다시 pairing하면 새 device_id입니다. Outbox 재전송은 같은 mutation_id면 `duplicate`(`original: applied`)이고, 새 mutation_id·같은 capture면 `applied`입니다. 둘 다 새 Capture를 만들지 않습니다(PR #49).
  - 응답을 잃은 뒤 다시 보낸 pair도 재사용으로 판정되므로, 클라이언트는 pair를 자동으로 재시도하지 않습니다(MULTI-DEVICE §4).
  - redaction:
    - 발급한 secret과 토큰은 등록합니다. 받은 Bearer는 인증에 성공한 뒤에만 등록합니다.
    - secret은 URL에 두지 않습니다. pairing offer는 POST 응답 본문에만 있고, admin 페이지는 `Cache-Control: no-store`입니다.
  - 관리 표면:
    - `device_admin.py`의 라우터를 admin `create_app`이 늘 포함하고, 페이지 틀은 `admin_page.page`입니다.
    - admin API는 `GET /api/devices`와 `POST /api/devices/{id}/revoke|approve`입니다. 응답은 `{id, state, changed}`이고, 모르는 id는 404, Hub 자신이나 revoked의 승인은 409입니다.
    - CLI `devices | revoke <id> | approve <id>`는 Hub가 돌면 admin API를 거치고, 아니면 lock을 잡고 직접 합니다. 장치는 전체 id로만 지정합니다. `approve`는 승인 전 플랫폼·이름·마지막 접속·마지막 거부를 출력합니다(결정 6, PR #51 리뷰).
    - 복원 안내는 dormant로 만든 장치의 id와, 복원한 root를 `--root`로 넣은 승인·revoke 명령을 출력합니다. `--root` 없이 출력하면 그대로 실행했을 때 기본 data root(흔히 원래 Hub)의 장치가 바뀝니다(PR #51 리뷰). 장치가 없으면 안내를 생략합니다.
    - admin 페이지는 `Referrer-Policy: same-origin`입니다(2026-11-28, PR #51 리뷰, 오케스트레이터 결정). `no-referrer`이면 브라우저가 같은 origin의 폼 POST에도 `Origin: null`을 보내(Fetch "append a request Origin header") Origin 검사가 로컬 UI의 모든 폼을 403으로 막습니다. #2 PR5부터 있던 결함입니다. 버린 안: `Origin: null` 허용은 sandbox iframe·`data:` 같은 다른 출처도 `null`을 보내므로 CSRF 구멍이 됩니다.
  - 화면:
    - `device_name`·`app_version`을 escape합니다.
    - 목록은 이름 옆에 장치 id 앞 8자와 pairing 시각을 보여 줍니다(PR #45). `one_line`이 ZWJ 같은 보이지 않는 문자를 막지 않아서, 같아 보이는 이름을 이것으로 가립니다. 버린 안: 패턴 확장(정상 이모지 이름이 깨짐).
    - QR은 서버가 그린 인라인 SVG입니다. 순수 Python 패키지 segno를 쓰고, 속성만 쓰므로 CSP가 막는 script나 inline style이 없습니다.
  - 설정은 `HostConfig.devices: DeviceSettings(public_url, dormant_after)`로 admin과 sync 앱에 갑니다. Task Scheduler 작업 인자에도 두 플래그가 들어갑니다. *(D44로 대체됨: `serve.json`)*

**결과:**
- 계약은 `schemas/device/pairing_offer.json`·`pair_request.json`과 `openapi/sync.yaml`의 `reissueToken` 설명에 있고, 하네스 규칙은 `HARNESS.md`에 있습니다.
- 코드는 `services/agent/src/campuslife_hub/`의 `devices.py`(판정·저장), `audit.py`, `migrations/0008_device_tokens.sql`, `sync_devices.py`(sync 리스너), `device_admin.py`(admin 리스너)에 있습니다.
- 운영 방법은 `services/agent/README.md`의 "장치", 클라이언트 규칙은 MULTI-DEVICE-ARCHITECTURE §4, 보안 요약은 PRIVACY-SECURITY의 Multi-device Security가 적습니다.
- D22의 "#19가 붙기 전의 serve" 문장과 `tailscale-check`(#4 결정 9)의 비교 대상은 이 항목을 따릅니다.
- 범위 밖: 클라이언트 등록 화면과 저장(#3·#16), 실기기 확인(#39·#14), 복원 뒤 클라이언트 재동기화(#18), 재pairing 뒤 annotation layer 이어받기(#17).

## D24. 충돌 기록과 복원 뒤 재동기화 (#18, 2026-11-28)

**문제:** #18을 시작하며 D3·D18이 구현(#2·#4·#19)과 맞지 않는 곳이 드러났습니다. 괄호 안 E 번호는 #18 계약서의 실험입니다.
- D18의 ConflictRecord는 필드당 한 행과 `mine_value_blob`이고, 텍스트 본문과 지워진 엔터티의 patch만 기록했습니다. 제목과 본문을 함께 고친 patch가 지면 진 제목 값은 어디에도 남지 않았습니다(E1). 같은 patch를 91일 뒤 다시 보내면 기록이 하나 더 생겼습니다(E2).
- D21의 날짜 묶음(`all_day`·`starts_at`·`due_at`)은 한 단위로 판정됩니다. 그래서 필드별 기록에서 `starts_at`만 "내 값 채택"하면 해소가 `rejected{schema}`가 됩니다(E4).
- D3은 클라이언트가 응답의 epoch이 바뀐 것을 보고 재동기화한다고 했습니다. 그런데 #19 뒤로는 복원 뒤 첫 응답이 `401 device_dormant`이고, 백업 뒤 pairing한 장치는 재pairing해 새 장치가 됩니다. 클라이언트 규칙이 하나만 빠져도 옛 cursor로 받은 pull은 0행과 같은 `next_since`를 돌려받아 이후 변경을 조용히 놓쳤고, 옛 상태를 기준으로 한 push는 복원된 Hub에서 그대로 판정되었습니다(E6).
- 복원은 `applied_mutations`도 백업 시점으로 되돌립니다. 백업 뒤 ACK된 편집은 복원된 Hub에 없고, 같은 mutation_id로 다시 보내면 적용됩니다(E6).
- device/status의 `open_conflict_count`는 Hub가 소유한 상태를 클라이언트에게 세라고 하는 이름이었습니다.

**검토한 안:** 결정마다 아래 "버린 안"에 적습니다. 근거와 실험 재현은 #18 본문의 계약서에 있습니다.

**결정** (오케스트레이터 결정, 2026-11-28, 사용자가 결정을 위임). 앞 항목에서 이 결정과 어긋나는 문장에는 `D24로 대체됨`을 달았습니다.
- **ConflictRecord 모양 (#18 결정 1):** Mutation 하나에 기록 하나이고 `id = mutation_id`입니다. 제출한 change를 patch의 set 모양 그대로 `set:{key: change}`에 담습니다(계약 `conflict_record/conflict_record`).
  - 기록하는 것: `conflict` 결과의 `conflicted_fields` 전부(스칼라와 날짜 묶음 포함), patch가 `rejected{deleted}`일 때 그 키 전부.
  - 기록하지 않는 것: 값이 없는 상태 손실(`STATE_LOST`), 없는 Item의 restore(D21, 남길 값이 없음), `suggestion.accept`의 `rejected{deleted}`(의도는 Suggestion이 가짐).
  - 근거: 날짜 묶음이 한 기록에 남아 해소가 거부되지 않고(E4), 기본 키가 E2의 중복을 막습니다. 새 Blob 참조가 없어 Blob 정리·백업·purge(`BLOB_REFERENCES`의 세 소비자)를 건드리지 않습니다. Item 본문도 이미 피드에 inline입니다.
  - 버린 안: D18 원안(필드당 행 + Blob), inline과 Blob 혼합, uuid5로 유도한 id.
  - 단점: 피드 행 하나가 최대 8 MiB(D22)입니다. 한 Mutation이 기록 둘을 낼 op가 생기면 그 op가 기록 종류를 additive로 더합니다.
- **수명 (#18 결정 2):** 열린 기록은 `set`을 가집니다. 해소하면 `set`을 지우고 `resolved:{at, mutation_id}`를 씁니다. 스키마는 둘 중 정확히 하나를 요구하고, 클라이언트는 `set`이 있을 때만 열린 기록으로 봅니다.
  - 닫힌 `state` enum을 두지 않습니다. 기록을 닫는 새 방식은 `resolved` 안의 멤버(예: `resolved.how`)로 더하므로, 첫 배포 뒤에도 옛 클라이언트가 열림과 해소를 가립니다(D20). `set`도 `resolved`도 없는 제3의 상태는 허용하지 않습니다(옛 클라이언트가 열림·해소를 가를 수 없음).
  - 해소된 작은 행은 무기한 남아 중복을 막습니다. 90일 넘은 재전송은 CAS가 다시 `conflict`로 판정하되, `conflict_record_ids`에 기존 id를 싣고 기록을 다시 열지 않습니다.
  - 휴지통 만료는 열린 기록이 있는 Item을 건너뜁니다. 즉시 purge는 사용자의 명시적 파괴이므로 그 엔터티의 기록을 같은 트랜잭션에서 tombstone으로 만듭니다. 복구 없이 사라진 대상(Tag 등)의 열린 기록은 `set` 없는 `conflict.resolve`로 닫습니다.
  - purge한 엔터티에 purge 뒤 도착한 patch는 다른 Mutation이어도 `rejected{deleted}`이고 기록을 쓰지 않습니다(`conflict_record_ids` 없음). Hub는 `purge_journal`의 대상 목록으로 그 엔터티가 purge됐음을 압니다. 한 번도 없던 엔터티(Hub가 모르는 Tag 등)에 온 patch는 지금처럼 기록합니다. 근거: 기록에 남기면 지운 글이 다시 purge할 수 없는 채로 되살아나 피드로 퍼집니다. 잃는 것은 purge한 대상에 대한 오프라인 편집이고, 클라이언트는 `rejected{deleted}`로 압니다. 버린 안: 기록을 남기고 `set` 없는 `conflict.resolve`로만 닫기(그사이 피드로 퍼짐). (오케스트레이터 결정, 2026-11-28, PR #71 리뷰)
  - 버린 안: 값 영구 보존(진 본문이 모든 캐시와 백업에 남음), 해소할 때 tombstone(91일 재전송이 되살림), 닫힌 `state` enum.
- **해소 (#18 결정 3):** 전용 원자 op `conflict.resolve {mutation_id, op, conflict_record_id, entity, set?}`이고 한 트랜잭션입니다.
  1. 기록이 없거나 tombstone이면 `rejected{deleted}`이고 쓰지 않습니다.
  2. `set`이 있으면 patch와 같은 CAS를 합니다. 키를 기록의 키로 제한하지 않습니다(E4의 `all_day`). schema·owner·not_canonical을 어기거나 대상이 soft-delete됐거나 없으면 rejected이고, 기록은 열린 채로 두며 새 기록도 만들지 않습니다.
  3. 진 키는 새 기록(id = 이 mutation_id)이 되고 결과는 `conflict` + `conflict_record_ids`입니다.
  4. 원 기록을 해소로 바꿉니다. 이미 해소됐으면 그대로 둡니다(멱등).
  5. audit `conflict_resolved`(참조만)를 남깁니다.
  - `entity`를 싣는 이유: set 규칙이 형제 `entity`를 읽습니다.
  - 두 기기가 함께 해소하면 먼저 온 쪽이 해소합니다. 나중 쪽의 `set`은 지금 값에 대한 일반 CAS라서 같은 값이면 `applied`(수렴), 다르면 새 기록입니다. `set` 없는 "유지"는 아무것도 하지 않습니다. 잃는 값이 없습니다.
  - soft-delete된 대상은 UI가 `[restore, conflict.resolve]`를 한 배치로 보냅니다. 암묵 복원은 없습니다.
  - 버린 안: patch와 상태만 바꾸는 resolve. 원자적이지 않아 patch `rejected{schema}` + resolve `applied`면 값을 잃습니다.
- **기준 epoch 요청 헤더 (#18 결정 4):** `GET /v1/changes`와 `POST /v1/mutations`는 요청 헤더 `CampusLife-Epoch`를 꼭 싣습니다. 값은 클라이언트의 캐시·cursor·보관 Mutation이 속한 epoch(기준 epoch)입니다. Hub의 epoch과 다르면 sync 봉투가 인증·계약 버전 판정 뒤, **본문을 읽기 전에** 409 `epoch_changed`로 답하고 아무것도 적용하지 않습니다(오류 `code`는 열린 값이라 additive).
  - 기준 epoch은 처음 `GET /v1/hub`에서 정하고 409를 처리할 때만 바꿉니다. pairing·재pairing·401은 건드리지 않습니다. 응답의 epoch 헤더는 진단용이고 클라이언트가 비교하지 않습니다.
  - 409 본문은 `details.epoch`에 Hub의 epoch을 싣고, 클라이언트는 그 값을 새 기준 epoch으로 씁니다(구현자 결정, #18 PR1). 근거: 거절과 새 값이 한 응답에 있어, 진단용인 응답 헤더나 따로 묻는 `GET /v1/hub`에 기대지 않습니다.
  - 헤더가 없거나 두 번 오거나 형식이 틀리면 400 `invalid_request`입니다. 다른 operation은 이 헤더를 읽지 않습니다.
  - push도 막는 이유: pull만 막으면 복원·재승인 뒤 먼저 간 push가 옛 상태 기준으로 `rejected`를 **기록**하고, 그 재전송은 `duplicate`에 막힙니다.
  - 근거: 트리거가 인증된 요청의 409 하나라서 401 dormant와 재pairing의 예외 규칙이 필요 없고, Hub 시험만으로 검증합니다. E6의 원인은 cursor의 뜻이 따로 보관되는 epoch에 달린 결합이었고, 요청 헤더 하나로 그 결합을 없앱니다.
  - 버린 안: 응답 헤더 비교(규칙 하나만 빠져도 E6), `changes_query`의 epoch(push 순서가 뒤집힘), 불투명 cursor(`next_since` 타입을 깨고 push는 따로), `since > change_seq` 거부(복원 Hub의 seq가 다시 자라면 놓침).
  - 단점: 필수 헤더는 닫힌 입력이라 #3 첫 릴리스 전에 착륙해야 합니다(D20).
- **백업 뒤 ACK된 편집 (#18 결정 5):** 클라이언트는 보낸 Mutation을 보관하고, 409 `epoch_changed`를 받으면 모두 처음 순서대로 다시 보냅니다. 어디까지가 백업에 있었는지는 복원된 Hub의 `applied_mutations`가 판정합니다. 백업에 있던 것은 `duplicate`, 잃은 것만 다시 CAS입니다.
  - 보관 기간: create·patch·delete·restore·accept·dismiss·resolve는 ACK 뒤 60일입니다(계약 상수 `SENT_RETENTION_DAYS`). *(#18 PR7 리뷰로 대체됨: 처음 보낸 시각부터 60일입니다. Hub가 Mutation을 적용한 시각은 처음 보낸 시각보다 늦을 수 없으므로, Hub가 결과를 잊는 때(적용 + 90일)는 늘 장치가 잊는 때(처음 보냄 + 60일)보다 뒤입니다.)* *(#3 PR #114 리뷰로 대체됨: Hub가 그 Mutation에 대해 정한 답을 받은 시각부터 60일이고, `duplicate`는 시작점을 옮기지 않습니다. 근거는 아래 "클라이언트 규칙 문서(#18 PR7)"의 #3 PR #114 리뷰 항목입니다.)* Hub 결과 보관 90일(`RESULT_RETENTION`)보다 짧아 "보관 중이면 Hub 결과도 남아 있음"이 성립하고, 30일은 시계와 정리 주기의 여유입니다. `capture.commit`은 원본을 보관하는 동안 보관합니다(commit은 이전 create와 비교하므로 나이와 무관하게 안전). *(D51로 보충: 주인인 휴대폰은 보내지 않고, 결과를 답한 뒤로 휴대폰이 켜져 있던 시간으로 60일을 셉니다. 시계는 보지 않습니다)*
  - 409 처리는 로컬 트랜잭션 하나입니다: 캐시를 비우고, cursor = 0, 기준 epoch을 갱신하고, 보관한 Mutation을 미전송 Mutation 앞에 처음 순서대로 둡니다. 몇 번 되풀이해도 같은 끝 상태입니다.
  - D3의 "Hub에 없는 Capture를 다시 올림"은 이 경로가 대신합니다(재전송 → `retry{missing_blobs}` → 업로드 → `applied`). 백업 뒤 생긴 ConflictRecord도 같은 id로 되살아납니다.
  - 사전 조건: `suggestion.accept`가 만드는 Item id를 accept의 mutation_id에서 결정적으로 유도합니다(#18 PR3). 60일보다 오래된 세대로 복원하면 CLI가 "그 뒤 편집은 클라이언트가 되돌려 줄 수 없음"을 경고합니다(#18 PR4, 로컬 UI에는 복원 기능이 없음). 원본이 정리된 commit(D14)이 `retry{missing_blobs}`를 계속 받으면 클라이언트는 그 commit을 rejected 목록으로 옮기고 다음으로 갑니다(#18 PR5의 모의 장치, PR7의 MULTI-DEVICE §3.3). *(D25로 보충, #218: 원본 일부만 정리된 commit은 남은 원본으로 다시 보냅니다)*
  - **잃는 것:** Windows 로컬 UI(`windows_hub`)에서 백업 뒤에 한 편집(Outbox가 없음. Captures의 클라우드 전송 허용·막기로 바꾼 파일과 링크 Capture의 `cloud_policy`도 이것입니다, D38), 백업 뒤 생긴 Suggestion의 수락(다시 만든 Suggestion은 id가 달라 rejected 목록으로 감), 60일을 넘긴 편집.
  - 버린 안: 손실 수용(복원 한 번에 진 값의 유일한 사본인 ConflictRecord까지 잃음), `backed_up_through`(결과에 rev가 없어 대응할 수 없고 얻는 것은 저장 공간뿐), 90일 전부 보관(결과를 잊는 경계와 겹쳐 delete가 다시 적용될 위험).
- **장치 상태의 수 (#18 결정 6):** device/status `open_conflict_count`를 `rejected_mutation_count`(클라이언트 rejected 목록의 수)로 바꿉니다. 열린 기록 수는 Hub가 셉니다(Hub 소유 상태, D1). 닫힌 입력이라 #3 첫 릴리스 전에 바꿉니다.
- **동기화 엔터티 (#18 결정 7):** ConflictRecord는 Hub가 모든 멤버를 쓰는 동기화 엔터티이고 피드에 `entity: conflict_record`로 옵니다(`changes_page.entity`는 열린 값). 계약 열림 시험의 OPEN 목록에 있습니다. 첫 배포 전이므로 필수 헤더를 더해도 `CONTRACT_VERSION`은 올리지 않습니다.
- #17의 `conflict_of`는 ConflictRecord와 다른 기제입니다. 필기 레이어는 작성자가 하나이고, `rev`가 맞지 않은 제출본은 `conflict_of`가 붙은 형제 레이어로 남습니다(D12). ConflictRecord는 patch의 키 단위 CAS에서 진 값을 담습니다.

**결과:**
- 계약은 `schemas/conflict_record/conflict_record.json`, `sync/changes_page`의 conflict_record 행, `sync/request_headers`의 `CampusLife-Epoch`, `common/error`의 `epoch_changed`, `device/status`의 `rejected_mutation_count`, `campuslife_contracts.SENT_RETENTION_DAYS`이고, 하네스 규칙은 `HARNESS.md`의 "ConflictRecord"와 "HTTP 표면"에 있습니다. Hub는 `sync_envelope.py`가 기준 epoch을 판정합니다.
- D3의 epoch 감지 문장, D18의 ConflictRecord·해소 문장, D20 E12의 409 문장, DOMAIN-MODEL의 ConflictRecord 행은 이 항목을 따릅니다.
- 기록(#18 PR2): Hub의 `conflict_records.py`가 patch의 진 키와 지워진 대상에 온 patch의 키를 Mutation의 기록에 남기고(`user_data.py`), 즉시 purge가 그 엔터티의 기록을 tombstone으로 만듭니다(`purge.py`). purge된 대상에 온 patch는 `purge.purged_at`으로 가려 기록하지 않습니다. `0011_conflict_records.sql`이 `conflict_stash`를 옮깁니다. 열린 기록 수는 admin `/api/status`의 `conflicts.open`과 장치 화면에 나옵니다. `strictest_submitted_cloud_policy`는 #8의 ProviderGateway가 유효 정책을 계산할 때 읽습니다(결정 11).
  - 이주한 기록의 키 순서는 canonical이 아닐 수 있습니다. SQL 이주(D21 E3)가 JSON 키를 정렬하지 못하기 때문이고, 값은 같으며 다음 쓰기가 canonical로 다시 씁니다.
- 해소(#18 PR3): 계약은 `mutation/mutation`의 `conflict.resolve`입니다. set 규칙과 대상은 patch와 같고, 계약 시험이 둘이 같은지 봅니다. Kotlin 모델은 `ResolveConflict`이고, Outbox는 해소를 그 ConflictRecord 행에 둡니다.
  - Hub는 `user_data.resolve`가 결정 3의 순서로 판정하고 `conflict_records.resolve`가 기록을 해소합니다. audit `conflict_resolved`의 subject는 해소한 장치이고, details는 `conflict_record_id`·`entity_ref`·`mutation_id`뿐입니다.
  - `suggestion.accept`가 만드는 Item id는 accept의 mutation_id에서 유도한 UUIDv4입니다(결정 5a, `suggestions.py`). 공식은 `sha256("suggestion.accept item " + mutation_id)`의 앞 16바이트에 v4·variant 비트를 찍은 것입니다. 공식을 바꾸면 복원 뒤 재전송한 수락이 다른 id를 만들므로 고정값 시험이 이것을 붙듭니다.
  - 구현자 결정 (2026-11-28):
    - `entity`가 기록의 엔터티와 다르면 `rejected{schema}`입니다. set을 다른 엔터티의 열로 판정하게 되므로 잘못된 Mutation입니다.
    - 거부 순서: 기록이 없거나 tombstone이면 `deleted`, 다음이 entity 불일치 `schema`입니다. set이 있으면 그 뒤는 클라이언트 patch와 같은 순서(`not_canonical`, 살아 있지 않은 대상의 `deleted`, CAS의 `schema`)입니다.
    - set 없는 해소는 대상을 보지 않습니다. 대상이 휴지통에 있거나 없어도 기록만 닫습니다(결정 2의 "복구 없이 사라진 대상").
    - audit은 이 해소가 열린 기록을 닫을 때만 남깁니다. 이미 해소된 기록에 온 해소와 거부된 해소는 남기지 않습니다.
    - 살아 있지 않은 대상에 온 set은 기록을 남기지 않습니다. 그래서 purge한 대상도 `purge.purged_at`을 따로 보지 않고 같은 결과가 됩니다.
- 휴지통 만료(#18 PR4): `trash.py`가 1시간마다 정리에서 따로 돕니다(`serve --trash-days`, 기본 30, 1–3650). Item 하나를 트랜잭션 하나로 처리하고, 그 안에서 Item이 아직 기간 전부터 휴지통에 있는지 다시 봅니다. 그래서 중간에 멈추거나 그사이 restore가 와도 다음 회차가 같은 끝 상태로 갑니다. audit `trash_expired`의 subject는 `item:<id>`이고, details는 함께 간 `relation_ids`·`conflict_record_ids`와 카드의 `recall_ids`(D41)뿐입니다. *(D51로 보충: 휴대폰에서는 앱이 시작할 때와 하루 한 번 돌고, 시계로 30일이 지난 것에 더해 지운 뒤로 휴대폰이 30일 켜져 있었어야 갑니다)*
  - 구현자 결정 (2026-12-01):
    - **만료로 간 기록과 재전송:** `conflict_records.keep`에 tombstone 확인을 되살립니다. 기록이 Item과 함께 tombstone이 된 Mutation을 90일 뒤 다시 보내면 `rejected{deleted}`이고 `conflict_record_ids`가 없으며 기록은 tombstone으로 남습니다. 해소된 기록만 만료로 가므로 잃는 값이 없습니다. 만료된 Item에 온 다른 Mutation의 patch는 한 번도 없던 엔터티처럼 새 열린 기록이 되고, `set` 없는 `conflict.resolve`로 닫습니다(결정 2). 근거: 만료는 purge와 달리 사용자가 글을 파괴하라고 한 것이 아니므로, 오프라인 편집을 버리지 않습니다. 버린 안: 만료를 `purge_journal`처럼 판정 출처에 남기기(오프라인 편집을 버리고, 훅·마무리 수명을 가진 저널에 다른 사건을 섞음).
    - **오래 열려 있을 수 있는 기록:** 이주된 E3 stash(`suggestion.accept`의 `rejected{deleted}`로 생긴 행)와 휴지통의 Item에 온 91일 뒤 재전송(처음에 applied였던 값)은 열린 기록이 되어 만료를 막습니다. 만료는 이것도 다른 열린 기록과 같이 다룹니다. 사용자가 해소할 때까지 Item은 휴지통에 남고, 열린 수는 admin `/api/status`·장치 화면과 #18 PR6의 `/conflicts`에 보입니다. 근거: Hub는 안 읽은 기록과 낡은 기록을 가를 수 없습니다. 버린 안: 모든 `to`가 Item의 지금 값과 같은 기록을 자동으로 닫기(사용자가 본 적 없는 기록을 Hub가 닫음), 이주된 기록만 건너뛰기(이주 뒤에는 E3와 다른 기록을 가를 수 없음).
    - **복원된 Hub의 휴지통(PR4 리뷰, 오케스트레이터 결정 2026-12-01):** 복원된 Hub는 옛 `deleted_at`을 그대로 가지므로, 첫 정리가 백업 뒤 장치가 되살린(ACK) Item을 재전송보다 먼저 지울 수 있었습니다(결정 5를 깸). 그래서 migration `0013`이 `hub_state.restored_at`(instant, 복원되지 않은 Hub는 NULL)을 더하고, 복원이 epoch을 바꾸는 같은 문장에서 씁니다(DB를 놓기 전이라 crash에도 남음). 옛 스키마의 세대는 그 전에 이주합니다. `restored_at`이 있으면 `deleted_at ≤ restored_at`인 Item은 `max(deleted_at + trash_after, restored_at + RESEND_WINDOW)`가 지나야 만료됩니다. 만료 여부는 Item마다의 트랜잭션 안에서 `trash._Due` 하나가 판정하고, 앞의 읽기는 `deleted_at`만 보는 후보 목록입니다. 버린 안: audit `dormant{restore}`의 시각 읽기(장치가 없거나 dormant뿐이던 세대, 백업 뒤 pairing한 장치, `_after_restore` 전 crash에서 빠짐), 복원 audit 사건을 늘 남기기(crash 창, 감사 로그를 상태로 읽음), 복원 뒤 60일 동안 만료를 통째로 멈추기(복원 뒤 지운 Item까지 막음).
    - **복원 경고(결정 5b):** 60일(`SENT_RETENTION_DAYS`)보다 오래된 세대로 복원하면 `backup.restore`가 `Restored.beyond_resend`를 참으로 내고 CLI가 경고합니다. 로컬 UI에는 복원 기능이 없어 경고할 곳이 없습니다. 복원은 도는 Hub가 없는 빈 data root를 채우기 때문입니다.
- 모의 장치(#18 PR5): `services/agent/tests/sim_device.py`의 `SimDevice`가 ASGI로 sync 앱에 붙는 클라이언트입니다. 캐시와 (cursor, 기준 epoch), FIFO Outbox, 보낸 Mutation 보관(처음 보낸 시각부터 60일 *(#3 PR #114 리뷰로 대체됨: Hub가 정한 답을 받은 시각부터, `duplicate`는 시작점을 옮기지 않음)* — PR7 리뷰 뒤, 처음에는 ACK 뒤 — `capture.commit`은 원본이 있는 동안), Capture 원본, rejected 목록을 갖고, 결정 4·5·6의 클라이언트 규칙(기준 epoch 헤더, 409 처리 tx, 보관분 재전송, `rejected_mutation_count`)을 따릅니다. `tests/test_sim_devices.py`가 시나리오와 고정 seed 실행으로 "잃지 않음" 불변식을 봅니다.
  - seed 수: 복원 없는 실행과 복원 있는 실행에 각각 40개(0–39)입니다. 장치가 만드는 id도 seed의 rng에서 나오므로 같은 seed는 같은 실행을 냅니다(시험 하나가 같은 seed 두 번의 Mutation 목록을 비교하고, 로컬에서 두 프로세스로 돌린 seed 80개가 모두 같았습니다). 출처는 로컬 합성 실행(Linux, seed 0–299를 두 실행에 각각 1회)이고, 실패는 없었습니다. 첫 응답의 결과 종류는 seed 14까지 모두 나왔고, 재전송의 `duplicate` 가운데 기록을 남긴 `rejected` patch의 것이 seed 37에서 처음 나와 40개로 정했습니다. set이 진 해소는 300개 안에 나오지 않아 각본 시험이 봅니다. 축소(shrinking)는 없으므로 실패하면 seed를 메시지에 싣습니다.
  - 클라이언트 규칙(PR5 리뷰, 오케스트레이터 결정 2026-12-01): `duplicate`로 답받은 재전송은 보관 시각(처음 ACK)을 바꾸지 않습니다. 그래야 "보관 중 ⇒ Hub 결과도 남음"이 처음 ACK부터 셉니다. *(PR7 리뷰로 대체됨: 보관은 처음 보낸 시각부터 셉니다. 응답을 잃고 나중에 `duplicate`를 받은 Mutation은 처음 ACK 시각을 모르기 때문입니다)* *(#3 PR #114 리뷰로 대체됨: 보관은 Hub가 정한 답을 받은 시각부터 셉니다. 409 뒤 `duplicate`가 시작점을 바꾸지 않는 것은 그대로입니다.)* `pair()`는 기준 epoch이 없을 때만 정합니다(결정 4: 재pairing은 기준 epoch을 건드리지 않음). 같은 commit이 연속 3번 `retry`를 받으면 5c처럼 rejected 목록으로 옮깁니다.
  - 구현자 결정 (2026-12-01): **기록이 있는 rejected는 보관합니다.** 결과가 `rejected`여도 `conflict_record_ids`가 있으면(지워진 Item에 온 patch) 클라이언트는 그 Mutation을 rejected 목록이 아니라 보낸 Mutation으로 보관합니다. 불변식이 각 키를 "한 곳"에만 두므로 기록이 있는 키는 rejected 목록에 들어가지 않고, 백업 뒤 생긴 그 기록은 재전송으로만 되살아나기 때문입니다. #18 PR7이 이 예외를 MULTI-DEVICE §3.3과 `mutation/result`의 `rejected` 설명에 적었습니다.
- Windows `/conflicts`(#18 PR6, 결정 10): `conflicts_admin.py`가 로컬 UI에 열린 기록 목록(최근에 바뀐 것부터 200개)과 기록 화면을 둡니다. nav는 열린 수를 `Conflicts (N)`으로 보입니다. 세션 요청마다 `conflict_records.open_count`를 읽어 `admin_page.OPEN_CONFLICTS`에 둡니다.
  - 기록 화면은 키마다 Hub의 지금 값과 기록의 `to`를 나란히 보입니다. BOUND 묶음(`all_day`·`starts_at`·`due_at`)은 선택 하나입니다(E4). 고를 수 있는 것은 "Hub 값 유지"와 "제출값 채택"이고, x-text 열(`Item.body`)만 "새로 쓰기"를 더합니다. 새로 쓴 글은 CRLF→LF·NFC입니다(E5).
  - 해소는 `conflict.resolve` 하나를 Hub 자신의 장치로 `mutations.apply`에 보냅니다. `set`은 채택한 키뿐이고, 모두 유지하면 `set` 없이 기록만 닫습니다. 각 `from`/`from_hash`는 화면을 그릴 때의 값이고, mutation_id도 그때 정합니다. 그래서 그사이 바뀐 값은 새 기록으로 남고(결정 3), 같은 폼을 두 번 보내면 두 번째는 `duplicate`입니다.
  - 구현자 결정 (2026-12-01, PR6 리뷰 반영): 휴지통의 Item에 값을 채택하면 `[restore, conflict.resolve]`를 한 배치로 보냅니다. applier는 배치의 Mutation을 하나씩 쓰므로 원자적이지 않습니다. 그래서 restore를 보내기 전에 채택할 값을 넣은 Item을 applier의 `could_be_created`로 미리 검사하고, 통과하지 못하면 아무것도 쓰지 않습니다. 휴지통의 Item에는 patch가 거부되므로 모든 키가 CAS를 이기고, 이 검사는 applier의 판정과 같습니다. 그래도 restore 뒤 해소가 거부되면(그사이 다른 변경) 결과 화면이 "휴지통에서 되돌렸지만 값은 쓰지 못함"을 말합니다. restore는 제출할 때 Item이 아직 휴지통에 있을 때만 보냅니다. 모두 유지하면 restore 없이 기록만 닫고 Item은 휴지통에 남습니다. `set` 없는 해소는 대상을 보지 않으므로(PR3) 되살릴 까닭이 없고, 묻지 않고 되살리지 않습니다. 대상이 없으면(tombstone, 한 번도 없던 Tag) 화면은 닫기만 줍니다.
- 클라이언트 규칙 문서(#18 PR7): 결정 4–6과 PR5에서 정한 클라이언트 규칙을 MULTI-DEVICE에 적습니다. §3.2는 기준 epoch 헤더와 409 처리 트랜잭션, §3.3은 ConflictRecord와 `conflict.resolve`, 보관(처음 보낸 시각부터 60일 *(#3 PR #114 리뷰로 대체됨: Hub가 정한 답을 받은 시각부터, `duplicate`는 시작점을 옮기지 않음)*, `capture.commit`은 원본이 있는 동안)과 rejected 목록(기록이 있는 `rejected`는 보관, 원본이 없거나 연속 `retry`인 commit은 목록으로), §4는 재pairing이 기준 epoch을 바꾸지 않음, §8은 `rejected_mutation_count`가 세는 것입니다. 409 때 rejected 목록은 자동으로 다시 보내지 않습니다(§3.2). *(#253으로 좁힘, 아래 항목)*
  - 리뷰(오케스트레이터 결정 2026-12-01): **보관 60일은 처음 보낸 시각부터 셉니다.** *(#3 PR #114 리뷰로 대체됨, 아래 항목)* Hub가 Mutation을 적용한 시각은 처음 보낸 시각보다 늦을 수 없으므로, Hub가 결과를 잊는 때(적용 + 90일)는 늘 장치가 잊는 때(처음 보냄 + 60일)보다 뒤입니다. 응답을 잃고 40일 뒤 재전송이 `duplicate`를 받은 Mutation은 처음 ACK 시각을 모르므로 ACK를 시작점으로 둘 수 없습니다. 버린 안: "ACK를 모르면 처음 보낸 시각" 예외(규칙이 두 갈래). 모의 장치도 이 규칙을 따릅니다. **rejected 목록은 409 때 자동으로 다시 보내지 않습니다.** *(#253으로 좁힘: 대상이 없어 거부된 것은 대상이 돌아오면 다시 보냄, 아래 항목)* Hub가 한 번 거부한 편집을 사용자 모르게 복원된 Hub에 적용하지 않기 위해서입니다. 버린 안: 409 때 함께 다시 보내기(각 키가 한 곳에만 있다는 불변식이 흐려지고, 거부를 본 사용자에게 예상 밖의 쓰기). 계약은 `mutation/result`·`device/status`의 설명과 HARNESS의 보관 문장만 맞추고 모양은 그대로입니다. 복원으로 되살릴 수 없는 것은 `services/agent/README.md`의 "복원"에 있습니다.
  - 리뷰(#3 PR #114, 오케스트레이터 결정 2026-12-01): **보관 60일은 Hub가 그 Mutation에 대해 정한 답(`applied`·`conflict`·`rejected`)을 받은 시각부터 셉니다. `duplicate`는 앞선 답이 없을 때만 시작점이 됩니다.** 시작점은 두 경계 안에 있어야 합니다.
    - 위 경계: Hub는 적용한 때부터 90일 결과를 기억하므로, "장치가 보관 중이면 Hub도 결과를 기억함"이 서려면 시작점 + 60일 ≤ 적용 + 90일, 곧 시작점 ≤ 적용 + 30일입니다.
    - 아래 경계: 60일보다 젊은 백업으로 복원해도 잃지 않으려면(결정 5b) 장치가 적용 뒤 60일 동안 갖고 있어야 하므로 시작점 ≥ 적용입니다.
    - 처음 보낸 시각은 아래 경계를 깹니다. 노트북 Hub가 잠든 동안 닿지 못한 첫 시도에도 찍히므로, Hub가 d일 늦게 적용하면 장치는 적용 뒤 60−d일만 보관하고, 55일 된 백업으로 복원하면 `beyond_resend` 경고 없이 편집을 잃습니다. 노트북이 열흘 잠들어 있는 것은 흔합니다.
    - 답은 적용 뒤에 오므로 아래 경계를 지킵니다. 답이 적용보다 30일 넘게 늦는 것은 그 30일 동안 모든 응답을 잃은 경우뿐이고, 이것은 받아들입니다.
    - `retry`·`not_attempted`는 찍지 않습니다. 409 뒤 `duplicate`는 시작점을 바꾸지 않습니다.
    - 재리뷰(오케스트레이터 결정 2026-12-01): 처음에는 첫 답에 한 번만 찍었습니다. 그런데 복원된 Hub가 잃은 Mutation은 409 뒤 다시 받아 새로 적용하고 `duplicate`가 아닌 답을 냅니다. 그때 옛 시작점이 남으면 적용 + 60일 전에 잊어, 그 사이의 젊은 백업으로 다시 복원하면 경고 없이 잃습니다. 그래서 Hub가 새로 정한 답은 시작점을 그 시각으로 덮어씁니다. 답은 새 적용 뒤에 오므로 두 경계가 그대로 섭니다. `duplicate`는 Hub가 예전 결정을 기억한다는 뜻이라 비었을 때만 찍습니다. 버린 안: 409 때 시작점을 지우기(그러면 `duplicate`가 시작점을 밀어내 #3 규칙 2를 깸). 열 이름은 `answered_at_ms`입니다. 다른 Hub로 다시 pairing하면(#3 결정 B) 남은 행의 시작점과 연속 `retry` 수를 지웁니다. 옛 Hub의 답은 새 Hub에 대해 뜻이 없기 때문입니다.
    - 버린 안: 처음 보낸 시각(아래 경계를 깸), 확실히 닿지 못한 예외(연결 거부 등)일 때만 시작점을 되돌리기(예외 분류에 묶이고 연결 timeout 같은 애매한 경우가 남음).
    - 모의 장치(`answered_at`)와 Android(`mutation_outbox.answered_at_ms`, 참조 DDL `ddl/client.sql`)가 이 규칙을 따릅니다.
  - **대상이 없어 거부된 것은 대상이 돌아오면 다시 보냅니다 (#253, 오케스트레이터 결정 2026-12-23).** 복원된 Hub는 아직 돌아오지 않은 대상을 가리키는 Relation과 `capture.commit`을 `rejected{link_target_missing}`으로 답합니다. 대상은 그것을 만든 기기가 나중에 동기화할 때, 또는 같은 기기가 원본을 다 올린 뒤에 돌아옵니다. 앱은 거부된 행을 다시 보내지 않았으므로 노트의 근거 연결과 강의 녹음 Capture를 조용히 잃었습니다. 이제 앱은 피드의 마지막 페이지를 적용하는 트랜잭션에서, 이 이유로 거부된 두 op 가운데 가리키는 대상이 모두 캐시에 있는 행을 새 mutation_id로 `pending`에 되돌립니다. 규칙의 세부는 MULTI-DEVICE §3.3 "대상이 없어 거부된 것"에 있습니다.
    - 위의 "자동으로 다시 보내지 않습니다"를 이만큼만 좁힙니다. 거부한 까닭이 사라졌을 때만 보내고, 판정은 여전히 Hub가 하며, 대상이 오지 않으면 아무것도 보내지 않습니다. 그 뒤에 사용자가 지운 것은 보내지 않습니다. 앱을 올리기 전에 거부된 행도 같은 규칙으로 돌아옵니다.
    - 보낼 때 `answered_at_ms`를 비웁니다. 거부도 이 열을 채우므로, 두면 #218의 규칙(D25)이 받은 적 없는 commit을 받은 것으로 읽습니다. 거부 전에 Hub가 받은 commit만 남기고, 그 사실은 거부를 적을 때 `result`에 더하는 `taken_before`가 말합니다. 버린 안: 새 열(두 앱의 저장소는 버전 1이고 이주가 없음), 거부 때 이 열을 쓰지 않기(iPad의 "확인 필요"가 이 시각으로 줄을 세움).
    - 행은 Outbox의 원래 자리에 둡니다. 그래야 다음 복원에서도 대상이 그것을 가리키는 것보다 먼저 나갑니다. 버린 안: 끝에 다시 넣기.
    - 409 때 미전송 `capture.commit`의 연속 `retry` 수를 0으로 둡니다. 그 수는 올렸는데도 계속 없다고 하는 Hub를 멈추려는 것이라, 업로드와 commit 사이에 복원이 세 번 겹치면 멀쩡한 Capture가 거부됐습니다.
    - 근거: 진짜 iPad kit 둘을 실제 Hub 코드에 붙인 합성 무작위 실행(로컬 Linux, seed 80개, 복원을 일부러 자주 넣음)에서 연결 274개 중 150개와 Capture 476개 중 8개를 잃던 것이 이 규칙에서는 0입니다. 버린 안: `held` 뒤를 모두 막기(업로드가 미뤄지는 동안 다른 편집이 멈추고, 다른 기기의 대상에는 소용없음), 같은 기기의 Capture를 가리키는 것만 기다리기(연결 25개와 Capture 6개를 잃음), Hub가 `retry`로 답하기(옛 앱의 Outbox가 멈추고, Hub는 대상이 올지 모름), 409 때 함께 다시 보내기(대상보다 먼저 가서 또 거부됨).
- 범위: 이 항목은 #18 PR1(계약과 경계)에서 적고, 뒤 PR(기록 생성과 이주, 해소 op, 휴지통 만료, 시험용 모의 장치, Windows `/conflicts`, 클라이언트 규칙 문서)이 위 절을 더했습니다. 클라이언트 쪽(기준 epoch 헤더, 409 처리, 60일 보관, rejected 목록, `rejected_mutation_count`)은 #3·#16이 구현합니다.

---

## D25. Android 캡처 앱 (#3, 2026-11-28 ~ 2026-12-05)

**문제:** 첫 클라이언트인 Android 앱을 만들며 앞 결정이 정하지 않았거나 구현과 맞지 않는 곳이 드러났습니다.
- D19는 알림 시각을 Item 필드 `fields.reminders[]`로만 정했습니다. 수업 전 알림은 시간표에서 나오는 시각이라 그 필드에 없습니다. 리드 시간을 계약 필드로 두면 같은 수업에 iPad도 함께 울립니다. 정확 알람 권한이 없을 때의 근사 알람도 Doze에서 한 시간까지 늦을 수 있었습니다.
- 휴대폰에 남는 원본·캐시·토큰을 어떻게 보호할지(at-rest) 정하지 않았습니다(#12가 위임).
- D17의 클라이언트 DDL 줄에 단 D20 대체 표시(U1)는 클라이언트 DDL을 각 앱 이슈가 만든다고 했습니다. 그런데 Room 표를 비교할 기준이 없으면 Android와 iPad의 sync 표가 서로 다르게 자랄 수 있었습니다.
- D20 E21은 "첫 클라이언트 배포(#3 릴리스)" 뒤 계약을 additive-only로 묶었지만, 그 시점을 가리키는 커밋이 없었습니다.

**검토한 안:** 버린 안이 있는 결정만 그 아래 "버린 안"에 적습니다. 근거는 #3 본문의 결정 1–18과 PR별 착륙 기록에 있습니다.

**결정** (오케스트레이터 결정 2026-11-28 ~ 2026-12-05, 사용자가 결정을 위임). 앞 항목에서 이 결정과 어긋나는 문장에는 `D25로 대체됨`이나 `D25로 보충`을 달았습니다.
- **알림 보정 (D19 보정, #3 결정 9):**
  - 수업 전 알림의 켜고 끔과 리드 시간(기본 켜짐, 10분, 0–120분)은 장치 로컬 설정이고 계약 필드가 아닙니다. 그래서 iPad와 이중으로 울리지 않습니다.
  - 스케줄러는 시간표의 수업과 함께 모든 Item의 `fields.reminders[]`도 예약합니다. 지금 8일 안에서 가까운 100개입니다. #10이 6개 kind에 `reminders`를 더했으므로(D35) 그 Item의 알림도 이 스케줄러가 겁니다.
  - `SCHEDULE_EXACT_ALARM`이 있으면 정확 알람 하나입니다. 없으면 근사 알람 두 개를 겁니다. 10분 창의 `setWindow`(창 안에 울리지만 Doze를 기다림) 하나와 `setAndAllowWhileIdle`(Doze에도 울리지만 Android 12부터 늦을 수 있음) 하나이고, 먼저 울린 쪽이 짝을 취소합니다. 그래서 Doze가 아닐 때는 리드가 10분 이상이면 수업 전에 울립니다. Doze에서는 늦을 수 있습니다(실기기 확인은 #53).
  - 다시 계획하는 때: BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED, 패키지 교체, 정확 알람 권한 변경, 앱 화면을 열 때, 알림이 울린 직후, 수업 전 알림 설정을 바꿀 때, sync pass 뒤(pull), 로컬 편집 뒤, 그리고 하루에 한 번. *(D51로 대체됨: sync pass가 없어 그 때는 빠집니다)*
  - 근거: `setWindow`는 창을 지키지만 Doze가 끝나기를 기다리고, Doze에도 울리는 근사 알람은 Android 12부터 한 시간까지 늦을 수 있습니다. 두 알람이 서로의 빈틈을 메웁니다.
- **at-rest (#3 결정 12, #12에서 위임):**
  - 앱이 따로 암호화하지 않고 OS의 파일 기반 암호화(credential-encrypted 저장소)에 맡깁니다. `isDeviceSecure()`가 false면, 곧 화면 잠금이 없으면 화면에 경고합니다.
  - `allowBackup="false"`와 `dataExtractionRules`로 클라우드 백업과 기기 이전 모두에서 모든 도메인을 뺍니다. vault를 여는 Keystore 키가 기기를 떠나지 않듯 앱 데이터도 이 기기에만 둡니다. 전에는 vault만 백업에서 빠지고 Room과 원본은 백업되어, 복원한 기기가 연결 없이 데이터만 갖는 길이 있었습니다(#3 PR5 리뷰). *(D51로 보충: vault가 없어진 지금의 까닭은, 플랫폼이 만든 사본이 `hub_id`와 epoch까지 같은 주인을 둘 만들기 때문입니다. 백업은 #312가 합니다)*
  - 장치 토큰은 vault 파일 `noBackupFilesDir/hub-link`에 둡니다. 파일 전체를 Android Keystore의 AES-256-GCM 키(alias `campuslife.hub-link`)로 봉인합니다. 키는 사용자 인증에 묶지 않습니다. *(D51로 대체됨: 앱은 Hub에 연결하지 않으므로 토큰도 vault도 없습니다. 아래 키 갱신도 같습니다)*
  - 키는 다시 pairing할 때 봉인이 실패한 경우에만 한 번 새로 만듭니다(#3 PR8 결정 Q2). 새 키로도 실패하면 화면이 device_id 앞 8자를 보이고, 사용자가 Hub에서 그 장치를 폐기한 뒤 새 QR로 다시 연결하게 합니다. 자동 revoke는 계약 경로가 없어 두지 않습니다.
  - 앱 잠금은 두지 않습니다. 빠른 캡처를 막고, 사용자 인증에 묶인 키는 잠긴 휴대폰의 백그라운드 업로드를 깹니다. iPadOS(#16)도 이 결정을 따릅니다.
  - 버린 안: 앱 잠금(위 두 이유), 토큰을 메모리에만 쥐기(프로세스가 죽으면 Hub에 고아 장치가 남음).
- **참조 DDL과 첫 릴리스 (#3 결정 17):**
  - 클라이언트 sync 저장소의 참조 DDL은 계약 패키지의 `packages/api-contracts/ddl/client.sql`입니다. D17에 단 D20 대체 표시(U1)의 "각 앱 이슈가 만듦"을 뒤집습니다(#20 E20의 "첫 PR"도 #3 PR3으로 바꿈). 근거: Room 표를 비교할 기준 없이는 검증할 수 없습니다.
  - 계약 패키지의 pytest가 이 DDL을 sqlite3로 실행해 보고, 허용한 구문만 쓰는지 봅니다. Android 단위 시험은 Room이 만든 표·열·키·인덱스를 이 파일과 비교합니다. iPad 저장소(#16)도 같은 파일을 따릅니다.
  - **첫 릴리스** = #3이 닫히는 때입니다. 그 커밋은 이 항목을 더한 PR(#3 9/9)이 `main`에 착륙한 커밋이고, 그 뒤 계약은 additive-only입니다(D20 E21). 이 PR은 문서만 바꾸므로 첫 릴리스의 계약은 그 부모의 계약과 같습니다. 이 항목을 쓴 기준은 `main` e46998444ef138bb97902a2e36aa44eb7c434023이고, 그때 `packages/api-contracts`의 git tree는 37e688de81c436620bd065881c14ebb8bc38b1e9입니다. 첫 릴리스 커밋에서 `git rev-parse <commit>:packages/api-contracts`가 이 값과 같아야 합니다. 착륙 직전에 오케스트레이터가 `git rev-parse origin/main:packages/api-contracts`를 다시 확인하고, 다르면 착륙 전에 이 줄을 고칩니다. 착륙 SHA는 이슈 #3의 착륙 기록 댓글에 남습니다. *(D51로 대체됨: 첫 릴리스는 v0.1.0(#287)입니다. 계약의 additive-only와 휴대폰 DB의 migration 의무는 그때부터입니다)*
  - D17:475의 표시가 인용한 D20 U1(:528)은 언어별 검증을 말하고 DDL을 말하지 않습니다. 클라이언트 DDL을 앱 이슈에 맡긴 것은 #20 본문의 E20(D21의 E20과 다름)입니다. D17:475에는 머리말의 정의대로 `D25로 대체됨`을 달았습니다.
- **로컬 정리 (D14 보충, #3 결정 8, PR8 결정 Q1·Q3):** *(D51로 대체됨: 휴대폰에는 자동 정리도 "공간 확보"도 없습니다. 원본은 사용자의 purge가 `purged_blob`에 적은 것만 지웁니다. 남은 것은 `BlobFiles`의 잠금과 `synchronous = FULL`입니다)*
  - 자동 정리는 `committed ∧ backed_up_at ∧ N일`이고, N일은 `backed_up_at`부터 셉니다. N은 장치 설정이며 기본 7, 1–365입니다. 원본 사본은 sha256마다 하나이고, 그 sha를 담은 모든 Attachment가 조건을 채울 때만 지웁니다. 매 sync pass 뒤에 돕니다.
  - 원본을 모두 지운 Capture는 그 `capture.commit`과 함께 지웁니다(MULTI-DEVICE §3.3).
  - 수동 "공간 확보"는 물을 때 보인 목록 안에서만, 원본마다 그때 말한 경고대로만 지웁니다. 경고는 "노트북에만 있음"(`backed_up_at` 없음)과 "이전 Hub에만 있음"(아래 `previous_hub`) 두 가지입니다.
    - **물은 뒤 바뀐 사정 (#218):** 묻는 동안 Hub가 복원되거나 다른 Hub로 옮기면, 말하지 않은 경고가 필요해진 원본이 생깁니다. 그런 원본은 남기고 다음에 다시 묻습니다. `Plan`은 경고마다 대상의 sha256 집합을 들고, 지울 때 지금 필요한 경고를 같은 종류의 집합에서 찾습니다. 경고한 뒤 백업된 원본은 지웁니다.
    - 버린 안: 두 집합을 합쳐 비교하기("노트북에만 있음"이라고 들은 원본이 "이전 Hub에만 있음"으로 바뀐 것을 놓침).
  - **Hub가 purge한 원본 (#218, 오케스트레이터 결정 2026-12-22):** Hub에서 즉시 purge한 파일의 원본 사본은 보존 기간과 백업을 보지 않고, 묻지 않고, 다음 정리에서 지웁니다. purge는 교수자·참여자의 삭제 요청을 위한 것이고, 기기에 남은 사본은 담기 전 백업으로 복원한 Hub에 purge한 파일을 다시 올리기 때문입니다. Hub에서 받은 사본은 전부터 purge를 따라 지웁니다.
    - **purge로 읽는 조건:** commit이 `settled`(ACK 뒤에 시작한 pull이 끝남)이고, 그 Capture 행이 캐시에 있고, Attachment 행이 없습니다. Hub에서 Attachment를 tombstone으로 만드는 것은 purge뿐이고, Capture 행은 feed가 그 Capture를 실제로 전했다는 증거입니다. 하나라도 어긋나면 purge로 읽지 않습니다. 따로 적지 않고 매번 행에서 읽으므로, 복원이 purge를 되돌리면 저절로 보통 원본으로 돌아옵니다.
    - Attachment 하나하나를 아래처럼 읽고, 그 sha256을 담은 모든 Attachment가 허락할 때만 원본을 지웁니다. 그래서 purge된 것은 막지 않고 나머지가 정합니다.

      | Attachment | 자동 정리 | "공간 확보" |
      |---|---|---|
      | Hub가 받았다고 답하지 않음(봉인 전, `held`, `pending`, `rejected`) | 남김 | 남김 |
      | `previous_hub` | 남김 | "이전 Hub에만 있음"을 말했으면 지움 |
      | 받았고, 백업에 들었는지 모름(행이 아직 없거나 읽지 못함 포함) | 남김 | "노트북에만 있음"을 말했으면 지움 |
      | 받았고 `backed_up_at`이 있음 | N일이 지났으면 지움 | 지움 |
      | purge됨 | 지움 | 지움 |

    - 단점: 되돌릴 수 없습니다. 실수로 한 purge는 Hub의 백업 세대에서만 되찾습니다. 그래서 Hub의 purge 확인 화면이 휴대폰과 iPad의 원본도 지워진다고 말합니다. 기기에서는 따로 알리지 않습니다.
    - 남는 것: 사용자가 앱 밖에 저장한 파일, 아직 보내지 않은 같은 파일의 Capture(보내면 Hub에 다시 들어감), `previous_hub`의 원본(이전 Hub의 purge가 오지 않음), 행을 잃어 `kept-unnamed`에 적힌 사본.
    - 버린 안: 한 번 묻기(새 상태가 필요하고, 답하지 않으면 계속 남음), 남기고 사실대로 말하기(삭제를 요청받은 녹음이 기기에 남음).
  - **일부만 남은 Capture는 남은 원본으로 돌아옴 (#218, 오케스트레이터 결정 2026-12-23):** Hub를 그 Capture 전으로 복원하면, 다시 보낸 `capture.commit`이 달라는 원본 가운데 정리하거나 purge를 따라 지운 것이 기기에 없을 수 있습니다. 이때 없는 원본의 Attachment를 뺀 새 commit이 옛 commit을 한 트랜잭션에서 대신합니다. 절차는 MULTI-DEVICE §3.3에 있습니다.
    - 조건은 둘입니다. 그 commit을 전에 Hub가 받았고(아직 보낼 commit의 `answered_at_ms`가 비어 있지 않음), 남은 원본이 하나 이상입니다. 열을 더하지 않았습니다. 이 열은 iPad 저장소에는 처음부터, Android에는 첫 릴리스 전인 #114부터 있으므로 옛 앱이 남긴 행도 같은 뜻으로 읽고, 비어 있으면 받은 적 없는 것으로 봐서 전처럼 "확인 필요"로 보냅니다.
    - 근거: 전에는 commit 전체가 "확인 필요"로 가서 지우지 않은 원본까지 기기에만 남았고, iPad가 내놓는 동작은 그것마저 지우는 "버리기"뿐이었습니다. purge한 파일은 돌아오지 않아야 하므로 빼는 것이 맞습니다.
    - 돌아오지 않는 것: 지운 원본과 그 Attachment, 원본을 모두 지운 Capture, Hub가 받은 적 없는데 원본을 잃은 Capture("확인 필요"), 다시 올리다가 사본이 손상된 것을 찾은 Capture("확인 필요").
    - **그 뒤 온전한 세대로 또 복원하면 (오케스트레이터 결정 2026-12-23):** 전에 Hub가 받은 `capture.commit`의 `id_reuse`는 받은 것으로 읽습니다(`applied`와 같은 전이). Capture의 id는 그 기기만 만들고 commit은 줄기만 하므로, Hub에는 같은 Capture가 같거나 더 온전하게 있습니다. 예외는 그 Hub에서 purge한 파일이고, 줄지 않은 commit이 `applied`를 받을 때와 똑같이 purge를 따릅니다. 받은 적 없는 commit의 `id_reuse`는 거부로 둡니다.
      - 근거: 거부로 두면 commit이 "확인 필요"에 갇혀 purge를 따르지 않고, 정리되지 않고, 다음 복원 때 다시 보내지 않았습니다. 이 답만으로는 사본을 저절로 지우지 않습니다. 자동 정리는 백업과 purge를 Hub의 행에서 읽습니다. "공간 확보"는 `applied`를 받은 뒤와 같아서, 그 행이 오기 전에도 "노트북에만 있음"이라고 말한 뒤 지울 수 있습니다.
      - 버린 안: Android에도 "버리기"를 두기(상태가 여전히 틀려서 purge를 따르지 않고 다음 복원 때 다시 보내지 않음).
    - 버린 안: 정리할 때 보관한 commit을 고쳐 쓰기(그 Capture를 이미 가진 Hub로 복원하면 `id_reuse`가 됨), purge한 사본을 남기기(purge한 파일이 되살아남), 한계만 문서에 적기.
  - 원본 저장소의 파일은 Room 행이 소유합니다(#209). 매 sync pass 뒤의 정리는 `blob_transfer`와 `local_attachment` 어느 행도 가리키지 않는 sha256 사본과, 지금 복사 중이 아닌 `incoming-*.part`도 지웁니다. 행을 쓰지 못한 수집, 복사 중에 죽은 프로세스, 정리의 실패한 삭제가 남긴 것입니다. 어느 Capture도 그 파일을 가리키지 않으므로 D14의 조건을 보지 않습니다. 그 밖의 이름은 건드리지 않습니다.
    - 사본을 두고 행을 쓰는 일과 행을 읽고 지우는 일은 `BlobFiles`의 한 잠금 안에서 합니다. 복사는 잠금 밖에서 돌므로 `BlobFiles`가 쓰는 중인 `.part`를 기억합니다.
    - 예외 (DB를 새로 만든 경우): 손상된 DB는 플랫폼이 예외 없이 지우고 새로 만들며, 그때 행을 잃은 원본은 Hub에 없을 수 있습니다. 그래서 Room이 DB를 만들 때(`Callback.onCreate`) 저장소에 있던 사본의 이름을 `blobs/kept-unnamed`에 적고, 정리는 그 사본을 계속 남깁니다. 이 목록을 쓰지 못하면 DB를 열지 않고, 읽지 못하면 이름 없는 사본을 하나도 지우지 않습니다. 앱을 처음 쓰는 일이 공유여도 그 사본이 목록에 들지 않도록 `CaptureOutbox.capture`는 사본을 두기 전에 DB를 엽니다(#215). 사용자에게는 알리지 않고 로그만 남깁니다. *(D51로 대체됨: 손상된 DB는 지우지 않고 폴더째 옮겨 두며 사용자에게 말합니다)*
      - 버린 안: DB에 행이 없으면 치우지 않기(새로 담은 사진 하나로 풀림), 이름 없는 사본을 며칠 보관하기(지우는 때를 늦출 뿐이고 아무도 알지 못함), 디렉터리째 옮기기(방금 둔 새 사본까지 옮김).
    - 예외 (잃은 사본): 업로드하다 바이트가 달라진 것을 찾아 `SyncStore.lose`가 버린 사본은, 삭제에 실패하면 `local_attachment` 행이 계속 가리키므로 남습니다.
    - 쓰기 연결은 `PRAGMA synchronous = FULL`로 둡니다. 플랫폼의 WAL 기본값(`NORMAL`)은 커밋마다 디스크에 내리지 않아, 전원이 끊기면 원본은 남고 행만 사라질 수 있기 때문입니다. 시험은 이 설정이 쓰기 연결에 남아 있는 것까지 보이고, 전원 차단은 시험하지 않았습니다.
    - 버린 안: 기동 때 한 번 치우기(삭제 실패를 늦게 치움), 파일 나이로 `.part` 가르기(큰 파일의 복사가 기준보다 길 수 있음).
- **다른 Hub로 다시 pairing (#3 결정 B, PR8 결정 Q1):** *(D51로 대체됨: 휴대폰은 Hub에 연결하지 않습니다)*
  - pairing 응답의 `hub_id`가 저장소가 동기화하던 Hub와 다르면 사용자에게 묻습니다. 확인하면 Room 트랜잭션 하나로 meta와 cache를 지우고, 이전 Hub가 답한 Mutation(acked·pulling·settled)을 지우며, rejected는 새 Hub로 다시 보냅니다. 보내지 않은 Mutation은 그대로 갑니다.
  - 이전 Hub가 답한 `capture.commit`은 지우지 않고 `previous_hub`로 둡니다. 다시 보내지 않고(epoch이 바뀌어도), 자동 정리에서 빠지며, "공간 확보"가 "이전 Hub에만 있음" 경고를 거쳐 지웁니다.
  - 버린 안: 막고 초기화를 강요하기와 전부 초기화(미전송을 잃음), 답을 받은 행도 다시 보내기(60일 안의 것만 넘어가는 반쪽 이전), commit을 영구 보관(공간을 되찾을 수 없음), pairing 때 Capture 행을 지움(모든 참조가 조건을 채운다는 검사가 공허하게 참이 되어 원본이 경고 없이 지워짐).
- **녹음 (D15 O3의 출발점, #3 결정 13):** 구현 수단 (a) `MediaRecorder.setNextOutputFile`을 `SegmentRecorder` seam 뒤에 둡니다. 타임라인과 Capture는 순수 JVM 코드가 소유합니다.
  - AAC 64 kbit/s이고, 세그먼트는 2,400,000바이트(64 kbit/s로 약 5분, 실기기 확인은 #53)에서 회전합니다.
  - FGS 타입은 microphone이고 `START_NOT_STICKY`입니다. 프로세스가 새로 시작되면 남은 녹음을 봉인하고 "복구된 녹음"으로 표시합니다.
  - O3를 확정하는 실기기 측정은 #53이 합니다. 그때까지 세그먼트 해시와 업로드는 봉인 뒤에만 합니다.
  - **봉인할 때의 journal (#221):** 죽은 녹음의 타임라인, `cloud_policy`, 시작 시각은 그 폴더의 journal(`recording.json`)에서 나오고, 봉인 한 번에 한 번만 읽습니다. 앱이 살아 있는 동안 끝난 녹음은 메모리의 journal로 봉인하고 디스크를 읽지 않습니다. 그 봉인이 실패하면 다음 시작이 디스크의 journal로 봉인하고, 디스크가 가득 찼던 경우 그 타임라인에 `stop`이 없을 수 있습니다.
    - journal이 없거나 깨졌으면(해석할 수 없음) 다시 읽어도 같으므로 `blocked`로, 타임라인 없이 봉인합니다.
    - journal이 있는데 읽기가 실패하면(그 밖의 `IOException`) 봉인하지 않습니다. 폴더를 남기고 "저장하지 못한 녹음"으로 세며, 다음 프로세스 시작에 다시 합니다. 다른 녹음의 봉인은 막지 않습니다. journal이 필요 없는 일(이미 봉인했거나 되살려 봉인한 녹음의 폴더 지우기, 소리도 파일도 없는 Capture 버리기)은 읽기 실패와 상관없이 합니다.
    - 남은 한계: 읽기가 영구히 실패하면 그 녹음은 "저장하지 못한 녹음"으로 계속 보이고 Hub로 가지 않습니다. 세그먼트를 영구히 읽지 못하는 녹음과 같습니다. 드문 일이고, 폴더가 남아 소리는 지워지지 않습니다.
    - 버린 안: 지금 `blocked`로 봉인하고 폴더 남기기(봉인한 Capture에는 타임라인을 더할 수 없고, 새 Capture를 만들면 녹음이 둘이 됨), N번 실패한 뒤 `blocked`로 봉인(횟수라는 새 상태가 생기고 N의 근거가 없음), "journal 없이 저장" 단추(거의 닿지 않는 화면).
  - **행을 잃은 녹음 (#215):** 봉인하지 못한 녹음의 폴더에 소리가 든 세그먼트가 있는데 그 Capture 행이 없으면(위 "예외 (DB를 새로 만든 경우)"), 복구가 새 Capture로 되살려 봉인합니다. `cloud_policy`와 타임라인은 journal의 것이고, `created_at`은 보통 녹음처럼 녹음을 시작한 때입니다. journal이 없거나 깨졌으면 `blocked`이고 타임라인이 없으며, `created_at`은 복구한 때입니다. journal 읽기가 실패하면 위 "봉인할 때의 journal"대로 되살리지 않고 다음에 다시 합니다.
    - 강의 세션 링크는 달지 않습니다. 세션 Item의 create도 DB와 함께 사라졌을 수 있고, 그러면 Hub가 `link_target_missing`으로 commit을 거절합니다. 대신 `user_note`에 되살린 녹음임과 시작 시각(Asia/Seoul)을 적어 사용자가 Inbox에서 고르게 합니다.
    - 새 Capture의 id를 먼저 폴더 안 `revived-as`에 적고, 세그먼트의 사본을 모두 만든 뒤 행과 봉인을 한 트랜잭션으로 씁니다. 폴더를 지울 때는 세그먼트를 먼저 지웁니다. 그래서 되살리다가 어디에서 죽어도 같은 id로 이어 하고, 아래 한계 말고는 녹음이 둘이 되지 않습니다. `revived-as`에 id가 아닌 것이 있으면 새 id로 바꿔 적습니다.
    - 폴더에 닿지 못하거나 목록을 읽지 못하면 빈 녹음으로 보지 않고 남겨 두어 다음에 다시 합니다. 행이 봉인되었거나, 행도 소리도 없는 폴더는 지웁니다.
    - 남은 한계: 그 녹음 중에 찍은 사진은 사본만 `blobs`에 남고(위 예외) 되살린 Capture에는 들어가지 않습니다. 폴더에는 사진의 기록이 없기 때문입니다.
    - 남은 한계: 봉인한 폴더를 지우는 일이 그 Capture의 행이 지워질 때까지 성공하지 못하면(삭제는 시작할 때마다 다시 시도함), 다음 시작의 복구가 행을 잃은 녹음으로 보고 다시 담습니다. 행은 사용자의 "공간 확보"와 자동 정리(기본 7일)가 지우고, Hub가 purge한 파일의 정리(#218)도 지웁니다. 소리는 잃지 않습니다. 보통 녹음은 Hub에 둘이 되고, 되살린 녹음은 같은 id라 Hub가 `id_reuse`로 거절합니다.
    - 버린 안: 과목과 날짜로 세션을 다시 찾기(빈 캐시에서 같은 세션을 하나 더 만듦), 지우기 전에 폴더 이름을 `<id>.sealed`로 바꾸기(파일 삭제가 실패해야 생기는 위 한계 하나 때문에, 유일한 녹음을 지우는 코드에 폴더 상태가 하나 늘어남).
  - 버린 안: adapter가 timeline을 직접 씀(기기 없이 시험할 수 없음), 에뮬레이터 CI(두지 않음).
- **공유 (#3 결정 14):** 텍스트가 URL 하나뿐이면 `capture.url`, 그 밖의 텍스트는 `text` Attachment(UTF-8 Blob)이고 `user_note`에 넣지 않습니다. 파일은 `content://`만 받고, 읽기 권한이 사는 동안 앱 수명의 작업으로 복사합니다.
- **빌드 (#3 결정 1):** Gradle wrapper를 커밋하지 않고 `gradle/actions/setup-gradle`(SHA로 고정)에 버전 카탈로그의 Gradle 버전을 고정해 씁니다. 버린 안: wrapper jar 커밋(로컬에서 받아야 함), 러너 기본 Gradle(이미지 갱신 때 바뀜). 받아들인 단점: 로컬과 Android Studio 빌드는 사람이 wrapper를 더해야 합니다(`apps/android/README.md`).

**결과:**
- 앱은 `apps/android`이고, 사용자에게 보이는 설정·보존 동작·이 휴대폰에 남는 데이터는 `apps/android/README.md`에 적었습니다. 클라이언트 동작의 요약은 MULTI-DEVICE §5, 보안은 PRIVACY-SECURITY "Multi-device Security"에 있습니다.
- D14의 수동 정리, D19의 Android 알림, D17의 클라이언트 DDL 줄은 이 항목을 따르고, 각 줄에 그 표시를 달았습니다. ARCHITECTURE §9와 MULTI-DEVICE §5도 고쳤습니다.
- 남은 한계: 원본 파일을 지우다 프로세스가 죽으면 아무 행도 가리키지 않는 파일이 남을 수 있고, 다음 pass 뒤의 정리가 지웁니다(#209, 위 "로컬 정리"). 공유 복사가 Capture를 저장한 직후 프로세스가 죽으면 같은 공유가 두 번 담길 수 있습니다. 정리가 행을 지운 뒤 파일을 지우기 전에 같은 바이트를 다시 담으면 새 사본이 지워지던 경합은 #136이 없앴습니다(정리와 사본 두기가 한 잠금 아래에 있음). 실기기 확인(녹음 세그먼트, 통화·무음, 복구 시점, 알람)은 #53에 있습니다.

---

## D26. 파일 처리 프레임워크 (#5, 2026-11-27 ~ 2026-11-28)

**문제:** 여러 형식의 파일을 같은 경로로 분석하려고 보니(#5) 정하지 않았거나 문서끼리 어긋나는 곳이 있었습니다.
- ContentBlock의 저장 위치가 없었습니다. DOMAIN-MODEL은 동기화하지 않는 ContentBlock 테이블을 적었고, Artifact 본문 스키마는 #8로 미뤄져 있었습니다.
- D12는 "Hub가 `Relation(rendition_of)`로 연결"한다고 했지만, D1은 Relation을 Mutation으로만 바꾸게 하고 계약의 Relation 열은 모두 `x-owner: client`입니다.
- 신뢰할 수 없는 파일을 어디서 판별·파싱하는지, 상한을 어디에 두는지, 다시 처리하는 방법이 없었습니다.

각 결정의 근거와 버린 안은 #5 본문의 "결정"과 PR별 결정 절에 있습니다.

**검토한 안:**
- ContentBlock 저장: A. extraction Artifact의 content Blob. B. 동기화하지 않는 `content_blocks` 테이블.
- 렌디션 연결: A. Artifact만. B. 파이프라인이 Relation을 직접 씀. C. `windows_hub` Mutation으로 Relation을 만듦.
- 판별: A. identify job이 child에서 바이트만 보고, Attachment마다 이름·신고 MIME으로 좁힘. B. planner가 Hub 안에서 sniff. C. Attachment별 hint를 identify params에 넣음.
- 재처리: A. ingest params의 nonce. B. 업그레이드 때 자동 replan.

**결정** (오케스트레이터 결정, 사용자가 결정을 위임)
- **ContentBlock은 extraction Artifact에 둡니다(결정 1).** `artifact_type: extraction`, subject `blob:<sha>`, content Blob에 순서 있는 blocks. 테이블은 만들지 않습니다. 계약 `input_hashes`가 "Artifacts by their content Blob"이라 #8 job_key가 추출 결과를 그대로 따르고, purge·백업이 손대지 않고 덮습니다. 같은 Blob을 같은 추출기·버전·params로 읽으면 한 번만 추출합니다(D2).
- **본문 envelope(결정 8):** `artifact/body` `{v, blocks:[{id, block_type, text?, payload?, refs:[Locator]}]}`를 #5가 먼저 정하고, `artifact_type`마다 스키마가 좁힙니다(`artifact/extraction`, `artifact/identify`). #8은 additive로 넓힙니다.
  - 본문 Blob의 바이트는 `canonical_json(body)`입니다. 같은 본문은 같은 Blob입니다.
  - block id는 `sha256(canonical_json([blob, extractor.id, extractor.version, extractor.params, ordinal]))`입니다. 상한 표 해시는 넣지 않으므로 인용의 기준은 그 subject의 `current` extraction 하나입니다(#8).
  - extraction의 모든 ref는 kind와 상관없이 본문의 `blob`을 가리킵니다. child 출력은 신뢰할 수 없는 입력이라 Hub가 id와 Locator 앵커를 직접 만들고 `validate()`합니다.
  - 규칙은 `packages/api-contracts/HARNESS.md`의 "Artifact 본문"에 있습니다.
- **렌디션은 Artifact로만 둡니다(결정 3).** `artifact_type: rendition`, subject `blob:<원본>`, `content_blob`은 PDF 자체이고 JSON 본문이 없습니다. 무엇의 렌디션인지는 `artifact_type`·`subject_ref`·`pipeline_version`(변환기 id-version)이 말합니다. 파이프라인은 Relation을 쓰지 않습니다. `rendition_of` Relation은 사용자가 수동으로 잇는 용도(교수가 배포한 PDF가 PPTX의 렌디션)로 남습니다. D12의 해당 문장을 대체합니다.
  - PDF가 곧 `content_blob`이어야 `blobs.BLOB_REFERENCES`를 보는 GC·purge·backup·다운로드가 손대지 않고 맞고, AnnotationLayer `target_blob_sha256`(#17)이 그 Blob을 가리킬 수 있습니다.
  - 변환기 버전이 바뀌면 새 job이 새 Artifact를 만들고 옛 렌디션은 남습니다. 렌디션을 지우는 것은 원본의 purge뿐입니다.
- **판별과 계획은 두 단계입니다(결정 2와 PR2 결정).** planner는 Blob마다 identify job을 냅니다. identify는 child에서 바이트만 보고 `blob_media`(Blob당 하나, 동기화하지 않음)에 판별 형식을 씁니다. 이름·신고 MIME으로 좁히는 일은 Attachment마다 순수 함수 `refine`이 하고, 그 값이 Attachment `detected_mime`입니다. 이름과 바이트가 어긋난다는 사실과 "읽는 추출기 없음"은 저장하지 않고 로컬 UI가 `refine`으로 계산해 보여 줍니다.
  - planner는 하나이고 수렴합니다. Attachment의 지금 상태를 보고 빠진 다음 job(identify, 또는 `extract.<id>`·`render.<id>`)만 냅니다. identify가 끝나면 그 Blob의 모든 Attachment를 다시 계획합니다.
  - job은 Attachment를 싣지 않습니다. subject는 `blob:<sha>`입니다.
- **child 경계:** 추출기·변환기는 `[sys.executable, -I, -m, campuslife_hub.extract.child]`로 돌고, stdin 요청 JSON과 stdout 결과 JSON으로만 Hub와 말합니다. child는 DB·네트워크·provider를 쓰지 않고, 변환 도구 외의 프로세스를 띄우지 않습니다(변환 도구 `soffice`는 `extract/office.py` 한 곳이 띄움, D31). ZIP 계열은 `extract/safe_zip.py` 한 곳만 엽니다. 결과 매핑은 `extract/running.py`가 소유합니다(시간·메모리·출력 상한 초과 → `unsafe_input`, 재시도 없음).
- **상한 표:** 시간·메모리·출력·블록 수·텍스트·본문·렌디션·ZIP 상한은 frozen dataclass 하나(`extract/limits.py`)입니다 *(#6 PR2로 바뀜: reader마다 표 하나와 identify의 표 하나. 아래 "추출기별 상한")*. 요청에 실리고 해시가 pipeline 버전에 들어갑니다. 기본값과 출처는 FILE-INGESTION §10에 있습니다.
  - 바이트 상한은 Blob이나 그 멤버를 통째로 읽는 extract·render job에만 겁니다. identify는 파일을 통째로 메모리에 올리지 않습니다. 앞부분을 읽고, ZIP은 멤버 이름만 보며(`safe_zip`의 names_only: 경로 탈출·링크·중복 이름과 멤버 개수를 검사하고, 암호화된 멤버는 `password_required`로 끝냄. 중첩 ZIP은 열지 않음), OLE 파일은 고정 크기 조각으로 훑어 `EncryptedPackage` 표식을 찾습니다 *(#6 PR2로 대체됨: `extract/cfb.py` 관문으로 FAT와 디렉터리만 읽어 루트 디렉터리 항목으로 판별함, `sniff.VERSION` 2)*. 그래서 큰 강의 영상·ZIP·OLE 문서도 판별하고, 그 Blob을 읽는 추출기 쪽에서 상한에 걸립니다. 전체 바이트 상한은 추출기가 아카이브를 열 때, 멤버 바이트 상한과 압축 비율은 멤버를 읽을 때 겁니다(2026-11-28, #13 grilling과 PR #61 리뷰가 찾은 결함: 전에는 `input_max_bytes`, ZIP 멤버·전체 바이트, child 메모리에 막혀 identify가 `unsafe_input`으로 끝나고 그 Blob이 다시 계획되지 않았음). 형식별·추출기별 상한을 어떤 모양으로 둘지는 정하지 않았습니다(#13). OLE 디렉터리 섹터를 읽는 판별은 #6의 `cfb` 관문이 맡습니다. *(#6 PR2가 정함, 아래 "추출기별 상한")*
  - **Outline(#6 PR2):** heading 스택·`doc_path`·자르기·정지를 `extract/document.py`가 맡고 text도 이것을 씁니다. 빈 heading은 빼고, `max_block_text_chars`보다 긴 heading은 그 길이로 자릅니다. text `VERSION`은 1로 둡니다. v1이 저장할 수 있던 출력은 하나도 바뀌지 않았고(#81 재리뷰의 무작위 4,000건 차분 시험), 바뀐 것은 v1이 너무 긴 heading으로 내 Hub가 거절하던 입력뿐이기 때문입니다.
  - **추출기별 상한(#6 PR2, 세 추출기 이슈 공통 결정, 2026-11-28):** descriptor가 상한 표를 가집니다(`Extractor.limits`, 없으면 추출기는 `DEFAULT_LIMITS`, 변환기는 `RENDITION_LIMITS`). identify는 `IDENTIFY_LIMITS`로 돕니다. pipeline 해시와 handler timeout도 그 reader의 표에서 나옵니다. 그래서 한 형식의 상한을 바꾸면 그 형식의 pipeline만 은퇴하고, 프레임워크는 형식을 모릅니다. 형식에만 있는 상한(쪽 수 등)은 그 모듈이 `Limits`의 subclass로 둡니다. 표는 타입 이름(`campuslife_hub.extract.` 아래의 `module:qualname`)과 함께 child에 가고, child는 그 타입으로 되살립니다. 해시는 타입을 빼고 값만 보므로, 평범한 `Limits`의 해시는 전과 같습니다. 버린 안은 전역 `Limits`에 형식별 필드를 더하는 것입니다(#6 본문).
  - 이 변경으로 판별 결과가 바뀌는 입력이 있지만 `sniff.VERSION`은 올리지 않았습니다. 전에 판별에 실패하던 입력만 바뀐 것은 아닙니다. `mimetype` 멤버를 공백·줄바꿈으로 256바이트 넘게 채운 HWPX는 전에 HWPX였고 이제 ZIP입니다. 그런 파일은 사람이 일부러 만들지 않으면 생기지 않고 첫 배포 전이라 다시 판별할 Blob이 없으므로 버전을 그대로 둡니다.
    - #7 PR2도 같은 근거로 `sniff.VERSION`을 2로 두었습니다. CFB 루트 항목을 대소문자 없이 비교하게 되어 `FILEHEADER`처럼 정규형이 아닌 대소문자로 쓴 HWP가 CFB에서 HWP로 바뀝니다. 한컴·Office는 그렇게 쓰지 않습니다. 올렸다면 업그레이드 뒤 catch-up이 이미 가진 HWP를 계획하지 않았을 것입니다(D32).
    - #13 PR2는 `sniff.VERSION`을 3으로 올렸습니다. 판별 결과가 손으로 만든 파일이 아니라 흔한 파일에서 바뀌기 때문입니다. 모든 MP4·M4A·MOV가 brand와 상관없이 `application/mp4`가 되고, ADTS AAC는 `audio/mpeg`에서 `audio/aac`가 되며, 표시 이름이 겹치는 ZIP은 ZIP에서 `unsafe_input`이 됩니다. 2로 두면 이미 판별된 Blob이 옛 계열(`video/mp4` 등)로 남습니다. 그러면 새 표에서 `.mp4` 이름조차 mismatch가 되고, 다시 판별할 길은 재처리뿐입니다. 대가로 identify 2로 판별된 파일은 새 reader를 catch-up으로 얻지 못하고 재처리를 기다립니다(D26 결정 5). 첫 배포 전이라 그런 Hub는 없습니다. #7이 identify 2를 고정해 두었던 HWP catch-up 시험은 지금 identify 규칙으로 판별된 파일을 보도록 바꿨습니다. 다른 identify 규칙으로 판별된 파일이 재처리를 기다리는 것은 `test_new_readers.py`가 따로 지킵니다. identify 3 아래 catch-up은 isom brand `.m4a`가 나중에 생긴 `audio/mp4` reader를 얻는 시험이 지킵니다.
- **상한 표·판별기가 바뀐 뒤의 상태:** 지금 identify pipeline으로 판별된 것이 없으면, 로컬 UI는 마지막으로 성공한 판별(`blob_media`)로 그때의 job과 실패 사유를 보여 주고 "처리 규칙이 바뀌었으니 다시 처리하면 새 규칙으로 읽는다"는 사실을 더합니다. 자동으로 다시 계획하지는 않습니다(결정 5). 판별은 그대로이고 읽는 쪽만 바뀐 경우(새 추출기나 새 버전이 생겨, `refine`이 고른 추출기에 지금 pipeline의 job이 하나도 없음)에도 그 추출기마다 "이 Hub는 이제 이 추출기로 읽을 수 있으니 다시 처리하면 읽는다"는 사실을 더하고, 역시 자동으로 계획하지 않습니다 *(#6 PR2로 바뀜: 새로 생긴 읽기, 곧 지난 읽기 표에 없던 `(추출기, 형식)`은 Hub가 시작할 때 계획함. 아래 "새 reader 자동 계획". 이 사실은 버전·상한·params만 바뀐 추출기와, 형식 표가 기존 형식에 확장자를 새로 매핑해 refine이 고른 형식이 바뀐 파일에 남음)*. 처리 규칙이 바뀌었다는 사실이 있으면 그것 하나만 보입니다. 재처리 한 번이 둘 다 풀기 때문입니다.
- **재처리는 nonce입니다(결정 5).** `campuslife-hub reprocess --capture <id> | --all`과 로컬 UI 버튼이 `capture.ingest`를 params `reprocess: <nonce>`로 다시 넣습니다(#8의 nonce 관례).
  - planner는 같은 nonce를 identify·extract·render job params에 넣습니다. job_key가 새로 생기므로 다시 돌고, 한 번의 재처리 안에서는 key가 같으므로 여러 Capture가 가진 같은 파일은 한 번만 읽습니다.
  - 재처리 중인 Blob은 그 nonce의 identify가 끝난 뒤에야 판별된 것으로 봅니다.
  - nonce는 추출기·변환기에도, 본문 `extractor.params`에도 가지 않습니다. 그래서 같은 추출기 버전이면 block id가 같습니다. 추출기는 `reprocess`라는 param을 가질 수 없습니다.
  - 원본 Blob은 읽기만 합니다. 업그레이드 때 이미 읽은 것을 자동으로 다시 계획하지 않습니다(새로 생긴 reader는 다음 항목).
- **새 reader 자동 계획(#6 PR2 결정, 2026-11-28, #5 PR3 재리뷰가 넘긴 질문):** job runner가 시작할 때(`JobRunner.run_forever`의 처음, 곧 `serve`) files planner의 `catch_up`이 돕니다. 읽기 표(job type마다 읽는 형식 가운데 형식 표 `formats.FORMATS`로 `refine`이 고를 수 있는 것)가 지난번에 기록한 표(`planner_rules`, migration 0012)와 다르면, 지금 identify pipeline으로 판별된 Blob의 Attachment마다 `refine`이 고른 reader 가운데 `(job type, 고른 형식)`이 지난 표에 없던 것만 넣습니다. 그 Blob에 같은 reading(job type과 재처리 nonce를 뺀 params)의 job이 이미 있으면 넣지 않습니다. 새 표는 같은 트랜잭션에서 기록합니다. 형식 표가 새 형식을 얻어 기존 파일에 새로 맞는 reader가 생겨도 계획됩니다. 형식 표가 기존 형식에 확장자를 새로 매핑해 refine이 고르는 형식만 바뀐 경우는 계획하지 않습니다. 그 reader와 형식이 이미 표에 있기 때문이고, 그 파일은 상태 화면에 `can_read`로 남아 재처리를 기다립니다(#81 재리뷰, 버린 안: 확장자 매핑까지 표에 넣고 job 존재로 판정. 표가 커지고 params만 바뀐 경우를 다시 갈라야 함). 실패하면 아무것도 넣거나 기록하지 않고 로그만 남기며 job은 계속 돌고, 다음 시작에서 다시 합니다(#81 리뷰·재리뷰). 지난 기록이 없으면(이 기능 전의 Hub) 모든 reading이 새것이므로, 첫 시작에서 Blob에 없는 reading을 한 번 채웁니다. 이 첫 채움은 params만 다른 읽기도 다시 계획할 수 있는 예외입니다. 다만 이번 업그레이드는 `sniff.VERSION`이 2로 올라 identify pipeline이 바뀌므로, 기존 Blob은 지금 identify pipeline으로 판별된 것이 아니어서 훑지 않고 실제로는 이 예외에 닿지 않습니다.
  - 대상: 새 추출기·변환기(나중에 `serve --libreoffice`를 켠 렌디션 포함, #59), 그리고 읽는 형식이 늘어난 추출기입니다.
  - 대상 아님: 버전이나 상한만 바뀐 추출기(그 Blob에 옛 pipeline의 job이 있음), 이미 읽던 형식의 params만 바뀐 추출기, 다른 identify pipeline으로 판별된 Blob입니다. 이들은 위 상태 사실과 함께 재처리를 기다립니다(결정 5). 실패한 job이 있는 reader도 다시 넣지 않습니다.
  - 근거: 업그레이드 뒤 사용자가 `reprocess --all`을 알아야 한다면 경험이 나쁩니다. 새 reader의 job만 더하는 것은 job_key로 멱등이고 원본과 옛 Artifact를 건드리지 않습니다. 이미 읽은 결과를 버전이 바뀌었다고 다시 만드는 것은 비용이 크고 인용 기준(`current`)을 바꾸므로 여전히 사용자가 정합니다.
  - 받아들인 절충: reader를 뺐다가 params를 바꿔 다시 넣으면, 예전에 읽은 Blob도 새 params로 다시 읽습니다. 표는 지금의 reader만 기록하므로 뺀 reader를 잊기 때문입니다(예: #59의 `serve --libreoffice`를 끄고 업그레이드한 뒤 다시 켬).
  - 버린 안: 상태 화면의 "다시 처리하면 읽는다"만 두는 것(위 근거), 그리고 버전 변경까지 다시 돌리는 자동 replan(결정 5).
  - 표가 지난번과 같으면 파일을 훑지 않습니다. 복원으로 옛 기록이 돌아오면 다음 시작에서 한 번 더 훑고, 빠진 것만 넣습니다.
- **Blob이 없어지면 끝난 job의 key를 풉니다(PR2 결정).** Blob 행을 지우는 trigger가 그 Blob을 읽은 끝난 job의 `job_key`를 `released:<id>`로 바꿉니다. 행은 처리 이력으로 남고, 같은 바이트가 다시 오면 처리합니다. 풀린 job은 다시 시도할 수 없습니다. 재처리의 nonce job도 같은 trigger를 탑니다.
- **로컬 UI:** Capture 화면이 파일마다 판별 형식과 필요한 job의 상태·`outcome_code`·실패 사유, 그리고 `refine`이 찾은 사실을 보여 줍니다(S13). 가져오기 폼은 LectureSession을 고르면 `/api/import`와 같은 `about` links를 넘깁니다(결정 9, FILE-INGESTION §2).

**결과:**
- 계약은 `schemas/artifact/body.json`·`extraction.json`·`identify.json`과 `HARNESS.md`의 "Artifact 본문"에 있습니다.
- 코드는 `services/agent/src/campuslife_hub/extract/`(framework, running, child, sniff, formats, safe_zip, limits, bodies, text, extractors, fakes, 그리고 #6 PR2의 document·safe_xml·cfb), `media.py`, `migrations/0009_blob_media.sql`·`0010_released_jobs.sql`·`0012_planner_rules.sql`, `ingest.py`(재처리), `job_runner.py`(`catch_up`), `pipelines.py`(composition root)에 있습니다.
- 운영 방법은 `services/agent/README.md`, 형식·상한은 FILE-INGESTION, 엔터티는 DOMAIN-MODEL이 적습니다.
- 범위 밖: 형식별 추출기와 형식별 Locator(#6·#7·#13), LibreOffice 변환기(O4, *D31로 닫힘*), `supersedes` 제안·`processing_summary`·`current`(#8), AnnotationLayer pin(#17).

---

## D27. 한국어 전문 검색 분석기 (#11, 2026-11-28)

**문제:** 미결 O2입니다.
- FTS5 `unicode61`은 공백과 문장부호로만 나눕니다. 그래서 조사가 붙은 "자료구조를"이 "자료구조"로 찾히지 않습니다.
- `trigram`은 3글자 미만 질의를 MATCH로 찾지 못합니다. "과제" 같은 2음절 단어는 LIKE로 따로 처리해야 합니다.
- Python `sqlite3`에는 FTS5 tokenizer를 등록하는 API가 없습니다. 그래서 사용자 정의 tokenizer는 만들 수 없고, 색인 전에 텍스트를 바꾸는 선토큰화만 할 수 있습니다.

**검토한 안:**
- A. `unicode61` 단독
- B. `unicode61` + 질의 항마다 prefix(`"항"*`)
- C. `trigram` + 3글자 미만 질의는 LIKE
- D. 한글·CJK 연속 구간을 겹치는 2-gram으로 선토큰화한 뒤 `unicode61`로 색인 + 1글자 질의는 원문 LIKE
- E. 형태소 분석기로 색인 토큰 생성

**측정:** `services/agent/tools/search_bench.py`가 만든 **로컬 합성** 코퍼스입니다. 강의 노트·공지·transcript 형태 100,000블록, 15.9M자이고 seed는 11입니다. 실행 환경은 WSL2 Linux x86_64, Python 3.12.3, SQLite 3.45.1, warm page cache입니다.
- 재현율은 질의 항을 모두 부분 문자열로 가진 블록을 정답으로 한 전체 재현율입니다. 오탐은 다섯 안 모두 0입니다. 이것은 합성 코퍼스 기준이고, 질의 가운데 문장부호가 든 것은 "B-tree" 하나뿐입니다. 문장부호가 든 항의 오탐은 아래 질의 규칙과 시험이 다룹니다.
- 지연은 질의 계획 + 실행 + 상위 10건 fetch입니다.
- 크기는 VACUUM 뒤 파일 크기입니다. D의 크기에는 스캔에 필요한 원문 테이블(`fold_original`을 거친 원문)이 들어 있습니다. A–C는 FTS 테이블이 원문을 담습니다.

| 안 | 2음절 | 조사 결합 | 합성어 내부 | 1음절 | 영한 혼합 | 크기 | MATCH p95 | 스캔 최대 | 전체 p95 | 색인 |
|---|---|---|---|---|---|---|---|---|---|---|
| A unicode61 | 0.33 | 0.34 | 0.03 | 0.23 | 0.22 | 52 MB | 5.9 ms | – | 5.9 ms | 0.8 s |
| B unicode61 + prefix | 0.89 | 1.00 | 0.09 | 0.67 | 0.88 | 52 MB | 21.2 ms | – | 21.2 ms | 0.7 s |
| C trigram | 1.00 | 1.00 | 1.00 | 1.00 | 1.00 | 93 MB | 16.8 ms | 66.6 ms | 64.2 ms | 3.0 s |
| D bigram(FTS가 분석문 저장) | 1.00 | 1.00 | 1.00 | 1.00 | 1.00 | 131 MB | 22.2 ms | 61.7 ms | 22.6 ms | 3.9 s |
| D bigram(contentless FTS) | 1.00 | 1.00 | 1.00 | 1.00 | 1.00 | 64 MB | 22.2 ms | 63.3 ms | 23.0 ms | 3.7 s |

- SQLite 3.50.4(uv CPython 3.13.13)에서도 재현율과 크기는 같고, 지연은 15–25% 짧습니다.
- 스캔 지연은 원문 전체를 읽는 비용입니다. 자주 나오는 항은 LIMIT 10에서 일찍 끝나고(p50 0.05 ms), 최대는 결과가 0건인 질의입니다. 그래서 자료가 늘면 선형으로 늘어납니다.
  - C는 2글자 질의("과제", 결과 0건인 "벚꽃")가 모두 이 스캔이라 전체 p95가 64.2 ms이고, 순위도 없습니다.
  - D는 1음절 질의만 스캔합니다.
- MATCH 최대는 자주 나오는 항을 bm25로 정렬하는 비용입니다.
- D의 색인 시간 3.9 s에는 Python 분석 1.7 s(약 9M자/s)와 원문 접기(`fold_original`)가 들어 있습니다.
- 위 수치는 #11 계약서 표(grilling 측정)와 조금 다릅니다. 코퍼스가 세 형태로 바뀌었고, D의 크기에 원문을 넣었기 때문입니다.
- 실 DB 사본 기준 확인은 [사내] #67입니다.

**결정:** D (오케스트레이터 결정 2026-11-28, #11 계약 결정 1). `TextAnalyzer` 구현 `hangul-bigram@1`입니다.
- **분석:** NFC로 바꾼 뒤 한글(음절·자모)·한자·가나 글자의 연속 구간을 겹치는 2글자 조각으로 바꿉니다(1글자 구간은 그대로). 나머지 텍스트는 `unicode61`이 나눕니다. 예: "자료구조를" → "자료 료구 구조 조를".
  - 문서와 질의 항이 같은 함수를 지납니다. 그래서 한글·CJK 글자는 질의 항을 부분 문자열로 가진 문서에 걸리고, 공백을 건너서는 걸리지 않습니다.
  - 라틴 문자와 숫자는 `unicode61`의 토큰 단위로 일치합니다. "26"은 "2026"에 걸리지 않습니다. 대소문자와 라틴 글자의 diacritic은 무시합니다.
  - 문장부호와 기호는 적힌 그대로 있어야 걸립니다(아래 LIKE 검증).
- **질의 빌더 `plan_query`가 경계입니다.** 질의 문자열은 신뢰할 수 없는 입력이고, 정규화와 이스케이프를 이 함수 한 곳에서 합니다.
  - 제어문자와 짝 없는 surrogate는 공백으로 바꿉니다. NUL은 FTS5 문자열을 끊어 `unterminated string` 오류를 내고, surrogate는 SQLite에 bind할 수 없습니다.
  - 그다음 NFC로 바꾸고, 256자(NFC 기준)나 16항을 넘으면 `QueryTooLong`으로 거부합니다.
  - 공백으로 나눈 항마다 분석한 phrase를 따옴표로 감싸고(`"`는 두 번), AND로 잇습니다. 그래서 `"`, `*`, `NEAR(`, `col:`, `^`, `AND`/`OR`/`NOT`은 연산자가 아니라 글자입니다.
  - 항은 셋으로 나뉩니다. LIKE는 `LIKE '%항%' ESCAPE '\'`이고 `%`, `_`, `\`를 이스케이프합니다.
    - `unicode61` 토큰 글자(L*, N*, Co)로만 된 항: phrase MATCH만 씁니다.
    - 토큰 글자에 문장부호·기호가 섞인 항(`C++`, `C#`, `3.5`, `과제*`): phrase MATCH에 더해 같은 항의 LIKE 검증을 원문에 겁니다. `unicode61`이 문장부호를 버리므로 phrase만으로는 `C++`가 토큰 `c`가 되어 "C언어"·"비타민 C"에도 걸리기 때문입니다. MATCH가 후보를 이미 좁혀 두어 검증 비용은 작습니다(오케스트레이터 결정 2026-11-28, PR #69 리뷰). 버린 안: "기호는 무시된다"고 문서에만 적는 것. `C++`, `C#`, `3.5` 같은 캠퍼스 질의의 결과가 틀립니다.
    - 한글·CJK 1글자 구간이 있는 항("힙", "B힙")과 토큰 글자가 없는 항(`*`, `%`): MATCH에서 빼고 LIKE로만 찾습니다. 1글자는 긴 구간 안에서 조각의 반쪽으로만 색인되기 때문입니다. 토큰 글자가 없는 항을 phrase로 두면 빈 phrase가 되어 AND 전체가 0건이 됩니다(SQLite 3.45.1·3.50.4 확인).
  - **LIKE의 대상은 `fold_original`을 거친 원문 열이고, 패턴도 같은 함수로 접습니다.** 그래야 MATCH 경로와 LIKE 경로가 같은 문서를 찾습니다(PR #69 리뷰).
    - `fold_original`이 하는 일: NFC, 제어문자와 짝 없는 surrogate를 공백으로 바꾸기(SQLite LIKE는 NUL에서 멈춤), 소문자, ASCII 글자에 붙은 결합 부호 하나 떼기(`unicode61`의 `remove_diacritics 1`과 같음).
    - `unicode61`과 다르게 접히는 라틴 글자는 µ, İ, ſ, ẛ 넷입니다. 시험이 SQLite가 실제로 만든 토큰과 비교합니다.
    - `analyze`도 같은 문자를 공백으로 바꾸므로, 그런 문자가 든 문서도 색인됩니다.
- **근거:**
  - 2음절·조사 결합·합성어 내부·영한 혼합 모두에서 재현율 1.00, 오탐 0입니다(합성 코퍼스 기준, 위 측정).
  - C와 달리 2글자 질의도 색인으로 찾고 bm25로 순위를 매깁니다. 스캔은 1음절 질의만 합니다.
  - 크기는 C(위 표 93 MB)보다 큽니다. 위 표의 64 MB는 contentless FTS와 접은 원문 표만 잰 것이고, 실제 cache 파일은 snippet용 원문 열 등이 더해져 약 125 MB입니다(로컬 합성 100k, 아래 "색인 파일" 절). 실 DB 사본 기준 확인은 [사내] #67입니다.
- **버린 안:**
  - A·B는 조사와 합성어 내부를 놓칩니다.
  - C는 2글자 질의를 순위 없는 전체 스캔으로 처리합니다.
  - E는 네이티브 의존이 필요하고 측정하지 않았습니다. 나중에 `TextAnalyzer` 구현으로 더할 수 있습니다.
- **받아들이는 단점:**
  - 분석기 코드가 필요합니다.
  - 스캔을 위해 접은 원문을 따로 저장합니다. snippet용 원문도 필요합니다.
  - 문장부호가 섞인 항은 MATCH로 고른 후보마다 LIKE 검증을 한 번 더 합니다.
  - 1음절 질의는 자료 크기에 비례해 스캔합니다.
  - unicode61의 Unicode 표가 Python의 표와 조금 달라서(SQLite 쪽이 오래됨), 드문 글자만으로 된 항은 0건이 될 수 있습니다.
- 인덱스는 `analyzer_id@version`(`hangul-bigram@1`)을 meta에 기록합니다. 분석기를 바꾸면 cache 파일을 지우고 다시 만듭니다.
- FTS 테이블 모양, 색인 파일, follower는 아래 "색인 파일" 절(#11 PR2)이 정합니다. 필터와 질의는 아래 "필터, 질의, 검색 화면" 절(#11 PR3)이 정합니다.

**결과:**
- 코드는 `services/agent/src/campuslife_hub/search/analyzer.py`, 측정은 `services/agent/tools/search_bench.py`입니다(`uv run python tools/search_bench.py`, 출력 첫 줄이 출처).
- 미결 O2를 닫습니다.

### 색인 파일과 FTS 표 모양 (#11 PR2, 2026-11-28)

**문제:** purge 뒤에는 지운 텍스트의 바이트가 파일에 남으면 안 됩니다(U2). 그런데 `PRAGMA secure_delete`만으로는 FTS5 토큰 바이트가 지워지지 않습니다(PR #69·#78 리뷰, 로컬 합성).
- FTS5의 `secure-delete` 옵션(`INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)`)을 켜도, 색인 내부 페이지의 구분자에 든 항(leaf 첫 항의 접두)은 남습니다. 그래서 여러 leaf에 걸친 색인에서 지운 문서의 토큰 조각이 남습니다(PR #78 리뷰, 오케스트레이터가 3.45.1에서 재현).
- 삭제 뒤 `'optimize'`로 색인 전체를 다시 쓰면 0이 됩니다. 분석문을 저장하는 표와 contentless 표(`content=''`, `contentless_delete=1`) 둘 다 그렇습니다.

**측정:** `services/agent/tools/search_purge_bench.py`가 **로컬 합성** 코퍼스(`search_bench.py`와 같은 100,000블록, 15.9M자)로 쟀습니다.
- 두 모양 모두 WAL, `secure_delete=ON`을 켜고, 색인처럼 원문과 `fold_original`을 거친 원문을 함께 담는 docs 표를 곁에 둡니다. stored는 FTS5 `secure-delete` 옵션을 켜고, contentless는 켜지 않습니다(#158). 위 수치는 두 모양 모두 옵션을 켠 2026-11-28 실행입니다. 색인은 follower처럼 256블록씩 넣습니다.
- 블록 300개 끝에 코퍼스가 쓰지 않는 음절로만 된 표식 단어를 붙입니다. 그래서 표식의 bigram이 코퍼스의 항 사이에 끼어 여러 leaf에 흩어집니다.
- purge는 표식 블록 300개를 한 트랜잭션에 지우고, `'optimize'`를 하고, WAL을 `TRUNCATE`로 비우는 데까지입니다(`forget`과 같음). 남은 표식은 DB·WAL 파일 바이트의 bigram 수와, `fts_idx` 항 가운데 표식 음절을 가진 수로 셉니다.
- 크기는 purge 전 파일 크기이고, FTS 표와 docs 표(원문 + 접은 원문)를 더한 것입니다. 실제 cache 파일(`SearchIndex`)에는 출처 표, docs의 refs·block_id 열과 그 색인이 더해집니다. 같은 코퍼스를 실제 색인에 넣으면(PR #78 리뷰의 측정 스크립트) 파일 124.9 MB, 그 가운데 docs 표 88.9 MB이고, 300블록 forget은 0.363 s / 0.313 s입니다(로컬 합성, SQLite 3.45.1 / 3.50.4).

| 모양 | 크기 | purge (SQLite 3.45.1 / 3.50.4) | 표식 bigram 전 → 뒤 | `fts_idx`에 남은 표식 항 |
|---|---|---|---|---|
| 분석문 저장 | 175.1 MB | 0.589 s / 0.535 s | 1500 → 0 | 0 |
| 분석문 저장, optimize 없음(대조) | 175.1 MB | 0.408 s / 0.356 s | 1500 → 5 | 171 |
| contentless | 107.6 MB | 0.368 s / 0.324 s | 1500 → 0 | 0 |
| contentless, optimize 없음(대조) | 107.6 MB | 0.028 s / 0.033 s | 1500 → 243 | 175 |

- 실행 환경: WSL2 Linux x86_64. 3.45.1은 Python 3.12.3, 3.50.4는 uv CPython 3.13.13입니다. 크기와 남은 표식 수는 두 빌드가 같습니다.
- `'optimize'`는 색인 전체를 다시 쓰므로 purge 시간은 색인 크기에 비례해 늘어납니다.
- 실 DB 사본 기준 확인은 [사내] #67입니다.

**결정:** contentless FTS5 표(`content=''`, `contentless_delete=1`)를 쓰고, `forget`은 문서를 지운 뒤 `'optimize'`와 `wal_checkpoint(TRUNCATE)`를 합니다(오케스트레이터 결정 2026-11-28, PR #78 리뷰).
- **선택 규칙:** 두 모양 모두 표식이 0이면, purge 시간이 상대의 2배를 넘지 않는 한 파일이 작은 쪽을 고릅니다. contentless는 파일이 약 60%이고 purge도 더 짧습니다.
- **버린 안:**
  - 분석문 저장 표. 파일이 1.6배이고, purge도 더 깁니다. 이 PR의 첫 판은 이 모양을 골랐지만, 그 근거였던 "contentless만 optimize가 필요하다"는 여러 leaf에 걸친 색인에서 틀렸습니다.
  - 지운 토큰의 접두를 가진 항이 있을 때만 optimize. 판정 규칙이 FTS5 내부 형식에 기대므로 SQLite 버전마다 깨질 수 있습니다.
- **받아들이는 단점:**
  - purge마다 색인 전체를 다시 씁니다(100,000블록에서 약 0.3 s).
  - SQLite 3.43(`contentless_delete`) 이상이 필요합니다. 기동 probe가 시도합니다(E2).
  - contentless 표는 `snippet()`·`highlight()`를 쓸 수 없습니다. snippet은 원문 표에서 Python으로 만듭니다(PR3).

**FTS5 `secure-delete` 옵션을 뺌 (#158, 2026-12-15):** 처음 결정은 contentless 표에 FTS5 `secure-delete` 옵션도 켰습니다. SQLite 3.55.0이 이것을 거부해(`'secure-delete' may not be used with a contentless_delete=1 table`) 색인 파일을 만들 수 없었습니다.
- **원인(1차 출처):** SQLite 3.55.0 릴리스 노트와 FTS5 문서 6.13절은 "contentless-delete 표에 이 옵션을 거는 것은 이제 오류이고, 3.55.0 전에는 오류가 아니었지만 효과가 없었다"고 적습니다. contentless-delete 표에서 행을 지우면 그 rowid의 tombstone만 남고 색인 항목은 병합 때까지 남습니다(FTS5 문서 6.5절). 그래서 지운 바이트를 없애는 것은 처음부터 `forget`의 `'optimize'`(tombstone 행을 빼고 색인을 다시 씀)와 `PRAGMA secure_delete`(그렇게 비운 페이지를 0으로 씀)였습니다.
- **측정(로컬 합성, PR #159 본문의 측정 스크립트):** 시험 `test_search_index.py`의 공유 segment 경우와 같은 모양(라운드 20개, 라운드마다 kept 블록 300개와 표식 블록 10개를 한 트랜잭션에)으로 5개 코퍼스를 만들고, `forget`처럼 지운 뒤 DB·WAL 파일의 표식 bigram 974개 가운데 남은 수를 셉니다. SQLite 3.45.1(시스템 Python 3.12.3), 3.50.4(uv CPython 3.13.13), 3.51.1(pysqlite3-binary), 3.55.0(apsw)입니다.

| 구성 | 3.45.1 / 3.50.4 / 3.51.1 | 3.55.0 |
|---|---|---|
| optimize + `secure_delete=ON`, 옵션 켬 | 0 (0–0) | 거부 |
| optimize + `secure_delete=ON`, 옵션 없음 | 0 (0–0) | 0 (0–0) |
| optimize + `secure_delete=OFF` | 956 (946–973) | 956 (946–973) |
| optimize 없음 + `secure_delete=ON` | 4 (2–5) | 4 (2–5) |

  - 칸은 코퍼스 5개(각 1회, 같은 입력이면 같은 값)의 중앙값(범위)입니다. 옵션을 켠 줄과 끈 줄은 3.55 전 세 빌드에서 60개 조합 모두 같은 값이었습니다.
- **결정:** 색인 DDL에서 이 옵션을 빼고, 색인 스키마 번호를 2로 올립니다. 옵션을 걸고 만든 옛 색인 파일은 index_version이 달라 지우고 since=0부터 다시 만듭니다. 기동 probe는 FTS5 `secure-delete`를 더 묻지 않습니다. 시험 머리줄이 실행한 SQLite 버전과 `secure_delete` 기본값을 적어, CI 잡마다 어떤 빌드에서 돌았는지 로그에 남습니다.

**색인 파일 `<root>/cache/search.sqlite3`:**
- 백업하지 않는 cache입니다(D9). 파일이 없거나 meta의 `hub_id`, `epoch`, `index_version`(스키마 번호, 분석기 id, 색인하는 Artifact type 목록) 가운데 하나가 다르면 파일을 지우고 since=0부터 다시 만듭니다. 그래서 다시 만들려면 Hub를 멈추고 파일을 지우면 됩니다. 추출기 버전이 바뀌는 것은 다시 만들 이유가 아닙니다.
- 메인 DB와 같은 규칙을 따릅니다(#65).
  - 연결에 `PRAGMA secure_delete=ON`을 켜고, 켜지지 않는 빌드에서는 색인을 쓰지 않습니다(`IndexUnusable`).
  - purge 훅은 문서를 지운 뒤 `'optimize'`를 하고 WAL을 `TRUNCATE`로 비웁니다. 다른 연결이 읽기 트랜잭션을 쥐고 있어 비우지 못하면(250 ms까지 기다림) 훅이 실패하고, purge는 미완료로 남아 훅을 다시 실행합니다.
  - 훅은 지운 출처의 행을 "잊음"으로 표시해 남깁니다. follower는 피드에 무엇이 오든 배치마다 잊음 표시된 출처를 다시 계산합니다. 내용이 없으면 표시를 그대로 두고, 내용이 있으면 색인하고 그 버전을 기록합니다. 같은 Blob의 새 extraction 본문만 purge하면 옛 extraction이 다시 색인됩니다.
    - 피드만 따르면 안 되는 까닭: 실패한 훅을 다시 실행하는 것은 follower가 purge의 tombstone을 지나고, 같은 바이트가 다시 들어와 새 extraction이 색인된 뒤일 수 있습니다. 그때 훅이 지운 문서를 다시 가져올 피드 행은 남아 있지 않습니다(PR #78 재리뷰).
    - 비용(로컬 합성, 20,000 Artifact, 피드에 새 행 없음): 잊음 표시가 0, 100, 1,000, 10,000개일 때 `catch_up` 한 번이 7.9, 8.8, 11.7, 46.2 ms(SQLite 3.45.1), 7.0, 7.6, 10.4, 39.6 ms(3.50.4)입니다. 표시는 purge한 출처마다 하나씩 쌓이고, 내용이 없으면 지워지지 않습니다.
- 문서는 출처(`item:`, `attachment:`, `blob:`)마다 둡니다.
  - Item의 title과 body. soft-delete된 Item은 빼고, restore되면 다시 넣습니다.
  - Attachment의 `original_filename`.
  - Blob의 현재 extraction 블록과 그 refs. "현재"는 `artifacts.current`가 고릅니다. 살아 있는 것 가운데 마지막에 기록된 Artifact이고, 기록 순서는 `artifacts` 행의 rowid입니다. rev로 고르면 touch(그 Artifact를 subject로 하는 job)가 옛 Artifact를 current로 되돌립니다(PR #78 리뷰). *(D36으로 대체됨: current는 살아 있는 것 가운데 `(created_at, id)`가 가장 큰 Artifact입니다.)*
  - Suggestion, Capture, Relation, Tag, ConflictRecord(진 제출값이라 색인하지 않음), 그리고 이 코드가 모르는 entity의 행은 건너뜁니다.
- 원문은 `analyze`·`fold_original`과 같은 치환(제어문자, 짝 없는 surrogate → 공백, NFC)을 거쳐 저장합니다.

**follower:**
- `SearchIndex.catch_up`이 메인 `sync_index`를 cursor 뒤로 256행씩 읽고, 바뀐 출처의 현재 상태로 문서를 바꿉니다.
- cursor는 문서와 같은 cache 트랜잭션에 씁니다. 출처의 버전(Artifact id, 또는 텍스트의 해시)이 같으면 건너뛰므로, touch는 아무것도 쓰지 않습니다.
- 배치와 purge 훅은 lock 하나를 씁니다. 배치는 lock을 잡은 뒤에 메인 DB를 읽습니다. 그래서 훅이 지운 것을 배치가 다시 쓰지 않습니다. 질의는 이 lock을 잡지 않습니다(아래 "질의 지연").
- 본문 읽기, 분석, 쓰기는 worker thread에서 합니다. 최대 본문(20,000블록, 8M자)을 색인하는 동안 이벤트 루프의 최대 지연은 0.009 s였습니다(로컬 합성, 시험 `test_indexing_the_largest_body_keeps_the_event_loop_answering_within_a_second`).
- `open_core`는 Core마다 purge 훅에 색인의 `forget`을 등록하고, 멈춘 Hub가 남긴 purge를 마치기 전에 등록합니다. 그래서 CLI가 연 Core도 색인을 지웁니다.
- Hub는 `HostConfig.search_every`(기본 2초)마다 `catch_up`을 부릅니다. 실패하면 로그를 남기고 다음 차례에 다시 합니다.

### 필터, 질의, 검색 화면 (#11 PR3, 2026-12-01)

**필터(`search/scope.py`, #11 계약 결정 4):** 질의할 때마다 메인 DB 스냅샷에서 `members(snap, Filter)`로 통과할 출처를 계산하고, 색인 질의를 그 출처로 좁힙니다(`docs.source IN json_each(?)`). 색인에는 과목·태그·날짜를 넣지 않으므로 Relation이 바뀌어도 재색인하지 않습니다.
- 구성원은 둘입니다. Item, 그리고 Blob의 holder(Attachment, 또는 `web_snapshot` Artifact가 가리키는 Capture). holder는 자기 파일명(Attachment)과 그 Blob의 추출 블록을 구성원으로 만듭니다.
- holder가 `about`인 곳은 자기 Relation이 닿는 곳입니다. Capture holder는 거기에 그 Capture의 Attachment들의 Relation이 닿는 곳을 더합니다. commit은 Attachment가 있는 Capture의 links를 Attachment에만 겁니다(A5). 그래서 스크린샷과 함께 공유한 링크의 스냅샷 본문은 스크린샷에 걸린 과목·태그에 속합니다(PR #107 리뷰).
- 규칙은 `RULES` 표 한 곳에 있고, 필터마다 Item용과 holder용이 짝입니다.
  - 과목: 그 과목 Item, `fields.course_id`가 그 과목인 Item, 그 과목이나 그 과목의 lecture_session에 `about`인 Item·holder.
  - 학기: 그 학기 Item, `fields.term_id`가 그 학기인 과목, 그 과목들에 속하는 것, 그 학기에 `about`인 것.
  - 태그: 그 Tag로 `tagged`된 Item, 그 Item에 `about`인 holder(한 단계).
  - kind: 그 kind의 Item. `file`이면 모든 holder.
  - 날짜: Item의 starts_at·due_at·lecture_session의 date, holder의 촬영 시각(Attachment의 `captured_at`, 없으면 Capture의 `created_at`)이 범위 안. instant는 Asia/Seoul의 local date로 셉니다(D11). 양 끝을 포함합니다. *(D35로 대체됨: Item의 날짜는 `agenda.days_of`의 각 구간(starts_at–ends_at, due_at, lecture_session의 date)이 범위와 겹치는 것입니다. 촬영 시각은 그대로입니다)*
- **여러 필터는 한 구성원이 모두 만족해야 통과합니다.** 공유 Blob은 holder 하나라도 과목에 닿으면 그 과목의 자료입니다. 그러나 "A 과목 + 3월 16일 이후"에는 A 과목으로 3월 2일에 받고 B 과목으로 9월에 다시 받은 Blob이 걸리지 않습니다. 버린 안: 필터마다 출처 집합을 따로 구해 교집합. 위 Blob이 holder 둘의 조건을 섞어 걸립니다.
- holder는 Capture 행이 있는 것만 셉니다(`holders`도 같은 SQL). 그래서 사라진 Capture의 스냅샷 Blob은 어떤 필터에도 걸리지 않습니다.

**결과 필터 `live`:** 색인이 찾았지만 메인 DB에 더는 없는 출처를 뺍니다. 휴지통의 Item, Capture가 없는 Attachment, Capture가 있는 holder가 하나도 없는 Blob입니다. follower가 아직 따라잡지 않은 2초 사이에도 보이지 않습니다. 뺀 만큼 다음 결과를 더 읽어 요청한 개수를 채웁니다. 필터가 없는 질의에도 적용합니다.

**질의 `SearchIndex.query(db, Query) -> Page`:** `Query.parse(text, filter=, limit=)`가 `plan_query`를 한 번 부릅니다(`QueryTooLong`을 냄). `Page`는 hits와 "더 있음"입니다.

**질의 지연:** 질의는 색인 파일에 연결을 따로 둡니다(`query_only`, `secure_delete=ON`). 쓰는 쪽(follower 배치, `forget`)의 lock을 잡지 않으므로 큰 배치나 `forget`의 optimize를 기다리지 않습니다. 질의마다 문장 하나를 끝까지 읽어 읽기 트랜잭션을 바로 닫습니다. 그래서 `forget`의 `wal_checkpoint(TRUNCATE)`가 질의 때문에 막히지 않습니다(`WalKept` 갈래는 PR2 시험이 지킴). 파일을 만들거나 지울 때는 읽는 쪽 lock도 잡고 읽는 연결을 닫습니다(Windows는 열린 파일을 지우지 못함).
- 측정(**로컬 합성**, WSL2 Linux x86_64):
  - 최대 본문(20,000블록, 8M자)을 색인하는 동안 질의 하나의 최대 대기: 고치기 전(질의가 쓰는 쪽 lock을 잡음) 2.14 s, 고친 뒤 0.011–0.029 s(SQLite 3.45.1, 5회), 0.043 s(3.50.4, 1회). 시험 `test_a_query_is_answered_while_a_batch_indexes_the_largest_body`가 0.5 s 상한을 지킵니다.
  - `search_bench.py` 코퍼스 100,000블록 색인에서 `forget`(optimize 포함 0.18–0.24 s) 동안 질의 하나의 최대 대기: 쓰는 쪽 lock을 잡으면 0.18–0.22 s, 따로 읽으면 0.000–0.014 s(두 빌드 각 3회). 그동안 질의 10–22개가 돌았고 `WalKept`는 한 번도 나지 않았습니다.
  - 실 DB 사본 기준 확인은 [사내] #67입니다.
- 버린 안: 배치를 본문 크기로 자르기. 본문 하나(한 Artifact의 블록 전부)는 한 트랜잭션이어야 버전과 문서가 맞으므로, 최대 본문 하나의 대기는 남습니다. optimize도 줄지 않습니다.

**검색 화면 `GET /search`(로컬 UI, admin 리스너만):** sync 리스너의 `/v1/search`는 없습니다(#11 계약 결정 9).
- 질의 문자열과 필터 파라미터(course, term, tag, kind, from, to)는 라우터에서 한 번 `Query`·`Filter`로 파싱합니다. id가 UUID가 아니거나, kind가 `[a-z][a-z_]*`가 아니거나, 날짜가 `YYYY-MM-DD`가 아니거나, from이 to보다 늦으면 400입니다. `QueryTooLong`도 400입니다.
- 결과마다 Item 화면, 원본 내려받기, Blob이면 그 원본들과 블록의 Locator를 글로 보여 줍니다. 한 화면은 50개까지입니다.
- snippet은 저장한 원문에서 Python으로 자릅니다(`search/snippet.py`). 원문을 `fold_original`로 접은 글에서 접은 질의 항을 찾고, 접은 글자마다 원문 위치를 기억해 원문 그대로 표시합니다("İ"처럼 접으면 두 글자가 되는 경우). 화면은 조각마다 HTML escape하고 찾은 곳만 `<mark>`로 감쌉니다.
  - 글자마다 접는 것은 첫 항이 든 2,048자 조각과 보여 줄 창뿐입니다. 조각마다 먼저 `fold_original`로 통째로 접어 항이 있는지 봅니다.
  - snippet은 메인 DB 읽기 thread(`db.read`) 밖의 worker thread에서 만듭니다. 그 thread는 하나뿐이고 기기 sync도 씁니다. 200,000자 블록 hit 50개에서 `db.read`가 붙잡힌 최대 시간은 고치기 전 3.79–3.85 s, 고친 뒤 0.000–0.001 s, 요청 전체는 0.25 s입니다(로컬 합성, SQLite 3.45.1, 5회, PR #107 리뷰).
  - 받아들인 한계: 한 글자씩 접으면 문맥을 보는 소문자화를 잃습니다. 그리스어 끝 "Σ"는 질의에서 "ς", 원문 글자에서 "σ"가 되어, 그 자리는 보이지만 표시되지 않습니다. 검색 자체는 글 전체를 접으므로 영향이 없습니다.

### 질문 (#11 PR4, 2026-12-06)

**질문 `qa.ask`와 화면 `GET·POST /ask`(로컬 UI, admin 리스너만):** #11 계약 결정 8을 #8의 gateway·정책·citations 위에 구현합니다. job runner를 거치지 않고, 요청 키 `qa:<uuid>`로 gateway를 부릅니다. 승인과 지출은 이 키로 셉니다.
- **근거는 검색이 고른 Artifact 블록만입니다.** 검색 결과 가운데 `part = block`인 hit의 출처(Blob)마다 현재 extraction(`artifacts.current_of`)을 읽고, 그 본문에서 block id로 블록을 다시 꺼냅니다. 색인은 cache이므로 보내는 글은 Hub가 가진 본문입니다. 본문에 그 블록이 없으면(색인이 뒤처짐) 뺍니다. Item 제목·본문과 파일명 hit는 정책도 Locator도 없어 근거가 아닙니다. *(D36으로 대체됨: Ask는 current extraction에 더해 transcript와 lecture_note 블록도 읽고 보냅니다.)*
- **찾을 낱말은 질문과 따로 받습니다(구현 세부).** 검색은 모든 낱말이 있어야 찾는데(AND), 질문 그대로는 "연결리스트의"처럼 조사가 붙은 낱말이 블록에 없어 아무것도 찾지 못하기 쉽습니다. 그래서 화면에 "Search for" 칸을 두고, 비우면 질문을 그대로 찾습니다. 버린 안: 질문을 OR로 찾기. 조사가 붙은 낱말은 bigram 구(phrase)가 되어 OR로도 찾지 못하고, 검색 화면과 결과가 달라집니다.
- **정책 거르기:** 블록마다 그 Artifact의 정책(`policy.effective_policy(snap, ["artifact:<id>"])`)을 계산하고, generate에 정한 provider가 받는 정책(`ProviderGateway.takes`)에 없으면 뺍니다. Hub 안 provider는 `local_only`·`cloud_allowed`, 밖이거나 정해지지 않았으면 `cloud_allowed`만 받습니다(닫힌 쪽). 정책을 추적하지 못한 Artifact는 뺍니다. "n개 제외"의 n은 읽은 hit(50개까지) 가운데 정책 때문에 뺀 블록 수입니다. 남은 블록 가운데 앞에서부터 8개, 블록마다 4,000자까지 프롬프트에 넣습니다. gateway는 보내기 직전에 입력 전체의 정책을 다시 판정합니다.
- **근거가 0이면** provider도 gateway도 부르지 않고 "자료에서 찾지 못함"으로 답합니다. audit log에 `provider_send`가 남지 않습니다.
- **인용:** 프롬프트는 블록마다 `citations.allowed`의 별칭 `[B:n]`을 붙입니다. 답의 표식마다 `citations.resolve`로 이번 프롬프트의 블록만 받아들입니다. 그 밖의 별칭과 모양이 어긋난 표식(`[B:9]`, `[B:1, B:2]`)은 **답에서 빼고, 뺀 수를 화면에 적습니다.** 답 전체를 거부하지 않습니다. 근거: 계약 할 일 4의 "틀린 block id 제거". 비용을 낸 답에서 확인된 인용은 쓸모가 있고, 뺀 표식은 화면이 밝힙니다. 받아들인 인용은 처음 인용한 순서로 1, 2, ...로 번호를 붙이고 파일과 위치를 보입니다.
  - 블록 본문과 질문 안의 별칭 꼴(`[B:`, `[ B :` 등)은 여는 괄호를 전각 `［`로 바꿔 넣습니다. 그래서 프롬프트의 별칭 표식은 Hub가 쓴 것뿐이고, 블록이 다른 블록의 별칭 줄을 흉내 낼 수 없습니다.
  - 모델이 쓴 각주 표식 `[^…]`은 답에서 빼고 뺀 수에 셉니다. 남은 `[^`는 `[ ^`로 띄웁니다. Note 본문의 `[^n]`은 "ref n이 근거"라는 인용 문법이므로 Hub가 확인한 인용에서만 만듭니다.
- **요청 키는 Hub가 만듭니다(PR #145 리뷰, 2026-12-06).** 묻기 화면은 키 대신 nonce를 그립니다. Hub는 `qa:<uuid>`를 nonce, NFC 질문, 찾을 낱말, 정규화한 필터의 HMAC(`AdminAuth.form_mac`, 프로세스마다 새로 뽑아 메모리에만 두는 비밀)에서 UUIDv4 모양으로 만듭니다. 그래서 **승인은 질문 하나와 화면에 보인 금액에만 걸립니다.** Back으로 되살린 폼에 다른 질문이나 필터를 넣어 보내면 키가 달라 다시 확인을 받습니다. Hub가 다시 시작하면 이전 화면의 키는 다른 키가 되어 확인을 다시 받습니다(닫힌 쪽). 버린 안: 키와 질문의 묶음을 Hub 표에 저장(migration과 정리 규칙이 늘어남), 승인 표에 질문 해시를 더하기(#8 approvals 계약을 바꿈).
- **확인과 예산:** `confirmation_required`·`budget_blocked`면 확인 화면이 `Estimate.to_json()`의 값과 `approve_usd`(이 키의 지금까지 지출 + 이번 추정)를 보이고, 아무것도 승인하지 않는 Cancel(묻기 화면으로)을 둡니다. 승인 POST는 같은 키로 gateway에 다시 물어, 거부의 kind가 폼의 `approval`과 같고 그 `approve_usd`가 폼 금액과 같을 때만(None은 None과만) `providers.approvals.approve`로 기록하고 같은 키로 다시 묻습니다. 맞지 않으면 새 확인 화면을, Hub가 거부하지 않은 질문이면 그 결과를 보이고 아무것도 승인하지 않습니다. 실패한 send 뒤 다시 물으면 지출에 그 send의 추정이 들어가므로 확인을 한 번 더 받고, 그 승인으로 진행합니다. `policy_blocked`는 이유만 보이고 끝납니다. generate의 route나 adapter가 없으면(`ProviderGateway.unset`) 검색하기 전에 그 이유와 설정 방법을 보이고 끝냅니다. 정책 탓 "n개 제외"나 "자료에서 찾지 못함"으로 가리지 않습니다. 키가 없는 `not_set_up`은 gateway가 판정하고 이유만 보입니다. 검색과 호출 사이에 purge로 Artifact나 본문이 사라지면 "자료가 바뀌었습니다. 다시 물어 주세요"(409)입니다. provider가 답하지 않으면(`ProviderFailed`) 같은 키로 다시 묻는 버튼을 보입니다. 승인 칸의 이름은 `approval`입니다(`kind`는 검색 필터).
- **답은 저장하지 않습니다.** "Note로 저장"은 답 화면이 그린 seed로 이름 붙인 note create 하나를 Mutation applier로 보냅니다. 제목은 질문, 본문은 답이고, 인용 n마다 본문에 `[^n]`, `fields.refs`에 `{key: "n", locators: 그 블록의 refs}`를 둡니다(#8 결정 5). 보내기 전에 `mutation/mutation`으로 검사합니다. 같은 화면에서 두 번 보내면 두 번째는 duplicate입니다.
  - 답 화면은 제목·본문·refs를 `form_mac`(purpose는 키와 다름)으로 서명해 폼에 싣고, `/ask/note`는 서명이 맞는 것만 저장합니다. 폼에서 refs나 본문을 바꾸면(답이 인용하지 않은 Locator, 중복 key, 맞지 않는 표식) 400입니다. 버린 안: 저장할 때 질문을 다시 보내 재구성(비용이 두 번).
  - **근거가 없는 답은 저장하지 않습니다.** 확인된 인용이 0개인 답은 "Hub가 확인한 근거가 없습니다" 경고와 함께 보이고 "Note로 저장"을 두지 않습니다(본문 완료 기준 "근거가 없으면 모른다고 응답").
- **잘린 답 (#66, 2026-12-22):** adapter는 답이 온전한지를 `Reply.cut`에 적습니다. 출력 상한, 내용 필터, 그 밖의 미완성을 가르고, provider가 끝냈다고 말하지 않은 답은 온전한 것으로 보지 않습니다. Ask와 기간 요약은 답 앞, 저장 폼 앞, 저장한 Note의 첫 줄에 잘렸다고 적습니다. 저절로 다시 보내지 않습니다. *(#228로 더함: 답에 `refusal`이나 끝나지 않은 메시지가 하나라도 있으면 온전한 답이 아닙니다. 사진 설명, 쪽 OCR, 강의 노트, 분류, 전사도 `Reply.cut`을 다루며 규칙은 D36에 있습니다.)*
  - **글 없는 답 (#228, 2026-12-22):** 출력 상한, 내용 필터, 거절로 글 없이 끝난 답은 실패가 아니라 답입니다. adapter가 빈 글과 이유, 실제 usage를 돌려주고, 화면이 이유를 말하며 저장 폼을 보이지 않습니다. `status: failed`와 모르는 이유의 빈 답은 provider 실패입니다.
  - **다시 묻기 (#228):** 잘리거나 글 없는 답의 **Ask again**은 질문·찾을 낱말·필터를 채운 `/ask`로 가는 링크입니다. 새 질문이라 확인과 예산이 처음처럼 걸립니다. 버린 안: 같은 키로 다시 보내는 단추(첫 승인이 두 번째 전송까지 덮음). provider 실패의 재시도 단추는 그대로입니다.
  - **잘린 근거 (#228):** 모델이 끝까지 읽지 못한 쪽이 근거이면 prompt의 그 블록 뒤에 뒤가 빠졌다고 적고, 인용 목록과 검색 결과도 그렇게 말합니다.
  - **문자 (#228):** 답의 NUL과 짝 없는 surrogate는 U+FFFD로 바꿉니다(`answers.storable`). 값을 치른 답이 저장이나 화면에서 사라지지 않게 하려는 것입니다.
- 시험은 `tests/test_qa.py`(가짜 provider)입니다.

---

## D28. 통합 Inbox와 Suggestion 검토 (#9, 2026-11-28)

**문제:** Suggestion은 D10부터 있었지만 검토하는 길이 없었습니다(#9).
- Inbox가 엔터티인지 계산값인지 정하지 않았습니다. Capture에 상태 필드를 둘 수 없습니다(D1).
- `propose`는 열린 피드 모양으로만 제안을 검사했고, 수락은 닫힌 create로 판정했습니다. 그래서 수락할 수 없는 제안이 open으로 저장되고, 수락하면 늘 `rejected{schema}`였습니다.
- 수락 결과에도 accepted Suggestion에도 만든 Item의 id가 없었습니다.
- fingerprint는 producer가 계산하게 되어 있었고, 키가 정해지지 않았습니다(D10).
- edits는 제안에 있는 키만 받아서(E22), 모델이 빠뜨린 열을 수락하면서 채울 수 없었습니다.

각 결정의 근거와 버린 안은 #9 본문의 "결정" 절에 있습니다.

**결정** (오케스트레이터 결정, 2026-11-28, 사용자가 결정을 위임). 앞 항목에서 이 결정과 어긋나는 문장에는 `D28로 대체됨`을 달았습니다.
- **Inbox는 계산값입니다(#9 결정 1).** Inbox = {state가 open인 Suggestion} ∪ {미분류 Capture}. 엔터티도 읽음·보관 상태도 없습니다.
  - 미분류 Capture: `capture:C`, C의 모든 Attachment A의 `attachment:A`, 그 Blob의 `blob:<A.blob_sha256>` 가운데 어느 것도 살아 있는 Relation의 `from`이나 `to`에 없는 Capture입니다. 규범은 DOMAIN-MODEL §4에 있습니다.
  - Relation type을 가리지 않습니다. 그래서 blob↔blob Relation(`rendition_of`, `supersedes`)도 분류하고, 같은 sha256 Blob을 공유하는 두 Capture는 그 Blob에 Relation이 닿으면 함께 빠집니다(D2).
  - 미분류에서 빠지는 길은 "항목으로 만들기"입니다. 클라이언트가 [create item, create relation item —evidence→ capture]를 한 배치로 보냅니다.
  - 버린 안: Inbox 엔터티, 읽음 상태(주인이 둘이 되고 기기 간 동기화가 필요함).
- **snooze는 두지 않습니다(#9 결정 2).** "나중에"는 open으로 두는 것입니다. `state`는 닫힌 enum이고(D20), Hub는 다시 알릴 수 없습니다(D19).
- **수정 후 수락(#9 결정 3·4):** `create_item`의 edits는 제안에 없던 사용자 열과 그 kind의 `fields.<key>`도 받고, Hub는 결과를 닫힌 create로 판정합니다. `patch_item`은 제안한 키로 제한합니다(새 키에는 CAS할 `from`이 없음). 수락하면서 kind를 바꾸지 않습니다.
  - 다른 kind로 만들기(오케스트레이터 결정, 2026-11-30): 지금 Hub UI에서 할 수 있는 것은 기각, 그리고 근거 Capture가 미분류일 때의 "항목으로 만들기"(필수 field가 없는 6종)입니다. 결정 4의 "dismiss + 미리 채운 create + evidence Relation"은 Item 생성·편집 화면과 함께 #10이 맡습니다. *(D35로 대체됨: Suggestion 화면의 **Make it as another kind**가 create와 evidence를 보낸 뒤 create가 applied이면 dismiss를 보냅니다)*
  - 비운 칸(오케스트레이터 결정, 2026-11-30): 수락 폼에서 비운 칸은 edits에서 빠지고 제안값이 남습니다. 수락으로 열을 지우는 기능은 두지 않습니다. 사용자가 확정한 값이 말없이 사라지는 것이 더 나쁘고, 열 지우기는 #10의 Item 편집 몫입니다.
  - 편집값 해석은 계약 타입으로 정합니다. 스키마가 글자(`type: string`, 또는 글자만으로 된 enum)로 정한 열·field는 친 그대로 글자입니다("301", "true"도 글자). 그 밖은 JSON으로 읽고, 읽히지 않으면 글자로 보내 적용기가 판정합니다.
    - JSON은 sync가 본문을 읽듯이 엄격하게 읽습니다(`loads_strict`, PR3 리뷰 3차). NaN·Infinity, double을 넘는 수, 외톨이 surrogate escape, 같은 멤버를 두 번 쓴 객체는 글자로 보냅니다. 파싱한 값의 중첩이 `REVIEW_JSON_DEPTH`(64)를 넘어도 글자로 보냅니다. 적용기의 검사가 그 깊이만큼 재귀하기 때문입니다. sync 경로의 같은 재귀는 #10의 메모입니다. *(D35: sync 경로는 400 아니면 rejected이고 500이 되지 않음을 시험으로 고정했습니다)*
  - 시각(D11): `starts_at`·`due_at`이 instant이면 Asia/Seoul 로컬 시각으로 보이고 `datetime-local`로 받아 UTC instant로 바꿉니다. 친 시각의 초 이하는 버리고, 그리던 값 그대로 두면 제안한 instant를 그대로 씁니다. 표시 시간대는 코드 상수 하나(`DISPLAY_ZONE`)이고 설정은 범위 밖입니다.
    - 화면은 계약의 instant 전부(0001–9999년)를 받습니다(PR3 리뷰 2차, 오케스트레이터 결정 2026-11-30). 1908년 4월 전 Asia/Seoul은 평균 태양시 +08:27:52이므로 오프셋을 초까지 보이고, 친 분을 그 오프셋으로 바꿔 UTC의 초를 남깁니다(구현자 선택). 그래서 친 분이 그대로 다시 보입니다.
    - Asia/Seoul로 바꾸면 10000년이 되는 instant(`9999-12-31T15:00:00.000Z` 이후)는 원문 그대로 보이고 글자 칸으로 고칩니다. instant가 되지 않는 입력(없는 날짜, 0001-01-01T00:00:00.000Z 이전이 되는 `0001-01-01T08:27`까지의 시각, 10000년 이후)은 글자 그대로 보내 적용기가 `schema`로 거부하므로 아무것도 쓰지 않고 열도 지우지 않습니다.
  - all_day(E13, PR3 리뷰 2차): all_day이면 `starts_at`·`due_at`은 local_date이므로 `{"date": …, "tz": …}` JSON 칸으로 그리고, 값이 없으면 빈 칸입니다. 어느 쪽으로 그릴지는 create_item이면 제안한 all_day, patch_item이면 그 patch가 바꾸는 all_day, 없으면 Item의 all_day로 정합니다. 수락 폼에서 all_day를 고쳐도 칸 모양은 그대로이고, 다른 모양의 날짜는 JSON 칸에 instant 글자나 local_date JSON으로 칩니다. *(D35로 더해짐: `2027-03-16`처럼 날짜만 치면 Asia/Seoul의 그날입니다)*
- **`created_item_id`(#9 결정 5):** Suggestion의 Hub 소유 열이고, `create_item` 수락 트랜잭션에서만 씁니다. 다른 기기는 이 열로 수락한 Item을 찾습니다. 버린 안: Item id 유도식 공개(다른 기기는 mutation_id를 모름).
- **fingerprint는 `propose`가 계산합니다(#9 결정 6, PR2 리뷰).** 시그니처는 `propose(tx, artifact_id, action, proposed, evidence, *, conflicts_with)`이고 producer는 정규화를 모릅니다. 값은 `[action, …키]`의 `canonical_json`을 sha256한 것입니다.
  - `create_item`: kind, 정렬한 evidence 앵커, 주 날짜(`due_at`, 없으면 `starts_at`), 정규화한 제목(NFC, casefold, 공백·구두점·형식 문자(Cf) 제거).
  - `patch_item`: item id와 set의 (키, to). `add_relation`: relation id. `carry_ink`: 두 PDF의 sha256(옛 판, 새 판, #17).
  - 키를 바꾸면 사용자가 결정한 fingerprint가 다시 열리므로 네 action의 값을 시험에 고정합니다.
  - 받아들이는 단점: 구두점만 다른 제목("C# lab"과 "C lab")은 같은 제안이 되고, 모델이 제목을 흔들면 기각한 것이 다시 열릴 수 있습니다. 실제 producer로 #8이 측정합니다. *(#8 PR7b가 Inbox 제안 producer를 더했고, 실제 자료로 재는 일은 [사내] #138 항목 12입니다, D36)*
- **"수락 가능" 판정은 하나입니다(#9 결정 12, PR2 리뷰).** `suggestions.accepted_write`가 수락이 쓸 클라이언트 Mutation을 내거나 None을 냅니다. `propose`는 edits 없이 묻고 None이면 저장하지 않고 거부합니다. accept는 edits를 넣어 묻고 None이면 `rejected{schema}`입니다.
  - 판정: 닫힌 Mutation으로 유효할 것, 이 Hub가 fields를 아는 kind일 것, `patch_item`이 대상 Item의 kind가 정의하지 않은 field에 값을 주지 않을 것(`to: null`은 받음).
  - `propose`는 이와 따로, purge가 지운 대상(`patch_item`의 Item, `add_relation`의 양 끝)도 evidence 앵커처럼 거부합니다. Hub에 아직 없는 대상과 휴지통의 Item은 저장합니다(올 수 있거나 복원할 수 있음).
  - **예외 하나: `carry_ink`(#17 결정 17).** 수락이 쓰는 것이 클라이언트 Mutation 하나가 아니라 여러 레이어의 복사라서, `accepted_write`가 Mutation 대신 `handwriting.Carry`(두 PDF)를 냅니다. 받을 수 있는지를 여기서 한 번 판정하는 것과, `suggestion.accept`가 같은 적용기를 거치는 것은 그대로입니다. 레이어 행은 `handwriting`만 씁니다. 버린 안: 쪽마다 제안 하나(Inbox를 채우고 일부만 옮겨질 수 있음), 새 client op(아무도 직접 보내지 않는 op를 세 언어에 더함).
- **새 Item kind 넷(#9 결정 8):** `event`, `announcement`, `opportunity`, `organization`. 분류 값은 닫힌 enum이 아니라 `^[a-z][a-z_]*$`와 examples이고, 날짜는 공통 열(opportunity는 starts_at=접수 시작, due_at=마감), 소속은 `organization_id` field입니다. `person`·`place`는 미룹니다.
- **producer(#9 결정 7):** 이 이슈는 검토 경로만 냅니다. 첫 실제 producer는 #8입니다. 시험은 Artifact를 기록하고 `propose`를 직접 부르므로 시험 전용 가짜 producer는 만들지 않았습니다.
- **`conflicts_with`: 수락 경로는 짝을 자동 기각하지 않습니다. 짝은 Hub producer 규칙이 정합니다(#9 결정 9, #8 PR7a에서 고침, D36).** UI가 쌍을 보여 주고 짝이 수락된 제안에 그렇다고 적습니다. 사용자는 [accept A, dismiss B]를 고릅니다. 짝은 `propose`가 같은 항목의 제안을 받을 때마다(아무것도 열지 않을 때도) 다른 날짜 제안끼리, 그리고 수락된 Item의 다른 시각 patch끼리 다시 씁니다. 수락된 짝은 남기고, 기각·superseded된 짝과 Hub에 없는 id는 어디서 온 id든 뺍니다. 그래서 짝이 수락됐다는 표시는 다음 다시 쓰기 뒤에도 남습니다(D36 "상충 짝", PR7a Fix 1·Fix 2).
  - 받아들인 이탈: Inbox의 일괄 결정은 고른 것 모두에 같은 결정을 보냅니다. [accept A, dismiss B]는 A의 Accept와 B의 Dismiss를 따로 눌러 두 번에 합니다.
- **근거 표시(#9 결정 10):** Locator를 글로 씁니다("p.2", "§ 2 › 채점 ¶4", "00:32:10–00:33:05")와 원본 Attachment 내려받기 링크입니다. 인용 문단 미리보기와 재생은 #8 뒤입니다.
- **검토 화면은 Hub 로컬 UI입니다(#9 결정 11).** Android는 #64, iPad는 #16입니다.
  - 모든 쓰기는 Hub 자신의 Device로 Mutation 적용기를 거칩니다. 일괄 결정은 원자적이지 않은 배치이고 행마다 결과를 보여 줍니다.
  - mutation_id와 폼이 만드는 Item·Tag의 id는 페이지를 그릴 때 hidden 필드로 정합니다. 두 번 보내면 `duplicate`입니다.
  - 같은 폼을 다른 값으로 다시 보내도(뒤로 가기) 적용기는 처음 결과를 돌려주므로, 화면은 이동하지 않고 "이미 보낸 폼"이라고 처음 결과와 함께 적고 처음 결과로 가는 링크를 줍니다. 이 화면이 "쓰지 않았다"고 적을 때는 실제로 아무것도 쓰지 않았습니다(PR3 리뷰 2차).
    - Tag 추가 폼은 Tag를 새로 만들지가 지금 있는 이름에 달려 있습니다. 그래서 폼의 Relation mutation_id가 적용기의 기록(`mutations.first_result`)에 있으면 아무것도 보내지 않습니다(PR3 리뷰 3차에서 Relation 하나로 판정). 처음에 같은 이름의 Tag를 다시 쓴 폼을 다른 이름으로 다시 보내도 Tag가 생기지 않습니다. 처음 보낸 것이 Tag create만 커밋하고 멈췄으면 다시 보낼 때 Relation이 그 Tag에 붙습니다.
    - 배치의 Mutation은 하나씩 따로 커밋되므로 보내기가 중간에 멈출 수 있습니다. 다시 보낸 배치의 일부만 duplicate이면 남은 것을 쓰고, 앞의 것과 새것이 모두 applied이면 끝난 것으로 Item 화면으로 갑니다. 하나라도 아니면 각 결과를 적습니다.
    - 받아들이는 단점(PR3 리뷰 3차): "항목으로 만들기"가 Item만 쓰고 멈춘 뒤 다른 kind·제목으로 다시 보내면, 남은 Relation만 쓰고 바꾼 내용은 버립니다. Item create는 같은 mutation_id라 처음 결과를 돌려받으므로 D4는 지킵니다.
    - Tag 빼기 폼은 같은 이름으로 Tag를 다시 더한 뒤 다시 보내도 duplicate이므로 다시 더한 Tag를 빼지 않습니다.
  - 폼의 글은 NFC, LF로 정규화합니다. 제안과 파일명은 모델과 파일에서 온 입력이므로 모두 escape합니다.
  - 고치지 않고 수락하면 값이 바뀌지 않아야 합니다. 그래서 칸 모양은 브라우저가 값을 바꾸는지로 정합니다(HTML 파싱과 "constructing the entry list"). HTML 파서는 CR과 CRLF를 LF로 바꾸고, input은 값에서 LF를 지웁니다. 그래서 정규화한 값에 LF가 있으면(외톨이 CR 포함) textarea로 그립니다. body는 줄을 칠 수 있도록 늘 textarea입니다.
  - NUL(PR3 리뷰 2차, 구현자 선택): HTML 파서는 속성 값과 textarea의 NUL을 U+FFFD로 바꾸므로 브라우저는 NUL을 보낼 수 없습니다. 읽기 전용으로 빼는 대신, 그린 값의 NUL을 U+FFFD로 바꾼 것과 같은 입력을 "그대로 둔 칸"으로 보고 edits에서 뺍니다. 칸을 고칠 수 있게 남기면서, 고치지 않은 수락은 NUL이 든 원래 값을 그대로 남깁니다. 받아들이는 단점: 그 칸의 다른 곳을 고치면 NUL은 화면에 보이던 U+FFFD로 저장되고, U+FFFD를 일부러 같은 자리에 친 것은 고치지 않은 것과 구별되지 않습니다.
  - `patch_item`은 각 키를 Item의 지금 값과 나란히 보입니다. 글 열(x-text)의 change는 `from` 대신 hash만 가지므로 Item을 읽습니다.
  - 미분류 Capture에서 "항목으로 만들기"는 fields가 필수 값을 요구하지 않는 kind(`announcement`, `course`, `event`, `note`, `opportunity`, `organization`)와 제목만 받습니다. 다른 kind는 장치나 수동 create로 만듭니다.
- **purge와 휴지통의 귀결(PR2 리뷰, PR3에서 정함):** 둘 다 결정 1의 규칙대로이고, UI가 사실을 적습니다.
  - Blob을 purge하면, 그 Blob의 evidence로 분류됐던 Capture가 Inbox로 돌아옵니다. 파일·url·메모가 모두 없는 Capture는 파일이 purge된 것이므로(commit은 셋 중 하나를 요구함) "파일이 purge되어 가져온 기록만 남았다"고 적습니다. 따로 거르지 않습니다.
  - Item을 휴지통에 넣어도 그 Relation이 살아 있으므로 Capture는 분류된 채로 남습니다. Item 화면이 그렇다고 적습니다.
- **Inbox 계산 비용(PR2 리뷰, PR3에서 잼):** `inbox.compute`는 매번 Relation 끝과 Attachment를 모두 읽습니다. 합성 시드로 로컬에서 잰 값은 Capture 1만·Relation 3만·Suggestion 1천에서 약 90 ms, Capture 5만·Relation 15만에서 약 460 ms입니다(`inbox.compute` 한 번, 개발 노트북). 한 사람의 대학 생활 규모에서는 앞쪽이므로 색인을 더하지 않고, 페이지는 각 부분의 앞 200개만 그리고 남은 수를 적습니다.

**결과:**
- 계약은 `schemas/item/fields/{event,announcement,opportunity,organization}.json`, Suggestion `created_item_id`, mutation `edits` 설명에 있습니다(#9 PR1).
- 코드는 `services/agent/src/campuslife_hub/`의 `suggestions.py`(`fingerprint`, `accepted_write`, `propose`, `accept`), `inbox.py`, `review_admin.py`(로컬 UI)에 있습니다.
- 운영 방법은 `services/agent/README.md`의 "Inbox와 Suggestion 검토"에 있습니다.
- 범위 밖: AI 분류·producer(#8), Android 검토 화면(#64), iPad(#16), 행사 끝 시각·reminders·Item 목록(#10) *(D35: Item 목록 화면은 만들지 않고, 날짜가 있는 것은 Planner, 전부는 검색(#11)이 대신합니다)*, 검색 색인(#11), 실제 브라우저로 사용자 Hub의 `/inbox` 확인(#14).

---

## D29. 문서 추출기: PDF·PPTX·DOCX·XLSX·CSV (#6, 2026-11-28 ~ 2026-11-30)

**문제:** D26의 프레임워크에는 형식별 추출기가 없었습니다(#6). 정해야 할 것이 여럿이었습니다.
- 어떤 라이브러리로 읽을지. FILE-INGESTION §5에는 AGPL이라 쓸 수 없는 PyMuPDF와 무거운 python-pptx·openpyxl이 후보로 남아 있었습니다.
- 블록 어휘. body.json examples는 heading·paragraph뿐이었고 payload 정의가 없었습니다. `sheet_range`는 `sheet`가 필수라 CSV를 가리킬 수 없었습니다.
- 암호화·손상·폭탄 입력이 어떤 outcome으로 끝나는지, 형식별 상한을 어디에 두는지.

각 결정의 근거와 버린 안은 #6 본문의 "결정", "세 추출기 이슈(#6·#7·#13) 공통 결정"과 PR별 결정 절에 있습니다.

**결정** (오케스트레이터 결정, 2026-11-28 ~ 2026-11-30, 사용자가 결정을 위임)
- **라이브러리(#6 결정 1·2, 공통 결정):**
  - PDF는 pypdfium2(5.15.2, BSD-3/Apache-2.0)입니다. AES·RC4를 자체로 풀고, #8의 OCR이 같은 엔진으로 쪽을 렌더링하므로 쪽 번호가 갈리지 않습니다. 버린 안: pypdf(AES에 네이티브 `cryptography`가 필요하고 렌더링을 못 함), pdfminer.six(`cryptography` 필수), PyMuPDF(AGPL). 받아들인 단점: 네이티브 코드라 메모리 손상이 날 수 있음(child 격리로 감쌈).
  - OOXML(DOCX·PPTX·XLSX)은 표준 라이브러리로 읽습니다(`extract/ooxml.py`, `safe_zip`·`safe_xml` 위). 버린 안: python-pptx·openpyxl(Pillow·lxml 등 무거운 의존성, 개발 정체, openpyxl은 수식과 캐시값을 한 번에 주지 못함).
  - CSV·TSV는 표준 `csv`이고, 구형 .doc·.ppt·.xls는 판별만 하고 추출기를 두지 않습니다(렌디션은 #59).
  - AGPL(PyMuPDF, pyhwp, pyhwp2)과 GPL(mutagen, pysrt)은 쓰지 않습니다.
- **관문(공통 결정, boundary):** 신뢰할 수 없는 형식은 관문 하나로만 들어갑니다. ZIP은 `safe_zip`, XML은 `safe_xml`(DOCTYPE과 expat 증폭은 `unsafe_input`, 그 밖의 파싱 오류는 `corrupt`), OLE는 `cfb`(olefile), PDF는 `pdf`(pypdfium2)입니다. 제3자 예외는 관문에서 outcome으로 바뀌고 `MemoryError`만 그대로 나갑니다. 시험(`test_extract_boundary.py`)이 import를 지킵니다.
- **블록 어휘(D20: examples가 규범 목록, #6 PR1):** `heading`(payload `{level}`), `paragraph`, `page`, `table`, `table_row`(payload `formulas{a1: 식}`), `table_header`, `notes`. warning에 `objects_skipped`를 더했습니다(`no_text_layer`는 #5부터 있음). `sheet_range.sheet`는 선택 멤버이고, 없으면 시트가 하나뿐인 구분자 파일입니다.
- **위치를 확신할 수 없으면 `document`(#6 결정 9, D13):** child 출력이 Locator 계약을 어기면 본문 전체가 Failed이므로, 틀린 시트 이름, 그리드 밖 행, 조각나거나 잘린 행은 `document` ref로 냅니다.
- **추출기별 상한(공통 결정, #6 PR2):** descriptor마다 상한 표가 있고 그 해시가 그 reader의 pipeline 버전에 들어갑니다(D26 "추출기별 상한"). 각 추출기의 기본값과 로컬 합성 측정은 그 모듈의 `LIMITS` docstring에 있습니다. 실제 강의 파일로 하는 확인은 #60([사내])입니다.
- **PPTX·DOCX·XLSX·CSV(#6 PR3):** 슬라이드는 `sldIdLst` 순서로 1부터 세고 숨김 슬라이드도 셉니다. 제목은 level 1 heading, 노트는 `notes`입니다. XLSX는 행마다 `table_row`이고, text는 캐시값을 탭으로 잇고 날짜 서식은 ISO로 바꾸며 display 서식은 재현하지 않습니다. CSV 구분자는 `,;\t|` 가운데 Sniffer가 고르고, 신고 MIME `application/vnd.ms-excel` + `.csv`는 형식 불일치로 보지 않습니다. 수식 개체(OMML)와 표·그림 이미지는 내지 않고 `objects_skipped`를 답니다. 매크로와 External 관계는 읽지도 가져오지도 않습니다.
- **PDF(#6 결정 4, PR4):**
  - 쪽마다 `page` 블록 하나이고, 블록은 그 쪽의 `pdf_page`를 가리킵니다. 쪽 번호는 PDFium이 세는 쪽 트리 순서로 1부터이고 인쇄된 쪽 레이블은 보지 않습니다. 쪽을 열고 번호를 매기는 규칙은 `extract/pdf.py`의 `open_pdf`·`Pdf.pages` 한 곳에 있고 #8이 그대로 씁니다.
  - 텍스트 층이 없는 쪽(쪽에도 form XObject 안에도 텍스트 객체가 없음)은 text 없는 블록과 `no_text_layer`입니다. 텍스트 층은 있는데 PDFium이 세는 글자가 없는 쪽은 text `""` 블록입니다. 쪽과 블록이 1:1로 대응합니다(PR1 리뷰). 표·이미지는 v1에서 추출하지 않습니다.
  - 열기 비밀번호가 빈 암호화 PDF와 권한 플래그만 있는 PDF는 열어서 읽습니다(모든 뷰어가 엶). 열기 비밀번호가 있으면 `password_required`, PDFium이 지원하지 않는 보안 처리기는 `unsupported`, 그 밖에 열리지 않는 파일(잘린 파일, PDFium의 쪽 수 한도를 넘는 쪽 트리 폭탄)은 `corrupt`입니다.
  - 쪽 하나라도 불러올 수 없으면 파일 전체가 `corrupt`입니다(PR4 구현자 판단). 그 쪽을 text 없는 블록으로 두면 "텍스트 층이 없음"이라는 틀린 말이 되고, 그 경우를 말할 warning 어휘가 없기 때문입니다. 버린 안: 그 쪽을 빼거나 거기서 partial로 멈추기(쪽 대응이 깨지거나 이유를 말할 warning이 없음).
  - ToUnicode가 Unicode가 아닌 값(외톨이 surrogate)을 내면 U+FFFD로 바꾸고 `replaced_characters`를 답니다. 그대로 두면 Hub가 본문 전체를 거절합니다.
  - 쪽 수 상한은 따로 두지 않습니다. 쪽마다 블록이 적어도 하나이므로 `max_blocks`(20,000)가 먼저 묶습니다. 근거(로컬 합성, 5회 중앙값): 쪽당 약 0.4 ms라 20,000쪽이 약 8 s로 `timeout_s` 안이고, 500쪽 합성 PDF는 0.23 s·상주 34 MiB·주소 공간 46 MiB, 쪽 트리 폭탄(100만 쪽)은 `max_blocks`에서 0.28 s에 partial로 멈춥니다. POSIX의 RLIMIT_AS 아래에서도 뜹니다(500쪽을 읽는 가장 작은 RLIMIT_AS 47 MiB, 시험은 512 MiB로 ubuntu CI에서 돎).
  - form 환경을 띄우지 않으므로 JavaScript가 돌지 않고 XFA를 읽지 않으며, PDFium은 파일 밖에서 아무것도 가져오지 않습니다(#6 결정 8).
  - PDFium은 할당이 `mem_bytes`를 넘어 실패하면 `MemoryError`를 내지 않고 child를 중단합니다(abort). Hub가 도는 Windows에서는 Job Object가 초과를 알리므로 job이 `unsafe_input`으로 끝납니다. POSIX에서는 RLIMIT_AS 아래에서 child가 시그널로 죽고, Hub는 이것을 진짜 crash와 가를 수 없습니다. 그래서 한 번 더 시도한 뒤 outcome 없이 Failed가 됩니다. 받아들인 단점입니다(PR4 리뷰, 오케스트레이터 결정). 버린 안: `running.py`가 RLIMIT_AS 아래의 시그널 사망을 `unsafe_input`으로 판정하기(crash와 가를 수 없고 #5 프레임워크를 바꿈).
- **child의 금지 모듈(PR4 리뷰, 오케스트레이터 결정):** child의 `main`은 reader를 싣기 전에 `sqlite3`·`_sqlite3`, `socket`·`_socket`, `ssl`·`_ssl`, `http.client`, `urllib.request`, `campuslife_contracts`를 `sys.modules`에서 막습니다(값 `None`, import하면 ImportError). C 확장까지 막는 것은 고수준 모듈을 건너뛴 직접 import도 같은 뜻으로 막기 위해서입니다(PR4 재리뷰). 그 전에 이미 실린 것이 있으면 child는 결과 없이 죽습니다. 막을 수는 있어도 내릴 수는 없기 때문입니다. 이 모듈들을 거쳐 import하는 표준 모듈(`importlib.metadata`, `email.utils`, `xml.sax.saxutils`, `asyncio`, `logging.handlers`)도 child에서 쓸 수 없습니다. 새 reader 라이브러리를 들일 때는 이것을 확인합니다. Windows의 `os`에는 `uname`이 없어서, pypdfium2가 부르는 `platform.system()`이 노드 이름을 얻으려고 `socket`을 import했습니다. 막아 두면 `platform`은 기본값으로 물러납니다. 결정 8을 시험의 단언이 아니라 구조로 지킵니다. 버린 안: import만 하고 쓰지 않는 socket을 허용하는 것(결정 8을 약하게 함), `platform`의 private uname 캐시를 미리 채우는 것(private API).
- **새 reader의 자동 계획(D26):** PR3의 reader 넷과 PR4의 `pdf`는 새로 생긴 `(job type, 형식)`이므로, 그것이 든 Hub의 첫 시작에서 이미 판별된 파일(PR4: 모든 PDF)이 계획됩니다. 같은 업데이트가 identify 규칙도 바꾸면(PR2의 `sniff.VERSION` 2) 기존 파일은 재처리해야 읽힙니다.

**결과:**
- 계약은 `schemas/artifact/body.json`(블록 어휘, payload), `extraction.json`(warning), `locator/locator.json`(`sheet_range.sheet` 선택)과 `HARNESS.md`에 있습니다(#6 PR1).
- 코드는 `services/agent/src/campuslife_hub/extract/`의 `document`(Outline), `safe_xml`, `cfb`, `ooxml`, `sheet`, `delimited`, `docx`, `pptx`, `xlsx`, `pdf`와 `extractors.ALL`에 있습니다. 시험용 파일은 시험이 만듭니다(`tests/office_files.py`, `tests/pdf_files.py`, `tests/cfb_writer.py`).
- 형식별 정책은 FILE-INGESTION §5·§6·§10, 운영 방법은 `services/agent/README.md`의 "파일 처리"가 적습니다.
- 범위 밖: 렌디션(#59), OCR과 인용(#8), PDF 표·이미지, 구형 Office 추출, display 서식, HWP·HWPX(#7), ZIP 멤버·미디어(#13), 실제 자료 확인(#60).

## D30. 링크 Capture의 웹 스냅샷과 html 추출기 (#63, 2026-11-28 ~ 2026-11-30)

**문제:** 링크로 수집한 Capture(`url`이 있는 Capture, "링크 Capture")의 공지·모집 글이 바뀌거나 사라지면 근거가 남지 않습니다. 페이지를 누가 가져와 보존하는지 정한 곳이 없었습니다(#9 grilling). Hub가 임의 URL을 가져오면 SSRF 위험이 있습니다. Hub 가까이에 127.0.0.1의 admin 포트(8731)와 tailnet 장치가 있기 때문입니다. `text/html` 추출기도 없었습니다.

각 결정의 근거와 버린 안은 #63 본문의 "계약서", "PR1(#75) 리뷰에서 넘어온 것", "PR2(#91) 리뷰에서 정한 것"에 있습니다.

**결정** (오케스트레이터 결정, 2026-11-28 ~ 2026-11-30, 사용자가 결정을 위임)
- **표현은 Artifact입니다(#63 결정 12·13, D1):**
  - Hub가 가져온 페이지는 `web_snapshot` Artifact입니다. subject는 `capture:<id>`, `content_blob`은 받은 본문 바이트 그대로이고, 입력 Blob이 없으므로 `input_hashes`는 빈 배열입니다. 가져온 시각은 `created_at`이고, `fetched{final_url, media_type}`에 리다이렉트 뒤 최종 URL과 매개변수를 뺀 media type을 둡니다. 200 응답만 저장하므로 상태 코드는 없습니다. 사용자가 준 URL은 Capture `url`에 그대로 남습니다.
  - 버린 안: Hub가 Capture에 Attachment(role `web_snapshot`)를 덧붙이는 안. Attachment 생성은 commit Mutation의 몫이고, 사용자 소유인 `cloud_policy`를 파이프라인이 처음 정하게 되며, 봉인된 Capture가 자랍니다.
  - 용어: `web_snapshot`은 세 곳에 씁니다. Attachment role은 클라이언트가 올린 사본, `artifact_type`은 Hub가 가져온 것(이 결정의 산출물), Locator kind는 근거 위치(#8)입니다.
- **주소 관문(`webfetch`, 결정 1·2, boundary):**
  - httpcore 네트워크 backend의 `connect_tcp`가 이름을 한 번 풀고, 받은 주소를 모두 거부 표로 판정하고, 판정한 주소로 연결합니다. SNI와 인증서 검증은 httpcore가 원래 host로 합니다. 해석과 연결이 한 호출이라 그 사이에 끼어들 틈이 없습니다.
  - 리다이렉트 hop마다 새 연결이므로 다시 풀고 다시 판정합니다. 두 번째 해석이 사설 주소를 주는 DNS rebinding도 표를 다시 만납니다. 답 가운데 하나라도 거부 주소면 전부 거부합니다.
  - 표는 데이터이고 `ipaddress.is_global`에 맡기지 않습니다. `is_global`은 멀티캐스트(224.0.0.1)와 loopback을 가리키는 NAT64(`64:ff9b::7f00:1`)를 global로 봅니다. IPv4는 0/8, 10/8, 100.64/10, 127/8, 169.254/16, 172.16/12, 192.0.0/24, 192.0.2/24, 192.88.99/24, 192.168/16, 198.18/15, 198.51.100/24, 203.0.113/24, 224/4, 240/4를 거부합니다. IPv6는 2000::/3만 허용하고 그 안의 2001::/23(Teredo 포함), 2001:db8::/32, 2002::/16(6to4)을 거부합니다. 그래서 loopback, IPv4-mapped, NAT64, ULA, link-local, 멀티캐스트가 빠지고, **tailnet 두 범위**(100.64.0.0/10, fd7a:115c:a1e0::/48)가 모두 막힙니다.
  - 받아들인 단점: httpcore 1.x API에 기댑니다. 학내 split-DNS가 사설 주소를 주는 사이트는 학내에서 실패합니다([사내] #72에서 확인).
  - 버린 안: httpx event hook(해석이 hook 뒤라 검사와 사용 사이에 틈), 호출자가 IP URL에 `sni_hostname`을 붙이는 안(호출하는 곳마다 되풀이).
- **URL 규칙(결정 3, PR2 리뷰), hop마다:**
  - http/https만 받고, userinfo가 있으면 `unsupported`입니다. 포트는 1–65535이고 Fetch 표준의 bad port만 거부합니다(학교 포털의 :8080·:8443은 받음).
  - host는 UTS46으로 매핑한 뒤, ASCII label은 브라우저처럼 그대로 둡니다(`r3---sn-…`, `foo-`, 밑줄). 비ASCII label만 IDNA2008로 바꿉니다(`faß.test`는 IDNA2003의 `fass.test`가 아니라 `xn--fa-hia.test`). 이모지·기호 label은 IDNA2008이 허용하지 않아 `unsupported`입니다. 이 점은 브라우저보다 엄격합니다. 주소 판정은 해석된 IP로 하므로 host 문자 규칙을 넓혀도 SSRF 면은 늘지 않습니다.
  - 숫자로 끝나는 host는 URL 표준대로 IPv4로 읽습니다(`2130706433`, `0x7f.1`, `127.1`, `0177.0.0.1`). 그래서 시스템 resolver가 무엇을 하든 표가 그 주소를 판정합니다.
- **요청(결정 4·5·6·14·16):**
  - 프록시를 쓰지 않고 환경 변수를 무시합니다. 이름으로 프록시를 거치면 주소 판정이 의미를 잃습니다. 배포 환경의 프록시 여부는 [사내] #72가 봅니다.
  - 리다이렉트는 20회까지 직접 따르고 GET만 씁니다. Referer는 보내지 않고 https→http는 허용합니다.
  - 요청 헤더는 `User-Agent: CampusLife-Hub/<ver>`(사용자를 식별하지 않음), `Accept`, `Accept-Encoding: identity`뿐입니다. 쿠키와 인증 헤더는 없습니다. identity가 아닌 `Content-Encoding`은 압축 폭탄을 막으려고 `unsupported`입니다. TLS는 `ssl.create_default_context()`입니다.
  - 하위 리소스(이미지, CSS, 스크립트)는 받지 않습니다. 근거 앵커는 Blob 하나이고(D13), 하위 요청마다 SSRF 면이 늘며, 추적 픽셀이 Hub IP를 알립니다. robots.txt는 보지 않습니다. 사용자가 연 URL 하나만 가져오고 링크를 따라가지 않기 때문입니다.
  - provider 호출이 아니므로(D8) gateway와 audit_log를 거치지 않습니다. job 행과 Artifact가 기록입니다.
- **상한과 outcome(결정 9·10):**
  - 허용 타입은 `text/html`, `application/xhtml+xml`, `text/plain`, `application/pdf`입니다. `application/octet-stream`으로 오는 PDF·HWP 링크는 거부됩니다(받아들인 단점).
  - 상한은 크기 32 MiB, 연결 10 s, 읽기 30 s, 전체 120 s이고 handler timeout은 전체 + 60 s입니다. 모두 측정하지 않은 여유값이고, 실측은 [사내] #72입니다.
  - URL 규칙 위반, 허용하지 않는 타입·인코딩은 `Failed(unsupported)`입니다. 거부 주소, 크기 초과, 리다이렉트 초과는 `Failed(unsafe_input)`입니다. DNS 실패, 연결 오류, timeout, 5xx, 408, 429는 재시도하고(오프라인이면 약 73분 뒤 failed), 그 밖의 4xx는 `Failed("http <code>")`입니다. Windows에서는 오프라인과 NXDOMAIN이 같은 오류라 DNS 실패를 일시 오류로 봅니다.
  - 기록 전에 scheme을 소문자로, 비ASCII를 percent-encode하고, media type을 소문자로 바꾸고 매개변수를 뺍니다. 그래도 계약에 맞지 않으면 `Failed(unsupported)`로 끝내고 재시도하지 않습니다(PR1 리뷰).
- **job과 수렴(결정 8·11, PR1·PR2 리뷰):**
  - `capture.ingest`의 planner가 `fetch.web_snapshot`을 계획합니다. subject는 `capture:<id>`, 입력 Blob은 없고, capture id는 params에 둡니다(`job_key`에 subject가 들어가지 않음). URL은 Capture에서 읽습니다. pipeline은 `web_snapshot-<v>+L<hash8>`입니다.
  - 수렴형입니다. Capture에 `web_snapshot` Artifact가 없고 그 스냅샷을 purge한 기록도 없을 때만 계획합니다. 스냅샷이 있으면 reprocess는 추출만 다시 합니다. purge한 페이지는 다시 가져오지 않고(D2, U2), purge는 아직 돌지 않은 fetch job도 취소합니다. handler는 받기 전과 기록 트랜잭션 안에서 이것을 다시 봅니다. 재시도 대기 중에 reprocess하거나 두 job이 동시에 돌아도 스냅샷이 둘 생기지 않습니다.
  - 주기적으로 다시 가져오지 않고, v1에는 "새로 가져오기"가 없습니다. 받아들인 단점: 바뀐 공지를 새로 받을 수 없습니다.
  - Hub 프로세스 안에서 async로 받습니다. 추출 child는 네트워크를 쓰지 못합니다. 본문은 `work/<job id>/`에 상한을 걸고 스트리밍한 뒤 Blob으로 저장하고, 파싱은 추출 child가 합니다.
  - 전역 `serve --no-web-snapshots`로 끕니다. 기본은 켬이고 autostart 인자에 들어갑니다(D23 선례). *(D44로 대체됨: `serve.json`에 들어가고 `--web-snapshots`로 한 번만 켤 수 있음)* Capture별 스위치는 닫힌 commit 입력을 바꿔야 해서 두지 않습니다. 받아들인 단점: 일회용 로그인·구독 해지 링크를 GET이 소비할 수 있습니다.
- **추출(결정 12·15, PR3):**
  - 스냅샷은 file pipeline의 계획 단위 `Source(sha256, attachment_id 없음, media_type)`입니다. identify와 refine을 Attachment처럼 거치고, 보낸 media type이 신고 MIME 자리에 섭니다.
  - html 추출기(`extract/html.py`)는 표준 `html.parser`로 child에서 읽습니다.
  - 문자셋은 text 추출기와 같은 `text.decode`로 정합니다. BOM → UTF-8(엄격) → CP949 → UTF-8(대체 문자와 `replaced_characters`) 순입니다. 처음 정한 결정 15는 "BOM → meta → UTF-8 → CP949"였는데, PR3 리뷰에서 meta 단계를 뺐습니다.
    - 이유: meta 단계가 결과를 바꾸는 경우는 meta가 EUC-KR이라 하는데 바이트가 UTF-8로도 유효할 때뿐입니다. meta가 없어도 UTF-8이 실패하면 CP949가 다음 차례이기 때문입니다. 그런데 그 경우는 거의 언제나 meta가 틀린 UTF-8 페이지입니다. 사이트를 UTF-8로 옮기면서 옛 `euc-kr` meta를 남기거나 주석 처리한 경로가 흔하고, 그러면 `마감 강의`가 경고 없이 깨진 글자로 읽혔습니다.
    - 근거(로컬 합성, 1회): 흔한 학사 단어 30개로 만든 CP949 문장(1·2·3·5·10단어 각 20,000개) 가운데 UTF-8로 엄격 디코드되는 것은 0개였습니다. 한글 음절 하나만 놓으면 11,172자 중 345자가 UTF-8로도 유효합니다. 반대로 UTF-8 한국어 문장(1~5단어)은 20,000개 중 1,783개가 CP949로도 엄격 디코드됩니다. 그래서 "UTF-8로 유효하면 UTF-8"이 meta보다 정확합니다.
    - 받아들인 단점: 한국어 밖의 레거시 문자셋(Latin-1, windows-1252, Shift_JIS 등)과 XHTML의 `<?xml encoding=…?>` 선언은 읽지 않습니다. 그런 페이지는 U+FFFD와 `replaced_characters`로 표시되거나, identify가 텍스트로 보지 않으면 읽는 추출기가 없습니다.
    - 버린 안: meta를 유지하되 주석은 무시하고 "UTF-8로 유효하면 UTF-8"을 앞에 두는 안(결과가 meta 없는 순서와 같아 코드만 남음), WHATWG 라벨 → codec 허용 표(관찰된 쓰임이 없음).
  - HTTP `Content-Type`의 charset은 PR2가 정규화하며 버리므로 추출기에 오지 않고, 계약을 넓혀 싣지도 않습니다. 추출기는 Blob 바이트와 params만 읽고, 같은 Blob·추출기·params가 job 하나이기 때문입니다(D2). EUC-KR로 보낸 페이지는 UTF-8이 실패한 뒤 CP949 차례에서 읽힙니다.
  - script·style의 글은 버리고, h1–h6는 그 수준의 heading이 되어 아래 블록의 `doc_path`를 이룹니다. 블록 요소의 시작과 끝이 문단을 끊고, `br`은 문단 안의 줄바꿈입니다. 한 줄(표에서는 한 셀) 안의 연속 공백은 사이에 인라인 요소가 있어도 공백 하나로 접힙니다. 버릴 요소, heading 수준, 끊는 요소는 표(`DROPPED`, `HEADINGS`, `BREAKS`)입니다.
  - HTML 표는 행마다 문단 블록 하나이고 셀은 탭으로 잇습니다. docx·pptx가 내는 `table` 블록과 다릅니다. 학교 사이트에 흔한 레이아웃용 중첩 표를 `table` 블록으로 내면 쓸모없는 표가 되기 때문입니다(PR3 리뷰). 버린 안: `Outline.table`로 표 블록 내기.
  - 정화와 boilerplate 제거는 하지 않습니다. 남기는 것은 텍스트이고 원본은 E18 방식으로만 내보내기 때문입니다. 받아들인 단점: 메뉴 문구도 색인됩니다.
  - `application/xhtml+xml`(`.xhtml`)을 형식 표의 텍스트 계열에 더했습니다. 그래야 XHTML로 온 스냅샷이 text 추출기가 아니라 html 추출기로 갑니다. 클라이언트가 올린 `.html`·`.htm` 파일도 같은 추출기로 읽습니다.
  - 새로 생긴 reader이므로, 그것이 든 Hub의 첫 시작에서 이미 판별된 HTML(스냅샷과 첨부)이 한 번 계획됩니다(D26). 이전 Hub가 `.xhtml` 첨부를 `text/plain`으로 보고 text 추출기로 읽었다면, 업그레이드 뒤 catch-up이 html extraction을 하나 더 만들고 text extraction도 남습니다. D26의 의미상 허용되며, 색인에서 중복을 처리하는 것은 #11의 몫입니다(PR3 리뷰).
- **동기화(결정 17):** Artifact 행 둘(web_snapshot, extraction)이 피드로 갑니다. 바이트는 필요할 때 `GET /v1/blobs/{sha}`로 받습니다(D3).

**결과:**
- 계약은 `schemas/artifact/artifact.json`(`fetched`, `input_hashes` minItems 0)과 `HARNESS.md`에 있습니다(PR1).
- 코드는 `services/agent/src/campuslife_hub/`의 `webfetch/`(관문, 거부 표, URL 규칙), `web_snapshots.py`(job, planner, 수렴), `extract/framework.py`(`Source`), `extract/html.py`에 있습니다. 시험은 127.0.0.1 시험 서버와 가짜 resolver·connector만 쓰고 실제 네트워크에 닿지 않습니다.
- 정책은 FILE-INGESTION §6·§10과 PRIVACY-SECURITY "웹 스냅샷", 운영 방법은 `services/agent/README.md`의 "웹 스냅샷"이 적습니다.
- 경계: 스냅샷의 유효 정책 입력은 subject Capture이고 `web_snapshot` Locator는 #8이 만듭니다. *(D36로 대체됨: #8 결정 12에 따라 스냅샷 extraction의 `doc_path` ref를 그대로 인용하고 `web_snapshot` Locator는 만들지 않습니다)* 색인 소속은 "스냅샷 Blob → Artifact의 subject Capture"입니다(#11). 스냅샷에는 Attachment가 없으므로 근거 표시는 `fetched.final_url`과 추출 텍스트로 하고, raw HTML을 JS가 켜진 WebView로 열지 않습니다(#9, #64, #16).
- 범위 밖: 프록시 지원([사내] #72 뒤 후속), "새로 가져오기", 하위 리소스, robots.txt, 주기적 재수집, boilerplate 제거, Capture별 스위치, 실제 네트워크 확인([사내] #72).

## D31. Office·HWP 문서의 PDF 렌디션: LibreOffice와 H2Orestart (#59, 2026-11-28 ~ 2026-11-30)

**문제:** iPad·Android 뷰어는 PDF만 그립니다(D12). PPTX·DOCX·XLSX, 구형 .ppt·.doc·.xls, HWP·HWPX를 열람용 PDF로 바꿀 변환기가 없었고, 어떤 도구를 어디서 돌릴지(O4의 렌디션 쪽)가 정해지지 않았습니다. LibreOffice의 내장 HWP 필터는 HWP 97("Hangul WP 97") 하나뿐이라 HWP 5와 HWPX를 읽지 못합니다. #59 본문은 변환기를 Hub 쪽에서 `isolate.run`으로 돌린다고 했는데, D26은 변환기도 child에서 돈다고 정했습니다.

각 결정의 근거와 버린 안은 #59 본문의 "계약서"와 "PR1(#95) 구현에서 정한 것", "PR1(#95) 리뷰에서 정한 것", "PR2(#96) 리뷰에서 정한 것"에 있습니다.

**결정** (오케스트레이터 결정, 2026-11-28 ~ 2026-11-30, 사용자가 결정을 위임)
- **도구:** LibreOffice headless(`soffice --convert-to pdf`)이고, HWP·HWPX는 LibreOffice 확장 H2Orestart(GPL-3.0, Java)로 읽습니다.
  - 둘 다 사용자가 설치하고 `serve --libreoffice PATH`로 soffice를 가리킵니다. Hub는 내려받거나 설치하지 않고 경로를 찾지도 않습니다(D23이 런타임 탐지를 버린 선례).
  - D29가 쓰지 않기로 한 AGPL·GPL은 Hub 프로세스에 들어오는 Python 라이브러리입니다. LibreOffice(MPL-2.0)와 H2Orestart는 Hub가 배포하지 않고 별도 프로그램으로 실행만 합니다.
- **soffice는 child 안에서 띄웁니다(결정 1).** 변환기 `render.libreoffice`·`render.libreoffice_hwp`도 다른 reader처럼 `extract.child`에서 돌고, `extract/office.py` 한 곳만 `subprocess`를 import합니다(AST 시험).
  - soffice는 child의 상한을 물려받습니다. POSIX에서는 child의 세션에 들어 timeout 때 함께 죽고 RLIMIT_AS를 받습니다. Windows에서는 이미 Job Object에 든 child가 띄우므로 띄운 뒤 Job에 넣는 경쟁이 없습니다(실제 확인은 #14).
  - 그래서 D26 child 경계 문장을 "child는 변환 도구 외의 프로세스를 띄우지 않는다"로 고쳤습니다.
  - soffice의 stderr는 `work/<job>/soffice.err`로 받고 stdout은 버립니다. 상속하면 child의 결과 JSON이 오염됩니다.
  - 버린 안: Hub 쪽 변환기. 렌디션 경로가 둘이 되고 Windows Job 경쟁을 그대로 맞습니다.
- **job마다 프로필과 입력 사본(결정 3·4):**
  - 프로필은 `work/<job>/profile`(`-env:UserInstallation`)이고 work 디렉터리와 함께 지웁니다. stale lock이 없고, 사용자가 연 데스크톱 LibreOffice로 작업이 넘어가지 않습니다.
  - 그 `registrymodifications.xcu`에 먼저 씁니다: 매크로 실행 끔(`DisableMacrosExecution`), `BlockUntrustedRefererLinks`, `DisableActiveContent`, Writer·Calc 링크 갱신 안 함, Calc OOXML 재계산 안 함. 실도구 CI가 여섯 항목 모두 설치된 LibreOffice의 스키마에 있는지 봅니다.
  - 입력은 `work/<job>/in/source<ext>` 사본입니다. lock 파일과 출력 이름이 Blob 저장소에 생기지 않고, Blob 파일의 속성을 나누지 않습니다.
  - 도구 env는 POSIX `HOME`·`TMPDIR`(work), Windows `SYSTEMROOT`·`WINDIR`·`TEMP`·`TMP`(work)뿐이고 `PATH`는 주지 않습니다. Hub의 env(토큰 등)는 새지 않습니다. 실도구 CI에서 `PATH` 없이 변환했습니다.
- **명령(결정 5):** `--headless --norestore --nolockcheck --nodefault --nologo -env:UserInstallation=<URI> --infilter=<필터> --convert-to pdf:<export>[:<JSON>] --outdir <work/out> <사본>`. 슬라이드는 `ExportHiddenSlides=true`로 숨김 슬라이드도 쪽이 되어 슬라이드 N이 N쪽입니다(실도구 CI: 숨김 하나가 든 세 장 덱이 3쪽, 옵션 없이 2쪽).
- **형식과 필터(결정 7·8):**
  - `libreoffice`: DOCX·PPTX·XLSX와 구형 DOC·PPT·XLS. 구형 필터는 "MS Word 97"·"MS PowerPoint 97"·"MS Excel 97"입니다. 구형 파일은 VBA를 담을 수 있으므로 위 매크로 차단이 전제입니다.
  - `libreoffice_hwp`: HWP(5)·HWPX. 필터는 H2Orestart의 `Hwp2002_Reader` 하나입니다.
  - `--infilter`는 필터 이름이어야 합니다. soffice는 자기에게 없는 필터 이름의 `--infilter`를 버리고 형식을 스스로 판별합니다(LibreOffice 소스 `TypeDetection::queryTypeByDescriptor`). 그래서 계약서가 H2Orestart README에서 옮긴 `Hwp2002_File`(H2Orestart의 type 이름)이 아니라 filter 이름 `Hwp2002_Reader`를 씁니다(PR3 구현). 실도구 CI가 `libreoffice`의 필터 이름이 모두 설치된 LibreOffice에 있는지 봅니다. `Hwp2002_Reader`는 실제 H2Orestart 설치에서 [사내] #60이 확인합니다.
  - 같은 이유로, H2Orestart가 없는 soffice에 HWP를 넘기지 않는 것은 강제 필터가 아니라 등록 조건(아래 probe)입니다. 강제 필터는 H2Orestart가 있을 때 내장 HWP 97 필터 대신 H2Orestart를 고르게 합니다.
  - 형식 표(`formats.py`)는 바꾸지 않았습니다. refine이 descriptor의 `accepts`만으로 .hwp·.hwpx·.ppt 등을 고릅니다.
- **설정과 probe(결정 2·7):**
  - Hub가 시작할 때 soffice에 `--version`을 한 번 묻습니다. 이어서 soffice와 같은 폴더의 unopkg(`soffice.exe`면 `unopkg.exe`)에 `list --shared`를 묻습니다. 둘 다 변환과 같은 상한(isolate, 1 GiB)과 env로, probe만의 임시 프로필에서 돕니다. 시간 한도 60 s는 측정하지 않은 값입니다.
  - soffice가 답하지 않으면(시작할 수 없음, exit≠0, 버전 없음, 시간 초과, Hub가 쓸 수 없는 버전) 두 변환기 모두 등록하지 않습니다. H2Orestart(`ebandal.libreoffice.H2Orestart`) 확장 자신이 `is registered: yes`와 버전으로 나열되지 않으면 `libreoffice_hwp`만 등록하지 않습니다. 확장 자신의 줄은 `Identifier:` 바로 아래 단계의 줄뿐입니다. `bundled Packages` 아래 하위 항목은 저마다 `is registered`를 찍으므로 보지 않습니다. 하위 항목이 엇갈려 일부만 등록된 확장은 `unknown`이고, 준비되지 않은 것으로 봅니다(PR3 리뷰).
  - 결과는 registry의 도구 줄 둘(`libreoffice`, `h2orestart`)이고, `/api/status`의 `tools`, `campuslife-hub status`, 로컬 UI Captures 화면(준비되지 않은 것만)에 보입니다. probe가 어떻게 실패해도 Hub 기동은 막지 않습니다.
  - 전제: H2Orestart는 모든 사용자용(`--shared`)으로 설치합니다. job 프로필은 늘 새것이라 한 사용자에게만 설치한 확장은 변환에 보이지 않습니다. H2Orestart는 Java이므로 JRE가 있어야 하는데, probe는 JRE를 확인하지 않습니다. JRE가 없으면 HWP job이 실패로 끝납니다.
  - 설정을 바꾸거나 LibreOffice·H2Orestart를 설치·업그레이드하면 Hub를 다시 시작해야 반영됩니다. 다시 시작하면 새로 생긴 변환기가 이미 가진 파일을 렌디션합니다(D26 새 reader 자동 계획). 실행 중에 soffice가 사라지면 job마다 `blocked`(`needs_conversion`)이고, 고친 뒤 Retry로 풉니다.
  - 버린 안: 변환기를 늘 등록하고 job마다 blocked로 두는 안. "도구 없음" 하나를 blocked 행 N개가 나눠 갖습니다.
- **결과 매핑(결정 6, S4 하나):**

  | 경우 | 결과 |
  |---|---|
  | 도구를 시작할 수 없음(ENOENT·EACCES·ENOEXEC, Windows `winerror` 193) | blocked `needs_conversion` |
  | exit 0인데 온전한 PDF 없음(`%PDF-` 머리, 마지막 1 KiB의 `%%EOF`, symlink 아님) | failed `unsupported` + stderr 꼬리 200자 |
  | exit≠0 | crash, 한 번 더 시도한 뒤 failed |
  | 시간 초과 | failed `unsafe_input` |
  | 메모리 초과 | Windows는 failed `unsafe_input`. POSIX는 soffice가 RLIMIT_AS로 exit≠0하므로 crash와 같음(받아들인 차이, D29의 PDFium과 같음) |

  `unsupported`는 손상과 암호를 가르지 않습니다(받아들인 단점).
- **pipeline 버전(결정 10):** `libreoffice-1_<LibreOffice 버전>+L<상한 해시>`, `libreoffice_hwp-1_<LibreOffice 버전>_h2orestart_<H2Orestart 버전>+L<상한 해시>`. 설치 경로는 넣지 않습니다.
  - LibreOffice나 H2Orestart를 업그레이드하면 버전이 바뀌지만, 이미 렌디션한 파일은 자동으로 다시 만들지 않습니다. 같은 (job type, 형식)이라 새 reader가 아니기 때문이고, 다시 만드는 것은 재처리 때입니다(D26 결정 5). 옛 렌디션은 남습니다.
- **정책(결정 11):** provider 호출이 아니므로 gateway·`audit_log`를 거치지 않고 `blocked` 자료에도 합니다(D8). job 행과 rendition Artifact가 기록입니다.
- **남은 위험:** child의 금지 모듈(D29)은 Python child의 네트워크만 막습니다. soffice는 별도 프로그램이므로 그 네트워크는 막지 못합니다. 위 프로필 설정이 링크 갱신과 매크로·액티브 콘텐츠를 끄지만, 문서가 가리키는 원격 자원을 soffice가 여는 경로가 모두 닫혔다고 확인하지는 않았습니다(PRIVACY-SECURITY "문서 렌디션").
- **상한(결정 9):** `office.LIMITS` 120 s / 1 GiB이고 측정하지 않은 값입니다. 실제 강의 파일의 비용은 [사내] #60이 잽니다.
- **실도구 CI(결정 12):** ubuntu job이 apt의 LibreOffice(26.2.7.3)로 `pytest -m libreoffice`를 돌립니다.
  - 보이는 것: JSON export 옵션, 숨김 슬라이드를 포함한 쪽 수, 프로필 격리(기본 프로필 `HOME/.config/libreoffice`가 생기지 않음), RLIMIT_AS 아래 기동, 설정 항목과 필터 이름이 설치본에 있음, soffice가 저장한 구형 .doc·.ppt·.xls의 렌디션, unopkg 호출.
  - 보이지 않는 것: Windows Job 상속(#14), H2Orestart와 JRE, Windows에서 `soffice.exe`와 `soffice.com` 가운데 무엇을 가리켜야 probe가 버전을 읽는지([사내] #60).
- 운영 중에 쪽 수를 검사하지 않습니다(결정 14). job 사이에 결합이 생기므로 CI가 맡습니다.

**결과:**
- 코드는 `services/agent/src/campuslife_hub/extract/office.py`(변환), `extract/extractors.py`(`libreoffice`, `libreoffice_hwp`), `office_tool.py`(probe), `pipelines.py`, `cli.py`(`serve --libreoffice`)에 있습니다. 가짜 도구 시험은 `tests/fake_soffice.py`, 실도구 시험은 `tests/test_libreoffice.py`입니다.
- 준비물과 운영은 `services/agent/README.md`, 형식·상한은 FILE-INGESTION §5·§10, 남은 위험은 PRIVACY-SECURITY가 적습니다.
- 범위 밖: Windows 경로 자동 탐지, 운영 중 쪽 수 검사, blocked 일괄 Retry, Android·iPad 열람(#76, #16), pin된 렌디션의 우선 표시(#17), HWP 텍스트 추출(#7), 실제 설치와 충실도 확인([사내] #60).

## D32. HWP·HWPX 추출기 (#7, 2026-11-28 ~ 2026-12-01)

**문제:** 국내 강의안·공지·행정 문서는 HWP 5 바이너리와 HWPX로 옵니다. D31로 열람용 렌디션은 생겼지만, 텍스트 추출 도구(O4의 HWP 추출 쪽)는 정해지지 않았습니다. 정해야 할 것은 다섯 가지였습니다.
- 무엇으로 읽을지.
- 어떤 블록을 낼지.
- 암호·배포용·DRM·손상·폭탄 입력이 어떤 outcome으로 끝나는지.
- 작은 파일이 child의 메모리 상한에 닿지 않게 하는 방법.
- 추출이 렌디션과 다른 내용을 읽지 않게 하는 방법.

각 결정의 근거와 버린 안은 #7 본문에 있습니다. 해당 절은 "계약서", "세 추출기 이슈(#6·#7·#13) 공통 결정", "경계 추가", "PR1(#98) 리뷰에서 정한 것", "PR2(#99) 리뷰에서 정한 것"입니다.

**검토한 안 (O4의 HWP 추출 쪽):** 기준은 세 가지였습니다. 합성 fixture에서 한글·표·각주·수식을 보존하는지, 라이선스, Windows 설치 난이도입니다. 다른 후보는 라이선스·설치·Python 버전 관문에서 탈락했으므로 보존률은 재지 않았습니다. 채택한 reader의 보존은 시험 생성기의 합성 파일로만 확인했고, 실제 한컴 저장본은 [사내] #60입니다.

| 안 | 판단 |
|---|---|
| pyhwp, pyhwp2 | AGPLv3+라 쓰지 않음(D29) |
| libhwp | wheel이 cp311까지만 있고, 소스 빌드에는 Rust 도구가 필요해 Hub(Python ≥ 3.12)의 wheel 설치에 맞지 않음. 마지막 릴리스 2022-11 |
| python-hwpx | `lxml<7,>=4.9`에 의존해 `safe_xml` 관문(D29) 밖에서 XML을 파싱하게 됨. 버린 이유는 이것 하나임. 7.0.x는 HWP 5.0도 같은 API로 열어 HWPX로 저장하지만, 암호·배포용 HWP는 지원하지 않음(PyPI) |
| 한컴오피스 COM 자동화 | 한컴 설치가 필요하고 Windows 전용이라 CI에서 돌릴 수 없음. 별도 프로그램을 띄움 |
| H2Orestart 렌디션(D31) PDF에서 읽기 | 추출의 입력은 Blob과 params뿐이라는 결정에 어긋남(출처: #7 본문 "세 추출기 이슈 공통 결정"의 렌디션 항목). LibreOffice와 JRE도 있어야 함 |
| **표준 라이브러리 + olefile로 직접 읽기(채택)** | 새 의존성이 없음(olefile 0.47은 BSD·순수 Python이고 #6의 `cfb` 관문이 이미 씀). Windows에 따로 설치할 것이 없고, CI(ubuntu·windows)에서 돎. 아래 블록을 시험 생성기의 합성 파일로 검증함 |

**결정** (오케스트레이터 결정, 2026-11-28 ~ 2026-12-01, 사용자가 결정을 위임)
- **HWPX(#7 결정 1, `extract/hwpx.py`):**
  - 읽는 길은 `open_zip` → `Contents/content.hpf`의 spine 순서 → 파트마다 `safe_xml` 스트리밍입니다. DOCTYPE은 확장하기 전에 `unsafe_input`입니다.
  - `META-INF/manifest.xml`에 encryption-data가 있으면 `password_required`이고, 다른 것을 대신 읽지 않습니다. manifest는 spine보다 먼저 봅니다(PR1 리뷰: 암호화된 `content.hpf`를 먼저 열면 `corrupt`로 끝남).
  - spine이 없거나, 패키지에 없는 항목이나 파트를 가리키거나, 구역이 하나도 없으면 `corrupt`입니다.
  - spine에서 반복되는 idref는 한 번만 읽습니다(PR1 리뷰). 같은 파트를 여러 번 풀면 `zip_max_total_bytes`를 우회하고 블록이 중복되기 때문입니다. 버린 안: `corrupt`로 거부. 사용자가 얻는 것이 없습니다.
  - 대소문자만 다른 멤버 이름이 둘이면, 정확히 일치하는 이름이 있어도 `corrupt`입니다(PR1 리뷰).
    - 근거: 어느 멤버를 읽느냐가 렌디션(D31)과 갈릴 수 있습니다.
    - 버린 안: 정확히 일치하는 이름을 먼저 찾기. 겹침을 보지 않게 되어 그 위험이 남습니다.
- **HWP 5(#7 결정 2, `extract/hwp.py`):** 레코드 배치(FileHeader 비트, DocInfo·구역 record의 필드 위치)는 공개 스펙(한글 문서 파일 형식 5.0)과 합성 파일 기준이고, 실제 한컴 저장본으로 하는 확인은 [사내] #60입니다. 읽는 길은 `cfb` 관문 → FileHeader → DocInfo → BodyText 구역입니다.
  - **항목 수:** 상한은 `HwpLimits.cfb_max_entries` 10,000이고, 넘으면 `unsafe_input`입니다.
    - 근거: olefile은 스트림을 찾을 때 그 storage의 항목을 차례로 훑습니다. 그래서 구역을 모두 읽는 비용이 항목 수의 제곱에 비례합니다.
    - 측정(로컬 합성): 10,000 항목은 4.10 s [4.06-4.11]입니다. 상한을 풀면 25,000 항목이 20.03 s [19.63-20.41]에 `max_blocks`에서 멈춥니다.
  - **대소문자 겹침:** 경로가 대소문자만 다른 항목이 둘이면 `corrupt`입니다. CFB는 둘을 한 이름으로 보므로, 렌디션이 어느 쪽을 읽을지 알 수 없습니다(HWPX 멤버 이름과 같은 원칙).
  - **버전:** FileHeader의 서명과 버전 5를 봅니다. 다른 버전은 `unsupported`입니다. 버전 3을 적은 CFB와 버전 6도 마찬가지입니다.
  - **보호 비트 순서:** 공개 스펙에 따라 다음처럼 처리합니다. 비트의 실제 뜻은 실제 저장본으로 [사내] #60이 확인합니다.
    - DRM(bit 4)·인증서 DRM(bit 10)·인증서 암호화(bit 8)를 먼저 보고, 이들은 `unsupported`입니다. 어떤 비밀번호로도 열리지 않으므로 비밀번호를 묻는 것은 틀린 안내이기 때문입니다.
    - 그다음 암호(bit 1)와 배포용(bit 2)을 보고, 둘 다 `password_required`입니다. 둘의 구분은 job error 사유에 남습니다.
    - `PrvText`(미리 보기 텍스트)로 대신 읽지 않습니다(우회 금지).
    - 받아들인 단점: 배포용 문서는 뷰어에서 열리므로 "암호 필요"가 어색합니다.
  - **구역 개수(PR2 리뷰):** DocInfo의 첫 DOCUMENT_PROPERTIES record의 첫 UINT16이 구역 개수입니다(한글 문서 파일 형식 5.0). `BodyText/Section0`…`Section{n-1}`을 그 순서로 읽고, 다른 스트림은 읽지 않습니다.
    - 선언하지 않은 `Section7`, 앞에 0이 붙은 `Section00`은 읽지 않습니다.
    - 선언한 구역이 없거나 개수가 0이면 `corrupt`입니다. DOCUMENT_PROPERTIES가 없거나 2바이트보다 짧은 경우도 개수 0으로 봅니다.
    - 근거: 렌디션(H2Orestart의 hwplib)도 구역 개수만큼 읽는 것으로 압니다. 추출과 렌디션이 다른 구역을 읽지 않게 합니다. 렌디션이 실제로 그렇게 읽는지는 [사내] #60이 확인합니다.
    - 버린 안: 이름이 `Section<숫자>`인 스트림을 모두 숫자 순서로 읽기.
  - **압축 해제:** 압축 비트가 서 있으면 각 스트림을 raw deflate로 풉니다. 이 추출기 상한 표의 ZIP 상한을 그대로 씁니다. 스트림 하나는 `zip_max_member_bytes`·`zip_max_ratio`, 읽은 스트림의 합계는 압축하지 않은 문서도 `zip_max_total_bytes`이고, 넘으면 `unsafe_input`입니다.
    - 풀리지 않는 스트림은 `corrupt`입니다.
    - deflate 끝 블록 전에 끝나는 스트림도 `corrupt`입니다. 잘린 스트림을 끝까지 읽은 것처럼 내지 않기 위해서입니다.
    - 받아들인 위험: 한컴 저장본이 끝 블록 없이 끝나는 일이 있다면 그 파일은 거부됩니다. 확인은 [사내] #60입니다.
  - **record:** 길이가 스트림을 넘는 record는 `corrupt`입니다. 문단 글은 UTF-16이고, 짝 없는 surrogate는 U+FFFD와 `replaced_characters`입니다.
  - **메모리(PR2 리뷰, PR1 리뷰와 같은 종류):** 작은 파일이 child의 1 GiB를 넘지 않게 합니다.
    - 제어 문자 없는 긴 PARA_TEXT는 남은 글자 수까지만 디코드하고, surrogate 쌍은 자르지 않습니다. 고치기 전에는 1.7 MB 파일이 1 GiB를 넘었습니다(로컬 합성).
    - 문단 모양은 문단이 가리킬 수 있는 `0xFFFF`번까지만 보관합니다. PARA_HEADER가 모양 번호를 16비트로 담기 때문입니다. 고치기 전에는 0.7 MB 파일이 1 GiB를 넘었습니다(로컬 합성).
    - record는 복사하지 않고 풀린 스트림의 view로 넘깁니다. 출력은 같고 record마다 사본을 만들지 않습니다.
- **`cfb` 관문(#7 PR2, #6 PR2의 "선언된 크기만 상한과 견줌"을 좁힘):** olefile이 오류 없이 넘기던 세 경우를 `corrupt`로 둡니다.
  - 파일보다 큰 크기를 선언한 스트림. FAT 고리가 그 크기까지 같은 sector를 되풀이해 읽히는 경우입니다.
  - 선언보다 짧게 돌아온 스트림. 범위 밖 sector나 잘린 파일입니다.
  - 파일보다 큰 Root Entry 크기. mini stream이 거기에 들어 있습니다.

  판별(identify)은 디렉터리만 읽으므로 이 검사를 거치지 않습니다.
- **블록(#7 결정 3, PR1 리뷰):** HWPX와 HWP는 같은 배치 규칙(`extract/flow.py`)을 씁니다. 위치는 모두 `doc_path`(heading_path, block_index)이고 새 Locator kind는 없습니다. HWP는 쪽 나눔을 저장하지 않기 때문입니다.
  - **heading:** 문단 모양에 개요 수준이 있을 때만 heading입니다(D13). HWPX는 `hh:heading type=OUTLINE`, HWP는 PARA_SHAPE의 개요 머리를 봅니다. 글자 크기나 "1." 같은 패턴으로 추정하지 않습니다. 받아들인 단점: 개요 스타일이 없는 공지는 heading_path가 비고 block_index만 남습니다.
  - **paragraph:** 문단 글에 탭·줄바꿈·하이픈과 두 가지 고정 빈칸을 씁니다. 자동 번호는 합성하지 않습니다.
  - **table:** #6의 정의를 씁니다. 칸은 주소대로 놓고, 병합 칸은 왼쪽 위에 씁니다. 열은 `MAX_COLUMNS` 256까지이고, 그 밖 주소의 칸은 열을 더하지 않습니다.
    - 행 보관 상한(PR1 리뷰): 행을 표 폭만큼 미리 만들지 않고 탭으로 이은 줄로 보관합니다. 출력이 `max_text_chars`를 넘는 행에서 더 보관하지 않습니다. 고치기 전에는 빈 행 하나가 256칸이 되어 252 KiB 합성 파일이 1 GiB를 넘었습니다(로컬 합성, 리뷰어 측정).
  - **footnote·equation(새 블록 type):** `footnote`는 각주·미주이고, 문단을 줄바꿈으로 잇습니다. `equation`은 한컴 수식 스크립트 텍스트입니다.
    - 둘 다 앵커한 문단과, 그 문단에서 먼저 시작한 것(표, 글상자, 캡션, 다른 각주·수식) 뒤에 놓입니다. 그래서 한 문단에 앵커한 것들은 그 문단 바로 뒤에 시작한 순서대로 놓입니다. 표 칸 안에 앵커했으면 그 표 뒤에 놓입니다.
  - **글상자와 캡션:** 글상자와 표·그림 캡션은 문단마다 paragraph 블록으로 냅니다(PR1 리뷰). 강의 자료의 "표 1. …"은 사용자가 찾는 텍스트이기 때문입니다. 버린 안: 빼고 문서에 적기.
  - **빼는 것:** 머리말·꼬리말·숨은 설명·필드 지시문은 담은 것째로 뺍니다. 그림·OLE·차트·동영상은 블록 없이 `objects_skipped`로 남깁니다.
  - 버린 안: 칸마다 블록과 `doc_path.cell`. 블록 수가 폭증하고 Locator 계약이 바뀝니다.
- **판별(#6 PR2 경계 추가, PR2 리뷰):** `sniff`는 CFB 루트 항목을 대소문자 없이 비교합니다(MS-CFB의 이름 비교와 같음). 그래서 `FILEHEADER`로 쓴 HWP도 HWP입니다.
  - **`sniff.VERSION`은 2를 유지합니다.**
    - 근거: 판별이 바뀌는 입력은 루트 항목을 정규형이 아닌 대소문자로 쓴 파일뿐이고, 한컴·Office는 그렇게 쓰지 않습니다. #6 PR2가 사람이 일부러 만들지 않으면 생기지 않는 판별 변화에 버전을 유지한 선례(D26 "추출기별 상한")와 같습니다.
    - 올렸다면 업그레이드 뒤 catch-up이 옛 identify로 판별된 HWP를 훑지 않았을 것입니다(D26 "새 reader 자동 계획"). 이미 가진 HWP를 새 추출기가 자동으로 읽지 못했고, 모든 형식의 기존 Attachment가 "처리 규칙이 바뀌었다"는 사실을 보였을 것입니다. PR2 리뷰가 이것을 재현했습니다(`QUEUED 0`).
    - 받아들인 단점: 정규형이 아닌 대소문자의 HWP를 이미 CFB로 판별한 Hub에서는, 그 파일을 재처리해야 HWP로 읽힙니다.
    - 버린 안: 올리고 `reprocess --all`을 안내하기.
  - **새 reader의 자동 계획(D26):** `hwpx`·`hwp`는 새로 생긴 `(job type, 형식)`입니다. 그래서 그것이 든 Hub의 첫 시작에서 이미 판별된 HWPX·HWP가 계획됩니다. 업그레이드 시험이 VERSION 2를 고정한 이전 Hub에서 이 경로를 봅니다.
- **HWP 3.x는 지원하지 않습니다(#7 결정 5).**
  - 실제 HWP 3 파일은 CFB가 아닙니다. 그래서 identify에서 `application/octet-stream`으로 판별되고, 읽는 추출기도 렌디션도 없습니다. identify job만 남고 extract·render job은 없습니다. 로컬 UI는 그 파일에 두 사실, `its name or declared type says another kind of file than its bytes, which are application/octet-stream`와 `no extractor reads application/octet-stream`를 보입니다(화면 문구는 영어, `extract/framework.py`).
  - 버전 3을 적은 CFB는 `unsupported`이고, job error 사유(영어)가 `… only HWP 5: save it as HWPX and add it again`으로 같은 안내를 합니다.
  - 안내: 한글에서 HWPX로 저장해 다시 넣습니다(`services/agent/README.md` "파일 처리").
- **상한(measure):** `hwpx`는 기본 `Limits`를, `hwp`는 기본값에 `cfb_max_entries`만 더한 `HwpLimits`를 씁니다. 측정은 각 모듈의 `LIMITS` docstring에 있고, 로컬 Linux, CPython 3.12, 실제 child, 합성 입력, 5회 중앙값입니다.
  - 가장 큰 메모리는 HWPX의 251 MiB XML 표가 525 MiB, HWP의 1.33억 자 문단이 529 MiB, `zip_max_member_bytes` 가까이 풀리는 248 MiB 구역이 518 MiB입니다.
  - HWP는 구역을 통째로 푼 뒤 record를 읽으므로 `zip_max_member_bytes`와 `mem_bytes`가 함께 갑니다.
  - 실제 강의 파일의 크기·비율은 [사내] #60입니다.
- **실제 파일로만 확인할 해석은 [사내] #60에 넘깁니다.**
  - HWPX: `hp:switch`, `hh:heading level="0"` = 개요 1, head 파트의 적용 범위, `zip_max_ratio`, 캡션 모양.
  - HWP: 보호 비트(암호 bit 1, 배포용 bit 2, DRM bit 4, 인증서 DRM bit 10, 인증서 암호화 bit 8)와 bit 13(개인 정보 보안 문서), deflate 끝 블록, 개요 수준 비트 25–27의 0 기준, 칸 주소 offset 8, EQEDIT 스크립트 offset 4, 구역 개수 위치.
  - 둘 다: H2Orestart 렌디션과 같은 구역·멤버를 읽는지.

**결과:**
- 계약은 `schemas/artifact/body.json`(`footnote`·`equation`)과 `HARNESS.md`의 "Artifact 본문"에 있습니다(#7 PR1).
- 코드는 `services/agent/src/campuslife_hub/extract/` 아래에 있습니다.
  - 추출기: `hwpx`, `hwp`(`HwpLimits`).
  - 공통 흐름: `flow`.
  - 관문과 판별: `cfb`(크기 검사), `sniff`(대소문자 없는 루트 항목).
  - 등록: `extractors.ALL`.
- 시험용 파일은 시험이 만듭니다(`tests/hwp_files.py`, `tests/cfb_writer.py`의 mini stream과 FAT 손상). 바이너리는 커밋하지 않습니다(S16). #14의 "합성 HWPX fixture"는 이 생성 함수로 대신합니다.
- 형식별 정책은 FILE-INGESTION §3·§5·§6·§10에, 운영 방법은 `services/agent/README.md`의 "파일 처리"에 있습니다.
- 범위 밖: 렌디션(D31), HWP 3.x, 그림 OCR(#8), 칸 단위 인용, 실제 자료 확인([사내] #60).

---

## D33. 가져온 오디오·비디오·자막·소스 코드·압축 파일의 Locator와 블록 어휘 (#13, 2026-11-28 ~ 2026-12-01)

**문제:** #13은 ZIP, 소스 코드, Jupyter Notebook, 오디오·비디오 파일, 자막 파일을 extraction 본문으로 읽습니다. 그런데 계약에는 그 위치와 내용을 적을 자리가 없었습니다.
- `media_time`은 `capture`가 필수였습니다. 그래서 사용자가 가져온 영상·음성 파일이나 자막 파일(Blob)의 시각을 가리킬 수 없었습니다. extraction 규칙 `block_anchor`는 `capture`가 든 ref를 거부하므로, 추출 블록이 시각을 인용할 길도 없었습니다.
- 소스 코드의 줄 범위와 ZIP 안의 멤버를 가리키는 kind가 없었습니다.
- 블록 type과 warning code에 이 형식들의 어휘가 없었고, 컨테이너 정보(길이·트랙)를 담을 payload도 없었습니다.

각 결정의 근거와 버린 안은 #13 본문의 "계약서"(결정 2·9)와 "세 추출기 이슈(#6·#7·#13) 공통 결정"에 있습니다. 이 항목은 계약(#13 PR1)과 추출기(PR2–PR4)의 결정을 적습니다.

**검토한 안:**
- **ZIP 멤버 위치를 kind 공통 멤버 `member`로 둡니다:** 버렸습니다. `member`를 모르는 클라이언트는 그 위치를 ZIP 바깥 원본의 위치로 조용히 잘못 보여 주기 때문입니다.
- **새 kind `archive_member`를 둡니다(채택):** 모르는 클라이언트는 모르는 kind를 문서 수준 근거로 보여 줍니다(D20). 틀린 위치를 보이지 않습니다.

**결정** (오케스트레이터 결정 2026-11-28, #13 PR1에서 계약으로 고정)
- **`media_time` 앵커:** `capture`나 `blob` 가운데 **정확히 하나**를 가집니다. 둘 다 있거나 둘 다 없으면 스키마가 거부합니다(`oneOf`, invalid fixture `media_time_with_both_anchors`·`media_time_without_anchor`).
  - `capture`이면 지금처럼 Capture 녹음 타임라인(D15)입니다.
  - `blob`이면 그 Blob 자신의 타임라인을 처음부터 잽니다. 오디오·비디오 파일이면 그 파일의 시각이고, 자막 파일이면 자막이 큐에 적은 시각입니다.
  - extraction 규칙 `block_anchor`는 그대로입니다. 모든 ref의 `blob`이 본문의 `blob`이고 `capture`가 없어야 합니다. 그래서 추출 블록의 `media_time`은 `blob` 앵커만 씁니다. Hub는 이것을 다시 구현하지 않고 `validate()`로 판정합니다.
  - D13·E17의 `media_time` 문장을 대체합니다. invalid fixture `media_time_by_blob`은 valid로 옮겼습니다.
- **새 kind `line_range{blob, start_line, end_line}`:** 텍스트 파일(소스 코드 등)의 줄 범위이고 양 끝을 포함합니다. 줄은 디코드한 텍스트에서 1부터 세고, LF·CR LF·CR만 줄을 끝냅니다. `start_line` ≤ `end_line`입니다(규칙 `range_order`).
  - 이 정의는 `str.splitlines`, Hub의 `document.LINE_BREAK`, Swift `.newlines`와 다릅니다. 그것들은 VT·FF·U+001C–U+001E·U+0085·U+2028·U+2029에서도 줄을 끊지만, 이 정의는 끊지 않습니다.
  - 근거(#13 PR1 리뷰): `ast`의 lineno와 Kotlin `lines()`가 이 정의와 같습니다. form feed나 U+2028이 든 소스를 splitlines로 세면 줄 번호가 편집기와 어긋나 밀립니다. 버린 안: splitlines 의미.
- **새 kind `archive_member{blob, member:[경로…]}`:** `blob`은 압축 파일이고 `member`는 그 안의 멤버 경로입니다. 폴더는 `/`로 나눕니다. 압축 파일 안의 압축 파일에 든 멤버는 바깥 경로 뒤에 안쪽 경로를 잇습니다. 멤버 안의 위치는 이 kind에 아직 없고, 나중에 멤버를 더해 넓힙니다(additive).
  - **이름 규칙(#13 PR1 리뷰):** 경로는 Hub가 디코드한 이름을 NFC로 바꾸고(D20 U2), 제어 문자(U+0000–U+001F, U+007F–U+009F)를 U+FFFD로 바꾼 것입니다. 스키마가 제어 문자를 거부합니다(invalid `archive_member_with_nul`·`archive_member_with_line_feed`). *(#13 PR2 리뷰로 넓힘: Hub는 줄·문단 구분자(U+2028·U+2029)와 양방향 서식 문자(U+202A–U+202E, U+2066–U+2069)도 U+FFFD로 바꿉니다. `device/pair_request.json`의 `$defs/one_line`이 막는 범위와 같습니다. `\`는 플랫폼과 상관없이 `/`로 바꿉니다. 스키마는 제어 문자만 거부하는 채로 둡니다)*
  - 이 규칙을 거친 경로가 두 멤버에서 같아지면, 원래 이름이 겹칠 때와 같은 outcome인 `unsafe_input`입니다. 지금 `safe_zip`은 같은 이름이 두 번 나오면 `unsafe_input`(`member … is listed twice`, `extract/safe_zip.py`의 `_check`)을 냅니다.
  - **구현(#13 PR2):** `safe_zip`이 이 규칙의 유일한 구현입니다.
    - 다시 디코드하는 것은 이름이 헤더 바이트에서 왔을 때뿐입니다. UTF-8 플래그(0x800)가 있는 이름과, zipfile이 Info-ZIP Unicode Path 필드(0x7075, 버전 1, 헤더 이름 바이트의 CRC가 맞음)로 읽은 이름은 그대로 씁니다.
    - 그 밖의 이름은 원 바이트(`orig_filename`을 CP437로 되돌린 것, 첫 NUL 앞까지)를 UTF-8 → CP949 순서로 엄격히 디코드합니다. 둘 다 실패하면 zipfile이 CP437로 읽은 이름입니다. UTF-8을 먼저 하는 근거는 #13 본문 "PR2(#102) 구현 보고에서 정한 것"에 있습니다. 둘 다로 디코드되는 바이트는 UTF-8로 읽습니다(시험이 고정).
    - 그 결과의 `\`를 `/`로, NFC로 바꾸고, 위 범위의 문자를 U+FFFD로 바꾼 것이 `Member.display`입니다. `Member.name`은 멤버를 읽는 zipfile 키로 남습니다.
    - 빈 `display`(빈 이름, NUL로 시작하는 이름)와 겹치는 `display`는 `unsafe_input`입니다. 원래 이름의 중복도 같은 검사에 걸리고, identify(names_only)에서도 같습니다.
    - 플래그가 있는 이름은 다시 디코드하지 않습니다. 그 문자가 CP437로 CP949 바이트가 되더라도(`░í` → `가`) 플래그대로 읽습니다.
    - 근거: Locator 하나가 멤버 둘을 가리키면 안 되고, `archive_listing`은 한 줄에 멤버 하나입니다. #7의 대소문자 겹침 → `corrupt`와 같은 축입니다.
    - 버린 안: 겹치는 이름을 `document`로 인용하기. 출처가 모호해집니다.
  - `member`에는 `safe_zip`을 통과한 경로만 들어갑니다. `..` 부분, `/`·`\`로 시작하는 절대 경로, 드라이브 문자(`C:`)는 `safe_zip`이 `unsafe_input`으로 거부합니다.
- **노트북의 위치:** `doc_path`입니다. markdown 셀의 heading이 `heading_path`가 됩니다. 새 kind를 두지 않습니다.
- **블록 type(D20: examples가 규범 목록):**
  - `code`: 소스 파일·구조화 텍스트(JSON, XML, YAML)·노트북 셀의 한 부분입니다. 실행하지 않고 읽기만 합니다. ref는 보통 `line_range`이고, 노트북은 `doc_path`입니다.
  - `cue`: 자막 큐 하나(SRT, VTT, SMI)입니다. 큐의 줄을 LF로 잇습니다. ref는 보통 자막 파일의 `media_time`(큐의 시작에서 끝까지)입니다.
  - `archive_listing`: 압축 파일의 멤버 경로(`archive_member`와 같은 경로)를 압축 파일 순서대로 한 줄에 하나씩 적습니다. 안쪽 압축 파일의 멤버는 `member` 배열 순서대로, 바깥부터 적습니다. *(#13 PR4로 정함: 경로는 ` › `(공백, U+203A, 공백)로 잇고, 안쪽 압축 파일의 줄 바로 뒤에 적습니다. payload `{executables?}`가 실행 파일인 줄을 담습니다. 아래 "archive·media 추출기")* 블록 상한을 넘으면 `table`처럼 줄 사이에서 여러 블록으로 나눕니다. ref는 보통 압축 파일의 `document`입니다. 멤버에서 읽은 블록은 그 멤버를 `archive_member`로 인용합니다.
  - `media_info`: 오디오·비디오 파일의 컨테이너가 적은 정보입니다. ref는 보통 `document`입니다.
- **`media_info` payload `{duration_ms?, tracks[]}`:**
  - `tracks`는 필수이고, 컨테이너 순서이며 비어 있을 수 있습니다.
  - `duration_ms`는 컨테이너가 적은 길이(0 이상)입니다. 컨테이너가 적지 않았거나 읽을 수 없으면(fragmented MP4의 mvhd 0, timescale 0) 없습니다. 트랙의 `duration_ms`와 같은 규칙입니다(#13 PR1 리뷰).
    - 근거: 필수로 두면 길이를 모르는 파일에 남는 길이 둘뿐입니다. 거짓 `0`을 쓰면 클라이언트가 00:00:00을 보이고, payload를 통째로 빼면 트랙 정보를 잃습니다.
    - 버린 안: 필수로 두고 길이를 모르면 `corrupt`. 재생되는 파일을 실패로 만듭니다.
  - 트랙 컨테이너가 없는 파일 트랙 컨테이너가 없는 파일(MP3, AAC, WAV)은 오디오 트랙 하나입니다.
  - 트랙은 열린 객체 `{type, codec?, duration_ms?, language?, sample_rate?, channels?, width?, height?}`입니다. 파일이 적지 않은 멤버는 없습니다.
    - 근거: MP4의 mdhd·stsd와 tinytag가 그대로 주는 값만 골랐습니다. #8이 STT·프레임 job을 고를 때 쓰는 것은 `type`이고, 나머지는 사용자에게 보이는 사실입니다.
    - 버린 안: 멤버를 정하지 않고 열린 객체만 두기. PR4와 클라이언트가 같은 이름을 쓸 근거가 없어집니다.
  - `type`은 열린 값(`audio`, `video`, `subtitle`)입니다. 오디오만 든 파일인지는 이름이 아니라 트랙으로 판단합니다. handler가 이 셋이 아닌 트랙(MP4의 tmcd·hint·meta)은 내지 않습니다. 열린 값이므로 나중에 type을 더할 수 있습니다.
  - `language`는 ISO 639-2/T 소문자 세 글자이고(MP4 mdhd와 같음), `und`(미정)와 MOV의 숫자 언어 코드이면 없습니다.
    - 근거: `und`는 값이 없는 것과 같은 뜻이라, 클라이언트가 "und"를 언어로 보이지 않게 합니다. 버린 안: `und`를 그대로 두기.
  - `codec`은 컨테이너가 부르는 이름(MP4 sample entry의 네 글자 코드 `mp4a`, `avc1` 등)입니다. 출력 가능한 ASCII만 받고 양 끝 공백은 trim합니다. 출력 가능한 ASCII가 아니면 없습니다.
  - payload가 있으면 이 모양을 검사합니다. heading처럼 payload 자체는 필수가 아닙니다(#6 PR1 선례).
    - 근거: payload 검사는 block_type마다 "있으면 모양을 본다" 한 가지 규칙입니다(`payload_of_type`). 버린 안: `media_info`만 payload 필수. block_type별 규칙이 하나 더 생기고 heading·table_row와 어긋납니다.
  - 전사와 프레임은 추출이 아니므로 이 블록에 없습니다(#8).
- **warning code:** `syntax_error`(소스나 구조화 텍스트가 파싱되지 않아 구조 없이 줄로 읽음), `outputs_skipped`(노트북 셀 출력을 뺌), `member_unreadable`(압축 파일 멤버를 읽지 못해 목록에만 둠, 본문은 partial), `malformed_cues`(시각을 읽지 못한 자막 큐를 뺌).
- **받아들인 단점:** 알려진 Locator 갈래(`oneOf`)가 늘어 블록당 검증 비용이 늘 수 있습니다. #13 PR4가 로컬 합성 입력으로 다시 재서 상한 docstring에 적습니다. 이 PR은 수치를 주장하지 않습니다. *(#13 PR4가 잼, 로컬 합성 블록 2,000·20,000개를 `bodies.extraction`으로 5회: `doc_path` 블록당 0.92 ms, `line_range` 1.48 ms, `archive_member` 1.43 ms, `document` 1.48 ms, `media_time` 1.26 ms. 새 kind는 약 1.6배이고, `line_range` 블록 20,000개가 29.6 s로 handler 여유 60 s 안이라 `max_blocks`는 그대로입니다. 수치는 `limits.py` docstring에 있습니다)*
- **첫 배포 전 변경:** `media_time`의 `capture` 필수를 푸는 것은 깨는 변경이 아닙니다. 하지만 둘 다 든 값을 거부하는 것은 깨는 변경이라 첫 클라이언트 배포(D20) 전에 넣습니다. 클라이언트는 Locator를 JSON으로 보존하므로(#3 결정 3) 앱 모델은 바뀌지 않습니다.
- **code·notebook·subtitles 추출기(#13 PR3 구현자 결정):** 근거와 측정은 각 모듈 docstring(`extract/code.py`·`notebook.py`·`subtitles.py`)에 있습니다.
  - `line_range`와 자막 큐의 줄은 `extract/lines.py` 한 곳에서 셉니다(LF·CR LF·CR). `code`와 `subtitles`가 이것을 씁니다. `notebook`의 markdown 셀은 `line_range`를 내지 않으므로 text 추출기가 Markdown 파일을 읽는 방식(`str.splitlines`)을 그대로 씁니다.
  - `code`: Python은 `ast`로 최상위 def·class(데코레이터 포함)마다 단위 하나이고, 나머지 줄과 다른 언어는 빈 줄로 끊은 줄 묶음입니다. 단위는 줄 사이에서 `max_block_lines`(200)와 `max_block_text_chars`로 나누고, 그보다 긴 한 줄은 그 줄만으로 여러 블록이 됩니다.
    - `ast`가 파싱하지 못하는 Python(SyntaxError, NUL, VT, 괄호 중첩, 재귀 한계, 파서 스택 넘침의 MemoryError)은 `syntax_error`와 함께 줄 묶음으로 읽습니다. 결과는 `ok`이고 partial이 아닙니다. 내용은 다 읽었기 때문입니다.
    - `max_parse_chars`(256 Ki 글자)보다 긴 Python은 warning 없이 줄 묶음으로 읽습니다. 근거: 트리가 글자당 최대 약 950바이트라(로컬 합성 측정) 백만 글자면 `mem_bytes`를 넘습니다. 버린 안: 큰 파일을 `unsafe_input`으로 끝내기. 읽을 수 있는 소스를 잃습니다.
    - 받아들인 단점: 결과만 보고는 그 파일이 구조(def·class 단위) 없이 읽혔는지 구별할 수 없습니다. warning을 더하지 않은 근거: 새 warning 코드는 계약 변경이고, 첫 배포 전이라 필요해지면 나중에 additive로 더할 수 있습니다(PR3 리뷰 결정).
    - JSON·XML·YAML은 파싱하지 않고 줄 묶음으로 읽습니다. 그래서 json 중첩 폭탄은 이 추출기에 위험이 아닙니다.
  - `notebook`: nbformat 4 이상과 nbformat 3(worksheets, heading 셀)을 읽습니다. 셀 출력과 첨부는 내용과 상관없이 빼고, 출력이 있었으면 `outputs_skipped`를 답니다. 둘은 `json.loads`의 `object_hook`으로 셀마다 파싱되는 즉시 버립니다. 여러 셀의 출력이 한꺼번에 메모리에 있지 않게 하기 위해서입니다.
    - JSON이 아니거나, 재귀 한계를 넘게 중첩됐거나, 노트북 모양이 아니면(`source`가 문자열이나 문자열 리스트가 아님, heading `level`이 리스트나 객체) `corrupt`입니다. corrupt 사유에 인용하는 값은 80글자로 자릅니다.
    - JSON 이스케이프로 쓴 lone surrogate는 U+FFFD로 바꾸고 `replaced_characters`를 답니다. child가 결과를 UTF-8로 쓰지 못해 crash하지 않게 하기 위해서입니다.
    - heading 셀은 줄바꿈과 줄 구분자를 공백으로 바꾼 한 줄입니다. level이 1–6의 정수가 아니면 1입니다.
    - notebook `input_max_bytes`는 48 MiB입니다. 파일을 통째로 파싱하므로, 최악 모양(한 셀의 짧은 문자열 리스트, 파일 바이트의 약 16배)이 `mem_bytes` 안에 들게 낮췄습니다. 수치(로컬 합성, 실제 child)는 `notebook.LIMITS` docstring에 있습니다. 받아들인 단점: 48 MiB가 넘는 노트북(출력 이미지가 많은 것 등)은 읽지 않습니다.
    - 받아들인 단점(PR3 재리뷰 결정): minify한 빽빽한 객체·배열 JSON(`[{},{},…]`·`[[],…]`, 파일 바이트의 21–25배)은 48 MiB 안에서도 메모리가 모자라 `unsafe_input`으로 끝납니다. 이것을 `metadata`에 담으면 유효한 노트북입니다. 상한을 더 낮추지 않은 근거: 정상 노트북을 잃고, 넘는 경우의 결과는 crash가 아니라 깨끗한 `unsafe_input`입니다.
  - `subtitles`: SRT와 WebVTT는 한 파서로 읽습니다. SAMI 큐는 SYNC부터 다음 SYNC까지이고, 끝 시각은 Start를 읽을 수 있는 다음 SYNC의 시각입니다(없으면 시작과 같음). 줄은 `<br>`에서만 바뀝니다. 태그는 빼고, 세미콜론으로 끝나는 문자 참조만 읽습니다(`&notes`의 `&not`은 그대로 둠).
    - 큐 하나의 줄(SAMI는 마크업)이 `max_text_chars`를 넘으면 그 큐를 더 모으지 않고 partial(`limit_reached`)로 멈춥니다. 짧은 줄 수백만 개짜리 큐가 메모리를 다 쓰지 않게 하기 위해서입니다.
      - 받아들인 의미(PR3 재리뷰 결정): 상한을 넘는 큐는 통째로 담지 않습니다. 줄은 줄 끝까지 셉니다. NOTE·STYLE·REGION처럼 큐가 아닌 빈 줄 묶음도 상한에 셉니다. 결과는 앞서 읽은 큐를 남긴 partial과 `limit_reached`입니다. 근거: 8M 글자 상한에서만 일어나는 일입니다.
    - SAMI의 메모리 최악은 가장 짧은 `<sync>` 태그 533만 개(바이트 예산 32 MB를 채움)로, 실제 child에서 940 MiB이고 `mem_bytes` 대비 여유가 약 8%입니다(로컬 합성, `subtitles.LIMITS`). 코드는 그대로 둡니다. 근거: 넘어도 결과는 깨끗한 `unsafe_input`이고, 정상 자막에는 없는 모양입니다. 버린 안: 위치를 `array('q')`로 들기. 줄어드는 것은 여유뿐이고 코드가 늘어납니다.
    - 시각을 읽지 못한 큐는 빼고 `malformed_cues`를 답니다. 결과는 partial이 아닙니다.
    - 정규식은 `<`가 많은 줄에서도 선형이 되게 썼습니다(`[^<>]*`). 20자리가 넘는 숫자는 int64를 넘으므로 `int()`에 넘기지 않습니다.
- **archive·media 추출기(#13 PR4 구현자 결정):** 근거와 측정은 각 모듈 docstring(`extract/archive.py`·`media.py`)에 있습니다.
  - **실행 파일 표시(결정 5):** 바이트가 `MZ`·`\x7fELF`·`#!`로 시작하는 멤버는 `archive_listing` payload `executables`에 그 줄을 담습니다. 계약에 `archive_listing_payload`를 더했습니다(additive: 실행 파일이 없으면 payload가 없고, 모르는 클라이언트는 payload를 무시합니다). 실행하지도, 더 읽지도 않습니다. 이름이 텍스트 계열이면(`#!`로 시작하는 `.py`) 본문은 그 형식대로 읽습니다.
    - 근거: 목록의 한 줄은 `archive_member` 경로와 같아야 클라이언트가 줄로 멤버를 가리킵니다. 표시를 text에 섞으면 그 약속이 깨집니다.
    - 버린 안: 줄 끝 표식(` [실행 파일]` 등)을 text에 붙이기(줄이 경로가 아니게 됨, 언어 문제). 실행 파일만의 block_type(목록이 둘로 갈라져 순서가 사라짐).
  - **멤버 읽기(PR3 함수의 재사용):** 텍스트 계열 추출기(`text`·`delimited`·`html`·`code`·`notebook`·`subtitles`)는 `extract(path, …)` 옆에 바이트를 받는 `extract_bytes(data, params, limits)`를 가집니다. `extract`는 파일의 앞부분(`text.head`, 노트북은 파일 전체)을 읽어 그것을 부를 뿐이라, 같은 Attachment는 전과 같은 블록이 되고 버전도 그대로입니다. archive는 멤버를 그만큼만 `safe_zip.read(name, limit)`로 읽어 같은 함수에 넘깁니다.
    - 어느 멤버를 어떤 params로 읽을지는 멤버 이름의 확장자를 형식 표(`BY_EXTENSION`)로 본 media type과, 그 type의 Attachment를 읽는 추출기의 params입니다(`archive.READERS`). `extractors.py`가 `archive`를 import하므로 거꾸로 import하지 못해 표를 따로 두고, 시험이 두 표가 같음을 지킵니다.
    - 상한은 그 형식의 표에서 `max_blocks`·`max_text_chars`만 압축 파일에 남은 만큼으로 낮춥니다. 그래서 압축 파일의 상한이 목록과 멤버 전체에 한 번 걸립니다.
    - 블록은 type·text·payload를 그대로 두고 ref만 그 멤버의 `archive_member`로 바꿉니다. 멤버 안의 위치(줄, 시각)는 아직 Locator에 자리가 없습니다(위 `archive_member`). 멤버의 warning은 압축 파일의 warning이 되고, 멤버를 일부만 읽었으면 압축 파일도 partial입니다.
    - 버린 안: 멤버를 work 디렉터리에 풀어 `extract(path)`를 부르기. 디스크에 한 번 더 쓰고, 신뢰할 수 없는 이름으로 파일을 만들 이유가 생깁니다. 형식마다 멤버 전용 reader를 따로 두기. 같은 형식을 읽는 코드가 둘이 됩니다.
    - VERSION은 합성 문자열 `1_c1.d1.h1.n1.s1.t1_<해시>`입니다. archive 자신의 버전, 멤버 추출기마다 머리글자와 버전, 그 추출기들의 상한 표 해시입니다(결정 5). 멤버 추출기의 버전이나 상한이 바뀌면 archive도 새 버전이 됩니다.
  - **멤버 결과:** 압축이 풀리지 않거나 CRC가 맞지 않거나, 그 형식의 추출기가 `corrupt`로 본 멤버는 목록에 남고 `member_unreadable`과 함께 partial이며 나머지 멤버는 읽습니다. `safe_zip`이 거부하는 것(링크, 경로 탈출, 암호화, 폭탄)은 안쪽 압축 파일에 있어도 job 전체의 outcome입니다. 노트북 멤버가 노트북 `input_max_bytes`(48 MiB)보다 크면 읽지 않고 partial(`limit_reached`)입니다.
    - *(PR4 리뷰로 정함)* `safe_zip`은 zipfile이 손상된 바이트에서 내는 예외(`zlib.error`, `EOFError`, `RuntimeError`, 모르는 ZIP version의 `NotImplementedError`)를 모두 `corrupt`로 바꿉니다. 전에는 child가 죽어 crash로 끝났습니다.
    - *(PR4 재리뷰로 바로잡음)* `OSError`는 호스트의 실패(권한 없음, 파일 서술자 고갈 `EMFILE`, 디스크 읽기 오류 `EIO`)라 바이트에 대해 아무것도 말하지 않습니다. 그래서 `corrupt`로 굳히지 않고 다시 raise해, child가 결과 없이 끝나고 job이 재시도되게 합니다(D26). 파일은 guard 밖에서 열고, 멤버를 열 때의 `OSError`는 멤버 오프셋이 파일 앞을 가리킬 때 seek이 내는 `EINVAL`만 `corrupt`입니다. 멤버를 읽는 중의 `OSError`는 잡지 않습니다. 근거: 영구 outcome은 바이트가 잘못됐을 때만 냅니다. Fix 1이 모든 `OSError`를 `corrupt`로 바꿔, 권한 없는 Blob(실제 child, chmod 000)이 재시도 없이 `corrupt`로 끝났습니다. 목록을 만들 때 멤버마다 앞 4바이트를 읽으므로, 본문을 읽지 않는 멤버(`.bin`)도 풀리지 않으면 거기서 `member_unreadable`입니다. 열 수 없는 압축 파일은 identify에서 `corrupt`이고, 그것이 안쪽 압축 파일이면 그 멤버만 `member_unreadable`입니다.
    - 압축 방식이 stored·deflated가 아닌 멤버(bzip2, LZMA 등)는 풀지 않고 목록에 남기며 `member_unreadable`입니다. 근거: zipfile은 bzip2를 출력 상한 없이 한 번에 풀어 `zip_max_ratio`를 넘습니다. 강의·과제 압축 파일은 두 방식으로 씁니다.
    - 리뷰어의 변이 fuzz(멤버 다섯의 ZIP과 그것을 든 ZIP에 1–4바이트를 바꾼 것, 프로세스 안)에서 `Refused` 밖으로 나간 예외는 0개입니다. 6,000개에서 ok 4,846, corrupt 935, unsafe_input 193, password_required 26이고, 다른 씨앗의 1,200개에서 ok 981, corrupt 177, unsafe_input 35, password_required 7입니다.
  - **안쪽 압축 파일:** 이름이 `.zip`인 멤버를 한 단계 더 깊이 엽니다. `zip_max_depth`(2)에 이른 압축 파일 안의 `.zip`은 목록에만 두고 partial(`limit_reached`)입니다. 버린 안: `safe_zip`처럼 깊이를 넘으면 job 전체를 `unsafe_input`으로 끝내기. 깊은 압축 파일 하나 때문에 과제 묶음 전체를 잃습니다. 여는 깊이 상한은 그대로입니다.
    - *(PR4 리뷰로 정함)* 안쪽 압축 파일은 메모리가 아니라 child의 work 디렉터리(`TMPDIR`·`TEMP`)에 이름 없는 임시 파일로 1 MiB씩 옮겨 적고 거기서 엽니다. 근거: 메모리에 들면, 단독으로는 읽히는 멤버가 안쪽 압축 파일 안에서는 그 바이트만큼 메모리를 더 써 압축 파일 전체가 `unsafe_input`이 됐습니다. 200 MiB 패딩과 최악 SAMI(533만 `<sync>`)를 든 안쪽 ZIP, 48 MiB `"α"` 노트북을 든 안쪽 ZIP이 실제 child에서 exit 86이었습니다. 고친 뒤 실제 child 5회(로컬 합성, Linux, CPython 3.12, 2026-12-01): SAMI는 ok 3.85 s [3.74–3.89]·941 MiB(단독 940 MiB), 노트북은 partial 1.71 s [1.70–1.84]·826 MiB(단독 825 MiB)로 멤버 단독과 같게 끝납니다.
    - 위 "버린 안"(멤버를 work에 풀기)과 다릅니다: 신뢰할 수 없는 이름으로 파일을 만들지 않고, 쓰는 것은 안쪽 압축 파일 하나이며 그 크기는 `zip_max_member_bytes`·`zip_max_ratio`가 이미 묶습니다. child는 원래 work 디렉터리를 cwd와 임시 디렉터리로 받고(D29의 금지 모듈은 네트워크·DB만 막음), 파일은 닫힐 때 지워지며 work 디렉터리도 job 뒤에 지워집니다.
  - **목록:** 폴더 항목과 `__MACOSX/` 아래(macOS의 리소스 포크)는 적지 않습니다. 멤버 이름에 ` › `가 들어 있으면 두 줄이 같아질 수 있습니다. 그때 `executables`에는 그 줄을 한 번만 적습니다(스키마의 `uniqueItems`).
    - *(PR4 리뷰로 정함)* `executables`에는 그 블록 text에 온전히 든 줄만 담습니다. 블록 상한보다 긴 줄은 잘려 어느 조각에도 온전히 없으므로 담지 않고, `max_text_chars`에서 잘린 목록은 남은 줄 가운데 실행 파일만 담습니다.
  - **받아들인 단점:** 텍스트 계열인지는 이름의 확장자로만 봅니다. 확장자가 `.txt`인 바이너리 멤버는 텍스트로 읽혀 `replaced_characters`가 붙습니다. identify처럼 바이트를 보려면 멤버마다 판별을 한 번 더 해야 해서 두지 않았습니다.
  - **media(결정 4):** ISO 계열은 박스 머리만 읽고 몸통은 seek으로 건너뜁니다. 여는 박스는 moov/trak/mdia/minf/stbl/stsd 한 경로뿐이라 깊이는 그 경로로 고정되고, 그 밖에 중첩된 박스는 깊이와 상관없이 열지 않습니다. 읽은 박스 수가 `max_boxes`(100,000)를 넘으면 `unsafe_input`입니다. 결정 4의 "박스 깊이·크기 상한"은 이 둘과, 박스가 부모 끝을 넘거나 머리보다 짧으면 `corrupt`로 지킵니다.
    - 최상위는 moov까지만 읽습니다. 녹화가 끊겨 moov 뒤 mdat가 잘린 파일도 읽힙니다. moov가 없으면 `corrupt`이고, brand가 `avif`인 파일(이미지)은 트랙 없는 `media_info`입니다.
    - ADTS(`.aac`)는 tinytag가 읽지 못해 프레임 머리를 따라가는 워커를 따로 두었습니다. 프레임마다 raw data block × 1,024 샘플로 길이를 셉니다. 첫 프레임이 읽히지 않으면 `corrupt`입니다.
    - *(PR4 리뷰로 정함)* ID3v2 태그로 시작하는 파일은 identify가 `audio/mpeg`로 봅니다. mp3 경로는 ID3v2 머리(10바이트), 그것이 적은 크기(synchsafe 정수), footer 플래그면 footer 10바이트를 건너뛰고, 거기서 ADTS sync(12비트, layer 00)가 오면 ADTS로 읽습니다. 근거: PR2 결정("audio/mpeg로도 길이가 남음")을 지킵니다. tinytag는 그런 파일에서 길이·샘플레이트·채널을 주지 못했습니다.
    - MP3·WAV는 tinytag입니다. MP3 길이는 tinytag가 앞 프레임으로 어림한 값입니다. tinytag가 실패하면 `corrupt`이고, 그 안의 `MemoryError`는 `unsafe_input`입니다.
    - *(PR4 재리뷰로 바로잡음)* tinytag가 **읽는 바이트**를 `tinytag_read_bytes`(64 MiB)로 묶습니다. tinytag에는 `seek`·`tell`이 파일 전체를 보이고, `read` 누계가 예산에 이르면 파일 끝(`b""`)을 주는 view를 넘깁니다(tinytag가 파일 객체에서 쓰는 것은 `read`·`seek`·`tell`뿐입니다). 예산을 다 쓴 파일은 길이 정보 없는 오디오 트랙 하나로 ok입니다. 쓰레기 바이트 파일이 전에도 받던 결과입니다. 근거: 정상 음성 파일은 tinytag가 앞 프레임이나 chunk 머리에서 읽고 끝나므로 크기와 상관이 없고, 느린 것은 쓰레기 바이트뿐입니다. 실제 child 5회(로컬 합성, Linux, CPython 3.12, 2026-12-01):

      | 입력 | 시간 | 결과 |
      |---|---|---|
      | ID3 머리 뒤 `0xFF` 512 MiB(tinytag가 프레임을 찾아 훑음, 가장 느린 읽기) | 5.73 s [5.59–5.77] | 예산에서 끝남, 정보 없음 |
      | 빈 WAV chunk 512 MiB | 2.72 s [2.68–2.75] | 예산에서 끝남, 정보 없음 |
      | 320 kbit/s 두 시간 MP3(프레임 280 MiB) | 0.04 s | 길이 7,340,408 ms |
      | 3 GiB WAV(48 kHz 24비트 스테레오, 희소) | 0.04–0.06 s | 길이 11,184,811 ms |

      최악 5.8 s는 `timeout_s`(120 s) 안입니다. 버린 안: 파일 크기 상한(Fix 1의 `mp3_max_bytes` 240 MiB·`wav_max_bytes` 2 GiB). 위 두 정상 녹음을 영구 `unsafe_input`으로 잃었습니다. 상한 없이 timeout에 맡기기. job runner를 120 s 붙잡습니다. ID3 뒤 ADTS는 프레임 머리를 따라가므로 이 예산을 받지 않습니다.
    - QuickTime sound description 버전 2는 샘플레이트·채널을 이 reader가 보지 않는 자리에 두므로 그 둘이 없습니다.
    - `input_max_bytes`는 64 GiB입니다. 파일을 메모리에 들지 않으므로 메모리와 상관이 없고, 어떤 강의 녹화보다 크게 두었습니다.

**결과:**
- 계약은 `schemas/locator/locator.json`(`media_time` 앵커, `line_range`, `archive_member`), `schemas/artifact/body.json`(블록 type, `media_info_payload`, `media_info_track`), `schemas/artifact/extraction.json`(warning code)에 있습니다. 블록 규칙은 `HARNESS.md`의 "Artifact 본문"에 있습니다.
- 규칙 `block_id`의 vocabulary 설명에 빠졌던 `extractor.params`를 넣었습니다(#5 PR #52 뒤로 낡음).
- `footnote` 설명에 #7이 정한 배치(캡션·수식 포함, 시작한 순서)를 맞췄습니다(D32).
- `safe_zip`의 이름 규칙과 `read(name, limit)`, 형식 표(`application/mp4`·`audio/aac`·`.smi`), `sniff.VERSION` 3은 #13 PR2가 더했습니다. code·notebook·subtitles 추출기는 PR3, archive·media 추출기와 `archive_listing_payload`는 PR4가 더했습니다. PR4는 손으로 만든·손상된 파일에서만 판별을 바꾸므로(mimetype 멤버가 풀리지 않는 ZIP이 `corrupt` 대신 `application/zip`, 모르는 ZIP version이 crash 대신 `corrupt`) `sniff.VERSION`은 3 그대로입니다. 또 v3는 배포 전이라 v3로 판별된 Blob이 아직 없습니다. 이미 판별된 MP4·M4A·AAC·MP3·WAV·ZIP은 업데이트 뒤 첫 시작에 catch-up으로 읽힙니다. 실제 자료 확인은 [사내] #60입니다.

---

## D34. `/v1/changes` 페이지의 바이트 상한 (#116, 2026-12-01)

**문제:** `GET /v1/changes`는 `limit`개(최대 500) 행을 한 페이지로 냈고 바이트 상한이 없었습니다. 피드 행 하나는 크기가 JSON 요청 본문 상한 8 MiB(D22, D24가 인용)까지 갈 수 있고, 여러 Mutation이 쌓이면 그보다 클 수도 있습니다. 그래서 큰 행이 몰린 페이지는 수백 MiB가 될 수 있고, 클라이언트는 본문을 한 번에 디코드하므로 휴대기기에서 OOM이 나며 매 동기화가 같은 자리에서 다시 죽습니다.

**결정** (오케스트레이터 결정, 2026-12-01, #16 grilling Q9):
- Hub가 페이지의 직렬화 크기에 상한 `PAGE_MAX_BYTES` = 16 MiB를 둡니다. 행을 순서대로 더하다가 합이 상한을 넘으면 그 행은 빼고 멈추며 `has_more: true`입니다. 첫 행은 크기와 무관하게 늘 넣습니다. 행은 여러 Mutation이 누적되어 상한보다 클 수 있으므로, 이 규칙이 있어야 그런 행도 단독 페이지로 나가고 진행이 막히지 않습니다.
- 크기는 행(`{entity, id, rev, deleted, data}`)을 UTF-8 compact JSON으로 직렬화한 바이트 수의 합입니다. 상한은 행 합 기준이라 페이지 껍데기(`hub_id`, `epoch`, `next_since`)와 행 사이 쉼표는 세지 않으며, 본문은 그만큼(수백 바이트) 더 클 수 있습니다.
- 값의 근거: JSON 본문 상한 8 MiB(D22)의 두 배라 큰 행 둘이 한 페이지에 들어가 왕복 수가 불필요하게 늘지 않고, 클라이언트가 본문과 디코드한 트리를 함께 올려도 수십~백여 MiB에 머물 것으로 추정합니다(계산 없는 추정이며 휴대기기에서 잰 값이 아닙니다).
- 계약의 모양은 그대로입니다. `changes_page.has_more`가 이미 있고 클라이언트는 `has_more` 동안 다시 요청합니다. `changes_query.limit`과 `changes_page`의 설명문에 "Hub는 바이트 상한 때문에 limit보다 적게 낼 수 있다"를 더했습니다.
- 버린 안: 클라이언트 스트리밍 디코드(두 클라이언트가 각자 구현), 응답이 크면 limit을 줄여 다시 요청(큰 응답을 이미 받은 뒤라 늦음).

---

## D35. Planner: 일정 열, 알림, 반복, Item 폼, `/planner` (#10, 2026-12-01 ~ 2026-12-05)

**문제:** Item의 마감·일정·알림을 다룰 곳이 없었습니다. 행사 끝 시각이 없었고, `fields.reminders`는 task에만 있었습니다. 반복 일정을 만드는 방법도 없었습니다. 로컬 UI에는 Item을 만들고 고치는 화면도, 날짜로 보는 화면도 없었습니다.

**결정** (오케스트레이터 결정 2026-12-01, 근거는 #10 grilling. 각 PR의 결정은 그 착륙 기록):
- **계약(PR1, #119)**
  - 공통 열 `ends_at`을 둡니다. date_value이고 `all_day`를 따르며 `BOUND_KEYS`에 듭니다. `starts_at`이 있을 때만 두고, local_date 끝은 그날을 포함합니다. `range_order`는 local_date 쌍도 비교합니다.
  - 공유 field를 둡니다.
    - `reminders`(instant[], D19): task, assignment, exam, event, opportunity, announcement
    - `priority`(`high|low`, 없으면 보통): task, assignment, exam, opportunity
    - `progress`: task, assignment, opportunity
    - 제출 서류는 `opportunity.fields.documents_text`입니다.
  - 반복 전개의 참조 함수는 `campuslife_contracts.expand_time_rule`이고, vector는 `fixtures/time_rule/expand/`입니다. 구현자가 정하고 리뷰가 받아들인 규칙은 넷입니다.
    - (a) gap에 밀린 시작이 끝을 넘으면 끝 = 시작(길이 0)입니다. 길이를 유지하거나 회차를 버리는 것보다 잃는 정보가 적고 결정적입니다.
    - (b) instant 연도 0001–9999 밖의 회차는 뺍니다. instant가 표현하지 못하기 때문입니다.
    - (c) 두 `local_date`는 tz를 보지 않고 date로 비교합니다. "local_date는 그 날짜에 놓는다"와 같은 규칙입니다.
    - (d) 하루가 빠진 zone에서 같은 (start, end) 회차는 하나로 합칩니다. 같은 시각의 같은 수업은 하나이기 때문입니다. 버린 안: 중복을 vector로 고정하기(클라이언트마다 다시 걸러야 함).
- **agenda(PR2, #124)**
  - `agenda.entries(snap, DateRange)`가 날짜에 놓이는 것을 정합니다. kind별 역할 표는 HAPPENS, OPENS(opportunity의 `starts_at`은 접수 시작), DUE, SESSION(lecture_session의 date), CLASS(course 시간표)입니다. term과 reminders는 넣지 않습니다.
  - instant는 Asia/Seoul의 날짜(15:00:00.000Z는 다음 날)에, local_date는 tz와 상관없이 그 날짜에 놓습니다.
  - `entries`는 닫힌 창만 받습니다. 열린 끝 하나에 0001–9999 규칙이면 41만 회차를 전개하기 때문입니다(리뷰의 로컬 합성 측정 8.00 s). 시간표는 창 양쪽으로 `ZONE_SPREAD` 2일만 넓혀 전개합니다. Asia/Seoul의 UTC 오프셋(+8:27:52~+10)과 규칙 zone의 오프셋(−15:56:08~+15:02)의 차이와 하루보다 짧은 벽시계 시각을 합치면, 날짜는 −1~+2일 움직입니다.
  - 검색 날짜 필터(D27)는 `agenda.days_of`를 씁니다. course 시간표는 `days_of`에 들어가지 않습니다. 검색 날짜는 Item 자신의 날짜만 봅니다.
- **Item 폼(PR3, #126)**
  - 반복은 폼이 규칙을 받아 회차마다 Item을 만드는 것입니다. 회차는 `starts_at`/`ends_at`에 쓰고, task도 마찬가지입니다. until은 필수이고 시리즈 연결은 없습니다. `local_time_rule`은 course 시간표에만 저장합니다.
  - 반복 회차는 200개까지입니다. 상한은 `batch_request` maxItems이고, 회차 수는 전개하기 전에 셉니다.
  - 폼의 Item id와 Mutation id(create, evidence, dismiss)는 폼의 seed에서 파생한 UUIDv4입니다. evidence Relation의 id는 양끝으로 정해지는 `item:<id>|evidence|<to>`입니다. 그래서 다시 보내면 duplicate입니다. 결과가 잊힌 뒤(RESULT_RETENTION)에도 같은 Item id의 create로 판정됩니다.
  - 휴지통에 있는 Item은 편집할 수 없습니다(409). 먼저 복원합니다.
  - 편집 폼에서 비운 칸은 바꾸지 않고, 지우기 상자로만 지웁니다. 생성 폼에서 비운 칸은 "넣지 않음"입니다. 생성에는 전의 값이 없으므로 보이는 값이 만들어질 값입니다. codec은 `null`을 만들지 않습니다.
  - 종일과 시각을 바꿀 때 날짜를 변환하지 않습니다. 날짜를 다시 칩니다.
  - 마감을 옮기는 편집은 알림도 같이 옮기자고 제안합니다. 마감 뒤의 알림은 경고합니다. 종일 마감이면 Asia/Seoul 날짜 차이만큼 옮기고, 마감 다음 날 00:00(Seoul)부터의 알림을 경고합니다. 옮길 길이가 없으면(종일↔시각) 옮기지 않았다고 적습니다.
  - "다른 kind로 만들기"는 두 batch입니다. `[create item, evidence Relation…]`을 보내고, create가 applied일 때만 `[suggestion.dismiss]`를 보냅니다. 한 batch이면 create가 거부돼도 dismiss가 적용되어 제안을 잃습니다(E12). 첫 전송이 create만 쓰고 멈췄으면, 다시 보낼 때 남은 evidence와 dismiss를 보냅니다.
  - Asia/Seoul이 건너뛴 벽시계 시각(1948–88년 등)을 치면 실제로 저장한 시각을 안내합니다.
  - sync 경로의 깊은 중첩은 400 `invalid_request` 아니면 rejected이고, 500이 되지 않습니다(시험으로 고정).
- **`/planner`(PR4)**
  - 주(월–일), 달, 목록을 그립니다. 목록은 366일까지이고, 주지 않으면 오늘부터 28일입니다. 모든 범위는 닫혀 있습니다.
  - Week·Month·List 화면 끝에, 지금부터 14번째 날 끝까지의 마감(DUE)과 알림을 보입니다. progress가 completed·cancelled인 Item은 뺍니다. 알림은 `agenda.reminders`가 찾고, 날짜 항목(entry)이 아닙니다.
  - Windows의 알림은 이 구역뿐입니다(#10 결정 6). CSP가 스크립트를 막아 브라우저 알림이 불가능하고, Hub toast는 새 스케줄러가 됩니다. 폰과 iPad는 마지막 sync의 알림으로 울린다는 한계를 화면에 적습니다(D19 결과).
  - 휴지통 필터(`/planner?trash=1`)는 휴지통의 Item을 최근에 지운 것부터 200개 보이고, 하나씩 복원합니다.
  - 시각 일정의 끝이 Asia/Seoul의 00:00과 정확히 같고 시작보다 뒤이면, 그 날은 일정의 날에 넣지 않습니다(오케스트레이터 결정 2026-12-05). 22:00–24:00 일정은 그날에만 놓입니다. `agenda.Entry.days`에서 정하므로 Planner와 검색 날짜 거름(D27)이 같은 규칙을 씁니다. 버린 안: Planner에서만 거르기(화면과 검색이 다른 규칙을 씀).
  - Item 목록 화면은 두지 않습니다. 날짜가 없는 Item(예: due_at 없는 task)은 Planner에 나오지 않고, 검색(#11)으로 찾습니다.
  - Planner는 화면마다 살아 있는 Item을 읽습니다. 합성 Item 20,000개 기준 로컬에서 한 화면에 0.4초를 쟀습니다(PR4 리뷰, 운영 수치가 아님). 색인은 두지 않았고, 느리다고 측정되면 다시 봅니다. #9에서 넘어온 "목록 화면을 만들 때 색인 검토"는 이것으로 닫습니다.
- 버린 안
  - 마감 기준 상대 알림 offset: 깨는 변경이고 #3 결정 9와 D19를 다시 짜야 합니다.
  - `fields.ends_at`(event만): "일정 로직 날짜는 공통 열"(D10)과 어긋납니다.
  - Item에 반복 규칙을 두고 표시할 때 전개하거나 완료 때 굴리기: 회차별 완료를 표현하지 못하고, 알림이 상대 시각이어야 합니다.

**결과:**
- D27의 검색 날짜 규칙은 "`agenda.days_of`의 각 구간(starts_at–ends_at, due_at, lecture_session의 date)이 범위와 겹침"이 되었습니다.
- D28의 "다른 kind로 만들기는 #10" 항목은 Suggestion 화면의 **Make it as another kind**가 되었습니다.
- 계약은 `schemas/item/item.json`(`ends_at`)과 `schemas/common/{reminders,priority,progress}.json`, vector는 `fixtures/time_rule/expand/`에 있습니다.
- 코드는 `services/agent/src/campuslife_hub/`의 `agenda.py`, `item_form.py`, `item_admin.py`, `planner_admin.py`에 있습니다.
- 운영 방법은 `services/agent/README.md`의 "Item과 Planner"에 있습니다.
- 범위 밖: 모바일 Planner 화면(#117), 알림 예약 엔진(#3 결정 9, #16), 실기기 알림(#53, #115), 외부 캘린더, "자정"·"주말까지" 해석(#8).

## D36. 강의 노트: provider 계층, 녹음·사진 파이프라인, 로컬 UI (#8, 2026-12-05 ~ 2026-12-18)

**문제:** 녹음과 사진을 출처가 연결된 강의 노트로 만들 길이 없었습니다.
- provider를 부르는 코드가 없어 D8의 단일 검사 지점(정책 min, 확인, 예산, 전송 기록)이 아직 설계뿐이었습니다.
- 녹음 세그먼트를 전사하고, 사진을 읽고, 그 결과를 한 노트로 묶는 job이 없었습니다.
- "어느 Artifact가 현재인가"를 Hub와 두 클라이언트가 같은 규칙으로 고를 수 없었습니다.
- 로컬 UI에 노트 열람, 근거 재생, 전송 승인, 비용, provider 설정 화면이 없었습니다.

**결정** (오케스트레이터 결정 2026-12-05·2026-12-14, 근거는 #8 grilling과 계약서. 번호는 #8 본문 "결정"의 번호이고, 각 PR의 리뷰에서 바뀐 것은 그 PR 아래에 적습니다):
- **계약(PR1, #140)**
  - Artifact type `transcript`(subject `blob:<세그먼트>`, 본문 `{v, blob, blocks}`, 블록마다 `text`와 blob 앵커 `media_time` ref 1개 이상)와 `lecture_note`를 둡니다. 둘 다 `input_hashes`가 1개 이상입니다. purge가 `input_hashes`로 Artifact를 찾기 때문입니다.
  - block_type `question`(text만, payload 없음)과 `quiz`(text, payload `{choices 2개 이상, answer, explanation?}`)를 둡니다. `0 ≤ answer < len(choices)`는 스키마로 표현할 수 없어 Python 참조 검사와 Hub가 거부합니다. transcript의 `block_type`은 닫지 않습니다(열린 값이라 클라이언트가 모르는 type을 견딤). Hub가 `paragraph`만 쓰는 것은 Hub 시험이 확인합니다.
  - Note `fields.refs`는 `[{key, locators}]`이고 본문의 `[^key]`가 key를 가리킵니다(결정 5). 클라이언트가 보내는 refs는 create와 patch의 `to`가 같은 닫힌 모양으로 검사됩니다. patch의 `from`은 Hub가 보낸 값이라 열려 있습니다.
  - `processing_summary`는 Capture·Attachment·Item 행의 Hub 소유 멤버입니다(결정 13). 0이 아닌 state별 개수와 열린 `blocked_reasons{outcome_code: 수}`이고, `changes.page()`가 행을 보낼 때 계산하며 저장하지 않습니다. subject가 `blob:<sha>`인 job이 바뀌면 그 Blob의 Attachment와 Capture를 touch해 피드로 다시 내보냅니다. 버린 안: touch할 때 행 data에 저장(낡을 수 있고 Mutation이 읽는 행에 섞임).
  - **current 규칙(결정 4):** 같은 (subject_ref, artifact_type)의 살아 있는 Artifact 가운데 `(created_at, id)`가 가장 큰 것입니다. id는 문자열로 비교합니다. Hub는 Artifact를 같은 (subject_ref, artifact_type)의 직전 `created_at`보다 1 ms 이상 늦게 기록하므로, 시계가 뒤로 가도 기록 순서와 규칙이 같습니다. 예외는 하나입니다. 복원 뒤 다시 이은 렌디션은 가장 이른 `created_at`보다 1 ms 앞선 시각으로 적어, 있던 current를 밀어내지 않습니다(#17 결정 15, D42).
  - **timeline 함수:** `segment_starts`·`position`·`capture_ms` 셋 모두 events를 `mono_ns` 안정 정렬한 순서로 읽습니다. `capture_ms`가 int64를 넘으면 세 언어 모두 null입니다.
  - **vector를 더하는 PR은 세 언어를 함께 넣습니다.** Android·iPad 하네스가 `fixtures/` 아래 vector 수와 돌린 수가 같아야 통과하기 때문입니다. 버린 안: vector를 `fixtures/` 밖에 두거나 개수 검사를 느슨하게 하기.
- **provider 계층(PR2, #141)**
  - **gateway(결정 8):** `ProviderGateway.call(capability, inputs, payload)`는 `Answered`, `Denied(reason, estimate)`, `AlreadyMade` 가운데 하나를 돌려줍니다. 위에 `transcribe`·`see`·`generate`가 있습니다. 거절을 무엇으로 바꿀지는 호출자가 정합니다. job은 같은 이름의 outcome으로 Blocked가 되고, 질문(D27)은 확인 화면을 보입니다. 정책은 `policy.effective_policy(snap, inputs)` 하나가 계산하고, 입력이 비었거나 정책을 찾을 수 없는 입력이 있으면 보내지 않습니다(닫힌 쪽). 이것은 `Denied`가 아니라 `ValueError`입니다. 거절 사유가 아니라 호출자의 오류이므로, job이면 재시도를 쓰다가 failed로 끝납니다. gateway의 provider와 키는 비공개이고, 경계 시험이 gateway 밖에서 adapter를 쓰지 못하게 막습니다.
  - **판정 순서:** 이미 Artifact가 있는 job_key → 정책 `blocked` → route 없음·adapter 없음(`not_set_up`) → provider가 받지 않는 정책(`policy_blocked`) → allow-list 밖(`policy_blocked`) → 키 없음·쓸 수 없는 키(`not_set_up`) → 확인 → 예산 순서입니다. 쓸 수 없는 키는 예외가 아니라 거절입니다. 예외이면 job이 `MAX_ATTEMPTS`를 태우고 failed로 끝나 키를 다시 넣어도 돌아오지 않기 때문입니다.
  - **확인과 예산(결정 9):** 새 job outcome `confirmation_required`와 `not_set_up`을 둡니다(migration 0014). `not_set_up`을 `policy_blocked`와 나눈 것은 결정 10의 허용 버튼이 키 없는 job에 붙지 않게 하려는 것입니다. 승인은 Hub 로컬 표 `provider_approvals(job_key, kind, estimate, approved_at)`에 있고 kind는 `confirmation`·`budget`입니다. 승인할 금액은 Estimate의 `approve_usd`, 곧 그 job의 지금까지 지출 + 이번 추정입니다. 이번 추정만 승인하면 실패한 send 뒤 재시도에서 확인이 끝없이 되풀이되기 때문입니다. 가격을 모르는 전송은 확인을 받습니다. 승인은 (job_key, kind)마다 하나이므로 한 job에 한 번이고, 승인한 뒤에는 그 job의 가격 모르는 전송을 다시 묻지 않습니다. 가격을 모르는 전송은 예산 판정을 건너뛰어 월 예산·job 상한에 걸리지 않습니다. 지출 합계에는 응답 usage로 계산한 금액이 들어가고, 그것도 모르면 0으로 들어갑니다. 예산을 믿으려면 단가를 모두 채워야 합니다. 월 예산을 정하지 않았으면 0으로 봅니다. 세그먼트 job은 아직 듣지 못한 조각 전부를 `gateway.judge`로 한 번에 판정해 승인 금액에 합산하고(조각마다 묻지 않게), 이어 조각마다 그 승인 아래서 다시 판정합니다. purge는 그 입력의 job_key에 걸린 승인도 지웁니다. 같은 바이트를 다시 들이면 job_key가 같아서, 남은 승인이 새 전송을 묻지 않고 덮기 때문입니다. 버린 안: `budget_blocked` 재사용(화면이 이유를 구분하지 못함).
  - **전송 기록(결정 11):** 네트워크 전에 `provider_send`(call id, job_key, provider, model, 입력 ref, 바이트, 정책, 확인 여부, 추정 금액)를, 응답 뒤에 `provider_result`(usage, 금액, 또는 실패)를 audit_log에 append합니다. 보낸 직후 Hub가 죽어도 전송 기록이 남습니다. 지출은 이 두 기록에서 읽습니다: 결과의 금액, 없으면 보낸 기록의 추정입니다(`providers/spending.py`, gateway와 비용 화면이 같은 규칙을 씀). 이번 달 지출은 0014의 audit 부분 인덱스로 범위를 좁혀 읽습니다. 구현자가 합성 데이터로 로컬에서 잰 `spent_bench.py` 값은 send 8000건에 11.06 s에서 0.02 s가 되었습니다(PR #141, 운영 수치가 아님. 리뷰어의 같은 조건 로컬 측정은 11.5 s였습니다).
  - **비용 중복 없음의 정의(결정 12):** Artifact가 기록된 뒤의 재시도는 provider를 부르지 않습니다(D4 job_key). 응답과 기록 사이에 Hub가 멈추면 그 호출은 다시 부르고 audit에 두 번 남습니다. 버린 안: 응답 원장 표(강의 텍스트를 DB에 두게 되어 purge가 다룰 면이 늘어남).
  - **HTTP와 키(결정 16):** OpenAI adapter는 httpcore를 직접 쓰고, httpcore를 import하는 모듈은 `webfetch`와 `providers` 둘뿐입니다(경계 시험). SDK의 숨은 재시도를 피하려는 것입니다. 텍스트·사진 요청(Responses API)에는 `store: false`를 넣습니다. 녹음 전사 요청은 전사 endpoint로 보내는 form이고 이 매개변수가 없습니다. provider가 녹음을 보관하는지는 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)에서 확인합니다. 키는 Hub를 돌리는 Windows 사용자의 DPAPI로 봉인한 파일 `provider-keys\<provider>.key`에 있고, DB와 백업 밖입니다. CLI `provider-key set`이 stdin으로 받습니다. 키는 정책과 allow-list를 통과한 뒤에만 읽고 로그 redaction에 등록합니다. route, allow-list, 단가, 예산, 전역 확인은 동기화하지 않는 Hub 로컬 표에 있습니다.
  - **인용 별칭(결정 6):** 프롬프트의 블록은 `[B:12]` 같은 짧은 별칭이고, `citations`가 별칭을 실제 블록으로 사상해 검증합니다. `[B:01]`, `[B:2, B:3]`, `[B: 1]`처럼 모양이 어긋난 표식은 거부합니다(D13, 닫힌 쪽).
  - 버린 안: gateway가 job을 직접 막기(job runner 밖의 질문 경로에 맞지 않음).
- **녹음·사진 파이프라인(PR3, #155)**
  - **계획(결정 3):** 노트의 subject는 `item:<lecture_session>`입니다. `plan_session`은 같은 입력이면 같은 job_key를 내는 수렴 함수이고, 세션에 `about`인 Capture가 들어올 때와 세션의 job이 끝날 때 돕니다. 입력마다 job이 없으면 만들고, 모든 입력의 job이 끝 상태(blocked·failed 포함)가 되면 노트 job을 넣습니다. 버린 안: subject를 Capture로 두기, handler가 defer로 기다리기(`MAX_ATTEMPTS`를 태움).
  - **전사(결정 1):** 세그먼트(약 5분)마다 job 하나입니다. ffmpeg는 16 kHz mono PCM으로 디코드만 하고, Hub(Python)가 가장 조용한 20 ms 창을 찾아 30–60초 조각으로 잘라 WAV로 보냅니다. 조각의 시작 위치가 시간 해상도입니다. provider 타임스탬프에는 기대지 않습니다(권장 전사 모델은 text만 줌). ffmpeg는 `serve --ffmpeg PATH`로만 가리키고, 없으면 job은 Blocked `needs_conversion`입니다. 디코드는 1 GiB, 스레드 1개, 300 s(측정하지 않은 값, [[사내] #138](https://github.com/jemings/CampusLife/issues/138)) 안에서 돌고, 시간 초과는 runner가 다시 시도하며, 디코드 실패는 `corrupt`입니다. 1시간을 넘게 디코드되는 세그먼트는 거기서 멈추고 거부합니다(녹음기가 만든 것이 아님).
  - **transcript는 세그먼트 것만 저장합니다(결정 2).** 앵커는 blob이고, 노트 job이 프롬프트를 만들 때 capture 앵커로 바꿉니다. 버린 안: capture 수준 transcript도 저장(상태 주인 둘, 색인 이중). 절단은 ffmpeg로 디코드하고 Python이 무음 근처에서 자릅니다. ffmpeg `silencedetect`로 다시 짜는 안은 버렸습니다(PR3 착륙 기록).
  - **사진(결정 14):** 보내기 전에 JPEG의 APP1(EXIF·XMP·GPS)을 모두 지웁니다. 그 밖의 구간(IPTC를 담는 APP13, 주석 COM 등)은 그대로 둡니다(PR6c 리뷰 5에서 바뀜: APP0·APP14만 남김, 아래 PR6c). HEIC·HEIF·AVIF는 Blocked `needs_conversion`, JPEG이 아니면 `unsupported`, 끝까지 읽히지 않는 JPEG은 `corrupt`, 20 MiB 넘으면 `unsafe_input`입니다. 결과는 새 artifact_type `image_description`이고, 근거는 전체 이미지 `image_region`과 촬영 시각 점 하나입니다. APP1과 함께 EXIF Orientation도 사라집니다.
  - **한 transcript, 한 모델:** route(provider, model)는 계획 때 job params에 고정되고 job_key의 일부입니다. 설정 전에 계획된 job(route `null`)은 시도를 시작할 때의 설정을 쓰고, 그때도 없으면 보내지 않고 `not_set_up`입니다. 막힌 job을 retry하면 계획 때의 route를 씁니다. 설정 변경은 재처리로만 반영됩니다. 강의 세션에 이어진 Capture를 재처리하면 그 녹음·사진의 job이 nonce로 다시 계획되어 provider로 다시 가고, 새 전사·설명 Artifact를 입력으로 노트도 새 job이 되어 비용이 다시 듭니다(확인·예산 적용). Reprocess every Capture와 `reprocess --all`도 마찬가지입니다.
  - **조각 보관과 재전송(결정 12 보강):** segment job은 조각마다 들은 텍스트와 route를 `work\<job id>\heard\`에 남기고, 일시 실패 뒤 retry는 아직 듣지 못한 조각만 보냅니다. 다른 route가 들은 조각은 다시 보냅니다. work dir은 job이 끝나면(성공, 실패, 취소) 지우고, purge는 그 녹음의 job(도는 것 제외)의 work dir을, Hub를 다시 열 때는 모든 work dir을 지웁니다. 그래서 끝까지 실패한 segment job을 retry하거나, Hub를 다시 연 뒤 막힌 segment job을 retry하거나, segment job이 도는 중 Hub가 멈추면 모든 조각을 다시 보내고 비용을 다시 냅니다. 취소된 job은 retry할 수 없고(`jobs.retry`는 failed와 blocked만 받음), 다시 돌리려면 Capture를 재처리합니다. 멈추라고 한 뒤 stop grace(5초) 안에 끝나지 않은 handler가 있으면 그 work dir의 텍스트는 handler가 끝날 때까지 남습니다. 조각을 job 끝 뒤까지 두면 강의 텍스트가 남기 때문입니다(U2).
  - **노트의 입력은 Artifact입니다.** 노트 job의 params와 gateway 입력은 transcript와 사진 설명을 `artifact:<id>`로 가리키므로, job_key가 입력 Artifact의 버전을 따라갑니다. 노트의 `input_hashes`는 그 Artifact들이 가리키는 원본 Blob(세그먼트, 사진)이라 정책과 purge가 원본을 따라갑니다. `artifact.json`의 "입력 Artifact는 그 content Blob으로 센다"와 다른 점이고, 빈 사진 설명들이 content Blob 하나를 같이 써서 두 세션의 노트가 엮였기 때문입니다. 그래서 클라이언트는 `input_hashes`로 노트가 어느 transcript로 만들어졌는지 알 수 없습니다.
  - **노트 구성(결정 15):** 출력 상한 `max_output_tokens`는 8192이고 측정하지 않은 값입니다([[사내] #138](https://github.com/jemings/CampusLife/issues/138)). LLM 한 번의 구조화 출력으로 노트 블록(`heading`·`paragraph`·`question`·`quiz`)과 제안 후보를 함께 받고, Artifact 기록과 `propose`를 한 트랜잭션으로 합니다. 과제의 날짜는 `due_at`, 시험은 `starts_at`이고, 시각이 있으면 Asia/Seoul의 instant, 날짜뿐이면 종일 `local_date`, 읽을 수 없으면 뺍니다. 퀴즈·플래시카드 Item은 #66입니다.
  - **잘린 답, 빈 답, 나쁜 문자(#228, 2026-12-22):**
    - 사진 설명과 쪽 OCR은 잘려도 글을 기록합니다(값을 치른 글). 본문의 `warnings`에 `output_cut {count, blocks}`(잘린 블록의 id)를 달고 job은 `partial`입니다. 시도 사이에 남기는 쪽 파일에도 잘린 이유가 남습니다. 버린 안: 실패로 버리기, 나눠 다시 보내기(비용), 글 안에 문구 넣기(원문과 섞임).
    - 쪽 OCR에서 어떤 쪽만 글 없이 끝나면 읽은 쪽은 기록하고 그 쪽을 `pages_unread {count, pages, reasons}`로 답니다. 답이 온전한데 글이 없는 쪽은 빈 쪽이고, 읽은 것입니다. 읽은 쪽이 하나도 없을 때만 실패합니다. 대가: job이 `succeeded`(`partial`)라 Jobs의 Retry가 없으므로, 아래의 다시 읽기가 그 자리를 맡습니다. 버린 안: 한 쪽 때문에 job을 실패시키기(값을 치른 다른 쪽의 글이 노트와 검색에 닿지 않음).
    - **못 읽은 쪽만 다시 읽기(결정 10의 보정):** Captures, 강의 세션, Jobs 화면이 못 읽은 쪽과 이유를 말하고 단추를 둡니다. 단추는 그 쪽만 읽는 `ocr.pdf` job을 만듭니다(params `pages`, `reads_again`: 지금 Artifact의 id, `after`: 앞 job의 id, 지금의 route). 확인·예산·정책은 다른 job과 같습니다. 화면이 그린 뒤 job이 돌았으면 아무것도 보내지 않으므로 두 번 눌러도 한 번 보냅니다. 새 Artifact는 지금 Artifact의 블록(id, 글, refs, 잘림 표시)을 그대로 이어받고 새로 읽은 쪽을 더합니다. 기록하는 순간의 current에 더하므로 그 사이 Reprocess가 끝나도 어느 쪽의 글도 잃지 않습니다. 새로 읽은 쪽이 없으면 실패하고 앞의 Artifact가 current로 남습니다. 대가: Artifact의 provider·model은 새로 읽은 쪽의 것이고, 이어받은 블록을 읽은 모델은 앞의 Artifact들이 말합니다(`reads_again`은 누를 때의 Artifact이고, 더하는 것은 기록할 때의 current). 글이 늘면 분류와 노트가 그때의 모델로 다시 만들어집니다(비용, 아래 #233). 버린 안: 모든 쪽을 다시 보내기(비용), 강의 밖 파일에 두지 않기(다시 읽힐 길이 없음).
    - **다시 읽은 뒤(#233, 2026-12-22):**
      - **뒤따르는 전송은 새 글이 정함:** 다시 읽기가 끝나면, 계획한 노트(분류)의 입력을 모두 읽은 job이 하나라도 있을 때는 보내지 않습니다(`lectures.follows`). 다시 읽기 job이 자기 블록을 하나라도 기록했으면 새 글이 더해진 것입니다(`_pages_body`가 기록할 때 정해짐). 빈 쪽, 실패, 막힘, 건너뛰기 뒤에는 모델 설정이 바뀌었어도 아무것도 나가지 않습니다. 빈 쪽만 더한 Artifact는 current가 되지만, 노트와 분류의 입력은 글을 더한 마지막 읽기(`lectures.text_reading`)라서 job_key가 그대로입니다. 그래서 그 노트의 `inputs_cut`에는 나중에 빈 쪽으로 밝혀진 쪽도 남습니다. 다시 읽기를 기다리는 사이에 온 다른 입력은 새 글 없이 끝나도 노트에 들어갑니다. purge가 끝낸 job과 보내지 않고 끝난 노트도 새 글을 가져오지 않으므로 같은 규칙입니다. 파일 전체를 읽은 뒤와 Capture가 들어올 때도 같습니다(#263).
      - **새로 보낼 것을 정하는 곳은 하나(`lectures._unread`, #263, 2026-12-24):** 노트와 분류가 함께 씁니다. 읽은 것으로 치는 job(아래 `_was_read`) 하나가 지금 계획할 것의 Artifact를 모두 읽었으면, 무엇이 그 계획을 불렀든 보내지 않습니다. 입력의 순서, 빠진 자료의 수, 모델, prompt 판은 새 입력이 아니고, 다시 읽어 생긴 Artifact는 새 입력입니다. 전에는 params 전체를 견주어서, 노트가 읽지 못할 파일(`local_only`, reader 없음, 깨진 PDF), 글이 없는 파일, 같은 바이트의 다른 시각이 올 때마다 노트가 다시 나갔고, 건너뛴 노트와 보낸 뒤 실패한 노트도 되살아났습니다. 사용자가 부탁한 것(다시 만들기, 새 글을 읽어 낸 Reprocess, Retry, 승인)은 그대로 나갑니다. 버린 안: gateway나 runner가 거절하기(건너뛴 것과 기다리는 것을 모르고, 거절할 때는 기다리던 노트가 이미 자리를 내준 뒤).
        - **기다리는 노트는 설정을 바꿔도 계획될 때의 모델로 나감:** 승인 화면이 보이는 모델이 나가는 모델입니다. 승인을 기다리는 노트를 지금 모델로 받으려면 건너뛰고 다시 만들기를 누릅니다. provider 설정을 기다리며 막힌(`not_set_up`) 노트는 아무것도 보내지 않았고 건너뛰기가 없으므로 바로 다시 만들기를 누릅니다(다음 파일이 와도 지금 provider로 나감). 막혔던 노트는 새 노트에 자리를 내주고 끝나므로, 앞의 provider에 나중에 키를 넣고 다시 시도해도 같은 글이 두 번 나가지 않습니다. 기다리는 사이 파일을 다시 읽어 글이 바뀌거나 없어진 노트도 그 전에 끝납니다(아래 `_outdated`). 새 글이 와서 다시 계획된 노트는 지금 모델로 나갑니다.
        - **글이 하나도 없는 Artifact는 입력이 아님(`lectures.holds_text`):** 빈 파일, 아무것도 없는 사진, 빈 스캔, 공백뿐인 쪽, 말이 없는 녹음은 노트의 입력에도 빠진 자료의 수에도 들지 않습니다. 다만 글이 없는 쪽 읽기라도 못 읽은 쪽은 노트와 분류의 `inputs_cut`에 셉니다(`lectures.left_unread`). PDF마다 한 번 세며, 노트가 그 PDF의 쪽 읽기를 읽었으면 그것이 말하는 수, 아니면 current가 말하는 수입니다. 텍스트 층이 없는 PDF의 추출도 그렇고, 노트는 그 쪽 읽기만 읽습니다. 읽은 것에 글이 전혀 없는 세션은 노트를 계획하지 않고(`NoNote.NO_TEXT`), 화면이 다 읽었지만 글이 없다고 말하며 다시 만들기를 두지 않습니다. 읽지 못한 쪽이 있으면 다 읽었다고 하지 않고 그 수와 못 읽은 쪽만 다시 읽기를 말합니다(다시 만들기의 답도 그 수를 말함). 버린 안: 한계로 두기(누르면 늘 실패하는 단추가 남음). 값: 다시 읽었더니 글이 없어진 파일은 노트를 새로 쓰게 하지 않습니다. 아직 보내지 않은 노트는 끝나고(아래 `_outdated`), 이미 쓰인 노트는 남습니다. 화면은 남은 노트가 뒤의 읽기로 바뀐 읽기로 쓰였고 뒤의 것에는 글이 없다고 한 줄로 말합니다(`lectures.emptied`). 다른 글이 있으면 다시 만들기가 그 글로 쓰고, 없으면 새로 쓸 것이 없다고 덧붙입니다.
        - **빠진 자료의 수는 노트를 보낼 때 셈:** job의 params에 없습니다. 보내는 때의 세션을, 그 노트가 갈 provider를 기준으로 셉니다(`inputs_excluded`, `inputs_unprocessed`, `inputs_cut`의 못 읽은 쪽). 세션이 그 사이 휴지통에 들었어도 셉니다. 버린 안: 휴지통에 든 세션의 노트를 보내지 않기(나가는 것이 바뀜). 세션보다 좁은 노트가 나가면, 읽을 수 있는데 그 노트에 없는 자료는 이 수에 들지 않고 화면의 "The note was written without …"(`lacking`)이 말합니다.
        - **분류는 다시 읽기의 끝이 한 번 계획함:** 재처리의 계획은 그 재처리가 다시 읽을 파일의 분류를 건너뜁니다(`lectures.rereads`, 노트와 같은 판단). 그 재처리를 취소하면 분류도 나가지 않습니다. 추출은 글이 없어도 분류의 params에 남으므로, 스캔만 있는 PDF의 재처리도 전처럼 한 번 분류합니다.
        - **앞 build가 남긴 노트:** params에 `excluded`·`unprocessed`가 있고 입력에 글 없는 Artifact가 있을 수 있어 job_key가 다릅니다. 새 build는 입력만 견주므로, 올린 것만으로 나가는 것이 없고, 승인을 기다리던 노트는 그 job 그대로 기다립니다. 정책에 막혀 있던 노트에 받아 둔 승인은 새 job으로 옮겨 가지 않아 다시 묻습니다.
        - **한계:** 백업을 복구하면 그 뒤에 보낸 것을 Hub가 모르므로 다시 나갈 수 있습니다. 프롬프트 한도 밖이라 들어가지 않는 새 글도 새 Artifact이므로 한 번 나갑니다. 거꾸로, 한도 밖이라 노트에 들지 못한 글도 읽은 것으로 치므로, 앞의 글이 빠져 자리가 나도 저절로 다시 나가지 않습니다(화면이 빠진 블록의 수를 말하고 다시 만들기가 있음). 보낸 뒤 실패한 분류는 모델을 고친 뒤 같은 파일을 다시 공유해도 나가지 않고, Reprocess만 지금 모델로 다시 읽힙니다(Retry는 계획될 때의 모델로 감). provider 설정을 기다리며 막힌 분류도 Retry가 계획될 때의 provider로 가므로, 다른 provider로 바꿨으면 Reprocess가 길입니다. 읽기가 다 읽고 끝을 적지 못한 뒤 둘째 실행만 잘리면, 기록은 온전한데 job에 `partial`이 붙습니다. 글이 있는 스캔에서 못 읽은 쪽이 나중에 빈 쪽으로 밝혀져도, 글을 더한 마지막 읽기로 쓰는 노트와 분류는 그 쪽을 못 읽은 쪽으로 셉니다(파일의 목록은 지금 못 읽은 쪽만 말함).
      - **입력을 읽은 것으로 치는 job(`lectures._was_read`):** 끝난 것, 나갈 차례나 승인을 기다리는 것, 사용자가 건너뛰거나 취소한 것(보내지 않겠다고 한 것), 보냈는데 실패한 것(값을 치렀고 Retry가 있음)입니다. 뒤의 job에 자리를 내준 것, 보내기 전에 실패한 것, purge가 놓아준 것은 치지 않습니다. 정책에 막힌 것과 provider 설정을 기다리는 것(`not_set_up`)은 노트와 분류가 다릅니다. 노트는 치지 않으므로 남은 입력의 노트를, 지금 설정된 provider로 계획합니다. 분류는 칩니다. 파일 하나가 입력의 전부라 남은 입력이 없고, 막은 것이 풀리면 그대로 나가기 때문입니다(치지 않으면 두 번 나감).
      - **답이 오지 않은 쪽도 못 읽은 쪽:** 같은 job에서 읽은 쪽이 있으면 그 글을 기록하고 `partial`로 끝내며, 보냈는데 답이 오지 않은 쪽은 `pages_unread`에 이유 `tries_ran_out`으로, 보내지 않은 쪽은 `not_sent`로 남습니다. `not_sent`의 문구는 job이 그 쪽 앞에서 멈췄다고만 말합니다(provider의 실패일 수도, 시간이 다한 것일 수도 있음). 읽은 쪽이 없으면 실패합니다. 저절로 다시 보내지 않습니다. 정책·예산·승인에 막히면 마지막 시도여도 막힘입니다. 마지막 시도는 제한 시간의 90%에서 멈춰 읽은 것을 기록합니다. 버린 안: 읽은 쪽까지 버리고 실패(값을 치른 글을 잃음).
      - **실패하는 전송의 상한:** 시도는 처음 실패한 쪽에서 멈추고, 마지막(다섯째) 시도만 실패한 쪽을 지나가되 성공 없이 두 쪽이 이어 실패하면 멈춥니다. 그래서 provider가 죽어 있으면 쪽 수와 상관없이 job 하나의 실패한 전송은 여섯 번까지입니다. 읽히는 쪽 사이에 떨어져 있는 나쁜 쪽은 마지막 시도에서 하나에 한 번씩 더 실패합니다. 그 쪽들을 지나가야 뒤의 좋은 쪽을 읽으므로 수를 묶지 않습니다(실패한 전송도 추정액으로 예산에 셈). 다음 시도는 실패한 쪽의 다음 쪽부터 보내고, 다시 읽기는 보내지 않은 쪽, 모델이 글을 주지 않은 쪽, 실패한 쪽의 차례로 보냅니다. 앞의 청이 아무것도 못 읽고 끝났으면 그 청들이 실패한 수만큼 뒤에서 시작합니다(audit log에서 셈). 그래서 나쁜 쪽이 여럿 이어 있어도 뒤의 쪽이 영영 막히지 않습니다. 값: 나쁜 쪽이 여섯 개 넘게 이어 있으면 단추(첫 읽기가 실패했으면 Retry)를 여러 번 눌러야 합니다. 버린 안: 실패를 모두 지나가기(한 쪽을 읽은 뒤 provider가 죽으면 100쪽에 103번 실패), 실패한 전송의 수를 여섯으로 묶기(떨어진 나쁜 쪽 몇 개가 뒤의 좋은 쪽을 막음), 오류의 종류로 provider의 죽음을 가리기.
      - **막힌 다시 읽기:** 분류를 붙잡지 않습니다. 앞서 읽은 쪽으로 분류하고, 뒤에 새 글이 더해지면 한 번 더 분류합니다. 설정을 바꿔 다시 누르면 막혀 있던 앞의 청은 cancelled로 끝나, 정책을 풀어도 나가지 않습니다. 앞의 청이 막히기 전에 읽은 쪽은 새 청의 작업 폴더로 옮겨지고 앞의 폴더는 그때 지웁니다. 모델을 몇 번 바꿔 눌러도 이어지므로 읽은 쪽은 다시 보내지 않습니다(그 쪽을 읽은 모델은 Artifact의 모델과 다를 수 있음). 옮기지 못한 쪽이 있으면(디스크가 가득 참) 앞의 폴더를 남기고 새 청이 시작할 때 다시 옮깁니다. 그때도 못 옮기면 그 시도는 보내지 않고 다음 시도로 미루며, 마지막 시도만 그대로 보냅니다. 글을 받지 못한 쪽은 새 모델에 다시 묻습니다.
      - **세션에 서 있는 노트는 하나(`lectures._standing`, #245로 고침):** 어느 노트가 그 하나인지는 job의 순서나 상태가 아니라 지금 계획하면 나올 노트가 정합니다. `_standing`은 그 노트가 실제로 있거나 올 때 그 job을 말합니다. 기다리거나(차례, 재시도, 승인) 돌고 있거나 이미 쓰인 노트이고, 그 입력을 모두 읽는 것입니다. 사용자가 건너뛰거나 취소한 노트, 보냈는데 실패한 노트, purge가 가져간 노트는 있는 것도 올 것도 아닙니다. 계획하는 길은 모두 `_settle` 하나로 끝나며(입력의 job이 끝날 때, 노트가 보내지 않고 끝날 때, Capture가 들어올 때, 클라우드 처리를 허용할 때, 다시 만들기), 자리를 내주는 일(`_give_way`), 노트 job이 막 보내려 할 때(차례, 승인, Jobs의 Retry 모두, `_takes_turn`), 화면의 빠진 자료(`lacking`)가 같은 함수에 묻습니다.
        - **자리를 내줌:** 그 노트가 나갈 것이면 기다리던 다른 노트는 모두 cancelled로 끝납니다(`jobs.supersede`, end hook 없음). 이미 쓰였으면 그 노트가 읽는 입력이 빠진 것만 끝납니다. 옛 것이 나중에 나가면 새 쪽이나 새 파일이 빠진 노트가 current가 되었기 때문입니다. 막 보내려던 노트가 자리를 내주면 보내기 전에 스스로 끝나고, 승인을 기다리던 것이면 새 노트가 승인을 새로 묻습니다.
        - **오지 않을 노트에는 내주지 않음(#245):** [A]가 전송 뒤 실패하고, B가 와서 계획된 [A+B]를 사용자가 건너뛰거나 취소했거나 그것도 전송 뒤 실패했으면, Jobs에서 Retry한 [A]는 나갑니다. 전에는 [A]가 그 노트에 자리를 내주고 끝나 노트가 하나도 없었습니다. 버린 안: 물리친 [A+B]를 다시 계획하기(사용자의 뜻에 어긋남).
        - **Reprocess 하나는 노트를 한 번만 보냄(#245 리뷰, 2026-12-23):** 파일을 다시 읽는 Reprocess의 계획은 노트를 보내지 않고, 다시 읽은 것의 끝(성공, 실패, 막힘, 재시작이 실패로 돌린 것)이 계획합니다. 막혔거나 보내지 않고 실패한 노트가 있던 세션에서 옛 글과 새 글의 노트가 두 번 나갔기 때문입니다. 그런 끝이 오지 않는 것은 계획이 보냅니다(`lectures.rereads`): 같은 바이트가 앞의 Capture에도 있어 job이 새로 생기지 않는 사진과 녹음, 같은 Reprocess가 다른 Capture로 이미 다시 읽은 파일입니다.
          - **Cancel은 아무것도 보내지 않음(오케스트레이터 결정, 2026-12-23):** Jobs의 Cancel은 첫 읽기든 다시 읽기든, 결과가 이미 기록되었든 아니든 노트를 계획하지 않습니다(end hook 없음, 나중에도 없음). 세션 화면이 무엇이 빠졌는지 두 가지로 말합니다. 읽은 것이 노트에 없으면 다시 만들기를 둡니다. 아무것도 읽지 못했고 지금 읽는 것도 기다리는 것도 없으면, 노트가 있든 없든 그 자료의 이름과 까닭(취소, 실패, 건너뜀, 막힘, 읽을 reader 없음)과 무엇이 그것을 읽게 하는지를 말합니다("Not read: B.txt (its reading was cancelled). …"). 어느 단계에서 멈췄든 `lectures.not_read` 한 곳이 정합니다. 대부분은 그 Capture의 재처리만 읽습니다. 노트가 기다리는데 읽는 것이 없는 자료(파일을 읽지 않던 옛 build가 받았거나 ingest가 실패한 파일)이면 그 전에는 새 노트가 없다고 말하고, 다시 만들기의 답도 같은 말을 씁니다. 정책이나 승인에 걸린 것은 그쪽 말이 따로 있어 여기 넣지 않습니다. 다만 뒤의 읽기를 취소해 노트가 더 기다리지 않는데 앞의 읽기가 아직 승인을 기다리면, 여기서 그렇게 말합니다. 멈추라고 누른 것이 돈을 쓰면 안 되기 때문입니다. 값: 막혔거나 보내지 않고 실패했거나 계획된 적 없는 노트는, 다음 것(새 파일, 다음 Reprocess, 클라우드 처리 허용)이 계획하거나 사용자가 다시 만들기를 누를 때까지 없습니다. main은 그 가운데 계획된 적 없는 노트를 Reprocess의 계획에서 보냈습니다. 버린 안: 취소가 노트를 계획하는 hook(조건을 좁혀도 보내는 것은 같고, 갈라야 할 상태가 넷), 계획이 먼저 보내기(옛 글과 새 글로 두 번 나감).
          - **취소한 읽기는 끝난 것임(#263 결정 6, 오케스트레이터 결정, 2026-12-24):** 그 Capture의 재처리만 다시 읽습니다. 다시 만들기, 다음 파일, 허용, 쉬게 된 노트 가운데 어느 것도 다시 queue에 넣지 않고, 노트를 붙잡지도 않습니다. 보거나 듣거나 쪽을 읽는 job이 생기기 전에 멈춘 자료도 같습니다. 세션에서 그 바이트를 가진 Capture의 ingest를 모두 취소했거나, 그 파일의 읽기마다(처음이든 재처리든) identify나 추출을 취소한 것입니다(`lectures._is_stopped`, 결과가 기록된 뒤의 취소도 같음). 첫 읽기가 도는 사이 누른 재처리만 취소했으면(그것이 시작하기 전이든 뒤든) 첫 읽기는 이어집니다. 전에는 그런 사진, 녹음, 스캔을 다음 계획이 provider로 보냈고, 들어오자마자 취소한 글 파일은 노트를 끝없이 붙잡았습니다. 정하는 곳은 계획을 세우는 `_survey` 하나입니다.
            - 사용자가 취소한 것만 그렇습니다. 정책, 승인, 예산, provider 설정에 막힌 것은 끝이 아닙니다. 나중에 세션에 넣어 읽은 적이 없는 사진과 녹음은 이 세션에서 다음에 무엇이든 계획될 때 provider가 읽습니다(`NotRead.planned`). ingest를 취소한 자료와 같은 바이트를 다른 Capture가 세션에 가져오면 그것은 취소한 적이 없으므로 읽습니다. identify나 추출, 사진 읽기, 전사, 쪽 읽기를 취소한 바이트는 다른 Capture로 와도 읽지 않고, 재처리만 읽습니다. 읽기 자체(사진 읽기, 전사, 쪽 읽기)를 취소했으면 그 바이트를 세션에 먼저 가져온(`created_at`이 앞선) Capture의 재처리여야 합니다. 나중 Capture의 재처리에는 그 읽기의 job이 새로 생기지 않습니다(위 "Reprocess 하나는 노트를 한 번만 보냄"의, 같은 바이트가 앞의 Capture에도 있는 것). 화면은 이 비용을 계속 말하되, 부르는 것을 다 적지 않고 "once anything is planned for this session next (for example, …)"라고 합니다. 다시 만들기 옆의 설명도 같습니다. 한계: 먼저 가져온 Capture를 재처리해야 할 때도 화면은 "Reprocess its Capture"라고만 합니다.
            - ingest를 취소한 것을 다시 읽을 재처리가 아직 시작하지 않았으면 노트는 그것을 기다리고, 계획은 따로 읽지 않습니다(같은 자료를 두 번 보내지 않게). 멈춘 적이 없는 것의 첫 읽기는 재처리가 기다려도 queue에 넣습니다(PR #273 리뷰). 그 재처리는 시작하기 전에 취소되거나 실패할 수 있고, 그러면 아무도 읽지 않기 때문입니다. 값: 재처리가 이어지면 누른 대로 두 번 읽습니다. 버린 안: 재처리가 끝날 때 읽기(Cancel은 아무것도 계획하지 않고, hook이 하나 더 듦).
            - 한계: 멈춘 것의 재처리가 시작하기 전에 실패하면, 그것을 기다리던 노트(그 사이 온 파일의 것)는 저절로 오지 않습니다. 화면은 읽지 않은 자료만 말하고, 노트가 그 파일 없이 쓰였다고는 말하지 않습니다. 사진과 녹음이면 다시 만들기나 다음 계획이 그것을 읽고 노트를 보내고, 파일(글, 스캔, 그림 파일)이면 다시 재처리해야 합니다.
            - 한계: Inbox의 분류는 이 규칙을 쓰지 않습니다. 스캔의 identify를 결과가 기록된 뒤에 취소하면, 이어서 돈 추출의 끝이 쪽 읽기를 계획해 provider로 보냅니다(#263 전과 같음).
            - 값: 다시 만들기가 멈춘 것을 읽지 않으므로 노트가 그것 없이 나갑니다. 재처리는 Capture 단위라 옆 파일도 다시 읽습니다. 버린 안: 동작을 두고 문장만 넓히기(비용이 드는 쪽으로 틀림).
          - 한계: 다시 읽는 사이에 그 파일을 purge하거나 세션에서 떼면 남은 입력의 노트를 저절로 계획하지 않습니다. 이것도 화면이 말하고 다시 만들기를 둡니다. 옛 글의 노트가 끝난 자리가 비어 있을 때의 purge는 다릅니다(아래 `_outdated`).
        - **쉬는 노트(`_rests`):** 정책에 막혔거나, provider 설정을 기다리거나(`not_set_up`, #263), 보내기 전에 실패한 노트입니다. 지금 계획할 노트가 바로 그것이면 같은 job을 다시 돌립니다. 그래서 설정이 없는 동안 글이 없는 파일이 오거나 Hub가 다시 시작해도 job이 쌓이지 않습니다. 설정을 기다리게 된 노트의 끝은 세션을 다시 계획하지 않습니다. 남은 입력의 노트도 같은 설정을 기다리고, 계획은 그 사이 세션에 넣은 사진을 provider에 보내기 때문입니다. 빠졌던 파일이 다른 Capture로 돌아왔을 때도 같습니다. 빠진 파일을 읽는 막힌 노트는 끝내지 않습니다. 그 파일을 허용하면 그것이 지금 계획할 노트이고, 받아 둔 승인도 그 job의 것이기 때문입니다. 다만 그 노트가 읽은 글이 옛것이면 끝납니다(아래 `_outdated`).
        - **옛 글의 노트는 보내지 않음(`lectures._outdated`, #245, #263에서 넓힘, 오케스트레이터 결정, 2026-12-24):** 아직 쓰이지 않은 노트가 읽는 파일을 다시 읽어 글이 바뀌거나 없어졌으면, 무엇을 기다렸든(키, 승인, 예산, 재시도, 정책, 차례) 무엇이 돌리든(차례, Retry, 다시 시도, 승인, 재시작) 보내지 않고 끝냅니다. 남은 글이 있으면 그 글의 노트가 대신 계획됩니다. 없으면 아무것도 나가지 않고 화면이 글이 없다고 말합니다. 기준은 그 파일을 마지막으로 끝까지 읽은 것(`_Survey.now`, `lectures._last_read`)이고, 그 노트가 갈 provider가 받는 자료만 봅니다. 또 한 번 다시 읽는 중이어도 그 전에 끝난 읽기가 바꾼 글은 나가지 않습니다. 세션을 계획할 때마다 기다리는 노트에 묻고(`queue_plan`, 어느 노트가 서 있는지와 무엇을 읽었는지를 묻기 전), 막 보내려는 노트에도 묻습니다(`_takes_turn`, 실패했던 것을 Retry했을 때와 읽기가 끝나는 순간 돌고 있던 것). 취소되었거나 실패했거나 아직 끝나지 않은 다시 읽기는 아무것도 바꾸지 않았습니다(글자는 다시 읽었고 쪽 읽기가 승인을 기다리는 PDF도 그럼). 세션을 떠났거나 purge되었거나 정책에 막힌 파일은 앞의 규칙대로입니다. 세션의 다른 파일을 읽는 중이어도 바로 끝나고, 남은 글의 노트는 마지막 읽기가 끝날 때 한 번 옵니다. 값: 다시 읽은 답이 잘못 비어 있어도 앞의 글로 쓰지 않습니다. 버린 안: 새 노트가 자리를 넘겨받을 때만 묻기(글이 하나도 남지 않은 세션의 옛 노트가 나가고, 키를 기다리는 두 노트가 함께 나감).
          - **마지막 읽기가 달리 끝나도 그 노트는 옴(#263, 오케스트레이터 결정, 2026-12-24):** 이렇게 끝난 노트(job의 error가 `jobs.OUTDATED`)의 자리를 아직 아무도 받지 않은 세션(`lectures._is_vacant`)이 그렇습니다. 읽던 파일을 purge하면 그 job이 end hook을 빚져, 그 파일이 있던 세션 가운데 그런 세션만 다시 계획합니다(다른 세션은 계획하지 않음). 세션이 휴지통에 있는 동안 읽기가 끝나면 거기서 계획합니다. 기다리던 노트는 휴지통에서도 나갔을 것이기 때문이고, 그 세션의 다른 자료는 읽지 않습니다. 꺼내기만으로는 아무것도 계획하지 않습니다(Mutation에는 계획 hook이 없음). 마지막 읽기를 Cancel하면 취소는 계획하지 않으므로 화면이 계획된 노트가 없다고 말하고, 다시 만들기나 다음 계획이 보냅니다. 한계: 읽던 파일을 다른 세션으로 옮기거나 떼면 오지 않습니다(화면이 말하고 다시 만들기가 있음). 버린 안: 다 읽힐 때까지 끝내지 않기(나가지 않을 전송의 승인을 계속 물음).
        - **누른 다시 만들기는 이어짐(`lectures._press`, #263, 오케스트레이터 결정, 2026-12-24):** 다시 만들기로 부탁한 노트가 나가기 전에 자리를 내주면 부탁은 그 자리를 받는 노트로 넘어갑니다(같은 nonce). 옛 글이라 끝났으면 남은 글을 앞의 노트가 이미 읽었어도 한 번 보냅니다. 그 노트도 옛 글이 되면 다시 이어지고, 나갔거나(실패도), 사용자가 건너뛰거나 취소했거나, 그 노트가 읽던 파일을 purge했으면 거기서 끝입니다. 승인이나 예산을 기다리면 그 하나만 기다립니다. 남은 글이 없으면 아무것도 나가지 않고 화면이 그렇게 말합니다. 버린 안: 한계로 적기(누른 것이 말없이 사라짐).
        - **화면과 다시 만들기(`lectures.note_job`):** 기다리는 노트가 있으면 job이 아무리 오래됐어도 그것을, 없으면 가장 뒤의 것을 말합니다. 자리를 내준 것은 보지 않고, 빠진 파일 때문에 쉬는 노트는 다른 노트가 없을 때만 봅니다. provider 설정을 기다리는 노트 옆에는 지금 설정된 provider가 그 노트의 것과 다를 때만 다시 만들기를 둡니다(`lectures.waits_for_another`). 같으면 설정한 뒤의 Retry가 길입니다.
        - **빠진 자료를 말함(`lectures.lacking`, #245):** current 노트가 지금 계획할 노트보다 좁고 그 노트가 오고 있지 않으면, 화면이 무엇 없이 쓰였는지 한 줄로 말하고 다시 만들기를 둡니다. 파일이 통째로 빠졌으면 "without C.txt, which the session has now", 쓰인 뒤에 더 읽은 것이 있으면 "without what was read of a.pdf since"입니다. 저절로 보내지 않습니다(비용).
        - **purge:** 기다리던 노트의 파일을 purge하면 그 노트가 어느 상태로 기다렸든 end hook을 빚지고, 남은 입력의 노트를 계획합니다. 읽는 중이던 파일의 purge는 그 파일이 있던 세션에서 옛 글의 노트가 끝난 자리만 채웁니다(위). 어느 purge도 지운 것이 있던 세션 밖은 계획하지 않습니다(`jobs.WAS_ABOUT`). 자리를 내준 노트가 다시 필요해지면 새 job으로 만들고, 같은 입력을 읽은 노트가 있으면 만들지 않습니다.
        - **보내지 않고 두는 것(화면이 위의 한 줄로 말하고 단추가 있음):** 다 쓴 노트나 실패한 노트의 파일을 purge한 뒤, 정책을 Mutation으로만 푼 뒤(아래 경계), 사용자가 건너뛰거나 취소한 뒤, 이미 보냈거나 물리친 노트를 다른 세션에서 누른 허용이 다시 계획한 뒤입니다.
        - 버린 안: 입력이 같은 job을 골라 남기기(모양마다 규칙이 늘고, 막혔던 옛 노트와 새 노트가 함께 나감).
      - **첫 읽기보다 Reprocess가 먼저 끝나면:** 재시도를 기다리던 첫 읽기는 깨어나도 보내지도 기록하지도 않고 실패로 끝납니다. 뒤늦게 기록해 Reprocess의 글을 덮었기 때문입니다.
      - **화면:** 100쪽 상한을 넘어 보내지 않은 쪽을 못 읽은 쪽과 따로 말합니다. 보내는 단추는 없습니다. Approvals는 다시 읽기 job에 어느 쪽을 보내는지, 건너뛴 뒤에는 Reprocess가 아니라 못 읽은 쪽만 다시 읽기를 쓴다고 말합니다.
      - **Reprocess는 새로 읽음(바꾸지 않음):** 다시 읽기로 얻은 쪽을 뒤의 Reprocess에서 모델이 또 거절하면, 그 쪽의 글은 노트와 검색에서 빠지고 단추가 다시 나옵니다. 글은 옛 Artifact에 남습니다. 버린 안: 앞 Artifact의 글을 Reprocess에 섞기(다시 읽기를 청한 까닭이 앞의 글이 틀려서일 수 있음).
      - **알려진 한계:** 시도 사이에 읽은 쪽은 job의 작업 폴더에 있어, Hub가 그 사이 다시 시작하면 없어지고 다시 보냅니다. 앞 버전이 빈 쪽만 더한 Artifact로 계획한 분류는 승인해도 실패합니다(앞서의 분류가 이미 실패한 때만 생기고, 더 나가는 전송은 없음). 다 읽기 전에 막힌 다시 읽기를 건너뛰면 그때까지 읽은 쪽을 버립니다(전부터 있던 동작). 전송마다 확인하는 설정에서는 승인할 때마다 시도 횟수가 처음부터라, 실패하는 쪽은 사용자가 승인을 그만둘 때까지 다시 묻습니다.
    - 노트, 분류, 전사는 잘리면 JSON을 읽기 전에 실패하고 이유와 상한을 적습니다. OpenAI의 전사 응답은 잘림을 알리지 않으므로 지금은 다른 adapter에만 닿습니다.
    - 글 없이 상한·필터·거절로 끝난 답은 한 번만 보내고 job이 이유와 함께 실패합니다. 단점: 우연히 빈 답도 사용자가 다시 눌러야 합니다. `status: failed`와 모르는 이유의 빈 답은 전처럼 재시도합니다.
    - 노트와 분류의 prompt는 잘린 블록 뒤에 뒤가 빠졌다고 적고, `inputs_cut {count}`(prompt에 든 잘린 블록과 읽지 못한 쪽)를 답니다. prompt에 자리가 없어 빠진 블록인 `inputs_truncated`와 다릅니다. 근거의 발췌와 기간 요약 화면도 잘린 입력을 말하고, `inputs_cut`이 있는 노트가 검색 결과나 Ask의 인용이면 잘린 입력으로 쓴 노트라고 말합니다.
    - 답의 문자는 D27처럼 바꿉니다. JSON escape로 들어온 것도 잡히게 읽은 뒤에 합니다.
    - provider의 오류 코드와 job의 오류 문구도 같이 바꿉니다. 그런 문자가 든 오류로 job이 `running`에 남지 않습니다.
    - usage를 말하지 않는 답의 비용은 0이 아니라 추정액으로 세고, Costs가 추정액이라고 표시합니다.
    - 출력 상한은 올리지 않았습니다(재기 전, [[사내] #138](https://github.com/jemings/CampusLife/issues/138)). 이미 잘려 기록된 Artifact에는 표시가 없고, 고치는 도구도 없습니다.
  - **정책이 섞인 입력(결정 7):** 노트 provider가 받지 않는 정책의 입력은 빼고 `inputs_excluded {count}`를 답니다. job이 Artifact 없이 끝난 입력은 `inputs_unprocessed {count}`(둘 다 보낼 때 셈, #263), 거부한 인용과 블록은 `citations_refused`·`blocks_refused`입니다. 정책에 막힌 노트는 그 job의 끝 hook이 세션을 다시 계획합니다. 버린 안: 하나라도 엄격하면 노트 전체를 막기.
  - **재시작으로 실패한 job의 끝 hook:** migration 0015의 `processing_jobs.end_hooks_owed`를 재시작 복구가 job을 실패시키는 트랜잭션에서 켜고, 다음 runner가 시작할 때 hook을 한 번 실행한 뒤 끕니다. 시작 때 세션 전체를 훑지 않으므로 아무도 요청하지 않은 유료 노트가 생기지 않습니다. 그 hook이 예외를 내면 그 hook만 되돌리고 다시 실행하지 않으며, 세션은 다음 입력이나 job의 끝에서 계획됩니다.
- **로컬 UI(PR4a #157, PR4b #160)**
  - **재생(결정 21):** `GET /attachments/{id}/media`가 원본을 inline으로 보냅니다. 형식은 `detected_mime or declared_mime`이 허용 목록(audio/mp4·mpeg·wav·ogg·webm·flac, video/mp4·webm, image/jpeg·png·gif·webp)에 있을 때만이고, 나머지는 415입니다. `nosniff`와 `CSP: sandbox`는 유지하고, 페이지 CSP에 `media-src 'self'`를 더합니다. `/original`은 그대로 내려받기입니다. 재생은 `cloud_policy`로 막지 않습니다(`blocked`는 모델 추론만 막음).
  - **근거(결정 22):** 근거를 화면으로 바꾸는 것은 `evidence` 모듈 하나이고, 세션·Item·Inbox·질문 인용이 같이 씁니다. capture 앵커는 `campuslife_contracts.timeline.segment_at`(capture_ms의 역함수, 경계의 ms는 뒤 세그먼트)으로 세그먼트를 고릅니다. 발췌는 `transcript`·`image_description`의 current 블록 가운데 ref 범위가 겹치는 것입니다. **extraction 블록은 #10 결정 7대로 그 refs에 같은 Locator가 있을 때만 인용합니다**(PR4a 리뷰). 두 구간은 끝점만 닿으면 겹치지 않고, 점은 구간 경계를 포함합니다. capture 앵커 구간이 세그먼트 끝을 넘으면 세그먼트 끝에서 자릅니다. 겹침을 쓰면 상자 없는 Locator가 그 이미지의 OCR 블록을 모두 인용하기 때문입니다. 발췌는 세션·Suggestion·Item 화면에 보이고, Inbox 목록과 질문 인용에는 넣지 않습니다. 일부 세그먼트를 purge하면 그 Capture의 근거는 자리를 찾지 못한다고 보입니다.
  - **fork(결정 25):** **Fork into a Note**는 블록 순서대로 본문을 쓰고(heading `## `, question `Q. `, quiz는 번호 붙인 선택지와 `정답:`·`해설:`), refs가 있는 블록 끝에 `[^k]`를 붙여 `fields.refs`에 둡니다. LLM text 안의 `[^…]`는 지우고 남은 `[^`는 `[ ^`로 띄웁니다. payload가 없는 quiz는 선택지와 정답 줄 없이 씁니다(지어내지 않음). fork는 사용자의 수락이고(D9) Mutation 적용기를 거칩니다. 원본이 current가 아니면 Note 화면이 "새 버전 있음"과 링크를 보입니다. 비교(diff)는 없습니다.
  - **다시 만들기(결정 24):** 노트 job만 `reprocess` nonce로 다시 돌립니다. 상류 job은 다시 돌지 않습니다. 세션에 서 있는 노트 job(#233)이 미정착(pending·running·retry_wait·blocked)이면 버튼 대신 그 상태와 할 일을 보입니다. 정책에 막혀 쉬던 노트가 이제 나갈 수 있는데 저절로 오지는 않고, 노트가 없거나 있는 노트에 빠진 자료가 있으면 버튼도 보이고, 누르면 새 노트가 그 자리를 대신합니다(#245). 전사까지 다시 하려면 Capture의 재처리입니다.
  - **승인할 Estimate는 `processing_jobs.estimate` 열에 둡니다(결정 20, migration 0016).** 막힌 job의 Estimate를 그 job 행이 가지므로, 승인이 대조할 값의 주인이 하나입니다. `finish`와 `retry`가 지웁니다. 승인 POST는 한 쓰기 안에서 job이 막혀 있고 기다리는 승인의 종류가 맞는지, 저장한 `approve_usd`가 폼 값과 같은지(None은 None과만) 보고, 맞으면 승인 기록, retry, runner 깨우기를 합니다. 맞지 않으면 아무것도 쓰지 않습니다. 0016 DB는 이전 Hub가 거부합니다. 단가가 바뀌면 저장한 값이 낡지만, 다시 막혀 새 금액을 묻습니다(닫힌 쪽). 버린 안: 별도 표(주인 둘), 화면에서 다시 판정, `error` 문자열에 JSON.
  - **provider 설정(결정 19):** 로컬 UI `/providers`가 route, allow-list, 단위(`input_tokens`·`output_tokens`·`audio_seconds`·`images`)별 단가, 월 예산·job 상한, 전역 확인을 정합니다. 키는 CLI로 넣고 화면은 "저장됨/없음"만 보입니다. 설정 변경은 audit하지 않습니다(D8은 전송만 요구). "설정을 기다리는 job N개 다시 시도"가 `not_set_up` job을 retry합니다.
  - **"이 녹음 클라우드 처리 허용"(결정 10·23):** `lectures.allow_cloud`가 그 Capture의 녹음·사진 Attachment 가운데 `cloud_allowed`가 아닌 것을 화면에 보인 값(`from`)으로 patch하고(D18), 적용된 Blob의 막힌 `policy_blocked` job을 한 쓰기에서 retry하고, 그 Blob이 about인 세션마다 지금의 자료로 노트를 계획합니다(#233 결정 16, `_note_let_go`). 어느 Capture로 그 바이트를 가졌든 같습니다(#245: 전에는 허용한 Attachment의 세션만 봄). 다만 같은 바이트를 가졌을 뿐 허용한 Attachment가 about이 아닌 세션에서는, 이미 보냈거나 사용자가 물리친 노트를 다시 보내지 않습니다. 그 세션의 노트를 청한 것이 아니기 때문이고, 빠진 것은 그 세션의 화면이 말합니다. 막혀 있던 옛 노트들은 다시 돌리지 않고 그 노트에 자리를 내줍니다. 노트 job 자체가 막혔으면(A) 지금 계획할 노트와 같은 job일 때만 그 job이 다시 돕니다. 정책을 조였다 풀어 끝난 옛 노트로 수렴하면(B) nonce로 새로 씁니다. current 노트나 지금 쓰이고 있는 노트가 그 입력을 모두 읽었으면 보내지 않습니다. 다시 돌린 job이 있는지는 노트를 계획하는 데 보지 않습니다. 노트를 계획하지 않고 끝나는 job(Inbox에서 막혔다가 강의에 넣은 파일의 `classify.inbox`)도 있기 때문입니다(#203 결정 4). patch와 retry는 한 트랜잭션이 아니므로, 그 사이 Hub가 죽으면 버튼을 다시 누릅니다(patch는 duplicate, retry는 일어남). CAS에 진 Attachment는 retry하지 않고 `/conflicts`로 안내합니다. 열린 ConflictRecord나 다른 Capture가 같은 Blob을 더 엄격하게 쥐면 "아직 막힘"과 이유를 보이고 retry하지 않습니다. `allow_cloud`는 계약대로 `JobContext`를 받는데 거기에 runner가 없으므로, runner를 깨우는 것은 부른 라우트입니다. 3단계의 노트는 비용을 다시 냅니다(확인과 예산은 그대로 적용). *(#197로 고침: patch 대상은 `lectures`가 한 곳(`Release`·`Target`)에서 정합니다. 그 Capture의 녹음·사진·파일 Attachment에 더해, 명시값 `cloud_policy`가 있으면 Capture 자신도 같은 Mutation 묶음에서 patch하고(entity `capture`), 화면은 파일 뒤에 `Capture: <값> (명시값)`을 보입니다. 같은 세션에서 같은 바이트를 가진 강의 Capture들은 세션이 그 바이트를 한 번만 읽으므로 한 폼으로 함께 풉니다. Capture가 풀리면 다시 돌릴 후보는 그 Capture의 모든 입력 Blob이고(비입력 role인 `web_snapshot` Attachment는 넣지 않음) *(#203 Fix 1로 고침: 그 Capture의 `web_snapshot` Attachment Blob도 넣습니다. 명시값이 그 min에 들기 때문입니다.)*, 파일이 풀리면 그 파일의 Blob입니다. *(#203으로 더함: 강의 입력 Capture의 `web_snapshot` Attachment도 Release의 Target입니다. Captures 화면은 그 Capture를 통째로 거절하므로(#200 결정 7) 그 Capture의 보유자를 모두 푸는 길은 세션 화면 하나여야 하기 때문입니다. 그 값이 `cloud_allowed`보다 엄격하면, 입력이 막혔는지와 상관없이 그 Release의 폼이 뜨고 줄 `링크 스냅샷: <값>`을 보입니다. 그린 뒤 바뀜 409·지워짐 400 규칙은 다른 Target과 같고, 풀리면 그 Attachment의 Blob을 다시 판정합니다. 스냅샷은 노트 입력이 아니므로 노트 계획에는 영향이 없습니다. Capture의 명시값 Target이 풀리면 그 Capture의 입력 Blob과 `web_snapshot` Attachment Blob을 모두 다시 판정합니다(#203 Fix 1). 명시값은 그 Capture의 Attachment 하나하나의 min에 들기 때문입니다(`policy.effective_policy`가 Attachment에서 Capture까지 따라감). 그래서 스냅샷 Attachment가 이미 `cloud_allowed`이고 명시값만 막고 있던 경우에도, Inbox 시절 막힌 그 Blob의 `classify.inbox`가 다시 돕니다. 후보마다 실효 정책 검사는 그대로 거칩니다.)* 폼을 그린 뒤 명시값이 지워지면 폼 전체를 400으로 거절하고 다시 그리라고 답하며, 다른 값으로 바뀌었으면 그 patch는 CAS에 져 409와 Conflicts 안내가 되고 답은 Capture의 값을 파일과 따로 셉니다. "다른 Capture"는 이제 그 묶음 밖의 Capture입니다.)*
  - **버튼은 정책이 막는 것일 때만 보입니다(PR4b 리뷰).** 파일 자신의 job capability에 provider가 route되어 있고 Hub에 그 adapter가 있으며, 그 job이나 노트의 provider(역시 route와 adapter가 있는 것)의 `takes_in`에 실효 정책이 없을 때입니다. route나 adapter가 없으면(`not_set_up`) gateway가 정책보다 먼저 거절하므로 버튼 대신 `/providers` 안내를 보이고, allow-list 밖이면 역시 `/providers`로 안내합니다. 이 안내들은 세션에 실제로 막힌 job이 있을 때만 보입니다. 버린 안: route가 없어도 버튼을 보이기(막는 것은 설정인데 정책을 풀라고 권함).
  - **purge된 입력의 job은 손댈 수 없습니다(PR4b 리뷰).** 키가 `released:`인 막힌 job은 retry할 수 없으므로(`NotRetryable`) `/providers`의 다시 시도와 `/approvals` 목록·nav 수에서 빠지고, 그 job의 승인 POST는 아무것도 쓰지 않습니다. 규칙은 `jobs.waits`·`jobs.blocked_for` 한 곳에 있습니다.
  - **비용(결정 26):** `/costs?month=YYYY-MM`은 Asia/Seoul 기준 달의 send를 `at` 범위로 읽어 모델별, 세션별(job_key → job → subject), 질문(`qa:`), purge된 입력(released 키)으로 묶고, 최근 send 200건을 보입니다. 세션 묶음은 세션 id로 하고 이름은 "제목 · 과목"이며, 그래도 같으면 날짜, 그래도 같으면 id 앞 8자를 붙입니다(PR4b 리뷰). 여러 세션에 about인 Blob의 send는 각 세션에 모두 셉니다. 달의 범위 전체가 UTC로 바뀌는 0001-02 ~ 9999-11만 받고 나머지는 400입니다. 추정은 이미지 1장·오디오 초 단위이고 usage는 토큰 단위라 둘의 단위가 다르다는 것을 화면이 밝힙니다. 맞추는 일은 실제 키로 재는 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)입니다.
  - **화면 언어(결정 27):** 영어 본문에 계약이 이름 붙인 한국어 라벨("n개 제외", "이 녹음 클라우드 처리 허용", "다시 만들기")을 씁니다. nav에 Lectures, Approvals (N), Costs, Providers가 있습니다. LLM 출력(블록 text, 선택지, 해설, 제목, 파일명)은 모두 escape합니다.
- **D8 표시(할 일 8a, #8 결정 28–31, 2026-12-15):** D8의 "정책을 엄격하게 바꾸면 이미 N회 전송됨(회수 불가)"은 Hub 화면에만 둡니다.
  - **트리거(결정 28):** Captures 화면의 **클라우드 전송 막기**입니다. Capture마다 `local_only`나 `blocked`를 고르면 `capture_policy.restrict`가 화면이 보인 값이나 지금 값이 그보다 느슨한 파일을 Mutation applier로 patch합니다. `from`은 늘 화면이 보인 값이라(D18), 화면을 그린 뒤 바뀐 파일은(그 뒤 느슨해져 화면에는 이미 그 값으로 보였던 파일도) CAS에 져 ConflictRecord가 되고 `/conflicts`로 안내합니다. 그 기록의 더 엄격한 값을 gateway가 읽습니다(#18 결정 11). job에는 손대지 않습니다. gateway가 다음 호출을 막습니다. 버린 안: `lectures.allow_cloud`를 양방향으로 일반화(강의 planner 지식이 일반 모듈로 샘), 클라이언트 편집기(정책을 바꾸는 클라이언트가 없음).
  - **PR #163 리뷰에서 정한 것(오케스트레이터 결정 2026-12-15):** (1) 지금 값과도 견줍니다. 화면 값만 보면 그 뒤 느슨해진 파일에 patch를 만들지 않아 "nothing changed"라고 답하고 파일이 `cloud_allowed`로 남았습니다. applier는 `from`과 `to`가 같은 patch도 지금 값과 견주므로(`user_data._compare_and_set`), 화면이 이미 그 값으로 보였어도 CAS가 돕니다. 버린 안: 지금 값에서 patch(다른 장치의 변경을 CAS 없이 덮음). (2) patch id는 화면의 seed, 파일, 고른 값으로 만듭니다. 버린 안: 순번(같은 폼을 다른 값으로 다시 보내면 첫 patch의 duplicate가 되어 "Made blocked"라고 거짓으로 답함), seed를 뺀 id(막은 뒤 다른 장치가 풀고 새 화면에서 같은 값으로 다시 막으면 첫 patch의 duplicate가 되어 파일은 `cloud_allowed`로 남는데 "Made"라고 답함). (3) 답은 Post/Redirect/Get입니다. POST는 적용하고 303으로 결과 화면(`/captures/{id}/restricted?to=&seed=`)에 보내고, 그 화면은 applier가 그 id들에 남긴 결과와 지금 파일로 파일마다 "made"(이미 N회 전송됨(회수 불가)과 함께), "lost", "already", "기록 없음", "사라짐"을 다시 만듭니다. 새로고침이나 같은 POST의 반복도 같은 답이고, 일부가 진 경우 성공한 파일과 그 N이 가려지지 않습니다. 버린 안: 진 경우 409만 내는 화면(일부 성공과 N을 가림), 요청 본문으로 만든 답(새로고침과 반복에서 거짓이 됨). (4) 그 화면의 id에 applier 기록이 없는 파일(다른 화면의 seed, 잘못 친 seed, 보관 기간 `RESULT_RETENTION` 90일이 지난 결과)은 지금 값으로만 읽습니다. 고른 값만큼 엄격하면 "already", 아니면 "기록 없음"과 지금 값을 보이고 Captures 화면으로 안내합니다. "nothing changed"는 느슨한 파일이 하나도 없을 때만 씁니다. 그래서 보관 기간이 지난 결과 화면은 내용이 달라질 수 있지만 거짓은 말하지 않습니다. 버린 안: 기록 없음을 "already"로 읽기(느슨한 파일을 두고 "nothing changed"라고 답함). (5) 충돌 경고와 파일별 기록 링크는 그 ConflictRecord가 지금 열려 있을 때만 냅니다. 닫힌 뒤에는 그 파일 행이 충돌이 정리됐다는 것과 지금 값을 보입니다. 버린 안: applier 결과만 보기(기록을 닫은 뒤에도 "wait as conflicts"라고 함). (6) 화면과 POST 사이에 purge된 파일은 폼 전체를 막지 않습니다. 남은 파일은 그대로 patch하고, 사라진 파일의 patch도 applier에 보내 deleted로 거절된 기록을 남기며, 303 주소의 `gone=`이 그 파일을 이름합니다. 결과 화면은 그 가운데 기록이 거절이고 purge 기록에 있는 것만 "사라짐"으로 보입니다. 400은 형식이 틀린 폼(파일이 없음, purge되지 않은 다른 Capture의 파일이나 없는 파일, 정책이 아닌 값, 더 엄격하지 않은 선택)에만 냅니다. 이전의 "refused" 행은 닿는 경우가 없어 없앴습니다. 버린 안: 폼 전체 거절(나머지 파일이 `cloud_allowed`로 남음), 400 문구만 고치기(같은 결과).
  - **N은 Hub 화면에만(결정 29):** feed와 계약 멤버를 더하지 않습니다. 계약은 additive-only라 한번 더한 멤버를 뺄 수 없고, 멤버를 두면 외부 전송마다 touch가 늡니다. 나중에 클라이언트 편집기를 만드는 이슈가 멤버를 더합니다.
  - **저장 모양(결정 30):** 표 `provider_send_blobs(call_id, sha256)`입니다(migration 0017, sha 인덱스, append-only trigger, 같은 call_id로 send를 찾는 `audit_log` 부분 인덱스). gateway가 판정과 같은 추적(`policy.traced`)으로 닿은 Blob을 send 트랜잭션에서 기록하고, `effective_policy`는 그 위의 얇은 함수입니다. 읽기는 `providers/sent.py`의 `of_blobs` 하나입니다. 0017은 그 전 send를 SQL로 한 번 backfill합니다(`blob:`은 그대로, `artifact:`는 `input_hashes`로). 버린 안: `details.blobs`. 옛 행을 고칠 수 없어, 읽을 때 추적하는 두 번째 경로가 영구히 남고 그 경로는 단조가 아닙니다(사진 하나만 purge해도 세그먼트의 N이 4에서 3으로 줄었음, grilling probe, 합성 데이터). 속도는 grilling이 합성 데이터로 로컬 in-memory에서 잰 값으로 8000건에 표 0.6 ms, `details.blobs` 11.8 ms입니다(쪽마다 Blob 100개, 운영 수치가 아님). 단점: 0017 DB는 이전 Hub가 거부하고, 0017 전에 purge된 Artifact를 읽은 send는 backfill에서 빠집니다(배포 DB의 건수는 [[사내] #138](https://github.com/jemings/CampusLife/issues/138)).
  - **N의 정의(결정 31):** Blob 단위입니다. 파생 전송(transcript·image_description·lecture_note·extraction을 보낸 것)을 포함하고, *(D42로 보충: 필기 그림과 읽은 필기의 글은 strokes의 전송이고, 그 아래 PDF의 전송이 아님)* 외부 전송(`local: false`)만 셉니다. 결과와 상관없이 모든 send를 셉니다(닫힌 쪽). 조이기 전에는 정책 옆에 "N회 전송됨"을, 조인 뒤에는 결과에 "이미 N회 전송됨(회수 불가)"을, purge 확인과 가져오기 결과에도 같은 문장을 보입니다. N이 0이면 문구가 없습니다. 확인 단계는 두지 않습니다(조이기는 안전한 쪽).
  - **경계:** #16 PR8a의 Conflicts가 Attachment `cloud_policy` 기록을 채택해도 실효 정책이 더 엄격해지지 않으므로 N을 보이지 않습니다. 과목 단위 N 합계와 클라이언트의 정책 편집기는 범위 밖입니다.
- **D8 나머지(할 일 8b, #8 결정 32, 2026-12-16):** D8이 요구하지만 주인이 없던 Hub 화면 두 가지를 `capture_policy`·Item 폼과 같은 묶음에 넣습니다. 과목별 `confirm_each_send`는 이미 있어 더하지 않습니다.
  - **(a) 클라우드 전송 허용:** Captures 화면에서 강의 세션과 닿지 않은 Capture마다 `local_only`나 `cloud_allowed`를 고르면, `capture_policy.loosen`이 화면이 보인 값이나 지금 값이 그보다 엄격한 파일을 Mutation applier로 patch합니다(`from`은 화면 값, D18). 그다음 한 트랜잭션에서 정책이 막아 둔 job(BLOCKED `policy_blocked`)을 retry합니다. 후보는 applier가 보유자를 하나라도 풀어 주었으면 그 Capture가 덮는 Blob 전부(`capture_policy.covered`: 파일들과 current 스냅샷)이고, 아무것도 풀어 주지 않았으면(patch할 것이 없었거나 CAS를 모두 잃음) current 스냅샷뿐입니다. Capture의 명시값은 그 모든 Blob의 min에 들기 때문입니다(#195 Fix 1, #197 결정 4가 시험으로 고정). 이 Capture에는 노트 planner가 없으므로 하는 일은 retry뿐입니다. 다만 지금 정책이 그 job을 다시 막으면 retry하지 않습니다. 같은 바이트를 가진 다른 Attachment(D2)나 열린 충돌이 더 엄격한 경우, 그리고 gateway가 막을 경우입니다. 뒤쪽은 gateway의 판정 중 정책 부분을 뺀 함수 `gateway.policy_refusal`(blocked, provider가 받는 정책, 허용 목록)을 gateway와 retry 판정이 함께 씁니다. 판정은 job이 계획된 route(params, 없으면 지금 route)로 합니다. 결과 화면이 파일마다 "planned for <provider>, which needs <policy>"나 "<provider> is not on the provider allow-list" 같은 이유를 보입니다. 키·예산·확인은 job이 돌 때 gateway가 판단하므로 여기서 보지 않고, `policy_blocked`가 아닌 BLOCKED job(`confirmation_required`·`not_set_up`·`budget_blocked`)은 retry하지 않습니다. 8a의 규칙을 그대로 씁니다: mutation id는 방향·seed·파일·고른 값으로 만들고, 답은 303 뒤 `/captures/{id}/loosened`이며, applier 기록과 지금 파일·job으로 다시 만듭니다("기록 없음", "사라짐", 열린 충돌 포함). 강의 세션과 닿은 Capture는 여기서 풀지 않고(폼을 그리지 않고 POST는 400) 세션 화면의 **이 녹음 클라우드 처리 허용**으로 갑니다. 그 Capture의 명시값도 거기서 풉니다(#197). *(#203으로 더함: 세션 허용도 Target이 하나라도 풀린 Capture의 current 스냅샷(`capture_policy.covered`와 같은 정의)에서 정책이 막은 job을 같은 규칙으로 다시 돌립니다. 지금 실효 정책이 `cloud_allowed`면 retry하고, 아니면 `Allowed.still_blocked`에 `policy.held_stricter`의 이유를 담습니다. 강의에 넣기 전 Inbox에서 계획되어 막힌 `ocr.pdf`·`classify.inbox`가 대상이고(처음부터 강의에 about인 Capture에는 스냅샷 job이 계획되지 않음), 그 `classify.inbox`는 보내는 것 없이 FAILED로 끝납니다. provider 경로 판정(`why_held`)은 하지 않아 provider 때문에 다시 막힐 수 있으며, 입력 Blob도 지금 그렇습니다(받아들임).)* *(#200으로 고침: 거절은 강의 입력 Capture에만 합니다. 살아 있는 세션이 읽는 입력 Attachment(role이 `lectures.INPUT_ROLES`, 곧 `audio_segment`·`photo`·`file`·`text`)를 가진 Capture로, 그 Attachment가 직접 `about`이거나 Capture가 `about`인 경우입니다. 세션 화면의 Release(`lectures.releases`)가 담는 집합과 같아서, 여기서 거절한 Capture는 늘 세션 화면에 이름이 있습니다. 입력 role 집합은 `lectures.INPUT_ROLES` 한 곳에 있고 `inputs_of`·`_about_session`·이 판정이 함께 읽습니다. 입력이 없는 Capture(url만 가진 링크, `web_snapshot`만 가진 Capture)는 노트를 먹이지 않으므로 강의에 about이어도 여기서 풀고, 노트는 retry하지도 다시 계획하지도 않습니다.)* 휴지통의 세션은 닿은 것으로 치지 않습니다(그 세션 화면도 planner도 없음). Captures 화면은 한 페이지의 Capture를 질의 세 번으로 한꺼번에 가립니다(`capture_policy.holding_lecture_inputs`, #200 전 이름 `about_lectures`). 버린 안: `lectures.allow_cloud`를 일반화(결정 28과 같은 이유로 강의 planner 지식이 샘), 강의 Capture도 여기서 풀기(노트를 다시 계획하지 않아 노트가 막힌 채 남음), 막힌 job을 모두 retry(provider가 받지 않는 job은 곧바로 다시 막힘).
  - **(a)와 `traced`:** retry된 job은 전과 같이 `blob:` 입력으로 gateway를 부릅니다(`lectures.py`의 전사·사진 설명). 그래서 (a)는 `attachment:` 입력 경로를 새로 열지 않습니다. 8a 리뷰의 변이 "`traced`가 Attachment의 Blob을 보지 않음"은 여전히 닿는 경로가 없어, 그 변이를 죽이는 시험을 더하지 않았습니다.
  - **(b) 과목 기본값의 확인:** Hub 화면이 `fields.default_cloud_policy`를 `cloud_allowed`로 만들 때(전에 그 값이 아니었을 때) **이 과목은 녹음 처리 허용을 확인함** 칸을 받습니다. 경로는 넷이고 모두 한 판정 `course_policy.judged`를 실제로 보낸 값으로 씁니다: Item 폼(새 과목과 편집), Suggestion 화면의 수락(create와 patch), Conflicts 화면의 채택, Inbox의 일괄 수락. 일괄 수락은 칸을 받지 않으므로 그런 Suggestion은 적용하지 않고 "그 화면에서 수락하세요"와 링크를 보이며, 나머지 결정(같은 Suggestion의 dismiss 포함)은 그대로 적용합니다. 칸은 폼이 기본값 컨트롤을 그리면 보이는 값이 무엇이든 그립니다(Suggestion 수락 폼의 과목 create와 그 key를 가진 patch). 사용자가 그 컨트롤에서 `cloud_allowed`를 고를 수 있기 때문입니다. 칸에 체크했어도 값이 `cloud_allowed`가 아니면 확인으로 기록하지 않습니다. Conflicts 화면에서 고를 수 있는 값은 지금 값과 보낸 값뿐이므로, 보낸 값이 `cloud_allowed`로의 전환일 때만 칸을 그립니다. 버린 안: 제안값으로 칸을 그릴지 예측하기(사용자가 고른 `cloud_allowed`가 400으로 막다른 길이 됨), 400 화면에 칸을 넣은 폼을 다시 그리기(경로가 하나 더 생김). 칸 없이 보내면 Hub가 400으로 거절하고 아무것도 쓰지 않습니다(폼만으로 막지 않음). 기본값을 바꾸는 저장은 모두 표 `course_default_policy_saves`(migration 0018, append-only)에 Mutation id를 키로 한 줄씩 남깁니다. 확인 여부도 함께 남기며, applier에 보내기 **전에** 씁니다. 그래서 같은 폼을 여러 번 보내도 한 줄이고, 폼으로 `cloud_allowed`가 된 기본값에는 늘 확인 기록이 있습니다(표의 CHECK도 이를 요구). 적용 여부는 같은 id의 applier 기록이 말합니다. 저장 뒤에는 303으로 `/items/{id}?saved=<id>`에 가고, 과목 화면이 그 줄과 applier 결과로 무엇이 바뀌었는지 말합니다. Suggestion 수락과 Conflicts 채택도 기본값을 저장했으면 같은 화면으로 갑니다. 기본값을 조였으면 어느 경로든 "기존 자료에는 적용되지 않습니다(D8). Captures에서 막으세요"와 Captures 링크를 보입니다. 새로고침과 다시 보내기는 같은 화면입니다. `cloud_allowed` 과목 화면은 마지막 확인 시각을 보이고, 확인 기록이 없으면(다른 장치가 sync로 정했거나 이 PR 전) 그렇다고 말합니다. Hub 화면의 네 경로는 늘 기록을 남기므로 이 말을 듣지 않습니다. 버린 안: `audit_log`에 기록(한 폼 한 줄을 키로 보장하지 못함), applier 적용 뒤에 기록(그 사이에 멈추면 확인 없는 `cloud_allowed`가 남음), 폼에서만 막기.
  - **(b)의 경계:** Item 편집 폼의 id 규칙(#10, 그린 화면마다 하나)은 바꾸지 않습니다. 같은 화면을 다시 보내면 첫 저장의 화면으로 가되 "이 화면은 이미 저장되었습니다. 아래는 그 저장의 결과이고, 이번에 보낸 값은 적용되지 않았습니다. 다른 값을 저장하려면 편집 화면을 새로 여세요"를 함께 보입니다(첫 저장의 303 화면에는 없음). 버린 안: 모든 Item 편집의 id를 내용으로 만들기(#10을 바꿈). 파일 없는 링크 Capture는 호출마다 과목 기본값을 읽으므로(#63) 조인 기본값이 곧바로 적용됩니다. 경고는 파일에 대한 것입니다. 확인을 거치지 않는 경로는 Android·iPad가 sync로 과목 기본값을 바꾸는 것 하나입니다(범위 밖). 그 기본값은 그대로 적용되고, 과목 화면이 "다른 장치가 정함"으로 말합니다.
- **세션 자료를 노트 입력으로(PR6a, #8 "PR6·PR7 계약" 결정 3·4·5, 2026-12-18):**
  - **(결정 3) 입력:** 세션에 `about`인 role `file`·`text` Attachment도 노트 입력입니다. 노트는 그 current extraction 블록 가운데 text가 있는 것을 읽고(`media_info`·`archive_listing` 제외), 인용은 그 블록의 Locator(`pdf_page` 등) 그대로입니다(D13). 프롬프트에서 블록 앞에 `(file 파일명 p.N)`을 붙이고, 파일명은 사용자의 글이라 `citations.unmarked`를 거치며 라벨에는 앞 200자(`LABEL_NAME_CHARS`)만 들어갑니다(이름에는 길이 상한이 없어 한 이름이 상한을 다 먹지 않도록). 합성 루트가 `Lectures(decoder, files)`로 파일 파이프라인을 넘기고, `identify`와 `files.extractors`의 job type이 끝나면 그 Blob의 세션을 다시 계획합니다. 파일 읽기가 끝나기 전에는 노트를 계획하지 않습니다. 읽기 상태의 주인은 파일 파이프라인 하나(`Files.status`, 곧 `files.source_status`)입니다. `plan_session`은 Hub 화면(다시 만들기, 이 녹음 클라우드 처리 허용)에서도 레지스트리만(PR6b부터 Blob 저장소도) 받고 불리므로, 레지스트리에서 파일 파이프라인의 planner 이름 상수(`extract.framework.PLANNER`, 새 문자열 없음)로 그 상태 함수를 찾아 읽습니다(job type 접두 규약은 없음, 등록 순서에 기대지 않음). 정책이 provider에 보내지 못하게 하는 파일은 지금처럼 `inputs_excluded`로 셉니다. extraction이 없는 파일(렌디션뿐인 DOC·PPT·XLS, 추출기가 없는 형식)은 `inputs_unprocessed`입니다.
  - **(결정 4) 상한:** 프롬프트가 늘어놓는 블록 줄은 `NOTE_PROMPT_CHARS`(120,000자) 안에서 녹음·사진 블록 먼저, 그다음 파일 블록을 세션 순서로 넣습니다. 블록당 4000자 자르기는 그대로입니다. 넘친 블록 수는 새 warning `inputs_truncated {count}`입니다(코드는 열린 집합이라 계약은 바뀌지 않음). 첫 블록조차 상한에 들지 않으면 provider를 부르지 않고 노트 job이 실패합니다. 상한 값은 **측정하지 않은 값**입니다. 모델 context는 route마다 달라 근거가 되지 못하며, 실제 비용·토큰으로 재는 일은 [사내] #138 항목 10입니다. 노트 지시문이 파일 블록을 설명하게 되어 prompt version은 `lecture.note-2`입니다. 버린 안: 자료별 요약 job을 먼저(비용 두 배).
  - **(결정 5) 재생성 중복:** create_item fingerprint에는 근거 앵커가 들어 있어, 입력 하나를 더 인용한 다시 만든 노트가 같은 과제를 새 fingerprint로 내고 열린 Suggestion이 둘이 되었습니다(grilling probe `open_count: 2`). fingerprint는 바꾸지 않고(D28: 키를 바꾸면 결정한 것이 다시 열림), `propose`가 **정체**(kind, course_id, `_title_key` 제목키)와 날짜가 같은 다른 Artifact의 열린 create_item을 같은 제안으로 봅니다. 같은 정체·날짜의 행을 사용자가 수락·기각했으면 새로 내지 않고 결정된 행도 건드리지 않습니다(같은 fingerprint의 규칙과 같음: 근거만 늘어난 다시 만든 노트가 기각한 과제를 다시 열거나 수락한 과제의 Item을 하나 더 만들지 않음). 열린 행이 더 오래된 Artifact의 것이면 superseded로 바꾸고, 같은 Artifact(한 노트가 같은 과제를 두 번 냄)나 같은 시각·더 새로운 Artifact의 것이면 내지 않습니다. 버린 안: fingerprint에서 앵커 빼기, 같은 (subject, artifact_type)의 옛 열린 행을 모두 superseded(새 노트가 빠뜨린 제안을 말없이 숨김).
  - **경계:** 세션에 `about`인 파일 Capture는 강의 Capture라 Captures의 일반형 "클라우드 전송 허용"이 다루지 않고, PR6a 때 세션 화면의 "이 녹음 클라우드 처리 허용"은 녹음·사진만 다뤄, 정책으로 빠진 파일을 Hub 화면에서 풀 길이 없었습니다(PR6b에서 세션 화면이 파일도 다룸). 기기 화면의 `inputs_excluded` 문장은 "녹음·사진"이라 말하고, `inputs_truncated`는 이름으로 보입니다(기기 화면은 이 PR에서 바뀌지 않음).
- **스캔 PDF 쪽 OCR과 세션 파일 허용(PR6b, #8 "PR6·PR7 계약" 결정 6·13과 할 일 6b, 2026-12-18):**
  - **(결정 6) 계획:** 세션 노트 입력인 파일의 current extraction이 text 층 없는 쪽(text 없는 `page` 블록, `no_text_layer`)을 찾았으면 `plan_session`이 `ocr.pdf` job(subject `blob:<pdf>`, params `pages`)을 계획합니다. 정책과 상관없이 계획하고(막히면 BLOCKED로 남음, 결정 10 선례) 세션 밖 파일은 계획하지 않습니다. 계획은 공개 함수 `lectures.ocr_spec` 하나이고 7b도 같은 함수를 씁니다. 쪽 목록은 extraction 본문에서 읽으므로 `plan_session`·`regenerate`가 Blob 저장소를 받습니다(본문은 바뀌지 않는 Blob이라 프로세스마다 한 번 읽음). 한 PDF에서 읽는 쪽은 앞 `OCR_MAX_PAGES`(100)쪽이고, 나머지는 `left_out`으로 세며 job은 partial로 끝납니다. 노트는 OCR job이 끝날 때까지 기다리고(#189에서 정정: 대기·실행 중이거나 승인을 기다리는 동안만 기다립니다. 정책이나 설정 때문에 막힌 OCR은 끝난 것이라 노트는 쪽 없이 파일의 글을 읽고, 허용 뒤 노트가 한 번 더 생깁니다. 아래 "노트는 승인 대기 입력을 기다림"), 그 블록을 파일 extraction 다음에 같은 `(file 파일명 p.N)` 라벨로 읽습니다. OCR job이 Artifact 없이 끝나면 `inputs_unprocessed`로 셉니다.
  - **(결정 6) 렌더와 전송:** 쪽은 추출 child(`run_child`, 새 op `pages`, 진입점 `extract.page_images:render`)가 그립니다. pypdfium2로 회색조 150dpi, 긴 변 2000px 이하로 그리고 stdlib zlib로 PNG를 만듭니다(새 의존성 없음, 렌더 코드는 `pdf.py`의 `Pdf.gray` 한 곳). Hub 프로세스는 PDF를 열지 않습니다. child가 그리지 못하는 쪽(없는 쪽, 넓이 0, PDFium 오류)은 corrupt입니다. 아직 읽지 않은 쪽 전부를 `judge`로 한 번에 확인·예산 판정하고, 쪽마다 gateway `SEE`로 보냅니다(capability 재사용, migration 없음, 정책 min·audit 그대로). 읽은 쪽은 job의 work 디렉터리(`read/<쪽>.json`, route와 함께)에 남겨 retry나 승인 뒤에 다시 보내지 않습니다. 승인 금액은 gateway 규칙대로 job 누적에 남은 쪽의 추정을 더한 값입니다.
  - **(결정 6) 결과와 색인:** 결과는 `ocr` Artifact입니다(본문 `artifact/body`, 읽은 쪽마다 `page` 블록과 `pdf_page` ref, `input_hashes`=[pdf]). 검색 색인은 source(Blob) 하나에 현재 Artifact 하나만 담았습니다(색인 타입 가운데 앞선 것). 그래서 extraction이 있는 PDF의 ocr 블록은 색인에 들어갈 수 없었고, 이제 source가 색인 타입의 현재 Artifact를 모두 담습니다(`source_artifacts`). 블록 문서와 hit는 Artifact 타입을 가지고, 질문은 그 타입의 현재 Artifact에서 블록을 읽습니다(색인은 캐시). 색인 스키마가 3이 되어 색인을 다시 만듭니다. 근거 열기는 `pdf_page` 자리에 그 쪽의 ocr 블록을 인용합니다(`evidence.EXACT`).
  - **(결정 13) 계약:** `artifact.json`의 `input_hashes` minItems 조건에 `ocr`을 더했습니다. 이 조건은 Python 검증기만 봅니다. 새 schema_id·vector 디렉터리는 없습니다.
  - **세션 파일 허용(할 일 6b에 더한 것, PR6a 리뷰 #11):** 세션 화면의 허용 폼이 세션 파일(role `file`·`text`)도 다룹니다. 정책 때문에 노트의 provider나 쪽 OCR의 provider에 가지 못하는 파일이 그 Capture의 폼에 나옵니다. 파일의 글은 OCR 없이도 노트로 가므로, OCR의 route나 adapter가 없어도 노트의 provider가 그 정책을 받지 않으면 폼이 나옵니다(OCR job은 **Providers** 안내로 보임, PR6b 리뷰 #3). 허용하면 그 파일의 막힌 job(OCR 포함)을 다시 돌리고 세션 노트를 지금의 자료로 계획합니다. 확인은 녹음·사진과 같은 폼입니다(D8).
  - **버튼 라벨(PR6b 리뷰 #7):** 허용 버튼은 PDF만 있는 Capture에도 나오므로 계약 라벨 "이 녹음 클라우드 처리 허용"(결정 27) 대신 무엇을 허용하는지 가리지 않는 "클라우드 처리 허용"을 씁니다. 폼 문장이 어느 녹음·사진·파일인지 셉니다.
  - **다시 계획하는 곳은 하나(PR6b 리뷰 #1):** end hook, 다시 만들기, 허용 모두 `queue_plan`으로 세션을 계획해, 입력에 아직 없는 job(6b 전에 들어온 스캔 PDF의 OCR 등)을 같이 넣습니다. 다시 만들기는 입력의 job이 실제로 대기·실행 중이거나 승인을 기다릴 때만(방금 넣은 OCR 포함, 승인 대기는 #189) "still being read"라 답하고(승인 대기 입력이 있으면 그 수와 Approvals 화면도 말함), 노트에 줄 것이 없으면 그렇게 말합니다.
  - **쪽 그림 검사(PR6b 리뷰 #2):** Hub는 child가 그린 `pages/<n>.png`를 읽기 전에 렌디션 경로처럼 검사합니다. 링크가 아닌 정규 파일이고 그 job의 `drawing/pages` 안에 있으며 `OCR_PAGE_MAX_BYTES` 이하이고 PNG 서명으로 시작해야 합니다. 아니면 아무것도 보내지 않고 job이 실패합니다(크기 초과는 `unsafe_input`).
  - **옛 색인 파일(PR6b 리뷰 #4):** SCHEMA 2 파일은 follower의 첫 batch가 다시 짓기 전까지 빈 색인으로 읽습니다(검색은 0건). purge의 `forget`은 그 파일을 지웁니다. 다음 batch가 어차피 지우고 다시 짓습니다.
  - **측정하지 않은 값:** `OCR_MAX_PAGES` 100, `OCR_MAX_OUTPUT_TOKENS` 4096, 150dpi·2000px, `OCR_PAGE_MAX_BYTES` 8MiB, 그리는 child의 limits(추출기 기본값 120초·1GiB). 실측은 [사내] #138 항목 9입니다.
- **가져온 그림과 그림 시각(PR6c, #8 "PR6·PR7 계약" 결정 7·8·13과 할 일 6c, 2026-12-18):**
  - **(결정 7) SEE 입력:** 세션에 `about`인 role `file` 가운데 identify가 `image/jpeg`·`image/png`로 읽은 것은 사진과 같은 `see.photo` job으로 봅니다. spec이 사진의 것과 같고 계획은 그 Blob의 최근 SEE job을 먼저 찾으므로, 같은 바이트는 사진이든 파일이든 한 번만 봅니다(D2). 그 설명은 노트에 자료로 들어갑니다(`(file 파일명)` 라벨, 녹음·사진 다음). role `text`, HEIC·WEBP, 이름만 그림인 파일은 보지 않습니다. 판별은 파일 파이프라인의 상태(`Files.status`)가 읽은 바이트 형식입니다.
  - **(결정 7) 메타데이터:** JPEG는 디코더가 읽는 APPn인 JFIF(APP0)와 Adobe 색변환(APP14)만 남기고, APP1(EXIF·XMP)뿐 아니라 APP2(ICC 색 프로필)·APP13(IPTC: 도시·작성자)·그 밖의 APPn과 주석(COM)을 모두 지웁니다(`jpeg.without_metadata`, PR6c 리뷰 5). SEE job은 Blob마다 하나라 사진도 같습니다. 색 충실도는 계약이 요구하지 않으므로 ICC도 지우고, provider는 sRGB로 봅니다. PNG도 JPEG도 청크·구간을 걷는 검사는 이벤트 루프 밖 스레드에서 돕니다(리뷰 3). PNG는 `png_meta.without_metadata`가 IHDR·PLTE·tRNS·IDAT·IEND만 남깁니다. 보내기 전에 온전한 PNG인지 봅니다: 청크 길이와 CRC, IHDR가 처음 한 번이고 크기·깊이·색 형식이 PNG의 것, 팔레트의 자리와 개수, IDAT가 이어짐, 빈 IEND, 모르는 critical 청크 없음, 픽셀이 정확히 그림의 줄 길이로 풀림(interlace 포함), 청크가 `MAX_CHUNKS` 개 이하(리뷰 3). 아니면 `corrupt`입니다. 순수 Python(zlib)이고 새 의존성이 없습니다. PNG 사진(role `photo`)도 이제 봅니다(전에는 `unsupported`).
  - **(결정 8) 시각:** `image_time(attachment, bytes, timeline)`이 `(instant, exact|low)`를 냅니다. 순서는 같은 Capture 녹음 위 셔터(`captured_mono_ns`, `wall_at`), `captured_at`(적힌 정밀도), APP1 `DateTimeOriginal`+`OffsetTimeOriginal`(없거나 깨지면 Asia/Seoul, D11, `low`)입니다. 노트를 쓸 때마다 계산하고 저장하지 않습니다. 셔터가 있는 사진은 자기 녹음 위에 그 녹음의 단조 시계로 `position_at`이 놓습니다(전처럼). 벽시계로 바꿨다 되돌리지 않으므로 녹음 중 벽시계가 뒤로 바뀌어도 자리가 움직이지 않습니다(PR6c 리뷰 2). 그 밖의 시각(`captured_at`, EXIF)은 그 순간이 드는 세션 녹음마다 `position_at_wall`로 capture 앵커 점을 둡니다. 구간 밖이면 점이 없습니다. 녹음 없이 찍은 사진도 `captured_at`이 녹음 구간 안이면 이제 자리가 붙습니다. instant가 될 수 없는 시각(오프셋으로 1년 앞이나 9999년 뒤로 넘어가는 EXIF·`captured_at`, wall_ms가 9999년을 넘는 앵커로 읽은 셔터)은 시각이 없는 것입니다(`clock.in_utc`·`clock.from_unix_ms`). 그림은 여전히 보이고 자리만 없습니다. 셔터가 있는 사진의 시각은 셔터의 것뿐이라 다른 시각으로 넘어가지 않습니다(PR6c 리뷰 1).
  - **EXIF 읽기(boundary):** `exif.original_time`이 TIFF IFD를 직접 읽습니다. 모든 오프셋·길이를 TIFF 안에서 확인하고, IFD는 한 번만 읽으며(방문 집합, 고리는 끝남), IFD는 `MAX_IFDS` 8개, 항목은 IFD마다 `MAX_ENTRIES` 512개까지입니다. 형식·개수·숫자·달력이 맞지 않는 값은 없는 값입니다. EXIF는 들어온 바이트를 Hub가 순수 Python으로 읽는 곳 하나(`jpeg.exif_of` → `exif.original_time`)에서만 읽습니다(PDF 렌더 같은 child는 쓰지 않음, `jpeg.without_metadata`와 같은 자리).
  - **(결정 13) 계약:** `position_at_wall`·`wall_at`은 `campuslife_contracts.timeline`의 Python 참조뿐이고 vector가 없습니다(`segment_at` 선례). 새 schema_id·migration 없음.
  - **"시각이 부정확":** 세션 화면이 `low`인 시각(EXIF, 또는 기기가 `low`로 적은 `captured_at`)으로 녹음 위에 자리가 붙은 그림의 파일을 한 줄로 보입니다. 자리가 없는 그림은 나열하지 않습니다(PR6c 리뷰 6). 기기 화면은 모릅니다(결정 8의 단점).
  - **측정하지 않은 값:** `MAX_ENTRIES` 512, `MAX_IFDS` 8, `png_meta.MAX_RAW_BYTES` 512MiB, `png_meta.MAX_CHUNKS` 65536, EXIF를 찾으려 읽는 앞부분 `IMAGE_HEAD_BYTES` 1MiB. 실측은 [사내] #138입니다.
- **가져온 오디오의 STT(PR6d, #8 "PR6·PR7 계약" 결정 2·13과 할 일 6d, 2026-12-18):**
  - **대상:** 세션에 `about`인 role `file` 가운데 identify가 오디오(`audio/wav`·`audio/mpeg`·`audio/aac`·`audio/mp4`)로 읽은 것입니다. role `text`, 동영상(`video/mp4`·`video/quicktime`, 그 소리까지), 이름만 오디오인 파일은 듣지 않습니다. 동영상 프레임과 소리는 주인이 없습니다(D33).
  - **같은 job:** 녹음 세그먼트의 `transcribe.segment`를 그대로 씁니다(새 job type 없음). spec이 세그먼트의 것과 같아 같은 Blob이면 세그먼트든 가져온 파일이든 한 번 듣고(D2), 정책은 그 Blob의 Attachment 가운데 가장 엄격한 것입니다. 디코드·분할은 같은 ffmpeg 경로이고 Hub가 오디오를 직접 파싱하지 않습니다. 디코드 실패는 `corrupt`, 0초 파일은 보내지 않고 빈 전사, 무음 조각은 보내고 답이 비면 블록이 없습니다. 같은 Blob이 세션 녹음의 세그먼트이자 같은 세션에 가져온 파일이면 Capture 순서와 상관없이 세그먼트로 읽습니다(녹음 위 자리, 라벨 없음, 녹음 인용; Fix 1).
  - **긴 파일(Fix 1):** 미디어 추출기가 읽은 길이(`media_info`의 `duration_ms`)가 있는 Blob, 곧 가져온 오디오는 디코드하기 전에 그 길이로 파일 전체(남은 부분)를 한 번 판정하고, 한 번의 디코드가 `ffmpeg_tool.LONGEST_DECODED_S`(1시간)를 넘지 않도록 `-ss`·`-t`로 고른 시간 창마다 따로 디코드합니다. 마지막 창은 파일 끝까지라 추출기가 길이를 짧게 읽어도(MP3는 앞 프레임으로 추정) 잃지 않습니다. 디코드 한 번의 상한과 메모리 상한은 그대로입니다. `LONGEST_HEARD_S`(6시간)보다 긴 파일은 디코드도 전송도 하지 않고 `unsafe_input`으로 끝나며(`corrupt` 아님), 노트는 그 입력을 처리 못 한 입력으로 셉니다. 길이를 모르는 Blob(녹음 세그먼트, 길이를 적지 않은 파일)은 예전처럼 통째로 한 번 디코드합니다.
  - **예산:** 보내기 전에 파일 전체(남은 조각)를 한 번 판정합니다(조각마다 초를 올림). 길이를 아는 파일은 디코드 전에 그 길이와, 30초 이상인 조각이 첫 조각 뒤로 하나 늘 때마다 1초(올림 몫)를 더해 판정하고, 창마다 디코드한 뒤 조각으로 한 번 더 판정합니다. 승인 금액은 그 job이 쓴 것과 이번 추정의 합입니다(6b 규칙). provider 오류로 실패한 호출도 쓴 것으로 세므로 그 뒤에는 남은 부분을 다시 승인받습니다. 승인 뒤 다시 돌면 다 들은 창은 디코드하지도 보내지도 않고, 창 안에서 앞서 들은 조각은 보내지 않으며, 끝나면 end hook이 `queue_plan`으로 노트를 계획합니다. 세션 화면의 허용 폼은 파일이 가진 job(쪽 OCR·SEE·STT)의 capability로 막힘을 봅니다.
  - **노트 입력과 인용:** 전사 블록은 녹음 뒤, 자료 순서대로 `(audio file 파일명)` 라벨로 들어갑니다(녹음 전사에는 라벨이 없음). 라벨은 블록의 ref 모양이 아니라 그 입력이 전사인지로 정하므로 자막 파일의 cue(파일 안 `media_time`)는 `(file 파일명)` 그대로입니다(Fix 1). AAC(`audio/aac`)도 근거에서 재생됩니다(`media.TIMED`). 노트 지시문은 바꾸지 않았습니다(`lecture.note-2` 그대로). 가져온 오디오는 세션 녹음이 아니라 녹음 timeline 위 자리가 없고, Locator는 그 Blob의 `media_time`(blob 앵커)입니다. 인용은 다른 블록과 같이 프롬프트에 든 별칭만 Locator가 되고 나머지는 `citations_refused`로 셉니다(D13).
  - **측정하지 않은 값:** `LONGEST_HEARD_S` 6시간(긴 강의 하루를 덮는 값). 긴 강의 파일 하나의 실제 STT 비용과 시간, 이 상한이 맞는지는 [사내] #138 할 일 13입니다.
- **개정판 감지(PR7a, #8 "PR6·PR7 계약" 결정 9·13과 할 일 7a, 2026-12-18):**
  - **쌍:** 강의 세션에 about인 role `file`·`text` 가운데, 같은 과목의 세션들에 있는 두 파일입니다. 둘 다 읽기가 끝나 current extraction이 있고, identify가 읽은 family(`extract.formats`)가 같으며(PDF와 그것을 내보낸 텍스트는 아님), 파일명 줄기(확장자를 빼고 NFC·casefold, 글자·숫자만)가 비슷하고(`difflib` 비율 `STEM_SIMILARITY` 이상), Blob이 다를 때입니다. 처음 공유한 때가 나중인 Blob이 새것입니다. Blob마다 과목 파일 가운데 가장 이른 Capture의 `created_at`으로 셈하므로, 같은 파일을 나중에 다시 공유해도 새것이 되지 않고 파일 순서와 계획한 세션도 방향을 바꾸지 않습니다(Fix 2 규칙 N).
  - **방향을 모를 때(Fix 1 규칙 G):** 두 Blob의 처음 공유한 때가 같으면(한 Capture의 두 파일 등) 어느 쪽이 새것인지 모릅니다. 견주기는 하지만 `supersedes`는 내지 않고, comparison block의 payload `newer_known: false`와 글로 그렇다고 적습니다. Capture·Attachment id로 방향을 정하지 않습니다. 이때 subject·입력 순서는 Blob sha 순서일 뿐입니다.
  - **계획:** `plan_session`이 세션의 파일마다 과목의 다른 파일과 견줄 `compare.revision` job을 계획합니다(`queue_plan`·end hook 그대로, 새 길 없음). subject는 `blob:<새것>`, 입력은 (새, 옛), params는 두 Blob 각각의 current extraction id(`extractions`, 방향을 모르면 `undirected: true`도)입니다. 그래서 누가 계획해도 같은 쌍·같은 읽기는 같은 job_key이고, 한쪽을 다시 추출하면 새 job_key로 다시 견줍니다(Fix 1 규칙 H). job은 params가 이름 댄 extraction을 읽습니다. 노트는 이 job을 기다리지 않습니다. provider를 부르지 않습니다.
  - **판정:** 두 extraction의 글(`media_info`·`archive_listing` 제외, `SHINGLE_TEXT_CHARS` 20만 자까지)을 NFC·casefold한 낱말 `SHINGLE_WORDS`(3)개짜리 shingle로 나눠, 겹친 것이 합집합의 `SHINGLE_OVERLAP`(0.5) 이상이면 개정판입니다.
  - **결과:** Artifact `comparison`(본문 `artifact/body`, block 하나: payload `revision`·`newer_known`·`shingles_newer`·`shingles_older`·`shingles_shared`, refs 두 파일의 `document`), subject `blob:<새것>`, `input_hashes` [새, 옛]. 개정판이고 방향을 알면 그 Artifact에서 `add_relation` Suggestion `blob:<새것>|supersedes|blob:<옛것>`(D28의 blob↔blob)을 냅니다. 근거는 두 파일의 `document`입니다. 기각한 것은 fingerprint(relation id)로 다시 열리지 않습니다. 다시 추출해 다시 견준 결과가 개정판이 아니거나 방향을 모르면, 옛 comparison이 낸 그 쌍의 **열린** `supersedes` Suggestion을 Hub가 superseded로 거둡니다(`suggestions.withdraw`, 사용자 결정이 아님, 대신할 행 없음). 수락·기각된 것은 그대로입니다(Fix 2 규칙 O). v1·v2·v3이면 쌍 셋입니다.
  - **계약(결정 13):** `artifact.json`의 examples와 `input_hashes` minItems enum에 `comparison`을 더했고 valid·invalid fixture를 하나씩 더했습니다. 새 schema_id는 없습니다.
  - **측정하지 않은 값:** `STEM_SIMILARITY` 0.6, `SHINGLE_WORDS` 3, `SHINGLE_OVERLAP` 0.5, `SHINGLE_TEXT_CHARS` 200,000. 오탐·미탐 실측은 [사내] #138 할 일 12입니다.
- **상충 짝(PR7a, 결정 10; Fix 1 규칙 A–F와 Fix 2 규칙 I–M, 오케스트레이터 결정 2026-12-18):** 한 정체(결정 5의 kind·course_id·제목 키)의 `create_item` 행들이 새 제안을 무엇으로 만들지는 한 곳(`suggestions._next`)이, 짝은 `_pair`가 정합니다. 날짜는 `due_at`, 없으면 `starts_at`입니다.
  - **그룹:** 짝이 되는 kind는 assignment·exam·event·opportunity뿐입니다(`PAIRED_KINDS`). 같은 날짜는 결정 5대로 한 제안이고, 지시 상충(날짜가 아닌 차이)은 짝으로 만들지 않습니다.
  - **날짜 없는 제안(규칙 A):** "다른 날짜"는 양쪽에 날짜가 있어야 합니다. 날짜 없는 `create_item`은 짝이 되지도 `patch_item`이 되지도 않습니다. 같은 정체를 수락한 행이 있거나 날짜 있는 행이 열려 있으면 아무것도 열지 않고(`None`), 아니면 결정 5대로입니다(날짜 없는 옛 열린 행은 새것이 supersede).
  - **날짜 있는 제안은 날짜 없는 열린 행을 대체(규칙 I):** 날짜가 같은 항목을 더 말해 주므로, 날짜 있는 제안은 같은 날짜의 열린 행과 함께 같은 정체의 열린 날짜 없는 행도 supersede합니다(create_item이든 patch_item이든). 그래서 도착 순서와 관계없이 행동할 제안은 하나입니다.
  - **다시 쓰기(규칙 C·E·F·K·L·M):** 같은 정체의 `create_item`을 `propose`할 때마다(아무것도 열지 않을 때도, fingerprint가 이미 결정됐을 때도) 그룹의 열린, 날짜 있는 행마다 `conflicts_with`를 날짜가 **다른** 그룹 행 가운데 열렸거나 **수락된** 것의 id(행 순서)로 다시 씁니다. 수락된 짝은 남아 기기가 "짝 수락됨"을 보여 줍니다. 기각·superseded된 행은 빠지고, 같은 날짜의 쌍둥이(PR6a 전 Hub가 남긴 것)는 짝이 아닙니다. 그룹 밖 id(producer가 준 것, 규칙 D가 옮긴 patch id)는 Hub에 그 행이 있고 열렸거나 수락된 동안만 남깁니다(purge·기각·superseded되면 빠짐). 수락된 Item마다 그 Item의 열린 `patch_item`도 옮기는 시각(set의 일정 열 `to`)이 다른 patch끼리 같은 규칙으로 서로를 가리킵니다. 데이터는 CAS(D18)가 지키고, 짝은 사용자에게 알립니다. 짝이 없으면 `conflicts_with`를 지웁니다. 값이 바뀔 때만 써서 행 rev와 changes 피드는 그때만 움직입니다. 수락·기각 경로는 짝을 고치지도 자동 기각하지도 않습니다.
  - **supersede:** 새 제안이 옛 열린 행을 superseded로 바꾸면, 그 id를 가리키던 모든 `conflicts_with`(결정된 행 포함)가 새 id를 가리키고, 자기 id는 빠집니다.
  - **없는 id:** producer가 준 `conflicts_with`의 id가 Hub에 없는 Suggestion이면 `InvalidSuggestion`입니다.
  - **수락된 Item(규칙 B·D·J):** pair kind의 날짜 있는 제안이고 같은 정체를 수락해 만든 Item이 있으면(가장 나중에 제안된 수락 행의 Item), 행의 이력이 아니라 **Item의 지금 시각**과 견줍니다. 같으면 아무것도 내지 않고, 다르면 짝 대신 그 Item의 `patch_item`을 제안합니다. 다만 이 정체·이 날짜의 **기각된** 행(`create_item`, 또는 그 Item을 이 날짜로 옮기는 `patch_item`)이 있으면 사용자가 그 날짜를 거절한 것이므로 아무것도 내지 않습니다. 그 날짜의 수락된 `create_item`·`patch_item`은 이력일 뿐 거절이 아닙니다(그 patch의 fingerprint가 수락됐어도 다시 냅니다). 그래서 "D1 수락 → D2로 patch 수락 → 가장 새 노트가 D1"은 D2→D1 patch를 엽니다. 수락 때 편집으로 날짜를 바꾼 경우도 그 행은 수락된 행이라, 원래 날짜가 다시 오면 patch가 열립니다. patch는 제안의 일정 모양 전체를 옮깁니다: `all_day`·`starts_at`·`due_at`·`ends_at`(`user_data.BOUND_KEYS`) 가운데 Item과 다른 열마다 `from`=Item의 지금 값(D18), `to`=제안의 값이고, 제안에 없는 열은 `to: null`로 지웁니다(`all_day` false는 없음과 같음). 그래서 끝 시각이 있는 행사를 옮기거나 종일↔시각 모양이 바뀌어도 applier가 받아들입니다. Item이 이미 그 모양이면 아무것도 내지 않습니다. patch가 열리면 같은 정체·같은 날짜의 열린 `create_item`은 그 patch로 superseded되어(짝 참조도 patch id로 옮김) 그 날짜에 행동할 제안은 하나입니다.
  - **wire:** Suggestion과 `conflicts_with`의 모양은 바뀌지 않았습니다(uuid 배열, 자기 id 아님).
- **Inbox 제안 producer(PR7b, #8 "PR6·PR7 계약" 결정 11·12·13과 할 일 7b, 2026-12-18):**
  - **대상과 계획:** 미분류 Capture(§4 DOMAIN-MODEL의 정의 그대로, `inbox.unclassified`)의 Blob 가운데 파일 파이프라인이 읽는 것, 곧 role `file`·`text`·`web_snapshot` Attachment의 Blob과 링크 Capture의 current 스냅샷 content Blob을 Blob마다 `classify.inbox` job(subject `blob:<sha>`, 입력 [sha])이 읽습니다. 정책과 관계없이 계획하므로(결정 10 선례) 정책에 막히면 `blocked`(`policy_blocked`)로 남고, 파일은 subject가 `blob:`이라 Captures의 일반형 허용(`capture_policy.loosen`의 `held_back`)이 그대로 다시 돌립니다. 결정 11의 "loosen이 링크도 다시 돌린다"는 성립하지 않습니다(아래 링크 허용). 계획하는 때는 그 Blob의 읽기가 끝난 때입니다: ingest(이미 읽은 바이트를 가져온 Capture), 그리고 그 Blob의 identify·추출기·`ocr.pdf`가 끝날 때의 end hook. 강의 세션에 about인 Capture는 분류된 Capture라 계획하지 않습니다(노트가 읽습니다).
  - **입력(결정 11):** 그 Blob의 current extraction의 글 블록(`media_info`·`archive_listing` 제외)과, 텍스트 층 없는 쪽이 있으면 먼저 계획한 `ocr.pdf`(결정 6의 `ocr_spec` 그대로)가 끝난 뒤의 `ocr` 블록입니다. `ocr.pdf`가 막혀(`blocked`) 있으면 막은 이유와 상관없이 끝난 것이 아니므로 분류도 계획하지 않습니다(노트보다 엄격함, #189 결정 5: 아래 "노트는 승인 대기 입력을 기다림"). *(#233: 못 읽은 쪽만 다시 읽는 `ocr.pdf`는 막혀 있어도 분류를 붙잡지 않음)* 사용자가 건너뛴(cancelled) `ocr.pdf`는 끝난 것입니다. 허용이 그것을 다시 돌려 끝나면 그 end hook이 분류를 한 번 계획합니다(PR7b 리뷰: 막힌 동안 쪽 없이 계획한 분류가 허용 뒤 한 번 더 나갔습니다). 성공했거나 다시 돌지 않을 실패면 쪽 없이 계획합니다. 읽을 글이 없는 Blob(그림, 오디오, 추출기가 없는 형식, 추출 실패)은 계획하지 않습니다. params가 읽는 extraction·ocr의 Artifact id를 가지므로(글이 없는 `ocr`는 넣지 않음, #263), 다시 읽으면 새 job이고 읽은 것은 모델을 바꿔도 다시 보내지 않습니다(`lectures._unread`). 재처리는 다시 읽은 뒤 한 번 보냅니다. 이미지·음성 메모 입력은 범위 밖입니다.
  - **실행 때 다시 봄(PR7b 리뷰):** 막힌 job은 기다리는 동안 처지가 바뀔 수 있고, 세션 화면의 허용(`lectures.allow_cloud`)은 그 Blob의 막힌 job을 종류와 관계없이 모두 다시 돌립니다. 그래서 handler가 provider를 부르기 전에 (1) 그 Blob을 가진 Capture 가운데 아직 미분류인 것이 있는지, (2) params의 extraction·ocr가 그 Blob의 지금 extraction·`ocr` Artifact인지 봅니다 *(#233: `ocr`는 글을 더한 마지막 읽기, `lectures.text_reading`. #263: 글이 없는 `ocr`는 있든 없든 같음)*. 아니면 아무것도 보내지 않고 `failed`(outcome 없음, error에 까닭)로 끝납니다. 그 사이 강의나 과목에 넣은 파일, 재처리로 옛것이 된 읽기가 이 경우입니다. `failed`는 끝 상태라 `held_back`·세션 허용이 다시 돌리지 않습니다(둘 다 `policy_blocked`만 고름). 사용자가 Jobs에서 Retry해도 같은 검사로 다시 끝납니다. 새 OutcomeCode를 두지 않은 까닭은 노트 job이 세션을 잃었을 때와 같은 끝이기 때문입니다(`lectures.note`의 `Failed(session)`). 이미 Artifact를 기록한 job이 재시작으로 다시 돌면 이 검사보다 먼저 성공으로 끝납니다.
  - **호출:** 블록마다 `[B:n]` 별칭과 `citations.unmarked`를 거친 글(블록마다 4,000자)을 `CLASSIFY_PROMPT_CHARS`까지 보냅니다. 파일명과 URL은 넣지 않습니다. gateway `generate`의 입력은 읽은 Artifact(`artifact:`)라 정책은 원본 Attachment로, 링크면 스냅샷의 subject Capture(과목 기본값, 없으면 `local_only`)로 추적됩니다(D8, D30 경계).
  - **제안(결정 11):** 모델이 고르는 kind는 event·announcement·opportunity·deadline입니다. deadline은 미분류 Capture에 과목이 없으므로 `task`(`fields.progress: inbox`)로 제안합니다(#8 본문의 "과목을 모를 때" 질문을 닫음). 날짜는 event가 `starts_at`, 나머지가 `due_at`이고, 시각이 없으면 Asia/Seoul의 local_date(all_day)입니다. organization은 제안하지 않습니다. 모두 `suggestions.propose`로만 내므로 정체 키·결정된 행·기각한 fingerprint·짝(규칙 A–O)이 노트의 제안과 똑같이 걸리고, producer는 그룹 규칙을 따로 갖지 않습니다. AI 출력은 Item을 만들지 않습니다(D9, D10).
  - **결과:** Artifact `classification`(본문 `artifact/body`, 블록 없음, warning `citations_refused`·`inputs_truncated`의 count), subject `blob:<sha>`, `input_hashes` [sha]. 그 id가 Suggestion의 `source_artifact_id`입니다.
  - **인용(결정 12):** 인용한 블록의 refs를 그대로 근거로 씁니다. 스냅샷 extraction의 ref는 바이트만으로 만든 `doc_path`(blob 앵커 = 스냅샷 content Blob)이고, 기기 발췌가 이미 이것으로 동작하므로 `web_snapshot` Locator는 만들지 않습니다(D30 경계의 약속을 닫음). 모르는 별칭은 버리고 세며, 근거가 하나도 남지 않은 제안은 근거 없이 냅니다(D13).
  - **링크 분류:** 수락이 근거를 Relation으로 옮길 때(`suggestions._copy_evidence`), 앵커가 링크 스냅샷의 content Blob이면 그 링크 Capture로 가는 `item —evidence→ capture:<id>`(Locator 없음)도 씁니다. 스냅샷 Blob은 링크 Capture의 앵커가 아니어서(Attachment가 없음) 그것만으로는 수락한 뒤에도 링크가 Inbox에 남았습니다. Hub 쪽 동작이고 수락의 write와 vector는 그대로입니다.
  - **D8 기본값은 그대로:** 강의 밖 Capture는 기본값 `local_only`라 Hub 밖 provider 하나뿐인 지금은 분류 job이 `blocked`로 남고 `blocked_reasons`에 잡힙니다. 파일은 Captures에서 허용하면 돕니다.
  - **링크 허용은 #187(PR7b 리뷰):** PR7b 때는 링크 Capture에 Attachment가 없어 Captures의 허용 폼이 그려지지 않았고, 미분류 링크는 늘 `local_only`라 분류가 막힌 채였습니다(결정 11의 "loosen이 링크도 다시 돌린다"는 계약 결함). *(D38로 대체됨: 링크 Capture는 자기 `cloud_policy`를 가지고, Captures의 같은 허용·막기 폼이 그것을 바꿉니다. 허용하면 막힌 `ocr.pdf`·`classify.inbox`가 다시 돕니다. url과 파일을 함께 가진 Capture는 파일을 허용하면 스냅샷 분류도 다시 돕니다.)*
  - **계약(결정 13):** `artifact.json`의 examples와 `input_hashes` minItems enum에 `classification`을 더하고 valid·invalid fixture를 하나씩 더했습니다. 새 schema_id·vector는 없습니다.
  - **측정하지 않은 값:** `CLASSIFY_PROMPT_CHARS` 60,000, `CLASSIFY_MAX_OUTPUT_TOKENS` 2,048. 실제 공지로 보는 오탐·미탐과 분류 job 가운데 `policy_blocked`의 비율은 [사내] #138 항목 12입니다.
- **승인 건너뛰기(#189 결정 3, 2026-12-18):** 승인을 기다리는 전송을 사용자가 승인하지 않고 끝낼 길입니다. 전에는 승인 대기 job을 거절할 길이 없어, 승인하지 않는 사용자는 그 job이 막힌 채로 두어야 했습니다(#189 PR2가 노트를 승인 대기 입력 뒤로 미루면 그 세션 노트를 영영 받지 못함).
  - **전이:** `jobs.TRANSITIONS`(E12)에 blocked → cancelled를 더하되 `jobs.GUARDED`가 승인 대기(`jobs.AWAITING_APPROVAL` = `confirmation_required`·`budget_blocked`, released 아님)에서만 엽니다. 승인 대기 outcome의 집합은 `jobs.AWAITING_APPROVAL` 하나이고, 전이의 SQL(`GUARDED`)과 Python 술어 `jobs.awaiting_approval`, Approvals 목록·수(`jobs.blocked_for`·`count_blocked_for`)가 모두 그것을 읽습니다. 화면의 `KIND_OF`는 각 outcome이 받을 승인의 종류만 정하고, 그 키가 `AWAITING_APPROVAL`과 같다는 것을 시험이 지킵니다(#189 PR2, PR1 리뷰). 노트 계획·다시 만들기·세션 화면은 술어만 씁니다. `policy_blocked`·`not_set_up`·`needs_conversion` 등 그 밖의 막힘은 건너뛸 수 없습니다. 그것은 허용이나 설정으로 풉니다. `jobs.cancel`(Jobs 화면의 Cancel, purge)은 지금처럼 끝나지 않은 job(pending·retry_wait·running)만 끝냅니다.
  - **건너뛰기:** `jobs.skip`이 job을 cancelled로 옮기고 error를 "the user skipped this send instead of approving it"(`jobs.SKIPPED`)로, Estimate를 비웁니다. provider에는 아무것도 보내지 않습니다. 처리 상태의 주인은 Hub의 `ProcessingJob`이므로(D1) Mutation이 아닙니다. `JobRunner.skip`이 같은 트랜잭션에서 그 job type의 end hook을 돌립니다. 건너뛴 입력은 끝난 것이므로 그것을 기다리던 세션 노트(입력의 Artifact가 없어 `inputs_unprocessed`로 셈)와 분류(쪽 OCR 없이 글 층만)가 곧 계획됩니다. hook을 돌리지 않으면 분류는 막힌 OCR을 기다리던 대로 영영 계획되지 않습니다.
  - **화면:** Approvals의 각 항목에 승인 단추 옆 "Skip" 폼(POST `/approvals/{job_id}/skip`, admin 포트, 기존 폼 규칙과 같은 Origin 검사)이 있습니다. 폼은 기다리는 승인의 종류(`approval`)를 싣고, 한 쓰기 안에서 job이 아직 그 종류의 승인을 기다릴 때만 건너뜁니다. 그 사이 승인되어 돌거나 끝났거나 이미 건너뛰었거나 purge되었으면 아무것도 바꾸지 않고 409와 지금 기다리는 것을 보입니다. 건너뛰면 runner를 깨웁니다.
  - **다시 보내는 길은 기존 것:** cancelled job은 `retry`할 수 없습니다(E12 그대로). 건너뛴 녹음·사진·파일은 Captures 화면의 재처리가 새 nonce로 job을 다시 계획하고, 그 job이 다시 승인을 묻습니다. *(#233: 못 읽은 쪽만 다시 읽는 job은 그 단추로 다시 청함)* 건너뛴 노트는 세션 화면의 다시 만들기(결정 24)입니다. 새 길은 만들지 않았습니다.
  - **버린 안:** 출구를 후속 이슈로 미룸(#189 PR2가 먼저 들어가면 출구 없는 기간이 생김), Jobs 화면 Cancel을 막힌 job에도 열기(정책 막힘까지 끝낼 수 있고 end hook이 돌지 않음).
- **노트는 승인 대기 입력을 기다림(#189 결정 1·2·4·5·6, 2026-12-18):**
  - **결함(재현, 합성 PDF·녹음·fake provider):** `plan_session`은 입력 job이 `SETTLED`(BLOCKED 포함)이면 끝난 것으로 셌습니다. `confirm_each_send`를 켜고 모두 `cloud_allowed`인 세션(글 층 쪽 2 + 글 층 없는 쪽 2의 PDF와 녹음)에서, 입력을 하나씩 승인할 때마다 노트 job이 새로 생겨 노트 job 3개(입력 1·2·3개)와 노트 승인·유료 호출 3번이 났습니다. #8 PR7b에서 major로 다룬 중복 전송과 같은 결함입니다.
  - **결정 1:** 승인 대기(`jobs.awaiting_approval`: blocked이고 outcome이 `confirmation_required`·`budget_blocked`이며 released가 아님)는 끝난 것이 아닙니다. 모든 입력 job(녹음·사진·SEE·STT·쪽 OCR)에 같은 술어를 쓰고, `plan_session`의 두 자리와 다시 만들기의 `_being_read`가 그것으로 "아직 읽는 중"을 판정합니다. 승인하거나(job이 돌아 끝남) 건너뛰면(위 "승인 건너뛰기", end hook이 다시 계획) 노트가 한 번 계획됩니다. 버린 안: 규칙을 두고 문서만 고침(중복 호출이 남음), OCR만 고침(녹음·사진에 같은 중복), BLOCKED 전부를 기다림(#8 결정 7이 기각한 "하나라도 엄격하면 전체를 막기").
  - **결정 2:** `policy_blocked`·`not_set_up`·`needs_conversion` 등 그 밖의 막힘은 지금처럼 끝난 것입니다(#8 결정 3·7). 정책 막힘은 "n개 제외"로, 설정 막힘은 `inputs_unprocessed`로 셉니다. 노트 provider가 로컬이고 쪽 OCR만 클라우드인데 파일이 `local_only`이면, 노트는 쪽 없이 한 번, 허용 뒤 쪽과 함께 한 번 더 생깁니다(로컬이라 비용 없음, 의도된 동작).
  - **결정 4(순서):** 정책 제외 검사가 승인 대기 판정보다 앞입니다. 승인을 기다리는 동안 정책을 조여 노트 provider가 받지 않게 된 입력은 "n개 제외"로 세고 기다리지 않습니다.
  - **결정 5:** 분류(`classify.plan_source`)와 규칙은 둘이고 술어는 함께 씁니다. 분류는 파일 하나가 입력의 전부라 막힌 쪽 OCR을 이유와 상관없이 기다리고(PR7b F2. *#233: 못 읽은 쪽만 다시 읽는 job은 기다리지 않음*), 노트는 다른 입력이 있고 노트 provider가 받는 파일이면 글 층만 보내도 정책상 문제가 없어 승인 대기만 기다립니다. 두 docstring에 같은 차이를 적었습니다.
  - **결정 6(세션 화면):** 노트가 기다리는 승인 대기 입력이 있으면 세션 화면이 "승인을 기다리는 입력 n개"와 Approvals 링크를 보입니다(`lectures.awaiting_inputs`: 입력의 최신 job이 승인 대기이고 노트 provider가 그 정책을 받는 것). 다시 만들기도 그 수와 Approvals 화면을 말합니다.
  - **판정은 하나(PR2 Fix 1, 리뷰 #2–#4):** "이 입력이 노트를 붙잡는가"는 `lectures.holds_note` 하나입니다. job이 아직 끝나지 않았거나(대기·실행·재시도 대기), 승인을 기다리고 그 입력의 정책을 노트 provider가 받을 때 붙잡습니다(결정 4: 받지 않는 입력은 무엇을 기다리든 빠짐). `plan_session`의 두 갈래, 다시 만들기의 "still being read" 판정, 세션 화면의 "승인을 기다리는 입력 n개"가 모두 이것을 씁니다. 그래서 승인을 기다리는 동안 정책을 조인 입력만 남은 세션의 다시 만들기는 "none of what was made … may go to the note's provider"라고 답합니다.
  - **purge(PR2 Fix 1, 리뷰 #1):** 승인 대기 job의 입력 Blob을 purge하면 job은 released가 되고, 그것으로 끝난 것입니다. 승인·건너뛰기와 같이 그 job type의 end hook이 돕니다. purge는 같은 트랜잭션에서 그 job에 end hook을 빚지게 하고(`end_hooks_owed`, 재시작 실패와 같은 표시), runner는 매 pass(`run_due`) 처음에 빚진 hook을 돌립니다. purge 뒤에는 그 Blob의 Attachment와 about 관계가 함께 사라지므로, purge가 지우기 전에 그 파일이 어느 세션에 about이었는지를 그 job의 params에 적고(`jobs.WAS_ABOUT`), 강의 hook은 그 세션만 다시 계획합니다. *(PR #273 리뷰로 고침: 전에는 알 수 없다며 모든 세션을 계획해, 상관없는 purge가 다른 세션의 노트와 나중에 넣은 사진을 보냈습니다. 옛 build가 released로 만들어 그 기록이 없는 job은 전처럼 휴지통 밖의 모든 세션을 계획합니다.)* purge는 새 글을 가져오지 않으므로(#233), 바뀐 것이 없는 세션에는 그 사이 모델이 바뀌었어도 새 job이 생기지 않습니다. 기다리던 노트 job도 같은 표시를 하고, 그 hook은 자기 세션만 다시 계획합니다(#233 결정 16). 고치기 전에는 purge 뒤 남은 입력이 다 끝났어도 노트가 영영 계획되지 않았습니다(base에서는 막힐 때 노트가 이미 계획돼 있어 없던 상태).
  - **경계(정책 조임·세션 이동):** 정책을 조이는 것과 Capture를 다른 세션으로 옮기는 것(about 관계의 Mutation)만으로는 세션을 다시 계획하지 않습니다. Mutation 적용기에는 계획 hook이 없고, 그것을 만드는 일은 이 이슈 범위 밖입니다. 노트가 그 입력을 기다리던 세션에서는 아무 job도 노트를 계획하지 않은 채 남을 수 있어, 세션 화면이 노트 job이 없고 지금 계획하면 노트가 나오는 경우(`lectures.unplanned_note`) "No note is planned, though nothing it waits for is left"와 다시 만들기 단추를 보입니다. 까닭은 "an input left the session's note (it was purged, its policy changed, or it moved to another session)"이라고 말합니다. 다 쓴 노트의 파일을 purge해 노트가 없어진 세션도 여기에 듭니다(#245로 purge를 더함). *(#203으로 고침: 노트가 없는 이유는 `lectures` 한 곳에서 정합니다. `plan_session`의 몸통이 조사 단계(`_survey`: 계획할 job, 다 끝났는지, 읽은 것, 정책 배제 수, 못 읽은 수)가 되고, 그 결과에서 이유 하나(`lectures.NoNote`)가 나옵니다: `READING`(아직 읽는 중), `HELD_BY_POLICY`(다 읽혔고 읽은 것이 모두 정책 때문에 노트 provider에서 빠짐, 경고 코드 `inputs_excluded`의 경우), `NO_TEXT`(다 읽혔고 읽은 것에 글이 하나도 없음, #263), `NOTHING_READ`(읽은 것 없음·입력 없음), `UNPLANNED`(위의 "입력이 노트를 떠남"). `plan_session`·`queue_plan`·`lectures.why_unplanned`(`unplanned_note`를 대신함)·다시 만들기의 `NotRegenerated` 문구·세션 화면이 모두 이 값을 읽습니다. 세션 화면은 `HELD_BY_POLICY`에 "No note is planned: what the session has read is held back from the note's provider by its policy, as Held back below says."를 보입니다. 로컬 STT로 읽힌 `local_only` 녹음 하나뿐인 세션과, 링크 스냅샷이 세션 파일과 같은 바이트이고 링크 값이 기본값인 세션(D38 결정 5)이 그렇습니다. 전에는 "it is written once every recording and photo of the session has been read"라고 써서 이미 읽힌 녹음을 아직 읽는 중이라고 했습니다. `READING`·`NOTHING_READ`의 문장과 다시 만들기의 답은 그대로입니다(job이 실패한 세션의 문장은 여전히 부정확함, 받아들임).)* 이 첫 노트는 nonce 없이 계획하므로(계획이 스스로 넣을 job과 같은 job_key), 그 입력의 job이 나중에 끝나 다시 계획해도 노트가 두 번 생기지 않습니다. 조인 입력의 승인 대기 job을 승인하면 gateway가 `policy_blocked`로 막고 end hook이 노트(그 입력 제외)를 계획하며, 건너뛰어도 계획됩니다. 녹음·사진 job 자체의 승인 방식, 예산 값, `confirm_each_send` 기본값은 바꾸지 않았습니다. 노트 호출 수가 바뀌므로 비용 측정([사내] #138)은 이 동작을 기준으로 합니다.
- **나눔과 범위(#8 "PR6·PR7 계약" 결정 1·14·15, 2026-12-18):** MVP 뒤 일을 6a(세션 자료 입력, 재생성 중복)·6b(쪽 OCR)·6c(가져온 그림과 시각)·6d(가져온 오디오 STT)·7a(개정판·상충 짝)·7b(Inbox 제안 producer와 문서)로 나눠 하나씩 착륙했습니다(위 각 항목). #8 본문 "범위 — MVP 이후"의 "다중 파일 요약, 개념 통합"은 #66(학기·주간 요약)으로 넘기고 #8은 세션 노트까지입니다. 같은 줄의 "중복 내용 탐지"는 같은 바이트면 sha256으로 한 번 저장(D2)이고, 내용이 거의 같은 파일은 7a의 개정판 감지(shingle 비교 → `supersedes` 제안)가 채웁니다. 파일 안 문단 단위의 중복은 찾지 않습니다. 본문의 md·plain 질문(extraction은 Blob마다 extractor 하나)과 스냅샷 정책 질문(`policy.traced`가 subject Capture로 추적)은 닫혔습니다. 실측이 필요한 것은 [사내] #138 항목 9–13입니다.
- **CI 기준 읽기(오케스트레이터 결정 2026-12-14):** PR4a 때 `hub / ubuntu`는 CI의 CPython 3.12.16에 든 SQLite 3.55가 검색 색인 DDL을 거부해 base에서도 빨강이었습니다(#158). 그래서 #157의 "CI green"은 "base와 견주어 새 실패가 없고 나머지 check가 green"으로 읽었습니다. #158 뒤의 PR은 원래 기준(ubuntu 포함 green)입니다.
- 버린 안
  - 세그먼트 통째로 전사: 근거가 5분 단위라 D13의 "오디오 시간 범위"가 쓸모없어집니다.
  - 저장 포인터나 `current` 멤버: 행 두 개를 써야 하고, 페이지 경계에서 둘 다 current이거나 둘 다 아닌 순간이 생깁니다.
  - 프롬프트에 64자리 block id를 그대로 넣기: 토큰이 늘고 옮겨 적기 오류가 생깁니다.

**결과:**
- D8의 판정 `allow | deny(reason) | needs_confirmation`은 위 gateway의 세 결과와 outcome 넷(`policy_blocked`·`not_set_up`·`confirmation_required`·`budget_blocked`)이 되었습니다.
- D9의 "`current` 포인터는 Hub가 소유"는 위 current 규칙이 되었고, "새 버전 있음(비교)"는 비교 없이 "새 버전 있음"과 링크입니다.
- 완료 기준 "처리 실패 후 재시도해도 같은 job_key의 Artifact와 비용이 중복되지 않습니다"는 결정 12의 정의와 위 조각 재전송을 따릅니다.
- 로컬 STT가 없으므로 Hub의 provider는 Hub 밖 provider(OpenAI) 하나이고, `local_only` 녹음·사진은 provider로 가지 않습니다(D8 결과, 미결 O1).
- D8의 "정책을 엄격하게 바꾸면 '이미 N회 전송됨(회수 불가)'을 UI에 표시"는 아래 "D8 표시"(할 일 8a)가 구현했습니다: 외부 전송마다 닿은 Blob의 기록(migration 0017)과, Capture의 정책을 조이고 N을 보이는 Hub 컨트롤. 나머지는 할 일 8b가 구현했습니다("D8 나머지"): 강의 밖 Capture를 느슨하게 하는 Captures 화면의 **클라우드 전송 허용**, Hub Item 폼에서 과목 기본값을 `cloud_allowed`로 바꿀 때 D8의 "이 과목은 녹음 처리 허용을 확인함"을 받고 기록하는 일(migration 0018). D8의 과목별 `confirm_each_send`는 이미 있습니다. Hub Item 폼이 과목의 체크 칸으로 그리고, gateway가 과목 값을 읽습니다.
- **질문(Ask)과 검색도 전사와 AI 노트를 읽습니다.** 색인 type은 `extraction`·`transcript`·`lecture_note`이고, Ask는 그 블록을 입력의 정책(min) 안에서 gateway를 거쳐 provider로 보냅니다(D27).
- 계약은 `schemas/artifact/{transcript,lecture_note}.json`, `schemas/item/fields/note.json`, `schemas/sync/changes_page.json`(`processing_summary`), vector는 `fixtures/current/pick/`과 `fixtures/timeline/`에 있습니다.
- 코드는 `services/agent/src/campuslife_hub/`의 `providers/`(gateway, approvals, keys, settings, spending, sent, openai), `policy.py`, `citations.py`, `artifacts.py`, `lectures.py`, `audio.py`, `jpeg.py`, `ffmpeg_tool.py`, `evidence.py`, `lecture_admin.py`, `approvals_admin.py`, `provider_admin.py`, `costs_admin.py`, `send_approval.py`, `capture_policy.py`, `course_policy.py`, `revisions.py`, `classify.py`, `inbox.py`와 migration 0014–0018에 있습니다.
- 운영 방법은 `services/agent/README.md`의 "강의 노트와 AI provider"에 있습니다.
- #8의 PR6·PR7(MVP 뒤)은 6a–7b로 착륙했습니다: 쪽 OCR, 문서 입력(PDF·슬라이드 extraction을 노트 입력에), 가져온 그림과 그 시각, 가져온 오디오 STT, 개정판·상충 짝, Inbox 제안 producer(위 각 항목). 남은 것: 동영상 프레임(D33, 주인 없음), 과목·여러 세션 요약과 개념 통합(#66), D12의 "필기 이월" Suggestion(#17), 세션과 Inbox 밖 스캔 PDF의 OCR, 기기에서의 OCR 발췌.
- 범위 밖: 실제 강의·실제 키로 보는 품질·비용·예산 기본값·로컬 STT와 Edge 재생 확인([[사내] #138](https://github.com/jemings/CampusLife/issues/138)), 퀴즈·플래시카드 Item(#66), Android의 `processing_summary` 표시(#76 후속), 클라이언트 장치가 sync로 과목 기본값을 `cloud_allowed`로 바꿀 때의 확인(아래 D8 나머지 (b)의 경계).

## D37. iPadOS 앱 (#16, 2026-12-01 ~ 2026-12-17)

**문제:** 두 번째 편집 클라이언트인 iPad 앱을 만들며 앞 결정이 정하지 않았거나 그대로는 지킬 수 없는 곳이 드러났습니다.
- D20 U1은 macOS runner를 쓰지 않는다고 했습니다. 그런데 SwiftUI·PDFKit·UIKit은 Linux에서 컴파일할 수 없고, 장치 표에 Mac이 없습니다.
- D6과 D7은 Share Extension이 App Group으로 토큰과 Outbox를 함께 쓴다고 했습니다. App Group은 팀 ID 서명이 있어야 하는데, 배포·서명(O7)은 사람이 정할 일이라 #16 안에서 정해지지 않았습니다.
- D19는 iPad 알림을 "가까운 것부터"라고만 했고, D14의 iPad 캐시에는 상한도 삭제 규칙도 없었습니다.
- 백그라운드에서 무엇을 돌릴지(전송, sync pass, 알림 재계획), 날고 있는 chunk의 상태를 누가 가지는지 정하지 않았습니다.
- Android에 없는 화면(충돌 해소, Note 편집, rejected 목록)에는 따를 기준이 없었습니다.

**검토한 안:** 버린 안이 있는 결정만 그 아래 "버린 안"에 적습니다. 근거는 #16 본문에 있습니다. 계약서의 결정 1–16, PR8·PR8d·PR6 계약(P1–P14), PR마다의 "리뷰에서 바뀐 것" 절, 착륙 기록 댓글입니다.

**결정** (오케스트레이터 결정 2026-12-01 ~ 2026-12-17, 사용자가 결정을 위임). 앞 항목에서 이 결정과 어긋나는 문장에는 `D37로 대체됨`이나 `D37로 보충`을 달았습니다.
- **빌드와 CI (#16 결정 1·3, PR1·PR5):**
  - CI는 두 job입니다.
    - Linux job은 SwiftPM 패키지 `CampusLifeKit`(Wire·store·sync)의 시험, Swift 계약 하네스, 127.0.0.1에 띄운 Hub에 붙이는 e2e를 돌립니다.
    - macOS job은 XcodeGen으로 만든 앱을 빌드해 iPad 시뮬레이터에서 단위·UI 시험을 돌립니다. 같은 계약 하네스도 Apple Foundation 위에서 한 번 돌려 계약 fixture와 비교합니다(#16 결정 1). *(#178로 보충: macOS job은 두 절반으로 나뉩니다. 한 절반은 이름을 적은 UI 시험 클래스만, 다른 절반은 같은 클래스를 뺀 전부와 하네스를 돌립니다. 버린 안: 한 job으로 두기 — 느린 러너에서 65분이 걸렸고, 빌드를 두 번 하는 값은 2분 남짓입니다.)*
    - macOS job은 `apps/ipados/`, `packages/api-contracts/`, `tools/ipados_ci.py`, `.github/workflows/ipados.yml` 가운데 하나가 바뀐 PR에서만 돕니다(`tools/ipados_ci.py`의 `APP_JOB_INPUTS`). `services/agent/`만 바뀐 Hub PR에서는 돌지 않아, macOS 러너의 불안정이 옮겨 붙지 않습니다.
  - **D20 U1의 "macOS runner는 쓰지 않음"은 이제 "계약 왕복 검사가 macOS runner에 기대지 않는다"는 뜻으로만 남습니다.** Swift 왕복 검사의 판정은 Linux job(Swift Linux 툴체인)이 하고, macOS job의 하네스는 그 위에 한 번 더 돕니다. 앱 빌드와 시뮬레이터 시험에는 macOS runner를 씁니다. 버린 안: Linux만 쓰고 앱은 사람이 Mac에서 컴파일(Mac이 없음).
  - Xcode 프로젝트는 `apps/ipados/project.yml`(XcodeGen)에서 CI가 생성합니다. XcodeGen 버전과 sha256, Swift 툴체인, Xcode, 컨테이너 digest는 workflow에 고정합니다. 버린 안: 손으로 쓴 `.pbxproj`(리뷰와 병합이 어려움), Tuist(무거움).
  - 서명 재료(인증서, 팀, 프로비저닝 프로필, secrets)는 CI에 두지 않습니다. 시뮬레이터 빌드만 ad-hoc(`CODE_SIGN_IDENTITY=-`, 팀 없음)으로 서명합니다. 서명하지 않으면 Keychain 호출이 모두 `errSecMissingEntitlement`로 실패해 실제 Keychain 코드를 CI에서 시험할 수 없습니다(PR5, CI run 47542430094에서 풀림을 확인).
  - **최소 버전 iPadOS 18.0:**
    - 근거(PR #121 본문): 계약이 정하지 않은 값입니다. 쓰려던 `NavigationSplitView`·`SceneStorage`·Observation이 18에 모두 있고, 최신(26)보다 한 단계 넓게 받습니다. 올리기는 쉽고 내리기는 어려워 낮은 쪽을 골랐습니다.
    - 앱은 결국 Observation 대신 `ObservableObject`를 씁니다.
    - 18.0 배포 대상으로 컴파일하므로, 18 뒤에 나온 API를 가드 없이 쓰면 빌드가 실패합니다.
    - **실행 시험은 CI 시뮬레이터의 iOS 26.5 런타임에서만 합니다.** 18.x에서 실행해 본 적은 없습니다.
- **공유하는 것은 명세이고 코드가 아닙니다 (#16 결정 4·5·9):**
  - Wire는 typed 모델과, 열린 값을 담는 `JSONValue`(Int64/Double)입니다. 없음·null·값 세 상태를 손수 decode합니다.
    - 근거: 계약 fixture에 2^53을 넘는 정수와 NFD·비BMP 문자열이 있습니다.
    - Swift `String ==`는 정준 동치로 비교하므로, 왕복 비교는 Python 비교기가 합니다(HARNESS).
  - SQLite는 얇은 자체 래퍼입니다. Apple에서는 `SQLite3`, Linux에서는 system library를 씁니다. 래퍼는 계약 `ddl/client.sql`의 내장 사본을 실행하고, 시험이 내장 사본과 계약 파일이 바이트로 같은지 봅니다. 버린 안: GRDB(Linux 지원이 불확실).
  - 두 앱이 공유하는 것은 다음 넷입니다. 버린 안: KMP로 로직 공유.
    - fixture와 비교기
    - `client.sql`
    - `sim_device` 규칙
    - e2e 러너 `services/agent/e2e/hub_session.py`(Android에서 옮김)
  - 규칙은 kit에 두고 Linux에서 시험합니다. 시스템 API(URLSession, 알림 센터, Keychain)는 얇은 port 뒤에 둡니다. 버린 안: 규칙을 앱에 두기(시뮬레이터에서만 시험됨).
- **백그라운드 전송 (#16 결정 6·7·14, P2–P8):**
  - 전송 상태는 `blob_transfer` 행만 저장하고, 엔진만 그 상태를 옮깁니다. 날고 있는 chunk의 주인은 시스템의 task 목록이고, 완료는 Hub 업로드 세션의 `received`로 판정합니다. 버린 안: `chunk_task` 표(상태 주인이 셋이 되고 `client.sql` 밖에 표가 생김).
  - sender는 chunk task를 시스템에 맡기고 곧바로 `.inFlight`로 돌아옵니다. Blob은 `uploading`으로 남고, 다음 pass가 `received`를 보고 finalize합니다. 버린 안: task가 끝날 때까지 막혀 기다리기(store 잠금을 업로드 내내 쥠).
  - 낡은 task는 "지금 만들 요청과 다른 task"로 판정해 취소하고 다시 만듭니다. 비교하는 것은 Hub URL, Authorization, session 종류, chunk 크기입니다. 종료 outcome(revoked, wrong hub, contract too old)에서는 모두 취소합니다.
  - chunk 임시 파일은 한 번에 4개까지 둡니다. chunk 하나로 끝나는 Blob은 원본 파일에서 바로 올립니다.
  - 50 MB 규칙(D7)은 시스템이 지킵니다. 50 MB를 넘는 Blob의 chunk는 `allowsExpensiveNetworkAccess=false`·`allowsConstrainedNetworkAccess=false`인 background session으로 갑니다. 이 기기 설정 "비싼 망에서도 큰 파일 보내기"(기본 꺼짐)를 켜면 일반 session으로 갑니다.
  - **백그라운드에서 도는 것은 둘뿐입니다.** 시스템의 chunk task와, 그 task가 끝나 시스템이 앱을 깨웠을 때의 sync pass 하나입니다.
    - 앱이 앞에 없을 때 요청된 pass는 앱이 앞으로 올 때 한 번 돕니다. 앞에서 줄 섰지만 아직 시작하지 않은 pass도 같습니다.
    - BGAppRefresh는 두지 않습니다(#16 P5). 근거: 이 PR 전의 MULTI §5가 이미 백그라운드에는 전송 task만 맡긴다고 정했고, BGTaskScheduler는 시뮬레이터에서 시험할 수 없습니다. 지금 범위는 MULTI §5의 "백그라운드에서 도는 것은 … 뿐" 문장이 적습니다.
  - 앱이 앞에 있는 동안은 열 때, 무언가 쓴 뒤, "지금 동기화"를 누를 때, Android의 주기와 같은 15분마다 pass를 돕니다. 뒤로 가면 주기가 멈춥니다(#16 PR5 리뷰).
    - 단점: 다른 장치가 바꾼 일정은 앱을 열어야 알림에 반영됩니다(D19가 받아들인 한계). [사내] #115의 실기기 결과가 필요를 보이면 다시 엽니다.
- **수집 (#16 결정 8, P9–P12, PR6b 리뷰):**
  - Share Extension과 App Group은 #167로 옮겼습니다(선행: [사내] #115의 배포·서명).
    - 그때 Extension은 DB에 쓰지 않습니다. App Group의 "공유 인계 폴더"에 파일 사본과 `capture.commit` 초안(UUID id)만 쓰고, 본 앱이 앞에 올 때 같은 id로 멱등하게 들입니다.
    - 그래서 Extension은 장치 토큰이 필요 없습니다.
    - 버린 안: Extension이 SQLite에 직접 쓰기(두 프로세스가 같은 DB를 씀).
  - 지금 들어오는 길은 셋입니다.
    - 파일 가져오기(`fileImporter`, origin `import`): 고른 파일 여럿이 Capture 하나입니다.
    - 다른 앱의 "다음으로 열기"(document types, origin `share`): 파일마다 Capture 하나입니다.
    - 붙여넣기(origin `manual`): 글이 URL 하나뿐이면 `url`, 아니면 `text` Attachment입니다.
  - 파일의 `cloud_policy`는 이어 준 과목의 `default_cloud_policy`가 있으면 그것, 없으면 `local_only`입니다.
  - "강의에 넣기"를 고르면 그 과목의 그날(Asia/Seoul) LectureSession을 찾거나 만들어 `about`으로 잇습니다. 장치 사이에 같은 날 세션이 둘 생겼을 때 합치는 D10의 "Item 병합"은 코드에 없습니다.
  - 복사와 해시는 store 잠금 밖에서 하고, 기록은 잠금 안의 트랜잭션 하나로 합니다.
    - 기록이 실패하면 이번에 `blobs/`에 처음 둔 사본만 지웁니다. 전부터 있던 사본은 다른 Capture나 잃어버린 DB의 것일 수 있어 남깁니다(#168 리뷰).
    - 사본을 둔 뒤 기록하기 전에 프로세스가 죽으면 그 사본은 남습니다. 매 pass 뒤에 원본의 자동 정리(D14, D25. "공간 확보"의 경고, Hub가 purge한 원본, 일부만 남은 Capture도 Android와 같은 규칙, #218)와 함께, 아무 행도 가리키지 않는 사본을 찾아 지웁니다(#168). 정리가 행을 지운 뒤 파일을 지우지 못하고 남긴 사본도 이때 지웁니다. 단점: pairing 전에는 돌지 않습니다. 버린 안: 기동 때 한 번(담는 중인 파일을 막을 잠금을 따로 쥐어야 하고, 삭제에 실패한 파일이 다음 실행까지 남음).
    - DB 파일이 없거나 비어 있으면 새로 만들고, 그러면 행이 비어 모든 원본이 주인 없는 사본으로 보입니다. 그래서 D25의 Android처럼 그 전에 `blobs/`에 있던 사본의 이름을 `blobs/kept-unnamed`에 적고 이 정리에서 계속 뺍니다. 예외: 적힌 사본과 같은 내용을 다시 담은 뒤 정리가 그 행을 지웠는데 파일을 지우지 못하면, 이름이 아직 적혀 있어 그 파일은 이 정리가 다시 지우지 않고 남습니다. 적지 못하면 DB를 만들지 않고, 읽지 못하면 이 정리는 아무것도 지우지 않습니다. Android와 달리 손상된 DB는 새로 만들지 않고 열기를 거부합니다(#168).
    - 커밋한 행이 사라지고 원본만 남는 일을 줄이려고 `PRAGMA synchronous = EXTRA`로 둡니다. 이 store는 WAL이 아니라 rollback journal(`DELETE`)을 쓰므로, journal을 지운 디렉터리까지 `fsync`하는 `EXTRA`가 필요합니다. 다만 Apple 기기의 `fsync`는 저장 장치의 캐시까지 비운다고 보장하지 않고 `PRAGMA fullfsync`는 켜지 않았으므로, 전원이 끊기면 마지막 커밋을 잃을 수 있습니다. 전원 차단은 시험하지 않았습니다(#168).
    - 버린 안: 트랜잭션 안에서 옮기기(파일 옮기기는 SQLite와 함께 되돌릴 수 없음).
  - Hub가 거부한 `capture.commit`은 "수집" 목록의 그 행에서 "버리기"로 지웁니다(MULTI §3.3). Android에는 이 동작이 없습니다.
    - **"버리기"는 묻습니다 (#253, 오케스트레이터 결정 2026-12-23).** 전에는 묻지 않고 지웠는데, 이 iPad의 사본이 하나뿐인 원본일 수 있습니다. 질문은 원본도 지워지고 다른 곳에 사본이 없으면 되찾을 수 없다고 말합니다. 함께 지워질 원본이 없으면 있는 것만 말합니다. 링크나 메모가 있으면 그것이 지워진다고, 없으면 이 기록만 지워진다고 하고 파일이 남는 까닭(다른 Capture가 같은 파일을 가짐)이나 원본이 이미 없음을 말합니다. Hub에서 이미 완전히 지워진 다른 Capture는 파일을 가진 것으로 세지 않습니다. 이 iPad의 필기만 쓰는 원본은 남는다고 약속하지 않습니다. 그 필기에 필요한 동안만 남고, 그 뒤에는 원본도 지워지며 다른 곳에 사본이 없으면 되찾을 수 없다고 말합니다. 필기가 필요로 하지 않게 될 때는 다시 묻지 않기 때문입니다(#17 PR5). "Hub에 있습니다"라고는 하지 않습니다. 복원 직후의 캐시는 낡았기 때문입니다. 질문은 어느 기록인지 이름도 말합니다.
    - 대상을 기다리는 것을 물을 때는 "버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다."라고 말합니다. 버린 안: 행의 문장("돌아오면 저절로 다시 보냅니다.")을 그대로 쓰기(버려도 다시 보낸다는 말이 됨).
    - 지우는 트랜잭션에서 다시 판정합니다. 물은 그 거부(commit의 mutation_id, 답을 받은 때, 그때의 Hub)이고, 대상을 기다리는지와 함께 지워질 원본, 필기만 쓰는 원본이 물은 때와 모두 같을 때만 지웁니다. 하나라도 다르면 아무것도 지우지 않고 그 행에 말합니다. 문구는 판정에 쓰지 않습니다. 질문이 열린 동안에도 pass가 돌고 다른 창이 움직이기 때문입니다. 답을 받은 때도 보는 까닭은, 다른 Hub로 옮겼다가 돌아오면 mutation_id와 Hub가 같은 채 다시 거부될 수 있어서입니다. 복원만으로는 거부된 행을 다시 보내지 않고, 대상이 돌아와 다시 갈 때는 새 mutation_id를 받습니다. Hub도 보는 까닭은, 다른 Hub로 옮겨도 mutation_id가 같고, 답 없이 거부된 것(이 기기가 따로 둔 것, 파일을 세 번 달라고 한 것)은 때도 비어 있어 두 Hub의 거부가 같아 보이기 때문입니다. 거절된 필기는 함께 지워질 뒤의 행들도 같이 비교합니다(#17 PR5). "확인 필요"의 버리기도 같은 비교 하나를 씁니다. 버린 안: 아직 `rejected`인지만 보기(다시 보냈다가 또 거부된 Capture나, 같은 파일을 가진 Capture를 다른 창에서 버려 하나뿐이 된 원본을 말없이 지움).
    - 이 iPad에서 만들어 아직 보내지 못한 연결이 그 Capture를 가리키면, 질문이 그 연결 N개도 보내지 못한다고 말합니다. 버리면 그 연결은 "확인 필요"에 남되 더는 기다리지 않습니다(결과에 앱의 표시 `target_dropped`). 다른 Hub로 옮길 때도 이 iPad와 피드 어디에도 없는 Capture를 가리키는 거부된 연결은 보내지 않고 같은 상태로 둡니다. 새 Hub의 피드에 그 Capture가 있으면 다시 보냅니다(#17 PR5). 버린 안: 연결을 함께 지우기(사용자가 만든 것을 묻지 않고 지움).
- **열람 (#16 결정 11·12, PR7·PR8d):**
  - Hub에서 받은 사본의 캐시는 Android(#76)와 같은 값과 규칙입니다(D14 보충).
  - 렌디션과 AI 노트는 D36의 current 규칙(Wire `currentArtifact`)으로 고릅니다.
  - 근거 이동이 여는 자리:
    - `pdf_page`: 그 쪽
    - `slide`: 렌디션의 쪽 수가 슬라이드 수와 같을 때 그 쪽. 슬라이드 수는 피드에 없어, current extraction이 인용한 가장 큰 slide 번호로 셉니다.
    - `media_time`: Hub `_on_segment`와 같은 규칙으로 찾은 녹음 세그먼트의 그 시각. 찾지 못하면 열지 않습니다.
    - 사진: 사진 전체
    - 나머지: 문서 처음
  - AI 노트와 전사는 읽기 전용이고, iPad에서 fork하지 않습니다. fork 본문 규칙이 두 곳에 생기기 때문입니다.
  - 강의의 입구는 사이드바 "강의" → 과목별 세션 목록 → 강의 상세(AI 노트, 이 세션의 자료, 녹음)입니다(#16 PR8d 결정 6). 버린 안: 자료 선반에 세션 행 넣기(선반의 뜻이 흐려짐).
  - 전사는 녹음 세그먼트 단위로 그 세그먼트의 current transcript를 재생 화면 옆에 보입니다(#16 PR8d 결정 7). 버린 안: 세션 전체 전사를 클라이언트가 이어 붙이기(Hub의 순서 규칙을 클라이언트에 복제, D1).
  - AI 노트와 전사는 열 때 받아 Hub 사본 캐시에 맡기고, 미리 받거나 보관하지 않습니다(#16 PR8d 결정 8). 단점: 열어 본 적 없는 노트·전사는 오프라인에서 열리지 않습니다.
  - 노트의 상태는 Hub의 `processing_summary`만 보고 말합니다(D1).
  - 열람은 `cloud_policy`로 막지 않습니다. D8의 `blocked`는 추론만 막습니다.
- **Android에 없는 화면 (PR8 계약 결정 2–7):**
  - 충돌 해소는 Hub `/conflicts`를 따르고, 규칙은 kit `Conflicts` 한 곳에 있습니다.
    - 휴지통 대상에 값을 채택할 때만 `[restore, conflict.resolve]`를 보냅니다. 그 전에 채택값이 Item 규칙(`Wire.ItemRules`)을 지키는지 봅니다.
    - 보낼 차례인 resolve는 화면에 낙관적으로 겹쳐 보입니다(D18).
  - "확인 필요"(rejected 목록)는 거부된 Mutation을 모두 보이고, `capture.commit`이 아닌 행에만 "버리기"를 둡니다. 거부된 `capture.commit`도 이 목록에 보이지만, 버리기는 "수집" 목록의 그 Capture 행에서 합니다(#16 P12). 같은 내용을 다시 보내는 버튼은 거절된 필기의 "다시 저장"뿐입니다(#17 PR6). 같은 획은 다른 화면에서 다시 쓸 수 없기 때문입니다. 대상이 없어 거부된 연결과 `capture.commit`만, 대상이 돌아오면 앱이 저절로 다시 보냅니다(MULTI §3.3, #253). 그런 행은 "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."라고 말하고, "수집"의 행도 같은 말을 합니다. 두 "버리기" 질문은 버리지 않으면 그렇다고 말합니다. 버리지 않은 것은 그 행에, 행이 없어졌으면 목록 맨 위에 말하고 VoiceOver로도 알립니다.
  - Note 편집은 `note` Item의 `title`·`body`만 다루고, 바꾼 키만 patch합니다.
    - 저장은 명시적 "저장"뿐이고 자동 저장은 없습니다. patch 수만큼 CAS 기록이 생길 수 있어서입니다. 단점: 앱이 죽으면 저장하지 않은 글을 잃습니다.
    - 삭제는 없습니다.
- **알림 (D19 보충, PR8 계약 결정 11, PR8b 리뷰):**
  - 30일 안에서 가까운 64개를 예약합니다. 64는 iOS 대기 알림 상한(Apple `UNUserNotificationCenter` 문서)이고, 실기기 동작은 [사내] #115에서 봅니다.
  - 수업 전 알림은 iPad에서 기본 꺼짐입니다. D25의 목적이 "휴대폰과 이중으로 울리지 않음"이고, iPad로는 녹음하지 않습니다.
  - 앱이 앞에 있을 때도 알림을 배너·소리로 보입니다.
- **at-rest (#16 결정 13, D25를 따름):**
  - 앱 잠금은 없습니다.
  - 데이터 폴더(Application Support)는 백업에서 빠지고(`isExcludedFromBackup`), FileProtection은 `completeUntilFirstUserAuthentication`입니다.
  - 장치 토큰은 Keychain에 `AfterFirstUnlockThisDeviceOnly`로 두고 이 앱만 씁니다(access group 없음).
  - 근거: 잠긴 iPad에서도 백그라운드 전송과 깨어난 pass가 돌도록 한 설계입니다. 시뮬레이터는 보호 등급을 알려 주지 않아, 실제로 그런지는 [사내] #115가 실기기에서 확인합니다.
- **화면 배치 (#16 결정 15):** `NavigationSplitView` 사이드바와 `SceneStorage`까지가 #16입니다. 3-pane, 키보드, 포인터, 접근성은 #178입니다. 여러 창은 창마다 자기 선택과 강의 상세를 가집니다. *(#210으로 더함)* 사이드바에 "카드 복습"이 있습니다. 하던 복습은 창마다, 카드 목록과 저장을 기다리는 답은 기기마다 하나입니다. 화면은 스스로 다른 곳으로 가지 않고 가는 길을 closure로 받아, #178이 다른 열에 둘 수 있습니다. *(#178로 더함)* 연 문서·사진·녹음과 그 쪽, 필기, 재생, 못 연 까닭은 창마다 하나이고(`ViewerWindow`), 책장·보관·정리·내보내는 사본은 기기에 하나입니다. 필기와 재생은 닫거나 다른 것을 열거나 창이 없어질 때만 끝나고, 화면에서 사라질 때는 쓰기만 멈춥니다. SwiftUI는 보이지 않는 화면의 객체를 놓아 주기 때문입니다(#280). 소리는 마지막에 재생을 누른 창만 냅니다. 버린 안: 앱에 하나인 `MaterialsScreen` 안에 창 id의 표를 두는 것(치우는 때를 부르는 쪽이 알아야 합니다). Hub에서 완전히 지운 자료와 다른 Hub로 옮긴 뒤의 자료는 모든 창에서 닫습니다(#178 결정 10). D43과 같은 규칙이고, 판단은 kit의 `ShelfModel` 한 곳에서 합니다. 피드를 끝까지 받은 뒤에만, 인용한 Blob은 그 Blob으로 판단합니다. 지운 것은 그 자리에 말하고 옮긴 것은 말하지 않습니다. 저장할 곳을 고르는 중인 파일은 사용자가 끝낼 때까지 둡니다. 옮길 때 canvas에 있어 아직 저장되지 않은 획은 새 Hub로 보내지 않고 거절된 필기로 둡니다. 새 Hub에는 그 문서가 없을 수 있고, 조용히 버리면 획을 잃기 때문입니다. 이미 저장한 획은 다른 보내지 않은 것처럼 새 Hub로 갑니다. 사이드바 옆의 detail에는 고정된 칸 둘이 있고 순서는 문서, 화면입니다(#178 결정 1-4). 칸은 kit의 순수 함수 `StudyPanes` 하나가 detail의 폭, 글자 크기, 문서가 서 있는 자리로 정하고, 뷰는 답만 그립니다.
  - 760pt부터 두 칸이고(문서 420pt 이상, 화면 340-440pt), 손쉬운 사용 글자 크기에서는 1100pt부터입니다.
  - 가려진 칸은 크기를 지키고 접근성, 터치, 키보드에서 빠집니다. 폭이 0이 되면 PDFKit이 보던 쪽을 잃을 수 있기 때문입니다. 화면의 페이지에는 `disabled`를 쓰지 않습니다. 그 페이지가 띄운 시트와 알림까지 꺼지기 때문입니다. 문서에 가려진 화면이나 compact 창에서 뒤로 간 화면이 그린 줄은 본 것으로 세지 않습니다. 가려진 화면에 저장하지 않은 글이 있으면, 기다리는 알림의 항목은 문서 아래에서 말합니다(#176 결정 3).
  - 근거와 자료는 누른 화면 옆에 열립니다. 문서가 한 칸에서 화면 뒤로 가면 쓰기만 멈춥니다. 두 칸에서는 화면을 옮겨도 쓰기가 이어집니다.
  - 시스템 막대는 화면 칸만 씁니다. 문서 칸은 `NavigationStack` 없이 머리줄을 직접 그립니다(2026-12-28). 문서 칸은 `NavigationSplitView`의 위에 놓고, 화면의 페이지마다 그만큼 여백을 둡니다. 화면의 `NavigationStack`은 열의 것과 하나라서, 문서를 detail 안에 두면 강의 상세처럼 들어간 페이지가 문서까지 덮습니다. detail 안에 `NavigationStack`을 둘 두면 iPadOS 26.5에서 막대가 하나로 합쳐져, 가려진 칸의 제목과 단추까지 보였습니다. 문서가 detail을 다 쓰면 시스템 막대를 숨기고, 함께 사라지는 사이드바 단추는 머리줄이 냅니다. compact 창은 예외로, 사이드바에는 화면의 뒤로 단추로만 갑니다. 코드로 보내면(`preferredCompactColumn`이나 고른 줄 비우기) 넓은 창에서 줄인 뒤 SwiftUI가 따르지 않아 창이 비었습니다. 뒤로 가면 SwiftUI가 고른 줄을 비우는데, 앱은 뒤로 갔다고만 기억하고 고른 화면을 바꾸지 않습니다. 전에는 그때 "Hub 연결"을 골라 창이 그 화면으로 튀었습니다. 이때 창의 폭은 묻지 않습니다. SwiftUI가 넓은 창이던 때의 closure를 불러 옛 폭을 볼 수 있습니다. 단점: 두 칸일 때 막대가 문서 위까지 걸치고, 문서의 높이가 머리줄만큼 줍니다.
  - 버린 안: 칸마다 `UIHostingController`(바깥 막대를 숨기면 안쪽 막대도 사라짐), 네이티브 3열(문서가 없는 화면에도 빈 열이 남음), `.inspector`(좁으면 시트가 되어 #280의 순서 문제가 돌아옴), 화면이 먼저인 순서(기록된 설계를 뒤집을 근거가 추론뿐임).
- **노트 편집기 (#178 결정 9, 2026-12-31):** 편집기는 시트가 아니라 "노트" 화면에서 목록 자리에 섭니다. 시트인 동안은 옆 칸의 문서를 쓸 수 없었습니다. 연 노트와 적던 글은 창마다 하나인 kit의 `NotesWindow`가 갖고, 뷰는 그리고 친 글을 보내기만 합니다. SwiftUI는 보이지 않는 화면의 상태를 놓아 주기 때문입니다. 근거를 눌러도 닫히지 않습니다. 고친 것이 있으면 "닫기", 다른 노트, 충돌과 강의 상세로 가는 단추가 먼저 묻습니다(#16 PR8 결정 6 그대로). 사이드바에서 다른 화면을 고르는 것과 좁은 창에서 뒤로 단추나 가장자리 쓸기로 사이드바에 가는 것은 묻지 않습니다. 글이 남기 때문입니다. 저장은 편집기가 열 때의 값과 견주므로(D18) 오래 열어 둔 글도 충돌로 남고, 고치지 않은 편집기는 돌아올 때 지금의 노트를 보입니다. 저장하는 동안은 글 칸이 잠깁니다. 그사이 친 글은 편집기와 함께 사라지기 때문입니다. 저장하는 동안 다른 노트나 단추를 눌렀으면 저장이 끝난 뒤 그리로 가고, 저장하는 바로 그 노트를 다른 화면에서 다시 열었으면 저장된 글로 열려 있습니다. 저장이 실패하면 질문과 글이 남습니다. "고쳐서 수락", 충돌의 "새로 쓰기", 새 항목 폼은 시트로 남습니다. 앱이 끝나면 적던 글은 사라집니다. 버린 안: 목록 위에 페이지로 쌓기(화면들이 한 칸의 스택을 같이 써서, 다른 화면을 골라도 편집기가 그 위에 남았음), 시트를 두고 노트를 읽을 때만 나란히 보기(적으면서 볼 수 없음), 뒤로 간 뒤에 되물어 다시 여는 것(페이지가 새로 만들어져 쓰던 칸을 잃음).
- **저장하지 않은 글이 있는 창 (#176 결정 3, 2026-12-22):** 노트 편집기, "고쳐서 수락", 충돌의 "새로 쓰기", 항목 화면의 마감과 리마인더 편집은 `keepsText(_:)`로 그 창의 `WindowText`에 알립니다. 처음 고친 때부터 저장하거나 닫을 때까지, 고친 글을 다시 지운 동안에도 앱이 그 창을 스스로 옮기지 않습니다. 리마인더의 항목은 기다린다고 보이고, "다음으로 열기"의 파일은 담았다고만 보입니다. 열어만 둔 편집기는 막지 않습니다. 닫는 버튼이 없는 입력(Inbox "분류할 기록"의 제목, "Hub 연결"의 주소와 코드)은 `keepsText(while:)`로 무언가 적혀 있는 동안만 막고, 다른 화면에 다녀와도 그 창에 남습니다. 쓰던 글은 창마다 따로입니다. 다른 기기가 고치던 카드를 먼저 결정하면 그렇다고 보이고, 고친 내용은 사용자가 닫을 때까지 둡니다. 앱이 끝나면 쓰던 글은 사라집니다. *(#176으로 보충: "새 항목" 폼도 `keepsText(_:)`로 막습니다. 이 폼만은 앱이 끝나도 창과 함께 돌아옵니다. D39 결과의 iPad 항목.)* *(#178로 보충: 노트 편집기는 이제 닫지 않고도 떠날 수 있습니다. 고친 노트를 둔 채 다른 화면에 가 있는 동안은 그 창을 막지 않습니다. 글이 창에 남고, 기다린다는 줄을 보일 곳이 그 화면에는 없기 때문입니다.)*
- **보내지 못한 수락과 사라진 기록의 제목 (#239, 2026-12-23):** 저장이 끝나기 전에 편집기가 닫힐 수 있어서, 실패한 "고쳐서 수락"은 사용자 앞에 열린 편집기가 아니면 모든 창이 함께 쓰는 `InboxModel`이 가집니다. 창이 앞에 있지 않게 되면 저장 중이거나 실패한 편집기를 닫아 넘깁니다. "다시 열기"로 연 편집기도 실패한 것입니다. 뒤에 있는 창은 그대로 닫힐 수 있기 때문입니다. 고친 것이 있으면 목록 위의 줄로 남아 어느 창에서든 "다시 열기"와 "버리기"를 누를 수 있고, 다시 열면 지금의 카드로 편집기를 새로 만듭니다. 고친 것이 없으면 알림 창으로만 말합니다. 저장하는 동안 칸을 잠그고 닫을 때 묻지 않는 것은 Android와 같습니다. "분류할 기록"의 제목은 기록이 목록에서 사라져도 그 창의 목록 위에 남고, 기록이 돌아오면 함께 돌아옵니다. iPad는 지워진 기록과 아직 받지 못한 기록을 가리지 못하므로 지워졌다고 말하지 않습니다. 이 줄들은 메모리에만 있어 앱이 끝나면 사라지고, 제목은 창을 닫아도 사라집니다. 버린 안: 창이 실패를 가지는 것(창을 닫으면 말할 곳이 없습니다).

**결과:**
- 앱은 `apps/ipados`입니다. 빌드 방법, 이 iPad에 남는 데이터, 설정, 보존 동작은 `apps/ipados/README.md`에 적었습니다. 클라이언트 동작은 MULTI-DEVICE §5, 구성은 §7에 있습니다. rejected 목록과 거부된 commit의 버리기는 §3.3에 있습니다.
- D6, D7, D14, D19, D20 U1, O7의 해당 문장에 표시를 달았습니다.
- 다른 이슈의 몫:
  - [사내] #115: 실기기에서만 볼 수 있는 것. QR 스캔, 잠긴 기기의 Keychain과 업로드, 셀룰러에서 큰 chunk가 Wi-Fi를 기다림, 시스템이 깨워 commit까지 끝냄, "다음으로 열기", 알림 배달과 64개 상한, 녹음 재생, FileProtection 속성이 대상입니다.
  - #167: Share Extension.
  - #178: 3-pane과 접근성.
  - #17: Pencil 필기. #16은 #17을 위해 PDFKit 쪽 overlay 훅(`PDFPane`의 `pageOverlayViewProvider`), 모르는 entity 행의 캐시 보존, 넓힐 수 있는 Mutation op union, 저장된 `device_id`를 남겼습니다(#16 결정 16). 임의 Blob 업로드는 남기지 못했습니다. 업로드할 Blob을 고르는 판정이 Capture 전용이라 #17이 넓힙니다(#16 PR6 범위 밖).
- 주인 없는 것: 장치 사이 중복 LectureSession 병합(D10), Android의 거부 commit 버리기, iPad에서의 fork, iPad 휴지통 화면.

## D38. 링크 Capture의 cloud_policy (#187, 2026-12-18 ~ 2026-12-19)

**문제:**
- #8 PR7b의 Inbox 분류는 미분류 링크 Capture도 대상으로 삼습니다(subject는 링크의 current 스냅샷 content Blob). 그런데 D8의 정책 자리는 Attachment뿐이어서 Attachment 없는 링크 Capture는 정책을 풀 길이 없었습니다. 클라우드 provider 하나뿐인 지금 그 분류는 한 번도 돌 수 없었습니다.
- url과 파일을 함께 가진 Capture(Android·iPad 공유가 만듦)는 파일을 허용해도 스냅샷 분류가 다시 돌지 않았습니다. 다시 돌리는 일이 놓아 준 Attachment의 Blob만 보았기 때문입니다.

**검토한 안:**
- A. Capture에 사용자 열 `cloud_policy`를 둔다.
- B. 스냅샷을 Attachment로 두고 그 정책을 바꾼다. D30이 버린 안이고, 스냅샷 Blob은 Capture로도 추적돼 min 때문에 풀리지 않습니다.
- C. Hub 로컬 표에 링크의 허용을 적는다. 상태의 주인이 둘이 됩니다(D1 위반).
- D. 승인 표로 보낸다. 동의는 정책을 넘지 못합니다(D8).
- E. 링크를 과목에 about으로 잇는다. about한 Capture는 분류 대상에서 빠집니다.
- 화면은 링크 전용 경로(`/captures/{id}/link/*`)도 검토했으나 경로가 둘로 갈라져 버렸습니다.

**결정:** A (오케스트레이터 결정 2026-12-18, #187 계약서).
- **자리 (결정 1):** Capture에 선택 열 `cloud_policy`를 둡니다. `x-owner: user`이고 Mutation `patch`로만 씁니다. 없으면 지금까지의 해석(about한 과목의 기본값 → 전역 기본 `local_only`)을 따릅니다. 선택 필드와 새 entity 값은 D20의 additive 변경이라 계약 버전을 올리지 않습니다.
- **Attachment가 있는 Capture (결정 2):** 실효값은 min(Attachment들, Capture 명시값)입니다. D8의 "모든 입력의 min" 그대로입니다. 이 열은 url과 파일을 함께 가진 Capture에서는 조이기만 하고, 허용은 Attachment 쪽에서 합니다. 그 min은 Capture의 파일 바이트, 가져온 페이지, 그것으로 만든 것에 모두 걸립니다(#187 Fix 1). 기본값은 파일 없는 링크에만 쓰고, 파일 있는 Capture의 기본값은 파일의 정책이 맡습니다. *(#195로 고침: "허용은 Attachment 쪽에서"는 명시값이 없을 때의 말입니다. 파일 있는 Capture도 명시값이 있으면 그 값이 patch 대상에 들고 같은 폼으로 바뀝니다(결정 5). 파일이 나중에 purge되어 파일 없는 Capture가 되면 남은 명시값이 과목 기본값보다 느슨할 수 있습니다. 사용자가 고른 값이기 때문입니다.)*
- **바꾸는 길 (결정 3):** `mutations.apply`(Hub 로컬 UI도 hub device로)와 D18의 필드별 CAS입니다. `from`은 저장된 값이고, 없으면 `null`입니다. 진 값은 ConflictRecord가 되고(D24), 열린 기록이 요구하는 더 엄격한 값은 정책 계산에서 이깁니다. 기록이 Capture의 값을 지우는 것(`to: null`)이면 그 기록은 파일 없는 링크에서는 그 링크의 기본값을 요구한 것으로 셉니다. 파일 있는 Capture에서는 더 엄격한 것을 요구하지 않습니다(#187 Fix 1). *(#228로 더함: 자기 값이 없는 링크가 따르는 과목 기본값도 그 과목의 열린 기록이 요구하는 더 엄격한 값을 셉니다(D8). 링크 자신의 명시값은 지금처럼 과목 기본값보다 앞섭니다.)* 기록의 해소(`conflict.resolve`)도 같은 열에 열립니다. `url`·`user_note` 같은 다른 열의 patch는 owner로 거절하고, delete·restore capture는 `unsupported_entity`(A4)입니다.
- **`commit.json`에는 넣지 않습니다 (결정 4):** 링크 정책을 고르는 클라이언트 화면이 없습니다. 필요해지면 Hub 먼저 순서로 더합니다.
- **화면 (결정 5):** Hub 로컬 Captures 화면의 같은 클라우드 전송 허용·막기 폼입니다. 바꾸는 대상(보유자)은 Capture의 Attachment들이고, 없으면 Capture 자신입니다. *(#195로 고침: 파일 있는 Capture도 명시값이 있으면 Capture 자신이 파일들 뒤에 보유자로 더해지고, 화면은 파일 줄 아래에 `Capture: <값> (명시값)`을 보입니다. 폼을 그린 뒤 그 명시값이 지워지면 보유자가 사라져 그 폼은 거절되고 다시 그리라고 답합니다.)* `capture_policy.holders_of`를 patch, 다시 돌리기, 결과 화면, 폼이 함께 써서 화면은 링크와 파일을 가리지 않습니다. 강의에 about인 Capture는 지금처럼 허용을 거절합니다(세션 화면에서 허용). *(#200으로 고침: 거절은 강의 입력 Capture(D36 (a))에만 합니다. 파일 없는 링크와 `web_snapshot`만 가진 Capture는 강의에 about이어도 이 폼으로 풉니다. 기본값일 때도, 막은 뒤에도 같습니다. 풀면 강의에 넣기 전에 계획되어 막혀 있던 스냅샷 job(`ocr.pdf`, `classify.inbox`)이 결정 6대로 다시 돌고, 그 `classify.inbox`는 보내는 것 없이 FAILED로 끝납니다(이미 분류된 Capture). 링크의 스냅샷이 세션 파일과 같은 바이트(D2)면 링크의 값이 그 파일의 min에 듭니다. 세션에 녹음이 없으면 노트가 그 파일을 기다리고, 링크를 풀면 그 min이 풀려 세션 화면에 "nothing it waits for is left"와 다시 만들기 폼이 뜹니다. 녹음이 있으면 노트는 그 파일 없이 쓰이고(파일 글은 보내지 않음), 링크를 풀면 다시 만들기 폼이 뜹니다("nothing it waits for is left"는 뜨지 않음). 어느 쪽이든 노트를 자동으로 다시 계획하지는 않습니다. url과 파일을 함께 가진 강의 Capture는 입력이 있으므로 그대로 세션 화면에서 풉니다.)* *(#203으로 더함: 그 Capture의 `web_snapshot` Attachment도 세션 화면의 같은 폼이 `링크 스냅샷: <값>` 줄로 풉니다. 녹음이 없는 세션에서 링크 값이 파일을 막고 있는 동안(노트 job 없음) 세션 화면은 정책 문장(D36 `HELD_BY_POLICY`)을 보이고, 링크를 풀면 위와 같이 "nothing it waits for is left"를 보입니다.)* *(#197로 고침: 세션 화면의 클라우드 처리 허용이 강의 Capture의 명시값도 파일과 같은 폼으로 풀고, 파일 줄 아래에 `Capture: <값> (명시값)`을 보입니다. 같은 세션에서 같은 바이트를 가진 강의 Capture들은 함께 풉니다.)* 전송 횟수 N은 스냅샷 Blob으로 셉니다. 다시 가져와 대체된 옛 스냅샷도 셉니다. url과 파일을 함께 가진 Capture를 막으면 답 화면이 그 페이지의 N도 따로 보입니다. 링크 Capture의 정책은 "명시값"(사용자가 정함)과 "기본값"(과목·전역 기본값)을 구분해 보입니다. 기본값으로 보이던 링크는 고른 값이 기본값과 같아도 명시값으로 저장합니다. 그래야 나중에 과목 기본값이 바뀌거나 링크가 다른 과목에 이어져도 사용자가 고른 값이 남습니다(#187 Fix 1).
- **다시 돌리기 (결정 6):** 허용하면 보유자의 Blob에 더해 그 Capture의 current `web_snapshot` content Blob에서 정책이 막은 `ocr.pdf`·`classify.inbox`도 다시 돕니다. url과 파일을 함께 가진 Capture의 결함도 이것으로 고칩니다. 스캔 PDF 링크는 쪽 읽기가 먼저 돌고, 끝나면 분류가 한 번 계획됩니다(#8 PR7b F2). 여전히 막히면 그 이유를 말합니다: Capture의 지금 값, 열린 충돌 기록이 요구하는 값, 같은 바이트를 가진 다른 Capture(D2). *(#195로 고침: 이유는 `policy.held_stricter` 한 곳에서 나오고 강의 세션 화면도 같은 것을 씁니다. "이 파일이 아직 X"와 "이 Capture 자신의 cloud_policy가 X(API로 정함)"를 가릅니다.)* *(#228로 더함: 링크가 따르는 과목 기본값을 열린 충돌이 조이고 있으면 기본값이 아니라 그 충돌을 이유로 말하고 Conflicts로 안내합니다. 저장된 기본값만으로도 막히면 충돌이 아니라 그 기본값을 말합니다. Captures 화면의 그 링크에는 `<값> (기본값, 과목 기본값의 열린 충돌)`이 보입니다. 충돌이 조이고 있는 동안에도 막기 폼은 보이고, 고르면 고른 값과 지금 적용되는 값 가운데 더 엄격한 쪽을 링크 자신의 값으로 저장하고 그렇게 말합니다. 버린 안: 이미 더 엄격하다고 저장하지 않기(충돌이 느슨하게 풀리면 사용자가 막은 링크가 나감), 고른 값을 그대로 저장하기(지금 적용되는 값보다 느슨해짐). 기본값으로 보이던 링크는 허용이든 막기든 고른 것을 늘 자신의 값으로 저장합니다. 자기 값을 보인 화면을 연 뒤 그 값이 지워진 링크는 CAS에 지므로, 요청이 충돌 기록으로 남아 링크를 조이고, 결과 화면과 Captures가 그 충돌이 링크를 지금 어떤 값으로 막고 있는지 말합니다. 허용한 값이 과목의 기본값보다 느슨하면 결과 화면이 그 기본값과, 링크가 자기 값을 계속 갖는다는 것을 말합니다.)* url과 파일을 함께 가진 Capture는 페이지 쪽 이유도 따로 말합니다. *(#197로 고정: Captures 화면은 보유자가 하나라도 풀리면 그 Capture가 덮는 Blob 전부(`covered`)를, 하나도 풀리지 않으면 current 스냅샷만 다시 판정하고, job마다 `why_held`가 가릅니다. 강의 세션 화면은 풀린 patch 대상의 Blob(풀린 Capture는 그 모든 입력 Blob)을 같은 식으로 다시 판정합니다.)* *(#203 Fix 1로 고침: 풀린 Capture의 명시값은 입력 Blob에 더해 그 Capture의 `web_snapshot` Attachment Blob도 다시 판정합니다.)* *(#203으로 더함: 세션 허용도 Target이 하나라도 풀린 Capture의 current 스냅샷 job을 같은 규칙으로 다시 돌리고, 여전히 막히면 `still_blocked`에 이유를 담습니다(D36 (a)).)*
- **복원 (결정 7):** 백업 뒤 Hub 로컬 UI에서 바꾼 값은 복원하면 잃습니다. D24가 받아들인 손실이고 Attachment 허용과 같습니다.

**결과:**
- 계약: `capture.json`에 `cloud_policy`, `mutation.json`의 entity enum과 `x-set-targets`(patch, conflict_resolve)에 Capture를 더했습니다(#187 PR1). Kotlin·Swift는 그 열을 보존합니다.
- Hub: `user_data.PATCHABLE`에 Capture, `policy`가 Capture의 명시값과 그 열린 기록을 정책 계산에 넣고, `capture_policy`가 보유자로 바꾸고 다시 돌립니다. Conflicts 화면은 Capture 기록을 url로 부릅니다.
- 허용한 링크는 Q&A(**Ask**)의 근거로도 그 페이지 글을 보낼 수 있습니다. 블록의 정책이 그 Capture의 정책이기 때문입니다.
- D8 "부착 위치", D24 "잃는 것", D36 PR7b의 링크 문장에 표시를 달았습니다.
- 범위 밖: D8 전역 기본값 변경, 로컬 provider 추가, Android·iPad의 링크 정책 화면, `commit.json` 멤버. *(#200으로 고침: 있던 "강의에 about인 링크의 허용"은 #200이 결정 5에 더해 뺐습니다.)*

## D39. 모바일 "할 일" 화면: 목록, 체크, 생성, 완료한 Item의 리마인더 (#117, 2026-12-18 ~ 2026-12-22)

**문제:** Android에서 날짜가 있는 Item을 목록으로 보고, 완료를 체크하고, 할 일·일정을 만드는 화면이 없었습니다. #10은 Hub 로컬 UI만, #3은 알림 예약만 맡았습니다. 완료한 Item의 리마인더도 Hub는 빼고 두 앱은 울려 세 클라이언트가 갈라져 있었습니다.

**결정** (오케스트레이터 결정 2026-12-18, #117 계약서. iPad 화면은 #176):
- **완료한 Item의 리마인더 (결정 1):** Android·iPad의 `AlarmPlanner`가 `progress`가 completed·cancelled(Wire `Agenda.DONE`)인 Item의 `fields.reminders`를 계획에서 뺍니다. 값은 지우지 않습니다. 쓰기 뒤 바로 다시 계획하므로 체크하면 곧 예약이 빠지고, 체크를 풀면 다시 걸립니다. D19를 보충합니다.
  - 버린 안: 울리게 둠(Hub와 어긋남), 완료할 때 reminders를 지움(되돌릴 값이 없음).
- **목록 (결정 3):** 창은 Seoul 오늘−14일 … 오늘+27일이고, 날짜에 놓는 것은 Wire `Agenda.entries`(공유 vector `fixtures/agenda/entries`, D35 agenda와 같은 역할 표)입니다. CLASS·SESSION은 뺍니다. 묶음은 지난 것(끝 < 오늘, 완료 아님) / 오늘 / 이번 주(내일 ~ 그 주 일요일) / 그 뒤 / 날짜 없음(`progress`가 있는 kind, 완료 아님)이고, entry는 처음 맞는 묶음 하나에만 놓습니다. 완료한 것은 오늘 ~ 그 뒤에서만 체크된 채 보입니다. *(D51로 더함: 거기 없는 완료 항목은 목록 끝의 접힌 "완료" 묶음에 있습니다)* 기기 시각·날짜·zone이 바뀌면 오늘을 곧바로 다시 셉니다.
  - 단점: Hub `/planner`에 없는 묶음 둘(지난 것, 날짜 없음)이 생깁니다. 모바일에는 검색이 없어 날짜 없는 할 일을 찾을 길이 따로 필요했습니다.
- **체크 (결정 4):** task·assignment·opportunity만 체크합니다. 체크는 `completed`이고, 바로 뒤의 "되돌리기"는 그 체크가 덮은 값으로 되돌립니다. *(#239, 2026-12-23. 전에는 행이 그린 값이었습니다. 두 앱의 규칙은 아래 결과에 있습니다.)* "바로 뒤"는 정한 시간 안이고, 목적지를 떠나거나 다음 체크를 하면 끝납니다. 화면 회전·Fold 접고 펴기는 목적지를 떠난 것이 아닙니다. 나중에 풀면 `planned`입니다. `seen`은 그린 값에서 시작해 저장할 때 정합니다(D18, 아래 결과). Item 화면의 진행 선택기는 6값이고 assignment·opportunity에는 "없음"도 있습니다.
  - 단점: 나중에 풀면 in_progress·blocked를 잃습니다. 정확한 값은 Item 화면의 선택기로 고칩니다.
- **편집 상태 (#117 PR4):** 입력 중인 것(마감, 리마인더, 생성 폼)은 목적지의 편집 상태이고 화면을 다시 만들어도 남습니다. Item 화면을 닫거나 다른 Item을 열면 사라집니다. *(D55로 바뀜: 적은 것이 있으면 Item 화면을 닫거나, 다른 Item을 열거나, 목적지를 떠나도 남습니다.)* 한 번에 한 폼이므로, 생성 폼이 열린 채 리마인더 알림이나 Inbox 카드로 Item을 열면 생성 폼이 끝나고 그 Item 화면이 보입니다(결정 8). *(D40으로 보충: 저장 중이 아니던 생성 폼은 다음 "새 항목"에서 쓰던 그대로 돌아옵니다.)* 첫 편집이 화면에 보이기 전에 두 번 눌러도 자기 쓰기와 충돌하지 않습니다: 뒤의 편집은 이 기기의 앞 쓰기 위에 갑니다(아래 결과의 `seen`).
  - 버린 안: 앞 쓰기가 보일 때까지 그 키의 컨트롤을 잠금. 무엇이 "보였는지"를 화면 밖에서 다시 지켜봐야 하고, 그동안 누른 것은 버려집니다.
- **생성 (결정 7):** task·event만, 한 번 또는 매주 반복으로 만듭니다.
  - 한 번 만드는 Item은 리마인더를 받습니다. task의 날짜·시각은 `due_at`(날짜만이면 종일), event는 `starts_at`입니다. 날짜 없는 task는 "날짜 없음" 묶음에 놓입니다.
  - event의 끝은 선택이고, Hub 단건 폼의 `ends_at`처럼 그 자신의 날짜와 시각입니다(끝 날짜를 비우면 시작한 날). 그래서 자정을 넘는 행사를 만들 수 있습니다. 끝은 시작과 같아도 되고 앞서면 거절합니다(item.json `x-range-order`, strict 아님). 종일 행사의 끝은 마지막 날이고 그날도 듭니다.
  - 폼은 고른 종류와 반복이 숨긴 칸을 보내지도, 저장을 막는 데 쓰지도 않습니다(`ItemCreate.shown`). 할 일은 끝이 없고, 반복은 한 번 만드는 날짜·시각·리마인더가 없습니다. 숨긴 값은 다시 고를 때를 위해 남습니다.
  - 시각은 HH:mm, 날짜는 yyyy-MM-dd를 엄격하게 읽습니다. "24:00"은 시각이 아닙니다(계약 `wall_time`, Hub 시각 칸과 같음). 느슨하게 읽으면 같은 날 00:00, 곧 하루 이른 시각이 되기 때문입니다. Item 화면의 마감·리마인더 입력도 같은 읽기를 씁니다.
  - 저장한 폼은 로컬 트랜잭션이 저장된 뒤에 닫힙니다. 저장의 끝은 그 저장을 누른 폼(폼 세대)에만 갑니다(#205). 저장이 실패하면(디스크 가득 참 등) 그 폼이 아직 열려 있으면 입력한 그대로 남고 그렇다고 말합니다. 그사이 닫혔으면(취소, 폼 안의 Back, 목적지 이동, Item 열기) 할 일 목록 맨 위와 지금 열린 생성 폼에 "닫은 새 항목 ‘첫 Item의 제목’ N개를 이 휴대폰에 저장하지 못했습니다. 다시 만드세요." 한 줄을 보이고, 새로 연 폼은 실패 없이 시작합니다. 이 줄은 "닫기"로만 끝납니다. 목적지 이동과 알림으로 Item 열기도 폼이 닫히는 길이라, 그 길이 줄을 지우면 알리기도 전에 사라지기 때문입니다. 앱 프로세스가 죽으면 이 줄도 사라지고, 두 번째 실패는 첫째를 덮어씁니다.
    - 버린 안: 실패한 입력을 다음 폼에 되살림. 위 편집 상태 규칙("목적지를 떠나거나 Item을 열면 사라진다")과 충돌하고, 일부러 취소한 폼이 되살아납니다. "다시 쓰기" 버튼도 같은 충돌에 범위가 커집니다. 조용히 버리면 잃은 데이터를 말하지 않습니다.
  - 저장하는 동안 그 폼의 칸은 잠깁니다. 모델이 입력을 무시하고 화면 칸도 꺼집니다. 저장되는 것은 누른 때의 입력이므로, 저장 뒤 닫히는 폼이 그사이 고친 것을 지우거나 저장된 것과 화면이 어긋나는 일이 없습니다. 잠금은 폼 세대별이라 그동안 새로 연 폼의 칸은 열려 있습니다. 저장은 한 번에 하나라 그 폼의 만들기는 앞 저장이 끝난 뒤에 눌립니다. 저장하는 동안 다시 누르면 아무것도 만들지 않습니다. 위 편집 상태의 버린 안(앞 쓰기가 보일 때까지 컨트롤 잠금)과 다른 이유: 그 안은 무엇이 보였는지 화면 밖에서 지켜봐야 했지만, 저장 중인지는 모델 자신의 상태라 기다릴 관찰이 없습니다.
    - 버린 안: 잠그지 않고, 커밋 뒤 입력이 바뀌었으면 닫지 않거나 저장한 칸만 지움. 저장된 Item과 화면의 폼이 어긋난 채 남고, 다시 누르면 거의 같은 Item이 하나 더 생깁니다.
  - 저장하는 동안의 취소는 막지 않습니다. 이미 시작한 로컬 저장은 끝나고 Item은 목록에 나타납니다. 폼이 닫히는 길이 여럿이라 모두 막을 수 없고, 그 구간은 로컬 트랜잭션 하나입니다.
  - Item 화면의 편집(진행, 리마인더, 마감)과 목록의 체크·되돌리기도 저장이 실패하면 앱이 멈추지 않습니다. 값은 그대로이고 그 화면에 "저장하지 못했습니다. 다시 누르세요."를 보이며, 다음 편집은 저장되지 않은 값이 아니라 있는 값 위에 갑니다. 입력하던 마감·리마인더는 그 쓰기가 저장된 뒤에야 닫히므로, 실패하면 입력이 그대로 남아 다시 누를 수 있습니다(#205 Fix 1). 저장 중인 마감 입력은 생성 폼처럼 그 쓰기가 끝날 때까지 잠깁니다. 칸과 저장이 꺼지고 취소는 켜져 있습니다. 저장되는 것은 누른 때의 입력이기 때문입니다(#205 Fix 2). Item이 그사이 이 기기에서 사라졌으면(다른 기기에서 휴지통으로) 전처럼 아무것도 쓰지 않고 말하지도 않습니다. epoch가 바뀌어(D24) 항목을 다시 받는 동안에 저장되려던 편집은 저장하지 못했다고 말하고, 마감 입력은 그대로 남아 다시 저장할 수 있습니다(#239).
  - 반복은 D35 Item 폼의 반복 그대로입니다. 시각 일정만 되고, 규칙은 Asia/Seoul의 `local_time_rule`이며, until은 필수입니다(첫 날과 같아도 됨). 끝 시각은 시작보다 뒤여야 하므로 반복은 자정을 넘지 못합니다(`local_time_rule` strict). 회차 수는 전개하기 전에 세어 200개까지입니다. 회차마다 Item 하나를 만들고 `starts_at`/`ends_at`에 씁니다(task도. agenda 역할 HAPPENS). 시리즈 연결은 없고 규칙은 저장하지 않으며, 반복 Item은 리마인더를 받지 않습니다. 회차는 Wire `occurrences`(공유 vector "local_time_rule 전개")로 셉니다.
  - 새 task의 `progress`는 `planned`입니다.
  - Item id와 Mutation id는 만들 때의 UUIDv4입니다. 다시 보낼 때 같은 id가 가므로 Hub 폼의 seed 파생 id가 없어도 duplicate로 판정됩니다. *(iPad의 폼은 창과 함께 나중에 돌아올 수 있어 파생합니다. 아래 결과의 iPad 항목.)* 반복의 N개는 로컬 트랜잭션 하나로 큐에 넣고 알림은 한 번 다시 계획합니다(`UserData.createAll`). 하나라도 거절되면 하나도 넣지 않습니다.
  - 큐에 넣기 전에 앱이 계약 규칙을 검사합니다(Campus 선례). 제목, 날짜(yyyy-MM-dd)·시각(HH:mm) 형식, 해 0001–9999, 리마인더 중복과 밀리초, 끝 ≥ 시작, 200개입니다. 그래서 Hub가 거절할 Mutation은 Outbox에 들어가지 않습니다.
  - 버린 안: `create`를 N번(N 트랜잭션, 중간에 실패하면 일부만 큐에 남음), 회차마다 리마인더를 instant로 바꿔 넣기(Hub와 의미가 갈라짐).
  - 단점: assignment·exam은 과목 선택기가 필요해 만들 수 없습니다. Hub 폼의 "건너뛴 시각으로 옮겨진 회차" 안내도 없습니다. Asia/Seoul은 1988년 뒤로 서머타임이 없어 그 안내가 필요한 회차는 1988년 이전뿐이고, 회차의 시각은 같은 Wire 전개라 Hub와 같습니다.

**결과:**
- Android: "할 일" 목적지의 목록·체크·되돌리기, Item 화면(진행·리마인더·마감 편집, #117 결정 6·9), 생성 폼, 리마인더 알림 → 그 Item 화면(결정 8). 사용자 동작은 `apps/android/README.md`에 있습니다.
  - `seen`은 `UserData.patch`의 트랜잭션 안, 한 곳에서 Outbox를 읽어 정합니다(#239, 2026-12-23). 규칙은 아래 iPad 항목의 `seen`과 같습니다. 화면이 그린 값에서 시작해, 그 뒤에 이 기기가 넣었고 거절되지도 그 키에서 충돌하지도 않은 쓰기를 따라가고, 다른 기기의 값은 따라가지 않습니다. 그린 값은 그때 이 기기의 마지막 Mutation과 그 값을 쓴 Mutation의 id를 함께 가집니다. 자리(`seq`)는 epoch가 바뀌면 달라지므로 쓰지 않습니다. "할 일"의 진행·리마인더·마감·체크·되돌리기와 학기·과목의 편집이 모두 이 길로 갑니다.
    - 화면 하나의 쓰기는 누른 순서대로 하나씩 저장합니다(모델마다 `Channel` 하나). 버린 안: `Mutex`(누른 순서를 지키지 않습니다), `limitedParallelism(1)`(순서가 누른 자리가 아니라 dispatcher에 기댑니다).
    - 리마인더를 더하거나 빼는 것과 마감에 딸려 옮기는 리마인더는 저장할 때 있는 배열로 셈합니다. 그래서 그려지기 전에 이어서 고친 것이 모두 남습니다. 마감 입력은 화면이 그린 값에서 시작하고, 칸에 보이는 것이 저장됩니다. 저장할 때 있는 값과 견주어 같으면 쓰지 않습니다. 그래서 11:00을 저장하고 그려지기 전에 다시 열어 보이는 10:00을 저장하면 10:00입니다. 건드리지 않은 마감은 초를 지킵니다.
    - 고른 값이 이미 있을 때의 규칙은 두 앱이 같습니다(#239, #259, 2026-12-23): **고른 값이 덮을 값과 같으면 쓰지 않되, 다른 기기의 값이 그 자리에 와 있거나 이 기기가 그 키에 마지막으로 쓴 것(화면이 그린 쓰기와 그 뒤의 쓰기 가운데 거절되지 않은 것)이 덮을 값을 쓴 그것이 아니면 그린 값 위에 보내고, 그 마지막 쓰기가 아직 답을 기다리며 같은 값을 쓰면 보내지 않습니다.** 고른 값이 그린 값과 같아도 보내고, Hub가 충돌로 남깁니다. 그래서 마지막에 고른 것은 Hub에 있거나 충돌 기록에 있고, 같은 것을 거듭 눌러도 하나만 나갑니다. "되돌리기"는 고른 것이 아니므로 이 규칙 밖입니다. 그린 뒤로 이 기기의 쓰기가 없는데 보이는 값을 다시 고른 것은 선택으로 치지 않습니다. 앱을 다시 열면 iPad는 그 전의 쓰기를 세지 않습니다(메모리에만 있습니다). Android는 다시 그린 쓰기를 Outbox에서 찾아 셉니다. 어느 쪽이든 진 값은 충돌 기록에 있습니다. 앞의 것이 거절되기만 했으면 다른 기기의 값이 막은 것이 아니므로 보내지 않습니다.
      - 버린 안: 고른 값을 늘 보내기. 보이는 값을 다시 누를 때마다 Mutation이 쌓입니다.
    - "되돌리기"는 체크가 덮은 이 기기의 쓰기가 서 있으면 그 값, 아니면 그것이 없을 때의 값으로 되돌립니다. 그 체크의 `mutation_id`에 온 답만 봅니다. 저장되지 않았거나, 충돌했거나, 거절된 체크에는 "되돌리기"가 없습니다. 휴지통의 항목이라 충돌 기록을 남긴 거절도 거절입니다.
    - iPad와 다른 것: 체크한 뒤 그 항목의 진행을 고르면 "되돌리기"가 끝나고, 그 진행이 저장되지 않거나 거절되어도 다시 나오지 않습니다. iPad는 다시 보입니다. 다른 기기의 값이 체크 위에 그려져도 그것만으로는 사라지지 않습니다. 그때 누른 되돌리기는 Hub가 충돌로 남깁니다. 다만 다른 기기가 그 뒤 체크와 같은 값(완료)으로 다시 돌려놓았으면(A→B→A) 받아들여집니다. Android는 한 창의 10초짜리 줄이라 더 지켜보지 않습니다. 마감 입력은 iPad에서는 그려지지 않은 앞의 저장이 있으면 그 값에서 시작하고, Android에서는 보이는 값에서 시작합니다. 옆에 보이는 마감과 칸이 다르지 않게 하기 위해서입니다.
    - 한계: 누른 뒤 저장을 기다리는 쓰기는 메모리에만 있습니다. 그사이 앱 프로세스가 죽으면 사라지고, 다시 연 화면은 저장된 값을 보이며 따로 알리지 않습니다. 기다리는 것은 앞에 누른 쓰기들의 로컬 트랜잭션과, 저장 뒤에 이어지는 알림 다시 계획입니다.
    - 한계: 아래 iPad 항목의 한계 가운데 둘이 함께 Outbox에 있을 때 앞의 것이 거절되는 것, 함께 옮긴 리마인더가 마감을 되돌려도 남는 것, A→B→A는 Android에도 있습니다. 첫째 것에서 뒤의 쓰기가 옛 값으로 되돌리는 것이면 충돌 없이 받아들여지지만, 그보다 앞서 그린 화면에서 누른 편집은 자기 쓰기와 충돌할 수 있습니다. 고른 값은 충돌 기록에 남습니다. iPad에는 이 뒤의 것이 없습니다. 앞의 쓰기를 값이 아니라 누른 차례로 찾기 때문입니다.
      - 버린 안: Android에서 답이 온 쓰기도 거절된 쓰기 밑의 값으로 따라가기. 무작위 순서 14,000개에서 자기 충돌이 10개 줄지만, 거절된 이 기기의 값과 같은 값을 다른 기기가 쓰고 이 기기가 그 위에 쓴 뒤 그 값을 보지 못한 옛 화면에서 고르면, 고른 것이 충돌 없이 들어갑니다. 거절이 없었으면 충돌로 남는 순서라, 결과가 값의 우연에 걸립니다(#259).
- iPad(#176): "할 일"의 목록·체크·되돌리기, Item 화면(진행·리마인더·마감 편집), 생성 폼이 들어갔습니다. 아래에 적은 것 말고는 Android와 같은 규칙입니다. 사용자 동작은 `apps/ipados/README.md`에 있습니다.
  - 날짜와 시각은 글자가 아니라 Asia/Seoul의 `DatePicker`로 고릅니다. 그래서 형식이 틀려 거절되는 입력이 없습니다. 이 입력은 분까지만 돌려주므로 "그대로"를 분으로 비교합니다. 그래서 건드리지 않은 마감은 초와 밀리초를 지키고 아무것도 쓰지 않습니다.
  - 고치던 것은 창마다 따로이고, 고친 내용이 있으면 "할 일"을 떠나도 사라지지 않습니다(D37 "저장하지 않은 글이 있는 창").
  - `seen`은 누를 때가 아니라 저장할 때 정합니다. 화면이 보여 준 값에서 시작해, 그 뒤에 이 기기가 저장했고 Hub가 받지 않았다고 답하지 않은 쓰기(다른 창의 것도)를 따라간 값입니다. 받지 않았다는 답은 거절(휴지통의 항목이라 충돌 기록을 남긴 거절과, Hub가 묶음을 통째로 거절해 치워 둔 것도)과, 그 키에 다른 기기의 값을 둔 충돌입니다. 다른 기기가 쓴 값은 따라가지 않으므로 충돌로 남습니다(D18). 어느 것이 이 기기의 쓰기인지는 값이 아니라 쓴 차례로 가립니다. 거절된 이 기기의 값과 우연히 같은 다른 기기의 값을 이 기기의 것으로 여기지 않기 위해서입니다.
    - 고른 값이 이미 있을 때의 규칙은 위 Android 항목의 것과 같습니다(#259). 옮겼다가 되돌린 마감에도 그대로 듭니다. 다만 iPad는 마감 입력을 처음 보인 값 그대로 저장하면 아무것도 보내지 않습니다.
    - Hub를 백업에서 복원해(D24) 이미 답한 쓰기가 다시 나가면, 그 쓰기는 답이 다시 올 때까지 받아들여진 것으로 셉니다.
    - 한계: 두 쓰기가 함께 Outbox에 있을 때 앞의 것이 거절되면, 뒤의 것은 이미 정한 `seen`으로 나가 다른 기기가 없어도 충돌이 됩니다. 값은 충돌 기록에 남습니다.
    - 한계: 마감을 옮기며 리마인더도 함께 옮겼는데 Hub가 리마인더만 받고 마감은 충돌로 답했으면, 그 마감을 되돌려 저장해도 리마인더는 저장된 그대로 남습니다. 다른 기기가 같은 때에 마감을 고쳤을 때만 생기고, 알리지 않습니다.
    - 한계: 다른 기기의 값이 A→B→A로 돌아오면 값으로는 구별하지 못해, 그사이를 보지 못한 쓰기도 그대로 들어갑니다(D18의 비교가 값이기 때문입니다).
    - 한계: Hub를 백업에서 복원한 뒤 다시 나간 쓰기와 아직 저장을 기다리는 체크가 겹치면, 그 사이에 고른 진행을 보내지 않고 알리지도 않는 순서가 있습니다. 화면에 보이는 값이 이 기기의 다른 쓰기일 때입니다. 리뷰의 모델에서 지금 그려진 행만 누른 무작위 순서 3만 개 가운데 한 번 나왔습니다. 화면이 바뀌기 직전의 옛 행까지 누르게 한 9천 개에서는 고른 진행이 사라진 것이 25번이고, 그 원인은 넷만 확인했습니다.
  - "되돌리기"는 행이 그린 값이 아니라 그 체크가 저장될 때 이 기기에 있던 값으로 되돌립니다(2026-12-23). 행이 아직 그리지 못한 선택이 체크 앞에 있으면 그 선택이 돌아옵니다. 그 선택을 Hub가 거절했으면 그 앞의 값입니다. 이 기기가 그 항목의 진행에 마지막으로 한 일이 그 체크일 때만, 그 체크를 누른 창 하나에만 보입니다(2026-12-23). 어느 창에서든 그 뒤에 그 항목을 체크하거나 풀거나 진행을 고르면(같은 값이어도) 사라지고, Hub가 그 체크에 충돌로 답하거나 다른 기기의 값이 그 체크 위에 그려져도 사라집니다. 보이는 동안 누른 되돌리기는 저장되기 전에 그런 값이 와도 나가고, Hub가 충돌로 남깁니다. 그 뒤에 한 것이 저장되지 않았거나 Hub가 거절했으면, 체크가 다시 마지막 일이라 정한 시간 안에는 다시 보입니다.
    - 버린 안: 행이 그린 값으로 되돌리고 그렇다고 적기. "막힘"을 고르고 체크했다가 되돌리면 고른 것이 말없이 사라집니다.
    - 버린 안: 다른 창이 그 뒤에 체크하거나 푼 것을 한계로 적고 처음 창의 줄을 남기기. 드문 순서에서 다른 기기의 값을 충돌 없이 덮습니다.
  - 생성 폼은 창마다 하나입니다. 적은 것이 있으면 "할 일"을 떠나거나 Item을 열어도 남고, 닫을 때 버릴지 묻습니다. 리마인더의 Item은 폼이 닫힐 때까지 기다립니다(D37 "저장하지 않은 글이 있는 창"). 적은 것이 없는 폼은 그때 닫힙니다. 시작을 옮기면 끝도 같은 길이로 따라갑니다. 반복의 끝 시각은 그날 23:59까지만 보이지만, 늦춘 시작을 되돌리면 끝도 제자리로 돌아옵니다. 반복의 첫 날을 마지막 날 뒤로 옮기면 마지막 날도 그날이 됩니다.
  - 폼을 닫은 뒤에 저장이 실패하면 모든 창의 목록 맨 위에 그 항목의 줄이 보이고, "다시 열기"로 적은 그대로 다시 엽니다. 실패한 것마다 줄이 하나이고, 다시 열거나 "버리기"를 누를 때까지 남습니다. 앱 프로세스가 끝나면 사라지고, 줄이 그렇다고 말합니다. 위 "버린 안: 실패한 입력을 다음 폼에 되살림"의 까닭은 여기에 걸리지 않습니다. 사용자가 그 줄을 눌러야만 열리고, iPad의 폼은 목적지를 떠나도 사라지지 않는 것이기 때문입니다.
  - 시스템이 창을 닫거나 앱을 끝내도, 적던 폼은 그 창의 `SceneStorage`에 남아 창이 다시 만들어질 때 적은 그대로 돌아옵니다. 그 폼의 Item이 하나라도 Outbox나 이 기기에 있으면 이미 만든 폼입니다. 내용이 그대로이면 닫히고, 다르면 아래처럼 그렇다고 말합니다. 저장하던 중이었는데 어느 쪽에도 없으면 "저장하지 못했습니다"로 돌아옵니다. 이 빌드가 읽지 못하는 폼은 목록에서 한 번 알립니다. 한 번 보인 뒤에는 앱이 바로 끝나도 다시 알리지 않습니다. 항목 화면이 목록을 덮고 있으면 보인 것으로 치지 않습니다.
  - **폼 하나는 Item을 한 번만 만듭니다** (2026-12-23). 폼은 처음부터 seed를 가지고, Item id는 seed와 순서에서 파생합니다(D4). 그래서 언제, 어느 창에서 다시 저장해도 같은 Item입니다. 다시 연 "저장하지 못한 폼"도 같은 seed입니다.
    - **폼이 한 번 만든 것은 그 폼으로 고치지 않습니다** (2026-12-23). 그 폼의 Item이 하나라도 Outbox(Hub가 무엇이라 답했든)나 이 기기에 있으면, 같은 내용은 저장된 것으로 닫고 다른 내용은 하나도 보내지 않습니다. 폼은 적은 그대로 남아 "이미 저장한 항목이라 지금 적은 것은 저장하지 않았습니다. Hub의 Item 화면에서 고치세요."라고 말하고, 사용자가 버려서 닫습니다. 한계: 종류, 반복의 요일과 기간은 그 화면에서도 고칠 수 없어 지우고 새로 만들고, Hub가 거절한 것은 그 화면에 없어 "확인 필요"에서 버리고 새로 만듭니다.
    - Mutation id는 seed와 순서에 내용까지 넣어 파생합니다. 이 기기는 그것으로 지금 적은 것이 폼이 만든 것과 같은지 가립니다. 이 기기에 아무 자취가 없어 다시 나갈 때에도, Hub는 아는 Mutation id에는 내용을 보지 않고 `duplicate`로 답하므로 내용을 넣어야 고친 것이 말없이 버려지지 않습니다.
    - 버린 안: 앞의 저장이 됐는지를 Hub의 `id_reuse`에 맡기기(이 PR의 둘째 안). 반복은 날마다 id가 따로라 이미 만든 날만 거절되고 나머지는 만들어집니다. 월요일 다섯을 월·수로 고치면 열하나가 되고 사흘이 둘씩입니다. 줄인 반복은 아무것도 나가지 않은 채 저장된 듯 닫힙니다.
    - 버린 안: 달라진 것만 보내기, 고친 폼에 새 seed를 주기. 둘 다 같은 일정이 둘이 됩니다.
    - 한계: Outbox가 답을 잊은 뒤(60일)에는 무엇으로 만들었는지 견줄 수 없어, 고치지 않은 폼도 같은 말을 합니다.
    - 한계: 이 기기에 자취가 하나도 없으면 고친 폼도 나갑니다. 60일이 지나고 만든 항목이 모두 영구 삭제되었거나, 60일이 지난 뒤 Hub를 복원하고 아직 다시 받기 전입니다. 그때는 Hub가 아는 Item만 하나씩 거절합니다.
    - 버린 안: Outbox의 행을 60일보다 오래 두기, 폼에 시각을 적어 오래된 폼을 버리기(둘 다 한계를 옮길 뿐입니다). 첫 Mutation의 id만 고정하기(이 PR의 처음 안. Outbox가 답을 잊은 뒤나 앱이 다시 시작한 뒤 다른 창에서 두 번째 Item이 생깁니다).
    - 받아들인 것: 한 창에서 실패한 폼을 다른 창에서 "버리기"로 버린 뒤 앱이 끝나면, 처음 창이 다시 만들어질 때 그 폼이 돌아올 수 있습니다. 다시 버리면 되고, 두 번 만들어지지 않습니다.
    - 버린 안: 폼을 store에 두기(클라이언트 DDL은 계약 파일이라 이 화면만의 표를 더하지 않습니다), 노트처럼 사라지게 두기(시스템이 언제 창을 닫는지 사용자는 모릅니다).
    - 단점: 적던 제목이 앱의 데이터 폴더 밖, 시스템이 창마다 두는 상태에 있습니다. 저장하거나 버리면 지웁니다.
- 실기기에서만 볼 수 있는 확인(알림, 회전·Fold)은 [사내] #53입니다.
- 범위 밖: Android 충돌 해소 화면, 제목 편집·삭제, 종일↔시각 전환(Hub Item 화면).

## D40. Android 적응형 화면: 배치, 두 칸, 접고 펴기 (#15, 2026-12-18 ~ 2026-12-22)

**문제:** 앱은 창의 크기와 상관없이 스크롤되는 탭 한 줄과 한 칸이었고, 연결 화면에서 열렸습니다. 펼친 화면은 비었고, 접고 펴면 적던 것 일부가 사라졌습니다.

**결정** (오케스트레이터 결정, #15 계약서. iPad는 #178). 사용자가 보는 동작은 `apps/android/README.md`의 "화면 배치"에 있습니다. 여기서 "목적지"는 바와 Rail의 항목이고 "칸"은 한 목적지 안의 나란한 영역(pane)입니다.
- **배치를 정하는 곳 (결정 1):** 순수 함수 `AppLayout.of(...)` 하나가 `currentWindowAdaptiveInfo()`의 창 class와 자세로 정합니다. 화면은 `AppLayout` 값만 받고, 창의 class와 자세를 따로 묻지 않습니다. 홈과 수집은 자기 자리에 남은 높이만 재어 "녹음 시작"과 목록의 자리를 정합니다. 기기 이름과 비율은 쓰지 않습니다.
- **바, Rail, 두 칸 (결정 2):** Material의 `navigationSuiteType`을 그대로 씁니다. 폭이 Compact이거나 높이가 Compact이거나 tabletop이면 하단 바와 한 칸입니다. 그 밖에는 Rail과 두 칸까지입니다. Android에는 세 번째 칸에 둘 내용이 없습니다.
- **목적지 (결정 3, 16):** 하단 바는 홈, 녹음, 수집, 할 일, Inbox 다섯이고, 강의(#179, D43), 카드 복습(#66), 학기·과목, 연결, 설정은 위쪽의 "더보기"에 있습니다. Rail은 모두 보입니다. 새 목적지는 Rail과 "더보기"에 둡니다.
  - 버린 안: 녹음을 홈 버튼과 알림으로만 열기(일시정지와 복구 목록이 멀어짐). 바에 여섯 칸(글씨 배율 2.0에서 라벨이 넘침). 큰 글씨에서 아이콘만 보이기.
  - 단점: 좁은 창에서 강의, 카드 복습, 학기·과목, 연결, 설정이 덜 보입니다.
- **시작 화면 (결정 4):** 홈입니다. 연결 전이면 "Hub에 연결" 카드가 있습니다. 알림은 전처럼 녹음과 할 일을 엽니다.
- **홈 (결정 5, 17, 18):** 강의는 과목 일정의 회차로, 할 일의 수와 목록은 "할 일" 모델의 목록으로 셉니다. "보낼 수집"은 봉인되었고 pending·uploading·retry_wait인 Capture이고, needs_attention은 "확인 필요"로 따로 셉니다. 두 칸에서는 왼쪽에 다음 강의와 오늘 강의, 오른쪽에 빠른 실행, 수, 할 일 목록이 있습니다.
  - 열린 Capture(녹음 중)는 "보낼 수집"에 세지 않습니다. commit은 봉인 뒤에만 나가고 녹음은 따로 보입니다. 버린 안: 전송 상태만 보고 세기.
  - 겹친 강의는 가장 늦게 시작한 것을 보입니다.
  - "진행 중 전송"은 보낼 수집의 수와 상태 줄로 보입니다.
  - 할 일의 줄은 읽기 전용이고, 누르면 할 일에서 그 Item을 엽니다. 체크를 두면 "되돌리기"가 끝나는 "떠남"을 목적지 둘에 걸쳐 다시 정해야 합니다. 단점: 체크에 한 번 더 누릅니다.
  - "녹음 시작"은 그 과목으로 바로 시작하고, 한 칸에서는 바 바로 위에 고정됩니다. 목록이 스크롤할 자리가 모자란 낮은 창에서는 목록 안에 놓입니다. 단점: 복구 목록을 거치지 않습니다. 버린 안: 과목만 고르고 녹음 목적지로 가기.
  - 권한 창이 떠 있는 동안 프로세스가 죽으면 녹음을 저절로 시작하지 않습니다. 녹음은 사용자가 시작합니다. 버린 안: 누른 것을 저장해 두었다가 시작하기.
  - 버린 안: 프로토타입의 "AI에게 질문"과 "정리된 자료 수"(모바일에 바탕이 없음).
- **빠른 기록 (결정 6):** 글을 `origin=manual`, `user_note`만 있는 Capture로 한 트랜잭션에서 열고 봉인합니다. 빈 글은 거부합니다. `note` Item이 아닙니다.
  - 단점: Hub는 `user_note`를 보여 주기만 하고 검색하거나 분류하지 않습니다.
- **강의 상세 (결정 7):** 자료와 AI 노트를 나란히 보는 화면은 #179(D43)입니다. 여기는 자료 목록과 뷰어까지입니다.
- **접고 펴기 (결정 8):** Activity를 다시 만들고, 상태가 거기서 살아남게 합니다. 버린 안: `configChanges`(기억한 `ImageCapture`의 회전이 낡고, 다른 변경에는 어차피 다시 만들어짐). 단점: 펼치는 순간의 촬영이 실패할 수 있습니다. 예외: 키보드가 붙고 떨어지는 것(`keyboard`, `keyboardHidden`, `navigation`)으로는 다시 만들지 않습니다. 카메라의 회전과 상관없고, 다시 만들면 포커스를 잃습니다(D59).
- **연 것과 적던 것의 주인 (결정 9, 10):** 모델입니다. 목록은 누른 것을 밖에 알리기만 하고, 같은 상태를 한 칸이면 목록이나 연 것으로, 두 칸이면 둘 다로 그립니다. 모델에 올리지 않은 화면 상태는 `AppShell`과 `Panes`의 고정된 자리에 있어, 바와 Rail, 칸 수가 바뀌어도 남습니다. launcher는 칸의 분기보다 위에 있습니다.
  - 버린 안: `ListDetailPaneScaffold`의 navigator(주인이 둘이 됨).
- **두 칸의 모양 (결정 14):** 원시 composable `Panes` 하나입니다. 반씩이고, 창을 좌우로 가르는 힌지가 있으면 거기서 갈라집니다. 힌지가 어느 쪽이든 200dp보다 좁게 남기면 넓은 쪽에 한 칸만 둡니다. 200dp는 가장 좁은 두 칸 창(600dp)을 가운데에서 접었을 때 첫 칸에 남는 204dp가 글씨 배율 2.0에서 목적지를 담는 것에서 왔습니다.
- **상태 줄 (결정 11):** 녹음 중, 화면 잠금 없음, 보낼 수집의 수를 모든 목적지 위에 둡니다. 줄을 내려 두었어도 맨 위에서 새로 시작된 줄(녹음 중 등)은 보이는 자리로 오고, 그 아래에서 시작된 줄은 자리를 옮기지 않습니다. 목적지의 목록 위에 있는 알림 줄은 어디에서 시작하든 보이는 자리로 옵니다.
- **접근성 (결정 12):** 누르는 것은 48dp이고 서로 겹치지 않으며, 글씨 배율 2.0에서 모든 목적지에 닿고 라벨이 잘리지 않습니다. 시험이 지킵니다.
  - 잘린 라벨은 Robolectric의 native graphics에서만 보입니다(15-Q15). legacy graphics는 글자 폭이 1px이라 넘쳐도 통과합니다. `hasVisualOverflow`는 늘 참이라 `didExceedMaxLines`와 높이로 봅니다. 그래서 이 기준을 "닿음"으로 낮추지 않았습니다.
- **실기기 확인 (결정 13):** [사내] #53입니다. 아래 한계의 끝에 적습니다.
- **할 일의 새 항목 폼 (결정 15):** 폼이 열려 있으면 연 Item은 없고, Item을 열면 폼이 닫힙니다. 쓰던 폼은 버리지 않고, 다음 "새 항목"에서 그대로 돌아옵니다. 취소와 뒤로 가기는 버립니다. *(D55로 바뀜: 취소만 버립니다. 뒤로 가기와 다른 목적지로 가기는 남깁니다.)* 저장 중이던 폼은 돌아오지 않고, 저장에 실패하면 줄로 알립니다.
  - 버린 안: 행을 누르면 폼을 버리기(한 번 잘못 눌러 말없이 잃음), 확인 대화상자, 폼이 목적지 전체를 덮기.
- **뒤로 가기 (결정 19):** 연 것을 닫고, 연 것이 없으면 앱을 나갑니다. 단점: 홈으로 돌아가지 않습니다.
- **Activity는 하나 (PR #230):** `MainActivity`는 `singleTop`입니다. 둘이 같은 모델을 그리면 하나가 저장한 옛 상태가 다른 하나를 덮습니다. 버린 안: Intent마다 플래그(다음 Intent가 빠뜨림).
- **되살리기:** 저장된 상태는 프로세스마다 한 번만 되살립니다. 살아 있는 모델이 더 새것이기 때문입니다.
- **Inbox와 학기·과목에서 적던 것:** 뒤로 가기와 "취소"는 버리고, 다른 행, 다른 목적지, 접고 펴기는 남깁니다. *(D55로 바뀜: 뒤로 가기도 남깁니다.)*
  - 고친 것이 남은 카드에는 "수락"을 두지 않습니다. 고친 것이 빠진 채 나가지 않게 합니다.
  - 저장하는 중에 프로세스가 끝난 수락은 Outbox로 가립니다. 누른 뒤에 들어간 그 제안의 Mutation이 있으면 저장된 것이고, 없는데 카드가 결정되어 있으면 다른 기기의 결정이므로 적은 것과 함께 알립니다.
  - Hub를 다시 읽는 동안(D24) 없는 것은 지워졌다고 하지 않습니다. 그동안 적던 것은 뒤로 가기로 버려지지 않고, 목록 위의 줄에서 열거나 버립니다. 동기화가 멈춘 기기에서는 이 줄이 버리는 길입니다.
  - 학기가 지워진 과목은 다른 학기나 "없음"을 고를 때까지 저장하지 않습니다. 프로세스가 시작된 뒤 pull이 한 번도 끝나지 않았으면, 여기서 지운 학기만 지워졌다고 합니다. Hub를 처음부터 다시 읽는 동안에는 어느 학기도 지워졌다고 하지 않고 저장과 삭제를 막습니다.
- **자료:** 원본을 저장하는 동안에는 다른 자료를 열지 않습니다.

**알려진 한계:**
- 열린 Item에 적던 마감과 리마인더는 다른 행을 누르면 사라집니다.
- 날짜 고르기와 확인 대화상자에서 확인하지 않은 값은 접으면 사라집니다.
- 빠른 기록, 새 항목, 학기·과목의 폼은 프로세스가 죽으면 사라집니다. Inbox에서 적던 것은 남습니다.
- Hub가 거절한 수락에서 고친 글은 되살리지 않고, 남지 않았다고 말합니다.
- 저장하는 중에 프로세스가 끝난 "항목으로 만들기"는, 그 수집이 그사이 분류되었으면 저장되었는지 가리지 않고 끝냅니다. Outbox에는 Hub가 아직 답하지 않은 근거 관계만 보이기 때문입니다.
- 앱을 켠 뒤 pull이 끝나기 전에는, 앞선 실행에서 오프라인으로 지운 학기를 지워졌다고 하지 않습니다. Hub를 처음부터 다시 읽는 중이 아니면 그동안 그 학기를 고른 과목을 저장할 수 있습니다. *(D51로 대체됨: 휴대폰은 받아 오지 않으므로 늘 다 읽은 것입니다)*
- 대화상자, 하단 바, "더보기"는 힌지를 가로지를 수 있습니다(결정 2의 예외).
- 다시 만든 화면의 첫 프레임은 힌지를 모른 채 그려질 수 있습니다. 상태는 잃지 않습니다.
- `DeviceLink.keep`·`reissue`는 저장한 뒤 pass를 요청하므로, WorkManager가 실패하면 이미 된 연결이 실패로 보일 수 있습니다. 추론이고 재현하지 않았습니다.
- 다음은 CI가 보지 못합니다. [사내] #53에서 봅니다: 실제 Fold8에서 접고 펴기와 한 손 조작, 힌지, TalkBack, 실제 한글 키보드, 프로세스가 종료된 뒤의 알림, 좁은 칸의 가독성, 약 340dp 폭에서 `Inbox` 라벨의 여유(계산으로 약 3px).

## D41. 카드와 복습 기록을 Hub가 저장하는 법 (#66, 2026-12-22)

**문제:** 플래시카드의 복습은 여러 기기에서 오프라인으로 일어납니다. 복습 상태를 카드의 field로 두면 두 기기의 복습이 충돌하는데 Android에는 충돌을 풀 화면이 없습니다. 그리고 근거가 지워질 때 표시하는 일과 purge 확인이 `note`에만 걸려 있어, 같은 식으로 fork한 카드는 빠졌습니다.

**검토한 안:**
- A. `fields.srs`를 필드별 CAS로 고친다. 두 기기의 복습이 충돌하고 이력이 남지 않습니다.
- B. 복습마다 새 엔터티 `recall`을 만들고 일정은 저장하지 않고 계산한다.

**결정:** B (오케스트레이터 결정 2026-12-22, #66 계약서).
- **복습 기록 (결정 2):** `recall {id, item_id, rating, at}`은 만들기만 합니다. 고치거나 지우는 op가 없어 충돌이 생기지 않고, 재전송과 복원 뒤의 재송신(D24)에 멱등입니다. Hub 표는 `recalls`이고 다른 엔터티처럼 변경 피드에 나갑니다.
- **카드 모양 (결정 5):** 앞면은 `title`, 해설은 `body`, 객관식은 `fields.mcq`입니다. 과목은 선택입니다. `quiz` kind는 두지 않습니다.
- **다음 복습일:** 저장하지 않고 계약의 srs vector대로 계산합니다(HARNESS). 그래서 agenda와 검색에는 나오지 않습니다. 사용자가 카드에 직접 준 날짜는 다른 Item처럼 나옵니다.
- **카드가 없을 때 (결정 6):** 휴지통에 있는 카드의 recall은 받습니다. 카드를 되돌리면 기록이 온전해야 하기 때문입니다. 만료되거나 purge된 카드, 처음부터 없는 id, 카드가 아닌 Item이면 `link_target_missing`입니다. 카드가 휴지통에서 만료되거나 purge로 지워지면 그 recall도 같은 트랜잭션에서 tombstone이 됩니다. 만료의 감사 기록은 그 id를 `recall_ids`에 남깁니다.
- **앞선 시계:** `at`이 Hub 시계보다 24시간 넘게 앞선 recall은 `rejected{schema}`입니다. 정확히 24시간은 받고, 과거 쪽에는 한계가 없습니다(오프라인이 길었을 수 있음). 시계가 앞선 기기의 기록 하나가 그 날짜까지 카드를 잠그는데, recall을 지우는 op가 없기 때문입니다.
  - 거절 이유는 새 값을 더하지 않고 `schema`를 씁니다. 닫힌 enum에 값을 더하면 옛 클라이언트가 결과를 읽지 못합니다.
  - 버린 안: 계산할 때 미래 기록을 건너뛰기. 읽는 기기의 시계에 따라 일정이 달라집니다. *(D51로 대체됨: 휴대폰은 모레부터의 기록을 그날이 올 때까지 세지 않습니다. 기록을 만들고 읽는 기기가 하나라 시계가 둘이 아닙니다)*
  - 단점: 시계가 하루 넘게 앞선 기기의 복습은 잃습니다. Hub는 거절을 `mutation_id`로 기억하므로 시계를 고쳐도 같은 Mutation은 받지 않습니다. Hub 시계가 하루 넘게 늦어도 올바른 복습이 거절됩니다.
- **판정 순서:** 같은 id를 이미 만들었는지를 먼저 봅니다. 그래서 저장된 기록의 재전송은 카드가 지워졌거나 Hub 시계가 뒤로 갔어도 `applied`이고 아무것도 쓰지 않습니다.
- **purge (결정 7):** `fields.forked_from_artifact`가 있는 Item이면 kind를 가리지 않고 fork입니다. 카드도 확인 화면의 "같이 지울까요?" 목록에 나오고, 남기면 `evidence_purged_at`이 찍힙니다. purge 뒤에 오프라인에서 만든 카드가 와도 찍힙니다. Item 화면의 "새 버전 있음"도 카드에 나옵니다. D21 E16의 fork Note 규칙을 넓힌 것입니다.
- **어느 문제의 카드인가 (#236 결정 2–4, 오케스트레이터 결정 2026-12-23):** 카드는 `fields.forked_from_block`에 노트의 block id를 적습니다. 카드가 휴지통 밖에 있고 그 블록과 같은 질문(선택지와 정답 포함)의 블록이면 "이미 만듦"입니다. 카드를 고쳐도 field는 그대로라, 어느 기기에서나 같은 답이 나옵니다.
  - 규칙은 계약의 cards vector가 정하고(HARNESS) Hub, Kotlin, Swift가 같은 vector를 돌립니다. Hub의 `cards.data_of`와 `cards.made_of`가 참조 구현입니다.
  - 이 field가 없는 카드(전에 만든 것)는 지금의 질문으로 봅니다. Hub는 그 전에 `created_content`(처음 만든 내용의 해시)와 견줍니다. 해시는 field를 뺀 data로 내므로, 고친 옛 카드도 Hub에서는 전처럼 "이미 만듦"입니다. 클라이언트는 그 해시가 없어, 고친 옛 카드를 "아직"으로 볼 수 있습니다.
  - purge는 이 field를 보지 않습니다. 카드를 남기면 `forked_from_artifact`처럼 그대로 둡니다. 어느 폼과 Item 화면도 그리지 않습니다.
  - `forked_from_artifact` 없이 `forked_from_block`만 있는 카드도 받습니다. patch는 키마다 따로 판정하고(D18), 옆의 field들도 모르는 id를 받기 때문입니다. 그런 카드는 어느 노트의 카드도 아닙니다.
  - 버린 안: 클라이언트도 지금의 질문만 보기(고친 카드를 또 권함), `created_content`를 피드로 보내기(새 엔터티가 필요함).
- **기간 요약 (결정 9):** 과목과 날짜 범위의 요약은 Ask(D27)처럼 요청할 때 만들고 저장하지 않습니다. gateway 호출, 인용, 예산 승인, "Note로 저장"은 Ask의 코드를 같이 씁니다.
  - 입력은 휴지통 밖 세션의 current `lecture_note`입니다. 정책이 막는 노트는 빼고 수만 보입니다.
  - 상한은 `SUMMARY_PROMPT_CHARS`(120,000자)이고 **측정하지 않은 값**입니다. 실제 비용은 [사내] #138입니다. 넘친 블록은 노트마다 세어 보내기 전에 보입니다.
  - Ask와 다른 점이 둘 있습니다. 설정과 상관없이 늘 확인 화면을 거치고, 한 키로는 한 번만 보냅니다. 입력이 크고 답을 저장하지 않아, 두 번 누른 값이 그대로 비용이 되기 때문입니다.
  - 키 `summary:<uuid>`는 보낼 글, 입력, provider·모델, 뺀 수, 같은 요약을 보낸 횟수의 해시입니다. 화면의 어느 하나가 달라지면 키도 달라져 확인을 다시 받습니다.
  - 보냈는지는 네트워크보다 먼저 쓰는 `provider_send`로 압니다. 그래서 Hub가 다시 시작해도 예전 폼은 다시 보내지 않습니다. 답을 받았는지 모르는 전송도 같습니다. 다시 보내기는 새 키와 새 확인입니다.
  - 단점: 전송보다 앞선 백업으로 복원하면 그 기록이 없어, 예전 폼으로 다시 보낼 수 있습니다.
  - 과목과 세션의 이름은 그 과목의 기본 정책이 provider를 허용할 때만 보냅니다(오케스트레이터 결정 2026-12-22). 기본값이 없으면 새 Capture처럼 `local_only`로 봅니다. 이름은 어느 파일의 정책에도 걸리지 않는데, 과목을 막은 사용자는 그 이름이 나가리라고 생각하지 않기 때문입니다. 허용하지 않으면 노트는 날짜만 달고 가고 확인 화면이 알립니다. 버린 안: 노트도 함께 빼기(노트는 사용자가 따로 허용한 것입니다). *(#228로 더함: 강의 노트 job도 같은 규칙이고, 잘린 입력으로 쓴 노트가 있으면 확인 화면과 답이 그 수를 말합니다. 이름이 가면 과목과 그 강의들도 gateway의 입력입니다(D8). 확인 화면은 노트의 글에 적힌 이름은 그대로 간다는 것과, 열린 충돌만으로 막혔으면 그 충돌을 말합니다. 전송 순간에 이름이나 노트가 정책에 막혔으면 보내지 않고 막힌 것을 뺀 새 확인 화면을 보입니다. 키의 재료는 그대로여서 이미 보낸 요약을 알아봅니다.)*
  - 퀴즈 블록은 문제만 보냅니다. 화면과 README가 그렇게 말합니다.
  - Locator가 없는 블록(제목 등)은 별칭 없이 보냅니다. 확인된 인용은 모두 원본의 위치를 가리킵니다.
  - 버린 안: `summary` Artifact(subject는 과목). current가 (subject, type)마다 하나라 기간이 다른 요약끼리 다툽니다.
- **저장한 답과 purge (#226, 오케스트레이터 결정 2026-12-22):** Ask의 답이나 기간 요약을 저장한 Note도, 바탕이 된 것을 purge하면 위의 fork처럼 목록에 나오고 남기면 표시됩니다.
  - **입력을 남깁니다.** `fields.input_artifacts`는 그 답을 쓸 때 모델에 보낸 Artifact 전부이고, 인용했는지와 상관없습니다. 저장 폼의 서명이 이 목록도 덮으므로 바꾸면 400입니다. 어느 화면도 이 목록을 그리지 않습니다. 사용자가 다른 도구로 지우면 purge가 그 Note를 입력으로는 찾지 못합니다.
  - **닿는지는 `purge.sources_of` 하나로 판정합니다.** fork한 Artifact, 보낸 Artifact, refs가 가리키는 Blob, refs가 가리키는 녹음 Capture의 합입니다. 녹음은 세그먼트 하나만 지워도 닿은 것으로 봅니다. 세션 화면의 "My notes"와 "이미 만든 카드"는 fork만 봅니다.
  - **예전에 저장한 답**은 입력 목록이 없어 인용한 근거로만 찾습니다. 채워 넣지 않고, 그런 Note가 있으면 purge 화면이 수를 말합니다. Locator가 하나도 없는 Note는 답인지 알 수 없어 세지 않습니다.
  - **표시는 `evidence_purged_at` 하나이고, 근거 가운데 하나라도 마지막으로 purge된 시각입니다.** 다만 이미 표시된 Item은, 인용한 Capture가 기록째 지워져도 함께 purge되는 파일이 없으면 있던 시각을 지킵니다(2027-01-02, D55: 이 시각을 보이는 화면이 없고, 근거가 없어졌다는 표시는 맞습니다). 몇 개 가운데 몇 개인지는 저장하지 않고 남은 행과 tombstone에서 셉니다. purge 화면은 이번에 지워지는 수와 앞서 지워진 수를 나눠 적습니다. purge 화면의 줄과 Item 화면이 그 수를 보입니다. purge 뒤에 저장한 답은 입력 가운데 마지막으로 purge된 것의 시각을 받습니다.
  - **지우는 단위는 Note 전체입니다.** 글의 어느 부분이 어느 입력에서 왔는지는 알 수 없습니다.
  - 단점: 녹음에 놓인 사진만 인용한 예전 Note는, 그 ref가 사진을 찍은 녹음도 가리키므로 그 녹음의 purge에도 나옵니다.
  - **계보는 purge 기록에 남깁니다.** 세그먼트 하나를 purge하면 노트 Artifact가 지워져, 그 노트로 쓴 답·fork·카드와 남은 세그먼트를 이을 것이 없어집니다. 그래서 `purge_journal.target`의 `made_of`에 지워진 Artifact가 무엇으로 만들어졌는지 적고, 다음 purge가 그것을 읽습니다. 녹음을 세그먼트마다 하나씩 purge해도 매번 목록에 나오고 표시 시각이 옮겨 갑니다. 거친 단계 수와 purge한 순서는 상관없습니다.
    - 적는 것은 Artifact id와 Blob의 sha256(그때 purge한 것과 아직 남은 것)뿐이고 글은 없습니다. purge한 Blob도 적으므로, 같은 파일을 다시 넣었다가 purge해도 목록에 나옵니다. 다만 refs만 있는 예전 Note가 녹음을 Capture로 인용했으면 나오지 않습니다. 다시 넣은 파일은 그 Capture의 Attachment가 아니기 때문입니다.
    - 내용이 같은 Artifact 둘은 content Blob 하나를 나눠 가집니다. 하나가 먼저 지워져도 그 Blob이 남는 동안은 그 내용을 거쳐 잇지 않고, Blob이 지워질 때 둘의 바탕을 모두 잇습니다. 먼저 지워진 쪽의 내용은 `content_left`에 적어 둡니다(#218). 합성 데이터에서만 본 경우입니다.
    - 버린 안: 한계로 적고 화면이 말하기(되돌릴 수 없는 일에서 무엇이 빠졌는지 사용자가 알 길이 없음), 답에 Blob 목록을 저장하기(계약이 늘고 이미 저장한 fork는 고치지 못함).
    - 한계: 이 기능이 들어오기 전에 한 purge의 계보는 없습니다. 그때 지워진 Artifact로 쓴 Note와 카드는, 남은 입력을 purge할 때 인용한 근거로만 찾습니다.
  - **수락해 만든 Item의 수**는 그 purge가 지우는 Suggestion이 만든 Item과, evidence Relation을 잃는 Item을 하나씩 셉니다. 녹음에서 나온 제안의 근거는 Capture에 걸려 Relation만으로는 세지지 않습니다. Suggestion은 첫 purge에 지워지므로, 같은 녹음의 다음 세그먼트에서는 그 Item을 다시 세지 않습니다.
  - 비용: purge 화면과 purge가 Item을 한 번 훑습니다. 새 표·색인은 없습니다. 로컬 합성 데이터(WSL2)로 Item 50,000개에 저장한 답이 10%면 약 0.13 s이고, 그 가운데 purge 기록 500건을 읽는 데 7 ms가 듭니다.

**결과:**
- 백업에 있던 recall은 그대로 복원됩니다. 백업 뒤에 보낸 recall은 그 카드가 복원된 Hub에 있으면 기기가 다시 보내 돌아옵니다(D24). 카드가 없으면 `link_target_missing`으로 거절되어 잃습니다. 다음은 잃습니다.
  - 카드를 백업 뒤에 Hub 화면에서 만들었으면 카드와 그 recall이 함께 사라집니다. Hub 화면에는 Outbox가 없습니다.
  - 백업에 있던 카드라도 백업 뒤에 Hub 화면에서 복습한 기록은 돌아오지 않습니다. 같은 이유입니다.
  - 카드를 백업 뒤에 다른 기기가 만들었고 복습한 기기가 먼저 동기화하면, 카드는 돌아오고 recall만 잃습니다. Relation도 전부터 같습니다.
- recall을 받지 않는 옛 Hub는 거절을 기억합니다. 클라이언트는 Hub가 이 버전이 된 뒤에 보내기 시작합니다.
- *(#236으로 더함)* `forked_from_block`을 모르는 옛 Hub도 그 field가 든 create를 `rejected{schema}`로 거절하고 기억합니다. 그래서 **Hub를 먼저** 올리고, 카드를 만드는 앱은 그다음에 올립니다. 반대로 옛 앱은 field가 든 카드를 읽고, 고쳐도 field를 잃지 않습니다(patch는 바꾼 키만 보냄).
- *(#66 PR4로 더함)* Android도 카드를 복습합니다. 기록의 id는 복습과 카드에서 만들어 한 복습에서 한 번만 셉니다. Hub 응답의 `Date`로 시계가 하루 넘게 앞섰는지 알고 복습 전에 말합니다. 거절된 recall은 "카드 복습"에서 이유를 보이고 닫으면 휴대폰에서 지웁니다. *(#236으로 더함)* 거절된 카드에 같은 복습에서 다시 답하면 새 답이 거절된 행을 대신합니다. id가 같아 둘을 함께 둘 수 없습니다. *(D51로 대체됨: 기록은 휴대폰이 바로 적용하므로 거절된 기록이 없습니다. Hub의 `Date`로 하던 경고도 없앴습니다)*
- *(#210으로 더함)* iPad도 카드를 복습합니다. 규칙과 말은 Android와 같고, 카드를 만들거나 고치지 않습니다. 기록의 id도 Android처럼 복습과 카드에서 만들지만 식은 다릅니다. iPad의 식은 Hub의 카드 화면과 같습니다. 복습의 id가 기기마다 달라 식이 같을 필요는 없습니다.
  - 저장하지 못한 답은 같은 복습의 같은 카드에 다시 답할 때만, 곧 기록의 id가 같을 때만 새 답이 대신합니다. 다른 복습의 답은 따로 세는 기록입니다.
  - **답은 저장을 기다리지 않고 다음 카드로 갑니다.** 동기화 pass는 Hub의 응답을 기다리는 동안에도 store의 쓰기를 잡고 있어, 저장을 기다리면 카드마다 멈춥니다. 답은 기기 전체의 `CardsModel`이 차례로 쥐고, pass가 놓으면 한 번에 모두 저장합니다. 저장된 것으로 보이는 것은 store에서 다시 읽은 것뿐입니다.
  - 한계: 저장되기 전에 앱이 끝나면 그 답은 없어지고 카드는 다시 복습할 카드입니다. 앱을 떠날 때 시스템에 시간을 더 받아 줄입니다.
  - 버린 대안: 저장될 때까지 기다리기(복습이 pass에 멈춤), 두 번째 쓰기 연결(store의 쓰기 연결이 하나라는 전제를 깸), pass가 HTTP마다 store를 놓기(sync 전체의 순서를 다시 증명해야 함).
  - **카드를 처음부터 다시 받는 동안(D24)** 에는 복습이 기다리고 끝났다고 말하지 않습니다. 이 상태(`FeedRead`)는 메모리에만 있습니다. 다시 받는 중에 끝난 앱은 캐시가 비어 있을 때만 그것을 압니다. 첫 쪽을 받은 뒤에 끝났으면 다음 실행은 Hub에 닿아 이어 받는 동안에도 그 pull이 끝날 때까지 모르고, 받은 것만으로 숫자를 세고 복습을 끝냅니다. 숫자는 카드가 덜 와서 모자랄 수도, 기록이 덜 와서 다른 기기에서 복습한 카드까지 셀 수도 있고, 그런 카드를 다시 묻기도 합니다. 알려면 `client.sql`을 바꿔야 하고, 기록은 잃지 않으며, Android와 같아 한계로 둡니다.
  - 거절된 recall의 이유는 "확인 필요" 한 곳에서만 말합니다.

## D42. 필기 레이어의 계약: 전용 op 셋, `strokes.v1`, 렌디션 고르기 (#17, 2026-12-22)

**문제:** D12는 레이어의 단위와 payload를 정했지만 쓰는 방법, 파일의 모양, pin의 뜻은 정하지 않았습니다. 계약은 더하기만 할 수 있으므로 필기가 저장되기 전에 정해야 합니다.

**검토한 안 (쓰는 방법):**
- A. 다른 엔터티처럼 `create`·`patch`를 쓴다. 충돌이 ConflictRecord로 가서 형제 레이어(D12)에 예외가 필요합니다.
- B. 전용 op `layer.save`·`layer.adopt`·`layer.resolve`를 둔다.

**결정:** B (오케스트레이터 결정 2026-12-22, #17 계약서).
- **적용 규칙 (결정 1·14):** Hub는 `base_strokes`가 지금 strokes와 같은 호출자의 레이어를 바꾸고, 가진 적 없는 id면 그 id로 만들고, 아니면 뿌리의 형제 레이어로 보존합니다. 셋 다 `applied`입니다. 닫힌 `result`·`reason`에 값을 더하면 옛 클라이언트가 결과를 읽지 못하므로 더하지 않습니다. 세 op의 규칙 전부, 상태별 답의 전수 표, 시험할 조건은 `packages/api-contracts/HARNESS.md`의 "레이어 op의 적용 규칙"에만 둡니다.
- **복원 뒤에 다시 온 필기 (결정 14):** 레이어도 PDF도 없는 백업으로 복원한 Hub가 다시 온 save를 받습니다. 거절하면 그 답이 기억되어 PDF가 돌아와도 필기가 거절된 채 남습니다. 그래서 가진 적 없는 id면 `base_strokes`와 상관없이 만들고, purge한 적 없는 대상 PDF가 없으면 `retry`로 PDF까지 달라고 합니다. purge한 레이어의 id는 기억해, 지운 필기가 돌아오지 않게 합니다. 복원이 그 기억을 되돌리는 경우는 아래 "남는 한계"에 있습니다.
- **`conflict_of`는 뿌리만 (결정 14):** 형제의 형제를 두면 `layer.resolve`가 답하지 않은 충돌까지 지웁니다. 그래서 언제나 그리는 레이어이면서 형제가 아닌 것을 가리킵니다.
- **`layer.resolve`는 본 것을 적음 (결정 14):** 두 레이어의 id와 strokes를 함께 보내고, 하나라도 다르면 Hub가 아무것도 바꾸지 않습니다. 오프라인에서 고른 답이 늦게 와서 사용자가 보지 못한 필기를 지우는 일을 막습니다.
- **`page_box`는 `strokes.v1`에만 (결정 13):** 굵기의 단위가 `page_box`라서, overlay가 strokes만으로 정해지려면(결정 3) 그 안에 있어야 합니다. 레이어 행에도 두는 안은 같은 값의 주인이 둘이 되어 버렸습니다. 쪽 상자는 두 모서리의 순서를 바로잡은 CropBox와 MediaBox의 교집합입니다. 비면 그 쪽에는 필기하지 않습니다(결정 14).
- **`strokes.v1`은 잉크만 (결정 7·14):** 점은 `{x, y, width?, opacity?}` 객체이고 곡선 위에 있습니다. `[x, y]` 배열은 멤버를 더할 수 없고, 획마다 굵기와 농담이 하나면 필압이 사라져 뒤에 채울 수 없습니다. PencilKit의 control point를 그대로 적는 안은 읽는 쪽마다 곡선이 달라져 버렸습니다. `ink`는 열린 이름이고 모르는 잉크는 `pen`처럼 그립니다. 획이 아닌 내용을 담으면 `v`를 올립니다.
- **상한 (결정 14):** 좌표 ±100, 굵기와 쪽 크기 1,000,000 pt, strokes 파일 32 MiB, 겹친 깊이 64. 넓힐 수 있어도 좁힐 수 없습니다. 실제 필기의 크기는 재지 않았습니다.
- **렌디션 고르기 (결정 4·14):** 필기가 있는 렌디션 가운데 가장 새것을 열고, 없으면 current를 엽니다. D12의 pin은 저장하는 표시가 아니라 이 규칙과 "지우지 않음"입니다. 필기가 있다는 것은 그리는 레이어 가운데 `has_ink`가 참인 것이 있다는 뜻입니다. 형제는 세고, adopt된 원본은 세지 않습니다. 세면 새 iPad에서 다 지워도 옛 렌디션이 계속 열립니다.
- **`has_ink` (결정 13):** 레이어를 지우는 op가 없어, 한 획 긋고 지운 문서에서 새 렌디션이 영영 가려집니다. 그래서 Hub가 저장할 때 strokes에서 세어 행에 적습니다. 모르는 `v`의 strokes는 필기를 숨기지 않도록 참으로 봅니다.
- **진 레이어 (결정 13):** `layer.resolve`에서 진 레이어는 tombstone이 됩니다. 뒤늦게 그것을 이어 쓴 save와 adopt는 남은 레이어의 형제가 됩니다. 사용자가 보고 고르지 않은 필기를 버리는 길은 두지 않습니다.
- **근거 Locator (결정 11):** `annotation`은 대상 PDF, 쪽, 레이어, 그때의 strokes를 가리킵니다. `blob`이 대상 PDF라서 이 kind를 모르는 클라이언트도 문서 수준 근거로 표시합니다. 대상이 렌디션이면 그 Blob을 가진 Attachment가 없으므로, Hub가 그 렌디션의 원본을 찾아 원본의 이름과 정책, 과목을 쓰고 필기한 그 쪽을 엽니다(#17 PR7a). 앱은 `blob`을 그대로 `page`에서 엽니다.

- **Hub의 저장 (결정 6·14, #17 PR2):** 레이어의 id는 언제나 네 자리 가운데 하나에 있습니다. 피드로 나가는 행, `layer.resolve`에서 진 레이어, purge한 id, 아니면 가진 적 없는 id입니다. 진 레이어마다 남은 레이어의 id를 적어 두고, 뒤늦은 save와 adopt는 그것을 따라 뿌리를 찾습니다. Mutation 기록에서 찾는 안은 그 기록이 90일 뒤 지워져서, tombstone에 멤버를 더하는 안은 앱이 쓰지 않는 값이 계약에 들어가서 버렸습니다. 대신 진 레이어마다 행 하나가 purge할 때까지 남습니다. revision은 모두 보관하고 두 Blob을 GC와 백업의 참조로 셉니다.
- **복원 뒤 렌디션 다시 잇기 (결정 14, #17 PR2):** Hub는 만든 렌디션에 원본의 sha256을 적은 PDF 주석 한 줄을 넣습니다. Attachment도 Artifact도 없는 PDF에 필기가 있고 그 줄이 적은 원본이 Hub에 있으면, Hub가 그 PDF를 원본의 rendition Artifact로 다시 기록합니다. 그러면 필기가 있는 렌디션을 먼저 고르는 규칙이 그 PDF를 엽니다. `layer.save`에 원본을 적는 안과 앱이 Artifact 행을 보관해 돌려주는 안은 계약을 바꿔야 하고, 글자나 쪽 수를 견주는 안은 틀리게 이을 수 있어 버렸습니다.
- **표시 줄은 이 Hub가 바로 그 바이트에 쓴 것만 믿음 (결정 15):** 다시 이은 PDF와 그 필기는 원본의 정책을 받으므로, 줄을 누구나 써넣을 수 있으면 밖에서 온 PDF의 `blocked`가 풀립니다(PR #242의 리뷰가 재현). 그래서 줄에 원본의 sha256과 그 줄을 뺀 PDF의 sha256을 함께 묶은 HMAC-SHA256을 적습니다. 열쇠는 `hub_id`에서 이 용도로만 유도합니다. `hub_id`는 복원과 이전 뒤에도 같아서, 줄이 생기기 전의 백업으로 복원한 Hub도 자기 줄을 압니다.
  - 버린 안: 원본만 묶은 MAC(공유한 진짜 렌디션에서 줄을 베낄 수 있음), 새 비밀을 만들어 저장(그 전 백업으로 복원하면 사라짐), 잇기를 그만두기.
  - 줄은 마지막 `startxref` 앞에 둡니다. 객체와 xref의 자리가 움직이지 않고 파일은 `%%EOF`로 끝납니다. 합성 PDF 여덟 종류(xref 표, xref stream, linearized 둘, 증분 저장, 암호화 등)를 qpdf가 경고 없이 읽고 PDFium이 같은 그림으로 열었습니다(로컬). PDFKit은 확인하지 않았습니다.
- **다시 이은 렌디션은 필기가 있을 때만 열림 (결정 4·15):** `created_at`을 그 원본의 렌디션 가운데 가장 이른 것보다 1 ms 앞선 시각으로 적습니다. 다른 렌디션이 없으면 지금 시각입니다. 그래서 획을 다 지우면 있던 current가 다시 열립니다. 버린 안: 줄에 만든 시각도 적기(시계가 틀렸던 때의 값이 current를 밀어낼 수 있음), Artifact에 멤버를 더하기(wire와 세 언어의 current 규칙이 바뀜).
- **overlay (결정 3, #17 PR3):** strokes Blob 하나가 `overlay` job 하나이고, 그 결과가 PDF Artifact 하나입니다. job의 입력이 strokes뿐이라 낡지 않습니다. 앱이 믿어도 되는 모양은 HARNESS "Artifact 본문"의 `overlay`에만 둡니다.
  - **언제 그리나:** 레이어나 Capture를 바꾼 배치 뒤, 1시간마다의 정리, job runner의 기동 때, 그리는 레이어 가운데 `has_ink`가 참인데 지금 파이프라인의 job이 없는 strokes를 찾습니다. 그래서 이 기능이 생기기 전의 필기, 복원 뒤 다시 온 필기, purge한 뒤 다시 넣은 필기, 새 렌더러가 모두 같은 길로 그려집니다. 앞선 저장본은 새로 그리지 않지만 그때 그린 overlay는 purge할 때까지 남습니다.
  - **다시 그리기 (PR3 리뷰, 2026-12-23):** overlay의 파일을 잃으면 정리와 기동이 다시 그립니다. 같은 strokes는 같은 바이트가 되므로 파일이 제자리로 돌아옵니다. 실패하거나 취소한 것은 저절로 다시 그리지 않고, 그 쪽 화면의 **다시 그리기**가 다시 부탁합니다.
  - **Jobs 화면 (오케스트레이터 결정 2026-12-23):** overlay job은 실패한 것만 줄로 보입니다. 저장마다 하나씩 생겨 다른 job을 화면에서 밀어내기 때문입니다. 줄 수의 상한을 올리는 안은 같은 일이 늦게 올 뿐이라 버렸습니다.
  - **purge와 겹칠 때:** child가 다 그린 뒤 purge가 strokes를 가져가면 기록이 거절되고, 그 PDF도 바로 지웁니다. 모든 job의 결과가 같습니다(`results.keep`, E16).
  - **PDF를 직접 씁니다.** PDFium으로 만들면 저장할 때마다 파일 id가 달라, 같은 strokes가 다른 Blob이 됩니다. 필압으로 투명도가 변하는 획은 soft mask로 그립니다. 조각마다 투명하게 칠하는 안은 겹친 자리가 진해져서 버렸습니다.
  - **정책·purge·GC·백업**은 다른 Artifact와 같습니다. 정책은 strokes를 거쳐 그 strokes가 있는 모든 PDF 가운데 가장 엄격한 것입니다.
  - **한계(로컬, 합성):** 점으로 채운 32 MiB strokes는 그리는 데 4–18초, 메모리 525 MiB까지 들었습니다. 두 점짜리 농담 획으로만 채운 파일은 overlay가 128 MiB를 넘어 job이 `unsafe_input`으로 실패합니다. 필기는 그대로 있고 화면이 그리지 못했다고 말합니다.
- **Hub 화면의 필기 (결정 3, #17 PR3):** `/handwriting/<PDF>/pages/<쪽>`이 쪽과 overlay를 child 하나에서 함께 그려 보입니다. admin 리스너에만 있습니다. 그리는 레이어를 `id` 순서로 모두 겹치고, 형제가 있으면 충돌이라고 말하고 하나씩 따로 볼 수 있습니다. 고르는 일(`layer.resolve`)은 앱이 합니다. 그림은 메모리에만 64 MiB까지 두고, 오래 보지 않은 것부터 버리고, purge마다 모두 버립니다. 시간이나 크기의 상한을 넘긴 쪽도 그 사실을 같은 자리에 기억해, **다시 그리기**를 누르기 전에는 다시 그리지 않습니다. 그런 쪽 하나가 열 때마다 다른 쪽을 60초씩 막기 때문입니다. overlay의 파일이 없는 레이어는 빼고 그리고, 어느 장치의 필기가 빠졌는지 말합니다. 디스크의 `cache\`에 두는 안은 purge가 지울 파일이 늘고 Windows에서 열린 파일이 남을 수 있어 버렸습니다.
- **필기 목록 (오케스트레이터 결정 2026-12-23, PR3 리뷰):** `/handwriting`은 필기가 있는 PDF를 모두, 마지막에 저장한 것부터 보입니다. 메뉴에서 언제나 열립니다. Captures 화면은 최근 200개만 보여서, 거기의 링크만으로는 오래된 필기에 닿을 수 없었습니다. Captures 화면을 늘리는 안은 버렸습니다. 다음 줄은 마지막 줄의 저장 시각과 PDF로 이어서, 보는 동안 저장이나 purge가 있어도 다른 PDF를 건너뛰지 않습니다. 살펴볼 두 무리(결정 14의 Capture 없는 PDF, 문서에서 열리지 않는 렌디션)는 맨 위에 둡니다.
- **Android의 필기 (#17 PR4):** 휴대폰은 PDF를 여는 모든 곳에서 overlay를 쪽 위에 읽기 전용으로 그립니다. 화면의 말과 받는 순서는 `apps/android/README.md`의 "Hub의 자료"에 있습니다.
  - **쪽의 비트맵에 바로 그립니다.** Android의 `PdfRenderer`(API 31·34·35·36 에뮬레이터, 합성 overlay)는 이미 그린 쪽 위에 그리면 투명한 바탕, 투명도, soft mask, 회전·CropBox 쪽의 자리가 Hub의 PDFium과 같습니다. overlay마다 투명한 비트맵을 따로 두고 겹치는 안은 버렸습니다. `PdfRenderer`가 쓰는 색을 `Bitmap`이 다르게 읽어, 형광펜이 아래의 글자를 가립니다(같은 에뮬레이터). 비트맵을 더 두지 않으므로 레이어가 늘어도 쪽의 메모리는 같습니다.
  - **바뀐 필기는 새 overlay가 올 때까지 앞의 것을 보입니다.** 바로 지우는 안은 iPad에서 쓰는 동안 저장마다 필기가 사라졌다 나타나 버렸습니다. 레이어를 다 지운 필기와 purge한 필기는 바로 사라집니다. 획 하나를 지운 것은 새 overlay가 올 때까지 보입니다.
  - **미리 받는 필기는 다른 사본을 밀어내지 않습니다.** 오래된 사본을 밀어낼 수 있는 것은 지금 쪽과 그 뒤 세 쪽, 사용자가 단추를 누른 쪽의 필기입니다. 첫 쪽에만 허락하는 안은 두 쪽이 보이는 화면에서 둘째 쪽이 비게 되어 버렸습니다. 보고 있는 PDF는 자기 필기에 밀려나지 않습니다. 미리 받은 필기는 그 쪽을 볼 때까지 사본 가운데 가장 먼저 지워집니다. 미리 받은 것끼리는 늦게 받은 것, 곧 먼 쪽부터입니다(#239). 앞의 것부터 지우면 폴더가 찬 휴대폰에서 다음에 읽을 쪽이 먼저 지워져 쪽을 넘길 때마다 다시 받습니다. 자리가 없으면 미리 받기를 멈추고 쪽을 열 때 받습니다. 사본이 500 MB 가까이 차면 미리 받을 자리가 거의 없어, 오프라인에서는 뒤쪽 필기가 보이지 않을 수 있습니다. 미리 받는 쪽 수를 고정하는 안은 필기가 적은 문서와 많은 문서에 모두 맞지 않아 버렸습니다.
  - **받는 중이 아닌 필기는 받는 중이라고 하지 않습니다.** 미리 받지 않는 까닭(데이터 요금제, 네트워크 없음, 자리 없음, 사용자가 지움)과 단추를 보입니다. 이미 휴대폰에 있는 필기는 다른 받기가 Hub의 답을 기다리는 동안에도 보입니다.
  - **8 MiB를 넘는 overlay는 받지도 그리지도 않습니다.** 앱은 녹음과 같은 프로세스에서 그리므로 이 한도로 메모리를 묶습니다(PC, 합성 필기: 8 MiB에 175 MiB, 29 MiB에 582 MiB). 그리는 시간은 묶지 못합니다. 시간은 농담이 있는 획이 덮는 넓이를 따라가고, 같은 PC에서 쪽을 가로지르는 농담 획 1,000개(4.2 MiB)가 43초였습니다. 한도를 더 낮추는 안은 흔한 필기까지 빠져 버렸고, 실기기는 #53에서 봅니다. 쪽은 노트북에서 볼 수 있다고 합니다. 다른 프로세스에서 그리는 안은 아직 만난 적 없는 경우에 비해 일이 커서 버렸습니다. 이 한도가 데이터 요금제에서 묻는 50 MB(D7, Blob마다)보다 작으므로 필기는 크기를 묻지 않습니다. 데이터 요금제에서는 연 쪽과 그 뒤 세 쪽, 그다음부터 넘긴 쪽의 것만 레이어마다 8 MiB까지 받습니다. 자료마다 합계로 묻는 안은 쪽을 넘기는 중에 질문이 끼어들어 버렸습니다.
  - **근거는 인용한 PDF를 그대로 엽니다.** 렌디션 고르기는 Attachment를 열 때의 규칙입니다. 근거에 쓰면 쪽 번호가 다른 문서를 가리킵니다.
- **iPad에서 필기가 쥐는 PDF (#17 PR5·PR6):** 이 iPad에 있는 필기가 쓰는 PDF와 창에 열린 PDF는 어느 정리도 지우지 않습니다. 열린 쪽에는 언제든 쓸 수 있기 때문입니다.
  - **거절된 뒤에 완전히 지운 PDF는 남기지 않습니다.** 거절된 save의 결과에 앱이 `target_purged`를 적습니다(`client.sql`). 값은 셋입니다: 지워졌으면 참, 지웠던 PDF가 피드에 다시 오면 거짓, 어느 쪽도 보지 못했으면 없음. PDF를 부르던 행의 tombstone이 왔거나, 그 PDF의 다른 필기를 Hub가 `deleted`나 `link_target_missing`으로 거절했고 피드를 다 받아도 부르는 행이 없을 때 참입니다. 피드에 없을 뿐인 것은 지운 것이 아닙니다. 복원이나 다른 Hub에서도 그렇게 보이기 때문입니다.
  - **이 iPad가 쓰고 Hub가 아직 알려 주지 않은 필기도 렌디션을 붙잡습니다.** 거절된 필기도 같습니다. 피드의 레이어만 보면 새 렌디션이 온 날 방금 쓴 필기가 화면에서 사라집니다. Hub가 알려 준 뒤에는 Hub의 `has_ink`를 따릅니다.
- **iPad의 필기 화면 (결정 8·9·10, #17 PR6):** 펜을 뗄 때마다 이 iPad의 디스크에 저장하고, Hub에는 펜을 뗀 지 5초가 지나거나 쪽이나 앱을 떠날 때 보냅니다. Hub는 받은 revision을 모두 보관하므로(결정 6), 획마다 보내면 쪽 전체가 획 수만큼 쌓입니다. 5초는 측정이 아니라 고른 값입니다. 저장하지 못한 필기는 메모리에 두고 그렇다고 말하며, 사용자가 버리기 전에는 버리지 않습니다.
  - **늦게 끝난 획 (오케스트레이터 결정 2026-12-24):** PencilKit이 canvas를 치운 뒤에 넘긴 획은 그 canvas가 이어 쓰던 strokes를 base로 저장합니다. 그 사이 같은 쪽의 다른 canvas가 저장했으면 Hub가 형제로 남기고, 앱도 답을 받기 전부터 둘로 보입니다. 획이 똑같은 둘은, 보낸 save를 Hub가 받았는지 알 수 없어 답이 올 때까지 하나로 보일 수 있습니다. 같은 획이 두 레이어에 보일 수 있습니다. Hub에 아직 없는 형제에 이어 쓰는 canvas는 그 형제의 임시 id가 아니라 save가 이름 부른 레이어와 strokes를 쥡니다. 보내지 않은 save는 갈리거나 없어질 수 있고, Hub는 strokes로 가족 안에서 찾기 때문입니다. 한계: 빈 쪽에 연 canvas의 첫 저장이 끝나기 전에 그 쪽을 다시 열면, 앞 canvas의 늦은 획은 형제가 아니라 따로 선 레이어가 됩니다. 같은 획이 두 번 그려질 수 있고 충돌이라고 말하지 않습니다. 잃는 획은 없습니다. 버린 안: 저장된 자리를 앞 canvas에도 넘기기(가장 까다로운 곳에 길이 하나 더 생김), 늦은 획을 무시하기(말없이 잃음), 앱에서 합치기(D18).
  - **쓰고 있는 쪽의 거절된 필기 (오케스트레이터 결정 2026-12-24):** 다시 저장하지 않고 까닭을 말합니다. 열린 canvas가 같은 획을 담고 있어 두 레이어에 남기 때문입니다. 쪽은 canvas를 열 때부터 그 canvas가 더는 아무것도 넘길 수 없을 때까지, 그리고 저장하지 못한 필기가 있는 동안 쓰고 있는 것으로 셉니다. 창이 말없이 사라지면 그때 끝납니다. 버린 안: 열린 canvas를 새 레이어로 옮기기(쓰는 중에 쓰는 자리가 바뀜).
- **필기 OCR (결정 16, #17 PR7a, 2026-12-25):** strokes 하나를 그린 그림을 모델이 읽은 `ocr` Artifact입니다(subject `blob:<strokes>`, `input_hashes`=[strokes], 글이 있으면 블록 하나에 그 strokes가 그려진 자리마다 `annotation` ref). 텍스트 층 없는 쪽을 읽는 "쪽 OCR"(`ocr.pdf`)과 다릅니다.
  - **누를 때만 보냅니다.** Hub 화면의 `/handwriting`이 읽지 않은 쪽 수, 그림 수, provider, 모델, 추정 비용을 보이고, 누르면 보인 것만 job으로 만들며 보인 금액으로 승인합니다. 그 사이에 필기나 비용, 정책, provider 설정이 달라졌으면 아무것도 보내지 않고 다시 보입니다. 저장할 때마다 읽는 안은 쓰는 동안의 중간 필기까지 사게 되어 버렸습니다. 대가: 누르기 전의 필기는 검색되지 않고, 누를 수 있는 곳은 Windows뿐입니다.
  - **비용은 추정이고 상한이 아닙니다.** gateway의 추정은 글자 수와 그림 장 수로 센 것이라 청구가 넘을 수 있습니다. 화면도 그렇게 적습니다.
  - **승인 하나는 전송 하나입니다.** 필기 OCR은 `confirm_each_send`를 꺼 두어도 승인이 있어야 나가고, 마지막 전송보다 앞선 승인은 쓴 것으로 봅니다. 그래서 실패나 재시작, Jobs의 Retry가 같은 획을 저절로 다시 사지 않습니다. 응답을 잃은 전송은 비용이 들었을 수 있으므로 실패로 끝내고 다시 묻습니다. 복원은 백업에 든 필기 OCR의 승인을 지우고, 화면은 복원 전에 이미 보냈을 수 있다고 말합니다. 백업을 뜬 Hub가 그 승인으로 이미 보냈을 수 있기 때문입니다(PR #275 리뷰가 재현). 버린 안: 승인한 때와 복원한 때를 견주기(두 시계가 어긋나면 저절로 보내거나 끝없이 다시 묻습니다. 둘째 리뷰가 재현), 승인을 모두 지우기(다른 전송의 동작까지 바꿉니다).
  - **보냈는데 글이 비면 실패입니다.** 까닭을 보이고 "다시 읽기"에 둡니다. 글자 없이 그림만 그린 필기도 이렇게 남고, 다시 보내도 글이 없는데 비용은 또 듭니다. 화면이 그렇게 말합니다. 버린 안: 빈 결과로 끝내기(돈을 냈는데 까닭이 보이지 않습니다).
  - **그림은 필기만 담습니다.** child가 strokes에서 펜과 연필을 검정으로 그리고, 쪽의 내용은 싣지 않습니다. overlay PDF를 그대로 보내는 안은 흰 펜이 남지 않고 노란 펜의 대비가 0.17이라(합성) 버렸습니다. 형광펜은 뺍니다. 대가: 형광펜으로 쓴 글씨는 읽지 않습니다. 형광펜뿐인 필기는 보내지 않고 글 없는 결과로 남겨 다시 묻지 않습니다.
  - **보내기 직전에 다시 봅니다.** 그 사이에 지웠거나 고쳐 썼거나 고르기에서 버린 필기, 이미 읽은 필기는 보내지 않고 job을 끝냅니다. 보내는 중에 지운 필기의 글은 값을 치렀으므로 남기되, 다시 그려지지 않는 한 검색에 나오지 않습니다.
  - **정책은 부를 때마다 셉니다.** strokes, 그것이 있는 모든 PDF, 원본, 그것을 가진 모든 Capture 가운데 가장 엄격한 값입니다. 같은 strokes가 두 PDF에 있고 하나가 막혔으면 보내지 않습니다. 나중에 조이면 읽은 글은 검색에 남고, 외부 provider에 보내는 질문에는 들어가지 않습니다.
  - **"N회 전송됨"은 필기의 전송으로 셉니다.** 필기 그림과, 읽은 필기의 글을 보낸 질문은 strokes의 전송이고 PDF나 원본의 전송이 아닙니다. 정책의 최솟값은 전처럼 PDF와 원본까지 셉니다. 필기가 나간 횟수는 필기 목록과 **Captures**의 "필기 N쪽" 옆, PDF나 원본의 purge 화면과 **클라우드 전송 막기**의 결과에 따로 적습니다. 버린 안: PDF에도 세고 정의를 고치기("쪽의 내용은 보내지 않습니다"와 어긋나게 읽힙니다).
  - **"어디에 그려지는가"의 답은 하나입니다.** `handwriting.drawn_at`이 strokes마다 PDF, 쪽, 레이어를 답하고, 검색 범위와 근거 화면, 질문이 모두 이것만 부릅니다. 그래서 지운 필기, 고르기에서 진 필기, 이어 쓰기로 바뀐 필기의 글은 따로 지우지 않아도 검색에서 빠집니다. 저장한 `annotation` ref는 읽을 때의 자리이고, 보일 때는 지금 그려지는 자리로 바꿉니다.
  - **재지 않은 값:** 그림의 해상도(150 dpi, 긴 변 2,000 px), 출력 상한 4,096 토큰, 프롬프트, job의 여유 시간 5분은 고른 값이고 재지 않았습니다. 검정으로 그린 필기를 모델이 더 잘 읽는지도 재지 않았습니다([사내] #138).
- **필기 이월 (결정 17, #17 PR7b, 2026-12-26):** Suggestion `carry_ink {from, to}`를 수락하면, 옛 판 PDF에 그 순간 그리는 레이어를 Hub가 새 판의 같은 쪽에 복사합니다. 원래 레이어와 새 판의 필기는 바뀌지 않습니다. 수락의 답, 복사하는 것, id의 규칙은 HARNESS "필기 이월"에만 둡니다.
  - **제안을 내는 때 (PR7c):** 규칙은 HARNESS "제안을 내는 때"에만 둡니다. Hub는 행만 보고 있어야 할 제안을 계산해, 모자란 것은 내고 남는 것은 거둡니다(`page_matches`). 바뀐 일마다 따로 처리하지 않으므로 필기, `supersedes`, 렌디션, 재처리, purge, 복원이 어떤 순서로 와도 같습니다. 두 PDF의 쪽은 자식 프로세스가 한 번만 견주고(job `compare.pages`), 맞으면 Artifact `page_match`를 남깁니다. 버린 안: 일마다 그 일이 바꾼 쌍만 보기(놓친 조합 하나가 틀린 제안으로 남습니다).
  - **0.01 pt까지는 같은 크기입니다.** 같은 A4를 841.89와 841.8898로 적는 프로그램이 있고 PDFium은 상자를 32비트로 둡니다. 버린 안: 정확히 같기(같은 종이를 다르다고 합니다).
  - **복사본의 작성자는 원래 쓴 장치입니다.** 그래야 그 iPad가 복사본을 받자마자 자기 필기로 이어 씁니다. 버린 안: 수락한 장치(Windows에서 수락하면 쪽마다 "이어 쓰기"를 눌러야 함).
  - **id는 원래 레이어의 id와 새 PDF에서 나옵니다.** 다시 수락해도 겹치지 않고, 새 판에서 고르거나 purge한 것을 되돌리지 않습니다. Hub가 그 id를 가진 적이 있을 때만 그렇습니다. 복원된 Hub에 한 기기의 고르기나 adopt가 다른 기기의 수락보다 먼저 오면 필기가 두 번 보이거나 버린 필기가 돌아옵니다. 한 iPad가 모두 했고 그 제안이 백업에 있으면 그 순서대로 보내 전과 같습니다. 제안보다 앞선 백업이면 다시 온 수락이 거절되어 전과 같아지지 않습니다(HARNESS "복원한 뒤"). 잃는 획은 없습니다. 버린 안: 제안의 id를 쌍에서 유도하기(그 백업에는 견준 결과도 없을 수 있어 수락이 올 때 제안이 아직 없고, 거뒀다가 다시 내는 제안과 id가 겹칩니다).
  - **Blob을 나눠 씁니다.** overlay와 필기 OCR을 다시 만들지 않습니다.
  - **새 판의 필기는 옛 판의 정책도 따릅니다 (PR #276 첫 리뷰 뒤).** 사본에 한 획만 더 쓰면 strokes가 달라져 옛 판과 이어지지 않으므로, Hub만 쓰는 표 `carried_ink`에 (옛 PDF, 새 PDF)를 적고 정책을 볼 때마다 이어서 따라갑니다. 누가 언제 쓴 필기인지 가르지 않습니다. 옛 판을 purge하면 그때의 유효 정책이 남습니다. 버린 안: 카드가 말하기만 하기, 수락한 제안에서 읽기(purge가 그 제안을 지웁니다), purge 뒤 막기(옛 판을 지운 사용자가 새 판의 필기를 영영 읽지 못합니다).
  - **짝은 복사본의 id로도 적습니다 (PR #276 두 번째 리뷰 뒤).** 수락 전 백업으로 복원하면 iPad가 다시 보낸 사본의 저장이 짝 없이 놓여, `blocked`이던 획이 나갔습니다. id가 옛 레이어와 새 PDF에서 유도한 것이면 Hub가 짝을 적습니다. 어느 쪽이 먼저 오든, 제안을 기각하든 같습니다. Hub는 purge한 레이어의 id와 함께 그 PDF와 그때의 정책을 기억합니다. 버린 안: 한계로만 적기(D8은 도착한 순서에 기댈 수 없습니다).
  - **가운데 판을 purge해도 첫 판이 이어집니다.** A→B→C에서 B를 purge하면 A와 C의 짝을 적고, B가 남긴 정책도 둡니다.
  - **획을 다 지운 레이어는 옮기지 않습니다.** 그 레이어가 뿌리였던 형제는 혼자 섭니다.
  - **iPad의 수락은 옛 판에 먼저 쓴 자기 필기를 기다립니다.** 디스크에만 있는 것, 파일을 기다리는 것, 답을 기다리는 것 모두입니다. 거절도 답입니다. 수락한 뒤에 쓴 필기는 수락이 기다리지 않습니다. 기다리면 카드가 약속하지 않은 것까지 옮깁니다.
  - **기다리는 수락에 기대는 것도 기다립니다 (PR #276 두 번째 리뷰 뒤).** A→B의 수락이 필기를 기다리는 동안 B→C의 수락이 먼저 가면 A의 필기가 C에 오지 않은 채 두 제안이 끝나고, 새 판의 고르기가 먼저 가면 버린 필기가 돌아옵니다. 옛 판에서 수락한 뒤에 한 저장이 먼저 가면 그 사이에 지운 필기가 새 판에서 빠집니다. 새 판의 저장도 기다립니다(세 번째 리뷰 뒤, PR7c): 복원 뒤 사본의 저장이 먼저 가면 Hub가 그 사본을 혼자 선 레이어로 만들어, 옛 판에서 풀지 않은 충돌의 짝이 새 판에서 사라졌습니다. 필기가 아닌 것과 기각은 기다리지 않습니다. 기다림은 언제나 먼저 만든 것만 보므로 순환이 없습니다. 값: 옛 판의 파일 하나가 올라가지 않는 동안, 수락한 뒤 두 판에 쓴 필기도 늦어집니다. 버린 안: 수락 뒤의 모든 것을 멈추기(그 파일 하나가 할 일과 녹음까지 멈춥니다), 한계로만 적기(끝난 제안을 사용자가 되돌릴 길이 없습니다), Hub가 나중에 짝을 다시 만들기(새 판의 필기는 바꾸지 않는다는 규칙이 깨집니다).
  - **한 쪽에 이 iPad의 필기가 여럿이면 어느 것에 이어 쓸지 고릅니다.** 펜과 지우개는 한 레이어에만 쓰이므로, 필기가 있던 쪽에 온 사본은 고르지 않으면 이어 쓰지도 지우지도 못합니다. 화면의 선택이고 op를 보내지 않습니다. 고르지 않으면 전처럼 마지막에 쓴 것이고, 고른 것에 쓰면 그것이 마지막에 쓴 것이 됩니다. 버린 안: 카드가 그렇게 말하기만 하기.
  - **화면이 약속하는 것:** 옮길 쪽 수, 그 가운데 새 판에 이미 필기가 있는 쪽 수, 옛 판의 필기가 남는다는 것, 새 판에 전부터 있던 필기도 옛 판의 정책을 따르고 나중에 느슨하게 할 수 없다는 것, 쪽 안에서 밀린 내용은 알아차리지 못한다는 것. 수는 지금 아는 레이어로 셉니다. Hub는 전에 복사해 건너뛸 쪽을 빼고 따로 말합니다. iPad는 옛 판에 쓴 필기가 아직 Hub에 가지 않았으면 먼저 보내고 복사한다고, 수락이 그것을 기다리는 동안에는 먼저 보내는 중이라고, Hub가 거절한 필기가 있으면 다시 저장해야 옮긴다고 말합니다.
  - **한계 — 다른 기기의 필기:** 수락은 자기 기기의 필기만 기다립니다. 다른 iPad가 아직 보내지 않은 필기는 옛 판에만 남습니다. 복원 뒤에도 같습니다. Android에는 필기가 없어 다시 보낸 수락이 iPad의 필기보다 먼저 갈 수 있습니다. Hub의 Inbox에서 한 수락은 복원과 함께 사라져 제안이 다시 열리고, iPad가 필기를 다시 보내기 전에 수락하면 그 필기는 옮기지 않습니다.
  - **한계 — purge한 옛 판의 정책:** 남긴 값은 그때의 것입니다. 그 뒤 지운 판의 과목 정책을 조여도 새 판에는 들지 않고, 느슨하게 해도 풀리지 않습니다. Hub에 남아 있는 앞 판의 정책은 계속 따릅니다. 서로 이월한 두 판(A→B, B→A)은 한쪽을 purge해도 다른 쪽의 그때 정책까지 남습니다.
  - **한계 — 정책의 짝이 없는 필기:** 짝은 수락이나 복사본의 id로만 압니다. 새 판을 purge하고 같은 파일을 다시 넣은 뒤 거절된 필기를 새 id로 저장하면 옛 판의 정책이 붙지 않습니다. 짝을 남기면 필기가 없는 새 파일까지 묶입니다. 복원 뒤의 나머지 경우는 HARNESS "필기 이월"에 있습니다.
  - **한계:** 수락한 뒤 옛 판에 쓴 것은 따라가지 않습니다. 판이 셋(A→B→C)이고 A→C와 B→C를 모두 수락하면 A의 필기가 C에 두 번 그려집니다. id가 원래 레이어에서 나오는데 B의 복사본은 A의 레이어와 다른 레이어이기 때문입니다. 그래서 바로 앞 판에서만 제안하고, 가운데 판으로 이월할 수 없어도 건너 제안하지 않습니다. 버린 안: 건너 제안하기(가운데를 나중에 이월하면 두 번 그려집니다). 그래도 두 번 그려지는 때와 결정한 쌍이 다시 나오는 때는 HARNESS "제안을 내는 때"의 한계에 있습니다.
- **PDF만 남은 필기의 정책 (결정 14):** Attachment가 없고 레이어만 가진 PDF와 그 필기는 `blocked`입니다. 원래 Capture의 정책을 알 수 없기 때문입니다. Hub 화면의 `/handwriting`이 그런 PDF를 보이고, 거기서 내려받거나 purge합니다. 같은 PDF를 다시 가져오면 그 Attachment의 정책을 따릅니다.

**결과:**
- 필기한 문서에서는 새 렌디션이 가려집니다.
- 레이어를 읽지 않는 앱은 전처럼 current 렌디션을 엽니다. 옛 렌디션에 쓴 필기는 그 앱이 레이어를 읽을 때부터 우선합니다.
- **나가는 순서:**
  1. op를 적용하는 Hub(PR2). `GET /v1/hub`의 `applied_ops`가 적용하는 op를 알립니다. 옛 Hub는 세 op를 거절하고 그 거절을 기억합니다.
  2. 레이어를 읽고 쓰는 앱. Hub가 그 op를 알릴 때부터 보냅니다. 배치가 400을 받아도 앱은 그 Mutation을 거절함으로 옮기고 스스로 다시 보내지 않으므로, 먼저 보내면 안 됩니다.
  3. 필기를 이월하라는 Suggestion(`carry_ink`)을 내는 Hub(PR7c). 그것을 보이고 수락하는 Hub와 두 앱은 PR7b입니다. 그것을 모르는 옛 앱은 기각만 할 수 있고 기각은 되돌릴 수 없습니다. 이월은 필기가 있어야 제안되므로, Hub를 먼저, 이어서 두 앱을 올리고, 필기는 그다음에 시작합니다. 이미 필기가 있고 `carry_ink`를 모르는 앱이 깔려 있으면 Hub를 `6044f394`로 올리고, 두 앱, 이 Hub의 순서로 합니다. `6044f394`는 이월을 제안하지 않고 수락만 압니다. 끄는 설정은 없습니다. 버린 안: 두 앱을 먼저(아주 옛 Hub가 새 앱의 기록을 거절하고 그 거절을 기억합니다, D41). 필기 OCR(PR7a)은 Suggestion을 내지 않습니다.
- **남는 한계:**
  - 필기한 렌디션이 없는 백업으로 복원하면, PDF Blob과 필기는 앱이 다시 올리지만 rendition Artifact 행은 돌아오지 않습니다. Hub는 PDF에 적힌 원본을 보고 다시 잇습니다(위). 이 줄이 생기기 전에 만든 렌디션은 적힌 것이 없어, Hub가 다시 만든 것과 바이트가 다르면 필기는 Hub에 있어도 그 문서에서 열리지 않습니다. 그런 문서는 첫 필기 전에 재처리하면 줄이 있는 렌디션이 새로 생깁니다. 필기한 뒤에는 옛 렌디션이 먼저 열리므로 늦습니다.
  - 복원 뒤 새로 만든 렌디션과 옛 렌디션에 모두 필기가 있으면 결정 4대로 `created_at`이 늦은 쪽이 열립니다. 다른 쪽은 그 문서에서 열리지 않고, Hub 화면의 `/handwriting`이 보여 주어 내려받을 수 있습니다. 열리는 쪽의 필기를 모두 지우면 다른 쪽이 열립니다.
  - 둘 이상을 다시 이으면 그 사이의 순서는 이은 순서의 거꾸로이고, 만든 순서가 아닙니다.
  - 사용자가 문서의 진짜 렌디션을 더 엄격한 Capture로 다시 넣고 거기에 필기한 뒤 그 Capture가 없는 백업으로 복원하면, 다시 이은 필기는 그 Capture가 돌아올 때까지 문서의 더 느슨한 정책을 따릅니다.
  - 표시 줄은 비밀이 아니라 `hub_id`에 기댑니다. sync 리스너가 모든 응답에 이 값을 실으므로, tailnet에 닿는 장치는 이 값을 알 수 있어 그런 장치는 줄을 만들 수 있습니다. tailnet에는 본인 장치만 있으므로 받아들입니다. 내보낸 파일과 렌디션, 외부로 보내는 요청에는 이 값이 없습니다.
  - purge보다 앞선 백업으로 복원하면 그 purge와 그 기억이 함께 사라져, 앱이 다시 보낸 지운 필기가 돌아옵니다. 백업에 PDF도 없으면 Hub가 지운 PDF까지 다시 달라고 합니다. D24가 이미 받아들인 동작이고, 사용자는 복원 안내대로 다시 purge합니다. Attachment 없이 레이어만 가진 PDF는 Hub 화면의 `/handwriting`에서 purge합니다.
  - 복원으로 잃은 레이어는 다시 오기 전에 PDF를 purge하면 그 id가 기억되지 않습니다. 앱이 그 레이어나 그 복사본을 나중에 보내면 Hub는 지운 내용인지 알 수 없어 받습니다. 이때도 사용자가 다시 purge합니다.
  - purge한 레이어를 이어받은 복사본에 새로 쓴 획도 거절됩니다. 앱은 거절된 save의 Blob을 지우지 않습니다.
  - Hub가 원본을 모르면 adopt는 거절되고, 앱이 복사본을 `layer.save`로 보내야 저장됩니다. 원본이 나중에 돌아오면 원본과 복사본이 함께 그려져 같은 획이 두 번 그려지고, 복사본에서 지운 획도 묻는 것 없이 다시 보입니다.
  - 복원한 Hub가 원본의 옛 모습만 갖고 있으면, 그 뒤에 온 adopt는 `applied`이고 그 옛 획을 복사합니다. 원본을 쓴 장치가 그 뒤의 save를 다시 보내지 않으면 앱이 보던 새 획은 Hub에 없습니다. 거절이 아니라서 답만으로는 알 수 없습니다. 그래서 iPad는 adopt할 때 본 모습을 `layer.save`로 함께 두었다가, 복원 뒤 그 adopt가 거절되거나 새로 적용되면 바로 뒤에 보냅니다. 답이 `duplicate`여도, 본 모습에서 이어 쓴 save가 iPad에 없으면(거절된 것과 Hub가 한 번도 답하지 않은 것은 세지 않습니다) 보냅니다. 복원된 Hub가 옛 획을 복사하고 그 답을 잃었으면 다음 답이 `duplicate`이기 때문입니다(#17 PR5, PR6b, HARNESS "앱이 지킬 것"). 규칙 모형의 "장치 하나가 없어짐" 구성에서 무작위 순서 12만 개를 돌렸을 때, adopt한 장치가 본 획을 잃은 순서는 이 규칙이 없으면 25개, 있으면 0개입니다. 획이 겹치는 형제는 약 2% 늘어납니다(로컬, 합성, PR5의 규칙으로 잼).
  - adopt를 이미 아는 백업으로 복원하면, 이어 쓰기만 하고 쓰지 않은 필기를 그 뒤 없앴거나 다른 기기가 이어 썼을 때, 첫 저장이 거절되고 다음 저장이 받아졌을 때, 또는 백업에 든 저장의 답을 iPad가 받지 못했을 때 본 모습이 형제로 와서 끝난 것을 다시 물을 수 있습니다. 잃는 획은 없습니다.
  - 남는 한계: 60일이 지나 보관이 끝난 adopt에는 본 모습도 없습니다. adopt한 장치도 없어졌으면 아무도 보내지 못합니다.
  - 버린 안: 복사본이 피드에서 다를 때만 보내기. 복원 전에 만들고 복원 뒤에 처음 보낸 adopt를 놓치고, 앱이 그 사이 꺼지면 무엇을 보았는지 남지 않습니다.

## D43. Android의 "강의" 화면 (#179, 2026-12-22 ~ 2026-12-23)

**문제:** 강의 하나의 AI 노트와 그것이 인용한 자료, 녹음, 사진을 휴대폰에서 함께 볼 곳이 없었습니다. 휴대폰은 녹음도 하는 기기라 재생이 녹음에 섞일 수 있고, 녹음은 여러 세그먼트로 저장됩니다. 열어 둔 것을 Hub가 지웠을 때 화면이 어떻게 할지도 정하지 않았습니다.

**결정** (오케스트레이터 결정, #179 계약서). 사용자가 보는 동작은 `apps/android/README.md`의 "강의" 목적지에 있습니다.
- **자리 (결정 1·2):** Rail과 "더보기"의 목적지 하나입니다. 두 칸이면 왼쪽이 자료, 녹음, 사진이고 오른쪽이 노트입니다. 세 번째 칸은 두지 않습니다. 전사는 재생하는 칸 안에 있습니다. 상태는 `OpenLecture` 하나이고 순수 함수 `after`만 바꿉니다. Hub가 보낸 행은 연 것을 바꾸지 않습니다.
- **재생기 (결정 3):** 플랫폼 `MediaPlayer`를 `Sound` 뒤에 둡니다. 새 라이브러리, 권한, 포그라운드 서비스는 없습니다. 어떻게 재생 중인지는 `Playing` 하나이고 그것도 순수 함수 `after`만 바꿉니다. 멈춘 상태에서 소리로 가는 길은 사용자가 누르는 것뿐입니다.
  - 버린 안: Media3(의존성과 배경 재생용 서비스가 따라오는데 배경 재생을 하지 않음).
- **멈추는 때 (결정 4):** 이 휴대폰이 녹음하는 동안(일시정지 포함)에는 재생하지 않습니다. 재생한 소리가 녹음에 들어가기 때문입니다. 녹음 시작, 오디오 포커스를 잃음, 이어폰이 빠짐, 다른 목적지나 다른 앱이나 꺼진 화면에서 멈추고 까닭을 말합니다. 까닭이 사라져도 저절로 이어 재생하지 않습니다. 접고 펴는 것은 떠난 것이 아니라서 계속 재생합니다. 소리가 나는 동안 화면이 꺼지지 않게 합니다. 꺼지면 멈추기 때문입니다.
  - 포커스는 소리가 날 때가 아니라 재생을 누른 때부터 잡습니다. 파일을 받는 동안 이어폰이 빠지거나 통화가 와도 그 뒤에 소리가 나지 않게 하기 위해서입니다. 그래서 받는 동안 다른 앱의 음악이 먼저 멈춥니다. 파일을 받지 못해도 그 음악은 저절로 돌아오지 않을 수 있습니다.
  - 종량제 네트워크에서 큰 파일을 받을지 묻는 동안에는 포커스를 놓고, 받겠다고 하면 다시 잡습니다. 파일이 큰지는 Hub가 답한 뒤에야 알므로, 누른 때에 멈춘 음악은 묻는 동안에도 돌아오지 않을 수 있습니다.
  - 알림음처럼 잠깐 소리를 낮춰 달라는 요청에는 멈추지 않습니다. 저절로 다시 재생하지 않으므로, 알림마다 멈추면 그때마다 사용자가 눌러야 합니다.
  - 버린 안: 배경 재생(서비스와 알림이 필요하고 녹음 알림과 섞임). 포커스가 돌아오면 저절로 재생하기.
- **세그먼트는 저장 단위일 뿐 (결정 4):** 한 녹음으로 보이고, 끝나면 다음 세그먼트로 이어집니다. 시각과 막대는 타임라인이 세그먼트마다 시작을 줄 때만 녹음 전체의 것이고, 아니면 몇 번째 부분인지 말하고 그 부분의 것을 보입니다. 다음 세그먼트가 없으면(purge됨, 행이 아직 오지 않음) 건너뛰지 않고 멈춰 말합니다. 마지막 세그먼트도 타임라인이 센 수와 다르면 끝이라고 하지 않습니다.
  - 다음 세그먼트는 앞의 것이 끝난 뒤에 받습니다. 그래서 이음매에서 잠깐 멈춥니다. 미리 받기는 범위 밖입니다.
- **전사 (결정 4):** 재생하는 세그먼트의 것만 보입니다. 한 세션의 전사를 하나로 잇지 않습니다. 읽는 동안 새로 만든 전사가 와도 바꾸지 않습니다.
  - **줄을 누르면 그 시각부터 재생합니다 (2026-12-23).** 멈춰 있었어도 그렇습니다. 줄을 누르는 사람은 그 말을 듣고 싶은 것이기 때문입니다. 이 휴대폰이 녹음하는 동안에는 자리만 옮기고 까닭을 말합니다. 막대는 자리만 옮기고 재생을 시작하지 않습니다.
  - 버린 안: 줄도 멈춰 있었으면 멈춘 채 옮기기. 줄마다 "재생"을 한 번 더 눌러야 합니다.
- **사진 (결정 6·11):** 찍은 시각으로 부르고 썸네일은 없습니다. 목록을 여는 것만으로 받지 않기 위해서입니다. 근거의 상자는 그리지 않고 사진 전체를 보입니다. 크기는 디코딩하기 전에 PDF 쪽과 같은 상한으로 줄이고, 방향은 EXIF를 따릅니다.
- **가져온 파일 (결정 7):** Hub가 바이트에서 찾은 형식(`detected_mime`)만 봅니다. `audio/*`는 자료 줄에서 재생하고 `image/*`는 사진처럼 엽니다. 영상과 자막은 열지 않고 원본 저장만 됩니다. 앱끼리 같이 쓰는 `Material` 규칙은 바꾸지 않았고, 이 판단은 "강의" 안에만 있습니다.
- **프로세스가 끝난 뒤 (결정 8):** 강의, 노트 판, 연 자료와 그 쪽이나 시각이 돌아오고 녹음은 멈춘 채입니다.
- **purge는 휴대폰의 화면도 닫음 (2026-12-23):** Hub에서 지운 자료, 노트를 보고 있으면 "강의", 수집, Inbox, 카드 복습 어디서든 닫고 지워졌다고 말합니다. purge는 지워 달라는 요청에 대한 답이므로, 이미 연 파일을 계속 보이면 지운 것이 화면에 남습니다. 피드를 끝까지 읽은 뒤에만 그렇게 판단하고, 처음부터 다시 받는 동안에는 닫지 않습니다. 적던 글과 답하던 카드는 닫지 않습니다. 사용자가 만든 것이고 지워 달라고 한 것이 아닙니다.
  - 재생하던 녹음도 멈추고 닫습니다. 강의가 지워지면 그 강의의 녹음도 그렇게 합니다. 휴지통에 간 강의의 녹음은 계속 재생합니다.
  - 버린 안: 이미 연 것은 닫을 때까지 보이기. 사본이 정리되기만 한 때는 이렇게 합니다. 자료는 Hub에 그대로 있기 때문입니다.
- **다른 Hub에 연결하면 모든 뷰어를 바로 닫음 (2026-12-23):** 앞 Hub의 자료는 새 Hub에 없지만 지워진 것도 아닙니다. 지워졌다고 말하지 않고 닫습니다.
  - 버린 안: 문구만 바꾸고 열어 두기. 앞 Hub의 자료가 새 Hub의 화면에 남습니다.

**iPad(D37)와 다른 점:**
- iPad는 세그먼트를 자료 목록에 따로 보이고 하나씩 재생합니다. Android는 녹음 하나로 보이고 이어 재생합니다.
- iPad에서 녹음하지 않으므로 "녹음 중에는 재생하지 않음"은 Android에만 있습니다.
- 전사의 줄을 누르면 그 시각부터 재생한다는 규칙은 둘이 같습니다. 자료를 여는 일과 재생 막대를 옮기는 일은 어느 쪽에서도 재생을 시작하지 않습니다. iPad는 자리만 옮기던 것을 #239에서 고쳤습니다.

**결과와 남는 한계:**
- 근거 네 가지(쪽, 슬라이드, 녹음 시각, 사진)가 노트에서 열리고, 열리지 않으면 까닭을 말합니다. Inbox와 카드의 근거도 같은 화면으로 그 자리에서 엽니다(#236).
- 재생하거나 연 녹음, 전사, 사진은 다른 자료처럼 사본으로 남습니다(500 MB 상한, 정리, purge). 재생하는 동안 사본이 정리되어도 이미 연 파일은 끝까지 들립니다.
- 타임라인이 세그먼트의 시작을 다 주지 않는 녹음에서는 녹음 전체의 시각을 찾지 못합니다. 그런 근거는 시각을 찾지 못했다고 말합니다.
- 전사는 들리는 줄에 색만 있고, 그 줄을 따라 스크롤하지 않습니다. 근거나 막대로 자리를 옮긴 때만 그 줄로 갑니다.
- 소리, 실제 기기의 디코딩과 이동의 정확도, 통화와 이어폰, Fold의 실물, TalkBack은 [사내] #53에서 봅니다.

## D44. Hub 실행: serve 설정, 런처, `open`, `stop --wait`, migration 전 사본 (#286, 2026-12-29)

**문제:** Python·git을 모르는 사람이 설치 프로그램으로 Hub를 쓰려면(#287) 명령 없이 켜고, 고치고, 업데이트할 수 있어야 합니다. serve 옵션은 작업 인자에만 있어 `autostart register`를 다시 하면 이번에 주지 않은 옵션이 사라졌습니다. `campuslife-hubw`에는 절대 경로가 들어 있어 설치 폴더를 옮기면 깨집니다. `open`은 도는 Hub가 없으면 실패했습니다. `stop`은 프로세스가 끝나기 전에 돌아와서 곧바로 설치 폴더를 지울 수 없었습니다. migration 전으로 돌아갈 길은 사용자가 손으로 한 백업뿐이었습니다.

**결정** (오케스트레이터 결정, #286 계약서의 결정 3·4·5·6·8·9와 PR2 지시)
- **serve 옵션의 소유자는 data root의 `serve.json` 하나입니다.** 기본값과 다른 옵션만 담고, `serve_settings`만 읽고 씁니다. 임시 파일에 쓰고 바꿔 놓으므로 중간에 끊기면 옛 파일이 남습니다.
  - 플래그, 파일, 기본값의 순서로 정합니다. 플래그는 그 실행에만 듣고 파일을 바꾸지 않습니다.
  - `campuslife-hub settings show|set|unset`이 플래그와 같은 검사로 바꿉니다. 도는 Hub는 다음에 시작할 때 따릅니다. 옵션이 든 옛 작업이 켜진 채 남아 있으면 그 작업이 Hub를 시작할 때는 다릅니다(아래).
  - 읽고 쓰는 동안 `serve.json.lock`을 잡으므로 동시에 바꿔도 서로 지우지 않습니다. 10초를 기다려도 잡지 못하면 바꾸지 않고 실패합니다.
  - 읽을 수 없는 파일이나 플래그가 거부할 값이 있으면 serve는 파일, 옵션, 고치는 방법을 말하고 시작하지 않습니다. 기본값으로 조용히 시작하면 포트나 `public_url`이 바뀐 것을 알 수 없습니다. 이 버전이 모르는 옵션은 더 새 버전이 쓴 것이므로 그대로 둡니다.
  - 백업 세대에 넣지 않습니다. 포트, 경로, `public_url`은 자료가 아니라 그 PC의 것입니다. 비밀 값도 담지 않습니다.
  - 버린 안: 작업 XML을 읽어 되쓰기(인코딩과 인자 해석을 부르는 쪽마다 알아야 함), 플래그가 파일도 바꾸기(시험 삼아 한 번 준 값이 남음).
- **작업에는 `--root R serve`만 있습니다.** `autostart register`에 준 옵션은 `serve.json`에 쓰고, 주지 않은 것은 그대로 둡니다.
  - **옛 버전이 등록한 작업의 옵션은 말없이 사라지지 않습니다**(2026-12-29, PR #294 리뷰). `serve.json`이 없는 동안 이 data root의 설정이 필요한 명령은 모두 한 함수(`task_settings`)로 옵션을 옮깁니다. Hub를 시작하려는 `open`, `settings show`·`set`·`unset`, `autostart register`입니다. 기본값으로 뜬 Hub는 휴지통을 1년 두던 사람의 자료를 한 시간 뒤에 지울 수 있습니다.
    - 작업은 이름이 아니라 실행하는 것으로 찾습니다. 명령을 해석해 이 Hub의 CLI, `serve`, 같은 data root인 것만 봅니다. 다른 작업은 건드리거나 말하지 않고, 읽을 권한이 없는 작업은 건너뜁니다. 작업 스케줄러의 맨 위 폴더만 봅니다.
    - 작업이 여럿이고 옵션이 다르거나(옵션이 없는 작업도 셉니다), `serve`가 받지 않는 옵션이 있으면 아무것도 쓰거나 시작하지 않고 작업 이름과 할 일을 말합니다. `open`은 한국어 창으로도 말합니다.
    - 한국어 창은 명령을 시키지 않습니다. 명령을 모르는 사람은 옛 작업의 옵션을 버리는 명령인지 가릴 수 없기 때문입니다. 받지 않는 옵션은 작업 스케줄러에서 그 작업 안에서 고치게 하고, 작업을 지우면 옵션도 사라진다고 말합니다. 작업 스케줄러가 답하지 않으면 잠시 뒤에, 그다음에는 PC를 다시 시작한 뒤에 다시 열라고 합니다. 명령은 영어 이유에 있고, 옛 작업의 옵션을 함께 주라는 말이 그 앞에 있습니다. 버린 안: 창에 조건을 붙여 명령을 두기(조건을 판단할 수 없음).
    - 파일이 생긴 뒤에는 작업의 옵션을 옮기지 않습니다. 하지만 옵션이 든 작업이 켜진 채 남아 있으면 그 작업이 Hub를 시작할 때는 그 옵션이 파일보다 먼저이고, `serve`가 받지 않는 옵션이면 Hub가 시작하지 않습니다. 그래서 `settings show`·`set`·`unset`은 매번 작업을 보고, 어느 작업인지와 끝내는 명령을 말합니다. 꺼 둔 작업(작업이나 모든 트리거가 꺼짐)은 옵션만 옮기고, 시작이나 `register`는 말하지 않습니다. `register`가 그 작업을 다시 켜기 때문입니다. 작업 스케줄러에 물을 수 없어도 바꾼 것은 그대로이고 종료 코드도 같습니다. 파일이 있을 때 `open`은 작업을 보지 않습니다.
    - `register`는 바꿔 쓴 작업의 옵션 가운데 설정에 같은 값으로 남지 않은 것만 말합니다. 읽을 수 없던 옵션은 그대로 보여 주고 직접 견주게 합니다. 그 작업이 다른 data root의 것이었으면, 그 작업이 이제 그 Hub를 시작하지 않는다고 말합니다(복원한 root가 기본 이름을 넘겨받아야 하므로 바꿔 쓰기는 함). 같은 data root의 다른 작업은 옵션, 지우는 명령과 함께 알려 주기만 합니다. Hub를 실행하지 않거나 data root가 거부되는 작업은 바꿔 쓰지 않습니다. 작업 스케줄러가 답하지 않아 옛 작업을 보지 못한 채 등록했으면, 같은 이름의 작업이 있었을 경우 그 작업은 바뀌고 설정에 없던 옵션은 함께 사라졌다고 말합니다.
    - 버린 안: 옵션을 옮길 때 작업을 옵션 없이 다시 등록하기(사용자가 고친 작업을 `open`이 바꾸게 되고, 중간에 실패해도 말할 곳이 없으며, `settings`가 없는 버전으로 돌아가면 옵션을 잃음).
    - 버린 안: 경고만 하기(경고를 본 때는 이미 휴지통이 비었을 수 있음), 기본 이름만 보기(README가 `--name`을 안내함).
  - 작업은 `schtasks /Query`가 아니라 Task Scheduler의 COM으로 읽습니다. schtasks는 콘솔 코드 페이지로 출력해, 그 페이지에 없는 글자가 든 경로를 잃습니다.
- **런처는 `pythonw.exe -I -m campuslife_hub.cli`입니다.** 작업과 `open`이 같은 것을 쓰고, 설치한 폴더와 git checkout에서 같습니다. `campuslife-hubw`는 이미 등록된 작업을 위해 남깁니다.
- **`open`은 도는 Hub가 없으면 시작합니다.** Hub가 답할 때까지 기다려(최대 180초) 1회용 링크를 엽니다. 시작한 Hub는 그 명령과 창보다 오래 살고 콘솔이 없습니다. `--no-browser`도 Hub를 시작합니다. 이 플래그는 링크를 어떻게 줄지만 정합니다.
  - 여러 번 동시에 열거나 로그온 작업과 겹치면 `hub.lock`을 잡은 하나만 남고, 나머지는 그 Hub의 링크를 엽니다.
  - 시작하지 못하면 Hub가 파일로 남긴 이유를 말합니다. 터미널에서는 글과 종료 코드 1이고, pythonw에서는 한국어 창입니다. 창에는 할 일, Hub가 말한 이유(영어 그대로), 로그 위치가 있습니다.
  - 180초가 지나도 시작한 Hub를 끝내지 않습니다. migration 중일 수 있기 때문입니다.
- **`stop --wait`는 Hub의 프로세스와 그것이 띄운 프로그램이 모두 끝나고 lock이 풀린 뒤에 돌아옵니다.** 도는 Hub가 없으면 성공입니다. 60초가 지나면 실패합니다. Hub만 말합니다. 창을 띄운 `open`이나 죽은 Hub가 남긴 프로그램도 설치 폴더에서 돌 수 있으므로, 설치 프로그램은 폴더를 지우기 전에 그 폴더에서 도는 프로그램을 따로 찾습니다(PR #294 리뷰). 버린 안: `open`도 Job Object에 넣기(설치 프로그램은 어차피 더 넓게 봐야 함).
  - lock만 보면 안 됩니다. Hub는 도구의 버전을 묻고 나서 lock을 잡고, 프로세스가 끝나기 전에 놓습니다. Windows는 프로세스가 끝날 때까지 실행 파일을 잡고 있습니다. 그래서 serve는 data root 이름을 가진 Job Object에 들어가고, 자식도 함께 들어갑니다. 버린 안: pid 파일(Hub가 죽으면 다른 프로그램의 pid가 됨).
- **migration 전에 DB 사본 하나를 `database\campuslife-schema-<N>.sqlite3`로 둡니다.** N은 사본의 스키마 번호입니다. SQLite Backup API로 만들고 `integrity_check`를 통과한 뒤에만 migration을 시작합니다. 만들지 못하면 migration을 하지 않습니다. 단점: 업데이트할 때 DB 크기만큼 디스크가 더 필요합니다.
  - 하나만 둡니다. 다만 migration이 중간에 실패하면 처음 만든 사본을 끝날 때까지 바꾸지 않습니다. 중간 스키마의 사본은 옛 버전도 열지 못하기 때문입니다.
  - purge(U2)는 사본도 지웁니다. 만든 지 30일이 지나면 Hub가 시작할 때나 1시간마다 하는 정리 때 지웁니다. migration이 끝나지 않은 동안에는 지우지 않습니다. 휴지통에서 만료된 Item은 그때까지 사본에 남습니다. 수동 백업(U3)은 그대로입니다.
  - 사본을 제자리에 바로 놓지 않습니다. 사본의 `epoch`는 업데이트한 Hub와 같아서, 이미 앞서 간 장치가 바뀐 것을 알지 못합니다(D3). 새 `epoch`를 주는 명령은 `restore`뿐이므로, 옛 버전으로 사본을 백업 세대로 만든 뒤 복원합니다. 순서는 `services/agent/README.md`의 "되돌리기"에 있습니다.
- **로그인이 끝난 화면은 한국어입니다.** 시작 메뉴에서 CampusLife를 열라고 말하고, git checkout을 위한 명령도 함께 적습니다. 로그인 규칙은 바뀌지 않았습니다.

**대체한 것:** D21 E1의 non-editable 설치에 대한 말, E21의 런처와 작업 인자, D23이 버린 "DB 저장"(설정 파일에 저장함)과 작업 인자의 두 플래그, D30의 autostart 인자.

**결과와 남는 한계:**
- 가상 환경(`.venv`)의 `pythonw.exe`는 진짜 python을 띄우고 기다리는 작은 프로그램입니다. `stop --wait`는 진짜 python까지만 확인합니다. 이 프로그램은 바로 뒤에 끝나고, 설치 프로그램이 넣는 python에는 없습니다.
- 이 버전보다 옛 Hub가 도는 동안에는 `stop --wait`가 lock만 봅니다.
- 직접 실행한 `serve`는 작업을 보지 않습니다. 작업 스케줄러의 하위 폴더에 등록한 작업도 찾지 않습니다.
- 콘솔 출력과 설정 화면은 아직 영어입니다. 휴대폰 연결 준비 화면은 D46입니다.

## D45. Windows 설치 파일 `CampusLife-Setup.exe` (#286, 2026-12-29)

**문제:** Hub를 설치하려면 git, uv, Python을 깔고 명령을 여덟 번 넣어야 했습니다. 업데이트와 제거도 명령이었습니다. 명령을 모르는 사람은 쓸 수 없고(#287), 순서를 틀리면 도는 Hub가 파일을 쥐어 반만 바뀐 폴더가 남습니다.

**결정** (오케스트레이터 결정, #286 계약서의 결정 1·2·5·7·10·14와 PR3 지시. 이유와 버린 안은 구현자가 적음)
- **Inno Setup 6으로 만든 설치 파일 하나입니다.** 관리자 권한 없이 이 사용자의 `%LOCALAPPDATA%\Programs\CampusLife`에 설치합니다. Python과 패키지가 모두 들어 있어 설치할 때 내려받는 것이 없습니다.
- **명령 하나가 커밋에서 설치 파일을 만듭니다**(`packaging/windows/build.py`).
  - 내려받는 것은 python-build-standalone의 Python 3.12와 Inno Setup 둘이고, 버전과 sha256이 코드에 있습니다. 다르면 쓰지 않습니다. 패키지는 `uv.lock`의 해시로, wheel만, 개발용을 빼고 설치합니다.
  - Python이 찾는 모듈의 경로는 `python312._pth`가 정합니다. 그 PC의 다른 Python, `PYTHONPATH`, 레지스트리가 끼어들지 못합니다.
  - 모든 모듈을 미리 컴파일하고, 원본의 시각을 보지 않는 형식(`UNCHECKED_HASH`)으로 둡니다. 쓰는 동안 프로그램 폴더에 아무것도 쓰이지 않으므로, 업데이트와 제거는 설치 파일이 넣은 것만 만납니다.
  - Python, Python에 든 라이브러리, 모든 패키지, Inno Setup의 라이선스 글을 `licenses` 폴더에 모읍니다. 라이선스 글이 없는 패키지가 있으면 빌드가 실패합니다.
  - 버린 안: PyInstaller·Nuitka(`sys.executable`이 앱 자신이 되어 자식 실행이 깨짐), MSIX(`WindowsApps`를 Hub가 거부함), embeddable Python(3.12의 새 Windows 바이너리가 없음), 설치할 때 `uv sync`(네트워크에 기댐). 단점: 파일이 크고, Python의 보안 갱신은 새 설치 파일로만 갑니다.
- **설치 파일은 data root에 아무것도 쓰거나 지우지 않습니다.** Hub의 명령만 합니다. 프로그램을 복사한 뒤 방금 설치한 Python으로 `campuslife_hub.setup_steps`의 단계를 하나씩 실행하고, 단계가 파일에 남긴 한국어를 보여 줍니다. 판단이 Python에 있으므로 Windows 없이 시험합니다. 버린 안: Inno Setup의 스크립트가 `cli`의 영어 출력을 읽어 판단하기.
- **순서:** 설치해도 되는지 묻기(`look`), 이 폴더에서 도는 Hub를 끝내기(`end`), 옛 `python` 폴더를 치우기, 복사, 그다음 단계 `stop`(git checkout의 Hub), `init`, `register`, `start`, `others`(이 Hub를 시작하는 다른 작업)입니다.
  - 복사한 뒤의 단계가 실패하면 마지막 화면이 이유와 할 일을 말하고, 종료 코드는 102부터 단계의 순서대로입니다. 다시 실행하면 어디서 끊겼든 이어집니다.
  - 그 전에 거부하면 7, 더 새 버전이 있으면 1로 끝나고, 프로그램과 자료를 바꾸지 않습니다. DB는 옛 버전으로 돌아갈 수 없기 때문입니다. `look`이 거부하면 Hub도 그대로 돌고, 옛 프로그램을 치우지 못한 때에는 Hub가 멈췄을 수 있습니다.
- **`look`과 `end`는 설치할 프로그램이 답합니다.** 새 `python` 폴더를 먼저 `{tmp}`에 풀어 실행합니다. 옛 프로그램은 없거나, 손상되었거나, 이 질문을 모르는 옛 버전일 수 있으므로 묻지 않습니다. 그래서 옛 프로그램이 어떤 상태이든 답이 같습니다. 새 프로그램이 이 PC에서 실행되지 않으면(스마트 앱 컨트롤 등) 옛 프로그램이 있는 채로 그것을 압니다. 단점: 복사 전에 임시 폴더에 한 번 더 풀므로 그만큼의 시간과 디스크가 듭니다. 버린 안: 옛 프로그램에 묻기, 복사한 뒤에 묻기(거부할 때는 이미 옛 프로그램이 없음).
- **이 폴더에서 도는 Hub는 그 Hub의 data root로 끝냅니다.** 명령줄의 `--root`를 읽어 하나씩 `stop --wait`를 하고, 강제로 끝내지 않습니다. 기본 data root만 끝내면 다른 data root의 Hub가 남아 업데이트도 제거도 할 수 없습니다. 무엇인지 Windows가 말해 주지 않는 프로그램이 돌면(관리자 권한으로 켠 Hub 등) 기본 data root의 Hub에 한 번 끝내라고 한 뒤에 거부합니다. 직접 켠 다른 data root의 Hub였으면, 끝냈고 다시 시작하지 않았다고 말합니다.
- **옛 프로그램은 통째로 옮긴 뒤에만 지웁니다.** `python`을 `python.old`로 바꾸는 것이 되거나 안 되거나 둘 중 하나이므로 반만 지운 폴더가 생기지 않습니다.
  - 옮기기 전에 그 폴더에서 도는 프로그램을 찾습니다. `open`의 창과, 죽은 Hub가 남긴 파일 읽는 프로그램은 잃을 것이 없으므로 끝냅니다. Hub나 사용자가 직접 실행한 프로그램이면 이름을 말하고 기다렸다가 다시 시도하게 합니다.
  - 프로그램이 도는 폴더도 Windows는 이름을 바꿔 줍니다(CI에서 확인). 그래서 이름을 바꾸는 것만으로는 알 수 없고, `python.exe`와 `pythonw.exe`에 쓸 수 있는지도 봅니다. 목록에 나오지 않는 다른 사용자의 프로그램도 이것으로 압니다.
  - 버린 안: Inno Setup의 `CloseApplications`(Restart Manager는 Hub를 하던 일과 함께 끝내고, 무엇을 끝내도 되는지 가리지 못함), 파일을 하나씩 덮어쓰기(옛 버전의 모듈이 남음).
- **사용자가 정한 것은 업데이트 뒤에도 그대로입니다.**
  - 꺼 둔 자동 시작은 꺼진 채 등록하고, 마지막 화면이 켜는 방법을 말합니다. `autostart register`를 직접 실행하면 켜집니다.
  - 작업이 없는데 data root에 DB가 있으면 작업을 만들고, 마지막 화면이 그 사실과 끄는 방법을 말합니다. 사용자가 지운 것인지, `register` 전에 끊긴 설치나 제거한 뒤의 재설치인지는 남은 것만으로 가릴 수 없습니다. 지운 사실을 따로 적어 두지 않는 까닭은, 잘못 읽으면 Hub가 말없이 시작하지 않고 장치의 동기화가 멈추기 때문입니다. 끄려면 지우지 말고 '사용 안 함'으로 둡니다.
  - 옛 작업의 옵션은 `register`처럼 `serve.json`으로 옮깁니다. 작업끼리 옵션이 다르거나, `serve`가 받지 않는 옵션이 있거나, 작업 스케줄러가 답하지 않으면 멈추고 할 일을 말합니다. 설치 파일이 옵션을 대신 정하지 않습니다.
  - 작업 스케줄러가 답하지 않으면 `serve.json`이 있어도 멈춥니다. 꺼 둔 작업인지 알 수 없기 때문입니다.
  - 같은 이름의 작업이 다른 data root의 것이면 멈춥니다. `autostart register`는 바꿔 쓰지만, 설치 파일을 실행한 사람은 다른 data root를 고른 적이 없으므로 말없이 다른 자료로 바뀝니다. 그 작업의 data root를 말없이 따라가지도 않습니다. 시작 메뉴의 `open`은 여전히 기본 data root를 보므로 빈 Hub가 열리기 때문입니다. 그 폴더에 자료가 있으면 멈춘 화면이 그 폴더를 `CAMPUSLIFE_ROOT`에 적으라고 말합니다.
  - 작업의 폴더에 무엇이 남았는지로 셋을 가릅니다. `database/campuslife.sqlite3`이 있으면 다른 자료의 작업이므로 위와 같이 멈춥니다. 그 파일은 없고 `database`나 `blobs`가 있거나, 새 위치에는 없는 `serve.json`이나 `provider-keys`가 있으면 일부만 옮긴 것이므로, 남은 것의 이름을 말하고 옮긴 자료 곁에 두라며 멈춥니다. 바꿔 쓰면 설정이나 원본 파일을 말없이 잃습니다. 그 밖의 것(`logs`, `cache` 등)만 있거나 아무것도 없으면 옮긴 것으로 봅니다.
  - 자료를 옮긴 뒤의 작업은 `CAMPUSLIFE_ROOT`가 적혀 있고 그곳에 DB가 있을 때만 바꿔 씁니다. 옵션과 꺼 둔 상태는 checkout의 작업처럼 이어집니다. 마지막 화면은 전과 지금의 위치, 이어받은 옵션, 되돌리는 방법을 말하고, 자료를 옮겼다고 단정하지 않습니다. 변수가 다른 Hub의 자료를 가리키고 작업의 드라이브가 빠져 있어도 같은 조건이 되기 때문입니다. 두 조건 가운데 하나라도 아니면 멈춥니다. 변수를 잊었거나 드라이브를 연결하지 않은 사람이 기본 폴더의 빈 Hub나 옛 자료를 말없이 받게 되기 때문입니다. 버린 안: 사용자에게 작업을 지우라고 하기(`--trash-days`처럼 그 작업에만 적힌 설정이 사라짐).
  - 이름이 다른 작업이 이 Hub를 시작하면 지울지 묻습니다. 조용히 설치할 때는 지우지 않고 로그에 남깁니다.
- **제거는 자료를 남깁니다.** 이 설치를 실행하는 작업만 지우고, 지운 작업마다의 data root와 기본 data root, `tailscale serve`를 끄는 한 줄을 말합니다. 옛 프로그램을 치우지 못하면 아무것도 지우기 전에 멈춥니다.
  - 설치된 Python이 실행되지 않으면(백신, 끊긴 복사) 설치 파일의 스크립트가 같은 일을 합니다. 작업 스케줄러의 COM으로 이 프로그램의 `pythonw.exe`를 실행하는 작업만 찾아 지우고, 고정된 문장으로 같은 것을 말합니다. 지운 작업의 data root는 명령줄을 풀지 않고 명령 그대로 보이며 `--root` 뒤를 보라고 합니다. 사람이 쓴 `--root=`나 환경 변수까지 풀어 읽는 일을 스크립트에 한 번 더 두면 Python 쪽과 어긋나 틀린 폴더를 말하게 됩니다. 작업을 확인하거나 지우지 못하면 직접 지우는 방법을 말합니다. 이 판단만은 Python 밖에 한 번 더 있습니다. 손상된 프로그램도 제거할 수 있어야 하기 때문입니다.
- **폴더는 `%LOCALAPPDATA%\Programs\CampusLife` 하나입니다.** 다른 `/DIR`은 바꾸는 것 없이 거부합니다. 업데이트가 `python` 폴더를 통째로 지우므로, 고른 폴더에 있던 사용자의 `python`을 지울 수 있습니다. 버린 안: 그 `python`이 누구의 것인지 짐작하기.
- **프로그램 폴더 안에 Hub의 자료가 있으면 지우지 않고 거부합니다.** data root를 이 폴더 안에 두는 것은 막혀 있지 않습니다(`CAMPUSLIFE_ROOT`, `--root`). 업데이트와 제거는 무엇을 멈추기 전에, 그리고 폴더를 치우기 바로 전에 폴더 안을 직접 찾아보고, 자료가 있으면 그 위치와 옮기는 방법을 말하며 거부합니다. 가리키는 것(환경 변수, 작업, 도는 Hub)만 보면, 그 작업을 지우거나 그 Hub를 끝낸 다음에는 자료가 있는 줄 모르고 지웁니다.
  - 자료 폴더로 보는 것은 바로 안에 `database`·`blobs`·`generations` 폴더, `campuslife-backup.json`, `campuslife….sqlite3` 파일 가운데 하나라도 있는 폴더입니다. data root, 백업, 옮기기 전의 사본과, 일부를 옮기고 남은 것이 모두 여기에 듭니다. 이 이름이 하나도 남지 않은 나머지(`logs` 등)와 Hub가 쓰지 않은 사용자의 파일은 알아보지 못합니다. `serve.json`과 `provider-keys`만 남은 것은 환경 변수나 이 프로그램의 작업이 그 폴더를 가리킬 때 `look`과 `end`가 알아보고 거부합니다. 설치 파일이 넣는 것에는 이 이름이 없고, Hub의 이름과 같은지는 시험이 봅니다. 끊긴 업데이트가 남긴 `python.old`도 봅니다. 볼 수 없는 폴더가 있으면 거부합니다.
  - 가장 바깥의 자료 폴더를 통째로 옮기라고 합니다. 백업의 세대만 옮기면 원본 파일이 든 `blobs`가 남아 그 세대를 복원할 수 없기 때문입니다. 프로그램 폴더 자체가 data root이면(`--root .`) 그 안에서 자료인 것의 이름을 말합니다.
  - 기본 data root나 `CAMPUSLIFE_ROOT`의 폴더가 그 안에 있으면 쓰는 자료이므로, 변수에 적을 곳까지 정확히 말합니다. 그 밖에는 쓰는 자료인지 알 수 없어, 백업이나 옛 자료이면 옮기기만 하고 쓰던 자료이면 `database/campuslife.sqlite3`이 든 폴더를 적으라고 두 경우를 말합니다. 작업의 명령을 읽어 짐작하지 않습니다. 짐작이 틀리면 옛 자료나 빈 Hub가 열립니다.
  - 링크는 따라가지 않습니다. 지울 때도 Inno Setup은 링크만 지우고 그 너머는 건드리지 않습니다(6.7.4의 `DelTree`).
  - 이 판단의 주인은 설치 파일의 스크립트입니다. Python이 실행되지 않거나 작업 스케줄러가 답하지 않아도 지켜야 하기 때문입니다. `look`은 `CAMPUSLIFE_ROOT`가 프로그램 폴더 안을 가리키면 자료가 아직 없어도 거부합니다.
  - 버린 안: 자료를 대신 옮기기(도중에 끊길 수 있고, 명령을 직접 넣어야 생기는 경우임), 설치한 파일의 목록과 견주기.
- **`schtasks`는 60초까지 기다립니다.** 작업을 읽을 때와 같습니다. CI에서는 작업 등록을 포함한 설치 전체가 30초쯤이므로 답하는 PC에는 넉넉합니다. 설치하는 중에는 취소할 수 없으므로 끝없이 기다리면 안 됩니다.
- **`hub.yml`의 `installer` job이 설치 파일의 시험입니다.** 한글과 띄어쓰기가 든 이름의 표준 사용자를 만들어 설치, 업데이트, 거부, 제거를 합니다. 아무것도 업로드하지 않습니다. 서명도 릴리스도 아닌 파일을 누가 받아 쓰지 않게 하기 위해서입니다. *(D47로 대체됨: 릴리스 실행이 부를 때만 시험한 설치 파일을 artifact로 남김)*

**결과와 남는 한계:**
- 설치 파일에 서명이 없습니다. 버린 안: OV 인증서(유료이고 처음에는 경고가 남), SignPath(OSI 라이선스와 기존 릴리스가 필요함). [Microsoft의 문서](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation)는 서명이 없는 파일에 "Windows protected your PC"가 나오고 "Run anyway"를 골라야 하며, 새 버전마다 평판을 처음부터 쌓는다고 합니다. 스마트 앱 컨트롤이 켜진 Windows 11은 평판이 없는 서명 없는 파일을 막고, [개별 앱만 허용하는 방법은 없습니다](https://support.microsoft.com/ko-kr/topic/스마트-앱-컨트롤-faq-285ea03d-fa88-4d56-882e-6698afdb7003).
- Python에 든 Microsoft의 `vcruntime140.dll`에는 따로 된 라이선스 글이 없습니다.
- x64 Windows만 지원합니다. ARM64 PC에서는 시험하지 않았습니다.
- 옛 프로그램을 지운 뒤 새 프로그램을 복사하므로, 복사하는 중에 PC가 꺼지면 설치 파일을 다시 실행할 때까지 Hub를 열 수 없습니다. 자료는 그대로입니다.
- 실제 PC에서의 로그온 자동 시작은 #14가 확인합니다.

## D46. "휴대폰 연결" 화면 (#286, 2026-12-30)

**문제:** 휴대폰을 연결하려면 Tailscale 관리 콘솔에서 두 가지를 켜고, `tailscale serve`와 `tailscale-check`를 실행하고, 그 출력을 `settings set --public-url`로 저장하고, Hub를 다시 시작해야 했습니다. 명령을 모르는 사람은 할 수 없고, 순서가 틀리면 PC 이름이 공개 기록에 영구히 남습니다.

**결정** (#286 계약서의 결정 8과 PR4 지시. *구현자 판단*이라고 적은 것은 구현하며 정했습니다)
- **admin 리스너의 `/phone`이 지금 할 일 하나와 "다시 확인"만 보여 줍니다.** 단계는 저장하지 않고, 화면을 열 때마다 `tailscale status --json --peers=false`와 `tailscale serve status --json`의 답으로 정합니다(`phone_setup.look`). 순서는 설치, 실행·로그인, 이름 확인, MagicDNS, HTTPS 인증서, 연결 켜기, 끝입니다.
  - `tailscale`은 이 화면을 열거나 그 단추를 누를 때만 부릅니다. Hub가 시작할 때나 Devices를 열 때는 부르지 않습니다(D23).
  - Hub는 인터넷에 요청하지 않습니다. 설치 파일과 관리 콘솔은 링크로만 엽니다.
- **이름은 HTTPS를 켜기 전에 전체를 보여 주고 사용자가 확인합니다.** 확인은 그 이름에만 듣습니다. 이름이 바뀌면 다시 묻습니다. 인증서를 켜 둔 tailnet이거나 이미 HTTPS로 내놓은 이름이면 벌써 공개되었을 수 있다고 말합니다. 인증서를 실제로 받았는지는 `tailscale`의 어떤 출력에도 없습니다.
- **단추는 도는 Hub의 sync 포트만 `tailscale serve --bg`로 넘깁니다.** 포트는 폼에서 받지 않습니다. 명령 앞뒤로 `tailscale`에 다시 묻고, `tailscale_check.judge`가 받아들일 때만 `public_url`을 `serve.json`에 저장하고 도는 Hub의 값도 바꿉니다. 그래서 다시 시작하지 않아도 장치를 추가할 수 있습니다.
  - Funnel은 켜지도 끄지도 않습니다. Funnel이 켜져 있거나 admin 포트가 나가 있으면 멈추고 끄는 방법을 말합니다.
  - 443에 다른 것이 있으면 보여 주고 멈춥니다. `serve --bg`는 같은 경로의 것을 말없이 바꾸기 때문입니다. 이 화면이 넣은 설정이라고 확실할 때만 새 sync 포트로 바꿉니다. 이름과 대상이 우리가 적어 둔 것과 같고 다른 경로가 없어야 합니다.
  - 명령 창에서 도는 foreground serve는 `tailscale-check`가 받아들여도 이 화면은 받지 않습니다(*구현자 판단*). 창을 닫으면 사라지고, `--bg`가 그 자리를 넘겨받지 못합니다.
  - 이미 폴더나 Unix 소켓을 내놓고 있는 PC에서는 Tailscale이 어떤 변경에도 Windows 관리자 권한을 요구합니다(`ipn/localapi/serve.go`). 화면은 관리자 터미널에 넣을 한 줄과, 관리자 권한 없이 내놓은 것을 모두 지우는 다른 방법을 말합니다. 다른 관리자 계정으로 연 터미널은 듣지 않습니다. Tailscale이 지금 쓰는 사용자의 연결만 받기 때문입니다.
  - 명령 뒤의 상태를 볼 수 없으면 켜졌을 수도 있다고 말하고 주소를 저장하지 않습니다.
  - 동시에 두 번 눌러도 한 번만 하고 같은 답을 줍니다. 명령은 30초, 질문은 15초까지 기다리고, 그 사이에도 장치에 답합니다. Hub가 끝나면 부른 프로그램도 끝납니다.
  - Tailscale이 동의를 물으면(`serve`가 링크를 출력하고 기다림) 링크가 나온 순간 명령을 끝내고 링크를 보여 줍니다.
- **`tailscale`의 말은 믿지 않습니다.** 답은 256 KiB까지만 받고(다른 장치를 뺀 `status`는 몇 KB, serve 설정은 하나에 100바이트쯤), 실패한 까닭은 8 KiB까지만 남깁니다. 더 긴 답은 이해하지 못한 답으로 다룹니다. 장치에 답하는 일이 멈추지 않게 하기 위해서입니다. PATH의 폴더도 이벤트 루프 밖에서 찾고, 제한 시간 안에 찾지 못하면 답하지 않은 것으로 다룹니다. 모양이 다른 JSON은 읽는 곳에서 거부하고, 글은 이스케이프하고 그 안의 주소는 뺍니다. 링크는 `https`이고 호스트가 `login.tailscale.com`이나 `console.tailscale.com`일 때만 보여 줍니다. 프로그램은 PATH의 절대 경로나 설치 프로그램의 자리(`%ProgramFiles%\Tailscale`)에서만 찾습니다. Tailscale을 설치할 때 돌고 있던 Hub는 옛 PATH를 갖고 있기 때문입니다.
- **`tailscale.json`이 `tailscale`에 물을 수 없는 둘을 가집니다**(*구현자 판단*). 확인한 이름과, 이 화면이 serve에 넣은 이름·대상입니다. 넣을 것은 명령을 부르기 전에 적습니다. 답을 듣지 못해도 넣었을 수 있기 때문입니다. 전에 넣어 아직 남아 있는 것도 함께 두고, 적지 못하면 명령을 부르지 않습니다. 명령 뒤에 상태를 보면 실제로 남아 있는 것만 두고 지웁니다. 나중에 다른 프로그램이 같은 대상을 내놓아도 우리 것으로 보지 않기 위해서입니다. 상태를 보지 못했거나, 관리자 터미널에 넣을 줄을 안내했으면 그대로 둡니다. data root에 있고 백업하지 않습니다. 지워지거나 읽을 수 없으면 다시 묻고, 이미 있는 설정은 우리 것이 아닌 것으로 봅니다. 버린 안: `serve.json`에 넣기(serve 옵션이 아니고 `settings`가 모르는 키가 됨), 대상이 `127.0.0.1`이면 우리 것으로 보기(다른 프로그램도 같은 모양을 씀).
- **`--public-url` 플래그가 이름과 다르면** 저장해도 듣지 않으므로(D44) 저장하지 않고 그렇게 말합니다.
- **PC의 이름이 바뀌면** 이 화면이 알아채고, 이미 연결한 기기에 무슨 뜻인지와 두 가지 방법(이름을 되돌리기, 새 이름으로 다시 연결하기)을 말합니다. Devices는 이 화면이 마지막에 본 이름으로 같은 경고를 하고 장치 추가를 막습니다. 본 이름은 메모리에만 있으므로 Hub를 다시 시작하면 이 화면을 열 때까지 경고하지 않습니다(*구현자 판단*). 버린 안: Devices가 `tailscale`에 묻기(D23, 화면이 15초까지 늦어질 수 있음).
- **`tailscale-check`의 포트와 `public_url`은 플래그, 도는 Hub, `serve.json`, 기본값의 순서입니다.** 어느 것을 썼는지 함께 출력합니다. admin `/api/status`가 `ports`를 내보냅니다. 종료 코드는 그대로입니다.
  - 443의 사이트는 지금 이름의 것만 셉니다(*구현자 판단*). serve는 요청한 이름으로 사이트를 찾으므로, 이름을 바꾸기 전의 사이트는 아무에게도 답하지 않습니다. 전에는 그것만 있어도 ok였습니다.
  - admin 포트로 가는지는 주소를 resolver처럼 읽어 판정합니다. `127.1`, `2130706433`, 16진수와 8진수, `localhost.`, 포트가 없는 URL도 봅니다. hosts 파일에만 있는 이름은 알지 못합니다.

**근거:** Tailscale v1.106.7(커밋 `d2641f8f`)의 소스와 공식 문서입니다. [serve](https://tailscale.com/docs/features/tailscale-serve), [HTTPS 인증서](https://tailscale.com/docs/how-to/set-up-https-certificates), [장치 이름](https://tailscale.com/docs/concepts/machine-names), [MagicDNS](https://tailscale.com/docs/features/magicdns), [Windows MSI](https://tailscale.com/docs/install/windows/msi). 소스는 `cmd/tailscale/cli/serve_v2.go`(`runServeCombined`), `serve_legacy.go`(`enableFeatureInteractive`), `ipn/serve.go`, `ipn/localapi/serve.go`(`authorizeServeConfigForGOOSAndUserContext`), `ipn/ipnserver/server.go`(`checkConnIdentityLocked`), `ipn/ipnlocal/local.go`(`CheckIPNConnectionAllowed`), `ipn/ipnlocal/serve.go`(`webServerConfig`, `validateServeConfigUpdate`), `ipn/ipnstate/ipnstate.go`입니다. 무인 모드는 [Run unattended](https://tailscale.com/docs/how-to/run-unattended)를 따랐습니다.

**대체한 것:** D23의 `hub_url` 설정 방법과 `tailscale-check`가 비교할 값, D22의 443 판정.

**결과와 남는 한계:**
- 시험은 `tailscale`을 대신하는 프로그램으로 합니다. 실제 tailnet에서는 #39가 확인합니다.
- 물은 뒤 `serve --bg`가 실행되기 전에 다른 프로그램이 443을 차지하면 바꿔 쓸 수 있습니다. CLI에는 조건을 붙여 바꾸는 방법이 없습니다.
- 첫 연결은 인증서를 받느라 늦거나 한 번 실패할 수 있습니다. 화면이 그렇게 말합니다.
- 제거 프로그램은 `tailscale serve`를 끄지 않고 끄는 한 줄을 말합니다(D45).
- "장치 추가"를 누른 다음의 화면(QR)과 나머지 로컬 UI는 아직 영어입니다.

## D47. 릴리스 workflow와 Android 서명 키 (#286, 2026-12-30)

**문제:** 설치 파일과 APK를 만드는 방법은 있지만(D45, `android.yml`) 서명한 APK가 없고, 시험한 파일이 사람이 받는 파일이라는 보장이 없었습니다. 서명 키는 한 번 새거나 사라지면 되돌릴 수 없습니다.

**결정** (#286 계약서의 결정 10~14와 PR5 지시. *구현자 판단*이라고 적은 것은 구현하며 정했습니다)
- **`release.yml`은 main에서 손으로만 실행하고 draft에서 끝납니다.** 순서는 start → `hub.yml`·`android.yml` 전체 → tested → sign → check → attest → draft입니다. 게시, tag, latest 표시는 하지 않습니다. 쓰는 방법은 [RELEASE.md](RELEASE.md)입니다.
  - 판단은 `tools/release.py`, `tools/apk_sign.py`가 하고, 멈출 때 한국어로 할 일을 말합니다. workflow에는 순서와 권한만 있습니다.
  - start는 main인지, 인증서가 적혀 있는지, environment가 키를 지키는지, `v<VERSION>`이 비었는지 봅니다. draft를 만들기 직전에 버전을 한 번 더 봅니다.
  - **실행 도중 main의 workflow 파일이 바뀌면 멈춥니다.** GitHub는 릴리스가 가리킬 커밋이 기본 브랜치와 `.github/workflows/`에서 다르면 404나 403으로 거절하고, `GITHUB_TOKEN`에는 그 권한을 줄 수 없습니다([Create a release](https://docs.github.com/en/rest/releases/releases#create-a-release)). 그래서 tested가 승인을 묻기 전에, draft가 만들기 전에 두 커밋의 workflow 파일을 견주고, 그래도 403이나 404로 거절되면 다시 견주어, 다를 때만 새로 시작하라고 하고 아니면 GitHub의 답을 보이고 잠시 뒤 이어 가라고 합니다(속도 제한도 403입니다). 버린 안: 권한이 있는 개인 토큰(오래 사는 secret이 하나 더 생김), `target_commitish`를 비우기(tag가 시험하지 않은 커밋에 섬).
  - start에도 `contents: write`를 줍니다. GitHub는 draft를 쓸 수 있는 토큰에만 draft를 보여 주고, 읽기 토큰에는 오류 없이 빈 목록을 줍니다. start는 아무것도 쓰지 않습니다.
  - environment가 없는데 job이 그 이름을 쓰면 GitHub가 승인자 없이 새로 만듭니다. 그래서 start가 먼저 멈춥니다(*구현자 판단*).
- **시험한 파일이 곧 릴리스하는 파일입니다.** `hub.yml`과 `android.yml`은 `workflow_call`로 불리면(`whole`) 모든 job을 돌리고, 시험한 설치 파일과 확인한 무서명 APK를 artifact로 남기고 sha256을 출력합니다. 받는 job은 모두 그 sha256과 견줍니다. PR과 push에서는 전과 같이 아무것도 남기지 않습니다.
  - APK는 서명하면서 바이트가 달라집니다. 서명한 파일은 check가 다시 읽습니다. Gradle의 단위 시험은 release APK가 아니라 소스로 돌고, 휴대폰에 설치해 보는 시험은 CI에 없습니다(#53).
  - 건너뛴 job이 있어도 불린 workflow는 success입니다. 그래서 job마다의 결과를 출력으로 내보내고 tested가 모두 `success`인지 봅니다. job을 더하면 출력과 `release.JOBS`에도 더해야 하고, 시험이 그것을 지킵니다.
  - 불린 workflow의 `github.workflow`는 부른 쪽의 이름입니다. concurrency 그룹의 이름을 고정 글자로 적고, 불렸을 때는 실행 번호를 붙여 main·PR의 실행과 서로 취소하지 않게 합니다.
- **키는 sign job만 봅니다.** environment `release`(main만, 승인자 있음)의 secret이고 서명하는 step의 환경 변수로만 갑니다. 키 파일은 작업 폴더 밖에 두고 끝나면 지웁니다. 이 job은 Gradle 없이 Android SDK의 `apksigner`만 실행합니다. 버전은 `aapt2`로 읽으므로 check job이 봅니다.
  - `packaging/android/signing-certificate.sha256`에 적힌 인증서 하나만 서명했을 때만 통과합니다. `apksigner verify`가 APK의 minSdk부터 모든 버전에서 맞다고 해야 합니다.
  - 틀린 키는 서명할 때에야 알 수 있습니다. 미리 보려면 키를 보는 job이 하나 더 필요합니다. **Re-run failed jobs**로 시험을 다시 하지 않고 이어 갈 수 있어 그대로 둡니다(*구현자 판단*).
- **키는 소유자가 `tools/signing_key.py`로 한 번 만듭니다(#289).** RSA 4096비트, 10000일입니다. Android 문서는 [RSA 키와 10000일](https://developer.android.com/build/building-cmdline)의 예를 들고 [25년 이상](https://developer.android.com/studio/publish/app-signing)을 권합니다. 예의 2048비트보다 길게 한 것은 앱의 키를 나중에 바꾸기 어렵기 때문입니다(*구현자 판단*).
  - 암호는 스크립트가 만들고 키와 같은 폴더의 파일에 둡니다(*구현자 판단*). 버린 안: 사람이 정한 암호(약하거나 잊기 쉽고, 잊으면 사본도 쓸모없음). 단점: 폴더 하나를 얻으면 서명할 수 있습니다. 여기서는 새는 것보다 잃는 것이 더 큰 위험이라고 보았습니다.
  - environment의 보호를 먼저 맞추고 확인한 뒤에만 secret을 넣습니다. 설정은 바꿀 내용을 보여 주고 물은 뒤 바꿉니다.
- **라이브러리의 패키지가 빠뜨리는 고지를 APK에 넣습니다.** Apache License 2.0의 글과 Jakarta Inject의 고지는 라이브러리가 넣습니다. 우리가 넣는 것은 둘입니다: 라이브러리 안에 든 제3자의 코드나 자료의 라이선스 글, 그리고 라이브러리 저장소에 있는 NOTICE입니다. `apps/android/app/src/main/resources/META-INF/licenses`에 원문 그대로 둡니다.
  - 제3자의 코드와 자료: OkHttp에 든 Public Suffix List(MPL 2.0, 원본의 주소)와 유니코드의 IDNA 표(Unicode License V3), CameraX에 든 libyuv(BSD 3-Clause), Kotlin 표준 라이브러리에 든 ThreeTen backport(BSD 3-Clause)와 Boost.
  - NOTICE: ZXing(Barcode4J), Kotlin, kotlinx.coroutines, kotlinx.serialization, atomicfu.
  - `tools/apk_check.py`의 `LICENCES`가 목록이고, 하나라도 없으면 PR의 무서명 APK 검사와 서명한 APK의 check가 모두 멈춥니다. 라이브러리의 POM, 패키지, 저장소를 사람이 읽어 만든 목록이라 빠진 것이 있을 수 있습니다. 찾으면 같은 방법으로 더합니다.
  - 버린 안: 릴리스 노트에만 싣기(안내 페이지의 링크로 APK만 받는 사람은 노트를 보지 않음).
- **만들다 끊긴 draft는 끝난 것처럼 보이지 않습니다.** 파일을 올려 다시 받아 비교하기 전까지 이름이 "미완성: 게시하지 마세요"입니다. 실패하면 같은 실행이 지우고, 지우지 못했으면 다음 실행이 알아보고 멈춥니다.
- **attestation은 `SHA256SUMS.txt`의 두 파일에 대해 draft보다 먼저 만듭니다.** 그래야 증명이 없는 draft가 생기지 않습니다. draft를 버려도 증명의 공개 기록(Sigstore)은 남습니다.

**대체한 것:** D45의 "아무것도 업로드하지 않습니다".

**결과와 남는 한계:**
- 실제 키, environment, draft로는 #290에서 처음 실행합니다. 그 전의 증명은 버릴 키와 `gh`를 대신하는 프로그램(`tools/fixtures/gh.py`)으로 했습니다.
- main에 쓸 수 있는 사람은 서명하는 코드도 바꿀 수 있습니다. 저장소에는 쓸 수 있는 사람이 소유자뿐이어야 합니다.
- 실행한 커밋이 main의 조상일 때도 GitHub가 workflow 파일의 차이로 거절하는지는 문서로만 보았고 실제 GitHub에서 확인하지 못했습니다. #290에서 보입니다. 거절하지 않더라도 이 실행은 멈춥니다.
- APK에 정적으로 든 libyuv의 버전은 CameraX가 밝히지 않습니다. 라이선스 글은 libyuv main의 것입니다.
- 키를 바꾸는 방법(키 회전)은 없습니다.

## D48. 이름 없이 온 파일을 로컬 UI가 부르는 이름 (#288, 2026-12-30)

**문제:** 휴대폰으로 찍은 사진과 녹음에는 `original_filename`이 없습니다. 로컬 UI는 `73ac3d703c10`처럼 해시 앞 글자로 보여 주었고, 확장자 없는 64자 이름으로 내려받아져 두 번 눌러도 열리지 않았습니다.

**결정** (#288 계약서의 2026-12-30 결정 1. *구현자 판단*이라고 적은 것은 구현하며 정했습니다)
- **`names.shown_name` 하나가 Attachment의 보이는 이름을 정합니다.** `original_filename`이 있으면 그대로입니다. 없으면 `사진 2026-12-30 14.12.33.jpg`처럼 만듭니다.
  - 말: `role`이 `photo`면 사진, `audio_segment`면 녹음, `text`면 글, 그 밖에는 모두 파일입니다. 말은 `role`만 보고 정합니다. 버린 안: 그 밖의 것을 바이트의 형식으로 그림, 동영상, 소리로 나누기. 판별은 MP4, MOV, M4A, AVIF를 모두 `application/mp4`로 답하므로, 나누려면 형식을 가리는 곳이 하나 더 생깁니다.
  - 시각: `captured_at`, 없으면 Capture의 `created_at`을 Asia/Seoul로 적습니다. 나타낼 수 없는 시각은 "시각 모름"입니다.
  - 확장자: 바이트에서 확인한 형식의 것입니다. 신고 MIME은 쓰지 않습니다. 텍스트를 스크립트라고 신고하면 두 번 눌러 실행되는 이름이 되기 때문입니다. 모르면 확장자가 없습니다. `application/mp4`는 녹음이면 `.m4a`, 사진이면 없음(AVIF일 수 있고, 틀린 확장자는 없는 것보다 나쁩니다), 그 밖에는 `.mp4`입니다.
  - 같은 말과 같은 초의 것은 찍은 순서로 둘째부터 `(2)`, `(3)`을 붙입니다(*구현자 판단*). 앞의 것을 purge하거나 더 이른 것이 늦게 오면 번호가 바뀝니다. 이름은 id가 아닙니다.
- **필기 화면은 PDF를 그 문서의 이름으로 부릅니다.** Hub가 문서로 만든 PDF(렌디션)도 그렇습니다. 내려받을 때는 그 이름이 `.pdf`로 끝나지 않으면 `.pdf`를 붙입니다(`3주차.pptx.pdf`, *구현자 판단*). Attachment가 없는 PDF만 해시 앞 글자로 부릅니다.
- **만든 이름은 화면에만 있습니다.** 저장하지 않고, 기기와 provider에 보내지 않고, 검색 색인, prompt, `job_key`, Artifact, 계약에 넣지 않습니다. 입력이 달라지면 이미 산 결과를 다시 사기 때문입니다.
- **사진과 녹음의 형식은 이름을 만들 때 원본의 앞 4 KiB에서 읽습니다**(*구현자 판단*). 판별(D26)은 `role`이 `file`, `text`, `web_snapshot`인 것만 하므로 `blob_media`에 사진과 녹음의 형식이 없습니다. `sniff.signature`는 정해진 바이트만 비교하고 파일을 해석하지 않으므로, 해석을 child에 두는 D26과 어긋나지 않습니다. 버린 안: 사진도 판별 job에 넣기(Artifact와 `detected_mime`이 생겨 기기로 가는 피드와 job이 달라짐).

**결과와 남는 한계:**
- 만든 이름은 검색되지 않습니다. 기기의 앱이 보이는 말은 바뀌지 않습니다.
- CLI, purge, 로그는 해시를 그대로 씁니다.
- **보기**는 신고 MIME을, 확장자는 바이트를 따르므로 신고가 틀린 사진은 둘이 어긋납니다. JPEG라고 신고한 HEIC에는 보기가 있어도 그림이 열리지 않고, 형식을 신고하지 않은 PNG에는 보기가 없습니다.

## D49. 첫 사용 안내 페이지와 GitHub Pages (#288, 2026-12-31)

**문제:** 컴퓨터가 익숙하지 않은 사람은 저장소의 문서로 두 앱을 설치하고 연결할 수 없습니다. 안내는 설치하기 전에, PC와 휴대폰 모두에서 볼 수 있어야 합니다. 앱의 말이 바뀌면 안내가 조용히 틀리게 되고, 받을 파일이 없는데 안내가 먼저 나가면 받기 단추가 404로 갑니다.

**결정** (#288 계약서의 2026-12-28과 2026-12-30 결정. *구현자 판단*이라고 적은 것은 구현하며 정했습니다)
- **페이지는 `apps/guide/index.html` 하나입니다.** 그림, 스타일, 스크립트가 모두 그 안에 있고 외부에 아무것도 요청하지 않습니다. 스크립트 없이 읽는 모습, 움직임을 줄인 모습, 인쇄한 모습이 모두 각 장면의 끝 그림입니다.
- **화면의 말은 출처를 페이지에 함께 적습니다**(`data-from`). `tools/test_guide.py`가 `strings.xml`, Hub의 소스, `.iss`와 견주므로, 앱의 말이 바뀌면 안내를 고칠 때까지 시험이 실패합니다. Windows, 삼성, Tailscale의 말은 읽은 주소와 날짜를 페이지 끝의 목록에 둡니다. 공식 문서에서 찾지 못한 말은 `data-unconfirmed`로 표시하고 읽는 사람에게도 그렇게 말합니다. 버린 안: 말의 목록을 다른 파일에 두기(주인이 둘이 됨).
- **`guide.yml`이 `apps/guide`만 게시합니다.** main에서만 하고, 같은 커밋이 `test_guide.py`와 브라우저 확인을 통과한 뒤에만 합니다. 버린 안: Release에 첨부(열리지 않고 내려받아짐), Hub에 넣기(설치하기 전에 볼 수 없음), `docs/`를 통째로 게시(설계 문서까지 나감).
- **페이지의 두 받기 링크가 모두 200일 때만 내보냅니다.** `tools/guide_ready.py`가 링크를 페이지에서 읽어 묻습니다. 파일의 내용은 받지 않습니다.
  - 404처럼 분명한 답이면 아무것도 내보내지 않고 초록으로 끝나며, 실행의 요약에 링크마다의 답과 할 일을 적습니다. 404가 아닌 답은 릴리스가 없다는 뜻이 아니므로 잠시 뒤 새로 실행하라고 합니다. 버린 안: 페이지에 "준비 중" 상태 두기.
  - 답이 없거나 물을 수 없는 주소이거나 5xx, 408, 429면 세 번 더 묻고, 그래도 같으면 빨강입니다. 릴리스가 없는 것과 알아내지 못한 것은 다릅니다.
  - 받을 파일이 있는데 Pages가 꺼져 있거나 출처가 GitHub Actions가 아니면 빨강이고, 바꿀 설정(#289)을 말합니다.
- **`release: published`에는 main에서 `guide`를 새로 실행하기만 합니다**(*구현자 판단*). 릴리스의 실행은 [tag의 ref](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#release)로 돌고, environment의 브랜치 제한은 [그 ref와 견줍니다](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments#deployment-branches-and-tags). 그래서 main으로 제한한 `github-pages`(#289)는 릴리스의 실행을 거절합니다. main의 안내가 tag의 것보다 새로울 수도 있습니다. 이 job에만 `actions: write`를 주고, 저장소의 코드는 실행하지 않습니다. 버린 안: environment에 tag 허용(tag에 있는 옛 안내가 나갈 수 있음).
- **권한:** `pages: write`와 `id-token: write`는 `deploy`에만 있습니다([deploy-pages](https://github.com/actions/deploy-pages/blob/v5.0.1/README.md#security-considerations)가 요구하는 둘). `ready`는 `pages: read`로 Pages가 켜져 있는지 봅니다(*구현자 판단*). `deploy`에서 보면 job이 environment의 이름을 쓰는 순간 GitHub가 보호 없이 만들기 때문입니다. `configure-pages`는 쓰지 않습니다. 정적 파일 하나라 맞출 설정이 없고, Pages가 꺼져 있을 때의 말이 영어입니다.
- **main의 실행은 하나씩 돌고, 도는 것은 취소하지 않습니다.** 기다리는 것 가운데서는 [가장 새것만 남습니다](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency).

**결과와 남는 한계:**
- Pages에 실제로 내보내는 것은 첫 게시(#290)에서 처음 봅니다. 그 전에 볼 수 있는 것은 내보내지 않는 길뿐입니다.
- 페이지는 main의 것이고 받는 파일은 latest 릴리스의 것입니다. 앱의 말을 바꾸면 시험이 안내도 같은 PR에서 고치게 하고, 병합하면 안내가 바로 나갑니다. 그래서 다음 릴리스를 게시할 때까지 안내의 말이 받은 앱과 다를 수 있습니다.
- 옛 실행을 **Re-run**하면 그 커밋의 옛 페이지가 나갑니다. 그래서 언제나 **Run workflow**로 새로 실행합니다. GitHub는 기다리던 실행의 순서를 보장하지 않으므로, 잇달아 병합했으면 나간 페이지를 봅니다.
- 릴리스를 거두어도 나가 있는 페이지는 저절로 바뀌지 않습니다. 할 일은 [RELEASE.md](RELEASE.md#안내-페이지)에 있습니다.

## D50. 휴대폰이 데이터의 주인이고, 적용기의 규칙은 vector로 묶는다 (#311, 2026-12-31)

**문제:** 지금 설계에서는 Windows 노트북이 유일한 원본 저장소입니다. PC가 없으면 휴대폰의 쓰기는 Outbox에 머물고, 정리와 되돌리기도 Hub를 기다립니다. 사용자는 Galaxy Z Fold8 하나로, PC 없이 쓸 수 있어야 한다고 정했습니다.

**검토한 안**
- A. Hub 전체(Python)를 앱에 넣는다. `pydantic-core`와 `regress`의 Android wheel이 없고, 앱은 하위 프로세스로 Python을 띄울 수 없습니다.
- B. 기기마다 대등한 복제본을 둔다. D3이 버린 CRDT를 되살려야 하고 병합이 세 언어로 늘어납니다.
- C. 혼자일 때만 휴대폰이 주인이고 PC를 붙이면 PC가 주인이 된다. 붙이는 순간 휴대폰의 쓰기가 다시 PC를 기다립니다.
- D. 화면이 캐시와 Outbox를 겹쳐 보는 결과를 그대로 저장한다. Item만 다뤄 Relation, `capture.commit`, id 규칙이 빠집니다.
- E. 휴대폰이 언제나 주인이고, Hub 적용기의 규칙을 Kotlin으로 옮긴다.

**결정:** E (오케스트레이터 결정 2026-12-31, 위임. *구현자 판단*이라고 적은 것은 계약을 쓰며 정했습니다).
- **`주인 기기`는 Mutation 적용기, `change_seq`, epoch을 가진 하나입니다.** `Windows Hub 프로그램`과 나눠 부릅니다. 앞의 결정에서 Hub가 이 셋의 자리를 뜻하면 주인 기기로 읽습니다. wire의 이름(`hub_id`, `CampusLife-Epoch`, `/v1/hub`)은 바꾸지 않습니다.
- **첫 실행에 휴대폰이 `hub_id`, epoch, 자기 `device_id`를 만듭니다.** 연결도 로그인도 요구하지 않습니다. epoch은 되살리거나 주인을 다른 기기로 옮길 때만 바뀝니다.
- **주인의 표는 `packages/api-contracts/owner/owner.sql`입니다.** 행은 `client.sql`의 `entity_cache`에 있고, 여기에 `owner`(신원과 `change_seq`), `tombstone`(삭제 기록), `created_content`(처음 만든 내용)를 더합니다. **이 표는 주인 기기만 씁니다.** 주인이 아닌 기기에는 이 표가 없고, 백업(#312)은 읽기만 합니다. `client.sql`은 iPad와 함께 쓰므로 바꾸지 않습니다.
  - `tombstone.purged_at`은 purge로 지워진 때입니다(*구현자 판단*). 이것이 없으면 두 규칙을 지킬 수 없습니다: purge한 것에 온 patch는 기록을 남기지 않고(D24), purge한 Artifact로 쓴 글은 `evidence_purged_at`을 달고 들어옵니다(U2). Hub에서는 purge_journal이 답합니다.
- **자기 쓰기는 같은 transaction에서 적용합니다.** Outbox의 행은 결과와 함께 `settled`로 남아, 같은 `mutation_id`의 재전송에 답하고 되돌리기가 씁니다.
- **지운 것의 글은 Outbox에도 남지 않습니다.** `mutation_outbox.body`는 쓴 글을 모두 가지고 있습니다. 언제나 지켜야 할 것은 이것입니다: **답을 받은 Mutation은, 거절된 것까지, `tombstone`에 있는 Item, Capture, Attachment의 내용을 갖지 않습니다.** ConflictRecord나 그 기록의 행이 사라진 `conflict.resolve`도 같습니다. 그래서 내용은 행이 갈 때(purge, 휴지통 30일의 끝) 같은 transaction에서 가고, 그 뒤에 답을 받은 Mutation은 처음부터 내용 없이 저장합니다. id, op, entity, 결과는 늘 남아 `duplicate`로 답합니다. purge하지 않은 행에 Hub의 규칙이 남기는 ConflictRecord는 사용자가 보는 곳이므로 그대로 둡니다. 그래야 "지웠다"는 말이 휴대폰에서도 참이고, 백업(#312)이 그 글을 올리지 않습니다. 버린 안: Outbox의 행을 지우기(다시 온 Mutation이 또 적용됨), 행이 가는 때에만 비우기(그 뒤 오래된 화면이 보낸 글이 남음). Hub는 body를 보관하지 않아 vector로 답할 수 없으므로 PR2와 PR3이 시험합니다.
  - 내용은 body의 `data`, `set`, `capture`입니다(*구현자 판단*). `capture.commit`은 Capture와 담은 Attachment 모두의 내용이라, 하나라도 `tombstone`에 있으면 `capture`를 통째로 잃습니다.
- **purge는 그 Blob을 가리키는 `blob_transfer`와 `local_attachment`의 행도 같은 transaction에서 지웁니다.** 파일은 그 뒤에 지웁니다. 그 사이에 앱이 죽으면 파일을 가리키는 행이 없으므로 날마다 도는 정리가 지웁니다. 주인이 이 표들을 어떻게 쓰는지는 D51에 있습니다.
- **purge가 표시하는 Item은 id 순서로 rev를 받습니다.** Hub는 만든 순서로 주지만 주인의 표에는 그 순서가 없습니다.
- **하나뿐인 사본을 저절로 지우지 않습니다.** 원본이 다른 기기에 있다고 믿고 지우던 곳(D14, D25)은 휴대폰이 주인이 되며 없앴습니다(D51).
- **compare-and-set과 ConflictRecord는 그대로입니다.** 혼자 쓰면 충돌이 거의 없지만, 오래된 화면에서 온 쓰기는 남습니다.
- **규칙은 `packages/api-contracts/owner/vectors`가 정합니다.** Windows Hub 프로그램이 답을 적었고, Hub의 시험과 Kotlin의 시험이 같은 파일을 다시 풉니다. 모양과 만드는 법, 덮지 않는 것은 [HARNESS.md](../packages/api-contracts/HARNESS.md#주인-기기-vector-311)에 있습니다. 버린 안: 시험이 부른 수천 번을 그대로 기록하기(사람이 읽을 수 없고, 무엇이 빠졌는지 보이지 않음).
- **Windows Hub 프로그램의 코드는 얼립니다.** vector의 정답지이고 시험은 계속 돕니다. 첫 게시에는 넣지 않습니다. Tailscale과 QR 연결(D5, D6, D44~D46)은 휴대폰 혼자면 쓰지 않습니다.
- **뒤로 미룬 것:** 백업은 #312, Google 계정 인증은 #309, 휴대폰의 AI와 글 뽑기는 #315, PC와 iPad를 더하는 일은 #316입니다. 휴대폰이 주인이 되는 PR(#311의 PR3)부터 #316까지 iPad 앱은 연결할 곳이 없고 빌드만 지킵니다.

**대체한 것:** 불변식 1과 5, D1의 표, D3의 epoch 발급, D18의 결과 문장. D25의 "첫 릴리스"와 지우기 규칙은 D51이 고쳤습니다.

**결과와 남는 한계:**
- 여기서 정한 것은 계약입니다. **앱이 실제로 주인이 된 것은 D51입니다.**
- 같은 규칙이 Python과 Kotlin 두 벌입니다. vector가 덮지 않는 규칙은 CI의 무작위 비교(HARNESS "무작위 비교")가 묻고, 거기에도 나오지 않는 것은 어긋나도 시험이 알지 못합니다.
- #312 전까지 휴대폰의 자료에는 사본이 없습니다. 휴대폰을 잃으면 자료도 잃습니다.
- 다시 볼 조건: PR2의 Kotlin 적용기가 vector를 통과하지 못할 때.

## D51. 휴대폰 앱이 주인이 된다: 쓰는 곳 하나, 원본을 지우는 곳 하나 (#311, 2026-12-31)

**문제:** D50은 계약만 정했습니다. 앱은 아직 Hub의 클라이언트라서, PC와 연결하지 않으면 쓴 것이 Outbox에 머뭅니다. 그리고 앱에는 "Hub에 있다"고 믿고 지우는 곳이 다섯 있습니다: 손상된 DB를 플랫폼이 지움, Hub가 바뀌면 `entity_cache`를 비움, 전송 표에 없는 원본을 지움, Hub 백업 7일 뒤 원본을 지움, "공간 확보". 휴대폰에 하나뿐인 사본이 있으면 다섯 모두 자료를 잃게 합니다.

**검토한 안**
- A. Hub의 클라이언트 코드를 두고 "이 휴대폰이 주인"이라는 표시로 가른다. 지우는 코드와 그 까닭이 남아, 표시가 한 번 틀리면 지웁니다.
- B. 앱의 쓰기를 모두 주인의 적용기로 보내고, Hub에 보내고 받던 코드를 같은 PR에서 없앤다.

**결정:** B (오케스트레이터 결정 2026-12-31, 위임. *구현자 판단*이라고 적은 것은 만들며 정했습니다). 앱의 파일 이름은 `apps/android/app/src/main/kotlin/campuslife/android` 아래의 것입니다.
- **행을 쓰는 곳은 `data/OwnerDevice.kt` 하나입니다.** `write`는 한 transaction이고, 그 안의 Mutation을 적용기(`:owner`)가 답합니다. 하나라도 거절되면 그 쓰기 전체가 없던 일이 되고 화면은 저장하지 못했다고 말합니다. `write`, `purge`, 원본의 정리는 `BlobFiles`의 한 잠금 아래에서 차례로 합니다. 잠금이 늘 transaction 바깥입니다.
- **첫 시작에 신원을 만듭니다.** `owner` 행이 없으면 처음 묻는 쪽이 transaction 하나로 `hub_id`, epoch, `device_id`를 만듭니다. 둘이 함께 물어도 하나입니다. 네트워크, 계정, PC가 필요 없습니다. 이때 앱에는 `INTERNET` 권한이 없었고, 지금 네트워크를 쓰는 곳은 D56이 정합니다.
- **Capture는 끝나는 transaction에서 행이 됩니다.** 사진, 공유, 가져오기, 빠른 기록은 처음부터 끝난 Capture라 바로 `entity_cache`에 들어갑니다. `local_capture`와 `local_attachment`에는 아직 파일을 받는 Capture(녹음)만 있고, 봉인하는 transaction에서 빠집니다. `meta`와 `blob_transfer`는 주인에게 없습니다. 표마다의 뜻은 `owner/owner.sql`에 있습니다.
  - 그사이 영영 사라진 Item을 가리키는 링크는 빼고 담습니다. 링크 때문에 녹음이 거절되면 안 되기 때문입니다(*구현자 판단*).
- **원본은 사용자의 purge가 적어 둔 것만 지웁니다.** purge가 행을 지우는 transaction이 지울 원본의 sha256과 그 파일이 쓰인 때를 `purged_blob`에 적습니다. 파일은 그 뒤에 지우고, 지우면 적은 것을 뺍니다. 지우는 곳은 `OwnerDevice.finishPurges` 하나이고, 지우기 직전에 살아 있는 행에게 다시 묻습니다. 행의 어느 자리에든 그 sha256이 있으면 지우지 않습니다. 말하는 행은 Attachment, Artifact, 필기 레이어, 아직 끝나지 않은 Capture의 파일입니다. Item 안의 Locator는 세지 않습니다. purge 뒤에도 글에 남기 때문입니다(D41).
  - 백업에 들었는지, 다른 기기에 있는지는 묻지 않습니다. 자동 정리와 "공간 확보"는 없앴습니다. Attachment의 행은 purge만 지우므로, 원본은 사용자가 완전히 지울 때에만 갑니다. 휴지통의 30일은 Item의 행만 보냅니다.
  - **"어느 행도 말하지 않는다"는 지울 까닭이 아닙니다.** 이 PR의 첫 안은 그런 파일을 하루 한 번 지웠습니다. 그런데 SQLite는 손상된 행을 말없이 잃을 수 있습니다. 잘리거나 한 비트가 바뀐 `-wal`은 그 앞까지만 읽히고 `integrity_check`도 통과합니다. 그때 이름을 잃은 원본은 하나뿐인 사본입니다. `LostRowsTest`가 그 두 가지에서 첫 안이 원본을 모두 잃는 것을 보였습니다.
  - 버린 안: `integrity_check`를 더하기만 하기(위의 까닭으로 잡지 못함), 지우기 전에 며칠 기다리기(잃은 행은 돌아오지 않음), 지우지 않을 목록과 지울 목록을 함께 두기(한쪽이 틀리면 지움).
  - 적은 뒤에 같은 바이트를 다시 담으면 그 파일은 새 원본입니다. 쓰인 때가 다르면 지우지 않고, 행이 다시 말하는 순간 적은 것을 뺍니다.
  - purge는 다른 transaction 안에서 시작하지 않습니다. 바깥이 실패하면 행만 돌아오고 파일은 돌아오지 않기 때문입니다.
  - 그 사이에 앱이 죽으면 다음 정리가 적힌 것을 마저 지웁니다. 정리는 앱이 시작할 때와 하루 한 번 돕니다(네트워크 조건 없음).
  - 이름 없는 원본은 남고, 설정이 그 수와 이 휴대폰에 둔다는 것을 말합니다. 설정에서 열고 저장하고(D52), 사용자가 고른 하나만 지웁니다(D53).
- **저절로 없어지는 것은 시계만으로 정하지 않습니다**(*구현자 판단*). 휴대폰의 시계는 사용자가 바꿀 수 있습니다. 앞으로 갔다 돌아온 시계가 휴지통을 비우면 되돌릴 수 없습니다. 그래서 앱이 볼 때마다 `owner_look`에 휴대폰이 켜져 있던 시간(`elapsedRealtime`의 합)과 그때의 `change_seq`를 적습니다.
  - 휴지통의 Item은 시계로 30일이 지났고 **또** 지운 뒤로 휴대폰이 30일 켜져 있었을 때 갑니다. Outbox에 남긴 답은 켜져 있던 시간으로 60일 뒤에 갑니다(D24).
  - 꺼져 있던 시간은 세지 않으므로 더 늦게 갈 수는 있고 일찍 가지는 않습니다.
  - 버린 안: 시계만 보기(위의 까닭), 앱을 연 횟수나 날 수를 세기(30일이라는 말과 이어지지 않음).
- **"오늘"과 복습은 휴대폰의 시계를 씁니다.** 견줄 Hub의 시계가 없습니다. 시계가 앞섰을 때 남긴 복습 기록이 시계를 돌린 뒤 그 카드를 오래 잠그지 않도록, 화면은 모레(Asia/Seoul)부터의 기록을 그날이 올 때까지 세지 않습니다. 기록은 지우지 않습니다. D41은 "읽는 기기의 시계에 따라 일정이 달라진다"며 이 안을 버렸지만, 이제 기록을 만들고 읽는 기기가 하나입니다. 앱의 시간대는 전처럼 Asia/Seoul 하나이고 휴대폰의 시간대를 저장하지 않으므로, 휴대폰이 모르는 시간대 때문에 쓰기가 거절되는 일은 없습니다.
- **손상된 DB는 옮겨 두고 말합니다.** 플랫폼은 손상된 DB의 파일을 지우고 새로 만듭니다. 앱은 그 대신 `-wal`과 `-shm`까지 폴더째 `damaged-owner/<때>`로 이름을 바꾸고, 빈 DB로 시작합니다. 원본은 위의 규칙대로 모두 남습니다. 있던 DB가 비었거나 없어진 것도 손상입니다. SQLite는 그런 파일을 말없이 새로 만들고 곁의 `-wal`을 지웁니다. 그래서 DB를 만든 적이 있다는 표시(`owner-made`)를 DB의 폴더 밖에 두고, 표시가 있는데 DB가 비었거나 없거나 표가 없으면 폴더째 옮기고 말합니다. 표시가 없으면 첫 시작이고, 표시를 읽지 못하면 DB가 있었던 것으로 봅니다. 남은 것이 하나도 없었으면 보관했다고 하지 않고 없어졌다고 말합니다. 쓰는 중에 손상을 만나면 표시만 하고, 다음 시작에 다시 검사해서 정말 손상되었을 때만 옮깁니다. 홈은 사용자가 "확인"을 누를 때까지, 설정은 계속 이 사실을 보입니다.
  - 갓 만든 DB는 표까지 모두 `-wal`에만 있습니다. 그때 `-wal`이 없어지거나 머리의 한 비트가 바뀌면 SQLite는 빈 DB로 엽니다. 그래서 시작할 때마다 읽기 전용으로 열어 `user_version`이 0인지 봅니다. 표를 만드는 transaction도 디스크에 내린 뒤에 표시를 적습니다.
  - 버린 안: DB를 만들 때 checkpoint를 해서 이 상태를 없애기. 표가 본 파일로 옮겨지므로, `-wal`과 함께 잃은 행이 있어도 표는 온전해 보여 아무도 말하지 않습니다(`StoreFolderTest`의 반례가 이 안에서 다시 실패했습니다).
  - 한계: 첫 checkpoint 뒤에 `-wal`을 잃으면 그 안의 행은 말없이 없어집니다. SQLite가 알려 주지 않습니다. 원본은 남고 설정이 이름 없는 원본의 수를 말합니다.
  - 한계: 옮겨 둔 것을 앱에서 다시 열거나 내보낼 수는 없습니다. 화면도 그렇게 말하고, 앱을 삭제하지 말라고 합니다.
- **찍거나 녹음한 것은 저장된 뒤에만 임시 파일을 지웁니다.** 사진은 `photos/`에 찍고, 저장하지 못했거나 앱이 죽으면 다음 시작이 담습니다. 찍을 때마다 폴더를 하나 만들고, 녹음 중이면 그 이름에 녹음의 id와 `cloud_policy`를 적습니다. 그래서 나중에 담겨도 정책이 느슨해지지 않고 강의를 잃지 않습니다. 정책을 알 수 없으면 `blocked`입니다. CameraX는 같은 폴더에 다른 이름으로 쓰다가 이름을 바꾸므로, 그 사이에 죽은 것도 폴더 안의 그림으로 찾습니다. **의심스러우면 담습니다.** 버리는 것은 비었거나 JPEG가 그림의 자료 앞에서 끊긴 파일뿐입니다. 자료가 시작된 파일과 앱이 모르는 모양의 파일은 온전한 것처럼 Capture가 됩니다. 한 번 찍은 것에 파일이 둘이면 바이트가 다를 때만 둘 다 담습니다(오케스트레이터 결정 2027-01-01). 녹음하다 죽으면 그때까지 쓴 세그먼트로 봉인합니다. 멈출 때 마지막 세그먼트는 소리가 하나도 없을 때만 지웁니다. 닫히지 않은 파일이라도 소리가 든 바이트가 있으면 남깁니다(*구현자 판단*).
  - 한계: CameraX는 다 쓴 사진에 EXIF를 넣으려고 같은 파일을 처음부터 다시 씁니다. 그림의 자료에 닿기 전 그 짧은 사이에 앱이 죽으면 그 사진은 없습니다.
  - 한계: 녹음에 들어간 직후 앱이 죽은 사진은 한 번 더, 따로 담길 수 있습니다. 둘 다 남는 쪽을 골랐습니다.
- **화면은 지금 참인 것만 말합니다.** 백업은 #312가 만들므로 설정은 "아직 백업하지 않았습니다."와 원본이 이 휴대폰에만 있다는 것을 말합니다. AI는 #315이므로 강의 노트 자리에 "이 기기에서는 아직 AI 노트를 만들지 않습니다."라고 합니다. 카드와 제안도 같습니다. 보냄 상태, 연결, 요금제 설정은 없어졌습니다. 화면은 답할 수 없는 op(`suggestion.*`, `layer.*`)를 보내지 않습니다.
- **담은 글은 앱에서 읽힙니다.** 다른 앱이 공유한 글은 원본 파일이고(D2, D25), Inbox의 카드가 앞부분과 전체를 보입니다. 원본을 읽지 못하면 그렇다고 말합니다.
- **Inbox가 만드는 것은 할 일(`progress` = `planned`)과 기회뿐입니다.** 항목이 되면 Capture는 Inbox에서 빠지므로, 만든 항목이 보이는 목록이 있어야 합니다. 지금 그런 목록은 "할 일" 하나입니다. 과제는 과목을 골라야 해서 #311의 다음 PR("과제와 시험 만들기")에서, 메모·공지와 그 밖의 종류는 메모 화면(#310)과 함께 돌아옵니다. *(D55: 과제가 돌아왔습니다.)*
  - 항목의 `body`에 Capture의 말을 넣습니다: 사용자의 메모, 공유받은 글, 주소의 차례입니다. 항목을 만드는 transaction 안에서 하고, 원본과 근거 Relation은 그대로입니다. 본문의 한도를 넘으면 앞부분과 줄였다는 말을 적고, 항목 화면이 원본에서 전체를 보입니다. 원본을 읽지 못하면 항목을 만들지 않습니다.
  - 체크한 항목도 찾을 수 있어야 합니다. 날짜 없는 항목은 완료하면 목록에서 빠지는데, 휴대폰만 쓰면 그 목록이 항목을 찾을 하나뿐인 자리입니다. 그래서 "할 일"의 끝에 접힌 "완료" 묶음을 두고, 다른 묶음에 보이지 않는 완료 항목을 마지막에 바뀐 것부터 모두 보입니다(오케스트레이터 결정 2027-01-01). 버린 안: PR6(검색)까지의 한계로 적기(기억하는 것만 찾을 수 있음), 완료한 것을 하지 않은 것 사이에 보이기.
  - 한계: purge는 아직 항목에 옮긴 말에 닿지 않습니다. 원본을 완전히 지워도 항목의 본문과 Outbox에 그 말이 남습니다. *(D53으로 대체됨: 묻는 화면에서 항목마다 함께 지울지 고릅니다.)*
- **글 하나는 300,000바이트(한글 10만 자)까지입니다**(*구현자 판단*). Android의 `CursorWindow`는 2 MB라서, 그보다 큰 행은 쓰이기는 해도 다시 읽히지 않고 그 행이 든 목록이 모두 실패합니다. 한 행에는 제목, 본문, 그것을 바꾸는 Mutation의 앞뒤 값이 함께 들 수 있어 그만큼 나누었습니다. 폼이 먼저 말하고 적은 것을 지킵니다. `RoomOwnerStore`는 2,000,000바이트가 넘는 행을 쓰기 전에 거절합니다. 두 수는 `data/Texts.kt`에 있습니다. 한도를 넘는 공유 주소는 글로 담습니다.
- **없앤 것:** pairing과 QR, Hub 클라이언트와 sync pass, 업로드, Hub에서 받은 자료의 사본, 토큰 vault, 자동·수동 정리, 다른 Hub로 옮기기, 제안을 수락·기각하는 화면. 코드는 `main` 35c54b41에 있고 #315(AI)와 #316(PC·iPad)이 필요한 만큼 다시 가져옵니다. 화면 안에 남은 "아직 다 받지 못함" 갈래는 이제 값이 하나뿐이고, 뒤의 PR에서 걷어 냅니다.
- **새 DB 파일에서 시작합니다.** 배포한 적이 없으므로 전 앱의 `campuslife.db`를 옮기지 않습니다. 그 파일은 읽지도 지우지도 않습니다. **첫 릴리스는 v0.1.0**(#287)이고, 계약의 additive-only(D20 E21)와 DB의 migration 의무는 그때부터입니다. `allowBackup="false"`는 그대로입니다. 플랫폼이 만든 사본은 `hub_id`와 epoch까지 같은 주인을 둘 만들기 때문입니다.
- **안내 페이지는 #313이 다시 씁니다.** 그때까지 페이지는 없어진 화면(연결, QR)을 말합니다. `tools/test_guide.py`는 앱에서 없어졌는데 페이지가 아직 말하는 이름을 `DROPPED`에 하나씩 적게 하고, 페이지에서 사라졌는데 목록에 남은 이름이 있으면 실패합니다. 페이지는 릴리스의 다운로드가 둘 다 있을 때 나가므로(D49), 첫 릴리스 전에 #313이 끝나야 합니다.

**대체한 것:** D14 전부와 D25의 로컬 정리, 다른 Hub로 다시 pairing, 토큰 보관, 첫 릴리스의 정의(휴대폰에 대해. iPad 앱은 #316까지 옛 규칙의 코드를 그대로 가집니다). D7과 D24의 클라이언트 쪽 전송, D40의 "앱을 켠 뒤 끝까지 받았는지"와 목적지 "연결", D41의 앞선 시계.

**결과와 남는 한계:**
- 앱은 첫 시작부터 PC, 계정, 네트워크 없이 끝까지 일합니다. `AloneTest`가 첫날 하나를 화면을 눌러 해 봅니다: 녹음, 빠른 기록, 할 일, 카드 복습, 공유, 파일 가져오기, 앱이 죽은 녹음, 그리고 다시 연 앱에서 듣기, 강의의 사진 보기, 글 읽기, 파일 저장. 카메라와 마이크가 주는 것, 과목, 카드는 시험이 대신 넣습니다.
- **휴대폰을 잃거나 앱을 지우면 자료도 잃습니다.** #312 전까지 사본이 없습니다.
- 백업이 읽을 것은 첫날부터 있습니다. `RebuiltTest`가 마지막 `change_seq` 뒤의 행, 삭제 기록, 원본만 그때그때 옮겨 빈 저장소를 똑같이 만들고, 그 뒤의 쓰기에 같은 답을 받습니다.
- 공간이 차도 앱이 스스로 비우지 않습니다. 원본을 지우는 것은 사용자가 고른 것뿐이고, 화면은 D53입니다.
- 앱보다 새 버전이 쓴 행(모르는 field)이 들어온 DB에서는 그 행을 고치는 일이 거절됩니다. 지금은 생길 수 없고, 백업을 되살리는 #312가 다룹니다.
- 전원이 끊기는 때와 실제 저장소의 고장은 시험하지 않았습니다. 실기기에서 볼 것은 #53입니다.

## D52. 담은 것을 열고, 묶고, 다른 앱에 건넨다 (#311, 2027-01-01)

**문제:** PR3까지 휴대폰은 담은 파일의 형식을 적지 않아 거의 아무것도 열지 못했습니다. 녹음 밖의 사진, 강의를 잃은 녹음, 기록이 없는 원본은 어디에서도 볼 수 없었습니다.

**결정** (*구현자 판단*이라고 적은 것은 구현하며 정했습니다)

- **형식은 주인이 한 곳에서, 행을 쓰기 전에 적습니다.** `Applier`가 Attachment를 만들 때 바이트로 `detected_mime`을 정합니다. 알 수 없으면 `application/octet-stream`, 읽을 수 없거나 상한 것은 비워 둡니다. 어느 쪽이든 담습니다. 전에 담은 행은 채우지 않습니다. 배포한 적이 없고, 다시 가져오면 됩니다.
- **담은 것 하나가 무엇이고 무엇으로 열리는지는 `Thing`이 답합니다.** 모든 목록과 화면이 그것을 묻습니다. 뷰어는 강의의 것을 그대로 씁니다.
- **PDF는 격리된 프로세스가 그립니다**(*구현자 판단*). `PdfRenderer`는 네이티브 코드라 파일 하나가 프로세스를 죽일 수 있고, 앱은 보던 것을 다시 열므로 되풀이해 죽을 수 있습니다. 프로세스를 끝낸 쪽은 사용자가 다시 열 때 빼고, 나머지는 읽을 수 있게 둡니다. 뺀 쪽은 쪽 번호와 함께 열린 자료의 상태에 있어, 문서를 닫을 때까지 남습니다.
  - 버린 안: 열기 전에 표시를 남기고 다음 시작에서 견주기. 앱은 여전히 한 번 죽고, 그때 녹음도 함께 끊깁니다.
- **원본은 한 곳에서, 한 번 누를 때 나갑니다.** 사본을 만들지 않으므로 지울 사본도 없습니다. 주소에 이름과 형식이 들어 있어 provider는 데이터베이스를 읽지 않습니다. androidx의 `FileProvider`는 쓰지 않습니다. 파일 이름이 sha256이라 이름과 형식을 어차피 새로 답해야 하고, 쓰기 모드를 막아야 합니다. 건네받은 앱은 그 파일을 연 화면이 닫힐 때까지 읽을 수 있습니다. 나가는 이름에서 경로 구분자, 제어 문자, 읽는 방향을 바꾸거나 보이지 않는 문자는 `_`로 바꿉니다. 받은 앱이 그 이름으로 파일을 만들 수 있고, 사용자가 확장자를 다르게 읽을 수 있기 때문입니다.
- **강의에 묶는 것은 `about` Relation이고, 하나는 강의 하나에 묶입니다**(*구현자 판단*). 옮기기는 지우기와 만들기를 transaction 하나로 합니다. 강의가 아닌 것과의 Relation은 그대로 둡니다. Capture 전체에 걸린 Relation에서 하나만 옮기면 나머지는 저마다의 Relation으로 바뀝니다. 되돌리기는 그 사이에 바뀌지 않았을 때만 합니다.
- **기록이 없는 원본은 설정에서 열고 저장합니다.** 남은 것은 바이트뿐이라 이름은 저장된 시각과 sha256의 앞부분입니다. 강의에 묶을 수는 없습니다. 묶을 행이 없기 때문입니다. 이름 없는 MP4는 주인의 규칙으로 `application/mp4`이므로, 이 원본에 한해 앱이 트랙을 읽어 소리만 있으면 `audio/mp4`로 봅니다. 앱이 만든 녹음이 그렇습니다. 주인의 규칙은 바꾸지 않습니다.

**한계:** 격리된 프로세스와 다른 앱에 건네기가 실기기에서 어떤지는 #53에서 봅니다. 영상은 앱에서 재생하지 않습니다(D33).

## D53. 지우기: 휴지통, 그리고 원본의 영구 삭제 (#311, 2027-01-01)

**문제:** 앱에는 지우는 단추가 없었습니다. 이 휴대폰의 것은 하나뿐인 사본일 수 있어, 지우는 단추는 말한 것만 지워야 하고 지운 것은 정말 없어야 합니다. 그런데 담은 글은 항목의 본문에도 옮겨 적히고, 그 말은 Outbox와 데이터베이스 파일의 빈자리에도 남았습니다.

**결정** (*구현자 판단*이라고 적은 것은 구현하며 정했습니다. 나머지는 오케스트레이터 결정 2027-01-01)

- **항목은 휴지통으로, 원본은 바로 갑니다.** 항목(할 일, 카드 같은 것), 강의, 학기와 과목은 저마다의 화면에서 묻지 않고 휴지통으로 옮기고 10초 동안 "되돌리기"를 둡니다(*구현자 판단*. One UI는 옮기기 전에 묻지만, 앱의 다른 되돌리기와 같게 했습니다). 그사이 원본과 함께든 휴지통에서든 30일이 지나서든 영구 삭제되면 "되돌리기"를 거두고, 이미 누른 복원에는 영구 삭제됐다고 답합니다. 목적지 "휴지통"은 종류와 언제 없어지는지를 보이고, 있던 자리로 복원하고, 하나나 모두를 영구 삭제합니다. 없어지는 날은 "빨라야"라고 말합니다. 휴대폰이 꺼져 있던 시간은 세지 않기 때문입니다(D51).
- **영구 삭제는 한 번 묻습니다.** 묻는 화면이 누르기 전에 없어지는 것과 남는 것을 말합니다. 글자를 받아 적게 하거나 두 번 묻지 않습니다.
- **고른 항목은 30일이 끝나는 규칙으로 갑니다**(`Owner.letGo`). 규칙은 Hub가 적은 vector가 먼저이고(`expire`의 `items`), 행과 함께 Outbox에서 그 말이 빠집니다. 열린 ConflictRecord가 있는 항목은 Hub처럼 남깁니다(D24). 휴지통과 묻는 화면이 그렇다고 말합니다.
- **무엇이 지워지는지는 `data/Deleting.kt` 한 곳이 행에게 묻습니다.** 화면은 원본의 이름을 대고, 받은 계획을 보이고, 사용자가 고른 것과 함께 돌려줍니다. 지우는 transaction 안에서 다시 물어 계획이 그사이 달라졌으면 아무것도 지우지 않고 새 계획으로 다시 묻습니다.
  - **그 원본이 든 기록으로 만든 항목과 그 원본을 인용한 항목**은 하나씩 이름을 보이고, 함께 지울지 고릅니다. **처음부터 골라 두는 것은 없어지는 원본의 말이 들어 있을 수 있는 것뿐입니다.** 글 원본이 없어지고 그 기록으로 만든 항목이거나, 없어지는 원본(그 바이트, 그 파일, 통째로 가는 녹음)을 인용한 항목입니다. 같은 기록으로 만든 나머지와, 한 구간만 없어지는 녹음을 인용한 항목은 따로 묶어, 고르지 않으면 남는다고 말합니다. 그 녹음을 인용한 항목은 인용한 것이 대부분 남기 때문입니다(2027-01-02). 사진 하나를 지우다가 함께 공유받은 글로 만든 할 일을 잃지 않기 위해서입니다. 버린 안: 모두 골라 두기, 나머지를 말하지 않기.
  - 고른 항목과 원본의 행은 한 transaction에서 갑니다. 남긴 항목의 글은 그대로이고, 글 원본을 줄여 옮긴 본문의 "전체는 원본에 있습니다"만 원본을 지웠다는 말로 바꿉니다. 버린 안: 본문을 말없이 비우기(사용자가 고친 글일 수 있음).
  - 녹음은 구간까지 통째로 가고, 녹음하며 찍은 사진은 남습니다. 같은 바이트는 한 번만 저장하므로(D2) 똑같은 파일을 담은 다른 기록에서도 없어지고, 묻는 화면이 그 기록의 수와, 같은 기록에 든 똑같은 파일의 수를 따로 말합니다. 그 파일이 어느 녹음의 한 구간이기도 하면 그 녹음의 이름을 대고 나머지 구간은 남는다고 말합니다.
  - Capture의 행은 남습니다. 묻는 화면은 그 원본이 든 기록에 그 뒤에 남는 것을 말합니다. 남은 사진과 다른 원본의 수, 메모나 주소, "녹음된 소리 없음"이고, 아무것도 없을 때만 "지운 원본"입니다. "수집"의 줄도 그와 같습니다. 메모나 주소는 다른 원본과 함께 남아도 제 줄이 있고(D55), 사진과 함께 남은 녹음은 "녹음된 소리 없음"이 아니라 그 글로 보입니다. 메모도 주소도 없으면 Inbox에서는 빠집니다(*구현자 판단*. 만들 것이 없습니다).
  - 끝나지 않은 녹음이 같은 바이트를 들고 있으면 지우지 않고, 녹음이 끝난 뒤에 하라고 말합니다. 열어 둔 화면과 재생은 닫힙니다. 건네받은 앱이 이미 연 파일은 그 앱이 닫을 때까지 읽힙니다.
- **기록이 없는 원본도 같은 길로 하나씩 갑니다.** `purged_blob`에 적고 지우는 곳이 여전히 하나입니다. 이름 없는 까닭이 잃은 행일 수 있으므로(D51) 모두 지우는 단추는 두지 않습니다.
- **말이 남을 수 있는 곳은 `Trace` 하나에 적습니다.** 지우는 코드와 그 시험이 모두 이 목록을 빠짐없이 다룹니다. 하나를 더하면 양쪽이 컴파일되지 않습니다.
  - 녹음기와 카메라의 폴더에 남은 것은 행보다 **먼저** 지웁니다. 행을 지운 뒤에 앱이 죽으면 다음 시작이 그것을 새로 담아 되살리기 때문입니다. 먼저 지울 수 없으면 원본도 지우지 않습니다. 녹음기의 폴더도 카메라의 것처럼 바이트로 찾습니다. 행을 잃은 녹음의 폴더는 어느 Capture의 것인지 말하지 않기 때문입니다.
  - 데이터베이스는 `secure_delete`로 지운 자리를 덮고, 영구 삭제 뒤와 정리 때, 마지막으로 비운 뒤로 없어진 행이 있으면 `-wal`을 본 파일로 옮기고 비웁니다. 오래 읽는 쪽이 있어 비우지 못하면 다음에 다시 합니다. 어느 변경까지 비웠는지는 `emptied_log`의 행 하나가 말하고, 비운 것만 이 행을 씁니다. 그래서 앱이 죽었다 시작해도, 몇 번을 못 비워도 비울 때까지 봅니다.
  - 앱이 관리하는 모든 파일을 바이트로 뒤져 그 말이 없는지도 봅니다(`EveryTraceTest`, `DyingTest`).

**대체한 것:** D51의 "purge는 아직 항목에 옮긴 말에 닿지 않습니다"와 "원본을 지울 화면이 없습니다".

**한계:**
- 빠른 기록과 공유받은 주소는 파일이 아니라 Capture의 행에 있고, 계약에는 Capture를 지우는 op가 없습니다. 그 글은 아직 지울 수 없습니다. *(D55로 대체됨: 기록을 통째로 지웁니다.)*
- 아직 다시 담지 못한 녹음의 구간 하나만 지우면, 남은 구간은 다음 시작에 그 구간이 빠진 채로 담깁니다.
- 손상되어 옮겨 둔 기록(`damaged-owner/`)은 앱이 고칠 수 없으므로 그 안의 말은 남습니다. 그런 사본이 있으면 묻는 화면이 말합니다.
- 따로 저장했거나 다른 앱에 건넨 사본에는 닿지 않습니다. 플래시 저장소가 덮은 자리의 옛 바이트를 언제 버리는지는 앱이 정하지 못합니다. 휴대폰의 암호화가 지킵니다.

## D54. 백업은 행마다 JSON 파일 하나와 draft release의 원본이다 (#312, 2027-01-01)

**문제:** 휴대폰에 하나뿐인 자료(D50)의 사본을 private GitHub 저장소에 둡니다. 연결, 백업, 복원, 원본의 PR이 저마다 모양을 정하지 않도록 파일의 모양을 먼저 정합니다. 저장소의 내용은 다른 프로그램이나 사람이 바꿀 수 있습니다.

**검토한 안**
- A. SQLite 스냅샷 한 파일. 한 학기에 올리는 양이 340 MB 대 7.7 MB입니다(합성 14,240행, 로컬 계산). 앱의 스키마에 묶이고 GitHub에서 읽을 수 없습니다.
- B. 행마다 JSON 한 파일, 원본은 draft release의 첨부.

**결정:** B (오케스트레이터 결정 2026-12-31, 자리는 2027-01-01. *구현자 판단*이라고 적은 것은 계약을 쓰며 정했습니다). 모양, 표와 열마다의 자리, 거절하는 것은 [backup/README.md](../packages/api-contracts/backup/README.md)에 있습니다.
- **행의 경로는 `campuslife/rows/<entity>/<h 앞 2자>/<h>.json`이고 `h`는 id의 sha256입니다**(오케스트레이터 결정 2027-01-01). 모든 entity에 규칙 하나입니다. 어느 폴더나 고르게 나뉘고(GitHub가 권하는 폴더 하나의 항목은 3,000개), Windows가 쓰지 못하는 `:`와 `|`가 이름에 없고, 나중 앱의 id도 경로가 될 수 없고, 파일 이름에 원본의 sha256이 드러나지 않습니다. 단점: 이름에서 id를 읽을 수 없습니다. 버린 안: id의 앞 2자(Relation의 id는 `attachment:`나 `item:`으로 시작해 나뉘지 않음), Relation만 해시(규칙이 둘).
- **행의 파일은 변경 피드의 행입니다.** 피드가 모르는 둘만 더합니다: `purged_at`과 `content_sha256`(*구현자 판단*). 없으면 purge한 것에 온 patch가 ConflictRecord를 남기고, 같은 create가 다시 왔을 때 행을 덮어씁니다.
- **복원은 `hub_id`와 `change_seq`를 잇고 epoch과 `device_id`를 새로 만듭니다**(*구현자 판단*). 옛 휴대폰이 살아 있을 수 있어 같은 기기가 둘이 되면 안 됩니다.
- **Outbox는 넣지 않습니다**(*구현자 판단*). 결과는 행에 있고, 다시 보낼 다른 기기가 없습니다. #316이 기기를 더하면 복원 뒤의 재전송이 `duplicate`가 아니라 새로 판정되므로 거기서 다시 봅니다(D24).
- **ref를 한 번 옮기는 것이 백업 한 번입니다.** 매니페스트는 행과 같은 commit에 있고, 어디까지인지(`change_seq`)와 몇 개인지(`rows`)를 말합니다. head가 휴대폰의 것과 이미 같으면 commit하지 않습니다.
- **백업은 내용으로 견주고 `rev`로 견주지 않습니다**(오케스트레이터 결정 2027-01-01). 휴대폰은 가진 행 모두의 git blob sha와 tree sha를 셈해 head의 tree와 위에서부터 견주고, 다른 것만 넣고 제 것이 아닌 파일은 뺍니다. 만들어진 `campuslife/rows`의 tree sha가 셈한 것과 같다는 것이 commit이 휴대폰의 행과 같다는 증거입니다. 행과 `change_seq`는 읽기 transaction 하나로 읽습니다. `rev`는 언제 깨울지만 정합니다. 버린 안: 매니페스트의 `change_seq`보다 `rev`가 큰 행만 보내기(head가 이 휴대폰의 앞 상태가 아니면 온전해 보이지만 틀린 백업이 됨: 이전 commit에서 되살림, 옛 휴대폰이 한 번 더 씀, DB의 마지막 쓰기를 잃음), 마지막으로 쓴 commit을 기억해 그때만 증분하기(DB가 되돌아가면 기억이 틀리고, 쓰는 길이 둘이 됨).
- **head가 휴대폰에 없는 것을 가졌을 수 있으면 쓰지 않고 묻습니다**(오케스트레이터 결정 2027-01-01). 내 epoch인데 `change_seq`가 내 것보다 크거나, 이 휴대폰에 행도 삭제 기록도 없는 행의 파일이 있으면 휴대폰이 행을 잃은 것입니다: 한 epoch에서 (entity, id)는 주인을 떠나지 않고, 지운 것은 기록을 남깁니다. 남이 더한 행도 똑같이 보이므로 함께 묻습니다. 버린 안: 행의 수를 견주기(잃은 만큼 새로 만들면 같음). 다른 epoch이면 다른 휴대폰의 것입니다. 매니페스트를 읽을 수 없을 때도 묻습니다(*구현자 판단*). 사용자는 복원하거나 휴대폰의 것으로 이어 갑니다. 되살린 휴대폰은 head가 되살린 바로 그 commit일 때만 묻지 않고 곧바로 자기 epoch을 commit하고, 옛 휴대폰은 그것을 보고 멈춥니다. 앞의 commit은 어느 경우에나 남습니다.
- **비용:** 합성 15,000행의 첫 백업은 만드는 요청 33개, 200행이 바뀐 백업은 읽는 요청 210개쯤과 만드는 요청 3개입니다(참조로 셈, GitHub에서 재지 않음). GitHub가 문서에 적은 분당 80, 시간당 500과 5,000 안입니다. 글과 sha를 모두 만드는 데 PC에서 0.15초입니다. 앱의 것은 D58에 있습니다.
- **매니페스트는 commit도 첨부도 부르지 않습니다**(*구현자 판단*). 그래서 없는 것을 부르는 매니페스트는 있을 수 없습니다. 어떤 원본이 있어야 하는지는 행이, 있는지는 release의 목록이 말합니다. 나눈 원본은 이름(`<sha256>.<k>of<m>`)이 몇 조각인지 말합니다. 버린 안: 원본의 목록을 매니페스트에 두기(원본이 하나 올라갈 때마다 commit이 생기고, 목록과 release가 어긋날 수 있음).
- **행이 하나라도 틀리면 모두 거절합니다**(*구현자 판단*). 부분 복원은 말없이 자료를 잃습니다(D21의 복원과 같음). commit마다 온전한 백업이라 앞의 것을 고를 수 있습니다. 원본이 없거나 상한 것은 그 원본만의 일입니다.
- **"이력 지우기"에 필요한 것은 앱이 만든 저장소의 번호(`made_repository_id`) 하나입니다**(*구현자 판단*). 예·아니요로 두면, 폴더를 다른 저장소에 복사했을 때 남의 이력을 지우게 됩니다.
- **purge한 원본의 첨부는 적어 둔 것만 지웁니다**(PR5가 만듦, 오케스트레이터 결정 2027-01-01). purge의 transaction 전에 백업의 상태 DB에 지울 sha256을 의도로 적습니다. 다음 백업은 적힌 첨부를, 이제 Capture의 파일(Attachment), Artifact, 필기 레이어 가운데 그 sha256을 부르는 행이 없을 때 지웁니다(끝난 Capture의 것만이 아니라 아직 끝나지 않은 Capture의 파일도 봄: 앱의 `OwnerDevice.isNamed`와 같은 판단). Item의 Locator가 말하는 것은 부르는 것이 아닙니다: 인용한 Item을 남긴 purge에서는 그 sha256이 Item에 계속 있습니다. 그래서 일어나지 않은 purge는 아무것도 지우지 않습니다. 버린 안: 적어 둔 것 없이 어느 행도 부르지 않는 첨부를 지우기. 행은 말없이 잃을 수 있고, 그때는 백업의 원본이 하나뿐인 사본입니다(D51).
- **매니페스트의 영구 규칙**(오케스트레이터 결정 2027-01-01): 어느 `format`이든 매니페스트는 10,000바이트 이하의 JSON object이고 `format`이 맨 바깥에 정수로 있습니다. 모르는 `format`이나 더 긴 매니페스트는 사용자가 골라도 덮어쓰지 않습니다. 옛 앱은 나중에 고칠 수 없으므로 지금 정합니다.
- **모르는 것:** 모르는 `format`은 거절하고, 모르는 entity와 `data`의 모르는 field는 그대로 되살립니다. 그런 Item을 고치는 일은 앱을 업데이트할 때까지 거절됩니다(D51).

**대체한 것:** 휴대폰의 자료에 대해 D16의 백업. Windows Hub 프로그램의 백업(D16, D21)은 그 프로그램과 함께 얼린 그대로입니다.

**결과와 남는 한계:**
- 다른 사람이 행의 글만 고치면 그 commit을 읽는 쪽은 알 수 없습니다. 스키마에 맞는 다른 글일 뿐입니다. 쓰는 휴대폰의 다음 백업이 제 글로 되돌립니다.
- 휴대폰이 행의 **고침**만 잃고(새 행이 아니라) 다음 백업 전에 그만큼 더 쓰면 알 수 없어 묻지 않습니다. 백업은 휴대폰의 행과 같아지고, 잃은 고침은 앞의 commit에만 있습니다. 지운 것을 잃어도 같습니다.
- purge 뒤의 commit에도 남는 것: 사용자가 남긴 Item의 글(원본에서 옮겨 적은 것도), 그 Locator의 sha256, 그 Item의 ConflictRecord에 있는 글, Capture의 `user_note`(기록째 지우면(D55) 없음), 처음 내용의 sha256, 원본을 가리키던 Relation의 id(그 안의 sha256). 짧은 글은 sha256에서 짐작할 수 있습니다. 앞의 commit에는 purge한 행의 글도 그대로 있습니다.
- 지울 sha256은 백업의 상태 DB에만 있습니다. purge한 행을 백업한 뒤 첨부를 지우기 전에 휴대폰을 잃으면, 되살린 휴대폰은 그것을 모르고 첨부는 저장소에 남습니다. 삭제 기록은 원본의 sha256을 말하지 않습니다.
- 설정의 자리는 지금 만들지 않습니다. 바꾼 단축키는 #310이 `campuslife/` 아래 자기 파일로 더하고, 옛 앱은 그것을 지나칩니다.

## D55. 휴대폰에서 만들고 고친다: 과제·시험, 이름, 카드, 지난 것과 먼 것, 글만 있는 기록 (#311, 2027-01-01)

**문제:** PC 없이 쓰는 휴대폰에서 과제와 시험을 만들 수 없었고, 항목의 제목과 강의·파일의 이름을 고칠 수 없었고, 카드는 AI 노트에서만 나왔습니다. 14일보다 오래 지났거나 27일보다 먼 항목은 어느 목록에도 없었습니다. 빠른 기록과 공유받은 주소는 지울 길이 없었습니다(D53의 한계).

**결정** (*구현자 판단*이라고 적은 것은 구현하며 정했습니다. 나머지는 오케스트레이터 결정 2027-01-01)

- **빠른 기록과 주소의 영구 삭제는 Capture를 통째로 지우는 주인의 일입니다.** 새 Mutation op가 아니라 `purge_blob`과 같은 자리의 `purge_capture`이고, tombstone의 entity는 `capture`입니다. 계약의 schema는 바뀌지 않았습니다. 답은 Hub가 먼저 적었습니다(`owner/vectors/purge_capture`): Capture와 그 파일을 가리키는 Relation, 첨부, 열린 ConflictRecord가 함께 가고, 그 기록만 들고 있던 원본은 `purged_blob`에 적힙니다. 다른 기록도 들고 있는 바이트와 항목은 남습니다.
  - 무엇이 지워지는지는 D53처럼 `Deleting.kt` 한 곳이 행에게 묻습니다. 그 기록으로 만든 항목은 본문에 글을 옮겨 적었으므로 모두 처음에 함께 지우는 쪽입니다. 소리를 먼저 지운 녹음을 인용한 항목도 이름을 말하고, 이미 `evidence_purged_at`이 있으면 그때의 시각을 지킵니다. D53의 "그 기록으로 만든 나머지"는 기록이 남을 때의 일입니다.
  - 파일과 함께 담긴 메모나 주소도 "수집"의 목록에 제 줄이 있습니다. 전에는 파일이 있는 동안 어느 목록에도 없었습니다. 읽고 기록째 지우는 것은 빠른 기록과 같습니다. 강의에 묶기는 그 줄에 없습니다(*구현자 판단*). 글은 Capture의 것이라 묶으면 Capture 전체가 묶여 파일까지 따라갑니다.
- **시각이 있는 것은 폼 하나로 만들고 고칩니다.** "할 일"의 폼에 종류 과제와 시험, 과목, 본문이 더해졌고, 항목 화면의 "고치기"가 같은 폼을 엽니다. 버린 안: 종류마다 폼 하나씩. 고치기는 바뀐 칸만 보내고 저마다 본 값과 견줍니다(D18). 거절되거나 저장하지 못하면 적은 것이 남습니다.
  - 폼이 물을 수 없는 모양의 시각(마감만 있는 시험, 시작과 마감이 함께 있는 것)은 제목·본문·과목만 고치고 시각은 그대로 둡니다(*구현자 판단*. 폼을 거치면 마감이 시작으로 바뀝니다).
  - **적은 것은 다른 목적지에 다녀와도 남습니다.** 강의실에서는 적는 사이에 다른 것을 찾아봅니다. 폼과 항목 화면의 마감·리마인더 입력이 있던 자리에 그대로 있고, 접고 펴거나 시스템이 앱을 끝내도 같습니다. 적은 것이 없는 폼은 전처럼 닫힙니다. 버린 안: 전의 규칙(D39)을 두고 떠날 때 묻기.
  - **뒤로 가기는 적은 것을 남기고, "취소"만 버립니다(2027-01-02).** 항목, 카드, Inbox, 학기·과목, 이름 바꾸기, 항목 화면의 마감·리마인더가 모두 같습니다. 접이식 키보드의 Esc가 뒤로 가기이고, 접는 중에 뒤로 가기 동작이 쉽게 나오기 때문입니다. 적은 것이 없는 폼은 닫힙니다. 남긴 것은 다시 여는 자리에서 보입니다: "새 항목", "고치기", "카드 만들기", "이름 바꾸기", 학기·과목의 행과 추가 단추가 적던 것이 있다고 말하고, 마감·리마인더와 Inbox의 제목은 적던 칸이 그대로 열립니다. 버린 안: 뒤로 갈 때마다 묻기(어차피 남는 것을 강의 중에 묻습니다).
    - 한계: 마감, 리마인더, 이름 바꾸기는 입력이 하나씩입니다. 다른 항목이나 다른 파일에서 입력을 시작하면 앞의 것은 사라집니다.
  - **폼에서 마감을 옮겨도 리마인더가 함께 갑니다.** 시험과 일정의 시작도 같습니다. 끝만 옮기면 리마인더는 그대로입니다. "마감 바꾸기"와 같은 함수, 같은 말, 같은 경고이고 끌 수 있습니다. 폼에서 새로 단 리마인더는 적은 시각에 있습니다(*구현자 판단*). 종일과 시각 사이를 바꾸면 길이가 없어 옮기지 않고 그렇다고 말합니다.
  - 폼이 보이지 않는 것(시각의 초, 날짜의 zone)은 그대로 둡니다. 앱이 종료된 뒤의 폼도 적은 칸만 쓰도록, 저장 상태에 열 때의 값을 함께 둡니다. 저장 상태는 모든 칸의 글을 세어 한도를 넘는 것을 뺍니다(`kept`). "수집"에 적던 제목도 같습니다. 넘으면 앱이 닫힐 때 죽습니다.
  - 휴지통에 간 과목은 고른 것으로 치지 않습니다. 새 항목과 Inbox는 과목을 다시 고르라고 하고, 그 과목의 항목을 고칠 때는 과목이 없다고 말한 채 다른 칸을 저장합니다(*구현자 판단*. 막으면 과목이 하나도 없을 때 제목도 못 고칩니다).
  - Inbox가 다시 과제를 만듭니다. 과목을 골라야 저장됩니다. 시험은 시작 시각이 있어야 해서 "할 일"에서 만듭니다.
- **파일의 이름은 Attachment의 새 필드 `title`입니다.** 강의와 항목은 `title`을 이미 사용자가 고칠 수 있지만, 파일의 `original_filename`은 담은 기기의 것이고(`x-owner: client`) 담을 때 온 이름이라는 출처입니다. 그것을 고치면 무엇을 받았는지 알 수 없고 주인이 거절합니다. 그래서 선택 필드 `title`(`x-owner: user`)을 더했습니다. 원본의 바이트, sha256, `original_filename`은 그대로이고, 화면은 `title`이 있으면 그것을, 없으면 `original_filename`을 보입니다. 형식은 계속 `original_filename`과 mime으로 가립니다. 버린 안: `original_filename`을 사용자 필드로 바꾸기, 이름만 담는 Item을 따로 두기.
  - 확장자는 고치지 않고 옆에 보입니다(One UI의 내 파일과 같음). 마지막 점 뒤가 공백 없는 영문자·숫자 1~8자이고 점 앞에 글자가 있을 때만 확장자입니다. "3. 트리와 그래프"는 통째로 고칩니다. 비우거나 온 이름 그대로 적으면 `title`을 지워 처음 이름으로 돌아갑니다(*구현자 판단*).
  - Hub와 iPad의 타입은 `title`을 읽고 다시 쓸 때 잃지 않지만, 둘의 화면은 아직 `original_filename`을 보입니다. Hub는 얼려 두었고(D50) iPad는 #316까지 이을 곳이 없습니다.
- **카드는 손으로 만듭니다.** "카드 복습"의 "카드 만들기"가 같은 폼을 앞면, 뒷면, 과목(없어도 됨)으로 엽니다. 강의 화면에서 만들면 그 강의의 과목이 골라져 있고, 카드에서 강의로 가는 `about` Relation을 같은 transaction에서 만듭니다. 강의 화면이 그 카드들을 보입니다.
  - **고친 카드는 같은 카드입니다.** 복습 기록과 다음 복습일이 그대로이고, 고치는 폼이 그렇게 말합니다. 버린 안: 고치면 기록을 처음으로 되돌리기. 오타를 고쳐도 기록을 잃고, 앱은 고친 것이 뜻을 바꿨는지 알 수 없습니다. 처음부터 외우려면 새 카드를 만듭니다(*구현자 판단*).
  - 모든 카드가 접힌 묶음으로 목록 끝에 있습니다. 복습일도 아니고 틀리지도 않은 카드는 다른 목록에 없어 고치거나 지울 수 없기 때문입니다(*구현자 판단*).
  - **카드의 말은 카드와 함께 갑니다.** 옆에 둔 복습은 카드의 id만 기억하고 앞면을 저장하지 않습니다. 영구 삭제된 것 위에 적다 만 말도 버립니다(`Trace.FORMS`): 폼(그 강의에서 적던 카드도), Inbox의 제목, 이름 바꾸기, 학기·과목의 편집, 되돌리기 줄, 연 강의와 연 원본의 이름. 휴지통에 있는 동안은 남아, 복원하면 그대로 있습니다. 말을 들고 있는 모델은 `AppGraph.forgets`에 스스로를 더합니다. 카드가 함께 지워지면 복습 기록도 없어진다고 묻는 화면이 말합니다.
- **"할 일"은 아무것도 숨기지 않습니다.** 어느 묶음에도 보이지 않는 열린 항목은 목록 끝의 접힌 "나중"(가까운 것부터)과 "지난 할 일"(최근 것부터)에 한 번씩 있습니다. 버린 안: 모두에게 기간을 넓히기.

**대체한 것:** D51의 "Inbox가 만드는 것은 할 일과 기회뿐", D53의 "빠른 기록과 공유받은 주소는 지울 수 없습니다".

**한계:**
- 사진과 녹음에는 이름을 붙이지 않습니다. 찍은 때로 부릅니다.
- 객관식 카드의 보기와 정답, 카드의 근거는 고칠 수 없습니다. 앞면, 뒷면, 과목만 고칩니다.
- 카드를 나중에 다른 강의로 옮기거나 강의에서 떼는 단추는 없습니다.
- 시험과 행사는 끝냄이 없어, 지난 것이 "지난 할 일"에 계속 쌓입니다. 휴지통으로 옮겨야 빠집니다.

## D56. GitHub 연결: 누른 뒤에만, 두 곳에만, 저장소 하나에만 (#312, 2027-01-02)

**문제:** 백업하려면 앱이 처음으로 네트워크를 씁니다. D51은 앱에 `INTERNET` 권한이 없다는 것으로 "자료를 보내지 않는다"를 지켰으므로, 그 자리에 시험할 수 있는 규칙이 있어야 합니다. 그리고 앱이 얻는 승인은 사용자의 저장소에 쓸 수 있는 값입니다.

이 결정은 **연결하고 저장소를 정하는 것까지**입니다. 올리기와 되살리기는 #312의 다음 PR이고, 저장소 안의 형식은 D54가 정합니다.

**결정** (GitHub App을 쓰는 것, 비공개 저장소 하나, 암호화하지 않는 것은 #312의 결정입니다. *구현자 판단*이라고 적은 것은 만들며 정했습니다. 파일은 `apps/android/app/src/main/kotlin/campuslife/android/github` 아래의 것입니다)

- **네트워크의 규칙.** 연결을 여는 코드는 `GitHubHttp.kt` 하나입니다. 보내는 곳은 `GitHubUrl.HOSTS`의 `github.com`과 `api.github.com`뿐이고, 그 밖의 주소는 만들 수도 없습니다. 사용자가 "GitHub 연결"을 누르기 전에는 요청이 없습니다. TLS만 쓰고, 다른 host로 가는 redirect는 따라가지 않고 실패합니다. 요청 하나는 전체로 45초 안에 끝나거나 실패합니다. 토큰은 `api.github.com`에만 붙습니다. 쓰는 요청은 redirect도 재전송도 하지 않습니다. `NetworkRuleTest`가 이것을 소스와 manifest, 빌드 파일에서 봅니다. 나쁜 말을 찾는 것이 아니라 허용한 것의 목록입니다. `java.net` 같은 것은 쓸 수 있는 파일을 적고, `android.`은 휴대폰 안에 머무는 패키지와 클래스만 적습니다. 그래서 `DownloadManager`, `WebView`, `SmsManager`처럼 스스로 보내는 것은 목록에 없어 막힙니다. 앱을 이루는 라이브러리도 하나씩 적습니다. 새 host가 필요하면 `HOSTS`와 이 결정을 함께 바꿉니다.
- **승인은 시도마다 새 `state`와 PKCE(S256)로 받고, 한 번만 씁니다.** 시도는 브라우저를 열기 전에 디스크에 적어 앱이 죽어도 이어집니다. 돌아온 `state`가 맞으면 시도를 먼저 지우고 나서 code를 보냅니다. 다른 `state`, 이미 쓴 것, 1시간이 지난 것은 보내지 않습니다.
  - **설치 화면이 돌려준 code는 보내지 않습니다.** GitHub는 설치가 끝나면 제 쪽에서 승인을 새로 시작해 우리의 `state`도 PKCE도 없는 code를 줍니다. 그 code는 누가 시작했는지 알 수 없습니다. 앱은 승인을 먼저 받고, 설치에서 돌아온 것은 "다시 확인하라"는 뜻으로만 씁니다.
  - 돌아오는 주소는 `campuslife://github`입니다. 다른 앱도 같은 주소를 가질 수 있지만, 가로챈 code는 이 휴대폰에만 있는 verifier 없이는 쓸 수 없습니다.
- **토큰은 따로 만든 Keystore 키로 봉인해 `noBackupFilesDir`의 파일 하나에 둡니다.** DB, 로그, 화면의 저장된 상태에는 넣지 않습니다. 고른 저장소는 비밀이 아니므로 봉인하지 않습니다. 그래서 키를 잃어도 어느 저장소였는지 압니다.
- **새로 받은 토큰은 디스크에 적은 뒤에 씁니다.** GitHub는 새 짝을 주면서 옛 짝을 끝냅니다. 새로 받는 것은 한 번에 하나이고, 함께 기다리던 요청은 그 결과를 씁니다. GitHub의 답과 디스크 사이에서 앱이 죽거나 답이 오다 끊기면 옛 짝도 새 짝도 없습니다. 그때와 키를 잃은 때는 "다시 연결"로 끝나고, 다시 연결하면 같은 저장소를 이어서 씁니다. 새 짝을 디스크에 적지 못하면 그 짝을 GitHub에 무효로 해 달라고 하고, 연결을 유지하지 못했다고 말합니다.
  - 계정 이름은 지금 토큰으로 읽은 것만 보입니다. 다시 승인하면 앞의 이름은 지웁니다.
  - **GitHub에 이 휴대폰이 갖지 못한 승인이 남아 있을 수 있으면 그것을 연결에 적습니다.** 키를 잃었을 때, code를 보냈는데 답을 못 받았을 때, 새 짝을 달라고 했는데 답을 못 받고 옛 짝도 거절됐을 때입니다. 뒤의 둘은 요청하기 전에 적어 두고, GitHub가 분명히 거절하거나 답이 오면 지웁니다. 그래서 그 사이에 앱이 죽어도 압니다. 휴대폰을 떠나지 않은 것이 확실한 요청도 지웁니다. 이름을 찾지 못했거나, 길이 없거나, 연결이 맺어지지 않은 때뿐입니다. 연결된 뒤에 끊긴 것과 TLS의 실패는 보냈을 수 있는 것으로 둡니다. 다시 연결해도 이 표시는 남고, 연결을 끊을 때 GitHub에 승인이 남아 있을 수 있다고 말하며 취소하는 곳을 보입니다.
- **저장소는 번호로 기억하고, 이름은 보여 주기만 합니다.** 이름이 바뀌면 따라갑니다. 앱이 만든 저장소인지도 함께 적습니다(D54의 `made_repository_id`).
- **앱이 만든 저장소는 이름이 아니라 표식으로 알아봅니다**(오케스트레이터 결정 2027-01-02). 만들어 달라고 할 때마다 UUID 하나를 정해 계정의 번호, 이름과 함께 디스크에 먼저 적고, 저장소의 `description`에 사람이 읽을 문장과 함께 넣어 보냅니다. 답을 받지 못하면 `GET /repos/{owner}/{repo}`로 그 이름의 저장소를 읽어 표식을 견줍니다.
  - 우리 것이면 바로 고릅니다. 앱이 죽었다 살아나도, 다시 승인해도, 목록에 아직 보이지 않아도 같습니다. 이름이 바뀌었어도 GitHub가 옛 이름을 새 이름으로 돌려보내므로 찾습니다.
  - 표식이 없거나 주인이 다르면 남의 것입니다. 이름이 이미 쓰인다고 말하고 다음 이름을 채웁니다.
  - 없으면 다시 만들 수 있고, 같은 이름이면 같은 표식으로 합니다. 앞의 요청이 늦게 도착해도 알아보기 위해서입니다. 읽지도 못하면 모른다고 말하고, 알기 전에는 어떤 이름으로도 새로 만들지 않습니다.
  - 이름은 쓰인다고 하는데 보이지 않으면 보이지 않는다고 말하고, 비어 있는 다음 이름을 채웁니다. 답이 늦는 것인지 앱이 볼 수 없는 다른 저장소인지 GitHub가 가르지 않기 때문입니다. 이 말은 사실인 동안 남습니다. "다시 확인"을 눌러도, 다른 이름을 적어도 그렇고, 그 이름의 저장소가 보이면 지웁니다.
  - 목록에 있는 이름은 보내지 않습니다. 채워 두는 이름은 목록에 없는 첫 이름입니다.
  - **만들려던 것은 어떻게 되었는지 GitHub가 답하거나, 사용자가 거두거나, 다른 저장소가 정해지면 끝나고, 그 밖의 일로는 끝나지 않습니다.** 앱이 쓰는 저장소는 사용자가 고른 것, 만들어 달라고 하고 거두지 않은 것, 그리고 하나뿐이라 스스로 고른 것(아래의 "단계를 줄입니다")뿐입니다. 모든 단추와 나가는 길을 `BackupWishTest`의 표 하나가 적습니다(자세한 갈래는 *구현자 판단*).
    - 거두는 것: "바꾸지 않기", 승인을 기다리는 동안의 "취소", GitHub에서 승인을 거절한 것, 다른 저장소를 누른 것, 다른 이름으로 만들어 달라고 한 것, 연결을 끊은 것입니다. 다른 저장소를 누르면 GitHub가 그것을 내주지 않거나 답하지 않아도 거둔 것입니다. 사용자의 마지막 말이기 때문입니다. 다른 이름은 앞의 것이 아직 없는 것을 확인한 뒤에 보내고, 보냈으면 새 것이 만들어지지 않아도 앞의 것은 거둔 것입니다. 되돌려 놓지 않습니다.
    - **정한 저장소가 생기면 만들려던 것은 어느 계정의 것이든 끝납니다**(오케스트레이터 결정 2027-01-02). 다른 계정에서 하나뿐인 저장소를 스스로 고른 때도 같습니다. 백업은 저장소 하나에 하기 때문입니다.
    - 그대로 두는 것: 접거나 앱을 떠난 것, 앱이 죽은 것, 승인이 끝나 다시 연결한 것, 늦은 승인, 이름을 적는 것, "다시 확인"입니다. 다른 계정으로 연결하면 그 계정에서는 찾지 않고, 거기서 저장소를 정하지 않은 채 처음 계정으로 돌아오면 이어집니다.
    - 거둔 뒤에 그 저장소가 GitHub에 생겨 있으면 여느 저장소와 같습니다. 목록에 보이고, 아직 정한 저장소가 없는데 그것 하나뿐이고 비었을 때만 스스로 고릅니다.
    - 만들려던 것이 남아 있으면 화면은 언제나 고르는 화면입니다. 바꾸던 중에 앱이 죽어도 거기로 돌아와 거둘 단추를 보입니다. 아직 찾지 못했다는 줄은 만들려던 것이 남아 있는 동안 다른 말 곁에 늘 섭니다. 다른 계정으로 연결했거나, 앱이 설치된 곳이 없거나, 목록을 읽지 못해도 그렇습니다. 다시 만들 수 있다는 말은 만드는 단추가 있는 곳에서만 합니다. 다시 연결해야 할 때는 연결하면 무엇을 쓰게 되는지 먼저 말합니다.
    - 그동안 그 계정에서는 하나뿐인 다른 저장소도 스스로 고르지 않습니다.
  - 출처: `description`은 비공개 저장소의 답에도 늘 있는 값입니다. [Create a repository for the authenticated user](https://docs.github.com/en/rest/repos/repos?apiVersion=2026-03-10#create-a-repository-for-the-authenticated-user)와 [Get a repository](https://docs.github.com/en/rest/repos/repos?apiVersion=2026-03-10#get-a-repository)의 schema가 required로 적었고, 읽는 데는 Metadata read만 필요합니다. 옛 이름은 [Renaming a repository](https://docs.github.com/en/repositories/creating-and-managing-repositories/renaming-a-repository)에 있습니다(2027-01-02에 읽음).
  - 버린 안: 이름으로 알아보기. 같은 이름의 공개 저장소나 다른 계정의 것을 앱이 만든 것으로 잘못 압니다.
- **올려도 되는지는 `Repositories.standing()` 하나가 답하고, 올리기 전마다 묻습니다.** 공개, 회사 전체 공개(internal), 보관됨, 막힘, 쓰기 권한 없음, 없어짐, 다른 계정으로 옮겨짐은 거절입니다. GitHub가 답하지 않으면 허락이 아닙니다.
  - **답에 있어야 하는 값:** `private`가 true, `archived`와 `disabled`가 false, `permissions.push`가 true입니다. 하나라도 없으면 쓰지 않습니다. 앞의 셋은 GitHub의 공개 schema가 늘 있다고 적은 값입니다. `permissions`는 늘 있다고 적지 않았지만, 쓸 수 있는지 모르는 저장소에는 올리지 않습니다(오케스트레이터 결정 2027-01-02).
  - **없어도 되는 값은 `visibility` 하나입니다.** schema가 늘 있다고 적지 않았고, 누구나 볼 수 있는지는 `private`가 답합니다. 있으면 `private`이어야 합니다.
  - 출처: [Get a repository](https://docs.github.com/en/rest/repos/repos?apiVersion=2026-03-10#get-a-repository), [List repositories accessible to the user access token](https://docs.github.com/en/rest/apps/installations?apiVersion=2026-03-10#list-repositories-accessible-to-the-user-access-token) (2027-01-02에 읽음)
- **화면은 상태 하나입니다**(오케스트레이터 결정 2027-01-02). `ui/BackupState.kt`의 sealed type 하나가 사용자가 보고 있는 것을 말합니다. 저장소가 어떤지는 그 저장소의 경우 안에, GitHub에 묻는 중이라는 것은 답을 기다리는 경우 안에 있습니다. 문장과 단추는 `ui/BackupParts.kt`의 `partsOf` 한 곳에서만 나옵니다. 깃발을 더하지 않고 경우를 더합니다. `BackupPartsTest`가 모든 경우를 지나며 말이 없는 경우, 서로 어긋나는 두 문장, 문장이 가리키는데 없는 단추를 찾고, `BackupWalkTest`가 화면이 내놓는 단추만 눌러 봅니다.
  - "비공개 저장소입니다"는 화면이 앞에 온 뒤에 그 저장소를 두고 받은 답에만 섭니다. 방금 만든 저장소는 만든 답이 그 답입니다. 그 전에는 묻고 있다고, 실패하면 확인되지 않았다고 합니다.
  - 누른 것의 답은 다음에 누를 때까지, 그리고 사실인 동안만 남습니다. 접었다 펴서 다시 읽어도 그렇습니다. GitHub의 화면을 여는 것도 누르는 것입니다. 거기서 고치고 올 수 있기 때문입니다. 쓸 수 없다고 한 저장소가 새 목록에서 쓸 수 있게 되었거나, GitHub에 닿지 못했다고 했는데 GitHub가 답하면 그 말은 지웁니다. 읽지 못했다는 말은 답이 아니므로 읽히면 지웁니다. 이름에 대한 말은 그 이름과 함께 남습니다.
- **단계를 줄입니다**(*구현자 판단*). 보이는 저장소가 하나이고 쓸 수 있고 비었으면 스스로 고르고 화면에 보입니다. 다른 자료가 든 저장소는 고르기 전에 말하고 새 저장소를 권합니다. 앱이 모든 저장소를 볼 수 있으면 스스로 고르지 않고 줄이는 화면으로 안내합니다. 백업이 이미 든 저장소는 그렇다고 말할 뿐 읽지 않습니다.
- **연결을 끊으면 GitHub에도 알립니다.** 휴대폰의 것을 먼저 지우고, 하고 있던 다른 일을 기다리지 않습니다. 그 일은 `GitHubConnection.held()`가 준 앞의 연결에 묶여 있어, 늦게 끝나도 그 뒤에 만든 연결을 기다리게 하거나 바꾸지 못하고, 승인을 새로 시작하지도 못합니다. GitHub는 무효가 되었다고 계정 주인에게 알릴 수 있어 화면이 미리 말합니다. 알리지 못해도 이 휴대폰에서는 지우고, 지운 승인이 언제까지 유효한지와 GitHub에서 취소하는 곳을 보입니다.
- **한도에 걸리면 GitHub가 말한 때까지 요청을 보내지 않습니다.** 말이 없으면 문서대로 1분입니다. 기다린 시간은 휴대폰의 시계가 아니라 켜져 있던 시간으로 잽니다. 앱이 스스로 다시 해 보는 일은 없습니다.
- **client secret은 릴리스에 서명하는 job만 봅니다**(*구현자 판단*). `tools/apk_sign.py`가 시험을 통과한 APK의 사본에 asset `github-app-secret`으로 넣고 서명합니다. 그래서 PR의 빌드, 서명하지 않은 산출물, 로그에는 없습니다. 이 asset이 없는 앱은 설정에 "데이터 백업"을 보이지 않습니다.
  - 배포한 APK에서는 누구나 꺼낼 수 있으므로 이 값이 사용자를 지키지는 않습니다. 지키는 것은 PKCE와 토큰의 봉인입니다. GitHub가 code를 바꿀 때 이 값을 요구해서 둡니다.
  - 버린 안: Gradle의 `BuildConfig`에 넣기. 서명하지 않은 APK를 만드는 job과 그 산출물에 값이 들어갑니다.
- **HTTP는 플랫폼의 `HttpsURLConnection`이고, `GitHubHttp`라는 함수 하나 뒤에 있습니다.** 시험은 그 자리에 `FakeGitHub`를 놓습니다. 시험은 실제 GitHub를 부르지 않습니다.

**대체한 것:** D51의 "앱에는 `INTERNET` 권한이 없습니다".

**한계:**
- 키나 답을 잃어 이 휴대폰에 없는 승인은 앱이 끝낼 수 없어, GitHub에서 끝날 때까지(길면 6개월) 남습니다. 연결을 끊을 때 그렇게 말하고 GitHub의 취소 화면을 보입니다. 거기서 이 앱의 승인을 취소하면 모두 끝납니다.
- 표식은 사용자가 저장소의 설명에서 지울 수 있습니다. 만든 답을 잃은 뒤 앱이 확인하기 전에 지웠을 때만, 앱은 그것을 남의 저장소로 봅니다.
- 이미 한 설치를 바꾼 뒤(저장소를 줄이거나 더한 뒤)에는 GitHub가 앱으로 돌려보내지 않습니다. 사용자가 직접 돌아오면 화면이 다시 확인합니다.
- 공개로 바뀐 것은 다음에 물을 때 압니다. 묻고 올리는 사이에 바뀌면 그 하나는 올라갑니다.
- App Link(`https://` 주소)는 쓰지 않습니다. 쓰려면 소유한 도메인에 `assetlinks.json`을 두고, 그 주소를 GitHub App의 callback에 더해야 합니다.
- 브라우저에서 앱으로 돌아오는 것, 저장소를 하나도 고르지 않은 설치, Keystore가 실기기에서 어떤지는 #53에서 봅니다.

## D57. 휴대폰의 검색: 저장한 사본 없이, 메모리에서 접어 훑는다 (#311, 2027-01-02)

**문제:** #311 결정 11은 접은 글을 담은 캐시 표를 두자고 했습니다. 표는 사용자의 글이 하나 더 생기는 자리라, 영구 삭제(D53)마다 비워야 합니다. 플랫폼 SQLite에는 FTS5가 없습니다.

**검토한 안**
- A. 표 없이, 검색을 열 때 행의 글을 메모리에서 접어 훑는다.
- B. 처음부터 결정 11의 표를 둔다. 지울 때마다 비워야 하는 사본이 하나 늘어납니다.
- C. FTS5. 플랫폼 SQLite에 없습니다.

**측정:** 합성 자료(행 10개 가운데 항목 5, 수집 2, 첨부 2, Relation 1. 항목 본문은 40낱말)를 앱의 Room 저장소에 넣고 쟀습니다. Intel Core Ultra 7 265K, WSL2, Robolectric의 SQLite, JVM입니다. 다른 일이 함께 도는 PC(load 5~7)였고 실기기 수치가 아닙니다. 전체를 세 번 돌렸고, 돌릴 때마다 여는 시간은 6번, 글자마다의 시간은 7개 입력을 6번씩 쟀습니다. "여는 시간"은 행을 읽고 접어 빈 질의에 답하기까지, "글자"는 입력을 바꾼 뒤 결과가 나오기까지이고 화면을 그리는 시간은 없습니다.

| 행 | 여는 시간 | 글자(최대) | 행 하나가 바뀐 뒤 | 쥐고 있는 heap |
|---|---|---|---|---|
| 3,000 | 19~40 ms | 6 ms | 39~49 ms | 약 5 MB |
| 15,000 | 171~443 ms | 13 ms | 282~366 ms | 약 21 MB |
| 100,000 | 6.6~9.8 s | 39 ms | 2.5~3.0 s | 약 226 MB |

공유받은 글을 읽게 한 뒤, 15,000행에 약 1 KB의 공유받은 글 1,500개(합 1.7 MB)를 원본 파일로 두고 다시 세 번(각각 6번 열기, load 7~9) 쟀습니다. 행에서 찾은 첫 결과는 194~568 ms, 공유받은 글까지 든 결과는 244~720 ms, 글자마다는 최대 21 ms, 행 하나가 바뀐 뒤는 335~404 ms, 쥔 heap은 약 26 MB였습니다. 방금 쓴 파일이라 page cache에 있는 상태의 수치입니다.

**결정** (*구현자 판단*이라고 적은 것은 구현하며 정했습니다. 나머지는 오케스트레이터 결정 2027-01-02)

- **A입니다.** 기준(15,000행을 1초 안에 열고 글자마다 200 ms 안에 답함)을 지켰습니다. 행은 `rev`가 같으면 다시 접지 않고, 검색을 닫으면 읽은 것을 모두 놓습니다. 읽고 훑는 일은 main thread 밖에서 하고, 새 글자가 오면 앞의 훑기를 멈춥니다. 영구 삭제는 `Trace.SEARCH`로 쥔 것을 바로 놓고 다시 읽습니다.
- **접기는 함수 하나입니다**(`search/Fold.kt`): NFC, 전각 영숫자·기호를 반각으로, 소문자, 이어진 공백은 하나. 부분 문자열로 찾으므로 "트리"가 "트리를"을 찾습니다. Hub의 `hangul-bigram@1`(D27)은 색인이 있을 때의 것이라 옮기지 않습니다.
- **모든 낱말이 한 항목 안에** 있어야 하고 순서는 상관없습니다.
- **순서**(*구현자 판단*): 이름(제목, 파일 이름)에 낱말이 모두 있는 것이 먼저, 그 안에서는 날짜가 늦은 것부터, 날짜 없는 것이 끝, 같으면 이름 순. 날짜는 강의의 날, 마감, 시작의 차례이고, 파일과 글은 담은 날(Asia/Seoul)입니다.
- **찾는 것:** 휴지통에 없는 모든 종류의 Item(제목, 본문, 주소 칸, 객관식의 보기), 파일의 보이는 이름과 처음 이름, Capture의 글과 주소. 공유받은 글(role `text`인 첨부), Item의 사용자가 적는 칸. **찾지 않는 것:** PDF, 사진, 녹음, role `file`인 첨부(.txt 포함) 안의 글자(#315), 휴지통. 화면이 이를 말합니다.
- **공유받은 글**은 다른 앱이 보낸 말을 `Shares.keep`이 파일로 둔 것이라 이름이 없고, 사용자가 담은 것 그대로입니다. 검색을 열 때 이 휴대폰의 원본에서 읽습니다. 글마다 **앞의 64 KiB**까지, 글자 경계에서 자릅니다(열면 전부 보입니다). 접은 말은 sha256별로 메모리에만 두고, 그 행이 있고 검색이 열려 있는 동안 다시 읽지 않습니다. 행을 읽은 결과를 먼저 보이고 글은 읽히는 대로 합칩니다. 다 읽기 전에는 "없음"이라고 말하지 않습니다. 원본이 없거나 읽히지 않는 글은 건너뜁니다.
- **Item의 사용자가 적는 칸**(`instructor`, `room`, `place_text`, `scope_text`, `submission`, `eligibility_text`, `documents_text`, `due_text`, `url`)은 본문처럼 찾습니다. 목록은 `FreeTextTest`가 schema에서 "pattern, enum, const, format이 없는 문자열"을 뽑아 지킵니다. 증거(`refs`)는 사람이 적지 않아 뺍니다.
- **화면**(*구현자 판단*): 검색 단추는 좁은 창에서는 위쪽 "더보기" 옆, 넓은 창에서는 Rail의 맨 위입니다. 누른 것은 그것이 사는 화면(항목 화면, 강의 화면, 자료 뷰어)을 검색 안에서 보이고, 두 칸이면 결과가 옆에 남습니다. 검색을 나가면 적은 말을 버립니다(One UI와 같음. 검색 기록은 두지 않습니다). 화면을 접거나 시스템이 앱을 끝내면 말과 연 것이 남습니다.
- **검색에서 연 것은 검색의 것입니다**(2027-01-02). 여는 곳과 닫는 곳은 `SearchModel`과 그것이 부르는 `SearchDetails` 하나이고, 사용자의 동작이나 행이 없어진 일로만 바뀝니다. 화면을 다시 만드는 일로는 바뀌지 않습니다. 강의 화면과 자료 뷰어는 검색이 따로 가진 모델(`LecturesModel`, `StockModel`)이라 탭에 열어 둔 것과 섞이지 않습니다. 항목은 `AgendaModel` 하나에서 엽니다. 폼에 적은 것이 기다리는 자리가 둘이면 검색에서 적은 것을 탭에서 찾지 못하기 때문입니다. 대신 탭에 어느 항목이 열려 있었고 폼이 열려 있었는지를 기억했다가 되돌립니다. 되돌리기는 사용자가 그 항목을 다시 열고 "고치기"를 누르는 것과 같은 함수이고, 지금의 행 위에 엽니다. 그래서 검색에서 바꾼 마감이나 리마인더가 폼에도 있고, 목록에 없는 항목은 열지 않습니다. 버린 안: 탭의 모델을 그대로 쓰고 떠나는 규칙만 고치기(처음 구현. 접으면 소리가 멈추고, 소리가 나는데 멈춤 단추가 없고, 탭의 상태가 바뀌었습니다). 기억한 폼을 그대로 다시 열기(그사이 검색에서 저장한 것을 옛 값으로 덮었고, 휴지통에 넣은 항목을 열었습니다).

| 일 | 소리 | 저장하지 않은 폼 | 그 뒤 탭이 보이는 것 | 검색 |
|---|---|---|---|---|
| 검색을 연다 | 탭에서 나던 소리는 멈춤(제자리에서 쉼) | 적은 것이 있으면 탭에 열린 채 남고, 없으면 닫힘 | 열어 둔 것 그대로 | 빈 칸으로 시작 |
| 결과를 누른다 | 앞 결과의 소리는 끝나고, 녹음 파일이면 새로 재생 | 앞 항목의 폼은 적은 것이 있으면 "고치기"에서 기다림 | 그대로 | 말과 목록 자리가 남음 |
| 열린 결과를 다시 누른다 | 계속 | 그대로 | 그대로 | 그대로 |
| 검색 중에 Rail의 검색 단추를 누른다 | 계속 | 그대로 | 그대로 | 그대로 |
| 접기, 펴기, 돌리기 | 계속. 멈춤 단추가 보임 | 적은 것이 없어도 열린 채 남음 | 그대로 | 말, 연 것, 목록 자리가 남음 |
| 뒤로. 화살표와 시스템의 뒤로가 같음 | 연 자료와 함께 끝남 | 폼 → 항목 → 결과의 차례. 적은 것은 "고치기"에서 기다림 | 검색이 열기 전에 열려 있던 것 | 결과로, 그다음 검색을 나감 |
| 다른 목적지, 알림, "카드 만들기", GitHub에서 돌아옴(D56) | 끝남 | 적은 것은 "고치기"에서 기다림 | 검색이 열기 전에 열려 있던 것. 알림은 제 화면, GitHub에서 돌아오면 "데이터 백업" | 나감. 적은 말은 버림 |
| 열린 것을 휴지통에 넣거나 영구 삭제 | 끝남 | 휴지통이면 기다리고, 영구 삭제면 버림(D55) | 검색이 열기 전에 열려 있던 것. 그것이 이 항목이면 목록 | 결과로. 목록 자리가 남음 |
| 시스템이 앱을 끝냄 | 그 자리에서 쉼 | 적은 것이 남음 | 검색이 열기 전에 열려 있던 것 | 말, 연 것, 목록 자리가 남음. 1만 자가 넘는 말만 빠짐(`kept`) |
| 다른 앱으로 간다 | 그 자리에서 쉼. 파일을 찾는 중이던 녹음도 멈춘 채 열림 | 그대로 | 그대로 | 그대로 |
| 탭에 열어 둔 그 항목을 검색에서도 열어 바꾼다 | | 탭의 폼에 적던 것은 "고치기"에서 기다림. 적은 칸은 적은 대로, 나머지 칸은 검색에서 바꾼 대로 | 그 항목, 적던 것이 기다리면 그 폼. 검색에서 저장하거나 취소한 폼은 없음. 휴지통에 넣었으면 목록이고, 되살려 "고치기"를 누르면 적은 것이 있음. 영구 삭제면 적은 것도 없음 | 검색에서 하지 않고 탭에서 한 것과 같음 |
| 원본을 저장하는 중 | | | | 저장할 곳을 묻거나 쓰는 동안 다른 결과는 듣지 않음. 쓰는 동안은 뒤로도 듣지 않음. 묻는 중에 검색을 나가면 저장을 그만둠 |

- **목록의 자리**는 새 말을 적을 때만 맨 위로 갑니다. 영구 삭제로 다시 읽는 동안에는 자리를 따로 두었다가 다 읽히면 돌아옵니다.
- **발췌와 굵은 글자는 보이는 글자(grapheme) 단위로 자릅니다**(`android.icu.text.BreakIterator`): 국기, 가족, 피부색, 결합 문자.
- **원본 옆의 메모**는 원본이 파일이든 사진이든 녹음이든 "함께 적은 메모"이고, 과목은 그 기록이나 그 원본이 묶인 강의의 것입니다.

**한계**
- 100,000행에서는 여는 데 몇 초가 걸립니다. 거의 모두 행을 읽는 시간입니다. 같은 PC에서 2,000행씩 나눠 읽으면 읽기만 7초에서 1.5초가 됐습니다. 쓰지 않았습니다.
- 실기기에서는 재지 않았습니다.

## D58. 기록의 백업: 언제 올리고, 언제 묻고, 어떻게 이어 가는가 (#312, 2027-01-02)

**문제:** D54는 저장소 안의 모양을, D56은 연결을 정했습니다. 남은 것은 휴대폰이 스스로 백업하는 일입니다. 앱은 아무 때나 죽고, 네트워크는 끊기고, 저장소는 그사이 바뀌며, 사용자는 백업이 되고 있다고 믿습니다.

이 결정은 **행(기록)의 백업**입니다. 원본(녹음, 사진, 파일)과 되살리기는 #312의 다음 PR입니다. 화면도 원본이 이 휴대폰에만 있다고 말합니다.

**결정** (때, 7일, 묻는 것은 #312의 결정입니다. *구현자 판단*이라고 적은 것은 만들며 정했습니다. 파일은 `apps/android/app/src/main/kotlin/campuslife/android/backup` 아래의 것입니다)
- **무엇을 보낼지는 `:owner`의 `nextBackup` 하나가 정합니다.** 참조(`backup_repository.py`)의 답과 견주는 것은 계약의 `next` 보기와 무작위 3,000건입니다. 만들어진 tree의 sha가 셈한 것과 같지 않으면 commit하지 않습니다.
- **한 번의 백업은 `BackupRun`입니다. 어느 요청에서 죽어도 됩니다.** 브랜치가 옮겨지기 전에는 앞의 백업이 그대로이고, 옮겨진 뒤에는 다음 시도가 "같다"에서 끝납니다.
  - 가는 도중의 tree를 적어 두고, head가 그대로면 거기서 이어 갑니다(*구현자 판단*). 첫 백업이 끊길 때마다 처음부터 올리지 않습니다. 적어 둔 tree가 GitHub에서 없어졌으면 처음부터 합니다.
  - 그래서 도중에 바뀐 행도 이어 가는 시도에 듭니다. 무엇이 남았는지는 적어 둔 tree와 지금의 행을 견주어 다시 셈합니다.
- **쓰는 요청마다 바로 앞에서 `Repositories.standing()`을 묻습니다.** 도중에 공개로 바뀌거나 기본 브랜치가 바뀌면 그다음 것부터 보내지 않습니다. 요청이 쓰는 것마다 하나 늡니다.
  - 쓰는 길은 `GitDatabase.mayWrite()` 하나입니다. 묻고 나서 "예"일 때만 쓸 수 있는 것을 하나 주고, 그것으로 요청 하나만 보냅니다. 처음에는 쓰는 곳마다 묻는 줄을 두었는데, 혼자 가는 행의 blob과 tree 앞에서 빠져 있었습니다.
  - 쓰기의 409는 권한이 없다는 답이 아니라 남이 바꾸고 있다는 답입니다. 저장소를 다시 봅니다. 네 번 모두 그러면 나중에 저절로 다시 합니다.
- **한 번의 백업은 저장소 하나의 것입니다.** 하는 동안 다른 저장소를 고르면 그 실행은 아무것도 적지 않고 끝나고, 새 저장소의 백업이 따로 옵니다.
- **때:** 마지막으로 바뀌고 10분 뒤, 처음 바뀌고 1시간 안, 하루 한 번, 그리고 "지금 백업". 모두 WorkManager의 unique work 하나(`backup`)라 둘이 함께 돌지 않습니다. 네트워크가 있을 때만 돌고, 종류는 가리지 않습니다.
  - 나아질 수 있는 실패만 다시 하고, 간격은 10분부터 두 배씩 늘어납니다. 나머지는 행이 바뀌거나, 다시 연결하거나, 하루가 지나거나, 사용자가 누를 때까지 기다립니다. GitHub가 말한 때 전에는 어느 것도 묻지 않습니다.
  - "지금 백업"을 누른 것은 **처음 해 볼 때까지만** 누른 것입니다. 해 보고 안 됐으면 다른 재시도와 같습니다. 화면은 까닭을 말하고, 단추는 다시 눌리고, 그 뒤의 변경은 10분 안에 백업을 부릅니다.
- **머리를 모르면 묻습니다**(D54의 세 까닭). 답은 사용자가 본 commit 하나에만 듭니다. 그사이 다른 commit이 오면 다시 묻습니다. 되살리기가 없는 동안 화면은 "복원" 단추를 보이지 않고, 아직 없다고 말합니다.
- **7일 동안 백업이 없으면 알림 하나와 홈의 카드로 말하고, 백업이 되면 둘 다 없앱니다.** 저장소를 정한 때부터 셉니다. 다시 연결해야 하는 것도 셉니다. 연결하지 않았으면 말하지 않습니다. 해 본 것이 있으면 화면이 그 까닭을 말하고, 없으면 시작하지 못했다는 것(연결이 없었거나 휴대폰이 미룸)과 "지금 백업"을 말합니다. 늦었을 때 "10분"을 약속하지 않습니다. 새 저장소를 기다리느라(D56) 쉬는 것도 말합니다.
- **백업의 상태는 `noBackupFilesDir/backup-notes` 한 파일입니다**(*구현자 판단*). 마지막 백업, 멈춘 까닭, 이어 갈 tree, 사용자의 답, 기다릴 때, 7일의 시작입니다. 없어지거나 읽을 수 없으면 새로 만듭니다. 그때 잃는 것은 **마지막 백업이 언제였는지**, 이어 갈 자리, 7일의 셈, 사용자의 답입니다. 무엇을 보낼지는 잃지 않습니다. 답을 잃으면 다시 묻고, 마지막 백업은 다음 백업이 저장소를 보고 다시 적습니다. 연결을 끊으면 백업한 적이 있다는 것 하나만 남기고 지웁니다. 버린 안: 주인의 데이터베이스에 표를 더하기(백업할 때마다 주인의 표가 바뀌고, 계약의 `owner.sql`이 앱의 사정을 알아야 함).
- **화면은 그 상태를 읽기만 합니다.** 문장과 단추는 연결의 것과 함께 `partsOf` 하나가 정합니다. 말은 그런 동안만 둡니다(D56): 그 저장소에 쓸 수 없다고 GitHub가 답하면, 저절로 다시 한다는 말과 이어 갈지 묻는 말은 거둡니다. 뒤에서 돌던 백업이 연결이 끝난 것을 알면 열려 있는 화면도 바로 "다시 연결"이 됩니다.
  - **"아직 백업하지 않았습니다"는 알 때만 말합니다:** 저장소를 들여다본 시도가 백업을 찾지 못했거나, 연결한 적도 백업한 적도 없을 때입니다. 그 전에는 아직 모른다고 하고, 기록이 이 휴대폰에만 있다고도, 몇 개가 남았다고도 하지 않습니다. 브랜치를 옮기라는 요청의 답을 잃으면 다시 모르는 것이 됩니다.
  - **"그 뒤로 바뀐 기록이 없습니다"도 알 때만 말합니다:** 마지막 백업은 제 epoch를 적어 둡니다. 지금의 epoch가 다르거나 `change_seq`가 그보다 작으면 모든 행이 기다리는 것입니다. 묻는 중이거나 바뀐 것을 찾는 중에는 이 말을 하지 않습니다.
  - 도중에 멈춘 시도에도 까닭이 있습니다. 시도는 "도중에 멈췄습니다"를 적고 시작하고, 끝나며 그것을 바꿉니다. 그래서 process가 죽어도 화면이 말합니다.

**비용**(합성 15,000행, 6.3 MB. PC의 JVM(Core Ultra 7 265K, WSL2)에서 세 번, 새 process마다 일곱 번. 휴대폰에서 재지 않음): 한 순간을 읽는 데 34–55 ms, 글과 sha를 모두 만드는 데 처음 109–129 ms, 그 뒤 43–84 ms입니다. 모두 main thread 밖입니다. 요청 사이에 쉬는 시간은 첫 백업 36초, 1행이 바뀐 백업 3초입니다.

**한계:**
- 행이 그대로인지 알려면 저장소를 읽어야 합니다(요청 6개). 휴대폰만 보고 건너뛰면 남이 바꾼 백업을 모릅니다.
- 앱을 강제 종료하면 다음에 열 때까지 백업도 알림도 없습니다. 절전이 배경 작업을 얼마나 늦추는지는 #53에서 봅니다.
- 알림을 허락하지 않았으면 홈의 카드만 말합니다.
- 실제 GitHub의 시간, 500개짜리 tree가 10초 안에 되는지, 휴대폰에서 걸리는 시간은 #53에서 잽니다. 시험은 `FakeGitHub`와 그 안의 git뿐입니다.

## D59. 키보드와 터치패드: 동작은 화면이 말하고, 키는 표 하나가 정한다 (#310, 2027-01-02)

**문제:** 휴대폰에 키보드를 연결해 쓰면 화면을 만져야만 되는 일이 많았습니다. 키를 다루는 코드가 없었고, 키보드를 연결하면 Activity가 다시 만들어져 포커스를 잃었습니다(시험으로 확인: manifest의 줄을 빼면 `KeyboardAttachedTest`가 집니다). 나중에 사용자가 키를 바꿀 수 있어야 합니다.

**결정**
- **동작과 키는 둘입니다.** 동작은 `Act`(enum) 하나이고, 이름, 처음 키, 어디서 되는지, 바꿀 수 있는지를 가집니다. 이름은 바꾼 키와 함께 저장되므로 나중에 바꾸지 않습니다. "이 동작의 지금 키"와 "이 키의 지금 동작"은 `Shortcuts.table`만 답합니다. 바뀌지 않는 표(`KeyTable`) 하나를 담은 `StateFlow`이고, 사용자가 키를 바꾸면 새 표가 됩니다. 처리는 누를 때의 표를 읽고, 설정의 목록은 표를 지켜보아 떠 있는 동안에도 바뀝니다. One UI의 목록은 시스템이 띄울 때마다 새로 물으므로 그때의 표를 줍니다. 사용자가 키를 바꾸는 법은 D61에 있습니다.
- **화면은 떠 있는 동안만 제 동작을 말합니다**(`Does`). 키는 모릅니다. 숨은 칸은 composition에 없어 듣지 않습니다. 한 동작을 둘이 말하면 시험이 집니다. Inbox처럼 폼이 여럿인 화면은 포커스가 있는 것만 말합니다.
- **글을 적는 일이 먼저입니다.** 글 칸에서는 Ctrl이 눌린 키와 Esc만 동작입니다. modifier는 정확히 비교하고, Alt나 Meta가 눌린 키와 Shift+Space는 어떤 동작도 아닙니다. 한/영을 바꾸는 키일 수 있기 때문입니다.
- **창의 키는 한 입구로 옵니다.** PageUp, PageDown, Esc는 창보다 먼저 묻고, 나머지는 창이 쓰지 않은 것만 받습니다. Compose가 Ctrl+PageDown까지 포커스를 옮기거나 목록을 미는 데 써 버리기 때문입니다(시험으로 확인). 이 앞뒤는 `Doers`만 압니다. Activity는 `hears`, 대화상자는 `hearing`을 쓰고, 둘 중 한쪽만 듣는 창은 만들 수 없습니다. 버린 안: 모두 `onKeyDown`(처음 결정. 위의 까닭으로 쪽을 넘기지 못함), 셸의 `Modifier.onKeyEvent`(포커스가 없으면 듣지 못함).
- **대화상자는 제 창이라** 제 동작만 듣습니다(`AppDialog`). 대화상자가 떠 있는 동안 밑의 화면은 키를 듣지 않습니다.
- **Esc**는 글 칸에서는 포커스만 놓고, 그다음에는 시스템의 뒤로와 같은 길로 연 것을 닫습니다. 적던 것은 남습니다(D55). 닫을 것이 없으면 아무 일도 하지 않습니다. 그때도 앱이 Esc를 받습니다. 어떤 시스템도 그것을 뒤로로 바꾸어 앱을 닫지 못하게 하려는 것입니다.
  - **예외: 대화상자에서는 글 칸에 있어도 Esc 한 번에 닫힙니다.** 이름 바꾸기가 그렇습니다. 칸이 하나인 대화상자에는 포커스를 놓고 갈 곳이 없고, 시스템의 대화상자도 그렇게 닫힙니다. 적던 이름은 남고, 밑의 화면은 그대로입니다. 버린 안: 대화상자에서도 두 단계.
- **키보드 연결로는 Activity를 다시 만들지 않습니다**(`configChanges="keyboard|keyboardHidden|navigation"`). D40 결정 8의 예외입니다. 접고 펴기는 전처럼 다시 만듭니다.
- **첫 포커스:** 사용자가 연 폼은 첫 칸, 번호로 간 화면은 그 내용, 카드는 카드 본문입니다. 키보드가 연결되어 있을 때만 옮기므로, 없을 때 화면 키보드가 새로 뜨지 않습니다. 앱이 처음 열릴 때는 내용이 포커스를 갖습니다. 그러지 않으면 첫 단추(검색)가 가져 Space가 그것을 누릅니다. 저장하는 동안 꺼진 글 칸은 저장이 거절되거나 실패해 다시 켜지면 포커스를 돌려받습니다. 그사이 사용자가 다른 곳으로 옮겼으면 그대로 둡니다.
- **테두리는 셸이 하나만 그립니다.** 글자색 선을 바탕색으로 감싸 어느 바탕에서도 3:1을 넘습니다. 터치로 쓸 때와 글 칸에서는 그리지 않습니다. 단점: 대화상자에는 닿지 않습니다. *(D61로 바뀜: `AppDialog`는 제 테두리를 그립니다. 나머지 대화상자는 그대로입니다)*
- **확대와 옮기기:** 문서와 사진에서 Ctrl+휠, 두 손가락 벌리기, 두 번 누르기, 키가 같은 배율을 바꿉니다. Shift+휠과 옆으로 쓸기는 확대한 것을 옆으로 옮깁니다. 터치패드가 마우스로 보여 벌리기가 오지 않아도 Ctrl+휠과 키가 됩니다.
- **한/영 전환은 만들지 않습니다.** 설정의 한 줄이 휴대폰의 하드웨어 키보드 설정을 엽니다. 버린 안: 앱이 한글을 조합(이 앱에서만 됨), 키보드 배열 파일(된다는 근거가 없음).

**한계**
- One UI가 먼저 쓰는 키, 실제 한글 키보드의 조합 중에 누르는 키, 터치패드가 무엇으로 보이는지는 실기기에서 봅니다([사내] #53).
- 터치한 뒤 처음 누르는 Tab이나 방향키는 시스템이 터치 모드를 끝내는 데 씁니다. Ctrl+숫자와 Esc는 직접 끝냅니다.
- 글 칸은 Ctrl+Shift+Z(다시 실행)를 스스로 써서 앱에 오지 않습니다. 그래서 고를 수 없습니다(D61).

## D61. 사용자가 단축키를 바꾼다: 고를 수 있는지는 함수 하나가 말한다 (#310, 2027-01-02)

**문제:** 키보드마다 누르기 쉬운 키가 다르고, 휴대폰이 먼저 쓰는 키는 앱에 오지 않습니다. 그래서 사용자가 키를 바꿀 수 있어야 합니다. 그러나 잘못 고른 키는 글을 적는 일을 막거나 앱을 키로 쓸 수 없게 합니다.

**결정**
- **고를 수 있는지는 `refusalOf(키, 동작)` 하나가 말합니다.** 된다고 하거나 안 되는 까닭을 줍니다. 누른 키, 저장된 키, 백업에서 온 키가 모두 여기를 지나고, 표(`KeyTable`)는 이것이 거절한 키를 담지 않습니다. 시험은 모든 key code를 modifier의 모든 조합과 함께 봅니다.
  - 되는 것: Ctrl이나 Ctrl+Shift와 함께 누르는 글자, 숫자, 기호, F1–F12, PageUp, PageDown. 카드 동작에는 글자, 숫자, 기호 하나와 Space도, 쪽 넘기기에는 Ctrl 없는 PageUp과 PageDown도 됩니다.
  - 안 되는 것: Alt나 command와 함께 누르는 키, Ctrl+Space와 Shift+Space(한/영), Tab, Enter, Esc, 방향키, 글 칸이 스스로 쓰는 키(Ctrl+A·C·H·V·X·Y·Z, Ctrl+Shift+Z, Ctrl+`\`, Backspace, Delete, Insert, Home, End), 나머지 모든 키.
  - Ctrl과 함께 고른 키는 글 칸에서도 제 동작을 하고 적던 글을 바꾸지 않습니다. `ChangedKeysTest`가 저장의 키로 하나씩 눌러 봅니다. 글 칸에서 듣지 않는 것은 둘입니다: 카드 동작(답 보기, 평가)은 어떤 키를 주어도, "이전 쪽"과 "다음 쪽"은 Ctrl 없는 PageUp과 PageDown에만.
  - Ctrl을 더해도 거절되는 키는 "Ctrl과 함께 누르세요"라고 하지 않고 그 까닭을 바로 말합니다. 까닭이 누르라고 한 키는 모두 고를 수 있습니다.
- **한 동작의 키는 둘까지입니다.** 처음부터 키가 셋인 "이전 쪽", "다음 쪽"만 셋까지입니다. 버린 안: 처음 값을 둘로 줄이기(PageUp이 바로 있는 키보드나 대괄호가 먼저인 키보드 가운데 하나가 잃음).
- **바꾸는 곳은 "설정"의 "키보드 단축키"입니다.** 줄을 누르면 그 동작의 대화상자가 열리고, 누른 키가 고른 자리에 들어갑니다. "저장"을 누를 때까지 아무것도 바뀌지 않습니다. 키를 빼기, 하나 더하기, 처음 값으로도 거기서 합니다. 키가 들어가면 포커스가 "저장"으로 가므로 Enter로 끝납니다.
- **키를 기다리는 동안에는 어떤 창에서도 동작이 일어나지 않습니다.** 모든 창의 `Doers`가 묻는 곳 하나(`AsksForKey`)가 키를 먼저 받습니다. Esc는 그만두고, Tab, Enter, 방향키와 시스템의 키는 그대로 지나갑니다. 단점: 그동안 Space는 단추를 누르지 않습니다.
- **다른 동작의 키를 누르면** 어느 동작의 키이고 그 동작에 무엇이 남는지를 보이고, "저장"이 옮깁니다. 키가 없는 동작도 됩니다. 목록은 "키 없음"이라고 말합니다. 처음 값으로 되돌릴 때 그 키를 다른 동작이 쓰고 있어도 같게 묻습니다.
- **저장은 SharedPreferences `shortcuts`에 바꾼 동작만 둡니다.** `동작 이름 → 키 목록`이고, 키는 `ctrl+shift+47`처럼 Android의 key code로 적습니다. 빈 글은 키 없음입니다. 한 번의 `commit`으로 모두 쓰고, 그다음에 저장했다고 합니다. 쓰지 못하면 그렇게 말하고 키는 전과 같습니다.
  - 모르는 이름은 읽지 않고 그대로 둡니다. 다른 판의 앱이 쓴 것일 수 있습니다. 읽을 수 없거나 거절하는 키는 그 키만 빼고, 남는 것이 없으면 그 동작은 처음 값입니다.
  - 다른 동작의 처음 값이 사용자의 키와 겹치면 사용자가 이깁니다. 사용자가 그 키를 놓으면 돌아옵니다.
  - 사용자가 한 번 바꾼 동작은 마지막에 준 키에서 그 뒤에 다른 동작에 준 키를 뺀 것만 가집니다. 뺀 키는 다른 동작이 잠시 썼다 놓아도 돌아오지 않습니다. "처음 값으로"만 처음 키를 돌려줍니다. 버린 안: 지금 키가 처음 값과 같아지면 바꾼 것을 지우기(내준 뒤에 남은 키가 처음 값과 같으면, 나중에 뺀 키가 돌아옴).
  - 어느 스레드에서 바꾸어도 한 번에 하나씩 저장하고 반영합니다. 디스크와 메모리가 갈리지 않습니다.
- **백업**은 `Shortcuts.kept()`로 읽고 `putBack()`으로 되돌립니다(#312). 되돌릴 때도 같은 검사를 지납니다.
- **`AppDialog`는 포커스를 지키고 테두리를 그립니다.** 포커스가 없는 창에는 키가 닿지 않기 때문입니다. Esc는 전처럼 한 번에 닫습니다.

**한계**
- 휴대폰이 먼저 쓰는 키는 앱이 알 수 없습니다. 대화상자는 눌러도 바뀌지 않으면 그런 키일 수 있다고 늘 적어 둡니다. 저장된 그 동작의 키를 누르면 이미 그렇다고 말합니다. 실기기에서 어떤 키가 그런지는 [사내] #53에서 봅니다.
- 저장하는 중에 프로세스가 끝나면 전이나 후의 값이 남는 것은 Android의 SharedPreferences가 파일을 통째로 바꾸는 데 기댑니다. 시험은 한 번에 모두 쓰는 것까지만 봅니다.

## D62. 노트: 적던 글은 파일 초안에, 노트는 Item에 (#310, 2027-01-02)

**자료의 계획:**
1. 노트는 `note` Item입니다. 주인은 데이터베이스이고 쓰는 곳은 Mutation 적용기 하나입니다. 초안은 그 밖의 파일입니다.
2. 초안은 노트 하나에 파일 하나이고, 이름은 노트의 id입니다(`note-drafts/<id>.json`). 새 노트의 id는 편집을 열 때 정합니다.
3. 초안에는 적힌 제목과 본문, 그리고 그 글이 무엇에서 시작했는지(저장되어 있던 제목과 본문, 새 노트면 없음)가 있습니다. "새 노트로 저장"한 글이면 새 노트의 id(`as_new`)와 함께 가져갈 인용(`fields`)도 있습니다.
4. 초안의 주인은 `Notes` 하나입니다. 화면과 모델은 파일을 모릅니다.
5. 초안은 저장된 것과 다른 글이 있는 동안에만 있습니다. 첫 글자 뒤 0.3초 안에 생기고, 적는 동안 0.3초마다 통째로 바뀝니다.
6. 저장은 초안을 쓰고, 한 transaction에서 Item을 쓰고, 초안을 지우는 차례입니다.
7. 그 사이에 죽으면 초안의 글이 Item의 글과 같습니다. 다음에 볼 때 같은 것을 알고 초안만 지웁니다. 새 노트도 id가 같아 둘이 되지 않습니다.
8. 저장된 글이 초안이 시작한 글도, 초안의 글도 아니면 다른 곳에서 바뀐 것입니다. 적은 것이 있으면 덮지 않고 묻고, 없으면 바뀐 글을 보입니다.
9. 노트가 영구 삭제되면(tombstone) 초안도 지웁니다. tombstone 없이 노트가 없으면(데이터베이스를 잃음) 초안을 새 노트로 저장합니다.
10. 앱이 시작할 때 남은 초안을 모두 저장해 봅니다. 저장하지 못한 것은 목록에 남아 사용자를 기다립니다.
11. 읽지 못하는 초안은 지우지 않고 다른 이름(`<id>.aside-<n>`)으로 비켜 둡니다. 다시 읽을 수 있게 되면 앱이 시작할 때 돌아오고, 노트가 영구 삭제되면 함께 지웁니다.

**결정**
- **적는 글은 화면이 아니라 모델에 있습니다.** Compose의 `TextFieldState`를 `OpenNote`가 가집니다. 커서, 고른 글, 조합 중인 글자, 실행 취소가 모두 그 안에 있어 저장, 접기, 다른 화면이 건드리지 않습니다. 열린 동안 앱은 칸에 글을 넣지 않습니다. 버린 안: 문자열을 주고받는 칸(실행 취소가 글 전체를 쌓아 긴 글에서 곧 잊고, 화면과 함께 없어짐), 플랫폼 `EditText`(긴 글의 한 글자는 더 빠르지만 접을 때 실행 취소를 잃고 포커스와 키가 따로 돎).
- **초안은 글자마다가 아니라 0.3초마다 씁니다.** 글자를 멈출 때까지 기다리지 않으므로 쉬지 않고 적어도 0.3초마다 남습니다. 파일은 따로 쓰고 디스크까지 내린 뒤 이름을 바꿉니다. 더 자주 쓰면 긴 글 전체를 글자마다 디스크에 쓰게 됩니다. 앱이 가려질 때(`onPause`)는 기다리지 않고 씁니다.
- **노트로 저장하는 때:** 사용자가 저장할 때, 닫을 때, 다른 노트나 목적지나 검색으로 갈 때, 앱을 떠날 때(`onStop`), 앱이 시작할 때와 하루 한 번의 정리. 접을 때는 저장하지 않습니다. 저장된 것과 같으면 Mutation을 만들지 않습니다.
- **바꾸는 것은 제목과 본문의 두 키뿐입니다.** 바뀐 키만 지금 값에 견주어(D18) 씁니다. `fields.refs`, 태그, 관계는 읽지도 쓰지도 않습니다.
- **칸의 글과 그 글이 시작한 글은 함께 바뀌거나 둘 다 그대로입니다.** 시작한 글만 새것으로 바꾸면, 아무것도 적지 않은 칸의 옛 글이 적은 글로 보여 다른 곳의 글을 덮습니다. 그래서 노트의 글이 달라졌으면 편집을 통째로 새 글의 것으로 바꾸고, 같은 편집이 남는 것은 노트의 글이 칸의 글과 같을 때뿐입니다.
- **제목의 규칙은 이 휴대폰의 것입니다.** 저장된 노트에는 늘 제목이 있고, 제목 칸을 비우면 본문의 첫 줄로 부릅니다. iPad(#178)는 지금 빈 제목을 거절합니다. 거기서 어떻게 할지는 #316이 정합니다. 저장된 노트에는 늘 제목이 있으므로 iPad에서도 고칠 수 있습니다. 까닭은 수업 중에 제목 없이 적은 노트도 저절로 저장되어야 하기 때문입니다(이슈의 결정 11). 버린 안: iPad처럼 거절하기(제목을 적을 때까지 노트가 초안에만 있어 백업에 들어가지 않음). 본문의 첫 줄과 같은 제목은 칸에서 비워 보이므로, 첫 줄을 고치면 제목도 따라갑니다. 둘 다 비었으면 새 노트는 만들지 않고, 있던 노트는 전의 제목을 지킵니다.
- **Markdown은 적은 그대로 보입니다.** 버린 안: 꾸며 보이는 화면과 적는 화면을 나누기(누르는 일이 하나 늘고 글자의 자리가 달라짐).
- **바뀐 노트는 사용자가 정합니다.** "새 노트로 저장"은 인용(`fields`)을 함께 옮기고, 적던 칸은 그대로 새 노트의 것이 됩니다. "여기 적은 글로 바꾸기"는 물을 때 있던 글만 덮고, 그 사이에 또 바뀌었으면 다시 묻습니다. 두 글이 같아지면 물음도 없어집니다.
- **"새 노트로 저장"은 몇 번을 누르고 어디서 죽어도 노트 하나입니다.** 새 id를 먼저 정해 옛 초안에 적고, 새 노트의 초안을 쓰고, 옛 초안을 지운 다음에 Item을 씁니다. 그 사이에 죽으면 다음에 초안을 읽는 쪽이 같은 id로 이어 합니다.
- **저장하지 못한 까닭마다 말이 다릅니다.** 초안도 쓰지 못함, 초안은 썼지만 노트로 저장하지 못함, 한도를 넘음의 셋이고, 다른 곳에서 바뀌었다는 물음은 그 아래에 남습니다.
- **저장되는 글은 D11의 꼴입니다.** NFC이고 줄바꿈은 LF입니다. NFD나 CRLF로 붙여 넣은 글은 칸에서는 그대로이고 저장된 글과 같은 글로 보므로 다시 쓰지 않습니다. NUL은 그대로 저장합니다. 짝이 없는 surrogate는 글자가 아니어서 U+FFFD로 바꿉니다.
- **노트의 편집은 한 부품입니다(`NoteEditor`).** "노트"와 검색이 같은 것을 같은 모델로 보입니다. 열린 노트는 앱에 하나이므로 그 편집이 둘이 되지 않습니다. 검색은 나갈 때, 그 사이에 노트를 몇 개 보았든 처음에 "노트"에 열려 있던 것을 되돌립니다. 날짜가 있는 노트는 "할 일"에도 있고 거기서 "고치기"로도 바뀝니다. 그때 열린 편집에는 다른 곳에서 바뀐 것입니다.
- **새 노트는 키보드가 없어도 본문에 포커스를 줍니다.** 이슈의 결정 5는 하드웨어 키보드가 있을 때만 포커스를 주지만, "새 노트"는 적겠다는 말이므로 소프트 키보드가 바로 오는 것이 맞습니다. 읽으려고 연 노트는 결정 5를 따릅니다.
- **Ctrl+7은 "노트"입니다.** Rail의 차례에서 일곱째라 앞의 여섯 숫자가 그대로입니다.
- **Inbox는 노트만 더 줍니다.** 공지, 동아리, 일정은 날짜 없이 만들면 보이는 목록이 없습니다. 종류의 이름은 "메모"에서 "노트"로 바뀝니다. 만든 것이 가는 곳과 이름이 같아야 하기 때문입니다.
- **초안은 `note-drafts` 폴더 하나에만 있습니다.** 백업에서 되살리는 일(#312)은 이 폴더를 지우지 않고 비켜 둡니다. 영구 삭제의 흔적은 `Trace.NOTE_DRAFTS`입니다.

**한계**
- 프로세스가 갑자기 죽으면 마지막 0.3초와 그 쓰기 동안의 글자는 없어집니다.
- 실행 취소는 프로세스와 함께 끝납니다.
- 백업에는 저장된 노트만 있습니다. 적던 초안은 없습니다.
- 5만 자 노트에 한글 한 글자를 넣을 때 화면을 다시 만들고 자리를 잡는 데 중앙값 15ms(800줄), 9ms(한 문단)이고 빈 노트는 4ms입니다. 그리기를 소프트웨어로 한 번 더하면 53ms와 48ms입니다. 개발용 컴퓨터(WSL2, 코어 20, 다른 일이 도는 중)의 Robolectric으로 잰 값이고 휴대폰의 값이 아닙니다. 실기기의 체감과 삼성 키보드의 한글 조합은 [사내] #53에서 봅니다.
- 글 칸에서 Ctrl+Home과 Ctrl+End는 듣지 않습니다. Compose의 글 칸이 모르는 키입니다.

## 미결 결정

모든 수치 기준은 제안값이며, 측정은 합성·공개 데이터로 로컬에서 합니다.

| # | 질문 | 판단 기준 |
|---|---|---|
| O1 | 로컬 STT(faster-whisper, whisper.cpp 등)를 MVP에 넣을지 | 대상 노트북에서 60분 한국어 강의 음원 처리 시간 ≤ 녹음 길이, cloud STT 대비 CER 차이 ≤ 5%p면 `local_only` 기본 provider로 탑재 |
| O2 | 한국어 전문 검색 분석기 | **D27로 닫힘**(#11): 한글·CJK 겹침 2-gram 선토큰화 `hangul-bigram@1` + `unicode61`, 1글자 질의는 원문 LIKE |
| O3 | Android 녹음 구현 수단(D15 a/b/c)과 세그먼트 길이 | 강제 종료·전원 차단 후 복구율, 세그먼트 경계 공백 ≤ 100 ms, 60분 배터리·CPU, 접힘·화면 꺼짐·Samsung 절전에서 FGS 생존 |
| O4 | HWP 5 변환 도구, Office → PDF 렌디션 도구 | **D31·D32로 닫힘.** 렌디션은 D31(#59): LibreOffice headless, HWP·HWPX는 그 확장 H2Orestart. HWP·HWPX 텍스트 추출은 D32(#7): 표준 라이브러리와 olefile(`cfb` 관문)로 직접 읽음. 실제 자료의 표·수식 보존률과 Windows 설치 확인은 [사내] #60 |
| O5 | `cloud_redacted` 도입 | 한국어 PII(학번, 전화, 이름) 탐지 재현율 ≥ 0.98일 때만 값 추가. 닫힌 enum이므로 첫 배포 뒤에는 계약 버전을 올려야 함(D20) |
| O6 | Hub가 켜진 뒤 업로드가 시작되기까지의 지연, 푸시 깨우기 필요성 | Doze 포함 지연 중앙값이 15분을 넘으면 FCM/APNs 깨우기 검토(외부 의존·비용 평가 포함) |
| O7 | iPad 배포·서명 | 무료 Apple 계정의 프로비저닝 유효기간, App Group·Background Modes·Share Extension 사용 가능 여부. #16 착수 전에 배포 방식 확정 *(D37로 대체됨: #16은 서명 없이 시뮬레이터로 마쳤고(ad-hoc 서명만), 배포·서명 확정은 [사내] #115, App Group이 필요한 Share Extension은 그 뒤의 #167)* |
| O8 | `tailscale serve` 대용량 전송, chunk 크기, Hub 상주 방식 | LTE·DERP relay 경유 4/8/16 MiB chunk 업로드의 실패율 < 1%와 재개 정상 여부, 절전 복귀 후 serve·인증서 유지. 실패 시 D5 대체안(C) 사용 |
