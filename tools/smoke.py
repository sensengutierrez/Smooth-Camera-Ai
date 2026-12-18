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
clear_dialog(); shot("01_start")
tap("All controls"); shot("02_menu"); tap("All controls", 1)
tap("Live photo", 3); tap("Smart AI", 0.5); shot("02b_smart_live"); time.sleep(3); tap("Take photo", 1); shot("02c_live_taken"); time.sleep(22); note("live:\n" + media())
tap("Open gallery", 5); shot("02d_gallery_live"); adb("shell", "input", "tap", "180", "400"); time.sleep(3); shot("02e_live_playing"); time.sleep(6); shot("02f_live_over"); tap("Share", 2); shot("02f2_share"); tap("Moving video (works everywhere)", 6); shot("02f3_sheet"); adb("shell", "input", "keyevent", "4"); time.sleep(2); tap("Back", 3); tap("Back", 3)
tap("All controls"); tap("Touch shot", 1); shot("02g_touch_on"); tap("All controls", 1); adb("shell", "input", "tap", "400", "900"); time.sleep(16); note("touch:\n" + media())
adb("root"); time.sleep(4)
newest = [l.split()[-1] for l in media().splitlines() if l.endswith(".jpg") and "normal" not in l][-1]
for f in (f"/sdcard/DCIM/LumaCam/{newest}",):
    adb("shell", "am", "start", "-n", f"{PKG}/.SettingsActivity", "--es", "prove", f"file://{f}"); time.sleep(14); shot("02j_proof"); tap("OK", 2); adb("shell", "input", "keyevent", "4"); time.sleep(3)
tap("All controls"); tap("Touch shot", 1); tap("Settings", 4); shot("02h_settings"); adb("shell", "input", "swipe", "500", "1500", "500", "300"); time.sleep(2); shot("02i_owner"); adb("shell", "input", "keyevent", "4"); time.sleep(4)
if "Reset all to Auto" in ui() or "Touch shot" in ui(): tap("All controls", 1)
tap("Live photo", 2); tap("Smart AI", 3)
tap("All controls"); tap("AI &amp; style"); tap("Luma Natural"); shot("03_style"); tap("Smart AI", 2); tap("Smart AI", 2); tap("All controls", 2); tap("All controls", 2)
tap("Take photo", 15); note("style:\n" + media())
mode("PORTRAIT"); shot("04_portrait_ai"); tap("Take photo", 20)
tap("Depth ƒ4.2", 2); shot("04b_portrait_panel"); tap("Focus spot", 3); shot("05_portrait_spot")
adb("shell", "input", "tap", "300", "500"); time.sleep(1); adb("shell", "input", "tap", "300", "500"); time.sleep(3)
shot("06_spot_moved"); tap("Take photo", 15)
mode("MACRO"); shot("06b_macro"); tap("Take photo", 10)
mode("NIGHT"); shot("07_night"); tap("Take photo", 30); shot("08_night_done"); note("photos:\n" + media())
mode("VIDEO"); shot("09a_video"); tap("Super steady", 5); rec("09_video"); tap("Steady", 4)
mode("CINEMATIC"); shot("10_cinematic"); rec("11_cinematic_rec")
mode("SLO-MO"); shot("12_slow"); tap("Start recording", 6); shot("12a_after_refusal"); tap("Start recording", 6); shot("12a2_after_second"); rec("12b_slow_rec", 9); shot("12bb_back_to_view"); tap("Zoom 2×", 3); shot("12c_slow_zoom")
mode("TIME-LAPSE"); shot("13_lapse"); tap("5×", 2); shot("13b_hint")
rec("14_lapse_rec", 40); tap("30×", 2); rec("14b_lapse30", 75); tap("2×", 2); rec("14c_lapse2", 12); note("video:\n" + media())
mode("PHOTO"); tap("Switch camera", 6); mode("PORTRAIT"); tap("AI", 4); shot("15_front_portrait")
tap("Take photo", 20); tap("Switch camera", 5); mode("PHOTO")
for s in ("Full", "16:9", "1:1", "4:3"):
    if mode.shape != s:
        tap("Shape " + mode.shape, 2)
        if s == "Full": shot("15b_shapes")
        tap("Shape " + s, 6); shot("15c_" + s.replace(":", "x")); tap("Take photo", 9); mode.shape = s
