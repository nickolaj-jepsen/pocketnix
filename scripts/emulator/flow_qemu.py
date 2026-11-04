#!/usr/bin/env python3
"""The local guest on an API 34 emulator without AVF: the debug APK's arm64 libraries, under the image's translation. The first screen, the tile, the real setup from this VERSION's release, and QEMU booting the disk as far as this emulator can."""
import json, os, re, subprocess, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *
PN = os.environ["POCKETNIX_BIN"]
PKG = "dev.nickolaj.pocketnix.debug"
# Twice emulated: far longer than any phone's boot.
BOOT_S = 600
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
def ctl(*a, timeout=120):
    r = subprocess.run([PN, "control", "--serial", SERIAL, *a], capture_output=True, text=True, timeout=timeout)
    return r.stdout + r.stderr
def dump(lines=3): return ctl("dump", "--lines", str(lines))
def await_dump(pat, timeout=120):
    end = time.time() + timeout
    while time.time() < end:
        d = dump()
        if re.search(pat, d): return d
        time.sleep(5)
    raise RuntimeError(f"no {pat} in {dump()[:800]}")
def await_console(text, timeout):
    end = time.time() + timeout
    while time.time() < end:
        if text in dump(40): return
        time.sleep(5)
    raise RuntimeError(f"no '{text}' on the console: {dump(10)[-800:]}")
def children(): return [l for l in adb("shell", "ps", "-A", "-o", "ARGS").splitlines() if "libqemu-system" in l or "libvhost-device" in l]
def record(): return json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json"))["guests"][0]

ok("no AVF here", "virtualization_framework" not in adb("shell", "pm", "list", "features"))
ok("arm64 libraries", "primaryCpuAbi=arm64-v8a" in adb("shell", "dumpsys", "package", PKG))
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
wait("Set up NixOS", True); time.sleep(1); shot("qemu-setup"); t = " | ".join(texts())
ok("the form", "User name" in t or "Download and set up" in t)
ok("no grant step", "pm grant" not in t and "Grant " not in t)
ok("no can't-run card", "can't run a VM" not in t)
ok("it says what a boot takes", "emulated" in t and "minutes" in t)
scroll_to("Or connect to a machine"); t = " | ".join(texts())
ok("and offers a machine", "Or connect to a machine" in t)
ok("no provision, which is adb", "pocketnix provision" not in t)
d = dump(); ok("the local engine is QEMU", "localEngine=qemu" in d, [l for l in d.splitlines() if l.startswith("guests")][0])
ok("the record still says what it said", record()["engine"] == "avf", str(record()))
m = ctl("knob"); ok("no engine to choose", not re.search(r"^engine\b", m, re.M))

# No disk yet: the tile's tap opens the setup rather than failing a start.
tile = f"{PKG}/dev.nickolaj.pocketnix.service.VmTileService"
adb("shell", "cmd", "statusbar", "add-tile", tile)
# Only a shown tile acts on its click; one behind a closed panel saves them up.
def click_tile():
    adb("shell", "cmd", "statusbar", "expand-settings"); time.sleep(2)
    adb("shell", "cmd", "statusbar", "click-tile", tile); time.sleep(2)
    adb("shell", "cmd", "statusbar", "collapse")
adb("shell", "input", "keyevent", "KEYCODE_HOME"); gone("Set up NixOS")
click_tile()
wait("Set up NixOS", True); adb("shell", "cmd", "statusbar", "collapse"); time.sleep(1)
d = dump(); ok("the tile opens the app and starts nothing", "state=Stopped" in d, d.splitlines()[0][:80])

# The real form, with nothing granted and no adb in the way.
adb("shell", "input", "swipe", "540", "600", "540", "1800", "300"); time.sleep(1)
fill("User name", "alice"); hide_ime(); scroll_to("Download and set up"); shot("qemu-form-filled")
start = time.time()
tap("Download and set up")
d = await_dump(r"state=Running", 1800); ok("setup made the disk and started the guest", True, f"{time.time() - start:.0f} s; " + d.splitlines()[0][:80])
wait("emulated"); shot("qemu-booting"); ok("the banner says what a boot takes", True)
c = children(); ok("QEMU and its helper run", len(c) == 2, str([x[:60] for x in c]))
ok("the record still says what it said, after a setup", record()["engine"] == "avf")

# QEMU under a translator: a first boot outlasts the device timeouts around 10 minutes in, so no agent ever answers here.
start = time.time()
await_console("Booting initrd of NixOS", BOOT_S); ok("the firmware and the kernel booted the disk", True, f"{time.time() - start:.0f} s after the disk")
shot("qemu-console")

# With a disk the tile acts: it stops this guest, and starts it again.
adb("shell", "input", "keyevent", "KEYCODE_HOME")
click_tile()
d = await_dump(r"state=Stopped", 180); ok("the tile stops the guest", True)
for _ in range(30):
    if not children(): break
    time.sleep(2)
ok("no child left", not children())
click_tile()
d = await_dump(r"state=Running", 120); ok("the tile starts the guest", "localEngine=qemu" in d)
click_tile()
await_dump(r"state=Stopped", 180)
ok("no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
