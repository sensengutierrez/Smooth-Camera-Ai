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
            if re.search(rf'(text|content-desc)="{re.escape(label)}', node, re.I):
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
shot("01_start")
tap("Shutter", 6)
tap("LUT"); shot("02_lut_panel")
tap("Deep Mono", 4); shot("03_lut_on")
tap("Shutter", 8)
tap("Pro"); shot("04_pro")
note("photos:\n" + media())
tap("Video", 6); shot("05_video")
tap("Shutter", 6); shot("06_recording")
tap("Shutter", 5)
note("after video:\n" + media())
tap("Photo", 5)
tap("Flip", 6); shot("07_front")
tap("Shutter", 8)
tap("Open gallery", 4); shot("08_gallery")
adb("shell", "input", "tap", "180", "400"); time.sleep(5); shot("09_viewer")
tap("Older", 5); shot("10_older")
tap("Delete", 2); shot("11_delete")
tap("Delete", 3)
adb("shell", "input", "keyevent", "BACK"); adb("shell", "input", "keyevent", "BACK"); time.sleep(3)
note("LUT folder: " + adb("shell", f"ls -la /sdcard/Android/media/{PKG}/LUTs"))
adb("push", "docs/luts/Golden_Hour.cube", f"/sdcard/Android/media/{PKG}/LUTs/My_Own_Look.cube")
tap("Settings", 3); shot("12_settings")
tap("Check for updates", 5); shot("13_update_check")
adb("shell", "input", "keyevent", "BACK"); time.sleep(4)
tap("LUT"); shot("14_dropped_lut")
adb("shell", "input", "swipe", "900", "1650", "100", "1650"); time.sleep(1); shot("15_dropped_lut_scrolled")
tap("My Own Look", 4); shot("16_own_look")
adb("shell", "input", "keyevent", "HOME"); time.sleep(2)
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(6); shot("17_resumed")
note("final media:\n" + media())
adb("pull", "/sdcard/DCIM/LumaCam", str(OUT / "media"))
log = adb("logcat", "-d", "-v", "brief")
(OUT / "log.txt").write_text("\n".join(
    l for l in log.splitlines() if re.search(r"LumaCam|LutProcessor|lumacam|AndroidRuntime|CameraX|Recorder|eglCreate", l))[-400000:])
note("CRASHED" if "FATAL EXCEPTION" in log else "no crash")
