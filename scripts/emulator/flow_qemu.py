#!/usr/bin/env python3
"""The local guest on an API 34 emulator without AVF: the debug APK's arm64 libraries, under the image's translation. The first screen, the tile, the real setup from this VERSION's release, QEMU booting the disk as far as this emulator can, and a checkpoint of it made, discarded, cut short and kept."""
import json
import os
import re
import subprocess
import sys
import time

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
wait("Set up Linux on this phone", True); time.sleep(1); shot("qemu-setup"); t = " | ".join(texts())
ok("the form", "User name" in t or "Download and set up" in t)
ok("no grant step", "pm grant" not in t and "Grant " not in t)
ok("no can't-run card", "can't run a VM" not in t)
ok("it says what a boot takes", "emulated" in t and "minutes" in t)
ok("and offers a machine", "Connect to a machine" in t)
# On to the form's end, where the adb command would be.
scroll_to("Download and set up"); adb("shell", "input", "swipe", "540", "1400", "540", "400", "300"); time.sleep(1); t = " | ".join(texts())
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
adb("shell", "input", "keyevent", "KEYCODE_HOME"); gone("Set up Linux on this phone")
click_tile()
wait("Set up Linux on this phone", True); adb("shell", "cmd", "statusbar", "collapse"); time.sleep(1)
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

# A checkpoint: the only run of AndroidDiskFs on Android, its lseek above all. The guest is off, so the disk is still.
DISK, COPY = "files/disk.img", "files/disk.checkpoint"
def sh(script, check=True): return adb("shell", "run-as", PKG, "sh", "-c", f"'{script}'", check=check).strip()
def there(path): return sh(f"[ -e {path} ] && echo yes || echo no") == "yes"
def stat(fmt, path): return int(sh(f"stat -c {fmt} {path}"))
def digest(path): return sh(f"sha256sum < {path}").split()[0]
def call(method, *extra): return adb("shell", "content", "call", "--uri", f"content://{PKG}.control", "--method", method, *extra, check=False)
def checkpoint(method):
    out = call("checkpoint", "--arg", method)
    if "ok=true" not in out: raise RuntimeError(f"checkpoint {method}: {out}")
def settled(what):
    """Waits for the operation's end, which must leave no failure."""
    line = next(l for l in await_dump(r"(?m)^checkpoint .*work=none", 900).splitlines() if l.startswith("checkpoint "))
    ok(what, line.endswith("failure=null"), line)
def pid(): return adb("shell", "pidof", PKG, check=False).strip()
def holds(get, tries=60):
    for _ in range(tries):
        if get(): return True
        time.sleep(1)
    return False
def foreground():
    """The app's services in the foreground, by class."""
    out = adb("shell", "dumpsys", "activity", "services", PKG)
    return sorted(m[1] for r in out.split("* ServiceRecord{")[1:] if "isForeground=true" in r and (m := re.search(r"\.service\.(\w+)", r)))
def service_log():
    """The app's services entering (start) and leaving (stop) the foreground since the events' log was cleared, in order."""
    return re.findall(r"am_foreground_service_(start|stop).*?" + re.escape(PKG) + r"/\S*?\.(\w+),", adb("logcat", "-d", "-b", "events"))
