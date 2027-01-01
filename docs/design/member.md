# 회원 설계

담당: 노을 | 최종 갱신: 2026-12-24

## 개요

core의 `member` 모듈이 회원 프로필(닉네임, 아바타, 경력 구분)과 계정 상태를 관리한다. 비밀번호 변경과 탈퇴는 `auth`에 그 회원의 리프레시 토큰 폐기를 맡긴다. 회원가입과 로그인은 [인증/인가 설계](auth.md)가 다룬다.

입력으로 삼은 정책 (노션 「멤버 API 명세」, 피그마 온보딩·마이페이지): 가입 직후 온보딩에서 닉네임·아바타를 받고 경력 구분은 선택으로 받으며(MEM-01, MEM-06), 그 뒤에는 아바타와 경력 구분을 바꿀 수 있다(ONB-06, ONB-09). 닉네임은 바꿀 수 없다. 이 규칙을 API 모양으로 드러내는 방법은 [ADR-0022](../adr/0022-member-set-profile-once-in-onboarding.md), [ADR-0034](../adr/0034-member-change-career-level-after-onboarding.md), [ADR-0047](../adr/0047-member-career-level-optional-in-onboarding.md)가 정했다.

## 목표와 비목표

**목표**

- 동시에 온 요청이 서로의 변경을 덮어쓰지 않는다. 프로필 변경이 그 사이 커밋된 비밀번호 변경·탈퇴를 되돌리지 않는다 ([ADR-0026](../adr/0026-member-change-avatar-by-conditional-update.md))
- 비밀번호 변경이나 탈퇴가 커밋된 뒤에는 옛 비밀번호로 새 토큰이 발급되지 않는다 ([ADR-0027](../adr/0027-auth-lock-member-before-login-issue.md))
- 탈퇴하면 같은 트랜잭션에서 개인정보가 지워지고, 다른 경로로 되살아나지 않는다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md))
- 닉네임과 아바타가 함께 있거나 함께 없다는 것을 애플리케이션이 아니라 DB 제약이 지킨다. 반쯤 온보딩한 회원이 생기지 않는다. 경력 구분은 선택이라 이 짝에서 빠진다 ([ADR-0047](../adr/0047-member-career-level-optional-in-onboarding.md))
- 경력 구분의 기준(몇 년부터 어느 칸인지)이 바뀌어도 이미 저장된 값의 뜻이 바뀌지 않는다 ([ADR-0023](../adr/0023-member-name-career-level-by-range.md))
- 닉네임에 보이지 않는 문자(U+200B, U+3164)나 방향 제어 문자(U+202E)를 숨길 수 없다. 길이는 보이는 글자로 센다 ([ADR-0025](../adr/0025-member-nickname-allowlist-count-graphemes.md))
- 상대 참가자에게 보이는 회원 정보는 닉네임, 아바타, 경력 구분(입력 시), 면접 참여 횟수뿐이다(`MEM-07`). 이메일, 회원 ID는 노출하지 않는다 (인증/인가 설계 목표)

**비목표**

- 경험·경력, 자기소개서, 포트폴리오 PDF (피그마 A-05). [서류 설계](resume.md)가 다룬다
- 레벨, 면접 횟수, 면접권 수. 예약의 참석 기록과 면접권 내역이 있어야 계산할 수 있어서 예약 설계에서 `me` 응답에 붙인다
- 직군(`jobCategory`). 온보딩 화면에 없다. 면접방 개설 요청의 직군은 예약 설계에서 정한다
- 닉네임 변경
- 아바타 목록 API. 아바타는 2종이고 서버에 고정 목록으로 둔다

## 서버별 역할

- core (Kotlin)
  - `member`: 온보딩, 내 정보, 프로필 변경(아바타·경력), 비밀번호 변경, 탈퇴, 계정 상태
  - `auth`: 비밀번호 변경·탈퇴 때 그 회원의 리프레시 토큰을 전부 폐기하고, 비밀번호 변경 뒤 새 토큰을 발급한다
- realtime (Go): 회원 정보를 직접 보지 않는다. 참가자 표시 정보(닉네임, 아바타, 경력 구분, 참여 횟수)는 gRPC `GetInterview`로 받는다 ([면접방 설계](room.md))
- PostgreSQL: `member` 테이블에 프로필 컬럼을 더한다

## 데이터

`member` 테이블에 컬럼을 더한다 (Flyway V2).

| 컬럼 | 타입 | 비고 |
| --- | --- | --- |
| `nickname` | `VARCHAR(60)` NULL | 온보딩 전이면 NULL. 6자는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한(6자 × 글자당 10) |
| `avatar_id` | `SMALLINT` NULL | 온보딩 전이면 NULL. 1, 2 |
| `career_level` | `VARCHAR(20)` NULL | 선택 입력이라 온보딩 뒤에도 NULL일 수 있다. 아래 값 목록 |
| `warning_count` | `INT` NOT NULL DEFAULT 0 | 노쇼 경고 횟수 (아래 「노쇼 경고와 이용 제한」) |
| `restricted_until` | `TIMESTAMPTZ` NULL | 이용 제한이 풀리는 시각 (Flyway V18) |

