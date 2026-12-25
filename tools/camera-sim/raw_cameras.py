"""Cameras with protocols of their own, for fake_cameras.py. All bind 127.0.0.1.

  - PPPP mini camera, UDP :32108 (XOR-coded, JSON commands) and :32109 (plain, binary commands): login, JPEG video, battery, light, turning.
  - Jieli chip, TCP :3334, JPEG pieces to UDP :2224 of the client.
  - XMEye / iCSee (DVRIP), TCP :34567, admin / cam123, H.264 and G.711.
  - Reolink, TCP :9000, admin / cam123, H.264. Commands after the login are AES-coded, which it cannot read: it only notes their numbers.
  - GoPro HERO7-like on HTTP :8093 (files on the same port), preview to whoever sends keep-alives to UDP :8554.
  GET http://127.0.0.1:8093/sim/state reports what they were told.
"""
import hashlib, json, os, re, socket, struct, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
H264 = open(os.path.join(HERE, "sample.h264"), "rb").read()
TS = open(os.path.join(HERE, "sample.ts"), "rb").read()
PASSWORD = "cam123"
STATE = {"pppp": [], "jieli": [], "dvrip": [], "reolink": [], "gopro": []}

# Whole pictures: a new one begins with SPS (key picture) or a slice right after a slice.
def access_units(data):
    starts = [m.start() for m in re.finditer(rb"\x00\x00\x00\x01|(?<!\x00)\x00\x00\x01", data)] + [len(data)]
    out, unit, sliced = [], b"", False
    for a, b in zip(starts, starts[1:]):
        nal = data[a:b]; kind = nal[4 if nal[2] == 0 else 3] & 31
        if sliced and kind in (1, 5, 6, 7): out.append(unit); unit, sliced = b"", False
        unit += nal; sliced = sliced or kind in (1, 5)
    return out + [unit]
UNITS = access_units(H264)
def is_key(u): return u[4] & 31 == 7

def serve_tcp(name, port, client):
    def run():
        try:
            srv = socket.create_server(("127.0.0.1", port)); print(name, "sim on", port, flush=True)
            while True:
                sk, _ = srv.accept()
                threading.Thread(target=guarded, args=(client, sk), daemon=True).start()
        except OSError as e: print(name, "sim on", port, "disabled:", e, flush=True)
    threading.Thread(target=run, daemon=True).start()

def guarded(client, sk):
    try: client(sk)
    except (OSError, EOFError, ValueError): pass
    finally: sk.close()

def exactly(sk, n):
    b = b""
    while len(b) < n:
        c = sk.recv(n - len(b))
        if not c: raise EOFError
        b += c
    return b

# ---------------------------------------------------------------- PPPP
KEY = (0x69, 0x97, 0xCC, 0x19)
TABLE = bytes.fromhex(
    "7c9ce84a13dedcb22f2123e4307b3d8cbc0b270c3cf79ae7087196009785efc11fc4dba1c2ebd901faba3b05b81587832872d18b5ad6da9358feaacc6e1bf0a3"
    "88ab43c00db545384f502266207f075b14981d9ba72ab9a8cbf1fc4947063eb10e043a945eee541134dd4df9ecc7c9e3781a6f706ba4bda95dd5f8e5bb26af42"
    "37d8e1020aae5f1cc573094e6924906d12b319ad748a2940f52dbea559e0f479d24bce8982488425c6912ba2fb8fe9a6b09e3f65f603312eac0f952c5ced39b7"
    "336c567eb4a0fd7a815351868d9f77ff6a80dfe2bf10d775645776f355cdd0c818e6364162cf99f2324c67606192cad3ea637d16b68ed46835c3529d46441e17")
def xor(data, encode):
    prev, out = 0, bytearray()
    for b in data:
        c = b ^ TABLE[(KEY[prev & 3] + prev) & 255]; out.append(c); prev = c if encode else b
    return bytes(out)
