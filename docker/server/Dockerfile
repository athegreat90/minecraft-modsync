# The build output is platform independent (JVM bytecode and scripts): compile once natively, not once per target under QEMU.
FROM --platform=$BUILDPLATFORM node:24.23.0-alpine3.24 AS frontend
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build
FROM --platform=$BUILDPLATFORM gradle:9.9.3-jdk25-alpine AS build
ARG RELEASE_VERSION=0.22.10-SNAPSHOT
# Empty unless the integration test sets it; see settings.gradle.kts.
ARG MAVEN_MIRROR_URL
WORKDIR /workspace
COPY . .
COPY --from=frontend /frontend/dist frontend/dist
RUN gradle --no-daemon -PreleaseVersion=${RELEASE_VERSION} -x :modsync-server:installFrontend -x :modsync-server:buildFrontend :modsync-server:bootJar && cp modsync-server/build/libs/modsync-server.jar /tmp/server.jar && javac -d /health docker/server/Health.java

FROM --platform=$BUILDPLATFORM eclipse-temurin:25.0.5.1_2-jdk-alpine-3.24 AS health-prebuilt
WORKDIR /src
COPY Health.java ./
RUN javac -d /health Health.java

FROM eclipse-temurin:25.0.5.1_2-jre-alpine-3.24 AS runtime-base
RUN apk upgrade --no-cache
WORKDIR /app
RUN addgroup -g 10001 modsync && adduser -D -H -u 10001 -G modsync modsync
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=10s --start-period=90s CMD ["java","-cp","/opt/health","Health"]
ENTRYPOINT ["/app/entrypoint.sh"]

FROM runtime-base AS prebuilt
COPY modsync-server.jar /app/server.jar
COPY --from=health-prebuilt /health /opt/health
COPY entrypoint.sh /app/entrypoint.sh
USER 10001:10001

FROM runtime-base AS source
COPY --from=build /tmp/server.jar /app/server.jar
COPY --from=build /health /opt/health
COPY docker/server/entrypoint.sh /app/entrypoint.sh
USER 10001:10001
