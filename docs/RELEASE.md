# 릴리스 내기

소유자가 새 버전을 내는 순서입니다. `release` 실행 한 번이 시험, 빌드, 서명, 체크섬을 모두 하고 GitHub Release **draft**에서 끝납니다. 게시는 사람이 합니다. 왜 이렇게 했는지는 [D47](DECISIONS.md)에 있습니다.

draft에는 파일 셋이 들어갑니다. 안내 페이지가 이 이름으로 받으므로 바꾸지 않습니다.

| 파일 | 내용 |
|---|---|
| `CampusLife-Setup.exe` | Windows Hub의 설치 파일. 서명이 없습니다(D45) |
| `CampusLife.apk` | 서명한 Android 앱 |
| `SHA256SUMS.txt` | 두 파일의 SHA-256 |

## 처음 한 번: 서명 키

키는 소유자의 PC에서 한 번만 만듭니다. **키를 잃으면 이미 설치한 앱을 업데이트할 수 없습니다.** 휴대폰에서 앱을 지우고(아직 Hub로 보내지 않은 자료가 함께 사라집니다) 다시 설치해야 합니다. 다시 만들어 줄 수 있는 곳은 없습니다.

1. WSL이나 Linux에서 준비합니다. JDK, git, gh가 필요합니다.

   ```bash
   sudo apt install openjdk-21-jdk-headless git gh
   gh auth login        # 저장소 소유자의 계정
   ```

2. 저장소의 최신 main에서 브랜치를 만들고 스크립트를 실행합니다.

   ```bash
   git fetch origin
   git switch -c signing-certificate origin/main
   python3 tools/signing_key.py make
   ```

   - `~/campuslife-signing-key`에 키(RSA 4096비트, 10000일)와 암호 파일을 만들고, 그 키로 서명해 보고 다시 읽습니다. 이미 있는 키는 덮어쓰지 않습니다.
   - `packaging/android/signing-certificate.sha256`에 인증서의 지문을 적습니다. 지문은 비밀이 아닙니다.
   - environment `release`를 어떻게 바꿀지, 지금 있는 설정 가운데 무엇이 없어지는지 보여 주고 묻습니다. `y`를 누르면 바꾸고 secret 둘을 넣습니다. 암호와 키는 화면에 나오지 않습니다.
   - 중간에 멈추면(Ctrl-C도) 화면에 나온 명령으로 잇습니다. 키 폴더가 생긴 뒤에는 `make`를 다시 하지 않고 `upload`로 잇습니다.

3. `~/campuslife-signing-key` 폴더를 통째로 USB 메모리 둘에 복사하고, 사본마다 확인한 뒤 서로 다른 곳에 둡니다.

   ```bash
   sudo mkdir -p /mnt/e && sudo mount -t drvfs E: /mnt/e     # WSL에서 USB가 E:일 때
   python3 tools/signing_key.py check /mnt/e/campuslife-signing-key
   ```

   폴더에는 키와 암호가 함께 있으므로, 이 폴더를 얻은 사람은 이 앱인 척하는 업데이트를 만들 수 있습니다. 이메일, 채팅, 클라우드, git에 올리지 않습니다. 두 사본이 온전하면 PC의 폴더는 지웁니다.

4. 바뀐 지문 파일 하나를 커밋해 PR로 main에 넣습니다.

   ```bash
   git commit -m "build(android): record the signing certificate" packaging/android/signing-certificate.sha256
   git push -u origin signing-certificate
   gh pr create --fill
   ```

## 저장소 설정

| 설정 | 있어야 할 값 | 누가 보나 |
|---|---|---|
| Settings → Environments → `release` → Required reviewers | 소유자. Prevent self-review는 끔 | 실행의 첫 job |
| 같은 곳 → Deployment branches and tags | Selected branches and tags, Branch `main` 하나 | 실행의 첫 job |
| 같은 곳 → Environment secrets | `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD` | 서명 job. 그 전에는 있는지 볼 수 없습니다 |
| Settings → Secrets and variables → Actions → Repository secrets | 위 두 이름이 **없어야** 합니다. 여기 있으면 모든 브랜치의 workflow가 읽습니다 | 아무도 보지 못합니다. 소유자가 확인합니다 |
| Settings → Collaborators | main에 쓸 수 있는 사람은 소유자뿐 | 아무도 보지 못합니다. main을 바꿀 수 있는 사람은 서명하는 코드도 바꿀 수 있습니다 |
| Settings → Actions → General | Actions 허용. Workflow permissions는 Read repository contents | 아무도 보지 못합니다. `release.yml`은 필요한 권한을 job마다 따로 적습니다 |

위의 셋은 `signing_key.py`가 맞춥니다. environment가 없는 채로 서명 job이 돌면 GitHub가 승인자 없는 environment를 스스로 만들기 때문에 첫 job이 먼저 확인합니다.

## 릴리스 내기

