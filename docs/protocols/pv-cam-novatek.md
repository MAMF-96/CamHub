# PV Cam Viewer (cam.ac.com) protocol notes for LawMate PV-series Wi-Fi cameras

Source: `pv.bin` = APK `cam.ac.com`, flavor `PVCamviewer`, versionName 25.08.22 (versionCode 20250822)
(`cam/ac/com/BuildConfig.java`). Decompiled with jadx 1.5.1 (static analysis only; nothing executed).

Confidence: **H** = read directly in code; **M** = code + standard Novatek CarDV behaviour (public knowledge);
**L** = inferred, needs the real device.

---

## 0. Headline findings

1. **The coffee-cup camera is model `PV-CC10W`** ("CC" = coffee cup). It is in the app's **NVT (Novatek)** model list.
   NVT devices are driven by **plain HTTP GET + XML on `http://192.168.1.254/`** and **RTSP live view
   `rtsp://192.168.1.254/xxxx.mov`**, plus a TCP notification socket on **192.168.1.254:3333**. (H)
2. **No PPCS / CS2 / PPPP P2P is used.** `libLuPPCSParseTool.so` is bundled, but no Java class references it
   (`grep -r LuPPCSParseTool|PPCS` over the decompiled sources finds nothing), so it is dead code. There is no
   `PPCS_Initialize`, no InitString, no CRC key, and no cloud path for the PV Wi-Fi cams. Everything is local over
   the camera's own Wi-Fi AP. (H)
3. **There is no authentication** on the NVT HTTP/RTSP API: no user/password in any NVT URL. The only secret is
   the Wi-Fi AP passphrase (default `88888888` per the spec sheet; the app requires at least 8 chars when you
   change it). (H)
4. The app supports **4 camera families**. It picks one by **probing fixed IPs and matching a model substring
   in the firmware-version reply**, not by SSID or UID. (H)

| Family (const in `com.hk.cam.Util.SharedPreferencesMaganger`) | Value | Chipset / SDK | Device IP | Control | Live |
|---|---|---|---|---|---|
| `LuDeviceType_nvt` | 1 | Novatek CarDV | 192.168.1.254 | HTTP `/?custom=1&cmd=NNNN` (XML) + TCP 3333 notifications | `rtsp://192.168.1.254/xxxx.mov` |
| `LuDeviceType_hisi` | 2 | HiSilicon "hisnet" | gateway `.1` (default 192.168.0.1) | HTTP `/cgi-bin/hisnet/*.cgi` | `rtsp://192.168.0.1:554/livestream/1` |
| `LuDeviceType_dingxin` | 3 | iCatch (SunplusIT) SDK (libcontrol/libreliant/libpanorama_vr) | 192.168.1.1 | proprietary native SDK (PTP/IP) | native SDK |
| (legacy, `isRtsp=false`) | – | "ac10/captetown" HK P2P (libchinalink/libsystem/libcaptetown_ac10) | 192.168.100.x AP | native, login `pptsmart`/`pptsmart`, server `nasc.scc21.net`, default access pwd `1234` | native |

---

## 1. Device discovery / family selection (H)

`com.acs.com.main.StartupActivity$1.run()` (decompile with `--show-bad-code`):

```java
String[] strArr  = {"PV-RC200HDW","PV-50HD2","PV-500HDW Pro","PV-500HDW","PV-500Neo Pro","PV-500Neo","PV-IP6HDW",
  "PV-IP7HDW","PV-IP7W","PV-PH10W","PV-NB10W","PV-CC10W","PV-EP10W","PV-KJB2","PV-900EVO3","TP-LINK-107","GS7",
  "PMC-5S","PMC-5","PMC-7","SPX-600W","SPX-700W","NB-200W","PC-550W","HP-200W","PV-1300W","PC-300W","GD10",
  "SPX-1000W","PV-DY30W","PV-PB30W","PC-700W","SPX-300W"};               // -> NVT (33 models)
String[] strArr2 = {"PV-WT20W","PW-350"};                                   // -> HiSilicon
String[] strArr3 = {"PV-1000AHD","PV-1000EVO3 Pro","PV-DY30W","PV-DY40UWW","PV-DY40UW","PV-RC400UW",
  "PV-RC200UW","UHD-300W","UHD-100DYW","UHD-100DY","PMC-8"};                 // -> iCatch ("dingxin")
```