V1 컬럼도 하나 바꾼다.

| 컬럼 | 바뀌는 것 | 이유 |
| --- | --- | --- |
| `email`, `password_hash` | NOT NULL → NULL 허용 | 탈퇴하면 지운다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md)) |

제약:

- `ck_member_credentials`: `status = 'WITHDRAWN'`이거나, `email`과 `password_hash`가 둘 다 NOT NULL
- `uk_member_email`은 그대로 둔다. PostgreSQL 유니크 제약은 NULL끼리 겹쳐도 통과하므로 탈퇴 회원이 여럿이어도 된다

- `ck_member_profile`: `nickname`과 `avatar_id`가 모두 NULL이거나 모두 NOT NULL (`V14`가 경력을 뺐다)
- `ck_member_career_level`: `career_level IN ('UNDER_1Y', 'Y1_TO_3', 'OVER_3Y')`
- `ck_member_avatar_id`: `avatar_id IN (1, 2)`
- `ck_member_warning_count`: `warning_count >= 0`
- `uk_member_nickname`: 닉네임은 회원끼리 겹치지 않는다. 대소문자가 다르면 다른 닉네임이다. NULL(온보딩 전, 탈퇴)은 여러 행이어도 된다 ([ADR-0070](../adr/0070-member-unique-nickname.md))

**노쇼 경고와 이용 제한** (`MEM-11`, [예약 설계](reservation.md) 「면접 수명 주기」)

- 노쇼와 5분 이상 중도 이탈마다 경고 1회. 2회가 되면 `restricted_until = 지금 + 7일`
- 제한은 저장하지 않고 `restricted_until > 지금`으로 계산한다(`Member.statusAt`). 해제 작업은 없고 `status` 컬럼은 바꾸지 않는다
- 제한 중의 경고는 기간을 늘리지 않는다. 풀린 뒤에는 1회부터 다시 센다(`warningCountAt`)
- 제한 중에는 예약과 개설 요청이 403 `MEMBER_RESTRICTED`다
- 운영자는 경고를 1회 취소하거나(`OPS-04`) 제한을 풀 수 있다(`OPS-05`). [관리자 설계](admin.md) 「회원」

**경력 구분 값**

| 값 | 화면 | 비고 |
| --- | --- | --- |
| `UNDER_1Y` | 신입 | |
| `Y1_TO_3` | 1~3년 | |
| `OVER_3Y` | 3년 이상 | |

- 서버는 사용자가 고른 칸만 저장하고 연차로 다시 계산하지 않는다
- 기준이 바뀌면 값을 고치지 않고 새 값을 더한다 ([ADR-0023](../adr/0023-member-name-career-level-by-range.md))

**아바타**: 서버 코드에 고정 목록(1, 2)으로 둔다. 이미지는 프론트가 ID로 그린다. 종류가 늘면 DB 제약과 코드 목록을 함께 고친다.

## 상태

회원은 두 축으로 움직인다. 프로필(온보딩 전/후)과 계정 상태(`status`)다.

```mermaid
stateDiagram-v2
    state "온보딩 전 (ACTIVE, 프로필 NULL)" as Fresh
    state "온보딩 완료 (ACTIVE)" as Active
    state "이용 제한 (RESTRICTED)" as Restricted
    state "탈퇴 (WITHDRAWN, 개인정보 NULL)" as Withdrawn

    [*] --> Fresh : 회원가입
    Fresh --> Active : 온보딩
    Active --> Restricted : 노쇼 경고 2회
    Restricted --> Active : 7일 경과
    Fresh --> Withdrawn : 탈퇴
    Active --> Withdrawn : 탈퇴
    Restricted --> Withdrawn : 탈퇴
    Withdrawn --> [*]
```

| 상태 | 내 정보 | 온보딩 | 프로필 변경 | 비밀번호 변경 | 탈퇴 | 로그인·재발급 |
| --- | --- | --- | --- | --- | --- | --- |
| 온보딩 전 | 200 (프로필 null) | 200 | 409 `NOT_ONBOARDED` | 200 | 204 | 된다 |
| 온보딩 완료 | 200 | 409 `ALREADY_ONBOARDED` | 200 | 200 | 204 | 된다 |
| 이용 제한 | 온보딩 완료와 같다 | 409 `ALREADY_ONBOARDED` | 200 | 200 | 204 | 된다. 예약만 막힌다 |
| 탈퇴 | 401 `INVALID_TOKEN` | 401 | 401 | 401 | 401 | 401 |

