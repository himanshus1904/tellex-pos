# Nightly backups: pg_dump, encrypted with age (public key only on the server), copied off the server with rclone.
#
# age is built from source at a pinned version: the backup key is the post-quantum type ("age1pq1..."), which needs
# age 1.3 or newer, and Debian bookworm's package is older. The Go module mirror checks every download against Go's
# public checksum database, so a tampered copy fails the build.
FROM golang:1.27-bookworm AS age
RUN CGO_ENABLED=0 GOBIN=/out go install filippo.io/age/cmd/age@v1.4.0 filippo.io/age/cmd/age-keygen@v1.4.0

FROM postgres:16-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends rclone ca-certificates && rm -rf /var/lib/apt/lists/*
COPY --from=age /out/age /out/age-keygen /usr/local/bin/
COPY backup.sh /backup.sh
RUN mkdir -p /backups && chown postgres:postgres /backups && age --version
USER postgres
ENTRYPOINT ["bash", "/backup.sh"]
