# syntax=docker/dockerfile:1

# ───── 1단계: 빌드 ─────
# GitHub Actions나 로컬 어디서 빌드해도 같은 결과가 나오도록 이미지 안에서 Gradle 빌드까지 한다.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src

# 의존성 목록이 안 바뀌면 이 층을 캐시로 재사용해 빌드 시간을 줄인다
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null

COPY src src
# 테스트는 CI(backend-ci)에서 따로 돌린다
RUN ./gradlew --no-daemon bootJar -x test \
 && find build/libs -name '*.jar' ! -name '*-plain.jar' -exec cp {} /app.jar \;

# ───── 2단계: 실행 ─────
FROM eclipse-temurin:17-jre
WORKDIR /app

# root가 아닌 계정으로 실행한다
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --no-create-home --shell /usr/sbin/nologin app

COPY --from=build --chown=app:app /app.jar /app/app.jar

ENV TZ=Asia/Seoul \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

USER app
# 기본 포트. 서버에서는 SERVER_PORT=8000으로 바꿔 띄운다 (docker-compose.server.yml)
EXPOSE 8080

# Spring은 Flyway와 모든 Bean 준비가 끝난 뒤 포트를 연다. 포트가 열리면 정상으로 본다.
# SERVER_PORT로 포트를 바꿔 띄우는 경우(서버 network_mode: host)에도 같은 포트를 확인한다.
HEALTHCHECK --interval=10s --timeout=3s --start-period=120s --retries=3 \
  CMD bash -c "</dev/tcp/127.0.0.1/${SERVER_PORT:-8080}" || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