- 탈퇴는 되돌릴 수 없다. 같은 이메일로 가입하면 새 회원이다
- 이용 제한이 걸리고 풀리는 규칙은 예약 설계에서 정한다. 이 문서는 `RESTRICTED`를 회원 API에서 `ACTIVE`와 똑같이 다룬다는 것만 정한다

## 흐름

### 온보딩

```
1. 회원가입 → 로그인 상태 (auth)
2. 브라우저: GET /api/v1/members/me → nickname이 null이면 온보딩 화면
3. 브라우저 → core: POST /api/v1/members/me/onboarding { nickname, avatarId, careerLevel }
4. core: 값 검증 → 프로필이 비어 있을 때만 한 번에 저장 → 200 + 내 정보
```

- `nickname`과 `avatarId`는 필수다. 하나라도 빠지면 400 `INVALID_REQUEST`
- `careerLevel`은 선택이다. 빼거나 `null`로 보내면 경력 구분 없이 온보딩을 마치고(`careerLevel`이 `null`), 나중에 `PATCH /api/v1/members/me`로 정한다. 모르는 값은 400이다 (정책 `MEM-01`, `MEM-06`)
- 닉네임: 허용 목록에 있는 문자만, 보이는 글자로 1~6자 ([ADR-0025](../adr/0025-member-nickname-allowlist-count-graphemes.md))
  - 허용: 한글 완성형, 한글 자모(ㄱ~ㅣ), ASCII 영문·숫자·특수문자, 이모지(`Character.isExtendedPictographic` 또는 `isEmojiComponent`), 글자 사이 공백 1칸
  - 「차분한 수달」, 「ㅋㅋ」, 「노을!」, 「수달🦦」, 「👨‍👩‍👧」 통과. 앞뒤 공백, 연속 공백, 전각 공백, 탭, 빈 글자(U+3164), U+200B, U+202E, 한자는 400 `INVALID_REQUEST`. 앞뒤 공백은 지워 주지 않고 거절한다
  - 글자 수는 서버 `BreakIterator`, 프론트 `Intl.Segmenter`로 센다. 「👨‍👩‍👧」는 1자다. 프론트가 `.length`로 세면 「수달🦦」이 4자로 보인다
  - 보이는 글자 하나는 코드 포인트 10개 이하. ZWJ로 이모지를 끝없이 이어 「1자」로 만드는 것을 막는다
  - ZWJ, U+FE0F, 태그 문자(U+E0020~E007F), 키캡(U+20E3) 같은 이모지 조합 문자는 이모지로 시작하는 글자 안에서만 받는다. 「노」 뒤에 붙이면 보이지 않는 문자가 되므로 거절한다
- 「랜덤으로 뽑기」는 프론트가 만든다. 서버는 받은 닉네임을 같은 규칙으로 검사할 뿐이다
- 이미 온보딩한 회원이면 409 `ALREADY_ONBOARDED`. 값이 같아도 409다
- 다른 회원이 쓰는 닉네임이면 409 `DUPLICATE_NICKNAME`. 미리 조회하지 않고 `uk_member_nickname` 위반으로 판정해, 동시에 보내도 한 회원만 가진다
- 동시에 두 번 보내도 한 번만 저장한다. 저장은 `UPDATE member SET ... WHERE id = ? AND nickname IS NULL AND status <> 'WITHDRAWN'`이고, 바뀐 행이 0이면 다시 읽어 탈퇴면 401 `INVALID_TOKEN`, 아니면 409
- 온보딩 전 회원이 다른 API(예약 등)를 쓸 수 있는지는 예약 설계에서 정한다 (예약 명세 논의 10)

### 내 정보

- 탈퇴하지 않은 회원의 이메일, 프로필, 역할, 상태, 경고 횟수, 가입 시각을 준다
- 온보딩 전이면 프로필 세 값이 null이다. 프론트는 `nickname`이 null인 것으로 온보딩 화면을 띄운다. 온보딩 뒤에도 `careerLevel`은 null일 수 있다(경력 구분 미입력)
- 면접자로 가장 많이 받은 키워드를 `topKeywords`로 준다(최대 5개, 받은 횟수 순, 없으면 빈 배열). 계산 방법은 [평가 설계](evaluation.md)의 「내가 받은 키워드」
- 탈퇴 회원의 액세스 토큰(최대 31분 유효)으로 부르면 401 `INVALID_TOKEN`. 블랙리스트를 두지 않으므로 토큰 검증은 통과하지만 회원 조회에서 막는다 ([ADR-0005](../adr/0005-auth-logout-without-blacklist.md))

### 프로필 변경 (아바타·경력)

