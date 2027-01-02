# CampusLife 공통 도메인 모델

구조 결정의 근거는 [DECISIONS.md](DECISIONS.md)에 있습니다. 이 문서는 개념 모델이며, 실제 스키마는 `packages/api-contracts`의 JSON Schema가 기준입니다(D20). 필드 이름이 다르면 스키마를 따르고, 스키마를 바꾸는 PR이 이 문서도 함께 고칩니다.

## 1. 핵심 축

세 축으로 모든 데이터를 설명합니다(D2).

- **Blob — bytes의 정체성:** sha256으로 식별되는 불변 원본. 같은 내용은 한 번만 저장합니다.
- **Capture — 어떻게 들어왔나:** 한 번의 수집 행위가 만든 봉인된 불변 묶음(단, `cloud_policy`는 사용자가 patch로 바꾸는 열입니다, D38). Attachment(Capture가 Blob을 포함했다는 사실)를 0..N개 가집니다. 0개는 url만 가진 링크 Capture입니다.
- **Item + Relation — 무엇에 관한 것인가:** 사용자가 확정한 의미 있는 대상(과목, 강의, 과제, 공지, 메모 등)과 그 사이의 연결.

여기에 파이프라인 산출물이 더해집니다.

- **Artifact:** transcript, OCR, 요약, 렌디션, overlay 등 불변 파생 결과(D9)
- **Suggestion:** AI가 낸 제안. 엔터티가 아니며 사용자가 수락해야 Item·Relation이 됩니다(D10)
- **ProcessingJob:** 비동기 처리 작업. 처리 상태는 여기에만 있습니다(D1)

ID는 생성한 쪽이 만드는 UUIDv4이며 그 ID가 곧 멱등 키입니다(D4).

## 2. 엔터티

### 수집 (불변)

| Entity | 주요 필드 |
|---|---|
| Blob | sha256, size_bytes, stored_at |
| Capture | id, device_id(Hub가 토큰으로 채움), created_at(instant), origin{type: record\|camera\|share\|import\|manual, uri?, app?, publisher?, distributed_by?, distributed_at?}, category_hint?, user_note?, url?(`http(s)://`, 공백·제어문자 없음), cloud_policy?(사용자, patch로만, D38), timeline?{boot_id(1–64자), anchors[](1개 이상), events[], start_uncertainty_ms?} |
| Attachment | id, capture_id(Hub), blob_sha256(Hub), role: audio_segment\|photo\|file\|web_snapshot\|text, seq?, original_filename?(NFC), original_filename_raw?(받은 원문이 NFC와 다를 때만), title?(사용자가 붙인 이름, D55), declared_mime?, detected_mime?(Hub), captured_at?, captured_at_precision?: exact\|low, captured_mono_ns?, cloud_policy(사용자), backed_up_at?(Hub) |

- `capture.commit`은 `links[]`를 함께 보내지만 Capture 행에는 없습니다. Hub가 commit을 적용할 때 각 link를 확정 Relation으로 바꿉니다. Attachment가 있으면 Attachment마다 `attachment:<id> —type→ <to>`, 없으면 `capture:<id> —type→ <to>`입니다(A5).
- origin `type`과 Attachment `role`은 Hub가 보내는 쪽에서 열린 값입니다. 클라이언트는 모르는 값도 보존하고, 보낼 때는 알려진 값만 씁니다.

### 사용자 데이터 (Mutation으로만 변경)

