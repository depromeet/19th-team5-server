# 좋아요 설계

담당: 노을 | 최종 갱신: 2026-12-19

## 개요

core의 `reservation` 모듈이 면접자가 면접관에게 보내는 좋아요를 맡는다. 면접자는 결과 봉투([평가 설계](evaluation.md))에서 평가를 낸 면접관에게 좋아요를 보내고, 받은 좋아요 수는 모든 회원에게 공개한다.

입력으로 삼은 정책: 노션 「피드백 API 명세」의 EVL-12(면접자가 면접관에게 좋아요를 보낼 수 있다, 받은 수는 모든 회원에게 공개), EVL-15(공개 위치·표시 방식·보상 여부는 미정). 두 항목은 [정책 문서](../policy.md)에 아직 행이 없고 `EVL-03`에 「좋아요 전송 가능」이라는 말만 있다. 2026-12-19에 확정된 것: 한 면접에서 한 면접관에게는 한 번만 보낼 수 있고 다시 누르면 취소다, 결과 봉투에서는 언제든 누를 수 있다, 탈퇴한 면접자가 보낸 좋아요는 받은 수에 세지 않는다. 정책이 정하지 않아 개발에서 정한 값은 「개발 임시값」으로 표시한다.

권한 키 `like:give`, `like:read`는 [권한 설계](authz.md)와 `AuthorizationModel`에 이미 있다. 이 문서는 그 권한을 쓰는 API와 저장 방식을 정한다.

## 목표와 비목표

**목표**

- 면접자는 결과 봉투에 나온 면접관에게 좋아요를 보내고 취소할 수 있다. 같은 요청을 다시 보내도 오류 없이 같은 결과다
- 결과 봉투의 면접관마다 내가 좋아요를 보냈는지 알려 준다
- 면접관이 받은 좋아요 수를 행에서 셀 수 있다

**비목표**

- 좋아요 수를 어디에 어떻게 보여 줄지(EVL-15). 조회 API는 정책이 정해진 뒤에 붙인다. 이 문서는 센 값을 주는 쿼리까지만 정한다
- 좋아요 보상(면접권 등). 정책이 정하지 않았다. 보상이 생기면 지급이 빠지거나 겹치는 문제가 생기므로 그때 잠금 방식을 새로 정한다
- 좋아요 알림(`NTF`). 알림 도메인이 정해진 뒤에 한다
- 한 줄 평 신고·가리기(EVL-16)

## 서버별 역할

- core (Kotlin): 좋아요 저장·취소, 결과 봉투의 `liked` 계산, 받은 수 계산
- realtime (Go): 관여하지 않는다

## 데이터

### `interviewer_like` (Flyway V17)

```sql
CREATE TABLE interviewer_like (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewee_reservation_id BIGINT      NOT NULL REFERENCES reservation (id),
    interviewer_reservation_id BIGINT      NOT NULL REFERENCES reservation (id),
    created_at                 TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_interviewer_like_pair UNIQUE (interviewee_reservation_id, interviewer_reservation_id),
    CONSTRAINT ck_interviewer_like_distinct CHECK (interviewee_reservation_id <> interviewer_reservation_id)
);

CREATE INDEX ix_interviewer_like_interviewer ON interviewer_like (interviewer_reservation_id);
```

- 평가표(`evaluation`)처럼 회원이 아니라 **예약** 쌍에 건다. 좋아요는 그 방의 그 면접 한 번에 대한 것이고, API가 회원 ID를 받거나 주지 않게 한다
- 두 예약이 같은 방이고 역할이 면접자와 면접관인지는 서비스가 검사한다. DB 제약으로 걸지 않는다(평가표와 같은 방식)
- 면접자가 같은 면접관에게 한 면접에서 보낼 수 있는 좋아요는 1개다. 유니크 제약이 막고, 다시 누르면 취소다(정책 확정). 서버는 보내기(`PUT`)와 거두기(`DELETE`)를 따로 두고, 누르는 쪽이 결과 봉투의 `liked`를 보고 어느 쪽을 부를지 정한다
- 탈퇴해도 행은 남긴다 (평가표와 같다). 탈퇴한 면접관의 수는 어디에도 보이지 않고, 탈퇴한 면접자가 보낸 좋아요는 받은 수에 세지 않는다(정책 확정)