- `PATCH /api/v1/members/me`는 `avatarId`와 `careerLevel` 중 하나 이상을 받는다. 보낸 필드만 바뀐다 ([ADR-0034](../adr/0034-member-change-career-level-after-onboarding.md))
- `nickname`, 모르는 키, 빈 본문 `{}`, 값이 `null`인 필드가 오면 400 `INVALID_REQUEST`. 닉네임은 바꿀 수 없고, 온보딩 뒤 프로필 값은 지울 수 없다
- 온보딩 전이면 409 `NOT_ONBOARDED`. 닉네임과 아바타가 함께 있다는 제약을 지키기 위해서다. 경력 구분을 비워 온보딩한 회원은 이 API로 처음 정할 수 있다 ([ADR-0047](../adr/0047-member-career-level-optional-in-onboarding.md))
- 저장은 아래 한 문장으로 보낸 컬럼만 쓴다. 바뀐 행이 0이면 다시 읽어 탈퇴면 401, 아니면 409

  ```sql
  UPDATE member SET avatar_id = COALESCE(?, avatar_id), career_level = COALESCE(?, career_level), updated_at = ?
  WHERE id = ? AND nickname IS NOT NULL AND status <> 'WITHDRAWN'
  ```

  - 다시 읽을 때는 온보딩돼 있을 수 있다. UPDATE와 다시 읽기 사이에 온보딩이 커밋된 경우다. 409를 주고, 다시 보내면 성공한다
  - 엔티티를 읽고 고쳐 저장하면 Hibernate가 모든 컬럼을 읽은 값으로 다시 쓴다. 읽은 뒤 쓰기 전에 비밀번호 변경이나 탈퇴가 커밋되면 옛 해시와 `ACTIVE`가 되돌아온다. 잠금 없이 이 경로를 없애려고 조건부 UPDATE를 쓴다 ([ADR-0026](../adr/0026-member-change-avatar-by-conditional-update.md))

### 비밀번호 변경

```
1. 브라우저 → core: PATCH /api/v1/members/me/password { currentPassword, newPassword }
2. core: currentPassword 확인 → newPassword 규칙 확인 → 새 해시 저장
3. core(auth): 그 회원의 리프레시 토큰 전부 폐기(PASSWORD_CHANGED) → 새 로그인 묶음으로 토큰 발급
4. core → 브라우저: 200 + 새 리프레시 쿠키 + 토큰 응답
```

- 다른 기기는 리프레시 토큰이 폐기돼 다음 재발급 때 로그아웃된다. 이미 받은 액세스 토큰은 만료까지 유효하다 (ADR-0005)
- 현재 비밀번호가 틀리면 400 `PASSWORD_MISMATCH`. 401이 아닌 이유: 401은 프론트가 「재발급 후 재시도」나 「로그인 화면」으로 처리한다
- 새 비밀번호 규칙은 회원가입과 같다 (400 `INVALID_PASSWORD_FORMAT`). 현재 비밀번호와 같아도 막지 않는다
- 해싱은 트랜잭션 밖에서 한다 (회원가입과 같은 이유). 트랜잭션 안에서 회원 행을 잠근 뒤, 해시가 확인에 쓴 값 그대로인지 본다. 그 사이 다른 요청이 비밀번호를 바꿨으면 400 `PASSWORD_MISMATCH`로 본다
- 해시 저장과 리프레시 토큰 폐기는 한 트랜잭션이다. 비밀번호만 바뀌고 옛 기기가 남거나, 그 반대가 생기지 않게 한다
- 다른 기기의 재발급과 몇 밀리초 안에 겹치면 그 기기의 새 토큰이 살아남을 수 있다. 막지 않는다 (아래 「알려진 한계: 재발급과 동시에 올 때」)
- 다른 기기의 로그인과 겹치는 경합은 막는다. 로그인도 토큰 발급 트랜잭션에서 회원 행을 잠그고 확인한 해시를 다시 본다. 비밀번호를 확인하는 사이 변경이 커밋됐으면 그 로그인은 401 `INVALID_CREDENTIALS`이고, 로그인이 먼저 커밋했으면 그 토큰은 폐기 대상에 들어간다 ([ADR-0027](../adr/0027-auth-lock-member-before-login-issue.md))

### 탈퇴

```
1. 브라우저 → core: DELETE /api/v1/members/me (본문 없음, 비밀번호 확인 없음)
2. core: 한 트랜잭션에서
   - member: status = WITHDRAWN, email·password_hash·nickname·avatar_id·career_level = NULL
   - 그 회원의 refresh_token, refresh_token_family 행 삭제
   - 그 회원의 서류(experience) 행 삭제 ([서류 설계](resume.md) 「등록·수정·삭제와 탈퇴의 순서」)
   - 그 회원의 개설 요청(room_request) 행 삭제 ([예약 설계](reservation.md) 「개설 요청」). 사유가 자유 입력이라 개인정보가 들어갈 수 있다
   - 그 회원을 대상으로 한 감사 로그의 사유 = NULL ([관리자 설계](admin.md) 「감사 로그」). 같은 이유다
3. core → 브라우저: 204 + 리프레시 쿠키 삭제
```

