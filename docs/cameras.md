# Cameras

New cameras on the Wi-Fi are added by themselves (Settings switches that off). **Add camera** searches at once: first the network the phone is on, then camera hotspots nearby, which it joins. For the names of hotspots Android wants the location permission; the app asks only when it gets that far and never reads a position. It asks for a password only when the camera or its hotspot has one the app does not know. One address is one camera: of several ways to reach it the best one is taken. A camera you removed stays away until **Add camera** is tapped again.

With **Settings, Add by hand** you enter kind, address and port yourself. Camera kinds:

| Kind | For | Default port |
|---|---|---|
| IP camera or other recorder (`CAMERA`) | ONVIF, RTSP, MJPEG and snapshot (JPEG) cameras; recorders of any brand with ONVIF or RTSP, see below | 80 |
| V720 camera (AP) (`V720`) | Naxclow V720 and A9 mini cameras in hotspot mode, experimental | 6123 (host 192.168.169.1) |
| PV camera (LawMate) (`PV_NOVATEK`) | LawMate PV-series cameras (PV-CC10W coffee cup) | 80 (host 192.168.1.254) |
| Z-IoT camera (AP) (`ZIOT`) | Z-IOT CAM mini cameras (X5…) in hotspot mode, experimental | 7070 (host 192.168.1.1) |
| PPPP mini camera (`PPPP`) | Hotspot or home Wi-Fi mini cameras of LookCam, YsxLite, FtyCamPro and similar apps | 32108 (UDP) |
| Jieli camera (`JIELI`) | Toy drones, scopes and mini cameras with a Jieli chip, hotspot mode | 3333 (host 192.168.80.1) |
| XMEye camera (`DVRIP`) | Xiongmai cameras and recorders (XMEye, iCSee) | 34567 |
| GoPro (`GOPRO`) | HERO5, HERO7, HERO9 and others on their own Wi-Fi | 80 (host 10.5.5.9) |
| HTC RE (`HTC_RE`) | The first HTC RE (2014), over Bluetooth and Wi-Fi Direct, see below | 9000 (host `bluetooth`) |
| Reolink (`REOLINK`) | Reolink recorders and mains-powered cameras | 9000 |
| Ear scope / borescope (`SCOPE`) | Wi-Fi ear scopes, borescopes and microscopes on their own hotspot; the port tells the type, see below | 8032 |
| Action camera (`AMBARELLA`) | SJCAM SJ8 Pro, Xiaomi Yi and others with an Ambarella chip, on their own Wi-Fi | 7878 (host 192.168.42.1) |
| Sony camera (`SONY`) | Alpha, RX, HX, QX, Action Cam with the Camera Remote API (Smart Remote), on their own Wi-Fi | 8080, Action Cam 10000 (host 192.168.122.1) |
| EseeCloud camera (`ESEE`) | Cameras and recorders of the EseeCloud and IP Pro apps (dvr163) | 80 |
| DoorBird (`DOORBIRD`) | DoorBird door stations | 80 |
| Ring (`RING`) | Ring doorbells and cameras, over Ring's servers and your Ring account | - |
| Hikvision recorder (`HIKVISION`) | Hikvision DVRs and NVRs over ISAPI, see below | 80 |
| Dahua recorder (`DAHUA`) | Dahua recorders, also sold as Amcrest and Lorex, over their HTTP API, see below | 80 |
| go2rtc server (`GO2RTC`) | Every stream of a [go2rtc](https://github.com/AlexxIT/go2rtc) or Frigate server: RTSP live view on 8554, JPEG stills | 1984 |

## Recorders (DVR, NVR, XVR)

One entry gives one camera per channel. On a real Hikvision DVR the live picture, the motion settings, the disk and the list of recordings were seen working. Everything else was only tried against the simulators in `tools/camera-sim`.

| Kind | How the cameras are found | Live view | Stills | Turning |
|---|---|---|---|---|
| Hikvision | ISAPI: wired inputs and IP channels, with names; those without a picture are left out | RTSP, HD or SD | yes | yes, where the recorder says it can (untested) |
| Dahua | `ChannelTitle`; those with video loss are left out | RTSP on 554, HD or SD | yes | no |
| ONVIF (kind "IP camera or other recorder") | one per video source | RTSP | when offered | yes |
| RTSP only (same kind) | the first known address pattern that answers, cameras 1 to 64 | RTSP on 554 or 8554 | no | no |
| XMEye, Reolink | number of channels from the login; those without a camera stay black | own protocol, HD or SD | from the video | yes |
| EseeCloud | number of channels, "bubble" type only | own protocol, HD or SD | from the video | no |

- Known RTSP patterns: Hikvision, Dahua, Uniview, TVT, Reolink, Raysharp / older Swann, Xiongmai / Longse, Hanwha, Axis, GeoVision. They come from community lists.
- Another pattern: protocol RTSP and a stream path with `{n}` for the number of the camera, for example `/live/ch{n}/main`. With a port of its own: `rtsp://192.168.1.60:8554/ch{n}`.
- HTTP and RTSP have to be on in the recorder.
- Recordings (Hikvision `ContentMgmt/search` and `Streaming/tracks`, Dahua `mediaFileFind` and `cam/playback`) play over RTSP in the recorder's own time, H.264 and H.265 with G.711 sound, about 12 pictures a second. The app reads them itself (`RtspRecording.kt`): ExoPlayer wants `sprop-parameter-sets`, which Hikvision leaves out here. No download: recorders hand out files that phones cannot play.
- Settings: motion detection (Hikvision also sensitivity), restart, disk state. Hidden from users without the right to them.
- Alarms by the device itself: Hikvision `alertStream` (and `callStatus` of door stations), Dahua `eventManager`, ONVIF PullPoint (single cameras only), Reolink, XMEye, DoorBird `monitor.cgi`.
- Away address: tried when the home address does not answer. A login without Digest is refused there.
- VPN: on another Wi-Fi the app only uses a VPN that names a home network in its routes (`192.168.1.0/24`), not one with a default route alone.
- Wrong passwords: at most a few are sent, then the same one not again for 10 minutes.

## IP, ONVIF and MJPEG

Enter the camera's host and the stream or snapshot URL. For ONVIF cameras use the camera's address and the ONVIF user. If no picture appears, try the manufacturer's MJPEG or snapshot URL first; it is the most compatible.

Two IP cameras get their own controls under the picture:

| Camera | Add as | Controls |
|---|---|---|
| ESP32-CAM (Espressif `CameraWebServer`) | IP camera, port 80; the stream on the next port (81) is found by itself | LED light, resolution, JPEG quality, brightness, mirror, upside down |
| "IP Webcam" Android app | IP camera, port 8080 | Torch, front camera, night vision, focus |

ONVIF cameras that can move get pan / tilt / zoom keys and saved positions (protocol Auto or ONVIF).

**Hikvision** and others with ISAPI: with user name and password set, and a loudspeaker with G.711 in the camera, the page gets a talk button.

**Tapo**: first make a "Camera Account" in the Tapo app (camera settings, Advanced). Use it as user name and password.

## The camera page

The live picture stays on top, the camera's battery in the corner above it when the camera tells it. Right below: last photo, listen, shutter, talk and video button. Everything else this camera can do is stacked under that and scrolls: switches and actions as tiles, values one per line, and larger groups (move, SD card, automatic recording, settings) as single lines that fold out with a tap. The button on the picture makes it fill the screen. Sideways the options stand beside the picture. For cameras seen only over RTSP or HLS (recorders, go2rtc) photos and videos are taken out of the phone's player: videos up to 1280 pixels wide, about 12 pictures a second, without sound. On PV cameras shutter and video button work the camera itself, onto its card.

## PPPP, Jieli, XMEye, Reolink, GoPro

None of these was ever tried on a real camera, only against `tools/camera-sim/raw_cameras.py`.

| | Works in the simulator | Not included |
|---|---|---|
| PPPP | Video, battery, light, night IR, turning, restart | Sound; models on port 20190 |
| Jieli | JPEG video | Models that send H.264; controls |
| XMEye | H.264 video (H.265 built in, untried), G.711 sound, turning, HD/SD, several cameras of a recorder | Recordings |
| Reolink | H.264 video (H.265 built in, untried), turning, HD/SD | Sound; battery models (they use another way in) |
| GoPro | Preview, battery, record, photo, mode, files on the card | Sound; switching it on over Bluetooth: turn on its wireless by hand. HERO7 White and Silver may have no preview. A HERO5 may ask to be paired once in GoPro's app |

XMEye and Reolink lock the account after several wrong passwords, so after a refusal the app tries again only every 10 minutes, or at once with a new password.

## HTC RE

Switch the camera on, keep it close, tap **Add camera** and then **HTC RE camera**. The app asks for the permission for nearby devices (up to Android 12: location), wakes the camera over Bluetooth, opens a 2.4 GHz Wi-Fi Direct group on the phone and has the camera join it. If that fails, the camera opens a Wi-Fi of its own and the phone joins it (Android 10+, "compatibility mode" in HTC's app): allow it when the phone asks. What worked is remembered. This takes up to two minutes the first time. Close HTC's app first.

- Password: the one chosen in HTC's app. The app first tries the factory's (`00000000`) and asks if the camera wants another. For a new or reset camera, a password of 8 to 15 characters entered under Settings becomes the camera's own. Forgotten: [reset the camera](https://www.htc.com/us/support/re/howto/579198.html) with a paperclip.
- Works in the simulator (`tools/camera-sim/more_cameras.py`, base port 9100): live picture, battery, free space, photo, recording, time-lapse, video and photo size, wide angle, upside down, camera sounds, files with preview, download and delete.
- Bluetooth and Wi-Fi Direct cannot be simulated. On a real camera Bluetooth, the password and joining the phone's group were seen working, then the camera could not be reached there; over its own Wi-Fi the picture came, slowly, and a setting changed meanwhile hung it. Since then the picture comes over UDP and pauses while settings are changed or files are read. A screen recording then showed our own limit of 15 pictures a second and gaps of 120–250 ms: now up to 30 a second, shown a little late and evenly, and smaller pictures when packets get lost. Starting a time-lapse with the picture on hung it: they never run together now, as in the maker's app (untried on the real one).
- Not included: sound with the live picture, slow motion, firmware updates, the second-generation RE.
- While the RE is connected the app's connections are not tied to Wi-Fi: cameras on a Wi-Fi without internet may drop out meanwhile. On the camera's own Wi-Fi the phone may lose its home Wi-Fi. Joining another camera's hotspot ends the talk with the RE.

## Scopes, action cameras, Sony, EseeCloud, DoorBird

None of these was ever tried on a real camera, only against `tools/camera-sim/more_cameras.py`.

| | Works in the simulator | Not included |
|---|---|---|
| Ear scopes, borescopes | Picture; battery of Soulear and EarVision types | Light brightness, buttons on the handle. EarVision types with a hidden hotspot, which their app opens over Bluetooth |
| Action camera | Battery, photo, record. The picture is RTSP and was not simulated | Files on the card, settings |
| Sony | Picture, battery, photo, record | Zoom, settings, files on the card |
| EseeCloud | H.264 video (H.265 built in, untried), G.711 sound, HD/SD, several cameras of a "bubble" recorder | Several cameras of a "livestream" recorder: the first only |
| Ring | Live picture and sound (WebRTC), stills at most every 10 s, battery, ring and motion alerts (its event list, read every 8 s while an alert is on). Protocol from [ring-client-api](https://github.com/dgreif/ring) | Talking, light, siren, saved videos |
| DoorBird | Picture, sound, talking, light | Opening the door, left out on purpose: the app has no lock of its own |

Types of scopes, by port:

| Port | Address | Apps |
|---|---|---|
| 8032 | 192.168.0.10 | Wifiview |
| 8031 | 192.168.10.123 | iTiMO |
| 10005 | 192.168.1.1 | Soulear, inskam |
| 8800 | 192.168.169.1 | HNDEC NE3 |
| 44506 | 192.168.1.1 | HNDEC NE7 |
| 61501 | 192.168.1.1 | EarVision |
| 20000 | 192.168.29.1 | Maxsee, MAX-VIEW |
| 1000 | 192.168.2.103 | WIFI TOOL (H.264) |
| 8030 | 192.168.10.123 | Depstech |
| 7060 | 192.168.10.123 | Older borescopes (TCP) |

## Automatic recording

| | |
|---|---|
| Cameras | Every camera with a picture stream or snapshots. Not RTSP-only cameras (PV) |
| Background | Goes on with the screen off and after a restart of the phone, with a notification. Uses battery: keep the phone on its charger, on the camera's Wi-Fi |
| Files | AVI, up to 5 pictures a second, with sound from V720, Z-IoT, XMEye, EseeCloud and DoorBird cameras (Settings, Recordings turns it off); time-lapses have none. The oldest motion clips and timed recordings go when they pass 5 GB (Settings, Recordings). Your own photos and recordings and time-lapses stay |

Night boost changes only what is shown, not what is saved.

## Turning the picture, turning a camera off

**Rotate** and **Mirror** on the camera page are kept per camera and also apply to photos, recordings, alerts and time-lapses made afterwards. The app does the turning; files the camera writes to its own SD card stay as they are. Turning the picture while automatic recording runs starts a new video.

**Turn off** offers "Stop in app" (no picture, recording or alerts on this phone; the switch on the Cameras page brings the camera back) and, for V720 only, "Power off" (experimental command 224; the camera has to be switched on by hand). No other supported camera has a known command that switches it off.

## V720 (AP mode)

The V720 integration talks to the camera's own Wi-Fi hotspot, raw TCP on `192.168.169.1:6123`.

1. Join the phone to the camera's Wi-Fi network.
2. Add a V720 camera; keep the default host.
3. Open the live view. Controls (labelled Experimental in the app): pan and tilt (hold to move), lens selection on dual-lens models, quality, motion sensitivity, SD card, record mode, format SD, connect the camera to your home Wi-Fi, hotspot password, AP mode, battery refresh, reboot, power off.

| Feature | Status |
|---|---|
| Live view and audio from the camera | Verified on one real V720 |
| Photo and video capture to the device | Saves the current frame as a photo; recordings in progress are finished and saved when the panel closes |
| SD card browse, download | Implemented |
| Talk-back (phone microphone to camera speaker) | Press and hold the mic for 200 ms. Half-duplex: the camera's audio is muted while you talk. Best effort, see below |
| Wi-Fi setup | SSID 1 to 32 bytes; password empty (open) or 8 to 36 characters |

Talk-back caveat: the official app picks a capability profile from the first two characters of the camera ID. IDs starting with **22** are marked as having no phone-to-camera audio, and the stock app would not try. The camera may still accept the audio, but if you hear nothing, the unit probably has no speaker. Cam Hub shows a hint for such IDs. Details: `protocols/v720-talkback.md`. Other commands: `protocols/v720-features.md`.

## Z-IoT (AP mode)

Join the camera's hotspot (`ZIOTA_…`), then add a Z-IoT camera and keep the default address. The app reads RTSP motion-JPEG from `rtsp://192.168.1.1:7070/webcam`: live view, photos, recording, motion and time-lapse. Sound (G.711, 8 kHz) comes over the same connection; if a camera gives no picture once sound is asked for, the app goes on without sound.

- Never tried on a real camera. The address comes from [one user's report](https://github.com/DavidVentura/cam-reverse/issues/66); [another project](https://github.com/mauriciobc/ziot-rtp-bridge) found port 7070 open but silent on its units, so some models may not work.
- On home Wi-Fi these cameras close the port and only talk to the maker's cloud. Not supported.

## PV Cam Viewer cameras (Novatek and HiSilicon)

LawMate PV cameras use their own Wi-Fi. Join it (default Wi-Fi password in the vendor sheet is `88888888`; change it) and add a PV camera.

| Family | Address | Control | Live view |
|---|---|---|---|
| Novatek (NVT), for example PV-CC10W | 192.168.1.254 | HTTP and XML, no authentication | RTSP `rtsp://192.168.1.254/xxxx.mov` |
| HiSilicon | gateway `.1`, default 192.168.0.1 | HTTP CGI | RTSP on port 554 |

The Novatek protocol (record start and stop, resolution, loop recording, SD file list, format) is documented in `protocols/pv-cam-novatek.md`. The app's PV panel lists and downloads files from the camera's SD card and can delete them after confirmation. Other families in the vendor app (iCatch) are not supported.

## SD card tips

Format the card from the camera panel (Format SD on V720) when you can. Novatek cameras report "SD full".

## Not hardware-verified

Only V720 live view was verified on a real device. Everything else, all cameras added in 1.4.0 and 1.5.0 included, was tested against simulators and recorded fixtures.
