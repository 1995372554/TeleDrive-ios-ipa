# Building the iOS app

TeleDrive is an Android/desktop app. This tree adds an iOS target, but it is a **reduced** app:
sign-in, drive list, file browsing and download. The full desktop UI (backup scheduler, trash,
gallery, proxy editor, change log) is not ported.

Nothing here can be compiled on Windows. The Apple toolchain only runs on macOS, so the build
happens on a GitHub Actions macOS runner.

## Runs on iOS 26.6

The app targets iOS 16.0 and up, and is built with the newest Xcode 26 available on the
runner, so it is a native arm64 binary for iOS 26.6 with no compatibility shims needed.

One deliberate choice: `Info.plist` sets `UIDesignRequiresCompatibility` to `YES`. Without it,
building against an iOS 26 SDK makes the system redraw every navigation bar, list row and
control with Liquid Glass. This UI was written without a device to look at, and the layout
constants assume the older metrics, so the compatible appearance is the one that was actually
designed for. Apple documents the key for exactly this - reviewing and refining a UI - and it is
ignored when building for iOS 27 or later, at which point the shim should simply be deleted.

## What you get

`TeleDrive-unsigned.ipa` - an unsigned archive. It cannot be installed as-is; see
[Installing](#installing).

## Step by step

1. **Get the tree onto GitHub.** Unzip, then from inside the folder:

   ```bash
   git init
   git add -A
   git commit -m "iOS target"
   git branch -M main
   git remote add origin https://github.com/<you>/<repo>.git
   git push -u origin main
   ```

   The workflow listens on both `master` and `main`, so either name works.

2. **Start the build.** The `ios` workflow runs on its own only when `shared/`, `iosApp/`,
   `scripts/` or the workflow itself changes, and a first push changes all of them. If it did not
   start, open **Actions -> ios -> Run workflow -> main**.

3. **Wait.** About 60-90 minutes on the first run; most of it is TDLib compiling from source.
   Later runs reuse the `tdlib-1.8.66-ios-device` cache and take a few minutes. Watch the log for
   the `Build tdjson` step - if TDLib fails, everything after it is meaningless.

4. **Download.** On the finished run page, scroll to **Artifacts** and download
   `TeleDrive-unsigned-ipa`. Unzip it to get `TeleDrive-unsigned.ipa`.

5. **Install it.** The archive is unsigned, so iOS will refuse it as-is. Pick one:

   - **[Sideloadly](https://sideloadly.io)** (Windows or macOS) or **AltStore** - plug the
     iPhone in, drop the `.ipa` in, sign in with your Apple ID. Free accounts: the app works for
     7 days, then re-sign. Paid developer account: a year.
   - **Xcode**, if you have a Mac: `cd iosApp && xcodegen generate`, open the project, set your
     team under *Signing & Capabilities*, run on the device.

6. **First launch.** Paste your own `api_id` and `api_hash` from
   [my.telegram.org](https://my.telegram.org) -> *API development tools*, then sign in by phone
   number. These credentials are yours, not baked into the app.

## If something fails

| Symptom | Cause | Fix |
|---|---|---|
| `No Xcode 26 found` warning | runner image changed | build still works on the default Xcode; check the log for the actual version |
| TDLib step fails on `appletvsimulator` | stale `xcode-select` | the workflow already points it at the newest Xcode; re-run |
| `framework 'Shared' not found` | Gradle link step ran after Xcode | check the `Link framework` step passed before `xcodebuild` |
| `-ltdjson` not found | TDLib cache restored without the library | delete the `tdlib-1.8.66-ios-device` cache in the Actions tab and re-run |
| Installs, then crashes at launch | Kotlin/Native ObjC bridge mismatch | this tree has never been built; read the device console (`log stream`) and fix the Swift call it names |

## Building with ios-builder instead

[ios-builder](https://github.com/MobAI-App/ios-builder) runs the build on a GitHub macOS runner from
Windows. It recognises this project as `kmp` on its own and finds `iosApp/` through the
`ios.path` entry, so nothing needs configuring beyond the steps below.

```powershell
# after installing builder.exe and adding it to PATH
builder auth github
builder init
builder ios build
```

The IPA lands in `.\dist\`.

Two things are worth knowing about how it fits this project:

- It does **not** run Gradle itself. Its runner assumes the Kotlin framework is produced by an
  Xcode build phase, so on a plain Kotlin Multiplatform project like this one nothing builds it.
  That gap is closed here: `iosApp/project.yml` carries a `preBuildScripts` phase that runs
  `scripts/build-tdlib-ios.sh` and `./gradlew :shared:linkDebugFrameworkIosArm64` when their
  outputs are missing, and `xcodebuild` treats a pre-build phase as part of the build.
- The bundled `.github/workflows/ios.yml` builds both artifacts in their own cached steps and then
  sets `TELEDRIVE_PREBUILT=1` before `xcodebuild`, so the phase stands down. When ios-builder runs
  `xcodebuild` without that flag, the phase does the work.

The first ios-builder run therefore compiles TDLib once (roughly 40 minutes). Later runs reuse
nothing, because ios-builder does not cache `native/tdjson`; use the bundled workflow if you want
the cache.

If you have a paid Apple Developer account, `builder signing setup --distribution store` can fetch a
certificate and profile without a Mac, and `builder signing p12` exports a `.p12` for Sideloadly.
With a free Apple ID neither applies; sign with Sideloadly directly.

## Installing

The archive is unsigned. iOS refuses to run unsigned code, and no build process can change that -
it is a platform rule, not a configuration problem. Two ways to fix it:

- **Sideloadly** or **AltStore** with your own Apple ID. Free accounts sign for 7 days and need
  re-signing after; a paid developer account signs for a year.
- **Xcode**: open `iosApp/project.yml` via XcodeGen, set your team under *Signing*, and run on your
  device.

Either way the bundle id must be unique to you. Change `PRODUCT_BUNDLE_IDENTIFIER` in
`iosApp/project.yml` before pushing if `com.drdisagree.teledrive.ios` is taken.

## What was changed

| Area | Change |
|---|---|
| `shared/build.gradle.kts` | `iosArm64` / `iosSimulatorArm64` / `iosX64` targets, hand-built `iosMain` (the repo sets `kotlin.mpp.applyDefaultHierarchyTemplate=false`), `cinterop("tdjson")`, static `Shared` framework, `kspIos*` for Room |
| `shared/src/nativeInterop/tdjson.def` | TDLib C interface, so cinterop does not need the source tree |
| `shared/src/commonMain/.../crypto/` | `ChaCha20`, `KeyDerivation`, `RootKeyCrypto` |
| `shared/src/iosMain/.../tdjson/` | `CInteropTdJsonTransport` - the only Apple-specific code |
| `shared/src/iosMain/.../ios/` | `IosAppFacade`, the single type Swift touches |
| `iosApp/` | SwiftUI shell: sign-in, drives, files |
| `scripts/build-tdlib-ios.sh` | Builds `libtdjson.a` for iOS device or simulator |
| `.github/workflows/ios.yml` | The pipeline |

### Why TDLib over JSON instead of the desktop client

`DesktopTelegramClient` binds `it.tdlight`, which ships JVM natives only. The iOS build talks to
TDLib through its C JSON interface (`td_send` / `td_receive`) and decodes the same payloads the
desktop client handles. That keeps the 45-method `TelegramClient` contract intact and puts the
platform-specific surface at roughly 40 lines.

### Why the keychain key instead of wrapped key files

The desktop build wraps content keys under a platform key and stores the wrapped copies in
`filesDir/keys`. On iOS the keychain is already that secure store, so this build keeps one root key
there and derives every other key from it with ChaCha20. A lost keychain item loses all derived
keys together, which is the safe direction: no session database can outlive the key that opens it.

## Limits worth knowing

- **Not compiled here.** The build machine has no Apple toolchain, so this tree has never produced
  a binary. The Kotlin logic was type-checked and unit-tested, but Swift and linking are unverified
  until CI runs.
- **Reduced feature set.** No backup scheduler, no trash, no gallery, no proxy UI.
- **TDLib pin.** `scripts/build-tdlib-ios.sh` pins commit `f0e9e88207a5d4dd3df78562de3b6c855c67de75`
  (version 1.8.66). There is no `v1.8.66` tag - upstream stopped tagging at `v1.8.0` and only
  bumps the version in `CMakeLists.txt`, so the commit is what the script checks out.
  The reason for the pin: before 1.8.8 the database key had its own handshake
  (`checkDatabaseEncryptionKey`) and TDLib first created a *plaintext* database, then converted
  it in place with `sqlcipher_export('encrypted')`. That conversion answers 400 on this build,
  so sign-in stalled before the phone number every time. From 1.8.8 the key travels inside
  `setTdlibParameters` and both that function and the wait state are gone. Bumping again changes
  the wire format and may need `TdJsonTelegramClient` updates.
- **Room on iOS** is wired (`kspIos*`) but the reduced app does not open the database yet; the shell
  keeps its state in memory.
