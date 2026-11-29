import json
import sys

text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
body = text.split("\n", 1)[1] if text.startswith("{") and "\n" in text else text
try:
    data = json.loads(body)
except Exception:
    print(text[:6000])
    raise SystemExit
images = data.get("usedImages", [])
for t in data.get("threads", []):
    if t.get("triggered"):
        for fr in t.get("frames", [])[:40]:
            i = fr.get("imageIndex")
            img = images[i] if i is not None and i < len(images) else {}
            print(img.get("name", "?"), fr.get("symbol", "?"), fr.get("imageOffset", ""))
print("exception:", data.get("exception"), "termination:", data.get("termination"))
