#!/usr/bin/env bash
# 예약 검증 성능 실험을 CPU·메모리를 고정한 컨테이너에서 실행한다.
# 앱(JVM) 컨테이너: 4코어·4GB(-Xmx2g), DB 컨테이너: 2코어·2GB. Testcontainers가 DB를 형제 컨테이너로 띄운다.
# 사용법: scripts/run-reservation-experiment.sh [출력 폴더 이름]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NAME="${1:-run-$(date +%Y%m%d-%H%M%S)}"
OUT="/src/services/core/build/reservation-experiment-runs/$NAME"
APP_CPUS=4
APP_MEMORY=4g
DB_CPUS=2
DB_MEMORY_MB=2048

docker run --rm \
  --cpus="$APP_CPUS" --memory="$APP_MEMORY" --memory-swap="$APP_MEMORY" \
  -v "$ROOT":/src \
  -v moing-experiment-gradle:/root/.gradle \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  -e RESERVATION_EXPERIMENT=true \
  -e RESERVATION_EXPERIMENT_OUT="$OUT" \
  -e EXPERIMENT_APP_CPUS="$APP_CPUS" -e EXPERIMENT_APP_MEMORY="$APP_MEMORY" \
  -e EXPERIMENT_DB_CPUS="$DB_CPUS" -e EXPERIMENT_DB_MEMORY_MB="$DB_MEMORY_MB" \
  -e EXPERIMENT_GIT_COMMIT="$(git -C "$ROOT" rev-parse --short HEAD)" \
  -e GRADLE_OPTS="-Xmx1g" -e EXPERIMENT_TEST_XMX=2g \
  -w /src/services/core \
  eclipse-temurin:21-jdk \
  ./gradlew --no-daemon test --tests '*ReservationPerformanceTest' --rerun