| Entity | 주요 필드 |
|---|---|
| Item | id, kind, schema_version(≥ 1), title, body?, starts_at?, ends_at?, due_at?, all_day?, fields{…}, rev(≥ 0), deleted_at? |
| Relation | id = `"{from}\|{type}\|{to}"`, from, type, to, locators[]?(Hub) |
| Tag | id, name, color(`#rrggbb`) |
| Recall | id, item_id(flashcard Item), rating: again\|hard\|good\|easy, at(instant). 카드를 한 번 복습한 기록. 만들기만 하고 고치거나 지우는 op가 없음. 카드가 휴지통에서 만료되거나 purge로 지워지면 함께 tombstone이 됨(#66, D41) |
| AnnotationLayer | id, target_blob_sha256, page_number, author_device_id, rev, drawing_blob, strokes_blob, has_ink, conflict_of?, adopted_by? |
| ConflictRecord | id(= 그 patch 또는 conflict.resolve의 mutation_id), entity_ref, set?{key: change}(열림, patch 또는 conflict.resolve가 진 키), resolved?{at, mutation_id}(해소). 모든 멤버를 Hub가 씀. `rejected{deleted}`인 conflict.resolve는 기록을 만들지 않음 |

- Item에는 `status` 열이 없습니다. task의 상태는 `fields.progress` 하나입니다(U4). assignment와 opportunity도 같은 `progress`를 선택 field로 씁니다(#10 결정 5).
- Relation `type`은 `about, supersedes, rendition_of, evidence, tagged, conflicts_with`이며 Hub가 보내는 쪽에서 열린 값입니다. Tag 부여는 `item:<id>` → `tag:<id>`인 `tagged` Relation입니다. `rendition_of`는 사용자가 수동으로 잇는 Relation(교수가 배포한 PDF가 PPTX의 렌디션)이고, Hub가 만든 렌디션은 Relation이 아니라 rendition Artifact입니다(D26).
- Relation `locators`는 사용자가 Suggestion을 수락할 때 Hub가 그 evidence에서 복사하는 근거 위치들입니다(D10). evidence Relation에만 있고, 각 Locator의 anchor(blob 또는 capture)는 `to`와 같습니다. 모르는 Relation type의 locators는 막지 않습니다(알려진 type은 Relation `type`의 `examples`, 곧 알려진 값 목록으로 판정합니다). 한 원본의 여러 곳(예: p.2와 p.5)은 Relation 하나의 locators에 함께 담깁니다. 클라이언트는 쓰지 않습니다.
- AnnotationLayer의 스키마는 `annotation_layer/annotation_layer`이고, `strokes_blob`의 내용은 `annotation_layer/strokes`입니다(#17, D42).
- ConflictRecord(`conflict_record/conflict_record`)는 patch가 제출했지만 Hub가 쓰지 않은 값을 보존합니다(D24). Mutation 하나에 기록 하나라서 재전송이 기록을 겹쳐 만들지 않습니다.
  - 대상은 `conflict` 결과의 `conflicted_fields` 전부(스칼라·날짜 묶음 포함)와 `rejected{deleted}`된 patch의 키 전부입니다. 즉시 purge한 엔터티에 온 patch와 `suggestion.accept`가 거절된 것(Suggestion이 의도를 가짐)은 기록하지 않습니다.
  - `set`(patch의 set 모양 그대로)과 `resolved` 중 정확히 하나를 가집니다. 클라이언트는 `set`이 있을 때만 열린 기록으로 봅니다. 해소는 어느 기기에서든 `conflict.resolve` op로 하고, Hub가 `set`을 지우고 `resolved`를 씁니다.
  - 해소된 기록은 남아 같은 Mutation의 재전송이 기록을 다시 열지 못하게 합니다. 대상 엔터티를 즉시 purge하면 열린 기록까지 tombstone이 되고, Item이 휴지통에서 만료되면 해소된 기록이 함께 tombstone이 됩니다. 카드면 복습 기록도 함께입니다(D41). 열린 기록이 있는 Item은 만료되지 않습니다.

### Hub 파생 (읽기 전용으로 동기화)

| Entity | 주요 필드 |
|---|---|
| Artifact | id, artifact_type(transcript\|ocr\|summary\|rendition\|overlay\|identify\|extraction\|web_snapshot\|image_description\|lecture_note\|comparison\|classification\|page_match, 열린 값), subject_ref, job_key, provider?, model?, prompt_version?, pipeline_version, input_hashes[](입력 Blob이 없는 job은 빈 배열, extraction·rendition·identify·transcript·lecture_note·ocr·comparison·classification·page_match는 1개 이상), content_blob, created_at, fetched?{final_url, media_type}(web_snapshot에 필수) |
| Suggestion | id, source_artifact_id, action: create_item\|patch_item\|add_relation\|carry_ink(열린 값), proposed{…}, evidence[](Locator), fingerprint, state, conflicts_with[]?(자기 id 제외), created_item_id?(accepted만) |
| ProcessingJob | id, job_key, job_type, subject_ref, state, outcome_code?, attempts, next_attempt_at, error, estimate?(막힌 job이 승인을 기다리는 Estimate, D36) (상세는 동기화하지 않고 `processing_summary`만 노출) |

- Artifact의 provider·model·prompt_version은 모델을 쓴 job에만 있습니다(렌디션에는 없음). `image_description`은 사진 한 장을 provider가 읽은 결과이고 본문은 `artifact/body`를 따릅니다(따로 색인하지 않고 노트로 찾힘). `lecture_note`의 `input_hashes`는 입력 Artifact(transcript, image_description)의 content Blob이 아니라 그것들이 가리키는 원본 Blob(세그먼트, 사진)입니다. 어느 transcript로 만들었는지는 job params만 압니다(D36). `processing_summary`는 Hub가 피드의 Capture·Attachment·Item 행을 보낼 때마다 계산해 싣는 열린 객체이고 저장하지 않습니다(#8 결정 13): job이 하나 이상인 state별 개수와, blocked job을 outcome_code별로 센 `blocked_reasons`입니다. Attachment는 그 blob이 subject인 job, Capture는 자기와 Attachment들의 job, Item은 그 Item이 subject인 job을 셉니다. 유효 `cloud_policy`는 저장하지 않고 호출 때 계산합니다(D8).
- ContentBlock은 테이블이 아니라 extraction Artifact 본문의 block입니다(D26). `id = sha256(canonical_json([blob, extractor.id, extractor.version, extractor.params, ordinal]))`, block_type, text 또는 payload, refs(Locator)를 가집니다. 같은 Blob을 같은 추출기·버전·params로 읽으면 id가 같습니다. transcript·lecture_note 본문의 block id는 `sha256(canonical_json([job_key, ordinal]))`이고, 계약은 본문 안에서 겹치지 않는지만 봅니다(#8).
- 알려진 block_type은 `heading`(payload `{level}`), `paragraph`, `page`(PDF 쪽, 텍스트 층이 없으면 text 없음), `table`(문서 안 표, payload 없음), `table_row`(시트·CSV의 행, payload `{formulas?}`), `table_header`, `notes`(슬라이드 노트)(#6), `footnote`(각주·미주), `equation`(한컴 수식 스크립트)(#7), `code`(소스·구조화 텍스트·노트북 셀), `cue`(자막 큐), `archive_listing`(압축 파일 멤버 목록, payload `{executables?}`), `media_info`(컨테이너 정보, payload `{duration_ms?, tracks[]}`)(#13, D33), `question`(학생이 생각할 질문, text 필수, payload 없음), `quiz`(객관식, text 필수, payload `{choices[2+], answer, explanation?}`)(#8)입니다. 각 블록의 text·ref·payload 규칙은 `packages/api-contracts/HARNESS.md`의 "Artifact 본문"에 있습니다. extraction warning은 `no_text_layer`, `limit_reached`, `replaced_characters`, `objects_skipped`, `syntax_error`, `outputs_skipped`, `member_unreadable`, `malformed_cues`입니다.
- 본문이 있는 Artifact의 `content_blob`은 공통 envelope `artifact/body` `{v, blocks:[{id, block_type, text?, payload?, refs}]}`이고 type마다 스키마가 좁힙니다(`extraction`, `identify`, `transcript`, `lecture_note`). `rendition`은 본문이 없고 `content_blob`이 렌디션 PDF 자체입니다. 파이프라인은 렌디션을 Relation으로 잇지 않습니다(D26).
- `web_snapshot` Artifact는 Hub가 링크 Capture의 `url`을 가져온 결과입니다(#63). subject는 `capture:<id>`, `content_blob`은 받은 응답 본문 바이트 그대로(envelope 없음), `input_hashes`는 빈 배열, 가져온 시각은 `created_at`입니다. `fetched`에 리다이렉트 뒤 최종 URL과 매개변수를 뺀 media type을 둡니다. 200 응답만 저장하므로 상태 코드는 없고, 사용자가 준 URL은 Capture `url`에 그대로 남습니다.
- Suggestion `proposed`의 모양은 action을 따릅니다. create_item은 Item create의 data, patch_item은 `{entity: item, id, set}`, add_relation은 Relation, carry_ink는 `{from, to}`(PDF Blob 둘의 sha256)이며, Hub가 보내는 모양이라 안쪽도 열려 있습니다. 다만 patch_item의 `set` 키는 같은 계약의 열 이름이라 열려 있지 않습니다(새 열을 제안하는 patch는 계약 버전이 같은 Hub만 보냅니다). 모르는 action은 표시만 하고 수락할 수 없습니다.
- `suggestion.accept`의 `edits`는 patch의 set처럼 키를 쓰고, 값은 그 키에 쓸 값입니다(#9 결정 3·4).
  - create_item은 제안에 없던 사용자 열과 그 kind의 `fields.<key>`도 받습니다. Hub는 edits를 반영한 결과를 클라이언트의 create처럼 닫힌 fields로 판정합니다.
  - patch_item은 `proposed.set`에 있는 키만 받습니다. 새 키에는 compare-and-set할 `from`이 없기 때문입니다.
  - `kind`는 키가 될 수 없습니다(owner). 수락하면서 kind를 바꾸지 않고, 다른 종류로 만들려면 기각한 뒤 수동 create에 evidence Relation을 붙입니다.
  - 공통 열 키는 계약 검증기가 owner·set_type으로 검사하고, `fields.<key>`의 값과 그 Suggestion이 받는 키인지는 Hub 적용기가 판정합니다.
- create_item을 수락하면 Hub가 같은 트랜잭션에서 만든 Item id를 Suggestion의 `created_item_id`에 씁니다. 어느 기기든 이것으로 수락한 Item을 찾습니다(#9 결정 5).
- create_item·patch_item을 수락하면 Hub가 evidence의 anchor마다 evidence Relation을 하나씩 만들고 locators를 합집합으로 모읍니다. patch_item은 결과가 키를 하나라도 적용할 때만 이 근거 Relation을 만듭니다.
  - add_relation은 만든 Relation이 evidence type이면 anchor가 `to`인 Locator만 그 locators에 넣고, 다른 type은 locators 없이 만듭니다(규칙 `locator_anchor`). 근거는 accepted Suggestion의 `evidence`에 그대로 남습니다(D21).

### 시스템

| Entity | 주요 필드 |
|---|---|
| Device | id, platform(android\|ipados\|windows_hub), device_name, app_version, state(active\|dormant\|revoked), created_at, last_seen_at, last_rejected_at, last_status?(마지막 status heartbeat), last_status_at? |
| audit_log | seq, at, event, subject?, details. pairing(성공·실패), revoke, 재승인, dormant 전환, 토큰 재발급·retire(#19), 충돌 해소 `conflict_resolved`와 휴지통 만료 `trash_expired`(#18), provider 호출마다 네트워크 전의 `provider_send`와 응답 뒤의 `provider_result`(#8)를 기록하고, 삭제가 더해집니다. append-only, Hub 전용, 동기화하지 않음 |

- Hub는 토큰과 pairing secret의 SHA-256만 저장합니다(`device_tokens`, `pairing_secrets`). 이 값(예전 표의 `token_hash`)은 Hub DB에만 있고 wire에 나가지 않습니다(D6). 장치마다 current 토큰 하나와, 재발급한 뒤 아직 쓰이지 않은 pending 토큰 하나까지 있습니다. 계약의 Device 모양은 pairing offer(QR), pair 요청·응답, status heartbeat뿐입니다(E20, D23).
- `windows_hub`는 Hub 자신의 Device 행이고 로컬 import가 씁니다. pair하는 장치는 `android`·`ipados`입니다.

### 용어

- **링크 Capture:** `url`이 있는 Capture.
- **`web_snapshot`:** 세 곳에 쓰며 뜻이 다릅니다.
  - Attachment `role`: 클라이언트가 Capture에 담아 올린 페이지 사본입니다.
  - `artifact_type`: Hub가 링크 Capture의 `url`을 가져온 결과입니다. Attachment가 아니며 Capture에 덧붙지 않습니다.
  - Locator `kind`: 스냅샷 Blob 안의 근거 위치입니다(D13). 지금 만드는 쪽은 없습니다. #8은 스냅샷 extraction의 `doc_path` ref를 그대로 인용합니다(#8 결정 12, D36).
- **정체(identity):** 같은 항목을 가리키는 create_item 제안의 키: kind, `course_id`, 정규화한 제목(D36, #8 결정 5). 같은 정체·같은 날짜는 한 제안이고, 다시 만든 노트가 같은 정체를 내면 다른 Artifact가 낸 열린 행을 superseded로 바꿉니다.
- **상충 짝:** 같은 정체인데 날짜가 다른 제안들. 서로를 `conflicts_with`로 가리키고, 이미 수락한 Item이 있으면 짝 대신 그 Item의 `patch_item` 제안이 됩니다(#8 결정 10).
- **개정판 감지:** 같은 과목에 가져온 두 파일이 같은 종류이고 이름과 글이 비슷하면 `comparison` Artifact를 남기고 `supersedes`(blob↔blob) 제안을 내는 결정적 job. provider를 부르지 않습니다(#8 결정 9). 두 판의 _쪽 맞춤_(쪽 수와 쪽 크기가 같은지)은 보지 않습니다. 그것은 아래 쪽 맞춤이 봅니다.
- **쪽 맞춤:** 두 판에서 열리는 PDF의 쪽 수와 모든 쪽의 표시 크기가 같은지 견주는 결정적 job. 같으면 `page_match` Artifact를 남기고 필기 이월을 제안합니다. 쪽의 내용은 보지 않고 provider를 부르지 않습니다(D42).
- **쪽 OCR:** 텍스트 층 없는 PDF 쪽을 vision 모델로 읽은 `ocr` Artifact(subject `blob:<pdf>`, 쪽마다 `pdf_page` ref). 세션 노트와 Inbox 제안의 입력인 PDF만 읽습니다(#8 결정 6).
- **필기 OCR:** 필기 strokes 하나를 그린 그림을 vision 모델로 읽은 `ocr` Artifact(subject `blob:<strokes>`, 그려진 자리마다 `annotation` ref). 사용자가 Hub 화면에서 누를 때만 읽고, 검색과 질문만 씁니다(D42).
- **그리는 레이어:** 화면에 보이는 필기 레이어. adopt된 원본, `layer.resolve`에서 진 레이어, purge한 레이어를 뺀 나머지이고, 충돌한 형제는 들어갑니다. 획을 모두 지운 레이어도 그리는 레이어이며 `has_ink`가 거짓입니다(D42).
- **필기 이월:** 옛 판 PDF에 그리는 레이어를 새 판의 같은 쪽에 복사하는 것. Suggestion `carry_ink`를 수락할 때만 하고, 원래 레이어는 남아 계속 그려집니다. 다른 장치의 레이어를 이어받아 원본을 그리지 않게 되는 이어 쓰기(adopt)와 다릅니다. 새 판의 필기는 그 뒤로 옛 판의 정책도 따릅니다(D42).
- **Inbox 제안(분류):** 미분류 Capture의 파일·링크를 모델이 읽고 event·announcement·opportunity·task 제안을 내는 것. Blob마다 `classify.inbox` job이 하고 결과는 `classification` Artifact입니다. 과목을 모르는 마감은 task입니다(#8 결정 11).
- **AI 노트:** `lecture_note` Artifact. Hub가 만든 불변 결과이고 사용자가 고치지 않습니다(D9).
- **내 노트:** AI 노트를 fork한 `note` Item(`fields.forked_from_artifact`). 사용자의 것이고 Mutation으로 고칩니다.
- **저장한 답:** Ask의 답이나 기간 요약을 "Note로 저장"한 `note` Item. 사용자의 것입니다. **입력 Artifact**(`fields.input_artifacts`)는 그 답을 쓸 때 모델에 보낸 것 전부이고, **근거**(`fields.refs`)는 그 가운데 글이 인용한 자리입니다. purge는 둘 다로 이 Note를 찾습니다(D41).
- **카드:** `flashcard` Item. 앞면은 `title`, 해설은 `body`이고 사용자의 것입니다. AI 노트의 문제로 만든 카드는 내 노트처럼 `fields.forked_from_artifact`를 가지고, 그 노트의 어느 블록인지 `fields.forked_from_block`에 적습니다(#66, #236, D41).
- **객관식 카드:** `fields.mcq`(선택지와 정답 번호)가 있는 카드. 따로 kind를 두지 않습니다(#66 결정 5).
- **복습 기록(recall):** 카드를 한 번 복습하고 고른 평가(다시·어려움·보통·쉬움)와 그 시각. 시험의 재현율(recall)과는 관계가 없습니다.
- **다음 복습일:** 카드의 복습 기록 전부에서 계산한 날짜. 저장하지 않으므로 Item의 날짜 열이나 agenda에 없습니다(#66 결정 4).
- **노트 다시 만들기:** 노트 job만 nonce(`reprocess`)로 다시 돌려 새 AI 노트를 만드는 것. 전사와 사진 읽기는 다시 하지 않습니다.
- **재처리:** Capture를 nonce로 다시 ingest하는 것. 녹음은 전사부터 다시 하므로 provider 비용이 다시 듭니다.
- **전송 승인(provider approval):** 막힌 provider 전송 하나를 사용자가 허락한 기록. kind는 `confirmation`(전송 전 확인)과 `budget`(예산 초과)이고, Hub 로컬 표 `provider_approvals`에 job_key마다 남습니다. 승인하지 않고 건너뛰면(Skip) 그 job은 아무것도 보내지 않고 `cancelled`로 끝납니다(D36 "승인 건너뛰기"). Devices 화면의 장치 승인(dormant 장치 재승인)과는 다른 것입니다.
- **Estimate:** gateway가 한 전송을 판정할 때 낸 추정: provider, model, 입력과 그 실효 정책, 크기와 단위, 이번 추정 금액, 그 job의 지금까지 지출, 이번 달 지출, 예산. 막힌 job은 이것을 `processing_jobs.estimate`에 둡니다.
- **승인 금액(`approve_usd`):** 승인이 허락하는 금액으로, 그 job의 지금까지 지출 + 이번 추정입니다. 가격을 모르면 None이고 None은 None으로만 승인됩니다.

## 3. Item kind

| kind | 주요 fields | 비고 |
|---|---|---|
| term | year, semester(first\|summer\|second\|winter), starts_on, ends_on | MVP |
| course | term_id?, instructor?, room?, credits?, schedule_slots[]?(local_time_rule), default_cloud_policy?, confirm_each_send? | MVP |
| lecture_session | course_id, date(local_date) | 녹음 시작 시 생성 |
| assignment | course_id, due_text, submission, progress?, priority?, reminders[]? | MVP |
| exam | course_id, scope_text, priority?, reminders[]? | MVP. 시작은 `starts_at`, 끝은 `ends_at` |
| task | progress(inbox/planned/in_progress/blocked/completed/cancelled), priority?, reminders[]? | MVP |
| note | forked_from_artifact?, input_artifacts[]? (저장한 답의 입력 Artifact, D41), refs[]?{key, locators[]} (본문의 `[^key]` 표식이 가리키는 근거, #8 결정 5) | MVP |
| event | category?, place_text?, organization_id?, url?, reminders[]? | 시작은 `starts_at`, 끝은 `ends_at` |
| announcement | category?, organization_id?, url?, reminders[]? | 본문은 `body`, 공지가 정한 기한은 `due_at` |
| opportunity | category?, eligibility_text?, due_text?, documents_text?, organization_id?, url?, progress?, priority?, reminders[]? | 접수 시작 `starts_at`, 마감 `due_at`. `progress`는 사용자의 지원 진행 상태, `documents_text`는 제출 서류의 원문 |
| organization | category?, url? | 다른 kind가 `organization_id`로 가리킴 |
| flashcard | course_id?, forked_from_artifact?, forked_from_block?(그 노트의 block id), refs[]?(note와 같음), mcq?{choices[], answer} | 앞면은 `title`, 해설은 `body`. `mcq`가 있으면 객관식 카드이고 patch는 `mcq`를 통째로 바꿈. 다음 복습일은 field가 아니라 Recall에서 계산(#66 결정 4, 계약의 srs vector) |
| place, person | — | 미룸: place는 소비자가 없고, person은 민감정보 |

- 일정 로직에 필요한 날짜(`starts_at`, `ends_at`, `due_at`, `all_day`)는 공통 열입니다. `all_day`가 true면 날짜는 `local_date`, 아니면 `instant`입니다. 상태 공통 열은 없습니다(U4).
  - `ends_at`은 끝나는 때입니다(#10 결정 2). `starts_at`이 있을 때만 두고 그보다 앞서지 않습니다(규칙 `range_order`). `local_date`이면 그날까지 포함하고, 두 `local_date`는 `tz`와 상관없이 `date`로 비교합니다. 같은 날이면 하루짜리 종일 일정입니다.
  - 네 열은 함께만 성립하므로, patch가 그중 하나를 충돌로 잃으면 Hub는 같은 patch의 나머지 날짜 열도 함께 보류합니다(`BOUND_KEYS`).
  - kind마다 날짜의 뜻이 다릅니다. opportunity의 `starts_at`은 접수 시작이고 행사 시작이 아닙니다.
- 알림·우선순위·진행 상태는 공유 정의 하나를 `$ref`합니다(#10 결정 1·4·5).
  - `reminders`(`common/reminders`): 알림을 울릴 `instant` 목록(중복 없음)입니다. 각 클라이언트가 동기화한 사본으로 OS 로컬 알림을 예약합니다(D19). task, assignment, exam, event, announcement, opportunity가 가집니다.
  - `priority`(`common/priority`): `high` 또는 `low`이고, 없으면 보통입니다. `normal`은 쓰지 않습니다. task, assignment, exam, opportunity가 가집니다.
  - `progress`(`common/progress`): task는 필수, assignment와 opportunity는 선택입니다. 그래서 patch의 `fields.progress`를 `to: null`로 지우는 것은 계약 검증을 통과하고, task에서 지우는 patch는 Hub 적용기가 `schema`로 거부합니다.
  - 셋 다 닫힌 값 타입이라 첫 클라이언트 배포 뒤에는 멤버를 더할 수 없습니다(D20).
- `kind`는 `^[a-z][a-z_]*$`인 열린 값입니다.
- event·announcement·opportunity·organization(#9 결정 8)
  - `category`는 닫힌 enum이 아니라 `common/open_name`(`^[a-z][a-z_]*$`)인 열린 이름입니다. kind마다 `examples`는 클라이언트가 고르기 목록으로 내놓는 값이고, 그 밖의 값도 보존합니다.
  - 둘 이상의 kind가 정의한 field(`category`, `organization_id`, `url`, `course_id`, `due_text` 등)는 공유 정의 하나를 `$ref`합니다. 시험이 이런 이름을 스스로 찾으므로, 다음 kind가 기존 이름을 쓰는 순간 같은 규칙이 걸립니다. patch의 `fields.<key>`는 그 키를 정의한 kind 가운데 하나에만 맞아도 통과하므로, 한 kind만 느슨해지면 모든 kind의 patch가 느슨해지기 때문입니다.
  - `course_id`는 lecture_session·assignment·exam에서 필수, flashcard에서 선택입니다(#66). `progress`처럼 `to: null`로 지우는 patch는 계약 검증을 통과하고, 필수인 kind에서는 Hub 적용기가 `schema`로 거부합니다.
  - 소속은 `organization_id`(organization Item의 id)로 가리킵니다. `course.term_id`와 같은 방식입니다.
  - `url`은 Capture `url`과 같은 규칙(`http(s)://`, 공백·제어문자 없음)입니다.
  - 날짜는 공통 열을 씁니다(D10). 행사 끝은 `ends_at`, 알림은 `reminders`입니다.
- 클라이언트는 모르는 kind를 제목·날짜·본문만으로 렌더링합니다.
- 성적, 주민등록번호, 금융정보 등 불필요하게 민감한 데이터는 기본 수집 대상이 아닙니다. 추가할 때는 별도 보호 정책과 사용자의 명시적 동의가 먼저입니다.

## 4. 통합 Inbox 흐름

모든 외부 입력은 먼저 Capture로 들어옵니다. AI 분류는 Suggestion을 만들 뿐 엔터티를 만들지 않습니다.

**Inbox는 계산값입니다(규범, #9 결정 1).** Inbox 엔터티나 읽음·보관·snooze 상태는 없습니다.

- Inbox = {`state`가 open인 Suggestion} ∪ {미분류 Capture}.
- **미분류 Capture:** Capture C에 대해 `capture:C`, C의 모든 Attachment A의 `attachment:A`, 그 Blob의 `blob:<A.blob_sha256>` 가운데 어느 것도 살아 있는(삭제되지 않은) Relation의 `from`이나 `to`에 없으면 C는 미분류입니다.
- 미분류에서 빠지는 길은 "항목으로 만들기" 하나입니다. 클라이언트가 [create item, create relation item —evidence→ capture] 를 한 배치로 보냅니다. Suggestion을 수락하면 Hub가 근거를 evidence Relation으로 옮기므로 그 근거 Blob을 가진 Capture도 분류되고, 근거가 링크 스냅샷의 Blob이면 Hub가 그 링크 Capture로 가는 evidence Relation도 씁니다(#8 결정 11, D36). 녹음 화면에서 고른 `links[]`도 Relation이므로 그 Capture는 처음부터 분류된 것입니다.
- "나중에"는 Suggestion을 open으로 두는 것입니다. Suggestion `state`는 닫힌 enum이라 값을 더할 수 없고(D20), Hub는 다시 알릴 수 없습니다(D19).
- 받아들이는 단점: 분류하고 싶지 않은 자료가 계속 남습니다. 목록의 필터와 페이지로 완화합니다.

- 강의 녹음 + 판서 사진 → Capture 1개(녹음 세그먼트 + 사진 Attachment). 녹음 화면에서 고른 과목·강의는 `links[]`로 즉시 확정 Relation이 됩니다.
- 학교 행사 공지 PDF → Capture → 추출 Artifact → `create_item(kind=event)` Suggestion → 사용자가 수락하면 Item과 근거 Relation이 생깁니다.
- 장학금 웹 링크 → `url`이 있는 Capture → `web_snapshot` Artifact → 추출 Artifact → `opportunity` Suggestion
- 개인 음성 메모 → Capture → `note`·`task` Suggestion (아직 producer 없음: #8의 Inbox 제안은 음성 메모와 이미지를 읽지 않음)
- 교수자 자료 v2 재배포 → 새 Capture·새 Blob → `supersedes` Relation Suggestion

결정된(수락하거나 기각한) Suggestion은 fingerprint로 기억하므로 재처리해도 다시 열리지 않습니다.

## 5. 상태 — 소유자별 분리 (D1)

| 상태 | 소유자 | 값 |
|---|---|---|
| Capture 봉인 | 클라이언트 로컬 | open, sealed |
| 전송(주인이 아닌 기기만) | 클라이언트 로컬 | pending, uploading, committed, retry_wait, needs_attention, previous_hub |
| ProcessingJob.state | Hub | pending, running, retry_wait, succeeded, failed, blocked, cancelled |
| ProcessingJob.outcome_code | Hub | unsupported, password_required, corrupt, needs_conversion, partial, policy_blocked, budget_blocked, unsafe_input, confirmation_required, not_set_up |
| processing_summary | Hub (계산값) | state별 job 수, blocked_reasons{outcome_code: 수} |
| Suggestion.state | 사용자가 결정, Hub가 기록 | open, accepted, dismissed, superseded |
| progress(task·assignment·opportunity) | 사용자 | inbox, planned, in_progress, blocked, completed, cancelled |

Capture의 "전송"은 저장하지 않고 그 Capture의 `capture.commit` Outbox 행과 Blob 전송 행에서 유도합니다. `previous_hub`는 다른 Hub로 다시 pairing하기 전에 이전 Hub가 받은 Capture입니다. 새 Hub로 다시 보내지 않고, 원본을 두는 동안 남습니다(D25, D37). 주인인 휴대폰에는 전송이 없습니다. 끝난 Capture는 바로 행입니다(D51).

Capture와 Attachment에는 처리 상태 필드가 없습니다. `unsafe_input`은 위험한 구조나 상한을 넘는 입력이며, 세부 사유는 동기화하지 않는 job error에 남깁니다(U3).

## 6. 시간 (D11)

| 타입 | 용도 |
|---|---|
| `instant` (UTC, RFC 3339 `Z`) | 생성·수정·촬영·녹음 등 이미 일어난 일 |
| `local_date` (+ IANA tz) | 종일 일정, 날짜 마감 |
| `local_time_rule` (`HH:MM` + IANA tz + 요일·기간) | course 시간표(`schedule_slots`) 반복. 표시할 때 전개 |

- 사용자 표시 시간대는 Asia/Seoul 하나이고 설정은 없습니다(Hub의 `clock.DISPLAY_ZONE`, D28). instant는 그 시간대의 날짜에 놓이므로 `15:00:00.000Z`는 다음 날이고, local_date는 tz와 상관없이 그 날짜에 놓입니다(D35).
- 마감 원문 표현은 `fields.due_text`에 보존합니다.
- wire의 모든 문자열은 NFC여야 합니다. 아니면 Hub가 `rejected{not_canonical}`로 거부하고 조용히 고치지 않습니다. 원문 보존은 파일명만 합니다(`original_filename_raw`, U2).
- `instant`는 `YYYY-MM-DDTHH:MM:SS.sssZ`(밀리초 3자리), `local_date`는 `{date, tz}`, `local_time_rule`은 `{weekdays(ISO, 월=1), start, end, tz, from_date, until_date}`입니다(E13).
- `local_time_rule`의 전개는 세 언어가 같아야 하므로 참조 함수 `campuslife_contracts.expand_time_rule`과 vector `fixtures/time_rule/expand/`가 정합니다(#10 결정 11, `packages/api-contracts/HARNESS.md`).
  - 요일은 규칙의 `tz`에서 셉니다. `from_date`부터 `until_date`까지 양 끝을 포함합니다.
  - 시계가 건너뛴 벽시계 시각(gap)은 gap 길이만큼 뒤로 밀리고, 두 번 있는 시각(fold)은 첫 번째입니다. 시작만 밀려 끝보다 늦어지면 끝은 그 시작입니다.
  - 시작이나 끝이 `instant`의 연도 범위(0001–9999)를 벗어나는 회차는 뺍니다.
  - 하루가 통째로 빠진 zone에서는 gap 이동 때문에 두 날의 회차가 같은 시작·끝이 될 수 있습니다(Pacific/Apia 2011-12-30). 이런 회차는 하나로 합치고, 결과는 시작 순서입니다.
- 두 `local_date`의 순서(예: `starts_at`과 `ends_at`)는 `tz`를 보지 않고 `date`로 정합니다. 날짜는 그 날짜 칸에 놓이기 때문입니다(규칙 `range_order`).
- `local_time_rule`은 course 시간표에만 저장합니다. 반복 할 일과 반복 행사는 입력 폼이 규칙을 받아 회차마다 개별 Item을 한 번에 만들고, 시리즈로 잇지 않습니다(#10 결정 3). 회차마다 진행 상태와 알림 `instant`가 따로 있습니다.
- 녹음 중 사진은 단조 시계(`elapsedRealtimeNanos`) 기준으로 녹음과 연결합니다(D15).

## 7. 출처 (D13)

- 본문이 있는 Artifact는 `artifact/body` envelope `{v, blocks:[{id, block_type, text?, payload?, refs}]}`이고, ref는 공통 Locator를 가리킵니다. #5가 envelope과 extraction·identify 본문을 정했고 #8이 additive로 넓힙니다(D26). `rendition`처럼 PDF 등 파일 자체가 내용인 Artifact는 envelope을 쓰지 않습니다.
- Locator(`locator/locator`)의 kind는 `pdf_page, slide, doc_path, sheet_range, media_time, image_region, web_snapshot, line_range, archive_member, document, annotation`입니다. `media_time`은 `capture`(Capture 녹음 타임라인)나 `blob`(그 Blob 자신의 타임라인) 가운데 정확히 하나를 앵커로 가지고, extraction 블록의 `media_time`은 `blob` 앵커입니다. `line_range`는 텍스트 파일의 줄 범위(1부터, 양 끝 포함), `archive_member`는 압축 파일 안의 멤버 경로입니다(D33). kind는 Hub가 보내는 쪽에서 열린 값이고, 모르는 kind는 `blob`이 있으면 문서 수준 근거로, 없으면 "근거 위치 모름"으로 표시합니다. 이 계약의 `v`는 1이고, page·slide·shape는 1부터, `block_index`는 0부터 셉니다. `box`는 표시 방향 기준 `[x, y, w, h]`입니다(E17). `annotation`은 쪽의 필기로, 대상 PDF(`blob`)·`page`·`layer`·그때의 `strokes`(sha256)와 선택인 `box`를 가집니다(D42). 모르는 kind도 `blob`(sha256), `capture`(UUID), `box`(정규화 `[x, y, w, h]`(D12·E17), `box_extent` 규칙도 적용)는 타입을 지킵니다. 시트 이름의 31자 한도는 코드 포인트 기준이고, 스프레드시트의 한도는 UTF-16 31단위입니다. `sheet_range`의 `sheet`는 선택이고, 없으면 이름 없는 시트 하나뿐인 구분자 파일(CSV·TSV)의 범위입니다(#6).
- 앵커는 Blob 해시입니다(녹음은 Capture 타임라인, 필기는 레이어 revision).
- LLM은 입력 블록(extraction·ocr·transcript·image_description 본문의 block)을 프롬프트 별칭 `[B:n]`으로만 인용하고, Hub가 별칭을 블록으로 사상·검증해 Locator로 치환합니다(D13, D36).
- 정확한 위치가 없으면 `document`를 쓰고 추정하지 않습니다.

## 8. AI 산출물과 사용자 편집 (D9)

- Artifact는 생성 후 바뀌지 않습니다. 재실행은 새 Artifact를 만듭니다. current는 저장한 포인터가 아니라 규칙입니다: 같은 (subject_ref, artifact_type)의 Artifact 가운데 `(created_at, id)`가 가장 큰 것이고, 각 클라이언트가 이 규칙으로 고릅니다(#8 결정 4, 계약 `fixtures/current`). Hub는 #8 PR2부터 같은 규칙으로 고르고, 그 전의 `current_of`는 기록 순서(rowid)로 고릅니다.
- 사용자가 AI 노트를 고치면 `note` Item으로 fork되고, 이후 편집은 Note의 Mutation입니다.
- Artifact는 기록된 입력으로 재실행할 수 있지만 결과가 같다고 보장하지 않으므로 백업 대상입니다.

## 9. Annotation (D12)

- `AnnotationLayer(target_blob, page_number, author_device)`는 작성자가 하나입니다. 이 셋은 유일하지 않습니다. adopt한 뒤나 충돌에서 둘 다 남긴 뒤에는 한 장치가 한 쪽에 둘 이상 가지므로 레이어는 id로 구별합니다. 화면에서는 같은 (Blob, page)의 레이어를 adopt된 원본만 빼고 겹쳐 그립니다.
- payload: `drawing.pkd`(PencilKit 원본, iPad 편집용) + `strokes.v1.json`(표준, 정규화 좌표, 잉크만). `page_box{w, h, rotation}`은 `strokes.v1.json`에만 있습니다(D42).
- 클라이언트는 레이어를 `layer.save`·`layer.adopt`·`layer.resolve`로만 바꿉니다. 바꿀 수 없는 저장은 `conflict_of`가 있는 형제 레이어가 되고, adopt된 원본은 `adopted_by`를 가진 채 남아 화면에 그리지 않습니다. `conflict_of`는 언제나 형제가 아닌 그리는 레이어를 가리킵니다. 레이어를 쓰는 다른 길은 필기 이월 하나이고, 있는 레이어를 바꾸지 않고 복사본만 더합니다. 규칙 전부는 `packages/api-contracts/HARNESS.md`의 "레이어 op의 적용 규칙"에 있습니다.
- `has_ink`는 Hub가 strokes에서 셉니다. 획을 모두 지운 레이어는 거짓입니다.
- overlay PDF는 Hub가 strokes로 렌더링하는 Artifact입니다. 그리는 레이어 가운데 `has_ink`가 참인 것의 지금 strokes마다 하나이고, 앱은 그것을 쪽 위에 겹쳐 그립니다. 앱이 믿어도 되는 것은 HARNESS "Artifact 본문"의 `overlay`에 있습니다.
- Office·HWP 문서의 필기는 PDF 렌디션 Blob(rendition Artifact의 `content_blob`)에 고정되고, 그 렌디션은 pin됩니다. pin은 저장하는 표시가 아니라, 그리는 레이어 가운데 `has_ink`가 참인 것이 있는 렌디션을 먼저 고르고 지우지 않는다는 규칙입니다(D42).
- 클라이언트가 Attachment에서 여는 자료: `detected_mime`이 PDF면 원본, 아니면 그 Blob의 렌디션이고, `adopted_by`가 없고 `has_ink`가 참인 레이어가 있는 렌디션이 있으면 그 가운데서, 없으면 전부 가운데서 current 규칙(#8 결정 4)으로 고릅니다. 렌디션이 없으면 판별 전(`detected_mime` 없음), 렌디션 대기(Hub 변환기가 렌디션하는 형식), 지원하지 않는 형식으로 나뉩니다(#76 결정 1, 계약 `fixtures/material`과 형식 목록 `fixtures/rendered_media_types`, HARNESS "material vector").

## 10. 동기화와 충돌

- 변경 피드: `GET /v1/changes?since=` → 바뀐 행의 현재 상태와 `hub_id`·`epoch`(D3)
  - 행은 `{entity, id, rev, deleted, data}`입니다. entity는 capture, attachment, item, relation, tag, artifact, suggestion, conflict_record, recall이고, 클라이언트는 모르는 entity의 행을 건너뜁니다(E18).
- 쓰기: `POST /v1/mutations` → 필드 단위 compare-and-set(D18)
- 충돌: 같은 키를 함께 바꾼 경우만 충돌로 판정하고, 진 값은 스칼라든 텍스트 본문이든 ConflictRecord 하나에 모두 보존합니다(D24). last-write-wins는 없습니다.
- 복원·이전 뒤: `GET /v1/changes`와 `POST /v1/mutations`는 기준 epoch(`CampusLife-Epoch`)을 싣습니다. Hub의 epoch과 다르면 Hub가 본문을 읽기 전에 409 `epoch_changed`로 답하고, 클라이언트는 캐시를 비우고 `since=0`부터 받고 보관한 Mutation을 처음 보낸 순서대로 다시 보냅니다(D24). 클라이언트가 보관하고 rejected 목록으로 옮기는 규칙은 MULTI-DEVICE §3.3에 있습니다. 복원은 Hub에 복원 시각(`hub_state.restored_at`)을 남기고, 휴지통은 복원 전에 지운 Item을 복원 뒤 60일(`SENT_RETENTION_DAYS`)이 지날 때까지 만료하지 않습니다. 그 사이 장치가 다시 보내는 restore가 그 Item을 찾아야 하기 때문입니다.

## 11. 검색

- **휴대폰(D57):** 색인과 표가 없습니다. 검색을 열 때 행의 글을 메모리에서 접어(NFC, 전각, 대소문자, 공백) 부분 문자열로 훑습니다. Item의 제목, 본문과 사용자가 적는 칸, 파일 이름, Capture의 글과 주소, 공유받은 글(role `text` 원본의 앞 64 KiB)을 찾고, 그 밖의 원본 안의 글자는 찾지 않습니다. 아래는 Windows Hub의 검색입니다.
- MVP는 SQLite FTS5와 구조화 필터를 씁니다. 한국어 분석기는 한글·CJK 연속 구간을 겹치는 2-gram으로 나눈 뒤 `unicode61`로 색인하는 `hangul-bigram@1`이고, 1글자 질의는 원문을 LIKE로 찾습니다(DECISIONS D27).
- 인덱싱 대상: ContentBlock(extraction 본문의 block), Artifact, Item·Note, 파일명.
- 인덱스는 순수 캐시(`<root>/cache/search.sqlite3`)이므로 백업하지 않고 재구축합니다. Hub의 변경 피드를 cursor로 따라가고, purge 훅이 지운 자료의 문서를 지웁니다(DECISIONS D27 "색인 파일" 절).
- 학기·과목·태그·kind·날짜 필터는 색인에 넣지 않고 질의할 때 메인 DB에서 계산합니다. 공유 Blob은 holder 하나가 닿는 모든 과목의 자료입니다(DECISIONS D27 "필터, 질의, 검색 화면" 절).
- 질문은 검색이 고른 extraction·transcript·lecture_note 블록만 근거로 provider에 보냅니다. 블록마다 그 입력의 정책(min)으로 거르고 gateway의 판정·확인·예산을 거치며(D36 결과), 인용은 그 프롬프트의 블록만 받아들이며, 답은 저장하지 않고 사용자가 고르면 refs를 가진 Note로 만듭니다(DECISIONS D27 "질문" 절).
