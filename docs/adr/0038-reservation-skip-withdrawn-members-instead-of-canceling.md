# 탈퇴한 회원의 예약은 취소하지 않고 자리 셈에서 뺀다

승인 | 2026-12-01 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

> 2026-12-08 메모: 이 ADR은 면접권을 내역 테이블에 두던 때(환불 INSERT가 회원 행에 `FOR KEY SHARE`를 잡음)에 승인됐다. 지금은 [ADR-0037](0037-reservation-derive-ticket-balance-from-reservations.md)로 운영자 방 취소가 회원 행을 건드리지 않아, 아래 3a의 교착은 지금 설계에서 같은 모양으로 생기지 않는다. 승인된 결정(탈퇴는 예약을 건드리지 않는다)은 그대로 두고, 탈퇴 때 예약을 취소하도록 바꿀지는 따로 정한다.

회원이 내일 면접을 예약해 둔 채 탈퇴하면, 그 예약은 `RESERVED`로 남아 자리를 차지한다. 탈퇴는 회원 행을 남기므로(ADR-0024) 외래 키는 깨지지 않는다. 남은 자리를 셀 때 이 예약을 세면 아무도 오지 않을 자리를 남이 예약할 수 없다.

가장 먼저 떠오르는 방법은 지금 탈퇴 트랜잭션에 「그 회원의 예약 취소」를 더하는 것이다. 지금 탈퇴는 회원 행을 `FOR UPDATE`로 잠그고 시작한다(ADR-0027). 운영자 방 취소는 방 → 예약 행 → 회원(환불 INSERT의 외래 키 확인, `FOR KEY SHARE`) 순서로 간다(ADR-0036).

이 둘이 겹치면 교착이 되는지 PostgreSQL에서 돌렸다. 환경과 방법은 [ADR-0036](0036-reservation-lock-member-then-room.md) 「실험」과 같다.

**3a: 지금 탈퇴(`FOR UPDATE`)에 예약 취소를 더하면 교착이다.** 회원 1은 방 1에 예약 501이 있다.

```
   5.6ms  탈퇴    SELECT id FROM member WHERE id = 1 FOR UPDATE  ✓
   6.6ms  운영자  방 1 FOR UPDATE ✓ → UPDATE ... WHERE room_id = 1 (501 행 잠금) ✓
   9.0ms  탈퇴    UPDATE reservation SET status = 'CANCELED' WHERE member_id = 1  … 501에서 기다림
  10.3ms  운영자  환불 INSERT (member_id = 1)  … 회원 1에서 기다림
1016.5ms  운영자  INSERT ✓
1016.6ms  탈퇴    ✗ 40P01 deadlock detected
```

1초 뒤 탈퇴가 실패한다. 탈퇴 요청은 500이 되고, 운영자도 1초 멈춘다.

## 결정

탈퇴는 예약을 건드리지 않는다. 대신 아래 두 곳에서 탈퇴 회원의 예약을 뺀다.

- 남은 자리를 셀 때: `JOIN member m ... WHERE m.status <> 'WITHDRAWN'`
- 참가자 목록(`GetParticipants`, 다음 단계)을 만들 때: 같은 조건

```sql
SELECT count(*) FROM reservation r JOIN member m ON m.id = r.member_id
WHERE r.room_id = :roomId AND r.role = :role AND r.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'
```

## 이유

### 버린 대안

| 대안 | 실험 | 버린 이유 |
| --- | --- | --- |
| 지금 탈퇴(`FOR UPDATE`)에 예약 취소를 더하기 | 3a: 교착 | 위 「상황」 |
| 탈퇴가 회원 행을 `FOR NO KEY UPDATE`로 잡고, 예약을 먼저 취소한 뒤 회원 행을 바꾸기 (아래 B) | 3b, 3b′: 교착 없음 | 돌아간다. 버린 이유는 아래 「B를 고르지 않은 이유」 |
| 탈퇴 커밋 뒤 별도 트랜잭션으로 예약 취소 | 하지 않음 | 두 번째 트랜잭션이 실패하면 예약이 남는다. 재시도 장치가 필요하다 |
| 그냥 둔다 (자리를 차지하게) | 하지 않음 | 오지 않을 사람이 자리를 막는다. 면접자 2자리 방에서 1명이 탈퇴하면 그 방은 면접자 1명으로 진행된다 |

### B: `FOR NO KEY UPDATE` + 예약 먼저 취소

```
1. SELECT ... FROM member WHERE id = ? FOR NO KEY UPDATE
2. UPDATE reservation SET status = 'CANCELED' ... WHERE member_id = ? AND status = 'RESERVED'
3. UPDATE member SET status = 'WITHDRAWN', email = NULL, ...   ← 여기서 행 잠금이 FOR UPDATE 수준으로 올라간다
4. 토큰 삭제, 커밋
```

**3b: 운영자가 먼저 들어온 경우**

