# 면접권 잔액은 저장하지 않고 예약 행에서 계산한다

대체됨 → [ADR-0063](0063-reservation-record-ticket-transactions.md) | 2026-12-02 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

면접권 규칙(피그마 04, E-05):

| 일 | 면접권 |
| --- | --- |
| 가입 | +2 |
| 면접자로 예약 | -1 |
| 본인 취소, 운영자 방 취소 | +1 |
| 면접관으로 평가표 제출 | +1 |

잔액을 읽는 곳은 `me.ticketCount`와 예약할 때 잔액 확인 두 곳이다. 「왜 늘고 줄었나」 내역을 보여 주는 화면이나 API는 없다.

정해야 할 것: 잔액을 어디에 두는가. 운영자 방 취소는 방을 먼저 잠그고(ADR-0036) 그 방의 면접자 전원에게 환불한다. 예약은 회원 → 방 순서로 잠근다(ADR-0036). 잔액을 어디에 두느냐에 따라 운영자 취소가 회원 행을 건드리는지가 달라지고, 그에 따라 교착이 생기는지가 달라진다.

## 결정

잔액 컬럼도, 내역 테이블도 두지 않는다. 예약 행에서 계산한다.

```sql
SELECT 2
     - count(*) FILTER (WHERE role = 'INTERVIEWEE' AND status <> 'CANCELED')
     + count(*) FILTER (WHERE rewarded_at IS NOT NULL)
FROM reservation
WHERE member_id = :memberId;
```

| 일 | 바뀌는 행 | 계산식에서 |
| --- | --- | --- |
| 가입 | 없음 | 상수 2 |
| 면접자로 예약 | `INSERT reservation (role = INTERVIEWEE, status = RESERVED)` | 첫 count에 들어감 → -1 |
| 취소 (본인, 운영자) | `UPDATE reservation SET status = 'CANCELED'` | 첫 count에서 빠짐 → +1 |
| 평가표 제출 | `UPDATE reservation SET rewarded_at = now()` (면접관 예약 행) | 둘째 count에 들어감 → +1 |

- `reservation`에 `rewarded_at TIMESTAMPTZ NULL`을 더한다. 면접관 예약 행에만 값이 들어간다
- `ATTENDED`, `NO_SHOW`는 `CANCELED`가 아니므로 쓴 면접권으로 센다
- 예약할 때는 ADR-0036대로 회원 행을 `FOR NO KEY UPDATE`로 잠근 뒤 이 쿼리로 잔액을 본다
- 운영자 방 취소는 방 행과 예약 행만 바꾼다. 회원 행은 건드리지 않는다
- 「한 예약에 환불이 두 번」은 생길 수 없다. 환불이 따로 쓰는 행이 아니라 `status`가 `CANCELED`인 사실 자체다
- 「한 예약에 보상이 두 번」도 같다. `rewarded_at`은 한 행에 한 값이다
- V3 마이그레이션에서 기존 회원에게 따로 넣을 행이 없다

## 이유

### 실험

PostgreSQL에서 SQL을 순서대로 실행해 확인했다. 실험 코드는 레포에 남기지 않고 결과만 적는다.

- 환경: 2026-12-02, Apple M5 로컬, Docker `postgres:17-alpine`, READ COMMITTED, `deadlock_timeout` 1초
- 테이블: `member(id, ticket_count)`, `interview_room(id, status)`, `reservation(id, room_id → interview_room, member_id → member, role, status, rewarded_at)`. 실험 4는 `member`에 `ticket_count`가 없다
- 시작 행: 회원 1·2(·4), 방 31, 예약 501(회원 1)·502(회원 2) 면접자 RESERVED
- 방법: `psql` 세션 두 개를 동시에 띄우고, `pg_sleep`으로 단계 사이를 벌려 순서를 고정했다. 단계마다 `clock_timestamp()`를 찍고 두 세션 출력을 시각순으로 합쳤다. 시각은 초.밀리초다
- 상황: 회원 1이 이미 면접자로 예약한 방 31을 한 번 더 누르고(중복 클릭, 재시도), 그 순간 운영자가 방 31을 취소한다. 예약은 잠금을 다 잡은 뒤에 중복을 확인하므로(ADR-0036) 이 요청도 두 행을 잠근다

**실험 1: 잔액 컬럼, 운영자는 방 → 회원**

```
20.519  예약    SELECT ... FROM member WHERE id = 1 FOR NO KEY UPDATE       ✓
20.994  운영자  SELECT ... FROM interview_room WHERE id = 31 FOR UPDATE      ✓
20.997  운영자  UPDATE reservation SET status = 'CANCELED' WHERE room_id = 31 ✓ 501, 502
21.522  예약    SELECT ... FROM interview_room WHERE id = 31 FOR UPDATE      … 운영자를 기다림
21.999  운영자  UPDATE member SET ticket_count = ticket_count + 1 WHERE id IN (1, 2)  … 예약을 기다림
22.52x  예약    ✗ 40P01 deadlock detected
22.525  운영자  UPDATE ✓ → COMMIT
```