def swapped(d): return bytes(b ^ 1 for b in d)
DEVICE = b"SIMC" + struct.pack(">Q", 123456) + b"ABCDE\0\0\0"

def pppp(port, coded, jpeg):
    sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try: sk.bind(("127.0.0.1", port))
    except OSError as e: return print("pppp sim on", port, "disabled:", e, flush=True)
    print("pppp sim on", port, flush=True)
    s = {"to": None, "video": False, "n": 0, "v": 0, "light": 0, "seen": set()}
    def send(kind, body, to):
        p = b"\xf1" + bytes([kind]) + struct.pack(">H", len(body)) + body
        sk.sendto(xor(p, True) if coded else p, to)
    def data(channel, index, body, to): send(0xD0, b"\xd1" + bytes([channel]) + struct.pack(">H", index & 65535) + body, to)
    def reply(body, to): data(0, s["n"], body, to); s["n"] += 1
    def film():
        n = 0
        while True:
            time.sleep(0.1)
            if not (s["video"] and s["to"]): continue
            f = b"\x55\xaa\x15\xa8" + b"\x03" + bytes(27) + jpeg(n); n += 1
            for i in range(0, len(f), 1024): data(1, s["v"], f[i:i + 1024], s["to"]); s["v"] += 1
    threading.Thread(target=film, daemon=True).start()
    while True:
        raw, a = sk.recvfrom(4096)
        p = xor(raw, False) if coded else raw
        if len(p) < 4 or p[0] != 0xF1: continue   # the other dialect's search
        kind, body = p[1], p[4:]
        if kind == 0x30: send(0x41, DEVICE, a)
        elif kind == 0x41: s.update(to=a, video=False, seen=set(), n=0, v=65500); send(0x42, DEVICE, a)
        elif kind == 0xE0: send(0xE1, b"", a)
        elif kind == 0xF0: s["to"] = None; s["video"] = False
        elif kind == 0xD0 and body[1] == 0:
            send(0xD1, b"\xd1\0\0\1" + body[2:4], a)
            if body[2:4] in s["seen"]: continue
            s["seen"].add(body[2:4]); c = body[4:]
            if coded:
                o = json.loads(c[8:]); cmd = o["cmd"]; ok = o["user"] == "admin" and o["pwd"] == "6666"
                answer = {"cmd": cmd, "result": 0 if ok else -1}
                if cmd == 101: answer.update(batValue=76, lamp=s["light"], icut=0)
                if ok and cmd == 111: s["video"] = o["video"] == 1
                if ok and cmd == 102 and "lamp" in o: s["light"] = o["lamp"]
                if cmd in (102, 128, 304): STATE["pppp"].append({k: v for k, v in o.items() if k not in ("user", "pwd", "devmac", "pro")})
                j = json.dumps(answer).encode(); reply(bytes.fromhex("060aa080") + struct.pack("<I", len(j)) + j, a)
            else:
                cmd = struct.unpack("<H", c[2:4])[0]; ticket = c[8:12]
                pay = swapped(c[12:]); pay = pay[-4:] + pay[:-4]
                def binary(code, d): d = swapped(d); return b"\x11\x0a" + struct.pack("<HHH", code, len(d) + 4, 0) + bytes(4) + d[4:] + d[:4]
                if cmd == 0x1020: reply(binary(0x1120, bytes(4) + b"TICK"), a); STATE["pppp"].append("login " + pay[:32].rstrip(b"\0").decode())
                elif ticket != b"TICK": STATE["pppp"].append("bad ticket")
                elif cmd == 0x3010: s["video"] = True
                elif cmd == 0x3011: s["video"] = False
                elif cmd == 0x1008: reply(binary(0x1108, bytes(4) + struct.pack("<I", 3775) + bytes(8)), a)
                else: STATE["pppp"].append("0x%x" % cmd)

# ---------------------------------------------------------------- Jieli
def ctp(topic, params=None):
    j = json.dumps({"errno": 0, "op": "NOTIFY", "param": params or {}}).encode()
    return b"CTP:" + struct.pack("<H", len(topic)) + topic.encode() + struct.pack("<I", len(j)) + j

