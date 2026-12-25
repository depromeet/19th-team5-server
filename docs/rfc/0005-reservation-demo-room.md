# 시연용 자유방 도입

상태: 승인 | 작성: happyhun | 2026-12-25 | 대상: [policy.md](../policy.md), [design/reservation.md](../design/reservation.md), [design/room.md](../design/room.md), [design/interview.md](../design/interview.md), [design/admin.md](../design/admin.md), [design/core-grpc.md](../design/core-grpc.md), [design/evaluation.md](../design/evaluation.md), [design/question.md](../design/question.md), [design/interview-record.md](../design/interview-record.md), [design/participation-count.md](../design/participation-count.md), [design/like.md](../design/like.md), [design/notification.md](../design/notification.md), [design/infra.md](../design/infra.md), [design/authz.md](../design/authz.md), [realtime-api.md](../realtime-api.md), [api/](../api/README.md), [DEPLOY.md](../../DEPLOY.md)

## 문제

현재 모든 면접방은 하루 9개 고정 편성 시각(`09·10·11·14·15·16·19·20·21시`)과 고정 타임라인(1시간 전 마감 → 정각 대기실 → +10분 노쇼 판정 → +20분 면접 시작 → +50분 종료)을 따른다(`RSV-04`, `RSV-05`). 이 구조 때문에 팀 내부 QA·연습과 정식 런칭 시연에서 다음 문제가 생긴다.

1. **즉시 방을 열고 시작할 수 없다.** 예약 마감과 대기실 오픈 시각을 기다려야 하고, 최소 3명(1:2, 2:1, 2:2)이 모이지 않으면 자동 취소된다(`INT-04`).
2. **임시 시연방(`-demo_interview_ids`)은 운영·QA에 쓰기 어렵다.** `realtime`의 기동 플래그로 방 ID를 지정하는 방식([면접 진행 설계](../design/interview.md) 「시연방」)은 서버를 다시 띄워야 하고, 면접관이 임의로 시작할 수 있으며, 질문 저장(`CreateInterviewQuestion`)·출석(`RecordAttendance`)·종료 보고(`FinishInterview`)를 건너뛰어 평가와 결과 확인 흐름을 검증할 수 없다.
3. **시연이 운영 규칙에 영향을 준다.** 시연용 방에 정규방과 같은 면접권·노쇼 경고·참여 횟수 규칙을 적용하면, 시연 참가자가 면접권을 쓰거나 얻고 노쇼 경고를 받는다.

## 제안

면접방을 **정규방(`REGULAR`)**과 **시연용 자유방(`ON_DEMAND`)**으로 나눈다. 자유방은 관리자 페이지에서만 만들고 시작한다. 만들면 바로 오늘 면접방 목록에 나오고, 시연 참가자는 거기서 예약해 시각 제약 없이 대기실에 들어간다. `realtime`의 임시 `-demo_interview_ids` 플래그는 이 기능으로 대체한다.

정책과 달리 시간 제한이 없던 사전 질문 저장(`QST-01`)도 정규방과 자유방 모두 면접 시작 시각에 마감한다. 자유방의 마감을 새로 만들면서 같은 규칙을 두 방에 함께 적용하려는 것이다.

### 1. 범위와 시나리오

```mermaid
sequenceDiagram
    participant O as 운영자 (admin)
    participant C as core
    participant R as realtime
    participant U as 참가자 (브라우저)

    O->>C: ① 자유방 생성
    U->>C: ② 면접방 목록 조회 (자유방 99:99)
    U->>C: ③ 자유방 예약 (면접권 미차감)
    U->>R: ④ 대기실 입장 (room.join)
    loop 대기실에 참가자가 있는 동안 2초마다
        R->>C: GetInterview
        C-->>R: 예약자 목록, 시작 시각(시작 전이면 없음)
    end
    O->>C: ⑤ 면접 시작
    R->>C: GetInterview
    C-->>R: start_time 있음
    R-->>U: interview.state (SEATING → INTERVIEWING)
    R->>C: FinishInterview (30분 만료 또는 면접관 조기 종료)
    U->>C: ⑥ 평가표 제출 · 결과 확인
```

