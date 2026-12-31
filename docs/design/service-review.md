# 서비스 평가 설계

담당: 노을 | 최종 갱신: 2026-12-31

## 개요

core가 회원의 서비스 평가(별점과 선택 한 줄 평)를 맡는다. 면접을 3회 마칠 때마다 결과를 확인하는 화면에서 평가를 받는다. 정책은 [`EVL-04`](../policy.md)다.

## 목표와 비목표

**목표**

- 제출한 평가를 저장한다
- 3회 전이거나 같은 구간에 이미 제출한 평가는 거절한다

**비목표**

- 평가 창을 띄울지 알려 주는 API. 프론트가 판단한다
- 건너뛰기 저장. 프론트 브라우저에만 남긴다
- 운영자 조회 API와 관리자 화면 ([RFC-0004](../rfc/0004-admin-page.md)에서 나중으로 미룸)
- 제출한 평가의 조회·수정·삭제
- 한 줄 평 금칙어 검사. 평가표와 같이 서버에는 아직 없다

## 서버별 역할

- core (Kotlin): 제출 검증과 저장
- realtime (Go): 관여하지 않는다
- 프론트: 창을 띄울 시점 판단, 건너뛰기 기억

## 노출 규칙

구간(`milestone`)은 참여 합계를 3으로 나눈 몫이다. 3회가 1, 6회가 2다. 프론트와 서버가 같은 식을 쓴다.

```
total     = intervieweeCount + interviewerCount    (결과 조회 응답)
milestone = total / 3                              (나머지는 버린다)
창을 띄움 = milestone >= 1 이고, 마지막으로 응답한 구간보다 크다
```

- 마지막으로 응답한 구간은 프론트가 `localStorage`에 회원별로 저장한다. 제출에 성공했을 때, 건너뛰기를 눌렀을 때, 409 `SERVICE_REVIEW_NOT_DUE`를 받았을 때 저장한다
- 결과를 열었을 때만 판단한다

| 참여 합계 | 저장된 구간 | 창 |
| --- | --- | --- |
| 2 | 없음 | 안 뜸 |
| 3 | 없음 | 뜸 |
| 4, 5 | 1 | 안 뜸 |
| 6 | 1 | 뜸 |
| 7 (창을 본 적 없음) | 없음 | 뜸 (구간 2로 한 번만) |

감수하는 것:

- 다른 기기로 접속하거나 저장소를 지우면, 건너뛰었거나 제출한 창이 다시 뜬다. 다시 제출하면 서버가 409로 거절한다
- 참여 횟수는 방 시작 50분 뒤에 올라간다([참여 횟수](participation-count.md)). 면접을 일찍 끝내고 결과를 바로 열면, 창은 다음에 결과를 열 때 뜬다
- 결과 화면은 면접자만 보므로, 면접관으로만 참여한 회원에게는 창이 뜨지 않는다

## 데이터

### `service_review` (Flyway V28)

```sql
CREATE TABLE service_review (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id  BIGINT      NOT NULL REFERENCES member (id),
    milestone  INT         NOT NULL,
    rating     SMALLINT    NOT NULL,
    comment    VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_service_review_member_milestone UNIQUE (member_id, milestone),
    CONSTRAINT ck_service_review_milestone CHECK (milestone >= 1),
    CONSTRAINT ck_service_review_rating CHECK (rating BETWEEN 1 AND 5)
);
```

- `comment`는 화면 글자 수 100자에 코드 포인트 여유를 둔 크기다(평가표와 같다)
- 제출한 평가만 저장한다. 건너뛰기는 행이 없다
- 탈퇴해도 행은 남긴다 (평가표와 같다)

## API

### `POST /api/v1/service-reviews`

```json
{ "rating": 4, "comment": "매칭이 편했어요" }
```

| 필드 | 규칙 |
| --- | --- |
| `rating` | 필수. 1~5 정수 |
| `comment` | 선택. 100글자 이내, 줄바꿈 불가. 비어 있거나 공백뿐이면 `null`로 본다. 글자 수는 평가표 한 줄 평과 같이 센다 |

- 성공은 201, 본문 없음. `milestone`은 서버가 참여 횟수로 계산하고 요청으로 받지 않는다
- 400 `INVALID_REQUEST`: `rating`이 없거나 범위 밖, 긴 `comment`
- 409 `SERVICE_REVIEW_NOT_DUE`: 참여 합계가 3회 전이거나, 지금 구간 이상의 평가를 이미 냈다
- 동시에 두 번 누르면 유니크 제약이 한 건만 남기고, 진 쪽도 409 `SERVICE_REVIEW_NOT_DUE`다. 잠금은 쓰지 않는다

### 권한

| 권한 | 허용 | 검사 |
| --- | --- | --- |
| `service-review:write` | `MEMBER` (본인 것만. URL과 본문에 회원 ID를 받지 않는다) | core |

구현할 때 [권한 설계](authz.md) 표와 `RoutePermissionTest`에도 넣는다.

## 관련 결정

- 별도 ADR 없음
