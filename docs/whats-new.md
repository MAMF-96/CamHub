# What's new

## 1.11.2

- Fixed: recordings of a Hikvision recorder were listed but did not play (“RTSP: io unspecified”). Cam Hub now plays recordings by itself, without the phone's own player, which does not understand these recorders.
- Leave the app and come back: the recording goes on where it was.
- Videos you save from a recording have sound when the recorder kept sound in the G.711 format.
- When a live picture does not come, the message says why.

## 1.11.1

- Fixed: the recordings of a Hikvision or Dahua recorder ended with an error (“?”) instead of a list.
- Photo and video buttons now work for cameras of a recorder and all others shown over RTSP, also while you watch a recording. So you can save a piece of a recording to the phone. These videos have no sound.
- Fixed a crash that could happen when you left a page while a camera was still answering.
- The app still finds new versions when GitHub is busy.
- When something goes wrong, the message says more than “?”.

## 1.11.0

- Ring doorbells and cameras (experimental): live picture with sound, battery level, and alerts for ringing and motion. You sign in on Ring's own page; Cam Hub never sees your password.
- Works with Ring at home and away. Not tried on a real Ring camera yet, so please [tell us](https://github.com/MAMF-96/CamHub/issues) how yours does.
- The check for new versions waits longer on slow internet.
- The download is bigger than before: Ring's live video needs an extra part.

## 1.10.0

- Recordings of the recorder: pick a day, tap a time on the line, and watch. For Hikvision and Dahua recorders.
- Motion alerts from the recorder or camera itself: easier on the phone's battery.
- Door cameras: a notification with a picture when somebody rings. DoorBird, Reolink, Hikvision, Dahua, Amcrest, and others with ONVIF.
- Recorder settings: motion detection on or off, sensitivity (Hikvision), restart, and how the disk is doing.
- Watch your recorder away from home, over a VPN or an internet address. See the guide.
- Not tried on real recorders or door cameras yet, only on simulated ones. Tell us how yours does.

## 1.9.0

- Recorders (DVR, NVR, XVR): all their cameras at once. Hikvision (the ones in the Hik-Connect app), Dahua, Amcrest, Lorex, Uniview, Reolink, XMEye, EseeCloud, and most others with ONVIF or RTSP.
- A wrong password no longer locks a recorder: the app stops trying after the first few.
- Not tried on a real recorder yet, only on simulated ones. [Tell us](https://github.com/MAMF-96/CamHub/issues) how yours does.

## 1.8.0

- The app looks for new versions by itself and installs them when you say yes.
- A guide with pictures, for everybody.

## 1.7.1

- Camera page tidied up: small tiles, one line per option, and rows that open with a tap.

## 1.7.0

- New camera page: the live picture stays on top, all options are below it.
- Every camera can fill the whole screen.

## 1.6.6

- HTC RE: a time-lapse no longer runs together with the live picture, which made the camera hang.
- HTC RE: shorter delay.

## Before that

- 1.6: HTC RE cameras
- 1.5: ear scopes, SJCAM, Xiaomi Yi, Sony, EseeCloud and DoorBird cameras
- 1.4: cameras connect by themselves; GoPro, Reolink, XMEye and more
- 1.3: sound in videos, rotate and mirror, turn off
- 1.2: Z-IOT CAM cameras
- 1.1: motion alerts, timed recording, time-lapse
