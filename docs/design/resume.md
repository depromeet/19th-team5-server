# 서류 설계

담당: 노을 | 최종 갱신: 2026-12-19

## 개요

core의 `resume` 모듈이 면접자 서류 세 가지(경험·경력, 자기소개서, 포트폴리오 PDF)를 관리한다. 서류의 주인은 회원 본인이고, 같은 방 면접관이 정해진 시간 동안 읽으며([권한 설계](authz.md) `resume:read`), 예약 도메인이 "서류가 하나라도 있나"를 묻는다. 회원 프로필(닉네임, 아바타, 경력 구분)은 [회원 설계](member.md)가 다룬다.

입력으로 삼은 정책 (최신 원본은 노션 「MOING 정책 문서」와 「멤버 API 명세」): ONB-07·08·10·13~16, RSV-08, DAT-01·02. 정책이 정하지 않아 개발에서 정한 값은 정책 문서에 「개발 임시값」으로 표시하고, 이 문서에는 컬럼 크기와 검사 위치만 적는다.

이 문서가 다루는 범위는 경험·경력, 자기소개서(#64), 포트폴리오(#65)다. 포트폴리오는 파일을 S3에 두므로 흐름이 다르다. 「포트폴리오」 절에서 따로 다룬다.

## 목표와 비목표

**목표**

- 남의 서류 ID를 넣어 보면 없는 서류와 같은 404를 받는다. 그 ID가 존재하는지도 드러나지 않는다
- 탈퇴하면 같은 트랜잭션에서 서류가 모두 지워지고, 탈퇴와 동시에 온 등록·수정이 탈퇴 뒤에 서류를 되살리지 않는다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md)의 삭제 범위를 넓힌다)
- 시작 월 ≤ 종료 월, 월 단위 값이라는 것을 애플리케이션이 아니라 DB 제약이 지킨다
- 길이는 화면에 보이는 글자로 센다. 프론트 카운터(`Intl.Segmenter`)와 서버가 같은 숫자를 낸다 ([ADR-0025](../adr/0025-member-nickname-allowlist-count-graphemes.md)와 같은 방식)
- 수정 요청에서 "필드를 안 보냄"과 "`null`을 보냄(재직 중으로 바꿈)"을 구분한다

**비목표**

- 면접관의 서류 열람 API. 방·예약 데이터가 필요해서 평가 문서([evaluation.md](evaluation.md) 「서류 열람」)에서 다룬다. 여기서는 열람에 쓸 조회만 둔다
- 경험·경력과 자기소개서의 개수 제한 (둘은 개수 제한이 없다. 포트폴리오만 정책 상한이 있다)
- 포트폴리오 PDF의 내용 검사(악성 코드, 텍스트 추출). 형식은 파일 앞 5바이트(`%PDF-`)만 본다
- 서류 내용 검열, 금칙어
- 서류 수정 이력

## 서버별 역할

- core (Kotlin)
  - `resume`: 서류(경험·경력, 자기소개서, 포트폴리오) 등록·조회·수정·삭제, 탈퇴 시 삭제, 예약 자격용 존재 여부 조회
  - 포트폴리오: 업로드 URL과 읽기 URL 발급, 완료 때 S3 객체 검증. 파일 바이트는 거치지 않는다 ([ADR-0044](../adr/0044-resume-upload-portfolio-with-presigned-put.md))
  - `auth`: 탈퇴 트랜잭션 안에서 `resume`에 그 회원의 서류 삭제를 맡긴다
- realtime (Go): 관여하지 않는다

## 데이터

### `experience` (Flyway V3)

| 컬럼 | 타입 | 비고 |
| --- | --- | --- |
| `id` | `BIGINT GENERATED ALWAYS AS IDENTITY` PK | |
| `member_id` | `BIGINT` NOT NULL FK → `member` | |
| `title` | `VARCHAR(500)` NOT NULL | 50자 × 글자당 코드 포인트 10 |
| `role` | `VARCHAR(300)` NOT NULL | 30자 × 10 |
| `description` | `VARCHAR(7000)` NOT NULL | 700자 × 10 |
| `start_month` | `DATE` NOT NULL | 그 달 1일 |
| `end_month` | `DATE` NULL | 그 달 1일. NULL이면 재직 중 |
| `created_at`, `updated_at` | `TIMESTAMPTZ` NOT NULL | |

