path = "iosApp/Sources/RootView.swift"
src = open(path, encoding="utf-8").read()
old = """    var body: some View {
        NavigationStack {
            content
        }
    }
"""
new = """    var body: some View {
        if let auth = model.auth, auth.isReady {
            MainTabsView()
        } else {
            NavigationStack {
                content
            }
        }
    }
"""
assert old in src
src = src.replace(old, new, 1)
open(path, "w", encoding="utf-8", newline="\n").write(src)
print("ok")
