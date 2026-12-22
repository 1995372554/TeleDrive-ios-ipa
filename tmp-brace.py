import re,sys
for f in ["iosApp/Sources/DrivesView.swift","iosApp/Sources/MainTabsView.swift","iosApp/Sources/SettingsHubView.swift","iosApp/Sources/AppTheme.swift","iosApp/Sources/RootView.swift"]:
    s=open(f,encoding="utf-8").read()
    print(f, "braces", s.count("{"), s.count("}"), "parens", s.count("("), s.count(")"), "brackets", s.count("["), s.count("]"))
