# 평가 설계

담당: 노을 | 최종 갱신: 2026-12-25

## 개요

core의 `reservation` 모듈이 면접관의 평가표 제출과 면접관 보상(면접권 1장)을 맡는다. 평가표는 면접관이 면접자 한 명에게 내는 키워드와 한 줄 평이다. 면접자가 받는 결과 봉투 조회도 이 문서가 다룬다. 좋아요, 신고는 범위가 아니다.

입력으로 삼은 정책 ([정책 문서](../policy.md)): EVL-03, EVL-04, EVL-06, EVL-07, TKT-04, TKT-06. 정책이 정하지 않아 개발에서 정한 값은 정책 문서에 「개발 임시값」으로 표시하고, 이 문서에는 컬럼, 계산 방법, 검사 위치만 적는다.

#43의 세 번째 PR(평가 제출)과 네 번째 PR(결과 봉투)이다. 예약 PR(#90)의 `reservation.rewarded_at`과 권한 규칙 `EVALUATION_SUBMIT`을 그대로 쓰고, 결과 봉투는 마이그레이션 없이 평가 테이블을 읽는다.

## 목표와 비목표

**목표**

- 면접자마다 평가표 한 장. 제출한 뒤에는 고칠 수 없다
- 면접관이 맡은 평가표를 모두 낸 순간 면접권 1장을 한 번만 준다. 동시에 두 장을 내도 지급이 빠지거나 두 번 들어가지 않는다
- 키워드 목록은 서버 코드에 고정하고 조회 API는 두지 않는다 (프론트도 고정 목록을 가진다)

**비목표**

- 한 줄 평 신고·가리기(EVL-16), 좋아요(EVL-15), 준비 질문(EVL-02)

## 서버별 역할

- core (Kotlin): 평가표 저장, 제출 현황, 지급
- realtime (Go): 관여하지 않는다

## 데이터

### `evaluation`, `evaluation_keyword` (Flyway V7)

```sql
CREATE TABLE evaluation (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewer_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    interviewee_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    comment                    VARCHAR(1000),            -- 100글자, 글자당 코드 포인트 10개까지 (ADR-0025)
    created_at                 TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uk_evaluation_pair UNIQUE (interviewer_reservation_id, interviewee_reservation_id),
    CONSTRAINT ck_evaluation_distinct CHECK (interviewer_reservation_id <> interviewee_reservation_id)
);

CREATE TABLE evaluation_keyword (
    evaluation_id BIGINT      NOT NULL REFERENCES evaluation (id) ON DELETE CASCADE,
    code          VARCHAR(40) NOT NULL,
    PRIMARY KEY (evaluation_id, code)
);
```

- 평가표는 회원이 아니라 **예약** 쌍에 건다. API의 `intervieweeId`도 면접자 예약 ID라서 다른 회원의 회원 ID가 나가지 않는다 (명세)
- 좋은 점인지 개선점인지는 저장하지 않는다. 키워드 코드 하나가 한 그룹에만 속하므로 코드에서 정해진다
- 키워드 코드는 DB CHECK로 막지 않는다. 목록이 바뀔 때마다 마이그레이션을 거치지 않으려는 것이고, 값은 코드의 enum이 막는다
- 탈퇴해도 평가표는 남는다 (ACC-13). 탈퇴한 면접자는 평가 대상과 현황에서 빠진다

### 키워드 (`EVL-02`)

키워드와 라벨은 정책 문구 그대로다. 코드 이름은 개발에서 붙인 값이다(개발 임시값). 프론트와 맞춰야 한다.

| 그룹 | 코드 | 라벨 |
| --- | --- | --- |
| 좋았던 점 | `SPECIFIC_EXAMPLE` | 구체적인 사례 |
| | `LOGICAL_ANSWER` | 논리적인 답변 |
| | `CLEAR_DELIVERY` | 명확한 전달 |
| | `CONFIDENT_ATTITUDE` | 자신감 있는 태도 |
| | `JOB_UNDERSTANDING` | 직무 이해도 |
| 아쉬운 점 | `TOO_LONG` | 답변이 길어요 |
| | `LACKS_EVIDENCE` | 근거가 부족해요 |
| | `TOO_FAST` | 말이 빨라요 |
| | `LATE_CONCLUSION` | 결론이 늦어요 |
| | `NONE` | 없어요 |

