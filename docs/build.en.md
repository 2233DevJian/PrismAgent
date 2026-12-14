[← Prism](../README.en.md)　·　[简体中文](build.md)　·　**English**

# Build and verify

These steps produce a debug APK for an ARM64 Android phone. Allow disk space and network access for the runtime archives and Gradle dependencies on the first build.

| Tool | Requirement |
| --- | --- |
| Java | JDK 21. Check that `java -version` and Gradle use the same JDK |
| Android SDK | Platform 36 and Build Tools 36.0.0. Set `ANDROID_HOME` or define `sdk.dir` in an untracked `local.properties` |
| Python | 3.9 or newer. Substitute `python3` for `python` as needed |
| Node.js and npm | Only for UI tests. Node.js 22 or 24 is recommended |

## 1. Prepare the runtime

```sh
git clone https://github.com/2233DevJian/PrismAgent.git
cd PrismAgent
python tools/runtime/prepare.py
```

The [preparation script](../tools/runtime/prepare.py) downloads pinned upstream files, verifies their hashes and extracts ARM64 executables, base files and notices. The cache defaults to `.cache/prism-android-runtime` under your home directory. Use `--cache` to choose another path. Keep archives, login state, signing keys and generated `.so` files out of Git.

## 2. Build and install

**Windows PowerShell**

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

**macOS / Linux**

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Check the runtime payload sizes and hashes, ELF load segments and the app’s DEX files against this build.

```sh
python tools/runtime/verify_apk.py app/build/outputs/apk/debug/app-debug.apk --project-dex app/build/intermediates/dex/debug/mergeProjectDexDebug
```

Copy the APK to the phone and install it. With one authorized test device attached, you can also run `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Updating in place requires a matching signing key. If signatures differ, check the key and back up your data first. Uninstalling erases the app’s private data.

## 3. Run UI tests

```sh
npm ci --prefix tools/optical-tests
npm test --prefix tools/optical-tests
```

These tests use jsdom. Check browser sign-in, accessibility binding, folder access and task recovery separately on a device. Try the [sample workbook](../README.en.md#quick-start) and open the resulting file in a spreadsheet app.

## Update manifest

The default endpoint is `https://prismagent.top/updates.json`. To use your own HTTPS service, append `-PprismUpdateManifestUrl=https://updates.example.org/prism/updates.json` to the Gradle build command and replace the example domain. Return HTTP 200 directly. The client does not follow redirects.

```json
{
  "stable": { "versionCode": 9, "versionName": "0.6.1" },
  "beta": null
}
```

A `null` channel has no release. The client compares `versionCode` values. With automatic checks enabled, returning to the foreground checks the active channel after 12 hours following a successful check or 15 minutes after a failure. A manual check can retry immediately. The example illustrates the format only. The service response determines availability.

[Runtime sources and notices](../app/src/main/assets/runtime/SOURCES.md) · [Update implementation](../app/src/main/java/dev/prism/agent/UpdateSettings.kt)
