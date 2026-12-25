"""Cam Hub camera simulator: fake LAN cameras for testing the Cam Hub apps without hardware.

Simulates (TCP/UDP servers bind 127.0.0.1 except WS-Discovery, which listens on UDP :3702 on all interfaces):
  - IP camera on TCP :8084: /snapshot.jpg, /video (MJPEG), ONVIF SOAP at /onvif/device_service,
    PTZ with presets, HTTP Digest variants under /digest/, and a 302 at /redirect/snapshot.jpg (user admin / password cam123).
  - ONVIF WS-Discovery responder on UDP :3702 (multicast 239.255.255.250) advertising the camera above.
  - V720 / A9 camera in AP mode on TCP :6123 (live JPEG/A-law stream, settings, SD card, talk-back).
    Code 9000 is a sim-only hook that reports what the sim received.
  - LawMate PV cameras: Novatek CGI on TCP :8085 with event socket on :3333, and HiSilicon hisnet CGI on :8086.
  - ESP32-CAM (CameraWebServer): /status, /control, /capture on TCP :8090, /stream on :8091.
  - "IP Webcam" Android app on TCP :8092: /video, /shot.jpg, /status.json, torch / front camera / night vision / focus.
  - go2rtc server on TCP :1984: /api/streams and /api/frame.jpeg, streams "porch" and "Back yard" (no RTSP).
  - Z-IoT camera (hotspot mode): one viewer at a time (a second connection ends the first), RTSP motion-JPEG at /webcam, over the connection on TCP :7070, only over UDP on :7071.
  - PPPP, Jieli, XMEye, Reolink and GoPro: see raw_cameras.py. Ear scopes, action cameras, DoorBird, EseeCloud, Sony, Hikvision: see more_cameras.py.
  GET /sim/state on :8090, :8092 and :1984 is a sim-only hook that reports state and commands.

Requires only the python3 standard library. Pillow is optional: if it is installed, snapshots are drawn
with a label; otherwise a built-in 8x8 JPEG is served.
"""
import json, threading, time, io, base64, hashlib, html, re, datetime, os, socket, struct, math
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

# ---- IP camera on :8084: /snapshot.jpg, /video (MJPEG), /onvif/device_service (ONVIF SOAP, WS-Security digest-checked),
# /digest/snapshot.jpg + /digest/video (HTTP Digest auth), /redirect/snapshot.jpg (302)
CAM_USER, CAM_PASS = "admin", "cam123"
# 8x8 grey baseline JPEG fallback when Pillow is missing.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////"
    "2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAAIAAgDASIAAhEBAxEB/8QAFQAB"
    "AQAAAAAAAAAAAAAAAAAAAAP/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFAEBAAAAAAAAAAAAAAAAAAAAAP/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/AKAA/9k=")
try:
    from PIL import Image, ImageDraw
    def jpeg(n):
        img = Image.new("RGB", (320, 180), (20 + (n * 7) % 200, 40, 90))
        d = ImageDraw.Draw(img); d.rectangle([10 + (n * 9) % 260, 60, 60 + (n * 9) % 260, 120], fill=(255, 200, 40))
        d.text((10, 10), "CamHub cam #%d %s" % (n, time.strftime("%H:%M:%S")), fill=(255, 255, 255))
        b = io.BytesIO(); img.save(b, "JPEG", quality=70); return b.getvalue()
except Exception:
    # A comment segment with the frame number: frames differ, as from a real camera.
    def jpeg(n): return TINY_JPEG[:2] + b"\xff\xfe\x00\x06" + struct.pack(">I", n & 0xFFFFFFFF) + TINY_JPEG[2:]

ONVIF_NS = 'xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="http://www.onvif.org/ver10/device/wsdl" xmlns:trt="http://www.onvif.org/ver10/media/wsdl" xmlns:tptz="http://www.onvif.org/ver20/ptz/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema"'
def soap(body): return ('<?xml version="1.0" encoding="UTF-8"?><s:Envelope %s><s:Body>%s</s:Body></s:Envelope>' % (ONVIF_NS, body)).encode()
def fault(reason, code="NotAuthorized"): return soap('<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>ter:%s</s:Value></s:Subcode></s:Code><s:Reason><s:Text xml:lang="en">%s</s:Text></s:Reason></s:Fault>' % (code, reason))

def digest_ok(body):
    def tag(name):
        m = re.search(r"<(?:\w+:)?%s[^>]*>([^<]*)</(?:\w+:)?%s>" % (name, name), body); return m.group(1) if m else None
    user, pw, nonce, created = tag("Username"), tag("Password"), tag("Nonce"), tag("Created")
    if None in (user, pw, nonce, created): return False
    expect = base64.b64encode(hashlib.sha1(base64.b64decode(nonce) + created.encode() + CAM_PASS.encode()).digest()).decode()
    return user == CAM_USER and pw == expect

DIGEST_REALM = "camhub-cam"
DIGEST_NONCES = set()

def md5(t): return hashlib.md5(t.encode()).hexdigest()

def digest_header_ok(header, method):
    """RFC 2617 check (MD5, qop=auth) of an `Authorization: Digest ...` header against admin/cam123."""
    if not header or not header.lower().startswith("digest "): return False
    p = {k.lower(): (q if q else v) for k, q, v in re.findall(r'(\w+)=(?:"([^"]*)"|([^\s,]*))', header[7:])}
    if p.get("username") != CAM_USER or p.get("realm") != DIGEST_REALM or p.get("nonce") not in DIGEST_NONCES or p.get("qop") != "auth": return False
    ha1 = md5("%s:%s:%s" % (CAM_USER, DIGEST_REALM, CAM_PASS)); ha2 = md5("%s:%s" % (method, p.get("uri", "")))
    return p.get("response") == md5("%s:%s:%s:%s:auth:%s" % (ha1, p["nonce"], p.get("nc"), p.get("cnonce"), ha2))

# PTZ state; GET /ptz/state is a sim-only hook that reports it to the live test.
PTZ = {"pan": 0.0, "tilt": 0.0, "zoom": 0.0, "moves": 0, "stops": 0, "last": None, "at": None, "presets": {"1": "Door"}, "next": 2}
PTZ_LOCK = threading.Lock()
PTZ_OPS = ("ContinuousMove", "Stop", "GetPresets", "GotoPreset", "SetPreset", "RemovePreset")