Algorithm:
1. Start with the last successful type (`SharedPreferences "lastDevType"`), then try the others:
2. **NVT probe:** `GET http://192.168.1.254/?custom=1&cmd=3012` (`HttpUtils.GetVersion`). If the response body
   **contains** one of `strArr`, the type is NVT, and that model string becomes the display name (`ssid` extra).
3. **Hisi probe:** set `DEFAULTE_IP` = phone IP with the last octet replaced by `.1` (`LuHisiDataCenter.guessDeviceIP`),
   then `GET http://<ip>/cgi-bin/hisnet/getdeviceattr.cgi?`. If `firmwareVersion` contains one of `strArr2`, the type is Hisi.
4. **iCatch probe:** `ICatchINETTransport("192.168.1.1", localIp)`, then `retrieveCameraFWVersion()` contains one of `strArr3`.
5. Store the type. `MainActivity` gets `isrtsp=true`.

Other discovery facts:
- **There is no UDP broadcast/LAN search for the PV Wi-Fi cams.** The PPCS LAN search (`doLanSearch`) exists only in
  the unused `libLuPPCSParseTool.so`. The legacy family uses its own native `LanInit/LanPresent` (libchinalink:
  `HKUDPTryConnect`, STUN) and is not relevant to PV-CC10W. (H)
- The SSID is **not** used for detection. Model strings come from firmware replies. The SSID pattern is unknown
  from the APK (L: on LawMate units it is usually the model name, e.g. `PV-CC10W_xxxx`; check on the device).
- Online re-check (`RtspDeviceListActivity.onRefresh`): repeat `cmd=3012` and test `contains(ssid)`. (H)
- Phone on 192.168.100.x means the legacy AP family (`MainActivity.isAP()`). (H)

### Recommended scan for Cam Hub (auto-detect on the current Wi-Fi)
- AP mode (phone joined the camera AP): probe `http://192.168.1.254/?custom=1&cmd=3012` (timeout 2–3 s) and
  `http://<gateway>/cgi-bin/hisnet/getdeviceattr.cgi?`, then match the model lists above.
- Home-LAN/station mode: **not seen in this APK** (the app never configures a camera to join a router; NVT `3004`
  only changes the AP passphrase). If a unit does join a LAN, sweep the /24 with `GET /?custom=1&cmd=3012` on
  port 80 and look for `<Function><Cmd>3012</Cmd>` in the reply, plus TCP 554 (RTSP OPTIONS) and 3333. Generic
  RTSP/ONVIF cams: WS-Discovery multicast 239.255.255.250:3702. (L)

---

## 2. NVT (Novatek) HTTP control API (applies to PV-CC10W)

Base `http://192.168.1.254/` (`com.acs.com.net.HttpUtils.HTTP_URL`), port 80, plain GET, no auth, no special
headers (`accept: */*`). Connect timeout 10 s in the app. File-list replies are decoded as **GBK**.

### Response format (H, from `com.acs.com.ui.xml.ParseXml`)
```xml
<?xml version="1.0" encoding="UTF-8" ?>
<Function>
  <Cmd>2001</Cmd>
  <Status>0</Status>          <!-- 0 = OK, negative = error -->
  <Value>123</Value>          <!-- optional numeric result (readStringXmlOut) -->
  <String>PV-CC10W_V1.0</String> <!-- optional string result (readStringXmlOutString) -->
</Function>
```
- `readStringXmlOut`: returns `<Value>` if Status==0, else the Status.
- `ParseXml.parse` (for `cmd=3014`): repeated `<Cmd>N</Cmd><Status>V</Status>` pairs mapped to `{N: V}`.

