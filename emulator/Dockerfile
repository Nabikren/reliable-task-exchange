# syntax=docker/dockerfile:1
# Контекст сборки — корень репозитория (нужны корневой pom.xml и Maven Wrapper).
# JDK нужен только на этапе build; локально установленная Java не требуется.
FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS build
# unzip нужен Maven Wrapper: без него mvnw скачивает .tar.gz, а SHA-256 в wrapper зафиксирован для .zip.
RUN apt-get update \
    && apt-get install -y --no-install-recommends unzip \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY backend/pom.xml backend/pom.xml
COPY emulator/pom.xml emulator/pom.xml
# Защита от CRLF и потерянного exec-бита при checkout на Windows.
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw
COPY emulator/src emulator/src
# Тесты выполняются отдельно (scripts/verify.*): unit + Testcontainers на реальном PostgreSQL.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -ntp -pl emulator -am -DskipTests package \
    && cp emulator/target/emulator.jar /workspace/app.jar

FROM eclipse-temurin:21.0.13.1_2-jre-noble AS runtime
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin app
WORKDIR /app
COPY --from=build /workspace/app.jar /app/app.jar
ENV TZ=UTC
USER 10001
EXPOSE 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Duser.timezone=UTC", "-jar", "/app/app.jar"]
