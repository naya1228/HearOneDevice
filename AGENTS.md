# HearOneDevice

PC 시스템 오디오를 블루투스(BLE)로 Android 폰에 실시간 전송하는 앱 (PC: Tauri/Rust/React, 폰: Kotlin).

## 문서 (유일한 기준)

| 문서 | 용도 |
|---|---|
| `docs/DEVELOPMENT.md` | 폴더 구조, 코드·주석·기록 규칙 |
| `docs/PROTOCOL.md` | PC ↔ 폰 BLE 프로토콜 (UUID, QR, 패킷, 인증, 암호화, 시험 값) |
| `docs/CODECS.md` | 코덱 번호 표 및 변경·추가 방법 |
| `docs/FEATURES.md` | PC·폰 앱 기능 명세 |
| `docs/HISTORY.md` | 기존 구현의 배경·전제 (이미 있는 코드를 바꿀 때 해당 절 확인) |
| `docs/DECISIONS.md` | 확정된 결정 기록 ("왜") |
| `docs/reviews/README.md` | 에이전트 간 코드 리뷰 핸드오프 규약 |

## 핵심 규칙
- **한 파일 = 한 가지 기능**, 계층 분리(캡처 ↔ 코덱 ↔ BLE), 플랫폼별 구현은 동일 인터페이스로 분리.
- 값·규칙·기능은 `docs/` 한 곳에만 적고, 코드 주석은 구현하는 문서와 절 이름만 가리킨다 (`// docs/PROTOCOL.md: 연결 확인`).
- 프로토콜·상수를 바꾸면 문서와 양쪽(PC·폰) 코드를 함께 바꾼다.
- 프런트엔드 빌드·실행은 `bun` 사용 (`package.json`, `bun.lock`).