- 글자 수 상한(50, 30, 700)은 서버가 보이는 글자로 센다. 컬럼 크기는 그 상한을 코드 포인트로 바꾼 값으로, 서버 검사를 건너뛴 값이 들어오지 못하게 하는 안전망이다 (닉네임 `VARCHAR(60)`과 같은 계산)
- 월을 `"2024-03"` 문자열이 아니라 `DATE`로 두는 이유: 정렬과 "시작 ≤ 종료" 제약을 DB가 그대로 할 수 있다. API에서는 `YYYY-MM`으로 주고받는다

제약:

- `ck_experience_start_month`: `EXTRACT(DAY FROM start_month) = 1`
- `ck_experience_end_month`: `end_month IS NULL OR (EXTRACT(DAY FROM end_month) = 1 AND end_month >= start_month)`
- 인덱스 `idx_experience_member`: `(member_id, id)`. 목록 조회와 탈퇴 삭제가 쓴다

### 입력 규칙

| 필드 | 규칙 | 근거 |
| --- | --- | --- |
| `title` | 1~50자 | 길이: 개발 임시값 |
| `role` | 1~30자 | 길이: 개발 임시값 |
| `description` | 1~700자 | ONB-13 |
| `startMonth` | `YYYY-MM`, 이번 달 이하 | 미래 월 거절: 개발 임시값 |
| `endMonth` | `YYYY-MM` 또는 `null`, `startMonth` 이상, 이번 달 이하 | ONB-07 (null = 재직 중) |

- 글자 수는 보이는 글자(확장 자소 클러스터)로 센다. 서버는 `BreakIterator.getCharacterInstance()`
- 공백만 있는 값은 빈 값으로 보고 거절한다. 앞뒤 공백은 지우지 않고 그대로 저장한다
- 제어 문자는 거절한다. 단 `description`의 줄바꿈(`\n`)은 받는다. `\r\n`은 프론트가 `\n`으로 보낸다
- 그림 이모지는 거절한다 (ONB-13). 기본이 컬러 그림인 문자(Emoji_Presentation)와 이모지를 만드는 문자(U+FE0F, ZWJ, 키캡 U+20E3, 피부색, 국기 문자, 태그 문자)를 막는다. ★ ▶ ✔ © 같은 글자 모양 기호는 받는다. 뒤에 U+FE0F가 붙으면 막힌다
- 보이는 글자 수가 맞아도 코드 포인트가 컬럼 크기(글자 수 × 10)를 넘으면 거절한다. 결합 문자를 많이 붙인 글자가 DB에서 500이 되지 않게 한다
- "이번 달"은 한국 시각 기준이다 (COM-02). 시계는 주입한 `Clock`을 쓴다
- 이 규칙을 어기면 400 `INVALID_REQUEST`

### 목록 정렬

`id ASC`. 별도 정렬 없이 등록한 순서대로 보여준다 (정책 `DOC-02`). 시작 월은 정렬에 쓰지 않는다.

## 흐름

### 공통: 내 서류만 다룬다

```
1. 토큰 sub = 7 (인증은 SecurityConfig)
2. check(resume:write 또는 resume:read, 본인)
3. 회원 7이 탈퇴했으면 401 INVALID_TOKEN (다른 회원 API와 같다)
4. 서류는 항상 member_id = 7 조건을 붙여 찾는다
   UPDATE experience SET ... WHERE id = :experienceId AND member_id = 7
   → 0행이면 404 NOT_FOUND (남의 것이든 없는 것이든 같다)
```

- id로 먼저 읽고 주인을 비교하는 방식은 쓰지 않는다. 그러면 남의 서류에 403, 없는 서류에 404가 나가 ID 존재 여부가 드러난다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md)의 거부 응답 규칙)
- URL에 회원 ID가 없어 `check`의 본인 검사는 구조상 통과한다. 실제로 막는 것은 4의 `member_id` 조건이다 ([권한 설계](authz.md) 「권한 표」 아래 설명)

### 등록·수정·삭제와 탈퇴의 순서

탈퇴 트랜잭션은 회원 행을 `FOR UPDATE`로 잠근 뒤 서류를 지운다. 서류를 쓰는 트랜잭션은 맨 앞에서 회원 행을 `FOR SHARE`로 잠그고 탈퇴했는지 본다. ([ADR-0035](../adr/0035-resume-lock-member-row-before-writing-documents.md))

