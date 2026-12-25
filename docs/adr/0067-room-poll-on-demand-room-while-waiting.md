# 자유방의 시작은 realtime이 대기실에서 `GetInterview`를 반복 조회해 안다

승인 | 2026-12-25 | 관련 RFC: [rfc/0005-reservation-demo-room.md](../rfc/0005-reservation-demo-room.md)

## 상황

자유방(`RSV-12`)은 참가자가 대기실에 있는 동안 운영자가 관리자 페이지에서 시작한다. 시작은 core에 저장되고, 면접 진행은 realtime이 맡는다. 대기실이 열린 채로 예약과 취소도 계속된다. [ADR-0030](0030-room-get-interview-over-grpc.md)은 방을 만들 때 `GetInterview`를 한 번만 부르고, 호출 방향은 realtime → core뿐이다.

## 결정

- 자유방이 `WAITING`이고 참가자가 있는 동안 realtime은 앞 응답을 처리하고 2초 뒤에 `GetInterview`를 다시 부른다. `start_time`이 오면 `SEATING`으로 넘어간다
- 응답의 예약자 목록으로 방의 목록을 바꾸고, 방이 취소됐으면 연결을 모두 닫는다
- 자유방에는 [ADR-0053](0053-room-five-minute-grace-dropout-and-finish.md)의 중도 이탈 확정과 한쪽 역할 0명 취소를 적용하지 않는다. `WAITING`에서 모두 나가면 출석자가 있어도 방을 지운다

## 이유

- 시작, 취소, 예약 변경을 한 경로로 받고, 한 번 실패해도 다음 조회에서 복구된다. 새 포트, 주소, 인증이 필요 없다
- core가 realtime에 알리는 방식(HTTP, gRPC)은 커밋 뒤 전송이 실패하거나 첫 조회와 겹치면 신호를 잃는다. 재시도가 필요하고 취소와 예약 변경도 따로 알려야 한다
- gRPC 스트리밍은 core에 스트림 관리와 재연결 처리를 새로 만들어야 한다
- 시작 전에는 끝나는 시각이 없어 빈 방을 남기면 계속 쌓인다

## 결과

- 얻는 것: 계약에 필드 하나(`schedule_type`)만 더한다
- 감수하는 것: 시작과 예약 변경이 2초 남짓 늦게 반영된다. 참가자가 있는 자유방마다 2초에 한 번 조회한다
