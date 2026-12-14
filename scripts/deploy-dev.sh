#!/usr/bin/env bash
# 공용 개발 서버 배포와 검증. 서버에 접속해서 실행한다 (ssh는 각자 방식으로).
#
#   scripts/deploy-dev.sh               점검 → 배포 → 검증 (배포 전에 확인을 묻는다)
#   scripts/deploy-dev.sh -y            확인을 묻지 않는다
#   scripts/deploy-dev.sh --force       새 커밋이 없어도 다시 빌드해 재기동한다
#   scripts/deploy-dev.sh --verify-only 서버를 건드리지 않고 지금 상태만 검증한다
#
# 하지 않는 것: .env 수정, DB 비밀번호 변경, 자동 롤백, 로그인 E2E(시험 계정 비밀번호가 필요하다).
# PR이 .env 변경을 요구하는지는 배포 전에 사람이 DEPLOY.md로 확인한다.
# 서버 주소는 .env의 CORE_ISSUER, 기대하는 프로필은 .env의 SPRING_PROFILES_ACTIVE에서 읽는다. 다른 값은 읽지도 출력하지도 않는다.
#
# 환경 변수: DEPLOY_BRANCH(기본 develop), DEPLOY_MIN_MEM_MB(배포 전 최소 여유 메모리, 기본 1500),
#            DEPLOY_MIN_DISK_GB(기본 5), EXPECT_PROFILE(기본 .env 값, 없으면 local), BASE_URL(검증할 주소),
#            DEPLOY_ROOT(레포 폴더. 기본은 이 스크립트의 상위 폴더)
set -uo pipefail

ROOT="${DEPLOY_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)}"
BRANCH_WANT="${DEPLOY_BRANCH:-develop}"
MIN_MEM_MB="${DEPLOY_MIN_MEM_MB:-1500}"
MIN_DISK_GB="${DEPLOY_MIN_DISK_GB:-5}"

MODE=deploy
ASSUME_YES=0
FORCE=0
for arg in "$@"; do
  case "$arg" in
    -y | --yes) ASSUME_YES=1 ;;
    --force) FORCE=1 ;;
    --verify-only) MODE=verify ;;
    -h | --help)
      awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]:-$0}"
      exit 0
      ;;
    *) echo "알 수 없는 옵션: $arg (-h로 도움말)" >&2; exit 2 ;;
  esac
done

cd "$ROOT" || { echo "레포 폴더로 이동하지 못했다: $ROOT" >&2; exit 1; }
git rev-parse --git-dir >/dev/null 2>&1 || { echo "git 레포가 아니다: $ROOT" >&2; exit 1; }

FAILS=0
pass() { printf '  PASS  %s\n' "$1"; }
fail() { printf '  FAIL  %s\n' "$1"; FAILS=$((FAILS + 1)); }
check() { # check "설명" 기대값 실제값
  if [ "$2" = "$3" ]; then pass "$1 ($3)"; else fail "$1: 기대 $2, 실제 ${3:-없음}"; fi
}
# .env에서 비밀이 아닌 두 항목만 읽는다. 다른 줄은 읽지 않는다
env_value() { grep -E "^$1=" .env 2>/dev/null | head -1 | cut -d= -f2-; }

# ── 0. 최신 코드를 받고 다시 실행 ───────────────────────
# git pull이 실행 중인 이 파일을 바꾸면 bash가 읽던 위치가 어긋나므로, 받은 뒤 새 스크립트를 처음부터 다시 실행한다
if [ "$MODE" = deploy ] && [ -z "${DEPLOY_REEXEC:-}" ]; then
  echo "== 0. 최신 코드 받기"
  git fetch -q origin 2>/dev/null || { echo "  FAIL  git fetch에 실패했다"; exit 1; }
  prev="$(git rev-parse HEAD)"
  behind="$(git rev-list --count HEAD..origin/develop 2>/dev/null || echo 0)"
  ahead="$(git rev-list --count origin/develop..HEAD 2>/dev/null || echo 0)"
  dirty="$(git status --porcelain | wc -l | tr -d ' ')"
  if [ "$(git branch --show-current)" = "$BRANCH_WANT" ] && [ "$dirty" = 0 ] && [ "$ahead" = 0 ] && [ "$behind" -gt 0 ]; then
    git pull --ff-only -q || { echo "  FAIL  git pull에 실패했다"; exit 1; }
    echo "  $behind개 커밋을 받았다. 새 스크립트로 다시 실행한다."
    DEPLOY_REEXEC=1 DEPLOY_PREV_HEAD="$prev" exec "$ROOT/scripts/deploy-dev.sh" "$@"
  fi
  echo "  받을 것이 없거나 아래 점검에서 확인한다."
