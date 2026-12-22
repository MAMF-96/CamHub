# Cam Hub

One app for your Wi-Fi cameras. No account, no cloud, no server: the app talks to the camera directly on your network.
Android, iOS, Windows, macOS, Linux; English and Arabic (right to left). The camera part of
[HomeCore](https://github.com/MAMF-96/HomeCore), as its own app.

| Camera | How |
|---|---|
| IP cameras | ONVIF, RTSP, MJPEG, JPEG snapshots |
| V720 / A9 mini cameras (Naxclow) | join the camera's own `Nax_…` hotspot |
| LawMate PV cameras (PV Cam Viewer) | join the camera's hotspot; Novatek and HiSilicon models |

- Live grid, full camera page with zoom, photos, video recording, media library
- V720: IR light, flip, SD card browse/download, listen, talk-back. PV: record, photos, files, settings, events
- Finds new cameras on the network and can notify you, while the app is open

What works on which platform, and known limits: [docs/cameras.md](docs/cameras.md).
The web build runs, but browsers cannot open raw sockets, so V720 and discovery do not work there.

## Build

JDK 17+ (CI uses 21) and, for Android, the Android SDK (platform 35).

```bash
./gradlew :composeApp:assembleDebug          # composeApp/build/outputs/apk/debug/
./gradlew :composeApp:run                    # desktop
./gradlew :composeApp:packageDistributionForCurrentOS
./gradlew :composeApp:wasmJsBrowserDevelopmentRun
```

iOS: see [packaging/ios/README.md](packaging/ios/README.md).

## Test

```bash
./gradlew :core:desktopTest :composeApp:desktopTest

python3 tools/camera-sim/fake_cameras.py &   # simulated IP, V720 and PV cameras on localhost
CAMERA_SIM_LIVE=1 ./gradlew :composeApp:desktopTest --rerun --tests '*CameraSimLiveTest*'
```

AI testers on emulated phones: [docs/mobile-agent-testers.md](docs/mobile-agent-testers.md).

## Layout

- `core/`: camera protocols, discovery, media files, `CameraHub` (which cameras exist, saved settings)
- `composeApp/`: the UI and the platform apps; `iosApp/`: the Xcode shell
- `docs/protocols/`: notes on the V720 and PV protocols

Camera passwords are stored unencrypted in the app's private settings.

## Credits

Fonts under SIL OFL and Lucide icons under ISC: licence texts in
`composeApp/src/commonMain/composeResources/files/licenses/`. The V720 protocol work builds on
[intx82/a9-v720](https://github.com/intx82/a9-v720).
