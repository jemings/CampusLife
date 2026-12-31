# 강의·문서 통합 수집 및 파일 분석 설계

> **[DECISIONS.md](DECISIONS.md)의 D50과 D51이 이 문서보다 앞섭니다.** 자료의 주인은 휴대폰 앱이고, 이 문서가 Windows Hub가 하는 것으로 적은 일은 그 두 결정에 맞춰 읽습니다.

## 1. 목적

강의 자료는 음성 녹음과 사진만으로 구성되지 않습니다. 교수자와 조교는 PDF 강의안, PPT/PPTX 슬라이드, DOCX/HWP 안내문, XLSX 실험 데이터, CSV, ZIP 실습 코드, 동영상, 자막, 웹 링크 등 서로 다른 형식으로 자료를 배포할 수 있습니다.

CampusLife는 이를 별도 기능으로 분리하지 않습니다. 녹음·사진·배포 파일은 각자 Capture로 들어오고, Relation으로 같은 LectureSession·Course Item에 연결됩니다. 별도의 자료 묶음 엔터티는 두지 않습니다. 형식별 추출기가 내용을 분석합니다.

엔터티 정의는 [DOMAIN-MODEL.md](DOMAIN-MODEL.md), 구조 결정(D2 Blob 저장과 엔터티 축소, D7 업로드, D8 cloud policy, D12 Annotation·렌디션, D13 Locator)은 [DECISIONS.md](DECISIONS.md)가 기준입니다.

## 2. 사용자 경험

### Android
1. LMS/학교 웹/메일/메신저/파일 앱에서 여러 파일을 선택해 Android 공유 메뉴로 CampusLife에 전달합니다.
2. CampusLife는 원본을 앱 전용 Outbox에 복사하면서 sha256을 계산합니다(`content://` 권한은 일시적이므로 즉시 복사).
3. 사용자가 과목·강의 세션을 고르거나 시간표에서 제안값을 받고, 배포자(교수/조교/학교)와 설명을 적습니다. 배포 정보는 `Capture.origin`에, 고른 과목·강의는 `links[]`로 확정 Relation이 됩니다.
4. 이미 올린 자료에 파일을 더하는 경우에도 이번 공유는 **새 Capture**이고, 같은 LectureSession에 Relation으로 붙습니다(D7).
5. 노트북이 오프라인이면 Outbox에 보관하고 연결되면 Blob 업로드 → `capture.commit` 순서로 보냅니다.

### iPadOS
1. 앱의 "파일 가져오기"(fileImporter), 다른 앱의 "다음으로 열기", "붙여넣기"(URL 하나뿐이면 URL, 아니면 텍스트)로 담습니다. 복사하면서 sha256을 계산하고, 업로드는 Android와 같은 계약(Blob 업로드 → `capture.commit`)으로 합니다(D37).
2. Share Extension은 #167입니다. Extension은 App Group의 공유 인계 폴더에 사본과 `capture.commit` 초안만 쓰고, 본 앱이 같은 id로 들여 올립니다.

### Windows
1. Downloads, 브라우저 다운로드, USB 등에서 파일/폴더를 Companion Inbox에 드래그앤드롭합니다.
2. 과목·강의 세션을 고르면 Blob 저장 + `capture.commit`(device=`hub`)을 모바일과 같은 함수로 호출합니다. 로컬 UI의 가져오기 폼은 LectureSession을 고르고, CLI는 `import --link item:<id>`를 씁니다. 둘 다 `/api/import`와 같은 `about` links를 넘겨 Attachment마다 그 LectureSession으로 가는 Relation이 생깁니다.
3. commit 트랜잭션에서는 `capture.ingest` 하나만 큐잉되고, 그 job이 판별(identify)과 추출 job을 계획합니다(D26).
4. 로컬 UI의 Capture 화면에서 파일마다 판별 형식, 필요한 job의 상태와 `outcome_code`, 실패 이유를 확인합니다. 이름·신고 MIME이 바이트와 어긋나거나 읽는 추출기가 없으면 그것도 보여 줍니다. 다시 처리하려면 Capture마다 또는 전체의 "Reprocess"를 누르거나 `campuslife-hub reprocess --capture <id> | --all`을 씁니다(§9).

## 3. 우선 지원 포맷 및 분석 방법

