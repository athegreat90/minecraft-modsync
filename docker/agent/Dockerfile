ARG COMPONENT=agent
# The build output is platform independent (JVM bytecode and scripts): compile once natively, not once per target under QEMU.
FROM --platform=$BUILDPLATFORM gradle:9.9.3-jdk25-alpine AS build
ARG COMPONENT
ARG RELEASE_VERSION=0.10.3-SNAPSHOT
# Empty unless the integration test sets it; see settings.gradle.kts.
ARG MAVEN_MIRROR_URL
WORKDIR /workspace
COPY . .
RUN gradle --no-daemon -PreleaseVersion=${RELEASE_VERSION} :modsync-${COMPONENT}:installDist && cp -r modsync-${COMPONENT}/build/install/modsync-${COMPONENT} /opt/distribution
FROM eclipse-temurin:25.0.5.1_2-jre-alpine-3.24
RUN apk upgrade --no-cache
ARG COMPONENT
ARG RELEASE_VERSION=0.10.3-SNAPSHOT
WORKDIR /app
RUN addgroup -g 10001 modsync && adduser -D -H -u 10001 -G modsync modsync
COPY --from=build /opt/distribution /opt/modsync
ENV MODSYNC_STATE_DIR=/app/state
ENV MODSYNC_COMPONENT=${COMPONENT}
COPY docker/agent/entrypoint.sh /app/entrypoint.sh
USER 10001:10001
HEALTHCHECK --interval=60s --timeout=15s --start-period=120s CMD ["/app/entrypoint.sh", "status"]
ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["run"]
