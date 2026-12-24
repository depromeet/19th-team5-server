# core

핵심 API 서버입니다.

## 패키지

- `auth`: 인증
- `member`: 회원
- `reservation`: 예약
- `resume`: 서류 (경험·경력, 자기소개서, 포트폴리오). 포트폴리오 PDF는 S3에 두고 `resume/storage`가 다룬다
- `audit`: 운영자 작업의 감사 로그
- `global`: 공통 (에러 응답, 보안 설정)

## 기술

- Kotlin 2.4 (JVM 21), Spring Boot 4.2, Gradle (Kotlin DSL)
- PostgreSQL 17, Flyway (`src/main/resources/db/migration`)
- 파일 저장: S3. 로컬은 SeaweedFS (`docker/seaweedfs`, ADR-0045)
- 테스트: JUnit 5, Testcontainers

## 실행 방법

필요한 것: JDK 21, Docker (Kotlin은 Gradle이 받아 온다)

```bash
./gradlew bootRun
```

- `compose.yaml`의 PostgreSQL과 SeaweedFS(로컬 S3, `127.0.0.1:8333`)를 Spring Boot가 자동으로 띄우고 연결한다. `local`이면 `portfolio` 버킷과 CORS도 만든다
- `bootRun`을 끄면 컨테이너를 멈추기만 하고 지우지 않는다. 다시 켜면 올려 둔 PDF가 그대로 남는다. 처음부터 다시 하려면 `docker compose -f services/core/compose.yaml down`으로 컨테이너를 지운다(SeaweedFS는 볼륨이 없어 PDF도 함께 사라진다)
- 8333 포트는 고정이라 루트 `compose.yaml`의 `seaweedfs`와 동시에 띄우면 충돌한다. 자세한 구성은 `docs/design/infra.md`
- 운영은 `PORTFOLIO_STORAGE_*` 설정과 버킷·권한·CORS가 따로 필요하다 (`docs/design/resume.md` 「S3 설정」)
- 헬스 체크: `GET /actuator/health`
- 프로필을 정하지 않으면 `local`로 켜진다. `local`은 켜질 때마다 메모리에서 임시 서명 키를 만들므로, 재시작하면 이전 액세스 토큰은 모두 무효가 된다
- 공개키 목록: `GET /.well-known/jwks.json`

## 테스트

```bash
./gradlew test
```

- DB가 필요한 테스트는 Testcontainers로 PostgreSQL을 띄우므로 Docker가 켜져 있어야 한다

## 실험

core 코드로 잰 실험은 저장소 루트의 [`docs/experiments/`](../../docs/experiments/)에 남긴다. 실험 코드는 환경 변수를 줄 때만 돌아서 평소 테스트에는 영향이 없다.

- [재사용 감지가 커넥션 풀을 바닥내는지](../../docs/experiments/2026-11-30-auth-refresh-reuse-connection-pool.md) (2026-11-30)
- [로그인 토큰 발급 시 회원 행 잠금 비용](../../docs/experiments/2026-12-01-auth-login-lock-cost.md) (2026-12-01)
- [예약 검증 순서와 방 잠금 시점 비교](../../docs/experiments/2026-12-16-reservation-validation-performance.md) (2026-12-16)

## 코드 스타일

[Kotlin 공식 코딩 컨벤션](https://kotlinlang.org/docs/coding-conventions.html)을 따르고, Spotless + ktlint로 자동 정리한다.

```bash
./gradlew spotlessApply   # 규칙대로 자동 수정
./gradlew spotlessCheck   # 어긋나면 실패
```

- IntelliJ: Settings → Editor → Code Style → Kotlin → Set from… → Kotlin style guide
- 테스트 이름은 백틱으로 한글 문장을 쓴다. 예: `` fun `없는 경로는 404로 응답한다`() ``

## 에러 응답

Problem JSON(RFC 9457)에 `code`를 붙인다. 코드 목록은 `global/error/ErrorCode`, 기준은 API 명세(노션)다.

```json
{
  "status": 403,
  "title": "Forbidden",
  "detail": "다른 사람의 예약입니다.",
  "code": "FORBIDDEN"
}
```
