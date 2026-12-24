# Signing a release build

Debug builds are signed by Android Studio's own debug key. A release build is signed with a key **you** create and keep. Without
one, `./gradlew assembleRelease` produces only `app-release-unsigned.apk`, which Android refuses to install, and
`scripts/bump-and-publish.sh` publishes the debug build only (it says so).

Debug and release are two separate apps on a phone (`mobile.racemaster.debug` with an orange icon, and `mobile.racemaster`), because a
debug-signed APK can never update a release-signed one. Each updates itself only to its own kind
(Options > Software update; server side in the racemaster repo, `server/routes/app-updates.js`).

## One-off setup for sideloaded release builds

1. Create a keystore **outside the repo** and back it up somewhere safe. Losing it means no phone can ever update to a build signed
   with a new one without being uninstalled first:

   ```
   keytool -genkeypair -keystore ~/keys/racemaster-release.jks -alias racemaster \
           -keyalg RSA -keysize 2048 -validity 10000
   ```

2. Create `keystore.properties` at the repo root (git-ignored, with `*.jks`):

   ```
   storeFile=/home/you/keys/racemaster-release.jks
   storePassword=...
   keyAlias=racemaster
   keyPassword=...
   ```

3. `./gradlew assembleRelease` now writes a signed `app/build/outputs/apk/release/app-release.apk`. Check it with
   `~/Android/Sdk/build-tools/<version>/apksigner verify --print-certs app-release.apk`.

`app/build.gradle.kts` reads that file; when it is absent the release build is simply unsigned. Nothing signs a release build with the
debug key. `scripts/bump-and-publish.sh` builds and publishes the release APK only when `keystore.properties` exists, and
`scripts/lockdown-xcover4.sh` installs it when it finds a signed one.

## What the Play Store needs (not done here)

Nothing in the repo targets Play yet. For the record, what it takes:

1. A Google Play Console developer account (one-off registration fee) and an app created with the id `mobile.racemaster`.
2. Upload an **Android App Bundle**, not an APK: `./gradlew bundleRelease`. `versionCode` must rise with every upload (the bump
   script already does that).
3. **Play App Signing** is mandatory for new apps. The keystore above becomes your *upload key*; Google holds the real app-signing key
   and re-signs what users receive. A reset of a lost upload key is possible, but only through Play support.
4. The listing and policy forms: a privacy policy URL; the Data safety form (location, Bluetooth, the server login and token); the
   foreground-service declarations (`connectedDevice`, `dataSync`); the justification for location and Bluetooth scanning; content
   rating; target API level (37 is current); store graphics. A new personal developer account must also run a closed test with a
   minimum number of testers for a minimum period before it may publish to production.
5. Two consequences for this repo:
   - A Play-installed app is signed with Google's key, so an APK signed with your upload key **cannot update it**, and the reverse.
     A phone is on Play or on the sideloaded builds, not both.
   - Play policy forbids an app distributed through Play from updating itself from anywhere else. A Play build must therefore ship
     without `REQUEST_INSTALL_PACKAGES` and without the Software update section (a build flag, off for Play), so the in-app updater is
     for the sideloaded race-phone fleet only.
