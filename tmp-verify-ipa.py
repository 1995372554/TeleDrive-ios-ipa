import zipfile, plistlib
z = zipfile.ZipFile(r"dist\TeleDrive-unsigned-ipa93.ipa")
names = z.namelist()
print("entries", len(names))
app = [n for n in names if n.startswith("Payload/TeleDrive.app/")][:10]
print("\n".join(app))
info = plistlib.loads(z.read("Payload/TeleDrive.app/Info.plist"))
for k in ("CFBundleIdentifier","CFBundleShortVersionString","CFBundleVersion","MinimumOSVersion","CFBundleExecutable"):
    print(k, "=", info.get(k))
exe = "Payload/TeleDrive.app/" + info["CFBundleExecutable"]
print("exe size", z.getinfo(exe).file_size)
print("has Assets.car", any(n.endswith("Assets.car") for n in names))
print("frameworks", [n for n in names if "/Frameworks/" in n][:5])