```
등록 (트랜잭션)
1. SELECT status FROM member WHERE id = 7 FOR SHARE
   → WITHDRAWN이면 401 INVALID_TOKEN
2. INSERT INTO experience ...
3. 커밋

탈퇴 (트랜잭션, member.md 「탈퇴」에 한 줄 추가)
1. SELECT ... FROM member WHERE id = 7 FOR UPDATE
2. member 개인정보 NULL, 리프레시 토큰 삭제
3. DELETE FROM experience WHERE member_id = 7
4. 커밋
```

- `FOR SHARE`와 `FOR UPDATE`는 서로 기다린다. 등록이 먼저 잠그면 탈퇴는 등록이 커밋된 뒤 그 행까지 지운다. 탈퇴가 먼저 잠그면 등록은 탈퇴 커밋 뒤 `WITHDRAWN`을 보고 401로 끝난다. 어느 순서든 탈퇴한 회원의 서류가 남지 않는다
- 잠금 없이 1에서 `status`만 읽으면: 등록이 `ACTIVE`를 읽음 → 탈퇴가 커밋(서류 0개) → 등록이 INSERT 커밋. 탈퇴한 회원의 경험 1개가 남는다
- 등록끼리는 `FOR SHARE`라 서로 막지 않는다
- 두 트랜잭션 모두 회원 행 → 서류 행 순서로 잠그므로 교착이 생기지 않는다

### `cover_letter` (Flyway V8)

| 컬럼 | 타입 | 비고 |
| --- | --- | --- |
| `id` | `BIGINT GENERATED ALWAYS AS IDENTITY` PK | |
| `member_id` | `BIGINT` NOT NULL FK → `member` | |
| `content` | `VARCHAR(20000)` NOT NULL | 2,000자 × 10 (`V12`에서 15000에서 넓혔다) |
| `created_at`, `updated_at` | `TIMESTAMPTZ` NOT NULL | |

- 회원 한 명이 여러 개를 가진다. `member_id`에 유일 제약이 없고 개수 제한도 없다 (경험·경력과 같다)
- 자소서는 자유 형식이라 제목이 없다 (ONB-14). 제목 컬럼은 `V9`에서 지웠다. 본문은 2,000자까지다 (정책 `DOC-03`)
- 입력 규칙은 경험·경력과 같다: 보이는 글자로 센다, 공백만이면 거절, 제어 문자 거절(본문의 줄바꿈 `\n`만 허용), 그림 이모지 거절, 앞뒤 공백은 지우지 않고 저장한다. 그래서 이 검사는 경험·경력과 한 곳(`ResumeText`)을 쓴다
- 인덱스 `idx_cover_letter_member`: `(member_id, id DESC)`. 목록(등록한 순서대로, 인덱스를 거꾸로 훑는다)과 탈퇴 삭제가 쓴다
- 쓰는 트랜잭션은 경험·경력과 같이 회원 행을 `FOR SHARE`로 잠근 뒤 자소서 행을 다룬다 ([ADR-0035](../adr/0035-resume-lock-member-row-before-writing-documents.md)). 개수 제한이 없어서 등록끼리 서로 막을 이유가 없다
- 수정은 `content` 하나만 바꾼다. 바뀐 값 전체를 다시 볼 일이 없으므로 자소서 행은 잠그지 않고 `UPDATE ... WHERE id = ? AND member_id = ?`로 쓴다. 같은 자소서를 동시에 고치면 나중에 커밋한 쪽이 이긴다

### 수정 (merge-patch)

```
PATCH /api/v1/members/me/experiences/101
Content-Type: application/merge-patch+json
{ "endMonth": null }
```

- 본문을 `Map`으로 받아 키가 있는지부터 본다. 키가 없으면 그대로, `"endMonth": null`이면 재직 중으로 바꾼다. 데이터 클래스로 받으면 둘 다 `null`이 되어 구분할 수 없다
- `title`, `role`, `description`, `startMonth`에 `null`을 보내면 400 (필수 값)
- 모르는 키가 있으면 무시하지 않고 400 (아바타 변경과 같은 규칙)
- 빈 본문 `{}`는 400
- 시작 ≤ 종료 같은 규칙은 바뀐 뒤의 값 전체로 다시 검사한다. `startMonth`만 보내도 기존 `endMonth`와 비교한다
- 회원 행을 `FOR SHARE`로 잡은 뒤 경험 행을 `SELECT ... WHERE id = ? AND member_id = ? FOR UPDATE`로 읽고, 합친 값을 검사해 쓴다
  - 잠그지 않으면: 요청 A가 `startMonth`를 2024-05로, 요청 B가 `endMonth`를 2024-04로 바꾼다(기존 2024-03 ~ 2024-06). 각자 읽은 값으로는 둘 다 통과하지만 둘 다 커밋되면 2024-05 ~ 2024-04가 되어 `ck_experience_end_month` 위반(500)이다
  - 잠그면 B는 A의 커밋을 기다린 뒤 2024-05를 읽고 검사해 400으로 끝난다
  - 같은 필드를 동시에 고치면 나중에 커밋한 쪽이 이긴다. 한 사람이 자기 서류를 고치는 것이라 막지 않는다

