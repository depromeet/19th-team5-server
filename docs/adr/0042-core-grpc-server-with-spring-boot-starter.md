# core gRPC 서버는 Spring Boot starter로 만들고 JWT 자동 인증을 끈다

승인 | 2026-12-10 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

[ADR-0030](0030-room-get-interview-over-grpc.md)이 정한 `GetInterview`를 core가 서빙해야 한다. core에는 gRPC 서버가 없었다. 구현 전에 두 가지를 정해야 했다.

- gRPC 서버를 무엇으로 만들지
- 호출자(realtime) 인증을 어떻게 붙일지. core는 REST용으로 Spring Security와 JWT 리소스 서버를 이미 쓰고 있다

처음 서버를 띄워 호출해 보니, Spring Boot의 gRPC 서버 설정이 core의 `JwtDecoder`를 보고 모든 gRPC 호출에 JWT 인증을 자동으로 붙였다. realtime은 공유 토큰을 보내므로 올바른 토큰으로도 `UNAUTHENTICATED: Authentication failed`를 받았다.

## 결정

- `spring-boot-starter-grpc-server`(Spring Boot 4.2, Netty)로 서버를 만든다. 서비스는 `BindableService` 빈으로, 인증은 `@GlobalServerInterceptor` 빈으로 등록한다. 코루틴 스텁(grpc-kotlin)은 쓰지 않고 Java `ImplBase`를 상속한다
- gRPC 쪽 JWT 자동 인증(`GrpcServerOAuth2ResourceServerAutoConfiguration`)은 `spring.autoconfigure.exclude`로 제외한다. 호출자 확인은 [ADR-0009](0009-auth-grpc-shared-token.md)의 공유 토큰을 `ServiceTokenInterceptor`가 한다
- 토큰 설정(`auth.grpc.tokens`)이 비면 모든 호출을 거절한다. 기본 토큰은 `local` 프로필에서만 둔다
- gRPC 리플렉션 서비스는 끈다
- `.proto`는 저장소 루트 `proto/`에서 읽고(Gradle protobuf 플러그인, 생성 코드는 커밋하지 않음), Docker 빌드 컨텍스트를 저장소 루트로 바꾼다

## 이유

- Spring Boot가 공식으로 제공하는 starter라 서버 수명 주기, 종료 유예, 헬스 서비스, 인터셉터 정렬을 직접 짜지 않는다. grpc-java와 grpc-kotlin을 직접 구성하는 안은 이것들을 모두 직접 맡아야 한다
- JWT 인증을 그대로 쓰면 realtime이 core의 서명 키로 서비스 JWT를 발급받아야 한다. [ADR-0009](0009-auth-grpc-shared-token.md)가 서명 키를 하나 더 관리하는 비용 때문에 공유 토큰을 고른 결정이 그대로 유효하다
- 토큰이 비어 있을 때 열어 두면 설정 누락이 곧 무인증 서버가 된다
- Docker 컨텍스트가 `services/core`이면 `../../proto`가 이미지 빌드에 들어오지 않는다. 계약을 `services/core`로 복사해 두면 realtime과 두 벌이 되어 어긋난다

## 결과

- 얻는 것: 서버 코드가 적고(서비스, 인터셉터, 조회), 계약이 한 곳에서 core와 realtime으로 생성된다
- 감수하는 것: Spring Boot의 gRPC 자동 설정이 바뀌면 제외할 설정 이름도 따라가야 한다. 빌드 컨텍스트가 루트라서 `services/core/Dockerfile.dockerignore`로 필요한 것만 들인다. 이미지 빌드마다 `proto/`가 변경 감지 대상이 된다
- TLS는 아직 없다. 서버를 나누기 전에 mTLS로 바꾸는 새 ADR을 쓴다 ([ADR-0009](0009-auth-grpc-shared-token.md))