| 단계 | 정규방 (`REGULAR`) | 시연용 자유방 (`ON_DEMAND`) |
| --- | --- | --- |
| 생성·공개 | 매일 9개 자동 생성 + 운영자 슬롯 등록, 당일 00:00 공개 | 관리자 페이지에서만 생성, 시각 없음, 생성 즉시 예약 가능 |
| 회원용 목록 | 오전/오후/저녁 탭에 노출 | 오늘 목록의 모든 탭 맨 위에 노출 |
| 시각 표시 | 시작 시각(`HH:00`) | `99:99` (목록, 방 상세, 내 예약, 관리자 페이지) |
| 예약·취소 | 시작 1시간 전 마감 | 관리자가 시작하기 전까지. **마이크 체크를 마친 뒤에도 취소 가능** |
| 동시 예약 | 같은 방 중복 + 50분 겹침 금지 | 같은 방 중복 + 미종료 자유방 1인 1개. 정규방과는 서로 검사하지 않음 |
| 대기실 입장 | 시작 시각 정각부터 +10분까지 | 예약 후 면접 종료까지 언제나 |
| 면접 시작 | 시작 +20분 자동 전이 (최소 3명) | 관리자만 시작 (예약 인원 기준 면접자 1명·면접관 1명 이상) |
| 진행·종료 | 착석 최대 1분 포함 30분, 면접관 조기 종료 | 같음. 한 번 끝나면 다시 쓰지 않음 |
| 중도 이탈 | 5분 뒤 이탈 확정, 한쪽 0명이면 방 취소 | 이탈로 확정하지 않고 종료 전까지 재입장 가능. 방도 취소하지 않음 |
| 미출석 | +10분에 노쇼, 경고 1회 | 종료할 때 노쇼로 기록, **경고 없음** |
| 사전 질문 저장 | 면접 시작(시작 시각 +20분)에 마감 | 관리자가 시작할 때 마감 |
| 서류·실시간 질문·평가·결과 | 전체 동작 | 전체 동작 |
| 면접권·참여 횟수·키워드·좋아요 집계 | 반영 | 반영하지 않음 |
| 알림 | 전체 유형 | 결과 도착, 운영자 방 취소만 |

답변 녹음은 서버에 저장하는 기능이 아직 없어([음성 설계](../design/voice.md), [면접 기록 설계](../design/interview-record.md)) 이 RFC의 검증 범위에 넣지 않는다.

### 2. 정책

승인되면 [policy.md](../policy.md)에 반영한다.

#### 2-1. 고쳐야 하는 기존 규칙

| ID | 바꿀 내용 | 왜 |
| --- | --- | --- |
| `MEM-08` | 참여 횟수에서 자유방 제외 | 시연·QA로 프로필 이력이 부풀지 않게 한다 |
| `MEM-11` | 자유방의 미출석과 이탈에는 경고 없음 | 시연 도중 이용 제한이 걸리면 안 된다 |
| `DOC-05` | 자유방은 예약 직후부터 평가 마감까지 열람 | 예약 시각이 없고 예약 즉시 대기실에 들어간다. |
| `RSV-03` | 최소 3명은 정규방 기준임을 명시. 자유방은 면접자와 면접관 각 1명 이상 | 자유방은 1:1로도 진행한다 |
| `RSV-04`, `RSV-05` | 정규방 기준임을 명시 | 자유방은 고정 편성과 타임라인을 따르지 않는다 |
| `RSV-06` | 자유방은 시각 `99:99`로 오늘 목록의 모든 탭 맨 위에 노출 | 시연 참가자가 바로 찾을 수 있게 한다 |
| `RSV-07` | 자유방은 관리자가 시작하기 전까지 예약·취소 가능 | 고정 마감 시각이 없다 |
| `RSV-08` | 자유방 면접자는 서류와 면접권 없이 예약 가능 | 시연 참가자의 준비를 줄인다. 등록한 서류는 그대로 열람된다 |
| `RSV-09` | 자유방은 같은 방 중복과 미종료 자유방 1인 1개만 제한 | 50분 구간이 없다 |
| `RSV-11` | 자유방은 면접 시작 전까지 취소 가능. 출석한 예약도 함께 취소 | 예약 시각 대신 시작 시점이 경계다 |
| `TKT-02`, `TKT-03` | 자유방은 차감·환불·보상 없음 | 시연용 방으로 면접권을 얻지 못하게 한다 |
| `INT-01` | 자유방은 예약 후 면접 종료까지 입장과 마이크 체크 가능 | 노쇼 판정 시각이 없다 |
| `INT-04` | 자유방은 인원 미달 자동 취소 없음 | 1:1로도 진행한다 |
| `INT-07` | 자유방은 관리자가 시작한 시각부터 30분 | `RSV-05`의 면접 시작 시각이 없다 |
| `INT-11` | 자유방은 이탈 확정, 경고, 방 취소 없음. 종료 전까지 재입장 가능 | 시연이 연결 문제로 끝나지 않게 한다 |
| `QST-01` | 정규방은 그대로 면접 시작 시각에 마감. 자유방은 예약 후 관리자가 시작하기 전까지 작성 | 예약 즉시 준비를 시작한다. 정규방은 정책이 아니라 코드를 정책에 맞춘다(3-5) |
| `EVL-04` | 면접 완료 횟수에서 자유방 제외 | `MEM-08`과 같은 기준이다 |
| `NTF-02` | 자유방은 결과 도착과 운영자 방 취소만 발송하고, 취소 알림에 면접권 환불을 안내하지 않음 | 나머지는 고정 시각이나 자동 취소에 딸린 알림이다 |
| `OPS-02` | 자유방은 장애 보상 대상이 아님 | 전원 미출석이면 면접권 지급 대상으로 잡힌다 |
| `OPS-07` | 자유방 시작을 작업 기록에 남기되 사유는 받지 않음 | 시작 이력은 남기고 시연은 빠르게 시작한다 |

