#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
if [ ! -d android-companion ]; then
  if [ -d "$HOME/JARVIS-ONE/JARVIS-ONE/android-companion" ]; then cd "$HOME/JARVIS-ONE/JARVIS-ONE"
  elif [ -d "$HOME/JARVIS-ONE/android-companion" ]; then cd "$HOME/JARVIS-ONE"
  else echo "android-companion not found"; exit 1; fi
fi
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
python3 - "$SCRIPT_DIR" << 'PY'
import base64, pathlib, sys
d = pathlib.Path(sys.argv[1])
mapping = {
  "android-companion/app/src/main/java/com/jarvis/companion/UltronService.kt": "svc.b64",
  "android-companion/app/src/main/java/com/jarvis/companion/MainActivity.kt": "main.b64",
}
for path, name in mapping.items():
    b64 = (d / name).read_text().strip()
    p = pathlib.Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(base64.b64decode(b64))
    print("Wrote", path, p.stat().st_size, "bytes")
print("OK")
PY
echo
echo "Next:"
echo "  git add android-companion/"
echo "  git commit -m \"Fix background mic: release AudioRecord before SpeechRecognizer\""
echo "  git push origin ultron-dev"
