# 활동 레벨

담당: 노을 | 최종 갱신: 2026-12-19

정책 ONB-11. 저장하지 않고 면접 횟수로 계산한다.

- 응답: `GET /api/v1/members/me`(`activityLevel`, `interviewCount`), 면접자 서류 목록의 각 면접자, 결과 봉투. 모양은 `{current, name, next, interviewsToNext}`이고 최고 레벨이면 `next`·`interviewsToNext`는 null이다
- 기준: 3/8/15/30회에 2~5레벨 (`ActivityLevel.STARTS`)
- 면접 횟수: 시작 시각 + 50분이 지난 방에서 취소·노쇼가 아닌 예약 수(`RESERVED`·`ATTENDED`). 면접자·면접관 역할을 구분하지 않는다
- 개발 임시값
  - 레벨 이름은 "활동 레벨 1~5"다. 피그마 이름이 정해지면 `ActivityLevel.NAMES`만 바꾼다
  - 입장 확정(`ATTENDED`) 계약이 없어 `RESERVED`도 센다. 계약이 생기면 `ActivityService.COUNTED`를 `ATTENDED`로 좁힌다
