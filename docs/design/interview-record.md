# 면접 기록 설계

담당: 노을 | 최종 갱신: 2026-12-25

## 개요

마이페이지 「면접 기록」(시안 M-02)이 쓰는 목록 API다. 내가 출석한 면접을 최신순으로 주고, 줄마다 역할, 방 이름, 질문 수, 키워드 칩을 담는다. 저장하는 값이 없어 마이그레이션은 없고 예약·평가·실시간 질문 테이블을 읽는다. 상세 화면(M-02-1)은 기존 결과 봉투([평가 설계](evaluation.md))를 쓴다.

## 목표와 비목표

**목표**

- 면접 기록 한 화면을 API 한 번으로 그린다. 줄마다 결과 봉투를 따로 부르지 않는다(N+1 없음)
- 결과 봉투와 같은 공개 판정을 쓴다. 결과가 열리기 전에는 면접자가 받은 키워드를 주지 않는다

**비목표**

- 상세 화면의 질문 의도·모범 답변, 답변 녹음(재생 길이, 있음 여부). 녹음은 로컬 저장이라 서버에 값이 없어 응답에 넣지 않는다
- 페이지네이션. 기간(`months`)으로 범위를 줄인다

## 서버별 역할

- core (Kotlin): 목록 계산
- realtime (Go): 관여하지 않는다

## 흐름

`GET /api/v1/members/me/interview-records?months=3` (권한 `reservation:read`, 본인)

1. 내 `ATTENDED` 예약과 방을 한 쿼리로 읽고, 방 시작 시각(자유방은 만든 시각)이 `months`개월 안인 것만 남겨 그 시각의 최신순(같으면 예약 ID 역순)으로 놓는다
2. 그 예약 ID 묶음으로 세 번 더 읽는다: 평가표 키워드(받았거나 낸 것), 실시간 질문 수, 면접자 기록의 방별 면접관 목록(공개 판정용)
3. 줄마다 계산한다. 회원당·요청당 쿼리는 4번이고 줄 수와 무관하다

## API

| 항목 | 내용 |
| --- | --- |
| 쿼리 | `months`: 최근 몇 개월. 1~12, 기본 3. 범위 밖이거나 숫자가 아니면 400 `INVALID_REQUEST` |
| 응답 | 200 `{ "items": [{ reservationId, role, roomTitle, startsAt, scheduleType, startedAt, questionCount, resultOpen, keywords }] }` |

- `role`: `INTERVIEWEE`·`INTERVIEWER`. 화면의 "면접자로 참여"·"면접관으로 참여"
- `questionCount`: 면접자 기록은 내가 받은 실시간 질문 수, 면접관 기록은 내가 낸 질문 수
- `resultOpen`: 결과 봉투가 열렸는가(`EVL-03`, `ResultService.isOpen`). 면접관 기록은 내가 쓴 평가라 항상 `true`
- `keywords`: `{ code, label, type }`(결과 봉투 키워드와 같은 모양). 면접자 기록은 내가 받은 키워드, 면접관 기록은 내가 낸 키워드. 많이 나온 순서로 최대 3개, 같으면 좋았던 점 먼저·키워드 목록 순서, `NONE`은 뺀다. 면접자 기록이 `resultOpen=false`면 빈 배열이다
- 날짜별 묶음("26.11.16 (월) 19:00 · 4개")은 프론트가 `startsAt`(자유방은 `startedAt`)으로 묶는다. 서버는 평평한 목록을 준다
- 탈퇴한 면접관이 낸 평가표도 센다(`ACC-13`). 취소·노쇼 예약은 기록에 나오지 않는다

## 테스트

`reservation/InterviewRecordApiTest.kt` (실제 PostgreSQL): 401, 빈 목록, 출석만 최신순·3개월 필터(`months` 확장), 면접자 키워드·질문 수, 키워드 3개 상한·`NONE` 제외·횟수 순, 면접관 기록, 결과 공개 전 빈 키워드, 다른 회원 분리, `months` 범위 오류.

## 관련 결정

- [평가 설계](evaluation.md), [참여 횟수](participation-count.md)
