# syntax=docker/dockerfile:1

FROM debian:bookworm-slim AS downloader

ARG BARK_VERSION=0.9.3
ARG TARGETARCH
ARG BARKD_SHA256_AMD64=f9a7d2eebae3cfdd83c8b2d8bfafea7825c794ec322ca9406a91cf64af676102
ARG BARKD_SHA256_ARM64=2083303bccaf842b0e30695ae8a2bdada179d87d3178533a6d48117078bce766

RUN apt-get update \
    && apt-get install --yes --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && case "${TARGETARCH}" in \
        amd64) release_arch="x86_64"; checksum="${BARKD_SHA256_AMD64}" ;; \
        arm64) release_arch="arm64"; checksum="${BARKD_SHA256_ARM64}" ;; \
        *) echo "Unsupported Barkd architecture: ${TARGETARCH}" >&2; exit 1 ;; \
    esac \
    && curl --fail --location --show-error \
        "https://gitlab.com/ark-bitcoin/bark/-/releases/bark-${BARK_VERSION}/downloads/barkd-${BARK_VERSION}-linux-${release_arch}" \
        --output /barkd \
    && echo "${checksum}  /barkd" | sha256sum --check \
    && chmod 0755 /barkd

FROM debian:bookworm-slim

RUN apt-get update \
    && apt-get install --yes --no-install-recommends ca-certificates gosu \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system barkd \
    && useradd --system --gid barkd --home-dir /data --no-create-home barkd \
    && install --directory --owner barkd --group barkd --mode 0700 /data

COPY --from=downloader /barkd /usr/local/bin/barkd
COPY docker/barkd/entrypoint.sh /usr/local/bin/barkd-entrypoint

ENV BARKD_DATADIR=/data/barkd \
    BARKD_BIND_HOST=:: \
    BARKD_BIND_PORT=3000 \
    BARKD_NO_UI=true

EXPOSE 3000

ENTRYPOINT ["/usr/local/bin/barkd-entrypoint"]
CMD ["barkd"]
