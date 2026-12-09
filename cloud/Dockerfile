# syntax=docker/dockerfile:1.7
# Tellex Cloud API. Build from the repository root:
#   docker build -f cloud/Dockerfile -t tellex-cloud .
# same Gradle version as gradle/wrapper/gradle-wrapper.properties; using the image avoids downloading it during the build
FROM gradle:8.11.1-jdk17 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/libs.versions.toml gradle/libs.versions.toml
# the server compiles the app's shared rules (core, integrations, recon, cloudproto) and copies shared web assets
COPY app/src/main/java/com/tellex/pos/core app/src/main/java/com/tellex/pos/core
COPY app/src/main/java/com/tellex/pos/integrations app/src/main/java/com/tellex/pos/integrations
COPY app/src/main/java/com/tellex/pos/recon app/src/main/java/com/tellex/pos/recon
COPY app/src/main/java/com/tellex/pos/cloudproto app/src/main/java/com/tellex/pos/cloudproto
COPY app/src/main/assets/web app/src/main/assets/web
COPY cloud cloud
ENV TELLEX_CLOUD_ONLY=1
RUN --mount=type=cache,target=/home/gradle/.gradle/caches gradle --no-daemon -q :cloud:installDist

FROM eclipse-temurin:17-jre
# receipts are drawn with Java2D (bundled Noto fonts); headless Java2D needs fontconfig
RUN apt-get update && apt-get install -y --no-install-recommends fontconfig && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 10001 tellex
COPY --from=build /src/cloud/build/install/tellex-cloud /opt/tellex
USER tellex
ENV PORT=8080 TELLEX_TRUST_PROXY=1 JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError -Djava.awt.headless=true"
EXPOSE 8080
# HTTP/1.1 with a Host header: Ktor 3.0.x answers 500 to a request without one
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --start-interval=5s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /healthz HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '^ok' <&3"]
ENTRYPOINT ["/opt/tellex/bin/tellex-cloud"]