#### 2-2. 새 규칙

| ID | 규칙 | 내용 |
| --- | --- | --- |
| `RSV-12` | 시연용 자유방 | 운영자가 연습·QA·시연을 위해 관리자 페이지에서만 만들고 시작하는 면접방. 생성 즉시 오늘 목록 맨 위에 공개하고 시각은 `99:99`로 표시. 관리자가 시작하기 전까지 예약·취소할 수 있고, 미종료 자유방은 회원당 1개만 예약 가능(정규방 예약과 별개). 예약된 면접자와 면접관이 각 1명 이상이면 관리자가 시작할 수 있고, 시작부터 30분 뒤 또는 면접관이 조기 종료할 때 끝나며 다시 쓰지 않음. 종료할 때까지 마이크 체크를 마치지 않은 참가자는 경고 없이 노쇼로 기록하고 평가와 결과 공개 조건에서 제외. 면접권, 경고, 참여 횟수, 받은 키워드와 좋아요 집계에 반영하지 않음. 시작하지 않은 방은 자동으로 취소하지 않음 |

### 3. 데이터 설계

`interview_room.room_type`은 면접 유형(`RSV-01`)이므로 그대로 두고, 운영 방식 `schedule_type`과 자유방의 실제 시작 시각 `started_at`을 추가한다. 값 이름은 `ON_DEMAND`로 한다. `FREE`는 면접권이 필요 없는 "무료" 방으로도 읽힌다.

```sql
ALTER TABLE interview_room
    ADD COLUMN schedule_type VARCHAR(20) NOT NULL DEFAULT 'REGULAR',
    ADD COLUMN started_at    TIMESTAMPTZ,
    ALTER COLUMN starts_at   DROP NOT NULL;

ALTER TABLE interview_room
    DROP CONSTRAINT ck_interview_room_opens,
    ADD CONSTRAINT ck_interview_room_schedule_type
        CHECK (schedule_type IN ('REGULAR', 'ON_DEMAND')),
    ADD CONSTRAINT ck_interview_room_schedule_times CHECK (
        (schedule_type = 'REGULAR' AND starts_at IS NOT NULL AND opens_at < starts_at AND started_at IS NULL)
        OR
        (schedule_type = 'ON_DEMAND' AND starts_at IS NULL AND (started_at IS NULL OR opens_at <= started_at))
    );

CREATE INDEX idx_interview_room_on_demand ON interview_room (id) WHERE starts_at IS NULL;
```

#### 3-1. `starts_at`이 `NULL`일 때

정규방 전용 작업(예약 마감 인원 검사, 대기실 노쇼 확정, 시각 기반 알림, 50분 겹침 검사)은 `starts_at` 비교에서 자유방이 저절로 빠진다. 아래는 저절로 빠지면 안 되거나 오류가 나는 곳이라 함께 고친다.

| 위치 | 그대로 두면 | 자유방 처리 |
| --- | --- | --- |
| 감사 로그 조회 | `room_starts_at`을 읽다가 오류 | `null` 허용 |
| 권한 판단에 넘기는 방 정보(`RoomAuthorizationFacts`) | 평가, 사전 질문, 서류, 좋아요 API가 종료와 마감을 미리 계산하다가 오류 | 3-2절로 계산하고 시작 전에는 종료와 마감이 없음을 허용 |
| 출석 기록의 종료 검사(`recordAttendance`) | `starts_at + 50분`을 계산하다가 오류 | 예정 종료(3-2)로 검사하고 시작 전에는 검사하지 않음 |
| 결과 도착 알림 후보 | 알림이 가지 않음 | `started_at`으로 최근 3일을 찾음 |
| 내 질문 보관함, 면접 기록의 기간 조건 | 빠지거나 오류 | 기준 시각 사용 |
| 내 예약 정렬, 운영자용 예약 이력의 커서, 관리자 방 목록의 날짜 | 빠지거나 순서가 정해지지 않음 | 기준 시각 사용 |

**기준 시각**은 `coalesce(starts_at, opens_at)`이다. 자유방의 `opens_at`은 생성 시각이고 바뀌지 않으므로, 페이지를 넘기는 사이 면접이 시작돼도 순서가 바뀌지 않는다.

