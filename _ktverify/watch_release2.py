"""Wait for a release tag above `known` and say which kind it is (ipa or log)."""
import json
import re
import sys
import time
import urllib.request

REPO = "1995372554/TeleDrive-ios-ipa"
KNOWN = int(sys.argv[1]) if len(sys.argv) > 1 else 75
MINUTES = float(sys.argv[2]) if len(sys.argv) > 2 else 26


def get(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=30) as response:
        return response.read().decode("utf-8", "replace")


def status() -> str:
    try:
        payload = json.loads(get(f"https://img.shields.io/github/actions/workflow/status/{REPO}/ios.yml.json"))
        return str(payload.get("message"))
    except Exception as error:  # noqa: BLE001
        return f"unavailable({error})"


def tags() -> list[str]:
    try:
        html = get(f"https://github.com/{REPO}/releases")
        return sorted(set(re.findall(r"/releases/tag/(ipa|log)-(\d+)", html)))
    except Exception as error:  # noqa: BLE001
        print(f"releases unavailable: {error}", flush=True)
        return []


deadline = time.time() + MINUTES * 60
while time.time() < deadline:
    found = [(kind, int(number)) for kind, number in tags() if int(number) > KNOWN]
    print(f"{time.strftime('%H:%M:%S')} status={status()} new={found}", flush=True)
    if found:
        print("READY " + " ".join(f"{kind}-{number}" for kind, number in sorted(found, key=lambda p: p[1])), flush=True)
        break
    time.sleep(60)
else:
    print("TIMEOUT", flush=True)
