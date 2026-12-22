# V720 / Naxclow official app: device function inventory (from jadx of com.naxclow.v720)

Transport legend: AP = local TCP 192.168.169.1:6123, JSON wrapped as {"code":502,"content":{...,"devTarget":"<id>"}} (NaxclowApChannel.sendApCommand; builders in rtc/net/OooOOOO.java). CLOUD = same JSON sent via HTTP "apiMqttSendSetting" to device; app does not wrap it. Most codes are identical in both; AP evidence = OooOOOO.java builder, else "cloud-only/likely-same".
Cam Hub = already in V720Protocol.kt. Replies arrive as 502 {content:{code:<same>, <field>}} (code 0..3 and others dispatched in OooOOOO.OooO00o).
All confidence HIGH for code/field (read from code) unless noted; values come from UI call sites.

## Session / live
| Function | Command | Notes | AP | Cam Hub |
|---|---|---|---|---|
| Auth/connect | plain {code:501,target,token,unixTimer} -> {code:501,status:200,target}; also plain {code:500,sk} (password check) | after cmd 115 reply app sends 501 with token "NaxclowToken" | AP | 501 yes |
| Base info | 502/{code:4,devTarget,unixTimer} | reply fields: IrLed, ledEI, mirrorFlip, speedGrade, sdDevStatus, sdCapacity, interStatus, motorStatus, is_rf433_exist, lightGrade, fixedOptLight | AP | yes |
| Live stream mode | 502/{code:N,devTarget}; N=0 close, 1 audio only (OPEN_A_CLOSE_V), 2 video only (CLOSE_A_OPEN_V), 3 audio+video | NaxclowRtcEngine.setDeviceLiveStreamMode sends code=N. Use 1/2/3 to mute audio or video | AP | 0,3 yes; add 1,2 |
| Heartbeat | cmd 100 (send when idle ~), reply cmd 101 -> send pong cmd 102 | | AP | yes |
| Motion/G-sensor | cmd 115 request; cmd 10 = 3x int16 LE accel (x,y,z) | | AP | 115 yes; 10 not |
| Dual lens live | 502/{code:3,liveProto:1,videoMode:"dualAB",transport:"legacy",ackMode:"legacy605",maxDatagram:1024,allowDowngrade:false,clientCaps:{tcab:[1],dualWindow:true},devTarget} | UdpDeviceActivityDual; ack cmd 605 | AP+cloud(301 wrapper) | no |
| Switch camera (dual) | {code:222,camId:int} | | AP | no |
| Talk-back | no JSON; cmd 4 audio frames, see v720-talkback.md | | AP | no |

## Image / lights
| Function | Command | Values | AP | Cam Hub |
|---|---|---|---|---|
| IR LED / night mode | {code:202,IrLed:v} | UI: 0 off, 1 on (or 2 for models with lightGrade/fixedOptLight) | AP | yes |
| IR light grade | {code:214,lightGrade:int} | cloud (InfraredLightActivity) | likely | no |
| IR lighting (webrtc models) | {code:243,irLighting:int} | | cloud | no |
| Status LED (inst LED) | {code:210,instLed:v} | SettingsActivity/AP builder | AP | no |
| LED EI (fill/white light) | {code:220,ledEI:v} 1 on 0 off | reply code 220 ledEI | AP | no |
| LED display | {code:228,ledDisp:v} | cloud | no |
| Mirror/flip (up-down) | {code:216,mirrorFlip:v} 0 normal, 4 flipped | | AP | yes |
| Camera image inverted (webrtc) | {code:256,camInvertedDev:0|1} | | cloud | no |
| Resolution/quality | {code:201,speedGrade:v} 1 = first option, 2 = second (HD) ; UI index0->1, else 2 | reply code 201 speedGrade | AP | no |
| Endoscope flip | OooO00o(int) via setDeviceEndoscopeFlip | exact code not resolved | ? | no |

## PTZ / motor
| PTZ move | {code:212,motorState:v}: 0 stop, 1 right, 2 left, 3 up, 4 down (UdpDeviceActivity centralListener: 3 up,4 down,2 left,1 right; release sends 0) | AP | no |
(Note 212 also = pirSysMode in cloud settings; AP builder OooO0oO uses motorState.)
| Motor cruise / self-check | {code:252,motorCruis:v}; {code:253,motorSelfVal:1} | cloud | no |
| PTZ speed | {code:206 not used}; AP builder OooOO0 (206 moveGrade) is motion sensitivity, not PTZ | - | - |