#### 3-2. 종료와 마감 계산

자유방의 예정 종료 시각은 `started_at + 30분`이다. 정규방의 `starts_at + 50분` 자리에 이 값을 넣고 나머지 규칙은 그대로 쓴다.

| 값 | 계산 |
| --- | --- |
| 실제 종료 | `finished_at`과 예정 종료 중 이른 시각 |
| 평가 마감 | 예정 종료가 속한 날(KST)의 23:59:59. 기존 초 미만 보정도 같음 |
| 결과 공개 (미제출자가 있을 때) | 예정 종료가 속한 날의 다음 날 00:00 |
| 면접 시간(분) | `started_at`부터 실제 종료까지 |
| 서류 열람 | 예약 직후부터 평가 마감까지. 시작 전에는 마감이 없으므로 포트폴리오 링크 수명은 설정값(`downloadUrlTtl`)만 따른다 |

#### 3-3. 예약, 취소, 집계

- **1인 1개:** 예약 트랜잭션에서 회원 행을 잠근 뒤, 취소되지 않은 예약이 있는 자유방 중 `canceled_at IS NULL AND finished_at IS NULL AND (started_at IS NULL OR started_at + interval '30 minutes' > :now)`인 방이 있으면 `409 ALREADY_RESERVED`다.
- **본인 취소:** 방 행을 잠그고 `started_at IS NULL`이면 `RESERVED`와 `ATTENDED`를 모두 취소한다. 시작도 같은 행을 잠그므로 시작과 취소가 엇갈리지 않는다.
- **운영자 방 취소:** 같은 조건에서 `RESERVED`와 `ATTENDED` 예약을 모두 `ROOM_CANCELED`로 바꾼다.
- **면접권:** 자유방 예약은 `RESERVE`를 만들지 않으므로 본인 취소와 방 취소의 `REFUND`, 평가 완료의 `REWARD`도 만들지 않는다. 차감만 빼고 환불을 남기면 예약과 취소를 반복해 면접권이 늘어난다.
- **집계:** 참여 횟수(`countEndedInterviews`), 받은 키워드(`countReceivedKeywords`), 받은 좋아요(`countReceived`)는 `REGULAR` 방만 센다. 면접 기록과 결과 화면에는 자유방도 나온다.

#### 3-4. 미출석 확정

자유방이 끝날 때 `RESERVED`로 남은 예약을 `NO_SHOW`로 바꾸고 `attendance_checked_at`을 적는다. 경고, 인원 검사, 방 취소는 하지 않는다. 불참자가 평가 대상이나 "면접관 전원 제출" 조건에 남지 않게 하려는 것이다.

- `FinishInterview`를 받으면 같은 트랜잭션에서 확정한다.
- 보고가 오지 않은 방은 노쇼 스케줄러가 `started_at + 31분`부터 확정한다. 아무도 입장하지 않은 방도 여기서 확정된다. 기존 조회는 `starts_at`으로 방을 찾으므로 자유방을 찾는 조회를 따로 둔다.
- 둘 중 먼저 처리한 쪽이 `attendance_checked_at`을 남기고 나중 것은 건너뛴다. [ADR-0055](../adr/0055-reservation-core-confirms-no-show-by-time.md)는 경고가 두 번 쌓이지 않게 확정 지점을 하나로 두었지만, 자유방은 경고가 없어 두 곳에서 확정해도 된다.

#### 3-5. 사전 질문 마감

사전 질문 저장(`PUT .../interviewees/{intervieweeId}/questions`)은 면접이 시작된 뒤 `409 QUESTION_CLOSED`(신설)로 거절한다. 정규방은 `starts_at + 20분`부터, 자유방은 `started_at`이 있으면 거절한다. 검사는 기존 403과 404 다음에 한다. 조회는 막지 않아 면접 중에도 적어 둔 질문을 볼 수 있다.

### 4. 방 상태 계산

정규방은 [ADR-0039](../adr/0039-reservation-derive-room-status-from-time.md) 그대로다. 자유방은 위에서부터 먼저 맞는 상태를 쓴다.

| 상태 | 조건 |
| --- | --- |
| `CANCELED` | `canceled_at IS NOT NULL` |
| `OPEN` | `started_at IS NULL` |
| `FINISHED` | `finished_at IS NOT NULL` 또는 `now >= started_at + 30분` |
| `IN_PROGRESS` | 그 밖 |

- 자유방은 `OPEN`이면서 내 예약이 있으면 대기실에 들어갈 수 있다. `IN_PROGRESS`에서도 예약자는 입장할 수 있다.
- 자유방은 회원용 상태에도 `finished_at`을 반영한다. 조기 종료하면 바로 다른 자유방을 예약할 수 있다.

### 5. REST API 변경

#### 5-1. 회원용 응답

