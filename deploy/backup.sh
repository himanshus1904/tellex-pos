#!/bin/bash
# Nightly backup at BACKUP_AT (HHMM, server time; default 0230):
#   1. pg_dump (custom format) of the whole database,
#   2. encrypted with age to BACKUP_AGE_RECIPIENT (a public key "age1..."; the private key is kept OFF the server,
#      so a copy of the backups alone shows no customer data),
#   3. copied to BACKUP_REMOTE with rclone (e.g. "offsite:dinex-backups"; configure the remote with RCLONE_CONFIG_*
#      variables), because a dump on the same disk is not a backup,
#   4. local copies older than BACKUP_KEEP_DAYS are removed (the remote keeps its own lifecycle rules).
# Without a recipient nothing is written: an unencrypted dump of customer phone numbers must not sit on the server.
# Restore: age -d -i key.txt dinex-YYYYMMDD-HHMM.dump.age | pg_restore -d <empty database> --no-owner
#   (age 1.4.0 or newer: the backup key is the post-quantum type)
set -uo pipefail
AT="${BACKUP_AT:-0230}"
KEEP="${BACKUP_KEEP_DAYS:-14}"
if [[ "${BACKUP_AGE_RECIPIENT:-}" != age1* ]]; then
  echo "BACKUP DISABLED: set BACKUP_AGE_RECIPIENT to an age public key (age-keygen; keep the private key off this server)"
fi
[ -z "${BACKUP_REMOTE:-}" ] && echo "WARNING: BACKUP_REMOTE is not set; backups stay on this server only"

backup() {
  local f="/backups/dinex-$(date +%Y%m%d-%H%M).dump.age"
  if pg_dump -Fc -d tellex | age -r "$BACKUP_AGE_RECIPIENT" -o "$f.part" && [ -s "$f.part" ]; then
    mv "$f.part" "$f"; echo "backup ok $f ($(du -h "$f" | cut -f1))"
  else
    echo "BACKUP FAILED"; rm -f "$f.part"; return 1
  fi
  if [ -n "${BACKUP_REMOTE:-}" ]; then
    if rclone copy --immutable "$f" "$BACKUP_REMOTE"; then echo "copied off the server to $BACKUP_REMOTE"; else echo "OFF-SITE COPY FAILED"; fi
  fi
  find /backups \( -name 'dinex-*.dump*' -o -name 'tellex-*.dump*' \) -mtime +"$KEEP" -delete
}

while true; do
  if [ "$(date +%H%M)" = "$AT" ] && [[ "${BACKUP_AGE_RECIPIENT:-}" == age1* ]]; then
    backup
    sleep 61
  fi
  sleep 30
done