def ptz_reply(op, body):
    """(printed detail, response body), or (reason, None) for a fault."""
    def arg(name):
        m = re.search(r"<(?:\w+:)?%s>([^<]*)<" % name, body); return html.unescape(m.group(1)) if m else None
    def axis(name, attr):
        m = re.search(r'<(?:\w+:)?%s [^>]*\b%s="([^"]*)"' % (name, attr), body); return float(m.group(1)) if m else 0.0
    detail, out = "", ""
    token = arg("PresetToken")
    with PTZ_LOCK:
        if op == "ContinuousMove":
            PTZ.update(pan=axis("PanTilt", "x"), tilt=axis("PanTilt", "y"), zoom=axis("Zoom", "x"), at=None); PTZ["moves"] += 1
            PTZ["last"] = [PTZ["pan"], PTZ["tilt"], PTZ["zoom"]]
            detail = "pan=%g tilt=%g zoom=%g" % tuple(PTZ["last"])
        elif op == "Stop":
            PTZ.update(pan=0.0, tilt=0.0, zoom=0.0); PTZ["stops"] += 1
        elif op == "GetPresets":
            out = "".join('<tptz:Preset token="%s"><tt:Name>%s</tt:Name></tptz:Preset>' % (k, html.escape(v)) for k, v in PTZ["presets"].items())
        elif op == "SetPreset":
            token = str(PTZ["next"]); PTZ["next"] += 1; PTZ["presets"][token] = arg("PresetName") or token
            detail, out = "%s %s" % (token, PTZ["presets"][token]), "<tptz:PresetToken>%s</tptz:PresetToken>" % token
        else:
            if token not in PTZ["presets"]: return "No such preset", None
            detail = token
            if op == "GotoPreset": PTZ["at"] = token
            else: del PTZ["presets"][token]
    return detail, "<tptz:%sResponse>%s</tptz:%sResponse>" % (op, out, op)

class Camera(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    # The address the client used: 127.0.0.1 here, 10.0.2.2 from the Android emulator.
    def here(self, xml): return xml.replace("127.0.0.1:8084", self.headers.get("Host", "127.0.0.1:8084"))
    def digest_gate(self):
        """True when the request carries valid Digest credentials; otherwise answers 401 + challenge (Basic is rejected)."""
        if digest_header_ok(self.headers.get("Authorization"), "GET"): return True
        nonce = os.urandom(12).hex(); DIGEST_NONCES.add(nonce)
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Digest realm="%s", qop="auth", nonce="%s", opaque="camhub", algorithm=MD5' % (DIGEST_REALM, nonce))
        self.send_header("Content-Length", "0"); self.end_headers()
        return False
    def send(self, code, ctype, b):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path == "/redirect/snapshot.jpg":
            self.send_response(302); self.send_header("Location", "/snapshot.jpg"); self.send_header("Content-Length", "0"); self.end_headers(); return
        if self.path.startswith("/digest/") and not self.digest_gate(): return
        if self.path == "/ptz/state":
            with PTZ_LOCK: return self.send(200, "application/json", json.dumps(PTZ).encode())
        if self.path in ("/snapshot.jpg", "/digest/snapshot.jpg"): return self.send(200, "image/jpeg", jpeg(int(time.time())))
        if self.path in ("/video", "/digest/video"):
            self.send_response(200); self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame"); self.end_headers()
            n = 0
            try:
                while True:
                    f = jpeg(n); n += 1
                    self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(f) + f + b"\r\n"); self.wfile.flush()
                    time.sleep(0.2)
            except Exception: return
        self.send(404, "text/plain", b"not found")
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode("utf-8", "replace")
        if self.path not in ("/onvif/device_service", "/onvif/events", "/onvif/events/7"): return self.send(404, "text/plain", b"")
        op = re.search(r"<(?:\w+:)?(Get\w+|CreatePullPointSubscription|PullMessages|Unsubscribe|%s)[\s/>]" % "|".join(PTZ_OPS), body.split("Body", 1)[-1])
        op = op.group(1) if op else "?"
        if op not in PTZ_OPS or not digest_ok(body): print("CAMERA ONVIF <-", op, flush=True)
        x = "application/soap+xml; charset=utf-8"
        if op == "GetSystemDateAndTime":
            t = datetime.datetime.now(datetime.timezone.utc)
            return self.send(200, x, soap("<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime><tt:DateTimeType>NTP</tt:DateTimeType><tt:UTCDateTime>"
                "<tt:Time><tt:Hour>%d</tt:Hour><tt:Minute>%d</tt:Minute><tt:Second>%d</tt:Second></tt:Time><tt:Date><tt:Year>%d</tt:Year><tt:Month>%d</tt:Month><tt:Day>%d</tt:Day></tt:Date>"
                "</tt:UTCDateTime></tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>" % (t.hour, t.minute, t.second, t.year, t.month, t.day)))
        if not digest_ok(body): return self.send(400, x, fault("Sender not Authorized"))
        if op in PTZ_OPS:
            detail, reply = ptz_reply(op, body)
            print("CAMERA ONVIF <-", op, detail, flush=True)
            return self.send(400, x, fault(detail, "NoToken")) if reply is None else self.send(200, x, soap(reply))
        if op == "GetCapabilities":
            return self.send(200, x, soap(self.here("<tds:GetCapabilitiesResponse><tds:Capabilities><tt:Media><tt:XAddr>http://127.0.0.1:8084/onvif/device_service</tt:XAddr></tt:Media><tt:Events><tt:XAddr>http://127.0.0.1:8084/onvif/events</tt:XAddr></tt:Events><tt:PTZ><tt:XAddr>http://127.0.0.1:8084/onvif/device_service</tt:XAddr></tt:PTZ></tds:Capabilities></tds:GetCapabilitiesResponse>")))
        if op == "GetEventProperties": return self.send(200, x, soap("<tev:GetEventPropertiesResponse><wstop:TopicSet><RuleEngine><MyRuleDetector><Visitor/></MyRuleDetector></RuleEngine></wstop:TopicSet></tev:GetEventPropertiesResponse>"))
        if op == "CreatePullPointSubscription": return self.send(200, x, soap(self.here("<tev:CreatePullPointSubscriptionResponse><tev:SubscriptionReference><wsa5:Address>http://127.0.0.1:8084/onvif/events/7</wsa5:Address></tev:SubscriptionReference></tev:CreatePullPointSubscriptionResponse>")))
        if op == "PullMessages" and self.path == "/onvif/events/7":
            time.sleep(0.6)
            said = lambda topic, how, value: '<wsnt:NotificationMessage><wsnt:Topic Dialect="x">tns1:RuleEngine/%s</wsnt:Topic><wsnt:Message><tt:Message UtcTime="2026-01-01T00:00:00Z" PropertyOperation="%s"><tt:Source><tt:SimpleItem Name="Source" Value="000"/></tt:Source><tt:Data><tt:SimpleItem Name="State" Value="%s"/></tt:Data></tt:Message></wsnt:Message></wsnt:NotificationMessage>' % (topic, how, value)
            return self.send(200, x, soap("<tev:PullMessagesResponse>" + said("CellMotionDetector/Motion", "Initialized", "true") + said("MyRuleDetector/Visitor", "Changed", "true") + "</tev:PullMessagesResponse>"))
        if op == "Unsubscribe": return self.send(200, x, soap("<wsnt:UnsubscribeResponse/>"))
        if op == "GetProfiles":
            return self.send(200, x, soap('<trt:GetProfilesResponse><trt:Profiles token="main" fixed="true"><tt:Name>MainStream</tt:Name>'
                '<tt:VideoEncoderConfiguration token="v0"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>1920</tt:Width><tt:Height>1080</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration>'
                '<tt:AudioEncoderConfiguration token="a0"><tt:Encoding>G711</tt:Encoding></tt:AudioEncoderConfiguration><tt:PTZConfiguration token="p0"><tt:Name>PTZ</tt:Name></tt:PTZConfiguration></trt:Profiles>'
                '<trt:Profiles token="sub"><tt:Name>SubStream</tt:Name><tt:VideoEncoderConfiguration token="v1"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>640</tt:Width><tt:Height>360</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration><tt:PTZConfiguration token="p0"/></trt:Profiles>'
                '</trt:GetProfilesResponse>'))
        if op == "GetStreamUri":
            return self.send(200, x, soap("<trt:GetStreamUriResponse><trt:MediaUri><tt:Uri>rtsp://127.0.0.1:8554/live?profile=main&amp;x=1</tt:Uri></trt:MediaUri></trt:GetStreamUriResponse>"))
        if op == "GetSnapshotUri":
            return self.send(200, x, soap(self.here("<trt:GetSnapshotUriResponse><trt:MediaUri><tt:Uri>http://127.0.0.1:8084/snapshot.jpg</tt:Uri></trt:MediaUri></trt:GetSnapshotUriResponse>")))
        self.send(400, x, fault("Unsupported " + op))

threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 8084), Camera).serve_forever, daemon=True).start()
# ---- ONVIF WS-Discovery responder (multicast 239.255.255.250:3702) advertising the camera above
def ws_discovery():
    try:
        sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        sk.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sk.bind(("", 3702))
        for iface in ("127.0.0.1", "0.0.0.0"):
            try: sk.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, struct.pack("4s4s", socket.inet_aton("239.255.255.250"), socket.inet_aton(iface)))
            except OSError: pass
    except OSError as e:
        print("ws-discovery disabled:", e, flush=True); return
    while True:
        data, addr = sk.recvfrom(65535)
        if b"Probe" not in data or b"ProbeMatches" in data: continue
        rel = re.search(rb"MessageID>([^<]+)<", data); rel = rel.group(1).decode() if rel else ""
        print("WS-DISCOVERY <- probe from", addr, flush=True)
        reply = ('<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery">'
                 '<s:Header><a:RelatesTo>%s</a:RelatesTo><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</a:Action></s:Header><s:Body><d:ProbeMatches><d:ProbeMatch>'
                 '<a:EndpointReference><a:Address>urn:uuid:camhub-fake-cam</a:Address></a:EndpointReference><d:Types>dn:NetworkVideoTransmitter</d:Types>'
                 '<d:Scopes>onvif://www.onvif.org/name/Sim%%20Camera onvif://www.onvif.org/hardware/FakeCam-1</d:Scopes>'
                 '<d:XAddrs>http://127.0.0.1:8084/onvif/device_service</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion></d:ProbeMatch></d:ProbeMatches></s:Body></s:Envelope>') % rel
        sk.sendto(reply.encode(), addr)
threading.Thread(target=ws_discovery, daemon=True).start()

# ---- Naxclow V720 / A9 camera in AP mode on 127.0.0.1:6123 (real camera: 192.168.169.1:6123), per intx82/a9-v720
# v720_ap.py + its live-tcp capture. 20-byte header <LHBB8sL (len, cmd, msgFlag, dealFlag, fwdId, pkgId) + payload.
# 114 -> devId JSON; 115 -> empty 115; 501 connect; 502/{code:4} base info; 502/{code:3} start, {code:0} stop live;
# 100 heartbeat echoed. Live = cmd 1 JPEG in 1004-byte chunks (msgFlag 0), last chunk + 00 <u32 LE size>; cmd 4 = 800 B A-law.
V720_HOST, V720_PORT = os.environ.get("V720_SIM_HOST", "127.0.0.1"), int(os.environ.get("V720_SIM_PORT", "6123"))
V720_ID = "22000A000001"
V720_STATE = {"IrLed": 0, "mirrorFlip": 0, "sdCardReco": 1, "speedGrade": 1, "moveAlert": 0, "moveGrade": 2, "sdMoveMode": 1,
              "instLed": 1, "ledEI": 0, "motorStatus": 1}
# 502/{code:N, <field>} settings the camera stores and echoes back (docs/protocols/v720-features.md); reply = same code + field.
V720_SETTINGS = {201: "speedGrade", 203: "sdMoveMode", 205: "moveAlert", 206: "moveGrade", 210: "instLed", 220: "ledEI", 213: "pirAlert",
                 214: "lightGrade", 215: "pirGrade", 243: "irLighting", 256: "camInvertedDev", 244: "humanOsd", 248: "tracker", 222: "camId",
                 251: "setSpkVol"}
V720_TALK = {"frames": 0, "bytes": 0, "bad": 0, "last": ""}   # talk-back (cmd 4 from the app): header check + byte count
V720_SEEN = []                                                # every 502 content the app sent (last 200), for tests via code 9000

def v720_pkt(cmd, payload=b"", flag=0, fwd=b"\0" * 8, pkg_id=0, deal=0):
    return struct.pack("<LHBB8sL", len(payload), cmd, flag, deal, fwd, pkg_id) + payload

# ---- V720 SD card (AP mode), as in intx82 v720_ap.py + the vendor app capture: plain JSON requests
# 400 dates -> 401; 402 date -> 403 {fileSize: xml len} + cmd 8 XML catalogue (minBin bit m = minute m); 404 -> 405 size/name;
# 406 -> 407 then cmd 7 chunks (msgFlag 240, dealFlag 155, fwd = devId[:8], 4096 B); 408 -> 409. Replies carry fwd devId[:8].
V720_SD = {20260105: {16: [36, 37, 38]}, 20260104: {9: [0]}}

