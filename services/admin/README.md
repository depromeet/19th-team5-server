# admin

운영자가 쓰는 관리자 페이지 서버입니다. 화면만 그리고, 데이터와 규칙은 core의 REST API([명세](../../docs/api/admin.md))가 맡습니다. 설계는 [docs/design/admin.md](../../docs/design/admin.md)를 보세요.

## 패키지

```
services/admin/
├── cmd/admin/       # 서버 실행 파일. 플래그를 읽고 HTTP 서버를 띄운다
├── internal/
│   ├── core/        # core REST API 클라이언트. 로그인, 토큰 재발급, 관리자 API
│   └── web/         # 화면 핸들러, 세션, 템플릿(templates/), CSS·JS(static/)
└── test/e2e/        # 진짜 core에 붙인 관리자 서버를 HTTP로 시험하는 E2E (//go:build e2e)
```

- 의존 방향은 `web` → `core`이고, `cmd/admin`이 둘을 조립한다. `core`는 화면과 세션을 모르고, 토큰을 패키지 밖으로 내보내지 않는다.
- 실행 파일은 표준 라이브러리만 쓴다. `go-cmp`는 테스트에서만 쓴다.
- 템플릿, CSS, JS는 `embed`로 실행 파일에 들어간다. 고치면 다시 빌드한다. CSP가 인라인 `style`과 `<script>`를 막으므로 CSS와 JS는 파일에 쓴다.

## 실행

레포 루트에서 `docker compose up -d --build --wait`로 전체를 띄우면 `http://localhost:8082`에 열린다. `local` 프로필의 시험 계정 `admin1@moing.test`(비밀번호 `1234`)로 로그인한다.

이 서버만 호스트에서 띄우려면 `postgres`, `core`를 Compose로 띄운 뒤 실행한다.

```bash
cd services/admin
go run ./cmd/admin
```

- `-http_addr` (기본 `127.0.0.1:8082`): HTTP 리슨 주소
- `-core_url` (기본 `http://localhost:8080`): core 주소

세션 쿠키에 `Secure`가 붙으므로 `localhost`가 아닌 주소로 열 때는 HTTPS가 필요하다. Safari가 `localhost`에서 이 쿠키를 저장하는지는 확인하지 않았으므로 로컬에서는 Chrome이나 Firefox로 연다. 팝업은 `<button command>`로 열어 Chrome 135, Firefox 144, Safari 26.2부터 동작한다.

## 테스트

```bash
go test -race -shuffle=on ./...
go test -count=1 -tags=e2e ./test/e2e
```

E2E는 떠 있는 Compose 스택에 붙는다. `E2E_ADMIN_URL`(기본 `http://localhost:8082`)과 `E2E_SEED_PASSWORD`(기본 `1234`)로 대상을 바꾼다. 공지 등록·삭제와 면접권 지급·회수가 감사 로그에 남으므로 로컬에서만 돌린다.
