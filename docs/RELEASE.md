# 릴리스 내기

소유자가 새 버전을 내는 순서입니다. `release` 실행 한 번이 시험, 빌드, 서명, 체크섬을 모두 하고 GitHub Release **draft**에서 끝납니다. 게시는 사람이 합니다. 왜 이렇게 했는지는 [D47](DECISIONS.md)에 있습니다.

draft에는 파일 셋이 들어갑니다. 안내 페이지가 이 이름으로 받으므로 바꾸지 않습니다.

| 파일 | 내용 |
|---|---|
| `CampusLife-Setup.exe` | Windows Hub의 설치 파일. 서명이 없습니다(D45) |
| `CampusLife.apk` | 서명한 Android 앱 |
| `SHA256SUMS.txt` | 두 파일의 SHA-256 |

## 처음 한 번: 서명 키

키는 소유자의 PC에서 한 번만 만듭니다. **키를 잃으면 이미 설치한 앱을 업데이트할 수 없습니다.** 휴대폰에서 앱을 지우고(**휴대폰에만 있는 자료가 모두 함께 사라집니다.** GitHub에 백업한 기록은 다시 설치한 앱에 복원할 수 있지만, 녹음·사진·파일의 원본은 백업되지 않습니다) 다시 설치해야 합니다. 다시 만들어 줄 수 있는 곳은 없습니다.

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
| 같은 곳 → Environment secrets | `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `GH_APP_CLIENT_SECRET`(GitHub App의 client secret, D56) | 서명 job. 그 전에는 있는지 볼 수 없습니다 |
| Settings → Secrets and variables → Actions → Repository secrets | 위 세 이름이 **없어야** 합니다. 여기 있으면 모든 브랜치의 workflow가 읽습니다 | 아무도 보지 못합니다. 소유자가 확인합니다 |
| Settings → Collaborators | main에 쓸 수 있는 사람은 소유자뿐 | 아무도 보지 못합니다. main을 바꿀 수 있는 사람은 서명하는 코드도 바꿀 수 있습니다 |
| Settings → Actions → General | Actions 허용. Workflow permissions는 Read repository contents | 아무도 보지 못합니다. `release.yml`은 필요한 권한을 job마다 따로 적습니다 |

위의 셋은 `signing_key.py`가 맞춥니다. `GH_APP_CLIENT_SECRET`만은 소유자가 직접 넣습니다. GitHub App의 설정에서 만든 값을 붙여 넣으며, 서명 job이 APK에 넣습니다. **새로 만들 때 옛 secret은 바로 지우지 않습니다.** 설치한 앱에는 옛 값이 들어 있어, 지우면 업데이트할 때까지 GitHub에 연결하지도 승인을 새로 받지도 못합니다. 모든 휴대폰이 새 버전이 된 뒤에 지웁니다. environment가 없는 채로 서명 job이 돌면 GitHub가 승인자 없는 environment를 스스로 만들기 때문에 첫 job이 먼저 확인합니다.

## 릴리스 내기

1. 루트의 `VERSION`을 올려 main에 넣습니다([규칙](../README.md#버전)). 첫 릴리스는 `0.1.0` 그대로입니다. main의 CI가 초록인지 봅니다.
2. GitHub의 **Actions → release → Run workflow**에서 Branch를 `main`으로 두고 실행합니다. 명령으로는 `gh workflow run release.yml --ref main`입니다.
3. 시험이 1시간 반쯤 걸립니다. 끝나면 GitHub가 승인을 요청합니다. 실행 화면의 **Review deployments**에서 `release`를 고르고 **Approve and deploy**를 누릅니다. 30일 안에 누르지 않으면 실패로 끝납니다.
4. 몇 분 뒤 **Releases**에 draft `v<VERSION>`이 생깁니다. 노트에서 "(게시하기 전에 채웁니다: …)"를 모두 채우거나 지웁니다.
5. **게시하기 전에** draft의 파일로 안내 페이지를 실제 기기에서 따라가 봅니다([안내 페이지](#안내-페이지)). 게시하면 안내가 바로 나갑니다.
6. **Set as a pre-release는 끄고 Set as the latest release는 켠 채** 게시합니다. `/releases/latest/download/…` 링크는 pre-release와 draft를 보지 않습니다. 이때 그 커밋에 tag `v<VERSION>`이 생깁니다.
7. 안내 페이지가 나갔는지 봅니다([게시한 뒤](#안내-페이지)).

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
| sign | `GH_APP_CLIENT_SECRET`이 비었음 | GitHub App의 설정에서 client secret을 새로 만들어 environment `release`에 넣고 **Re-run failed jobs**. 옛 secret은 모든 휴대폰을 업데이트한 뒤에 지움 |
| sign | 키의 secret이 비었거나 틀림, 다른 키로 서명됨 | `python3 tools/signing_key.py upload 키_폴더` 뒤 **Re-run failed jobs**. 시험은 다시 하지 않음 |
| sign, check | 받은 파일이 시험한 파일이 아님, 버전이나 라이선스 글이 다름 | 처음부터 다시 실행. 되풀이되면 코드 문제 |
| attest | 증명을 만들지 못함 | **Re-run failed jobs** |
| draft | 올리다 끊김, 올라간 파일이 다름, GitHub가 잠시 거절함 | 같은 실행이 미완성 draft를 지움. 잠시 뒤 **Re-run failed jobs** |

**Re-run failed jobs**는 같은 커밋의 이미 시험한 파일로 이어 갑니다. 실행을 처음 시작한 때부터 30일까지만 누를 수 있고, 승인을 기다린 시간도 거기에 듭니다. 그 뒤에는 새로 실행합니다.

## 안내 페이지

**첫 릴리스 전에 #313이 끝나야 합니다.** 안내는 아직 PC와 연결하던 전의 앱을 설명합니다(D51). `tools/test_guide.py`의 `DROPPED`가 비어 있으면 끝난 것입니다.

두 앱을 받고 처음 쓰는 방법은 `apps/guide/index.html`이 안내합니다. `guide` 실행이 이 페이지를 확인하고, 페이지의 두 받기 링크가 모두 200으로 답할 때만 <https://jemings.github.io/CampusLife/>로 내보냅니다. **첫 릴리스(#290)를 게시하기 전에는 이 주소가 열리지 않습니다.** 왜 이렇게 했는지는 [D49](DECISIONS.md)에 있습니다.

**게시하기 전.** draft의 두 파일로 실제 PC와 휴대폰에서 안내를 처음부터 끝까지 따라갑니다. 점선 밑줄이 있는 말(공식 문서에서 확인하지 못한 말)과 #290이 적은 화면을 실제 화면과 견줍니다. 두 파일은 안내의 받기 단추 대신 draft에서 받습니다. draft는 소유자의 계정으로 로그인한 브라우저에만 보이므로 휴대폰에서도 로그인합니다.

| | 첫 릴리스 | 그다음부터 |
|---|---|---|
| 안내의 주소 | 아직 열리지 않습니다 | 지금 main의 안내가 열립니다 |
| 안내의 받기 단추 | 404입니다 | **앞 버전**을 줍니다 |
| 안내를 여는 방법 | PC에서는 [README의 방법](../README.md#첫-사용-안내)으로 엽니다. 휴대폰에는 `index.html`을 USB 케이블로 옮겨 브라우저로 엽니다. 열리지 않으면 PC에 띄운 안내를 보며 휴대폰을 씁니다 | 주소를 엽니다 |
| 틀린 말을 고칠 때 | 고쳐서 main에 넣은 뒤 게시합니다. 게시할 때 함께 나갑니다 | main에 넣으면 그때의 latest 파일과 함께 **바로 나갑니다**. 앞 버전에도 맞는 말은 바로 넣고, 새 버전에만 맞는 말은 **게시한 뒤에** 넣습니다 |

안내만 고쳤으면 draft를 다시 만들지 않아도 됩니다. 앱이나 Hub의 말이 바뀌면 시험이 안내도 같은 PR에서 고치게 하므로, 그 말은 게시를 기다리지 않고 병합할 때 나갑니다([D49](DECISIONS.md)의 한계).

**게시한 뒤.** 게시하면 `guide`가 두 번 돕니다. 첫 실행은 main에서 둘째 실행을 시작하기만 하고, 둘째가 페이지를 확인하고 내보냅니다. 실행을 열면 요약에 결과가 있습니다.

| 둘째 실행의 모습 | 뜻 | 할 일 |
|---|---|---|
| 초록, `deploy`에 페이지의 주소가 있음 | 나갔습니다 | 주소를 열고, PC와 휴대폰에서 받기 단추를 한 번씩 눌러 봅니다. 옛 페이지가 보이면 잠시 뒤 새로 고칩니다 |
| 초록, `deploy`를 건너뜀 | 받기 링크가 200이 아니어서 내보내지 않았습니다. 요약에 링크마다의 답이 있습니다 | Release가 pre-release가 아니고 latest인지, 파일 이름이 맞는지 보고, 고친 뒤 아래처럼 새로 실행합니다 |
| `ready`가 빨강 | 링크나 GitHub가 답하지 않았거나, Pages가 꺼져 있습니다 | 요약이 말하는 대로 하고 새로 실행합니다. Pages의 설정은 #289에 있습니다 |
| `look`이 빨강 | 안내가 시험을 통과하지 못했습니다 | 고쳐 main에 넣습니다 |
| `deploy`가 빨강 | GitHub Pages가 받지 않았습니다 | 로그를 보고 새로 실행합니다. environment `github-pages`가 막았으면 main을 허용하는지 봅니다(#289) |
| 둘째 실행이 취소됨(cancelled) | 기다리는 동안 main에 더 새 실행이 생겨 자리를 내주었습니다 | 가장 새 실행을 봅니다. 그 실행이 페이지를 내보냅니다 |
| 둘째 실행이 없음 | 첫 실행이 시작하지 못했습니다 | 새로 실행합니다 |

새로 실행하는 방법은 **Actions → guide → Run workflow**에서 Branch `main`입니다. 명령으로는 `gh workflow run guide.yml --ref main`입니다. **Re-run은 쓰지 않습니다.** 옛 커밋의 페이지가 나갑니다.

**릴리스를 거두었을 때.** 나가 있는 페이지는 그대로 있습니다.

- 앞 버전을 latest로 돌렸으면 받기 단추가 앞 버전을 줍니다. 두 버전 사이에 안내가 바뀌었으면 main의 안내를 앞 버전에 맞게 되돌립니다. 앱이나 Hub의 말까지 바뀌었으면 시험이 안내만 되돌리지 못하게 하므로, 그 변경도 함께 되돌리거나 아래처럼 페이지를 내립니다.
- 앞 버전이 없어 Release를 지웠으면 받기 단추가 404로 갑니다. 새 버전을 곧 낼 수 없으면 페이지를 내립니다: **Settings → Pages**에서 주소 옆의 **⋯ → Unpublish site**([GitHub 문서](https://docs.github.com/en/pages/getting-started-with-github-pages/unpublishing-a-github-pages-site)). 새 릴리스를 게시하면 다시 나갑니다.

## 되돌리기

- **게시하기 전:** draft를 지우면 끝입니다. 같은 `VERSION`으로 다시 실행할 수 있습니다.
- **게시한 뒤 문제가 있을 때:** 고쳐서 `VERSION`을 올려 새로 냅니다. 같은 번호로 다시 내지 않습니다. 이미 받은 사람의 파일과 구별할 수 없고, 휴대폰은 `versionCode`가 낮은 앱으로 바꾸지 않습니다.
- **고치는 동안 새로 받는 사람을 막으려면:** 앞 버전의 Release를 열어 **Set as the latest release**를 켭니다. 받기 링크가 앞 버전을 가리킵니다. 앞 버전이 없으면 문제가 있는 Release를 지웁니다. tag는 그대로 둡니다. 나가 있는 안내 페이지는 [따로 봅니다](#안내-페이지).
- **이미 설치한 사람:** Windows는 [Hub README의 "되돌리기"](../services/agent/README.md#되돌리기), Android는 앱을 지워야 앞 버전을 설치할 수 있습니다. **앱을 지우면 그 휴대폰의 자료가 모두 사라집니다. GitHub에 백업한 기록만 복원할 수 있고(D60), 원본은 되돌릴 길이 없습니다.** 그래서 지우라고 하지 않고, 고친 새 버전을 위에 설치하게 합니다.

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
