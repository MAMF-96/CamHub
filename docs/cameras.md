# Cameras

Add cameras with **Add camera** (or accept a discovered one on the Cameras tab). Camera kinds:

| Kind | For | Default port |
|---|---|---|
| IP camera (`CAMERA`) | ONVIF, RTSP, MJPEG and snapshot (JPEG) Wi-Fi cameras | 80 |
| V720 camera (AP) (`V720`) | Naxclow V720 and A9 mini cameras in hotspot mode, experimental | 6123 (host 192.168.169.1) |
| PV camera (LawMate) (`PV_NOVATEK`) | LawMate PV-series cameras (PV-CC10W coffee cup) | 80 (host 192.168.1.254) |
| Z-IoT camera (AP) (`ZIOT`) | Z-IOT CAM mini cameras (X5…) in hotspot mode, experimental | 7070 (host 192.168.1.1) |
| go2rtc server (`GO2RTC`) | Every stream of a [go2rtc](https://github.com/AlexxIT/go2rtc) or Frigate server: RTSP live view on 8554 (Android), JPEG stills | 1984 |

## IP, ONVIF and MJPEG

Enter the camera's host and the stream or snapshot URL. For ONVIF cameras use the camera's address and the ONVIF user. If no picture appears, try the manufacturer's MJPEG or snapshot URL first; it is the most compatible.

Two IP cameras get their own controls under the picture:

| Camera | Add as | Controls |
|---|---|---|
| ESP32-CAM (Espressif `CameraWebServer`) | IP camera, port 80; the stream on the next port (81) is found by itself | LED light, resolution, JPEG quality, brightness, mirror, upside down |
| "IP Webcam" Android app | IP camera, port 8080 | Torch, front camera, night vision, focus |

ONVIF cameras that can move get pan / tilt / zoom keys and saved positions (protocol Auto or ONVIF).

## Automatic recording

| | |
|---|---|
| Cameras | Every camera with a picture stream or snapshots. Not RTSP-only cameras (PV) |
| Android | Goes on with the screen off and after a restart of the phone, with a notification. Uses battery: keep the phone on its charger, on the camera's Wi-Fi |
| iOS | Only while the app is open: iOS gives apps no lasting background time |
| Files | AVI, up to 5 pictures a second, with sound from V720 and Z-IoT cameras (Settings, Recordings turns it off); time-lapses have none. The oldest motion clips and timed recordings go when they pass 5 GB (Settings, Recordings). Your own photos and recordings and time-lapses stay |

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
| SD card browse, download, delete | Implemented; deleting asks for confirmation |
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

Only V720 live view was verified on a real device. Everything else about cameras was tested against simulators and recorded fixtures.
