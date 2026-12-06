# 서류를 쓰는 트랜잭션은 회원 행을 FOR SHARE로, 탈퇴는 FOR UPDATE로 잠근다

승인 | 2026-12-06 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

[ADR-0024](0024-member-erase-personal-data-on-withdrawal.md)는 탈퇴 트랜잭션에서 개인정보를 지운다. 서류(경험·경력, 이후 자기소개서·포트폴리오)도 개인정보라 탈퇴할 때 같은 트랜잭션에서 지운다 ([서류 설계](../design/resume.md)).

탈퇴는 `member` 행을 남기므로 `ON DELETE CASCADE`로 서류를 지울 수 없다. 탈퇴 트랜잭션이 `DELETE FROM experience WHERE member_id = ?`를 직접 실행한다. 이 DELETE는 실행하는 순간 커밋되어 보이는 행만 지운다. 그래서 등록이 아래 순서로 겹치면 탈퇴한 회원의 서류가 남는다.

| 시각 | 등록 (회원 7) | 탈퇴 (회원 7) |
| --- | --- | --- |
| t1 | `SELECT status FROM member WHERE id = 7` → `ACTIVE` | |
| t2 | | `status = WITHDRAWN`, 개인정보 NULL, `DELETE FROM experience WHERE member_id = 7` → 0행, 커밋 |
| t3 | `INSERT INTO experience (member_id, ...) VALUES (7, ...)`, 커밋 | |

결과: `member 7 = WITHDRAWN`인데 `experience` 101(member_id 7)이 남는다. 새로 생길 행은 t2에 아직 없어서 탈퇴가 그 행을 잠그거나 지울 수 없다.

## 결정

두 트랜잭션이 모두 건드리는, 이미 있는 행인 `member` 행을 잠가 순서를 정한다.

