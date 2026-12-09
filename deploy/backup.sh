#!/bin/bash
# Nightly compressed dump into the "backups" volume; keeps BACKUP_KEEP_DAYS days.
# Copy /backups off the server (object storage) with your provider's tool; a dump only on the same disk is not a backup.
set -uo pipefail
while true; do
  now=$(date +%H%M)
  if [ "$now" = "0230" ]; then
    f="/backups/tellex-$(date +%Y%m%d-%H%M).dump"
    if pg_dump -Fc -d tellex -f "$f.part"; then mv "$f.part" "$f"; echo "backup ok $f"; else echo "BACKUP FAILED"; rm -f "$f.part"; fi
    find /backups -name 'tellex-*.dump' -mtime +"${BACKUP_KEEP_DAYS}" -delete
    sleep 61
  fi
  sleep 30
done
