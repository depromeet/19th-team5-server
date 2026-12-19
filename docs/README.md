# docs

서비스 정책, 확정된 설계, 기술 결정을 코드와 같은 레포에서 관리합니다.

| 폴더·파일 | 무엇을 | 답하는 질문 |
| --- | --- | --- |
| [`policy.md`](policy.md) | 현재 서비스 정책(비즈니스 규칙·기준값). 계속 갱신 | 서비스 규칙이 뭐지? |
| [`api/`](api/README.md) | 프론트엔드 공유용 REST API 명세와 날짜별 변경 이력. 계속 갱신 | REST API를 어떻게 부르지? 뭐가 바뀌었지? |
| [`realtime-api.md`](realtime-api.md) | 프론트엔드 공유용 실시간(WebSocket · WebRTC) 연동 계약. 계속 갱신 | 실시간 연동을 어떻게 하지? |
| [`design/`](design/) | 현재 시스템 설계. 계속 갱신 | 지금 어떻게 돼 있지? |
| [`rfc/`](rfc/) | 변경 제안. 큰 변경을 구현 전에 리뷰받는 용도 | 이렇게 바꿔도 될까? |
| [`adr/`](adr/) | 결정 근거. 한 번 쓰면 고치지 않음 | 왜 이렇게 됐지? |
| [`experiments/`](experiments/) | 가설, 재현 방법, 측정 결과 | 실제로 검증해 봤나? |

## 흐름

```
1. design/ 에 현재 설계가 있다
        │
2. rfc/ 에 변경을 제안한다 (PR로 리뷰)
        │
        ├─ 거절 → RFC 상태를 "거절"로 남기고 끝
        │
3. 승인 → adr/ 에 결정을 남기고, design/ 문서를 고친다
```

## 언제 무엇을 쓰나

- **policy·design만 고치기**: 작은 수정 (예: 비밀번호 최소 길이 8자 → 10자처럼 비즈니스 규칙·값이 바뀌면 `policy.md`를 고치고, 인용하는 `design/` 문서도 함께 맞춘다)
  - 비즈니스 규칙과 기준값의 원본은 `policy.md`다. `design/`에는 DB 제약·계산식·검증 흐름 등 구현 문맥에 필요한 값을 정책 ID와 함께 인용한다. 두 문서가 어긋나면 비즈니스 규칙은 `policy.md`를, 구현 방식은 `design/`을 따른다.
  - 정책 변경 이력은 디자인·웹 파트도 바로 확인할 수 있도록 PR 단위로 `policy.md` 하단에 기록한다.
- **RFC부터 쓰기**: 다른 사람이 "이거 왜 바뀌었지?" 하고 물어볼 만한 변경
  - 여러 서버(core ↔ realtime)에 걸친 변경
  - `proto/` 계약 변경, DB 스키마의 큰 변경
  - 새 인프라·라이브러리 도입, 되돌리기 어려운 결정
- **ADR만 쓰기**: RFC 없이 정한 결정이라도 이유를 남길 만하면 (예: 초기 기술 스택 선택)
- **실험 기록**은 [공통 템플릿](experiments/_template.md)에 따라 저장소 루트의 `docs/experiments/`에 남긴다. 기존 설계를 유지한 실험도 기록할 수 있다. 설계가 바뀌면 관련 RFC나 ADR에서 실험 결과를 연결한다.

## 파일 이름

서버(core / realtime)가 아니라 **도메인**으로 나눈다. 기능 하나가 두 서버에 걸쳐 있어도 한 파일에서 흐름을 본다.

| 폴더 | 이름 규칙 | 예시 |
| --- | --- | --- |
| `experiments/` | `YYYY-MM-DD-도메인-실험주제.md` | `2026-12-16-reservation-validation-performance.md` |
| `design/` | `도메인.md` | `auth.md`, `reservation.md` |
| `rfc/` | `NNNN-도메인-바꾸려는것.md` | `0001-auth-websocket-ticket.md` |
| `adr/` | `NNNN-도메인-정한것.md` | `0001-auth-use-jwt.md` |

