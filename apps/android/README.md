# CampusLife Android

Galaxy Z Fold8에서 강의를 녹음하고, 사진·공유·파일을 담아 Windows Hub로 보내는 캡처 앱입니다(#3). 결정의 근거는 [DECISIONS](../../docs/DECISIONS.md) D25, sync 규칙은 [MULTI-DEVICE §3·§5](../../docs/MULTI-DEVICE-ARCHITECTURE.md)에 있습니다. 이 문서는 빌드 방법과 이 휴대폰에 남는 데이터, 설정, 보존 동작을 적습니다.

## 빌드

- 모듈은 둘입니다. `:wire`는 순수 Kotlin/JVM(계약 모델, codec, 계약 하네스)이고, `:app`은 Room·WorkManager·sync 엔진·Compose 화면입니다.
- minSdk 31, compileSdk·targetSdk 36입니다. JDK 21과 Gradle 버전은 `gradle/libs.versions.toml`의 `jdk`·`gradle`에 있습니다.
- **Gradle wrapper가 없습니다.** CI는 `gradle/actions/setup-gradle`에 위 Gradle 버전을 고정해 씁니다(D25 결정 1). 로컬이나 Android Studio에서 빌드하려면 사람이 wrapper를 더해야 합니다.
  - 그 버전의 Gradle을 설치하고, 이 디렉터리에서 `gradle wrapper --gradle-version <libs.versions.toml의 gradle>`를 실행합니다.
  - 만든 `gradlew`·`gradlew.bat`·`gradle/wrapper/`는 커밋하지 않습니다.
  - Android SDK 위치는 `local.properties`의 `sdk.dir`에 둡니다(Git이 무시함).
- CI(`.github/workflows/android.yml`)는 이 디렉터리에서 `gradle --continue --warning-mode all --no-build-cache test lint assembleDebug :wire:contractHarness`를 돌립니다. 이어서 Room이 내보낸 schema가 커밋된 것과 같은지, 하네스 출력이 계약 fixture와 같은지 보고, 127.0.0.1에 띄운 Hub에 sync 엔진을 붙여 봅니다(`services/agent/e2e/hub_session.py`).
- Room 표는 계약 패키지의 참조 DDL `packages/api-contracts/ddl/client.sql`과 같아야 하고, 단위 시험이 둘을 비교합니다(D25 결정 17).

## 이 휴대폰에 두는 데이터

모두 앱 전용 저장소에 있고, 클라우드 백업과 기기 이전에서 빠집니다(아래 "연결과 기기 보호").

| 위치 | 내용 |
|---|---|
| `databases/campuslife.db` | Room. sync 상태(`meta`), Hub에서 받은 행(`entity_cache`), Mutation Outbox, Blob 전송 상태, 이 휴대폰에서 만든 Capture |
| `filesDir/blobs/<sha256>` | 원본 사본. sha256마다 파일 하나이고, 같은 바이트를 담은 Attachment가 여럿이어도 하나입니다 |
| `filesDir/recordings/<capture id>/` | 진행 중이거나 아직 봉인하지 못한 녹음. 세그먼트 `seg-00000.m4a`부터와 journal `recording.json` |
| `filesDir/recordings/recovered.json` | "복구된 녹음" 목록. 이 휴대폰에서만 보입니다 |
| `noBackupFilesDir/hub-link` | Hub 연결 정보(Hub 주소, hub_id, device_id, 토큰). Keystore 키로 봉인합니다 |
| `noBackupFilesDir/pairing-secrets` | 이 휴대폰이 보낸 pairing secret의 SHA-256. 같은 secret을 두 번 보내지 않으려고 둡니다(D23) |
| 작업 중의 임시 파일(평문) | 사진을 찍는 동안 `cacheDir/photo-*.jpg`, 원본을 복사하는 동안 `filesDir/blobs/incoming-*.part`, journal과 복구 목록을 쓰는 동안 `filesDir/recordings/` 아래의 `*.json.partial`. 일이 끝나면 지우거나 제 이름으로 바꾸지만, 그 사이에 프로세스가 죽으면 남을 수 있습니다 |
| SharedPreferences `sync`·`alarm-settings`·`alarms` | 아래 "설정"과 "수업 전 알림" |

## 설정

설정은 모두 이 휴대폰에만 있고 동기화하지 않습니다. `sync`는 "설정" 탭, `alarm-settings`는 "학기·과목" 탭의 "알림"에서 바꿉니다.

| SharedPreferences 파일 | 키 | 기본값 | 뜻 |
|---|---|---|---|
| `sync` | `retention_days` | 7 | Hub 백업에 든 원본을 이 휴대폰에 두는 날 수. 1–365입니다. 화면은 입력을 마칠 때(완료 키나 다른 곳 누름) 저장하고, 1–365 밖이거나 숫자가 아닌 입력은 받지 않고 이전 값으로 되돌립니다. 저장된 값을 읽을 때만 범위 밖이면 가까운 끝으로 맞춥니다 |
| `sync` | `large_blobs_on_metered` | false | 50 MB(50,000,000바이트)가 넘는 원본도 데이터 요금제 네트워크로 올림. 끄면 그런 원본은 요금제 없는 네트워크에서 올립니다(D7) |
| `alarm-settings` | `class_alarm_enabled` | true | 수업 전 알림 켜고 끔 |
| `alarm-settings` | `class_alarm_lead_minutes` | 10 | 수업 몇 분 전에 알릴지. 0–120이고 범위 밖의 값은 기본값으로 읽습니다 |
| `alarms` | `set` | — | 앱이 건 알람 목록(`<atMs>\|<key>` 문자열 집합). 설정이 아니라 다음 계획이 앞 계획의 알람을 거두는 데 씁니다 |

## 원본 보존과 정리 (D14, D25)

- **보내기 전에는 지우지 않습니다.** Hub가 받았다고 답하지 않은 원본은 어떤 설정으로도 지우지 않습니다.
- **자동 정리:** 원본 사본은 그 sha256을 담은 모든 Attachment가 다음을 채울 때 지웁니다.
  - 지금 Hub가 commit을 받았음
  - Hub가 그 Attachment를 백업에 넣었음(`backed_up_at`)
  - `backed_up_at`부터 `retention_days`일이 지남
- 자동 정리는 sync pass가 끝날 때마다 돕니다. Hub 백업이 한 번도 돌지 않았으면 아무것도 지우지 않습니다. Hub가 받았지만 아직 백업에 들지 않은 원본이 있으면 설정 탭이 "Hub 백업에 들지 않은 원본 N개는 저절로 지우지 않습니다. 노트북에서 백업을 실행하세요."를 보입니다.
- **공간 확보(수동):** 설정 탭의 "공간 확보"는 Hub가 받았다고 답한 원본을 지우겠다고 묻습니다. 대상에는 이전 Hub가 받은 원본도 들어갑니다. 대화상자는 지울 개수와 크기를 보이고, 해당하면 두 경고를 붙입니다.
  - "그중 N개는 아직 Hub 백업에 들지 않아 노트북에만 있습니다."
  - "그중 N개는 이전 Hub에만 있습니다. 이 휴대폰은 그 Hub의 백업 여부를 모릅니다."
  - "지우기"는 대화상자가 보인 원본만 지웁니다. 그 뒤에 조건을 채운 원본은 다음에 다시 물을 때까지 남습니다.
- **정리 중에 같은 바이트를 다시 담아도** 새 사본은 지워지지 않습니다(#136). 정리는 행을 지우고 파일을 지우는 동안 잠금을 쥐고, 공유·가져오기·사진·녹음은 복사를 마친 사본을 그 잠금 아래에서 제자리에 두고 Capture를 저장합니다. 그래서 정리가 지우는 파일을 새 Capture가 가리키는 일이 없습니다.
- 원본을 모두 지운 Capture는 그 `capture.commit`과 함께 이 휴대폰에서 사라집니다. URL처럼 파일이 없는 Capture는 commit을 그대로 둡니다.
- **보낸 Mutation:** Hub가 `applied`·`conflict`로 답한 편집과, `rejected`지만 Hub가 ConflictRecord를 남긴 편집은 그 답을 받은 때부터 60일(계약 상수 `SENT_RETENTION_DAYS`) 보관하고, 그 뒤 sync pass가 지웁니다. Hub를 백업에서 복원했을 때 다시 보내기 위해서입니다(D24). 기록 없이 `rejected`된 편집은 "확인 필요" 목록에 남고, 사용자가 처리할 때까지 날 수로 지우지 않습니다. `capture.commit`은 날 수와 상관없이 원본을 두는 동안 보관합니다.

## "수집" 탭

- 사진 찍기, 파일 가져오기(시스템 파일 선택기), 그리고 "최근에 담은 것" 목록이 있습니다.
- 목록은 이 휴대폰에서 만든 Capture 최근 50개를 종류(녹음·사진·공유·가져오기·기타), 만든 시각(Asia/Seoul, `M/d HH:mm`), 전송 상태로 보입니다.
- 전송 상태는 여섯 가지입니다: 보낼 차례, 올리는 중, 다시 시도 대기, 보냄, 확인 필요, 이전 Hub에 보냄.
- **이전 Hub에 보냄:** 다른 Hub로 다시 연결하기 전에 이전 Hub가 받은 Capture입니다. 새 Hub로 다시 보내지 않고, 자동 정리에서 빠지며, "공간 확보"로만 지울 수 있습니다.
- 녹음 중에 앱 안에서 찍은 사진은 그 녹음 Capture에 들어가고, 이 탭은 "녹음 중입니다. 찍은 사진은 이 녹음에 들어갑니다."를 보입니다. 찍는 사이에 녹음이 끝났으면 사진은 따로 Capture가 되어 그 녹음의 세션을 링크하고 녹음의 `cloud_policy`를 따릅니다. 녹음 밖의 사진은 사진 하나로 된 Capture가 되고 `local_only`입니다.

## "Inbox" 탭 (#64, D9·D10)

여섯 번째 탭입니다. Hub가 제안한 Suggestion과 아직 분류하지 않은 Capture를 보고, 수락·고쳐서 수락·기각하거나 Capture로 항목을 만듭니다. Inbox는 이 휴대폰이 받은 행(`entity_cache`)에 Outbox의 결정을 겹쳐 계산하고, 따로 저장하지 않습니다. 계산은 메인 스레드 밖에서 합니다.

- **배지:** 탭의 숫자는 지금 결정할 수 있는 카드(열림, 또는 Hub가 받지 않은 결정)와 분류하지 않은 Capture를 더한 수입니다. "보냄 대기"인 카드는 세지 않습니다.
- **목록:** 제안과 분류하지 않은 수집을 각각 최근 것부터 200개(`Inbox.ROWS`, Hub 검토 화면과 같음)까지 그립니다. 그보다 많으면 "남은 N개는 앞의 것을 결정하면 보입니다."가 보입니다.
- **카드:**
  - 제안 내용을 보입니다. 새 항목이면 제목과 종류, 항목 고치기이면 바꿀 칸, 관계 추가이면 양 끝과 종류입니다.
  - 근거 위치를 글로 보입니다(계약 `locator_text` 규칙, 한국어 단어).
  - 웹 페이지 근거는 받은 스냅샷이 말하는 최종 주소, 형식, 가져온 시각만 보입니다. 페이지를 열거나 WebView로 띄우지 않고, 추출 텍스트 발췌는 #76 뒤의 일입니다.
  - 이 앱이 모르는 action이나 근거 종류는 "볼 수 없는 종류 (이름)"로 보이고, 기각만 할 수 있습니다.
- **결정:**
  - 수락, 고쳐서 수락, 기각은 Mutation으로 Outbox에 쌓이고 오프라인이어도 됩니다. 쌓인 결정은 취소하지 않습니다.
  - 결정한 카드는 Hub의 결정을 받아 올 때까지 "보냄 대기"로 잠깁니다. 두 번 눌러도 Mutation은 하나입니다.
  - Hub가 받지 않은 결정은 그 이유와 "다시 결정"을 보입니다. 다시 결정하면 새 Mutation으로 보냅니다.
  - 이 화면에서 결정한 카드는 Inbox에서 빠진 뒤에도 "이번에 결정한 것"에 남아 결과를 보입니다. 수락했으면 만든 항목의 제목과 종류를 함께 보입니다. 이 목록은 앱을 다시 열면 비고, 다른 기기가 결정한 카드는 나오지 않습니다.
  - 짝(`conflicts_with`)은 따로 결정하고, 짝을 수락한 카드는 "짝을 수락함"을 보입니다.
- **고쳐서 수락:**
  - 바꿀 수 있는 칸은 제목, 본문, 시작·마감·끝, 종일, 그리고 항목 종류가 가진 글자 칸·분류·진행·중요도입니다. 항목 고치기는 제안한 칸만 바꿀 수 있습니다.
  - 시각은 Asia/Seoul로 보이고 날짜·시각 선택기로 고릅니다. 종일이면 날짜만 고르고 날짜로 보냅니다(D11).
  - 바꾼 칸만 보냅니다. 비운 칸은 제안을 그대로 둡니다(D28).
  - 계약이 받지 않는 값은 그 칸 아래에 이유가 보이고, 고칠 때까지 수락할 수 없습니다.
- **분류(category):** 계약의 예시 이름(예: 세미나, 장학, 동아리)을 한국어로 보입니다. 예시 밖의 분류는 영문 이름 그대로 보이고 유지합니다. "직접 입력"은 영문 소문자와 밑줄만 받습니다(`^[a-z][a-z_]*$`).
- **항목으로 만들기:** 분류하지 않은 Capture에 제목과 종류(공지, 과목, 행사, 메모, 기회, 단체)를 넣으면 항목과 그 항목에서 Capture로 가는 근거 관계를 보내고, Capture는 바로 Inbox에서 빠집니다.
- 이 탭에는 항목 상세·목록(#117), Hub가 받지 않은 결정의 전체 목록, ConflictRecord 화면이 없습니다.

## 녹음 (D15)

- 녹음은 "녹음" 탭에서 과목을 골라 사용자가 시작합니다. 그날(Asia/Seoul)의 강의 세션을 찾거나 만들고, 녹음 Capture는 그 세션을 링크합니다. 녹음의 `cloud_policy`는 시작할 때 과목의 `default_cloud_policy`이고, 없으면 `local_only`입니다.
- 마이크 foreground service(`foregroundServiceType="microphone"`)에서 녹음합니다. 녹음하는 동안 알림이 떠 있습니다.
- AAC 64 kbit/s, 44.1 kHz입니다(한 시간에 약 29 MB). 세그먼트는 2,400,000바이트(64 kbit/s로 5분)에서 다음 파일로 넘어갑니다. MediaRecorder가 크기로 회전하므로 세그먼트 하나는 약 5분입니다(실기기 확인은 #53).
- 진행 중인 녹음은 `filesDir/recordings/<capture id>/`에 세그먼트와 journal(`recording.json`: 과목, cloud policy, 시작 시각, 타임라인)로 남습니다. 폴더 이름이 capture id입니다. 녹음을 마치면 세그먼트를 원본 사본으로 옮겨 봉인하고 폴더를 지웁니다.
- **프로세스가 죽은 녹음:** 서비스는 `START_NOT_STICKY`라 시스템이 다시 시작하지 않습니다. 앱 프로세스가 새로 시작될 때(예: 설정에서 강제 종료한 뒤 다시 엶) 백그라운드 스레드가 남은 폴더에서 녹음을 봉인합니다. 쓰던 세그먼트도 넣고, 0바이트 파일은 버리며, 타임라인은 `stop` 없이 끝납니다. 이렇게 봉인한 녹음은 "복구된 녹음"으로 보이고, "확인"을 누르면 목록(`recovered.json`)에서 빠집니다. journal을 읽지 못한 녹음은 `blocked`로 봉인하고, "복구된 녹음"에는 나오지 않습니다.
- **저장하지 못한 녹음:** 저장 공간이 가득 차는 등으로 봉인이 실패하면 폴더를 그대로 두고 "녹음 N개를 저장하지 못했습니다. 저장 공간을 확보하면 앱이 다시 시작될 때 다시 저장합니다."를 보입니다. 사용자는 공간을 확보한 뒤 앱 프로세스를 새로 시작합니다(예: 설정에서 강제 종료한 뒤 다시 엶). 그때 같은 복구가 다시 봉인합니다.

## 수업 전 알림과 리마인더 (D19, D25)

- 수업 전 알림은 이 휴대폰의 설정이고 계약 필드가 아닙니다. iPad가 같은 수업에 함께 울리지 않게 하려는 것입니다. 기본은 켜짐, 10분 전입니다.
- 모든 Item의 `fields.reminders[]`도 예약합니다. 지금 8일 안의 알림 중 가까운 100개를 겁니다.
- 정확한 시각 알람 권한(`SCHEDULE_EXACT_ALARM`)이 있으면 정확 알람 하나를 겁니다.
- 권한이 없으면 근사 알람 두 개를 겁니다. 10분 창의 `setWindow` 하나와 Doze 중에도 울리는 `setAndAllowWhileIdle` 하나이고, 먼저 울린 쪽이 짝을 취소합니다. Doze가 아닐 때는 리드가 10분 이상이면 수업 전에 울립니다. Doze에서는 늦을 수 있습니다(실기기 확인은 #53). 이때 "학기·과목" 탭의 "알림"은 "정확한 시각 알람 권한이 없어 알림이 조금 늦을 수 있습니다."를 보입니다.
- 다시 계획하는 때: 부팅, 시각·시간대 변경, 앱 업데이트, 정확 알람 권한 변경, 앱 화면을 열 때, 알림이 울린 직후, 수업 전 알림 설정을 바꿀 때, sync pass 뒤, 이 휴대폰의 편집 뒤, 그리고 다른 일이 없어도 하루에 한 번.
- 수업 전 알림을 누르면 그 과목의 녹음 화면이 열립니다. 녹음은 거기서 한 번 눌러 시작합니다.

## 공유와 파일 가져오기 (D25 결정 14)

- 다른 앱의 공유(`ACTION_SEND`, `ACTION_SEND_MULTIPLE`)를 "CampusLife에 담기"로 받습니다. "수집" 탭의 "파일 가져오기"는 시스템 파일 선택기입니다.
- 파일은 `content://` URI만 받습니다. `file://`은 이 앱의 파일까지 읽을 수 있어 받지 않습니다.
- 공유한 텍스트가 앞뒤 공백을 빼고 URL 하나(`http://`·`https://`로 시작하고 공백이 없음)뿐이면 Capture의 `url`이 됩니다. 그 밖의 텍스트는 UTF-8 `text/plain` 파일로 담고, 메모(`user_note`)에 넣지 않습니다.
- 공유와 가져오기는 과목을 모르므로 모든 파일이 `local_only`입니다.
- 공유받은 파일은 읽기 권한이 살아 있는 동안 복사합니다. 복사는 화면이 아니라 앱 프로세스에서 돌므로, 복사 중에 Back으로 나가도 복사는 이어지고, 결과("CampusLife에 담았습니다." 등)를 토스트로 알립니다. 그 사이에 보낸 앱이 읽기 권한을 거두면 복사는 실패하고 "담지 못했습니다. 다시 공유해 주세요."를 알립니다.

## 연결과 기기 보호 (D6, D23, D25 결정 12)

- **at-rest:** 따로 암호화하지 않고 Android의 파일 기반 암호화(credential-encrypted 저장소)에 맡깁니다. 앱 잠금은 없습니다. 빠른 캡처를 막고, 사용자 인증에 묶인 키는 잠긴 휴대폰의 백그라운드 업로드를 깨기 때문입니다.
- **화면 잠금 경고:** 화면 잠금이 없으면(`KeyguardManager.isDeviceSecure()`가 false) 모든 탭 위와 설정 탭에 "화면 잠금이 없어 이 휴대폰의 자료가 암호로 보호되지 않습니다. 설정에서 화면 잠금을 켜세요."를 보입니다.
- **백업 제외:** `allowBackup="false"`이고, `res/xml/data_extraction_rules.xml`이 클라우드 백업과 기기 이전 모두에서 모든 도메인(`root`, `file`, `database`, `sharedpref`, `external`, `device_root`, `device_file`, `device_database`, `device_sharedpref`)을 뺍니다. 새 휴대폰으로 옮기면 새로 pairing하고, 그 전의 미전송 데이터는 옮겨 오지 않습니다.
- **토큰 보관(vault):** `noBackupFilesDir/hub-link` 파일 하나를 AES-256-GCM으로 봉인합니다. 키는 Android Keystore의 alias `campuslife.hub-link`이고, 처음 쓸 때 만들며 Keystore 밖으로 나가지 않습니다. 사용자 인증에 묶지 않아 잠긴 휴대폰도 백그라운드로 올립니다. 키가 열지 못하는 파일은 연결이 없는 것으로 읽으므로, 사용자는 다시 pairing합니다.
- **키 갱신:** 새로 pairing한 연결을 Keystore가 봉인하지 못하면 그 alias의 키를 지우고 새 키로 한 번 더 봉인합니다. 키는 이때만 갱신하고, 토큰 재발급은 키를 바꾸지 않습니다.
- **연결했지만 저장하지 못함:** 새 키로도 봉인하지 못하면 Hub에는 장치가 생겼는데 이 휴대폰은 그 토큰을 갖지 못합니다. 연결 탭은 "Hub에 이 휴대폰이 장치 XXXXXXXX(으)로 연결됐지만, 연결 정보를 이 휴대폰에 저장하지 못했습니다. Hub에서 그 장치를 폐기하고 새 QR로 다시 연결하세요."를 보입니다. XXXXXXXX는 device_id 앞 8자입니다. 사용자는 Hub의 "Devices"나 `campuslife-hub revoke <id>`로 그 장치를 폐기하고, 새 QR로 다시 연결합니다.
- **다른 Hub로 다시 연결(결정 B):** 연결한 Hub의 `hub_id`가 이 휴대폰이 동기화하던 Hub와 다르면 "다른 Hub입니다. 보내지 않은 N개를 새 Hub로 보내고, 이전 Hub에서 받은 화면 데이터는 지웁니다."를 묻습니다. 이 물음이 뜰 때는 새 Hub에 이 휴대폰의 장치가 이미 생겼습니다. 취소하면 이 휴대폰의 연결 정보와 데이터는 그대로지만, 새 Hub의 그 장치는 남으므로 쓰지 않을 것이면 그 Hub에서 폐기합니다. "새 Hub로 옮기기"를 누르면 트랜잭션 하나로 다음을 합니다.
  - 지움: sync 상태(`meta`: 이전 Hub의 hub_id, 기준 epoch, cursor, 멈춘 이유), Hub에서 받은 행 전부(`entity_cache`), 이전 Hub가 답한 Mutation(acked·pulling·settled).
  - 남김: 이전 Hub가 답한 `capture.commit`은 `previous_hub`가 되어 원본을 두는 동안 남습니다("이전 Hub에 보냄"). 새 Hub로 보내지 않고, "공간 확보"로만 지웁니다.
  - 새 Hub로 보냄: 보내지 않은 Mutation, 그리고 rejected 목록("확인 필요")의 Mutation.
  - 잊음: 모든 Mutation의 보관 시작점과 연속 `retry` 수.
  - 원본 사본과 이 휴대폰의 Capture는 그대로입니다. 연결 정보는 새 Hub의 것으로 바뀝니다.
  - 같은 `hub_id`로 다시 연결하면(revoke 뒤 등) 아무것도 지우지 않고 동기화를 다시 시작합니다.

## 알려진 한계

- **주인 없는 원본 파일:** 아무 행도 가리키지 않는 파일이 `filesDir/blobs`에 남을 수 있습니다. 원본을 지울 때는 DB 행을 먼저 지우고 파일을 그 뒤에 지우므로, 그 사이에 프로세스가 죽거나 파일을 지우지 못한 경우입니다. 사진·공유·가져오기는 파일을 먼저 복사하고 Capture를 트랜잭션 하나로 저장하므로, 그 사이에 프로세스가 죽은 경우도 같습니다. 이런 파일을 찾아 지우는 정리(sweep)는 아직 없습니다. 프로세스가 죽어도 지운 파일을 가리키는 행은 생기지 않습니다.
- **공유가 두 번 담길 수 있음:** 공유 복사가 Capture를 저장한 직후, 결과를 기록하기 전에 프로세스가 죽으면 다시 열린 공유 화면이 같은 내용을 한 번 더 담을 수 있습니다.
- 실기기에서만 볼 수 있는 것(세그먼트 길이, 헤더만 있는 열린 세그먼트, 통화와 무음, 복구 시점, Doze에서의 알람 시각, Back 뒤 공유의 읽기 권한)은 #53에서 확인합니다.