- 회원 행은 `FOR UPDATE`로 잠근다. 서류 쓰기는 회원 행을 `FOR SHARE`로 잡으므로, 탈퇴는 진행 중인 서류 쓰기가 커밋된 뒤에 서류를 지우고 그 뒤의 서류 쓰기는 `WITHDRAWN`을 보고 401로 끝난다. 탈퇴도 `FOR SHARE`로 잡으면 같은 회원의 탈퇴 요청 둘이 서로를 기다려 교착된다 ([ADR-0035](../adr/0035-resume-lock-member-row-before-writing-documents.md))
- 행은 남기고 개인정보만 즉시 지운다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md)). 남는 것은 `id`, `role`, `status`, `warning_count`, `created_at`, `updated_at`뿐이다. 예약·평가가 이 `id`를 참조해도 남의 기록이 바뀌지 않는다
- 이메일이 지워지므로 같은 이메일로 바로 다시 가입할 수 있다. 새 회원(새 `id`)이 되고 경고 횟수도 0부터다
- 이용 제한(`RESTRICTED`) 중에도 탈퇴할 수 있다. 탈퇴 후 재가입으로 제한을 피할 수 있지만 감수한다. 이메일 인증이 없어 새 이메일로 가입해도 똑같이 피할 수 있기 때문이다. 회피가 실제로 보이면 제한 중 탈퇴자의 이메일 HMAC만 제한 기간 동안 보관하는 방법을 넣는다 (ADR-0024)
- 탈퇴 회원은 로그인(이메일이 없어 401 `INVALID_CREDENTIALS`)과 재발급(토큰 행이 없어 401 `REFRESH_TOKEN_INVALID`)이 안 된다. 남은 액세스 토큰으로 회원 API를 부르면 401 `INVALID_TOKEN`
- 면접 중 탈퇴하면 이미 붙은 realtime 연결은 면접이 끝날 때까지 남는다 (인증/인가 설계 「WebSocket 연결」)
- 리프레시 토큰은 폐기 표시(`WITHDRAWN`)가 아니라 행을 지운다. 토큰 행도 그 회원의 접속 기록이라 남길 이유가 없다
- 다른 기기의 재발급과 몇 밀리초 안에 겹치면 탈퇴가 외래 키 에러(500)로 실패할 수 있다. 트랜잭션 전체가 롤백되므로 반쯤 탈퇴한 회원은 생기지 않고, 다시 누르면 된다 (아래 「알려진 한계: 재발급과 동시에 올 때」)

### 알려진 한계: 재발급과 동시에 올 때

비밀번호 변경·탈퇴(아래 W)는 그 회원의 토큰을 모두 폐기·삭제한다. 그 순간 다른 기기의 재발급(아래 R)이 새 토큰을 저장하면 W가 그 토큰을 놓친다. 이 경합은 막지 않는다.

회원 1번이 노트북(묶음 A, 토큰 10)과 폰(묶음 B, 토큰 20)에 로그인해 있을 때:

| 시각 | R (폰 재발급) | W (노트북 비밀번호 변경) |
| --- | --- | --- |
| t1 | 토큰 20 잠금 | |
| t2 | | `UPDATE refresh_token SET revoked_at = now() WHERE member_id = 1 AND revoked_at IS NULL` 시작. 이 시점에 보이는 10, 20이 대상 |
| t3 | 20 폐기(`ROTATED`), 토큰 30(묶음 B) 저장, 커밋 | |
| t4 | | 10 폐기. 20은 R 커밋 뒤 다시 확인해 이미 폐기돼 있어 건너뜀. **30은 대상이 아니어서 살아남는다** |

- 비밀번호 변경: 폰이 로그아웃되지 않는다. 폰을 공격자가 쥐고 있었다면 공격자가 계속 로그인돼 있다. 30은 묶음 B의 마지막 토큰이 만료될 때(로그인 + 14일)까지 쓸 수 있다
- 탈퇴: 30이 묶음 B를 참조해 묶음 삭제가 외래 키 에러로 실패한다. 탈퇴 트랜잭션 전체가 롤백되고 500이 나간다. 다시 누르면 성공한다

막지 않는 이유:

- 우연히 겹치려면 W가 토큰을 고르는 순간과 R의 저장이 몇 밀리초 안에 만나야 한다. 다른 기기의 재발급은 액세스 토큰 만료(30분)마다 한 번이다
- 막으려면 재발급이 토큰보다 회원 행을 먼저 잠가야 한다(재발급 `FOR SHARE`, W `FOR UPDATE`, 순서가 다르면 교착). 모든 재발급에 잠금 하나와 잠금 순서 규칙, 순서를 고정하는 동시성 테스트가 는다