def jieli(jpeg):
    def client(sk):
        live = {"on": False}; host = sk.getpeername()[0]
        def film():
            out = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); n = 0
            while live["on"]:
                f = jpeg(n); n += 1
                for i in range(0, len(f), 1400):
                    part = f[i:i + 1400]
                    out.sendto(struct.pack("<BBHIIII", 2, 0, len(part), n, len(f), i, n * 100) + part, (host, 2224))
                time.sleep(0.1)
        try:
            while True:
                head = exactly(sk, 6)
                if head[:4] != b"CTP:": return
                topic = exactly(sk, struct.unpack("<H", head[4:])[0]).decode()
                exactly(sk, struct.unpack("<I", exactly(sk, 4))[0])
                if topic != "CTP_KEEP_ALIVE": STATE["jieli"].append(topic)
                if topic == "APP_ACCESS": sk.sendall(ctp("KEEP_ALIVE_INTERVAL", {"timeout": "8000"}) + ctp("VIDEO_PARAM", {"w": "320", "h": "180", "fps": "10"}))
                elif topic == "CTP_KEEP_ALIVE": sk.sendall(ctp(topic))
                elif topic == "OPEN_RT_STREAM": live["on"] = True; sk.sendall(ctp(topic, {"format": "0"})); threading.Thread(target=film, daemon=True).start()
                elif topic == "CLOSE_RT_STREAM": live["on"] = False
        finally: live["on"] = False
    return client

# ---------------------------------------------------------------- DVRIP
def sofia(password):
    h = hashlib.md5(password.encode()).digest(); letters = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    return "".join(letters[(h[2 * i] + h[2 * i + 1]) % 62] for i in range(8))

