# pgscrape with Java and the PostgreSQL 19 client tools. Built by build-image.sh.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

RUN apk add --no-cache openjdk25-jre-headless postgresql19-client \
  && adduser -D -u 1000 pgscrape \
  && mkdir /work \
  && chown pgscrape /work

ARG VERSION
LABEL org.opencontainers.image.title="pgscrape" \
  org.opencontainers.image.version="$VERSION"
COPY target/pgscrape-$VERSION-all.jar /opt/pgscrape.jar

# Also for users that --user brings along and the image does not know.
# UTF-8, so that file names with any character work.
ENV HOME=/home/pgscrape LANG=C.UTF-8
RUN chmod 755 /home/pgscrape
USER pgscrape
WORKDIR /work
ENTRYPOINT ["java", "-jar", "/opt/pgscrape.jar"]
