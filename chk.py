import sys
files=["shared/src/iosMain/kotlin/com/drdisagree/teledrive/ios/IosAppFacade.kt","shared/src/iosMain/kotlin/com/drdisagree/teledrive/ios/IosSettings.kt","shared/src/commonMain/kotlin/com/drdisagree/teledrive/core/telegram/tdjson/TdJsonTelegramClient.kt","shared/src/commonMain/kotlin/com/drdisagree/teledrive/core/telegram/TelegramClient.kt"]
for f in files:
    s=open(f,encoding="utf-8").read()
    print(f.split("/")[-1], "braces", s.count("{")-s.count("}"), "parens", s.count("(")-s.count(")"))
