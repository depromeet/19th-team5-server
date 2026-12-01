# 아바타 변경은 조건부 UPDATE로 아바타 컬럼만 쓴다

승인 | 2026-11-30 | 관련 RFC: 없음

## 상황

처음에는 아바타 변경을 엔티티로 했다. 회원을 잠그지 않고 읽어 `avatarId`를 바꾸고, 커밋 때 dirty checking이 저장하게 했다. 최종 리뷰에서 이 경로가 다른 요청이 바꾼 값을 되돌린다는 지적이 나왔고, 테스트로 재현했다.

Hibernate는 `@DynamicUpdate`가 없으면 바뀐 필드가 하나여도 모든 컬럼을 쓴다.

```sql
UPDATE member
SET email = ?, password_hash = ?, status = ?, nickname = ?, avatar_id = ?,
    career_level = ?, warning_count = ?, role = ?, updated_at = ?
WHERE id = ?
```

| 순서 | 아바타 변경 | 비밀번호 변경 |
| --- | --- | --- |
| 1 | 잠금 없이 읽음 (`password_hash = H1`) | |
| 2 | | `FOR UPDATE`로 읽음. 아바타 쪽이 잠그지 않았으니 기다리지 않는다 |
| 3 | | `H2` 저장, 다른 기기 토큰 폐기, 커밋 |
| 4 | 위 UPDATE를 `password_hash = 'H1'`로 실행하고 커밋 | |

- 비밀번호 변경과 겹치면: `H1`이 돌아와 옛 비밀번호로 다시 로그인된다
- 탈퇴와 겹치면: `status = 'ACTIVE'`와 이메일·해시가 돌아와 탈퇴한 회원이 살아난다. ACTIVE면 이메일·해시가 있어야 한다는 `ck_member_credentials`도 만족해서 DB가 막지 못한다 (ADR-0024 위반)

재현 테스트(`MemberApiTest`)에서 고치기 전 결과:

- 비밀번호 쪽: `password_hash`가 옛 bcrypt 값
- 탈퇴 쪽: 응답 200, `status`가 ACTIVE

비밀번호 변경과 탈퇴는 회원 행을 `FOR UPDATE`로 읽고 해시를 다시 확인해서 서로 안전했다. 잠그지 않고 행 전체를 쓰는 경로는 아바타 변경 하나였다.

## 결정

아바타 변경은 아래 UPDATE 한 문장으로 아바타 컬럼만 쓴다.

```sql
UPDATE member SET avatar_id = ?, updated_at = ?
WHERE id = ? AND nickname IS NOT NULL AND status <> 'WITHDRAWN'
```

- 바뀐 행이 1이면 회원을 다시 읽어 응답한다
- 0이면 회원을 다시 읽어 원인을 가린다. 탈퇴면 401 `INVALID_TOKEN`, 온보딩 전이면 409 `NOT_ONBOARDED`
- `Member.changeAvatar` 메서드는 지운다. 엔티티로 아바타를 바꾸는 길을 남기지 않는다

## 이유

| 방법 | 비밀번호 되돌림 | 탈퇴 회원 부활 | 문제 |
| --- | --- | --- | --- |
| `@DynamicUpdate` | 막는다. `password_hash`를 쓰지 않는다 | 못 막는다 | 탈퇴 커밋 뒤 `avatar_id = 2`만 쓰면, 닉네임이 NULL인 행에 아바타만 생긴다. `ck_member_profile` 위반으로 500. 「지금도 바꿀 수 있는 상태인가」를 확인하지 않는다 |
| 행 잠금 (`findByIdForUpdate`로 읽고 엔티티로 저장) | 막는다 | 막는다. 잠근 뒤 읽으니 WITHDRAWN이 보여 401 | 아래 참고 |
| 조건부 UPDATE (선택) | 막는다. `avatar_id`만 쓴다 | 막는다. WHERE에서 걸려 0행 → 401 | 아래 참고 |

`@DynamicUpdate`는 다른 컬럼을 덮어쓰지 않게 할 뿐, 탈퇴 경합을 막지 못해서 뺐다.

행 잠금과 조건부 UPDATE는 둘 다 두 경합을 막는다. 쿼리 수도 같고(잠금은 `SELECT FOR UPDATE` + UPDATE, 조건부는 UPDATE + 응답용 SELECT), 기다리는 시간도 같다. 조건부 UPDATE도 쓰는 순간 그 행의 잠금을 잡기 때문이다. 그래서 정확성이 아니라 아래 이유로 골랐다.

- **이미 있는 방식이다.** 온보딩이 `WHERE nickname IS NULL` 조건부 UPDATE로 한 번만 저장한다 (ADR-0022). 「온보딩했고 탈퇴하지 않았다」는 같은 종류의 조건이라 같은 방식으로 쓴다
- **조건 확인과 쓰기가 한 문장이다.** READ COMMITTED에서 UPDATE는 잠긴 행을 기다린 뒤 최신 값으로 WHERE를 다시 확인한다. 그래서 「읽고 확인하고 쓴다」 세 단계를 트랜잭션으로 묶지 않아도 된다. 행 잠금 방식은 `@Transactional`이 빠지거나 잠그기 전에 같은 회원을 다른 메서드로 먼저 읽으면 깨진다. 먼저 읽은 엔티티가 1차 캐시에 남아, 잠금 쿼리 결과 대신 옛 값이 쓰인다. 묶음 폐기 문제에서 본 함정이다
- **자기 컬럼만 쓴다.** 행 잠금 방식은 여전히 모든 컬럼을 쓴다. 지금은 잠근 뒤 읽은 최신 값이라 괜찮지만, 같은 메서드에 다른 읽기가 끼면 다시 옛 값을 쓸 수 있다. 조건부 UPDATE는 구조상 `avatar_id`, `updated_at` 말고는 건드리지 못한다

## 결과

- 얻는 것: 아바타 변경이 비밀번호 변경·탈퇴의 결과를 되돌리지 못한다. 잠금 순서나 트랜잭션 경계를 따로 지킬 필요가 없다
- 감수하는 것
  - JPQL 벌크 UPDATE라 엔티티를 거치지 않는다. `updatedAt`을 직접 넣어야 하고, `@Modifying(clearAutomatically = true)`로 1차 캐시를 비워야 응답이 새 값을 읽는다. 엔티티 콜백(`@PreUpdate`)이 생겨도 이 경로에서는 돌지 않는다
  - 0행일 때 원인을 알려고 한 번 더 읽는다. 그 사이 상태가 또 바뀔 수 있지만, 탈퇴는 되돌릴 수 없고 온보딩 전 → 온보딩은 409 대신 다음 요청이 성공하는 정도라 문제 되지 않는다
  - 회원 행을 바꾸는 다른 경로는 이 결정이 지켜 주지 않는다. 앞으로 회원 행을 쓰는 코드는 둘 중 하나로 한다
    - 자기 컬럼만 쓰는 조건부 UPDATE. 예: 경고 횟수는 `SET warning_count = warning_count + 1`
    - `FOR UPDATE`로 먼저 잠그고 읽은 엔티티로 저장. 비밀번호 변경·탈퇴가 이 방식이다
