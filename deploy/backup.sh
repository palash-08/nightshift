#!/usr/bin/env bash
set -euo pipefail

# Online SQLite backup for Nightshift controller + pi-durable databases.
# Each database is snapshotted independently with SQLite's online backup API;
# a missing database is skipped. Use --allow-missing when neither database is expected.
# Usage: sudo deploy/backup.sh [--allow-missing] [state_dir] [backup_dir] [keep_days]

ALLOW_MISSING=0
POSITIONAL=()
for arg in "$@"; do
  case "$arg" in
    --allow-missing)
      ALLOW_MISSING=1
      ;;
    -*)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
    *)
      POSITIONAL+=("$arg")
      ;;
  esac
done
if [[ ${#POSITIONAL[@]} -gt 3 ]]; then
  echo "Usage: $0 [--allow-missing] [state_dir] [backup_dir] [keep_days]" >&2
  exit 2
fi

STATE_DIR="${POSITIONAL[0]:-/var/lib/nightshift}"
BACKUP_DIR="${POSITIONAL[1]:-/var/backups/nightshift}"
KEEP_DAYS="${POSITIONAL[2]:-7}"
if ! [[ "$KEEP_DAYS" =~ ^[0-9]+$ ]]; then
  echo "keep_days must be a non-negative integer: $KEEP_DAYS" >&2
  exit 2
fi
# Second-resolution UTC stamp keeps repeated backups on the same day distinct.
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"

umask 077
mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

python3 - "$STATE_DIR" "$BACKUP_DIR" "$STAMP" "$ALLOW_MISSING" <<'PY'
import os, pathlib, sqlite3, sys, tempfile, urllib.parse

state_dir = pathlib.Path(sys.argv[1])
backup_dir = pathlib.Path(sys.argv[2])
stamp = sys.argv[3]
allow_missing = sys.argv[4] == "1"

found_any = False
for name in ("nightshift.sqlite3", "nightshift-durable.sqlite3"):
    src_path = state_dir / name
    if not src_path.is_file():
        print(f"skip (missing): {src_path}")
        continue
    found_any = True
    dst_path = backup_dir / f"{src_path.stem}-{stamp}.sqlite3"
    src_uri = f"file:{urllib.parse.quote(str(src_path.resolve()), safe='/')}?mode=ro"
    fd, tmp_name = tempfile.mkstemp(
        dir=backup_dir, prefix=f".{src_path.stem}-{stamp}.", suffix=".tmp"
    )
    os.close(fd)
    tmp_path = pathlib.Path(tmp_name)
    try:
        tmp_path.chmod(0o600)
        src = sqlite3.connect(src_uri, uri=True, timeout=10)
        dst = sqlite3.connect(tmp_path)
        try:
            src.backup(dst)
            check = dst.execute("PRAGMA integrity_check").fetchall()
            if check != [("ok",)]:
                raise RuntimeError(f"integrity_check failed for {src_path}: {check!r}")
        finally:
            dst.close()
            src.close()
        tmp_path.chmod(0o600)
        os.replace(tmp_path, dst_path)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise
    print(f"backed up: {dst_path} ({dst_path.stat().st_size} bytes)")

if not found_any and not allow_missing:
    print(
        f"error: no Nightshift SQLite databases found in {state_dir} "
        "(pass --allow-missing to allow an empty backup)",
        file=sys.stderr,
    )
    sys.exit(1)
PY

find "$BACKUP_DIR" -maxdepth 1 -type f -name 'nightshift*.sqlite3' -mtime +"$KEEP_DAYS" -delete