- 방의 `startsAt`을 주는 응답(방 목록·상세, 예약, 알림, 면접 기록, 질문 보관함, 결과)에 `scheduleType`(`"REGULAR"` | `"ON_DEMAND"`)을 추가한다. 자유방의 `startsAt`은 `null`이고, 클라이언트가 `99:99`로 표시한다.
- 면접 기록과 결과에는 `startedAt`(정규방은 `null`)도 추가한다. 지난 면접의 날짜를 보여 주는 데 쓴다.
- `endsAt`: 자유방은 시작 전 `null`, 시작 후 예정 종료 시각(3-2)이다. 정규방처럼 일찍 끝나도 바뀌지 않는다.
- `ReservationResponse`: 자유방의 `waitingRoomOpensAt`은 `opensAt`, `cancelableUntil`은 `null`, `ticketReward`는 `0`이다. 취소할 수 있는지는 방 상태가 `OPEN`인지로 본다.
- 평가 현황(`GET /api/v1/interview-rooms/{roomId}/evaluations`)의 `deadline`: 자유방은 시작 전 `null`이다.
- 방 취소 알림의 `ticketRefunded`: 자유방은 `null`이다. 지금 계산은 면접자 예약이 취소됐으면 `true`라 쓰지 않은 면접권이 환불됐다고 알린다.
- `GET /api/v1/interview-rooms`(목록): 오늘 날짜를 조회하면 취소되거나 끝나지 않은 자유방을 만든 날과 관계없이 맨 앞에 준다. 다른 날짜에는 주지 않는다. 방 상세와 예약 API의 요청은 그대로다.
- 사전 질문 저장에 `409 QUESTION_CLOSED`가 생긴다. 정규방에도 적용된다.

#### 5-2. 운영자 API (`/api/v1/admin/interview-rooms`)

- **`POST /api/v1/admin/interview-rooms`**: `scheduleType`(선택, 기본값 `"REGULAR"`)을 추가한다. `"ON_DEMAND"`면 `startsAt`, `opensAt`, `roomRequestId`를 보낼 수 없고(400), 서버가 `opensAt`을 현재 시각으로 둔다.
- **`POST /api/v1/admin/interview-rooms/{roomId}/start` (신설)**: 권한은 `ADMIN`(`room:start`), 본문은 없고 성공하면 `204`다.
  1. 방 행을 잠근다. 없으면 404.
  2. 정규방이거나, 취소됐거나, 이미 시작한 방이면 409 `ADMIN_ACTION_CONFLICT`.
  3. 취소되지 않은 예약(탈퇴 회원 제외)에 면접자와 면접관이 각 1명 이상 없으면 409 `ADMIN_ACTION_CONFLICT`.
  4. `started_at`을 저장하고 감사 로그 `ROOM_START`를 같은 트랜잭션에 남긴다. `realtime`은 부르지 않는다(6절).
- **`GET /api/v1/admin/interview-rooms`**: `scheduleType`, `startedAt`을 추가한다. 자유방은 생성한 날짜의 목록에 나오고, 끝나거나 취소되지 않은 자유방은 오늘 목록에도 나온다.
- **장애 보상**: 자유방은 항상 `NOT_ELIGIBLE`이다.

### 6. 서버 간 계약 (`core` ↔ `realtime`)

#### 6-1. `Interview` 메시지

```protobuf
message Interview {
  // ... 기존 필드 ...

  enum ScheduleType {
    SCHEDULE_TYPE_UNSPECIFIED = 0;
    REGULAR = 1;
    ON_DEMAND = 2;
  }

  ScheduleType schedule_type = 9;
}
```

- `REGULAR`: 기존과 같다.
- `ON_DEMAND`: `start_time`은 시작 전에 생략하고 시작 뒤에는 `started_at`이다. `waiting_room_open_time`은 `opens_at`, `duration`은 30분이다. `realtime`은 `WAITING`인지를 `start_time`이 있는지로만 판단한다. core의 시계가 조금 빨라 시작 시각이 미래여도 시작한 것으로 본다.
- `realtime`은 `REGULAR`이면 `start_time`을 필수로 보고, `UNSPECIFIED`와 모르는 값은 거절한다.
- proto 주석의 `start_time` 설명에 생략하는 경우를 적고, "`waiting_room_open_time`은 `start_time`보다 늦을 수 없다"는 규칙은 `start_time`이 있을 때만 적용한다고 고친다.

#### 6-2. 배포와 되돌리기