def dvrip(sk):
    many = sk.getsockname()[1] != 34567   # a recorder with three cameras
    lock, live, logged = threading.Lock(), {"on": True}, False
    def send(cmd, body):
        with lock: sk.sendall(b"\xff\1\0\0" + struct.pack("<II", 0x2A, 0) + b"\0\0" + struct.pack("<HI", cmd, len(body)) + body)
    def film():
        i = 0
        while live["on"]:
            u = UNITS[i % len(UNITS)]; i += 1
            head = b"\0\0\1\xfc" + bytes([2, 10, 320 // 8, 176 // 8]) + struct.pack("<II", 0, len(u)) if is_key(u) else b"\0\0\1\xfd" + struct.pack("<I", len(u))
            sound = b"\0\0\1\xfa" + bytes([14, 2]) + struct.pack("<H", 800) + b"\xd5" * 800
            f = head + u + sound
            for at in range(0, len(f), 8192): send(1412, f[at:at + 8192])
            time.sleep(0.1)
    try:
        while True:
            h = exactly(sk, 20); cmd, size = struct.unpack("<HI", h[14:]); o = json.loads(exactly(sk, size).rstrip(b"\n\0"))
            if cmd == 1000:
                logged = o["UserName"] == "admin" and o["PassWord"] == sofia(PASSWORD)
                STATE["dvrip"].append("login " + ("ok" if logged else "refused"))
                send(1001, json.dumps({"Ret": 100 if logged else 203, "SessionID": "0x0000002A", "AliveInterval": 20, "ChannelNum": 3 if many else 1}).encode() + b"\n\0")
            elif not logged or o["SessionID"] != "0x0000002A": return
            elif cmd == 1413: STATE["dvrip"].append(o["OPMonitor"]["Parameter"]["StreamType"] + (" %d" % o["OPMonitor"]["Parameter"]["Channel"] if many else "")); send(1414, b'{"Ret":100}\n\0')
            elif cmd == 1048: send(1049, json.dumps({"Name": "ChannelTitle", "ChannelTitle": ["Shop", "", "Store"], "Ret": 100}).encode() + b"\n\0")
            elif cmd == 1410: threading.Thread(target=guarded, args=(lambda _: film(), sk), daemon=True).start()
            elif cmd == 1400: STATE["dvrip"].append("%s %d" % (o["OPPTZControl"]["Command"], o["OPPTZControl"]["Parameter"]["Preset"])); send(1401, b'{"Ret":100}\n\0')
            else:
                send(cmd + 1, b'{"Ret":100}\n\0')
                if cmd == 1500: send(1504, b'{"AlarmInfo":{"Channel":0,"Event":"VideoMotion","Status":"Start"},"Name":"AlarmInfo"}\n\0')
    finally: live["on"] = False

# ---------------------------------------------------------------- Reolink
def scramble(d, offset):
    key = bytes.fromhex("1f2d3c4b5a6978ff"); return bytes(b ^ key[(offset + i) % 8] ^ (offset & 255) for i, b in enumerate(d))
def reo_hash(t): return hashlib.md5(t.encode()).hexdigest().upper()[:31]

def reolink(sk):
    many = sk.getsockname()[1] != 9000   # a recorder with two cameras
    nonce, live, lock = "SIM%d" % time.time(), {"on": True}, threading.Lock()
    def send(cmd, body, status=200, channel=0, split=0):
        with lock: sk.sendall(bytes.fromhex("f0debc0a") + struct.pack("<II", cmd, len(body)) + bytes([channel, 0, 0, 0]) + struct.pack("<H", status) + b"\x14\x64" + struct.pack("<I", split) + body)
    def film():
        i = 0
        data = b"1001" + struct.pack("<I", 32) + bytes(24)
        while live["on"]:
            u = UNITS[i % len(UNITS)]; i += 1
            data += (b"00dc" if is_key(u) else b"01dc") + b"H264" + struct.pack("<IIII", len(u), 4, 0, 0) + b"time" + u + bytes(-len(u) % 8)
            for at in range(0, len(data), 30000): send(3, data[at:at + 30000])
            data = b""; time.sleep(0.1)
    try:
        while True:
            h = exactly(sk, 20); cmd, size = struct.unpack("<II", h[4:12]); legacy = h[18:20] == b"\x14\x65"
            if h[:4] != bytes.fromhex("f0debc0a"): return
            if not legacy: exactly(sk, 4)
            body = exactly(sk, size)
            if cmd == 1 and legacy:
                x = scramble(("<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n<body>\n<Encryption version=\"1.1\">\n<type>md5</type>\n<nonce>%s</nonce>\n</Encryption>\n</body>\n" % nonce).encode(), 250)
                with lock: sk.sendall(bytes.fromhex("f0debc0a") + struct.pack("<II", 1, len(x)) + bytes([250, 0, 0, 0]) + bytes.fromhex("12dd1466") + x)
            elif cmd == 1:
                x = scramble(body, 250).decode()
                ok = "<userName>%s<" % reo_hash("admin" + nonce) in x and "<password>%s<" % reo_hash(PASSWORD + nonce) in x
                STATE["reolink"].append("login " + ("ok" if ok else "refused"))
                send(1, scramble(b"<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n<body>\n<DeviceInfo version=\"1.1\">\n<typeInfo>Sim Cam</typeInfo>\n%s</DeviceInfo>\n</body>\n" % (b"<channelNum>2</channelNum>\n" if many else b""), 250) if ok else b"", 200 if ok else 401, 250)
                if not ok: return
            else:
                STATE["reolink"].append(cmd)
                if cmd == 3: STATE["reolink"].append(("small" if h[13] else "main") + (" %d" % h[12] if many else "")); threading.Thread(target=guarded, args=(lambda _: film(), sk), daemon=True).start()
                elif cmd != 4: send(cmd, b"")
                if cmd == 31: send(33, scramble(b'<?xml version="1.0" encoding="UTF-8" ?>\n<body>\n<AlarmEventList version="1.1">\n<AlarmEvent version="1.1">\n<channelId>0</channelId>\n<status>visitor</status>\n<AItype>people</AItype>\n</AlarmEvent>\n</AlarmEventList>\n</body>\n', 250), channel=250)
    finally: live["on"] = False

# ---------------------------------------------------------------- GoPro
GOPRO = {"mode": 0, "recording": 0, "files": {"GOPR0001.JPG": 1735725600, "GH010002.MP4": 1735812000}, "stream": False}
def gopro_preview():
    try: sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); sk.bind(("127.0.0.1", 8554))
    except OSError as e: return print("gopro preview sim disabled:", e, flush=True)
    viewer = {"to": None, "at": 0}
    def film():
        at = 0
        while True:
            time.sleep(0.02)
            if not GOPRO["stream"] or time.time() - viewer["at"] > 5: continue
            sk.sendto(TS[at:at + 1316], viewer["to"]); at = at + 1316 if at + 1316 < len(TS) else 0
    threading.Thread(target=film, daemon=True).start()
    while True:
        d, a = sk.recvfrom(200)
        if d.startswith(b"_GPHD_"): viewer.update(to=a, at=time.time())

def gopro(jpeg):
    class GoPro(BaseHTTPRequestHandler):
        def log_message(self, *a): pass
        def reply(self, body, kind="application/json"):
            self.send_response(200); self.send_header("Content-Type", kind); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
        def do_GET(self):
            path, _, query = self.path.partition("?"); g = GOPRO
            if path == "/sim/state": return self.reply(json.dumps(STATE).encode())
            if path == "/gp/gpControl": return self.reply(b'{"info":{"model_name":"HERO7 Sim","firmware_version":"HD7.01"}}')
            if path == "/gp/gpControl/status": return self.reply(json.dumps({"status": {"2": 2, "8": g["recording"], "33": 0, "43": g["mode"], "54": 31000000, "70": 81}}).encode())
            if path == "/gp/gpMediaList": return self.reply(json.dumps({"id": "1", "media": [{"d": "100GOPRO", "fs": [{"n": n, "mod": str(t), "s": str(len(self.content(n)))} for n, t in g["files"].items()]}]}).encode())
            if path == "/gp/gpMediaMetadata": return self.reply(jpeg(1), "image/jpeg")
            if path.startswith("/videos/DCIM/100GOPRO/"):
                n = path.rsplit("/", 1)[1]
                return self.reply(self.content(n), "application/octet-stream") if n in g["files"] else self.send_error(404)
            if path.startswith("/gp/gpControl/command/") or path == "/gp/gpControl/execute":
                STATE["gopro"].append(self.path.split("/gp/gpControl/")[1])
                if path.endswith("/mode"): g["mode"] = int(query[2:])
                elif path.endswith("/shutter"):
                    if g["mode"] == 0: g["recording"] = int(query[2:])
                    elif query == "p=1": g["files"]["GOPR%04d.JPG" % (len(g["files"]) + 1)] = int(time.time())
                elif path.endswith("/storage/delete"): g["files"].pop(query.rsplit("/", 1)[1], None)
                elif path.endswith("/execute"): g["stream"] = "restart" in query
                return self.reply(b"{}")
            self.send_error(404)
        @staticmethod
        def content(name): return jpeg(0) if name.endswith("JPG") else b"\0\0\0\x18ftypmp42" + bytes(5000)
    return GoPro

def start(jpeg):
    for port, coded in ((32108, True), (32109, False)): threading.Thread(target=pppp, args=(port, coded, jpeg), daemon=True).start()
    serve_tcp("jieli", 3334, jieli(jpeg)); serve_tcp("dvrip", 34567, dvrip); serve_tcp("reolink", 9000, reolink)
    threading.Thread(target=gopro_preview, daemon=True).start()
    try: threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 8093), gopro(jpeg)).serve_forever, daemon=True).start()
    except OSError as e: print("gopro sim disabled:", e, flush=True)