### 다른 도메인에 주는 것

- 예약: 면접자 예약 자격(RSV-08) 판단에 쓸 `hasAnyDocument(memberId)`. 경험·자소서·포트폴리오 중 하나라도 있으면 참이다. 포트폴리오는 `COMPLETE`만 세고(`PENDING`은 서류가 아니다), `PROFILE_INCOMPLETE`의 `requiredOneOf`는 `["EXPERIENCE", "COVER_LETTER", "PORTFOLIO"]`다. 예약 서비스는 `ExperienceService.hasAny`, `CoverLetterService.hasAny`, `PortfolioService.hasAny`를 부른다
- 면접관 열람: `resume:read` 판단을 통과한 뒤 쓸 `findAllByMember(memberId)`(경험), `findAllByMemberIdOrderByIdAsc(memberId)`(자소서). 열람 API는 `ExperienceService.findAllOf`, `CoverLetterService.findAllOf`를 쓴다 ([evaluation.md](evaluation.md))

## 포트폴리오

PDF 파일을 S3에 두고 DB에는 메타데이터만 둔다. 업로드는 시작과 완료 두 단계이고, 파일 바이트는 브라우저가 S3로 직접 보낸다 ([ADR-0044](../adr/0044-resume-upload-portfolio-with-presigned-put.md)). 로컬 S3는 SeaweedFS다 ([ADR-0045](../adr/0045-infra-use-seaweedfs-for-local-s3.md)). 크기·개수 상한은 정책(ONB-15, DAT-02)이 정하고 설정으로 주입한다.

### `portfolio` (Flyway V11)

| 컬럼 | 타입 | 비고 |
| --- | --- | --- |
| `id` | `BIGINT GENERATED ALWAYS AS IDENTITY` PK | |
| `member_id` | `BIGINT` NOT NULL FK → `member` | |
| `file_name` | `VARCHAR(255)` NOT NULL | 화면에 보이는 이름. 객체 키에는 쓰지 않는다 |
| `size_bytes` | `BIGINT` NOT NULL | 시작 때 선언한 크기. 완료 때 실제 크기와 같은지 확인한다 |
| `object_key` | `VARCHAR(200)` NOT NULL UNIQUE | `portfolios/{uuid}.pdf`. 업로드 키는 저장하지 않고 이 값에서 `portfolio-uploads/…`로 만든다 |
| `status` | `VARCHAR(16)` NOT NULL | `PENDING`, `COMPLETE` |
| `expires_at` | `TIMESTAMPTZ` NOT NULL | `PENDING`이 정리 대상이 되는 시각. 발급 15분 뒤(업로드 URL 유효 5분 + 완료 호출 여유, 개발 임시값) |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |
| `completed_at` | `TIMESTAMPTZ` NULL | `COMPLETE`일 때만 값이 있다. API의 `uploadedAt` |

제약:

- `ck_portfolio_status`: `status IN ('PENDING', 'COMPLETE')`
- `ck_portfolio_completed_at`: `(status = 'COMPLETE') = (completed_at IS NOT NULL)`
- 인덱스 `idx_portfolio_member`: `(member_id, status, id DESC)`. 개수 세기, 목록, 탈퇴 삭제가 쓴다

### 흐름

