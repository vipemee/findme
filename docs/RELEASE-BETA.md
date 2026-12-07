# Beta release process (Android)

This document describes the exact procedure for publishing a **beta version** of HopMap,
intended for testers (e.g. the developer's second phone) via **GitHub Releases
+ Obtainium**. The production version (Google Play, F-Droid) is not covered here.

## Principles

- The beta channel = a **GitHub pre-release** (tag `v0.1.0-betaN`) with the APK attached as an asset.
- Testers install / update via **Obtainium** (a FOSS app that watches GitHub
  releases), or by downloading the APK by hand.
- No APK is versioned in git: only the tag is pushed, the APK is uploaded to the release.

## Build prerequisites (developer workstation)

- JDK 17 (`JAVA_HOME=C:/dev/java/jdk17`), Android SDK (`ANDROID_HOME=C:/android_sdk`,
  platforms `android-37` + build-tools installed).
- `android/local.properties` contains `sdk.dir=C:/android_sdk` (gitignored file).
- The `gradlew` script of this repository does not initialize `APP_HOME`: run gradle with
  `APP_HOME` set explicitly.

```bash
cd android
set APP_HOME=%CD%
set JAVA_HOME=C:\dev\java\jdk17
gradlew.bat assembleDebug
# APK : app\build\outputs\apk\debug\app-debug.apk
```

## Beta release procedure

1. **Version**: in `android/app/build.gradle.kts`, increment `versionCode`
   (mandatory for each beta, otherwise Android refuses the update) and set
   `versionName` to `0.1.0-betaN`.
2. **Build**: `assembleDebug` → copy the APK into `android/.apkbuild/` (gitignored):
   `hopmap-0.1.0-betaN.apk`.
3. **Commit**: `git add -A && git commit -m "..."`.
4. **Tag**: `git tag -a v0.1.0-betaN -m "Beta 0.1.0-betaN"`.
5. **Push**: `git push origin main && git push origin v0.1.0-betaN`.
6. **Create the GitHub pre-release**: github.com/vipemee/hopmap → Releases →
   "Draft a new release" → choose the tag → check **"Set as a pre-release"** →
   attach the APK as an asset → publish.
   (Obtainium only sees releases with an APK asset; a bare tag is not enough.)

## Installation on the tester side (Android)

See the step-by-step guide in [README.md](../README.md) ("Beta version").

## ⚠️ Points of attention

- **Signature**: all beta APKs must be signed with the same key (here the debug key
  `~/.android/debug.keystore`). A sideloaded beta and a future app installed from the
  Play Store will have different signatures: they cannot coexist on the same phone
  (uninstall one before the other).
- **Increasing versionCode** mandatory for each beta.
- A beta is **not** published on the Play Store: the production channel stays empty until
  the version is stable. For the Play Store (later): `targetSdk` ≥ 36,
  release signingConfig (keystore upload, never committed), privacy policy,
  Data Safety form (shared location, E2E encrypted), justification for background
  location.
- **F-Droid** (stable version only): AGPLv3 license OK, no Google dependency;
  submission via MR on `gitlab.com/fdroid/fdroiddata` (metadata
  `metadata/io.github.vipemee.hopmap.yml`).
