# Not built or tested as part of development; see README.md, "Running in a container".
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY src src
RUN ./gradlew --no-daemon assemble

# Java 24 or newer at run time: it no longer pins virtual threads inside synchronized blocks.
FROM eclipse-temurin:25-jre AS jre

FROM debian:trixie-slim
COPY --from=jre /opt/java/openjdk /opt/java
RUN useradd --system --uid 10001 --home-dir /nonexistent --shell /usr/sbin/nologin transcode \
    && install -d -o transcode -g transcode /data
COPY --from=build /src/build/start.sh /app/
COPY --from=build /src/build/transcode-server /app/transcode-server
COPY --from=build /src/build/ffmpeg /app/ffmpeg
USER transcode
# Most of the memory belongs to the ffmpeg processes, not to the JVM.
ENV STORAGE_DIR=/data JAVA_HOME=/opt/java JAVA_OPTS=-XX:MaxRAMPercentage=15
VOLUME /data
EXPOSE 8080
ENTRYPOINT ["/app/start.sh"]
