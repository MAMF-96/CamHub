"""Updates the installed app to the newest release the way a user does: taps Update in the app, then in Android's question.
Needs a running emulator or phone with internet, and an older Cam Hub on it. Pictures and log go to update-test/."""
import os, re, subprocess, sys, time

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
    end = time.time() + seconds
    while time.time() < end:
        for text, pkg, b in nodes():
            if text.lower() == what.lower() and package in pkg:
                print("tap", text, pkg, flush=True); adb("shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)); return True
        # Further down the page, if at all.
        if package == APP: adb("shell", "input", "swipe", "540", "1500", "540", "900", "400")
        time.sleep(1)
    return False

before = version(); print("installed:", before, flush=True)
adb("shell", "appops", "set", APP, "REQUEST_INSTALL_PACKAGES", "allow")
adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
adb("logcat", "-c")
adb("shell", "am", "start", "-n", f"{APP}/.MainActivity")
ok = tap("Settings", APP, 60) and tap("Check now", APP, 60) and tap("Update", APP, 60)
picture("1-app")
ok = ok and tap("Update", "packageinstaller", 120)
for i in range(30):
    if i in (0, 3, 10): picture(f"2-after-{i}")
    if version() != before: break
    time.sleep(2)
after = version(); picture("3-end")
print("on screen:", [t for t, _, _ in nodes() if t])
open(f"{OUT}/log.txt", "w").write(adb("logcat", "-d", "-v", "time"))
print("now installed:", after)
sys.exit(0 if ok and after != before else 1)