- 그룹마다 1개 이상 필수, 개수 상한 없음, 중복 불가
- `NONE`(없어요)은 다른 아쉬운 점과 함께 고를 수 없다. 혼자만 고르면 된다

## 제출 시간

- 낼 수 있는 시간: `endsAt <= now <= deadline` (`endsAt = startsAt + 50분`(realtime이 조기 종료를 알리면 그 시각), 대기실 20분 + 면접 30분, `deadline` = 면접이 끝난 날 한국 시각 23:59:59, 정책 `EVL-01`). 마감 정각까지는 된다. 자정을 걸친 면접은 끝난 날에 마감한다. 권한 규칙 `EVALUATION_SUBMIT`이 이미 이 구간으로 판단한다 ([권한 설계](authz.md)). 자유방(`RSV-12`)의 `endsAt`은 `started_at + 30분`이고, 시작 전에는 닫혀 있다
- 구간 밖(면접 전, 마감 뒤)은 둘 다 409 `EVALUATION_CLOSED`다. 면접 전에 내려는 요청은 정상 화면에서는 나오지 않아 코드를 따로 두지 않았다 (개발 임시값)
- 조기 종료(INT-08)가 생기면 `endsAt` 계산만 바꾼다

## 흐름

### 제출 `POST /api/v1/interview-rooms/{roomId}/evaluations`

검증 순서. 여러 조건이 겹치면 먼저 나온 하나만 준다.

| 순서 | 상태 | 코드 | 언제 |
| --- | --- | --- | --- |
| 0 | 400 | `INVALID_REQUEST` | 필드 없음, 모르는 키워드 코드, 그룹이 다른 키워드, 그룹별 1개 미만, 중복, `NONE`과 다른 아쉬운 점을 함께 고름, 한 줄 평 100자 초과·제어 문자 |
| 1 | 404 | `NOT_FOUND` | 없는 방 |
| 2 | 403 | `FORBIDDEN` | 이 방의 면접관 예약자가 아님 (`evaluation:read`) |
| 3 | 404 | `NOT_FOUND` | 이 방의 면접자 예약이 아니거나 취소됨·노쇼·탈퇴함 |
| 4 | 409 | `EVALUATION_CLOSED` | 낼 수 있는 시간이 아님 |
| 5 | 409 | `ALREADY_EVALUATED` | 같은 면접자에게 이미 냄 |

트랜잭션 안에서 이 순서를 지킨다.

1. 방과 참가 사실로 권한 확인 (2)
2. **내 면접관 예약 행을 `FOR UPDATE`로 잠근다** ([ADR-0040](../adr/0040-evaluation-lock-interviewer-reservation.md))
3. 대상 확인 (3), `now`를 잠근 뒤에 읽어 시간 확인 (4), `evaluation:submit` 검사
4. 이미 냈는지 확인 (5), 평가표와 키워드 INSERT
5. 맡은 면접자 수(`totalCount`)와 낸 수(`submittedCount`)를 센다. 같으면 `rewarded_at`이 비어 있는 경우에만 지금 시각을 넣고 `ticketGranted = 1`

맡은 평가표는 "그 방의 취소·노쇼(중도 이탈 포함)가 아니고 탈퇴하지 않은 면접자 예약 전부"다. 제출 뒤에 면접자가 탈퇴해 총수가 줄면, 그 시점에 이미 다 냈어도 지급은 다음 제출이 있을 때만 일어난다. 그 경우 면접관은 더 낼 평가표가 없어 지급되지 않는다. 이 틈은 면접자 탈퇴가 평가 마감 안에 일어나는 드문 경우라서 지금은 받아들이고, 마감 뒤 지급 정산을 만들 때 함께 다룬다.

### 현황 `GET /api/v1/interview-rooms/{roomId}/evaluations`

이 방의 면접관 예약자만 부른다(`evaluation:read`). 시간 제한은 없다. 마감 시각 `deadline`(면접이 끝난 날 한국 시각 23:59:59, 시작 전 자유방은 `null`)과 맡은 면접자 목록(예약 ID, 닉네임, 아바타, 제출 여부)을 예약 ID 순으로 준다.

