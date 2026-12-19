# 실시간 질문은 core에 저장한 뒤 공유한다

승인 | 2026-12-19 | 관련 RFC: [rfc/0002-interview-policy-alignment.md](../rfc/0002-interview-policy-alignment.md)

## 상황

결과 화면의 "내가 받은 질문"(`EVL-03`)과 질문별 답변 녹음(`INT-14`)에는 질문마다 식별자가 필요하다. [ADR-0029](0029-interview-share-question-in-state.md)는 `questionId`를 받지 않고 지금 질문을 메모리에만 두었다. RFC-0002는 core의 `CreateInterviewQuestion`으로 저장하고 `questionId`를 공유하도록 정했다. 또 정책에 없는 대기실 준비 토글(`room.setReady`)이 남아 있었다.

## 결정

1. **저장한 뒤 공유한다.** `interview.askQuestion`을 받으면 core에 저장하고, 발급받은 `questionId`를 담아 `interview.state`를 보낸다. 저장에 실패하면 공유하지 않고 출제자에게 `UNAVAILABLE`(문구 오류는 `INVALID_MESSAGE`)을 보낸다.
2. **방에서 한 번에 하나만 저장한다.** 저장 중에 온 다음 질문은 `FAILED_PRECONDITION`(`question-pending`)으로 거절한다.
3. **저장 함수는 동기 함수다.** `interview.Options.SaveQuestion`을 면접 진행 방이 고루틴에서 부르고, 결과를 자기 작업 큐에 넣는다.
4. **시연방은 저장하지 않는다.** `questionId` 없이 공유한다.
5. **`room.setReady`와 `participants[].ready`를 지운다.**

## 이유

- **저장 전에 먼저 보여 주지 않는다**: 면접자의 녹음은 `questionId`를 기준으로 시작하므로, ID 없이 보냈다가 나중에 붙이면 클라이언트가 같은 질문을 두 번 처리해야 한다.
- **저장 중 거절**: 마지막 요청만 적용하면 버린 질문이 결과 화면에 남고, 응답 순서대로 적용하면 화면과 녹음 대상이 이전 질문으로 돌아갈 수 있다.
- **동기 함수**: 완료 콜백은 정확히 한 번 불러야 하는 계약이 생긴다. 결과를 받는 core 호출은 `room`의 출석 기록처럼 동기 호출을 고루틴에서 부른다.
- **시연방 제외**: 시연방은 core에 아무것도 보고하지 않는다([ADR-0053](0053-room-five-minute-grace-dropout-and-finish.md)).

## 결과

- 얻는 것: 화면에 보이는 질문마다 core의 `questionId`가 있어 녹음과 결과 화면을 잇는다.
- 감수하는 것:
  - 질문 전환이 core 응답을 기다리고, core 장애 중에는 질문을 낼 수 없다.
  - 저장됐지만 응답이 늦거나(`DEADLINE_EXCEEDED`) 그사이 면접이 끝나면 화면에 보이지 않은 질문이 남는다. 다시 보내면 새 `request_id`라 중복 저장된다.
  - 서버 종료 때 진행 중인 저장 호출을 기다리지 않는다.