def v720_sd_avi(frames=60, fps=10):
    """Small deterministic MJPEG AVI (TINY_JPEG frames) served for every SD file."""
    def ck(fcc, data):
        return fcc + struct.pack("<L", len(data)) + data + (b"\0" if len(data) % 2 else b"")
    def lst(kind, data):
        return b"LIST" + struct.pack("<L", len(data) + 4) + kind + data
    f = TINY_JPEG
    avih = struct.pack("<14L", 1000000 // fps, len(f) * fps, 0, 0x10, frames, 0, 1, len(f), 8, 8, 0, 0, 0, 0)
    strh = b"vidsMJPG" + struct.pack("<LHHLLLLLLLLhhhh", 0, 0, 0, 0, 1, fps, 0, frames, len(f), 0xFFFFFFFF, 0, 0, 0, 8, 8)
    strf = struct.pack("<LllHH4sLllLL", 40, 8, 8, 1, 24, b"MJPG", 8 * 8 * 3, 0, 0, 0, 0)
    hdrl = lst(b"hdrl", ck(b"avih", avih) + lst(b"strl", ck(b"strh", strh) + ck(b"strf", strf)))
    movi_chunks, idx, off = b"", b"", 4
    for _ in range(frames):
        c = ck(b"00dc", f)
        idx += b"00dc" + struct.pack("<LLL", 0x10, off, len(f)); off += len(c); movi_chunks += c
    body = hdrl + lst(b"movi", movi_chunks) + ck(b"idx1", idx)
    return b"RIFF" + struct.pack("<L", len(body) + 4) + b"AVI " + body
V720_SD_FILE = v720_sd_avi()

def v720_sd_xml(date):
    opts = "".join('\n        <option hours="%d" minBin="%d"/>' % (h, sum(1 << m for m in mins)) for h, mins in sorted(V720_SD.get(date, {}).items()))
    return ('<?xml version="1.0" encoding="utf-8"?>\n<video>\n    <catalogue date="%d" hNumb="%d">%s\n    </catalogue>\n</video>'
            % (date, len(V720_SD.get(date, {})), opts))

def v720_json(obj):
    return v720_pkt(0, json.dumps(obj).encode())

def alaw_encode(sample):
    # ITU-T G.711 linear (16-bit) -> A-law
    seg_end = (0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0x7FFF)
    pcm = sample >> 3
    if pcm >= 0: mask = 0xD5
    else: mask = 0x55; pcm = -pcm - 1
    seg = 0
    while seg < 8 and pcm > (seg_end[seg] >> 3): seg += 1
    if seg >= 8: return 0x7F ^ mask
    aval = seg << 4
    aval |= (pcm >> 1) & 0x0F if seg < 2 else (pcm >> seg) & 0x0F
    return aval ^ mask

V720_TONE = bytes(alaw_encode(int(8000 * math.sin(2 * math.pi * 440 * i / 8000))) for i in range(800))

def v720_client(sk, addr):
    import socket as _s
    sk.setsockopt(_s.IPPROTO_TCP, _s.TCP_NODELAY, 1)
    lock = threading.Lock()
    live = {"on": False, "video": True, "audio": True}
    alive = {"on": True}
    def send(b):
        with lock: sk.sendall(b)
    def streamer():
        n, pid = 0, 0
        while alive["on"]:
            if live["on"]:
                try:
                    if live["video"]:
                        frame = jpeg(n); n += 1
                        data = frame + b"\0" + struct.pack("<L", len(frame))
                        for i in range(0, len(data), 1004):
                            pid += 1; send(v720_pkt(1, data[i:i + 1004], pkg_id=pid))
                    if live["audio"]:
                        pid += 1; send(v720_pkt(4, V720_TONE, pkg_id=pid))
                    if n % 5 == 0: send(v720_pkt(10, struct.pack("<hhh", 120, -240, 16384)))  # G-sensor sample
                except OSError:
                    return
            time.sleep(0.1)
    threading.Thread(target=streamer, daemon=True).start()
    buf = b""
    try:
        while True:
            d = sk.recv(4096)
            if not d: break
            buf += d
            while len(buf) >= 20:
                ln, cmd, flag, deal, fwd, pid = struct.unpack("<LHBB8sL", buf[:20])
                if len(buf) < 20 + ln: break
                payload, buf = buf[20:20 + ln], buf[20 + ln:]
                if cmd == 114:
                    send(v720_pkt(114, json.dumps({"devId": V720_ID, "devName": "mini_camera", "devModel": "JX-E8", "battery": 88}).encode()))
                elif cmd == 115:
                    send(v720_pkt(115))
                elif cmd == 100:
                    send(v720_pkt(100, fwd=b"00000000"))
                elif cmd == 4:
                    # Talk-back from the app: exactly 640 A-law bytes, msgFlag 0, dealFlag 0, forwardId "00000000", pkgId 0.
                    ok = ln == 640 and flag == 0 and deal == 0 and fwd == b"00000000" and pid == 0
                    V720_TALK["frames"] += 1; V720_TALK["bytes"] += len(payload); V720_TALK["bad"] += 0 if ok else 1
                    V720_TALK["last"] = "len=%d flag=%d deal=%d fwd=%r pkg=%d" % (ln, flag, deal, fwd, pid)
                    if V720_TALK["frames"] % 25 == 1: print("V720 talk-back frames=%d bytes=%d bad=%d" % (V720_TALK["frames"], V720_TALK["bytes"], V720_TALK["bad"]), flush=True)
                elif cmd == 0:
                    j = json.loads(payload.decode())
                    print("V720 <-", j, flush=True)
                    fwd8 = V720_ID[:8].encode()
                    def sd_reply(obj): send(v720_pkt(0, json.dumps(obj).encode(), fwd=fwd8))
                    code0 = j.get("code")
                    if code0 == 9000:   # sim-only test hook (not a camera code): report what the sim received
                        send(v720_json({"code": 9001, "talk": dict(V720_TALK), "seen": V720_SEEN[-50:]}))
                    elif code0 == 501:
                        send(v720_json({"code": 501, "target": V720_ID, "status": 200}))
                    elif code0 == 400:
                        sd_reply({"code": 401, "status": 200, "dateNum": len(V720_SD), "devId": V720_ID, "forwardId": V720_ID, "dates": sorted(V720_SD)})
                    elif code0 == 402:
                        xml = v720_sd_xml(int(j.get("date", 0))).encode()
                        sd_reply({"code": 403, "status": 200, "date": j.get("date"), "fileSize": len(xml), "devId": V720_ID, "forwardId": V720_ID})
                        send(v720_pkt(8, xml, fwd=fwd8))
                    elif code0 in (404, 406):
                        d, h, m = int(j.get("date", 0)), int(j.get("hours", -1)), int(j.get("minute", -1))
                        exists = m in V720_SD.get(d, {}).get(h, [])
                        if code0 == 404:
                            sd_reply({"code": 405, "status": 200, "date": d, "hours": h, "minute": m, "devId": V720_ID, "forwardId": V720_ID,
                                      "fileSize": len(V720_SD_FILE) if exists else -1, "fileName": "%d%02d%02d" % (d, h, m)})
                        else:
                            sd_reply({"code": 407, "status": 200 if exists else 500})
                            if exists:
                                print("V720 SD download %d/%02d/%02d.avi (%d B)" % (d, h, m, len(V720_SD_FILE)), flush=True)
                                for k, i in enumerate(range(0, len(V720_SD_FILE), 4096)):
                                    send(v720_pkt(7, V720_SD_FILE[i:i + 4096], flag=240, deal=155, fwd=fwd8, pkg_id=k + 1))
                    elif code0 == 408:
                        sd_reply({"code": 409, "fileName": "", "devId": V720_ID, "forwardId": V720_ID})
                    elif code0 == 502:
                        ct = j.get("content", {}); code = ct.get("code")
                        V720_SEEN.append(ct); del V720_SEEN[:-200]
                        if code == 4:
                            send(v720_json({"code": 502, "target": V720_ID, "content": dict(code=4, devPower=88, wifiName="NAXCLOW",
                                sdDevStatus=1, version="202212011602", **V720_STATE)}))
                        elif code == 218:
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 218, "sdDevStatus": 1}}))
                        elif code == 209: V720_STATE["sdCardReco"] = int(ct.get("sdCardReco", 0))
                        elif code in (1, 2, 3): live.update(on=True, audio=code != 2, video=code != 1)
                        elif code == 0: live["on"] = False
                        elif code == 202: V720_STATE["IrLed"] = int(ct.get("IrLed", 0))
                        elif code == 216: V720_STATE["mirrorFlip"] = int(ct.get("mirrorFlip", 0))
                        elif code == 299: break
                        elif code in V720_SETTINGS:
                            f = V720_SETTINGS[code]; V720_STATE[f] = int(ct.get(f, 0))
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": code, f: V720_STATE[f]}}))
                        elif code == 212:    # PTZ: motorState 0 stop, 1 right, 2 left, 3 up, 4 down
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 212, "motorState": int(ct.get("motorState", 0))}}))
                        elif code == 211:    # Wi-Fi scan: one SSID[,rssi] per line, base64 (real format unverified)
                            import base64
                            lst = "HomeNet,-40\nCafe Free,-70\nGuest 5G,-85"
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 211, "scanWifiBase64": base64.b64encode(lst.encode()).decode()}}))
                        elif code == 223:
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 223, "devPower": 87}}))
                        elif code in (204, 207, 208, 221, 224, 245):
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": code, "status": 200}}))
    except (OSError, ValueError):
        pass
    finally:
        alive["on"] = False
        sk.close()