- **배포:** core를 먼저 올린다. 새 `realtime`이 이전 core에 붙으면 `schedule_type`이 비어 정규방 입장도 막힌다. FE가 `startsAt`의 `null`을 처리한 뒤에 자유방을 만든다.
- **`realtime` 되돌리기:** core보다 먼저 되돌린다. 이전 `realtime`은 정규방만 처리한다.
- **core 되돌리기:** 이전 core는 `starts_at`이 `NULL`인 방을 읽지 못한다. 먼저 끝나지 않은 자유방을 취소하고, 남은 자유방 행에 `starts_at`을 채운 뒤 제약을 되돌리는 SQL이 필요하다. 이때 `capacity_checked_at`과 `attendance_checked_at`도 채워야 이전 스케줄러가 자유방 참가자에게 노쇼 경고를 주지 않는다. SQL은 구현할 때 시험해 `DEPLOY.md`에 적는다.

#### 6-3. 대기실 폴링

자유방이 `WAITING`이고 방에 참가자가 있는 동안, `realtime`은 `GetInterview`를 다시 부른다. 앞 응답을 처리하고 2초 뒤에 다음 요청을 보내므로 한 방의 요청은 겹치지 않는다. `WAITING`을 벗어나거나 방이 비면 멈춘다.

| 응답 | 처리 |
| --- | --- |
| `start_time` 없음 | 예약자 목록을 새 목록으로 바꾼다 |
| `start_time` 있음 | 목록을 바꾼 뒤 `SEATING`으로 넘어간다 |
| `FAILED_PRECONDITION` (방 취소) | 모든 연결을 `4012 ROOM_NOT_OPEN`으로 닫고 방을 지운다. core가 취소한 것이므로 `CancelInterview`는 보내지 않는다 |
| 그 밖의 오류 | 방을 유지하고 다음 주기에 다시 부른다 |

- 새 목록에서 빠졌거나 역할이 바뀐 참가자는 `4003 FORBIDDEN`으로 닫고 방에서 뺀다. 역할을 바꿔 다시 예약한 사람은 새로 입장해 마이크 체크를 다시 한다.
- 목록에 없는 계정이 `WAITING`에서 `room.join`을 보내면 입장을 보류하고 바로 조회한다. 진행 중인 조회가 있으면 그 응답을 처리한 직후에 조회한다. 그 응답에 `start_time`이 있으면 목록이 더 바뀌지 않으므로 그 응답으로 처리한다. `room.join` 뒤에 시작한 조회 결과에도 없으면 `4003`으로 닫고, 그 조회가 오류면 보류한 연결만 `1013`으로 닫는다.
- 첫 조회와 관리자 시작이 겹쳐 시작 전 값을 받았어도 다음 주기에 시작을 안다. 시작했을 때 방이 비어 있었으면 첫 입장의 `GetInterview`에 `start_time`이 있으므로 바로 `SEATING`으로 시작한다.

#### 6-4. `realtime`의 자유방 규칙

1. **노쇼 판정 없음:** 판정 타이머뿐 아니라 입장과 마이크 체크의 노쇼 시각 검사도 하지 않는다. `waiting_room_open_time`이 생성 시각이라, 검사가 남으면 생성 10분 뒤부터 입장과 출석이 막힌다.
2. **시작:** `WAITING`에는 `stageEndTime`이 없다. 면접관의 `interview.advanceStage`(`expectedStage: "WAITING"`)는 정규방처럼 거절한다.
3. **착석:** `SEATING`에 들어갈 때 방에 있는 면접자(재접속 유예 중 포함) 전원이 앉으면 `INTERVIEWING`으로 넘어간다. 그 수가 0이면 1명을 기준으로 한다. 60초가 지나면 자동으로 넘어간다.
4. **종료:** `start_time + duration`에 끝난다. 폴링으로 시작을 늦게 알아도 종료 시각은 core의 계산과 같다.
5. **이탈:** 5분 유예가 끝나면 참가자 목록에서 빼지만 이탈로 확정하지 않는다. `ReportDropout`을 부르지 않고, 다시 들어오면 받으며, 한쪽 역할이 0명이어도 취소하지 않는다.
6. **core 보고:** `CreateInterviewQuestion`과 `FinishInterview`는 정규방과 같게 부른다. `RecordAttendance`는 이미 출석한 참가자라도 `room.completeMicCheck`를 받을 때마다 부르고, 호출 중에 온 중복만 무시한다. 취소하고 다시 예약한 사람의 새 예약에도 출석을 남기려는 것이다. 이 RPC는 여러 번 불러도 결과가 같다.
7. **방 유지:** `WAITING`에서 모두 나가면 방을 지운다. 끝나는 시각이 없어 남겨 두면 계속 쌓인다. 다시 들어오면 마이크 체크를 다시 하고, core의 출석 기록은 처음 시각을 유지한다. `SEATING`부터는 비어도 종료할 때까지 유지한다.

### 7. 관리자 페이지 (`services/admin`)

