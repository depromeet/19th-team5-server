# 권한(인가) 설계

담당: 노을 | 최종 갱신: 2026-12-03

## 개요

누가 어떤 자원에 어떤 조건에서 무엇을 할 수 있는지를 `자원:행동` 단위의 표 하나로 정하고, core와 realtime이 이 표를 따르는 판단 함수 하나씩으로 확인한다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md)). 토큰 발급과 검증은 [인증/인가 설계](auth.md)가 다룬다.

입력으로 삼은 정책 (이 문서는 정책을 정하지 않고, 서버가 지킬 규칙으로만 옮긴다. IA와 최종 화면이 다르면 최종 화면을 따른다):

- 자소서는 면접관에게만 보인다. 면접관은 시작 1시간 전부터 면접이 끝날 때까지만 그 방 면접자의 자소서를 본다
- 면접관은 자기가 쓴 질문지만 본다. 같은 방 다른 면접관의 질문지는 보지 못한다
- 면접방 목록과 상세는 로그인 없이 볼 수 있다
- 면접관은 2부 커스텀 질문을 시작 1시간 전부터 쓰고, 대기실이 열리면(시작 15분 전) 읽기만 한다
- 면접관은 질문을 넘기고, 필요하면 2부를 건너뛸 수 있고, 면접을 마친다. 면접자는 나갔다가 정해진 시간 안에 다시 들어올 수 있다
- 면접관은 면접 중 면접자·질문마다 메모를 남긴다. 메모는 쓴 면접관만 보는 개인 노트다. 같은 방 다른 면접관도, 대상 면접자도 보지 못한다
- 녹음 여부는 면접자가 고른다
- 면접관은 면접이 끝나고 5분 안에 평가표(키워드·한 줄 평)를 낸다. 평가는 받은 면접자만 보고, 한 줄 평은 「면접관 1, 2」로만 보인다
- 면접자는 면접관에게 좋아요만 준다. 면접관이 받은 좋아요는 공개된다
- 노쇼 경고 횟수는 본인만 본다
- 운영자가 면접방을 열고 공지를 쓴다. 관리자 화면은 v1에 없다

## 목표와 비목표

**목표**

- 표에 없는 행동은 거부한다. 새 API에서 권한 확인을 잊으면 열리는 것이 아니라 막힌다
- 같은 권한을 쓰는 API는 몇 개든 같은 답을 낸다. 자소서 텍스트 조회와 첨부파일 다운로드가 서로 다른 조건으로 열리지 않는다
- core와 realtime이 "그 방의 면접관/면접자"를 같은 정의 하나로 판단한다
- 표의 줄마다 허용 1개와 거부 경계를 테스트로 확인한다

**비목표**

- 면접권, 개설 요청 횟수, 정원, 노쇼 경고. 할 수 있는지가 아니라 몇 번·몇 명인지라서 [예약 설계](reservation.md)에서 다룬다
- 신고 처리. 쌓아 두고 DB에서 직접 처리한다
- 권한 엔진이나 관계 저장소. 기존 테이블을 조회한다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md))

## 서버별 역할

