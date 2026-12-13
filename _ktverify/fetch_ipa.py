"""Download a release's IPA and check it is a real arm64 app bundle."""
import hashlib
import html
import io
import re
import sys
import urllib.request
import zipfile
from pathlib import Path

REPO = "1995372554/TeleDrive-ios-ipa"
TAG = sys.argv[1]


def get(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=180) as response:
        return response.read()


page = get(f"https://github.com/{REPO}/releases/expanded_assets/{TAG}").decode("utf-8", "replace")
match = re.search(r'href="([^"]*releases/download/[^"]*\.ipa)"', page)
if not match:
    print("NO_ASSET")
    raise SystemExit(1)

url = "https://github.com" + html.unescape(match.group(1))
blob = get(url)

out = Path("dist") / f"TeleDrive-1.8.0-{TAG}.ipa"
out.parent.mkdir(parents=True, exist_ok=True)
out.write_bytes(blob)

with zipfile.ZipFile(io.BytesIO(blob)) as archive:
    names = archive.namelist()
    binary = next(n for n in names if n.endswith("TeleDrive.app/TeleDrive"))
    magic = archive.read(binary)[:4].hex()
    info = next(n for n in names if n.endswith(".app/Info.plist"))
    plist = archive.read(info).decode("utf-8", "replace")

print(f"FILE   {out.resolve()}")
print(f"SIZE   {len(blob)} bytes ({len(blob) // 1024} KB)")
print(f"SHA256 {hashlib.sha256(blob).hexdigest()}")
print(f"URL    {url}")
print(f"ROOTS  {sorted({n.split('/')[0] for n in names})}")
print(f"ARCH   magic={magic} (cffaedfe = arm64)")
print(f"BUNDLE {re.search(r'<string>(com\\.drdisagree[^<]*)</string>', plist).group(1)}")
print(f"VERSION {re.search(r'CFBundleShortVersionString</key>\\s*<string>([^<]+)', plist).group(1)}")
