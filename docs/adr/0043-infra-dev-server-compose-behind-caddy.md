# 공용 개발 서버는 VM 한 대에 Compose를 띄우고 호스트의 Caddy로 TLS를 종단한다

승인 | 2026-12-10 | 관련 RFC: 없음

## 상황

FE가 Vercel(`https://`)에 배포되면서, 팀원과 FE가 함께 붙을 공용 개발 서버가 필요해졌다. 팀은 AWS Lightsail 인스턴스(Ubuntu 24.04, 2 vCPU, 4GB) 한 대를 마련했다.

- `https` 페이지에서 `http`·`ws`로 보내는 요청은 브라우저가 Mixed Content로 막는다. 그래서 REST와 WebSocket은 TLS로 받아야 한다.
- 구매한 도메인은 없다. Let's Encrypt는 IP 주소에도 인증서를 주지만 유효 기간 160시간짜리(`shortlived` 프로필)뿐이다.
- 음성(WebRTC)은 HTTP가 아니라서 리버스 프록시를 거칠 수 없다. 서버의 UDP·TCP 50000으로 직접 받는다.
- 로컬 통합 실행용 루트 `compose.yaml`이 이미 있고, 환경 변수로 바인딩 주소, 공개 IP, `iss`·`aud`, 허용 Origin을 바꿀 수 있다.
- core에는 CORS 설정이 없고, 리프레시 토큰 쿠키는 `SameSite=Strict`다.
- [ADR-0011](0011-auth-no-gateway.md)은 v1에 리버스 프록시를 두지 않기로 했다. 이 ADR은 공용 개발 서버에만 해당하고 ADR-0011을 대체하지 않는다. 운영 서버 구조는 따로 정한다.

## 결정

- 루트 `compose.yaml`을 그대로 VM에 띄우고, 서버 전용 값은 `.env`로만 준다.
- 호스트에 Caddy를 설치해 `https`·`wss`(443)를 종단한다. `/ws*`는 realtime(8081)으로, 나머지는 core(8080)로 넘긴다.
- 도메인은 공인 IP를 담은 `<IP>.nip.io`를 쓴다.
- 외부에는 TCP 22·80·443과 UDP·TCP 50000만 연다.
- FE는 REST를 같은 출처 `/api`로 부르고 Vercel rewrite가 서버로 넘긴다. WebSocket은 FE 출처에서 서버에 직접 붙는다.

## 이유

- **Compose 재사용**: 서버용 구성 파일을 따로 두면 로컬과 서버가 어긋난다. 지금 `compose.yaml`은 환경 변수만으로 서버에 맞출 수 있어, E2E도 같은 구성을 로컬과 서버에서 똑같이 시험한다.
- **Caddy**: 사이트 주소만 적으면 인증서를 받고 갱신하며 HTTP를 HTTPS로 넘긴다([Automatic HTTPS](https://caddyserver.com/docs/automatic-https): "By default, Caddy serves all sites over HTTPS", "Caddy keeps all managed certificates renewed and redirects HTTP … to HTTPS … automatically"). WebSocket도 `reverse_proxy` 하나로 넘어간다.
  - 버린 대안 Nginx: 인증서 발급·갱신에 certbot을 따로 두고 갱신 작업을 관리해야 한다.
  - 버린 대안 realtime·core가 직접 TLS를 갖기: 두 서버가 443을 나눠 가질 수 없고, 인증서 갱신을 두 언어로 각각 구현해야 한다.
- **nip.io**: 도메인을 사지 않고도 보통 유효 기간의 Let's Encrypt 인증서를 받는다. IP가 바뀌면 도메인도 바뀌므로 고정 IP를 붙인다. 발급 한도에 걸리면 같은 방식의 `sslip.io`로 바꾼다.
  - 버린 대안 IP 주소 인증서: 160시간마다 갱신해야 하고, Caddy에서 ACME 프로필 지정(`profile`)은 실험 기능이며, Caddy 자동 HTTPS는 IP 주소를 공개 인증서 대상으로 보지 않아([Automatic HTTPS](https://caddyserver.com/docs/automatic-https) "Hostname requirements") 설정이 늘어난다.
- **FE는 같은 출처 `/api`, WebSocket은 직접**: rewrite를 거치면 브라우저에는 같은 출처 요청이라 CORS가 필요 없고 `SameSite=Strict` 쿠키도 그대로 실린다. WebSocket은 쿠키가 아니라 일회용 티켓으로 인증하고, 브라우저가 교차 출처 WebSocket을 막지 않는 대신 서버가 `Origin`을 검사하므로(RFC 6455 10.2절) realtime의 `REALTIME_ORIGINS`로 충분하다.
  - 버린 대안 core에 CORS와 교차 사이트 쿠키(`SameSite=None`) 두기: 인증 설계(쿠키 정책)를 개발 서버 때문에 바꾸게 된다.
- **Caddy를 컨테이너가 아니라 호스트에 둠**: systemd로 부팅할 때 스스로 뜨고, 인증서는 Caddy가 호스트에 저장한다.
  - 버린 대안 `compose.yaml`에 Caddy 서비스를 `profiles`로 두고 서버 `.env`의 `COMPOSE_PROFILES`로만 켜기: 로컬 동작은 그대로지만, `compose.yaml`에 `restart` 정책이 없어 재부팅하면 Caddy까지 손으로 띄워야 하고 인증서 볼륨을 따로 관리해야 한다.

## 결과

- 얻는 것: 서버를 세우는 일이 Docker·Caddy 설치, `.env`, `Caddyfile` 하나로 끝난다(`DEPLOY.md`). 로컬과 서버가 같은 구성이라 E2E 결과를 그대로 믿을 수 있다.
- 감수하는 것:
  - VM 한 대라 장애점이 하나이고 백업이 없다.
  - `compose.yaml`에 `restart` 정책이 없어 재부팅하면 컨테이너를 손으로 띄워야 한다.
  - `BIND_HOST=0.0.0.0`이라 8080·8081이 모든 인터페이스에 바인딩된다. Lightsail 방화벽은 공인 IP로 들어오는 트래픽만 거르고, 같은 계정·리전의 Lightsail 리소스나 피어링된 VPC에서 사설 IP로 오는 트래픽은 거르지 않는다([Lightsail 방화벽](https://lightsail.aws.amazon.com/ls/docs/en_us/articles/understanding-firewall-and-port-mappings-in-amazon-lightsail)). 같은 리전에 다른 리소스를 두지 않는 동안만 막혀 있다.
  - nip.io와 sslip.io는 Public Suffix List에 없어, Let's Encrypt 발급 한도(등록 도메인당 7일 50장)를 그 서비스를 쓰는 모든 사용자와 함께 쓴다.
  - core가 보는 remote address가 모든 요청에서 프록시 주소가 된다. ADR-0011의 IP별 요청 제한을 구현하면 이 서버에서는 모든 사용자가 IP 하나로 묶인다.
  - core가 `local` 프로필이라 Swagger와 시험 계정이 열려 있고 서명 키가 재시작마다 바뀐다. 운영 서버로 쓰기 전에 바꾼다.
  - 서버 주소가 nip.io 도메인에 그대로 드러난다.
