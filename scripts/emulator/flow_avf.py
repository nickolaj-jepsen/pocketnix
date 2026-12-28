#!/usr/bin/env python3
"""The first screen on a phone with AVF (an API 36 emulator, which has the feature and no VM): the grants, the setup form, its way to a machine."""
import os
import re
import subprocess
import sys
import time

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
# Acting as a phone without AVF, on this x86_64 build with no QEMU either: nothing of AVF's asks, and the card says it can't.
def knob(id, value): return subprocess.run([PN, "control", "--serial", SERIAL, "knob", id, value], capture_output=True, text=True, timeout=60).stdout
knob("forceNoAvf", "true"); wait("can't run a VM"); time.sleep(1); shot("avf-force-no-avf"); t = " | ".join(texts())
ok("forceNoAvf: no grant", "pm grant" not in t and "Grant " not in t)
ok("forceNoAvf: no form", "User name" not in t)
knob("forceNoAvf", "false"); wait("Set up NixOS", True); time.sleep(1); t = " | ".join(texts())
ok("forceNoAvf off: the grants again", "pm grant" in t or "Grant " in t)
# The form's own way to a machine, at its end.
scroll_to("Or connect to a machine")
tap("Or connect to a machine"); wait("Address", True); time.sleep(1); shot("avf-add-form")
fill("Address", "10.0.2.2"); fill("User", user); fill("Port", "2298"); hide_ime()
line = adb("shell", "run-as", PKG, "cat", "files/ssh/id.pub").strip()
open(f"{M}/authorized_keys", "a").write(f"restrict,port-forwarding {line}\n")
tap("Connect")
wait("Trust this machine?"); ok("the fingerprint", open(f"{M}/fp2298").read().strip() in " | ".join(texts()))
tap("Trust and connect")
end = time.time() + 60
while time.time() < end and not re.search(r"phase=Running", dump()): time.sleep(1)
d = dump(); ok("connected", "phase=Running" in d, d.splitlines()[0][:60])
kinds = wait_strip("a first terminal", lambda k: "terminal" in k)
ok("the strip has the machine's first terminal alone", kinds == ["terminal"], str(kinds))
to_launcher(); wait("Disconnect", True); shot("avf-connected")
ok("no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