- core (Kotlin): REST API의 모든 권한 판단. "참가 중인 예약" 정의를 갖고, realtime에 `GetParticipants`로 같은 결과를 준다
- realtime (Go): 방 안 진행만 판단한다. 방이 없을 때 첫 `room.join`에서 `GetParticipants`를 호출해 받은 참가자 ID와 방 역할을 판단 근거로 삼고, 방이 삭제될 때까지 보관한다 ([방 설계](room.md#방의-수명))

## 판단 근거

| 근거 | 어디서 | 값 |
| --- | --- | --- |
| 계정 역할 | JWT `roles` | `MEMBER`, `ADMIN` |
| 계정 상태 | `member.status` | `ACTIVE`, `RESTRICTED`, `WITHDRAWN` |
| 방 역할 | 참가 중인 예약의 `reservation.role` | `INTERVIEWER`, `INTERVIEWEE` |
| 시각 | `interview_room.starts_at`과 서버 시계 | |

**참가 중인 예약**은 아래 하나로만 정의하고, 방 역할이 필요한 판단은 모두 이 조회를 거친다. `reservation`을 판단 코드에서 직접 거르지 않는다.

```sql
SELECT r.room_id, r.member_id, r.role
FROM reservation r
JOIN member m ON m.id = r.member_id
WHERE r.status IN ('RESERVED', 'ATTENDED')
  AND m.status <> 'WITHDRAWN'
```

- `CANCELED`는 취소한 예약, `NO_SHOW`는 오지 않은 예약이라 방 역할이 없다
- 한 방에서 한 회원은 참가 중인 예약이 하나, 역할도 하나다 (예약 설계 `uk_reservation_room_member`)
- `GetParticipants`가 돌려주는 목록과 같은 조건이다. 두 서버가 "면접관"을 다르게 판단하지 않는다

## 권한 표

표기: 「같은 방 면접관」 = 그 방에 참가 중인 예약이 `INTERVIEWER`인 회원. 「본인」 = 자원의 주인. 허용 칸에 없는 회원은 거부한다. realtime 표에는 [방 설계](room.md)와 [면접 진행 설계](interview.md)의 클라이언트 메시지 타입을 그대로 적는다.

**계정·자소서**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `profile:update` | 본인 | | core |
| `warning:read` | 본인 | 노쇼 경고 횟수 | core |
| `resume:write` | 본인 | | core |
| `resume:read` | 본인 | | core |
| `resume:read` | 같은 방 면접관 | 대상이 그 방 면접자이고, `starts_at - 1시간 <= now`이고 면접이 끝나기 전 | core |

`resume:read`는 텍스트 조회와 첨부파일 다운로드가 함께 쓴다.

**면접방·예약**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `room:list`, `room:read` | 누구나 | 로그인 없이 | core |
| `room:create`, `room:cancel` | `ADMIN` | | core (`/api/v1/admin/**`) |
| `room-request:create` | `MEMBER` | 횟수는 예약 설계 | core |
| `room-request:list` | `ADMIN` | | core (`/api/v1/admin/**`) |
| `reservation:create` | `MEMBER` | `ACTIVE`이고 온보딩을 마침 | core |
| `reservation:read` | 본인 | | core |
| `reservation:cancel` | 본인 | `now < starts_at - 1시간` | core |

**질문지 (2부 커스텀 질문)**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `question:write` | 같은 방 면접관 | `starts_at - 1시간 <= now < starts_at - 15분` | core |
| `question:read` | 작성한 면접관 | | core |
| `question:read` | 질문을 받은 면접자 | 면접이 끝난 뒤 | core |

**면접 진행 (방 안)**

| 메시지 / 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `room.join` | 그 방 참가자 | core가 허용한 입장 시간 안 | core (시간) + realtime (참가자 목록) |
| `room.setReady` | 그 방 참가자 본인 | 마이크 오디오가 준비되면 클라이언트가 자동 전송한다. 본인 상태만 설정한다 | realtime |
| `recording:choose` | 그 방 참가자 본인 | 본인 녹음 동의를 선택한다 | 미정 (녹음 설계에서 결정) |
| `interview.sit` | 그 방 면접자 | 착석 단계에서 본인 착석을 알린다 | realtime |
| `interview.askQuestion` | 그 방 면접관 | 질문 대상은 그 방 면접자다. 질문은 방 참가자 모두에게 3초간 보인다 | realtime |
| `room.leave` | 그 방 참가자 | 즉시 퇴장한다. 재입장은 `room.join` 조건을 따른다 | realtime |

면접관의 새 진행 제어 방식은 미정이다. 이전 부별 진행 메시지인 `interview.advanceStage`는 새 흐름에서 사용하지 않는다. 동작과 메시지 타입이 정해질 때까지 권한을 부여하지 않는다.

**결과·피드백**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `evaluation:submit` | 같은 방 면접관 | 대상이 그 방 면접자이고, 면접이 끝나고 5분 안 | core |
| `like:give` | 같은 방 면접자 | 대상이 그 방 면접관 | core |
| `like:read` | 누구나 | 면접관이 받은 좋아요 | core |
| `feedback:read` | 받은 면접자 본인 | 면접관 닉네임·ID는 응답에 넣지 않는다 | core |
| `interview-record:read` | 본인 | 내 답변 녹음 포함 | core |

**로비**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `chat:send` | `MEMBER` | 로비 채팅 | 미정 (채팅 설계에서 결정) |
| `chat:report` | `MEMBER` | 신고 저장·전달 경로 미정 | 미정 (core 저장 경로 설계 필요) |
| `notice:write` | `ADMIN` | v1은 DB에서 직접 | |
| `notification:read` | 본인 | | core |

## 흐름

### core

1. 컨트롤러나 서비스가 `check(회원 ID, 권한, 자원 ID)`를 부른다. 엔드포인트 안에 역할·예약 조건을 직접 쓰지 않는다
2. `check`는 권한마다 정해진 규칙을 돌린다. 방 역할은 "참가 중인 예약" 조회로, 시각은 주입받은 시계로 계산한다
3. 권한이 없으면 core는 HTTP 403으로, realtime은 `PERMISSION_DENIED`로 거부한다. 응답 문구는 권한이 없거나 자원이 존재하지 않을 수 있다고 안내해 자원 존재 여부를 드러내지 않는다. 권한 검사를 자원 존재 여부 확인보다 먼저 한다. 권한이 있는 사용자가 없는 자원을 요청한 경우에만 404를 반환한다 ([Google AIP-211](https://google.aip.dev/211))

예: 회원 7이 회원 2의 자소서 첨부파일을 받으려 한다.

```
GET /api/v1/members/2/resume/files/1
→ check(7, resume:read, 2)
  - 7 == 2? 아니다
  - 참가 중인 예약에서 7이 INTERVIEWER, 2가 INTERVIEWEE인 같은 방이 있나? 방 31
  - now >= 방 31의 starts_at - 1시간? 12-10 19:30 >= 19:00 → 허용
```

### realtime

- 방이 없을 때 첫 `room.join`에서 `GetParticipants`를 호출해 방을 만들고, 받은 목록(참가자 ID, 방 역할)을 방 메모리에 둔다. 이미 방이 있으면 core에 다시 묻지 않는다
- 메시지를 처리하기 전에 메시지 종류에 맞는 권한을 이 목록으로 판단한다. 표에 없는 메시지 종류는 거부한다
- 목록은 방이 삭제될 때까지 보관한다. 면접 중 탈퇴한 회원은 방이 삭제될 때까지 realtime에서는 참가자 목록에 남지만, core에서는 즉시 권한이 없다

## 테스트

표의 줄마다 허용 1개와 거부 경계를 둔다. 같은 권한을 쓰는 엔드포인트가 여럿이면 엔드포인트마다 같은 시나리오를 돌린다.

`resume:read`의 예:

| 시나리오 | 기대 |
| --- | --- |
| 본인 | 허용 |
| 같은 방 면접관, 시작 61분 전 | 거부 |
| 같은 방 면접관, 시작 60분 전 (경계) | 허용 |
| 같은 방 면접관, 시작 59분 전 | 허용 |
| 같은 방 면접관, 면접이 끝난 뒤 | 거부 |
| 예약을 취소한 면접관 (`CANCELED`), 시작 30분 전 | 거부 |
| 면접관 예약을 취소하고 같은 방에 면접자로 다시 예약한 회원 | 거부 |
| 다른 방 면접관 | 거부 |
| 노쇼 처리된 면접관 (`NO_SHOW`) | 거부 |

`memo:read`의 예 (면접관 A가 면접자 C에 대해 쓴 메모):

| 시나리오 | 기대 |
| --- | --- |
| 면접관 A, 면접 중 | 허용 |
| 면접관 A, 평가표 쓸 때 | 허용 |
| 같은 방 면접관 B | 거부 |
| 대상 면접자 C, 면접이 끝난 뒤 | 거부 |
| 같은 방 다른 면접자 D | 거부 |

### 라우트 검사

권한을 정하지 않은 API가 생기면 테스트가 실패하게 한다. `SecurityConfig`의 `anyRequest`는 `authenticated`로 둔다 ([ADR-0033](../adr/0033-authz-test-every-route-has-permission.md)).

- 테스트 안에 라우트마다 권한을 적은 목록을 둔다. 키는 `메서드 경로`, 값은 권한 이름이다. 로그인 없이 여는 경로는 `PUBLIC`으로 적는다

  ```kotlin
  val permissionOf = mapOf(
      "POST /api/v1/auth/login" to PUBLIC,
      "GET /.well-known/jwks.json" to PUBLIC,
      "PATCH /api/v1/members/me" to "profile:update",
      // ...
  )
  ```

- 테스트는 앱을 띄우고 `RequestMappingHandlerMapping.handlerMethods`로 등록된 라우트를 모두 꺼내 목록과 비교한다
  - 앱에는 있는데 목록에 없으면 실패한다. 메시지에 그 라우트를 적는다. 예: `권한이 정해지지 않은 라우트: GET /api/v1/rooms/{roomId}/resume`
  - 목록에는 있는데 앱에 없으면 실패한다. 지운 API의 줄이 남지 않게 한다
  - 목록의 권한 이름이 이 문서의 권한 표에 없으면 실패한다
- 이 테스트는 라우트마다 권한이 정해졌는지까지만 본다. 정해진 대로 거부하는지는 위의 권한별 시나리오가 본다
- 목록의 `PUBLIC` 경로와 `SecurityConfig`의 `permitAll` 경로가 같은지도 비교한다

## 정할 것

권한 표의 칸이 바뀌는 것만 모았다.

1. **면접 진행 제어.** 새 면접 흐름에서 면접관이 사용할 동작과 메시지 타입을 정한다

## 관련 결정

- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- [ADR-0009: realtime → core gRPC는 공유 랜덤 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [ADR-0032: 권한은 표 하나를 따르는 판단 함수 하나로 확인한다](../adr/0032-authz-check-permission-in-one-place.md)
- [ADR-0033: 권한을 정하지 않은 라우트는 테스트로 막는다](../adr/0033-authz-test-every-route-has-permission.md)