```
시작  POST /api/v1/members/me/portfolios  { fileName, sizeBytes }
1. 입력 검사: 확장자 .pdf(대소문자 무시), 1 ≤ sizeBytes ≤ 상한, fileName 공백만·제어 문자 거절
   → 400 INVALID_FILE_TYPE / 413 PORTFOLIO_TOO_LARGE / 400 INVALID_REQUEST
2. 트랜잭션
   a. SELECT status FROM member WHERE id = 7 FOR UPDATE   → WITHDRAWN이면 401 INVALID_TOKEN
   b. DELETE FROM portfolio WHERE member_id = 7 AND status = 'PENDING' AND expires_at < now()  (지운 object_key를 기억)
   c. COMPLETE + PENDING 개수 ≥ 상한이면 409 PORTFOLIO_LIMIT_REACHED
   d. INSERT (status = 'PENDING', expires_at = now() + 15분, object_key = portfolios/{uuid}.pdf)
   e. 커밋
3. 커밋 뒤: b에서 지운 행의 객체 삭제(실패하면 로그만), presigned PUT 서명
   (키는 portfolio-uploads/{uuid}.pdf, Content-Length = sizeBytes, Content-Type = application/pdf, 유효 5분, 공개 주소)
4. 201 { id, fileName, sizeBytes, upload: { url, method: "PUT", headers, expiresAt } }

업로드  브라우저 → S3  PUT {url}   (진행률은 브라우저가 표시)

완료  POST /api/v1/members/me/portfolios/{id}/complete
1. SELECT ... WHERE id = :id AND member_id = 7  (없거나 남의 것이면 404 NOT_FOUND)
   이미 COMPLETE면 그대로 200 (다시 눌러도 같은 결과)
2. 트랜잭션 밖: portfolio-uploads/ 키의 HeadObject(ETag 포함), 앞 5바이트 읽기
   - 객체 없음: 409 PORTFOLIO_UPLOAD_INCOMPLETE (PENDING 그대로 둔다. 같은 URL로 다시 올릴 수 있다)
   - 크기가 선언과 다름 또는 %PDF- 아님: 행이 아직 `PENDING`이면 객체와 행을 지우고 400 INVALID_FILE_TYPE. 그 사이 다른 요청이 이미 완료했다면 완료된 행과 객체는 그대로 두고 완료 결과를 돌려준다(행은 `PENDING`일 때만 조건부로 지운다)
   - 통과하면 검증한 ETag와 같을 때만 portfolios/ 키로 복사한다. 그 사이 바뀌었으면 복사하지 않고 409 PORTFOLIO_UPLOAD_INCOMPLETE(다시 완료를 부르면 다시 검사한다)
3. 트랜잭션: 회원 행 FOR SHARE → UPDATE portfolio SET status = 'COMPLETE', completed_at = now()
   WHERE id = :id AND member_id = 7 AND status = 'PENDING'
4. 커밋 뒤 portfolio-uploads/ 키 삭제(실패하면 로그, 수명 규칙이 정리한다)
5. 200 + 메타데이터
```

- 시작이 회원 행을 `FOR UPDATE`로 잠그는 이유: 개수를 세고 쓰는 요청이라 `FOR SHARE`로는 동시에 시작한 두 요청이 같은 개수를 읽고 상한을 넘긴다. `FOR UPDATE`는 같은 회원의 다른 시작과 탈퇴를 줄 세운다. 경험·자소서 등록(`FOR SHARE`)과는 서로 기다리지만 짧다
- 완료와 삭제는 개수를 세지 않으므로 `FOR SHARE`다. 순서는 항상 회원 행 → 포트폴리오 행이다
- S3 호출은 어느 경우에도 DB 트랜잭션과 잠금 밖에서 한다
- 읽는 키(`portfolios/`)에는 업로드 URL로 쓸 수 없다. 완료 뒤 같은 URL로 다시 올려도 검증한 객체는 바뀌지 않는다. 삭제·탈퇴 뒤 다시 올리면 `portfolio-uploads/`에 행 없는 객체가 생길 수 있다. 이 객체에는 개인정보가 들어 있을 수 있고 읽는 경로는 없다. 수명 규칙이 지우지만 즉시 지우지는 않으며(대략 1일 안팎), 운영 버킷에 규칙이 실제로 적용됐는지는 배포 전에 확인한다
- 완료 요청이 겹쳐도 완료된 행과 객체는 지워지지 않고, 이미 끝난 요청이 있으면 같은 200을 돌려준다. 완료 요청 둘이 같은 `portfolios/` 키로 복사하는 경우와 탈퇴와 겹친 완료는 아직 막지 않았다(후속 이슈)
- `expires_at`이 지난 `PENDING`에는 완료를 받지 않고 404로 끝낸다. 객체는 다음 시작 요청이 지운다
- 삭제 `DELETE /portfolios/{id}`: `COMPLETE`와 `PENDING` 모두 지울 수 있다. 행을 지운 뒤 객체를 지운다(실패하면 로그). 남의 것이거나 없으면 404
- 읽기 링크 `GET /portfolios/{id}/file`: `COMPLETE`만. 5분짜리 presigned GET을 공개 주소로 서명한다. `response-content-disposition`에 `file_name`을 UTF-8 인코딩으로 넣는다
- 면접관 열람: 면접자 서류 목록(`GET /interview-rooms/{roomId}/interviewees`, [서류 열람](evaluation.md))의 `portfolios`가 같은 `COMPLETE`를 읽어 읽기 링크와 함께 준다. 열람 구간과 같은 방 면접관 검사는 서류 목록 쪽 규칙이다
- 목록 `GET /portfolios`: `COMPLETE`만, 나중에 올린 것(`completed_at`) 먼저
- 탈퇴: 같은 트랜잭션에서 그 회원의 `object_key`를 읽어 두고 행을 모두 지운다(`PENDING` 포함). 커밋 뒤 객체를 지운다. 객체 삭제가 실패하면 로그를 남기고 넘어간다