- 탈퇴: 트랜잭션 맨 앞에서 `SELECT ... FROM member WHERE id = ? FOR UPDATE`. 이 잠금은 새로 정하는 것이 아니다. 회원 기본 프로필 API(#35)부터 `MemberService.lockForWithdrawal`이 이미 건다. 이 ADR은 그 잠금 뒤에 서류 삭제를 더하고, 서류 쪽이 같은 행을 `FOR SHARE`로 잡게 한다
- 서류 등록·수정·삭제: 트랜잭션 맨 앞에서 `SELECT status FROM member WHERE id = ? FOR SHARE`. `WITHDRAWN`이면 401 `INVALID_TOKEN`으로 끝내고 아무것도 쓰지 않는다
- 잠그는 순서는 항상 「회원 행 → 서류 행」이다
- 자기소개서(#64)와 포트폴리오(#65)도 같은 규칙을 따른다

```
등록                                         탈퇴
BEGIN                                        BEGIN
SELECT status ... WHERE id = 7 FOR SHARE     SELECT ... WHERE id = 7 FOR UPDATE
INSERT INTO experience ...                   UPDATE member ... (개인정보 NULL)
COMMIT                                       DELETE FROM refresh_token ...
                                             DELETE FROM experience WHERE member_id = 7
                                             COMMIT
```

## 이유

### 왜 두 잠금을 다르게 쓰나

같은 행에 대해 먼저 잡은 잠금과 나중에 요청한 잠금의 관계는 이렇다 (PostgreSQL).

| 먼저 잡은 쪽 \ 나중에 요청 | `FOR SHARE` | `FOR UPDATE`, `UPDATE` |
| --- | --- | --- |
| `FOR SHARE` | 통과 | 기다림 |
| `FOR UPDATE` | 기다림 | 기다림 |

- 등록은 회원 행을 읽기만 한다. 필요한 것은 「내 INSERT가 커밋될 때까지 `status`가 바뀌지 않는 것」이라 `FOR SHARE`면 된다
- 탈퇴는 회원 행을 바꾼다. 바꿀 행은 처음부터 `FOR UPDATE`로 잡는다. `FOR SHARE`로 잡았다가 UPDATE로 올리면, 같은 회원의 탈퇴 두 개(두 기기)가 서로의 `FOR SHARE`를 기다려 교착이 난다 (아래 「버린 대안」)

그러면 등록과 탈퇴는 서로 기다리고, 등록끼리는 기다리지 않는다.

| 먼저 잠근 쪽 | 진행 | 결과 |
| --- | --- | --- |
| 등록 | 탈퇴가 등록 커밋까지 기다림 → 탈퇴의 DELETE가 새 행을 봄 | 새 서류까지 지워진다 |
| 탈퇴 | 등록이 탈퇴 커밋까지 기다림 → 풀린 `FOR SHARE`는 커밋된 최신 행을 읽어 `WITHDRAWN`을 봄 | 401, INSERT하지 않는다 |
| 등록과 등록 | 둘 다 `FOR SHARE`라 함께 진행 | 경험 카드 여러 장을 동시에 저장해도 줄을 서지 않는다 |

### 버린 대안

| 대안 | 버린 이유 |
| --- | --- |
| 잠금 없이 `status`만 확인 | 위 「상황」의 순서로 탈퇴 회원의 서류가 남는다 |
| 탈퇴도 `FOR SHARE` | 등록과의 경합은 막는다. 탈퇴의 `UPDATE member`가 등록의 `FOR SHARE`를 기다리므로 DELETE가 새 서류를 본다. 하지만 같은 회원의 탈퇴 두 개가 동시에 오면 둘 다 `FOR SHARE`를 잡은 채 UPDATE에서 서로를 기다려 PostgreSQL이 한쪽을 `deadlock detected`로 실패시킨다 (로컬 PostgreSQL 17에서 재현) |
| 등록도 `FOR UPDATE` | 결과는 맞다. 하지만 회원 행을 바꾸지 않는 등록끼리 한 줄로 서서, 카드 여러 장을 동시에 저장할 때 하나씩 처리된다 |
| 조건부 INSERT (`INSERT ... SELECT ... FROM member WHERE id = ? AND status <> 'WITHDRAWN'`) | [ADR-0026](0026-member-change-avatar-by-conditional-update.md)이 프로필 변경에 쓴 방식이지만 여기서는 막지 못한다. INSERT가 읽는 `member` 행은 탈퇴가 아직 커밋하지 않아 `ACTIVE`이고, 탈퇴의 DELETE는 커밋 전인 새 행을 보지 못한다. 기존 행을 고치는 UPDATE와 달리 INSERT는 기다릴 행 잠금이 없다 |
| 트랜잭션을 SERIALIZABLE로 | 충돌한 한쪽을 DB가 실패시켜 재시도 로직이 필요하다 ([ADR-0027](0027-auth-lock-member-before-login-issue.md)에서 같은 이유로 버림) |
| 탈퇴 회원의 서류를 배치로 뒤늦게 지우기 | 지워질 때까지 개인정보가 남는다. ADR-0024의 「즉시 삭제」와 맞지 않는다 |

### 수정·삭제도 잠그는 이유

수정·삭제는 이미 있는 서류 행을 바꾸므로, 잠금이 없어도 탈퇴 뒤에 서류를 되살리지는 못한다. 탈퇴의 DELETE와 같은 서류 행에서 행 잠금으로 줄을 서고, 탈퇴가 먼저 지우면 UPDATE는 0행이 된다. 그래도 같은 잠금을 거는 이유는 두 가지다.

- 「서류를 쓰는 트랜잭션은 맨 앞에서 회원 행을 `FOR SHARE`로 잡는다」는 규칙 하나로 두어, 서류 종류가 늘어나도 빠뜨리지 않게 한다
- 탈퇴와 겹친 수정이 404가 아니라 다른 회원 API와 같은 401 `INVALID_TOKEN`을 받는다

### 교착이 없는 이유

등록·수정·삭제와 탈퇴, 그리고 ADR-0027의 로그인까지 모두 회원 행을 먼저 잠그고, 그 뒤에 서류나 토큰 행을 만진다. 잠그는 순서가 같으므로 「A는 X를 잡고 Y를 기다리고, B는 Y를 잡고 X를 기다리는」 상황이 생기지 않는다.

## 결과

- 얻는 것:
  - 어떤 순서로 겹쳐도 탈퇴한 회원의 서류가 남지 않는다
  - 같은 회원의 서류 저장끼리는 서로 기다리지 않는다
  - 서류 종류가 늘어도 같은 한 줄(회원 행 `FOR SHARE`)로 탈퇴와의 순서를 지킨다
- 감수하는 것:
  - 서류를 쓸 때마다 쿼리 1번이 더해진다. ADR-0027 실험에서 회원 행 잠금 한 번은 로컬 약 0.3ms였다
  - 탈퇴가 진행되는 동안 그 회원의 서류 저장은 탈퇴 커밋까지 기다린 뒤 401을 받는다
  - 새 서류 테이블이나 서류를 쓰는 새 경로를 만들 때 이 잠금을 빠뜨리면 같은 문제가 다시 생긴다. 등록과 탈퇴의 경합 테스트를 서류 종류마다 둔다
