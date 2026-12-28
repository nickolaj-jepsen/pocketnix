#!/usr/bin/env python3
"""The release APK (R8) on the same emulator: first screen, add form, fingerprint, connection. Nothing scripted exists there. Its only libraries are arm64, so under the image's translation it has QEMU: the setup form, and no card."""
import os
import re
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

M = MACHINE
PKG = "dev.nickolaj.pocketnix"
user = subprocess.run(["id", "-un"], capture_output=True, text=True).stdout.strip()
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
adb("shell", "am", "force-stop", "dev.nickolaj.pocketnix.debug")
adb("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
wait("Set up Linux on this phone", True); t = " | ".join(texts())
ok("release: the form, no grants", "can't run a VM" not in t and "pm grant" not in t)
tap("Connect to a machine"); wait("Address", True)
fill("Address", "10.0.2.2"); fill("User", user); fill("Port", "2299"); hide_ime()
tap("Copy key"); tap("Connect")
wait("Trust this machine?"); fp = open(f"{M}/fp2299").read().strip(); t = " | ".join(texts())
ok("release: fingerprint shown", fp in t, fp)
tap("Trust and connect")
wait("refused the app's SSH key", timeout=60); ok("release: key refusal", True)
ok("release: a machine has no console to open", "Console" not in texts())
adb("root"); time.sleep(3); adb("wait-for-device")
line = adb("shell", "cat", f"/data/data/{PKG}/files/ssh/id.pub").strip()
open(f"{M}/authorized_keys", "a").write(f"restrict,port-forwarding {line}\n")
before = open(f"{M}/sshd2299.log").read().count("Accepted publickey")
# The debug app's sessions come back as pages, and none takes the focus from the launcher; a new terminal does.
tap("Try again"); wait("Disconnect", True, 60); tap("New terminal"); wait("Escape", True, 60); hide_ime(); wait("Keyboard", True); time.sleep(3)
log = open(f"{M}/sshd2299.log").read()
ok("release: logged in", log.count("Accepted publickey") > before)
ok("release: channels", "server_request_direct_streamlocal" in log)
t = texts(); ok("release: a terminal in front", "Keyboard" in t and "New terminal" not in t, str(t)[:120])
tap("Menu"); time.sleep(1); t = texts(); ok("release: Hosts on the menu", "Hosts" in t, str(t)[:120])
tap(" · ", False); wait("Details", True); t = texts(); ok("release: the machine's page has nothing of the phone's VM", "This machine" in t and not {"Console", "Reboot…", "System and updates"} & set(t), str(t)[:120]); adb("shell", "input", "keyevent", "KEYCODE_BACK")
ok("release: no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
lc = adb("logcat", "-d")
ok("release: no private key in logcat", not re.search(r"BEGIN OPENSSH PRIVATE KEY|PRIVATE KEY-----", lc))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
