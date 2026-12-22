import io
p="iosApp/Sources/SavedFilesView.swift"
s=open(p,encoding="utf-8").read().splitlines()
d=0
for i,l in enumerate(s,1):
    d+=l.count("{")-l.count("}")
    if i>=136 and i<=150: print(i,d,l)
print("final depth", d)
