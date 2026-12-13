"""Poll shields + the releases page until a tag newer than `known` shows up.

The GitHub REST API is out of quota for this machine, so the workflow status comes from
shields.io (which keeps its own budget) and the asset list from the release HTML.
"""
import json
import re
import sys
import time
import urllib.request

REPO = "1995372554/TeleDrive-ios-ipa"
KNOWN = int(sys.argv[1]) if len(sys.argv) > 1 else 74
DEADLINE = time.time() + float(sys.argv[2] if len(sys.argv) > 2 else 1500)


def get(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=30) as response:
        return response.read().decode("utf-8", "replace")


def status() -> str:
    try:
        payload = json.loads(get(f"https://img.shields.io/github/actions/workflow/status/{REPO}/ios.yml.json"))
        return f"{payload.get('message')} ({payload.get('color')})"
    except Exception as error:  # noqa: BLE001 - the badge is best effort
        return f"unavailable: {error}"


def tags() -> list[int]:
    try:
        html = get(f"https://github.com/{REPO}/releases")
        return sorted({int(match) for match in re.findall(r"/releases/tag/ipa-(\d+)", html)})
    except Exception as error:  # noqa: BLE001
        print(f"releases unavailable: {error}", flush=True)
        return []


while time.time() < DEADLINE:
    print(f"{time.strftime('%H:%M:%S')} status={status()} tags={tags()}", flush=True)
    fresh = [tag for tag in tags() if tag > KNOWN]
    if fresh:
        print(f"NEW_RELEASE ipa-{max(fresh)}", flush=True)
        break
    time.sleep(60)
else:
    print("TIMEOUT", flush=True)