### Command table (exact URLs from `HttpUtils`; H unless marked)
| Function | URL suffix (`/?custom=1&...`) | Notes / where used |
|---|---|---|
| Photo capture | `cmd=1001` | App sequence: `cmd=3001&par=0` (photo mode), then `cmd=1001`, then `cmd=3001&par=1` (back to movie mode). RTSP is **stopped first** and restarted about 1 s later (`RtspVideoActivity_new.CmdTask`). |
| Capture while recording | `cmd=1004` | Defined, unused |
| Photo size | `cmd=1002&par=N` | Defined |
| Record start / stop | `cmd=2001&par=1` / `cmd=2001&par=0` | RTSP stopped before, restarted after |
| Record resolution | `cmd=2002&par=N` | NVT UI list index: 0=1080P, 1=720P, 2=WVGA (`BaseAppSettingActivity`) |
| Loop (cyclic) recording | `cmd=2003&par=N`; also `cmd=3033&par=0/1` | 3033 used in UI |
| Motion-detect mode | `cmd=2006&par=N` | Status key 2006 = "mode" |
| Record audio (mic) | `cmd=2007&par=0` = mic ON, `par=1` = mic OFF | Inverted (`AudioStart`=par 0) |
| Date stamp OSD | `cmd=2008&par=0` = show, `par=1` = hide | App wraps it in `2015&par=0` / `2015&par=1` |
| SD full? | `cmd=2009` | Value 0 = full (app shows the "SD full" alarm on 0) (M) |
| G-sensor | `cmd=2011&par=N` | Defined |
| Live view (movie) stop/start | `cmd=2015&par=0` / `par=1` | |
| Recording elapsed time | `cmd=2016` | Value = seconds; ≥1 means recording |
| FPS level | `cmd=2019&par=N` | Index into {60,30,25} (or {30,25} when resolution idx 0) |
| Motion detection on/off | `cmd=2020&par=0` = start, `par=1` = stop | |
| Audio status | `cmd=2021` | |
| Split (segment) time | `cmd=2023` | Value seconds, default 600 |
| Record state | `cmd=2024` | Value **2 = recording** (`RtspFileActivity.SendCmdThread`) |
| Mode change | `cmd=3001&par=0` photo / `1` movie / `2` playback | |
| Set Wi-Fi passphrase | `cmd=3004&str=<pwd>` | min 8 chars (UI); then `cmd=3018` to re-init Wi-Fi |
| Set date / time | `cmd=3005&str=YYYY-M-D`, `cmd=3006&str=H:m:01` | From `WheelMain.getTime()` "Y-M-D H:m:01" split on space; fields are **not zero-padded**. Zero-padded `2025-01-05` / `13:04:05` is standard Novatek and safer (M) |
| Language | `cmd=3008&par=N` | |
| Format SD | `cmd=3010&par=1` | |
| Factory reset | `cmd=3011` | |
| Firmware version / model | `cmd=3012` | `<String>` contains the model, e.g. "PV-CC10W..." |
| Firmware update | `cmd=3013` | |
| All current settings | `cmd=3014` | Cmd/Status pairs: 2002 res, 2006 mode, 2007 mic, 2008 OSD, 2019 fps, 2020 detect, 3029 motion time, 3031 motion level, 3033 cyclic, 3034 show-SSID |
| **File list** | `cmd=3015` | See below |
| Free space / total space | `cmd=3017` / `cmd=3028` | Value bytes |
| Reconnect Wi-Fi | `cmd=3018` | |
| Battery | `cmd=3019` | Value: 0 full, 1 medium, 2 low, 3 empty, 4 charging (icon mapping) |
| Motion time / level | `cmd=3029&par=N` / `cmd=3031&par=N` | |
| Lock/protect file | `cmd=3032&str=<FPATH>` | Exact lock flag encoding unclear (L) |
| Show SSID OSD | `cmd=3034&par=0/1` | |
| Check in use | `cmd=3035` | Defined, unused |
| Heartbeat | `cmd=3036&par=0` | Defined, unused by the app (M: Novatek 3016 is the usual heartbeat) |
| Model | `cmd=3039` | Defined, unused |
| GPS | `cmd=3044` | Defined |
| Thumbnail | `<file-url>?custom=1&cmd=4001` | Defined (`GetThumbnail`), unused. M: Novatek standard; `cmd=4002` = screennail |
| Delete file | `cmd=4003&str=<FPATH>` | FPATH is passed raw, e.g. `A:\CARDV\MOVIE\2025_0101_120000_001.MOV` |

