# Builds the connector with its Gradle wrapper, then runs it on a Java 21 runtime.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN ./gradlew --no-daemon --version
COPY src src
RUN ./gradlew --no-daemon installDist -x test

FROM eclipse-temurin:21-jre
RUN useradd --system --create-home --uid 10001 connector && mkdir /data && chown connector /data
COPY --from=build /src/build/install/couchdog-archive /opt/couchdog-archive
USER connector
ENV DATA_DIR=/data PORT=8789
VOLUME /data
EXPOSE 8789
ENTRYPOINT ["/opt/couchdog-archive/bin/couchdog-archive"]
