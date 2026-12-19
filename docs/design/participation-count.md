# 참여 횟수

담당: 노을 | 최종 갱신: 2026-12-19

정책 `MEM-07`, `MEM-08`. 활동 레벨은 폐지했고, 면접자로 참여한 횟수와 면접관으로 참여한 횟수를 따로 센다. 저장하지 않고 예약 행에서 계산한다. 마이그레이션은 없다.

- 응답: 아래 세 곳에 `intervieweeCount`(면접자 참여 횟수)와 `interviewerCount`(면접관 참여 횟수)를 내려준다. 두 값은 항상 0 이상의 정수다
  - `GET /api/v1/members/me`: 내 횟수. 이전의 `activityLevel`과 `interviewCount`는 없앴다
  - 면접자 서류 목록: 면접관이 보는 각 면접자의 횟수 (`MEM-07`: 다른 회원에게는 닉네임, 아바타, 경력 구분, 참여 횟수만 공개한다)
  - 결과 봉투: 결과를 받는 면접자 본인의 횟수
- 횟수: 시작 시각 + 50분이 지난 방에서 취소·노쇼가 아닌 예약 수(`RESERVED`·`ATTENDED`)를 예약한 역할(`INTERVIEWEE`, `INTERVIEWER`)별로 센다. 쿼리는 `ReservationRepository.countEndedInterviews`에서 회원·역할별로 한 번에 센다
- 탈퇴한 회원은 응답에 나오지 않는다. 취소된 방의 예약은 `CANCELED`라서 세지 않는다
- 개발 임시값
  - 입장 확정(`ATTENDED`) 계약이 없어 `RESERVED`도 센다. 계약이 생기면 `ParticipationService.COUNTED`를 `ATTENDED`로 좁힌다
  - `MEM-08`은 5분 이상 중도 이탈(`INT-11`)도 세지 않는다. 예약 상태에 이를 구분할 값이 없어 지금은 센다. 위 `ATTENDED` 계약과 함께 realtime이 core에 중도 이탈을 알려 주는 계약이 생기면 뺀다
