# 공용 개발 서버 배포

팀원과 FE가 함께 쓰는 공용 개발 서버를 세우고, 새 버전을 배포하고, 시연방을 운영하는 절차다. 구성과 그렇게 한 이유는 [인프라 설계](docs/design/infra.md) "공용 개발 서버"와 [ADR-0043](docs/adr/0043-infra-dev-server-compose-behind-caddy.md)에 있다.

서버 주소, 도메인, SSH 키, 토큰, 비밀번호는 이 레포에 적지 않고 팀 비공개 공간에 둔다. 아래에서는 `<서버IP>`, `<도메인>`, `<시험 계정 비밀번호>`로 쓴다. 시연방 ID는 방 목록에 나오는 값이라 감추지 않지만, 서버마다 달라 `<시연방 ID>`로 쓴다. 도메인은 `<서버IP>.nip.io`다.

## 1. Lightsail 인스턴스

- Ubuntu 24.04 LTS. 지금 서버는 2 vCPU, 4GB 메모리다. core 이미지를 서버에서 Gradle로 빌드하므로 메모리를 이보다 줄이지 않는다.
- 고정 IP(Static IP)를 붙인다. 고정 IP가 없으면 인스턴스를 멈췄다 켤 때 공인 IP가 바뀌어 `.env`, 도메인, FE 설정을 모두 다시 맞춰야 한다.
- Networking 탭의 IPv4 방화벽([Lightsail 문서](https://lightsail.aws.amazon.com/ls/docs/en_us/articles/understanding-firewall-and-port-mappings-in-amazon-lightsail))을 아래만 남긴다. IPv6를 켰다면 IPv6 규칙도 같게 둔다.

| 프로토콜 | 포트 | 용도 |
| --- | --- | --- |
| TCP | 22 | SSH. 가능하면 접속할 IP만 허용 |
| TCP | 80 | HTTPS 리다이렉트, Let's Encrypt HTTP-01 인증 |
| TCP | 443 | REST(`/api`), WebSocket(`/ws`), 관리자 페이지(`admin.<도메인>`) |
| UDP | 50000 | WebRTC 음성 |
| TCP | 50000 | WebRTC 음성(UDP가 막힌 네트워크의 ICE-TCP) |

8080, 8081, 8082, 5432, 9090은 열지 않는다.

서버에 접속해서(아래 "2. SSH 접속") UDP 수신 버퍼 한도가 4MB(`4194304`) 이상인지 확인한다. realtime은 음성 UDP 소켓에 4MB를 요청하는데, 한도가 더 작으면 에러 없이 한도까지만 커져서 방이 많을 때 음성 패킷이 버려질 수 있다.

```bash
sysctl net.core.rmem_max
```

4MB보다 작으면 한도를 올리고, realtime이 이미 떠 있으면 다시 시작한다.

```bash
echo 'net.core.rmem_max = 4194304' | sudo tee /etc/sysctl.d/99-moing.conf
sudo sysctl -p /etc/sysctl.d/99-moing.conf
```

## 2. SSH 접속

인스턴스의 SSH 키(`.pem`)는 각자 `~/.ssh/`에 두고 `chmod 600`한다. 레포 폴더 안에 두지 않는다. `~/.ssh/config`:

```
Host <별칭>
  HostName <서버IP>
  User ubuntu
  IdentityFile ~/.ssh/<키 파일>.pem
  IdentitiesOnly yes
```

## 3. Docker 설치

[Docker 공식 문서](https://docs.docker.com/engine/install/ubuntu/)의 apt 저장소 방법으로 `docker-ce`와 `docker-compose-plugin`을 설치한다. `compose.yaml`이 `depends_on.restart`를 쓰므로 Compose v2.17 이상이어야 한다.

```bash
sudo usermod -aG docker ubuntu   # 다시 로그인한 뒤부터 sudo 없이 docker를 쓴다
docker compose version
```

## 4. 코드와 `.env`

```bash
git clone https://github.com/depromeet/19th-team5-server.git ~/19th-team5-server
cd ~/19th-team5-server   # 기본 브랜치 develop
```

레포 루트에 `.env`를 만든다. `.env`는 `.gitignore`에 들어 있다. 변수의 뜻은 [인프라 설계](docs/design/infra.md) "환경 변수"와 "공용 개발 서버"에 있다.

```bash
BIND_HOST=0.0.0.0
REALTIME_PUBLIC_IP=<서버IP>
CORE_ISSUER=https://<도메인>
REALTIME_AUDIENCE=wss://<도메인>
REALTIME_ORIGINS=http://localhost:*,http://127.0.0.1:*,https://<FE 도메인>
REALTIME_CORE_TOKEN=<openssl rand -hex 32로 만든 값>
SPRING_PROFILES_ACTIVE=dev   # core가 dev 프로필로 뜬다. Swagger UI, 시험 계정, 임시 서명 키가 켜지고 로컬 S3 버킷 초기화는 꺼진다
DEV_SEED_PASSWORD=<시험 계정 비밀번호>   # 공개된 기본값 1234 대신 쓴다
EMAIL_CODE_SECRET=<openssl rand -hex 32로 만든 값>   # 이메일 인증코드 HMAC 키. 기본값이면 core가 기동을 거부한다. 레포, 채팅에 적지 않는다
DB_PASSWORD=<openssl rand -hex 24로 만든 값>   # 공개된 기본값 core 대신 쓴다. 이미 떠 있는 서버는 아래 "DB 비밀번호 바꾸기"의 순서를 지킨다
REALTIME_DEMO_INTERVIEW_IDS=<시연방 ID>,<시연방 ID>   # 아래 "시연방"에서 방을 만든 뒤 쉼표로 이어 넣는다
```

포트폴리오 PDF를 실제 S3에 두려면 아래 항목을 더한다. 설정하지 않으면 컨테이너 안의 SeaweedFS(로컬 S3)를 쓴다.

```bash
S3_ENDPOINT=                 # 빈 값으로 정의한다. 지우면 SeaweedFS 주소가 기본값으로 쓰인다
S3_PUBLIC_ENDPOINT=          # 위와 같다
S3_BUCKET=moing-portfolio-dev
S3_RECORDING_BUCKET=moing-recording-dev
S3_REGION=ap-southeast-2
S3_PATH_STYLE=false
S3_ACCESS_KEY=<IAM 사용자 moing-dev-portfolio-s3의 액세스 키 ID>
S3_SECRET_KEY=<위 키의 시크릿>
COMPOSE_FILE=compose.yaml:compose.server.yaml   # 실제 S3를 쓰므로 로컬 S3(SeaweedFS) 컨테이너를 띄우지 않는다
```

답변 녹음 버킷은 따로 만든다. 비공개로 만들고 같은 IAM 사용자에게 `s3:PutObject`, `s3:GetObject`, `s3:DeleteObject`, `s3:ListBucket`을 주고, 포트폴리오 버킷과 같은 CORS를 건 뒤, `recording-uploads/`를 1일 뒤 지우는 수명 규칙을 건다. `portfolios/`와 마찬가지로 `recordings/`에는 수명 규칙을 걸지 않는다.

`COMPOSE_FILE`은 [`compose.server.yaml`](compose.server.yaml)을 겹쳐 SeaweedFS를 꺼 두고 core가 그것을 기다리지 않게 한다. 이 줄이 없으면 쓰지 않는 SeaweedFS 컨테이너가 서버 메모리를 차지하고, `BIND_HOST=0.0.0.0`이라 8333 포트도 열린다. `required: false`가 Compose 2.20 이상을 요구하므로 서버에서 `docker compose version`으로 확인한다. 이후 모든 `docker compose` 명령은 이 줄을 `.env`에서 읽어 같은 구성으로 동작한다.

이미 SeaweedFS 컨테이너를 띄운 적이 있는 환경이라면 `.env`를 바꾼 뒤 `up` 전에 한 번 멈춘다. 프로필이 꺼진 서비스의 기존 컨테이너는 `up`이 멈추지 않아 메모리와 8333 포트가 그대로 남는다. 처음 배포하는 서버에는 필요 없다.

```bash
docker compose --profile local-s3 stop seaweedfs
```

`dev` 프로필에서는 core가 버킷이나 CORS를 만들거나 덮어쓰지 않으므로 `S3_INIT_BUCKET`은 적지 않는다(`local` 프로필 전용 값이다). `REALTIME_CORE_TOKEN`, `DB_PASSWORD`, `DEV_SEED_PASSWORD`는 반드시 새 값으로 적는다. 없으면 공개된 기본값(`local-dev-token`, `core`, `1234`)이 쓰이는데, `local`이 아닌 프로필의 core는 이 값이면 기동을 거부한다(`InsecureDefaultsGuard`). 로그에는 어느 항목인지 이름만 나오고 값은 나오지 않는다. S3 키는 검사하지 않는다(위의 SeaweedFS를 쓰면 더미 키가 정상이다).

`.env`는 서버에서 직접 편집하고 `chmod 600 .env`로 권한을 줄인다. 키는 레포, Notion, 채팅에 적지 않는다.

키를 교체할 때는 IAM 사용자가 액세스 키를 두 개까지 가질 수 있는 점을 쓴다. 새 키를 만들어 `.env`에 넣고 `docker compose up -d --wait`로 core를 다시 만든 뒤, 업로드가 되는 것을 확인하고 옛 키를 비활성화한다. 문제가 없으면 옛 키를 삭제한다. 유출이 의심되면 확인보다 비활성화를 먼저 한다.

### DB 비밀번호 바꾸기

Postgres는 `POSTGRES_PASSWORD`를 데이터 볼륨을 **처음 만들 때만** 적용한다. 이미 떠 있는 서버에서 `.env`만 바꿔 다시 띄우면 DB 안의 비밀번호는 그대로인데 core는 새 값으로 접속해 기동에 실패한다. 그래서 DB의 비밀번호를 먼저 바꾸고 `.env`를 바꾼다. 서버에서 실행한다. 값은 화면에 출력하지 않는다.

```bash
cd ~/19th-team5-server
cp .env .env.bak && chmod 600 .env.bak
NEW=$(openssl rand -hex 24)
docker compose exec -T postgres psql -U core -d core -c "ALTER ROLE core PASSWORD '$NEW'"
printf 'DB_PASSWORD=%s\n' "$NEW" >> .env
unset NEW
docker compose up -d --wait
```

`.env`의 `DB_PASSWORD` 줄이 이미 있으면 새로 덧붙이지 말고 그 줄을 바꾼다. `postgres` 컨테이너의 환경이 바뀌므로 `up`이 postgres와 core를 다시 만든다(데이터 볼륨은 그대로). 끝나면 `/actuator/health`가 `UP`이고 로그인이 되는지 본다.

실패하면 `.env`의 `DB_PASSWORD`를 DB에 적용된 값에 맞춰 다시 `docker compose up -d --wait`를 한다. `core`로는 되돌리지 않는다. 비밀번호가 `core`이면 core가 기동을 거부한다. 가드가 없는 이전 버전으로 돌아가야 하면 이전 커밋을 `git checkout`한 뒤 `docker compose up -d --build --wait`를 한다.

값을 나중에 알아야 하면(DB에 직접 접속할 때) 서버의 `.env`에서 읽는다. 키처럼 레포, Notion, 채팅에 적지 않는다.

`.env.bak`에는 옛 비밀번호가 평문으로 남는다. 로그인과 `/actuator/health`를 확인해 되돌릴 일이 없다고 판단하면 바로 지운다.

```bash
rm .env.bak
```

### 서명 키 (Secrets Manager)

기본값은 core가 켜질 때마다 만드는 임시 키다. 재시작하면 로그인이 모두 풀린다. 실사용자 데이터를 넣기 전에 Secrets Manager로 바꾼다([ADR-0010](docs/adr/0010-auth-signing-key-in-secrets-manager.md)). 개인키는 `.env`에 두지 않는다. `.env`에는 시크릿의 이름과, 그 시크릿 하나만 읽을 수 있는 IAM 사용자의 키를 둔다.

시크릿에는 아래 JSON을 넣는다. `pem`은 PKCS#8(`BEGIN PRIVATE KEY`)이고 `kid`는 `YYYY-MM-keyN` 형식이다.

```json
{"signing_kid":"2026-12-key1","keys":[{"kid":"2026-12-key1","pem":"-----BEGIN PRIVATE KEY-----\n...\n-----END PRIVATE KEY-----"}]}
```

**만들기** (AWS 담당자가 한다. 키는 채팅, 레포, Notion에 적지 않는다)

1. 맥이나 서버가 아닌 곳에서 키 파일을 권한 600으로 만든다. 값은 화면에 출력하지 않는다.

```bash
umask 077
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out key.pem
python3 -c "import json;p=open('key.pem').read().strip();json.dump({'signing_kid':'2026-12-key1','keys':[{'kid':'2026-12-key1','pem':p}]},open('secret.json','w'))"
shred -u key.pem 2>/dev/null || rm -P key.pem   # macOS는 rm -P
```

2. AWS CloudShell(팀 계정, 서버와 같은 리전)에 `secret.json`을 올리고 시크릿을 만든다. 올린 뒤 맥과 CloudShell의 파일을 모두 지운다.

```bash
aws secretsmanager create-secret --name moing/dev/jwt-signing --secret-string file://secret.json --region ap-southeast-2
shred -u secret.json 2>/dev/null || rm -f secret.json
```

3. 이 시크릿 하나만 읽는 IAM 사용자를 만든다.

```bash
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
aws iam create-user --user-name moing-core-dev-reader
aws iam put-user-policy --user-name moing-core-dev-reader --policy-name read-jwt-signing --policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"arn:aws:secretsmanager:ap-southeast-2:'"$ACCOUNT"':secret:moing/dev/jwt-signing-*"}]}'
aws iam create-access-key --user-name moing-core-dev-reader
```

액세스 키는 마지막 명령의 출력에 한 번만 나온다. 서버 `.env`에 직접 입력하고 화면을 지운다.

**서버 `.env`에 더하기**

```bash
SIGNING_KEY_SOURCE=secretsmanager
SIGNING_KEY_SECRET_ID=moing/dev/jwt-signing
SIGNING_KEY_REGION=ap-southeast-2
SIGNING_KEY_AWS_ACCESS_KEY=<moing-core-dev-reader의 액세스 키 ID>
SIGNING_KEY_AWS_SECRET_KEY=<위 키의 시크릿>
```

`source`가 `secretsmanager`인데 시크릿 이름이나 리전이 비어 있거나, 시크릿을 읽지 못하거나 형식이 틀리면 core가 켜지지 않는다. 로그에는 시크릿 이름과 이유만 나오고 키 값은 나오지 않는다. 액세스 키와 시크릿 키는 함께 주거나 함께 비운다(비우면 AWS 기본 체인을 쓴다).

**확인**

```bash
docker compose up -d --wait core realtime
curl -s https://<도메인>/.well-known/jwks.json
```

`kid`가 시크릿의 `2026-12-key1`이고 `local-key1`이 아니어야 한다. 응답에 `n`, `e`만 있고 `d`, `p`, `q`는 없어야 한다. core가 재시작하면 realtime도 함께 재시작한다(`compose.yaml`의 `restart: true`).

**교체**는 ADR-0010의 4단계를 따른다. 시크릿 값을 `put-secret-value`로 바꾼 뒤 core를 재시작하는 것을 단계마다 반복한다. 유출이 의심되면 목록을 새 키 하나로 바꾸고 `signing_kid`도 그 키로 바꾼 뒤 core와 realtime을 재시작한다. 읽기 전용 IAM 사용자의 키는 위 S3 키와 같은 방식(새 키 → 교체 → 옛 키 비활성화)으로 바꾼다.

### 인증 메일 (Amazon SES)

SMTP를 켜기 전에는 인증코드가 `111111`로 고정되고 메일은 가지 않는다. 이메일만 알면 그 계정의 비밀번호를 바꿀 수 있으므로 실사용자 데이터를 넣기 전에 켠다([ADR-0062](docs/adr/0062-auth-send-verification-email-with-ses-smtp.md)).

**준비** (AWS 담당자가 한다)

1. 도메인을 사고 SES에 도메인 identity로 등록한다. SES가 알려 주는 DKIM CNAME 3개와 DMARC TXT(`_dmarc.<메일 도메인>`, `v=DMARC1; p=none;`)를 DNS에 넣는다.
2. [production access](https://docs.aws.amazon.com/ses/latest/dg/request-production-access.html)를 신청한다. 메일 종류는 거래(transactional)다. 승인 전에는 인증해 둔 주소로만 하루 200통까지 보낼 수 있다.
3. 계정 수준 차단 목록이 반송과 신고에 켜져 있는지 확인한다.
4. SES 콘솔에서 SMTP 자격 증명을 만든다. IAM 액세스 키와 다른 값이다. 채팅, 레포, Notion에 적지 않는다.

**켜기:** 서버 `.env`에 아래를 넣고 [새 버전 배포](#새-버전-배포)처럼 core를 다시 만든다.

```bash
EMAIL_FIXED_CODE=            # 빈 값으로 정의한다. 지우면 111111이 기본값으로 쓰인다
SMTP_HOST=email-smtp.<리전>.amazonaws.com
SMTP_USERNAME=<SES SMTP 사용자 이름>
SMTP_PASSWORD=<SES SMTP 비밀번호>
EMAIL_FROM=no-reply@<메일 도메인>
```

**SMTP를 켜기 전 선행 조건:** 발송 API에는 호출자별·전체 요청 제한이 있다([ADR-0066](docs/adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)). 아래 "요청 제한의 비밀 헤더"를 먼저 끝낸다. 빠지면 FE 사용자 전체가 Vercel 주소 몇 개의 한도를 나눠 써서 정상 가입이 막힌다.

#### 요청 제한의 비밀 헤더

1. `openssl rand -hex 32`로 값을 만들어 서버 `.env`에 `ORIGIN_SECRET=<값>`으로 넣고 core를 다시 만든다. 레포, 채팅, Notion에 적지 않는다.
2. FE의 Vercel 환경 변수 `ORIGIN_SECRET`에 같은 값을 넣고, [8. FE 연동](#8-fe-연동)의 `vercel.json`을 배포한다. 환경 변수만 넣으면 헤더가 붙지 않는다.
3. 프리뷰 배포에서 확인한다. 로그인·화면 새로고침·알림 스트림이 그대로 동작해야 한다.
4. 호출자가 IP별로 나뉘는지 확인한다. 아래 두 가지가 모두 맞아야 한다. 주소는 매번 다른 `@example.com`을 쓰고 `purpose`는 `PASSWORD_RESET`으로 한다(가입되지 않은 주소라 메일이 가지 않는다).
   - 컴퓨터에서 `x-real-ip`를 매번 다른 값으로 넣어 21번 부르면 21번째가 `429 TOO_MANY_REQUESTS`다. 넣은 값이 무시된다는 뜻이다.
   - 바로 이어서 다른 네트워크(휴대폰 LTE 등)에서 한 번 부르면 `204`다. 여기서 `429`면 사용자들이 Vercel 주소의 한도를 나눠 쓰는 것이다.

   하나라도 다르면 `ORIGIN_SECRET`이 양쪽에서 같은지, `vercel.json`이 배포됐는지 확인하기 전에는 SMTP를 켜지 않는다.

고정 코드와 SMTP를 함께 두거나, SMTP 값이 일부만 있거나, 둘 다 없으면 core가 켜지지 않는다. 켠 뒤에는 Gmail과 네이버 주소로 가입과 비밀번호 재설정을 해 보고 스팸함도 확인한다. 발송 실패는 응답에 드러나지 않으므로 `docker compose logs core | grep '인증 메일'`로 본다.

### gRPC 토큰 바꾸기

`REALTIME_CORE_TOKEN`은 realtime이 core를 부를 때 보내는 공유 토큰이다([ADR-0009](docs/adr/0009-auth-grpc-shared-token.md)). `compose.yaml`이 같은 변수를 core(`AUTH_GRPC_TOKENS`)와 realtime에 모두 넘기므로 `.env`의 한 줄만 바꾸면 둘이 함께 바뀐다. 한쪽만 바뀌면 모든 gRPC 호출이 `UNAUTHENTICATED`로 거절되므로 같은 `up`에서 둘을 함께 다시 만든다.

core가 옛 토큰과 새 토큰을 함께 받을 수는 있지만(`AUTH_GRPC_TOKENS`는 쉼표 목록), `compose.yaml`이 한 변수만 넘겨서 지금 구성으로는 겹쳐 둘 수 없다. 그래서 바꾸는 동안 realtime이 다시 뜰 때까지 연결이 끊긴다. realtime을 다시 만들면 열린 방과 음성이 모두 끊기므로 시연이나 면접 중에는 하지 않는다. 서버에서 실행하고 값은 화면에 출력하지 않는다.

```bash
cd ~/19th-team5-server
cp .env .env.bak && chmod 600 .env.bak
NEW=$(openssl rand -hex 32)
sed -i "s|^REALTIME_CORE_TOKEN=.*|REALTIME_CORE_TOKEN=$NEW|" .env
unset NEW
docker compose up -d --wait
```

`.env`에 `REALTIME_CORE_TOKEN` 줄이 없으면 `sed`가 아무것도 바꾸지 않으므로(기본값 `local-dev-token`이 쓰이던 상태라 core는 이미 기동을 거부했을 것이다) 먼저 줄을 추가한다. 끝나면 core와 realtime이 healthy인지, 방에 입장되는지(realtime이 core에 참가자를 물어본다) 본다. 토큰이 어긋나면 realtime의 gRPC 호출이 `UNAUTHENTICATED`로 실패한다. 확인이 끝나면 `rm .env.bak`으로 옛 토큰이 든 백업을 지운다.

### 시험 계정 비밀번호 바꾸기

`DEV_SEED_PASSWORD`는 `dev` 프로필의 시험 계정(`@moing.test`) 비밀번호다. core는 켜질 때마다 시험 계정의 비밀번호 해시를 이 값으로 맞추므로(`DevSeedRunner`), DB를 건드리지 않고 `.env`만 바꾸고 core를 다시 만들면 된다.

```bash
cd ~/19th-team5-server
cp .env .env.bak && chmod 600 .env.bak
NEW=$(openssl rand -hex 12)
sed -i "s|^DEV_SEED_PASSWORD=.*|DEV_SEED_PASSWORD=$NEW|" .env
unset NEW
docker compose up -d --wait core
```

core를 다시 만들면 `dev` 프로필의 서명 키가 새로 만들어져 로그인이 모두 풀리고, 시험 데이터도 지우고 다시 만든다. 바뀐 비밀번호는 서버 `.env`를 직접 열어 확인하고 팀 비공개 공간으로 공유한다. 레포, Notion, 채팅에는 적지 않는다. 확인이 끝나면 `rm .env.bak`.

## 5. 띄우기

```bash
docker compose up -d --build --wait
docker compose ps   # 네 서비스가 Up, core·postgres는 healthy
```

## 6. Caddy

[Caddy 공식 문서](https://caddyserver.com/docs/install#debian-ubuntu-raspbian)의 apt 저장소 방법으로 설치한다. systemd 서비스로 등록되어 부팅할 때 뜬다. `/etc/caddy/Caddyfile`을 아래로 바꾼다.

```
<도메인> {
	handle /ws* {
		reverse_proxy 127.0.0.1:8081
	}
	handle {
		reverse_proxy 127.0.0.1:8080
	}
}

admin.<도메인> {
	reverse_proxy 127.0.0.1:8082
}
```

`nip.io`는 앞에 이름을 붙인 `admin.<서버IP>.nip.io`도 같은 IP로 알려 주므로 DNS에 따로 더할 것이 없다. 인증서는 Caddy가 이 호스트로 따로 받는다.

```bash
sudo caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
sudo systemctl reload caddy
sudo journalctl -u caddy --since "-5min" | grep "certificate obtained"
```

Caddy가 설정을 다시 읽으면 열린 WebSocket이 모두 끊긴다. 시연이나 면접 중에는 `reload`하지 않는다.

`nip.io`에서 Let's Encrypt 발급 한도에 걸리면 도메인을 `<서버IP>.sslip.io`로 바꾸고, `.env`의 `CORE_ISSUER`·`REALTIME_AUDIENCE`와 FE 설정도 함께 바꾼다.

## 7. 확인

로컬에서 실행한다.

```bash
curl -s https://<도메인>/actuator/health                        # {"status":"UP",...}
curl -s -o /dev/null -w '%{http_code}\n' https://<도메인>/ws     # 401 (티켓 없음)
curl -s -o /dev/null -w '%{http_code}\n' https://<도메인>/swagger-ui/index.html   # 200 (API 문서, dev 프로필)
curl -s -o /dev/null -w '%{http_code}\n' https://admin.<도메인>/login   # 200 (관리자 페이지)
```

관리자 페이지는 브라우저로 `https://admin.<도메인>`을 열어 운영자 시험 계정(`admin1@moing.test`)으로 로그인되는지도 본다.

전체 스택 E2E(인증, 시연방 면접, 음성)를 서버에 대고 돌린다. 음성이 붙은 경로(`udp <서버IP>:50000` 등)가 로그에 남는다.

```bash
cd test
export E2E_CORE_URL=https://<도메인> E2E_REALTIME_URL=wss://<도메인> E2E_DEMO_INTERVIEW_ID=<시연방 ID 하나> E2E_SEED_PASSWORD=<시험 계정 비밀번호>
go test -tags=e2e -count=1 -v ./e2e/protocol
cd e2e/browser && npm install && E2E_APP_ORIGIN=https://<FE 도메인> npm test
```

서버가 인증 메일을 실제로 보내면(`SMTP_HOST`) 코드를 알 수 없으므로 `export E2E_SKIP_SIGNUP=1`을 더한다. 회원을 새로 가입시키는 인증, 면접 수명 주기, 로비 시나리오를 건너뛴다.

**포트폴리오 업로드**(core의 Kotlin E2E)는 서버의 `.env`, 실제 S3의 서명, 버킷 CORS, IAM 키 권한을 한 번에 확인한다. 시험 PDF를 올리고 내려받은 뒤 지운다. `E2E_EXPECT_UPLOAD_HOST`는 업로드 URL이 실제 S3를 가리키는지, `E2E_APP_ORIGIN`은 버킷 CORS가 이 FE 도메인을 허용하는지 본다.

```bash
cd "$(git rev-parse --show-toplevel)/services/core"
E2E_CORE_URL=https://<도메인> E2E_SEED_PASSWORD=<시험 계정 비밀번호> \
E2E_EXPECT_UPLOAD_HOST=<버킷>.s3.<리전>.amazonaws.com E2E_APP_ORIGIN=https://<FE 도메인> \
  ./gradlew cleanTest test --tests 'com.depromeet.core.e2e.PortfolioE2eTest'
```

비밀번호를 명령줄에 쓰면 셸 기록에 남으니, `read -s`로 변수에 받아 `export`하는 편이 낫다. `E2E_CORE_URL`이 없으면 이 테스트는 건너뛴다. 환경 변수는 Gradle의 입력이 아니라서 `cleanTest` 없이 같은 코드를 다시 돌리면 이전 결과(건너뜀 포함)를 재사용한다.

버킷을 만들거나 바꾼 뒤에는 위 테스트에 더해 아래를 확인한다. 로그인 없이 되는 확인이다.

- CORS: 허용할 origin으로 `curl -s -o /dev/null -w '%{http_code}\n' -X OPTIONS <버킷 주소>/portfolio-uploads/x.pdf -H 'Origin: <origin>' -H 'Access-Control-Request-Method: PUT' -H 'Access-Control-Request-Headers: content-type'`가 `200`, 허용하지 않는 origin은 `403`
- Lifecycle: `portfolio-uploads/` 아래 객체를 HEAD했을 때 `Expiration` 헤더에 규칙 ID가 있고, `portfolios/` 아래에는 없다
- 서버용 IAM 키: 객체 올리기·읽기·삭제와 없는 키의 HEAD(404, 403이면 `ListBucket` 누락)는 되고, 버킷 생성·CORS 변경·IAM 조회는 `AccessDenied`

가입 시나리오를 돌렸다면(`111111`을 쓰는 서버) `e2e-*@example.com` 회원이 남는다. 서버에서 지운다.

```bash
docker compose exec -T postgres psql -U core -d core -c "
begin;
delete from ticket_transaction where member_id in (select id from member where email like 'e2e-%@example.com');
delete from member_term_agreement where member_id in (select id from member where email like 'e2e-%@example.com');
delete from refresh_token where member_id in (select id from member where email like 'e2e-%@example.com');
delete from refresh_token_family where member_id in (select id from member where email like 'e2e-%@example.com');
delete from service_review where member_id in (select id from member where email like 'e2e-%@example.com');
delete from member where email like 'e2e-%@example.com';
commit;"
```

**알림 스트림(SSE)**은 Vercel을 거쳐도 끊기지 않는지 확인한다. FE 도메인으로 로그인해 받은 액세스 토큰을 `TOKEN`에 두고 2분 이상 지켜본다. 토큰은 기록에 남기지 않는다.

```bash
curl -N -H "Authorization: Bearer $TOKEN" https://<FE 도메인>/api/v1/notifications/stream
```

브라우저는 압축을 요청하므로 `--compressed`를 붙여서도 한 번 확인한다. `:connected`가 바로 보이고 `:heartbeat`가 30초마다 오면 정상이다. 지켜보는 동안 그 계정이 예약한 방을 운영자가 취소해 `event:notification`이 오는지도 본다. 한꺼번에 몰려 오거나 중간에 끊기면 `https://<도메인>/api/v1/notifications/stream`으로 직접 확인해, 직접 연결이 정상이면 FE가 스트림만 Caddy 주소로 붙는 경로를 연다(CORS 설정이 필요하다).

## 8. FE 연동

FE는 REST를 같은 출처 `/api`로 부르고 Vercel이 서버로 넘긴다. WebSocket은 서버에 직접 붙는다. 이유는 [인프라 설계](docs/design/infra.md) "공용 개발 서버".

`vercel.json`(`/api` 규칙이 SPA 폴백보다 앞). `/api` 요청에는 요청 제한이 쓰는 `X-Origin-Secret` 헤더를 붙인다([ADR-0066](docs/adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)). [Vercel 문서](https://vercel.com/docs/rewrites)의 `routes` transforms를 따른 것이고 **아직 배포해 보지 않았다.** `routes`는 `rewrites`와 함께 쓰지 못할 수 있어 SPA 폴백까지 `routes`로 적는다.

```json
{
  "routes": [
    {
      "src": "/api/(.*)",
      "dest": "https://<도메인>/api/$1",
      "transforms": [
        {
          "type": "request.headers",
          "op": "set",
          "target": { "key": "x-origin-secret" },
          "args": "$ORIGIN_SECRET",
          "env": ["ORIGIN_SECRET"]
        }
      ]
    },
    { "handle": "filesystem" },
    { "src": "/(.*)", "dest": "/index.html" }
  ]
}
```

| Vercel 환경 변수 | 값 |
| --- | --- |
| `ORIGIN_SECRET` | 서버 `.env`의 `ORIGIN_SECRET`과 같은 값. `VITE_`를 붙이지 않는다 |
| `VITE_API_BASE_URL` | 비움 |
| `VITE_REALTIME_URL` | `wss://<도메인>/ws` |
| `VITE_DEMO_ROOM_IDS` | `<시연방 ID>,<시연방 ID>` (realtime의 `REALTIME_DEMO_INTERVIEW_IDS`와 같은 값) |

`VITE_*`는 빌드할 때 들어가므로 값을 바꾸면 다시 배포한다. FE 도메인이 바뀌면(프리뷰 배포 등) `.env`의 `REALTIME_ORIGINS`에 더하고 realtime을 다시 만든다.

## 새 버전 배포

**배포 전에 사람이 확인한다.** 이번에 반영될 PR이 `compose.yaml`, `application.yml`, 이 문서의 `.env` 항목을 바꿨는지 본다. 바꿨다면 서버 `.env`를 먼저 맞춘다. 순서가 중요한 변경(예: DB 비밀번호)은 위 "DB 비밀번호 바꾸기"를 따른다. 스크립트는 `.env`를 고치지 않는다(검증용으로 두 항목만 읽는다. 아래 참고).

서버에 접속해서(위 "2. SSH 접속") 스크립트를 실행한다.

```bash
cd ~/19th-team5-server
scripts/deploy-dev.sh
```

| 옵션 | 뜻 |
| --- | --- |
| (없음) | 점검 → 배포 → 검증. 재기동하기 전에 시연·면접 중이 아닌지 묻는다 |
| `-y` | 묻지 않는다 |
| `--force` | 새 커밋이 없어도 다시 빌드해 재기동한다 |
| `--verify-only` | 서버를 건드리지 않고 지금 상태만 검증한다 |

스크립트가 하는 일:

1. **최신 코드 받기**: 서버가 `develop`이고 작업 트리가 깨끗하면 `git pull --ff-only`로 받은 뒤, 받은 새 스크립트로 처음부터 다시 실행한다. 실행 중인 스크립트가 `git pull`로 바뀌는 것을 피하려는 것이다.
2. **점검**: 브랜치가 `develop`인지, 작업 트리가 깨끗한지, 여유 메모리 1500MiB·디스크 5GiB 이상인지 본다. 하나라도 어긋나면 배포하지 않는다.
3. **배포**: `docker compose up -d --build --wait`. 마지막으로 배포·검증에 성공한 커밋(`refs/deployed/dev`)과 같으면 건너뛴다. 받고 나서 배포를 취소했거나 실패했다면 다음 실행이 다시 배포한다. 기록이 없는 서버의 첫 실행은 어느 커밋이 떠 있는지 알 수 없으므로 새 커밋이 없어도 배포한다. `--force`는 이미지가 같아도 컨테이너를 다시 만든다(`--force-recreate`).
4. **검증**: `/actuator/health`, Swagger, `/v3/api-docs` 200, `/ws` 401, 관리자 서버 `/login` 200, 활성 프로필(`.env`의 `SPRING_PROFILES_ACTIVE`와 같은지), core·postgres healthy, realtime 실행 중, core 기동 로그, 최근 15분 DB 인증 실패 없음을 PASS/FAIL로 보여 준다. 모두 통과해야 현재 커밋을 배포된 것으로 기록한다.

하지 않는 것: `.env` 수정, DB 비밀번호 변경, 자동 롤백, 로그인 E2E(시험 계정 비밀번호가 필요하다. 개발 컴퓨터에서 위 "7. 확인"으로 실행한다). 실패하면 이전 커밋을 알려 줄 뿐 되돌리지 않는다. `.env`나 DB 비밀번호가 걸린 변경은 코드만 되돌리면 안 되기 때문이다.

스크립트가 `.env`에서 읽는 것은 `CORE_ISSUER`(검증할 주소)와 `SPRING_PROFILES_ACTIVE`(기대하는 프로필)뿐이고, 다른 값은 읽지도 출력하지도 않는다.

스크립트 없이 손으로 하려면 같은 명령이다.

```bash
cd ~/19th-team5-server
git pull --ff-only
docker compose up -d --build --wait
```

- core가 다시 뜨면 서명 키가 새로 생겨 로그인이 모두 풀리고, realtime도 함께 재시작해 진행 중인 방과 음성이 끊긴다. 시연이나 면접 중에는 배포하지 않는다.
- 관리자 서버 컨테이너가 새로 만들어지면(이미지가 바뀌었거나 `--force`일 때) 운영자가 모두 로그아웃된다. 관리자 서버가 없던 서버에 처음 배포할 때는 배포한 뒤 위 "6. Caddy"의 `admin.<도메인>` 블록을 더하고 `reload`한다.
- core가 다시 뜰 때 시험 계정의 예약이 지워진다([시험 데이터](docs/design/dev-seed.md)). 시험 계정으로 시연한다면 시연방을 다시 예약한다.
- 알림 테이블(`V24`)이 생긴 DB에서 알림을 지우지 못하는 버전의 `DevSeedRunner`로 되돌리면, 시험 예약에 알림이 남아 있을 때 외래 키 위반으로 core가 뜨지 않는다. 되돌린 버전의 core를 올리기 전에 DB에서 `DELETE FROM notification;`을 실행한다.
- 면접권 내역(`V25`)이 생긴 DB에서 그 전 버전으로 되돌리면 시험 예약에 내역이 남아 있어 외래 키 위반으로 core가 뜨지 않는다. 이전 커밋을 올리기 전에 core를 멈추고 테이블과 적용 기록을 함께 지운다. 다시 올리면 `V25`가 그때의 예약으로 잔액을 새로 만든다. `V26` 이상이 적용된 DB에서는 쓰지 않는다. 다시 올릴 때 Flyway 검증이 실패한다.

  ```bash
  docker compose stop core
  docker compose exec -T postgres psql -U core -d core -v ON_ERROR_STOP=1 -c "
  begin;
  drop table ticket_transaction;
  delete from flyway_schema_history where version = '25';
  commit;"
  ```

- 관리자 API(`V26`)가 생긴 DB에서 그 직전 버전(`V25`)으로 되돌릴 때는 감사 로그와 운영자 지급 내역을 남긴 채 스키마만 풀었다가, 다시 올리기 전에 조인다. `flyway_schema_history`는 건드리지 않는다. 자기보다 새 버전이 적용된 DB는 Flyway가 그대로 받아들인다.

  되돌릴 커밋을 올리기 전에 실행한다. 운영자가 삭제한 채팅은 옛 버전에서 다시 보이므로 행을 지운다. 지운 본문은 되살릴 수 없고, 삭제한 사실은 감사 로그에 남는다.

  ```bash
  docker compose stop core
  docker compose exec -T postgres psql -U core -d core -v ON_ERROR_STOP=1 -c "
  begin;
  delete from lobby_chat_message where deleted_at is not null;
  alter table interview_room drop constraint ck_interview_room_cancel_reason;
  alter table notification add column cancel_reason varchar(30);
  update notification n set cancel_reason = r.cancel_reason from interview_room r where r.id = n.room_id and n.type = 'ROOM_CANCELED';
  alter table notification add constraint ck_notification_cancel_reason check (
    (type = 'ROOM_CANCELED') = (cancel_reason is not null) and cancel_reason in ('OPERATOR', 'UNDERSTAFFED'));
  delete from audit_log where room_id in (select id from interview_room where title like '[시험]%');
  commit;"
  ```

  `V26`이 있는 버전을 다시 올리기 전에 실행한다. 되돌린 동안 취소된 방의 사유를 채우고, 그동안 탈퇴한 회원의 작업 사유를 지운다.

  ```bash
  docker compose stop core
  docker compose exec -T postgres psql -U core -d core -v ON_ERROR_STOP=1 -c "
  begin;
  update interview_room set cancel_reason = case
    when canceled_at < starts_at and canceled_at is distinct from capacity_checked_at then 'OPERATOR'
    else 'UNDERSTAFFED' end
  where canceled_at is not null and cancel_reason is null;
  alter table interview_room add constraint ck_interview_room_cancel_reason check (
    (canceled_at is null) = (cancel_reason is null) and cancel_reason in ('OPERATOR', 'UNDERSTAFFED'));
  alter table notification drop column cancel_reason;
  update audit_log set reason = null where member_id in (select id from member where status = 'WITHDRAWN');
  commit;"
  ```

- 자유방(`V27`)이 생긴 DB에서 그 직전 버전(`V26`)으로 되돌릴 때는 realtime을 먼저 이전 버전으로 되돌린 뒤 아래를 실행한다. 이전 core는 `starts_at`이 비어 있는 방과 `ROOM_START` 감사 로그를 읽지 못한다. `flyway_schema_history`는 건드리지 않는다.

  끝나지 않은 자유방은 취소되고, 끝난 자유방은 시각을 채워 정규방처럼 보인다. 이전 스케줄러가 노쇼 경고를 주지 않도록 검사 시각도 채운다. 시작 감사 로그는 따로 보관한다. 되돌린 동안에는 끝난 자유방이 참여 횟수에 들어가고, 평가를 마치면 면접권이 지급된다.

  ```bash
  docker compose stop core
  docker compose exec -T postgres psql -U core -d core -v ON_ERROR_STOP=1 -c "
  begin;
  update interview_room set canceled_at = now(), cancel_reason = 'OPERATOR'
  where schedule_type = 'ON_DEMAND' and canceled_at is null and finished_at is null
    and (started_at is null or started_at + interval '30 minutes' > now());
  update reservation set status = 'CANCELED', cancel_reason = 'ROOM_CANCELED', updated_at = now()
  where status in ('RESERVED', 'ATTENDED')
    and room_id in (select id from interview_room where schedule_type = 'ON_DEMAND' and canceled_at is not null);
  update reservation set status = 'NO_SHOW', updated_at = now()
  where status = 'RESERVED' and room_id in (select id from interview_room where schedule_type = 'ON_DEMAND');
  alter table interview_room drop constraint ck_interview_room_schedule_times;
  update interview_room set
    starts_at = coalesce(started_at - interval '20 minutes', opens_at),
    capacity_checked_at = coalesce(capacity_checked_at, now()),
    attendance_checked_at = coalesce(attendance_checked_at, now())
  where schedule_type = 'ON_DEMAND';
  create table audit_log_room_start as select * from audit_log where action = 'ROOM_START';
  delete from audit_log where action = 'ROOM_START';
  commit;"
  ```

  `V27`이 있는 버전을 다시 올리기 전에 실행한다.

  ```bash
  docker compose stop core
  docker compose exec -T postgres psql -U core -d core -v ON_ERROR_STOP=1 -c "
  begin;
  update interview_room set starts_at = null where schedule_type = 'ON_DEMAND';
  alter table interview_room add constraint ck_interview_room_schedule_times check (
    (schedule_type = 'REGULAR' and starts_at is not null and opens_at < starts_at and started_at is null)
    or (schedule_type = 'ON_DEMAND' and starts_at is null and (started_at is null or opens_at <= started_at)));
  insert into audit_log overriding system value select * from audit_log_room_start;
  drop table audit_log_room_start;
  commit;"
  ```

- `.env`만 바꿨으면 `--build` 없이 `docker compose up -d --wait`로 바뀐 서비스만 다시 만든다.

## 재부팅한 뒤

`compose.yaml`에 `restart` 정책이 없어 컨테이너가 다시 뜨지 않는다. Caddy는 스스로 뜬다.

```bash
cd ~/19th-team5-server && docker compose up -d --wait
```

## 시연용 자유방

운영자가 관리자 페이지에서 방을 만들고 시작하는 방법이다(`RSV-12`). 설정을 바꾸거나 서버를 다시 띄우지 않고, 평가와 결과까지 확인할 수 있다. FE가 자유방을 표시하기 전에는 만들지 않는다. 이전 FE는 `startsAt`이 `null`인 방을 모른다.

1. 관리자 페이지에 운영자로 로그인해 "면접방 만들기"에서 자유방을 고르고 제목과 정원을 정한다. 만들면 바로 오늘 목록에 나온다.
2. 참가자가 목록에서 예약하고 대기실에 들어가 마이크 체크를 한다. 서류와 면접권은 없어도 된다.
3. 면접자와 면접관이 1명 이상씩 예약하면 관리자 페이지의 방 상세에서 "면접 시작"을 누른다. 2초 남짓 뒤에 대기실이 넘어간다.
4. 30분이 지나거나 면접관이 일찍 끝내면 종료된다. 다시 시연하려면 방을 새로 만든다.

시작하지 않은 방은 자동으로 취소되지 않으므로, 쓰지 않으면 관리자 페이지에서 취소한다.

## 시연방

FE가 위 자유방으로 옮긴 뒤 없앨 임시 방법이다.

예약 시각을 기다리지 않고 면접관이 대기실에서 바로 면접을 시작하고, 같은 방으로 몇 번이든 다시 시연하는 방법이다([#102](https://github.com/depromeet/19th-team5-server/issues/102)). 면접 진행 규칙은 [면접 진행 설계](docs/design/interview.md) "시연방"에 있다.

로컬 Compose와 공용 개발 서버에서 절차가 같다. 아래 명령은 `API`와 시험 계정 비밀번호 `PW`를 먼저 정해 두고 쓴다.

```bash
API=http://localhost:8080   # 공용 서버면 https://<도메인>
PW=1234                     # 공용 서버면 <시험 계정 비밀번호>
```

공용 서버에는 시연방을 상시로 두고 FE 시연과 E2E가 같이 쓰므로, 이미 있으면 2·4단계를 넘어간다. 방을 더 두려면 2단계로 만들고 4단계의 목록에 더한다.

### 되는 것과 안 되는 것

- 된다: 대기실 입장 → 면접관의 면접 시작 → 착석 → 면접(30분, 면접관이 일찍 끝낼 수 있음) → 종료, 그리고 다시 처음부터.
- 안 된다: 평가 제출과 결과 확인. core가 방의 시작 시각으로 평가 마감과 결과 공개를 계산하는데, 시연방은 시작 시각을 먼 뒤로 잡으므로 열리지 않는다.

### 1. 스택 띄우기

로컬이면 레포 루트에서 평소처럼 띄운다. 공용 개발 서버는 이미 떠 있다. 여러 노트북으로 시연하면 [인프라 설계](docs/design/infra.md) "다중 노트북 시연"의 환경 변수도 함께 준다. core는 `local` 프로필이라 [시험 계정](docs/design/dev-seed.md)이 들어 있다.

```bash
docker compose up -d --build --wait
```

### 2. 시연방 만들기 (운영자)

운영자 계정으로 로그인해 방을 만든다. Swagger(`$API/swagger-ui.html`)에서 해도 된다.

- `startsAt`은 시연이 모두 끝난 뒤의 먼 시각(로컬은 한 달 뒤, 상시로 두는 공용 서버는 1년 뒤)으로 잡는다. core는 시작 1시간 전에 예약을 잠그고, 시작 시각이 지나면 방을 끝난 방으로 본다. 시작 시각이 멀면 시연 내내 예약할 수 있는 방으로 남는다.
- `opensAt`은 지금보다 앞으로 둬서 바로 목록에 보이게 한다.
- 제목은 `[시험]`으로 시작하지 않게 한다. core가 켜질 때 `[시험]` 방을 지우고 다시 만든다.

```bash
ADMIN=$(curl -s $API/api/v1/auth/login -H 'Content-Type: application/json' \
  -d "{\"email\":\"admin1@moing.test\",\"password\":\"$PW\"}" | jq -r .accessToken)

curl -s $API/api/v1/admin/interview-rooms -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' -d '{
  "title": "시연 인성면접",
  "roomType": "PERSONALITY",
  "startsAt": "2027-01-31T10:00:00Z",
  "opensAt": "2026-12-01T00:00:00Z",
  "intervieweeSeats": 1,
  "interviewerSeats": 1
}' | jq .id
```

응답의 `id`가 시연방 ID다.

### 3. 예약하기

면접관과 면접자 계정으로 각각 예약한다. 면접자는 서류(경험이나 자기소개서)가 있고 면접권이 1장 이상이어야 한다. 시험 계정은 둘 다 갖췄다.

```bash
ROOM_ID=<시연방 ID>
reserve() {
  TOKEN=$(curl -s $API/api/v1/auth/login -H 'Content-Type: application/json' \
    -d "{\"email\":\"$1\",\"password\":\"$PW\"}" | jq -r .accessToken)
  curl -s $API/api/v1/reservations -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"roomId\":$ROOM_ID,\"role\":\"$2\"}" | jq -c '{id, role, code}'
}
reserve user2@moing.test INTERVIEWER
reserve user1@moing.test INTERVIEWEE
```

`id`와 `role`이 나오면 예약된 것이다. `code`가 나오면 그 오류 코드를 [예약 설계](docs/design/reservation.md)에서 찾는다.

core를 다시 켜면 시험 계정의 예약이 모두 지워진다. 시연방은 남으므로 이 단계만 다시 한다.

### 4. realtime에 시연방 알려 주기

`.env`의 `REALTIME_DEMO_INTERVIEW_IDS`에 시연방 ID를 쉼표로 이어 넣고 realtime만 다시 만든다. core는 그대로 둔다. realtime을 다시 만들면 열린 방과 음성이 모두 끊기므로 시연 중에는 하지 않는다.

```bash
docker compose up -d --wait realtime
```

목록에 없는 방은 보통 방으로 돌아간다. FE의 `VITE_DEMO_ROOM_IDS`에도 같은 값을 넣는다(위 "FE 연동"). FE는 이 방들에서만 대기실 입장 버튼과 면접관의 `면접 시작하기` 버튼을 보인다.

### 5. 시연하기

1. 면접관과 면접자가 시연방 대기실에 들어간다. 단계는 `WAITING`이고 `stageEndTime`이 없다.
2. 면접관이 `면접 시작하기`를 누르면 FE가 `interview.advanceStage`(`expectedStage: "WAITING"`)를 보내고, 방 전체가 `SEATING`으로 넘어간다.
3. 면접자가 착석하면(또는 60초가 지나면) `INTERVIEWING`이 되고, 그때부터 30분 동안 면접한다. 면접관은 `interview.advanceStage`(`expectedStage: "INTERVIEWING"`)로 일찍 끝낼 수 있다.

### 6. 다시 시연하기

모두 대기실에서 나가면 realtime이 방을 지우고, 다음에 들어올 때 `WAITING`부터 다시 시작한다. 예약은 그대로라 다시 할 필요가 없다.

- 나가기 버튼(`room.leave`)으로 나가면 바로 지워진다.
- 탭을 닫거나 연결이 끊긴 참가자는 재접속 유예 5분이 지나야 빠진다. 단, `FINISHED`에서는 바로 빠진다.
- 한 명이라도 남아 있으면 `FINISHED`가 그대로 남는다.
- realtime을 다시 켜도 방이 모두 지워지므로 같은 효과가 난다.

### 7. 시연이 끝나면

로컬이면 `.env`에서 `REALTIME_DEMO_INTERVIEW_IDS`를 지우고 realtime을 다시 만든 뒤, 운영자 계정으로 시연방을 취소한다(`POST /api/v1/admin/interview-rooms/{roomId}/cancel`, 본문 `{"reason":"시연 종료"}`). 공용 서버의 상시 시연방은 그대로 둔다.
