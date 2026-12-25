"""The cameras of version 1.5.0, for fake_cameras.py; written from descriptions of the protocols, never compared with real ones. All bind 127.0.0.1.

  - Ear scopes and borescopes, UDP: OV780 / eTEQ :1000 (H.264, needs leave to bind a low port), Wifiview :8032, Soulear :10005 + :10006,
    NE3 :8800, NE7 :44506, EarVision :61501 + :61500, JoyHonest :20000 (video to :10900 of the client), Depstech :8030; TCP :7060.
  - Ambarella action camera (SJCAM, Yi), TCP :7878, commands only: its RTSP picture is not simulated.
  - No cameras, but easily taken for some: HTTP :8094 (a GIF for everything), :8088 (a JPEG for everything).
  - DoorBird on HTTP :8095; EseeCloud "bubble" on :8096 and "livestream" on :8097; Sony Camera Remote API on :8098;
    Hikvision-like camera with a loudspeaker on :8099, Hikvision recorder on :8100 with its video on :8104, Dahua on :8101, one with RTSP only on :8103.
  - Recorders in the protocols of single cameras: EseeCloud :8102, XMEye :34568, Reolink :9001. Logins admin / cam123.
What they were told is in STATE of raw_cameras.py: GET http://127.0.0.1:8093/sim/state.
"""
import base64, hashlib, json, os, re, socket, struct, threading, time, urllib.parse, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from raw_cameras import STATE, UNITS, exactly, is_key, serve_tcp, dvrip, reolink

USER, PASSWORD = "admin", "cam123"
for k in ("eteq", "ne3", "scope", "ambarella", "doorbird", "esee", "sony", "hikvision", "recorder", "dahua", "rtsp_recorder", "htcre"): STATE[k] = []

def udp(name, port, run, host="127.0.0.1"):
    sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try: sk.bind((host, port))
    except OSError as e: return print(name, "sim on", port, "disabled:", e, flush=True)
    print(name, "sim on", port, flush=True)
    threading.Thread(target=run, args=(sk,), daemon=True).start()

def pieces(b, n): return [b[i:i + n] for i in range(0, len(b), n)]

def pushing(hello, pictures, off=None, seconds=3.0):
    """A camera that sends for a while after each hello: pictures(n) gives the datagrams of picture n."""
    def run(sk):
        s = {"to": None, "until": 0.0}
        def film():
            n = 0
            while True:
                time.sleep(0.1)
                if time.time() > s["until"]: continue
                for d in pictures(n):
                    try: sk.sendto(d, s["to"])
                    except OSError: pass
                n += 1
        threading.Thread(target=film, daemon=True).start()
        while True:
            d, a = sk.recvfrom(4096)
            if hello(d): s.update(to=a, until=time.time() + seconds)
            elif off and off(d): s["until"] = 0
    return run

HELLO = b"\x99\x99\x01\x00" + bytes(20)
def wifiview(jpeg):
    def pictures(n):
        f = jpeg(n)
        return [struct.pack("<BBBBIHHHHII", 0x66, 1, 1, 0, len(f), 320, 180, i, len(p), 0, 0) + p for i, p in enumerate(pieces(f, 1400))]
    return pushing(lambda d: d == HELLO, pictures)

def depstech(jpeg):
    def pictures(n):
        f = bytearray(jpeg(n)); size = len(f); i = (((((n ^ size) + (size | 1)) & 0xFFFFFFFF) ^ size) % size); f[i] ^= 0xFF
        out = []
        for k, p in enumerate(pieces(bytes(f), 1390)):
            h = bytearray(51); h[2] = 3; struct.pack_into("<I", h, 0x1D, size); struct.pack_into("<H", h, 0x21, k + 1); struct.pack_into("<I", h, 0x27, n); out.append(bytes(h) + p)
        return out
    return pushing(lambda d: d == HELLO, pictures)

def ne7(jpeg):
    def pictures(n):
        ps = pieces(jpeg(n) + b"\0\0\0", 1000)
        return [bytes([n & 255, 1 if i == len(ps) - 1 else 0, i + 1, 0]) + p for i, p in enumerate(ps)]
    return pushing(lambda d: d == b"\x20\x36", pictures, seconds=600)

def earvision(jpeg):
    def pictures(n):
        ps = pieces(jpeg(n), 1000)
        return [bytes([n & 255, i, len(ps)]) + struct.pack("<f", 12.5) + bytes(17) + p for i, p in enumerate(ps)]
    return pushing(lambda d: d == b"\x20\x01", pictures, off=lambda d: d == b"\x20\x02")

def earvision_control(sk):
    while True:
        d, a = sk.recvfrom(100)
        if d == b"\x10\x01": sk.sendto(b"\x10\x01" + json.dumps({"battery_percentage": 64, "width": 320}).encode(), a)

SOULEAR = {"to": None, "until": 0.0}
def soulear_reply(d, a, sk, payload=b""): sk.sendto(d[:8] + b"\x01\0" + struct.pack("<H", len(payload)) + payload, a)
def soulear(sk):
    while True:
        d, a = sk.recvfrom(1000)
        if d[:4] != b"\xee\xff\xee\xff": continue
        if struct.unpack_from("<H", d, 6)[0] == 1:
            p = bytearray(0x80); p[1:9] = b"SoulSim\0"; struct.pack_into("<H", p, 0x77, 58 << 9); soulear_reply(d, a, sk, bytes(p))
def soulear_video(jpeg):
    def run(sk):
        def film():
            n = seq = 0
            while True:
                time.sleep(0.1)
                if time.time() > SOULEAR["until"]: continue
                ps = pieces(jpeg(n), 1000)
                for i, p in enumerate(ps):
                    sk.sendto(struct.pack("<BBBBBBIHhh", 1, seq & 255, n & 255, i == len(ps) - 1, len(ps), 0, 0, 0, 320, 180) + p, SOULEAR["to"]); seq += 1
                n += 1
        threading.Thread(target=film, daemon=True).start()
        while True:
            d, a = sk.recvfrom(1000)
            if d[:4] == b"\xee\xff\xee\xff" and struct.unpack_from("<H", d, 6)[0] == 4: SOULEAR.update(to=(a[0], struct.unpack_from("<H", d, 12)[0]), until=time.time() + 60); soulear_reply(d, a, sk)
    return run