def v720_server():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((V720_HOST, V720_PORT)); srv.listen(8)
    except OSError as e:
        print("v720 sim disabled:", e, flush=True); return
    while True:
        cl, addr = srv.accept()
        threading.Thread(target=v720_client, args=(cl, addr), daemon=True).start()
threading.Thread(target=v720_server, daemon=True).start()

# ---- LawMate PV cameras (PV Cam Viewer). Novatek on :8085 (+ events TCP :3333), HiSilicon on :8086. Loopback only.
NVT_HOST = os.environ.get("PV_SIM_HOST", "127.0.0.1")
NVT_PORT, NVT_EVENT_PORT = int(os.environ.get("NVT_SIM_PORT", "8085")), int(os.environ.get("NVT_EVENT_PORT", "3333"))
HISI_PORT = int(os.environ.get("HISI_SIM_PORT", "8086"))

def fake_mov(seed, n=24000):
    """Small deterministic 'MOV' (ftyp header + pseudo-random payload) so downloads can be compared byte for byte."""
    head = b"\x00\x00\x00\x14ftypqt  \x00\x00\x02\x00qt  "
    body = bytes(((i * 31 + seed * 17) ^ (i >> 3)) & 0xFF for i in range(n))
    return head + body

nvt_lock = threading.Lock()
def nvt_seed():
    return {"recording": False, "rec_start": 0.0, "mode": 1, "settings": {2002: 0, 2006: 0, 2007: 0, 2008: 0, 2019: 0, 2020: 1, 3029: 0, 3031: 1, 3033: 1, 3034: 0},
           "date": None, "time": None, "battery": 1, "seq": 3,
           "files": {  # FPATH -> [bytes, time, attr]
               "A:\\CARDV\\MOVIE\\2025_0101_120000_001.MOV": [fake_mov(1), "2025/01/01 12:00:00", 32],
               "A:\\CARDV\\MOVIE\\2025_0101_121000_002.MOV": [fake_mov(2, 30000), "2025/01/01 12:10:00", 33],
               "A:\\CARDV\\PHOTO\\2025_0101_121500_003.JPG": [TINY_JPEG, "2025/01/01 12:15:00", 32],
           }}
nvt = nvt_seed()
nvt_listeners = []

def nvt_push(code):
    msg = ('<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>3020</Cmd>\n<Status>%d</Status>\n</Function>\n' % code).encode()
    for sk in list(nvt_listeners):
        try: sk.sendall(msg)
        except OSError:
            try: nvt_listeners.remove(sk)
            except ValueError: pass
    print("NVT event ->", code, "to", len(nvt_listeners), flush=True)

def nvt_new_file(folder, ext, data):
    nvt["seq"] += 1
    t = time.localtime()
    name = time.strftime("%Y_%m%d_%H%M%S", t) + "_%03d.%s" % (nvt["seq"], ext)
    nvt["files"]["A:\\CARDV\\%s\\%s" % (folder, name)] = [data, time.strftime("%Y/%m/%d %H:%M:%S", t), 32]

def nvt_set_recording(on, push=True):
    if on and not nvt["recording"]:
        nvt["recording"], nvt["rec_start"] = True, time.time()
        if push: nvt_push(1)
    elif not on and nvt["recording"]:
        nvt["recording"] = False
        nvt_new_file("MOVIE", "MOV", fake_mov(nvt["seq"] + 10, 20000))
        if push: nvt_push(2)

