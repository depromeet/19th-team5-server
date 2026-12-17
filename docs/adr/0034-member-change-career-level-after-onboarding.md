# 경력 구분은 온보딩 뒤에도 프로필 변경 API로 바꿀 수 있다

승인, 일부 대체됨 → [ADR-0047](0047-member-career-level-optional-in-onboarding.md) (「세 값이 모두 있어야 한다」는 이유가 사라졌다. null로 지우지 못하는 규칙은 그대로) | 2026-12-05 | 관련 RFC: 없음

## 상황

[ADR-0022](0022-member-set-profile-once-in-onboarding.md)는 `PATCH /api/v1/members/me`가 아바타만 받게 했고, 경력 구분은 온보딩에서만 받았다. 그 뒤 정책 ONB-09가 「경력 구분은 온보딩 뒤에도 마이페이지에서 바꿀 수 있다」로 확정됐고, MVP 제공 범위에도 「아바타·경력 변경」이 들어갔다. ADR-0022의 「결과」에 적어 둔 경우(「마이페이지에서 경력을 고치게 되면 `PATCH`에 필드를 더한다」)가 실제로 생겼다.

## 결정

- `PATCH /api/v1/members/me`가 `avatarId`와 `careerLevel` 중 하나 이상을 받는다. 둘 다 보내도 된다
- 보낸 필드만 바꾼다. 값이 `null`이면 400 `INVALID_REQUEST`. 온보딩 뒤에는 세 프로필 값이 모두 있어야 하므로(`ck_member_profile`) 지울 수 없다
- `nickname`, 모르는 키, 빈 본문은 지금처럼 400. 닉네임은 계속 바꿀 수 없다 (ADR-0022 그대로)
- 저장은 [ADR-0026](0026-member-change-avatar-by-conditional-update.md)의 조건부 UPDATE 한 문장을 넓혀, 보낸 컬럼만 쓴다

```sql
UPDATE member
SET avatar_id    = COALESCE(:avatarId, avatar_id),
    career_level = COALESCE(:careerLevel, career_level),
    updated_at   = :now
WHERE id = :id AND nickname IS NOT NULL AND status <> 'WITHDRAWN'
```

- ADR-0022 중 「`PATCH`는 아바타만 받는다」만 이 결정으로 바뀐다. 온보딩 API, 닉네임 변경 불가, 세 값의 DB 제약은 그대로다

## 이유

| 방법 | 문제 |
| --- | --- |
| A. 기존 `PATCH /members/me`에 `careerLevel`을 더한다 (선택) | 없음. 리소스(내 프로필)가 같고, 부분 수정이라 merge-patch 의미와 맞는다 |
| B. `PATCH /members/me/career-level`을 따로 둔다 | 같은 리소스의 필드마다 API가 생긴다. 프론트가 아바타와 경력을 함께 바꿀 때 두 번 부르고, 하나만 성공하는 경우를 다뤄야 한다 |
| C. 온보딩 API를 다시 부를 수 있게 한다 | 온보딩은 「한 번만」이 API 모양에 드러나는 것이 ADR-0022의 핵심이다. 닉네임도 다시 받게 된다 |

- 경합 처리를 새로 만들지 않는다. 한 문장 UPDATE라서 ADR-0026이 막는 두 경합(비밀번호 변경 되돌림, 탈퇴 회원 부활)을 경력 변경도 똑같이 막는다. 쓰는 컬럼은 `avatar_id`, `career_level`, `updated_at`뿐이다
- `COALESCE`로 보내지 않은 필드를 그대로 두면 필드 조합마다 쿼리를 나누지 않아도 된다. `null`을 보낸 경우는 컨트롤러에서 400으로 끝나므로, 쿼리에 들어오는 `null`은 항상 「보내지 않음」이다

## 결과

- 얻는 것: 정책 ONB-09와 API가 맞는다. 아바타와 경력을 한 요청으로 바꿀 수 있고, 기존 동시성 보장이 그대로 이어진다
- 감수하는 것
  - `careerLevel`이 바뀌면 그 전에 이 값을 읽은 화면(예: 면접관이 열어 둔 서류 화면)은 다음 조회 때 새 값을 본다. 바뀐 이력은 남기지 않는다
  - 쿼리에서 `null`은 「바꾸지 않음」이라는 약속이 컨트롤러 검사에 기댄다. 서비스 메서드를 다른 곳에서 부를 때도 `null`을 「지움」으로 쓸 수 없다