fi

# ── 1. 점검 ────────────────────────────────────────────
echo "== 1. 점검 ($ROOT)"
git fetch -q origin 2>/dev/null || fail "git fetch에 실패했다"
HEAD_SHA="$(git rev-parse --short HEAD)"
BRANCH="$(git branch --show-current)"
DIRTY="$(git status --porcelain | wc -l | tr -d ' ')"
UPSTREAM="$(git rev-parse --short origin/develop 2>/dev/null)"
BEHIND="$(git rev-list --count HEAD..origin/develop 2>/dev/null || echo 0)"
AHEAD="$(git rev-list --count origin/develop..HEAD 2>/dev/null || echo 0)"
PREV_HEAD="${DEPLOY_PREV_HEAD:-}"
printf '  현재 커밋 %s, origin/develop %s (뒤처짐 %s, 앞섬 %s)\n' "$HEAD_SHA" "$UPSTREAM" "$BEHIND" "$AHEAD"

# 이번 배포에 반영되는 커밋. 마지막으로 배포·검증에 성공한 커밋(refs/deployed/dev)과 비교한다.
# 받기만 하고 배포를 취소했을 때도 다음 실행이 배포를 건너뛰지 않게 하려는 것이다
DEPLOYED_REF=refs/deployed/dev
LAST="$(git rev-parse -q --verify "$DEPLOYED_REF" 2>/dev/null || true)"
BEFORE="$(git rev-parse --short "${LAST:-${PREV_HEAD:-HEAD}}" 2>/dev/null)"  # 배포 전 커밋. 실패 안내에 쓴다
if [ -n "$LAST" ]; then
  NEW_COUNT="$(git rev-list --count "$LAST"..HEAD)"
  NEW_RANGE="$LAST..HEAD"
elif [ -n "$PREV_HEAD" ]; then
  NEW_COUNT="$(git rev-list --count "$PREV_HEAD"..HEAD)"
  NEW_RANGE="$PREV_HEAD..HEAD"
else
  NEW_COUNT="$BEHIND"
  NEW_RANGE="HEAD..origin/develop"
  [ "$MODE" = deploy ] && echo "  (배포 기록이 없다. 검증에 통과하면 현재 커밋을 배포된 것으로 기록한다)"
fi
if [ "$NEW_COUNT" -gt 0 ]; then
  echo "  반영되는 커밋:"
  git --no-pager log --oneline "$NEW_RANGE" | head -10 | sed 's/^/    /'
fi

if [ "$MODE" = deploy ]; then
  PRE_OK=1
  [ "$BRANCH" = "$BRANCH_WANT" ] || { fail "브랜치가 $BRANCH_WANT 이 아니다 ($BRANCH)"; PRE_OK=0; }
  [ "$DIRTY" = 0 ] || { fail "작업 트리에 변경이 ${DIRTY}개 있다"; PRE_OK=0; }
  [ "$AHEAD" = 0 ] || { fail "develop에 없는 커밋이 ${AHEAD}개 있다"; PRE_OK=0; }
  if command -v free >/dev/null 2>&1; then
    MEM_MB="$(free -m | awk '/Mem/ {print $7}')"
    [ "${MEM_MB:-0}" -ge "$MIN_MEM_MB" ] || { fail "여유 메모리 ${MEM_MB}MiB < ${MIN_MEM_MB}MiB (빌드 중 1GiB 아래로 내려간다)"; PRE_OK=0; }
    DISK_GB="$(df -BG --output=avail / | tail -1 | tr -dc 0-9)"
    [ "${DISK_GB:-0}" -ge "$MIN_DISK_GB" ] || { fail "디스크 여유 ${DISK_GB}GiB < ${MIN_DISK_GB}GiB"; PRE_OK=0; }
    [ "$PRE_OK" = 1 ] && pass "점검 (메모리 ${MEM_MB}MiB, 디스크 ${DISK_GB}GiB 여유)"
  else
    echo "  (free 명령이 없어 메모리·디스크 점검은 건너뛴다)"
    [ "$PRE_OK" = 1 ] && pass "점검"
  fi
  [ "$PRE_OK" = 1 ] || { echo "점검에 실패해 배포하지 않는다."; exit 1; }
fi