- **만들기:** 정규방과 자유방 중에 고른다. 자유방이면 시각 입력을 숨기고 제목과 정원만 받는다.
- **목록·상세:** 자유방에 `자유방` 배지와 `99:99`를 표시한다. 회원 예약 이력과 감사 로그의 방 시각도 같다.
- **시작:** 자유방이 `OPEN`이고 예약된 면접자와 면접관이 각 1명 이상이면 "면접 시작" 버튼을 보여 준다.

### 8. 임시 시연방 제거

`-demo_interview_ids`, `REALTIME_DEMO_INTERVIEW_IDS`와 관련 코드를 지운다. FE의 `VITE_DEMO_ROOM_IDS`와 "면접 시작하기" 버튼도 이 기능에 기대므로, FE가 자유방으로 옮긴 뒤에 지운다.

지금 시연방은 모두 나갔다 들어오면 같은 방으로 다시 시연할 수 있지만 자유방은 한 번만 쓴다. 이 차이로 다음이 바뀐다.

- **전체 스택 E2E:** 고정 방(`E2E_DEMO_INTERVIEW_ID`) 대신 테스트가 시험 운영자 계정(`admin1@moing.test`)으로 자유방을 만들고 시작한다. 실패하면 만든 방이나 예약을 정리해 1인 1개 제한이 다음 실행을 막지 않게 한다. 실행할 때마다 끝난 방과 감사 로그가 남는다.
- **공용 개발 서버:** 상시 시연방이 없어진다. FE 개발자는 시험 운영자 계정으로 방을 만든다.

## 단점

- **시작과 예약 변경이 최대 2초 남짓 늦게 반영된다.** 그 사이 취소한 사람이 대기실에 남아 있을 수 있다. 연결을 유지한 채 2초 안에 같은 역할로 취소하고 다시 예약하면 알아채지 못한다. 그 뒤 다시 입장해 마이크 체크를 하지 않으면 새 예약은 노쇼로 끝나고, 면접관이면 평가표를 낼 수 없다.
- **대기실을 열어 두는 동안 `GetInterview`가 계속 호출된다.** 참가자가 있는 자유방 하나에 2초마다 한 번이다. 운영자만 방을 만들므로 동시에 열리는 방은 적다고 본다.
- **시연과 무관한 회원도 예약할 수 있다.** 목록에 공개하므로 자리를 먼저 채우거나, 면접관으로 예약해 같은 방 면접자의 서류를 볼 수 있다. 팀 QA와 런칭 당일 시연에만 짧게 여는 방이라 감수한다. 문제가 생기면 운영자가 방을 취소하고 다시 만든다.
- **정규방 회원의 동작도 하나 바뀐다.** 면접 시작 뒤 사전 질문이 저장되지 않는다. FE의 자동 저장이 `QUESTION_CLOSED`를 처리해야 한다.
- **`starts_at`이 nullable이 된다.** 방 시각을 쓰는 코드를 모두 점검해야 한다. 확인한 곳은 3-1절에 적었다.
- **같은 방으로 시연을 반복할 수 없다.** 시연마다 방을 만들고 다시 예약해야 한다.
- **시작하지 않은 자유방은 운영자가 취소할 때까지 남는다.** 예약자는 직접 취소해 1인 1개 제한을 풀 수 있다.

## 다른 방법들

### 1) 관리자 시작을 `realtime`에 알리는 방식

| 방법 | 장점 | 고르지 않은 이유 |
| --- | --- | --- |
| **대기실에서 `GetInterview` 폴링 (채택)** | 시작·취소·예약 변경을 한 경로로 받는다. 실패해도 다음 주기에 복구된다. 새 포트, 주소, 인증이 없다 | — |
| `realtime`에 내부 HTTP 엔드포인트 추가 | 바로 전달된다 | DB 커밋 뒤 전송이 실패하면 재시도가 필요하고, 첫 조회와 겹치면 신호를 잃을 수 있다. 취소와 예약 변경은 따로 전달해야 한다 |
| gRPC server-streaming | 바로 전달되고 연결 방향이 그대로다 | core에 스트림 관리와 재연결 처리를 새로 만들어야 한다 |
| `realtime`에 gRPC 서버 신설 | 바로 전달되고 `proto/`로 계약을 관리한다 | HTTP 방식과 같은 문제가 있고 양쪽에 gRPC 구성이 더 필요하다 |

2초 지연은 뒤이어 최대 60초의 착석 단계가 있어 받아들일 만하다.

### 2) DB에서 자유방 시각 표현

