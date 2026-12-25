# 자유방은 `starts_at`을 비우고 시작한 시각을 `started_at`에 저장한다

승인 | 2026-12-25 | 관련 RFC: [rfc/0005-reservation-demo-room.md](../rfc/0005-reservation-demo-room.md)

## 상황

시연용 자유방(`RSV-12`)은 예약 시각 없이 운영자가 직접 시작한다. 방 상태, 예약 마감, 노쇼 확정, 알림, 평가 마감은 모두 `interview_room.starts_at`으로 계산한다([ADR-0039](0039-reservation-derive-room-status-from-time.md)).

## 결정

- 운영 방식을 `schedule_type`(`REGULAR`, `ON_DEMAND`)에 저장한다. 자유방의 `starts_at`은 `NULL`이고, 운영자가 시작하면 `started_at`에 시각을 저장한다. 제약 `ck_interview_room_schedule_times`로 두 방식의 시각이 섞이지 않게 한다
- 자유방의 상태는 ADR-0039와 달리 `started_at`과 `finished_at`으로 계산한다. 정규방은 그대로다
- 자유방의 미출석은 `FinishInterview`를 받은 트랜잭션에서 확정하고, 보고가 없으면 스케줄러가 확정한다. [ADR-0055](0055-reservation-core-confirms-no-show-by-time.md)의 "확정은 스케줄러 한 곳"은 정규방에만 적용한다

## 이유

- 예약 마감, 인원 검사, 노쇼, 시각 알림의 조회가 `starts_at`을 비교하므로 `NULL`인 자유방은 저절로 빠진다
- `9999-12-31` 같은 센티널 시각을 저장하면 정렬과 마감 계산이 오류 없이 틀린 값을 낸다
- 자유방 테이블을 따로 만들면 `interview_room.id`를 참조하는 예약, 질문, 평가, 감사 로그를 모두 복제해야 한다
- `room_type`에 값을 더하면 면접 유형과 운영 방식이 한 컬럼에 섞인다
- 자유방 미출석에는 경고가 없어 두 곳에서 확정해도 경고가 두 번 쌓이지 않는다. 종료 즉시 확정해야 불참 면접관을 기다리지 않고 결과가 열린다

## 결과

- 얻는 것: 정규방의 스케줄러와 조회를 거의 바꾸지 않는다
- 감수하는 것: `starts_at`을 읽는 코드는 `NULL`을 처리해야 한다. 이전 버전의 core는 자유방을 읽지 못해 되돌리려면 SQL이 필요하다([DEPLOY.md](../../DEPLOY.md) "새 버전 배포")