다시 볼 때:

- 공격자는 재발급을 짧은 간격으로 계속 보내 겹칠 확률을 높일 수 있다. 「비밀번호를 바꿨는데 다른 기기가 로그인돼 있다」는 제보나, 비밀번호 변경 직후 `PASSWORD_CHANGED`가 아닌 살아 있는 토큰이 로그·DB에서 보이면 위 잠금을 넣는다
- 재사용 감지의 묶음 폐기(#33)도 같은 종류의 경합이다. #33을 고칠 때 함께 본다

## API

요청·응답 형식과 에러 코드는 노션 「멤버 API 명세」에서 관리한다. 이 문서의 결정(온보딩 API, `careerLevel`, `jobCategory` 제외, 새 에러 코드)에 맞춰 명세를 고친다. 둘이 다르면 이 문서의 결정을 따르고 명세를 고친다. 필드 이름은 기존 명세 것(`avatarId`, `warningCount`, `createdAt`)을 그대로 쓴다.

| Method | URL | 설명 | 성공 |
| --- | --- | --- | --- |
| GET | `/api/v1/members/me` | 내 정보 | 200 |
| POST | `/api/v1/members/me/onboarding` | 온보딩 (닉네임·아바타·경력, 한 번만) | 200 |
| PATCH | `/api/v1/members/me` | 프로필 변경 (아바타·경력) | 200 |
| PATCH | `/api/v1/members/me/password` | 비밀번호 변경 | 200 |
| DELETE | `/api/v1/members/me` | 탈퇴 | 204 |

- 모두 액세스 토큰이 필요하다
- 새 에러 코드: 400 `PASSWORD_MISMATCH`, 409 `ALREADY_ONBOARDED`, 409 `DUPLICATE_NICKNAME`, 409 `NOT_ONBOARDED`

## 보안과 개인정보

- 이메일은 본인의 `GET /api/v1/members/me`에서만 나간다. 다른 참가자에게는 닉네임, 아바타, 경력 구분(입력 시), 면접 참여 횟수만 보인다 (`MEM-07`, realtime은 `GetInterview`로 받는다)
- 회원 API는 모두 「내 것」만 다룬다. URL에 회원 ID를 받지 않고 액세스 토큰의 `sub`만 쓴다. 남의 회원 ID를 넣어 볼 자리가 없다
- 비밀번호 변경 API는 현재 비밀번호를 다시 확인한다. 회원 탈퇴는 비밀번호 확인 없이 처리한다
- 탈퇴하면 이메일, 비밀번호 해시, 프로필, 리프레시 토큰, 서류, 개설 요청을 즉시 지운다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md))
- 로그에는 회원 ID만 남긴다. 이메일, 닉네임, 비밀번호(틀린 것 포함)는 남기지 않는다
- 같은 닉네임은 막지만 대소문자나 닮은 글자만 다른 닉네임은 막지 않는다. 허용 목록 방식이라 보이지 않는 문자(U+200B, U+202E, U+3164 등)는 따로 막지 않아도 들어오지 못한다
- 닉네임에 `<`, `&`가 들어올 수 있다. 프론트는 닉네임을 HTML이 아닌 텍스트로 그린다

## 테스트

모든 테스트는 Testcontainers로 띄운 실제 PostgreSQL에서 돈다. 조건부 UPDATE, CHECK 제약, NULL 유니크 동작은 DB가 하는 일이라 가짜 DB로는 확인할 수 없다. 각 테스트 전에 `member`, `refresh_token`, `refresh_token_family`를 비운다.

| 종류 | 무엇을 보나 | 어떻게 | 파일 |
| --- | --- | --- | --- |
| 단위 | 닉네임 규칙 | 입력 문자열 → 통과/거절. DB 없이 돈다 | `member/domain/NicknamePolicyTest.kt` |
| 단위 | DB 잠금으로 순서를 만들 수 없는 경합 | 저장소를 가짜로 바꿔 「UPDATE 0행 → 그 사이 커밋 → 다시 읽기」 순서를 만든다 | `member/service/MemberServiceRaceTest.kt` |
| 스키마 | V2 제약 | JDBC로 제약을 어기는 행을 직접 넣어 실패하는지 본다 | `member/MemberSchemaTest.kt` |
| API | 5개 API의 상태 코드, 응답, DB에 남은 행 | MockMvc로 회원가입 → 액세스 토큰 → 회원 API 순서로 부른다 | `member/MemberApiTest.kt` |
| 동시성 | 온보딩 중복, 프로필 변경·로그인과 비밀번호 변경·탈퇴의 경합 | 스레드 여러 개를 한꺼번에 출발시킨다 / 다른 연결이 회원 행을 잠근 사이에 요청을 보낸다 | `member/MemberApiTest.kt` |

