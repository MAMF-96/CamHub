"""Updates the installed app to the newest release the way a user does: taps Update in the app, then in Android's question.
Needs a running emulator or phone with internet, and an older Cam Hub on it. Pictures and log go to update-test/."""
import os, re, subprocess, sys, time, urllib.request

APP, OUT = "com.camhub.app", "update-test"
os.makedirs(OUT, exist_ok=True)
def adb(*a, binary=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=60).stdout
    return r if binary else r.decode(errors="replace")
def version(): return (re.findall(r"versionName=(\S+)", adb("shell", "dumpsys", "package", APP)) or ["none"])[0]
def picture(name): open(f"{OUT}/{name}.png", "wb").write(adb("exec-out", "screencap", "-p", binary=True))
def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    found = []
    for n in re.findall(r"<node [^>]*>", adb("shell", "cat", "/sdcard/ui.xml")):
        a = dict(re.findall(r'([\w-]+)="([^"]*)"', n))
        found.append((a.get("text", ""), a.get("package", ""), [int(x) for x in re.findall(r"\d+", a.get("bounds", ""))]))
    return found
def tap(what, package, seconds):
    """The first of [what] that is on screen."""
    what = [w.lower() for w in ([what] if isinstance(what, str) else what)]
    end = time.time() + seconds
    while time.time() < end:
        for text, pkg, b in nodes():
            # A slow emulator: "… isn't responding".
            if text == "Wait" and pkg == "android": adb("shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)); break
            if text.lower() in what and package in pkg:
                print("tap", text, pkg, flush=True); adb("shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)); return text
        # Further down the page, if at all.
        if package == APP: adb("shell", "input", "swipe", "540", "1500", "540", "900", "400")
        time.sleep(1)
    return False

before = version(); print("installed:", before, flush=True)
adb("shell", "appops", "set", APP, "REQUEST_INSTALL_PACKAGES", "allow")
adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
# The emulator shares this machine's address, and maybe others do too.
try: print("asking GitHub still allowed:", urllib.request.urlopen("https://api.github.com/zen", timeout=10).headers["x-ratelimit-remaining"], flush=True)
except Exception as e: print("asking GitHub:", e, flush=True)
adb("logcat", "-c")
adb("shell", "am", "start", "-n", f"{APP}/.MainActivity")
ok = tap("Settings", APP, 120)
# Or it finds a button of the page that is just leaving.
time.sleep(4)
# It may have found the release by itself; then there is nothing to check.
got = ok and tap(["Update", "Check now"], APP, 90)
for _ in range(4):
    if got != "Check now": break
    # A slow emulator may miss its time.
    time.sleep(5); got = tap(["Update", "Check now"], APP, 60)
ok = got == "Update"
picture("1-app")
ok = ok and tap("Update", "packageinstaller", 120)
for i in range(30 if ok else 0):
    if i in (0, 3, 10): picture(f"2-after-{i}")
    if version() != before: break
    time.sleep(2)
after = version(); picture("3-end")
print("on screen:", [t for t, _, _ in nodes() if t])
open(f"{OUT}/log.txt", "w").write(adb("logcat", "-d", "-v", "time"))
print("now installed:", after)
sys.exit(0 if ok and after != before else 1)
