# Not built or tested as part of development; see README.md, "Running in a container".
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY src src
RUN ./gradlew --no-daemon bootJar

# Java 24 or newer at run time: it no longer pins virtual threads inside synchronized blocks.
FROM eclipse-temurin:25-jre AS jre

FROM debian:trixie-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*
COPY --from=jre /opt/java/openjdk /opt/java
RUN useradd --system --uid 10001 --home-dir /nonexistent --shell /usr/sbin/nologin transcode \
    && install -d -o transcode -g transcode /data
COPY --from=build /src/build/libs/transcode-server-*.jar /app/transcode-server.jar
USER transcode
ENV STORAGE_DIR=/data
VOLUME /data
EXPOSE 8080
# Most of the memory belongs to the ffmpeg processes, not to the JVM.
ENTRYPOINT ["/opt/java/bin/java", "-XX:MaxRAMPercentage=15", "-jar", "/app/transcode-server.jar"]