```
 14.5ms  운영자  방 1 FOR UPDATE ✓ → 501 CANCELED ✓ → 환불 INSERT (회원 1에 KEY SHARE) ✓
 65.6ms  탈퇴    member 1 FOR NO KEY UPDATE  ✓ (KEY SHARE와 함께 잡힘)
 67.1ms  탈퇴    UPDATE reservation WHERE member_id = 1  … 501에서 기다림 (운영자는 아무것도 기다리지 않음)
 72.0ms  운영자  COMMIT ✓
 72.2ms  탈퇴    UPDATE ✓ 0행 (501은 이미 CANCELED)
 74.1ms  탈퇴    UPDATE member SET email = NULL ...  ✓ (운영자가 커밋해 KEY SHARE가 없다)
 76.2ms  탈퇴    COMMIT ✓
```

**3b′: 탈퇴가 먼저 들어온 경우**

```
  6.4ms  탈퇴    member 1 FOR NO KEY UPDATE ✓ → UPDATE reservation (501 행 잠금) ✓ 1행
  8.9ms  운영자  방 1 FOR UPDATE ✓ → UPDATE ... WHERE room_id = 1  … 501에서 기다림
 10.3ms  탈퇴    UPDATE member SET email = NULL ...  ✓ (운영자는 아직 환불 전이라 KEY SHARE가 없다)
 11.6ms  탈퇴    COMMIT ✓
 11.7ms  운영자  UPDATE ✓ RETURNING [] → 환불 없음
```

교착이 없는 이유: 운영자는 환불 INSERT로 `KEY SHARE`를 잡은 뒤에는 커밋만 남아 아무것도 기다리지 않는다. 탈퇴가 3단계(`FOR UPDATE` 수준)에서 운영자를 기다릴 수는 있어도, 운영자가 탈퇴를 기다리는 일은 탈퇴가 2단계에서 예약 행을 잡았을 때뿐이고 그때 운영자는 아직 `KEY SHARE`가 없다.

### B를 고르지 않은 이유

- **승인된 ADR-0027의 잠금을 바꾼다.** 탈퇴와 비밀번호 변경은 같은 함수(`lockVerified`, `FOR UPDATE`)로 회원 행을 잠근다. B는 탈퇴만 다른 모드로 잡고 「예약 먼저, 회원 UPDATE 나중」 순서를 지켜야 한다. 순서를 뒤집으면 3단계가 `FOR UPDATE` 수준이 된 채 2단계에서 운영자를 기다린다. 3a와 같은 잠금 구조라 교착이 될 것으로 본다(이 순서는 따로 돌리지 않았다)
- **PostgreSQL의 세부 동작에 기댄다.** 3단계가 `FOR UPDATE` 수준으로 올라가는 것은 `email`에 유니크 인덱스가 있어서다(ADR-0036 실험 2c). 회원 테이블의 인덱스가 바뀌면 교착 분석을 다시 해야 한다
- **확인한 순서가 둘뿐이다.** 운영자 둘이 그 회원의 예약이 있는 두 방을 동시에 취소하는 경우, 예약 시각 경계에서 탈퇴하는 경우는 돌리지 않았다
- **모듈 의존이 생긴다.** `member`(탈퇴)가 `reservation`을 불러야 한다. 지금은 `reservation` → `member` 한 방향이다

A(이 결정)는 잠금을 하나도 바꾸지 않고, 자리를 셀 때 회원 상태를 함께 본다. 탈퇴는 되돌릴 수 없으므로 한 번 빠진 예약이 다시 세어지지 않는다.

A와 B를 나란히 놓고 A로 정했다. 「DB의 예약 상태가 사실(탈퇴함)과 다르다」는 B의 장점보다, 승인된 탈퇴 잠금을 바꾸지 않고 교착 위험을 만들지 않는 쪽을 택했다.

| | A (이 결정) | B |
| --- | --- | --- |
| 탈퇴자의 예약 | `RESERVED`로 남음 | `CANCELED` |
| 자리·참가자 쿼리 | `member` 조인 필수 | 조인 없음 |
| 탈퇴 코드 | 그대로 | 잠금 모드와 순서를 바꿈 |
| 교착 | 없음 | 순서를 지키면 없음 (3b, 3b′), 어기면 생김 |

## 결과

- 얻는 것:
  - 탈퇴한 사람의 자리가 바로 다른 사람에게 열린다
  - 탈퇴 트랜잭션이 예약 모듈을 몰라도 된다. 잠금 순서가 늘지 않는다
- 감수하는 것:
  - 탈퇴 회원의 예약이 `RESERVED`로 남는다. 예약 상태만 보고 집계하면(예: 「이 방 예약 수」) 탈퇴자를 세게 된다. 자리와 참가자를 세는 쿼리는 언제나 회원과 조인해야 한다
  - 탈퇴 회원의 면접자 예약이 있는 방을 운영자가 취소하면 그 예약도 `CANCELED`가 된다. 되돌려 받은 면접권을 쓸 사람은 없다
  - 자리가 차 있던 방에서 누군가 탈퇴하면 그 순간 정원보다 「취소 안 된 예약」이 많아질 수 있다(탈퇴자 + 새 예약자). 정원은 탈퇴자를 뺀 수로만 지킨다
  - 「RESERVED인데 회원은 WITHDRAWN」인 행을 나중에 정리하고 싶으면 B를 다시 본다. B는 실험으로 동작을 확인해 두었다
