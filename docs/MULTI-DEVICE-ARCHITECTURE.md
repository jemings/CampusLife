# CampusLife Multi-device Architecture

구조 결정의 근거는 [DECISIONS.md](DECISIONS.md)에 있습니다.

> **지금은 기기가 하나입니다(D50, D51).** 데이터의 주인은 Fold8이고, Android 앱은 다른 기기와 연결하지 않습니다. 네트워크는 백업할 GitHub에 연결할 때만 씁니다(D56). 이 문서의 네트워크, 업로드, pairing, 재동기화는 **주인이 아닌 기기**가 지킬 것이고, PC와 iPad를 더하는 #316이 주인 쪽을 다시 정합니다. 그때까지 아래의 "Hub"는 Windows Hub 프로그램이며, 규칙의 정답지로 얼려 두었습니다. 지금의 Android는 §5를 봅니다.

## 1. 목표

| Device | Primary role | Native client |
|---|---|---|
| Galaxy Z Fold8 | 강의 녹음/촬영, 이동 중 수집, quick capture | Android / Kotlin / Jetpack Compose |
| iPad Pro 13 | PDF 학습, Apple Pencil 필기(#17), AI 노트 검토, 자료 비교 | iPadOS / SwiftUI / PDFKit, PencilKit(#17) |
| Windows 11 laptop | 유일한 원천 데이터 Hub: Blob 저장, AI 처리, 검색, 로컬 웹 UI | Python / FastAPI / SQLite |

- Windows Hub가 모든 공유 상태의 유일한 직렬화 지점입니다. 필수 상시 클라우드는 두지 않습니다.
- Fold8과 iPad는 각자 durable local cache와 Outbox를 유지합니다.
- 노트북이 꺼져 있으면 모바일 장치끼리 직접 동기화하지 않고, 각자 변경을 보존했다가 Hub와 동기화합니다.

## 2. 네트워크와 서비스 노출 (D5)

    Fold8 / iPad
        │  HTTPS  https://<machine>.<tailnet>.ts.net
        ▼
    tailscale serve (공인 *.ts.net 인증서로 TLS 종단)
        │  HTTP  127.0.0.1:P1   sync API — 장치 토큰 필수
        ▼
    CampusLife Hub
        └─ 127.0.0.1:P2  admin API + 로컬 웹 UI — serve에 연결하지 않음, 로컬 admin 토큰

- Hub는 `127.0.0.1`에만 바인딩합니다. Windows 방화벽에 inbound 규칙을 열지 않고, 공유기 포트 포워딩도 하지 않습니다. Funnel은 쓰지 않습니다.
- serve를 거친 요청은 출발지가 127.0.0.1로 보이므로 출처로 권한을 판단하지 않습니다. `Tailscale-User-Login` 신원 헤더는 감사 기록에만 남깁니다(tag가 붙은 장치에서 온 요청에는 채워지지 않음).
- Tailscale HTTPS 인증서를 켜면 장치 FQDN이 공개 Certificate Transparency 로그에 남습니다. 노트북 장치 이름에 실명이나 학교명을 쓰지 않습니다.
- Tailscale ACL/grants는 "내 기기 → Hub:443"만 허용합니다.
- SFTP·FolderSync·OpenSSH는 쓰지 않습니다.
- 알려진 한계:
  - 모바일 OS는 VPN을 동시에 하나만 쓰는 것으로 알려져 있습니다(확인 필요). 학교 VPN 사용 중에는 Hub에 닿지 못할 수 있으므로 앱이 사유를 표시합니다.
  - 노트북이 sleep 상태면 응답하지 않습니다.
  - serve의 대용량 전송 동작은 DECISIONS O8에서 측정합니다.

## 3. Sync API

| API | 목적 |
|---|---|
| `POST /v1/pair` | 일회용 secret으로 장치 등록, 토큰 1회 발급 |
| `POST /v1/blobs/uploads`, `PUT …/chunks/{i}`, `POST …/finalize` | sha256 키의 재개 가능한 Blob 업로드 |
| `GET /v1/blobs/{sha}` | Range 다운로드, ETag = sha256 |
| `POST /v1/mutations` | `capture.commit`, Item patch, `suggestion.accept`, `conflict.resolve`, `layer.adopt` 등 모든 쓰기 (배치, 순서 보존) |
| `GET /v1/changes?since=` | 바뀐 행의 현재 상태, `hub_id`, `epoch` |
| `GET /v1/hub` | `hub_id`, `epoch`, `contract_version`, `min_contract_version`(E18) |
| `POST /v1/devices/me/status` | 진단용 heartbeat(대기 건수, 저장 공간, 마지막 오류) |
| admin 포트 | pairing secret 발급, 장치 목록, revoke, 로컬 웹 UI |

경로와 payload는 `packages/api-contracts`의 JSON Schema/OpenAPI가 기준이며, golden fixture로 세 언어 구현을 검증합니다(D17).

Hub의 sync 리스너(`127.0.0.1:8730`, D22)는 모든 응답에 `CampusLife-Hub-Id`·`CampusLife-Epoch`를 붙이고, 요청을 `CampusLife-Contract` → 장치 토큰 → 계약 버전 → 기준 epoch(`GET /v1/changes`·`POST /v1/mutations`만, §3.2) → 본문 순서로 판정합니다. 이 헤더가 없는 응답(Hub가 꺼졌을 때 serve가 내는 502 등)은 Hub에 닿지 못한 것으로 보고 backoff합니다. pairing·토큰 재발급·heartbeat 경로는 #19가 같은 리스너에 붙입니다.

### 3.1 수집 업로드 (D7)

1. 클라이언트는 Capture가 `sealed`가 되기 전에도 닫힌 파일(녹음 세그먼트, 사진)의 Blob부터 올릴 수 있습니다.
2. `POST /v1/blobs/uploads {sha256, size}`를 보냅니다(`blob/upload_request`). Hub에 이미 있으면 `200 {sha256, size}`가 오고 업로드할 필요가 없습니다. 없으면 `201 {sha256, size, chunk_size, received:[i…]}`로 세션을 열거나 이어 갑니다(`blob/upload_session`).
   - 세션 키는 (Device, sha256)이고, chunk 크기는 Hub가 정하며 세션 동안 바뀌지 않습니다. chunk 번호는 0부터이고 `received`는 이미 받은 번호입니다(D20).
   - 열린 세션에 다른 size를 보내면 400 `invalid_request`입니다. Hub의 남은 공간이 size의 두 배보다 작으면 400 `hub_storage_full`이고, 클라이언트는 나중에 다시 엽니다.
   - 이미 저장된 Blob과 다른 size를 보내도 400 `invalid_request`입니다.
3. chunk는 순서와 무관하게 `PUT /v1/blobs/uploads/{sha}/chunks/{i}`하며, 같은 바이트를 다시 보내도 no-op입니다. 그래서 iOS 백그라운드 task가 뒤섞인 순서로 끝나도 안전합니다. 이미 받은 번호에 다른 바이트가 오면 409 `chunk_mismatch`입니다.
4. `POST /v1/blobs/uploads/{sha}/finalize`에서 Hub는 전체 sha256·size를 검증하고 같은 볼륨에서 원자 이동한 뒤 Blob을 등록합니다(200 `{sha256, size}`). 빠진 chunk가 있으면 409 `incomplete`(`missing_chunks`), 해시가 맞지 않으면 chunk를 폐기하고 409 `hash_mismatch`입니다. 이미 저장된 Blob의 finalize는 세션이 없어도 200이라 다시 보내도 됩니다. 올리는 동안 사용자가 그 Blob을 purge하면 세션이 끝나 chunk와 finalize가 404 `not_found`이고, 다시 올리려면 세션을 새로 엽니다.
5. 모든 Blob이 올라가면 `capture.commit` Mutation을 보냅니다. 참조한 Blob 중 하나라도 없으면 `retry{missing_blobs}`가 오고, 모두 있으면 한 트랜잭션으로 Capture·Attachment·초기 ProcessingJob을 등록하고 `applied`(= ACK)를 돌려줍니다.
6. 같은 `mutation_id`의 재전송은 `duplicate`(+`original`)입니다. 다른 `mutation_id`로 같은 capture_id + 같은 내용이 오면 `applied`(no-op), 다른 내용이면 HTTP 200 배치 응답 안의 `rejected{reason: id_reuse}`입니다(E7, E12).
7. 로컬 원본은 ACK + Hub `backed_up_at` + 보존 기간이 지나야 정리합니다(D14). Hub가 즉시 purge한 파일의 원본은 이 조건 없이 다음 동기화 뒤에 지웁니다(D25).

Hub에는 반쯤 도착한 Capture가 없습니다.

### 3.2 변경 피드 (D3, D24)

- 동기화 대상 테이블의 쓰기는 같은 트랜잭션에서 전역 `change_seq`를 올리고 그 값을 행의 `rev`에 넣습니다.
- `GET /v1/changes?since=N`은 `rev > N`인 행의 현재 상태를 돌려줍니다. 클라이언트는 행을 덮어쓰고 cursor를 저장합니다. full reconcile은 `since=0`입니다.
- tombstone은 무기한 보존하므로 cursor가 만료되는 일이 없습니다.
- `hub_id`가 pairing 때와 다르면 클라이언트는 동기화를 중단합니다. 다른 Hub와 동기화하려면 사용자가 확인한 뒤 그 Hub에 새로 pairing하고, 기준 epoch도 그 Hub의 `GET /v1/hub`로 새로 정합니다.
- 피드에 넣지 않는 것: ProcessingJob 상세, FTS. ContentBlock은 extraction Artifact의 본문이라 따로 오지 않고(D26), 노트 본문과 함께 Artifact Blob으로 필요할 때 받습니다.

**기준 epoch** (D24 결정 4·5, #3·#16이 구현):
- 클라이언트의 캐시·cursor·보관한 Mutation(§3.3)은 Hub의 한 epoch에 속합니다. 클라이언트는 그 값을 기준 epoch으로 저장하고, `GET /v1/changes`와 `POST /v1/mutations`에 요청 헤더 `CampusLife-Epoch`로 꼭 싣습니다. 다른 operation은 이 헤더를 읽지 않습니다.
- 기준 epoch은 처음 `GET /v1/hub`에서 정하고, 그 뒤에는 409 `epoch_changed`를 처리할 때만 바꿉니다. pairing·재pairing·토큰 재발급·401은 기준 epoch을 바꾸지 않습니다. 그래서 백업 뒤 pairing해 복원된 Hub에 다시 pairing한 장치도 옛 기준 epoch을 싣고 409를 받습니다.
- 응답의 `CampusLife-Epoch` 헤더와 피드 본문의 `epoch`은 진단용이고 클라이언트가 비교하지 않습니다. 재동기화는 409 `epoch_changed` 하나로만 시작합니다.
- Hub는 헤더가 없거나 두 번 오거나 형식이 틀리면 400 `invalid_request`로 답합니다. Hub의 epoch과 다르면(복원·이전 뒤) 본문을 읽기 전에 409 `epoch_changed`로 답하고 아무것도 적용하지 않습니다. 409 본문의 `details.epoch`가 Hub의 epoch입니다.
- 409를 받으면 클라이언트는 로컬 트랜잭션 하나로 다음을 합니다. 몇 번 되풀이해도 같은 끝 상태입니다.
  1. 캐시를 비웁니다.
  2. cursor를 0으로 둡니다.
  3. 기준 epoch을 `details.epoch`로 바꿉니다.
  4. 보관한 Mutation(§3.3)을 미전송 Mutation 앞에, 처음 보낸 순서대로 되돌립니다.
  5. 미전송 `capture.commit`의 연속 `retry` 수(§3.3)를 0으로 둡니다. 그 수는 복원 전의 Hub가 낸 답입니다.
- rejected 목록(§3.3)은 409 때 자동으로 다시 보내지 않습니다. 사용자가 보는 목록이고, 다시 보낼지는 사용자가 정합니다. Hub가 한 번 거부한 편집을 사용자 모르게 복원된 Hub에 적용하지 않기 위해서입니다. 예외는 거부한 까닭이 사라진 것뿐입니다. 대상이 없어 거부된 Relation과 `capture.commit`은 대상이 피드에 돌아오면 다시 보냅니다(§3.3 "대상이 없어 거부된 것").
- 그 뒤 `since=0`부터 받고 Outbox를 다시 보냅니다. 복원된 Hub에 이미 있던 Mutation은 `duplicate`이고, 백업 뒤라서 잃은 것만 다시 판정됩니다. 경계는 복원된 Hub의 `applied_mutations`가 정합니다.
- Hub에 없는 Capture도 이 경로로 돌아옵니다. 다시 보낸 `capture.commit`이 `retry{missing_blobs}`를 받으면 원본을 올리고, 다시 보내면 `applied`가 됩니다. D3의 "Hub에 없는 Capture를 다시 올림"을 이 경로가 대신합니다. 원본 일부를 기기에서 이미 지운 Capture는 남은 원본만으로 돌아옵니다(§3.3). 원본을 모두 지운 Capture와, 지운 원본은 돌아오지 않습니다.

### 3.3 Mutation과 충돌 (D18, D24)

- 형식: `op`로 구분하는 union입니다(E11). patch는 `{mutation_id, op: "patch", entity, id, set:{key:{from, to}}}`이고, `x-text` 열(긴 텍스트, 지금은 Item `body`)은 `from` 대신 `from_hash`를 보냅니다.
- `POST /v1/mutations`의 배치는 1–200개이고 순서대로 적용합니다. 한 장치의 배치는 한 번에 하나씩 적용되므로, 응답을 못 받고 다시 보낸 배치는 앞 배치가 끝난 뒤 `duplicate`를 받습니다.
- Hub의 현재 값이 `from`과 같으면 적용합니다. 다르면 그 키만 충돌입니다.
  - 스칼라 필드: 충돌한 키만 빼고 나머지를 적용합니다. 날짜 묶음(`all_day`·`starts_at`·`ends_at`·`due_at`)은 한 단위로 적용하거나 함께 뺍니다(D21, `ends_at`은 #10).
  - 텍스트 본문: Hub 값을 유지합니다.
  - 진 키는 스칼라든 본문이든 그 Mutation의 ConflictRecord 하나(`id = mutation_id`)에 제출한 change 그대로 남습니다. 결과의 `conflict_record_ids`가 그 id를 가리키고, 기록은 `entity: conflict_record` 행으로 모든 장치에 동기화됩니다. 같은 Mutation을 다시 보내도 기록이 겹쳐 생기지 않습니다(D24).
  - Relation은 patch가 없어 충돌이 없습니다. Tag `name`·`color`와 Attachment `cloud_policy`는 patch 대상이라 스칼라 필드와 같습니다.
  - 지워진 엔터티에 온 patch: `rejected{deleted}`이고, 제출한 키는 같은 방식으로 기록에 남아 결과에 `conflict_record_ids`가 붙습니다. 다음 경우에는 기록하지 않고 `conflict_record_ids`도 없습니다.
    - 즉시 purge한 엔터티에 온 patch.
    - 기록이 대상 Item과 함께 휴지통 만료로 tombstone이 된 뒤 같은 Mutation을 다시 보낸 경우. 해소된 기록만 만료로 가므로 잃는 값은 없습니다.
- 열린 기록(`set`이 있음)은 어느 기기에서든 `conflict.resolve {conflict_record_id, entity, set?}`로 해소합니다. `set`은 patch와 같은 compare-and-set이고, 그사이 바뀐 키는 다시 새 기록이 됩니다. `set` 없는 해소는 Hub 값을 유지하고 기록만 닫습니다. 휴지통의 Item에 값을 채택하려면 `[restore, conflict.resolve]`를 한 배치로 보냅니다(Hub가 암묵적으로 복원하지 않음). 배치는 Mutation마다 따로 적용되어 원자적이지 않습니다. 그래서 restore를 보내기 전에 채택할 값이 Item으로 성립하는지 먼저 확인합니다. 그러지 않으면 해소가 거부되어도 restore만 남습니다.
- 결과 종류: `applied | duplicate | conflict | rejected | retry | not_attempted`(E12). 첫 `retry` 뒤는 `not_attempted`이고, 그 Mutation부터 다시 보냅니다. 예외로 `capture.commit`이 `retry`를 받으면, 앱은 그 원본을 올리기 전에 뒤의 Mutation을 먼저 보냅니다. `rejected`는 큐를 막지 않습니다(아래 "보낸 Mutation과 rejected 목록").
- 클라이언트는 로컬에 낙관적으로 먼저 반영하고, conflict 응답을 받으면 Hub 상태로 덮어씁니다. 클라이언트에는 병합 로직이 없습니다.
- 한 장치의 outbox는 만든 순서(`seq`)로 보내되 `held`인 행과, 앞선 필기나 필기 이월의 수락을 기다리는 행(iPad, HARNESS "필기 이월"의 보내는 순서)은 건너뜁니다. 그래서 "Course 생성 → capture.commit" 같은 의존 순서는 지켜지고, 업로드가 미뤄지는 동안에도 다른 편집은 나갑니다. `held`는 원본이 다 올라가기를 기다리는 `capture.commit`이나, 자기 Blob 또는 같은 쪽 앞 필기의 답을 기다리는 `layer.save`이고(iPad, #17), 뒤의 Mutation이 그것을 앞지릅니다. 그래서 원본을 올리는 중이거나 복원된 Hub에 다시 올리는 Capture에서는, 그 Capture나 Attachment를 가리키는 Relation이 commit보다 먼저 닿아 `link_target_missing`으로 거부될 수 있습니다. 그런 Relation은 Capture가 피드에 온 뒤 다시 보냅니다(아래 "대상이 없어 거부된 것").

**보낸 Mutation과 rejected 목록** (D24 결정 5·6, #3·#16이 구현):
- Hub가 답한 Mutation은 결과에 따라 두 곳 중 한 곳으로 갑니다. `duplicate`는 함께 온 `original`(처음 결과)로 가릅니다.
  - **보관:** `applied`, `conflict`, `conflict_record_ids`가 있는 `rejected`(지워진 엔터티에 온 patch), 그리고 전에 Hub가 받은 `capture.commit`의 `rejected{id_reuse}`(아래 "일부만 남은 Capture"). Hub가 그 내용을 썼거나 기록에 남겼으므로, 복원된 Hub가 그것을 잃었을 때 다시 보내려고 보관합니다(§3.2). 기록이 있는 `rejected`를 rejected 목록으로 옮기면, 백업 뒤에 생긴 그 기록은 복원 뒤 되살릴 길이 없습니다.
  - **rejected 목록:** 그 밖의 `rejected`. 사용자가 볼 "확인 필요" 목록으로 옮기고 다음 Mutation으로 갑니다. 고친 내용은 새 mutation_id로 보냅니다.
    - **대상이 없어 거부된 것** (#253): Relation create와 `capture.commit`이 `link_target_missing`으로 거부되면(그 거부가 `original`인 `duplicate`도 같습니다) 대상이 아직 오지 않은 것일 수 있습니다. 복원된 Hub에는 대상이 그것을 만든 기기와 함께, 또는 이 기기가 원본을 다 올린 뒤에 돌아옵니다. 그래서 앱은 대상이 돌아오면 사용자를 거치지 않고 다시 보냅니다. 판정은 이번에도 Hub가 합니다.
      - 때: 피드의 마지막 페이지를 적용하는 트랜잭션입니다. 가리키는 대상(Relation의 양 끝, Capture `links`의 `to` 전부)이 모두 캐시에 있는 행만 `pending`으로 되돌립니다. 휴지통의 대상은 있는 것입니다(Hub도 받습니다). purge한 대상은 캐시에 없습니다. 대상이 오지 않는 동안에는 아무것도 보내지 않습니다.
      - 새 mutation_id로 보냅니다. Hub가 앞의 거부를 기억하기 때문입니다. 자리는 Outbox의 원래 자리입니다. Capture와 그것을 가리키는 Relation이 함께 거부됐으면 Capture가 먼저 가고, Relation은 그 Capture가 피드에 온 다음 pass에 갑니다.
      - 보관 시작점(아래)을 비웁니다. 거부도 시작점을 남기므로, 그대로 두면 Hub가 받은 적 없는 commit을 "일부만 남은 Capture"의 규칙이 받은 것으로 읽습니다. 거부 전에 Hub가 받은 commit이면 시작점을 둡니다. 앱은 그런 commit의 거부를 적을 때 결과에 자기 표시(`taken_before`)를 더해 두고 그것으로 압니다.
      - 그 뒤에 사용자가 지운 것(그 행의 마지막 Mutation이 `delete`)은 다시 보내지 않습니다. 다른 op(`recall`, `suggestion.accept`, `layer.*`, patch)도 다시 보내지 않습니다. iPad에서 버린 Capture를 가리키는 Relation은 다시 보낸다고 말하지 않지만, 더 새 백업으로 복원한 Hub처럼 그 Capture가 피드에 있으면 다른 Relation과 똑같이 다시 보냅니다.
    - **지운 행의 거절된 create** (#236, #17 PR5): 그 id의 마지막 Mutation이 `delete`이면 목록에서 지웁니다. `delete`는 보관 기간이 끝나면 잊지만 거절된 create는 남으므로, 그대로 두면 사용자가 지운 것이 그 뒤에 다시 나갑니다. 지운 뒤 되돌린(`restore`) 것은 그 create가 쓴 내용의 유일한 사본이라 남깁니다. 답을 적을 때는 그 `delete`가 답을 받았는지와 상관없고, 피드의 마지막 페이지와 다른 Hub로 옮길 때는 답을 받은 것만입니다. 답을 받지 않은 `delete`는 아직 보내야 하기 때문입니다.
    - **버리기** (iPad, #16·D37. Android는 거절된 복습 기록만): iPad의 "확인 필요" 화면은 행마다 거부 이유와 보낸 내용을 보이고, 대상에 열린 충돌이나 노트가 있으면 그리로 가는 길과 "버리기"(Outbox 행 삭제)를 둡니다. 같은 내용을 사용자가 다시 보내는 동작은 거절된 필기의 "다시 저장"(새 레이어의 새 Mutation, #17)뿐입니다. Android는 거절된 `recall`을 "카드 복습"의 목록 위에서 이유별로 보이고 "닫기"로 지웁니다. iPad는 거절된 `recall`도 "확인 필요"에서 카드의 앞면과 이유로 보이고, "카드 복습"에는 그 수와 가는 길만 둡니다(#210). 두 앱 모두 같은 복습에서 그 카드에 다시 답하면 새 답이 거절된 행을 대신합니다(D41). 그 밖의 거절된 Mutation을 버리는 화면은 Android에 없습니다.
    - 거부된 `conflict.resolve`를 버리면 함께 넣은 `restore` 행도 같은 트랜잭션에서 지웁니다. 남겨 두면 같은 대상의 다음 해소가 그 restore를 자기 것으로 잘못 읽습니다.
    - 거부된 `capture.commit`은 이 화면이 아니라 "수집" 목록의 그 Capture 행에서 버립니다. 하나뿐인 원본일 수 있어 먼저 묻고(D37), 물은 때와 달라졌으면 아무것도 지우지 않습니다. 같으면 한 트랜잭션에서 Outbox 행, `local_capture`, 다른 Capture가 쓰지 않는 `blob_transfer`를 지우고, 원본 사본은 그 뒤에 지웁니다. 그 Capture를 가리키는 보내지 못한 Relation create는 지우지 않고 rejected 목록에 두며, 더는 대상을 기다리지 않습니다.
- 보관 기간은 Hub가 그 Mutation에 대해 정한 답(`applied`·`conflict`·`rejected`)을 받은 시각부터 60일(계약 상수 `SENT_RETENTION_DAYS`)입니다. `duplicate`는 앞선 답이 없을 때만 시작점이 됩니다. `retry`·`not_attempted`와 Hub에 닿지 못한 시도는 시작점이 아닙니다. 시작점은 두 경계 안에 있어야 합니다(D24, #3 PR #114 리뷰).
  - 위 경계 — 시작점 ≤ 적용 + 30일: Hub는 Mutation 결과를 적용한 때부터 90일 기억합니다. 시작점 + 60일 ≤ 적용 + 90일이어야 장치가 보관 중인 Mutation은 Hub도 처음 결과를 기억합니다. 답이 적용보다 30일 넘게 늦는 것은 그 30일 동안 모든 응답을 잃은 경우뿐이고, 이것은 받아들입니다.
  - 아래 경계 — 시작점 ≥ 적용: 60일보다 젊은 백업으로 복원해도 잃지 않으려면 장치가 적용 뒤 60일 동안 갖고 있어야 합니다(60일보다 오래된 세대로 복원할 때만 `beyond_resend` 경고가 나옵니다). 답은 적용 뒤에 오므로 이 경계를 지킵니다. 보낼 때 찍으면 Hub가 잠든 동안 닿지 못한 시도도 시작점이 되어, Hub가 d일 늦게 적용한 Mutation을 적용 뒤 60−d일만 갖습니다.
  - Hub가 새로 정한 답은 시작점을 그 시각으로 다시 둡니다. 복원된 Hub가 잃은 Mutation을 409 뒤 다시 받아 새로 적용하면 적용 시각이 그때이므로, 옛 시작점에서 세면 그 뒤의 젊은 백업으로 다시 복원했을 때 경고 없이 잃습니다.
  - `duplicate`는 Hub가 예전 결정을 기억한다는 뜻이라 시작점을 옮기지 않습니다. 응답을 잃은 뒤 다시 보내 받은 `duplicate`가 첫 답이면 그때가 시작점입니다. `duplicate`를 받을 때마다 새로 세면 장치는 보관하는데 Hub는 결과를 잊은 Mutation이 생기고, 그 뒤 또 복원하면 다시 보낸 delete가 사용자가 그사이 휴지통에서 되돌린 Item을 다시 지울 수 있습니다.
  - 다른 Hub로 다시 pairing하면(사용자가 확인한 뒤, §3.2) 남은 Mutation의 시작점과 연속 `retry` 수를 지웁니다. 옛 Hub의 답은 새 Hub에 대해 뜻이 없습니다. 아직 보낼 `capture.commit`의 시작점만 남깁니다. 전에 Hub가 받았다는 증거이기 때문입니다(아래).
  - `capture.commit`은 나이와 상관없이 그 원본을 보관하는 동안 보관합니다. commit은 이전 create와 비교하므로 늦게 다시 보내도 안전합니다. 원본을 정리하면(D14) 보관에서도 빠집니다.
- `capture.commit`이 `retry{missing_blobs}`를 받으면 원본을 올리고 같은 mutation_id로 다시 보냅니다. 다음 경우에는 그 commit을 rejected 목록으로 옮기고 다음으로 갑니다.
  - 올릴 원본이 기기에 없습니다. 아래의 "일부만 남은 Capture"는 예외입니다.
  - 업로드가 받아들여졌는데도 같은 commit이 연속으로 `retry`를 받습니다(참조 구현 `services/agent/tests/sim_device.py`는 3번). 연결 실패 같은 전송 실패는 이 수에 넣지 않고 backoff로 다룹니다. 409 `epoch_changed`를 처리하거나 commit이 새 mutation_id를 받으면 0부터 다시 셉니다.
- **일부만 남은 Capture (#218, D25):** Hub가 전에 받은 `capture.commit`이 `retry{missing_blobs}`를 받았는데, 그 원본 가운데 일부가 기기에 없고 일부는 남아 있으면 남은 원본으로 보냅니다. 없는 것은 정리(D14, "공간 확보")나 Hub의 purge를 따라 지운 사본입니다.
  - 없는 원본의 Attachment를 뺀 새 `capture.commit`(새 mutation_id)이 옛 commit의 Outbox 행을 그 자리에서 대신하고, 기기의 Capture도 그 Attachment를 잊습니다. 모두 한 트랜잭션이므로 도중에 죽거나 답을 잃어도 commit은 하나입니다. 녹음의 timeline은 그대로 둡니다. 그래서 Hub에는 그 구간을 purge한 녹음과 같은 모습으로 돌아옵니다.
  - 전에 Hub가 받았는지는 아직 보낼 commit에 보관 시작점(위)이 있는지로 압니다. 시작점은 Hub가 답을 정했을 때만 생깁니다. 받은 적 없는 commit의 원본이 없어진 것은 사고이므로 그대로 rejected 목록으로 갑니다. 남은 원본이 하나도 없을 때도 같습니다. 거부도 시작점을 남기지만, 다시 보낼 때 비우므로 증거가 되지 않습니다(위 "대상이 없어 거부된 것"). 받은 commit이라도 연속 `retry`나 없는 대상 때문에 rejected 목록에 간 뒤 다른 Hub로 옮기면 시작점이 지워져, 원본 일부가 없을 때 받은 적 없는 commit처럼 다룹니다.
  - 뺀 Attachment를 가리키는 Mutation은 Hub가 모르는 대상이라 평소처럼 거부됩니다(Relation은 `link_target_missing`으로 rejected 목록, patch는 ConflictRecord). 뺀 Attachment는 돌아오지 않으므로 그 Relation은 목록에 남습니다. 남은 Attachment를 가리키는 Relation도 commit보다 먼저 나가면 거부되지만, 그 Attachment가 피드에 오면 다시 보냅니다(위 "대상이 없어 거부된 것").
  - 이렇게 보낸 뒤 Capture를 온전히 담은 다른 세대로 또 복원하면 Hub가 `rejected{id_reuse}`로 답합니다. 전에 Hub가 받은 `capture.commit`이면 이 답을 `applied`로 읽습니다. Capture의 id는 그 기기만 만들고 새 commit은 앞의 것보다 적게만 담으므로, Hub에는 같은 Capture가 같거나 더 온전하게 있기 때문입니다. 거기서 purge한 파일만 없을 수 있고, 기기는 평소처럼 그 purge를 따릅니다.
    - 이 답만으로는 사본을 저절로 지우지 않습니다. 자동 정리는 그 뒤에 받는 Hub의 행을 봅니다. 사용자가 누르는 "공간 확보"는 `applied`를 받은 뒤처럼 그 행이 오기 전에도 지울 수 있고, 그때는 "노트북에만 있음"이라고 먼저 말합니다. 기기에서 뺀 Attachment도 그 pull로 돌아와, 사본 없는 자료로 목록에 보입니다.
    - 받은 적 없는 commit의 `id_reuse`와 다른 이유의 거부는 그대로 rejected 목록으로 갑니다.
- `layer.save`도 `retry{missing_blobs}`를 받으면 `drawing_blob`·`strokes_blob`과 대상 PDF 가운데 달라는 것을 올리고 같은 mutation_id로 다시 보냅니다(D42). 앱은 이 셋을 그 Mutation의 보관이 끝날 때까지 지우지 않습니다. "공간 확보"와 "내려받은 자료 지우기"도 지우지 않습니다. 대상 PDF는 이 기기의 원본에 없으면 Hub에서 받아 둔 사본에서 올립니다. 달라는 것이 이미 없으면 그 save를 rejected 목록으로 옮기고 다음으로 갑니다. 일부만 남은 `capture.commit`과 달리 빼고 보내지 않습니다. 두 Blob이 곧 필기이기 때문입니다. 필기 레이어에서 앱이 지킬 것 전부는 `packages/api-contracts/HARNESS.md`의 "필기 레이어"에 있습니다.
- rejected 목록의 수는 heartbeat의 `rejected_mutation_count`로 알립니다(§8). 열린 ConflictRecord 수는 Hub가 직접 셉니다.

### 3.4 동기화 시점

WorkManager나 iOS는 "Hub가 켜졌다"는 것을 알 수 없습니다. 그래서 다음 시점에 시도하고, 실패하면 지수 backoff를 겁니다.
- 앱이 포그라운드로 올 때
- Capture를 봉인했을 때
- 네트워크가 바뀌거나 충전을 시작했을 때
- 사용자가 "지금 동기화"를 눌렀을 때
- outbox가 비어 있지 않을 때 주기 작업(최소 15분 간격)

iPad(#16)는 앱이 앞에 있는 동안 이 시점(네트워크·충전 변화는 빼고)과 15분마다 시도합니다. 백그라운드에서는 맡긴 chunk 전송이 끝나 시스템이 앱을 깨웠을 때 한 번만 시도합니다(§5, D37).

푸시로 Hub 기동을 알릴지는 DECISIONS O6에서 판단합니다.

## 4. 장치 등록과 수명 (D6)

1. Windows 로컬 웹 UI에서 "장치 추가"를 누르면 QR이 뜹니다. QR에는 pairing offer `{hub_url, hub_id, 128-bit secret}`(계약 `device/pairing_offer`, D23)이 담기고, 유효 5분·1회용입니다.
   - 수동 코드는 같은 secret을 소문자 hex 4자 묶음 여덟으로 `-`로 이어 보여 줍니다. 클라이언트는 입력에서 공백과 `-`를 빼고 소문자로 바꿔 보냅니다. 이때 `hub_url`은 직접 입력하고, `hub_id`는 pair 응답의 `CampusLife-Hub-Id`에서 얻습니다.
2. Fold8 또는 iPad가 QR을 스캔하고 `POST /v1/pair`를 보냅니다.
3. Hub가 `{device_id, token}`을 한 번만 돌려줍니다. Hub는 토큰의 SHA-256만 저장합니다.

- 실패 시도에는 rate limit을 겁니다(`POST /v1/pair`만, 10분에 10회, 넘으면 401 + `Retry-After`). 이미 쓴 secret이 다시 오면 거부하고, 그 secret으로 발급된 장치도 revoke합니다.
- 장치 상태는 `active | dormant | revoked`입니다. 기본 90일(`serve --dormant-after-days`) 동안 접속이 없거나 Hub를 백업에서 복원하면 `dormant`가 되어 재승인이 필요하며, 데이터·cursor·Outbox는 보존합니다.
- 재승인은 사람이 Hub에서 합니다(로컬 UI "Devices" 또는 `campuslife-hub approve <id>`). 같은 device_id와 토큰으로 cursor에서 이어 동기화합니다. 복원 뒤의 재승인이면 409 `epoch_changed`를 받아 `since=0`부터 다시 받습니다(§3.2). 회수하지 못한 분실 장치는 승인하지 않고 revoke합니다.
- 기기를 분실하면 그 장치만 revoke합니다(로컬 UI 또는 `campuslife-hub revoke <id>`). 다음 요청부터 `device_revoked`이고 열린 업로드 세션은 폐기됩니다. 다른 장치와 데이터는 영향받지 않습니다. revoke는 되돌릴 수 없고, 다시 쓰려면 새 장치로 pairing합니다(새 device_id).

**클라이언트 규칙** (#3·#16이 구현, D23):
- 토큰 보관: Android는 Android Keystore 키로 감싼 저장소, iPadOS는 Keychain(`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, 앱만 씀)입니다. Share Extension(#167)은 공유 인계 폴더에 사본만 쓰므로 토큰이 필요 없습니다(D37). 백업이나 다른 기기로 옮겨지지 않아야 합니다.
- pairing offer는 `device/pairing_offer` 스키마로 검사한 뒤 씁니다. 수동 코드는 입력에서 공백과 `-`를 빼고 소문자로 바꿔 32자 hex가 아니면 보내지 않습니다.
- **pair를 자동으로 재시도하지 않습니다.** 응답을 잃은 뒤 같은 secret을 다시 보내면 Hub는 재사용으로 판정해 거부하고 처음 등록된 장치까지 revoke합니다. 응답이 없으면 사용자에게 새 코드로 다시 추가하라고 안내합니다.
- 토큰 재발급(`POST /v1/devices/me/token`) 중에는 새 토큰이 처음 인증에 성공할 때까지 지금 토큰을 지우지 않습니다. 재발급을 다시 요청했다면 가장 최근에 받은 새 토큰만 씁니다. 앞의 새 토큰은 그때 무효가 됐습니다.
- 토큰에 만료가 없으므로 iOS 백그라운드 URLSession task에 헤더를 고정해 둬도 됩니다. 다만 토큰을 바꾼 뒤에는 옛 토큰을 실은 task를 취소하고 새 토큰으로 다시 만듭니다. 새 토큰이 처음 성공하면 옛 토큰은 `unauthorized`가 됩니다.
- 401의 `code`로 갈래를 나눕니다. `device_dormant`는 재승인을 기다리라고 안내합니다. 401은 어느 `code`든 캐시·cursor·기준 epoch·Outbox·보관한 Mutation을 건드리지 않습니다(오프라인 열람 보존). Hub를 복원한 뒤라면 재승인 뒤 첫 pull·push가 받는 409 `epoch_changed`가 재동기화를 시작합니다(§3.2). `device_revoked`는 다시 pairing하라고 안내하고, 새 device_id로 Outbox를 다시 보냅니다(같은 mutation_id는 `duplicate`, 같은 capture는 새 Capture를 만들지 않음). `unauthorized`는 Hub가 그 요청의 토큰을 모른다는 뜻입니다. 그 토큰이 가장 최근에 받은 토큰이 아니면(재발급으로 끝난 옛 토큰이나 대체된 새 토큰) 가장 최근 토큰으로 바꿔 다시 보냅니다. 가장 최근 토큰이 `unauthorized`일 때만(백업 뒤에 pairing해 복원된 Hub에 없는 경우 등) 다시 pairing합니다.
- 다시 pairing해도 기준 epoch은 그대로 둡니다(§3.2). 복원된 Hub에 다시 pairing한 장치는 옛 기준 epoch을 실어 409를 받고, 보관한 Mutation을 다시 보냅니다.

## 5. 클라이언트 동작

### Android
- **데이터의 주인입니다(D50, D51).** Mutation 적용기, `change_seq`, epoch이 앱 안에 있고, 자기 쓰기는 같은 transaction에서 적용합니다. 연결, 로그인, 네트워크가 필요 없습니다. 네트워크를 쓰는 것은 사용자가 켠 GitHub 연결뿐입니다(D56).
- 로컬 저장은 Room 하나입니다. 표는 `owner/owner.sql`과, 그 파일이 주인에게 있다고 적은 `ddl/client.sql`의 표(`entity_cache`, `mutation_outbox`, `local_capture`, `local_attachment`)이고, 단위 시험이 비교합니다. `meta`와 `blob_transfer`는 없습니다.
- 원본은 app-private 저장소에 sha256마다 하나이고, 하나뿐인 사본입니다. 사용자가 완전히 지운 것만 지웁니다. 어느 행도 말하지 않는다는 것은 지울 까닭이 아닙니다(D51). 백업이나 다른 기기에 있다는 이유로는 지우지 않습니다.
- 녹음은 마이크 foreground service(`START_NOT_STICKY`)에서 세그먼트 + 단조 시계 타임라인으로 기록합니다(D15). 프로세스가 죽은 녹음은 다음에 프로세스가 시작될 때 남은 것으로 봉인합니다.
- Share Intent(`SEND`, `SEND_MULTIPLE`)의 `content://` 권한은 일시적이므로 받는 즉시 app-private 저장소로 복사하면서 sha256을 계산합니다. 복사는 화면이 아니라 앱 프로세스의 작업이라 사용자가 화면을 떠나도 끝납니다. URL 하나뿐인 텍스트는 Capture의 `url`, 그 밖의 텍스트는 `text` Attachment입니다(D25).
- 알림은 각 기기의 AlarmManager에 예약합니다. 수업 전 알림의 리드 시간은 장치 설정이고, 정확 알람 권한이 없으면 근사 알람 두 개를 겁니다(D19, D25). 완료한 Item의 리마인더는 걸지 않습니다(D39).
- "할 일" 목적지는 날짜가 있는 Item의 목록, 체크와 되돌리기, Item 화면의 진행·리마인더·마감 편집, task·event 생성(한 번 또는 매주 반복)입니다. `seen`은 화면이 그린 값입니다. 반복의 N개는 transaction 하나로 넣고, 계약이 받지 않는 값은 화면이 먼저 거절합니다(D18, D39).
- 화면 배치는 기기가 아니라 창의 크기와 자세로 정합니다. 좁거나 낮은 창은 아래 바와 한 칸, 넓은 창은 Rail과 두 칸이고, 두 칸은 책처럼 반쯤 접은 힌지에서 갈라집니다(D40).
- "강의" 목적지는 강의 하나의 녹음과 사진, 자료, AI 노트를 함께 보입니다. 노트와 전사는 #315까지 없습니다. 녹음은 앱이 화면에 있을 때만 재생하고, 이 휴대폰이 녹음하는 동안에는 재생하지 않습니다(D43).
- 앱 데이터는 플랫폼의 클라우드 백업과 기기 이전에서 모두 뺍니다. 앱 잠금은 없습니다(D25).
- 사용자에게 보이는 동작과 이 기기에 남는 데이터, 없어지는 때는 `apps/android/README.md`에 있습니다.

### iPadOS
- 로컬 저장은 SQLite 하나입니다. 얇은 자체 래퍼가 계약 패키지의 참조 DDL `ddl/client.sql` 내장 사본을 실행하고, 시험이 내장 사본과 계약 파일이 바이트로 같은지 봅니다(D37).
- 원본 사본은 데이터 폴더의 `blobs/`에 sha256마다 하나이고, D14 조건으로 매 pass 뒤에 정리합니다. 보존 N일은 `backed_up_at`부터 세고 장치 설정입니다(기본 7, 1–365). Hub가 purge한 원본은 바로 지웁니다(D25). 같은 때 아무 행도 가리키지 않는 사본도 지웁니다(D37). 다른 Hub로 다시 pairing하기 전에 이전 Hub가 받은 commit은 `previous_hub`로 남고, 수동 "공간 확보"로만 지웁니다(D25).
- 수집은 파일 가져오기(`fileImporter`), 다른 앱의 "다음으로 열기", 붙여넣기입니다. 복사와 해시는 store 잠금 밖에서 하고, Capture 기록은 잠금 안의 트랜잭션 하나로 합니다. Share Extension은 #167이고, App Group의 공유 인계 폴더에 사본과 `capture.commit` 초안만 쓰며 DB와 토큰에는 닿지 않습니다(D37).
- 백그라운드 URLSession은 파일 기반 업로드만 지원하므로, chunk를 임시 파일로 잘라 chunk마다 task를 만듭니다. chunk 파일은 디스크를 생각해 한 번에 4개까지 두고, chunk 하나로 끝나는 Blob은 원본 파일에서 바로 올립니다. 50 MB를 넘는 Blob의 chunk는 비싼 망과 저데이터 모드를 쓰지 않는 session으로 갑니다(D7, 이 기기 설정으로 풀 수 있음).
- 날고 있는 chunk의 주인은 시스템의 task 목록이고, 완료는 Hub 업로드 세션의 `received`로 판정합니다. 로컬에는 `blob_transfer` 행만 둡니다. pass마다 `getAllTasks()`와 업로드 상태를 대조해, 지금 만들 요청과 다른 task(Hub URL, 토큰, session 종류, chunk 크기)는 취소하고 빠진 chunk만 다시 만듭니다. 사용자가 앱 전환기에서 강제 종료해 시스템이 취소한 task도 이 대조가 다시 넣습니다.
- **백그라운드에서 도는 것은 시스템의 chunk task와, 그 task가 끝나 시스템이 앱을 깨웠을 때의 pass 하나뿐입니다.** 그 pass는 앞에서 도는 pass와 같고, 끝나면 알림도 다시 계획합니다. 앱이 앞에 없을 때 요청된 pass는 앱이 앞으로 올 때 한 번 돕니다. BGAppRefresh는 두지 않으므로, 다른 장치가 바꾼 일정은 앱을 열어야 알림에 반영됩니다(D19, D37).
- 앱이 앞에 있는 동안은 열 때, 무언가 쓴 뒤, "지금 동기화"를 누를 때, 15분마다 pass를 돕니다(§3.4).
- 알림은 `UNUserNotificationCenter`에 30일 안에서 가까운 64개를 예약합니다. 수업 전 알림은 이 기기의 설정이고 기본 꺼짐입니다(D19, D37). 완료한 Item의 리마인더는 걸지 않습니다(D39). "할 일" 화면은 #176입니다.
- 장치 토큰은 Keychain에 두고, 데이터 폴더는 백업에서 빼며 FileProtection `completeUntilFirstUserAuthentication`을 겁니다. 앱 잠금은 없습니다(D25, D37).
- 사용자에게 보이는 설정, 이 기기에 남는 데이터, 보존 동작은 `apps/ipados/README.md`에 있습니다.

### Windows Hub
- Windows가 꺼져 있으면 sync endpoint는 없습니다.
- Hub를 재시작하면 `uploads/`에서 받은 chunk를 복구하고 pending job을 다시 실행합니다.
- 로컬 웹 UI의 쓰기도 Mutation 적용 함수를 거칩니다.

## 6. 불변 데이터와 Annotation

- Capture, Attachment, Blob, Artifact는 불변입니다. 파일 교체는 새 Blob + `supersedes` Relation입니다.
- 필기는 `AnnotationLayer(target_blob, page_number, author_device)` 단위이고 작성자가 하나라서 정상 경로에서는 충돌이 없습니다. 화면에서는 같은 페이지의 레이어를 adopt된 원본만 빼고 겹쳐 그립니다(D12·D42). 한 장치가 한 페이지에 둘 이상 가질 수 있어 레이어는 id로 구별합니다.
- 기기를 바꾸면 `layer.adopt`로 이어 씁니다. 예외적으로 `base_strokes`가 지금 strokes와 맞지 않으면 형제 레이어(`conflict_of`)로 보존하고 사용자가 고릅니다(D42).
- payload는 PencilKit 원본과 `strokes.v1.json`(정규화 좌표) 두 가지입니다. overlay PDF는 Hub가 strokes로 렌더링합니다.
- PPT·DOCX·HWP는 Hub가 만든 PDF 렌디션 위에 필기하며, 필기가 남아 있는 동안 새 렌디션보다 그 렌디션을 먼저 엽니다(D42).
- Android는 PDF를 여는 모든 곳에서 Hub의 overlay를 쪽 위에 읽기 전용으로 보입니다. overlay는 다른 Hub 사본과 같은 길로 받고 지웁니다(D42).

## 7. iPadOS Native Study Client

구성 (#16, D37):
- SwiftUI 앱(`apps/ipados/CampusLife`)과 SwiftPM 패키지 `CampusLifeKit`(Wire 모델과 계약 하네스, store, sync 엔진, 화면 밖의 규칙)입니다. Xcode 프로젝트는 XcodeGen `project.yml`에서 생성하고, 최소 버전은 iPadOS 18.0입니다.
- 규칙은 kit에 두고 Linux에서 시험합니다. 시스템 API는 얇은 port 뒤에 둡니다.
  - background `URLSession`: 파일 기반 chunk 업로드
  - `UNUserNotificationCenter`: 로컬 알림
  - Keychain: 장치 토큰
- SQLite(자체 래퍼, `ddl/client.sql`): 로컬 캐시와 Outbox
- PDFKit: PDF와 PDF 렌디션 표시. AVPlayer: 녹음 재생
- 수집: `fileImporter`, document types("다음으로 열기"), `PasteButton`. Share Extension(App Group)은 #167입니다.
- PencilKit: Apple Pencil 필기(#17)
- CI는 두 job입니다. Linux job은 kit 시험, 계약 하네스, Hub e2e를 돌립니다. macOS job은 앱을 빌드해 iPad 시뮬레이터(iOS 26.5 런타임)에서 단위·UI 시험을 돌리고, 계약 하네스를 Apple Foundation 위에서 한 번 더 돌립니다. macOS job은 matrix의 두 절반으로 나뉘어 따로 돕니다(#178). 한 절반은 UI 시험 클래스 `StudyUITests`와 `PanesUITests`만, 다른 절반은 그 두 클래스를 뺀 시험 전부(단위 시험과 나머지 UI 시험)와 계약 하네스를 돌립니다. 서명은 시뮬레이터용 ad-hoc뿐입니다.

주요 화면:
- #16이 만든 것:
  - `NavigationSplitView` 사이드바: Inbox, 할 일(#176), 카드 복습(#210), 수집, 강의, Hub의 자료, 노트, 충돌, 확인 필요, 알림, Hub 연결, 동기화, 저장 공간. 창마다 고른 줄과 자료 화면의 과목·문서·쪽, 하던 카드 복습을 `SceneStorage`로 보존합니다.
  - 강의 상세: AI 노트, 이전 노트, 이 세션의 자료와 녹음. 근거를 누르면 PDF 쪽, 녹음 시각, 사진이 그 화면 옆에 열립니다. 녹음 재생 옆이나 아래에 그 세그먼트의 전사가 있습니다.
- #178이 더한 것:
  - detail 안의 두 칸: 왼쪽에 연 문서·사진·녹음, 오른쪽에 사이드바에서 고른 화면. 좁으면 하나씩 앞에 옵니다(D37 "화면 배치").
  - 노트 편집기는 오른쪽 칸의 페이지입니다. 문서를 넘기고 필기하면서 적고, 적던 글은 창마다 따로 남습니다.
- 이어서 할 것:
  - 복원, 키보드, 포인터, 접근성: #178
  - Pencil toolbar와 필기 레이어: #17

iPadOS 앱은 실제 창 크기, orientation, Split View, Stage Manager에 반응해야 합니다. 칸 수는 size class가 아니라 detail의 폭으로 정합니다(#178). 4:3 화면을 하드코딩하지 않습니다. 배포·서명 방식은 [사내] #115가 정합니다. #16은 그것 없이 시뮬레이터로 마쳤습니다(DECISIONS O7, D37).

공식 참고:
- PencilKit: https://developer.apple.com/documentation/pencilkit
- SwiftUI layout: https://developer.apple.com/design/human-interface-guidelines/layout
- Desktop-class iPad app: https://developer.apple.com/documentation/UIKit/building-a-desktop-class-ipad-app
- Tailscale iOS: https://tailscale.com/docs/install/ios
- Tailscale serve / HTTPS: https://tailscale.com/kb/1312/serve , https://tailscale.com/kb/1153/enabling-https

## 8. Observability

장치별로 다음을 보여 줍니다(heartbeat 기반).
- last_seen_at, last_successful_sync_at
- pending_upload_count, pending_mutation_count, rejected_mutation_count(클라이언트의 rejected 목록에 있는 Mutation 수, §3.3, D24)
  - rejected 목록에는 기록 없이 `rejected`된 Mutation과, 원본이 없거나 연속 `retry`로 포기한 `capture.commit`, 달라는 Blob이 없거나 연속 `retry`로 포기한 `layer.save`가 있습니다. 이어 쓴 필기가 함께 거절됐으면 사용자에게 보이는 마지막 하나만 셉니다. `conflict_record_ids`가 있는 `rejected`는 보관분이라 세지 않습니다.
  - 열린 ConflictRecord 수는 클라이언트가 보내지 않습니다. Hub가 세어 admin `/api/status`의 `conflicts.open`, 장치 화면, 로컬 UI의 `Conflicts (N)`에 보입니다(D1).
- last_error, retry_after
- app_version, platform
- local cache 크기, Outbox 사용량

## 9. Acceptance scenarios

1. Fold8이 강의 녹음·사진을 수집하고, 노트북이 켜진 뒤 업로드·commit합니다.
2. 녹음 중 앱 프로세스를 강제 종료해도 마지막 세그먼트 이전 녹음은 재생할 수 있습니다.
3. iPad가 오프라인에서 PDF에 필기하고, 재접속 후 Hub가 overlay를 만들어 Fold8·Windows에서 볼 수 있습니다.
4. 노트북이 꺼진 동안 Android와 iPad에서 각각 자료를 추가하면, 복구 후 모두 수렴합니다.
5. 두 장치에서 같은 Note 본문을 동시에 고치면 ConflictRecord가 생기고 양쪽 내용이 보존됩니다.
6. 같은 Task의 서로 다른 필드를 동시에 고치면 둘 다 적용됩니다.
7. iPad를 revoke하면 그 요청은 거부되고 Fold8은 영향받지 않습니다.
8. URLSession 전송 중 앱을 강제 종료해도 다음 실행에서 전송이 복구됩니다.
9. 같은 PDF를 두 장치에서 공유하면 Blob은 하나, Attachment는 둘입니다.
10. Hub를 백업에서 복원하면 epoch가 바뀝니다. 재승인한 장치는 409 `epoch_changed`를 받아 `since=0`부터 다시 받고, 보관한 Mutation을 다시 보냅니다. 그래서 백업 뒤 ACK된 편집이 되살아나고, Hub에 없는 Capture는 자동으로 다시 올라갑니다.
