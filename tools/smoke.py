"""Drives the debug build on a connected emulator and records screenshots, saved media and the log in ./out."""
import pathlib
import re
import subprocess
import time

PKG = "io.github.sensengutierrez.lumacam"
OUT = pathlib.Path("out")
OUT.mkdir(exist_ok=True)
notes = []


def adb(*a, binary=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=120)
    return r.stdout if binary else (r.stdout + r.stderr).decode(errors="replace")


def note(s):
    print(s, flush=True)
    notes.append(s)
    (OUT / "notes.txt").write_text("\n".join(notes))


def shot(name):
    (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    note(f"shot {name} pid={adb('shell', 'pidof', PKG).strip()}")


def ui():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    return adb("shell", "cat", "/sdcard/ui.xml")


def tap(label, wait=2.0):
    for _ in range(3):
        for node in re.findall(r"<node [^>]*>", ui()):
            if re.search(rf'(text|content-desc)="{re.escape(label)}"', node):
                x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
                tap.at = ((x1 + x2) // 2, (y1 + y2) // 2)
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                time.sleep(wait)
                return True
        time.sleep(1)
    note(f"NOT FOUND: {label}")
    return False


def clear_dialog():
    """Some other app "isn't responding": wave it away."""
    if "responding" in ui(): tap("Close app", 2) or tap("Wait", 2)


def media():
    return adb("shell", "ls -la /sdcard/DCIM/LumaCam")


note(adb("install", "-r", "app/build/outputs/apk/debug/app-debug.apk"))
for p in ("CAMERA", "RECORD_AUDIO"):
    adb("shell", "pm", "grant", PKG, "android.permission." + p)
adb("logcat", "-c")
# System dialogs about other apps would cover ours.
adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
adb("shell", "am", "force-stop", "com.google.android.apps.nexuslauncher")
SET = '<map><string name="author">Smoke Test</string><string name="passcode">smoke-code</string><int name="watermark" value="3" /></map>'
subprocess.run(["adb", "shell", f"run-as {PKG} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/lumacam.xml'"], input=SET.encode())
adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity")
time.sleep(12)
def rec(name, secs=7):
    # The running clock keeps uiautomator from reading the screen, so stop by tapping the same place.
    if tap("Start recording", secs):
        shot(name); adb("shell", "input", "tap", *map(str, tap.at)); time.sleep(8)
def mode(m, wait=5):
    # Neighbour by neighbour, because the strip shows only three tabs at a time.
    order = ["TIME-LAPSE", "SLO-MO", "CINEMATIC", "VIDEO", "PHOTO", "PORTRAIT", "PRODUCT", "MACRO", "NIGHT", "PANORAMA", "WORLD"]
    i, j = order.index(mode.now), order.index(m)
    while i != j:
        i += 1 if j > i else -1
        tap(order[i], 4)
    mode.now = m; time.sleep(wait)
mode.now = "PHOTO"; mode.shape = "4:3"
adb("shell", "am", "force-stop", PKG); adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", "--ez", "turn", "true", "--ez", "oval", "true"); time.sleep(10)
mode("WORLD", 6); shot("40_selfie_opened_itself")
tap("Take my photo", 14); shot("41_back_for_world")
for k in range(12):
    if "Finish turn" in ui(): break
    time.sleep(1)
shot("42_started_itself"); tap("Finish turn", 2); shot("43_early_press_ignored")
for k in range(70):
    if "world:" in adb("logcat", "-d", "-s", "LumaCam"): break
    time.sleep(4)
for k in range(40):
    if "+ Add me" in ui(): break
    time.sleep(4)
time.sleep(3); shot("44_result"); note(media())
tap("▶ World video", 20); shot("45_film_making")
t0 = time.time()
while time.time() - t0 < 600 and "_world.mp4" not in media():
    time.sleep(10)
note("film after %ds" % (time.time() - t0)); note(media()); time.sleep(3); shot("46_film_saved")
adb("shell", "sh -c 'cp /sdcard/DCIM/LumaCam/*_world.mp4 /sdcard/DCIM/world_test.mp4'")
# A second world, stopped by pressing twice while it is still recording.
adb("shell", "input", "keyevent", "4"); time.sleep(3)
note("stop test")
# A Film look with strong film texture, from the Looks panel.
adb("shell", "am", "force-stop", PKG)
SET2 = SET.replace("</map>", '<string name="lut_id">asset:Film_Portrait_400.cube</string><int name="film_texture" value="3" /></map>')
subprocess.run(["adb", "shell", f"run-as {PKG} sh -c 'cat > shared_prefs/lumacam.xml'"], input=SET2.encode())
adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity"); time.sleep(10)
tap("Luma Looks", 3); shot("50_looks_film"); tap("Light", 2); tap("Strong", 2); shot("51_texture_strong")
tap("Luma Looks", 2)
tap("All controls", 2); shot("52_menu"); tap("All controls", 2)
tap("Take photo", 25); note("film:\n" + media())
adb("pull", "/sdcard/DCIM/LumaCam", str(OUT / "media"))
log = adb("logcat", "-d", "-v", "threadtime")
(OUT / "log.txt").write_text("\n".join(l for l in log.splitlines() if re.search(r"LumaCam|LutProc|AndroidRuntime|FATAL|lumacam\.", l))[-600000:])
note("CRASHED" if "FATAL EXCEPTION" in log else "no crash")
