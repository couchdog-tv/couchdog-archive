# Builds the connector with its Gradle wrapper, then runs it on a Java 21 runtime under its launcher, relaunch
# (launcher/relaunch.sh, pinned to its release: https://github.com/couchdog-tv/relaunch), which runs the newest good
# version it has: the image's, or one the connector updated itself to (README, "Updating it").
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN ./gradlew --no-daemon --version
COPY src src
# Its version code: the release workflow's, or `git rev-list --count HEAD` (README, "Installing it"). Built without one,
# it's code 0, which any release is newer than, and which never runs once it has updated itself to a release.
ARG ARCHIVE_CODE=
RUN ./gradlew --no-daemon bundleDir -x test ${ARCHIVE_CODE:+-Parchive.code=$ARCHIVE_CODE}

FROM eclipse-temurin:21-jre
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl openssl tini \
 && rm -rf /var/lib/apt/lists/*
RUN useradd --system --create-home --uid 10001 connector && mkdir /data && chown connector /data
# The version it's installed with: an app bundle (bundle.info, lib/ and run.sh, how the bundle starts itself), run by the launcher, which checks the bundles
# the connector updates itself to with the key beside it.
COPY --from=build /src/build/bundle/ /app/
COPY --chmod=755 launcher/relaunch.sh /usr/local/bin/relaunch
COPY launcher/relaunch.LICENSE /usr/share/doc/relaunch/LICENSE
COPY --chmod=755 launcher/health.sh /usr/local/bin/couchdog-archive-health
COPY launcher/update-key.pem /etc/couchdog-archive/update-key.pem
USER connector
# The launcher's settings: the versions it updated itself to are kept in its data, and the one that runs is unpacked
# afresh at each start into /tmp. Healthy once it answers with that version's own code. LAUNCHER_RUNTIME is this image's
# number: raised with what a release's bundle needs of the image (its minRuntime, build.gradle.kts).
ENV DATA_DIR=/data PORT=8810 \
    LAUNCHER_APP=couchdog-archive LAUNCHER_HOME=/data/launcher LAUNCHER_BUNDLED=/app LAUNCHER_RUNTIME=1 \
    LAUNCHER_PUBLIC_KEY=/etc/couchdog-archive/update-key.pem \
    LAUNCHER_COMMAND="sh run.sh" \
    LAUNCHER_HEALTH_CHECK="sh /usr/local/bin/couchdog-archive-health"
VOLUME /data
EXPOSE 8810
# tini is PID 1: it passes the stop on to the launcher, which passes it on to the connector.
ENTRYPOINT ["/usr/bin/tini", "--", "sh", "/usr/local/bin/relaunch"]