- **번호:** RFC와 ADR에만 4자리 번호를 붙인다. design은 도메인마다 하나뿐이고 계속 고쳐 쓰므로 붙이지 않는다.
  - 번호는 PR을 올릴 때 그 폴더의 다음 번호로 정한다. RFC와 ADR은 따로 센다.
  - 본문에서는 `RFC-0003`, `ADR-0003`처럼 종류를 붙여 부른다.
  - 거절된 RFC와 대체된 ADR도 번호를 그대로 두고, 그 번호를 다시 쓰지 않는다.
  - 열린 PR 두 개가 같은 번호를 쓰면, 나중에 머지하는 쪽이 번호를 바꾼다.
- **도메인:** `design/`의 파일 이름과 같게 쓴다(`auth.md`의 결정은 `NNNN-auth-...`). design 문서가 없는 주제를 결정할 때는 design 문서를 함께 만든다. 두 서버에 걸치는 주제(배포, 로깅, 공통 에러 형식 등)도 마찬가지다(예: `infra.md`, `observability.md`). 한 서버에만 해당하는 기술 결정은 서버 이름을 쓴다(예: `0002-realtime-use-gorilla-websocket.md`).
- **형식:** 영문 kebab-case로 쓴다. ADR은 정한 내용을 동사구로(`use-jwt`), RFC는 바꾸려는 것을(`websocket-ticket`) 쓴다.
- RFC와 그 결과 ADR은 번호가 달라도 된다. 짝은 ADR 첫 줄의 "관련 RFC" 링크로 잇는다.
- **실험 날짜**는 측정일을 기준으로 한다. 같은 주제를 다른 날 다시 측정하면 새 문서에서 이전 결과를 연결한다.

## 문서 제목

| 폴더 | 제목 | 예시 |
| --- | --- | --- |
| `experiments/` | 비교한 대상이나 검증한 질문 | 예약 검증 순서와 방 잠금 시점 비교 |
| `design/` | 도메인 이름 | 인증/인가 설계 |
| `rfc/` | 무엇을 바꾸는지 | WebSocket 인증을 티켓 방식으로 변경 |
| `adr/` | 정한 내용을 평서문으로 | 인증에 JWT를 사용한다 |

제목은 한국어로 쓰고 번호는 넣지 않는다. 번호는 파일 이름에만 둔다.

각 폴더의 `_template.md`를 복사해서 시작한다.

## 템플릿 참고 자료

| 템플릿 | 참고 | 가져온 것 |
| --- | --- | --- |
| design | [Design Docs at Google](https://www.industrialempathy.com/posts/design-docs-at-google/) | 목표와 비목표 |
| rfc | [Rust RFC 템플릿](https://github.com/rust-lang/rfcs/blob/master/0000-template.md) | 단점, 미해결 질문 |
| adr | [Documenting Architecture Decisions (Michael Nygard)](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions), [MADR](https://adr.github.io/madr/) | 상황 / 결정 / 결과 |

## 무엇을 어디에

| 무엇 | 어디 |
| --- | --- |
| 실험 방법과 측정 결과 | [`docs/experiments/`](experiments/) |
| 서비스 정책 (비즈니스 규칙·기준값) | [`docs/policy.md`](policy.md) |
| 프론트엔드 공유용 실시간 연동 계약 (WebSocket · WebRTC) | [`docs/realtime-api.md`](realtime-api.md) |
| 기능 설계, 서버 간 흐름 | `docs/design/` |
| 큰 변경 제안·결정 | `docs/rfc/`, `docs/adr/` |
| 서버 간 gRPC 계약 | [`proto/`](../proto/) |
| 패키지 구조, 실행 방법, 로컬 설정 | `services/core/README.md`, `services/realtime/README.md` |
| 공용 개발 서버 배포·운영 절차 | 루트 [`DEPLOY.md`](../DEPLOY.md) |
