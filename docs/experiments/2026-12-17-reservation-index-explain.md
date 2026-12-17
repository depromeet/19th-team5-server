# 예약 테이블 인덱스가 실제 쿼리에서 일을 하는가

측정일 2026-12-17 · 기준 커밋 `628e60e` · 실험 코드 [`scripts/index-explain/`](../../scripts/index-explain/) · 관련 설계 [reservation.md](../design/reservation.md), [ADR-0037](../adr/0037-reservation-derive-ticket-balance-from-reservations.md)

## 결론

- `idx_reservation_member`는 필요하다. 지우면 `ticketBalance`와 `findAllWithRoom`이 전체 테이블을 훑는다. 예약 100만 건에서 `ticketBalance`는 0.015ms → 11.7ms, 읽은 버퍼는 4 → 12,719개였다.
- `existsOverlapping`, `countTaken`, `seatCounts`는 `idx_reservation_member`를 쓰지 않는다. 부분 유니크 인덱스 `uk_reservation_room_member`와 `idx_interview_room_starts_at`이 일한다. 지워도 시간이 변하지 않았다.
- `findRoomFacts`(취소된 예약 포함)는 쓸 수 있는 `room_id` 인덱스가 없어 전체 테이블을 훑는다. `reservation (room_id)` 인덱스를 더하면 100만 건에서 11.7ms → 0.038ms, 버퍼 12,805 → 108개였다. 추가 인덱스 크기는 7.7MB(테이블 99MB, 기존 `idx_reservation_member` 15MB)다.
- 쓰기 비용(아래 「쓰기 비용」): `room_id` 인덱스를 더해도 처리량 차이는 회차 간 변동 안에 들어갔다. 쓰기 한 번당 WAL은 예약 INSERT가 약 14%, 취소 UPDATE가 약 9%, 면접권 UPDATE가 약 4% 늘었다(약 0.3~1KB). 반대로 `idx_reservation_member`를 빼면 INSERT 21%, 취소 15%가 줄었다.
- 적용 여부는 정하지 않았다. `findRoomFacts`가 얼마나 자주 불리는지 확인하지 않았다.

## 가설과 비교 대상

가설 1: `idx_reservation_member`는 회원별 조회(`ticketBalance`, `findAllWithRoom`)에서 순차 스캔을 막는다.
가설 2: 부분 유니크 인덱스는 `status <> 'CANCELED'` 조건이 없는 쿼리에는 쓸 수 없다. `findRoomFacts`가 그렇다.

| 이름 | 인덱스 상태 |
| --- | --- |
| A 기준 | V1~V11 그대로 |
| B | A에서 `idx_reservation_member`를 뺌 |
| C | A에 `CREATE INDEX idx_reservation_room ON reservation (room_id)`를 더함 |

고정한 조건: 같은 데이터, 같은 쿼리, 같은 DB 설정. 바꾼 조건: 인덱스 유무, 데이터 규모(예약 10만·100만), 회원 한 명의 예약 수(10, 100, 많이 가진 한 명, 일반 회원 약 5건).

측정한 쿼리는 `ReservationRepository`와 `InterviewRoomRepository`의 SQL을 상수만 바꿔 옮긴 것이다. `ticketBalance`, `existsOverlapping`, `findAllWithRoom`, `countTaken`, `seatCounts`, `findRoomFacts`.

## 재현 방법

[ADR-0046](../adr/0046-infra-run-experiments-in-fixed-spec-containers.md)의 DB 컨테이너 기본 스펙(2코어·2GB)으로 맞췄다. 앱은 쓰지 않고 SQL만 DB에 보냈다.

