# For developers

Kotlin and Compose. JDK 17+ (CI uses 21) and the Android SDK, platform 35.

```bash
./gradlew :composeApp:assembleDebug          # composeApp/build/outputs/apk/debug/
```

## Test

```bash
python3 tools/camera-sim/fake_cameras.py &   # simulated cameras of every kind on localhost
CAMERA_SIM_LIVE=1 ./gradlew :core:testDebugUnitTest :composeApp:testDebugUnitTest
./gradlew :composeApp:connectedDebugAndroidTest   # uses the app on a running emulator, with the same simulator
```

Every push runs all of this and keeps the APK (Actions tab, Build, Artifacts).
AI testers on emulated phones: [mobile-agent-testers.md](mobile-agent-testers.md).

## Release

The app looks at the newest release of this repository, so a version reaches phones only once it is released.

1. Raise the version in `composeApp/build.gradle.kts` and add a section for it to `whats-new.md`. The app shows that text.
2. Push to `main`. Once Build is green, the **Release** workflow publishes it. A version that is released already is left alone.

By hand: Actions tab, **Release**, **Run workflow**.

It needs the secret `CAMHUB_KEYSTORE`: the signing key as base64 text. Android refuses an update signed with another key,
so keep a copy of it somewhere safe. The workflow stops when the key is not the one of the earlier versions.

## Layout

- `core/`: camera protocols, discovery, media files, updates, `CameraHub` (which cameras exist, saved settings)
- `composeApp/`: the UI and the Android app
- [cameras.md](cameras.md): every kind of camera, what works and what was tried
- `protocols/`: notes on the V720 and PV protocols

The app began as the camera part of [HomeCore](https://github.com/MAMF-96/HomeCore).

## Credits

Fonts under SIL OFL and Lucide icons under ISC: licence texts in
`composeApp/src/commonMain/composeResources/files/licenses/`. The V720 protocol work builds on
[intx82/a9-v720](https://github.com/intx82/a9-v720). The other protocols: [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).
