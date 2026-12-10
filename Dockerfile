# --- Стадия 1: сборка Quarkus-приложения (JVM) ---
FROM eclipse-temurin:25-jdk-alpine AS builder

WORKDIR /project

COPY gradlew gradlew.bat settings.gradle build.gradle gradle.properties ./
COPY gradle ./gradle
RUN apk add --no-cache bash \
    && sed -i 's/\r$//' gradlew \
    && chmod +x gradlew

COPY src ./src
RUN ./gradlew build --no-daemon -x test

# --- Стадия 2: рантайм ---
# Нужен системный git (GitConfigService вызывает git через ProcessBuilder) и curl (healthcheck).
FROM eclipse-temurin:25-jre-alpine

RUN apk add --no-cache git curl \
    && addgroup -g 1001 -S app \
    && adduser -u 1001 -S app -G app -h /home/app \
    && mkdir -p /home/app /deployments \
    && chown -R 1001:1001 /home/app /deployments

COPY --from=builder --chown=1001:1001 /project/build/quarkus-app /deployments

ENV HOME=/home/app
USER 1001
WORKDIR /deployments

# Клон репозитория выполняется от пользователя 1001: без safe.directory git откажется работать.
RUN git config --global --add safe.directory /tmp/config-repo

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/deployments/quarkus-run.jar"]