mode("VIDEO"); tap("Shape 16:9", 2); tap("Shape 1:1", 6); rec("15d_square_video"); tap("Shape 1:1", 2); tap("Shape Full", 6); rec("15e_full_video"); tap("Shape Full", 2); tap("Shape 16:9", 5); mode("PHOTO")
tap("Lens effects", 2); tap("Planet", 4); shot("16_planet")
tap("Tunnel", 3); tap("Lens effects", 2); shot("16a_tunnel"); tap("Take photo", 12); tap("Lens effects", 2)
tap("Fisheye", 3); tap("Dark corners", 3); tap("Lens effects", 2); shot("16b_fish_dark"); tap("Take photo", 12); tap("Lens effects", 2)
tap("Small circle", 3); tap("Lens effects", 2); shot("16c_fish_circle")
tap("Lens effects", 2); tap("Action", 4); shot("16d_action"); tap("Lens effects", 2); tap("Take photo", 15)
mode("VIDEO"); rec("16e_action_rec"); tap("Lens effects", 2); tap("Normal", 2); tap("Lens effects", 2); mode("PHOTO")
tap("Open gallery", 5); shot("17_gallery")
adb("shell", "input", "tap", "180", "400"); time.sleep(6); shot("18_viewer"); tap("Older ›", 4); tap("◎ Edit", 15); shot("18b_focus"); adb("shell", "input", "tap", "250", "900"); time.sleep(5); shot("18c_focus_moved"); tap("Save copy", 12); shot("18d_focus_saved")
note("final:\n" + media())
# The front camera plays a lens that the phone leaves out of its list.
adb("shell", "am", "force-stop", PKG)
adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", "--ez", "fakewide", "true", "--ez", "turn", "true"); time.sleep(10); shot("19_hidden_main")
tap("Zoom 0.5×", 8); shot("19b_hidden_wide"); tap("Take photo", 12); tap("Zoom 1×", 7); tap("Zoom 0.5×", 8); shot("19b2_wide_matched"); mode.now = "PHOTO"; mode("VIDEO"); rec("19c_hidden_rec")
tap("Zoom 1×", 6); shot("19d_back_to_main")
mode("SLO-MO"); tap("Zoom 0.5×", 8); shot("19e_slow_wide"); tap("Zoom 1×", 6)
mode("MACRO"); tap("Lens 1", 6) if "Lens 1" in ui() else None; shot("19f_macro_wide"); tap("Main", 5)
mode("PANORAMA"); shot("19g_pano"); tap("Start turn", 12); shot("19h_pano_turning"); adb("shell", "input", "tap", *map(str, tap.at)); time.sleep(25); shot("19i_pano_done")
mode("WORLD"); shot("20_world"); tap("Start turn", 12); shot("20b_turning"); time.sleep(110); shot("20c_done"); tap("Open gallery", 5); shot("20d_gallery")
adb("shell", "am", "force-stop", PKG); adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", "--ez", "turn", "true", "--ez", "oval", "true"); time.sleep(10)
mode("WORLD"); shot("20_world"); time.sleep(8)
tap("Voice: English", 4); shot("20v_voice"); tap("Voice: Tagalog", 2); tap("Voice: Off", 3)
shot("20c_pills"); tap("Start turn", 8); shot("20d_selfie_first"); tap("Take my photo", 5); shot("20d2_tilt"); time.sleep(5); shot("20d3_joining"); time.sleep(6); shot("20e_back_for_world"); time.sleep(8); shot("20f_turning")
for k in range(70):
    if "world:" in adb("logcat", "-d", "-s", "LumaCam"): break
    time.sleep(4)
for k in range(40):
    if "+ Add me" in ui(): break
    time.sleep(4)
time.sleep(3); shot("21_opened_itself"); note(media())
for k in range(4):
    if re.search(r"_planet\.jpg", ui()): break
    tap("Older ›", 4)
tap("+ Add me", 9); shot("22_me"); tap("On a stick", 3); shot("22b_stick"); tap("Standing", 3)
tap("Take my photo", 12); shot("23_added"); adb("shell", "input", "swipe", "540", "700", "800", "1000", "600"); time.sleep(2); shot("23b_dragged"); tap("Flip", 2); shot("23c_flipped"); tap("Save", 10); shot("24_saved")
for k in range(3):
    if "Back" in ui(): adb("shell", "input", "keyevent", "4"); time.sleep(4)
shot("25_main_again")
if "All controls" not in ui(): adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5); shot("25b_main")
tap("All controls", 2); tap("Watermark", 6); shot("26_watermark"); 
for k, v in enumerate((("Glow", "Signature"), ("Neon", "Playful"), ("Edge glow", "Elegant"), ("Metal", "Classic"))):
    tap(v[0], 1); tap(v[1], 1); shot(f"26{k}_{v[0].replace(' ', '')}")
tap("Done", 4); shot("27_main")
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5); mode.now = mode.now
tap("All controls"); tap("Art", 2); shot("30_art_panel"); tap("Pencil", 2); shot("30b_pencil"); tap("All controls", 1)
tap("Take photo", 25); note("art:\n" + media())
tap("Open gallery", 5); adb("shell", "input", "tap", "180", "400"); time.sleep(4); tap("✎ Art", 6); shot("31_art_screen")
tap("Comic", 10); shot("31b_comic"); tap("Neon", 10); shot("31c_neon"); tap("Colour pop", 20); shot("31d_pop"); tap("Dream glow", 15); shot("31e_dream")
tap("Save copy", 20); shot("32_saved")
adb("pull", "/sdcard/DCIM/LumaCam", str(OUT / "media"))
log = adb("logcat", "-d", "-v", "threadtime")
(OUT / "log.txt").write_text("\n".join(l for l in log.splitlines() if re.search(r"LumaCam|LutProc|AndroidRuntime|FATAL|lumacam\.", l))[-600000:])
note("CRASHED" if "FATAL EXCEPTION" in log else "no crash")
