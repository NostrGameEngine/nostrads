FROM docker.io/cloudflare/cloudflared:2026.10.3@sha256:faa8e0a1475f137c910be6025f43c8e4092fdd35461b31e19fd1390657a1ff39 AS tunnel

FROM docker.io/library/eclipse-temurin:21-jre-noble@sha256:ca397720325ceefe39ce397f186759fc87d9efafb2dc4ce53315980844c2f4f2 AS native

ARG TARGETARCH
COPY dist/portable/nostrads-delegate-fat-all.jar /tmp/nostrads-delegate.jar
RUN apt-get update \
    && apt-get install --yes --no-install-recommends unzip \
    && case "$TARGETARCH" in amd64) native_arch=x86_64 ;; arm64) native_arch=aarch64 ;; *) exit 1 ;; esac \
    && mkdir -p /native \
    && unzip -p /tmp/nostrads-delegate.jar "natives/linux/${native_arch}/libsaferalloc.so" > /native/libsaferalloc.so \
    && chmod 0555 /native/libsaferalloc.so \
    && unzip -p /tmp/nostrads-delegate.jar "org/sqlite/native/Linux/${native_arch}/libsqlitejdbc.so" > /native/libsqlitejdbc.so \
    && test -s /native/libsqlitejdbc.so \
    && chmod 0555 /native/libsqlitejdbc.so \
    && rm -rf /var/lib/apt/lists/* /tmp/nostrads-delegate.jar

FROM docker.io/library/eclipse-temurin:21-jre-noble@sha256:ca397720325ceefe39ce397f186759fc87d9efafb2dc4ce53315980844c2f4f2

LABEL org.opencontainers.image.source="https://github.com/NostrGameEngine/nostrads"
LABEL org.opencontainers.image.description="NostrAds delegate service"

RUN apt-get update \
    && apt-get install --yes --no-install-recommends tini \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 nostrads \
    && useradd --system --uid 10001 --gid 10001 --home-dir /data --shell /usr/sbin/nologin nostrads \
    && install -d -o nostrads -g nostrads -m 0700 /data \
    && install -d -m 0555 /app /app/native

COPY --chmod=0444 dist/portable/nostrads-delegate-fat-all.jar /app/nostrads-delegate.jar
COPY --from=native --chmod=0555 /native/libsaferalloc.so /app/native/libsaferalloc.so
COPY --from=native --chmod=0555 /native/libsqlitejdbc.so /app/native/libsqlitejdbc.so
COPY --from=tunnel --chmod=0555 /usr/local/bin/cloudflared /usr/local/bin/cloudflared
COPY --chmod=0555 entrypoint.sh /app/entrypoint.sh


RUN chmod 0555 /app /app/native

ENV APP_DATA_DIR=/data

VOLUME ["/data"]
WORKDIR /data
USER 10001:10001
STOPSIGNAL SIGTERM

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/app/entrypoint.sh"]