실행: `services/core`에서 `./gradlew test` (Docker 필요). 회원만 돌릴 때는 `./gradlew test --tests 'com.depromeet.core.member.*'`.

### 닉네임 규칙 (단위)

| 입력 | 결과 |
| --- | --- |
| `노을`, `차분한 수달`, `ㅋㅋ`, `노을!`, `<b>`, `수달🦦`, `👍🏽`, `🇰🇷`, `❤️`, `👩🏻‍❤️‍💋‍👨🏼`, `👨‍👩‍👧`×6 | 통과 |
| 빈 문자열, 공백만, `가나다라마바사`(7자), `👨‍👩‍👧`×7 | 거절 |
| ` 노을`, `노을 `, `차분한␣␣수달`, 전각 공백(U+3000), NBSP(U+00A0), 탭, 줄바꿈 | 거절 |
| U+3164(빈 글자), U+200B, U+202E, `á`(a + U+0301), `日本` | 거절 |
| `👨` 8개를 ZWJ로 이은 것 (보이는 글자 1자, 코드 포인트 15개) | 거절 |
| `노` 뒤에 ZWJ, U+FE0F, 태그 문자, 키캡(U+20E3)을 붙인 것 | 거절 |

### 스키마

| 넣는 행 | 결과 |
| --- | --- |
| 닉네임과 아바타 중 하나만 NULL | `ck_member_profile` 위반 |
| 닉네임·아바타만 있고 경력 NULL | 통과 (경력 구분은 선택) |
| `avatar_id = 3`, `career_level = 'NEW'`, `warning_count = -1` | 각 CHECK 위반 |
| `status = 'ACTIVE'`인데 `email` NULL | `ck_member_credentials` 위반 |
| `status = 'WITHDRAWN'`, `email` NULL인 행 두 개 | 통과 (`uk_member_email`은 NULL끼리 겹쳐도 된다) |
| 코드 포인트 61개짜리 닉네임 | 거절 (`VARCHAR(60)`) |

### API

| API | 경우 | 기대 |
| --- | --- | --- |
| 5개 API | 액세스 토큰 없음 | 401 `INVALID_TOKEN` |
| 내 정보 | 온보딩 전 / 후 | 200, 프로필 null / 값 있음 |
| 내 정보 | 받은 키워드 (`member/MemberTopKeywordsApiTest.kt`) | `topKeywords`: 없으면 빈 배열, 횟수 순, 최대 5개, 동률 순서, `NONE`·취소 예약 제외 |
| 온보딩 | 정상 | 200, DB에 세 값 저장 |
| 온보딩 | `careerLevel`을 빼거나 `null` | 200, `careerLevel`이 `null` |
| 온보딩 | 「ㅋㅋ」, 이모지 닉네임 | 200, 보낸 문자열 그대로 저장 |
| 온보딩 | 닉네임·아바타 빠짐, 닉네임 거절 입력, `avatarId: 3`, `careerLevel: "NEW"` | 400 `INVALID_REQUEST` |
| 온보딩 | 두 번째 요청 | 409 `ALREADY_ONBOARDED`, 첫 값 그대로 |
| 온보딩 | 다른 회원이 쓰는 닉네임 (동시 전송 포함) | 409 `DUPLICATE_NICKNAME`, 한 회원만 저장 |
| 온보딩 | 탈퇴한 회원의 닉네임 | 200 |
| 프로필 변경 | 아바타만 / 경력만 / 둘 다 | 200, 보낸 값만 바뀌고 나머지는 그대로 |
| 프로필 변경 | 경력 없이 온보딩한 회원이 경력을 보냄 | 200, 경력이 정해진다 |
| 프로필 변경 | 온보딩 전 | 409 `NOT_ONBOARDED` |
| 프로필 변경 | `Content-Type: application/merge-patch+json` | 200 (`application/json`과 같다) |
| 프로필 변경 | `nickname`이나 모르는 키가 같이 옴 | 400, DB 그대로 |
| 프로필 변경 | `avatarId`가 `3`, `null`, `"1"`, `1.5` / `careerLevel`이 `"SENIOR"`, `null`, `1` / 빈 본문 `{}` | 400 `INVALID_REQUEST`, DB 그대로 |
| 비밀번호 변경 | 정상 | 200, 새 액세스 토큰과 새 리프레시 쿠키, 다른 기기의 리프레시 토큰으로 재발급 401 (폐기 이유 `PASSWORD_CHANGED`) |
| 비밀번호 변경 | 바꾼 뒤 로그인 | 새 비밀번호 200, 옛 비밀번호 401 |
| 비밀번호 변경 | 현재 비밀번호 틀림, 72바이트 넘는 현재 비밀번호 | 400 `PASSWORD_MISMATCH` (500이 아니다) |
| 비밀번호 변경 | 새 비밀번호가 규칙 밖 | 400 `INVALID_PASSWORD_FORMAT` |
| 탈퇴 | 정상 | 204, 쿠키 삭제, `member` 개인정보 컬럼 모두 NULL, 토큰·묶음 행 0개 |
| 탈퇴 뒤 | 같은 액세스 토큰으로 5개 API | 모두 401 `INVALID_TOKEN` |
| 탈퇴 뒤 | 로그인 / 옛 리프레시 쿠키로 재발급 | 401 `INVALID_CREDENTIALS` / 401 `REFRESH_TOKEN_INVALID` |
| 탈퇴 뒤 | 같은 이메일로 회원가입 | 201, 새 `id`, 경고 0 |
| 이용 제한 회원 | 탈퇴 | 204 (제한 중에도 탈퇴할 수 있다) |