### 받은 수

면접관의 받은 수는 **회원 단위**로 센다. 같은 면접관이 여러 방에서 받은 것을 합친다.

```sql
SELECT count(*)
FROM interviewer_like l
JOIN reservation r ON r.id = l.interviewer_reservation_id
JOIN reservation t ON t.id = l.interviewee_reservation_id
JOIN member m ON m.id = t.member_id
WHERE r.member_id = :memberId AND m.status <> 'WITHDRAWN';
```

수를 저장하는 컬럼은 두지 않는다. 면접권을 예약 행에서 계산하는 것과 같은 이유다([ADR-0037](../adr/0037-reservation-derive-ticket-balance-from-reservations.md)). 저장하면 보내기·거두기·탈퇴마다 컬럼을 같이 고쳐야 하고 어긋나면 되돌릴 근거가 없다. 행이 많아져 느려지면 그때 캐시를 둔다.

## 흐름

### 결과 봉투의 변경 `GET /api/v1/reservations/{reservationId}/result`

[평가 설계](evaluation.md)의 결과 봉투가 면접관 정보를 줄 때 면접관 예약 ID를 주지 않아, 지금 응답으로는 클라이언트가 어느 면접관에게 좋아요를 보낼지 가리킬 수 없다. `interviewers[]` 항목에 두 필드를 더한다.

```json
{ "interviewerId": 701, "nickname": "첫째 면접관", "avatarId": 1, "liked": true,
  "keywords": [], "comment": null }
```

| 필드 | 뜻 |
| --- | --- |
| `interviewerId` | 면접관 예약 ID. 회원 ID가 아니다. `evaluations` API의 `intervieweeId`와 같은 방식이다 |
| `liked` | 내가 이 면접관에게 좋아요를 보냈는가 |

- 평가표를 낸 면접관만 `interviewers`에 나오므로, 좋아요를 보낼 수 있는 면접관은 곧 결과 봉투에 나온 면접관이다
- 결과 봉투가 지금 막는 문자열 `reservationId`, `memberId`는 그대로 응답에 넣지 않는다. 새 필드 이름은 `interviewerId`다

### 보내기 `PUT /api/v1/reservations/{reservationId}/likes/{interviewerId}`

`reservationId`는 면접자 본인의 예약, `interviewerId`는 면접관 예약 ID다. 요청 본문은 없다. 이미 보낸 좋아요면 아무것도 바꾸지 않고 같은 응답을 준다. 성공은 204다 (개발 임시값).

검증 순서. 여러 조건이 겹치면 먼저 나온 하나만 준다. 결과 봉투와 같이 남의 것·없는 것·역할이 맞지 않는 것은 구분하지 않고 404로 준다.

| 순서 | 상태 | 코드 | 언제 |
| --- | --- | --- | --- |
| 1 | 404 | `NOT_FOUND` | 내 면접자 예약이 아니거나, 없거나, 취소됨 |
| 2 | 404 | `NOT_FOUND` | `interviewerId`가 같은 방의 면접관 예약이 아님, 취소됨, 이 면접자에게 평가표를 내지 않음 |
| 3 | 409 | `RESULT_NOT_READY` | 결과 봉투가 아직 공개되지 않음 |

1. 예약과 방을 한 쿼리로 읽고 `like:give`(`INTERVIEWEE_TO_INTERVIEWER`)를 확인한다
2. 면접관 예약이 이 방에서 이 면접자에게 평가표를 냈는지 확인한다
3. 결과 봉투와 같은 공개 판정(`isResultOpenAt`)을 쓴다
4. `INSERT ... ON CONFLICT (interviewee_reservation_id, interviewer_reservation_id) DO NOTHING`