class NovatekCam(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, ctype, b):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def xml(self, cmd, status=0, value=None, string=None):
        x = '<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>%d</Cmd>\n<Status>%d</Status>\n' % (cmd, status)
        if value is not None: x += "<Value>%d</Value>\n" % value
        if string is not None: x += "<String>%s</String>\n" % string
        self.send(200, "text/xml", (x + "</Function>\n").encode())
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/sim/reset":  # tests start from the seeded card
            with nvt_lock: nvt.clear(); nvt.update(nvt_seed())
            return self.send(200, "text/plain", b"ok")
        if u.path == "/sim/button":  # someone pressed the cup's button
            with nvt_lock: nvt_set_recording(not nvt["recording"])
            return self.send(200, "text/plain", b"ok")
        if u.path != "/" and q.get("custom") == ["1"] and q.get("cmd") == ["4001"]:  # thumbnail
            fp = "A:" + u.path.replace("/", "\\")
            return self.send(200, "image/jpeg", TINY_JPEG) if fp in nvt["files"] else self.send(404, "text/plain", b"")
        if u.path.startswith("/CARDV/"):
            fp = "A:" + u.path.replace("/", "\\")
            f = nvt["files"].get(fp)
            return self.send(200, "application/octet-stream", f[0]) if f else self.send(404, "text/plain", b"not found")
        if u.path != "/" or q.get("custom") != ["1"] or "cmd" not in q:
            return self.send(404, "text/plain", b"")
        cmd = int(q["cmd"][0]); par = int(q["par"][0]) if "par" in q else None; st = q.get("str", [None])[0]
        print("NVT <-", cmd, par, st, flush=True)
        with nvt_lock:
            S = nvt["settings"]
            if cmd == 3012: return self.xml(cmd, string="PV-CC10W_V1.0_20250101")
            if cmd == 3016: return self.xml(cmd)
            if cmd == 3019: return self.xml(cmd, value=nvt["battery"])
            if cmd == 3017: return self.xml(cmd, value=7_500_000_000 - sum(len(f[0]) for f in nvt["files"].values()))
            if cmd == 3028: return self.xml(cmd, value=31_000_000_000)
            if cmd == 2009: return self.xml(cmd, value=1)
            if cmd == 2024: return self.xml(cmd, value=2 if nvt["recording"] else 0)
            if cmd == 2016: return self.xml(cmd, value=int(time.time() - nvt["rec_start"]) if nvt["recording"] else 0)
            if cmd == 2001:
                if par == 1 and nvt["mode"] != 1: return self.xml(cmd, -1)
                nvt_set_recording(par == 1); return self.xml(cmd)
            if cmd == 3001: nvt["mode"] = par; return self.xml(cmd)
            if cmd == 1001:
                if nvt["mode"] != 0: return self.xml(cmd, -1)
                nvt_new_file("PHOTO", "JPG", jpeg(nvt["seq"])); return self.xml(cmd)
            if cmd in (2002, 2006, 2007, 2008, 2019, 2020, 3029, 3031, 3033, 3034):
                if nvt["recording"] and cmd in (2002, 2019): return self.xml(cmd, -1)
                S[cmd] = par; return self.xml(cmd)
            if cmd == 3014:
                body = '<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>3014</Cmd>\n<Status>0</Status>\n' + "".join(
                    "<Cmd>%d</Cmd>\n<Status>%d</Status>\n" % (k, v) for k, v in S.items()) + "</Function>\n"
                return self.send(200, "text/xml", body.encode())
            if cmd == 3005: nvt["date"] = st; return self.xml(cmd)
            if cmd == 3006: nvt["time"] = st; return self.xml(cmd)
            if cmd == 3010: nvt["files"].clear(); return self.xml(cmd)
            if cmd == 3015:
                if nvt["recording"]: return self.xml(cmd, -256)  # firmware does not list while recording
                files = "".join("<File>\n<NAME>%s</NAME>\n<FPATH>%s</FPATH>\n<SIZE>%d</SIZE>\n<TIMECODE>0</TIMECODE>\n<TIME>%s</TIME>\n<ATTR>%d</ATTR>\n</File>\n"
                                % (fp.split("\\")[-1], fp, len(f[0]), f[1], f[2]) for fp, f in nvt["files"].items())
                return self.send(200, "text/xml", ('<?xml version="1.0" encoding="UTF-8" ?>\n<LIST>\n<ALLFile>\n' + files + "</ALLFile>\n</LIST>\n").encode())
            if cmd == 4003:
                if st in nvt["files"] and not nvt["files"][st][2] & 1: del nvt["files"][st]; return self.xml(cmd)
                return self.xml(cmd, -1)
        return self.xml(cmd, -256)

def nvt_events():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((NVT_HOST, NVT_EVENT_PORT)); srv.listen(8)
    except OSError as e:
        print("nvt event sim disabled:", e, flush=True); return
    while True:
        cl, _ = srv.accept(); nvt_listeners.append(cl); print("NVT event client", len(nvt_listeners), flush=True)

# HiSilicon "hisnet" CGI camera (PV-WT20W).
def hisi_seed():
    return {"recording": False, "rec_start": 0.0, "audio": 1, "osd": 1, "led": 1, "mediamode": "1080P30", "time": None, "clients": set(),
            "files": {"sd/VIDEO/2025_0102_090000.MP4": [fake_mov(7, 26000), "2025/01/02 09:00:00", "0"],
                      "sd/VIDEO/2025_0102_091000.MP4": [fake_mov(8, 18000), "2025/01/02 09:10:00", "1"],
                      "sd/PHOTO/2025_0102_091500.JPG": [TINY_JPEG, "2025/01/02 09:15:00", "0"]}, "seq": 0}

hisi = hisi_seed()

class HisiCam(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, b, ctype="text/plain"):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def vars(self, **kv): self.send(200, "".join('var %s="%s";\r\n' % (k, v) for k, v in kv.items()).encode())
    def ok(self): self.send(200, b"Success")
    def fail(self, code=-222): self.send(200, ('var SvrFuncResult="%d";\r\n' % code).encode())
    def do_GET(self):
        u = urlparse(self.path); raw = u.query
        q = {}
        for part in raw.split("&"):
            if part.startswith("-") and "=" in part: k, v = part[1:].split("=", 1); q[k] = v
        if u.path == "/sim/reset": hisi.clear(); hisi.update(hisi_seed()); return self.send(200, b"ok")
        if not u.path.startswith("/cgi-bin/hisnet/"):
            p = u.path.lstrip("/")
            if p.endswith(".THM") and any(f.rsplit(".", 1)[0] == p[:-4] for f in hisi["files"]): return self.send(200, TINY_JPEG, "image/jpeg")
            f = hisi["files"].get(p)
            return self.send(200, f[0], "application/octet-stream") if f else self.send(404, b"not found")
        cgi = u.path.rsplit("/", 1)[1]
        print("HISI <-", cgi, q, flush=True)
        h = hisi
        if cgi == "getdeviceattr.cgi": return self.vars(model="PV-WT20W", type="DV", softversion="PV-WT20W_V2.1.0")
        if cgi == "client.cgi": (h["clients"].add if q.get("operation") == "register" else h["clients"].discard)(q.get("ip")); return self.ok()
        if cgi == "getbatterycapacity.cgi": return self.vars(capacity=76, charge=0, ac=0)
        if cgi == "getsdstatus.cgi": return self.vars(sdstatus=1, sdfreespace=12000, sdtotalspace=30000)
        if cgi == "getworkstate.cgi": return self.vars(workmode="NORM_REC", running="true" if h["recording"] else "false")
        if cgi == "getrectime.cgi": return self.vars(rectime=int(time.time() - h["rec_start"]) if h["recording"] else 0)
        if cgi == "workmodecmd.cgi":
            if q.get("cmd") == "trigger":
                h["seq"] += 1; h["files"]["sd/PHOTO/2025_0102_1000%02d.JPG" % h["seq"]] = [jpeg(h["seq"]), time.strftime("%Y/%m/%d %H:%M:%S"), "0"]; return self.ok()
            if q.get("cmd") == "start": h["recording"], h["rec_start"] = True, time.time(); return self.ok()
            if q.get("cmd") == "stop":
                if h["recording"]:
                    h["seq"] += 1; h["files"]["sd/VIDEO/2025_0102_1100%02d.MP4" % h["seq"]] = [fake_mov(40 + h["seq"], 15000), time.strftime("%Y/%m/%d %H:%M:%S"), "0"]
                h["recording"] = False; return self.ok()
        if cgi == "getcommparam.cgi" and q.get("type") == "AUDIO": return self.vars(value=h["audio"])
        if cgi == "setcommparam.cgi" and q.get("type") == "AUDIO": h["audio"] = int(q["value"]); return self.ok()
        if cgi == "getcamparam.cgi" and q.get("type") == "MEDIAMODE": return self.vars(value=h["mediamode"])
        if cgi == "getcamparam.cgi" and q.get("type") == "OSD": return self.vars(value=h["osd"])
        if cgi == "setcamparam.cgi" and q.get("type") == "MEDIAMODE": h["mediamode"] = q["value"]; return self.ok()
        if cgi == "setcamparam.cgi" and q.get("type") == "OSD": h["osd"] = int(q["value"]); return self.ok()
        if cgi == "getled.cgi": return self.vars(ledCtrol=h["led"])
        if cgi == "setled.cgi": h["led"] = int(q["value"]); return self.ok()
        if cgi == "setsystime.cgi": h["time"] = q.get("time"); return self.ok()
        if cgi == "sdcommand.cgi": h["files"].clear(); return self.ok()
        if cgi == "getdirfilecount.cgi": return self.vars(count=sum(1 for f in h["files"] if f.split("/")[1] == q.get("dir")))
        if cgi == "getdirfilelist.cgi":
            names = [f for f in h["files"] if f.split("/")[1] == q.get("dir")]
            return self.send(200, (";".join(names) + ";").encode())
        if cgi == "getfileinfo.cgi":
            f = h["files"].get(q.get("name"))
            return self.vars(create=f[1], size=len(f[0]), u8Flag=f[2]) if f else self.fail()
        if cgi == "deletefile.cgi":
            f = h["files"].get(q.get("name"))
            if f and f[2] != "1": del h["files"][q["name"]]; return self.ok()
            return self.fail()
        self.fail(-1)

