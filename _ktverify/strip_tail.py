"""Remove the stray presentation modifier that landed after the file's last closing brace."""
import re

PATH = "iosApp/Sources/DrivesView.swift"

with open(PATH, "rb") as handle:
    text = handle.read().decode("utf-8")

pattern = re.compile(r"\n\s*\.fullScreenCover\(isPresented: \$showingPreview\) \{\s*\n\s*MediaPreviewView\(files: siblings, start: file\)\s*\n\s*\}\s*$")
stripped, count = pattern.subn("\n", text)

with open(PATH, "wb") as handle:
    handle.write(stripped.encode("utf-8"))

print(f"removed={count} tail={stripped[-60:]!r}")