잠금은 걸지 않는다. 좋아요 하나는 행 하나이고 유니크 제약이 같은 요청이 겹쳐도 한 행만 남긴다. 지급이나 합산이 없어 평가 제출처럼 예약 행을 잠글 이유가 없다 ([ADR-0040](../adr/0040-evaluation-lock-interviewer-reservation.md)과 다른 점).

시간 제한은 두지 않는다. 결과 봉투가 열린 뒤에는 언제든 보내고 거둘 수 있다(정책 확정).

### 거두기 `DELETE /api/v1/reservations/{reservationId}/likes/{interviewerId}`

검증은 보내기와 같다. 행이 없어도 204다. 좋아요 취소는 정책이 허용한다(2026-12-19 확정). 거둔 뒤에는 다시 보낼 수 있다. 거두면 행을 지우므로 받은 수가 바로 줄어든다.

### 받은 수 조회

공개 위치(`like:read`, 누구나)가 정해지지 않았다. 후보는 아래 둘이고, 정책이 정하면 하나를 고른다.

| 후보 | 장점 | 걸리는 점 |
| --- | --- | --- |
| 면접관 프로필 응답에 `likeCount`를 넣는다 | 회원 정보와 한 번에 온다 | 지금 다른 회원의 프로필을 보는 API가 없다 |
| `GET /api/v1/members/{memberId}/likes` | 위치와 상관없이 쓸 수 있다 | 회원 ID를 클라이언트가 어디서 얻는지 정해야 한다. 지금 응답은 회원 ID를 주지 않는다 |

둘 다 위 「받은 수」 쿼리 하나로 구현한다.

## 권한

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `like:give` | 같은 방 면접자 | 대상이 그 방 면접관 | core |
| `like:read` | 누구나 | 면접관이 받은 좋아요 | core |

권한 표는 [권한 설계](authz.md)와 같다. `like:give`는 기존 `INTERVIEWEE_TO_INTERVIEWER` 규칙을 쓴다. 이 규칙은 회원 ID로 역할을 보므로 서비스가 두 예약에서 회원 ID를 읽어 넘긴다.

## 테스트

- 보내기 → 결과 봉투의 `liked`가 true, 다시 보내도 204이고 행은 하나
- 거두기 → `liked`가 false, 받은 수가 줄고, 없는 좋아요를 거둬도 204
- 거둔 뒤 다시 보내면 `liked`가 true, 받은 수가 다시 늘어난다
- 같은 요청 둘을 동시에 보내도 행이 하나 (`ApiTest`와 별도로 동시성 테스트)
- 404 모든 경우: 남의 예약, 면접관 예약, 취소된 예약, 다른 방의 면접관, 취소된 면접관, 평가표를 내지 않은 면접관
- 결과 공개 전 409 `RESULT_NOT_READY`
- 401, 탈퇴한 회원의 토큰
- 받은 수: 방이 다른 좋아요를 합치고, 탈퇴한 면접자가 보낸 것은 세지 않는다
- 결과 봉투에 `memberId`, `reservationId`, 이메일이 나오지 않는다

## 미정

| 항목 | 지금 가정 | 정할 곳 |
| --- | --- | --- |
| 받은 수를 보여 줄 곳과 방식 | 없음. 조회 API를 만들지 않는다 | 정책 EVL-15 |
| 보상 여부 | 없음 | 정책 EVL-15 |
| 노쇼 면접관에게도 좋아요를 보낼 수 있는가 | 평가표를 낸 면접관만 가능하므로 사실상 불가 | 정책 |

## 관련 결정

- [면접권 잔액을 예약에서 계산한다](../adr/0037-reservation-derive-ticket-balance-from-reservations.md) — 받은 수를 컬럼에 저장하지 않고 센다
- [평가 제출은 내 면접관 예약 행을 잠그고 확인한다](../adr/0040-evaluation-lock-interviewer-reservation.md) — 좋아요는 지급이 없어 잠그지 않는다
