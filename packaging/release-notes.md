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

Windows 설치 파일이 쓰는 소프트웨어의 라이선스는 설치 폴더의 `licenses`에 있습니다. Android 앱이 쓰는 라이브러리는 대부분 Apache License 2.0이고 그 글은 APK 안에 있습니다. 나머지 둘은 다음과 같습니다.

- OkHttp에 든 [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat): [Mozilla Public License 2.0](https://mozilla.org/MPL/2.0/). 원본은 앞의 주소에서 받을 수 있습니다.
- CameraX에 든 [libyuv](https://chromium.googlesource.com/libyuv/libyuv/): BSD 3-Clause.

```
Copyright 2011 The LibYuv Project Authors. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

  * Redistributions of source code must retain the above copyright
    notice, this list of conditions and the following disclaimer.

  * Redistributions in binary form must reproduce the above copyright
    notice, this list of conditions and the following disclaimer in
    the documentation and/or other materials provided with the
    distribution.

  * Neither the name of Google nor the names of its contributors may
    be used to endorse or promote products derived from this software
    without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

</details>
