# Bark publishes watchmand for x86_64 only; Docker emulates it on arm64 hosts.
FROM scratch
ADD --chmod=0755 --checksum=sha256:bab32d8e404dcffdd0a01720df03d3e0c227c9604b6a111147116169be3e7bf6 https://gitlab.com/api/v4/projects/ark-bitcoin%2Fbark/packages/generic/release-assets/server-0%2E9%2E3/watchmand-0%2E9%2E3-linux-x86_64-musl /watchmand
ENTRYPOINT ["/watchmand", "--config", "/config/watchmand.toml", "start"]