`UPDATE ticket_count`는 키가 아닌 컬럼 UPDATE라 `FOR NO KEY UPDATE`와 충돌한다(ADR-0036 실험 2c). 예약 요청은 500이 되고, 살아남은 운영자도 약 0.5초 멈췄다.

**실험 2: 잔액 컬럼, 운영자도 회원 → 방**

운영자는 방을 잠그기 전에 예약 행을 읽어 회원 목록을 얻고, 그 회원들을 id 순으로 잠근 뒤 방을 잠근다.

```
31.450  예약    회원 1 FOR NO KEY UPDATE                     ✓
31.939  운영자  예약 행 읽기(잠금 없음) → 회원 1, 2
31.939  운영자  회원 1, 2 FOR NO KEY UPDATE (id 순)           … 예약을 기다림 (쥔 것 없음)
32.456  예약    방 31 FOR UPDATE ✓ → 중복 → ROLLBACK
32.458  운영자  회원 1, 2 ✓ → 방 31 ✓ → 목록 다시 읽기 → 1, 2 → 취소·환불 → COMMIT
```

교착은 없다. 운영자가 약 0.5초 기다렸다.

**실험 3: 실험 2에서 방을 잠그기 전에 다른 회원이 예약**

```
41.385  운영자  예약 행 읽기(잠금 없음) → 회원 1, 2
41.911  회원 4  회원 4 ✓ → 방 31 ✓ → INSERT 503 → COMMIT
42.392  운영자  회원 1, 2 ✓
42.393  운영자  방 31 ✓ → 목록 다시 읽기 → 회원 1, 2, 4
```

방을 잠그기 전에 읽은 목록은 방을 잠근 뒤에 틀릴 수 있다. 회원 4는 잠그지 않았으므로 이어서 잠그면 방 → 회원 순서가 된다. 롤백하고 처음부터 다시 해야 한다.

**실험 4: 예약 행에서 계산 (이 결정)**

실험 1과 같은 시각표에서 운영자가 회원 행을 건드리지 않는다.

```
56.009  예약    회원 1 FOR NO KEY UPDATE                     ✓
56.496  운영자  방 31 FOR UPDATE                             ✓
56.500  운영자  UPDATE interview_room, reservation → 501, 502 CANCELED
57.013  예약    방 31 FOR UPDATE                             … 운영자를 기다림
57.508  운영자  COMMIT
57.509  예약    방 31 ✓ → status = CANCELED → 거절 → ROLLBACK
```

| 회원 | 시작 전 잔액 | 끝난 뒤 잔액 |
| --- | --- | --- |
| 1 | 1 | 2 |
| 2 | 1 | 2 |

`pg_stat_database.deadlocks` = 0이다.

### 대안

| 대안 | 교착 (예약 vs 운영자 취소) | 버린 이유 |
| --- | --- | --- |
| A. `member.ticket_count` 컬럼, 운영자는 방 → 회원 | 생긴다 (실험 1) | 예약과 잠금 순서가 반대다 |
| A′. 컬럼, 운영자도 회원 → 방 | 없다 (실험 2) | 방을 잠그기 전에는 목록이 확정되지 않아 「다시 읽기 → 다르면 롤백 후 재시도」가 필요하다 (실험 3). 재시도 루프와 그 테스트가 운영자 취소 하나를 위해 생긴다 |
| A″. 컬럼, 환불을 회원 단위 별도 트랜잭션으로 나눔 | 없다 | 방 취소와 환불이 한 트랜잭션이 아니다. 환불 도중 실패하면 「취소됐는데 환불 안 됨」이 남고, 그것을 찾아 다시 하는 장치(아웃박스, 배치)가 필요하다 |
| B. 내역 테이블 `ticket_transaction` (이 ADR의 이전 초안) | 없다. 환불 INSERT는 외래 키 확인으로 `FOR KEY SHARE`만 잡아 `FOR NO KEY UPDATE`와 충돌하지 않는다 (ADR-0036 실험 2c의 「참조 행 INSERT」 칸) | 같은 사실을 두 곳에 적는다. 「면접자 예약 501이 CANCELED」와 「501 환불 +1」은 같은 사건이다. 둘이 어긋나지 않게 `UNIQUE (reservation_id, reason)`, `CHECK`, 모든 경로에서 두 쓰기를 함께 하는 규칙이 필요하다. 내역을 읽는 화면·API가 없다. 기존 회원에게 `SIGNUP_GRANT` 행을 넣는 마이그레이션도 필요하다 |
| C. 예약 행에서 계산 | 없다 (실험 4) | 이 결정 |

### 다른 곳은 어떻게 하나