### 동시성

**온보딩 중복**: 스레드 8개가 같은 토큰으로 온보딩을 동시에 보낸다(`CountDownLatch`로 한꺼번에 출발). 200이 정확히 1개, 나머지는 409, DB에는 200을 받은 요청의 값이 있다.

**로그인과 비밀번호 변경·탈퇴** (ADR-0027): 같은 방법으로 회원 행을 잡은 채 로그인을 보낸다. 로그인은 비밀번호를 확인한 뒤 잠금에서 기다린다. 그 사이 해시를 바꾸거나 탈퇴 처리를 하고 커밋하면 로그인은 401 `INVALID_CREDENTIALS`이고, 살아 있는 리프레시 토큰·묶음 수가 늘지 않아야 한다. 옛 해시를 다시 저장하는 로그인(rehash)이 거절되지 않는 것은 `auth/AuthApiTest.kt`가 본다.

**온보딩과 탈퇴**: 회원 행을 잡은 채 온보딩을 보낸다. 온보딩의 조건부 UPDATE가 잠금을 기다리는 사이 탈퇴 처리를 커밋하면 401 `INVALID_TOKEN`이고 닉네임은 NULL로 남아야 한다.

**프로필 변경과 온보딩**: 프로필 UPDATE는 온보딩 전 행을 조건 불일치로 보고 잠금을 기다리지 않아, 잠금으로는 순서를 만들 수 없다. `MemberServiceRaceTest`가 「0행 → 다시 읽으니 온보딩됨」을 만들어 500이 아니라 409 `NOT_ONBOARDED`인지 본다.

**프로필 변경과 비밀번호 변경·탈퇴**: 다른 연결이 회원 행을 `FOR UPDATE`로 잡은 채 아바타 변경, 경력 변경을 각각 보낸다. 요청이 잠금에서 기다리는 동안 그 연결이 `password_hash`를 바꾸거나 탈퇴 처리를 하고 커밋한다. 바꾼 해시가 남고 보낸 값만 바뀌어야 한다(200). 탈퇴면 401이고 `WITHDRAWN`이 그대로여야 한다.

재발급과 비밀번호 변경·탈퇴의 경합은 막지 않으므로(「알려진 한계」) 테스트하지 않는다.

## 관련 결정

- [ADR-0022: 프로필은 온보딩 API에서 한 번만 정한다](../adr/0022-member-set-profile-once-in-onboarding.md)
- [ADR-0023: 경력 구분은 경계를 이름에 넣은 값으로 저장한다](../adr/0023-member-name-career-level-by-range.md)
- [ADR-0024: 탈퇴하면 회원 행은 남기고 개인정보를 즉시 지운다](../adr/0024-member-erase-personal-data-on-withdrawal.md)
- [ADR-0025: 닉네임은 허용 목록으로 받고 보이는 글자로 센다](../adr/0025-member-nickname-allowlist-count-graphemes.md)
- [ADR-0026: 아바타 변경은 조건부 UPDATE로 아바타 컬럼만 쓴다](../adr/0026-member-change-avatar-by-conditional-update.md)
- [ADR-0034: 경력 구분은 온보딩 뒤에도 프로필 변경 API로 바꿀 수 있다](../adr/0034-member-change-career-level-after-onboarding.md)
- [ADR-0027: 로그인은 토큰을 발급하기 전에 회원 행을 잠그고 해시를 다시 확인한다](../adr/0027-auth-lock-member-before-login-issue.md)
- [ADR-0005: 로그아웃은 리프레시 토큰만 폐기한다](../adr/0005-auth-logout-without-blacklist.md)
- [ADR-0012: 비밀번호 해시 앞에 알고리즘 이름표를 붙인다](../adr/0012-auth-prefix-password-hash.md)