def kill_mid_copy(what):
    """The app dies with part of a copy written, which its next start deletes."""
    checkpoint("take")
    ok(f"{what}: a part is being written", holds(lambda: there(f"{COPY}.part") and stat("%b", f"{COPY}.part") > 0, 600))
    old = pid()
    adb("shell", "run-as", PKG, "kill", "-9", old)
    # A start before Android knows of the death goes to the process that's gone.
    holds(lambda: pid() != old)
    ok(f"{what}: the app died in mid copy", there(f"{COPY}.part") and not there(COPY))
    ok(f"{what}: it starts again", holds(lambda: adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity") and pid() not in ("", old)))
    ok(f"{what}: the next start deletes the part", holds(lambda: not there(f"{COPY}.part")) and not there(COPY))

def checkpoints(own):
    """Every step of it, with the VM in a process of its [own] or the app's."""
    at = "its own process" if own else "the app's process"
    if "ok=true" not in call("knob", "--arg", "vmProcess", "--extra", f"value:s:{'true' if own else 'false'}"): raise RuntimeError("no vmProcess knob")
    def said(name, c, detail=""): ok(f"{at}: {name}", c, detail)
    def done(what): settled(f"{at}: {what}")
    said("no QEMU while its disk is copied", holds(lambda: not children(), 120))
    mark = there("files/disk.balloon")
    start = time.time()
    checkpoint("take"); done("a checkpoint is made")
    print(f"the copy took {time.time() - start:.0f} s", flush=True)
    said("it's the disk, byte for byte", sh(f"cmp {DISK} {COPY} && echo same", check=False) == "same")
    was, has = stat("%b", DISK), stat("%b", COPY)
    said("its holes stayed holes", 0 < has <= was * 1.02, f"{has} blocks of the disk's {was}, both {stat('%s', DISK)} and {stat('%s', COPY)} bytes long")
    said("no part or temporary note is left", not there(f"{COPY}.part") and not there(f"{COPY}.json.tmp"))
    said("its note names it", json.loads(sh(f"cat {COPY}.json"))["inode"] == stat("%i", COPY))
    said("the disk keeps its balloon mark", there("files/disk.balloon") == mark)
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
    tap("Menu"); tap(" ·", False); wait("Details", True); scroll_to("Checkpoint"); shot(f"qemu-checkpoint-page-{own}"); tap("Checkpoint")
    wait("Restore…", True); shot(f"qemu-checkpoint-{own}"); t = " | ".join(texts())
    said("its sheet offers both ways out", "Delete…" in t and "Restore…" in t)
    tap("Restore…"); wait("is lost", False); shot(f"qemu-checkpoint-discard-{own}")
    said("a discard asks once more, and nothing has happened by then", there(COPY))
    adb("shell", "input", "keyevent", "KEYCODE_BACK"); gone("is lost"); tap("Close")
    said("no to it leaves the checkpoint", there(COPY))
    before = digest(DISK)
    sh(f"printf X | dd of={DISK} bs=1 seek=4096 conv=notrunc 2>/dev/null")
    said("the disk changed", digest(DISK) != before)
    copied = stat("%i", COPY)
    checkpoint("discard"); done("the checkpoint is discarded")
    said("the disk is what it was", digest(DISK) == before and stat("%i", DISK) == copied)
    said("nothing of the checkpoint is left", not there(COPY) and not there(f"{COPY}.json"))
    said("no mark vouches for the disk that came back", not there("files/disk.balloon"))

    kill_mid_copy(at)
    said("the disk is whole after that", digest(DISK) == before)
    checkpoint("take"); done("a checkpoint after that"); checkpoint("keep"); done("and kept")
    said("keeping deletes the copy alone", not there(COPY) and not there(f"{COPY}.json") and digest(DISK) == before)

    keeper = ["VmHostService"] if own else ["VmService"]
    click_tile()
    await_dump(r"state=Running", 240); said("the disk that came back boots", f"vm process={'own' if own else 'app'}" in dump().splitlines())
    # Out of sight, where Android may refuse a service that isn't there already.
    for method in ("take", "discard"):
        adb("logcat", "-b", "events", "-c")
        checkpoint(method); done(f"{method} of a running guest")
        log = service_log()
        if own:
            # A discard can be over before the guest's process ends, whose service then never goes.
            said(f"{method}: the app's service is there before the guest's goes", log[:1] == [("start", "VmService")], str(log))
        else:
            said(f"{method}: the app's service never leaves", ("stop", "VmService") not in log, str(log))
        d = dump(); said(f"{method} starts it again after", "state=Running" in d and len(children()) == 2, d.splitlines()[0][:80])
        said(f"{method} leaves the guest to the service that keeps it", holds(lambda: foreground() == keeper, 20), str(foreground()))
    click_tile()
    await_dump(r"state=Stopped", 180)
    said("no service is left once it's off", holds(lambda: not foreground(), 30), str(foreground()))

checkpoints(False)
checkpoints(True)
ok("no crash", PKG not in adb("logcat", "-d", "-b", "crash"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
