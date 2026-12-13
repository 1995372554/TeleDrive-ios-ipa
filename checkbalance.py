import re, sys, pathlib

root = pathlib.Path(r"D:\Documents\deepseek-harness\default-workspace\TeleDrive-ios")
files = list((root / "iosApp" / "Sources").glob("*.swift")) + list((root / "shared" / "src" / "iosMain").rglob("*.kt"))

def strip(code, kind):
    out = []
    i = 0
    n = len(code)
    while i < n:
        c = code[i]
        if kind == "swift" and code.startswith("//", i):
            while i < n and code[i] != "\n":
                i += 1
        elif kind == "swift" and code.startswith("/*", i):
            i = code.find("*/", i)
            i = n if i < 0 else i + 2
        elif kind == "kt" and code.startswith("//", i):
            while i < n and code[i] != "\n":
                i += 1
        elif kind == "kt" and code.startswith("/*", i):
            i = code.find("*/", i)
            i = n if i < 0 else i + 2
        elif c == '"':
            # multiline string or regular string
            if code.startswith('"""', i):
                j = code.find('"""', i + 3)
                i = n if j < 0 else j + 3
            else:
                i += 1
                while i < n:
                    if code[i] == "\\":
                        i += 2
                        continue
                    if code[i] == '"':
                        i += 1
                        break
                    if code[i] == "\n":
                        break
                    i += 1
        else:
            out.append(c)
            i += 1
    return "".join(out)

problems = []
for f in files:
    kind = "swift" if f.suffix == ".swift" else "kt"
    code = f.read_text(encoding="utf-8", errors="replace")
    s = strip(code, kind)
    for open_c, close_c in (("{", "}"), ("(", ")"), ("[", "]")):
        if s.count(open_c) != s.count(close_c):
            problems.append(f"{f.name}: {open_c}{s.count(open_c)} vs {close_c}{s.count(close_c)}")

print("\n".join(problems) if problems else "balance OK")
print("files checked:", len(files))
