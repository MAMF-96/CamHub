![Cam Hub: one app for all your Wi-Fi cameras](docs/images/banner.jpg)

# Cam Hub

**See all your cameras in one Android app.** Home cameras, recorders (DVR and NVR) with everything connected to them, tiny battery cameras, action cameras, even ear scopes.
No account. No cloud. No subscription. The app talks straight to your camera. (Only Ring cameras need their Ring account.)

### [⬇️ Download the newest version](https://github.com/MAMF-96/CamHub/releases/latest) &nbsp;·&nbsp; [📖 How to use it](docs/guide.md) &nbsp;·&nbsp; [🆕 What's new](docs/whats-new.md)

For phones and tablets with Android 8 or newer · English and Arabic · free

## Have a look

| | | |
|:---:|:---:|:---:|
| <img src="docs/images/cameras.jpg" width="250" alt="Five cameras on one screen, all live"> | <img src="docs/images/action.jpg" width="250" alt="One camera: live picture on top, buttons and options below"> | <img src="docs/images/baby.jpg" width="250" alt="Arrow keys that turn the camera, and a day and night switch"> |
| <img src="docs/images/automatic.jpg" width="250" alt="Motion alerts, timed recording and time-lapse switched on"> | <img src="docs/images/update.jpg" width="250" alt="A card offers a new version of the app"> | <img src="docs/images/arabic.jpg" width="250" alt="The app in Arabic, from right to left"> |
| <img src="docs/images/recorder.jpg" width="250" alt="Seven cameras of one recorder on one screen"> | <img src="docs/images/recordings.jpg" width="250" alt="A day of recordings as a line"> | <img src="docs/images/doorbell.jpg" width="250" alt="Doorbell alerts switched on"> |

<sub>Real screens of the app. The camera pictures in them are drawings.</sub>

## What you can do

- 👀 **Watch live.** All cameras on one screen, or one camera filling the whole phone.
- 📸 **Take photos and videos.** They are saved on your phone.
- 🔔 **Get a motion alert.** Something moves: you get a notification and a short video of it.
- ⏰ **Record at set times**, every day, even with the screen off.
- 🎞️ **Make a time-lapse.** A whole day becomes one short video.
- 🔊 **Listen and talk**, with cameras that have a microphone and a loudspeaker.
- 🕹️ **Turn the camera** left, right, up and down, if it has a motor.
- 🌙 **See in the dark** with the camera's night light, or brighten a dark picture.
- 🔄 **Fix an upside-down picture** with one tap.
- 💾 **Open the camera's memory card** and copy its photos and videos to your phone.
- 🔋 **See the camera's battery**, when the camera tells it.
- ✨ **Stay up to date.** The app finds new versions by itself and installs them when you say yes.

What you get depends on your camera: the app shows only the buttons your camera has.

## Start in 3 steps

1. **[Download](https://github.com/MAMF-96/CamHub/releases/latest)** the file that ends in `.apk` on your phone and open it. Android asks if your browser may install apps: allow it.
2. **Switch your camera on** and keep it close to the phone.
3. Open Cam Hub and tap **Add camera**. The app looks for the camera and connects. It asks for a password only if the camera has one.

Stuck? The [guide](docs/guide.md#when-something-does-not-work) has short answers.

## Will my camera work?

| Your camera | Examples |
|---|---|
| 🏠 Home cameras | Tapo, Hikvision, Dahua, Reolink (plugged in), and most cameras with "ONVIF" on the box. Some only show the live picture |
| 🏠 Cameras used with these apps | XMEye, iCSee, EseeCloud, IP Pro |
| 📼 Recorders (DVR, NVR, XVR) | Hikvision (the app Hik-Connect), Dahua, Amcrest, Lorex, Uniview, Reolink, XMEye, EseeCloud, and most others with "ONVIF" or "RTSP". All connected cameras appear at once. Hikvision and Dahua also show their recordings and work away from home. [How to](docs/guide.md#connect-a-recorder-dvr-or-nvr) |
| 🔔 Door cameras | DoorBird, Reolink, Hikvision, Dahua, Amcrest, and others with "ONVIF". Your phone tells you when somebody rings. **Ring** works too, with your Ring account (experimental). Nest and Blink do not work yet. [How to](docs/guide.md#door-cameras) |
| 🔎 Tiny battery cameras | V720, A9, X5, Z-IOT CAM, LookCam, YsxLite, FtyCamPro |
| 🏔️ Action cameras | GoPro HERO5, HERO7, HERO9, SJCAM SJ8 Pro, Xiaomi Yi, HTC RE |
| 📷 Photo cameras | Sony Alpha, RX, HX, QX with Smart Remote |
| 👂 Ear scopes and inspection cameras | Many with their own Wi-Fi |
| 🚪 Door stations | DoorBird |
| ☕ LawMate cameras | The ones for the app PV Cam Viewer |
| 📱 An old phone | With the Android app "IP Webcam" |
| 🛠️ Home-made | ESP32-CAM, go2rtc, Frigate |

**Please know:** so far only three have been tried for real: a V720 (live picture and sound), a Hikvision recorder (live picture, motion settings) and an HTC RE, which is still being improved. All other kinds were
tested with simulated cameras, Ring included. Yours should work, but it may not. Cameras that only talk to their maker's own cloud,
like many Tuya and Smart Life ones, cannot work. The same goes for recorders that only talk to a cloud.

## Your pictures stay yours

- Pictures go from the camera to your phone, and nowhere else. The exception is Ring: those cameras send everything over Ring's servers, whatever app you use.
- No account, no advertising, nobody counts what you do.
- Over the internet the app asks one thing only: GitHub, whether there is a new version. You can switch that off. With a Ring camera it also talks to Ring.
- Camera passwords stay on your phone. They are not encrypted there, so do not use one that you also use elsewhere.

Please film only where you are allowed to, and tell the people who are in the picture.

## More to read

- [📖 Guide](docs/guide.md): every button explained, with pictures
- [🆕 What's new](docs/whats-new.md)
- [🔧 Details for every kind of camera](docs/cameras.md), more technical
- [👩‍💻 For developers](docs/developers.md)

Something does not work? [Tell us here](https://github.com/MAMF-96/CamHub/issues). Leave out passwords and camera numbers: everybody can read it.