def without_header(j):
    """Only the picture data, as the NE3 sends it (its own has no colour subsampling: this one, put together again, is no pretty sight)."""
    i = 2
    while True:
        m, n = j[i + 1], struct.unpack_from(">H", j, i + 2)[0]
        if m == 0xDA: return j[i + 2 + n:-2]
        i += 2 + n

def ne3(jpeg):
    """Sends the next picture only when the last one was confirmed and the next asked for."""
    def run(sk):
        def send(n, a):
            f = without_header(jpeg(n)); ps = pieces(f, 1024)
            for i in [*range(1, len(ps)), 0]:   # out of order
                sk.sendto(struct.pack("<BBH4xQQ8xIIIHHB7x", 0x93, 1, 56 + len(ps[i]), n, n, i, len(ps), len(f), 320, 176, 50) + ps[i] + (b"00012 0345" if i == 0 and len(ps[i]) == 1024 else b""), a)
        while True:
            d, a = sk.recvfrom(2000)
            if d == b"\xef\0\4\0": send(0, a); continue
            if d[:2] != b"\xef\x02" or struct.unpack_from("<H", d, 2)[0] != len(d) or d[4:8] != b"\2\2\0\1": STATE["ne3"].append("bad " + d.hex()); continue
            count, = struct.unpack_from("<Q", d, 8); at = 32; done = None
            for _ in range(count):
                n, kind, size = struct.unpack_from("<QII", d, at); at += size
                if kind == 1: done = n
                elif kind == 3 and done == n - 1: time.sleep(0.05); send(n, a)
    return run

def joyhonest(jpeg):
    def run(sk):
        s = {"to": None, "until": 0.0, "got": []}
        out = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        def film():
            n = 0
            while True:
                time.sleep(0.1)
                if time.time() > s["until"]: continue
                ps = pieces(jpeg(n), 1200); n += 1; order = list(range(len(ps)))
                if len(ps) > 1: order[0], order[1] = 1, 0
                for i in order: out.sendto(struct.pack("<HBB4x", 7, len(ps), i) + (bytes(16) if i == 0 else b"") + ps[i] + (bytes(3) if i == len(ps) - 1 else b""), (s["to"], 10900))
        threading.Thread(target=film, daemon=True).start()
        while True:
            d, a = sk.recvfrom(100)
            if d[:5] != b"JHCMD": continue
            s["got"].append(d[5:])
            if d[5:] == b"\xd0\x01" and b"\x20\x00" in s["got"]: s.update(to=a[0], until=time.time() + 4)
            elif d[5:] == b"\xd0\x02": s.update(until=0, got=[])
    return run