## Motion / alarm / recording
| Motion detect on/off | {code:205,moveAlert:0|1} | AP builder OooO | AP | no |
| Motion sensitivity | {code:206,moveGrade:int} (value from picker, parseInt) | AP | no |
| PIR alert / grade | {code:213,pirAlert:0|1}; {code:215,pirGrade:int} | cloud | no |
| Motion lane/zone | {code:250,moveLane:1|2} | cloud | no |
| Model/AI detect sensitivity | {code:254,modelDeteSens:int} | cloud | no |
| Human OSD / tracker | {code:244,humanOsd:0|1}; {code:248,tracker:0|1}; {code:247,url,urlPort,moduType} (AI infer server cfg, moduType 17 default) | cloud | no |
| SD recording mode | {code:203,sdMoveMode:v}: 0 off? 1 on-motion, 4 (RecordingSettings: "detection recording"=1, "full day"=0, third option=4) | AP | no |
| SD continuous record | {code:209,sdCardReco:0|1} | AP? | yes |
| Cloud record | {code:225,cloudStorageReco:1}; {code:221,cloudStorage:v} (cloud service flag; NOTE 221 in AP = setApPwd) | cloud | no |
| SD format | 502/{code:207,devTarget} (AP builder OooOO0o -> NaxclowApChannel.sendApCommand wraps in 502, like 208/299; cloud path sends {code:207} via sendForwardCommand) ; rsp code 207 | AP | no |
| SD status | {code:218} -> sdDevStatus | AP | yes |
| SD album | 414 info, 416 {albumPageId} pictures, 418? page delete (code TYPE_CUSTOM_WAVE_SHAPE=421?), 420 {albumJpegId} single delete, 4xx stop show; plain JSON with "target" | AP | no |
| SD list/play/delete | 400/402/404/406/408 plain JSON (Cam Hub), delete file {code:412,target,date,hours,minute} | AP | list/play yes, delete no |

## System
| Reboot | {code:299} (cloud: {code:299,reboot:1}) | AP | yes |
| Power off | {code:224} | AP | no |
| Battery | {code:223} | AP | no |
| Wi-Fi scan | {code:211} | AP | no |
| Set Wi-Fi (STA) | {code:204,s:ssid,p:pass[,url:...]}; Cam Hub validates SSID 1..32 UTF-8 bytes, password empty (open) or 8..36 chars (a9-v720 set-wifi limit; stricter than WPA's 63) | AP | yes (204) |
| Set AP password | {code:221,setApPwd:"..."}; Cam Hub enforces 8..36 chars | AP | no |
| Switch to AP mode | {code:208} | AP | no |
| Pir/power mode | {code:212,pirSysMode:0 mains,1 deep sleep,2 low-power long connect} | cloud | no |
| Time zone | {code:245,setTimeZone:"<tz>"} | cloud | no |
| Speaker volume | {code:251,setSpkVol:int} | cloud | no |
| OTA firmware | {code:233,devOtaPack:url,devOtaVersion:ver} | cloud | no |
| 433 RF | {code:219,setRf433Dev:v} | AP | no |
| WebRTC SDP (newer models) | {code:229} request, {code:230,sdp} | cloud/webrtc | no |
| Unix time | sent in 501/4 as unixTimer = epoch + tz offset | AP | yes |

Not found as device commands: share/users, firmware list, push settings (server/HTTP APIs; out of device scope). Cloud-only features (cloud storage, AI alarm, WebRTC, super-resolution) need Naxclow server.

Caveats: several numeric codes were recovered from obfuscated Sdk.SDKError.Reason constants (210,212,216,218,219,213,214,215,209) resolved by grep: 210 instLed, 212 motorState, 216 mirrorFlip, 218 SD status, 219 rf433, 209 sdCardReco. Values for sdMoveMode, moveGrade not fully enumerated (UI list resource-driven). Test on hardware before relying; AP firmware may ignore cloud-only codes.