for port, handler in ((NVT_PORT, NovatekCam), (HISI_PORT, HisiCam)):
    try:
        threading.Thread(target=ThreadingHTTPServer((NVT_HOST, port), handler).serve_forever, daemon=True).start()
    except OSError as e:
        print("pv sim on", port, "disabled:", e, flush=True)
threading.Thread(target=nvt_events, daemon=True).start()
# ---- ESP32-CAM (Espressif's CameraWebServer example, app_httpd.cpp): web server and, one port up, the stream server
ESP = {"framesize": 6, "quality": 10, "brightness": 0, "contrast": 0, "hmirror": 0, "vflip": 0, "led_intensity": 0}
ESP_SIZES = {6: (320, 240), 10: (640, 480), 11: (800, 600), 13: (1280, 720), 15: (1600, 1200)}
IPW = {"torch": "off", "ffc": "off", "night_vision": "off", "focus": "off"}
GO2RTC_STREAMS = ("porch", "Back yard")
SIM_LOG = {"esp": [], "ipw": [], "go2rtc": []}

def frame(label, n, w, h, colour):
    try:
        img = Image.new("RGB", (w, h), colour); d = ImageDraw.Draw(img)
        d.rectangle([10 + (n * 9) % (w - 70), h // 2, 60 + (n * 9) % (w - 70), h // 2 + 40], fill=(255, 200, 40))
        d.text((10, 10), "%s #%d" % (label, n), fill=(255, 255, 255))
        b = io.BytesIO(); img.save(b, "JPEG", quality=70); return b.getvalue()
    except NameError:  # no Pillow
        f = jpeg(n); return f[:2] + b"\xff\xfe" + struct.pack(">H", len(label) + 2) + label.encode() + f[2:]

class Small(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, b, ctype="application/json", code=200):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def missing(self): self.send(b"not found", "text/plain", 404)
    def note(self, who):
        SIM_LOG[who].append(self.path); print(who.upper(), "<-", self.path, flush=True)
    def mjpeg(self, make, boundary):
        self.send_response(200); self.send_header("Content-Type", "multipart/x-mixed-replace;boundary=" + boundary); self.end_headers()
        n = 0
        try:
            while True:
                f = make(n); n += 1
                self.wfile.write(b"\r\n--%s\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % (boundary.encode(), len(f)) + f); self.wfile.flush()
                time.sleep(0.2)
        except OSError: return

def esp_frame(n):
    return frame("ESP32-CAM", n, *ESP_SIZES.get(ESP["framesize"], (320, 240)), (20, 90, 40))

class Esp32Web(Small):
    def do_GET(self):
        u = urlparse(self.path); q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if u.path == "/sim/state": return self.send(json.dumps(dict(ESP, log=SIM_LOG["esp"])).encode())
        if u.path == "/status": return self.send(json.dumps(dict(ESP, pixformat=4)).encode())
        if u.path == "/capture": return self.send(esp_frame(int(time.time())), "image/jpeg")
        if u.path != "/control" or "var" not in q or "val" not in q: return self.missing()
        self.note("esp")
        if q["var"] not in ESP or (q["var"] == "framesize" and int(q["val"]) not in ESP_SIZES): return self.send(b"", "text/plain", 500)
        ESP[q["var"]] = int(q["val"]); self.send(b"", "text/plain")

class Esp32Stream(Small):
    def do_GET(self):
        if self.path != "/stream": return self.missing()
        self.mjpeg(esp_frame, "123456789000000000000987654321")

# ---- "IP Webcam" Android app (endpoints as used by the pydroid-ipcam client library)
def ipw_frame(n):
    return frame("IP Webcam" + "".join(" " + k for k, v in IPW.items() if v == "on"), n, 320, 240, (90, 30, 30))

class IpWebcam(Small):
    def do_GET(self):
        u = urlparse(self.path); q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if u.path == "/sim/state": return self.send(json.dumps(dict(IPW, log=SIM_LOG["ipw"])).encode())
        if u.path == "/status.json": return self.send(json.dumps({"curvals": IPW, "avail": {k: ["on", "off"] for k in IPW}}).encode())
        if u.path == "/shot.jpg": return self.send(ipw_frame(int(time.time())), "image/jpeg")
        if u.path == "/video": return self.mjpeg(ipw_frame, "Ba4oTvQMY8ew04N8dcnM")
        key = u.path[len("/settings/"):] if u.path.startswith("/settings/") else None
        if u.path in ("/enabletorch", "/disabletorch"): IPW["torch"] = "on" if u.path == "/enabletorch" else "off"
        elif u.path in ("/focus", "/nofocus"): IPW["focus"] = "on" if u.path == "/focus" else "off"
        elif key in ("ffc", "night_vision") and q.get("set") in ("on", "off"): IPW[key] = q["set"]
        else: return self.missing()
        self.note("ipw"); self.send(b"<result>Ok</result>", "text/xml")

# ---- go2rtc server: GET /api/streams, GET /api/frame.jpeg?src=NAME (website/public/api/openapi.yaml)
class Go2Rtc(Small):
    def do_GET(self):
        u = urlparse(self.path); q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if u.path == "/sim/state": return self.send(json.dumps({"log": SIM_LOG["go2rtc"]}).encode())
        if u.path == "/api/streams": return self.send(json.dumps({n: {"producers": [{"url": "rtsp://sim/" + str(i)}], "consumers": []} for i, n in enumerate(GO2RTC_STREAMS)}).encode())
        src = q.get("src")
        if u.path != "/api/frame.jpeg" or src not in GO2RTC_STREAMS: return self.missing()
        self.note("go2rtc")
        self.send(frame("go2rtc " + src, int(time.time()), 320, 180, (30, 30, 110) if src == "porch" else (100, 80, 20)), "image/jpeg")

# ---- Z-IoT camera (Taixin TXW817) on its hotspot: rtsp://192.168.1.1:7070/webcam, RTP/JPEG (RFC 2435) with restart headers
def ziot_packets(n, seq):
    """One 320x240 picture as RTP packets: type 0x41 (4:2:0 + restart markers), Q 255 = tables in the first packet."""
    img = Image.new("RGB", (320, 240), (200, 30, 30) if n % 20 < 10 else (30, 30, 200))
    ImageDraw.Draw(img).text((8, 8), "ZIOT %d" % n, fill="white")
    buf = io.BytesIO(); img.save(buf, "JPEG", quality=70, subsampling=2, restart_marker_blocks=40)
    j, at, quant, scan = buf.getvalue(), 2, b"", b""
    while not scan:
        marker, size = j[at + 1], struct.unpack(">H", j[at + 2:at + 4])[0]
        body = j[at + 4:at + 2 + size]
        if marker == 0xDB:
            while body: quant += body[1:65]; body = body[65:]
        at += 2 + size
        if marker == 0xDA: scan = j[at:]
    out = []
    for off in range(0, len(scan), 1200):
        part = scan[off:off + 1200]
        head = struct.pack(">I", off) + bytes([0x41, 255, 320 // 8, 240 // 8]) + struct.pack(">HH", 40, 0xFFFF)
        if off == 0: head += struct.pack(">BBH", 0, 0, len(quant)) + quant
        last = 0x80 if off + 1200 >= len(scan) else 0
        out.append(struct.pack(">BBHII", 0x80, last | 26, (seq + len(out)) & 0xFFFF, n * 11250 & 0xFFFFFFFF, 0x00000001) + head + part)
    return out

def ulaw(v):
    """16-bit sample as G.711 u-law."""
    s, v = (0x80, -v) if v < 0 else (0, v)
    v = min(v, 32635) + 132; e = v.bit_length() - 8
    return ~(s | e << 4 | v >> (e + 3) & 15) & 0xFF
ZIOT_TONE = bytes(ulaw(int(8000 * math.sin(2 * math.pi * 400 * i / 8000))) for i in range(200))  # 400 Hz

def ziot_client(sk, udp_only):
    lock, state, f = threading.Lock(), {"play": False, "udp": None, "sound": None}, sk.makefile("rb")
    def push():
        out = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); n = seq = 0
        while state["play"]:
            try:
                for i in range(5 if state["sound"] else 0):
                    p = struct.pack(">BBHII", 0x80, 0, n * 5 + i & 0xFFFF, (n * 5 + i) * 200, 2) + ZIOT_TONE
                    if state["sound"] != "tcp": out.sendto(p, state["sound"])
                    else:
                        with lock: sk.sendall(b"$\2" + struct.pack(">H", len(p)) + p)
                for p in ziot_packets(n, seq):
                    seq += 1
                    if state["udp"]: out.sendto(p, state["udp"])
                    else:
                        with lock: sk.sendall(b"$\0" + struct.pack(">H", len(p)) + p)
            except OSError: break
            n += 1; time.sleep(0.125)
        out.close()
    try:
        while True:
            line = f.readline().decode()
            if not line: return
            if not line.strip(): continue
            method, url, _ = line.split(); h = {}
            while True:
                l = f.readline().decode().strip()
                if not l: break
                k, v = l.split(":", 1); h[k.lower()] = v.strip()
            code, extra, body = "200 OK", "", ""
            if urlparse(url).path.rstrip("/") not in ("/webcam", "/webcam/track1", "/webcam/track2"): code = "404 Not Found"
            elif method == "DESCRIBE":
                body = "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=webcam\r\nt=0 0\r\na=control:*\r\nm=video 0 RTP/AVP 26\r\na=control:track1\r\nm=audio 0 RTP/AVP 0\r\na=control:track2\r\n"
                extra = "Content-Type: application/sdp\r\nContent-Base: %s/\r\nContent-Length: %d\r\n" % (url.rstrip("/"), len(body))
            elif method == "SETUP":
                t = h.get("transport", ""); sound = url.endswith("track2")
                if "interleaved" in t:
                    if udp_only: return   # hangs up, like a camera that cannot do this
                    if sound: state["sound"] = "tcp"
                    extra = "Transport: %s\r\nSession: 1234;timeout=60\r\n" % t
                else:
                    state["sound" if sound else "udp"] = (sk.getpeername()[0], int(re.search(r"client_port=(\d+)", t).group(1)))
                    extra = "Transport: %s\r\nSession: 1234\r\n" % t
            elif h.get("session") != "1234" and method != "OPTIONS": code = "454 Session Not Found"
            with lock: sk.sendall(("RTSP/1.0 %s\r\nCSeq: %s\r\n%s\r\n%s" % (code, h.get("cseq"), extra, body)).encode())
            if method == "PLAY" and code == "200 OK" and not state["play"]:
                state["play"] = True; threading.Thread(target=push, daemon=True).start()
            if method == "TEARDOWN": return
    except (OSError, ValueError): pass
    finally: state["play"] = False; sk.close()

def ziot_server(port, udp_only):
    try:
        srv = socket.create_server(("127.0.0.1", port))
        print("ziot sim on", port, flush=True); sk = socket.socket()
        while True:
            new, _ = srv.accept()
            try: sk.shutdown(socket.SHUT_RDWR)
            except OSError: pass
            sk = new
            threading.Thread(target=ziot_client, args=(sk, udp_only), daemon=True).start()
    except OSError as e: print("ziot sim on", port, "disabled:", e, flush=True)
for port, udp_only in ((7070, False), (7071, True), (7072, False)): threading.Thread(target=ziot_server, args=(port, udp_only), daemon=True).start()

for port, handler in ((8090, Esp32Web), (8091, Esp32Stream), (8092, IpWebcam), (1984, Go2Rtc)):
    try:
        threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", port), handler).serve_forever, daemon=True).start()
    except OSError as e:
        print("sim on", port, "disabled:", e, flush=True)
import raw_cameras, more_cameras; raw_cameras.start(jpeg); more_cameras.start(jpeg)
print("cam sims ready", flush=True)
while True: time.sleep(3600)
