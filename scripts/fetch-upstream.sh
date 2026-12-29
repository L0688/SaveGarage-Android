#!/usr/bin/env bash
# Fetches the upstream save-garage sources at the pinned commit and packs engine/, ui/ and vendor/ into
# app/src/main/assets/savegarage.zip, which the Android app unpacks into its files directory on first launch.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
UPSTREAM_REPO="${UPSTREAM_REPO:-https://github.com/NotHGM/save-garage.git}"
UPSTREAM_COMMIT="${UPSTREAM_COMMIT:-4113549e9ddccd00e7b3485b0cc9c280ce18aa3a}"
SRC="${UPSTREAM_SRC:-$ROOT/.upstream/save-garage}"
PACK="$ROOT/.upstream/pack"
ASSETS="$ROOT/app/src/main/assets"

mkdir -p "$ROOT/.upstream" "$ASSETS"

if [ ! -d "$SRC/.git" ]; then
  rm -rf "$SRC"
  git clone --filter=blob:none --no-checkout "$UPSTREAM_REPO" "$SRC"
fi
if ! git -C "$SRC" cat-file -e "$UPSTREAM_COMMIT^{commit}" 2>/dev/null; then
  git -C "$SRC" fetch --depth 1 origin "$UPSTREAM_COMMIT"
fi
if [ ! -d "$SRC/engine" ] || [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null || true)" != "$UPSTREAM_COMMIT" ]; then
  git -C "$SRC" checkout --detach "$UPSTREAM_COMMIT"
fi

rm -rf "$PACK"
mkdir -p "$PACK"
for d in engine ui vendor; do
  cp -R "$SRC/$d" "$PACK/$d"
done
find "$PACK" -type d -name __pycache__ -prune -exec rm -rf {} +
find "$PACK" -type f -name '*.pyc' -delete

python3 - "$PACK" "$ASSETS/savegarage.zip" <<'PY'
import os, sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
tmp = dst + '.tmp'
count = 0
with zipfile.ZipFile(tmp, 'w', zipfile.ZIP_DEFLATED) as z:
    for base in ('engine', 'ui', 'vendor'):
        for root, dirs, files in os.walk(os.path.join(src, base)):
            dirs.sort()
            files.sort()
            for f in files:
                p = os.path.join(root, f)
                z.write(p, os.path.relpath(p, src))
                count += 1
os.replace(tmp, dst)
print('packed %d files into %s (%.1f MB)' % (count, dst, os.path.getsize(dst) / 1048576.0))
PY

printf '%s' "$UPSTREAM_COMMIT" > "$ASSETS/upstream-commit.txt"
echo "upstream commit $UPSTREAM_COMMIT"