### S3 설정

| 설정 | 로컬 | 운영 |
| --- | --- | --- |
| endpoint(내부) | `http://seaweedfs:8333` 또는 `http://localhost:8333` | 비움 (실제 S3) |
| endpoint(공개) | `http://localhost:8333` | 비움 |
| 접근 방식 | path-style | 기본 |
| 자격 증명 | 더미 | IAM 역할 |
| 버킷 CORS | PUT, GET 허용. origin은 설정 | 같음 |

- 내부 endpoint는 `HeadObject`, 읽기, 삭제에 쓰고, 공개 endpoint는 URL 서명에만 쓴다. 공개 endpoint는 브라우저가 열 수 있는 주소다
- 버킷은 비공개다. 읽기는 최대 5분짜리 presigned GET으로만 한다

운영에 올리려면 인프라에서 아래를 따로 준비한다. 코드는 버킷과 CORS를 만들지 않는다(`local` 프로필만 만든다. `dev`와 운영은 만들지 않는다).

- 버킷: 비공개로 만들고 이름을 `PORTFOLIO_STORAGE_BUCKET`, 리전을 `PORTFOLIO_STORAGE_REGION`으로 준다. `PORTFOLIO_STORAGE_ENDPOINT`와 `PORTFOLIO_STORAGE_PUBLIC_ENDPOINT`는 비운다
- 권한: core의 IAM 역할에 그 버킷의 `s3:PutObject`(업로드 URL 서명과 복사), `s3:GetObject`, `s3:DeleteObject`, `s3:ListBucket`을 준다. 액세스 키를 환경 변수(`PORTFOLIO_STORAGE_ACCESS_KEY`, `PORTFOLIO_STORAGE_SECRET_KEY`)로 넣는 방식도 되지만 역할을 쓴다
- 버킷 CORS: 프론트 origin에서 `PUT`, `GET`을 허용하고 `ETag`를 노출한다
- 수명 규칙(필수): `portfolio-uploads/` 경로의 객체를 1일 뒤 지우도록 건다. 업로드 URL은 만료(5분)까지 다시 쓸 수 있어서, 완료·삭제·탈퇴 뒤에 같은 URL로 올리면 `portfolio-uploads/`에 읽을 수 없는 객체가 다시 생긴다. 이 객체는 DB 행이 없어 코드가 찾아 지우지 못하므로 수명 규칙이 유일한 정리 수단이다. `portfolios/`는 완료된 객체라 수명 규칙을 걸지 않는다(정책이 정하면 그때 정한다)
- S3 연결 설정은 `global.storage`에 있고 답변 녹음이 함께 쓴다. 버킷은 용도별로 나눈다 ([답변 녹음 설계](answer-recording.md))

## API

요청·응답 형식은 노션 「멤버 API 명세」의 경험·경력 절을 따른다.

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| GET | `/api/v1/members/me/experiences` | `resume:read` | 200 |
| POST | `/api/v1/members/me/experiences` | `resume:write` | 201 |
| PATCH | `/api/v1/members/me/experiences/{experienceId}` | `resume:write` | 200 |
| DELETE | `/api/v1/members/me/experiences/{experienceId}` | `resume:write` | 204 |