def borescope(jpeg):
    def client(sk):
        n = 0
        while True:
            f = bytearray(jpeg(n)); n += 1; f[len(f) // 2] ^= 0xFF
            sk.sendall(b"BoundaryS" + bytes(4) + struct.pack("<I", len(f)) + bytes(24) + bytes(f) + b"BoundaryE"); time.sleep(0.1)
    return client

# ---------------------------------------------------------------- eTEQ / OV780
def item(k, v): v = v if isinstance(v, bytes) else v.encode(); return b"%02x%06x" % (len(k), len(v)) + k.encode() + v
def eteq(sk, told=None):
    """Every packet has to be confirmed; every 10th is held back once, and comes again with zeros in front, as from the real one."""
    told = STATE["eteq"] if told is None else told
    lock = threading.Lock(); s = {}
    def fresh(a): s.update(to=a, seq=0, expected=0, open={}, video=False, sent=0)
    fresh(None)
    def raw(b): sk.sendto(b, s["to"])
    def say(code, body):
        while len(s["open"]) >= 24 and s["to"]: time.sleep(0.005)
        with lock:
            m = b"0010" + code + b"%06x" % len(body) + body; n = s["seq"]; s["seq"] = (n + 1) & 255; s["open"][n] = (m, time.time()); s["sent"] += 1
            if s["sent"] % 10: raw(bytes([0, n, s["expected"], 0x76]) + m)
    def again():
        while True:
            time.sleep(0.02)
            with lock:
                for n, (m, t) in list(s["open"].items()):
                    if time.time() - t > 5: s["open"].clear(); s["video"] = False; break
                    if time.time() - t > 0.06: raw(bytes([0, n, s["expected"], 0x76]) + bytes(4) + m[4:])
    def film():
        i = 0
        while True:
            time.sleep(0.033)
            if not s["video"]: i = 0; continue
            u = UNITS[i % len(UNITS)]
            for k, p in enumerate(pieces(u, 929)):
                say(b"0011", item("Ret", "1") + item("Type", "Video") + item("Info", struct.pack(">7I", 0 if is_key(u) and k == 0 else 2, len(u) if k == 0 else 0, i, k, 0, i * 33, 0)) + item("Data", p))
            i += 1
    for f in (again, film): threading.Thread(target=f, daemon=True).start()
    while True:
        d, a = sk.recvfrom(2000)
        if len(d) < 4 or d[3] != 0x76: continue
        if a != s["to"] or (d[0] == 0 and d[1] == 0 and b"AllInfo" in d and s["expected"] > 1):
            with lock: fresh(a)
        with lock:
            for n in list(s["open"]):
                if (d[2] - n - 1) & 255 < 128: del s["open"][n]
            if d[0] == 2 and d[1] in s["open"]: told.append("nack"); raw(bytes([0, d[1], s["expected"], 0x76]) + bytes(4) + s["open"][d[1]][0][4:])
            if d[0] != 0: continue
            new = d[1] == s["expected"]
            if new: s["expected"] = (s["expected"] + 1) & 255
            raw(bytes([1, d[1], s["expected"], 0x76]))
        if not new: continue
        m = d[4:]; code = m[4:8]
        if code == b"0008": threading.Thread(target=say, args=(b"0009", item("AllInfo", bytes(692))), daemon=True).start()
        elif code == b"0006":
            on = b"Video1" in m; told.append("start" if on else "stop"); say(b"0007", item("Ret", "1")); s["video"] = on
        elif code == b"0015": threading.Thread(target=say, args=(b"0016", item("Video", "0")), daemon=True).start()

# ---------------------------------------------------------------- Ambarella
def ambarella(sk):
    token, on, decoder, text = 0, False, json.JSONDecoder(), ""
    while True:
        b = sk.recv(4096)
        if not b: return
        text += b.decode()
        while text:
            try: o, n = decoder.raw_decode(text)
            except ValueError: break
            text = text[n:]; i = o["msg_id"]; r = {"rval": 0, "msg_id": i}; extra = b""
            if i == 257: token = 5; r["param"] = token
            elif o["token"] != token or not token: r["rval"] = -4
            elif i == 13: r.update(type="battery", param="45")
            elif i == 11: r.update(brand="SJCAM", model="SJ8 {Sim}")
            elif i == 514 and not on: r["rval"] = -14
            elif i in (513, 514): on = i == 513
            if i not in (13,): STATE["ambarella"].append(str(i) + (" " + o["param"] if isinstance(o.get("param"), str) else ""))
            if i == 769: extra = b'{"msg_id":7,"type":"photo_taken","param":"/tmp/SD0/a.jpg"}'
            # An event in front, everything in one go.
            sk.sendall(b'{ "msg_id": 7, "type": "vf_start" }' + json.dumps(r).encode() + extra)

# ---------------------------------------------------------------- over HTTP
class Quiet(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def reply(self, body, kind="application/json", status=200, *more):
        self.send_response(status); self.send_header("Content-Type", kind); self.send_header("Content-Length", str(len(body)))
        for k, v in more: self.send_header(k, v)
        self.end_headers(); self.wfile.write(body)
    def endless(self, kind):
        self.send_response(200); self.send_header("Content-Type", kind); self.send_header("Connection", "close"); self.end_headers(); self.close_connection = True

def loudness(b): return sum(1 for x in b if x not in (0xFF, 0x7F, 0xD5, 0x55))

def doorbird(jpeg):
    class DoorBird(Quiet):
        def allowed(self):
            if self.headers.get("Authorization") == "Basic " + base64.b64encode(f"{USER}:{PASSWORD}".encode()).decode(): return True
            self.reply(b"", status=401); return False
        def do_GET(self):
            if not self.path.startswith("/bha-api/"): return self.reply(b"", "text/plain", 404)
            if not self.allowed(): return
            what = self.path[9:]
            if what == "info.cgi": return self.reply(json.dumps({"BHA": {"RETURNCODE": "1", "VERSION": [{"FIRMWARE": "000109", "DEVICE-TYPE": "DoorBird Sim"}]}}).encode())
            STATE["doorbird"].append(what)
            if what == "video.cgi":
                self.endless("multipart/x-mixed-replace; boundary=my-boundary"); n = 0
                while True:
                    f = jpeg(n); n += 1
                    self.wfile.write(b"--my-boundary\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(f) + f + b"\r\n"); time.sleep(0.1)
            if what == "audio-receive.cgi":
                self.endless("audio/basic")
                while True: self.wfile.write(b"\x20" * 400); time.sleep(0.05)
            if what == "monitor.cgi?ring=doorbell,motionsensor":
                self.endless("multipart/x-mixed-replace; boundary=--ioboundary"); state = "L"
                while True:
                    self.wfile.write(b"--ioboundary\r\nContent-Type: text/plain\r\n\r\ndoorbell:%s\r\n\r\n--ioboundary\r\nContent-Type: text/plain\r\n\r\nmotionsensor:L\r\n\r\n" % state.encode()); state = "H" if state == "L" else "L"; time.sleep(0.5)
            self.reply(b'{"BHA":{"RETURNCODE":"1"}}')
        def do_POST(self):
            if self.path != f"/bha-api/audio-transmit.cgi?http-user={USER}&http-password={PASSWORD}": return self.reply(b"", status=401)
            b = self.rfile.read(1280); STATE["doorbird"].append("heard %d" % loudness(b)); self.close_connection = True
    return DoorBird

def bubble(jpeg, cameras=1):
    def packet(cmd, body): return b"\xaa" + struct.pack(">IBI", 5 + len(body), cmd, 1) + body
    def client(sk):
        head = b""
        while not head.endswith(b"\r\n\r\n"): head += exactly(sk, 1)
        path = head.split()[1].decode()
        m = re.match(r"/bubble/live\?ch=(\d)&stream=([01])$", path)
        if not m or int(m[1]) >= cameras: return sk.sendall(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
        sk.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: video/bubble\r\nContent-Length: -1\r\n\r\n")
        sk.sendall((b'<bubble version="1.0" vin="%d"><vin0 stream="2">\n<stream0 name="720p.264" size="320x176" x1="yes" />\n<stream1 name="360p.264" size="320x176" x1="yes" />\n<vin0>\n</bubble>' % cameras).ljust(1024, b"\0"))
        def read():
            h = exactly(sk, 1)
            while h == b"\0": h = exactly(sk, 1)
            size, cmd, _ = struct.unpack(">IBI", exactly(sk, 9)); return cmd, exactly(sk, size - 5)
        cmd, b = read()
        ok = cmd == 0 and b[8:28].rstrip(b"\0") == USER.encode() and b[28:48].rstrip(b"\0") == PASSWORD.encode()
        STATE["esee"].append("login " + ("ok" if ok else "refused"))
        sk.sendall(packet(0, struct.pack(">I", 40) + b"\3\0\0\0" + bytes([ok]) + bytes(35)))
        if not ok: return
        cmd, b = read(); STATE["esee"].append("stream %d" % struct.unpack_from("<I", b, 4)[0] + (" of %d" % struct.unpack_from("<I", b)[0] if cameras > 1 else "")); i = 0
        while cmd == 10:
            u = UNITS[i % len(UNITS)]; i += 1
            sk.sendall(packet(1, struct.pack(">IBB", len(u), 1 if is_key(u) else 2, 0) + u) + packet(1, struct.pack(">IBB", 836, 0, 0) + bytes(36) + b"\x20" * 800)); time.sleep(0.1)
    return client

def livestream(jpeg):
    def rtp(kind, i, body): b = struct.pack(">BBHII", 0x80, 0x80 | kind, i & 65535, i * 100000, 1) + body; return b"$\0\0\0" + struct.pack(">I", len(b)) + b
    def client(sk):
        head = b""
        while not head.endswith(b"\r\n\r\n"): head += exactly(sk, 1)
        path = head.split()[1]
        if path not in (b"/livestream/11", b"/livestream/12"): return sk.sendall(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
        sk.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n\r\nv=0\r\nm=video 96 H264/90000\r\na=x\r\nm=audio 97 G711/8000\r\n\r\n"); i = 0
        while True: sk.sendall(rtp(96, i, UNITS[i % len(UNITS)]) + rtp(97, i, b"\x20" * 800)); i += 1; time.sleep(0.1)
    return client

SONY = {"rec": False, "mode": "movie", "movie": False, "event": 0}
def sony(jpeg):
    class Sony(Quiet):
        def do_GET(self):
            if self.path != "/liveview": return self.reply(b"", status=404)
            self.endless("application/octet-stream"); n = 0
            while True:
                f = jpeg(n); n += 1; pad = -len(f) % 4
                def part(kind, body, pad): return struct.pack(">BBHI", 0xFF, kind, n & 65535, n * 100) + b"\x24\x35\x68\x79" + len(body).to_bytes(3, "big") + bytes([pad]) + bytes(120) + body + bytes(pad)
                self.wfile.write(part(2, bytes(16), 0) + part(1, f, pad)); time.sleep(0.1)
        def do_POST(self):
            o = json.loads(self.rfile.read(int(self.headers["Content-Length"]))); m, s = o["method"], SONY
            if self.path != "/sony/camera" or o["version"] not in (("1.0", "1.2") if m == "getEvent" else ("1.0",)): return self.reply(b'{"error":[14,"Unsupported Version"],"id":1}')
            if m not in ("getAvailableApiList", "getEvent"): STATE["sony"].append(m + "".join(" %s" % p for p in o["params"]))
            can = ["getAvailableApiList", "startRecMode", "getEvent"] + (["startLiveview", "stopLiveview", "setShootMode"] + (["startMovieRec", "stopMovieRec"] if s["mode"] == "movie" else ["actTakePicture"]) if s["rec"] else [])
            if m not in can and m != "awaitTakePicture": return self.reply(b'{"error":[1,"Not Available Now"],"id":1}')
            r = [0]
            if m == "getAvailableApiList": r = [can]
            elif m == "startRecMode": s["rec"] = True
            elif m == "startLiveview": r = ["http://127.0.0.1:8098/liveview"]
            elif m == "setShootMode": s["mode"] = o["params"][0]
            elif m == "actTakePicture": return self.reply(b'{"error":[40403,"Still Capturing Not Finished"],"id":1}')
            elif m == "awaitTakePicture": r = [["http://127.0.0.1:8098/a.jpg"]]
            elif m in ("startMovieRec", "stopMovieRec"): s["movie"] = m[2:4] == "ar"
            elif m == "getEvent": r = [{"type": "availableApiList", "names": can}, {"type": "cameraStatus", "cameraStatus": "MovieRecording" if s["movie"] else "IDLE"}, None, [], {"type": "shootMode", "currentShootMode": s["mode"]}, {"type": "batteryInfo", "batteryInfo": [{"batteryID": "externalBattery1", "levelNumer": -1, "levelDenom": -1}, {"batteryID": "NP-Sim", "levelNumer": 3, "levelDenom": 4}]}]
            self.reply(json.dumps({"result": r, "id": 1}).encode())
    return Sony

def recorder(jpeg):
    """Hikvision DVR: sockets 1, 2 and 3 (3 is empty), IP cameras 17 and 18 (18 is off). Counts requests with a wrong or a Basic login."""
    wired = "".join('<VideoInputChannel version="2.0"><id>%d</id><inputPort>%d</inputPort><videoInputEnabled>true</videoInputEnabled><name>%s</name><resDesc>%s</resDesc></VideoInputChannel>' % (i, i, n, r) for i, n, r in ((1, "Gate &amp; yard", "1080P25"), (2, "Stairs", "720P25"), (3, "Camera 03", "NO VIDEO")))
    pages = {
        "/ISAPI/System/deviceInfo": '<DeviceInfo version="2.0"><deviceName>DVR</deviceName><model>iDS-7116HQHI-M1/S</model></DeviceInfo>',
        "/ISAPI/Security/adminAccesses": "<AdminAccessProtocolList><AdminAccessProtocol><id>1</id><protocol>HTTP</protocol><portNo>80</portNo></AdminAccessProtocol><AdminAccessProtocol><id>4</id><protocol>RTSP</protocol><portNo>8104</portNo></AdminAccessProtocol></AdminAccessProtocolList>",
        "/ISAPI/System/Video/inputs/channels": '<VideoInputChannelList version="2.0">' + wired + "</VideoInputChannelList>",
        "/ISAPI/ContentMgmt/InputProxy/channels": "<InputProxyChannelList><InputProxyChannel><id>17</id><name>Garage</name></InputProxyChannel><InputProxyChannel><id>18</id><name>Roof</name></InputProxyChannel></InputProxyChannelList>",
        "/ISAPI/ContentMgmt/InputProxy/channels/status": "<InputProxyChannelStatusList><InputProxyChannelStatus><id>17</id><online>true</online></InputProxyChannelStatus><InputProxyChannelStatus><id>18</id><online>false</online></InputProxyChannelStatus></InputProxyChannelStatusList>",
    }
    motion = {"xml": '<MotionDetection version="2.0"><enabled>false</enabled><MotionDetectionLayout><sensitivityLevel>40</sensitivityLevel><layout><gridMap>fffffc</gridMap></layout></MotionDetectionLayout></MotionDetection>'}
    pages["/ISAPI/ContentMgmt/Storage"] = "<storage><hddList><hdd><id>1</id><hddName>hdda</hddName><status>ok</status><capacity>1907729</capacity><freeSpace>0</freeSpace></hdd></hddList></storage>"
    def alarm(field, c, kind, state="active"): return ('--boundary\r\nContent-Type: application/xml; charset="UTF-8"\r\nContent-Length: 1\r\n\r\n<EventNotificationAlert version="2.0"><%s>%d</%s><eventType>%s</eventType><eventState>%s</eventState></EventNotificationAlert>\r\n' % (field, c, field, kind, state)).encode()
    def search(body):
        """Two pages: the night by the clock, reaching in from the day before, and two times motion."""
        t = lambda tag: re.search("<%s>([^<]*)</%s>" % (tag, tag), body)[1]
        day, page = t("startTime")[:10], int(t("searchResultPostion")); before = (datetime.date.fromisoformat(day) - datetime.timedelta(1)).isoformat()
        item = lambda a, b, kind: "<searchMatchItem><sourceID>{0}</sourceID><trackID>%s</trackID><timeSpan><startTime>%sZ</startTime><endTime>%sZ</endTime></timeSpan><metadataMatches><metadataDescriptor>recordType.meta.hikvision.com/%s</metadataDescriptor></metadataMatches></searchMatchItem>" % (t("trackID"), a, b, kind)
        items = [item(before + "T22:00:00", day + "T06:30:00", "timing"), item(day + "T09:15:10", day + "T09:16:00", "motion")] if page == 0 else [item(day + "T18:40:00", day + "T18:42:30", "motion")]
        return "<CMSearchResult><responseStatus>true</responseStatus><responseStatusStrg>%s</responseStatusStrg><numOfMatches>%d</numOfMatches><matchList>%s</matchList></CMSearchResult>" % ("MORE" if page == 0 else "OK", len(items), "".join(items))
    pictures = ("/ISAPI/Streaming/channels/101/picture", "/ISAPI/Streaming/channels/201/picture", "/ISAPI/ContentMgmt/StreamingProxy/channels/1701/picture")
    class Recorder(hikvision(jpeg)):
        def hangs_up(self, body):
            """Strict: gets something to read before it knows who writes, and is gone without a word."""
            if body and not self.headers.get("Authorization"): self.close_connection = True; return True
        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"])).decode()
            if self.path != "/ISAPI/ContentMgmt/search": return self.reply(b"", status=401)
            if self.hangs_up(body): return
            if self.allowed():
                x = search(body).encode(); self.send_response(200); self.send_header("Transfer-Encoding", "chunked"); self.end_headers()
                for c in (x[:300], x[300:]): self.wfile.write(b"%x\r\n" % len(c) + c + b"\r\n")
                self.wfile.write(b"0\r\n\r\n")
        def do_PUT(self):
            body = self.rfile.read(int(self.headers["Content-Length"])).decode()
            if self.hangs_up(body): return
            if not self.allowed(): return
            if self.path == "/ISAPI/System/Video/inputs/channels/1/motionDetection": motion["xml"] = body
            elif self.path != "/ISAPI/System/reboot": return self.reply(b"", status=404)
            STATE["recorder"].append("PUT " + self.path); self.reply(b"<ResponseStatus><statusCode>1</statusCode></ResponseStatus>", "application/xml")
        def do_GET(self):
            if not self.path.startswith("/ISAPI/"): return self.reply(b"", "text/html", 404)
            if self.headers.get("Authorization", "").startswith("Basic"): STATE["recorder"].append("basic")
            if not self.allowed():
                if self.headers.get("Authorization"): STATE["recorder"].append("wrong")
                return
            if self.path in pictures: STATE["recorder"].append(self.path); return self.reply(jpeg(int(time.time() * 5)), "image/jpeg")
            if self.path == "/ISAPI/System/Video/inputs/channels/1/motionDetection": return self.reply(motion["xml"].encode(), "application/xml")
            if self.path == "/ISAPI/Event/notification/alertStream":
                self.endless("multipart/mixed; boundary=boundary")
                while True: self.wfile.write(alarm("channelID", 1, "videoloss", "inactive") + alarm("channelID", 2, "VMD") + alarm("dynChannelID", 17, "linedetection")); time.sleep(0.5)
            if self.path in pages: return self.reply(('<?xml version="1.0" encoding="UTF-8"?>' + pages[self.path]).encode(), "application/xml")
            self.reply(b"", status=404)
    return Recorder

def dahua(jpeg):
    """Dahua recorder: four sockets, the third without a camera."""
    pages = {
        "/cgi-bin/magicBox.cgi?action=getDeviceType": "type=XVR5116HS\r\n",
        "/cgi-bin/configManager.cgi?action=getConfig&name=ChannelTitle": "".join("table.ChannelTitle[%d].Name=%s\r\n" % x for x in enumerate(("Front door", "Kitchen", "CAM3", ""))),
        "/cgi-bin/eventManager.cgi?action=getEventIndexes&code=VideoLoss": "channels[0]=2\r\n",
    }
    pages["/cgi-bin/storageDevice.cgi?action=getDeviceAllInfo"] = "list.info[0].Detail[0].IsError=false\r\nlist.info[0].Detail[0].TotalBytes=1099511627776.0\r\nlist.info[0].State=Success\r\n"
    state = {"motion": False, "page": 0, "day": ""}
    class Dahua(hikvision(jpeg)):
        realm = "Login to 4K0123SIM"
        def do_GET(self):
            if not self.path.startswith("/cgi-bin/"): return self.reply(b"", "text/html", 404)
            if not self.allowed():
                if self.headers.get("Authorization"): STATE["dahua"].append("wrong")
                return
            if self.path in pages: return self.reply(pages[self.path].encode(), "text/plain")
            what = urllib.parse.unquote(self.path.split("action=", 1)[-1]); say = lambda t: self.reply((t + "\r\n").encode(), "text/plain")
            if self.path.startswith("/cgi-bin/mediaFileFind.cgi"):
                STATE["dahua"].append(what)
                if what == "factory.create": return say("result=08137")
                if what.startswith("findFile&object=08137&condition.Channel=1&"): state.update(page=0, day=re.search(r"StartTime=(\S+)", what)[1]); return say("OK")
                if what == "findNextFile&object=08137&count=100":
                    state["page"] += 1
                    if state["page"] > 2: return say("found=0")
                    h, kind = (8, "Timing") if state["page"] == 1 else (12, "Event")
                    return say("found=1\r\nitems[0].Channel=1\r\nitems[0].StartTime=%s %02d:00:00\r\nitems[0].EndTime=%s %02d:30:00\r\nitems[0].Flags[0]=%s\r\nitems[0].Type=dav" % (state["day"], h, state["day"], h, kind))
                if what in ("close&object=08137", "destroy&object=08137"): return say("OK")
            if what == "getConfig&name=MotionDetect": return say("table.MotionDetect[0].Enable=%s\r\ntable.MotionDetect[1].Enable=true" % str(state["motion"]).lower())
            if what.startswith("setConfig&MotionDetect[0].Enable="): state["motion"] = what.endswith("true"); return say("OK")
            if what == "attach&codes=[All]&heartbeat=5":
                self.endless("multipart/x-mixed-replace; boundary=myboundary")
                while True:
                    for e in ("NTPAdjustTime;action=Pulse;index=0", "VideoMotion;action=Start;index=1;data={\n \"Id\" : [ 0 ]\n}", "_DoTalkAction_;action=Pulse;index=0;data={\n \"Action\" : \"Invite\"\n}"): self.wfile.write(b"--myboundary\r\nContent-Type: text/plain\r\nContent-Length:9\r\n\r\nCode=" + e.encode() + b"\r\n\r\n")
                    time.sleep(0.5)
            if re.match(r"/cgi-bin/snapshot\.cgi\?channel=[124]$", self.path): return self.reply(jpeg(int(time.time() * 5)), "image/jpeg")
            self.reply(b"Error", status=400)
    return Dahua

def recorder_video(sk):
    """The Hikvision recorder's RTSP, over the one connection: the same film for every camera and every recording. Those of camera 2 are over after a second."""
    f, md, lock, going = sk.makefile("rb"), lambda t: hashlib.md5(t.encode()).hexdigest(), threading.Lock(), threading.Event()
    nals = lambda u: [n for n in re.split(rb"\x00\x00\x00\x01|\x00\x00\x01", u) if n]
    sets = ",".join(base64.b64encode(n).decode() for n in nals(UNITS[0]) if n[0] & 31 in (7, 8))
    sdp = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=Media\r\nt=0 0\r\na=control:*\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;sprop-parameter-sets=%s\r\na=control:trackID=1\r\n" % sets
    # As a real one describes a recording: by the clock, without the parameters of the picture.
    tape = "v=0\r\no=- 1109162014219182 0 IN IP4 0.0.0.0\r\ns=HIK Media Server V4.32.110\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\nb=AS:4106\r\na=range:clock=20260301T091510Z-20260301T184230Z\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 profile-level-id=4D0014;packetization-mode=0\r\na=control:trackID=video\r\nb=AS:4096\r\nm=audio 0 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=control:trackID=audio\r\nb=AS:10\r\na=appversion:1.0\r\n"
    def play(recorded, short):
        seq, i, t0 = 0, 0, time.time()
        while not going.is_set():
            unit = nals(UNITS[i % len(UNITS)]); packets = []
            for k, n in enumerate(unit):
                last = k == len(unit) - 1 or recorded and n[0] & 31 in (7, 8)
                if len(n) <= 1400: packets.append((n, last)); continue
                cut = [n[a:a + 1398] for a in range(1, len(n), 1398)]
                packets += [(bytes([n[0] & 0xE0 | 28, n[0] & 31 | (0x80 if j == 0 else 0) | (0x40 if j == len(cut) - 1 else 0)]) + c, last and j == len(cut) - 1) for j, c in enumerate(cut)]
            for data, end in packets:
                rtp = struct.pack(">BBHII", 0x80, 96 | (0x80 if end else 0), seq & 0xFFFF, i * 4500 & 0xFFFFFFFF, 7) + data; seq += 1
                try:
                    with lock: sk.sendall(b"$\0" + struct.pack(">H", len(rtp)) + rtp)
                    if recorded and end:
                        with lock: sk.sendall(b"$\2" + struct.pack(">HBBHII", 412, 0x80, 0x80, i & 0xFFFF, i * 400, 8) + b"\x80" * 400)
                except OSError: return
            if short and i == 25:
                with lock: sk.sendall(b"$\1" + struct.pack(">HBBHIIIIIIBBHI", 36, 0x80, 200, 6, 7, 0, 0, 0, 0, 0, 0x81, 203, 1, 7)); return
            i += 1; time.sleep(max(0, t0 + i / 20 - time.time()))
    try:
        while first := f.read(1):
            if first == b"$": f.read(struct.unpack(">xH", f.read(3))[0]); continue
            line = first + f.readline()
            if not line.strip(): continue
            method, url, _ = line.decode().split(); h = {}
            while (l := f.readline().decode().strip()): k, v = l.split(":", 1); h[k.lower()] = v.strip()
            a = dict(re.findall(r'(\w+)="?([^",]+)"?', h.get("authorization", ""))); status, extra, body = "200 OK", "", ""
            if method == "OPTIONS": extra = "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n"
            elif a.get("response") != md(":".join([md(f"{USER}:DVR:{PASSWORD}"), "n0nce", md(f"{method}:{a.get('uri')}")])): status, extra = "401 Unauthorized", 'WWW-Authenticate: Digest realm="DVR", nonce="n0nce"\r\n'
            elif method == "DESCRIBE": STATE["recorder"].append("video " + url.split("8104", 1)[-1]); extra, body = "Content-Type: application/sdp\r\n", tape if "/tracks/" in url else sdp
            elif method == "SETUP": extra = "Session: 1;timeout=60\r\nTransport: RTP/AVP/TCP;unicast;interleaved=%s\r\n" % ("2-3" if "trackID=audio" in url else "0-1")
            elif method == "PLAY": extra = "Session: 1\r\nRange: %s\r\n" % ("clock=20260301T091510Z-" if "/tracks/" in url else "npt=0.000-")
            with lock: sk.sendall(f"RTSP/1.0 {status}\r\nCSeq: {h['cseq']}\r\n{extra}Content-Length: {len(body)}\r\n\r\n{body}".encode())
            if method == "PLAY" and status == "200 OK": threading.Thread(target=play, args=("/tracks/" in url, "/tracks/201" in url), daemon=True).start()
            if method == "TEARDOWN": return
    finally: going.set()

def rtsp_recorder(sk):
    """Uniview-like recorder that only has RTSP: cameras 1, 2 and 10. Answers DESCRIBE, with a Digest login."""
    f, md = sk.makefile("rb"), lambda t: hashlib.md5(t.encode()).hexdigest()
    while True:
        line = f.readline().decode()
        if not line: return
        method, url, _ = line.split(); h = {}
        while (l := f.readline().decode().strip()): k, v = l.split(":", 1); h[k.lower()] = v.strip()
        a = dict(re.findall(r'(\w+)="?([^",]+)"?', h.get("authorization", ""))); body = ""
        good = a.get("response") == md(":".join([md(f"{USER}:NVR:{PASSWORD}"), "n0nce", md(f"DESCRIBE:{url}")]))
        if not good:
            status, extra = "401 Unauthorized", 'WWW-Authenticate: Digest realm="NVR", nonce="n0nce"\r\n'
            if a: STATE["rtsp_recorder"].append("wrong")
        elif re.search(r"/unicast/c(1|2|10)/s0/live$", url): status, extra, body = "200 OK", "Content-Type: application/sdp\r\n", "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"
        else: status, extra = "404 Not Found", ""
        sk.sendall(f"RTSP/1.0 {status}\r\nCSeq: {h['cseq']}\r\n{extra}Content-Length: {len(body)}\r\n\r\n{body}".encode())

def hikvision(jpeg):
    base = "/ISAPI/System/TwoWayAudio/channels"
    class Hikvision(Quiet):
        opened, realm = False, "SimCam"
        def allowed(self):
            h = self.headers.get("Authorization", ""); f = dict(re.findall(r'(\w+)="?([^",]+)"?', h)); md = lambda t: hashlib.md5(t.encode()).hexdigest()
            if h.startswith("Digest") and f.get("uri") == self.path and f.get("response") == md(":".join([md(f"{USER}:{self.realm}:{PASSWORD}"), f["nonce"], f["nc"], f["cnonce"], "auth", md(self.command + ":" + self.path)])): return True
            self.reply(b"", "text/plain", 401, ("WWW-Authenticate", 'Digest realm="%s", qop="auth", nonce="%x"' % (self.realm, int(time.time()))), ("WWW-Authenticate", 'Basic realm="%s"' % self.realm)); return False
        def do_GET(self):
            if not self.allowed(): return   # whatever is asked for, like a router
            if self.path not in (base, "/snapshot.jpg"): return self.reply(b"", "text/plain", 404)
            if self.path == base: self.reply(b'<?xml version="1.0"?><TwoWayAudioChannelList version="2.0"><TwoWayAudioChannel version="2.0">\n<id>1</id><enabled>true</enabled><audioCompressionType>G.711ulaw</audioCompressionType></TwoWayAudioChannel></TwoWayAudioChannelList>', "application/xml")
            else: self.reply(jpeg(int(time.time() * 5)), "image/jpeg")
        def do_PUT(self):
            if not self.allowed(): return
            what = self.path[len(base):]; H = Hikvision
            STATE["hikvision"].append(what)
            if what == "/1/open" and not H.opened or what == "/1/close": H.opened = what == "/1/open"; return self.reply(b"<ok/>", "application/xml")
            if what == "/1/audioData" and H.opened and self.headers["Content-Length"] == "0":
                self.endless("application/octet-stream"); self.wfile.flush(); return STATE["hikvision"].append("heard %d" % loudness(self.rfile.read(1280)))
            self.reply(b"", status=403)
    return Hikvision

# ---------------------------------------------------------------- HTC RE: five connections (commands, answers, events, files, thumbnails); its picture is the Z-IoT one on 7072
RE_PORT = 9100
class Re:
    lines, one = {}, threading.Lock()
    files = {0x101: ("100MEDIA", "RE_0001.JPG", 0, 0x5A21, 0x6000), 0x102: ("100MEDIA", "RE_0002.MP4", 3, 0x5A22, 0x5000), 0x103: ("100MEDIA", "RE_0003.JPG", 0, 0x5A22, 0x7000)}
    values = {103: 4, 335: 2, 329: 0, 244: 0, 210: 1}
    doing, mode, viewing = 0, 1, False
RE_VIDEO = bytes(i * 7 & 255 for i in range(5000))

def re_line(n):
    return lambda sk: (Re.lines.__setitem__(n, sk), re_commands(sk) if n == 0 else sk.recv(1))

def re_commands(sk):
    said = STATE["htcre"]
    def send(line, cmd, no, body, flags=0): Re.lines[line].sendall(struct.pack("<IIII", cmd, 16 + len(body), no, flags) + body)
    def pieces(line, cmd, no, data):
        data = b"\0" + data
        for at in range(0, len(data), 2000):
            part = data[at:at + 2000]
            send(line, cmd, no, struct.pack("<II", at, len(part)) + part, 0x02000000 if at + 2000 < len(data) else 0x01000000)
    while True:
        cmd, size, no, _ = struct.unpack("<IIII", exactly(sk, 16)); body = exactly(sk, size - 16)
        said.append(("%d %s" % (cmd, body.hex())).strip()); ok = lambda b=b"": send(1, cmd, no, b"\0" + b); no_ = lambda code: send(1, cmd, no, bytes([code]))
        # A real one does not answer to settings and files while it sends the live picture.
        if Re.viewing and (cmd in Re.values or cmd - 1 in Re.values or cmd in (327, 328, 401, 402, 404, 405, 408)): said.append("stuck"); continue
        if cmd == 130 and Re.doing == 1: said.append("stuck"); continue
        if cmd == 131: Re.viewing = False
        if cmd == 130: Re.viewing = True
        if cmd == 501:
            Re.viewing = False
            if body != bytes.fromhex("8793828682808f8f86948883f0f1f2f301000000"): return
            ok(bytes.fromhex("222d35262c25342428362a25f3f2f1f0") + struct.pack("<IIIB", 1, 7600, 100, 7))
        elif cmd == 222: ok() if Re.mode != body[0] else no_(28); Re.mode = body[0]
        elif cmd == 231: ok(b"\xff\x4e" if Re.doing else b"\x4f")
        elif cmd == 201: ok(bytes([Re.doing]) + struct.pack("<I", 0))
        elif cmd in Re.values: no_(7) if cmd == 329 else ok(bytes([Re.values[cmd]]))
        elif cmd - 1 in Re.values: Re.values[cmd - 1] = body[0]; ok()
        elif cmd in (106, 327): Re.doing = 2 if cmd == 106 else 1; ok()
        elif cmd in (107, 328): Re.doing = 0; ok()
        elif cmd == 213: ok(struct.pack("<BIBIQQ", 0, 900, 3, 60, 5 << 30, 8 << 30))
        elif cmd in (311, 261, 234, 233, 235, 131): ok()
        elif cmd == 130:
            ok(b"rtsp://192.168.49.77:7072/webcam\0"); Re.lines[2].sendall(struct.pack("<III", 0x4012, 12, 1))
        elif cmd == 401: ok(b"".join(struct.pack("<IHHB", h, t, d, k) for h, (_, _, k, d, t) in Re.files.items()))
        elif cmd == 404:
            h = struct.unpack("<I", body)[0]; f = Re.files[h]
            ok(struct.pack("<I9s13sB20sII17x", h, f[0].encode(), f[1].encode(), f[2], b"", len(RE_VIDEO) if f[2] else 300, 3))
        elif cmd == 408: Re.files.pop(struct.unpack("<I", body[:4])[0]); ok()
        elif cmd == 405: pieces(3, cmd, no, RE_VIDEO) if Re.files[struct.unpack("<I", body[:4])[0]][2] else send(3, cmd, no, b"\0" + bytes(300))
        elif cmd == 402: pieces(4, cmd, no, Re.jpeg(3))
        else: no_(7)

class Router(Quiet):
    """No camera: sends the same picture for every address, as some routers and TVs do. Placeholder: the same with a real JPEG."""
    def do_GET(self): self.reply(base64.b64decode("R0lGODlhAQABAAAAACw="), "image/gif")
    def do_POST(self): self.reply(b"<html></html>", "text/html")

def start(jpeg):
    Re.jpeg = staticmethod(jpeg)
    for n in range(5): serve_tcp("htc re %d" % n, RE_PORT + n, re_line(n))
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 8094), Router).serve_forever, daemon=True).start()
    class Placeholder(Quiet):
        def do_GET(self): self.reply(jpeg(0), "image/jpeg")
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 8088), Placeholder).serve_forever, daemon=True).start()
    udp("second eteq", 1000, lambda sk: eteq(sk, []), "127.0.0.2")   # for the test in core, which may run beside the others: it serves one client
    for name, port, run in (("wifiview", 8032, wifiview(jpeg)), ("depstech", 8030, depstech(jpeg)), ("ne7", 44506, ne7(jpeg)), ("ne3", 8800, ne3(jpeg)), ("earvision", 61501, earvision(jpeg)), ("earvision control", 61500, earvision_control),
                            ("soulear", 10005, soulear), ("soulear video", 10006, soulear_video(jpeg)), ("joyhonest", 20000, joyhonest(jpeg)), ("eteq", 1000, eteq)): udp(name, port, run)
    for name, port, client in (("borescope", 7060, borescope(jpeg)), ("ambarella", 7878, ambarella), ("bubble", 8096, bubble(jpeg)), ("livestream", 8097, livestream(jpeg)), ("bubble recorder", 8102, bubble(jpeg, 2)), ("rtsp recorder", 8103, rtsp_recorder), ("recorder video", 8104, recorder_video), ("xmeye recorder", 34568, dvrip), ("reolink recorder", 9001, reolink)): serve_tcp(name, port, client)
    for name, port, handler in (("doorbird", 8095, doorbird), ("sony", 8098, sony), ("hikvision", 8099, hikvision), ("recorder", 8100, recorder), ("dahua", 8101, dahua)):
        try: threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", port), handler(jpeg)).serve_forever, daemon=True).start()
        except OSError as e: print(name, "sim disabled:", e, flush=True)
