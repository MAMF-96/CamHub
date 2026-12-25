# Cam Hub

One app for your Wi-Fi cameras. No account, no cloud, no server: the app talks to the camera directly on your network.
Android and iOS, phones and tablets; English and Arabic (right to left). The camera part of
[HomeCore](https://github.com/MAMF-96/HomeCore), as its own app.

| Camera | How |
|---|---|
| IP cameras | ONVIF, RTSP, MJPEG, JPEG snapshots |
| ESP32-CAM, "IP Webcam" Android app | as IP cameras, plus light, picture and lens controls |
| go2rtc / Frigate server | all its cameras at once |
| V720 / A9 mini cameras (Naxclow) | join the camera's own `Nax_…` hotspot |
| Z-IoT mini cameras (Z-IOT CAM app, X5…) | join the camera's own `ZIOT…` hotspot |
| PPPP mini cameras (X5, A9 of LookCam, YsxLite, FtyCamPro…) | the camera's hotspot or home Wi-Fi |
| Jieli-chip toys (drones, ear scopes) | the camera's own hotspot |
| XMEye / iCSee (Xiongmai) cameras | home Wi-Fi, port 34567 |
| Reolink, mains powered | home Wi-Fi, port 9000 |
| GoPro HERO5, HERO7, HERO9 and others | the GoPro's own Wi-Fi |
| HTC RE (first generation) | Bluetooth, then a Wi-Fi the phone opens for it |
| Wi-Fi ear scopes, borescopes, microscopes | the scope's own hotspot |
| SJCAM SJ8 Pro, Xiaomi Yi action cameras | the camera's own Wi-Fi |
| Sony Alpha, RX, HX, QX, Action Cam | the camera's own Wi-Fi (Smart Remote) |
| EseeCloud / IP Pro cameras and recorders | home Wi-Fi, port 80 |
| DoorBird door stations | home Wi-Fi: picture, sound, talking |
| Hikvision | as IP camera (ONVIF), plus talking |
| LawMate PV cameras (PV Cam Viewer) | join the camera's hotspot; Novatek and HiSilicon models |

- Connects by itself: new cameras on the Wi-Fi are added without a form, "Add camera" also joins a camera's hotspot (Android 10+). It asks only for a password, if the camera has one. Adding by hand is in Settings
- Live grid, media library, and a camera page with the live picture on top (or filling the screen), shutter, video button, last photo and camera battery, and below it everything this camera can do
- Automatic, per camera: motion alert with a clip (from 3 s before), timed recording in 10-minute parts, time-lapse. On Android with the screen off too
- Date and time stamp on photos and videos, old automatic recordings deleted by age or space, night boost for dark pictures
- ONVIF: pan, tilt, zoom and saved positions. V720: join its hotspot from the app (Android 10+)
- V720: IR light, flip, SD card browse/download, listen, talk-back. PV: record, photos, files, settings, events
- Can notify you about new cameras, while the app is open

What works on which platform, and known limits: [docs/cameras.md](docs/cameras.md).

## Build

JDK 17+ (CI uses 21) and the Android SDK (platform 35).

```bash
./gradlew :composeApp:assembleDebug          # composeApp/build/outputs/apk/debug/
```

iOS needs a Mac with Xcode: see [packaging/ios/README.md](packaging/ios/README.md).
Every push also builds the APK (Actions tab, Artifacts). The iOS build is on hold since 1.2.0 and only runs when started by hand;
what came after 1.2.0 is made and tested for Android only.

## Test

```bash
python3 tools/camera-sim/fake_cameras.py &   # simulated cameras of every kind on localhost
CAMERA_SIM_LIVE=1 ./gradlew :core:testDebugUnitTest :composeApp:testDebugUnitTest
./gradlew :composeApp:connectedDebugAndroidTest   # uses the app on a running emulator, with the same simulator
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
[intx82/a9-v720](https://github.com/intx82/a9-v720). The other protocols: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