| GET | `/api/v1/members/me/cover-letters` | `resume:read` | 200 |
| POST | `/api/v1/members/me/cover-letters` | `resume:write` | 201 |
| PATCH | `/api/v1/members/me/cover-letters/{coverLetterId}` | `resume:write` | 200 |
| DELETE | `/api/v1/members/me/cover-letters/{coverLetterId}` | `resume:write` | 204 |

- 에러: 400 `INVALID_REQUEST`, 404 `NOT_FOUND`, 탈퇴 회원 토큰은 401 `INVALID_TOKEN`
- 경험·경력과 자소서에는 새 에러 코드가 없다

포트폴리오 API:

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| GET | `/api/v1/members/me/portfolios` | `resume:read` | 200 |
| POST | `/api/v1/members/me/portfolios` (시작) | `resume:write` | 201 |
| POST | `/api/v1/members/me/portfolios/{portfolioId}/complete` | `resume:write` | 200 |
| GET | `/api/v1/members/me/portfolios/{portfolioId}/file` | `resume:read` | 200 |
| DELETE | `/api/v1/members/me/portfolios/{portfolioId}` | `resume:write` | 204 |

| 상태 | 코드 | 언제 |
| --- | --- | --- |
| 400 | `INVALID_FILE_TYPE` | 확장자가 `.pdf`가 아님(시작), 앞 5바이트가 `%PDF-`가 아니거나 실제 크기가 선언과 다름(완료) |
| 413 | `PORTFOLIO_TOO_LARGE` | `sizeBytes`가 상한을 넘음(시작) |
| 409 | `PORTFOLIO_LIMIT_REACHED` | `COMPLETE`와 만료 전 `PENDING`이 이미 상한(시작) |
| 409 | `PORTFOLIO_UPLOAD_INCOMPLETE` | S3에 객체가 아직 없음(완료) |

- 새 에러 코드는 `PORTFOLIO_UPLOAD_INCOMPLETE` 하나다. 나머지는 초안에 있던 코드다
- 수정 API는 없다. 파일을 바꾸려면 삭제하고 다시 올린다
- 자소서 응답: `id`, `content`, `createdAt`, `updatedAt`. 목록은 `items`, 등록한 순서대로, 없으면 `items: []`
- 자소서 `PATCH`: `content`만 보낸다. 빈 본문 `{}`, 모르는 키, `null`, 문자열이 아닌 값은 400
- `POST` 응답에 `Location` 헤더는 넣지 않는다. 단건 조회 API가 없다

## 보안과 개인정보

- 서류는 본인과, 권한 표가 허용한 시간 동안 같은 방 면접관만 본다 (DAT-02)
- 서류 내용은 로그에 남기지 않는다. 회원 ID와 서류 ID만 남긴다
- 서류 내용에 `<`, `&`가 들어올 수 있다. 프론트는 HTML이 아닌 텍스트로 그린다
- 새 포트폴리오의 객체 키에는 UUID만 쓴다. 면접관에게 발급하는 읽기 URL은 평가 마감까지 최대 5분간 유효하다.
- 기존 `portfolios/{memberId}/{uuid}.pdf` 파일은 면접관의 첫 서류 조회 때 새 UUID 경로로 복사한다. 회원 잠금 안에서 기존 키가 그대로인 경우에만 DB를 변경하고 커밋 후 이전 객체를 정리한다. 이전에 발급한 본인 링크는 다시 받아야 할 수 있다. 이전에 실패한 파일은 응답에서 빼고 다음 조회 때 다시 시도한다.
- 업로드 URL과 읽기 URL은 로그에 남기지 않는다(서명이 들어 있다). 포트폴리오 ID만 남긴다

## 테스트

| 종류 | 무엇을 보나 | 파일 |
| --- | --- | --- |
| 단위 | 입력 규칙 (글자 수, 월 형식, 시작·종료, 제어 문자, 이번 달 경계) | `resume/domain/ExperiencePolicyTest.kt` |
| 스키마 | V3 제약 | `resume/ResumeSchemaTest.kt` |
| API | 4개 API의 상태 코드, 응답, DB에 남은 행 | `resume/ExperienceApiTest.kt` |
| 동시성 | 등록과 탈퇴의 경합 | `resume/service/ExperienceServiceLockTest.kt`, `CoverLetterServiceLockTest.kt` |
| 단위 | 자소서 입력 규칙 | `resume/domain/CoverLetterPolicyTest.kt` |
| 스키마 | V8 제약 | `resume/ResumeSchemaTest.kt` |
| API | 자소서 4개 API | `resume/CoverLetterApiTest.kt` |
| API·통합 | 포트폴리오 시작→업로드→완료, 상한, 만료 `PENDING` 정리, 탈퇴 (실제 SeaweedFS 컨테이너) | `resume/PortfolioApiTest.kt` |
| 동시성 | 같은 회원의 동시 시작이 상한을 넘기지 않는다, 시작과 탈퇴의 경합 | `resume/service/PortfolioServiceLockTest.kt` |