1. 루트의 `VERSION`을 올려 main에 넣습니다([규칙](../README.md#버전)). 첫 릴리스는 `0.1.0` 그대로입니다. main의 CI가 초록인지 봅니다.
2. GitHub의 **Actions → release → Run workflow**에서 Branch를 `main`으로 두고 실행합니다. 명령으로는 `gh workflow run release.yml --ref main`입니다.
3. 시험이 1시간 반쯤 걸립니다. 끝나면 GitHub가 승인을 요청합니다. 실행 화면의 **Review deployments**에서 `release`를 고르고 **Approve and deploy**를 누릅니다. 30일 안에 누르지 않으면 실패로 끝납니다.
4. 몇 분 뒤 **Releases**에 draft `v<VERSION>`이 생깁니다. 노트에서 "(게시하기 전에 채웁니다: …)"를 모두 채우거나 지웁니다.
5. **Set as a pre-release는 끄고 Set as the latest release는 켠 채** 게시합니다. `/releases/latest/download/…` 링크는 pre-release와 draft를 보지 않습니다. 이때 그 커밋에 tag `v<VERSION>`이 생깁니다.

실행은 시작한 커밋으로 끝까지 갑니다. 도중에 main이 바뀌어도 되지만, **`.github/workflows/`의 파일이 바뀌면 멈춥니다.** GitHub는 workflow 파일이 main과 다른 커밋에 릴리스를 만들게 해 주지 않습니다. 그래서 릴리스가 도는 동안(승인을 기다리는 동안도)에는 workflow를 바꾸는 PR을 병합하지 않습니다.

두 번 실행하면 둘째는 첫째가 끝날 때까지 기다리고, 그 뒤 첫째의 draft를 보고 멈춥니다. 승인을 기다리는 실행도 자리를 차지하므로, 쓰지 않을 실행은 **Cancel workflow**로 끝냅니다.

## 멈췄을 때

멈춘 job의 로그 끝에 `멈춤:`으로 시작하는 이유와 할 일이 있습니다. draft가 생기기 전에 멈춘 실행은 Releases에 아무것도 남기지 않습니다.

| 멈춘 job | 이유 | 할 일 |
|---|---|---|
| start | main이 아님 | Branch `main`으로 다시 실행 |
| start | 서명 키가 없음, environment가 키를 지키지 못함 | 위의 "처음 한 번"이나 "저장소 설정" |
| start, draft | `v<VERSION>`이 이미 게시됨, tag가 있음 | `VERSION`을 올림. 게시한 버전의 파일은 바꾸지 않음 |
| start, draft | draft `v<VERSION>`이 있음 | 쓸 것이면 게시하고, 버릴 것이면 지우고 다시 실행. 이름에 "미완성"이 있으면 끊긴 실행이 남긴 것이므로 지움 |
| hub, android | 시험이 실패함 | 코드 문제면 고쳐 main에 넣고 새로 실행. runner의 문제면 **Re-run failed jobs** |
| tested | 건너뛴 job이 있음 | 그 job이 왜 돌지 않았는지 고침 |
| tested, draft | 실행 도중 main의 workflow 파일이 바뀜 | main에서 새로 실행. **Re-run failed jobs**로는 풀리지 않음 |
| sign | 승인하지 않음 | 새로 실행 |
| sign | secret이 비었거나 틀림, 다른 키로 서명됨 | `python3 tools/signing_key.py upload 키_폴더` 뒤 **Re-run failed jobs**. 시험은 다시 하지 않음 |
| sign, check | 받은 파일이 시험한 파일이 아님, 버전이나 라이선스 글이 다름 | 처음부터 다시 실행. 되풀이되면 코드 문제 |
| attest | 증명을 만들지 못함 | **Re-run failed jobs** |
| draft | 올리다 끊김, 올라간 파일이 다름, GitHub가 잠시 거절함 | 같은 실행이 미완성 draft를 지움. 잠시 뒤 **Re-run failed jobs** |

**Re-run failed jobs**는 같은 커밋의 이미 시험한 파일로 이어 갑니다. 실행을 처음 시작한 때부터 30일까지만 누를 수 있고, 승인을 기다린 시간도 거기에 듭니다. 그 뒤에는 새로 실행합니다.

## 되돌리기

- **게시하기 전:** draft를 지우면 끝입니다. 같은 `VERSION`으로 다시 실행할 수 있습니다.
- **게시한 뒤 문제가 있을 때:** 고쳐서 `VERSION`을 올려 새로 냅니다. 같은 번호로 다시 내지 않습니다. 이미 받은 사람의 파일과 구별할 수 없고, 휴대폰은 `versionCode`가 낮은 앱으로 바꾸지 않습니다.
- **고치는 동안 새로 받는 사람을 막으려면:** 앞 버전의 Release를 열어 **Set as the latest release**를 켭니다. 받기 링크가 앞 버전을 가리킵니다. 앞 버전이 없으면 문제가 있는 Release를 지웁니다. tag는 그대로 둡니다.
- **이미 설치한 사람:** Windows는 [Hub README의 "되돌리기"](../services/agent/README.md#되돌리기), Android는 앱을 지우고 앞 버전을 설치합니다. 앱을 지우면 아직 Hub로 보내지 않은 자료가 사라지므로 먼저 보냅니다.

## 받은 파일 확인하기

```bash
sha256sum --check SHA256SUMS.txt
gh attestation verify CampusLife.apk --repo jemings/CampusLife \
  --signer-workflow jemings/CampusLife/.github/workflows/release.yml --source-ref refs/heads/main
"$ANDROID_HOME"/build-tools/<버전>/apksigner verify --print-certs CampusLife.apk
```

마지막 명령의 `certificate SHA-256 digest`가 `packaging/android/signing-certificate.sha256`과 같아야 합니다. `CampusLife-Setup.exe`도 둘째 명령으로 확인합니다.

## 키를 잃었거나 샜을 때

- **GitHub의 secret만 사라졌을 때:** 보관한 사본으로 `upload`를 실행합니다.
- **사본을 하나 잃었을 때:** 남은 사본을 `check`로 확인하고 하나를 더 만듭니다.
- **모두 잃었을 때:** GitHub의 secret은 꺼내 볼 수 없지만, 남아 있는 동안은 릴리스를 계속 낼 수 있습니다. secret까지 없으면 새 키가 필요하고, 설치한 앱은 모두 지우고 다시 설치해야 합니다.
- **키가 샜을 때:** environment `release`의 secret을 지워 릴리스를 멈춥니다. 키를 바꾸는 것(키 회전)은 만들어 두지 않았습니다. 이슈를 열어 정합니다.
