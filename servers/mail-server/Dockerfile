# Multi-stage build for the Tenshu mail server (`:mail-server`).
#
# The same shape as servers/commerce-service/Dockerfile and servers/sync-relay-server/Dockerfile. The
# build context is the REPO ROOT (the Gradle build is multi-module):
#
#   docker build -f servers/mail-server/Dockerfile -t tenshu-mail .
#
# Deployed by deploy/ovh-mail (docs/proposals/mail-private-email-service.md §3.10 *M1b-1 as built*).
# ⚠⚠ Its own box, its own database, its own deploys: never on the relay's host (§3.5).

# ---- build stage: assemble the Ktor fat jar ----
FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY . .
# Cap the build's heaps for small hosts, as the relay and commerce images do.
RUN mkdir -p /root/.gradle && \
    printf 'org.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8\norg.gradle.workers.max=2\norg.gradle.parallel=false\nkotlin.daemon.jvm.options=-Xmx1536m\nkotlin.native.jvmArgs=-Xmx1536m\n' \
    > /root/.gradle/gradle.properties
RUN chmod +x ./gradlew && ./gradlew --no-daemon :mail-server:buildFatJar

# ---- an empty /data, made on the BUILD platform ----
# ⚠ `--platform=$BUILDPLATFORM`, so the one RUN in the runtime image's ancestry runs natively: the
# `prebuilt` target stays free of emulation when an arm Mac assembles an amd64 image.
FROM --platform=$BUILDPLATFORM busybox:1.37@sha256:5b0da975d434fb4475a57a353c505122dffbe8b066b7414a3a4391e20bc41028 AS datadir
RUN mkdir -p /out/data

# ---- runtime base, shared by both targets (see the commerce Dockerfile for why there are two) ----
FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b AS base
WORKDIR /app

# ⚠ Not root: uid 10001, which needs no passwd entry. The database lives in /data, a bind mount of
# the box's data volume (deploy/ovh-mail/stack/docker-compose.yml) whose mount point that uid owns
# (`data_owner` in deploy/ovh-mail/main.tf). The image's own /data, owned by that uid, is what the restore test
# copies a restored file into (deploy/ovh-mail/restore-test-mail-registry.sh).
COPY --from=datadir --chown=10001:10001 /out/data /data
USER 10001:10001

# Documentary; the server binds $PORT (default 8080).
EXPOSE 8080

# ⚠ No heap dump on out-of-memory (none is configured) and no core file: the heap holds sealed
# ciphertext and the registry, and a dump would leave it on the container's disk.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60.0", "-XX:-CreateCoredumpOnCrash", "-jar", "app.jar"]

# ---- target: prebuilt, the jar supplied by the caller (deploy/build-mail-image.sh) ----
# ⚠ Needs the `!` exception for this jar in .dockerignore.
FROM base AS prebuilt
COPY servers/mail-server/build/libs/mail-server-all.jar app.jar

# ---- target: full, the jar built in the image ----
FROM base AS full
COPY --from=build /src/servers/mail-server/build/libs/mail-server-all.jar app.jar

# ⚠⚠ `full` is LAST deliberately: with no `--target`, Docker builds the final stage.