```bash
docker run -d --name exp-pg-idx --cpus 2 --memory 2g -e POSTGRES_HOST_AUTH_METHOD=trust postgres:17-alpine
docker exec exp-pg-idx psql -U postgres -c "CREATE DATABASE exp"
for f in services/core/src/main/resources/db/migration/V*.sql; do
  docker exec -i exp-pg-idx psql -U postgres -d exp -v ON_ERROR_STOP=1 < "$f"
done
# 100만 건
docker exec -i exp-pg-idx psql -U postgres -d exp -v ON_ERROR_STOP=1 -v n=1000000 -v rooms=50000 -v members=200000 -v t3=10000 < scripts/index-explain/seed.sql
python3 -I scripts/index-explain/run.py 10000 result.json
```

10만 건은 `n=100000 rooms=5000 members=20000 t3=5000`으로 별도 DB에서 같은 방식으로 돌렸다(이 경우 `run.py` 첫 인자는 `5000`, 환경 변수 `EXPDB`로 DB 이름을 준다).

- 환경: Docker Desktop(Mac) 안의 PostgreSQL 17.12, 컨테이너 2코어·2GB, `shared_buffers` 128MB 기본값
- 데이터: 회원·방·예약을 균등하게 만들었다. 예약 상태 비율은 RESERVED 60%, ATTENDED 20%, NO_SHOW 3%, CANCELED 17%. 회원 1·2·3번에게 각각 10·100·(10,000 또는 5,000)건을 더 줬고 그중 20%는 취소다. 방 50,000개에 방당 약 20건이다. 시드 뒤 `ANALYZE`를 돌렸다.
- 실행: 쿼리마다 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`을 11번 돌려 첫 번째를 버리고 10번의 중앙값과 [최소–최대]를 본다. 변형 B·C는 트랜잭션 안에서 `DROP INDEX`·`CREATE INDEX`를 하고 마지막에 `ROLLBACK`한다.
- 원본 결과(JSON)는 저장소에 올리지 않았다. 아래 표에 없는 값은 다시 측정해야 한다.

## 측정 결과

실행 시간은 `Execution Time` 중앙값(ms), 버퍼는 최상위 노드의 `Shared Hit + Read` 블록 수다. 10번 반복은 같은 세션에서 연달아 돌린 것이라 캐시가 데워진 상태다.

### 예약 100만 건 (예약 테이블 99MB)

| 쿼리 | 대상 | A 기준 | B 인덱스 뺌 | C `room_id` 추가 | 버퍼 A / B / C |
| --- | --- | ---: | ---: | ---: | --- |
| ticketBalance | 회원 10건 | 0.015 | 11.685 | 0.013 | 4 / 12,719 / 4 |
| ticketBalance | 회원 100건 | 0.034 | 11.551 | 0.029 | 7 / 12,719 / 7 |
| ticketBalance | 회원 10,000건 | 1.236 | 11.694 | 0.976 | 137 / 12,719 / 137 |
| ticketBalance | 일반 회원(약 5건) | 0.018 | 11.674 | 0.018 | 8 / 12,719 / 8 |
| findAllWithRoom | 회원 10건 | 0.024 | 12.830 | 0.019 | 28 / 12,747 / 28 |
| findAllWithRoom | 회원 100건 | 0.087 | 12.432 | 0.064 | 247 / 12,963 / 247 |
| findAllWithRoom | 회원 10,000건 | 6.517 | 19.422 | 6.394 | 804 / 14,882 / 804 |
| findAllWithRoom | 일반 회원 | 0.025 | 13.252 | 0.024 | 23 / 12,742 / 23 |
| existsOverlapping | 회원 4종 모두 | 0.013~0.017 | 0.013~0.014 | 0.014 | 6~7 / 6~7 / 6~7 |
| countTaken | 방 1개 | 0.010 | 0.010 | 0.009 | 3 / 3 / 3 |
| seatCounts | 방 20개 | 0.313 | 0.314 | 0.312 | 1,615 / 1,615 / 1,615 |
| findRoomFacts | 방 1개(취소 포함) | 11.661 | 12.054 | 0.038 | 12,805 / 12,805 / 108 |

B에서 `ticketBalance`·`findAllWithRoom`은 `Parallel Seq Scan`(Gather)으로 바뀌었다. A·C의 계획은 같다(`idx_reservation_member`의 Bitmap Index Scan).

### 예약 10만 건 (예약 테이블 10MB)

| 쿼리 | 대상 | A 기준 | B 인덱스 뺌 | C `room_id` 추가 |
| --- | --- | ---: | ---: | ---: |
| ticketBalance | 회원 10건 | 0.013 | 2.188 | 0.013 |
| ticketBalance | 회원 5,000건 | 0.502 | 2.523 | 0.504 |
| findAllWithRoom | 회원 10건 | 0.020 | 0.628 | 0.021 |
| findAllWithRoom | 회원 5,000건 | 1.323 | 3.703 | 1.309 |
| findRoomFacts | 방 1개(취소 포함) | 2.069 | 2.075 | 0.035 |

규모가 10배 줄면 인덱스 없는 시간도 약 5배 줄지만(11.7ms → 2.2ms) 읽은 버퍼 수는 비례해서 줄어(12,719 → 1,324) 방향은 같다.

### 인덱스 크기(예약 100만 건)

| 인덱스 | 크기 |
| --- | ---: |
| `reservation_pkey` | 22MB |
| `uk_reservation_room_member` | 35MB |
| `idx_reservation_member` | 15MB |
| `idx_reservation_room`(후보) | 7.7MB |

## 쓰기 비용

같은 컨테이너(2코어·2GB), 같은 100만 건 데이터를 변형마다 복사한 DB에서 `pgbench`로 쟀다.

- 시나리오 3종(각각 트랜잭션 하나): 예약 INSERT(`ON CONFLICT DO NOTHING`), 취소 UPDATE(`status`, `cancel_reason`), 면접권 지급 UPDATE(`rewarded_at`). 대상 행은 무작위다.
- 클라이언트 2개, 클라이언트당 5,000 트랜잭션을 한 회차로 하고 11회차를 돌렸다. 첫 회차는 버린다. 회차 안에서 변형을 번갈아 돌려 시간에 따른 흔들림을 나눠 가진다. 회차마다 `CHECKPOINT`를 먼저 한다. `fsync`, `synchronous_commit`은 기본값(켜짐)이다.
- WAL은 실행 전후 `pg_current_wal_lsn()` 차이를 처리한 트랜잭션 수로 나눴다.
- 변형: A 현재(V1~V11), B A에 `idx_reservation_room (room_id)` 추가, C A에서 `idx_reservation_member` 제거.

```bash
python3 -I scripts/index-explain/write_run.py 10 5000 write_result.json   # 템플릿 DB tpl(예약 100만 건) 필요
```

중앙값 [최소–최대], 10회차.

| 시나리오 | 지표 | A 현재 | B `room_id` 추가 | C `member_id` 제거 |
| --- | --- | ---: | ---: | ---: |
| INSERT | 처리량(TPS) | 10,510 [8,764–10,966] | 10,135 [8,722–10,642] | 10,551 [8,470–11,310] |
| INSERT | 평균 지연(ms) | 0.191 | 0.198 | 0.190 |
| INSERT | WAL(바이트/건) | 6,591 | 7,544 (+14%) | 5,191 (−21%) |
| 취소 UPDATE | 처리량(TPS) | 11,702 [9,141–12,269] | 11,134 [8,786–12,076] | 11,806 [9,942–12,539] |
| 취소 UPDATE | 평균 지연(ms) | 0.171 | 0.179 | 0.170 |
| 취소 UPDATE | WAL(바이트/건) | 9,212 | 10,081 (+9%) | 7,818 (−15%) |
| 면접권 UPDATE | 처리량(TPS) | 13,775 [9,381–15,994] | 14,072 [12,568–14,901] | 13,824 [8,525–15,386] |
| 면접권 UPDATE | 평균 지연(ms) | 0.145 | 0.142 | 0.145 |
| 면접권 UPDATE | WAL(바이트/건) | 6,856 | 7,117 (+4%) | 6,421 (−6%) |

- 처리량: 회차 간 범위가 서로 겹친다. B가 A보다 느렸던 회차는 INSERT 7/10, 취소 8/10이고 중앙값 차이는 3.6%, 4.9%지만 변동 범위 안이다. 이 실험으로는 처리량 손실을 확인하지도, 부인하지도 못한다.
- WAL은 회차 간 범위가 좁고(예: INSERT A 6,322–6,858, B 7,150–7,912) 방향이 일관된다. 인덱스 하나가 쓰기 한 번에 약 0.3~1KB를 더 쓴다.
- 취소 UPDATE에서 인덱스 비용이 큰 것은 `status`가 부분 유니크 인덱스의 조건 컬럼이라 HOT 업데이트가 안 되기 때문으로 보인다. 확인하지는 않았다. 면접권 UPDATE는 `rewarded_at`이 어느 인덱스에도 없어서 영향이 작다.
- 인덱스 크기: 실험 뒤 `idx_reservation_room`은 15MB, `idx_reservation_member`는 16MB였다. 새로 만들었을 때 7.7MB였던 것이 무작위 INSERT 약 11만 건을 거치며 두 배가 됐다(페이지 분할로 보인다).

## 동작 검증과 한계

- 쓰기 측정은 단일 컨테이너에서 클라이언트 2개로 돌렸다. 동시 쓰기끼리의 잠금 경쟁, 앱과 DB 사이 왕복, 디스크가 느린 환경은 반영하지 않았다. 지연이 0.15~0.2ms로 매우 낮아 큰 차이가 드러나기 어려운 조건이다.
- WAL에는 `CHECKPOINT` 직후 처음 건드린 페이지의 전체 페이지 기록(FPI)이 많이 섞여 있다. 정상 운영에서는 이보다 작을 수 있다. 변형 간 차이의 방향을 보는 용도다.
- 취소·면접권 UPDATE는 무작위 대상 행에 이미 처리된 행이 섞여 0건 갱신이 일부 있다(취소는 약 8% 중복 추첨, 면접권은 이미 지급된 행 포함). 세 변형에 같은 비율로 들어가므로 비교에는 영향이 작지만 절댓값은 실제보다 낮게 나온다.
- `idx_reservation_member` 제거(C)는 쓰기가 가벼워지지만 위 읽기 결과에서 `ticketBalance`가 11ms 이상으로 느려진다. 쓰기만 보고 정하면 안 된다.
- `findRoomFacts`가 요청마다 불리는지, 몇 번 불리는지 호출 경로를 따라가 확인하지 않았다. 11.7ms가 문제인지는 호출 빈도에 달려 있다.
- 데이터는 균등하게 만들었다. 실제 서비스의 인기 방(예약이 몰리는 방)이나 시간대 분포는 반영하지 않았다.
- 예약 100만 건은 실험용 조건이며 실제 서비스 규모를 뜻하지 않는다. 이 규모에서 `ticketBalance`가 11.7ms인 것이 문제인지는 호출 빈도와 목표 응답 시간에 달려 있다.
- 같은 세션에서 10번 연속 돌려 캐시가 데워진 상태다. 차가운 캐시, 동시 요청, 앱과의 왕복은 반영하지 않았다.
- B의 최대값(예: 34~52ms)은 첫 병렬 워커 기동이나 다른 프로세스의 간섭으로 보이며 원인은 확인하지 않았다.
- 10만 건에서 `seatCounts`는 2.2ms로 100만 건(0.31ms)보다 느렸다. 인덱스 변형과 무관하게 같은 값이라 이 실험의 결론에는 영향이 없다. 계획 차이는 확인하지 않았다.
- 커버링 인덱스(`INCLUDE`)와 컬럼 순서 변경은 이번 범위에 넣지 않았다. `ticketBalance`는 지금도 4~8 버퍼로 충분히 가볍다.
- Docker Desktop VM 안의 리눅스에서 잰 상대 비교이고 운영 성능이 아니다.