# ── 2. 배포 ────────────────────────────────────────────
DEPLOYED=0
if [ "$MODE" = deploy ]; then
  if [ "$NEW_COUNT" = 0 ] && [ "$FORCE" = 0 ]; then
    echo "== 2. 배포: 새 커밋이 없어 건너뛴다 (다시 빌드하려면 --force)"
  else
    echo "== 2. 배포"
    echo "  재기동하면 진행 중인 방과 음성이 끊기고, 로그인이 모두 풀린다 (core 서명 키가 새로 생긴다)."
    if [ "$ASSUME_YES" = 0 ]; then
      printf '  시연·면접 중이 아닙니까? 배포할까요? [y/N] '
      read -r answer
      case "$answer" in y | Y | yes) ;; *) echo "취소했다."; exit 1 ;; esac
    fi
    docker compose up -d --build --wait </dev/null 2>&1 | tail -15
    DEPLOY_RC="${PIPESTATUS[0]}"
    if [ "$DEPLOY_RC" != 0 ]; then
      fail "배포 명령이 실패했다 (종료 코드 $DEPLOY_RC)"
      echo "  배포 전 커밋은 $BEFORE 이다. 'docker compose logs core --tail 50'으로 원인을 본다."
      echo "  .env나 DB 비밀번호가 걸린 변경이면 코드만 되돌리지 말고 DEPLOY.md의 순서를 따른다."
      exit 1
    fi
    DEPLOYED=1
    pass "배포 명령 성공"
  fi
else
  echo "== 2. 배포: --verify-only라 건너뛴다"
fi

# ── 3. 검증 ────────────────────────────────────────────
echo "== 3. 검증"
BASE="${BASE_URL:-$(env_value CORE_ISSUER)}"
BASE="${BASE:-http://localhost:8080}"
EXPECT="${EXPECT_PROFILE:-$(env_value SPRING_PROFILES_ACTIVE)}"
EXPECT="${EXPECT:-local}"

http() { curl -s -o /dev/null -w '%{http_code}' --max-time 15 "$1" 2>/dev/null || true; }

check "GET /actuator/health" 200 "$(http "$BASE/actuator/health")"
check "GET /swagger-ui/index.html" 200 "$(http "$BASE/swagger-ui/index.html")"
check "GET /v3/api-docs" 200 "$(http "$BASE/v3/api-docs")"
check "GET /ws (티켓 없음)" 401 "$(http "$BASE/ws")"

PROFILE="$(docker compose exec -T core printenv SPRING_PROFILES_ACTIVE </dev/null 2>/dev/null | tr -d '\r\n')"
check "core 활성 프로필" "$EXPECT" "$PROFILE"

SVC="$(docker compose ps --format '{{.Service}}:{{.State}}:{{.Health}}' </dev/null 2>/dev/null | tr '\n' ' ')"
case "$SVC" in *core:running:healthy*) pass "core healthy" ;; *) fail "core가 healthy가 아니다 ($SVC)" ;; esac
case "$SVC" in *postgres:running:healthy*) pass "postgres healthy" ;; *) fail "postgres가 healthy가 아니다 ($SVC)" ;; esac
case "$SVC" in *realtime:running*) pass "realtime 실행 중" ;; *) fail "realtime이 실행 중이 아니다 ($SVC)" ;; esac

STARTED="$(docker compose logs core </dev/null 2>&1 | grep -c 'Started CoreApplicationKt')"
[ "${STARTED:-0}" -ge 1 ] && pass "core 기동 로그 있음" || fail "core 기동 로그가 없다"
PWFAIL="$(docker compose logs core --since 15m </dev/null 2>&1 | grep -c 'password authentication failed')"
[ "${PWFAIL:-0}" = 0 ] && pass "최근 15분 DB 비밀번호 인증 실패 없음" || fail "DB 비밀번호 인증 실패 로그 ${PWFAIL}건 (.env의 DB_PASSWORD와 DB의 값이 어긋난다)"

if [ "$MODE" = deploy ]; then
  check "서버 커밋이 origin/develop과 같다" "$UPSTREAM" "$(git rev-parse --short HEAD)"
fi

echo
if [ "$FAILS" = 0 ]; then
  echo "결과: 모두 통과"
  if [ "$MODE" = deploy ]; then
    git update-ref "$DEPLOYED_REF" HEAD && echo "배포된 커밋으로 $(git rev-parse --short HEAD)을 기록했다 ($DEPLOYED_REF)."
  fi
  echo "로그인까지 확인하려면 개발 컴퓨터(JDK가 있는 곳)에서 시험 계정 비밀번호로 E2E를 실행한다. DEPLOY.md의 \"7. 확인\"을 본다."
  exit 0
fi
echo "결과: 실패 ${FAILS}건"
[ "$DEPLOYED" = 1 ] && echo "배포 전 커밋은 $BEFORE 이다. 'docker compose logs core --tail 50'으로 원인을 본다."
exit 1
