# 권한을 정하지 않은 라우트는 테스트로 막는다

승인 | 2026-12-03 | 관련 RFC: 없음

## 상황

[ADR-0032](0032-authz-check-permission-in-one-place.md)로 권한은 판단 함수 `check` 하나로 확인한다. 하지만 컨트롤러가 `check`를 부르지 않으면 그 API는 판단을 거치지 않는다.

지금 core의 `SecurityConfig`는 다음과 같다.

```kotlin
authorize("/actuator/health", permitAll)
authorize(TOKENLESS_PATHS, permitAll)        // signup, login, reissue, logout
authorize("/api/v1/admin/**", hasRole("ADMIN"))
authorize(anyRequest, authenticated)
```

누군가 `GET /api/v1/rooms/{roomId}/resume`를 추가하고 `check`를 빠뜨리면, 로그인한 회원은 누구나 아무 방의 자소서를 받는다. 컴파일도, 기존 테스트도 통과한다.

## 결정

- 테스트 안에 라우트마다 권한을 적은 목록을 둔다. 키는 `메서드 경로`, 값은 [권한 설계](../design/authz.md) 표의 권한 이름이다. 로그인 없이 여는 경로는 `PUBLIC`이다
- 테스트는 앱을 띄우고 `RequestMappingHandlerMapping.handlerMethods`로 등록된 라우트를 모두 꺼내 목록과 비교한다. 다음이면 실패한다
  - 앱에 있는데 목록에 없는 라우트
  - 목록에 있는데 앱에 없는 라우트
  - 권한 표에 없는 권한 이름
  - 목록의 `PUBLIC` 경로와 `SecurityConfig`의 `permitAll` 경로가 다름
- `anyRequest`는 `authenticated`로 둔다
- 이 테스트는 라우트마다 권한이 정해졌는지만 본다. 정해진 권한대로 거부하는지는 권한별 시나리오 테스트가 본다

## 이유

- 라우트 목록은 Spring이 어노테이션에서 만든다. 새 컨트롤러를 쓰면 자동으로 들어가므로, 목록 쪽에 줄을 빠뜨리면 다음 테스트 실행에서 바로 드러난다
- 버린 대안:
  - `anyRequest`를 `denyAll`로 바꾸기: 새 경로는 `SecurityConfig`에 등록해야 열린다. 하지만 등록하는 사람은 `authorize("/api/v1/rooms/**", authenticated)`처럼 쓰고 `check`는 여전히 빠뜨릴 수 있다. 막는 것은 "등록을 깜빡한 경우"이고, 우리가 걱정하는 "판단을 깜빡한 경우"가 아니다. 경로를 `SecurityConfig`와 컨트롤러 두 곳에 적어야 하는 비용도 생긴다
  - 메서드마다 어노테이션을 강제하기(`@PreAuthorize`나 자체 어노테이션 + ArchUnit 검사): 어노테이션이 붙었는지는 검사할 수 있지만, 컨트롤러 메서드 단위라 라우트와 권한 이름의 대응을 한 곳에서 볼 수 없다. 권한 표와 대조하려면 어노테이션 값을 다시 모아야 한다
  - 코드 리뷰로만 지키기: 리뷰어가 매번 `check` 호출을 찾아야 하고, 빠뜨려도 아무것도 실패하지 않는다

## 결과

- 얻는 것: 권한을 정하지 않은 API는 머지 전에 테스트에서 걸린다. 목록 하나에서 core의 모든 라우트와 권한 이름을 본다
- 감수하는 것: API를 추가·삭제할 때마다 테스트 목록도 고친다. 목록에 권한 이름을 적었다고 컨트롤러가 그 이름으로 `check`를 부른다는 보장은 없다. 이 차이는 권한별 시나리오 테스트가 잡는다
- realtime은 HTTP 라우트가 아니라 메시지 종류로 판단하므로 이 테스트 대상이 아니다. 표에 없는 메시지 종류를 거부하는 것으로 대신한다