### 내가 받은 키워드 (`GET /api/v1/members/me`의 `topKeywords`)

내 정보 화면이 면접자로 가장 많이 받은 키워드를 보여준다. 마이그레이션은 없고 평가 테이블을 읽는다. 평가표는 면접관이 면접자에게만 내므로 면접관으로 받는 키워드는 없다.

- 응답: `topKeywords`는 `{ code, label, type, count }` 배열이다. `type`은 결과 봉투의 키워드와 같은 `GOOD`·`IMPROVEMENT`, `count`는 그 키워드를 받은 평가표 수다. 받은 게 없으면 빈 배열이다
- 개수: 받은 횟수가 많은 순서로 최대 5개
- 동률: 횟수가 같으면 좋았던 점이 먼저, 같은 그룹은 키워드 목록 순서다. 5위 경계의 동률도 이 순서로 자른다
- 세는 대상: 내 면접자 예약이 받은 평가표의 키워드. 취소된 예약과 `NONE`(아쉬운 점 없음)은 세지 않는다. 평가표를 낸 면접관이 탈퇴해도 센다(ACC-13)
- 쿼리: `evaluation_keyword`·`evaluation`·`reservation`을 조인해 `GROUP BY member_id, code`로 한 번에 읽는다(`ReceivedKeywordService.topAll`). 정렬과 자르기는 서비스에서 한다. 내 정보 조회당 쿼리 1번이다
- 온보딩·프로필 변경 응답도 같은 `MemberResponse`라 같은 필드가 나간다

### 결과 봉투 `GET /api/v1/reservations/{reservationId}/result`

면접자가 자기 면접의 평가를 한꺼번에 본다. 마이그레이션은 없다.

검증 순서: 없는 방·남의 예약·없는 예약·면접관 예약·취소된 예약 404 → 아직 공개 전이면 409 `RESULT_NOT_READY` → 200.

- 예약과 방은 `findWithRoom` 한 쿼리로 읽는다. 따로 읽으면 그 사이 운영자의 방 취소가 끼어들 수 있다. 예약은 주인 조건을 함께 걸어 남의 예약과 없는 예약을 구분하지 않는다
- 권한 `feedback:read`(본인만)를 거친다. 면접관의 닉네임과 아바타는 응답에 넣고, 회원 ID·이메일·예약 ID는 넣지 않는다
- **공개 시점(`EVL-03`)**: 아래 둘 중 하나가 되면 연다. 그 전에는 409 `RESULT_NOT_READY`이고, 일부 면접관만 냈어도 열지 않는다(제출 즉시 순차 공개는 폐지했다).
  - 그 방의 **유효한 면접관 전원**이 이 면접자에게 평가표를 냈다. 유효한 면접관은 취소·노쇼·탈퇴가 아닌 면접관 예약이다. 유효한 면접관이 한 명도 없으면 이 조건으로는 열지 않는다
  - 면접이 끝난 날의 다음 날 00:00 KST(`EvaluationPolicy.publicationAt`)가 됐다. 마감(`deadline`, 23:59:59)과 같은 시각으로 늦춰진 방도 있어, 마감 정각까지는 아직 낼 수 있으니 `now > deadline`도 함께 본다
  열린 뒤에는 평가표가 더 늘지 않아 결과가 바뀌지 않는다. 판정은 `isResultOpenAt(endsAt, now, allInterviewersSubmitted)`이고 별도 상태 컬럼이 없다. 5분 이상 중도 이탈한 면접관은 이탈 기록을 core가 받지 못해 아직 제외하지 못한다(개발 임시값)
