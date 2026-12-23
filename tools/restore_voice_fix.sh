#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
python3 - "$ROOT" <<'PY'
import base64, gzip, pathlib, sys
root = pathlib.Path(sys.argv[1])
dest = root / "android-companion/app/src/main/java/com/jarvis/companion"

def load(prefix):
    parts_dir = root / "tools" / "parts"
    chunks = sorted(parts_dir.glob(prefix + ".*"), key=lambda p: int(p.suffix[1:]) if p.suffix[1:].isdigit() else 0)
    if not chunks:
        # fallback single file
        single = root / "tools" / f"voice_fix_{prefix}.gz.b64"
        if single.exists():
            return single.read_text().strip()
        raise SystemExit(f"missing parts for {prefix}")
    return "".join(p.read_text().strip() for p in chunks)

for name, prefix in [("MainActivity.kt", "ma"), ("UltronService.kt", "us")]:
    b64 = load(prefix)
    data = gzip.decompress(base64.b64decode(b64))
    out = dest / name
    out.write_bytes(data)
    print("restored", out, len(data), "bytes")
PY
