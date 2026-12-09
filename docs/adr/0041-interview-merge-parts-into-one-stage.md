# 면접 진행의 1·2·3부를 `INTERVIEWING` 단계 하나로 합친다

승인 | 2026-12-10 | 관련 RFC: 없음

## 상황

[ADR-0028](0028-interview-manage-stage-in-memory.md)은 면접 진행을 `WAITING` → `SEATING` → `COMMON` → `CUSTOM` → `FREE` → `FINISHED`로 정하고, 면접관이 `interview.advanceStage`로 2부를 건너뛰거나 3부에서 면접을 마치게 했다. [ADR-0029](0029-interview-share-question-in-state.md)는 `COMMON`, `CUSTOM`, `FREE`에서 질문을 내게 했다.

그 뒤로 정책과 계약이 바뀌었다.

- 면접을 1·2·3부로 나누지 않는다. 새 진행 순서, 면접관의 진행 제어 방식, 조기 종료는 아직 정하지 않았다([권한 설계](../design/authz.md)의 입력 정책).
- #82에서 `GetInterview`가 1·2·3부 길이 대신 면접 전체 길이 `duration` 하나를 준다. `duration`은 착석이 시작되는 `start_time`부터 센다([RFC-0001](../rfc/0001-room-interview-grpc.md)).

실시간 서버의 단계와 `interview.*` 메시지를 이 정책과 계약에 맞춰야 한다.

## 결정

- 진행 단계는 `WAITING` → `SEATING` → `INTERVIEWING` → `FINISHED`다.
- `INTERVIEWING`은 착석이 언제 끝났든 `start_time + duration`에 끝나고 `FINISHED`로 넘어간다.
- `interview.advanceStage`는 `INTERVIEWING`에서 `FINISHED`로 가는 조기 종료만 한다. `expectedStage`는 그대로 받는다.
- `interview.askQuestion`은 `INTERVIEWING`에서만 받는다.
- `interview.state`에서 `stageDurations`를 뺀다. 단계의 끝은 `stageEndTime`으로 알린다.
- ADR-0028에서 단계 목록, 수동 전이의 근거(2부 건너뛰기, 3부에서 마치기), 면접 끝 시각을 실제 진입 시각부터 세는 것, `stageDurations`를, ADR-0029에서 출제할 수 있는 단계를 이 ADR이 대체한다. 진행 상태를 메모리에 두는 것, `expectedStage`, 검증 순서, 질문을 `interview.state`로 공유하는 것은 그대로다.

## 이유

- 세 단계를 남기고 `duration`을 셋으로 나누는 대안은 버렸다. 정책이 없앤 구분을 서버가 임의의 비율로 다시 만들어 클라이언트에 보여 주게 된다.
- 단계 이름은 AIP-216을 따랐다. 스스로 다른 상태로 넘어가는 진행 중 상태는 "present participles (usually ending in `-ING`), such as `RUNNING`"으로 짓는다. 기존 `WAITING`, `SEATING`과도 꼴이 같다.
- 면접 끝 시각은 core와 맞췄다. core는 면접 종료를 `starts_at + 30분`으로 계산하고([ADR-0039](0039-reservation-derive-room-status-from-time.md), core의 `RoomStatus.INTERVIEW_LENGTH`와 `EvaluationPolicy.interviewEndsAt`), 평가표 마감도 면접 종료 5분 뒤로 센다([권한 설계](../design/authz.md)). 진입 시각부터 `duration - 60초`를 세면 전원이 일찍 앉은 방은 일찍, 늦게 연 방은 늦게 끝나 core의 종료 시각과 어긋난다.
- `stageDurations`는 뺐다. 끝 시각이 고정되면 `INTERVIEWING`의 길이는 방마다 달라지고, 남는 착석 60초는 클라이언트가 `stageEndTime - stageStartTime`으로 구할 수 있다. 원래 1·2·3부 길이를 미리 보여 주던 쓰임새도 없어졌다. 어차피 이번에 메시지가 바뀌므로 함께 빼서 호환성을 한 번만 깬다.
- 조기 종료 정책이 정해지지 않았으므로 `interview.advanceStage`를 남겼다. 3부에서 면접을 마치던 기능을 그대로 잇고, 메시지와 `expectedStage` 검증을 바꾸지 않아 클라이언트가 고칠 곳이 `stage` 값과 `stageDurations` 삭제에 그친다. 정책이 조기 종료를 막기로 하면 이 메시지를 없앤다.

## 결과

- 얻는 것: 정책, `GetInterview` 계약, 실시간 서버의 단계가 일치한다. 상태 머신과 타이머가 단순해진다.
- 감수하는 것:
  - `stage` 값이 바뀌고 `stageDurations`가 빠져 프론트엔드가 함께 고쳐야 한다. 대기실에서 착석 시간을 보여 주려면 클라이언트가 60초를 직접 갖는다.
  - 새 진행 순서가 정해지면 단계가 다시 바뀔 수 있다. 클라이언트는 이미 모르는 `stage` 값에도 멈추지 않게 처리하기로 했다([면접 진행 설계](../design/interview.md)).
  - 첫 입장이 시작 시각보다 늦은 방은 면접 시간이 그만큼 줄어든다. 정책이 "30분을 어디서부터 셀지"를 다르게 정하면 core와 함께 바뀐다.
