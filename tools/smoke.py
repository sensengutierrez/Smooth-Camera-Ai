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
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                time.sleep(wait)
                return True
        time.sleep(1)
    note(f"NOT FOUND: {label}")
    return False


def media():
    return adb("shell", "ls -la /sdcard/DCIM/LumaCam")


note(adb("install", "-r", "app/build/outputs/apk/debug/app-debug.apk"))
for p in ("CAMERA", "RECORD_AUDIO"):
    adb("shell", "pm", "grant", PKG, "android.permission." + p)
adb("logcat", "-c")
adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity")
time.sleep(12)
def rec(name):
    tap("Start recording", 7); shot(name); tap("Stop recording", 6)
shot("01_start")
tap("All controls"); shot("02_menu")
tap("AI Enhance", 1); tap("HDR", 1); shot("03_menu_on")
tap("All controls", 1)
tap("Take photo", 16); note("hdr+ai:\n" + media())
tap("LUT looks", 4); shot("04_lut")
tap("Ember", 5); shot("05_ember")
tap("Lens effects", 2); shot("06_fx")
tap("Planet", 5); shot("07_planet")
tap("Lens effects", 2); tap("Take photo", 12); shot("08_planet_shot")
tap("VIDEO", 5); shot("09_planet_video"); rec("10_planet_rec"); note("video:\n" + media())
tap("Lens effects", 2); tap("Fisheye", 4); tap("Lens effects", 2); shot("11_fisheye")
tap("PORTRAIT", 5); shot("12_portrait"); tap("Take photo", 12)
tap("PHOTO", 3); tap("All controls"); tap("Pro", 3); shot("13_pro")
tap("All controls"); tap("All controls", 1); tap("Switch camera", 6); shot("14_front"); tap("Take photo", 12)
tap("Open gallery", 5); shot("15_gallery")
adb("shell", "input", "tap", "180", "400"); time.sleep(5); tap("✦ Enhance", 10); shot("16_enhance")
tap("Save copy", 5); shot("17_saved")
note("final:\n" + media())
# Hold the phone sideways: the planet has to follow.
adb("shell", "input", "keyevent", "BACK"); time.sleep(1); adb("shell", "input", "keyevent", "BACK"); time.sleep(3)
tap("Switch camera", 5); tap("VIDEO", 5); tap("Lens effects", 2); tap("Planet", 4); tap("Lens effects", 2)
note(adb("emu", "sensor", "set", "acceleration", "9.8:0:0")); time.sleep(5); shot("18_sideways")
rec("19_sideways_rec")
adb("pull", "/sdcard/DCIM/LumaCam", str(OUT / "media"))
log = adb("logcat", "-d", "-v", "threadtime")
(OUT / "log.txt").write_text("\n".join(l for l in log.splitlines() if re.search(r"LumaCam|LutProc|AndroidRuntime|FATAL|lumacam\.", l))[-600000:])
note("CRASHED" if "FATAL EXCEPTION" in log else "no crash")
