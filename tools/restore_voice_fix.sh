#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
python3 - "$ROOT" <<'PY'
import base64, gzip, pathlib, sys
root = pathlib.Path(sys.argv[1])
dest = root / "android-companion/app/src/main/java/com/jarvis/companion"
for name, fname in [
    ("MainActivity.kt", "voice_fix_ma.gz.b64"),
    ("UltronService.kt", "voice_fix_us.gz.b64"),
]:
    data = gzip.decompress(base64.b64decode((root / "tools" / fname).read_text().strip()))
    out = dest / name
    out.write_bytes(data)
    print("restored", out, len(data), "bytes")
PY
