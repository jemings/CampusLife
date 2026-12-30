## CampusLife {version}

(게시하기 전에 채웁니다: 이 버전에서 달라진 것 두세 줄)

### 받을 파일

- **Windows 11 노트북:** `CampusLife-Setup.exe`
- **Android 휴대폰:** `CampusLife.apk`
- `SHA256SUMS.txt`는 두 파일이 온전한지 확인할 때만 씁니다.

설치하는 방법: (게시하기 전에 채웁니다: 안내 페이지 주소)

### 알아 둘 것

- Windows 설치 파일에는 서명이 없어 처음 실행할 때 Windows가 경고합니다. 하는 일은 안내 페이지에 있습니다.
- (게시하기 전에 채웁니다: 업데이트하는 사람이 할 일, 없으면 이 줄을 지웁니다)

<details><summary>파일 확인과 라이선스</summary>

받은 폴더에서 `sha256sum --check SHA256SUMS.txt`, 이 저장소의 릴리스 실행이 만든 파일인지는 `gh attestation verify CampusLife.apk --repo jemings/CampusLife`로 확인합니다.

Windows 설치 파일이 쓰는 소프트웨어의 라이선스는 설치 폴더의 `licenses`에 있습니다. Android 앱이 쓰는 것은 APK 안의 `META-INF`에 있습니다(APK는 zip 파일입니다).

</details>
