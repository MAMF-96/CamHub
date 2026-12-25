# How to use Cam Hub

[← Back to the start page](../README.md)

**On this page:**
[Install](#install-the-app) ·
[Add a camera](#add-a-camera) ·
[Connect a recorder](#connect-a-recorder-dvr-or-nvr) ·
[Recordings](#watch-the-recorders-recordings) ·
[Away from home](#watch-away-from-home) ·
[Door cameras](#door-cameras) ·
[Watch](#watch-your-cameras) ·
[The camera page](#the-camera-page) ·
[Photos and videos](#photos-and-videos) ·
[Alerts and automatic recording](#alerts-and-automatic-recording) ·
[Settings](#settings) ·
[Updates](#updates) ·
[Permissions](#why-android-asks-for-permissions) ·
[Problems](#when-something-does-not-work)

---

## Install the app

You need a phone or tablet with Android 8 or newer.

1. On the phone, open the [download page](https://github.com/MAMF-96/CamHub/releases/latest).
2. Under **Assets**, tap the file that ends in **.apk**.
3. Open the downloaded file. The first time, Android says that your browser may not install apps. Tap **Settings**, allow it, and go back.
4. Tap **Install**.

The app is not in the Play Store, so Android may warn you. That is normal for apps from outside the store.

---

## Add a camera

<img src="images/cameras.jpg" width="270" align="right" alt="The Cameras page with the Add camera button at the top">

**Switch the camera on, keep it close, and tap “Add camera”.** That is all, most of the time.

- **Cameras on your home Wi-Fi** are found by themselves, even without tapping.
- **Cameras with their own Wi-Fi** (tiny cameras, action cameras, ear scopes): the app finds that Wi-Fi and joins it. Android asks you to confirm. Wi-Fi and Location have to be switched on in the phone. Needs Android 10 or newer; on older phones join it yourself in the phone's Wi-Fi settings, then come back.
- **A password** is only asked for when the camera has one. It is the one from the camera's own app.

**Good to know**

- **Tapo:** first make a “Camera Account” in the Tapo app, under the camera's advanced settings. Use that name and password.
- **GoPro:** switch on wireless in the camera. The Wi-Fi name and password are on its screen.
- **Sony:** open “Smart Remote” (or “Ctrl w/ Smartphone”) on the camera first.
- **HTC RE:** tap **Add camera**. When nothing else is found, tap **HTC RE camera** below; or use **Settings → Add by hand**. The first time can take two minutes. Close HTC's own app before.
- Many cameras can only talk to one app at a time: close the maker's app.

<br clear="all">

### Add a camera by hand

<img src="images/kinds.jpg" width="230" align="right" alt="The list of camera kinds">

If the app does not find it: **Settings → Add by hand**. Choose your kind of camera and fill in its address.
Each kind has a short hint about what to enter.

You find the camera's address in its own app or in your router. It looks like `192.168.1.50`.

<br clear="all">

---

## Connect a recorder (DVR or NVR)

<img src="images/recorder.jpg" width="270" align="right" alt="All cameras of a recorder on the Cameras page">

A recorder is the box your wired cameras are plugged into. Add the box once, and **all its cameras appear at once**, each with its own name.

1. **Be at home**, with the phone on the same network as the recorder.
2. Tap **Add camera**. The app finds the recorder and shows “Wants a password”.
3. Tap **Enter password**. User name: usually `admin`. Password: the one that **unlocks the recorder on its own screen**.

<img src="images/login.jpg" width="300" alt="The app asks for the recorder's user name and password">

**It is not the password of an app account**, like Hik-Connect, DMSS or XMEye. Forgotten? Ask whoever installed the recorder.
Don't guess: after a few wrong ones the recorder locks itself for a while.

**Not found?** Look up the address on the recorder's own screen, in the menu under **Network**. Then **Settings → Add by hand**, and choose:

| Your recorder | Choose |
|---|---|
| Hikvision, HiLook, or you use the app Hik-Connect | Hikvision recorder |
| Dahua, Amcrest, many of Lorex, or you use the app DMSS | Dahua recorder |
| You use the app XMEye or iCSee | XMEye / iCSee camera or recorder |
| You use the app EseeCloud or IP Pro | EseeCloud camera or recorder |
| Reolink | Reolink camera or recorder |
| **Any other brand**: Uniview, TVT, Hanwha, Swann, Annke… | IP camera or other recorder |

For “any other brand” the app asks the recorder what it has, and tries the usual addresses of many makers. In the recorder's network menu, **ONVIF** or **RTSP** has to be switched on.

**What you can do with these cameras:** watch live, get motion alerts and time-lapse, choose HD or SD (Hikvision, Dahua, XMEye, EseeCloud, Reolink).
With **Hikvision and Dahua** also: watch the recordings, switch motion detection on or off, restart the recorder, and see how its disk is doing.
**What does not work yet:** recordings of other brands, and downloading a whole recording. To keep a piece of one, play it and tap the red dot.

<br clear="all">

### Watch the recorder's recordings

<img src="images/recordings.jpg" width="270" align="right" alt="The recordings of one day, as a line and as pieces">

For Hikvision and Dahua. Open a camera, then **Recordings**.

1. Choose the day with the arrows.
2. The line is the whole day, from midnight to midnight. Blue was recorded by the clock, **red because something moved**.
3. Tap the line at any time, or one of the pieces below it. The video plays at the top.
4. **−30 s** and **+30 s** jump. **Back to live** ends it.

The times are those of the recorder's own clock. Is a day empty? Then the recorder was not told to record: that is set on the recorder itself.

<br clear="all">

### Watch away from home

Cam Hub does not use the maker's cloud, such as Hik-Connect. It needs a way into your home. There are two:

**1. A VPN: safest, and the one we advise.** The phone is then as good as at home, wherever it is, and nothing changes in Cam Hub. It works for all home cameras, not only for recorders.

- *Your router can do “WireGuard” or “VPN server”* (many can): switch it on there, and scan its code with the WireGuard app on the phone. Under “Allowed IPs”, enter only your home network, like `192.168.1.0/24`.
- *It can't?* Use Tailscale. You need one device at home that is always on, like an Android TV box or a small computer. Install it there and on the phone, and share your home network with its “subnet router” setting.

**2. Opening the router: only when a VPN is not possible.** For Hikvision and Dahua. In your router, forward two ports to the recorder: its HTTP port (80) and its RTSP port (554). Then in Cam Hub: **Settings → My cameras**, tap the recorder, and fill in **Away from home**. The app uses the home address at home and the other one elsewhere, by itself.
Anybody on the internet can then try to log in to your recorder, the video is not encrypted, and your password is only weakly protected on the way. Use a long one, and keep the recorder's software up to date. Some internet providers do not allow this at all.

<br clear="all">

---

## Door cameras

<img src="images/doorbell.jpg" width="250" align="right" alt="The Doorbell switch under Automatic">

These work at home, without an account. Add them like any other camera. For Ring, see [below](#ring).

| Your door camera | What to know |
|---|---|
| DoorBird | Picture, sound, talking and bell |
| Reolink doorbell | The ones with a cable, not the battery ones |
| Hikvision, Dahua or Amcrest door station | Add it as **Hikvision recorder** or **Dahua recorder** |
| Others with “ONVIF” | The bell works when the camera tells of it |

Then open it, tap **Automatic**, and switch on **Doorbell**. When somebody rings you get a notification, and a moment later a picture.
The phone has to reach the camera: at home, or [over a VPN](#watch-away-from-home).

<br clear="all">

### Ring

<img src="images/ring.jpg" width="250" align="right" alt="Before signing in to Ring">

Ring cameras only talk to Ring's own servers, so here you do need your Ring account. In return they work everywhere, not only at home.

1. **Settings → Add by hand → Ring doorbell or camera**, then **Continue**.
2. Ring's own page opens. Sign in there, with the code Ring sends you. Cam Hub does not see your password.
3. All your Ring cameras appear by themselves.

You get the live picture with sound, the battery level, photos and recording on your phone, and alerts when somebody rings or something moves
(open the camera, tap **Automatic**, switch on **Doorbell** or **Motion alerts**). Alerts can come some seconds later than in the Ring app.

Good to know:

- **This is experimental.** Ring does not officially support other apps, and this has not been tried with a real Ring camera yet. It can stop working any day.
- Not there yet: talking, the light, the siren, and Ring's saved videos. Keep the Ring app for those.
- Live video empties the battery of a battery camera. Close the page when you are done.
- To sign this phone out for good, open the Ring app and remove **Cam Hub** from the authorized devices.

<br clear="all">

**Nest, Blink, Arlo** only work through their own cloud. Cam Hub cannot show them yet.

---

## Watch your cameras

The **Cameras** page shows all cameras. Tap one to open it.

- **Layout 1, 2, 4** changes how many are side by side.
- Small buttons on a camera take a photo or start a video right there.
- A camera that is paused or cannot be reached is shown as a line on top, with the reason.

On a tablet the open camera stands beside the others:

![Cam Hub on a tablet: all cameras on the left, the open one on the right](images/tablet.jpg)

---

## The camera page

<img src="images/action.jpg" width="270" align="right" alt="Live picture on top, big buttons below, then the options">

The live picture stays on top. Everything else is below it.

**The row of round buttons**

| Button | What it does |
|---|---|
| Small picture, left | Opens your last photo or video of this camera |
| Loudspeaker | Sound on or off |
| Big white circle | Takes a photo. LawMate and some action cameras save it on their own memory card |
| Microphone | Hold it and talk |
| Red dot | Starts a video, tap again to stop. Grey when this camera cannot do it. Live videos from recorders and other RTSP cameras have no sound |

You only see the loudspeaker and the microphone when the camera can do that.

**The small tiles**

| Tile | What it does |
|---|---|
| Night boost | Makes a dark picture brighter on the screen |
| Mirror | Swaps left and right |
| Rotate | Turns the picture. Tap twice when it is upside down |
| Other tiles | What your camera offers itself: its light, a photo on its own card and so on |

A tile that is lit is switched on.

**The rows below** open with a tap. Which ones you see depends on the camera:
**Move**, **SD card**, **Automatic** and **Settings** (name, room, turn off). V720 cameras have more: **Night**, **Image** (lights and picture quality),
**Motion**, **Talk**, **Live**, **Network** (put the camera on your home Wi-Fi) and **System** (restart, power off).

**On top:** the gear jumps to the settings of this camera. Beside it is the camera's battery.

<br clear="all">

### Fill the whole screen

Tap the corner symbol on the picture. Turn the phone sideways for the largest picture. Pinch with two fingers to zoom in.

![One camera filling the whole screen](images/fullscreen.jpg)

### Turn the camera, day and night

<img src="images/baby.jpg" width="250" align="right" alt="Arrow keys to turn the camera and the day and night buttons">

**Move:** hold an arrow and the camera turns; let go and it stops. A short tap moves it a little. Some cameras can also zoom and remember positions.

**Night** (V720 cameras): “Day” gives colours, “Night IR” switches on the camera's invisible light. In the dark the picture is black and white, that is normal.

<br clear="all">

### Switch a camera off

Gear → **Turn off** → **Stop in app**: this phone shows and records nothing from it any more.
The camera itself stays on. The switch on the Cameras page brings it back. V720 cameras can also be powered off for real;
you then have to switch them on by hand.

---

## Photos and videos

<img src="images/media.jpg" width="230" align="right" alt="The list of saved photos and videos">

**Your own** are in **Cameras → Media**, and in your phone's gallery in the folder “CamHub”. (On Android 8 and 9 only in the app.)

**Those on the camera's memory card** you see with **SD card** on the camera page. The arrow copies one to your phone, the bin deletes it from the camera. On V720 cameras, tap a recording to copy it.

<img src="images/files.jpg" width="330" alt="Files on the camera's memory card, with a copy and a delete button">

<br clear="all">

---

## Alerts and automatic recording

<img src="images/automatic.jpg" width="270" align="right" alt="The three automatic functions of a camera">

Open the camera, then **Automatic**.

- **Doorbell:** somebody rings. Only shown for door cameras.
- **Alerts from the camera or recorder:** it finds the motion itself and tells the phone. Best for the battery. Motion detection has to be on in the recorder; for Hikvision also “Notify Surveillance Center”, in the camera's motion menu there.
- **Motion alerts:** the phone watches the picture itself. Something moves, and you get a notification with a picture. A video is saved too; it starts a few seconds *before* the movement. Too many alerts? Choose “Low”. Too few? “High”.
- **Timed recording:** records every day between two times. The same time twice means all day.
- **Time-lapse:** one picture every few seconds. Each day becomes one short video. “Save now” makes it at once.

This goes on **with the screen off**, and after the phone restarts. Three tips:

- Leave the phone on its charger. It uses battery.
- The phone has to reach the camera: the same Wi-Fi, or [a way in from outside](#watch-away-from-home).
- An old phone in a drawer is perfect for this.

Some cameras only give a video stream. The app then says “Not available for this camera”.

<br clear="all">

---

## Settings

<img src="images/settings.jpg" width="270" align="right" alt="Settings for recordings and for finding cameras">

| Setting | What it is for |
|---|---|
| My cameras | Rename, pause or remove a camera, or add one by hand |
| Date and time stamp | Writes the time onto photos and videos |
| Sound in videos | Records sound too, when the camera has it |
| Delete old automatic recordings | After 3, 7 or 30 days, or never |
| Most space they may use | 5 GB at first. When it is full, the oldest automatic videos go. **Your own photos, your own videos and time-lapses are never deleted** |
| Scan for cameras automatically | Finds new cameras on your Wi-Fi |
| Connect new cameras automatically | Adds them without asking |
| Notify me about new cameras | A notification when a new camera shows up, while the app is running |
| Appearance & language | Dark or light, English or Arabic |
| App updates | See the next part |

<br clear="all">

---

## Updates

<img src="images/update.jpg" width="250" align="right" alt="The card that offers a new version">

While the app is open it looks for a new version, soon after the start and twice a day.
When there is one, a card appears on the Cameras page.

1. Tap **Update**. The app downloads the new version.
2. The first time, Android asks you to allow installing from CamHub. Allow it and go back.
3. Android asks “Do you want to update this app?” Tap **Update**.

Your cameras and settings stay. **Later** hides the card until the next version.

You can also look yourself: **Settings → App updates → Check now**. There you can switch the automatic search off, too.

**Is your version 1.7.1 or older?** Those cannot look for updates yet: [download](https://github.com/MAMF-96/CamHub/releases/latest) the new one once and install it over the old one.

<br clear="all">

---

## Why Android asks for permissions

The app asks only when it needs something. You can say no; only that one function will not work.

| Android asks for | Why |
|---|---|
| Location | Android shows Wi-Fi names only to apps with this permission. Needed to find cameras with their own Wi-Fi. The app never reads where you are |
| Notifications | Motion alerts, the doorbell, and news about new cameras |
| Microphone | Talking through the camera |
| Nearby devices | Only for the HTC RE, which is woken over Bluetooth |
| Install apps | Only for updates of Cam Hub |

---

## When something does not work

**The app does not find my camera**
Is it on, and close? Is the phone on the *same* Wi-Fi as the camera, not on the guest Wi-Fi? Close the maker's app.
Then look in **Settings → Scan now → What is on this Wi-Fi**. If the camera is listed there, there is often a hint about what to switch on in its own app.

**My recorder (DVR, NVR) is not found**
Is the phone at home, on the network the recorder is plugged into? Then add it by hand: [how to connect a recorder](#connect-a-recorder-dvr-or-nvr). Away from home, see [here](#watch-away-from-home).

**The recorder is there, but a camera is missing or stays black**
Cameras without a picture are left out until they have one. Black in the big view: switch on **RTSP** in the recorder's network menu.

**It wants a password**
Use the one from the camera's own app, not the one of your home Wi-Fi. “Camera Wi-Fi password” means the Wi-Fi the camera makes itself; look in its booklet or on a sticker.

**My phone has no internet while I watch**
Cameras with their own Wi-Fi have no internet. Tap **Leave camera Wi-Fi** when you are done.

**The picture is slow or stops**
Go closer to the camera, and charge it. Then tap **Reconnect** on the camera page, if it is there, or switch the camera off and on.

**The picture is upside down**
Tap **Rotate** twice.

**The picture stays black and white**
The night light is on. On V720 cameras open **Night** and choose **Day**.

**I hear nothing**
Tap the loudspeaker. Not every camera has a microphone, and for some kinds the app cannot play sound yet.

**HTC RE: the picture disappears during a time-lapse**
That is on purpose. This camera cannot do both at once. The picture comes back when you switch the time-lapse off.

**HTC RE: I forgot the password**
Open the memory card cover, hold the shutter button and push a paperclip onto Reset. Let go of Reset, but keep holding the shutter until you hear the start-up sound.

**No alerts come**
Is **Automatic** switched on for that camera? Are notifications allowed? Some phones stop apps to save battery: allow Cam Hub to run in the background in the phone's battery settings.

**The update does not install**
Is there space on the phone? If the app says that Android won't put the new version over the old one: remove Cam Hub and install it again from the download page. You have to add your cameras again; photos and videos in the gallery stay.

**Still stuck?** [Tell us here](https://github.com/MAMF-96/CamHub/issues): which camera, which phone, and what the app says. Leave out passwords and camera numbers, everybody can read it.