### 스키마

| 넣는 행 | 결과 |
| --- | --- |
| `start_month = '2024-03-15'` | `ck_experience_start_month` 위반 |
| `end_month`가 `start_month`보다 앞 | `ck_experience_end_month` 위반 |
| `end_month = start_month` | 통과 |
| 코드 포인트 7001개짜리 `description` | 거절 (`VARCHAR(7000)`) |
| 없는 `member_id` | 외래 키 위반 |

### API

| API | 경우 | 기대 |
| --- | --- | --- |
| 4개 API | 토큰 없음 / 탈퇴 회원 토큰 | 401 `INVALID_TOKEN` |
| 목록 | 서류 없음 | 200, `items: []` |
| 목록 | 시작 월이 제각각인 4개 | 시작 월과 상관없이 등록한 순서대로 |
| 목록 | 다른 회원의 경험 | 보이지 않는다 |
| 등록 | 정상, `endMonth: null` | 201, DB에 저장, 응답 `endMonth: null` |
| 등록 | `description` 700자(결합 문자 포함) / 701자 | 201 / 400 |
| 등록 | 제목에 그림 이모지(🦦, ❤️) / 글자 모양 기호(★, ▶) | 400 / 201 |
| 등록 | 필드 빠짐, `"2024-3"`, `"2024-13"`, 다음 달, 종료 < 시작, 공백만, 제어 문자 | 400 `INVALID_REQUEST` |
| 등록 | `description`에 줄바꿈 | 201, 그대로 저장 |
| 수정 | `{ "endMonth": null }` | 200, 재직 중, 다른 필드 그대로 |
| 수정 | `{ "title": "새 제목" }` | 200, `endMonth` 그대로 |
| 수정 | `{ "startMonth": ... }`로 기존 종료 월보다 뒤 | 400, DB 그대로 |
| 수정 | `{}`, 모르는 키, `"title": null` | 400 |
| 수정·삭제 | 남의 경험 ID / 없는 ID | 둘 다 404 `NOT_FOUND`, 응답 본문 같음 |
| 삭제 | 정상 | 204, 행 없음 |
| 탈퇴 | 경험 2개 있는 회원 | 204, `experience` 행 0개 |

### 동시성

**등록과 탈퇴**: 다른 연결이 회원 행을 `FOR UPDATE`로 잡은 채 등록을 보낸다. 등록이 잠금을 기다리는 사이 그 연결이 탈퇴 처리를 하고 커밋하면, 등록은 401 `INVALID_TOKEN`이고 `experience` 행이 0개여야 한다.

## 관련 결정

- [ADR-0024: 탈퇴하면 회원 행은 남기고 개인정보를 즉시 지운다](../adr/0024-member-erase-personal-data-on-withdrawal.md) (삭제 범위에 서류 추가)
- [ADR-0035: 서류를 쓰는 트랜잭션은 회원 행을 FOR SHARE로, 탈퇴는 FOR UPDATE로 잠근다](../adr/0035-resume-lock-member-row-before-writing-documents.md)
- [ADR-0044: 포트폴리오 PDF는 presigned PUT으로 S3에 직접 올리고, 완료 요청에서 검증한다](../adr/0044-resume-upload-portfolio-with-presigned-put.md)
- [ADR-0045: 로컬 S3는 SeaweedFS로 띄우고, 서명 검증을 켠다](../adr/0045-infra-use-seaweedfs-for-local-s3.md)
- [ADR-0025: 닉네임은 허용 목록으로 받고 보이는 글자로 센다](../adr/0025-member-nickname-allowlist-count-graphemes.md) (글자 세는 방식)
- [ADR-0032: 권한은 표 하나를 따르는 판단 함수 하나로 확인한다](../adr/0032-authz-check-permission-in-one-place.md)
- [ADR-0033: 권한을 정하지 않은 라우트는 테스트로 막는다](../adr/0033-authz-test-every-route-has-permission.md)
