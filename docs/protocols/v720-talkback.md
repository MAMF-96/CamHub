# V720 / Naxclow talk-back (phone mic -> camera speaker), AP mode

Source: jadx of com.naxclow.v720 (user-supplied APK).
No talk start/stop JSON exists in AP mode: talk = simply streaming audio packets on the already-open TCP socket.

## Evidence chain
- UI: activity/UdpDeviceActivity.java onTouch (line ~300): press-and-hold mic, 200 ms long-press -> naxAudioUtil.startRecord(devId); release -> stopRecord(). Push-to-talk, not toggle.
- common/sdk/NaxAudioUtil.startRecord -> media/NaxPlayer.startRecord -> RecordPushThread + RecordPullThread.
- NaxPlayer.RecordPushThread: AudioRecord(source=7 VOICE_COMMUNICATION, rate=audioRecordSampleRate, mono 16-bit PCM, buf 1280). init3A() enables AEC/NS/AGC (AcousticEchoCanceler etc.) on the phone side only.
- NaxPlayer.RecordPullThread: SAMPLE_BUF_SIZE = 1280 bytes PCM per chunk (=640 samples = 80 ms @ 8 kHz). If type==1002: G711Codec.G711aEncoder(pcm,0,1280) -> 640 bytes A-law. Then NaxclowRtcEngine.sendLiveRecord(bytes, devId, type).
- NaxclowRtcEngine.sendLiveRecord: type 1002 -> msg cmd 4 ; type 1000 (raw PCM, after SoundTouch/deReverb, some other models) -> cmd 6. Calls OooO.OooO00o(byte[], short cmd) -> rtc/net/OooOOOO (AP session) -> NaxclowApChannel.sendRecordData(bytes, cmd) -> channel.writeAndFlush(C4272OooOoo.OooO00o(bytes, "", pkgId, cmd)).
- G711 is real A-law (G711Codec.linear2alaw, XOR 0x55 convention, standard); little-endian PCM in.

## Byte-level frame (same 20-byte header as RX; TCP 192.168.169.1:6123)
```
off 0  u32 LE payloadLen         = 640
off 4  u16 LE cmd                = 4   (P2P_UDP_CMD_G711 / same cmd the camera uses for its audio->phone)
off 6  u8  msgFlag               = 0
off 7  u8  dealFlag              = 0   (forwardId empty -> 0)
off 8  8B  forwardId             = "00000000" (ASCII zeros, NOT binary)
off 16 u32 LE pkgId              = 0   (AP channel never increments pkgId; reset to 0 on connect)
off 20 640 bytes G.711 A-law, 8000 Hz, mono, 80 ms
```
Send one such frame every ~80 ms (real-time pace; app is paced by AudioRecord). No trailer, no timestamp, no sequence number. Heartbeat cmd 100 continues independently (WRITER_IDLE timer, sends cmd 100 when no writes for RetryPolicy.DEFAULT_RETRY_TIMEOUT_IN_MILLIS).
Raw-PCM variant: cmd 6, payload = 1280? bytes PCM16 LE (deReverb output), only for device-ID prefixes whose config has audio_play_type 1000 (56 "P3", 3A/3E/5B CloudIpc, 5e "S8"). Not for the V720 AP path.

## Cloud/UDP differs only by transport
NaxclowLiveChannel.sendRecordData (UDP P2P) uses the identical C4272OooOoo.OooO00o(bytes, forwardId, pkgId, cmd) with forwardId = real 8-char id and a pkgId counter. AP mode: forwardId "00000000", pkgId 0, TCP. The cmd/payload/codec are the same. No separate start-talk JSON in either path (there is a speaker-volume setting, see below).

## Duplex behaviour
Half-duplex in the app: when mic is pressed while listening, UdpDeviceActivity sets iv_ic_voice unselected, naxAudioUtil.setPhoneSpeakerOff + stopPlay() (phone stops playing camera audio, remembered in udp_voice_state=1), then startRecord. On release: stopRecord, and if it was listening, setPhoneSpeakerOn + startPlay again. The camera is NOT told anything (no JSON); the camera keeps sending cmd 4 audio, the phone just discards it. So Cam Hub should mute/ignore incoming audio during talk (avoids feedback), and also use phone AEC (VOICE_COMMUNICATION source).

## IMPORTANT capability caveat for this camera
ConfigDevice.getDeviceConfig(devId) picks profile by first 2 chars of device ID. ID 220C0A000001 -> prefix "22" -> model "UnRegister" with is_audio_play_enable=false, audio_play_type 0 (i.e. NO phone->camera audio in the stock app's table); is_audio_send_enable=true, audio_send_type 1002, 8000 Hz, mono, 16 bit (camera->phone, which Cam Hub already decodes). NaxPlayer.createRecorder is only called if audioRecordEnable, so the official app would not create a recorder for this ID (startRecord logs "recorder not created"). Profiles with talk enabled (type 1002, 8 kHz): 62(A9-6), 20(P1), 24/26/28(Y1), 36/52(Y3), 54(S1), 5C(CloudIpc), 60(monitor2). Naming is camera-centric: "audio_play_*" = camera speaker (phone mic path), "audio_send_*" = camera mic (phone playback).
=> Hardware talk on this exact unit is UNVERIFIED; the firmware may still accept cmd-4 packets (generic Naxclow firmware), but the official app wouldn't try. Treat as best-effort: try cmd 4; if no audible output, hardware lacks a speaker.

## Speaker volume (not AP-tested)
HighSettingWebRtcActivity: {code:251, setSpkVol:<int>} (DeviceVolumeWebRtcDialog) sent via cloud; remark field setSpkVol read back. In AP it would go inside the 502 wrapper (assumption).

## Confidence
- cmd 4, 640-byte A-law 8 kHz mono/80 ms frames, header layout, "00000000" forwardId, pkgId 0, no start/stop JSON: HIGH (direct from code).
- That this firmware plays it: LOW-MEDIUM (profile for prefix 22 says no speaker path).
