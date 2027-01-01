# 백업의 모양

휴대폰(주인 기기, D50)이 private GitHub 저장소에 두는 백업이 어떤 파일인지 정합니다(#312, D54). 연결, 예약, 화면은 여기에 없습니다.

```
campuslife/backup.json                                  매니페스트 (schemas/backup/manifest.json)
campuslife/rows/<entity>/<h 앞 2자>/<h>.json             행이나 삭제 기록 하나 (schemas/backup/row.json)
draft release campuslife-originals-<n> 의 첨부            원본. <sha256>, 나눈 것은 <sha256>.<k>of<m>
```

- `h`는 행의 `id`(UTF-8)의 sha256을 소문자 hex로 쓴 것입니다. 모든 entity에 같은 규칙입니다. id는 파일 안에 있습니다. `<entity>`는 `[a-z][a-z_]*`, 64자까지이고 모르는 entity도 같습니다.
- 모든 파일의 바이트는 `canonical_json`입니다(줄 끝 없음). 그래서 바뀌지 않은 행은 git에 같은 blob입니다. vector는 `owner/vectors/canonical_json`입니다.
- 행은 변경 피드의 행(`sync/changes_page` `$defs/change`)에 둘을 더한 것입니다: `purged_at`(purge로 지워진 때), `content_sha256`(처음 만든 내용의 sha256. Item, Tag, recall과 지우지 않은 Capture에는 꼭 있음).
- 매니페스트의 field와 까닭은 스키마에 적었습니다. commit, 첨부, 계정, 저장소의 이름은 부르지 않습니다.
- `limits.json`은 한도(바이트)와 나누는 크기입니다. `part_bytes`와 `release_assets`는 쓰는 쪽만 봅니다. 읽는 쪽은 이름의 `<k>of<m>`만 믿습니다.
- `campuslife/` 밖은 읽지도 쓰지도 않습니다. 그 안의 모르는 파일은 지나칩니다.

## 주인의 표와 백업

| 표 | 열 | 어디에 |
|---|---|---|
| `entity_cache` | `entity`, `id`, `rev`, `data` | 백업: 행의 파일 |
| `tombstone` | `entity`, `id`, `rev`, `purged_at` | 백업: 행의 파일, `deleted: true` |
| `created_content` | `entity`, `id`, `content_sha256` | 백업: 그 id의 파일 |
| `owner` | `hub_id`, `change_seq` | 백업: 매니페스트 |
| `owner` | `id`, `epoch`, `device_id` | 새로 만듦: `id`는 늘 0. 되살린 것은 새 epoch이고(D24) 다른 기기. 매니페스트의 epoch은 쓰는 쪽이 견주는 값 |
| `owner_look` | `steady_ms`, `elapsed_ms`, `change_seq`, `outbox_seq` | 두고 감: 그 휴대폰이 켜져 있던 시간. 빈 채로 시작하므로 휴지통의 30일을 다시 셈 |
| `purged_blob` | `sha256`, `written_ms` | 두고 감: 그 휴대폰의 파일 이야기 |
| `mutation_outbox` | `seq`, `mutation_id`, `op`, `entity`, `entity_id`, `body`, `state`, `result`, `answered_at_ms`, `retries` | 두고 감: 결과는 이미 행에 있고, 다시 보낼 기기가 없음 |
| `local_capture` | `id`, `seal`, `draft` | 두고 감: 아직 녹음하는 것. 멈추면 행이 되어 다음 백업에 듦 |
| `local_attachment` | `id`, `capture_id`, `position`, `sha256`, `body` | 두고 감: 위와 같음 |
| `meta` | `id`, `hub_id`, `epoch`, `cursor`, `stopped` | 두고 감: 주인에게는 없는 행 |
| `blob_transfer` | `sha256`, `size`, `state` | 두고 감: 주인에게는 없는 행 |

표 밖의 `owner-made`, GitHub 토큰, 백업의 상태(별도 DB)도 두고 갑니다.

## 쓰기

1. ref가 가리키는 commit 하나를 정하고 그 매니페스트를 읽습니다. epoch이 내 것이 아니면 멈춥니다. 되살린 휴대폰만, 자기가 되살린 저장소에 되살린 epoch이 그대로 있을 때 한 번 이어받습니다. 이때는 바뀐 행이 없어도 자기 epoch의 매니페스트를 바로 commit합니다. 그래야 옛 휴대폰이 멈춥니다.
2. `rev`가 매니페스트의 `change_seq`보다 큰 행만 씁니다. 매니페스트가 이미 내 것이고 쓸 행이 없으면 commit하지 않습니다. 파일을 없애는 일은 없습니다. 지운 행은 삭제 기록으로 바뀝니다.
3. tree, 매니페스트, commit을 만든 뒤 ref를 force 없이 한 번 옮깁니다. **ref가 옮겨진 것이 백업 한 번입니다.** 그 전에 죽으면 아무도 가리키지 않는 object만 남고, 1부터 다시 하면 같은 바이트라 같은 object입니다. 답만 잃었다면 2에서 쓸 것이 없습니다.
4. 원본은 행 뒤에 올립니다. 먼저 release와 첨부의 목록을 읽고, 이름과 `digest`가 맞는 `uploaded`는 건너뛰고, 같은 이름의 다른 것은 지우고 올립니다.

## 읽기

commit을 하나 정해 그 tree만 읽습니다. 경로를 휴대폰의 파일 이름으로 쓰지 않습니다. 내용은 그 commit의 zipball 한 번으로 받습니다. zip의 맨 앞 폴더 이름에는 계정과 저장소의 이름이 있으므로 떼어 내고 적어 두지 않습니다.

목록만 필요할 때: GitHub의 재귀 tree는 100,000개, 7 MB까지이고 넘으면 `truncated: true`입니다. **그런 답은 목록으로 쓰지 않습니다.** 재귀 없이 `campuslife/rows`의 entity, 그 아래의 폴더(entity마다 많아야 256개)를 tree sha로 하나씩 읽습니다. 경로 하나가 80바이트를 넘으므로 100,000개보다 7 MB에 먼저 닿습니다. 다 읽었는지는 매니페스트의 `rows`가 말합니다.

 매니페스트를 먼저 읽고, 행마다 크기, JSON과 스키마, `data`의 `id`·`rev`, 경로, `change_seq`를 차례로 봅니다. 끝으로 행의 수, 서로 다른 `rev`, 가장 큰 `rev` = `change_seq`를 봅니다. 하나라도 틀리면 **행을 하나도 되살리지 않습니다.** 앞의 commit도 저마다 온전한 백업이므로 그것을 고를 수 있습니다. 통과하면 transaction 하나로 빈 주인에 씁니다. `data`는 `canonical_json`으로 저장합니다.

| 까닭 | 사용자에게 하는 말 |
|---|---|
| `no_backup` | "이 저장소에는 백업이 없습니다." |
| `newer_format` | "더 새로운 앱이 만든 백업입니다. 앱을 업데이트한 뒤 복원하세요." |
| `broken_manifest` | "백업의 정보를 읽을 수 없습니다. 이전 백업을 고르세요." |
| `broken_row` | "백업에 읽을 수 없는 항목이 있습니다. 이전 백업을 고르세요." |
| `too_large` | "백업에 너무 큰 파일이 있습니다. 이전 백업을 고르세요." |
| `wrong_path` | "백업의 파일이 다른 자리에 있습니다. 이전 백업을 고르세요." |
| `newer_row` | "백업의 정보보다 새로운 항목이 섞여 있습니다. 이전 백업을 고르세요." |
| `not_whole` | "백업에 빠지거나 더해진 항목이 있습니다. 이전 백업을 고르세요." |
| `not_there` | "이 원본은 백업에 없습니다." |
| `missing_parts` | "이 원본은 일부만 백업되어 있습니다." |
| `wrong_bytes` | "백업에 있는 원본이 처음과 다릅니다." |

끝의 셋은 원본 하나의 일입니다. 행은 그대로 되살리고 그 원본만 없다고 말합니다. 원본이 필요한 것은 Attachment, Artifact, 필기 레이어가 말하는 sha256입니다(D51).

**모르는 것:** 모르는 `format`은 거절합니다. 모르는 entity의 행과 `data` 안의 모르는 field는 그대로 되살리고, 매니페스트와 행의 겉에 있는 모르는 field는 버립니다. 버리면 안 되는 것이나 옛 앱의 스키마가 거절할 것을 더할 때는 `format`을 올립니다. 모르는 field가 있는 Item은 보고 지우고 되돌릴 수는 있지만 고치는 것은 `schema`로 거절됩니다. 앱을 업데이트하면 풀립니다. 복원 전에 그런 행이 있다고 말합니다.

**이력 지우기:** `made_repository_id`가 지금 읽는 저장소의 번호와 같을 때만 줍니다. 나머지(purge한 때, 다른 파일이 있는지)는 삭제 기록과 tree가 말합니다.

## fixture

`fixtures/<종류>/<이름>.json`이고, 읽는 쪽의 입력은 모두 그 안에 있습니다. `files`는 commit의 tree입니다: 경로마다 파일의 글이거나, 조각의 목록(`text`, `times`만큼 되풀이)입니다.

| 종류 | 확인할 것 |
|---|---|
| `written` | `store`와 매니페스트로 `files`를 바이트까지 같게 만들고, `files`에서 `store`를 다시 만듦. `after_a_purge`는 `small`의 다음 백업이고 `forgotten`의 말이 없음 |
| `read` | `files`에서 `store`를 만듦. `repository_id`에서 읽었을 때 `made_by_app` |
| `refused` | `files`를 `reason`과 `path`로 거절함 |
| `originals` | `releases`에서 `sha256`인 원본의 답(`whole`이거나 까닭) |
| `answered` | `backup`에서 만든 주인에게 `batch`를 물으면 `results`와 `after`(`owner/vectors/apply`와 같은 모양) |

**Kotlin에서:** `schemas/`를 `packages/api-contracts/schemas` 위에 겹쳐 놓습니다. 두 스키마의 `$id`와 `$ref`는 그 자리를 전제로 합니다. `apps/android/owner/build.gradle.kts`의 `processResources`에 `from(contractPackage.dir("backup/schemas")) { into("campuslife/contract/schemas") }`를 더하면 `Contract.violations("backup/row", …)`가 읽습니다. 행의 스키마가 닿는 키워드 가운데 `Contract.kt`가 아직 모르는 것은 `x-locator-anchor`(Relation), `x-conflict-not-self`와 `dependentSchemas`(Suggestion)입니다. 모르는 키워드를 만나면 예외이므로 먼저 더합니다. 시험은 `OwnerVectorsTest`처럼 fixture 자리를 system property로 받습니다. 참조 구현은 `../tests/backup_repository.py`입니다.

**만들기:** `services/agent`에서 `uv run python tests/backup_fixtures.py`. 손으로 고치지 않습니다. `store`와 `answered`의 답은 Hub의 것입니다.
