# Nightly backups: pg_dump, encrypted with age (public key only on the server), copied off the server with rclone.
FROM postgres:16-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends age rclone ca-certificates && rm -rf /var/lib/apt/lists/*
COPY backup.sh /backup.sh
RUN mkdir -p /backups && chown postgres:postgres /backups
USER postgres
ENTRYPOINT ["bash", "/backup.sh"]