| 파일 종류 | 예시 확장자 | 1차 추출 | AI 분석 |
|---|---|---|---|
| PDF | .pdf | 텍스트, 페이지, 표, 이미지 | 페이지 요약, 개념, 수식, 시험 범위 |
| 스캔 PDF | .pdf | 페이지 렌더링 + OCR | 표/판서/도식 설명 |
| 프레젠테이션 | .pptx, .ppt | 슬라이드 제목/본문/노트/표 | 슬라이드별 요약과 흐름 |
| 문서 | .docx, .doc | 제목/문단/표/링크 | 안내, 과제 지침, 핵심 설명 |
| 한글 문서 | .hwpx, .hwp(HWP 5) | 개요 제목/문단/표/각주·미주/수식 스크립트/글상자·캡션 | 한국어 강의안/행정 문서 분석 |
| 스프레드시트 | .xlsx, .csv, .tsv | 시트/셀/표/수식/헤더 | 실험 결과, 데이터 설명 |
| 이미지 | .jpg, .png, .heic, .webp | EXIF, OCR, 영역 | 판서, 수식, 다이어그램, 표 |
| 오디오 | .m4a, .mp3, .wav, .aac | 컨테이너 정보(길이·트랙, #13), STT(#8) | 전사, 구간별 요약 |
| 동영상 | .mp4, .mov | 컨테이너 정보(길이·트랙, #13), 오디오 추출·keyframe(#8) | 영상 요약, 장면-음성 정렬 |
| 자막 | .srt, .vtt, .smi | 타임코드/자막 구간 | 영상/강의 내용 검색 |
| 텍스트/웹 | .txt, .md, .html, URL | 본문과 구조 | 요약, 태그, 일정/할 일 후보 |
| 압축 | .zip | 내부 파일 목록, 텍스트 계열 멤버의 본문 | 파일 묶음 목차/구성 요약 |
| 개발 자료 | .py, .c, .cpp, .java, .js, .ts, .json, .xml, .yaml, .ipynb | 텍스트, 구문 구조, notebook cells | 코드 설명, 실습 단계, 오류 후보 |

초기 우선순위는 PDF, PPTX, DOCX, HWPX/HWP, XLSX/CSV, 이미지, TXT/MD, ZIP입니다. 동영상과 고급 포맷은 다음 단계에서 추가합니다.

구형 .ppt/.doc 바이너리 포맷은 직접 parser를 무리하게 구현하지 않습니다(HWP 5는 D32의 reader가 읽음). 변환 도구 또는 사용자가 변환한 파일을 통해 처리하고 fallback 상태를 분명히 표시합니다.

## 4. 공통 데이터 구조

### 묶음 표현 (D2)
"자료구조 4주차 — 트리"에 PDF 1개, PPTX 1개, 실습 ZIP 1개, 강의 녹음, 판서 사진 4개가 있다면:
- 녹음과 사진은 녹음 Capture 하나, 배포 파일은 공유 Capture 하나(또는 여러 개)로 들어옵니다.
- 각 Attachment는 `Relation(attachment → lecture_session)`으로 같은 LectureSession Item에 연결됩니다.
- 교차 문서 분석의 범위는 "한 LectureSession에 연결된 모든 Attachment"입니다.
- 개정판(v2)은 새 Blob이며, `supersedes` Relation은 AI가 Suggestion으로 제안하고 사용자가 확정합니다.

### Attachment
- UUIDv4, 원래 파일명(NFC 정규화 + 원문 보존). 저장 경로는 Blob의 sha256으로 결정되므로 별도 안전 파일명이 필요 없습니다.
- MIME type(감지값과 신고값), size_bytes, blob_sha256, role, captured_at, cloud_policy
- backed_up_at(Hub 소유)
- 처리 상태 필드는 없습니다. 상태는 ProcessingJob에 있습니다(§9).

원본 Blob은 읽기 전용이며 추출/변환 결과는 Artifact Blob으로 따로 저장합니다.

### ContentBlock
Extractor는 여러 포맷을 공통 구조로 정규화합니다. ContentBlock은 테이블이 아니라 extraction Artifact 본문(`artifact/extraction`)의 block입니다(D26). block은 `id = sha256(canonical_json([blob, extractor.id, extractor.version, extractor.params, ordinal]))`(결정적), block_type, text 또는 structured payload, refs(Locator)를 가지고, 본문 안의 순서가 ordinal입니다. 같은 Blob을 같은 추출기·버전·params로 읽는 job은 하나뿐입니다. 이름이 달라 params가 다르면(같은 바이트를 Markdown과 plain text로 읽음) extraction Artifact가 둘입니다.

locator는 공통 Locator 스키마(D13)를 씁니다: `pdf_page`(page, 선택 box), `slide`(slide, shape), `doc_path`(DOCX/HWP/HWPX, 노트북), `sheet_range`(XLSX/CSV), `media_time`(녹음 Capture의 타임라인, 또는 가져온 오디오·비디오·자막 파일 Blob 자신의 타임라인), `line_range`(소스 코드·구조화 텍스트의 줄 범위), `archive_member`(ZIP 안의 멤버 경로), `image_region`, `web_snapshot`, `document`(D33).

## 5. Extractor 플러그인 인터페이스

FileExtractor 계약을 정의하고 형식별 adapter를 등록합니다. 각 extractor는 읽기 전용 원본 경로를 입력받아 document metadata, ordered ContentBlock 목록, warnings, extraction state, tool/version을 반환합니다.

변환기(descriptor `kind: render`, job type `render.<id>`)는 **PDF 렌디션**을 만듭니다. 변환기는 작업 디렉터리에 PDF를 쓰고, Hub는 그 파일에 원본을 적은 주석 한 줄만 더해(D42, HARNESS의 `rendition`) rendition Artifact(`subject_ref: blob:<원본>`)의 `content_blob`으로 저장합니다. Relation은 만들지 않습니다(D26). iPad·Android 뷰어는 PDF 렌더링만 구현하고, PPT/PPTX/DOCX/HWP 등은 Hub가 만든 렌디션 Blob을 보여줍니다. 변환기 버전이 바뀌어 다시 만들어도 옛 렌디션은 남고, 지우는 것은 원본의 purge뿐입니다. 렌디션은 원본이 아니며, AI 근거 Locator는 원본 형식의 위치(slide, doc_path 등)를 가리킵니다. 필기는 렌디션 Blob에 고정되고, 레이어가 생긴 렌디션은 pin되어 재생성·정리 대상에서 빠집니다(D12).

extractor는 형식 판별 결과(magic bytes + MIME)로 선택합니다. 확장자만으로 선택하지 않습니다. identify job이 child에서 Blob 바이트만으로 형식 계열을 판별하고, Attachment마다 확장자·신고 MIME이 그 계열 안에서만 좁힙니다(`refine`). extractor는 subprocess로 실행하고 timeout·Windows Job Object 메모리 상한을 두며, 결과는 stdout JSON으로 받습니다. parser 크래시나 무한 루프가 Hub 본체를 멈추지 않습니다(D16).

추출기·변환기 하나는 `campuslife_hub.extract`의 함수와 descriptor(`Extractor(id, version, entry, accepts, kind, limits)`)이고, `extractors.ALL`에 넣으면 등록됩니다. child 실행, 상한, 결과 매핑, Locator 앵커와 block id, 기록은 프레임워크가 맡습니다. ZIP 계열은 `extract/safe_zip.py`, XML은 `extract/safe_xml.py`, OLE 복합 파일(.doc·.xls·.ppt·.hwp)은 `extract/cfb.py`로만 엽니다.

도입한 라이브러리와 남은 후보(도입 전에 라이선스/유지보수/Windows 호환성 확인). AGPL(PyMuPDF, pyhwp, pyhwp2)과 GPL(mutagen, pysrt) 라이브러리는 쓰지 않습니다(D29):
- PDF: pypdfium2(PDFium, BSD-3/Apache-2.0, win_amd64·win_arm64 wheel). `extract/pdf.py`만 import합니다. 스캔 쪽의 OCR(#8)도 같은 엔진으로 쪽을 렌더링합니다(D29)
- PPTX·DOCX·XLSX: 표준 라이브러리. ZIP은 `safe_zip`, XML은 `safe_xml` 관문으로 열고 `extract/ooxml.py`가 content types·relationships를 읽습니다. python-pptx·python-docx·openpyxl은 쓰지 않습니다(무거운 네이티브 의존성, openpyxl은 수식과 캐시값을 한 번에 주지 않음, D29)
- CSV/TSV: 표준 라이브러리 `csv`
- 구형 .doc·.xls·.ppt: OLE 판별만 하고(`cfb`, olefile) 추출기는 두지 않습니다. 열람은 LibreOffice 렌디션이 맡습니다(D31)
- HWPX: 표준 라이브러리(`extract/hwpx.py`). ZIP은 `safe_zip`, XML은 `safe_xml` 관문으로 엽니다(D32)
- HWP 5: 표준 라이브러리와 olefile(`extract/hwp.py`, `cfb` 관문 위). HWP 3.x는 읽지 않습니다(§6). 열람용 렌디션은 LibreOffice와 H2Orestart입니다(D31). 학교 문서 샘플로 한글·표·수식 보존을 확인하는 일은 [사내] #60입니다
  - 비교한 안과 버린 이유(D32): pyhwp·pyhwp2는 AGPLv3+입니다. libhwp는 wheel이 cp311까지만 있고 소스 빌드에는 Rust 도구가 필요해, Python 3.12 이상인 Hub의 wheel 설치에 맞지 않습니다(마지막 릴리스 2022-11). python-hwpx는 `lxml<7,>=4.9`에 의존해 `safe_xml` 관문(D29) 밖에서 XML을 파싱합니다. 7.0.x는 HWP 5.0도 열지만, 암호·배포용 HWP는 지원하지 않습니다(PyPI). 한컴오피스 COM 자동화는 한컴 설치가 필요해 CI에서 돌릴 수 없습니다. 렌디션 PDF에서 읽는 안은 추출의 입력이 Blob과 params뿐이라는 결정(#7 본문 "세 추출기 이슈 공통 결정"의 렌디션 항목)에 어긋납니다. 직접 읽는 reader는 새 의존성이 없고(olefile은 BSD·순수 Python이고 이미 씀) Windows에 따로 설치할 것이 없습니다. 다른 후보는 라이선스·설치·Python 버전 관문에서 탈락했으므로 보존률은 재지 않았습니다
- 이미지: Pillow + OCR/Vision provider
- Audio/Video: FFmpeg 기반 metadata/audio extraction, STT/Vision adapter
- HTML·XHTML: 표준 라이브러리 `html.parser`(`extract/html.py`, D30). EPUB: 추출기 없음
- 열람용 PDF 변환: LibreOffice headless(MPL-2.0)와, HWP·HWPX는 그 확장 H2Orestart(GPL-3.0, Java)(D31). Hub는 둘을 배포하거나 내려받지 않고, 사용자가 설치한 soffice를 `serve --libreoffice PATH`로 가리킵니다
  - 변환기 `libreoffice`는 DOCX·PPTX·XLSX와 구형 DOC·PPT·XLS를, `libreoffice_hwp`는 HWP(5)·HWPX를 렌디션합니다. 둘 다 child가 soffice를 띄우고(`extract/office.py` 한 곳), job마다 새 프로필과 입력 사본으로 돕니다
  - 형식마다 `--infilter`로 필터를 강제합니다(구형은 "MS Word 97"·"MS PowerPoint 97"·"MS Excel 97", HWP·HWPX는 H2Orestart의 `Hwp2002_Reader`). soffice는 자기에게 없는 필터 이름을 버리고 형식을 스스로 판별하므로, H2Orestart가 없는 soffice에는 HWP를 보내지 않습니다. 그래서 `libreoffice_hwp`는 Hub가 시작할 때 `unopkg list --shared`에서 H2Orestart 확장 자신이 `is registered: yes`로 나열될 때만 등록됩니다(하위 항목의 등록 상태는 보지 않음, 일부만 등록된 `unknown`은 등록 안 함)
  - 슬라이드는 숨김 슬라이드도 쪽으로 넣어 슬라이드 N이 N쪽입니다
  - 결과: 도구를 시작할 수 없으면 blocked `needs_conversion`, exit 0인데 온전한 PDF가 없으면 `unsupported`(stderr 꼬리 200자), exit≠0은 한 번 더 시도한 뒤 실패, 시간 초과는 `unsafe_input`. 메모리 초과는 아래 §10

## 6. 파일별 처리 정책

### PDF
- 쪽마다 `page` 블록 하나를 내고, 블록은 그 쪽의 `pdf_page`를 가리킵니다. 쪽 번호는 쪽 트리 순서로 1부터 셉니다(인쇄된 쪽 레이블과 다를 수 있음). 쪽의 글이 `max_block_text_chars`보다 길 때만 같은 쪽의 블록 여럿으로 나눕니다(D29).
- 텍스트 층이 없는 쪽(텍스트 객체가 하나도 없는 스캔·이미지 쪽)은 text 없는 블록과 `no_text_layer` warning으로 남깁니다. OCR 또는 Vision fallback은 #8이 맡습니다(#8 PR6b: 세션 노트와 Inbox 제안의 입력인 PDF의 그런 쪽을 `ocr.pdf`가 vision 모델로 읽음, D36). 텍스트 층은 있는데 글자가 없는 쪽은 text `""` 블록으로 남겨 쪽과 블록이 1:1로 대응합니다.
- 표·이미지 추출은 v1에서 하지 않습니다(D29). 표/수식 추출은 틀릴 수 있으므로 원본 페이지 이미지를 함께 제시합니다(#8).
- 열기 비밀번호가 빈 암호화 PDF와 권한 플래그만 있는 PDF는 모든 뷰어처럼 열어서 추출합니다. 열기 비밀번호가 있으면 `password_required`, PDFium이 지원하지 않는 암호화는 `unsupported`, 열리지 않거나(잘린 파일, PDFium의 한도를 넘는 쪽 트리) 쪽 하나라도 불러올 수 없으면 `corrupt`입니다(D29).

### PPT/PPTX
- 슬라이드별 제목, 본문, 표, speaker notes, 이미지 reference를 추출합니다.
- 슬라이드 번호를 근거로 사용합니다.
- 열람용 PDF 렌디션은 숨김 슬라이드도 쪽으로 넣어 슬라이드 N이 N쪽입니다(D31).
- 차트와 이미지가 포함된 경우 별도 이미지 분석을 요청할 수 있습니다.

### DOCX
- 제목 계층, 문단, 표, 하이퍼링크를 보존합니다.
- 비밀번호 보호, DRM 파일은 우회하지 않습니다.

### HWP/HWPX (D32)
- HWPX는 `Contents/content.hpf`의 spine 순서로 파트를 읽습니다. spine에서 반복되는 파트는 한 번만 읽습니다. HWP 5는 DocInfo가 선언한 구역 개수만큼 `BodyText/Section0`…`Section{n-1}`을 읽고, 다른 스트림은 읽지 않습니다. 렌디션(H2Orestart)과 다른 내용을 읽지 않기 위해서입니다(렌디션이 그렇게 읽는지는 [사내] #60).
- 제목은 문단 모양에 개요 수준이 있을 때만입니다(D13). 글자 크기나 "1." 같은 패턴으로 추정하지 않으므로, 개요 스타일이 없는 공지는 heading 없이 문단만 남습니다. 위치는 모두 `doc_path`(heading_path, block_index)입니다. HWP는 쪽 나눔을 저장하지 않습니다.
- 블록은 다음과 같습니다.
  - 문단과 개요 제목.
  - `table`: 칸은 주소대로 놓고, 병합 칸은 왼쪽 위에 씁니다.
  - `footnote`: 각주·미주.
  - `equation`: 한컴 수식 스크립트의 텍스트입니다.
  - 글상자와 표·그림 캡션: 문단 블록입니다.

  각주·수식은 앵커한 문단과, 그 문단에서 먼저 시작한 것(표, 글상자, 캡션, 다른 각주·수식) 뒤에 놓입니다. 그래서 한 문단에 앵커한 것들은 그 문단 바로 뒤에 시작한 순서대로 놓입니다. 표 칸 안에 앵커한 각주·수식은 그 표 뒤에 놓입니다.
- 머리말·꼬리말·숨은 설명·필드 지시문은 뺍니다. 자동 번호는 쓰지 않습니다. 그림·OLE·차트·동영상은 블록 없이 `objects_skipped`로 남깁니다.
- 문서 보호는 우회하지 않습니다. `PrvText`(미리 보기 텍스트)로 대신 읽지도 않습니다. HWP의 보호 비트는 공개 스펙에 따라 다음처럼 처리합니다(실제 저장본은 [사내] #60).
  - 암호 문서와 배포용 문서는 `password_required`이고, 어느 쪽인지는 job의 실패 이유가 말합니다. 배포용 문서는 뷰어에서 열려도 본문이 암호화되어 있습니다.
  - DRM·인증서 DRM·인증서 암호화 문서는 비밀번호로 열리지 않으므로 `unsupported`입니다.
  - HWPX는 `META-INF/manifest.xml`이 암호화를 말하면 `password_required`입니다.
- 손상은 `corrupt`입니다.
  - 공통: 대소문자만 다른 이름이 둘인 파일(HWPX 멤버, HWP 항목).
  - HWPX: spine이 없거나 없는 파트를 가리키는 HWPX.
  - HWP: 선언한 구역이 없거나 구역 개수가 0인 HWP, 길이가 스트림을 넘는 record, 풀리지 않거나 deflate 끝 전에 끝나는 스트림.
- **HWP 3.x는 지원하지 않습니다.**
  - 실제 HWP 3 파일은 OLE 복합 파일이 아니므로 identify가 `application/octet-stream`으로 판별합니다. identify job만 남고 extract·render job은 없습니다(추출도 렌디션도 없음). 로컬 UI에는 `its name or declared type says another kind of file than its bytes, which are application/octet-stream`와 `no extractor reads application/octet-stream`가 보입니다(화면 문구는 영어).
  - 버전 3을 적은 OLE 파일은 `unsupported`입니다.
  - 어느 쪽이든 한글에서 HWPX로 저장해 다시 넣으면 읽힙니다.

### XLSX/CSV
- 워크북·시트·행열 구조를 유지합니다.
- 수식과 계산된 표시값을 구분합니다.
- 수치 데이터가 클 경우 전체 셀을 LLM에 보내지 않고 표 구조/통계/선택 범위로 요약합니다.
- 민감하거나 개인 식별 가능한 열은 cloud policy를 확인합니다.

### HTML (웹 스냅샷과 첨부, D30)
- 링크 Capture(`url`이 있는 Capture)의 페이지는 Hub가 한 번 가져와 `web_snapshot` Artifact로 둡니다. 스냅샷의 Blob은 Attachment처럼 identify·refine을 거치고, 서버가 보낸 media type이 신고 MIME 자리에 섭니다. 가져오는 규칙은 §10의 "웹 스냅샷"입니다.
- `text/html`·`application/xhtml+xml`은 `html` 추출기가 읽습니다. 클라이언트가 올린 `.html`·`.htm`·`.xhtml` 파일도 같습니다.
- 문자셋은 text 추출기와 같습니다. BOM → UTF-8(엄격) → CP949 순이고, 어느 것으로도 읽히지 않는 바이트는 U+FFFD와 `replaced_characters`입니다. `<meta>` charset, HTTP `Content-Type`의 charset, XHTML의 `<?xml encoding=…?>`은 읽지 않습니다. 옛 `euc-kr` meta가 남은 UTF-8 페이지가 흔하기 때문입니다. 근거는 로컬 합성 측정입니다. CP949 학사 문장이 UTF-8로도 유효한 경우는 길이별 20,000개씩 모두 0개였고, 반대로 UTF-8 한국어가 CP949로도 유효한 경우는 20,000개 중 1,783개였습니다(D30). EUC-KR 페이지는 CP949 차례에서 읽힙니다. 한국어 밖의 레거시 문자셋(Latin-1, Shift_JIS 등)은 읽지 않습니다.
- script·style의 글은 버립니다. h1–h6는 heading이 되어 `doc_path`를 이룹니다. 블록 요소(문단, 목록 항목, div 등)마다 문단 블록 하나이고, `br`은 문단 안의 줄바꿈입니다. 한 줄 안의 연속 공백은 인라인 요소를 사이에 두어도 공백 하나입니다.
- 표는 행마다 문단 블록 하나이고 셀은 탭으로 잇습니다. docx·pptx의 `table` 블록과 다른데, 학교 사이트에 흔한 레이아웃용 중첩 표가 쓸모없는 표 블록이 되지 않게 하려는 것입니다(D30).
- 정화와 boilerplate 제거는 하지 않으므로 메뉴·바닥글 문구도 색인됩니다. 원본 HTML은 E18 방식(attachment, nosniff, CSP sandbox)으로만 내보냅니다.

### ZIP 및 개발 자료
- ZIP은 내부 엔트리 목록, 압축 해제 크기, 중첩 수준, 파일 수를 확인합니다.
- path traversal, symlink, 압축 폭탄을 차단합니다.
- ZIP(D33, #13 PR4): `archive` 추출기가 먼저 멤버 목록을 `archive_listing` 블록에 한 줄에 하나씩 적고(폴더와 `__MACOSX/`는 뺌), 그다음 텍스트 계열 멤버(텍스트·Markdown·CSV·HTML·소스 코드·노트북·자막)를 그 형식의 추출기와 같은 함수로 읽습니다. 멤버에서 읽은 블록은 그 멤버를 `archive_member`로 인용합니다. PDF·Office 문서·이미지 같은 그 밖의 멤버는 목록에만 둡니다. 압축 파일의 extraction은 Artifact 하나라 멤버마다 Artifact를 만들 수 없기 때문입니다.
  - 안쪽 ZIP은 한 단계(`zip_max_depth` 2)까지 열고, 그 멤버를 바깥 경로 뒤에 ` › `로 이어 안쪽 ZIP의 줄 바로 뒤에 적습니다. 더 깊은 ZIP은 목록에만 두고 partial(`limit_reached`)입니다.
  - 압축이 풀리지 않거나 CRC가 맞지 않거나 그 형식의 추출기가 깨졌다고 본 멤버는 목록에 남고 `member_unreadable` warning과 함께 partial입니다. 나머지 멤버는 읽습니다. stored·deflated가 아닌 방식(bzip2, LZMA 등)으로 압축한 멤버도 풀지 않고 그렇게 둡니다. 열 수 없는 압축 파일은 `corrupt`입니다.
  - 안쪽 ZIP은 메모리가 아니라 job의 work 디렉터리에 임시 파일로 옮겨 적고 엽니다. 그 파일은 다 읽으면 지워집니다.
  - 상한(`max_blocks`·`max_text_chars`)은 목록과 모든 멤버를 합쳐 겁니다. 멤버는 남은 만큼만 읽습니다.
  - UTF-8 플래그 없이 CP949로 쓴 한국어 이름도 바르게 보입니다(`safe_zip`, D33).
- 소스코드/노트북은 텍스트와 구조만 분석하며 실행하거나 package install을 하지 않습니다.
  - 소스 코드·JSON·XML·YAML(D33, #13 PR3): `code` 추출기가 읽습니다. Python은 `ast`로 최상위 def·class마다, 나머지는 빈 줄로 끊은 줄 묶음마다 `code` 블록이 되고, 블록은 `line_range`로 줄을 인용합니다. 파싱되지 않는 Python은 `syntax_error` warning과 함께 줄 묶음으로 읽습니다.
  - Jupyter Notebook(nbformat 4 이상과 3, #13 PR3): `notebook` 추출기가 셀 순서대로 읽습니다. markdown 셀의 제목이 `doc_path`가 되고, 셀 출력과 첨부는 빼며 `outputs_skipped` warning을 답니다. JSON이 아니거나 노트북 모양이 아니면 `corrupt`입니다. 파일을 통째로 파싱하므로 48 MiB보다 큰 노트북은 읽지 않습니다(D33).
- 실행 가능 파일은 실행하지 않고 격리/메타데이터만 기록합니다. ZIP 멤버 가운데 바이트가 `MZ`·ELF·`#!`로 시작하는 것은 `archive_listing`의 payload `executables`에 그 줄을 적어 표시만 합니다(D33).

### Video
- 오디오·비디오 파일(MP4·M4A·MOV 등 ISO 계열, ADTS AAC, MP3, WAV, D33, #13 PR4): `media` 추출기가 컨테이너가 적은 길이와 트랙(종류·코덱·언어·샘플레이트·채널·크기)을 `media_info` 블록 하나에 담습니다. ISO 파일은 박스 머리만 읽고 미디어 데이터는 건너뛰므로 파일 크기와 상관없이 읽습니다. MP3·WAV는 tinytag(MIT, 순수 Python)가 읽고, ID3 태그 뒤에 ADTS가 오는 `.aac`는 ADTS로 읽습니다. tinytag는 파일 크기와 상관없이 64 MiB까지만 읽습니다(`tinytag_read_bytes`). 그 안에 아무것도 찾지 못한 쓰레기 바이트 파일은 길이 정보 없는 오디오 트랙 하나입니다. 오디오만 든 파일인지는 이름이 아니라 트랙으로 판단합니다. moov가 없거나, 박스가 부모 끝을 넘거나, 머리보다 짧은 ISO 파일은 `corrupt`이고, 박스가 `max_boxes`(100,000)를 넘으면 `unsafe_input`입니다.
- 오디오 트랙과 자막을 우선 추출합니다.
- 전체 프레임을 무차별 전송하지 않고 scene/keyframe sampling을 사용합니다.
- 시간 정보를 보존해 자막/전사/프레임을 연결합니다.
- 자막 파일(SRT, WebVTT, SAMI, #13 PR3): `subtitles` 추출기가 큐마다 `cue` 블록을 만들고, 블록은 자막 파일 Blob의 `media_time`으로 큐의 시각을 인용합니다. 시각을 읽지 못한 큐는 빼고 `malformed_cues` warning을 답니다.

## 7. 강의 전체 자료 통합 분석

한 LectureSession에 연결된 모든 Attachment의 추출이 끝나면:
1. 강의 녹음 transcript를 시간순으로 정리합니다.
2. PPT/PDF 페이지 순서 및 슬라이드 구조를 추출합니다.
3. HWP/DOCX 공지에서 과제 지침, 준비물, 마감일 후보를 추출합니다.
4. XLSX/CSV 실습 자료의 열, 수식, 데이터셋을 설명합니다.
5. ZIP 코드 과제의 파일 목록과 README/코드 구조를 설명합니다.
6. 강의 설명과 배포 자료 사이의 관계 및 차이를 분석합니다.
7. 핵심 주제별 상세 노트를 생성합니다.
8. 과제/시험/다음 주 준비사항을 Suggestion으로 만듭니다.
9. 출처는 LLM이 입력 블록에 붙인 프롬프트 별칭(`[B:n]`)으로만 인용하고, Hub `citations`가 별칭을 블록으로 사상·검증해 Locator로 바꿉니다(D13, #8 결정 6).
10. 일정과 할 일은 사용자가 Suggestion을 수락해야 Item이 되어 Planner에 들어갑니다(D10).

자료 간 상충하는 날짜/지시/버전은 AI가 임의로 고르지 않고, 서로 `conflicts_with`로 묶인 Suggestion 쌍으로 보여줍니다.

## 8. 출처 표시 예시

- 이진 탐색 트리 설명 — week04-slides.pdf, p. 12
- 과제 제출 기한 — assignment-guide.hwpx, 2. 제출 일정
- 실험 결과 평균 — lab-data.xlsx, sheet Result, range B4:B18
- 교수자의 시간 복잡도 설명 — lecture-audio.m4a, 00:32:10–00:33:05

locator를 추출할 수 없으면 파일명/문서 단위 근거로 표시하며 정밀 페이지를 추정하지 않습니다.

## 9. 파일 처리 상태

상태는 소유자별로 나뉩니다(D1).

- 수신·검증: 클라이언트 전송 상태와 Blob finalize 결과입니다. 해시 불일치는 finalize의 `409 hash_mismatch`로 끝나고, Hub에는 검증된 Blob만 등록됩니다. Attachment에는 수신 상태 필드가 없습니다.
- 추출·AI 분석: 해당 ProcessingJob의 `state`(`pending, running, retry_wait, succeeded, failed, blocked, cancelled`)와 `outcome_code`(`unsupported, password_required, corrupt, needs_conversion, partial, policy_blocked, budget_blocked, unsafe_input, confirmation_required, not_set_up`)입니다. `unsafe_input`은 위험한 구조나 상한 초과로 처리하지 않은 입력이며, 세부 사유는 동기화하지 않는 job error에 남깁니다(D20 U3).

한 강의 세션의 파일 일부가 실패해도 성공한 파일의 분석은 진행합니다. 화면의 요약 상태는 Hub가 job을 집계한 `processing_summary`이며 따로 저장하지 않습니다.

Windows 로컬 UI는 파일마다 그 파일에 필요한 job(Blob의 identify, 판별 결과로 고른 extract·render)의 최근 상태와 `outcome_code`, 실패 이유를 보여 줍니다. 링크 Capture는 Capture에 붙은 줄 하나가 fetch job과 스냅샷의 identify·extract job을 같은 방식으로 보여 줍니다(D30). 이름과 바이트의 불일치, "읽는 추출기 없음", 처리 규칙이 바뀌었거나 새 추출기·새 버전이 이 파일을 읽을 수 있다는 사실은 저장하지 않고 화면을 그릴 때 계산합니다.

**재처리:** `reprocess`는 `capture.ingest`를 nonce와 함께 다시 넣고, 그 nonce가 identify·extract·render job params에 들어가 다시 돕니다. 강의 세션에 이어진 Capture는 그 녹음 전사·사진 읽기 job도 nonce로 다시 계획되어 provider로 다시 보내고, 새 전사·설명으로 노트도 다시 만들어 비용이 다시 듭니다(확인·예산 적용, D36). 원본 Blob은 바꾸지 않고, 같은 추출기 버전이면 block id가 같습니다. 추출기를 올려도 자동으로 다시 처리하지 않으므로, 새 버전으로 읽히고 싶은 Capture는 재처리합니다. 새로 생긴 추출기·변환기는 다릅니다. Hub가 시작할 때, 지금 identify 규칙으로 판별된 파일 가운데 그것이 한 번도 읽지 않은 파일에 job을 넣습니다. 같은 업데이트가 identify 규칙(`sniff.VERSION`이나 identify 상한)도 바꾸면 기존 파일은 그 조건에 들지 않으므로 재처리해야 새 추출기로 읽힙니다(D26).

## 10. 보안 및 리소스 보호

- 확장자만 믿지 않고 magic bytes/MIME을 확인합니다.
- 원본은 해시 확인 후 읽기 전용으로 처리합니다.
- 매크로, 스크립트, 외부 링크, embedded object를 자동 실행하지 않습니다. OOXML의 매크로 파트와 External 관계는 읽지도 가져오지도 않고, PDF는 form 환경을 띄우지 않으므로 JavaScript가 돌지 않고 XFA를 읽지 않습니다(D29). LibreOffice 렌디션은 job마다 새 프로필에 매크로 실행·액티브 콘텐츠·링크 갱신을 끄는 설정을 먼저 쓰고 돕니다. soffice 자신의 네트워크는 막지 못합니다(D31, PRIVACY-SECURITY "문서 렌디션").
- ZIP 추출은 파일 수/압축 해제 크기/중첩 깊이/경로를 제한합니다.
- parser는 timeout, 메모리 및 블록 수 제한을 가집니다. PDF의 쪽 수는 따로 묶지 않습니다. 쪽마다 블록이 적어도 하나라 `max_blocks`가 먼저 묶습니다(D29).
- PDFium이 `mem_bytes`를 넘으면 Windows(Hub가 도는 곳)에서는 `unsafe_input`으로 끝납니다. POSIX에서는 child가 시그널로 죽어 crash로 보이므로 한 번 더 시도한 뒤 outcome 없이 실패합니다(받아들인 차이, D29).
- LibreOffice 렌디션도 같습니다. soffice는 child의 상한을 물려받아, `mem_bytes`를 넘으면 Windows에서는 Job Object가 알려 `unsafe_input`으로 끝납니다. POSIX에서는 soffice가 RLIMIT_AS로 exit≠0하고 child는 이것을 crash와 가르지 못하므로, 한 번 더 시도한 뒤 outcome 없이 실패합니다(받아들인 차이, D31).
- child는 reader를 싣기 전에 `sqlite3`·`_sqlite3`·`socket`·`_socket`·`ssl`·`_ssl`·`http.client`·`urllib.request`·`campuslife_contracts`의 import를 막습니다. 라이브러리가 이것을 import하려 해도 실패합니다. 이것들을 거치는 표준 모듈(`importlib.metadata`, `email.utils`, `xml.sax.saxutils`, `asyncio`, `logging.handlers`)도 child에서 쓸 수 없으므로, 새 reader 라이브러리를 들일 때 확인합니다(D29).
- 상한은 `Limits` 표(`services/agent/src/campuslife_hub/extract/limits.py`)입니다. 추출기·변환기는 descriptor마다 자기 표를 가지고, identify는 `IDENTIFY_LIMITS`를 씁니다. 아래 기본값은 셋이 지금 같이 쓰는 값입니다. 표는 child 요청에 실리고, 해시가 그 reader의 pipeline 버전(`<id>-<version>+L<해시 8자>`)에 들어가므로 값을 바꾸면 그 reader만 새 job이 됩니다. 넘으면 job은 `outcome_code: unsafe_input`으로 끝나고 다시 시도하지 않습니다.

| 상한 | 기본값 | 출처 |
|---|---|---|
| `timeout_s` (child 한 번의 실행 시간) | 120 s | 측정하지 않음. 형식별 추출기(#6·#7·#13)와 변환기(D31)가 수백 MiB 강의 PDF·슬라이드에 필요한 여유로 둠 |
| `mem_bytes` (child 메모리: POSIX 주소 공간, Windows commit) | 1 GiB | 위와 같음 |
| `input_max_bytes` (extract·render가 통째로 읽는 Blob) | 256 MiB | 위와 같음. identify는 이 상한을 받지 않음(아래). `media`는 64 GiB(박스 머리와 프레임 머리만 읽어 메모리와 상관없음). MP3·WAV는 파일 크기와 상관없이 tinytag가 읽는 바이트를 `tinytag_read_bytes` 64 MiB로 묶음: 정상 파일은 앞 프레임에서 끝나고(280 MiB MP3·3 GiB WAV 0.04 s), 가장 느린 쓰레기 바이트(ID3 뒤 `0xFF`)도 예산에서 5.73 s로 끝남(로컬 합성 실제 child 5회, `media.MediaLimits`, D33). `archive`는 1 GiB(파일을 통째로 읽지 않고 멤버 합계가 `zip_max_total_bytes`에 묶임). `notebook`은 48 MiB: 짧은 문자열 리스트의 JSON은 파싱하면 파일 바이트의 약 16배라(로컬 합성 측정, `notebook.LIMITS`). minify한 빽빽한 객체·배열(21–25배)을 `metadata`에 담은 노트북은 이 안에서도 `unsafe_input`(받아들인 단점, D33) |
| `rendition_max_bytes` (변환기가 쓴 PDF) | 512 MiB | 위와 같음 |
| `stdout_max_bytes` (child 출력) | 64 MiB | text 추출기 측정: `max_blocks`에서 멈춘 출력이 약 10 MiB, 긴 블록 몇 개짜리 한국어 텍스트가 `max_text_chars`에서 멈추면 약 24 MiB |
| `max_blocks` (본문 하나의 블록) | 20,000 | Hub가 본문을 만들고 검증하는 데 블록당 약 0.78 ms(20,000이면 약 16 s, handler timeout 안). 300쪽 교재 하나(약 3,000블록)를 자르지 않음. 50,000(약 38 s)은 timeout 여유가 적음. #13이 Locator kind를 더한 뒤 다시 잼(2026-12-01, 5회): `doc_path` 0.92 ms, `line_range` 1.48 ms, `archive_member` 1.43 ms. `line_range` 블록 20,000개가 29.6 s로 handler 여유(`HANDLER_SLACK` 60 s) 안이라 그대로 둠 |
| `max_block_text_chars` / `max_text_chars` | 200,000 / 8,000,000자 | 위 출력·본문 상한 안에 들도록 정함 |
| `body_max_bytes` (Hub가 저장하는 본문, canonical JSON) | 64 MiB | `max_blocks`에서 멈춘 본문이 약 12.6 MiB |
| `zip_max_members` | 10,000 | 멤버 10,000개 ZIP의 identify가 0.05 s·26 MiB |
| `zip_max_total_bytes` / `zip_max_member_bytes` | 1 GiB / 256 MiB | 여기서는 측정하지 않음. 파트·스트림을 이 상한 아래에서 푸는 `hwpx`·`hwp`는 자기 입력으로 쟀고(아래, #7). `archive`(#13): 250 MiB 안쪽 ZIP을 든 압축 파일이 0.47 s·106 MiB(안쪽 ZIP을 work의 임시 파일로 옮겨 엶. 메모리에 들 때는 356 MiB), 짧은 텍스트 멤버 10,000개가 0.39 s·44 MiB(`archive.LIMITS`) |
| `zip_max_ratio` (멤버 하나의 압축 해제 비율) | 200 | 0으로 채운 64 MiB의 deflate 비율 1,029(zip bomb)와, 한 문단을 140번 반복한 1 MiB Markdown의 비율 3.8 사이 |
| `zip_max_depth` (ZIP 안의 ZIP) | 2 | 바깥 ZIP과 그 안 한 단계 |

identify는 Blob을 통째로 메모리에 올리지 않으므로 파일 크기와 상관없이 판별합니다. 앞부분을 읽고, ZIP은 멤버 이름만 보고(경로 탈출·링크·중복 이름과 멤버 개수를 검사하고, 암호화된 멤버는 `password_required`로 끝냄. 중첩 ZIP은 열지 않음), OLE 파일은 `cfb` 관문으로 FAT와 디렉터리만 읽어 루트 디렉터리 항목(`WordDocument`, `Workbook`·`Book`, `PowerPoint Document`, `FileHeader`, 암호화된 OOXML의 `EncryptedPackage`·`\x06DataSpaces`)으로 판별합니다. 항목 이름은 MS-CFB처럼 대소문자 없이 비교합니다(D32). PDF 머리 `%PDF-`는 앞 1024바이트 안에서 찾습니다. 바이트 상한은 extract·render job에 걸립니다. `input_max_bytes`는 Blob을 읽을 때, ZIP 전체 바이트는 추출기가 아카이브를 열 때, ZIP 멤버 바이트와 압축 비율은 멤버를 읽을 때 겁니다(D26).

측정은 모두 로컬(Linux, CPython 3.12, 2026-11-28)에서 시험이 만든 합성 입력(한국어·영어 Markdown, ZIP)으로 했고, 사용자 파일이나 운영 데이터가 아닙니다. 수치와 측정 방법은 `limits.py` docstring에 있습니다.

형식별 추출기(`delimited`·`docx`·`pptx`·`xlsx`·`pdf`)는 위 기본값을 그대로 쓰고(OOXML 셋은 `max_tree_part_bytes` 16 MiB를 더함), 각 모듈의 `LIMITS` docstring이 그 형식의 합성 입력으로 실제 child를 5회 잰 중앙값과 범위를 적습니다(로컬, 2026-11-30). 예: 500쪽 합성 PDF가 0.23 s, 상주 메모리 34 MiB, 주소 공간 46 MiB였고, 500쪽을 읽는 가장 작은 RLIMIT_AS는 47 MiB였습니다. 실제 강의 파일로 하는 확인은 #60([사내])이 맡습니다.
- `html` 추출기는 위 기본값을 그대로 씁니다. 페이지는 `max_text_chars` × 4 = 32,000,000바이트(마크업 포함)까지 읽고, 그 뒤는 `limit_reached`로 partial입니다. 웹 스냅샷 상한 32 MiB보다 조금 작습니다. 로컬 합성 측정(Linux, CPython 3.12, 2026-11-30, 32 MiB 합성 페이지를 실제 child로 5회, 중앙값): 짧은 문단은 `max_blocks`에서 0.21 s·109 MiB, 긴 한국어 문단은 `max_text_chars`에서 0.17 s·119 MiB, 마크업뿐인 페이지는 바이트 상한까지 읽어 2.97–7.39 s·111–326 MiB, 메모리가 가장 컸던 경우(단어와 `<`만 있는 글)는 5.26 s·468 MiB였습니다. 실제 페이지로는 측정하지 않았습니다. 수치는 `extract/html.py`의 `LIMITS` docstring에 있습니다.
- `hwpx`는 위 기본값을 그대로 씁니다. 파트를 통째로 읽어 스트림으로 파싱하므로 ZIP 상한이 파트마다의 크기와 비율을 묶습니다. `hwp`는 기본값에 `cfb_max_entries` 10,000을 더한 `HwpLimits`를 씁니다. DocInfo와 구역의 압축 해제에는 ZIP 상한을 그대로 겁니다. 스트림 하나는 `zip_max_member_bytes`·`zip_max_ratio`, 합계는 `zip_max_total_bytes`이고, 넘으면 `unsafe_input`입니다.
  - 출처: 로컬 합성 측정입니다(Linux, CPython 3.12, 2026-11-30 ~ 2026-12-01, 시험 생성기 `tests/hwp_files.py`의 합성 입력을 실제 child로 5회 잰 중앙값과 최대 RSS). 실제 한컴 저장본으로는 측정하지 않았고, 실제 강의 파일의 크기·항목 수·압축 비율은 [사내] #60이 확인합니다. 수치와 방법은 `extract/hwpx.py`·`extract/hwp.py`의 `LIMITS` docstring에 있습니다.
  - `cfb_max_entries`: 항목 10,000개(구역 9,997개)는 4.10 s·43 MiB입니다. 상한을 풀면 25,000개가 `max_blocks`에서 20.03 s 걸립니다. olefile은 스트림을 찾을 때 항목을 차례로 훑으므로 비용이 항목 수의 제곱에 비례합니다. 기본 상한에서 그 파일은 1.45 s에 `unsafe_input`입니다.
  - HWPX: 문단 30만 개는 `max_blocks`에서 0.27 s·118 MiB입니다. 2백만 run짜리 문단 하나(111.5 MiB XML)는 `max_text_chars`에서 8.45 s·262 MiB입니다. `zip_max_member_bytes` 바로 아래인 251 MiB XML 표는 11.41 s·525 MiB입니다. 빈 행 백만 개 끝에 `MAX_COLUMNS` 칸이 있는 표는 2.71 s·136 MiB입니다(행을 표 폭만큼 만들던 때는 1 GiB를 넘었음).
  - HWP: 문단 30만 개는 0.16 s·59 MiB, 6만 행 표는 1.19 s·70 MiB, 각주·수식이 달린 문단 10만 개는 0.21 s·83 MiB입니다. 문단 모양 1,600만 개(0.7 MiB)는 2.93 s·265 MiB입니다. 제어 문자 없는 1.33억 자 문단(1.8 MiB)은 `max_text_chars`에서 1.57 s·529 MiB이고, 248 MiB로 풀리는 구역은 0.36 s·518 MiB입니다. 메모리가 가장 큰 경우가 이 둘입니다. 구역을 통째로 푼 뒤 읽으므로 `zip_max_member_bytes`와 `mem_bytes`가 함께 갑니다.
  - 변화 없이 반복한 합성 마크업이나 음절은 `zip_max_ratio` 200을 넘어 `unsafe_input`입니다. 예를 들어 같은 run 2백만 개는 약 300배입니다. 실제 파일의 비율은 #60이 확인합니다.
- LibreOffice 변환기 둘(`libreoffice`, `libreoffice_hwp`)은 `extract/office.py`의 `LIMITS`(시간 120 s, 메모리 1 GiB, 나머지는 기본값)를 씁니다. 측정하지 않은 값이고, 실도구 CI가 그 안에서 합성 덱·문서·워크북을 렌디션하는 것만 봅니다. 실제 강의 파일로 재는 일은 [사내] #60입니다. 시작할 때의 probe(`--version`, `unopkg list --shared`)도 같은 메모리 상한과 측정하지 않은 60 s로 돕니다(D31).
- 손상 자료와 열기 비밀번호·DRM은 우회하지 않습니다. 빈 열기 비밀번호로 암호화했거나 권한 플래그만 있는 PDF는 모든 뷰어처럼 열어 읽습니다(D29). HWP의 배포용 문서도 `password_required`이고, 미리 보기 텍스트로 대신 읽지 않습니다(D32).
- **웹 스냅샷(D30):** 링크 Capture의 페이지는 **주소 관문**(`webfetch` 모듈 하나)으로만 가져옵니다. 관문은 httpcore의 연결 지점에서 이름을 한 번 풀고, 받은 주소를 모두 거부 표로 판정하고, 판정한 주소로 연결합니다. 리다이렉트 hop마다 다시 풀고 다시 판정하므로 DNS rebinding도 막히고, 답 가운데 하나라도 거부 주소면 전부 거부합니다.
  - 거부 표: IPv4는 0/8, 10/8, 100.64/10, 127/8, 169.254/16, 172.16/12, 192.0.0/24, 192.0.2/24, 192.88.99/24, 192.168/16, 198.18/15, 198.51.100/24, 203.0.113/24, 224/4, 240/4. IPv6는 2000::/3만 허용하고 그 안의 2001::/23(Teredo 포함)·2001:db8::/32·2002::/16(6to4)은 거부. 그래서 **tailnet 두 범위**(100.64.0.0/10, fd7a:115c:a1e0::/48), loopback, 사설, link-local, IPv4-mapped, NAT64, 멀티캐스트가 모두 막힙니다.
  - URL 규칙(hop마다): http/https만, userinfo가 있으면 `unsupported`, 포트는 1–65535 가운데 Fetch 표준의 bad port만 거부. host는 UTS46으로 매핑한 뒤 ASCII label은 그대로 두고(브라우저처럼 `r3---sn-x`, `foo-`, 밑줄을 받음) 비ASCII label만 IDNA2008로 바꿉니다(`faß.test` → `xn--fa-hia.test`). 이모지 label은 `unsupported`라 브라우저보다 엄격합니다. 숫자로 끝나는 host(`2130706433`, `0x7f.1`, `127.1`, `0177.0.0.1`)는 URL 표준대로 IPv4로 읽어 표가 판정합니다.
  - 요청: 프록시를 쓰지 않음(환경 변수 무시). GET만, 리다이렉트 20회, Referer 없음. 헤더는 `User-Agent: CampusLife-Hub/<ver>`, `Accept`, `Accept-Encoding: identity`뿐이고 쿠키·인증 헤더는 없습니다. identity가 아닌 `Content-Encoding`은 `unsupported`(압축 폭탄). 하위 리소스는 받지 않습니다.
  - outcome: URL 규칙 위반, 허용하지 않는 타입(`text/html`, `application/xhtml+xml`, `text/plain`, `application/pdf` 밖)·인코딩은 `unsupported`, 거부 주소·크기 초과·리다이렉트 초과는 `unsafe_input`, DNS 실패·연결 오류·시간 초과·5xx·408·429는 재시도, 그 밖의 4xx는 `http <code>`로 실패. 200 응답만 저장합니다.

| 웹 스냅샷 상한 (`webfetch.FetchLimits`) | 기본값 | 출처 |
|---|---|---|
| `max_bytes` (본문) | 32 MiB | 측정 안 함. 공지 페이지나 학교가 거는 PDF의 여유값. 실측은 [사내] #72 |
| `connect_s` (이름 풀이와 연결) | 10 s | 측정 안 함 |
| `read_s` (두 읽기 사이) | 30 s | 측정 안 함 |
| `total_s` (모든 hop을 합친 전체) | 120 s | 측정 안 함. handler timeout은 이것 + 60 s |
| `max_redirects` | 20 | Fetch 표준과 같음 |

- 외부 AI 전송은 `ProviderGateway` 하나를 거치며, 입력의 가장 엄격한 cloud policy(D8)를 그 자리에서 확인합니다.
- `confirm_each_send`를 켜면 보낼 내용과 예상 비용을 확인한 뒤 전송하고, 모든 전송은 audit_log에 남습니다.
- AI 결과는 원본을 대체하지 않으며 source reference와 model/prompt 버전을 보존합니다.

## 11. 구현 우선순위

1. 파일 다중 첨부와 LectureSession 연결(Relation)
2. PDF 텍스트 및 OCR, PDF 렌디션
3. PPTX/DOCX/XLSX
4. HWPX 및 HWP 5(D32)
5. 이미지 및 코드/텍스트/ZIP
6. 다중 문서 통합 요약과 근거 추적
7. 오디오/비디오/자막 처리
8. 파일 내 semantic search 및 고급 cross-document QA