### File list `cmd=3015` (H for the tags, M for the wrapper)
Parsed by `SaxDocument`: each `<File>` contains `NAME`, `FPATH`, `SIZE` (bytes), `TIME`, `ATTR`.
```xml
<LIST><ALLFile><File><NAME>2025_0101_120000_001.MOV</NAME>
 <FPATH>A:\CARDV\MOVIE\2025_0101_120000_001.MOV</FPATH><SIZE>123456789</SIZE>
 <TIMECODE>...</TIMECODE><TIME>2025/01/01 12:00:00</TIME><ATTR>32</ATTR></File>...</ALLFile></LIST>
```
- `ATTR & 1` = locked/read-only.
- Video if the name ends .mov/.mp4/.avi; image if .jpg/.png.
- **Download URL** = `FPATH.replace("A:", "http://192.168.1.254").replace('\\','/')`, which gives
  `http://192.168.1.254/CARDV/MOVIE/xxx.MOV`. Plain HTTP GET with Content-Length (`xDownloadDialog`).
  Range requests are not used. Playback = download, then the OS player.
- **Before listing, the app checks `cmd=2024`. If recording (2), it sends `2001&par=0`, lists, then restarts
  recording with `2001&par=1`.** The device does not list files while recording.

### Notification socket TCP 192.168.1.254:3333 (H for codes; framing M)
`OnlineService.openConnect()` calls native `sccConnectDev("192.168.1.254", 3333)` (libcaptetown_ac10:
"sccConnectDev host=%s..port=%d"). The device pushes XML fragments. Java gets them in
`CallbackFunForCmdRecData(String xml,int,int)`, which parses `<Status>` (or `<Value>`). Meanings handled in
`RtspVideoActivity_new.CallbackFunForCmdRecData(int)`:
- `1` recording started on the device, `2` recording stopped
- `3`, `6` disconnect (Wi-Fi going down / another client); `-10` battery low (device shutting down)
- `-11` SD full; `-25` battery level changed; `110` socket lost (synthetic)
Keep this socket open while connected; it also works as a keep-alive. Exact framing (raw concatenated
`<?xml...><Function><Cmd>3020</Cmd><Status>N</Status></Function>`) needs the device (L).

---

## 3. NVT live view: RTSP (H/M)
- URL: `rtsp://192.168.1.254/xxxx.mov` (literal "xxxx.mov"; Novatek ignores the path). Port 554 by default.
  No auth.
- Client: native `OnlineService.OpenRtspVideo(url,1)` in `libcaptetown_ac10.so`, which embeds an old ffmpeg
  (`hk_av_*`, `rtsp_demuxer`, `rtp_protocol`, `udp_protocol`, `tcp_protocol`). Default ffmpeg behaviour is
  RTP/UDP with TCP fallback. Use **TCP-interleaved** in Cam Hub for reliability (M).
- Video: **H.264** (`LuMediaDecoder.initDecoder(id, 10)`, where 10 = `LuMediaType_H264`), 1920x1080 decode buffer.
  Spec: 1080p, MOV container on SD.
