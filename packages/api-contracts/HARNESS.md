# 언어별 왕복 하네스 프로토콜

Kotlin(#3)·Swift(#16) 앱 모델이 계약과 같은 JSON을 읽고 쓰는지 검사하는 방법입니다(D17, #20 E8·E9). 각 언어는 아래 입출력 규칙을 따르는 하네스를 만들고, 판정은 이 패키지의 비교기 하나로 합니다. Python 참조 구현은 `tests/test_fixtures.py`가 돌리는 왕복(`json.loads` → `json.dumps` → 비교)입니다.

## 용어

- **schema_id**: `schemas/` 아래 경로에서 `.json`을 뺀 것. 예: `schemas/common/instant.json` → `common/instant`.
- **fixture 종류**(`fixtures/<종류>/<schema_id>/<case>.json`)
  - `valid`: 계약에 맞는 값. 하네스가 **정확히 왕복**해야 합니다.
  - `forward`: 지금 모델이 모르는 필드·kind가 들어 있는 값. 디코더가 **오류 없이** 읽어야 합니다(모르는 것은 무시하고 아는 부분은 읽음, E21).
  - `invalid`: 계약 위반 값과 `<case>.expect.json`(기대 위반 목록). Hub 검증기(`campuslife_contracts.validate`)용이며, 앱 디코더가 거부할 의무는 없습니다.
- **`fixtures/policy/`**: 위 세 종류와 별개인 cloud_policy 해석 vector입니다(아래 "cloud_policy vector"). `fixtures/text_hash/`, `fixtures/time_rule/`, `fixtures/current/`, `fixtures/timeline/`, `fixtures/locator_text/`, `fixtures/inbox/`, `fixtures/material/`, `fixtures/rendered_media_types/`, `fixtures/agenda/`, `fixtures/reminders/`, `fixtures/done/`, `fixtures/srs/`, `fixtures/cards/`도 vector입니다(아래 "from_hash vector", "local_time_rule 전개 vector", "current vector", "timeline vector", "locator_text vector", "inbox vector", "material vector", "agenda vector", "reminder vector", "done vector", "srs vector", "cards vector"). 두 클라이언트 하네스는 `fixtures/` 아래 vector 파일 수와 자기가 돌린 vector 수가 같아야 통과하므로, vector 디렉터리를 더하는 PR은 Python·Kotlin·Swift 구현을 함께 넣습니다.

## 하네스 입출력

하네스는 인자 두 개를 받습니다: fixture 루트(`packages/api-contracts/fixtures`)와 출력 디렉터리 `<out>`.

1. `fixtures/valid/<schema_id>/*.json`을 **모두** 찾습니다. `*.expect.json`은 valid 아래에 없습니다.
2. 각 파일을 UTF-8로 읽어, 그 schema_id에 대응하는 그 언어의 모델 타입으로 디코드합니다.
3. 같은 모델을 다시 JSON으로 인코드해 `<out>/<schema_id>/<같은 파일명>`에 UTF-8로 씁니다(디렉터리는 하네스가 만듭니다).
4. 디코드·인코드에 실패한 fixture는 출력 파일을 쓰지 않습니다. 하네스가 모르는 schema_id도 마찬가지입니다. **출력이 없는 fixture는 비교기가 실패로 판정합니다.** 건너뛰기 목록을 두지 않습니다.
5. `fixtures/forward/<schema_id>/*.json`을 모두 디코드합니다. 하나라도 디코드에 실패하면 하네스가 0이 아닌 종료 코드로 끝납니다. forward 출력은 비교하지 않습니다.

### 인코딩 규칙 (비교기가 보는 것)

| 항목 | 규칙 |
|---|---|
| 정수 | 모든 정수는 int64 범위(`common/int64`)이고 값 그대로 돌아와야 합니다. `mono_ns`처럼 2^53을 넘는 값이 있으므로 double을 거치지 않습니다(`capture/timeline/mono_above_2_pow_53`은 2^53+1, `capture/timeline/int64_max`는 2^63-1). |
| 소수 | 십진 값이 같아야 합니다. `1`과 `1.0`은 같고, float32를 거쳐 `0.1`이 `0.10000000149011612`가 되면 다릅니다. |
| 정수 필드에 소수 표기 | 계약은 `2.0`을 정수로 받지 않습니다(invalid fixture). 인코더도 정수 필드를 `2.0`으로 쓰지 않습니다. |
| 멤버 순서 | 무관. |
| 없음과 `null` | 다릅니다. 원본에 없던 멤버를 `null`로 쓰거나, `null`이던 멤버를 빼면 실패입니다. 선택 필드는 "없음"과 "null"을 구분해 모델링합니다(예: Kotlin `explicitNulls`, Swift `encodeIfPresent`와 `encodeNil`). |
| 문자열 | 코드 포인트 그대로. NFC·NFD 변환, 공백 정리, 대소문자 변경을 하지 않습니다. 이스케이프 형태(`\uac15`와 `강`)는 자유입니다. 예: `original_filename_raw`는 NFD 그대로, `original_filename`은 NFC 그대로 돌아와야 합니다. 비BMP 문자(이모지)도 서로게이트 쌍이 깨지지 않아야 합니다. |
| 모르는 Item kind | `item/item`의 `kind`는 닫힌 enum이 아닙니다. 모르는 kind는 공통 열(title, 날짜, body)만 읽고 `fields`는 해석하지 않습니다(forward `item/item/unknown_kind`). |
| Hub가 보내는 열린 값 | Relation `type`, Attachment `role`, Capture `origin.type`, changes의 `entity`, Artifact `artifact_type`, Artifact 본문 block의 `block_type`, `media_info` payload 트랙의 `type`, extraction 본문 warning의 `code`, lecture_note 본문 warning의 `code`, `processing_summary`의 `blocked_reasons` 키, Locator `kind`, Suggestion `action`, 오류 본문(`common/error`)의 `code`, `strokes.v1` 획의 `ink`(쓴 클라이언트가 정함)는 Hub가 보내는 쪽에서 닫힌 enum이 아닙니다. 스키마에 `x-open: true`로 표시되어 있고 알려진 값은 그 옆 `examples`에 있습니다. 열린 enum의 값은 모두 같은 모양 `^[a-z][a-z_]*$`(소문자로 시작하고 소문자와 `_`만, 숫자 없음)이므로 디코더는 이 규칙 하나로 모르는 값을 받습니다. 모르는 값도 디코드해 그대로 보존하고, 모르는 `entity`의 행은 건너뛰며, 모르는 오류 `code`는 일반 실패로 다룹니다(forward fixture). 클라이언트가 보내는 `capture.commit`·`create`·`patch`에서는 알려진 값만 씁니다. 다른 곳의 `examples`는 설명일 뿐입니다. |
| processing_summary·refs | Capture·Attachment·Item 행의 `processing_summary`와 note·flashcard의 `fields.refs`(`common/evidence_refs`)는 클라이언트가 해석하지 않는 JSON으로 받아 그대로 보존합니다(#8). refs는 클라이언트가 보낼 때 닫힙니다: create의 `data.fields.refs`와 patch·conflict.resolve의 `fields.refs` `to`는 ref의 `key`·`locators`와 Locator kind별 멤버만 받습니다. `from`은 Hub가 보낸 값이라 열려 있습니다. |
| 글의 출처 | note의 `fields.input_artifacts`는 저장한 답을 쓸 때 모델에 보낸 Artifact 전부이고, 인용했는지와 상관없습니다(#226, D41). 근거(`refs`)와 다릅니다. **`refs`를 보내는 클라이언트는 그 글의 출처 Artifact도 함께 보냅니다**: fork면 `forked_from_artifact`, 여럿으로 쓴 글이면 `input_artifacts`. Hub는 purge 뒤에 늦게 온 create를 이 둘로만 알아보고 `evidence_purged_at`을 찍습니다. 클라이언트는 Item을 고칠 때 바꾼 키만 patch로 보내므로, 모르는 field는 그대로 남습니다. |
| Mutation 결과 | 멤버마다 나타나는 `result`가 정해져 있습니다: `reason`은 rejected, `original`은 duplicate, `missing_blobs`는 retry, `conflicted_fields`는 conflict, `applied_fields`는 applied·conflict, `conflict_record_ids`는 conflict와 rejected{deleted}. 없는 멤버를 `null`로 쓰면 다른 값이 됩니다. |
| Locator·Suggestion | Locator(`locator/locator`)의 `kind`와 Suggestion의 `action`은 Hub가 보내는 열린 값입니다. 알려진 값은 갈래(`$defs/known`의 판별 union)로 검사하고, `^[a-z][a-z_]*$`인 모르는 값은 멤버째 보존합니다(forward fixture `kind_unknown`, `action_unknown`). Locator `v`는 1 이상이고 늘 수 있습니다. 모르는 kind도 `blob`(sha256 문자열), `capture`(UUID 문자열), `box`(정규화 `[x, y, w, h]`(D12·E17), `box_extent` 규칙도 적용)는 타입을 지키므로 `blob`을 문자열로 읽어도 됩니다. 클라이언트 규칙: 모르는 kind는 `blob`이 있으면 그 원본의 문서 수준 근거로, 없으면 "근거 위치 모름"으로 표시합니다. 모르는 action은 표시만 하고 수락할 수 없게 합니다. Suggestion `proposed`는 action에 따라 Item create의 data, `{entity, id, set}`, Relation, `{from, to}`(PDF Blob 둘, 아래 "필기 이월") 모양이며 안쪽도 열려 있습니다. 예외로 patch_item의 `set` 키는 같은 계약의 열 이름이라 열려 있지 않습니다(새 열을 제안하는 patch는 계약 버전이 같은 Hub만 보내며, `tests/test_open_closed.py`의 `FREE_FORM_IN_FEED`가 이 자리를 열림 시험에서 면제합니다). Relation `locators`는 Hub만 쓰고, 규칙 `locator_anchor`는 모르는 Relation type의 locators를 막지 않습니다(알려진 type은 Relation `type`의 `examples`로 판정합니다. `x-open` 필드의 `examples`는 문서용이 아니라 알려진 값 목록(규범)이고 규칙 `locator_anchor`·`set_type`이 읽으며, 목록을 바꾸면 규칙 판정이 함께 바뀌고 fixture와 변이 시험이 고정합니다). `media_time`은 `capture`나 `blob` 가운데 정확히 하나를 앵커로 가집니다(D33). `capture`이면 Capture 녹음 타임라인(D15)이고, `blob`이면 그 Blob 자신의 타임라인(오디오·비디오 파일의 시각, 자막 파일이 큐에 적은 시각)을 처음부터 잰 것입니다. 둘 다 있거나 둘 다 없으면 계약 위반입니다(invalid `media_time_with_both_anchors`·`media_time_without_anchor`). `line_range`는 텍스트 파일의 줄 범위 `start_line`–`end_line`(양 끝 포함)이고, 줄은 디코드한 텍스트에서 1부터 세며 LF·CR LF·CR만 줄을 끝냅니다. `str.splitlines`, Hub의 `document.LINE_BREAK`, Swift `.newlines`는 이 정의가 아닙니다. 그것들은 VT·FF·U+001C–U+001E·U+0085·U+2028·U+2029에서도 끊습니다. `archive_member`는 압축 파일(`blob`) 안의 멤버이고, `member`는 경로(`/`로 폴더를 나눔)를 바깥 압축 파일부터 차례로 담은 배열입니다. 각 경로는 Hub가 디코드한 이름을 NFC로 바꾸고 제어 문자(U+0000–U+001F, U+007F–U+009F)를 U+FFFD로 바꾼 것이고, 스키마가 제어 문자를 거부합니다. 한 압축 파일 안에서 두 멤버의 경로가 같은 일은 없습니다(같아지면 Hub가 그 파일을 `unsafe_input`으로 끝냄). `..`, 절대 경로, 드라이브 문자도 없습니다. 멤버 안의 위치는 아직 없고 나중에 멤버로 더해집니다. 클라이언트는 이 두 kind를 모르면 다른 모르는 kind처럼 문서 수준 근거로 보여 줍니다. `sheet_range`의 `sheet`는 선택 멤버입니다. 없으면 이름 없는 시트 하나뿐인 구분자 파일(CSV·TSV)의 범위이고, 클라이언트는 시트 이름 없이 `a1`만 보여 줍니다. 있으면 빈 문자열이 아닙니다. 클라이언트가 보내는 쪽에 Locator가 들어가면 닫힌 view `locator/locator#/$defs/input`(알려진 kind, `v` = 1)을 씁니다. 이 view는 `kind`와 `v`만 닫으므로 멤버는 Locator를 싣는 입력 스키마가 닫습니다. |
| 시각 문자열 | `instant`는 `YYYY-MM-DDTHH:MM:SS.sssZ` 문자열 그대로 돌아와야 합니다. 날짜 타입으로 바꿔 담는다면 밀리초 3자리 형식으로 다시 써야 합니다. |
| JSON 형식 | 엄격한 JSON: UTF-8, BOM 없음, 중복 멤버 없음, `NaN`/`Infinity` 없음, 짝 없는 서로게이트 이스케이프(`\ud800`) 없음. |

## 비교기

```sh
cd packages/api-contracts
uv sync --frozen
uv run campuslife-contracts compare fixtures/valid <out>
```

- `fixtures/valid` 아래 모든 `*.json`에 대해 `<out>`의 같은 상대 경로 파일을 읽어 JSON 값으로 비교합니다. `<out>`에만 있는 파일은 무시합니다.
- 같음의 정의는 `campuslife_contracts.canonical_json(value) -> bytes`입니다: 멤버를 코드 포인트 순으로 정렬하고 공백 없이 UTF-8로 쓰며, 숫자는 십진 값 기준 정규형(`1`과 `1.0`, `0`과 `-0`이 같음. 단 아래 정수 자리 검사가 따로 있음), 문자열은 코드 포인트 그대로, 없음과 `null`은 다릅니다. 두 파일의 정규 바이트가 같으면 통과이고, 다르면 비교기가 다른 위치를 찾아 보고합니다. Hub도 같은 함수로 `id_reuse`의 "같은 내용"을 판정합니다.
- 값이 모두 같으면 비교기는 출력을 Hub와 같은 판정기(`Contract.validate`)로도 검사합니다. 스키마는 `fixtures/valid/<schema_id>/`의 `<schema_id>`입니다. 소수점이나 지수로 쓴 숫자(`0.0`, `1E0`, `1.0e0`)는 `json.loads`처럼 float로, 그 밖의 숫자는 int로 넘기므로, 스키마의 `type: integer` 자리(`x-int64-text` 문자열 제외)와 규칙 키워드가 정하는 정수 자리(patch `set`의 `to`·`from` 등)에 그렇게 쓰면 같은 값이어도 불일치입니다. Hub가 그런 요청을 `invalid_request`로 거부하기 때문입니다. `type: number` 자리(`credits: 2.5`, `box`)는 어떤 표기든 값만 봅니다. `suggestion.accept`의 `edits."fields.<key>"`처럼 Hub의 applier가 Suggestion을 보고서야 타입을 정하는 자리는 contract가 판정하지 못하므로 이 검사 밖입니다.
- 이 검사는 EXPECTED_DIR가 contract의 `fixtures/valid` 또는 그 아래 디렉터리일 때 켜집니다(심볼릭 링크와 `.`도 실제 경로로 찾습니다). 못 찾으면 꺼지고 표준 오류에 `integer spelling check off: <이유>` 한 줄을 냅니다(종료 코드는 그대로). schema 파일이 깨졌으면 종료 코드 2입니다.
- 종료 코드: `0` 모두 같음, `1` 불일치 있음(깨졌거나 너무 깊이 중첩된 **출력** 파일 포함), `2` 사용법 오류(디렉터리 없음, `fixtures/valid`에 `*.json`이 하나도 없음, 깨졌거나 너무 깊이 중첩된 **golden** 파일).
- 불일치는 표준 출력에 한 줄씩 나옵니다.
  - `common/instant/utc_millis.json: missing output`
  - `common/box/inner.json#/0: expected 0.1, got 0.10000000149011612`
  - `common/error/id_reuse.json#/details: unexpected member object of 0`
  - `common/error/id_reuse.json: not strict JSON: duplicate member 'code'`
  - `item/item/course.json#/rev: violates the contract: /rev type (written as 1.7e1)`
- 위치는 JSON Pointer(RFC 6901)입니다.

## cloud_policy vector (A6)

클라이언트는 `capture.commit`을 만들 때 Attachment의 `cloud_policy`를 정하고, Hub는 provider 호출마다 입력 정책의 최솟값을 씁니다(D8). 두 계산이 언어마다 같도록 vector를 둡니다. 정책 순서는 `blocked < local_only < cloud_allowed`입니다.

- `fixtures/policy/resolve/*.json`: `{"explicit": p|null, "course_default": p|null, "global_default": p, "expected": p}`. 결과는 `explicit`가 있으면 그것, 없으면 과목의 `default_cloud_policy`, 그것도 없으면 `global_default`입니다(기본 설정값은 `local_only`). 명시값은 과목 기본보다 느슨해도 그대로 씁니다.
- `fixtures/policy/min/*.json`: `{"policies": [p, ...], "expected": p}`. 결과는 가장 제한적인 정책입니다. `policies`는 비어 있지 않습니다. 입력이 없는 호출은 없으므로 빈 목록은 오류입니다.
- Python 참조 함수: `campuslife_contracts.resolve_cloud_policy(explicit, course_default, global_default)`, `campuslife_contracts.effective_cloud_policy(policies)`. 모르는 값은 `ValueError`입니다.
- 하네스는 모든 vector에 대해 그 언어의 함수를 호출하고, 결과가 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다. 출력 파일은 쓰지 않습니다.

## from_hash vector (E11)

`x-text` 열(Item `body`)을 patch할 때 `from` 대신 `from_hash`를 보냅니다. 값은 텍스트를 NFC로 정규화하고 줄바꿈 CRLF·CR을 LF로 바꾼 뒤 UTF-8 바이트의 sha256을 소문자 hex로 쓴 것입니다. 언어마다 값이 다르면 Hub가 모든 patch를 충돌로 판정하므로 vector를 둡니다.

- `fixtures/text_hash/*.json`: `{"text": "...", "hash": "<소문자 hex 64자>"}`. CRLF, CR, 섞인 줄바꿈, LF 뒤의 CR, NFD, 결합 문자, 조합 제외 문자(U+0958), 단일자(U+212B), 비BMP 문자, 빈 문자열을 담습니다. 같은 텍스트의 변형(`lf`·`crlf`·`cr`·`mixed_line_endings`, `nfc`·`nfd` 등)은 같은 해시입니다. 정규화는 NFKC가 아니라 NFC이므로 `ligature_fi`(U+FB01)는 `fi`와 다르고, U+2028과 NEL(U+0085)은 줄바꿈으로 바꾸지 않습니다.
- 빈 문자열 `""`도 텍스트이므로 sha256("") = `e3b0c442…b855`로 해시합니다. `null`은 "열이 없음"만 뜻하고 해시하지 않습니다. 열이 없던 상태의 patch는 `from_hash: null`을 그대로 보냅니다.
- Python 참조 함수: `campuslife_contracts.text_hash(text)`. 문자열이 아니면 `TypeError`입니다.
- 하네스는 모든 vector에 대해 그 언어의 함수를 호출하고, 결과가 `hash`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

## local_time_rule 전개 vector (#10)

시간표 슬롯(`course.fields.schedule_slots[]`의 `local_time_rule`)은 클라이언트가 표시할 때 회차로 전개합니다(D11). 언어마다 회차가 다르면 같은 시간표가 기기마다 다르게 보이므로 vector를 둡니다.

- `fixtures/time_rule/expand/*.json`: `{"rule": <local_time_rule>, "occurrences": [{"start": <instant>, "end": <instant>}, ...]}`. `rule`은 계약에 맞는 값이고 `occurrences`는 시작 순서입니다.
- 의미:
  - 회차의 날은 `from_date`부터 `until_date`까지(양 끝 포함) 가운데, 규칙의 `tz`에서 센 ISO 요일이 `weekdays`에 있는 날입니다.
  - 그날 `tz`의 벽시계 `start`·`end`를 UTC로 바꿉니다. 시계가 건너뛴 시각(gap)은 바뀌기 전 offset으로 읽어 gap 길이만큼 뒤로 밀리고(America/New_York 2026-03-08의 02:30은 03:30 EDT), 두 번 있는 시각(fold)은 첫 번째입니다(2026-11-01의 01:30은 EDT). Java `ZonedDateTime.of`가 이렇게 읽습니다.
  - 벽시계가 가리키는 순간은 "UTC→현지로 되읽었을 때 같은 벽시계가 나오는 순간"입니다. fold 0과 fold 1 가운데 되읽기가 맞는 첫 번째를 고르고, 둘 다 맞으면(fold) fold 0, 둘 다 맞지 않으면(gap) 바뀌기 전 offset입니다. 참조 구현은 판독 라이브러리의 현지→UTC 계산을 믿지 않고 이 되읽기로 확인합니다(America/Nuuk 2023-10-28 23:15는 01:15Z). 이 경우는 CPython이 isdst만 바뀌는 전이를 현지→UTC로 어긋나게 읽을 수 있어서 판독기마다 다르므로 vector가 아니라 Python 단위 시험(`test_time_rule.py`)으로 지킵니다.
  - 시작만 gap에 걸려 끝보다 늦어지면 끝은 그 시작입니다(vector `end_before_the_moved_start`).
  - 시작이나 끝이 `instant`의 연도 0001–9999를 벗어나면 그 회차를 뺍니다(`beyond_instant_years`, `beyond_instant_years_at_the_end`).
  - 시작과 끝이 같은 회차는 하나로 합칩니다. 하루가 통째로 빠진 zone에서 gap 이동으로 두 날의 회차가 겹치는 경우입니다(`a_skipped_day_does_not_double_an_occurrence`, Pacific/Apia 2011-12-30). `occurrences`는 시작 순서이고 중복이 없습니다.
- 시간대 자료는 IANA tz database입니다. vector는 규칙이 오래 바뀌지 않은 시각(2026년 America/New_York, 1987년 Asia/Seoul의 서머타임)만 씁니다.
- Python 참조 함수: `campuslife_contracts.expand_time_rule(rule) -> [{"start", "end"}]`. 계약에 맞는 규칙만 받습니다.
- 하네스는 모든 vector에 대해 그 언어의 함수를 호출하고, 결과가 `occurrences`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다. Kotlin은 #3, Swift는 #16이 이 vector로 검증합니다.

## current vector (#8)

Artifact를 다시 만들면 같은 (subject_ref, artifact_type)에 Artifact가 여럿 생깁니다(D9). 어느 것이 지금 것(current)인지 가리키는 멤버나 포인터는 없고, 각 클라이언트가 같은 규칙으로 고릅니다(#8 결정 4). Hub는 #8 PR2부터 같은 규칙으로 고릅니다. 언어마다 고른 것이 다르면 기기마다 다른 노트·전사를 보이므로 vector를 둡니다.

- 규칙: 그 subject_ref와 artifact_type의 Artifact 가운데 `(created_at, id)`가 가장 큰 것입니다. 없으면 null입니다. purge된 Artifact는 tombstone으로 이미 지워져 후보가 아닙니다. `created_at`은 고정 형식(`YYYY-MM-DDTHH:MM:SS.sssZ`)이고 id는 소문자 hex이므로 둘 다 문자열로 비교합니다. id를 UUID 값(부호 있는 정수 둘)으로 비교하면 안 됩니다. Hub는 같은 (subject_ref, artifact_type)의 직전 `created_at`보다 1 ms 이상 늦게 기록하므로(#8 PR2) 시계가 뒤로 가도 기록 순서와 같습니다.
- `fixtures/current/pick/*.json`: `{"artifacts": [<artifact/artifact>, ...], "subject_ref": <entity_ref>, "artifact_type": <name>, "expected": <id>|null}`. `artifacts`는 계약에 맞는 행이고 id가 겹치지 않습니다. 같은 시각이면 id가 큰 것(`same_instant_larger_id`, 최상위 비트를 사이에 둔 `same_instant_id_past_the_top_bit`), 1 ms라도 늦은 것이 id보다 앞섬(`later_instant_beats_larger_id`), 다른 subject·type은 후보가 아님(`other_subjects_and_types`), 후보가 없음(`none_of_the_type`)을 담습니다.
- Python 참조 함수: `campuslife_contracts.current_artifact(artifacts, subject_ref, artifact_type) -> artifact | None`. Kotlin은 `currentArtifact`, Swift는 `currentArtifact`이고, 두 앱은 Artifact를 받은 JSON 그대로 두므로 JSON 객체를 받습니다.
- 하네스는 모든 vector에 대해 고른 Artifact의 `id`(없으면 null)가 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

## timeline vector (#8)

전사는 세그먼트(`audio_segment` Blob)마다 저장하고 근거도 그 Blob 앵커 `media_time`입니다(#8 결정 2). 노트가 녹음 전체의 자리를 인용할 때는 Capture `timeline`으로 Capture 앵커 `media_time`(세그먼트를 seq 순서로 이은 녹음의 위치, D15)을 계산합니다. 사진의 셔터 시각(`captured_mono_ns`)도 같은 방법으로 녹음 위치가 됩니다(#8 결정 14). 언어마다 위치가 다르면 근거 재생이 어긋나므로 vector를 둡니다.

- 세 함수 모두 events를 `mono_ns` 순서로 읽습니다(안정 정렬: 같은 `mono_ns`끼리는 적힌 순서). 적힌 순서가 시계 순서와 달라도 답이 같습니다(`segment_starts`·`position`의 `events_listed_out_of_order`).
- `segment_starts(timeline, segments)`: 세그먼트마다 녹음에서 시작하는 위치(ms)를 seq 순서로 냅니다. 첫 세그먼트는 `segment_open`이 있든 없든 0입니다. 그 뒤는 0보다 큰 `segment_open`의 `media_pos_ms`를 시계 순서대로 쓰고, 직전 시작과 같은 위치의 open은 더하지 않습니다(`an_open_repeated_at_the_same_place`). 시작의 수가 `segments`(그 Capture의 `audio_segment` 수)와 다르면 null입니다.
- `position(timeline, mono_ns)`: 단조 시계 `mono_ns`의 녹음 위치(ms, 1 ms 미만은 버림: `part_of_a_millisecond`)입니다. 두 event 사이에서는 앞 event의 `media_pos_ms`부터 시계와 같은 속도로 흐르되 뒤 event의 `media_pos_ms`를 넘지 않습니다. 그래서 일시정지 동안은 멈춰 있고, 통화 중단(`interrupted`) 동안은 흐릅니다. 첫 event와 마지막 event에서는 위치가 있고(`at_the_first_event`, `at_the_last_event`), 그 앞이나 뒤는 null입니다.
- `capture_ms(timeline, segments, seq, local_ms)`: seq 세그먼트 안의 `local_ms`가 녹음에서 놓이는 위치, 곧 `segment_starts[seq] + local_ms`입니다. 시작이 없으면(`segment_starts`가 null이거나 seq가 범위 밖) null입니다. 합이 int64를 넘어도 null입니다(`past_int64`). 언어마다 bignum, 음수로 감김, trap으로 갈리지 않게 하려는 것입니다.
- `mono_ns`가 timeline과 같은 boot의 값인지는 함수가 알 수 없습니다. 부팅마다 시계가 다시 시작하므로 호출자(#8 PR3 planner)가 `boot_id`로 확인한 뒤 부릅니다.
- `fixtures/timeline/segment_starts/*.json`: `{"timeline", "segments", "expected": [ms, ...]|null}`. `fixtures/timeline/position/*.json`: `{"timeline", "mono_ns", "expected": ms|null}`. `fixtures/timeline/capture_ms/*.json`: `{"timeline", "segments", "seq", "local_ms", "expected": ms|null}`. `timeline`은 계약에 맞는 `capture/timeline`이고 정수는 0 이상의 int64입니다. Android 녹음기처럼 첫 세그먼트를 0의 `segment_open`으로 여는 timeline과, commit fixture처럼 첫 open이 없는 timeline을 함께 담고, `mono_ns`가 2^53을 넘는 경우(`mono_above_2_pow_53`)도 담습니다.
- Python 참조 함수: `campuslife_contracts.segment_starts`, `position_at`, `capture_ms`. Kotlin은 `Timeline.segmentStarts`·`positionAt`·`captureMs`, Swift는 `Timeline.segmentStarts(segments:)`·`position(atMonoNs:)`·`captureMs(segments:seq:localMs:)`입니다.
- 하네스는 모든 vector에 대해 결과가 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

## locator_text vector (#64)

근거(Suggestion evidence, Relation locators)는 Locator를 사람이 읽는 글로 보입니다(#9 결정 10). 같은 Locator가 기기마다 다른 자리로 읽히지 않도록 규칙을 vector로 둡니다(#64 결정 6).

- `fixtures/locator_text/*.json`: `{"locator": <locator/locator>, "text": "<글>"}`. `locator`는 계약에 맞는 값이고 `text`는 비어 있지 않습니다.
- 규칙(kind별):
  - `pdf_page`: `p.<page>`, `box`가 있으면 뒤에 `, part of the page`.
  - `slide`: `slide <slide>`, `shape`가 있으면 뒤에 `, shape <shape>`.
  - `doc_path`: 문단 `¶<block_index + 1>`. `heading_path`가 비어 있지 않으면 `§ ` + 제목들을 ` › `로 이은 것 + 공백 + 문단입니다.
  - `sheet_range`: `sheet`가 있으면 `<sheet>!<a1>`, 없으면 `a1`.
  - `media_time`: 시작과 끝을 각각 `HH:MM:SS`(1초 미만은 버림, 시는 두 자리 이상)로 쓰고, 둘이 같은 글이면 하나만, 다르면 `<시작>–<끝>`(U+2013)입니다(`media_time_within_one_second`, `media_time_past_99_hours`).
  - `image_region`: `part of the image`. `web_snapshot`: `url`, `anchor`가 있으면 `#<anchor>`를 붙임.
  - `line_range`: 한 줄이면 `L<start_line>`, 아니면 `L<start_line>–<end_line>`.
  - `archive_member`: `member`를 ` › `로 이은 것. `document`: `the whole file`.
  - 모르는 kind: `a place of kind <kind> this Hub cannot show`. `blob`이 있으면 화면이 그 원본을 옆에 보입니다(위 "Locator·Suggestion").
  - `v`와 모르는 멤버는 글에 쓰지 않습니다(`a_later_version_of_a_known_kind`).
- 영어 단어(`p.`, `part of the page`, `slide`, `shape`, `¶`, `L`, `part of the image`, `the whole file`, 모르는 kind의 문장)는 Hub 화면의 것입니다. 클라이언트는 화면 단어를 인자로 받는 함수(Kotlin `Locator.text(LocatorWords)`, Swift `Locator.text(_:)`)로 구현하고, 하네스는 Hub의 영어 단어를 넘겨 vector와 비교합니다. 규칙이 정하는 것은 단어 밖의 글입니다: `§`, ` › `, `!`, `#`, 시트·URL·경로·제목 같은 Locator의 문자열(코드 포인트 그대로), `media_time`의 `HH:MM:SS`와 그 사이의 `–`. 쪽·슬라이드·도형·문단·줄 번호는 규칙이 단어 함수에 정수로 넘기고, 그 숫자를 어떤 모양으로 쓸지와 `line_range`의 두 번호 사이 글(Hub는 `–`)은 단어 함수가 정합니다. 문단 번호는 `block_index + 1`이라 2^63까지 가므로 int64를 넘지 않게 셉니다(`doc_path_largest_block_index`; Kotlin `ULong`, Swift `UInt64`).
- Python 참조 구현은 Hub의 `campuslife_hub.review_admin.locator_text`이고, Hub 시험(`tests/test_review_admin.py`)이 모든 vector로 검사합니다. 이 패키지는 vector 모양과 입력을 검사합니다(`campuslife_contracts.review_vectors`).
- 하네스는 모든 vector에 대해 결과가 `text`와 코드 포인트 단위로 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다. Swift `String ==`처럼 정규 등가로 비교하지 않습니다. Locator의 문자열은 계약 규칙 `nfc`로 NFC만 받으므로 NFD 입력 vector는 둘 수 없고, `doc_path_precomposed_heading`이 NFD로 풀리는 글자(é, 한글)를 담습니다. Hub는 글을 정규화하지 않습니다.

## inbox vector (#64)

Inbox는 저장하지 않고 계산합니다: 열린 Suggestion과 미분류 Capture입니다(#9 결정 1, DOMAIN-MODEL §4). 클라이언트는 entity_cache 행에서 Hub와 같은 목록을 계산해야 하므로 vector를 둡니다(#64 결정 6·7).

- `fixtures/inbox/*.json`: `{"rows": [{"entity", "id", "rev", "data"}, ...], "suggestions": [<id>, ...], "captures": [<id>, ...]}`. `rows`는 캐시가 가진 행입니다: `data`는 그 entity의 계약 행(`suggestion`, `capture`, `attachment`, `relation`, `item`), `id`는 `data`의 id, (entity, id)마다 한 행, `rev`는 0 이상의 정수이고 행마다 다릅니다. `suggestions`와 `captures`는 그 entity의 행을 한 번씩 가리킵니다.
- 규칙:
  - `suggestions`: `state`가 `open`인 Suggestion을 rev가 큰 것부터. 모르는 action도 열려 있으면 들어갑니다(화면은 기각만 받음).
  - `captures`: 어떤 Relation도 양 끝(`from`, `to`) 가운데 하나에 그 Capture(`capture:<id>`), 그 Capture의 Attachment(`attachment:<id>`), 그 Attachment의 Blob(`blob:<sha256>`)을 갖지 않는 Capture를 rev가 큰 것부터. Relation type은 보지 않습니다. 그래서 두 Blob 사이의 Relation도 분류하고, 다른 Capture와 나눈 Blob에 닿는 Relation은 두 Capture를 함께 분류합니다(D2).
  - 다른 entity의 행과 모르는 entity의 행은 보지 않습니다.
- 화면은 부분마다 앞 200개(Hub `INBOX_ROWS`)를 그립니다. vector는 자르지 않은 목록을 담습니다.
- Python 참조 구현은 Hub의 `campuslife_hub.inbox.compute`입니다. Hub 시험(`tests/test_inbox.py`)은 rows를 rev 순서로 저장해 Hub가 매기는 rev의 순서를 vector와 같게 하고 비교합니다.
- Kotlin은 `Inbox.of(rows)`(`CachedEntity`), Swift는 `Inbox(rows:)`(`CachedEntity`)입니다. 하네스는 모든 vector에 대해 두 목록의 id가 vector와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

## material vector (#76)

클라이언트는 Office·HWP 원본을 직접 렌더링하지 않고, PDF 원본이나 Hub가 만든 렌디션 PDF를 엽니다(FILE-INGESTION §5). Attachment 하나에 무엇을 여는지가 기기마다 다르면 같은 자료가 iPad와 Android에서 다르게 열리므로 vector를 둡니다(#76 결정 1).

- `fixtures/material/*.json`: `{"attachment": <capture/attachment>, "artifacts": [<artifact/artifact>, ...], "layers": [<annotation_layer/annotation_layer>, ...], "expected": {"material": <이름>, "blob": <sha256>}}`. `artifacts`와 `layers`는 계약에 맞는 행이고 각각 id가 겹치지 않습니다. `layers`는 클라이언트가 가진 레이어 행 전부이고, tombstone이 된 레이어는 행이 없으므로 들어가지 않습니다. `blob`은 Blob을 여는 `original`·`rendition`에만 있습니다.
- 규칙(위에서부터 처음 맞는 것):
  1. `detected_mime`이 `application/pdf`면 `original`이고, `blob`은 Attachment의 `blob_sha256`입니다. 렌디션이 있어도 원본입니다(`a_pdf_opens_itself_beside_a_rendition`).
  2. 그 Blob의 렌디션, 곧 subject_ref `blob:<blob_sha256>`·artifact_type `rendition`인 Artifact가 있으면 `rendition`이고, `blob`은 고른 것의 `content_blob`입니다. 그 가운데 필기가 있는 것, 곧 `target_blob_sha256`이 그 `content_blob`이고 `has_ink`가 참이고 `adopted_by`가 없는 레이어가 있는 것이 하나라도 있으면 그것들 가운데서, 없으면 전부 가운데서 current(위 "current vector")를 고릅니다(#17 결정 4·14). 변환기가 바뀌어 새 렌디션이 와도 옛 렌디션에 쓴 필기가 보이게 하기 위해서입니다(`a_rendition_written_on_opens_over_a_newer_one`). 획을 모두 지운 레이어는 렌디션을 붙잡지 않고(`an_erased_layer_does_not_hold_a_rendition`), 다시 쓰면 붙잡습니다(`a_layer_written_again_holds_its_rendition`). 형제 레이어(`conflict_of`)도 똑같이 셉니다. adopt된 원본(`adopted_by`)은 세지 않습니다(`an_adopted_layer_holds_nothing`): 복사본이 같은 Blob에 있어 대신 붙잡고(`the_copy_of_an_adopted_layer_holds_its_rendition`), 복사본에서 획을 모두 지우면 놓습니다(`an_adopted_layer_erased_in_its_copy_holds_nothing`). 형식은 보지 않습니다. 더 새 Hub가 더 많은 형식을 렌디션할 수 있기 때문입니다(`a_rendition_of_a_type_this_build_does_not_render`, `a_rendition_opens_before_the_type_is_known`). 렌디션 사이의 순서는 current vector가 맡고 여기서 다시 다루지 않습니다.
  3. `detected_mime`이 없으면 `identifying`입니다. `declared_mime`은 보낸 쪽의 말이라 보지 않습니다(`a_declared_pdf_is_identifying`).
  4. `detected_mime`이 Hub 변환기가 렌디션하는 형식이면 `no_rendition`입니다: DOCX, PPTX, XLSX(`application/vnd.openxmlformats-officedocument.{wordprocessingml.document, presentationml.presentation, spreadsheetml.sheet}`), DOC(`application/msword`), PPT(`application/vnd.ms-powerpoint`), XLS(`application/vnd.ms-excel`), HWP(`application/x-hwp`), HWPX(`application/hwp+zip`). 형식마다 vector가 하나씩 있습니다(`no_rendition_of_<형식>_yet`). 목록 자체는 `fixtures/rendered_media_types/converters.json` 하나에 둡니다(아래).
  5. 그 밖은 `unsupported`입니다(`an_image_is_unsupported`, `unknown_bytes_are_unsupported`, `an_archive_is_unsupported`).
- 렌디션이 없는 이유(job이 blocked·failed인지, 변환기가 없는지)는 이 규칙이 말하지 않습니다. #8의 `processing_summary`가 맡습니다.
- Python 참조 함수: `campuslife_contracts.material(attachment, artifacts, layers) -> {"material", "blob"?}`, 형식 목록은 `campuslife_contracts.material.RENDERED_MEDIA_TYPES`. Kotlin은 `Material.of(attachment, artifacts, layers)`(`sealed Material`: `Original`, `Rendition`, `NoRendition`, `Unsupported`, `Identifying`), Swift는 `Material.of(_:artifacts:layers:)`이고, 두 앱은 Artifact를 받은 JSON 그대로 두므로 JSON 객체를 받습니다. `layers`는 typed `AnnotationLayer`이고 기본값이 없습니다. 레이어를 아직 읽지 않는 화면은 빈 목록을 적어 넘기고 전처럼 current를 엽니다. 기본값이 있으면 호출 자리 하나를 빠뜨려도 컴파일되고 필기가 가려집니다. Kotlin은 고른 렌디션을 typed `Artifact`로 읽습니다.
- 하네스는 모든 vector에 대해 결과의 `material`과 `blob`이 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.
- `fixtures/rendered_media_types/converters.json`: `{"types": [<detected_mime>, ...]}`, 위 4번의 형식 목록입니다. 정렬돼 있고 겹치지 않습니다. 세 언어는 각자 상수로 목록을 들고(Python `RENDERED_MEDIA_TYPES`, Kotlin `Material.RENDERED_MEDIA_TYPES`, Swift `Material.renderedMediaTypes`), 하네스가 그 상수와 이 파일이 같은 집합인지 봅니다. 그래서 한 언어에만 형식을 더하거나 빼면 그 언어의 시험이 실패합니다. Hub 시험(`test_extractors.py`)은 soffice와 H2Orestart를 찾은 probe로 `default_registry`를 부르고, 그것이 `build_registry`에 넘긴 추출기 가운데 `kind == "render"`인 것의 입력 형식이 Python 상수와 같은지 봅니다. 그래서 레지스트리에 변환기를 더하면 그 형식도 목록에 있어야 합니다.

## agenda vector (#117)

모바일 "할 일" 화면은 Hub Planner처럼 Item의 날짜를 Asia/Seoul의 날짜에 놓습니다(#117 결정 2·3, D35). 언어마다 놓는 날이 다르면 같은 마감이 기기마다 다른 날에 보이므로 vector를 둡니다.

- `fixtures/agenda/entries/*.json`: `{"items": [<item/item>, ...], "window": {"first", "last"}, "entries": [{"id", "role", "first", "last"}, ...]}`. `items`는 계약에 맞는 Item이고 id가 겹치지 않으며 course는 없습니다. course의 수업(CLASS)은 시간표 전개(위 "local_time_rule 전개 vector")가 맡습니다. `window`는 닫힌 날짜 범위(`YYYY-MM-DD`, first ≤ last)입니다. `entries`는 그 창에 놓이는 Item의 날짜를 순서대로 담습니다.
- entry: `id`는 Item, `role`은 `due`(due_at), `happens`(starts_at, ends_at이 있으면 거기까지), `opens`(opportunity의 starts_at, 접수 시작), `session`(lecture_session의 `fields.date`, 종일)입니다. `first`는 첫 날, `last`는 날짜에 끝(ends_at)이 있을 때의 마지막 날이고 끝이 없으면 null입니다(그날 하루). 한 Item에 역할마다 entry가 하나입니다.
- 규칙:
  - instant는 Asia/Seoul에서 그 순간의 날짜입니다. 15:00:00.000Z는 다음 날이고(`midnight_in_seoul_is_the_next_day`), 시간대 자료를 따르므로 1987년 서머타임에는 14:30Z가 다음 날입니다(`seoul_summer_time_moves_the_day`).
  - local_date는 tz와 상관없이 그 날짜입니다(`a_local_date_on_its_own_date_whatever_its_zone`). 종일 끝은 그날을 포함합니다.
  - 시각 일정의 끝이 Seoul의 00:00과 정확히 같고 시작보다 뒤이면 마지막 날은 그 전날입니다(`a_time_ending_at_midnight_ends_the_day_before`). 그래서 그날의 창에는 놓이지 않습니다(`a_time_ending_at_midnight_is_not_on_that_day`). 길이 0인 00:00 일정은 그날입니다.
  - entry는 첫 날–마지막 날이 창과 하루라도 겹칠 때 놓입니다(`the_ends_of_the_window`). 휴지통의 Item(`deleted_at`)과 날짜 열이 없는 Item은 entry가 없습니다. kind는 거르지 않으므로 모르는 kind의 날짜도 놓입니다(`the_roles_of_each_date`).
  - 순서는 첫 날, 종일 먼저, 시작(계약이 쓰는 글 그대로: instant 글 또는 날짜), role 이름, Item id입니다(`the_order_of_a_day`). Seoul 00:00에 시작하는 시각 일정은 UTC로 전날의 글이므로, 종일 먼저가 아니면 종일 마감보다 앞섭니다.
- progress로 거르지 않습니다. 끝난 Item(아래 "done vector")을 어디서 뺄지는 화면이 정합니다.
- Python 참조 구현은 Hub의 `campuslife_hub.agenda.entries`이고, Hub 시험(`tests/test_agenda.py`)이 items를 저장한 뒤 창으로 불러 비교합니다. 이 패키지는 vector 모양과 입력을 검사합니다(`campuslife_contracts.review_vectors`).
- Kotlin은 `Agenda.entries(items, DateRange)`(`Agenda.Entry`, `Agenda.Role`), Swift는 `Agenda.entries(_:window:)`입니다. 둘 다 `Item`을 받는 순수 함수이고, 화면은 그 결과를 묶기만 합니다. 하네스는 모든 vector에 대해 entry 목록이 순서까지 vector와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

## reminder vector (#117)

마감을 고치는 화면은 Hub Item 폼처럼 마감 뒤의 리마인더를 경고하고, 마감을 옮기면 리마인더도 같이 옮기자고 제안합니다(#10 결정 1, D35). 언어마다 값이 다르면 같은 편집이 기기마다 다른 patch가 되므로 vector를 둡니다.

- `fixtures/reminders/late/*.json`: `{"due_at": <instant|local_date>|null, "reminders": <common/reminders>, "late": [<instant>, ...]}`. `late`는 `reminders`의 일부를 그 순서대로 담습니다.
  - 마감이 instant이면 그보다 뒤의 리마인더입니다. 마감과 같은 순간은 늦지 않습니다(`at_the_due_instant_is_not_late`).
  - 마감이 local_date이면 그 다음 날 00:00(Asia/Seoul, local_date의 tz가 아님)부터의 리마인더입니다(`an_all_day_due_date_in_another_zone_ends_at_midnight_in_seoul`).
  - 마감이 없으면 늦은 것이 없습니다.
- `fixtures/reminders/moved/*.json`: `{"reminders": <common/reminders>, "from": <instant|local_date>, "to": <instant|local_date>, "moved": <common/reminders>|null}`. `moved`는 null이거나 `reminders`보다 많지 않습니다(같은 순간이 된 리마인더는 처음 것을 남기고 뒤 것을 뺍니다).
  - instant → instant이면 그 길이만큼 옮깁니다. ms 단위의 순간 차이이므로 Seoul 자정을 넘어도 날이 밀리지 않습니다(`across_midnight_in_seoul`).
  - local_date → local_date이면 두 날짜의 차이(tz는 보지 않음)만큼 Seoul 벽시계에서 옮깁니다. 서머타임을 넘으면 길이는 24시간의 배수가 아닙니다(`an_all_day_move_keeps_the_wall_clock_across_summer_time`). 건너뛴 벽시계 시각은 gap 길이만큼 뒤로 밀립니다(`a_wall_time_summer_time_skips_is_read_as_typed`, 위 "local_time_rule 전개 vector"와 같은 읽기).
  - 반복되는 벽시계 시각(fold)은 첫 번째입니다(`a_wall_time_summer_time_repeats_is_its_first`).
  - 벽시계 이동으로 두 리마인더가 같은 순간이 되면 처음 것의 자리에 하나만 남깁니다(`two_reminders_the_move_makes_one_keep_the_first`). 같은 날의 다른 시각은 다른 순간이므로 둘로 남습니다(`two_on_one_day_stay_two`). 그래서 `moved`는 늘 `common/reminders`(uniqueItems)이고, Hub가 거부할 patch가 되지 않습니다. 순간 이동은 길이가 같아 합쳐지지 않습니다. Hub Item 폼은 합쳐 저장한 것을 저장 뒤 안내 문장으로 알립니다.
  - 종일↔시각처럼 모양이 바뀌면 옮길 길이가 없어 null입니다. 리마인더가 없거나, 하나라도 instant의 연도 0001–9999를 벗어나면 null입니다(`out_of_the_years_of_an_instant`는 0001년 쪽, `a_move_past_the_last_year`는 입력을 9998년 안에 두고 결과가 10000년이 되는 위쪽).
- 두 함수 모두 리마인더의 순서를 바꾸지 않습니다(`in_their_own_order`). 리마인더 patch의 `from`은 캐시의 배열 그대로이고 Hub CAS는 배열을 순서까지 비교하므로(D18), 정렬한 표시 배열로 patch를 만들면 거짓 conflict가 됩니다(#117 결정 9).
- Python 참조 구현은 Hub의 `campuslife_hub.item_form.late_reminders`와 `moved_with`이고, Hub 시험(`tests/test_item_form.py`)이 모든 vector로 검사합니다.
- Kotlin은 `Reminders.late(dueAt, reminders)`·`Reminders.moved(reminders, from, to)`, Swift는 `Reminders.late(dueAt:reminders:)`·`Reminders.moved(_:from:to:)`입니다. 하네스는 모든 vector에 대해 결과가 `late`나 `moved`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

### 연도 9999 끝

agenda·reminder vector의 입력은 연도 9998까지입니다(D11의 실제 쓰임). 이동 결과가 UTC로도 10000년이 되는 `a_move_past_the_last_year`는 세 언어가 모두 null입니다. Hub 참조는 Asia/Seoul 벽시계가 연도 9999를 넘으면 마지막 날을 9999-12-31로 자르고(entry), 늦은 리마인더를 내지 않으며(late), 이동을 null로 합니다(moved). Kotlin·Swift는 UTC instant의 연도만 보고 Seoul 날짜 10000-01-01을 그대로 씁니다. 그래서 9999년 끝에서는 언어마다 답이 다를 수 있습니다. 세 언어에 같은 연도 경계 처리를 넣지 않은 것은 쓰이지 않는 범위에 코드를 늘리기 때문입니다.

## done vector (#117)

끝난 Item(DONE)은 progress가 `completed`·`cancelled`인 Item입니다. Hub `/planner`의 다가오는 구역(D35)과 두 앱의 리마인더 예약(#117 결정 1), 목록의 묶음(결정 3)이 같은 집합을 씁니다. 언어마다 집합이 다르면 한 기기에서만 끝난 일의 알림이 울리므로, 상수를 vector 하나로 고정합니다(`rendered_media_types`와 같은 방식).

- `fixtures/done/progress.json`: `{"progress": [<common/progress>, ...]}`. 정렬돼 있고 겹치지 않으며 비어 있지 않습니다.
- Hub 시험(`tests/test_planner_admin.py`)이 `planner_admin.DONE`과, Kotlin·Swift 하네스가 `Agenda.DONE`·`Agenda.done`과 같은 집합인지 봅니다. 한 언어에만 값을 더하거나 빼면 그 언어의 시험이 실패합니다.

## srs vector (#66)

카드(kind `flashcard`)의 다음 복습일은 어디에도 저장하지 않고, 그 카드의 복습 기록(`recall`) 전부에서 계산합니다(#66 결정 4). 두 기기가 같은 기록을 가지면 같은 날을 보여야 하므로 vector를 둡니다.

- `fixtures/srs/schedule/*.json`: `{"recalls": [<recall/recall>, ...], "expected": {"ease", "reps", "lapses", "interval", "next_on"} | null}`. `recalls`는 한 카드의 것이고 id가 겹치지 않습니다. 순서는 뜻이 없습니다(`listed_in_another_order`).
- 의미:
  - (`at`, `id` 글자) 순서로 읽습니다(`the_time_comes_before_the_id`, `the_same_time_in_the_order_of_the_ids`). 기록의 날은 `at`의 Asia/Seoul 날짜입니다(기기 시간대가 아님). 처음 상태는 `ease` 2500(천분율), `reps` 0, `lapses` 0이고 예정일이 없습니다. 기록이 없는 카드는 `expected`가 null이고 바로 복습할 카드입니다.
  - `again`은 언제나 셉니다: `reps` 0, `interval` 1, `lapses` + 1. `ease`는 그대로입니다. 하루에 두 번이면 두 번 셉니다(`again_twice_on_a_day_counts_twice`).
  - `hard`·`good`·`easy`(통과)는 예정일이 없거나 기록의 날이 예정일 이후(당일 포함)일 때만 셉니다. 이른 통과는 아무것도 바꾸지 않습니다(`an_early_pass_is_ignored`).
  - 통과의 `interval`은 `reps`가 0이면 1, 1이면 6, 그 밖에는 `(interval * ease + 500) / 1000`(정수 나눗셈, 곧 반올림이고 절반은 올림)이며 36500을 넘지 않습니다. 이때 `ease`는 그 통과로 바뀌기 **전** 값입니다(`the_interval_uses_the_ease_before_the_pass`). 그다음 `reps` + 1, `ease`에 -140·0·+100을 더하고 1300 아래로는 내리지 않습니다. 위쪽 상한은 없습니다(`the_ease_has_no_ceiling`).
  - 예정일은 기록의 날 + `interval`이고(옛 예정일이 아니라 복습한 날부터 셉니다, `a_late_pass_counts_from_its_own_day`), `next_on`은 그 날짜 `YYYY-MM-DD`입니다.
- 연도 9999 끝: 예정일이 9999-12-31을 넘으면 `next_on`은 null입니다(`due_past_the_last_date`). null은 표기일 뿐이고 예정일은 있으므로, 그 전의 통과는 여전히 이른 통과입니다(`a_pass_before_a_due_day_past_the_last_date_is_early`). 그래서 계산은 날짜 객체가 아니라 날짜 수(int64)로 합니다. 위 "연도 9999 끝"과 달리 세 언어의 답이 같습니다.
- 모든 값은 정수입니다. 소수로 계산하면 `half_a_day_rounds_up`(45 × 2.9 = 130.5일)에서 언어마다 갈릴 수 있습니다.
- Python 참조 함수는 `campuslife_contracts.schedule(recalls) -> Schedule | None`, Kotlin은 `Srs.schedule(recalls)`, Swift는 `Srs.schedule(_:)`입니다. 하네스는 결과가 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다.

### Hub가 recall을 받는 규칙

`recall`은 만들기만 하는 엔터티입니다(#66 결정 2). patch·delete·restore·conflict.resolve의 `entity`에는 없습니다. Hub는 `recall` create를 다음 순서로 판정합니다(D41).

1. 같은 id를 이미 만든 적이 있으면 내용으로 판정합니다. 같으면 `applied`이고 아무것도 쓰지 않습니다. 카드와 함께 지워진 recall도 다시 생기지 않습니다. 다르면 `rejected{id_reuse}`입니다.
2. `item_id`가 Hub에 있는 카드(kind `flashcard`)가 아니면 `rejected{link_target_missing}`입니다. 휴지통에서 만료됐거나 purge로 지워진 카드도 없는 카드입니다. 휴지통에 있는 카드의 recall은 받습니다.
3. `at`이 Hub 시계보다 24시간 넘게 앞서면 `rejected{schema}`입니다. 정확히 24시간은 받습니다. 과거 쪽에는 한계가 없습니다. 모양만 보는 schema 검증은 이 규칙을 보지 못합니다.

Hub는 거절을 `mutation_id`로 기억합니다. 그래서 거절된 Mutation을 다시 보내면 `duplicate`와 함께 옛 거절이 돌아옵니다. `recall`을 아직 받지 않는 옛 Hub는 `rejected{unsupported_entity}`나 `rejected{schema}`로 답하고 그것도 기억하므로, 클라이언트는 **Hub가 먼저 받게 된 뒤에** 보내기 시작합니다.

## cards vector (#236)

AI 노트의 문제로 카드를 만드는 일은 Hub 화면과 휴대폰이 각각 합니다. 만든 카드가 한 기기에서만 "이미 만듦"이면 같은 카드를 또 권하게 되므로, 블록에서 만들 data와 이미 만든 블록을 vector로 둡니다(#236 결정 2, 4).

- `fixtures/cards/*.json`: `{"artifact_id", "course_id": <id>|null, "blocks": [<노트 본문의 block>, ...], "cards": [<item/item>, ...], "expected": {"data": {<block id>: <create의 data>}, "made": [<block id>, ...]}}`. `data`에 없는 블록은 카드가 되지 않습니다. `made`는 블록 순서입니다. `blocks`에는 일부러 NFC가 아닌 글과 모양이 틀린 payload가 있습니다.
- **글 다듬기** (앞면, 선택지, 해설에 똑같이, 이 순서로):
  1. 모델이 쓴 각주 표식 `[^…]`를 뺍니다. 정규식 `\[\^[^\]\[]*\]`이고 왼쪽부터 한 번입니다. 그 뒤에 남은 `[^`는 `[ ^`로 띄웁니다(`footnotes_are_taken_out`). 코드 포인트로 읽습니다. 결합 문자가 붙은 `^`나 `[`도 그대로 `^`와 `[`입니다(`footnotes_beside_combining_marks`).
  2. CRLF와 CR을 LF로 바꾸고 NFC로 만듭니다.
  3. 양 끝의 공백을 뺍니다. 공백은 Python `str.strip`의 것입니다: U+0009–U+000D, U+001C–U+0020, U+0085, U+00A0, U+1680, U+2000–U+200A, U+2028, U+2029, U+202F, U+205F, U+3000. 언어의 `trim`은 U+0085나 U+001C를 다르게 봅니다(`white_space_at_the_ends`, `what_is_no_white_space_stays`). 각주를 뺀 **뒤에** 합니다. `시간은? [^3]`은 `시간은?`입니다(`white_space_beside_footnotes`).
- **카드가 되는 블록:** 앞면(`text`)이 비지 않은 `question`과, 다음을 모두 지키는 `quiz`입니다. 선택지가 둘 이상이고, 모두 문자열이며 다듬은 뒤에 비지 않고, `answer`가 그 안을 가리키는 정수입니다(`blocks_that_make_no_card`). 문자열이 아닌 선택지를 걸러 내면 정답 번호가 밀리므로, 하나라도 있으면 카드가 되지 않습니다(`choices_that_are_not_text`). `question`의 payload는 읽지 않습니다(`a_question_with_the_payload_of_a_quiz`).
- **data:** `kind`는 `flashcard`, `title`은 앞면입니다. `fields`에는 `forked_from_artifact`(노트의 id)와 `forked_from_block`(블록의 id)이 늘 있습니다. `course_id`는 과목이 있을 때, `refs`는 블록에 근거가 있을 때(key `"1"` 하나에 블록의 Locator를 그대로), `mcq`는 `quiz`일 때 있습니다. `body`는 `quiz`의 해설이고 비면 없습니다. `question`의 카드는 답을 적지 않습니다.
- **이미 만든 블록:** 같은 질문의 블록 가운데 하나로 만든 카드가 있는 블록입니다. 카드가 되는 블록만 셉니다.
  - 같은 질문이란 다듬은 앞면, 선택지, 정답이 코드 포인트까지 모두 같다는 뜻입니다. 해설과 근거는 보지 않습니다(`two_blocks_of_one_question`, `one_text_with_other_choices_or_another_answer`, `questions_that_differ_only_in_case`).
  - 세는 카드는 kind가 `flashcard`이고, `deleted_at`이 없고, `forked_from_artifact`가 이 노트인 것입니다.
  - 카드에 `forked_from_block`이 있으면 그 블록의 질문으로 만든 카드입니다. 사용자가 무엇으로 고쳤든 같습니다(`an_edited_card_is_known_by_its_block`). 카드가 되는 블록에 그 id가 없으면 어느 블록의 카드도 아닙니다(`a_card_of_a_block_the_note_does_not_offer_is_none`).
  - `forked_from_block`이 없으면(이 field가 생기기 전의 카드) 카드의 지금 `title`과 `mcq`로 봅니다. 카드 쪽 글은 다듬지 않고 그대로 견줍니다(`a_card_without_its_block_is_known_by_what_it_asks_now`). Hub는 그 카드를 처음 만든 내용도 알기 때문에 고친 옛 카드도 알아봅니다. 클라이언트는 알 수 없습니다.
- Python 참조 구현은 Hub의 `campuslife_hub.cards.data_of`와 `cards.made_of`이고, Hub 화면이 쓰는 `cards.already_made`가 `made_of`를 부릅니다. Hub 시험(`tests/test_cards_admin.py`)이 모든 vector로 검사합니다. 이 패키지는 vector 모양과 입력을 검사합니다(`campuslife_contracts.review_vectors`).
- Kotlin은 `NoteCards.dataOf`·`NoteCards.madeOf`, Swift는 `NoteCards.data(of:artifactID:courseID:)`·`NoteCards.made(of:artifactID:cards:)`입니다. 둘 다 블록과 카드를 받은 JSON 그대로 받습니다. 하네스는 결과가 `expected`와 다르면 vector 경로를 출력하고 0이 아닌 종료 코드로 끝납니다. Swift의 `String ==`는 정준 동치를 같다고 하므로 하네스는 코드 포인트로 비교합니다.
- 이 field를 모르는 옛 Hub는 `forked_from_block`이 든 create를 `rejected{schema}`로 거절하고 그것을 기억합니다. 클라이언트는 **Hub가 먼저 받게 된 뒤에** 보내기 시작합니다.

## 필기 레이어 (#17)

PDF Blob 한 쪽에 장치 하나가 쓴 필기입니다(D12·D42). 모양은 셋입니다.

- **레이어 행** `annotation_layer/annotation_layer`: changes의 entity `annotation_layer`. 쪽은 1부터 셉니다. `has_ink`·`author_device_id`·`conflict_of`·`adopted_by`는 Hub가 적습니다. `layer.resolve`에서 진 레이어는 tombstone으로 옵니다. `author_device_id`는 Hub가 인증한 장치이고, 예외는 하나입니다: 필기 이월의 복사본은 수락한 장치가 아니라 원래 레이어를 쓴 장치를 적습니다(아래 "필기 이월"). 레이어는 id로만 구별합니다. adopt한 뒤나 `both`를 고른 뒤에는 한 장치가 한 쪽에 레이어를 둘 이상 가질 수 있습니다.
- **`strokes.v1`** `annotation_layer/strokes`: `strokes_blob`이 가리키는 JSON 파일의 내용입니다. 좌표와 굵기를 읽는 데 필요한 `page_box`가 이 안에만 있으므로, 그리는 쪽은 레이어 행을 보지 않습니다.
- **op 셋** `layer.save`·`layer.adopt`·`layer.resolve`(`mutation/mutation`). `annotation_layer`는 `create`·`patch`·`delete`·`restore`의 entity가 아닙니다. `base_strokes`는 필수이고 첫 저장이면 `null`이므로, 멤버를 빼지 않고 `null`을 씁니다.

### 레이어 op의 적용 규칙

세 op의 규칙 전부를 여기에만 적습니다(#17 결정 1·13·14). 레이어를 쓰는 길은 이 세 op와 "필기 이월"의 수락뿐입니다. 스키마의 설명과 D42는 이 절을 가리킵니다.

**쓰는 말.**
- _그리는 레이어_: tombstone이 아니고 `adopted_by`가 없는 행.
- _뿌리_: `conflict_of`가 없는 그리는 레이어. **`conflict_of`는 언제나 뿌리를 가리킵니다.** 형제의 형제는 없습니다. 어떤 레이어의 뿌리는 `adopted_by`, `layer.resolve`에서 남은 쪽, `conflict_of`를 끝까지 따라가서 찾습니다.
- _purge한 id_: purge로 지운 레이어(adopt된 원본과 진 레이어도 포함)의 id와, purge한 레이어를 adopt하려다 거절된 복사본의 id. Hub는 이 id를 기억합니다.
- _가진 적이 있음_: 그 id의 행(adopt된 원본도 포함)이나 tombstone이 있거나, purge한 id임. 복원하면 이 기억도 백업의 것으로 돌아갑니다.

**`layer.save`**는 위에서부터 처음 맞는 것으로 답합니다.

| | 조건 | 답 |
|---|---|---|
| 거절 | `layer.id`가 purge한 id. 같은 PDF가 다시 들어와 있어도 같음 | `rejected{deleted}` |
| 거절 | 그 id를 가진 적이 있는데 `target_blob_sha256`이나 `page_number`가 그 레이어의 것과 다름. adopt된 원본과 tombstone도 봄 | `rejected{id_reuse}` |
| 거절 | 대상 PDF Blob이 지금 Hub에 없고, purge한 적이 있음. purge한 뒤 다시 넣은 PDF면 해당 없음 | `rejected{link_target_missing}` |
| 보류 | `drawing_blob`·`strokes_blob`이나, purge한 적 없는 대상 PDF Blob이 Hub에 없음(행만 있고 파일이 없는 것도 없는 것) | `retry{missing_blobs}`, 없는 것을 모두 적음 |
| 거절 | `strokes_blob`이 `strokes`로 읽히지 않거나, 32 MiB나 깊이 64를 넘음 | `rejected{schema}` |
| ① | Hub가 그 id를 가진 적이 없음(`base_strokes`가 무엇이든) | 그 id로 만듦. `applied` |
| ② | 호출자가 작성자이고, 그리는 레이어이고, `base_strokes`가 지금 `strokes_blob`과 같음 | 그 레이어를 바꿈. `applied` |
| ③ | 뿌리와 그 형제 가운데, 호출자가 썼고 지금 `strokes_blob`이 `base_strokes`와 같은 것이 있음 | 그것을 바꿈. 둘 이상이면 id가 가장 작은 것. `applied` |
| ④ | 그 밖 | id가 `mutation_id`, 작성자가 호출자, `conflict_of`가 뿌리인 형제를 만듦. `applied`. 단 Hub가 그 `mutation_id`를 레이어 id로 가진 적이 있으면 `rejected{id_reuse}` |

- ①이 없으면 레이어가 없던 백업으로 복원한 Hub가, 다시 온 save를 모두 거절하고 그 답을 기억합니다. ③이 없으면 형제가 된 save 뒤의 save마다 형제가 하나씩 더 생깁니다. ③이 있어도, 이어 쓰던 레이어가 그사이 resolve되거나 adopt되면 형제가 또 생길 수 있습니다(아래 조건 5). 획이 겹칠 뿐 잃지는 않습니다.

**`layer.adopt`**는 `id`(복사본의 id)를 먼저 봅니다.

| 조건 | 답 |
|---|---|
| `id`를 Hub가 레이어 id로 가진 적이 있음 | `rejected{id_reuse}` |
| `source_id`가 purge한 id | `rejected{deleted}`. **`id`도 purge한 id로 기억함** |
| `source_id`를 Hub가 가진 적이 없음 | `rejected{link_target_missing}`. 복사본은 생기지 않음. 앱이 `layer.save`로 보내야 함(아래 "앱이 지킬 것") |
| 원본이 그리는 레이어 | 복사본을 만들고 원본에 `adopted_by`를 적음. 원본을 가리키던 형제는 복사본을 가리킴. 원본이 형제였으면 복사본이 그 `conflict_of`를 잇고 원본의 것은 없어짐. `applied` |
| 원본이 이미 adopt됐거나 `layer.resolve`에서 졌음 | 원본의 마지막 strokes를 뿌리의 형제로 복사함. `applied` |

**`layer.resolve`**는 언제나 `applied`입니다. 다음이 모두 맞을 때만 바꿉니다: `sibling_id`와 `original_id`가 모두 그리는 레이어이고, 형제의 `conflict_of`가 `original_id`이고, 두 레이어의 지금 `strokes_blob`이 `sibling_strokes`·`original_strokes`와 같습니다. 하나라도 다르면 아무것도 바꾸지 않습니다. `conflict_of`가 남아 있으므로 앱이 지금 모습으로 다시 묻습니다.
- `both`: 형제의 `conflict_of`를 없앱니다.
- `sibling`·`original`: 고른 쪽이 `conflict_of` 없이 남고 다른 쪽은 tombstone이 됩니다. 진 레이어를 가리키던 형제는 남은 레이어를 가리킵니다.

**전수 표.** op마다, 대상 레이어가 있을 수 있는 여섯 상태의 답입니다. 규칙 모형(#17 PR1)이 만든 표이고, `services/agent/tests/test_layer_orders.py`가 Hub를 한 칸씩 확인합니다. _맞음_ 은 호출자가 작성자이고 `base_strokes`가 지금(진 레이어면 마지막) strokes와 같은 것, _다름_ 은 작성자나 `base_strokes`가 다른 것입니다. 두 Blob은 있고 읽힌다고 봅니다. 다른 형제는 없다고 봅니다.

| `layer.id`의 상태 | PDF 있음, 맞음 | PDF 있음, 다름 | PDF가 없고 purge한 적 없음 | PDF가 없고 purge한 적 있음 |
|---|---|---|---|---|
| 가진 적 없음 | ① | ① | `retry` | `link_target_missing` |
| 뿌리 | ② | ④ | 없는 경우 | 없는 경우 |
| 형제 | ② | ④ | 없는 경우 | 없는 경우 |
| adopt된 원본 | ④ | ④ | 없는 경우 | 없는 경우 |
| resolve에서 진 레이어 | ④ | ④ | 없는 경우 | 없는 경우 |
| purge함 | `deleted` | `deleted` | `deleted` | `deleted` |

_없는 경우_: 대상 PDF는 purge로만 지우고, 그 purge가 레이어도 함께 지웁니다. ④인 칸은 _맞음_ 이든 _다름_ 이든, 뿌리와 그 형제 가운데 호출자가 썼고 지금 strokes가 `base_strokes`와 같은 것이 있으면 ③입니다.

| 상태 | `layer.adopt`의 `source_id`(`id`는 새것) | `layer.resolve`의 `sibling_id`(나머지는 본 대로) |
|---|---|---|
| 가진 적 없음 | `link_target_missing` | `applied`, 바꾸지 않음 |
| 뿌리 | `applied`, 복사본에 `conflict_of` 없음 | `applied`, 바꾸지 않음 |
| 형제 | `applied`, 복사본이 `conflict_of`를 이음 | `applied`, 바꿈 |
| adopt된 원본 | `applied`, 복사본이 뿌리의 형제 | `applied`, 바꾸지 않음 |
| resolve에서 진 레이어 | `applied`, 복사본이 뿌리의 형제 | `applied`, 바꾸지 않음 |
| purge함 | `deleted`, `id`도 purge한 id | `applied`, 바꾸지 않음 |

`layer.adopt`의 `id`가 가진 적 있는 것이면 원본의 상태와 상관없이 `id_reuse`입니다.

**표와 모형이 보지 않은 것.** 모형은 PDF 하나의 한 쪽만 다룹니다. 다음은 `services/agent/tests/test_layer_save.py`와 `test_layer_purge.py`가 따로 시험합니다.
- 대상이나 쪽이 그 레이어의 것과 다른 save(`id_reuse`). adopt된 원본, tombstone의 id로 온 것도 봅니다.
- `strokes`로 읽히지 않거나 32 MiB나 깊이 64를 넘는 `strokes_blob`(`schema`).
- `drawing_blob`이나 `strokes_blob`이 없는 save(`retry`)와, 여러 거절 조건이 겹칠 때의 순서.
- PDF나 쪽이 둘 이상인 경우: ③과 뿌리가 다른 쪽의 레이어를 건드리지 않고, 한 PDF의 purge가 다른 PDF의 레이어를 지우지 않습니다.

**무작위 순서로 지킬 조건.** `services/agent/tests/layer_orders.py`는 세 장치가 쓰고, 나눠 보내고, 받고, adopt하고, resolve하고, Hub가 복원하고 PDF를 purge하는 순서를 무작위로 만들어 op마다 확인합니다.
1. 그리는 레이어에 있던 획은, 그 save의 `base_strokes`에 있고 새 strokes에 없거나, 그 resolve가 적은 strokes 가운데 고르지 않은 쪽의 것일 때만 화면에서 사라집니다.
2. `applied`인 save의 획은 모두 그리는 레이어에 있습니다.
3. 형식이 맞고 대상과 쪽이 그 레이어의 것과 같은 save는, 대상 PDF가 Hub에 있으면 purge한 id이거나 `mutation_id`가 이미 쓰인 레이어 id일 때만 거절됩니다. PDF가 없어도 purge한 적이 없으면 거절되지 않습니다.
4. `conflict_of`는 뿌리를 가리키고, `adopted_by`가 있는 행에는 `conflict_of`가 없습니다. 행이나 tombstone에서 `adopted_by`, resolve에서 남은 쪽, `conflict_of`를 따라가면 언제나 뿌리에 닿습니다.
5. 같은 장치가 앞 save의 strokes를 `base_strokes`로 적어 이어 보낸 save는, 앞 save를 받은 레이어가 그대로이면 새 형제를 만들지 않습니다. _그대로_ 는 그 레이어가 그리는 레이어이고, strokes가 앞 save의 것이고, 뿌리가 `layer.id`의 뿌리와 같다는 뜻입니다. 줄 내내 그대로이면 줄 전체가 만드는 형제는 많아야 하나입니다. 줄 사이에 그 레이어나 `layer.id`의 레이어, 또는 그 복사본이 resolve되거나 adopt되면 이 조건이 깨져 형제가 또 생길 수 있습니다.
6. Hub가 결과를 기억하는 Mutation을 다시 보내면 아무것도 바뀌지 않습니다.
7. 모든 장치가 돌아와 보관한 Mutation을 다시 보낸 뒤에는, `applied`였던 획이 1번의 까닭 없이 빠져 있지 않습니다. purge한 획과, 다시 보낸 것이 거절되거나 앱이 포기한 save의 획은 뺍니다.
8. **지운 획은 되살아나지 않습니다.** **마지막 복원 뒤에** purge한 레이어에 있던 획이 뒤의 save나 adopt로 돌아오지 않습니다. 시험은 복원할 때 지운 획의 목록을 비우고 다시 셉니다. purge보다 앞선 백업으로 복원하면 그 purge와 그 기억이 함께 사라지기 때문입니다(D24). 목록을 비우고 세어도 남는 예외가 있습니다. 복원으로 잃어 purge할 때 Hub에 없던 레이어와 그 복사본은 id가 기억되지 않으므로, 앱이 다시 보내면 만들어집니다. 복원이 없으면 예외가 없습니다(D42).

**앱이 지킬 것.**
- 형제가 생겨도 결과는 `applied`이므로 피드로 압니다. id가 `mutation_id`인 행만 찾으면 ③을 놓칩니다. 자기가 쓴 레이어 가운데 `strokes_blob`이 방금 보낸 것과 같은 행이 이어 쓸 레이어입니다.
- 거절된 save의 `drawing_blob`과 `strokes_blob`은 지우지 않습니다. 사용자가 다시 저장하거나 버릴 때까지 둡니다. 예외는 하나입니다. 그 save의 strokes를 `base_strokes`로 적은 뒤의 save를 Hub가 받았으면 지웁니다. 뒤의 save에 없는 획은 사용자가 지운 것뿐이기 때문입니다.
- 아직 답받지 못했거나 보관하는(MULTI-DEVICE-ARCHITECTURE "보낸 Mutation과 rejected 목록") `layer.save`의 두 Blob과 대상 PDF는 보관이 끝날 때까지 지우지 않습니다. `layer.adopt`도 복사본의 두 Blob과 대상 PDF를 그렇게 둡니다. 복원한 Hub가 다시 달라고 할 수 있습니다.
- `retry{missing_blobs}`가 달라는 것을 앱이 더는 갖고 있지 않으면, 그 Mutation을 거절함으로 옮기고 다음으로 갑니다. 그러지 않으면 뒤의 전송이 모두 멈춥니다. 빠진 것이 그 save의 두 Blob이면, 자기 Blob이 있는 뒤의 save는 ①–④ 가운데 하나로 받아집니다. 빠진 것이 대상 PDF면 그 PDF에 쓴 뒤의 save도 PDF가 Hub에 돌아올 때까지 같은 답을 받습니다.
- **앱은 `layer.adopt` 바로 뒤에 _본 모습_ 을 함께 둡니다**(#17 PR5). 본 모습은 복사본의 id에, adopt할 때 사용자가 본 원본의 두 Blob을 담은 `layer.save`이고, `base_strokes`는 자기 `strokes_blob`과 같습니다. 보통은 보내지 않습니다. 다음 셋 가운데 하나일 때 adopt의 답을 받은 바로 뒤에, 그 쪽의 기다리는 Mutation보다 먼저 보냅니다.
  - adopt가 거절됨. Hub에 복사본이 없으므로 ①이 만듭니다. 새 획을 쓰지 않은 쪽은 다른 save가 없어, 이렇게 하지 않으면 필기가 Hub에 없습니다. 거절된 adopt는 본 모습에 자리를 내주고 Outbox에서 빠집니다.
  - 409 `epoch_changed` 뒤에 adopt가 처음으로 적용됨(`duplicate`가 아닌 `applied`). 복원된 Hub는 원본의 옛 모습만 갖고 있을 수 있고, 그러면 그 옛 획을 복사합니다. 본 모습이 다르면 형제가 되고 사용자가 고릅니다. 같으면 아무것도 바뀌지 않습니다.
  - 409 `epoch_changed` 뒤의 답이 `duplicate`이고, 본 모습의 획을 `base_strokes`로 적은 뒤의 save를 앱이 갖고 있지 않음(거절된 것과 Hub가 한 번도 답하지 않은 것은 세지 않습니다. 전에 답을 받은 save는 복원 뒤 다시 기다리는 중이어도 셉니다. 한 번도 답을 받지 못한 save는 가기 전에 사용자가 되돌릴 수 있습니다). 복원된 Hub가 옛 획을 복사했는데 그 답을 잃었을 수 있어, `duplicate`는 복사본의 모습을 말해 주지 않습니다. 답을 받은 뒤의 save가 있으면 그것이 획을 가져가므로 보내지 않습니다. 보내면 그 save까지 받은 Hub에서 옛 모습이 형제로 생깁니다.
  - 복원이 없었으면 `applied`와 `duplicate` 어느 답에도 보내지 않습니다. 보관 기간은 adopt와 같습니다. 피드로 온 복사본이 본 모습과 다르고 사용자가 그것을 이어 쓰면, 그때부터는 그것이 본 모습입니다. Hub가 전에 받은 본 모습은 그대로 둡니다. 형제로 남아 있을 수 있기 때문입니다.
- **한 쪽의 필기는 순서대로 보냅니다.** 한 쪽에서 답을 기다리는 save는 하나이고, 그동안 쓴 것은 다음 save 하나로 합칩니다(새 `mutation_id`). Hub가 전에 답한 save는 복원 뒤 다시 기다리는 중이어도 합치지 않습니다. 답을 기다리는 필기는 같은 쪽의 뒤의 필기만 세웁니다. 다른 쪽과 다른 Mutation은 그대로 나갑니다.
- **Hub가 `retry`로 달라고 한 것을 올리기 전에, 물은 지 오래됐으면 다시 묻습니다.** 대상 PDF의 업로드가 404로 끝났거나, 앞 pass 또는 복원 전에 달라고 한 대상 PDF가 아직 올라가지 않았으면, 업로드를 열기 전에 그 PDF에 쓴 `layer.save`를 다시 보냅니다. 물었던 save가 그 뒤 다른 save로 바뀌었거나, 되돌려졌거나, 다른 Hub로 가는 것이어도 같습니다. 그래서 물었다는 기록이 아니라 대상 PDF가 아직 `stored`가 아닌 것을 보고 판단합니다. 그 사이 사용자가 PDF를 purge했으면 Hub가 거절하고 끝납니다. 업로드부터 열면 지운 PDF가 돌아오고, Hub는 그것을 다시 넣은 PDF로 봅니다. 이렇게 다시 물은 것은 연속 `retry`로 세지 않습니다. 예외: 이 장치가 아직 보내지 못한 Capture가 그 PDF를 담고 있으면 묻지 않고 올립니다. 그 파일을 Hub에 넣으려는 것은 필기가 아니라 사용자의 Capture입니다.
- **레이어의 행은 두 동작으로 피드에서 빠집니다.** PDF의 purge는 그 PDF의 모든 쪽에서 모든 레이어를 한꺼번에 뺍니다. `layer.resolve`는 둘 중 고르지 않은 하나를 뺍니다. adopt는 원본의 행을 빼지 않습니다.
- **그래서 완전히 받은 피드에 레이어가 없다는 것만으로는 purge가 아닙니다.** 고른 형제의 획이, 고르지 않아 빠진 레이어를 가리키던 save에서 왔을 수 있습니다. 앱은 보관하는 save·adopt를 그 쪽의 피드에 있는 레이어에서 거슬러 봅니다. save 하나는 가리킨 레이어와 만들었을 수 있는 형제(그 `mutation_id`)를 잇습니다. 쓴 획이 이 장치가 쓴 피드의 레이어의 획과 같은 save도 그 레이어에 닿습니다. 다른 장치의 레이어에는 획이 같아도 닿지 않습니다. 이렇게 피드의 레이어에 닿는 것은 남기고, 어디에도 닿지 않는 것만 purge된 것으로 보아 그 Blob과 함께 지웁니다. 획이 없는 레이어의 획은 쪽마다 같은 Blob이므로 피드의 그런 레이어나 save끼리를 획으로 잇지 않습니다. purge된 PDF를 다시 넣은 뒤 다른 장치가 같은 쪽에 새로 쓴 레이어가 있어도 같습니다. 아직 답을 받지 못한 것은 두고, Hub가 거절하면 사용자에게 알립니다.
- 모르는 `v`나 모르는 멤버가 든 레이어는 그리기만 하고 고쳐 저장하지 않습니다. 고쳐 저장하면 모르는 내용이 사라집니다.
- `retry{missing_blobs}`에 대상 PDF가 있으면 두 Blob과 똑같이 올립니다.

Hub는 적용하는 op의 이름을 모두 `GET /v1/hub`의 `applied_ops`에 적습니다(#17 PR2). 앱은 세 op를 거기에 있을 때부터 보내고, 그때까지는 Outbox에 둡니다. `applied_ops`가 없는 Hub는 세 op를 적용하지 않는 옛 Hub입니다: #17 PR1과 PR2 사이의 Hub는 세 op 가운데 하나라도 든 배치를 400으로 거부하고, 그보다 옛 Hub는 그 op를 `rejected{schema}`로 답하고 그 답을 기억합니다. 앱은 400을 받은 Mutation도 거절함으로 옮기고 스스로 다시 보내지 않으므로, 먼저 보내면 안 됩니다. 모르는 이름은 건너뜁니다.

### 필기 이월 (`carry_ink`)

_필기 이월_ 은 옛 판 PDF에 그리는 레이어를 새 판 PDF의 같은 쪽에 복사하는 것입니다(#17 결정 17). 원래 레이어는 그대로 남아 계속 그려집니다. 그 점이 `layer.adopt`(이어 쓰기)와 다릅니다. 클라이언트가 보내는 op는 없고, Suggestion `carry_ink`의 `suggestion.accept`만 이 일을 합니다. `proposed`는 `{from, to}`이고 둘은 서로 다른 PDF Blob의 sha256입니다. `from`이 옛 판입니다.

수락은 위에서부터 처음 맞는 것으로 답합니다. Suggestion이 없거나 열려 있지 않을 때의 답은 다른 action과 같습니다.

| 조건 | 답 |
|---|---|
| `edits`가 있거나 `from`과 `to`가 같음 | `rejected{schema}`. Hub는 둘이 같은 제안을 저장하지도 않음 |
| 두 PDF 가운데 하나라도 Hub에 없음 | `rejected{link_target_missing}`. Suggestion은 열린 채 남음 |
| 그 밖 | 아래대로 복사함. `applied`. 복사할 레이어가 없어도 같음 |

- **복사하는 것:** 수락하는 그 순간 `from`에 그리는, `has_ink`인 레이어 전부이고, 뿌리와 형제 둘 다입니다. 보여 준 뒤에 쓴 획은 들어가고, 획을 다 지운 레이어, adopt된 원본, `layer.resolve`에서 진 레이어, purge한 레이어는 들어가지 않습니다. 쪽 번호, 두 Blob, `has_ink`, `author_device_id`가 원래 레이어와 같습니다. Blob을 나눠 쓰므로 overlay도 OCR도 다시 만들지 않습니다.
- **바꾸지 않는 것:** `from`의 레이어와 `to`에 이미 있는 레이어의 행. 두 PDF의 바이트도 그대로입니다.
- **id**는 원래 레이어의 id와 `to`에서 유도합니다. Hub만 계산합니다. 그 id를 Hub가 _가진 적이 있으면_ 그 레이어는 건너뜁니다. 그래서 다른 제안으로 다시 수락해도 겹치지 않고, 새 판에서 이어 쓰거나 고르거나 purge한 것을 되돌리지 않습니다. 복원한 Hub는 백업에 있던 id만 가진 적이 있으므로, 그때는 아래 "복원한 뒤"를 따릅니다.
- **`conflict_of`:** 형제의 복사본은 뿌리의 복사본을 가리킵니다. 그 복사본을 전부터 갖고 있었으면 그것의 지금 뿌리를 가리킵니다. 뿌리를 복사하지 않았거나(획을 다 지운 뿌리) 그 복사본이 purge한 id이면 `conflict_of`를 적지 않습니다.
- **쪽 수와 쪽 크기는 수락에서 보지 않습니다.** 같다는 판정은 제안을 내는 쪽의 것이고, Blob의 바이트는 바뀌지 않으므로 수락할 때도 맞습니다. 그런 판정 없이 낸 제안이면 `to`에 없는 쪽의 레이어도 그대로 복사됩니다. `layer.save`도 쪽이 PDF에 있는지 보지 않습니다. 화면에 나오지 않을 뿐, 옛 판의 필기는 남아 있습니다.
- **정책:** `to`의 필기는 두 PDF의 정책 가운데 엄격한 쪽을 따릅니다. 복사본만이 아니라 `to`에 전부터 있던 필기와 나중에 쓴 필기도 같습니다. `from`도 이월을 받은 PDF면 그 앞 판까지 이어서 따릅니다. 옛 판의 정책을 나중에 조이면 다음 호출부터 새 판의 필기에도 듭니다. Hub는 이 짝을 수락과 같은 트랜잭션에서 Hub만 쓰는 표에 적습니다. 그 순간 `from`에 `has_ink`인 레이어가 있으면 모두 건너뛰어도 적습니다. **수락이 오지 않아도 적을 때가 있습니다.** 어느 레이어의 id가 다른 PDF의 레이어에서 유도한 복사본의 id이면, Hub는 그 레이어를 받을 때 두 PDF의 짝을 적습니다. 두 레이어 가운데 어느 것이 먼저 오든, 제안을 기각했든, 앞 레이어를 purge했든 같습니다. 그래서 수락 전으로 복원한 Hub에 복사본의 save가 먼저 와도 옛 판의 정책을 따릅니다. `to`의 쪽 내용과 그 PDF 자체의 정책은 바뀌지 않습니다.
- **옛 판을 purge하면** 그때 `from`의 필기에 듣던 유효 정책(앞 판의 것까지)이 그 짝에 남고, 더 느슨하게 할 수 없습니다. 같은 PDF를 다시 넣으면 남긴 정책과 지금 정책 가운데 엄격한 쪽입니다. `to`를 purge하면 짝도 지웁니다. 가운데 판을 purge하면(A→B→C의 B) A와 C의 짝을 적으므로, C의 필기는 B가 남긴 정책과 A의 지금 정책을 함께 따릅니다.
- **보내는 순서:** Hub는 수락할 때 가진 것만 복사합니다. 그래서 필기를 쓰는 클라이언트는 `from`에 쓴 자기 save 가운데 수락보다 먼저 만든 것의 답(거절 포함)이 모두 온 뒤에 그 수락을 보냅니다. **기다리는 수락보다 뒤에 만든 것 가운데 다음은 그 수락도 기다립니다:** `to`에서 나가는 이월의 수락, `from`과 `to`의 필기 op 전부(`layer.save`, `layer.adopt`, `layer.resolve`). 수락이 이어지면 끝까지 그렇습니다. 앞지르면 이월이 비거나, 고르기가 아무것도 하지 않거나, 수락한 뒤 옛 판에서 쓰고 지운 것이 새 판에 섞입니다. `to`의 save가 앞지르면 Hub는 그 사본을 `conflict_of` 없는 레이어로 만들고 수락은 그 id를 건너뛰므로, 두 사본의 충돌이 사라지고 고르기가 듣지 않습니다. 그 밖의 것은 기다리지 않습니다. 복원 뒤에 다시 보낼 때도 같습니다.
  - 어느 기다림이든 먼저 만든 것만 보므로 서로 기다리는 일이 없고, 앞선 것의 답이 오면 끝납니다. Hub가 거절했거나 이 기기에 파일이 없어 보낼 수 없게 된 것도 답입니다.
  - 값: 옛 판에 먼저 쓴 필기의 파일이 올라가지 않는 동안, 수락한 뒤 두 판에 쓴 필기도 늦게 갑니다.
  - 보내지 않은 save를 다음 save로 바꾸는 클라이언트는 둘 사이에 그 PDF가 `from`이나 `to`인 수락이 있으면 바꾸지 않습니다. 이미 답을 받은 수락도 그렇습니다. 복원 뒤에 그 자리에서 다시 가기 때문입니다. 바꾸면 뒤에 쓴 필기가 수락을 앞지르고, `from`이면 수락할 때 있던 필기가 이월에서 빠집니다.
- **복원한 뒤:** 수락하기 전의 백업으로 복원하면 다시 온 수락이 다시 복사합니다. 수락보다 먼저 온 `layer.save`가 복사본을 그 id로 만들었으면 겹치지 않습니다. 수락, 필기, 고르기, 이어 쓰기를 모두 한 iPad에서 했고 **그 제안이 백업에 있으면** 위 순서대로 오므로 전과 같습니다. **수락한 기기와 필기한 기기가 다르면**(Hub의 Inbox나 Android에서 수락했거나 iPad가 둘) 서로 기다리지 못합니다. 잃는 획은 없지만 다음은 남습니다.
  - 한 iPad가 새 판에서 한 `layer.resolve`가 다른 기기의 수락보다 먼저 오면 고르기는 아무것도 하지 않고, 수락이 버린 필기까지 되돌립니다.
  - 새 판의 사본을 이어받은 `layer.adopt`가 다른 기기의 수락보다 먼저 와서 거절되고 그 "본 모습"이 새 레이어로 저장되면, 수락한 복사본과 함께 두 번 보입니다. 옛 판의 레이어를 이어받은 adopt가 다른 기기의 수락보다 먼저 왔을 때도, 그 복사본은 id가 전과 달라 새 판에 이미 있는 필기와 겹칩니다.
  - 다른 기기가 옛 판에 쓴 필기가 아직 오지 않았으면 따라가지 않고 옛 판에만 남습니다. 수락한 기기는 그것을 알지 못합니다.
  - Hub의 Inbox에서 한 수락은 백업에 없으면 다시 오지 않습니다. 그 복사본에 iPad가 쓴 save만 돌아오고, 쓰지 않은 복사본은 다시 수락해야 생깁니다.
  - **제안보다 앞선 백업이면** 한 iPad에서 모두 했어도 전과 같아지지 않습니다. 복원한 Hub가 다시 내는 제안은 id가 달라, 다시 온 수락은 `rejected{deleted}`입니다. 새 판의 저장만 받아들여져 그 사본은 `conflict_of` 없는 레이어가 되고, 고르기는 아무것도 바꾸지 않습니다. 새 제안을 수락하면 버린 필기가 충돌 표시 없이 돌아올 수 있습니다. 옛 판에 풀지 않은 충돌이 있었고 그 사이로 복원했을 때입니다. 잃는 획은 없습니다.
- **옛 판의 정책이 붙지 않는 때:** 짝은 수락이나 복사본의 id로만 압니다. 다음은 그것만으로 알 수 없습니다.
  - 새 판을 purge하고 같은 파일을 다시 넣은 뒤, 거절된 필기를 새 id로 다시 저장한 것.
  - 수락 전으로 복원한 Hub에 복사본의 save만 오고 옛 판의 레이어가 끝내 오지 않은 것(그 필기의 파일을 기기에서 잃음). 옛 판의 레이어가 오면 묶입니다.
  - 옛 판의 레이어가 없는 복원된 Hub에서 사본의 adopt가 거절되고, 그 "본 모습"이 새 id로 저장된 것.
  - 다시 오지 않은 수락의 새 판에 전부터 있던 필기. 그 새 판에 복사본이 하나라도 돌아오면 함께 묶입니다.
  - 두 번 이월한 사본(A→B→C)만 돌아오고 가운데 레이어가 아직 오지 않은 것. 가운데 레이어가 오면 묶입니다.
  - 가운데 판에서 이어 쓴(adopt) 레이어의 복사본이, 그 판을 purge한 뒤에 수락 없이 온 것. 이어 쓴 레이어의 id는 첫 판을 말하지 않습니다. purge할 때 첫 판에서 온 정책까지는 따르지만, 그 뒤에 첫 판을 조인 것은 들지 않습니다.
- **한계:** 수락한 뒤 옛 판에 쓴 것은 따라가지 않습니다. 쪽 안에서 내용이 밀린 것은 Hub가 알지 못하므로 화면이 그렇게 말합니다.
- **더는 맞지 않는 제안:** 제안을 거두는 것은 제안을 내는 쪽의 일입니다(아래 "제안을 내는 때"). 수락은 Suggestion이 열려 있는지만 봅니다.
- **옛 앱**은 이 action을 모르므로 보여 주고 기각만 합니다. 기각은 되돌릴 수 없으므로 그런 앱에 제안이 가지 않게 올립니다. 이월은 필기가 있어야 제안되므로, Hub를 먼저, 이어서 두 앱을 올리고, 필기는 그다음에 시작합니다. 이미 필기가 있고 `carry_ink`를 모르는 앱이 깔려 있으면 Hub를 `6044f394`로 올리고, 두 앱, 이 Hub의 순서로 합니다. `6044f394`는 이월을 제안하지 않고 수락만 압니다.

**제안을 내는 때 (#17 PR7c).** 다음이 모두 참인 동안 Hub는 그 두 PDF에 열린 제안을 하나 둡니다. Hub만 정하고, 클라이언트는 받은 제안을 보이기만 합니다.

1. 새 판의 원본에서 옛 판의 원본으로 가는 Relation `supersedes`가 있고, 옛 판이 **바로 앞 판**입니다. 두 원본이 다른 판을 거쳐서도 이어지면 바로 앞이 아닙니다. 그래서 A→B→C에서 C가 A도 `supersedes`해도 A→C는 제안하지 않습니다. A의 필기가 B를 거쳐서도 오면 C에 두 번 그려지기 때문입니다. 지금 B로 이월할 수 있는지는 보지 않습니다. 나중에 B가 여는 PDF가 바뀌어 이월할 수 있게 되기도 합니다. 앞뒤는 `supersedes`와 이미 한 이월로 함께 봅니다. 두 판이 서로의 앞이라고 이어지면(순환) 그 사이에는 제안하지 않습니다.
2. `from`과 `to`는 두 원본에서 **지금 열리는 PDF**이고(위 "material vector"), 서로 다릅니다. PPTX와 HWP는 렌디션입니다.
3. `from`에 그리는, `has_ink`인 레이어가 있습니다.
4. 두 PDF의 쪽 수가 같고 **모든 쪽의 표시 크기**가 같습니다. 필기가 없는 쪽도 봅니다. 수락한 뒤가 아니라 수락하는 순간의 필기를 옮기므로, 어느 쪽에 쓰게 될지 모르기 때문입니다. 표시 크기는 `strokes`의 `page_box`와 같은 뜻입니다: CropBox에서 MediaBox 안의 부분에 회전을 적용한 너비와 높이(pt). 0.01 pt까지의 차이는 소수 표기의 차이로 보고 같다고 합니다. 회전 값은 견주지 않습니다. 좌표가 이미 회전을 적용한 것이기 때문입니다.

- **참이 아니게 되면 거둡니다.** Suggestion은 `superseded`가 됩니다. 사용자의 결정이 아니므로 다시 참이 되면 새 제안을 냅니다. 재처리로 새 렌디션이 열려 `to`가 바뀌면 옛 제안을 거두고 새 쌍을 다시 봅니다.
- **순서는 상관없습니다.** 필기, `supersedes`, 렌디션, 재처리, purge, 복원이 어떤 순서로 와도 남는 제안은 그때의 상태만으로 정해집니다.
- **수락했거나 기각한 (`from`, `to`)는 다시 제안하지 않습니다.** 재처리로 렌디션의 바이트가 바뀌면 다른 쌍이므로 한 번 더 나올 수 있습니다. 어느 한쪽을 purge하면 그 결정도 지워집니다(아래 한계).
- **Artifact `page_match`:** 4가 참인 두 PDF마다 하나이고 제안의 출처입니다. `subject_ref`는 `blob:<to>`, `input_hashes`는 `to`와 `from`, 본문은 `artifact/body`입니다(block 하나: `block_type` `page_match`, payload `pages`, refs는 두 PDF의 `document`. `fixtures/valid/artifact/body/page_match.json`). 쪽이 맞지 않으면 Artifact도 제안도 없습니다. provider를 부르지 않습니다. `comparison`(두 파일의 글을 견준 것)과 다른 type이라 서로의 current를 밀어내지 않습니다. 클라이언트는 이 type을 몰라도 되고, 모르는 type은 전처럼 두기만 합니다.
- **한계:**
  - **가운데 판을 건너 제안하지 않습니다.** 가운데 판의 쪽이 다르거나, 그 판으로의 이월을 기각했거나, 그 판이 PDF를 열지 않아도 그렇습니다. 그때 A의 필기는 C로 가지 않고 A에 남습니다.
  - **필기가 두 번 그려질 수 있습니다.** 앞뒤가 나중에 바뀔 때입니다. ① A→C를 이월한 뒤에 가운데 판 B를 넣고 A→B, B→C를 수락. ② A→B와 A→C를 이월한 뒤에 C가 B도 `supersedes`하게 하고 B→C를 수락. ③ A→B→C를 이월한 뒤에 B를 purge했고 C가 A를 바로 `supersedes`해서 나온 A→C를 수락. 카드가 그 쪽에 이미 필기가 있다고 말하므로 기각하면 됩니다.
  - **결정한 쌍이 다시 나올 수 있습니다.** 한쪽 PDF를 purge하고 같은 파일을 다시 넣어 `supersedes`를 다시 이으면 수락했거나 기각한 쌍도 새 제안이 됩니다. 수락했던 쌍이면 전에 복사한 것을 다시 만들지 않으므로 새로 옮길 필기가 없을 수 있습니다.
  - **견주지 못하면 제안하지 않습니다.** 두 PDF를 견주는 job(`compare.pages`)이 끝내 실패하거나 취소되면, 사용자가 Hub의 Jobs에서 다시 시도할 때까지 그 쌍에는 제안이 없습니다.

화면이 말하는 것: 어느 파일에서 어느 파일로인지, 지금 옮길 쪽 수, 그 가운데 `to`에도 그런 레이어가 있는 쪽 수, 옛 판의 필기는 남는다는 것, 새 판의 필기가 전부터 있던 것까지 옛 판의 정책도 따른다는 것, 밀린 내용은 알아차리지 못한다는 것. 수락이 위 순서 때문에 기다리는 동안에는 옛 판의 필기를 먼저 보낸다고 말합니다. Hub의 화면은 수락이 실제로 복사할 쪽만 세고, 건너뛸 쪽 수를 따로 말합니다. 앱은 `from`에 그리는, `has_ink`인 레이어가 있는 쪽을 캐시에서 셉니다. 유도한 id는 모르므로 전에 이월한 쪽도 옮길 쪽과 _이미 필기가 있는 쪽_ 으로 셉니다.

### `strokes.v1`의 좌표와 점

좌표는 PDF 사용자 공간의 점 `(X, Y)`(원점 좌하단)를 쪽 상자 `[left, bottom, right, top]`와 회전으로 옮긴 표시 방향 좌표입니다. **쪽 상자는 CropBox와 MediaBox의 교집합이고, CropBox가 없으면 MediaBox입니다.** PDF의 상자는 두 모서리를 어느 순서로든 적을 수 있으므로, 먼저 `left < right`, `bottom < top`이 되게 바로잡은 뒤 교집합을 구합니다. 교집합의 너비나 높이가 0 이하면 그 쪽에는 필기하지 않습니다. 회전은 `/Rotate`를 360으로 나눈 나머지(0 이상)입니다. -90은 270, 450은 90입니다. `u = (X - left) / (right - left)`, `v = (top - Y) / (top - bottom)`일 때:

| `rotation` | `x` | `y` | `page_box` |
|---|---|---|---|
| 0 | `u` | `v` | 쪽 상자의 너비, 높이 |
| 90 | `1 - v` | `u` | 높이, 너비 |
| 180 | `1 - u` | `1 - v` | 너비, 높이 |
| 270 | `v` | `1 - u` | 높이, 너비 |

- 이 식을 `tests/test_strokes.py`가 fixture와 맞춥니다. `cropped_page_turned_<회전>` 넷은 CropBox가 있는 한 쪽을 네 회전으로 담고, `page_turned_by_minus_90`은 `/Rotate -90`, `page_whose_crop_box_passes_its_media_box`는 MediaBox보다 큰 CropBox, `page_without_a_crop_box`는 원점이 0이 아닌 MediaBox만 있는 쪽입니다. 각 fixture의 마지막 점은 쪽 밖입니다. 쪽 밖의 점은 그대로 두고 그릴 때 자릅니다.
- **점은 곡선 위의 점입니다.** 읽는 쪽은 이웃한 점을 선분으로 잇고, 굵기와 `opacity`는 두 점 사이에서 직선으로 변하며, 끝은 둥급니다. 점 하나는 그 굵기의 둥근 점입니다. PencilKit의 `PKStrokePath`가 담는 control point는 곡선 위에 있지 않으므로 그대로 적지 않고, 곡선에서 촘촘히 뽑아 적습니다.
- 점의 `width`는 그 점에서 획의 `width`를 대신합니다(필압). 단위는 `page_box`의 pt입니다. 점의 `opacity`(0–1)는 `color`의 알파에 곱하고, 없으면 1입니다.
- 상한: 좌표는 ±100, 굵기와 쪽 크기는 1,000,000 pt, 파일은 32 MiB, 객체와 배열이 겹친 깊이는 파일 자신을 세어 64입니다(점은 5). 넓힐 수는 있어도 좁힐 수는 없습니다. 쓰는 쪽은 저장하기 전에 좌표를 소수 5자리로 반올림하고 ±100 안으로 자르고, 굵기를 0보다 크고 1,000,000 이하로, `opacity`를 0–1로 맞춥니다. 점 하나만 벗어나도 그 쪽의 save 전체가 `rejected{schema}`이고 그 답이 기억되며, 두 앱의 codec은 상한을 검사하지 않습니다. 파일 크기와 깊이는 스키마가 보지 못하므로 Hub가 봅니다. 32 MiB 안이어도 읽는 데 메모리가 768 MiB보다 더 드는 파일(빈 배열 천만 개 같은 것)은 Hub가 읽지 못한 것으로 답합니다. 점으로 채운 32 MiB는 228 MiB가 들었습니다(로컬, 합성).
- 모르는 `ink`는 `pen`처럼 그립니다. 모르는 멤버는 무시하고, `v`가 더 큰 파일도 아는 멤버로 읽습니다.
- **획이 아닌 내용을 담는 쓰는 쪽은 `v`를 올립니다.** 글만 있는 쪽을 `v: 1`로 쓰면 옛 Hub가 `has_ink`를 거짓으로 적어, 그 쪽의 렌디션이 새 렌디션에 가려집니다(`forward/annotation_layer/strokes/text_notes_in_a_newer_version`).

## Artifact 본문

텍스트 계열 Artifact의 `content_blob`은 `artifact/body` envelope JSON `{v, blocks:[{id, block_type, text?, payload?, refs:[Locator]}]}`입니다(D13, #5 결정 8). `artifact_type`마다 본문 스키마가 envelope을 좁힙니다: `extraction`(`artifact/extraction`), `identify`(`artifact/identify`), `transcript`(`artifact/transcript`), `lecture_note`(`artifact/lecture_note`). 하네스는 이 스키마들을 다른 Hub 송신 모양처럼 왕복하고 forward를 디코드합니다. 앱이 본문을 여는 함수(Kotlin `ArtifactBody.read`, Swift `ArtifactBody.read`)를 거칩니다: Kotlin은 다섯 본문 스키마 모두, Swift는 `body`·`lecture_note`·`transcript`입니다. 이 함수는 1 MiB를 넘는 본문을 읽지 않습니다.

`rendition`은 envelope을 쓰지 않습니다. `content_blob`이 렌디션 PDF Blob 그 자체이고, 필기 레이어가 고정되는 Blob도 이것입니다(D12). 무엇의 렌디션인지는 `artifact_type`, `subject_ref`(`blob:<원본>`), `pipeline_version`이 말합니다. Hub가 만든 렌디션에는 마지막 `startxref` 바로 앞에 원본을 적은 PDF 주석 한 줄이 있습니다(`%CampusLife-rendition-of:<원본 sha256> <이 줄을 뺀 PDF의 sha256> <MAC>`). 복원 뒤 Hub가 스스로 읽어 필기를 이어 주는 데만 쓰고, 자기가 바로 그 바이트에 쓴 줄만 믿습니다(D42). 클라이언트는 읽지 않습니다.

`overlay`도 envelope을 쓰지 않습니다. `content_blob`은 strokes Blob 하나를 그린 PDF이고, `subject_ref`는 `blob:<strokes_blob>`, `input_hashes`는 그 strokes 하나입니다(#17 결정 3, D42). 클라이언트가 믿어도 되는 것은 다음과 같습니다. Hub의 `tests/test_overlay_drawing.py`가 PDFium이 그린 픽셀로 확인합니다.

- **크기와 좌표:** 쪽은 언제나 하나이고 크기는 strokes의 `page_box` `w`×`h` pt입니다. MediaBox의 원점은 0이고 CropBox와 `/Rotate`는 없습니다. 이미 표시 방향이므로 **돌리거나 자르지 않고**, 화면에 보인 쪽(쪽 상자와 회전을 적용한 것)의 네 변에 맞춰 늘려 그 위에 그립니다.
- **바탕은 투명합니다.** 잉크 말고는 아무것도 그리지 않습니다. 흰 바탕을 채우고 그리면 쪽이 가려집니다. 투명도와 soft mask를 씁니다.
- **획:** 이웃한 점을 잇는 선분, 고르게 변하는 굵기와 `opacity`, 둥근 끝입니다. 한 획은 자기 위를 다시 지나도 한 번만 칠합니다. 뒤의 획이 앞의 획을 덮습니다. 쪽 밖은 잘립니다. 잉크의 이름은 모양을 바꾸지 않습니다: `pen`, `pencil`, `marker`, 모르는 `ink` 모두 `color`·`width`·`opacity`대로 그립니다. 색은 DeviceRGB로 적습니다.
- **모르는 `v`나 멤버:** 아는 멤버로 그립니다. 아는 획이 하나도 없으면 빈 쪽입니다.
- **어느 레이어에 있나:** 그리는 레이어 가운데 `has_ink`가 참인 것의 지금 strokes입니다. **`has_ink`가 거짓이면 overlay가 없고, 그릴 것도 없습니다.** 앞선 저장본의 overlay는 남아 있을 수도 없을 수도 있습니다. `has_ink`가 참인데 없으면 아직 그리지 않았거나 그리지 못한 것입니다(strokes가 상한에 가까울 때, 크기가 0.001 pt보다 작은 쪽). 필기가 없다고 말하지 않습니다.
- **고르기:** 여럿이면 다른 Artifact와 같이 current입니다. 새 렌더러가 다시 그리거나 Hub가 잃은 파일을 다시 그리면 하나 더 생깁니다. 뒤의 것은 `content_blob`이 같습니다.
- **겹치는 순서:** 한 쪽에 그리는 레이어가 여럿이면 레이어의 `id` 순서로 그리고, 뒤의 것이 위입니다. 형제도 함께 그립니다. Hub 화면이 이 순서입니다.
- 파일은 128 MiB 이하입니다. 그리는 데 드는 시간은 재지 않은 기기에서는 모릅니다.

`web_snapshot`도 envelope을 쓰지 않습니다. `content_blob`은 Hub가 `url`이 있는 Capture(subject `capture:<id>`)의 페이지를 가져와 받은 응답 본문 바이트 그대로이고, `web_snapshot` Locator가 가리키는 Blob도 이것입니다(D13). 입력 Blob이 없으므로 `input_hashes`는 빈 배열입니다. Blob에서 파생하는 `extraction`·`rendition`·`identify`는 `input_hashes`가 1개 이상이어야 합니다. purge가 파생 Artifact를 `input_hashes`와 `content_blob`으로 찾기 때문입니다(D2). 유효 정책은 입력이 없으므로 subject Capture의 것을 씁니다(#8). 가져온 시각은 `created_at`, 리다이렉트 뒤 최종 URL과 매개변수를 뺀 media type은 Hub 소유 멤버 `fetched{final_url, media_type}`에 있고, 200 응답만 저장하므로 상태 코드는 없습니다. `artifact_type`이 `web_snapshot`이면 `fetched`가 필수입니다. 다른 객체처럼 `fetched`도 열려 있어 모르는 멤버를 무시합니다.

어느 type이 JSON 본문 스키마를 갖는지는 `tests/test_schema_conventions.py`의 `ARTIFACT_BODY_SCHEMAS`가 고정하고, 바이트 자체가 본문인 type(`rendition`, `overlay`, `web_snapshot`)은 `BYTES_AS_BODY`가 고정합니다.

- `blocks`의 순서가 ordinal(0부터)입니다. `refs`는 블록의 근거 위치이고, 비어 있으면 근거 없는 블록으로 표시합니다. 모르는 `block_type`은 `text`만으로 표시하고 `payload`는 해석하지 않습니다.
- 알려진 `block_type`은 `block_type`의 `examples`입니다(D20: 규범 목록). 문서 추출기(#6), 한글 문서 추출기(#7), 코드·자막·압축·미디어 추출기(#13, D33), 강의 노트(#8)가 정한 어휘는 다음과 같습니다. `tests/test_open_closed.py`의 `KNOWN_BLOCK_TYPES`가 목록을 고정합니다.

  | `block_type` | 뜻 | `payload` |
  |---|---|---|
  | `heading` | 제목 | `{level}`: 개요 깊이, 가장 바깥이 1인 정수. payload가 있으면 `level`이 있어야 합니다. |
  | `paragraph` | 본문 문단 | 없음 |
  | `page` | PDF 쪽 하나, ref는 보통 그 쪽(`pdf_page`). 텍스트 층이 없는 쪽은 `text`가 없고 본문에 `no_text_layer` warning이 붙습니다. | 없음 |
  | `table` | 문서 안의 표. `text`는 행을 LF로, 칸을 탭으로 잇고, 칸 안의 탭·줄바꿈은 공백으로 씁니다. 병합 칸은 왼쪽 위 칸에 한 번만 씁니다. 긴 표는 행 사이에서 여러 블록으로 나뉩니다. | v1에는 없음 |
  | `table_row` | 시트나 구분자 파일(CSV·TSV)의 행 하나. ref는 보통 그 행에서 값이 있는 첫 칸부터 마지막 칸까지의 `sheet_range` 하나입니다. `text`는 그 범위의 칸을 탭으로 잇습니다. 빈 칸은 빈 문자열로 자리를 지키고, 칸 안의 탭·줄바꿈은 공백 하나로 씁니다. 그래서 n번째(0부터) 탭 필드는 범위의 첫 열 + n번째 열이고 `formulas` 키와 대응합니다. | `{formulas?}`: 수식이 있는 칸만 담습니다. 키는 칸 하나의 절대 주소입니다(A1, 대문자, `$` 없음). 값은 통합 문서에 저장된 수식 문자열이고 `=`로 시작하지 않습니다(스키마가 막음). `text`에는 캐시값이 들어갑니다. 수식이 없으면 `formulas`가 없고, 빈 map은 쓰지 않습니다. 키가 그 블록의 행 안에 있는 칸인지는 계약이 보지 않고, Hub 추출기 시험(#6 PR3)이 확인합니다. |
  | `table_header` | 아래 열들의 머리글 행. payload가 없는 것 말고는 `table_row`와 같습니다. | 없음 |
  | `notes` | 슬라이드의 발표자 노트, ref는 보통 그 슬라이드(`slide`). | 없음 |
  | `footnote` | 워드프로세서 문서의 각주나 미주 하나. 문단을 LF로 잇습니다. 앵커한 문단과, 그 문단에서 먼저 시작한 것(표, 글상자, 캡션, 다른 각주·수식) 뒤에 놓입니다. 그래서 한 문단에 앵커한 것들은 그 문단 바로 뒤에 시작한 순서대로 놓입니다. 표 칸 안에 앵커했으면 그 표 뒤에 놓입니다. ref는 보통 `doc_path`입니다(#7). | 없음 |
  | `equation` | 수식 하나. `text`는 한컴 수식 스크립트입니다(HWP, HWPX). 놓이는 자리는 `footnote`와 같습니다(#7). | 없음 |
  | `code` | 소스 파일, 구조화 텍스트(JSON, XML, YAML), 노트북 셀의 한 부분. `text`는 쓰인 그대로의 줄이고, 실행하지 않고 읽기만 합니다. ref는 보통 `line_range`이고, 노트북은 markdown 셀 heading 아래의 `doc_path`입니다(#13). | 없음 |
  | `cue` | 자막 큐 하나(SRT, VTT, SMI). `text`는 큐의 줄을 LF로 잇습니다. ref는 보통 자막 파일의 `media_time`(`blob` 앵커, 큐의 시작에서 끝까지)입니다(#13). | 없음 |
  | `archive_listing` | 압축 파일(ZIP)의 멤버 경로(`archive_member`와 같은 경로)를 압축 파일 순서대로 한 줄에 하나씩. 안쪽 압축 파일의 멤버는 `member` 배열 순서대로 바깥부터 ` › `(공백, U+203A, 공백)로 이어, 안쪽 압축 파일의 줄 바로 뒤에 적습니다. 블록 상한을 넘으면 `table`처럼 줄 사이에서 여러 블록으로 나뉩니다. ref는 보통 압축 파일의 `document`입니다. 멤버에서 읽은 블록은 그 멤버를 `archive_member`로 인용합니다(#13). | `{executables?}`: 바이트가 프로그램처럼 시작하는(`MZ`, ELF, `#!`) 멤버의 줄을 블록 안 순서대로 담습니다. 없으면 `executables`도 payload도 없고, 빈 배열은 쓰지 않습니다(스키마가 막음). 각 값이 그 블록 text의 한 줄인지는 계약이 보지 않고, Hub 추출기 시험(#13 PR4)이 확인합니다. 클라이언트는 표시만 하고 실행하지 않습니다. |
  | `question` | 학생이 생각해 볼 질문(#8 결정 15). `text`(필수)가 질문이고 답은 없습니다. | 없음(있으면 거부) |
  | `quiz` | 객관식 문제(#8 결정 15). `text`(필수)가 문제입니다. 이것을 옮겨 담는 카드 Item은 `flashcard`의 `fields.mcq`이고, `choices`와 `answer`는 같은 정의를 씁니다(#66 결정 5). | `{choices, answer, explanation?}`: `choices`는 보이는 순서의 비어 있지 않은 문자열 2개 이상, `answer`는 맞는 보기의 번호(0부터)이고 `choices` 수보다 작습니다(규칙 `choice_index`, 스키마가 표현할 수 없어 Hub 검증기가 거부). `explanation`은 풀이이고 없으면 빠집니다. |
  | `media_info` | 오디오·비디오 파일의 컨테이너가 적은 정보. ref는 보통 `document`입니다. 전사와 프레임은 추출이 아닙니다(#8). | `{duration_ms?, tracks}`: `tracks`는 필수이고 컨테이너 순서의 트랙 배열입니다(비어 있을 수 있음). `duration_ms`는 컨테이너가 적은 길이(0 이상)이고, 적지 않았거나 읽을 수 없으면(fragmented MP4의 mvhd 0, timescale 0) 없습니다. 트랙 컨테이너가 없는 파일(MP3, AAC, WAV)은 오디오 트랙 하나입니다. 트랙은 열린 객체 `{type, codec?, duration_ms?, language?, sample_rate?, channels?, width?, height?}`이고, `type`은 열린 값(`audio`, `video`, `subtitle`)이고, 다른 handler의 트랙(tmcd·hint·meta)은 내지 않습니다. `language`는 ISO 639-2/T 소문자 세 글자(MP4 mdhd와 같음)이고, `und`와 MOV 숫자 코드이면 없습니다. `codec`은 컨테이너가 부르는 이름(MP4 sample entry의 `mp4a`, `avc1` 등)이고, 출력 가능한 ASCII이며 양 끝 공백이 없습니다. 파일이 적지 않은 멤버는 없습니다. |

  - 추출기가 위치를 확신할 수 없는 블록은 `document`를 인용합니다(#6 결정 9, D13). 그리드(1,048,576행, XFD열)를 넘는 구분자 파일의 행, 읽지 못한 시트 이름이 그런 경우입니다. 이때 행의 탭 필드는 열과 대응하지 않지만 `formulas` 키는 여전히 절대 주소입니다(valid `rows_without_a_place`). 스키마는 block_type별로 ref kind를 강제하지 않습니다.

  - payload는 열려 있습니다. 알려진 payload의 모르는 멤버, payload를 정의하지 않은 type의 payload(새 Hub가 `table`에 더한 멤버 등)는 무시합니다(forward `known_payload_unknown_members`). 예외로 `formulas`의 이름은 멤버가 아니라 칸 주소라서 열림 시험에서 면제됩니다(`KEYED_BY_CELL`).
- 본문 Blob의 바이트는 `canonical_json(body)`입니다(비교기와 같은 함수). 그래서 같은 본문은 같은 Blob이고, 그 Blob을 입력으로 받는 job(#8)의 job_key가 흔들리지 않습니다. Hub가 쓸 때 지킵니다(#5 PR2).
- block `id`는 Hub가 만드는 소문자 hex SHA-256이고 본문 안에서 하나뿐입니다. LLM은 이 id로만 인용합니다(D13). 클라이언트는 id를 다시 계산하지 않고 그대로 보존합니다.
- extraction 본문은 추출기 하나의 한 버전이 한 params로 Blob 하나(`blob`, Artifact의 `subject_ref`는 `blob:<blob>`)에서 읽은 블록입니다. `extractor.params`는 필수이고, params가 없는 추출기는 `{}`입니다. 규칙 두 개는 Hub 검증기만 봅니다.
  - `block_id`: 블록 `id`는 `canonical_json([blob, extractor.id, extractor.version, extractor.params, ordinal])`의 SHA-256입니다. 같은 Blob·추출기·버전·params이면 id가 같습니다. 버전이나 params(예: 같은 Blob을 Markdown과 plain으로 읽음)가 다르면 다른 Artifact에 다른 id가 생기고, 옛 Artifact는 남습니다.
  - 상한 표의 해시는 id에 넣지 않습니다. 같은 (blob, 추출기, 버전, params) 안에서 상한을 바꿔 다시 추출하면, 같은 ordinal이 다른 내용으로 같은 id를 가질 수 있습니다. 그래서 인용의 기준은 그 subject의 `current` extraction Artifact 하나입니다(#8).
  - `block_anchor`: 모든 ref는 kind와 상관없이 `blob`이 본문의 `blob`과 같고 `capture`가 없습니다. 모르는 kind도 예외가 아닙니다. 그래서 추출 블록의 `media_time`은 `blob` 앵커만 씁니다(D33). 추출기 출력은 신뢰할 수 없는 입력이고 이 규칙은 Hub 검증기만 읽기 때문입니다. 정확한 위치를 모르는 블록은 `document`를 씁니다.
- transcript 본문(`artifact/transcript`, #8 결정 2)은 음성 인식이 세그먼트 Blob 하나(`blob`, Artifact의 `subject_ref`는 `blob:<세그먼트>`)에서 들은 것을 말한 순서의 블록으로 담고, 블록마다 `text`가 있습니다. Hub는 `paragraph`만 쓰지만 `block_type`은 다른 본문처럼 열린 값입니다(Hub 시험이 확인, #8 PR3). 블록마다 ref가 1개 이상이고 모두 `media_time`이며, 규칙 `block_anchor`로 본문 `blob` 앵커만 씁니다. 녹음 전체의 위치는 저장하지 않고 필요할 때 timeline으로 계산합니다(위 "timeline vector").
- lecture_note 본문(`artifact/lecture_note`, #8 결정 3·7·15)은 강의 세션 하나(`subject_ref`는 `item:<lecture_session>`)의 입력(전사, 사진, 문서)으로 모델 호출 한 번이 쓴 노트입니다. 블록은 읽는 순서이고 `heading`, `paragraph`(수식은 text에 씀), `question`, `quiz` 등입니다. ref는 모델이 인용한 입력 블록을 Hub가 Locator로 바꾼 것이고(D13), 녹음의 자리는 timeline이 있으면 Capture 앵커, 없으면 세그먼트 Blob 앵커 `media_time`입니다. ref가 없는 블록은 근거 없음으로 표시합니다. `warnings[].code`는 열린 값이고 지금은 `inputs_excluded`(provider가 받을 수 없는 정책의 입력을 노트에서 뺌, payload `{count}` 필수, #8 결정 7) 하나입니다.
- transcript와 lecture_note의 블록 id는 `canonical_json([job_key, ordinal])`의 SHA-256입니다(job_key는 그 Artifact의 것). 계약은 본문 안에서 id가 겹치지 않는지만 봅니다(규칙 `unique_block_id`). 만드는 법은 Hub 시험이 확인합니다.
- 본문·블록 크기(블록 수, `text` 길이 등) 상한은 계약에 두지 않습니다. #5 PR2의 상한 표(S7)가 Hub에서 강제합니다.
- identify 본문(`artifact/identify`)은 Blob 바이트가 보여 주는 형식(`media_type`, 바이트로 더 가를 수 없으면 `text/plain` 같은 계열)과 판별기 `identifier`만 담고 `blocks`는 비어 있습니다. 파일 이름·신고 MIME으로 좁힌 값은 Attachment마다 Hub가 계산해 `detected_mime`에 씁니다. 이름과 바이트가 어긋난다는 사실은 저장하지 않습니다.
- extraction `warnings[].code`는 읽지 못했거나 일부만 읽은 이유입니다(`no_text_layer`, `limit_reached`, `replaced_characters`, `objects_skipped`: 그림·도형·포함 객체를 블록 없이 건너뜀, `syntax_error`: 소스나 구조화 텍스트가 파싱되지 않아 구조 없이 줄로 읽음, `outputs_skipped`: 노트북 셀 출력을 뺌, `member_unreadable`: 압축 파일 멤버를 읽지 못해 목록에만 둠, `malformed_cues`: 시각을 읽지 못한 자막 큐를 뺌). warning은 성공하거나 일부만 읽은 본문에만 붙습니다. 처리 결과(`outcome_code`)는 ProcessingJob이 가지며 본문에 싣지 않습니다(D1).

## ConflictRecord

ConflictRecord(`conflict_record/conflict_record`)는 patch가 제출했지만 Hub가 쓰지 않은 값을 보존하는 Hub 소유 엔터티이고, 변경 피드에 `entity: conflict_record` 행으로 옵니다(D18, D24). 하네스는 다른 Hub 송신 모양처럼 왕복하고 forward를 디코드합니다.

- Mutation 하나에 기록 하나이고 `id`는 그 Mutation의 `mutation_id`입니다. 결과의 `conflict_record_ids`가 이 id를 가리킵니다.
- `entity_ref`는 patch가 가리킨 엔터티(`item:<id>` 등)입니다.
- 열린 기록은 `set`(제출한 change를 patch의 set 모양 그대로)을, 해소된 기록은 `set` 대신 `resolved {at, mutation_id}`를 가집니다. 스키마는 둘 중 정확히 하나를 요구합니다. **클라이언트는 `set`이 있을 때만 열린 기록으로 봅니다.** 기록을 닫는 새 방식은 `resolved` 안의 멤버(예: `resolved.how`)로 더하고, 둘 다 없는 제3의 상태로는 더하지 않습니다. 그래서 옛 클라이언트도 열림과 해소를 그대로 가립니다(forward `resolved_unknown_member`).
- `set`의 키는 같은 계약의 열 이름이라 Suggestion `patch_item`의 `set`처럼 열려 있지 않습니다(`tests/test_open_closed.py`의 `FREE_FORM_IN_FEED`). 각 change 객체와 `resolved`는 열려 있습니다.
- 기록의 tombstone(`deleted: true`)은 기록이 대상 엔터티와 함께 지워졌다는 뜻이고, 해소할 것이 남지 않습니다.

## 주인 기기 vector (#311)

데이터의 주인 기기(D50)가 지켜야 할 규칙입니다. 표는 `owner/owner.sql`(`ddl/client.sql`과 함께 씀), 규칙은 `owner/vectors/<operation>/<이름>.json`입니다. 답은 Windows Hub 프로그램이 적었습니다. `fixtures/`에 두지 않는 것은 Kotlin과 Swift의 하네스가 그 파일 수를 세기 때문입니다.

**입력은 모두 파일 안에 있습니다.** 구현은 시계, 기기, 저장소를 스스로 읽지 않고 vector가 준 것을 씁니다. `about`은 그 vector가 보이는 것을 말합니다. **vector는 사람이 알아야 할 규칙마다의 보기이지 규칙 전부가 아닙니다.** 나머지는 `services/agent/tests/owner_cases.py`가 무작위로 묻습니다(아래 "무작위 비교").

| operation | 입력 | 답 |
|---|---|---|
| `apply` | `now`, `device_id`(보낸 기기), `stored_blobs`, `answered`, `before`, `batch` | `results`, `after` |
| `purge` | `now`, `stored_blobs`, `before`, `purge {blob_sha256, item_ids}`(`item_ids`는 사용자가 함께 지우기로 고른 Item) | `result`(`purged`·`refused`), `removed_blobs`, `after` |
| `purge_capture` | `now`, `stored_blobs`, `before`, `capture_id` | `result`(`purged`·`refused`), `removed_blobs`, `after` |
| `expire` | `now`, `before`, 사용자가 고른 것이면 `item_ids` | `expired`(휴지통에서 나간 Item의 id, 먼저 지운 것부터. 사용자가 고른 것이면 id 순서), `after` |
| `media_type` | `bytes`, `original_filename`, `declared_mime` | `detected_mime`(열 수 없거나 받지 않는 파일이면 `null`) |
| `canonical_json` | `json`(글로 된 JSON) | `canonical`, `sha256` |

- `before`와 `after`의 멤버는 표의 이름이고 그 안의 멤버는 열의 이름입니다. `data`는 행의 JSON입니다. `entity_cache`와 `tombstone`은 rev 순서, `created_content`는 (entity, id) 순서로 적었고, **순서가 아니라 행의 집합으로 견줍니다**. `data`도 JSON 값으로 견줍니다.
- `apply`의 `after`에는 `answered`가 더 있습니다: batch 뒤에 기억하는 답 전부입니다(mutation_id 순서, 역시 집합). 입력의 `answered`와 같은 모양입니다. `retry`와 `not_attempted`는 기억하지 않고, `duplicate`는 처음 답만 남습니다.
- **쓰는 순서는 rev에 보입니다.** `capture.commit`은 Capture, 보낸 순서의 Attachment, Relation(link마다 Attachment 순서). Tag 삭제는 Relation(id 순서), Tag. purge는 Relation, Attachment, recall, Item, ConflictRecord, 표시하는 Item이고 저마다 id 순서입니다. expire는 Item마다 ConflictRecord, Relation, recall, Item이고 역시 id 순서입니다. 표시하는 Item의 순서만 Hub와 다릅니다: Hub는 만든 순서인데 주인의 표에는 그 순서가 없습니다(D50).
- `purge_capture`는 사용자가 담은 것 하나를 통째로 지우는 것입니다(D55). 이 Capture만의 파일인 Blob을 sha256 순서로 하나씩 `purge`하고(고른 Item 없이), 그다음 남은 것을 Relation, Attachment(다른 Capture에도 있는 Blob의 것), Capture, ConflictRecord, 표시하는 Item의 순서로 저마다 id 순서로 씁니다. 표시하는 것은 Capture를 Locator로 인용한 Item이고(이미 표시된 것은 그때의 시각을 지키고 다시 쓰지 않음), Relation으로만 이어진 Item은 그대로 남습니다. 지운 Capture의 commit이 다시 오면 `applied`이고 아무것도 쓰지 않습니다(`apply/writes_to_a_purged_capture`). Hub에는 이것을 부르는 화면이 없고, 답하려고 `purge.purge_capture`가 있습니다.
- `results`는 배열 그대로 견줍니다. `applied_fields`와 `conflicted_fields`는 `set`의 멤버 순서입니다.
- `stored_blobs`는 **파일이 있는** Blob입니다. 표에 이름만 있는 것은 넣지 않습니다.
- `answered`는 batch에 다시 온 Mutation에 전에 준 결과입니다. `duplicate`의 `original`이 됩니다.
- `batch`는 순서대로 처리하고 Mutation마다 transaction이 하나입니다.
- `bytes`는 조각의 목록입니다: `text`는 UTF-8, `hex`는 16진수이고, `times`가 있으면 그만큼 되풀이합니다.
- `expire`는 휴지통에 30일 넘게 있던 Item을 보냅니다. 시각만 보는 Hub의 규칙이며 `now`에 견줍니다. 풀지 않은 ConflictRecord가 있는 Item은 남습니다. 주인 기기는 여기에 규칙 하나를 더합니다: 기기의 시계가 앞으로 갔다 와도 일찍 보내지 않도록, 시계가 아닌 것으로 30일이 지난 것을 아는 rev까지만 보냅니다(D50). vector는 그 rev를 가장 큰 것으로 두고 풉니다. `item_ids`가 있으면 사용자가 휴지통에서 고른 것을 그 자리에서 완전히 지우는 것이고, 시각을 묻지 않습니다(D53). 휴지통에 없는 것과 풀지 않은 ConflictRecord가 있는 것은 골라도 남습니다. Hub에는 그런 명령이 없으므로 만료 규칙에 날수를 0으로, 시각을 맨 끝으로 주어 묻습니다.
- `media_type`의 이름 표는 Hub의 `extract/formats.py` `FORMATS`, 바이트의 규칙은 `extract/sniff.py`입니다. `FORMATS`의 확장자마다 vector가 있습니다(`named_*`와 형식마다의 것).
- `canonical_json`의 `json`은 요청 본문처럼 읽습니다: 정수는 정확히, 소수는 double로.
- Hub는 commit을 받은 뒤 `capture.ingest` job이 Capture를 새 rev로 한 번 더 보냅니다. 적용기의 규칙이 아니므로 vector에는 없습니다.

**만들기:** `services/agent`에서 `uv run python tests/owner_vectors.py`. 묻는 것은 `tests/owner_scenarios.py`에 있고, vector 파일은 손으로 고치지 않습니다. 실행할 때마다 같은 바이트입니다. `tests/test_owner_vectors.py`가 파일만 읽어 Hub에 다시 묻고, 만든 것과 바이트로 견주고, `ANSWERS`에 적은 답(op, entity, 결과나 이유)과 `FORMATS`의 확장자가 모두 있는지 봅니다. `ANSWERS`에는 op마다 나올 수 있는 답이 모두 있지만, 모든 entity마다 있지는 않습니다. `tests/test_owner.py`(이 패키지)는 행이 표와 스키마에 맞는지 봅니다.

**무작위 비교:** `services/agent`에서 `uv run python tests/owner_cases.py <디렉터리> [--seed N] [--cases N]`. 씨앗에서 표, batch, purge, purge_capture, expire(저마다 batch 하나를 먼저 적용한 뒤), 파일, JSON을 만들어 Hub에 묻고 `<operation>.jsonl`에 vector와 같은 모양으로 한 줄씩 적습니다. 저장소에는 넣지 않습니다. purge, purge_capture, expire에는 batch의 답(`results`)이 더 있고, 앞의 둘에는 거절한 까닭(`why`), expire에는 batch를 적용한 시각(`applied_at`)도 있습니다. `android` CI가 만들고 Kotlin 적용기가 모두 다시 풉니다(`OwnerComparisonTest`). operation마다 정한 건수에 모자라거나 답의 가짓수가 적으면 실패합니다. PR과 main은 `owner_cases.py`의 `SEED` 하나만 써서 실패가 그 변경 때문임을 알 수 있고, 새 씨앗은 workflow를 손으로 실행해(`owner_seed`) 물어봅니다. 규칙을 바꾸면 `SEED`도 바꿉니다. 씨앗과 답마다의 횟수를 적으므로, 어긋난 줄은 `--seed`와 `--only apply/123`으로 다시 만듭니다. 어긋난 것은 작게 줄여 `owner_scenarios.py`에 vector로 더합니다.

**덮지 않는 것**
- `suggestion.accept`, `suggestion.dismiss`(#315). `layer.save`, `layer.adopt`, `layer.resolve`(필기, #316).
- 검증기가 거절하는 Mutation의 `schema`: `fixtures/invalid/mutation`이 보고, 거기에 없던 몇 가지만 여기에 있습니다(`create_courses_the_contract_refuses` 등). 저장된 행을 봐야 아는 `schema`는 여기에 보기가 있습니다: 종류에 없는 field와 꼭 있어야 하는 field, 날짜와 `all_day`, 시작과 끝.
- Capture나 그 파일을 Artifact나 필기가 가리킬 때의 `purge_capture`: Kotlin 모듈은 거절합니다(#315, #316, `OwnerTest`).
- purge가 지우거나 멈추는 Artifact, Suggestion, 필기, 업로드, job과, 이미 지운 Artifact를 거쳐 이어지는 출처. 글이 인용한 strokes는 있습니다.
- purge가 적어 둔 파일의 삭제(`purged_blob`)와, 기기의 시계가 틀렸을 때 휴지통이 기다리는 것(D50). 앞의 것은 앱이, 뒤의 것은 Kotlin 모듈의 `OwnerTest`와 앱이 시험합니다.
- Outbox의 body에 지운 것의 내용이 없는 것과 purge가 전송 표의 행을 지우는 것(D50, `owner/owner.sql`). Hub에는 이 표가 없어 답할 수 없습니다. 앞의 것은 Kotlin 모듈의 `OwnerTest`가 시험합니다. 뒤의 것은 앱이 시험합니다: 주인에게는 `blob_transfer`가 없고 `local_attachment`의 행은 `CapturesTest`가 봅니다(D51).
- Hub의 답이 Python 버전에 따라 다른 파일. ZIP64의 끝 기록이 스스로 말하는 자리와 다른 곳에 있는 ZIP을 3.12.13의 `zipfile`은 거절하고 3.12.10(`hub` CI의 Windows)은 받습니다. Kotlin 모듈은 거절합니다(`MediaTypeTest`). 무작위 비교는 `android` CI(Ubuntu)의 Python으로만 답을 만듭니다.
- 멤버가 10,000개를 넘는 ZIP과, 휴대폰의 메모리와 시간을 지키려고 Kotlin 모듈이 Hub보다 먼저 거절하는 파일(`apps/android/README.md`의 "주인 기기의 규칙"). Kotlin 모듈의 `MediaTypeTest`가 시험합니다.

## HTTP 표면 (OpenAPI)

`openapi/sync.yaml`(OpenAPI 3.1)이 sync 포트의 경로, 상태 코드, 미디어 타입, 인증(Bearer), 헤더를 적습니다. 본문·쿼리·경로 파라미터·헤더의 모양은 모두 `schemas/`의 JSON Schema를 `$ref`하며 이 문서에 따로 정의하지 않습니다(D17). 검사는 `uv run openapi-spec-validator openapi/sync.yaml`과 pytest(`tests/test_openapi.py`)입니다.

- `tests/test_openapi.py`는 operation마다 상태 코드별 본문 스키마와 헤더(어느 헤더 컴포넌트인지까지), 파라미터(`in`·`required`·스키마), 요청 본문을 표로 정확히 비교합니다. 엔드포인트를 더하거나 고치면 그 표도 함께 고칩니다.
- 모든 operation이 400(`invalid_request`·`not_canonical`·`contract_too_old`)을 가집니다. `GET /v1/hub`만 `contract_too_old`를 내지 않습니다. 너무 오래된 클라이언트도 여기서 `min_contract_version`을 읽고 스스로 멈춥니다.
- 어느 operation이든 Hub 헤더를 단 500(`internal_error`)이 올 수 있습니다. 상태 표에는 적지 않습니다. `CampusLife-Hub-Id`가 없는 응답(Hub가 꺼졌을 때 `tailscale serve`가 내는 502 등)은 Hub에 닿지 못한 것으로 보고 backoff한 뒤 다시 보냅니다.
- 업로드를 열 때 Hub에 Blob을 받을 공간이 없으면 400 `hub_storage_full`입니다. 형식 오류(`invalid_request`)와 달리 영구 실패가 아니므로 나중에 다시 엽니다.
- `POST /v1/mutations`의 배치는 Mutation 1–200개입니다. Outbox가 더 길면 여러 배치로 나눠 차례로 보냅니다.
- 결과 행에 실을 `mutation_id`를 읽을 수 없는 항목(없음, UUIDv4가 아님)이나 이 Hub가 아직 적용하지 않는 op의 항목이 하나라도 있으면 배치 전체가 400 `invalid_request`이고 아무것도 적용되지 않습니다. 클라이언트는 그 항목을 고치거나 빼고 나머지를 다시 보냅니다. 스키마만 어긴 Mutation은 200 안의 `rejected{schema}`입니다.
- pairing offer(`device/pairing_offer`)는 Hub의 "장치 추가" 화면이 QR로 보여 주는 JSON `{hub_url, hub_id, secret}`입니다. `hub_url`은 경로 없는 https origin(`https://<host>` 또는 `https://<host>:<port>`)이고, 클라이언트는 그 뒤에 `/v1/pair` 같은 경로를 붙여 보냅니다. QR로 받은 `hub_id`는 pair 응답의 `CampusLife-Hub-Id`와 같아야 합니다(D3).
  - 호스트는 소문자(MagicDNS 이름이 소문자), 포트는 1–65535, 전체 길이는 267자 이하입니다. Hub가 내는 `hub_url`에는 `:443`을 쓰지 않습니다. 스키마는 `:443`을 막지 않으므로(같은 origin) 클라이언트는 `hub_url`이 아니라 `hub_id`로 Hub를 가립니다.
  - 수동 코드는 secret만 담습니다. Hub는 소문자 hex 4자 묶음 여덟을 `-`로 이어 보여 줍니다(`aaaa-aaaa-…`). 사용자가 `hub_url`을 따로 입력하고, 클라이언트는 입력에서 공백과 `-`를 빼고 소문자로 바꿔 `secret`으로 보내며, `hub_id`는 pair 응답의 `CampusLife-Hub-Id`에서 얻습니다.
- pairing(`device/pair_request`)의 `platform`은 `android`·`ipados`만 받습니다. `windows_hub`는 Hub 자신의 Device 행입니다. `device_name`·`app_version`·`last_error` 같은 표시 문자열은 제어문자, 줄·문단 구분자(U+2028, U+2029), 양방향 서식 문자(U+202A–U+202E, U+2066–U+2069)를 받지 않습니다.
- 토큰 재발급 `POST /v1/devices/me/token`은 지금 토큰으로 인증하고 본문 없이 보내며, 응답은 `device/pair_response` 모양입니다. 이전 토큰은 새 토큰이 처음 인증에 성공할 때 폐기되고, 그전까지는 둘 다 유효합니다. 다시 요청하면 또 다른 새 토큰을 돌려주고, 아직 쓰이지 않은 앞의 새 토큰은 그때 무효가 됩니다. Hub는 토큰의 SHA-256만 저장하므로 같은 토큰을 다시 줄 수 없습니다. 응답을 잃어도 손해가 없습니다. 클라이언트는 새 토큰이 한 번 성공할 때까지 지금 토큰을 쥐고 있기 때문입니다.
  - 이렇게 끝난 토큰(폐기된 이전 토큰, 대체된 새 토큰)은 그 뒤 Hub가 모르는 토큰이라 401 `unauthorized`입니다. Device가 revoke된 것이 아니므로 `device_revoked`가 아닙니다.
- 업로드 세션의 키는 (이 Device, sha256)입니다(E19). 같은 sha256으로 열린 세션에 다른 `size`를 보내면 400 `invalid_request`이고, revoke하면 그 Device의 열린 세션이 폐기됩니다(D6). 이미 저장된 Blob의 finalize는 세션이 없어도 200입니다(D7).
- 업로드 chunk 번호는 0부터이고, chunk i는 바이트 `[i*chunk_size, min((i+1)*chunk_size, size))`입니다. chunk는 ceil(size/chunk_size)개이고 `received`의 값은 모두 그보다 작습니다(규칙 `chunk_index`). 크기 0인 Blob은 chunk가 없고 바로 finalize합니다(E19). 경로의 `{i}`는 정수 파라미터라서 스키마는 `07` 같은 선행 0 표기를 거르지 않습니다. 클라이언트는 `7`처럼 선행 0 없이 쓰고, Hub는 그 밖의 표기를 400 `invalid_request`로 거절합니다.
- chunk 본문은 정확히 그 chunk의 길이입니다. Hub는 본문을 읽기 전에 거절할 수 있으면(401, 404, 다른 `Content-Length` 등) 본문을 기다리지 않고 바로 답하고, 남은 본문은 서버가 읽어 버리므로 연결은 계속 쓸 수 있습니다. `Expect: 100-continue`로 보낸 요청이 그렇게 거절되면 클라이언트는 그 연결에 선언한 본문을 마저 보내거나 연결을 닫습니다. 본문 없이 같은 연결에 다음 요청을 보내면 Hub는 그것을 본문의 일부로 읽습니다. 그래서 선언한 길이가 그 요청보다 길면(8 MiB chunk라면 대개 그렇습니다) 응답 없이 keep-alive가 끝날 때까지 기다리다 연결이 닫히고, 짧으면 계약 밖 400 `text/plain` 뒤에 닫힙니다.
- `GET /v1/changes`와 `POST /v1/mutations`는 요청 헤더 `CampusLife-Epoch`(`sync/request_headers`)를 꼭 싣습니다. 값은 클라이언트의 캐시·cursor·보관 Mutation이 속한 Hub epoch(기준 epoch)이고, 처음 `GET /v1/hub`에서 정하며 409 `epoch_changed`를 처리할 때만 바꿉니다. pairing·재pairing·401은 기준 epoch을 바꾸지 않습니다. 없거나 두 번 오거나 형식이 틀리면 400 `invalid_request`, Hub의 epoch과 다르면(복원·이전 뒤) Hub가 **본문을 읽기 전에** 409 `epoch_changed`이고 아무것도 적용하지 않습니다. 다른 operation은 이 헤더를 읽지 않습니다(D24).
  - 409 본문의 `details.epoch`가 Hub의 epoch입니다. 클라이언트는 로컬 트랜잭션 하나로 캐시를 비우고, cursor를 0으로, 기준 epoch을 `details.epoch`로 바꾸고, 보관한 Mutation을 미전송 Mutation 앞에 처음 순서대로 되돌린 뒤 `since=0`부터 받고 모두 다시 보냅니다. 복원된 Hub에 이미 있던 것은 `duplicate`, 잃은 것만 다시 판정됩니다. 몇 번 되풀이해도 같은 끝 상태입니다.
  - 응답의 `CampusLife-Epoch` 헤더는 진단용이고 클라이언트가 비교하지 않습니다.
  - 클라이언트는 Hub가 쓰거나 기록에 남긴 Mutation(`applied`, `conflict`, `conflict_record_ids`가 있는 `rejected`)을 Hub가 정한 답(`applied`·`conflict`·`rejected`)을 받은 시각부터 `SENT_RETENTION_DAYS`(60, `campuslife_contracts.SENT_RETENTION_DAYS`)일 동안 보관합니다. 409 뒤 다시 보내 Hub가 새로 정한 답을 받으면 그 시각부터 다시 셉니다. `duplicate`는 시작점을 옮기지 않고, 앞선 답이 없을 때만 그 시각이 시작점입니다. 답은 Hub가 적용한 뒤에 오므로 60일보다 젊은 백업으로 복원해도 잃지 않고, 적용보다 30일 넘게 늦는 것은 그동안 모든 응답을 잃은 경우뿐이라 Hub는 결과를 적용한 때부터 90일 기억하는 동안 보관 중인 Mutation의 첫 결과를 갖고 있습니다(MULTI-DEVICE §3.3). `capture.commit`은 그 원본을 보관하는 동안 보관합니다. 전에 Hub가 받은 `capture.commit`의 `rejected{id_reuse}`도 `applied`처럼 보관합니다(#218). 그 밖의 `rejected`는 rejected 목록으로 갑니다(MULTI-DEVICE §3.3).
- 쿼리 값(`sync/changes_query`)과 헤더 값은 도착한 그대로의 문자열로 검사합니다. 숫자 문자열(`since`, `Range`, `Content-Range`)의 숫자는 int64 범위 안이고(규칙 `int64_text`: `9223372036854775807`까지), 바이트 범위는 first ≤ last이며 `Content-Range`의 last는 크기보다 작습니다(규칙 `byte_range`). 416은 `Content-Range: bytes */<size>`(`blob/range_not_satisfiable_headers`)를 싣습니다.

## HTTP 헤더 이름

헤더 이름은 대소문자를 구분하지 않고(RFC 9110), HTTP/2는 소문자로 보냅니다. 헤더 스키마(`*_headers`)는 이름을 한 가지 표기(`CampusLife-Hub-Id` 등)로 적으므로, 헤더 묶음을 검사하거나 fixture와 비교하기 전에 이름을 그 표기로 바꿉니다.

- Python 참조 함수: `campuslife_contracts.contract_headers(headers)`. 계약이 정의한 이름은 어떤 대소문자로 와도 계약 표기로 바꾸고, 두 번 오면 `ValueError`입니다. 그 밖의 이름은 그대로 두며, 반복되면 값을 `, `로 잇습니다.
- 헤더 fixture(`fixtures/*/sync/*_headers`, `blob/download_*_headers`, `blob/range_not_satisfiable_headers`, `device/pair_failure_headers`)는 계약 표기를 씁니다. 하네스가 HTTP 응답에서 헤더를 꺼내 비교할 때도 같은 규칙으로 이름을 바꿉니다.

## CI에 넣는 순서 (각 앱 이슈)

1. 하네스를 실행해 `<out>`을 만듭니다(forward 디코드 실패면 여기서 실패).
2. 위 비교기 명령을 실행하고 종료 코드로 판정합니다.
3. cloud_policy vector, from_hash vector, local_time_rule 전개 vector를 돌립니다(하네스의 일부여도 됩니다).

fixture를 추가·수정하는 PR은 이 계약 패키지의 pytest가 먼저 통과해야 하므로, 앱 하네스는 언제나 검증된 fixture만 읽습니다.