| 방법 | 장점 | 고르지 않은 이유 |
| --- | --- | --- |
| **`starts_at` nullable + `schedule_type` + `started_at` (채택)** | 의미가 분명하고 정규방 스케줄러에서 저절로 빠진다 | — |
| `starts_at`에 센티널 시각(`9999-12-31`) 저장 | non-null을 유지한다 | 정렬, 날짜 범위, 마감 계산이 오류 없이 틀린 값을 낼 수 있다 |
| 자유방 전용 테이블 | 정규방이 바뀌지 않는다 | 예약, 질문, 평가, 감사 로그가 `interview_room.id`를 참조해 모두 복제해야 한다 |
| `room_type`에 `ON_DEMAND` 추가 | 컬럼을 추가하지 않는다 | 면접 유형과 운영 방식이 한 컬럼에 섞인다 |

### 3) 예약할 수 있는 사람

| 방법 | 장점 | 고르지 않은 이유 |
| --- | --- | --- |
| **오늘 목록에 공개 (채택)** | 시연 참가자가 방을 바로 찾아 평소처럼 예약한다. 접근 제어를 새로 만들지 않는다 | — |
| 목록에서 숨기고 링크나 초대 코드로 예약 | 무관한 회원의 예약을 막는다 | 참가자마다 링크를 전달해야 해 시연이 번거로워진다 |
| 운영자가 참가자를 지정 | 가장 확실하다 | 회원 검색과 대리 예약 기능을 새로 만들어야 하고, 현장에서 참가자가 바뀔 때마다 다시 지정해야 한다 |

### 4) 미출석 처리

| 방법 | 장점 | 고르지 않은 이유 |
| --- | --- | --- |
| **종료 때 경고 없이 `NO_SHOW` (채택)** | 기존 평가 대상과 결과 공개 규칙을 그대로 쓴다 | — |
| `RESERVED`로 둠 | 확정 작업이 없다 | 불참 면접관이 있으면 결과가 다음 날 00:00에야 열리고, 불참 면접자가 평가 대상에 남는다 |

## 영향

- **core (Kotlin)**
  - 마이그레이션, 방 상태, 종료·마감 계산(3-2), `starts_at`을 쓰는 조회(3-1)
  - 예약, 본인 취소, 방 취소, 평가 보상, 미출석 확정, 집계 3종, 장애 보상 제외
  - 목록의 자유방 노출, 사전 질문 마감(정규방 포함), 회원·운영자 API, 감사 로그 `ROOM_START`, 권한 `room:start`, `GetInterview` 응답
- **realtime (Go)**
  - `proto/` 재생성과 응답 검증, 대기실 폴링, 자유방 규칙(6-4)
  - `-demo_interview_ids` 제거
- **admin (Go)**: 자유방 만들기와 시작, `startsAt`이 `null`인 방 표시
- **테스트:** 시연방을 쓰는 E2E(`test/e2e/protocol`, `test/e2e/browser/stack`)를 자유방으로 전환
- **인프라:** `compose.yaml`, `DEPLOY.md`에서 시연방 설정 제거. 새 포트와 환경 변수는 없다
- **클라이언트 (웹)**
  - 모든 탭 맨 위에 자유방 표시, `99:99` 표시, `startsAt`·`endsAt`·`cancelableUntil`·`deadline`의 `null` 처리
  - 사전 질문 자동 저장의 `QUESTION_CLOSED` 처리
  - 자유방의 대기실 입장 버튼, `VITE_DEMO_ROOM_IDS`와 "면접 시작하기" 버튼 제거

### 승인 뒤 고칠 문서

- `policy.md`(2절)와 하단 변경 이력
- 머리말에 적은 design 문서. `authz.md`는 `resume:read`, `reservation:create`, `room.join`의 시각 조건과 새 `room:start`를, `question.md`는 "시간 제한이 없다"를 고친다
- `docs/api/`, `realtime-api.md`, `DEPLOY.md`, `services/realtime/README.md`. 해당 구현과 함께 고친다
- 새 ADR. 아래 결정을 자유방에 한해 바꾼다

| 기존 결정 | 자유방에서 바뀌는 것 |
| --- | --- |
| [ADR-0030](../adr/0030-room-get-interview-over-grpc.md): 방을 만들 때 `GetInterview`를 한 번 부른다 | 대기실에서 반복해 부른다 |
| [ADR-0039](../adr/0039-reservation-derive-room-status-from-time.md): 방 상태를 `starts_at`으로 계산한다 | `started_at`과 `finished_at`으로 계산한다 |
| [ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md): 출석자가 있으면 종료 전까지 방을 유지하고, 5분이 지나면 이탈로 확정한다 | `WAITING`에서 비면 지우고, 이탈을 확정하지 않는다 |
| [ADR-0055](../adr/0055-reservation-core-confirms-no-show-by-time.md): 노쇼는 스케줄러 한 곳에서 확정한다 | `FinishInterview`에서도 확정한다 |

`interview.md` 「시연방」의 "시연방인지는 core 계약으로 알리지 않는다"도 `schedule_type`으로 바뀐다.

## 미해결 질문

없다.