- Audio in live view: the app **does not play live audio for NVT** (`vol_img` hidden unless iCatch). Novatek RTSP
  usually carries PCM/AAC (L). **Talkback is not supported** for NVT (no upload path).
- **Single-client constraint and mode changes:** the app always **closes RTSP before any record/capture/mode command
  and reopens it about 1 s after** (`CmdTask.doInBackground`: `stopRtsp()`; `onPostExecute`: sleep 1000, `playRtsp()`).
  Novatek firmware typically allows **one RTSP session**. A second concurrent session (for example a separate
  full-screen player) hangs in "loading". Reuse one player/session (M, strongly suggested by app behaviour).
- Photo mode has no RTSP. Novatek uses MJPEG `http://192.168.1.254:8192` in photo mode (M, not referenced in the APK).

---

## 4. HiSilicon family (PV-WT20W, PW-350) – for completeness (H)
- IP: `<phone-subnet>.1` (default 192.168.0.1). CGI root `/cgi-bin/hisnet/`. Replies are `key="value";` text
  (`SvrFuncResult`, `getdirfilelist.cgi` returns `;`-separated paths).
- Session: `client.cgi?&-operation=register&-ip=<phoneIp>` / `unregister`. The phone listens on **TCP 9002**
  (`LuHisiMessageService`, ServerSocket) for pushed events (9000 for sport-cam variant).
- Record: `workmodecmd.cgi?&-cmd=start|stop`. Snapshot: `workmodecmd.cgi?&-act=set&-cmd=trigger`.
- Files: `getdirfilecount.cgi?&-dir=X`, `getdirfilelist.cgi?&-dir=X&-start=a&-end=b`, `getfileinfo.cgi?-name=`,
  download `http://<ip>/<path>`, thumbnail = same path with `.THM`, `deletefile.cgi?-name=`, `markfile`/`markclean.cgi`.
- Status: `getbatterycapacity.cgi`, `getsdstatus.cgi`, `getdeviceattr.cgi`, `getworkstate.cgi`, `getrectime.cgi`.
- Settings: `setsystime.cgi?&-time=YYYYMMDDhhmmss`, `setwifi.cgi?&-wifikey=`, `setled.cgi?&-value=`,
  `setcommparam.cgi?&-type=AUDIO&-value=`, `setcamparam.cgi?&-workmode=NORM_REC&-type=MEDIAMODE&-value=`,
  `sdcommand.cgi?-partition=1` (format).
- Live: `rtsp://192.168.0.1:554/livestream/1` (via LuRtspPlayer/ffmpeg).

## 5. iCatch family ("dingxin": PV-1000AHD, PV-DY40UW, UHD-300W, ...) (H)
- `com.icatchtek.*` SDK over `ICatchINETTransport("192.168.1.1", localIp)` (PTP/IP; M: TCP 15740). It is fully
  native and proprietary. Re-implementing it is a large effort and not needed for PV-CC10W.

## 6. Legacy "ac10" family (H, not relevant to PV-CC10W)
- AP subnet 192.168.100.x (device 192.168.100.2), `sccLogin("pptsmart","pptsmart",host)`, host default
  `nasc.scc21.net`, device access password default `1234`. HK proprietary UDP/STUN P2P (libchinalink).

---

## 7. What needs the real device
| Item | Why |
|---|---|
| Wi-Fi SSID pattern of PV-CC10W | Not in the APK |
| Exact `cmd=3012` string; whether 3015 wraps in `<LIST><ALLFile>` | Firmware-specific |
| RTSP SDP: audio codec, UDP vs TCP support, max clients | Firmware-specific |
| 3333 notification framing | Native code only |
| Whether delete/lock need URL-encoded backslashes | App sends raw |
| Thumbnail `4001` support | Defined but unused by the app |
| Heartbeat requirement (some Novatek FW drop Wi-Fi without `3016`) | App relies on the 3333 socket |
| Whether the unit can join a home router (station mode) | No such API in the app for NVT |