- **열린 시각(`resultOpenedAt`)**: 저장한 값이 없고 공개 판정과 같은 규칙으로 계산한다(`EvaluationPolicy.resultOpenedAt`). 필수 면접관(취소·노쇼·탈퇴 제외) 전원이 냈으면 그들의 `evaluation.created_at` 중 마지막과 `publicationAt` 중 이른 쪽, 아니면 `publicationAt`이다. 평가는 마감까지만 낼 수 있어 `publicationAt` 뒤 제출은 없으므로 두 조건 중 먼저 참이 된 쪽이 정해진다. 이미 읽은 평가표를 쓰므로 쿼리가 늘지 않고, 열린 응답에서만 계산해 409와 어긋나지 않는다. 한계: 파생값이라 열린 뒤 필수 면접관이 바뀌면(탈퇴) 달라질 수 있다. 저장 컬럼은 쓰는 지점이 둘(제출, 24시 공개)이라 스케줄러가 필요해 두지 않았다
- **실제 종료와 길이(`room.endedAt`, `room.durationMinutes`)**: realtime이 `FinishInterview`로 알려 `interview_room.finished_at`(V18)에 남긴 시각을 `EvaluationPolicy.finishedAt`으로 시작 50분(`RSV-05`) 뒤를 넘지 않게 자른 값이 `endedAt`이다. 조기 종료(`INT-08`)가 여기에 반영된다. 통지가 없으면 시작 50분 뒤라 항상 값이 있다. 길이는 `startsAt`+20분(대기실 종료, `RSV-05`)부터 `endedAt`까지의 분(내림)이고, 면접 시작 전에 끝났다고 알려도 0이다. 종료 시각은 평가표를 읽은 뒤 다시 읽어, 방을 처음 읽은 뒤 저장된 조기 종료도 반영한다. 마이그레이션과 realtime 변경은 없다. 자유방은 `started_at`부터 세고 30분을 넘지 않는다
- **면접관별 평가(`interviewers`)**: 평가표를 낸 면접관만 `interviewerId`(면접관 예약 ID, 좋아요를 보낼 때 가리킨다), `liked`(내가 좋아요를 보냈는가, [좋아요 설계](like.md)), `nickname`, `avatarId`, `keywords`, `comment`로 준다. 키워드는 합산하지 않고 그 면접관이 고른 것만 좋았던 점 먼저, 같은 그룹은 목록 순서로 담는다. 횟수(`count`)는 없다. 한 줄 평이 없으면 `comment`는 null이다
- **면접관 번호**: 그 방의 면접관 예약을 예약 ID 순으로 센 번호다(취소된 예약은 평가표가 없으면 세지 않는다). 제출 순서와 상관없이 고정이라 먼저 본 번호가 바뀌지 않는다. 탈퇴한 면접관은 `nickname`·`avatarId`가 null이고 평가는 남는다(ACC-13)
- 평가표를 낸 면접관이 한 명도 없는데 공개 시각이 지났으면 200에 빈 `interviewers`다. 평가가 없었다는 것도 면접자가 알아야 하는 정보다
- `ticketBalance`는 조회 시점 잔액([ADR-0063](../adr/0063-reservation-record-ticket-transactions.md))이다
- `questions`는 면접 중 realtime `CreateInterviewQuestion`으로 `asked_question`(V20)에 저장된 실시간 질문 목록이다(`EVL-03`, `INT-14`). `{ questionId, text, askedAt }` 모양으로 출제 시각(`asked_at`, `id`) 순으로 담는다. `questionId`는 WebSocket `interview.state.currentQuestion.questionId`와 같은 문자열이라 면접자 클라이언트가 로컬 답변 녹음을 매칭하는 데 쓴다. 탈퇴한 면접관이 출제한 질문도 유지한다(`ACC-13`). 출제된 질문이 없으면 빈 배열이다
- `intervieweeCount`·`interviewerCount`는 내가 면접자·면접관으로 참여한 횟수다([참여 횟수](participation-count.md)). 활동 레벨은 폐지했다(`MEM-08`)

### 서류 열람 `GET /api/v1/interview-rooms/{roomId}/interviewees`

면접관이 같은 방 면접자의 서류를 본다. 마이그레이션은 없다.

검증 순서: 없는 방 404 → 이 방 면접관이 아님 403 → 열람 시간 밖 409 `DOCUMENTS_NOT_OPEN` → 200.

