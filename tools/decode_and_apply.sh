#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
if [ ! -d android-companion ]; then
  if [ -d "$HOME/JARVIS-ONE/JARVIS-ONE/android-companion" ]; then cd "$HOME/JARVIS-ONE/JARVIS-ONE"
  elif [ -d "$HOME/JARVIS-ONE/android-companion" ]; then cd "$HOME/JARVIS-ONE"
  else echo "android-companion not found. cd into repo root first."; exit 1; fi
fi
DIR="$(cd "$(dirname "$0")" && pwd)"
python3 - "$DIR" << 'PY'
import base64, gzip, pathlib, sys
tools = pathlib.Path(sys.argv[1])
files = {
  "android-companion/app/src/main/java/com/jarvis/companion/UltronService.kt": "svc.gz.b64",
  "android-companion/app/src/main/java/com/jarvis/companion/MainActivity.kt": "main.gz.b64",
}
for path, name in files.items():
    data = gzip.decompress(base64.b64decode((tools / name).read_text().strip()))
    p = pathlib.Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(data)
    print("Wrote", path, len(data), "bytes")
print("OK - files restored")
PY
echo
echo "Next commands:"
echo "  git add android-companion/"
echo "  git commit -m \"Fix background mic: release AudioRecord before SpeechRecognizer\""
echo "  git push origin ultron-dev"