돈·포인트를 다루는 곳은 「잔액을 덮어쓰는 컬럼 하나」를 피하고, 변경 사건을 지우지 않는 행으로 남긴 뒤 잔액을 거기서 계산한다. 읽기가 느려지면 잔액을 캐시나 스냅숏으로 따로 둔다.

- Stripe: 원장을 변경 불가능한 사건 기록으로 둔다 ([Ledger](https://stripe.dev/blog/ledger-stripe-system-for-tracking-and-validating-money-movement))
- Square: 잔액은 그 장부의 모든 변경을 합한 값이고, 거래를 통해서만 바뀐다 ([Books](https://developer.squareup.com/blog/books-an-immutable-double-entry-accounting-database-service/))
- Uber: 지급 지시를 바꾸지 않고, 고칠 때는 새 행을 쓴다 ([Uber's payments platform](https://www.uber.com/blog/ubers-payments-platform))
- Modern Treasury: 계정 잔액을 직접 고치지 않고, 바뀐 만큼을 항목으로 쓴다. 규모가 커지면 잔액을 따로 쌓는 방법을 다룬다 ([How to scale a ledger, part II](https://www.moderntreasury.com/journal/how-to-scale-a-ledger-part-ii))
- 잔액 컬럼에서 원장으로 옮긴 사례: 잔액은 기록에서 계산하고, 읽기가 느려 잔액 투영 테이블을 따로 뒀다 ([HackerNoon](https://hackernoon.com/we-treated-our-ledger-like-a-database-table-it-cost-us-six-months))
- 교착: PostgreSQL 문서는 여러 객체를 잠글 때 모든 트랜잭션이 같은 순서로 잡는 것을 가장 좋은 방어로 든다 ([Explicit Locking, Deadlocks](https://www.postgresql.org/docs/17/explicit-locking.html#LOCKING-DEADLOCKS)). 부모 행의 카운터를 자식 INSERT·UPDATE마다 고칠 때 교착이 난 사례가 메일링 리스트에 있다 ([pgsql-general](https://www.postgresql.org/message-id/20150218070555.eb87b7486cbc65f970397700%40potentialtech.com))

이 결정은 그 흐름과 같은 쪽이다. 지우지 않는 사건 기록은 예약 행이 이미 하고 있다. 예약 행은 지우지 않고, 사용·환불·보상이 각각 `INSERT`, `status`, `rewarded_at`으로 남는다. 따로 원장을 두지 않는 것은 면접권이 예약과 1:1로만 움직이기 때문이다. 예약과 무관하게 움직이는 면접권이 생기면 이 전제가 깨진다(아래 「감수하는 것」).

## 결과

- 얻는 것:
  - 운영자 방 취소가 회원 행을 건드리지 않는다. 예약(회원 → 방)과 잠금 순서가 겹치지 않아 교착이 없다 (실험 4). ADR-0036 「운영자 방 취소는 방 행만 잠근다」가 그대로 유지된다
  - 잔액이 예약과 어긋날 수 없다. 잔액이 이상하면 그 회원의 예약 행을 보면 된다
  - 두 번 환불, 두 번 보상을 막는 별도 제약이 필요 없다
  - 테이블·마이그레이션 데이터가 하나 줄어든다
- 감수하는 것:
  - 예약과 무관한 면접권 변경을 표현할 수 없다. 운영자 수동 지급, 이벤트 지급, 만료, 가입 지급량 변경(이미 가입한 회원은 2장 그대로여야 하는 경우)이 생기면 이 ADR을 대체하고 내역 테이블(대안 B)로 간다
  - 잔액을 읽을 때마다 그 회원의 예약 행을 센다. 회원 한 명의 예약은 1년에 수십 건 수준으로 보고 `(member_id)` 인덱스로 찾는다. 실제로 얼마나 걸리는지는 아직 재지 않았다
  - 음수 잔액을 DB 제약으로 막지 않는다. 면접자 예약 INSERT는 회원 행을 잠그고 잔액을 본 뒤에만 한다 (ADR-0036)
  - 「언제, 왜 면접권이 바뀌었나」는 예약 행의 `created_at`, `updated_at`, `rewarded_at`, `cancel_reason`으로만 알 수 있다. 취소 시각을 따로 남기지 않으므로, 취소 뒤 다른 컬럼이 바뀌면 취소 시각은 사라진다
  - 실험은 손으로 쓴 SQL로 순서를 고정해 「생길 수 있다·없다」를 본 것이다. 실제 트래픽에서 얼마나 자주 생기는지, 구현한 코드가 같은 순서로 잠그는지는 구현 뒤 API 동시성 테스트와 지표로 다시 본다
  - ADR-0036은 이 ADR에 맞춰 면접권 내역 전제를 걷어 냈다(상황 표, 결정 4단계, 환불 INSERT 실험). 둘을 함께 승인한다
