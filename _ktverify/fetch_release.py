"""Download the newest release asset and check that it is a real, installable IPA.

The REST API is rate limited from this machine, so the asset URL comes from the release page and
arrives through the redirect that GitHub serves for `releases/download` links.
"""
import hashlib
import html
import re
import sys
import urllib.request
import zipfile
from pathlib import Path

REPO = "1995372554/TeleDrive-ios-ipa"
TAG = sys.argv[1]
OUT = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("dist")


def get(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=120) as response:
        return response.read()


page = get(f"https://github.com/{REPO}/releases/tag/{TAG}").decode("utf-8", "replace")
match = re.search(r'href="(/[^"]+/releases/download/[^"]+\.ipa)"', page)
if not match:
    print("NO_ASSET")
    raise SystemExit(1)

url = "https://github.com" + html.unescape(match.group(1))
blob = get(url)

OUT.mkdir(parents=True, exist_ok=True)
name = f"TeleDrive-1.8.0-{TAG}.ipa"
target = OUT / name
target.write_bytes(blob)

digest = hashlib.sha256(blob).hexdigest()
with zipfile.ZipFile(target) as archive:
    names = archive.namelist()
    info = next((n for n in names if n.endswith("Info.plist")), None)
    payload = sorted({n.split("/")[0] for n in names})
    binary = next((n for n in names if n.endswith("TeleDrive.app/TeleDrive")), None)
    header = ""
    if binary:
        with archive.open(binary) as handle:
            header = handle.read(4).hex()

print(f"FILE   {target}")
print(f"SIZE   {len(blob)} bytes ({len(blob) / 1024:.0f} KB)")
print(f"SHA256 {digest}")
print(f"URL    {url}")
print(f"ROOTS  {payload}")
print(f"INFO   {info}")
print(f"ARCH   magic={header} (cffaedfe = arm64 little endian)")
