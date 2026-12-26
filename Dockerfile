# Builds JTAK Server from source and runs it as an unprivileged user.
FROM --platform=$BUILDPLATFORM docker.io/library/eclipse-temurin:25-jdk-noble@sha256:e1a6ad3d4280bd8c0e501c240b51c85534caf2322a2ae9156fc64ed263f3892f AS build
ARG JTAK_VERSION=0.0.0-docker
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon --console=plain -PjtakVersion="$JTAK_VERSION" :jar

FROM docker.io/library/eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
RUN useradd --uid 10001 --no-create-home --home-dir /var/lib/jtak --shell /usr/sbin/nologin jtak \
 && mkdir -p /opt/jtak /var/lib/jtak && chown jtak:jtak /var/lib/jtak \
 && printf '#!/bin/sh\nexec java -jar /opt/jtak/jtak-server.jar "$@"\n' > /usr/local/bin/jtak \
 && chmod 755 /usr/local/bin/jtak
COPY --from=build /src/build/libs/jtak-server.jar /opt/jtak/jtak-server.jar
ENV JTAK_DATA=/var/lib/jtak
USER jtak
VOLUME /var/lib/jtak
EXPOSE 8089 8087/tcp 8087/udp 8443 8446 8080 9000 9001 9002 8554 1935 8000-8001/udp 64738/tcp 64738/udp 3478/udp 49160-49200/udp
ENTRYPOINT ["jtak"]
CMD ["run"]
