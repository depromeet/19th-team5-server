# syntax=docker/dockerfile:1

FROM eclipse-temurin:21-jdk AS build
# 빌드 컨텍스트는 저장소 루트다. gRPC 계약(proto/)이 services/core 밖에 있어서 build.gradle.kts의 ../../proto가 /src/proto를 가리킨다
WORKDIR /src/services/core

COPY services/core/gradlew services/core/settings.gradle.kts services/core/build.gradle.kts ./
COPY services/core/gradle ./gradle
COPY services/core/src ./src
COPY proto /src/proto

RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon bootJar && \
    find build/libs -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' -exec cp {} /app.jar \;

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S -G app app
WORKDIR /app

COPY --from=build /app.jar /app/app.jar
USER app

EXPOSE 8080 9090
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
