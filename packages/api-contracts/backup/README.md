# 백업의 모양

휴대폰(주인 기기, D50)이 private GitHub 저장소에 두는 백업이 어떤 파일인지 정합니다(#312, D54). 연결, 예약, 화면은 여기에 없습니다.

```
campuslife/backup.json                                  매니페스트 (schemas/backup/manifest.json)
campuslife/rows/<entity>/<h 앞 2자>/<h>.json             행이나 삭제 기록 하나 (schemas/backup/row.json)
draft release campuslife-originals-<n> 의 첨부            원본. <sha256>, 나눈 것은 <sha256>.<k>of<m>
```

- `h`는 행의 `id`(UTF-8)의 sha256을 소문자 hex로 쓴 것입니다. 모든 entity에 같은 규칙입니다. id는 파일 안에 있습니다. `<entity>`는 `[a-z][a-z_]*`, 64자까지이고 모르는 entity도 같습니다.
- 모든 파일의 바이트는 `canonical_json`입니다(줄 끝 없음). 그래서 바뀌지 않은 행은 git에 같은 blob입니다. vector는 `owner/vectors/canonical_json`입니다.
- 행은 변경 피드의 행(`sync/changes_page` `$defs/change`)에 둘을 더한 것입니다: `purged_at`(purge로 지워진 때), `content_sha256`(처음 만든 내용의 sha256. Capture, Item, Tag, recall에는 지운 뒤에도 꼭 있음). 기록째 지운 Capture(D55)의 삭제 기록에도 이 둘이 있고, 글은 없습니다. 사용자가 붙인 파일의 이름(Attachment의 `title`)은 행의 `data`에 있습니다.
- **영구 규칙: 어느 `format`의 매니페스트도 `campuslife/backup.json`에 있는 `manifest_bytes`(10,000) 이하의 JSON object이고, 맨 바깥에 `format`이 1 이상의 정수로 있습니다.** 그래야 옛 앱도 모르는 것임을 압니다. 나중 format이 더 말할 것이 있으면 다른 파일에 둡니다.
- 매니페스트의 field와 까닭은 스키마에 적었습니다. commit, 첨부, 계정, 저장소의 이름은 부르지 않습니다.
- `limits.json`은 한도(바이트)와 나누는 크기입니다. `tree_entries`, `tree_bytes`, `part_bytes`, `release_assets`는 쓰는 쪽만, `part_choices`는 읽는 쪽만 봅니다. 읽는 쪽은 이름의 `<k>of<m>`만 믿습니다.
- `campuslife/` 밖은 쓰지 않고, 읽을 때 zipball에 딸려 온 것은 풀지 않고 버립니다. 그 안의 모르는 파일은 지나칩니다. `campuslife/rows/` 아래에서는 이름이 `.json`으로 끝나지 않는 것만 지나치고, 다음 백업이 그것을 뺍니다. `.json`으로 끝나면 제자리에 있는 행이어야 합니다.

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
| `emptied_log` | `id`, `change_seq` | 두고 감: 그 휴대폰의 `owner.db-wal`을 어디까지 비웠는지. 되살린 것은 빈 채로 시작해, 삭제 기록이 있으면 첫 정리가 한 번 비움 |
| `mutation_outbox` | `seq`, `mutation_id`, `op`, `entity`, `entity_id`, `body`, `state`, `result`, `answered_at_ms`, `retries` | 두고 감: 결과는 이미 행에 있고, 다시 보낼 기기가 없음 |
| `local_capture` | `id`, `seal`, `draft` | 두고 감: 아직 녹음하는 것. 멈추면 행이 되어 다음 백업에 듦 |
| `local_attachment` | `id`, `capture_id`, `position`, `sha256`, `body` | 두고 감: 위와 같음 |
| `meta` | `id`, `hub_id`, `epoch`, `cursor`, `stopped` | 두고 감: 주인에게는 없는 행 |
| `blob_transfer` | `sha256`, `size`, `state` | 두고 감: 주인에게는 없는 행 |

표 밖의 `owner-made`, GitHub 토큰, 백업의 상태(별도 DB)도 두고 갑니다.

## 쓰기

**백업은 내용으로 견줍니다. `rev`로 보낼 것을 고르지 않습니다.** head가 이 휴대폰의 앞 상태가 아닐 수 있습니다: 이전 commit에서 되살렸거나, 옛 휴대폰이 한 번 더 썼거나, DB의 마지막 쓰기를 잃었거나, 남이 파일을 고쳤을 때입니다. `rev`는 백업을 언제 깨울지만 정합니다. 참조는 `next_backup`입니다.

1. 저장소의 기본 브랜치 → commit → tree → `campuslife`의 tree를 읽고 매니페스트를 봅니다. 아래의 표에 걸리면 **아무것도 쓰지 않고** 사용자에게 묻습니다.
2. 행, 삭제 기록, `created_content`, `change_seq`를 **읽기 transaction 하나로** 읽습니다(`store_of`). 따로 읽으면 그사이의 쓰기가 반만 들어가고, 5의 증거는 통과하지만 복원이 거절하거나 행이 빠진 commit이 됩니다. 보내기 전에 가장 큰 `rev` = `change_seq`, 서로 다른 (entity, id)의 수 = `rows`를 보고 아니면 보내지 않습니다. 가진 행 모두의 바이트를 만들고, 휴대폰에서 파일마다 git blob sha를, 폴더마다 git tree sha를 셈합니다. `campuslife/rows`의 tree sha가 head와 같고 매니페스트의 `hub_id`, `epoch`, `change_seq`, `rows`, `made_repository_id`도 같으면 commit하지 않습니다.
3. 다르면 위에서부터 sha(와 mode)가 다른 폴더만 `GET git/trees/{sha}`로 읽습니다. 새 행과 다른 행은 넣고, `campuslife/rows` 아래의 내 것이 아닌 파일은 뺍니다(`sha: null`). 다만 그 파일이 행의 이름(`<entity>/<h 앞 2자>/<h>.json`)이면 빼지 않고 `behind`로 묻습니다. **뺄 것을 넣을 것보다 먼저 보냅니다.** 폴더가 설 자리에 파일이 있을 수 있습니다. 매니페스트는 늘 함께 씁니다.
4. `POST git/trees`에 글을 `content`로 묶어 보냅니다. 첫 요청의 `base_tree`는 head의 tree, 다음부터는 앞 요청의 답입니다. 묶음은 `limits.json`의 `tree_entries`개까지, 파일 글의 합이 `tree_bytes`까지이고, 그보다 긴 행은 혼자 갑니다. 합은 JSON에 넣기 전의 글만 셉니다: 따옴표와 `\`, 경로가 붙은 요청은 더 깁니다(1 MB의 글이 1.3 MB쯤).
5. 만들어진 tree의 `campuslife/rows` sha가 2에서 셈한 것과 같은지 봅니다. **그것이 commit이 휴대폰의 행과 같다는 증거입니다.** 다르면 commit하지 않고 1부터 한 번 더 하되, 뺄 것을 따로 한 요청으로 먼저 보냅니다. 또 다르면 멈추고 말합니다: "백업하지 못했습니다. GitHub에 만들어진 내용이 이 휴대폰의 기록과 달라 올리지 않았습니다. 앞의 백업은 그대로 있습니다."
6. 1에서 읽은 commit 하나를 parent로 commit을 만들고 ref를 force 없이 한 번 옮깁니다. **ref가 옮겨진 것이 백업 한 번입니다.** 그사이 head가 바뀌었으면 거절되므로 1부터 다시 합니다. 그 전에 죽으면 아무도 가리키지 않는 object만 남습니다. 답만 잃었다면 다음에는 2에서 끝납니다.
7. 원본은 행 뒤에 올립니다. 먼저 release와 첨부의 목록을 읽고, 이름과 `digest`가 맞는 `uploaded`는 건너뛰고, 같은 이름의 다른 것은 지우고 올립니다.

| 까닭 | 사용자에게 하는 말 | 언제 |
|---|---|---|
| `another_phone` | "이 저장소에는 다른 휴대폰이 쓴 백업이 있습니다. 그 백업을 복원하거나, 이 휴대폰의 내용으로 이어 갈 수 있습니다." | 매니페스트의 epoch이 내 것이 아님 |
| `behind` | "백업에 이 휴대폰에 없는 기록이 있습니다. 휴대폰에서 사라졌거나, 누가 저장소에 더한 것일 수 있습니다. 백업을 복원하거나, 이 휴대폰의 내용으로 이어 갈 수 있습니다." | epoch은 내 것인데 매니페스트의 `change_seq`가 내 것보다 크거나, 이 휴대폰에 행도 삭제 기록도 없는 행의 파일이 있음 |
| `unreadable_head` | "저장소에 있는 백업의 정보를 읽을 수 없습니다. 이전 백업을 복원하거나, 이 휴대폰의 내용으로 이어 갈 수 있습니다." | 매니페스트를 읽을 수 없거나, 없는데 행은 있음 |

- **묻지 않고 덮어쓰는 commit은 하나입니다(`over`).** 되살린 휴대폰은 자기가 되살린 바로 그 commit의 sha를, "이어 가기"를 고른 사용자는 물었을 때의 head의 sha를 둡니다. head가 그 commit이면 위의 표를 보지 않습니다. 다른 commit이면 다시 묻습니다. 앞의 commit은 어느 경우에나 남습니다.
- 되살린 휴대폰은 바뀐 행이 없어도 자기 epoch의 매니페스트를 바로 commit합니다. 그래야 옛 휴대폰이 `another_phone`에 걸려 멈춥니다.
- **한 epoch에서 (entity, id)는 주인을 떠나지 않습니다.** 지운 행은 삭제 기록을 남기고 그것은 영구합니다(`owner.sql`). 그래서 내 epoch의 head에 내가 모르는 행의 파일이 있으면 휴대폰이 행을 잃은 것입니다. 수나 `change_seq`가 같아도 그렇습니다. 남이 더한 행도 똑같이 보이므로 함께 묻습니다. 다른 폴더는 어차피 읽으므로 요청은 늘지 않습니다.
- `newer_format`은 `over`여도 쓰지 않습니다. 앱을 업데이트해야 합니다. `manifest_bytes`를 넘는 매니페스트도 같습니다: 무엇인지 말할 수 없습니다. 영구 규칙을 어긴 `format`(글, 0)은 상한 매니페스트이고 `unreadable_head`입니다.
- **어느 ref인가:** 쓰는 쪽도 읽는 쪽도 저장소의 기본 브랜치입니다. 이름은 짐작하지 않고 `GET /repos/{owner}/{repo}`의 `default_branch`를 받아 기억합니다. 백업할 때의 답이 기억과 다르면 새 기본 브랜치로 바꾸어 기억합니다. 되살리는 휴대폰은 기본 브랜치만 보기 때문입니다.
- **parent는 1에서 읽은 그 commit입니다.** 나중에 다시 읽은 head를 parent로 쓰면 남의 commit을 묻지 않고 덮습니다.
- **빈 저장소**(앱이 막 만든 것도)에는 head가 없고 ref를 만들 수도 없습니다. `PUT contents/campuslife/README.md`로 첫 commit과 기본 브랜치를 만든 뒤 1부터 합니다.
- **되살린 휴대폰은 매니페스트의 `made_repository_id`를 그대로 이어 씁니다.** 잇지 않으면 "이력 지우기"가 사라집니다.
- API의 답은 폴더의 mode를 `040000`으로 적지만 tree object 안에서는 `40000`입니다. 폴더는 이름 끝에 `/`가 있는 것처럼 차례를 정합니다. 답이 `truncated: true`이면 목록으로 쓰지 않습니다.

### 비용

| | 읽는 요청 | 만드는 요청 |
|---|---|---|
| 첫 백업, 15,000행 | 6개와 쓰는 것마다 하나 | **33**: tree 31, commit 1, ref 1 (빈 저장소면 34) |
| 보통 백업, 20행 바뀜 | 35개쯤: 다른 폴더마다 하나(29)와 1, 5의 것들, 쓰는 것마다 하나 | 3 |
| 보통 백업, 200행 바뀜 | 210개쯤 | 3 |
| 행이 그대로일 때 | 6 | 0 |
| 모든 폴더가 다를 때 | 2,600개쯤 | 첫 백업과 같음 |

- GitHub의 한도(문서 `rest/using-the-rest-api/rate-limits-for-the-rest-api`, `best-practices…`, `troubleshooting…`, 2027-01-01에 읽음): 시간당 5,000, 만드는 요청은 분당 80과 시간당 500, 분당 900점(GET 1, 그 밖 5), 쓰는 요청 사이 1초, 요청 하나의 처리 10초. 첫 백업은 1초씩 띄워도 분당 80과 시간당 500 안입니다. 행마다 `POST git/blobs`를 부르면 15,000 / 500으로 30시간이라 쓰지 않습니다. 모든 폴더가 다를 때는 분당 900점 때문에 3분쯤 걸립니다.
- 요청의 수는 참조로 합성 15,000행(entity 10가지, 모두 7.5 MB)을 돌려 센 것입니다. 행의 길이는 #312의 합성 학기(14,240행, 7.7 MB)에 맞췄습니다.
- "쓰는 것마다 하나"는 앱이 쓰기 바로 앞에서 저장소가 아직 비공개이고 쓸 수 있는지 묻는 것입니다(D56). 참조는 세지 않습니다. 앱이 가짜 GitHub에 물은 수는 첫 백업 읽기 43과 쓰기 34(빈 저장소), 1행 바뀜 14와 3, 그대로 6과 0입니다.
- 셈: 15,000행의 글과 sha를 모두 만드는 데 PC의 Python으로 0.15초, 앱의 Kotlin으로 0.05–0.13초입니다(D58). 휴대폰에서는 재지 않았습니다(#53).
- `tree_entries`와 `tree_bytes`는 우리가 정한 값입니다. 요청 하나의 크기 한도는 문서에 없습니다. 10초를 넘겨 끊기면 묶음을 반으로 줄이고, 혼자 간 행도 끊기면 그 행은 `POST git/blobs`로 먼저 보내고 tree에는 그 `sha`를 넣습니다. GitHub에서 재지 않았습니다(#53).

## 읽기

commit을 하나 정해 그 tree만 읽습니다. 경로를 휴대폰의 파일 이름으로 쓰지 않습니다. 먼저 tree에서 `campuslife/` 아래 파일마다 blob sha의 목록을 얻고, 내용은 그 commit의 zipball 한 번으로 받습니다. zipball은 저장소 전체이므로, 재귀 tree의 `size`를 더해 다른 파일이 많으면 받기 전에 크기를 말합니다. zip의 맨 앞 폴더 이름에는 계정과 저장소의 이름이 있으므로 떼어 내고 적어 두지 않습니다.

**어떻게 받았든 파일마다 blob sha를 tree와 견줍니다.** 저장소의 `.gitattributes`는 zipball의 글을 바꾸거나(`ident`, `export-subst`) 파일을 뺄 수 있습니다(`export-ignore`). 다르거나 없는 파일은 `GET git/blobs/{sha}`로 다시 받고 또 견줍니다. 그래도 다르면 전송의 실패이고 백업의 잘못이 아닙니다. 파일마다 한 요청이라 폴더가 통째로 빠졌다면 시간당 5,000개로 받습니다. 참조는 `fetched`입니다.

목록: GitHub의 재귀 tree는 100,000개, 7 MB까지이고 넘으면 `truncated: true`입니다. **그런 답은 목록으로 쓰지 않습니다.** 재귀 없이 `campuslife/rows`의 entity, 그 아래의 폴더(entity마다 많아야 256개)를 tree sha로 하나씩 읽습니다. 경로 하나가 80바이트를 넘으므로 100,000개보다 7 MB에 먼저 닿습니다(항목 하나 300바이트로 셈하면 23,000행쯤). 다 읽었는지는 매니페스트의 `rows`가 말합니다.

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

끝의 셋은 원본 하나의 일입니다. 온전한 후보가 하나라도 있으면 됩니다. 같은 이름의 첨부가 여러 release에 있으면 `digest`가 서로 다른 것을 모두 후보로 보고, 나눈 조각은 release마다 그 안의 것으로(없는 조각만 다른 release에서) 한 번씩 맞춰 본 뒤, 섞은 짝을 `part_choices`번까지만 봅니다. 그 안에 없으면 `wrong_bytes`입니다. 조각이 많으면 짝이 2의 거듭제곱으로 늘기 때문입니다. 행은 그대로 되살리고 그 원본만 없다고 말합니다. 원본이 필요한 것은 Attachment, Artifact, 필기 레이어가 말하는 sha256입니다(D51).

**모르는 것:** 모르는 `format`은 거절합니다. 모르는 entity의 행과 `data` 안의 모르는 field는 그대로 되살리고, 매니페스트와 행의 겉에 있는 모르는 field는 버립니다. 버리면 안 되는 것이나 옛 앱의 스키마가 거절할 것을 더할 때는 `format`을 올립니다. 모르는 field가 있는 Item은 보고 지우고 되돌릴 수는 있지만 고치는 것은 `schema`로 거절됩니다. 앱을 업데이트하면 풀립니다. 복원 전에 그런 행이 있다고 말합니다.

**이력 지우기:** `made_repository_id`가 지금 읽는 저장소의 번호와 같을 때만 줍니다. 나머지(purge한 때, 다른 파일이 있는지)는 삭제 기록과 tree가 말합니다.

## fixture

`fixtures/<종류>/<이름>.json`이고, 읽는 쪽의 입력은 모두 그 안에 있습니다. `files`는 commit의 tree입니다: 경로마다 파일의 글이거나, 조각의 목록(`text`, `times`만큼 되풀이)입니다.

| 종류 | 확인할 것 |
|---|---|
| `written` | `store`와 매니페스트로 `files`를 바이트까지 같게 만들고, `files`에서 `store`를 다시 만듦. `after_a_purge`와 `after_a_purge_that_keeps`는 `small`의, `after_a_capture_purge`는 `after_a_file_is_named`의 다음 백업이고, `forgotten`의 말이 없고 `stays`의 말이 있음 |
| `read` | `files`에서 `store`를 만듦. `repository_id`에서 읽었을 때 `made_by_app` |
| `refused` | `files`를 `reason`과 `path`로 거절함 |
| `next` | head가 `commit`이고 그 tree가 `head`일 때 `store`와 `manifest`의 다음 commit이 바꾸는 것 `sent`(없앨 파일은 `null`이고 먼저 보냄, commit하지 않으면 `sent`가 `null`), 그 뒤 `campuslife/rows`의 git sha `rows_tree`(행이 없으면 `null`). 묻거나 멈추면 `reason` |
| `originals` | `releases`에서 `sha256`인 원본의 답(`whole`이거나 까닭) |
| `answered` | `backup`에서 만든 주인에게 `batch`를 물으면 `results`와 `after`(`owner/vectors/apply`와 같은 모양) |

**Kotlin에서:** `schemas/`를 `packages/api-contracts/schemas` 위에 겹쳐 놓습니다. 두 스키마의 `$id`와 `$ref`는 그 자리를 전제로 합니다. `apps/android/owner/build.gradle.kts`의 `processResources`에 `from(contractPackage.dir("backup/schemas")) { into("campuslife/contract/schemas") }`를 더하면 `Contract.violations("backup/row", …)`가 읽습니다. 행의 스키마가 닿는 키워드 가운데 `Contract.kt`가 아직 모르는 것은 `x-locator-anchor`(Relation), `x-conflict-not-self`와 `dependentSchemas`(Suggestion)입니다. 모르는 키워드를 만나면 예외이므로 먼저 더합니다. 시험은 `OwnerVectorsTest`처럼 fixture 자리를 system property로 받습니다. 참조 구현은 `../tests/backup_repository.py`입니다.

**앱의 JSON parser가 닫을 것(PR4):** 앱의 `readJson`은 참조와 둘이 다릅니다(리뷰가 JVM에서 잼). 겹친 member에서 뒤의 것을 받고(`refused/row_that_says_a_member_twice`), 글 안의 날 줄바꿈·탭·제어 문자를 받습니다(`refused/row_with_a_line_end_in_a_text`). 백업을 읽을 때는 둘 다 거절해야 합니다.

**무작위 비교:** 여기에 없는 것은 `uv run python tests/backup_cases.py <디렉터리>`(이 패키지에서)가 씨앗 하나로 3,000건을 만들어 참조에 묻습니다. `android` CI가 만들고 Kotlin이 모두 다시 풉니다(`BackupComparisonTest`, `CAMPUSLIFE_BACKUP_CASES`).

**만들기:** `services/agent`에서 `uv run python tests/backup_fixtures.py`. 손으로 고치지 않습니다. `store`와 `answered`의 답은 Hub의 것입니다.
