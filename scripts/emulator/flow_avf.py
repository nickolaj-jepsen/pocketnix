#!/usr/bin/env python3
"""The first screen on a phone with AVF (an API 36 emulator, which has the feature and no VM): the grants, the setup form, its way to a machine."""
import os, re, subprocess, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *
M = MACHINE; PKG = "dev.nickolaj.pocketnix.debug"; PN = os.environ["POCKETNIX_BIN"]
user = subprocess.run(["id", "-un"], capture_output=True, text=True).stdout.strip()
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
def dump():
    return subprocess.run([PN, "control", "--serial", SERIAL, "dump", "--lines", "3"], capture_output=True, text=True, timeout=60).stdout
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
wait("Set up NixOS", True); time.sleep(1); shot("avf-setup"); t = " | ".join(texts())
ok("the grants are listed with their fix", "pm grant" in t or "Grant " in t)
ok("no can't-run card", "can't run a VM" not in t)
ok("the setup form", "Download and set up" in t or "User name" in t)
# The form's own way to a machine, at its end.
for _ in range(6):
    if find("Or connect to a machine", True) is not None: break
    adb("shell", "input", "swipe", "540", "1800", "540", "600", "300")
    time.sleep(1)
tap("Or connect to a machine"); wait("Host", True); time.sleep(1); shot("avf-add-form")
fill("Host", "10.0.2.2"); fill("User", user); fill("Port", "2298"); hide_ime()
line = adb("shell", "run-as", PKG, "cat", "files/ssh/id.pub").strip()
open(f"{M}/authorized_keys", "a").write(f"restrict,port-forwarding {line}\n")
tap("Save")
wait("Trust this machine?"); ok("the fingerprint", open(f"{M}/fp2298").read().strip() in " | ".join(texts()))
tap("Trust and connect")
end = time.time() + 60
while time.time() < end and not re.search(r"phase=Running", dump()): time.sleep(1)
d = dump(); ok("connected", "phase=Running" in d, d.splitlines()[0][:60])
wait("Disconnect", True); shot("avf-connected")
ok("no console tab on the machine", "console" not in texts())
ok("no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