- **시간**: 대기실 오픈(예약 시각) 정각부터 평가 마감 정각까지 닫힌 구간이다(`EvaluationPolicy.isDocumentsOpenAt`). 권한 규칙 `RESUME_READ`와 같은 구간인데, 규칙은 밖을 403으로 막고 명세는 409라서 서비스가 구간을 먼저 보고 409로 바꾼다. 이 방 면접관이 아니면 시간과 상관없이 403이 먼저다. 자유방은 예약 직후부터 평가 마감까지이고, 시작 전에는 마감이 없다
- **권한**: 방 면접관 확인은 `evaluation:read`(`ROOM_INTERVIEWER`)로 하고, 면접자마다 `resume:read`를 한 번 더 거친다. 면접자가 한 명도 없어도 면접관이 아닌 사람이 200을 받지 않게 앞의 확인이 필요하다
- **판정 시각**: 서비스가 요청 처음에 시각을 한 번 읽고, 구간 확인과 권한 검사(`AuthorizationService.check(..., now)`)에 같은 값을 쓴다. 따로 읽으면 마감 정각에 걸린 요청이 403으로 바뀔 수 있다. 평가 제출도 같은 방식이다
- **대상**: 취소·노쇼가 아니고 탈퇴하지 않은 면접자 예약 전부를 예약 ID 순으로 준다. 평가 대상과 같은 기준이다
- **응답**: `intervieweeId`는 면접자 예약 ID(평가표 제출의 `intervieweeId`와 같다)이고 회원 ID와 이메일은 내려주지 않는다. 닉네임, 아바타, 경력 구분, 면접자 참여 횟수(`intervieweeCount`)와 면접관 참여 횟수(`interviewerCount`, [참여 횟수](participation-count.md)), 경험, 자기소개서(내용), 완료된 포트폴리오를 준다(`MEM-07`). 서류가 없으면 빈 배열이다. 포트폴리오는 `COMPLETE`만 나중에 올린 것 먼저 담고 업로드 중(`PENDING`)은 뺀다. 모양은 `{ fileName, sizeBytes, url, expiresAt }`이고 `url`은 평가 마감까지 최대 5분간 유효한 읽기 링크라 로그에 남기지 않는다. 포트폴리오 `id`는 내려주지 않는다
- **빠진 것**: 자기소개서는 `content`만 준다(제목 없음)
- 포트폴리오는 면접자 수와 관계없이 한 쿼리로 읽는다. 경험과 자기소개서는 면접자마다 따로 읽는다. 면접자가 최대 2명이라 쿼리 수가 문제 되지 않는다

## API

| 메서드 | URL | 성공 | 권한 |
| --- | --- | --- | --- |
| GET | `/api/v1/interview-rooms/{roomId}/evaluations` | 200 | `evaluation:read` |
| POST | `/api/v1/interview-rooms/{roomId}/evaluations` | 201 | `evaluation:submit` |
| GET | `/api/v1/reservations/{reservationId}/result` | 200 | `feedback:read` |
| GET | `/api/v1/interview-rooms/{roomId}/interviewees` | 200 | `resume:read` |

에러 코드 `EVALUATION_CLOSED`, `ALREADY_EVALUATED`, `RESULT_NOT_READY`, `DOCUMENTS_NOT_OPEN`(모두 409)를 더한다. 요청·응답 모양은 Swagger와 이 문서가 기준이다.

## 테스트

- API: 정상 제출·지급, 검증 순서, 권한, 시간 경계(고정 시계), 현황 목록
- 결과 봉투: 면접관별 키워드·한 줄 평, 면접관 번호 고정, 전원 제출 즉시 공개, 노쇼·취소 면접관 제외, 평가 없음, 공개 시각 경계(고정 시계, 24시 정각과 1마이크로초 앞, 마감이 늦춰진 방), 탈퇴한 면접관, 남의 예약·면접관 예약·취소된 예약 404, 이메일·회원 ID·예약 ID가 응답에 없음
- 동시성: 같은 면접관이 서로 다른 면접자 평가표를 동시에 내도 지급이 정확히 한 번, 같은 평가표를 동시에 두 번 내도 한 번만 저장
- 서류 열람: 경험·자기소개서 응답, 취소·탈퇴 면접자 제외, 다른 방 서류 미포함, 회원 ID·이메일 미노출, 권한(403)과 시간(409) 순서, 시간 경계(고정 시계, 예약 시각 직전과 정각)
- 잠금 확인: 예약 행 잠금을 빼면 실패하는 테스트를 하나 둔다

## 관련 결정

- [평가 제출은 내 면접관 예약 행을 잠그고 확인한다](../adr/0040-evaluation-lock-interviewer-reservation.md)
- [면접권 증감을 내역으로 저장하고 잔액은 합으로 계산한다](../adr/0063-reservation-record-ticket-transactions.md)
