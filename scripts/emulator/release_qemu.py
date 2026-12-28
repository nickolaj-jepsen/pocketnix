#!/usr/bin/env python3
"""The release APK (R8) starting QEMU on the same emulator: the command line's resource, the native spawn and wait, QMP's quit. Its disk is an empty file, so the firmware stays at its menu: nothing here needs a guest."""
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

PKG = "dev.nickolaj.pocketnix"
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
def children(): return [l for l in adb("shell", "ps", "-A", "-o", "ARGS").splitlines() if "libqemu-system" in l or "libvhost-device" in l]
adb("shell", "am", "force-stop", "dev.nickolaj.pocketnix.debug")
adb("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
wait("Set up Linux on this phone", True); t = " | ".join(texts())
ok("release: the form says what a boot takes, and no grants", "emulated" in t and "pm grant" not in t)
adb("shell", "am", "force-stop", PKG)
adb("root"); time.sleep(3); adb("wait-for-device")
uid = adb("shell", "stat", "-c", "%U", f"/data/data/{PKG}").strip()
disk = f"/data/data/{PKG}/files/disk.img"
adb("shell", f"truncate -s 64M {disk} && chown {uid}:{uid} {disk} && chmod 600 {disk} && restorecon {disk}")
adb("logcat", "-c")
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
tap("Start", timeout=60)
wait("emulated", timeout=60); shot("release-qemu-booting"); ok("release: the banner", True)
end = time.time() + 120
while time.time() < end and len(children()) < 2: time.sleep(2)
c = children(); ok("release: QEMU and its helper run", len(c) == 2, str([x[:60] for x in c]))
lc = adb("logcat", "-d")
ok("release: the engine's up", re.search(r"VM running", lc) is not None or "Booting" in " ".join(texts()))
ok("release: nothing failed loading", "no /pocketnix-qemu-argv.json" not in lc and "UnsatisfiedLinkError" not in lc)
out = adb("shell", f"cat /data/data/{PKG}/files/qemu/qemu.log /data/data/{PKG}/files/qemu/vsock.log")
ok("release: no error from the children", "rror" not in out, out[:200])
time.sleep(30)
ok("release: they stay up", len(children()) == 2)
# With no window open and no terminal running it doesn't ask.
tap("Stop"); shot("release-qemu-stop")
end = time.time() + 60
while time.time() < end and children(): time.sleep(2)
ok("release: Stop ends both, without a guest to ask", not children())
wait("Start", True, 60); ok("release: back to Start", "The VM failed" not in texts(), str(texts())[:120])
ok("release: no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
