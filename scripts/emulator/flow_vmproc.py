#!/usr/bin/env python3
"""The local VM in its own process (the `vmProcess` knob) on an API 34 emulator, as QEMU under the image's translation: which process is QEMU's parent, what a kill of either of the app's processes leaves, and what stays behind after a stop. On the disk flow_qemu.py set up, or an empty one, whose firmware has enough to say."""
import os
import re
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

PN = os.environ["POCKETNIX_BIN"]
PKG = "dev.nickolaj.pocketnix.debug"
VM = f"{PKG}:vm"
CONTROL = f"content://{PKG}.control"
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(f"{time.strftime('%T')} " + ("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
def until(what, get, timeout=60):
    """What get() answers once that's true; a failed check, and what it answered last, if it never is."""
    end = time.time() + timeout
    while True:
        got = get()
        if got or time.time() > end: break
        time.sleep(0.5)
    ok(what, got, "" if got else f"not in {timeout} s")
    return got
def ctl(*a):
    r = subprocess.run([PN, "control", "--serial", SERIAL, *a], capture_output=True, text=True, timeout=180)
    return r.stdout + r.stderr
def dump(lines=3): return ctl("dump", "--lines", str(lines))
def said(pat): return lambda: re.search(pat, dump())
def store_knob(value): return adb("shell", "content", "call", "--uri", CONTROL, "--method", "knob", "--arg", "vmProcess", "--extra", f"value:s:{value}")
# Read from the system alone: asking the app anything starts its process.
def processes():
    rows = [l.split(None, 3) for l in adb("shell", "ps", "-A", "-o", "PID,PPID,NAME,ARGS").splitlines()[1:]]
    return [(int(r[0]), int(r[1]), r[3]) for r in rows if len(r) == 4]
def pid(name): return next((p for p, _, args in processes() if args.split()[0] == name), 0)
# Their command lines start with the image's translator.
def qemus(): return [(p, parent) for p, parent, args in processes() if "libqemu-system" in args]
def children(): return [args for _, _, args in processes() if "libqemu-system" in args or "libvhost-device" in args]
def kill(p): adb("shell", "run-as", PKG, "kill", "-9", str(p))
def maps_ram(p): return "pocketnix-guest-ram" in adb("shell", "run-as", PKG, "cat", f"/proc/{p}/maps", check=False)
def fds(p): return len(adb("shell", "run-as", PKG, "ls", f"/proc/{p}/fd", check=False).split())
def notes():
    """The app's notifications up now, text by id."""
    out = {}
    for r in re.split(r"\n\s*NotificationRecord\(", adb("shell", "dumpsys", "notification", "--noredact").split("Notification List:")[-1])[1:]:
        m = re.match(r"\S+ pkg=(\S+) .*? id=(-?\d+) ", r)
        if m and m[1] == PKG:
            text = re.search(r"android\.text=\w+ \((.*?)\)\n", r, re.S)
            out[int(m[2])] = text[1] if text else ""
    return out
def foreground():
    """The app's services in the foreground, by class."""
    out = adb("shell", "dumpsys", "activity", "services", PKG)
    return sorted(m[1] for r in out.split("* ServiceRecord{")[1:] if "isForeground=true" in r and (m := re.search(r"\.service\.(\w+)", r)))
def action(name): adb("shell", "am", "start", "-n", f"{PKG}/dev.nickolaj.pocketnix.ControlActivity", "-a", f"dev.nickolaj.pocketnix.action.{name}", "--ez", "open", "false")
def app(): adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
def console():
    """The console tab's lines that say something."""
    return [l for l in re.findall(r"^\|\w+\| (.*)$", dump(400), re.M) if re.search(r"\w{4}", l)]
def stopped(what):
    until(f"{what}: Stopped", said(r"state=Stopped"), 90)
    until(f"{what}: QEMU and its helper are gone", lambda: not children(), 30)
    until(f"{what}: the VM's process is gone", lambda: not pid(VM), 20)
    until(f"{what}: no notification of a guest's is left", lambda: not {1, 3} & set(notes()), 20)
    ok(f"{what}: no service is left in the foreground", not foreground(), str(foreground()))
def running(what):
    """Waits for the VM in a process of its own; its pid and QEMU's."""
    until(f"{what}: Running", said(r"state=Running"), 240)
    v, q = pid(VM), qemus()
    ok(f"{what}: QEMU is the VM process's child", v and len(q) == 1 and q[0][1] == v, f":vm {v}, QEMU and its parent {q}")
    ok(f"{what}: the app says so", "vm process=own" in dump().splitlines())
    until(f"{what}: that process's service is in the foreground, and no other", lambda: foreground() == ["VmHostService"], 20)
    return v, q[0][0] if q else 0

app()
adb("shell", "run-as", PKG, "sh", "-c", "'mkdir -p files && { [ -f files/disk.img ] || truncate -s 64M files/disk.img; }'")
ok("the local engine is QEMU", "localEngine=qemu" in dump())

# The knob off: as ever, in the app's process.
store_knob("false")
action("START")
until("knob off: Running", said(r"state=Running"), 240)
main, q = pid(PKG), qemus()
ok("knob off: QEMU is the app's child", len(q) == 1 and q[0][1] == main, f"the app {main}, QEMU and its parent {q}")
ok("knob off: there is no other process", not pid(VM))
ok("knob off: the app says so", "vm process=app" in dump().splitlines())
ok("knob off: the app's own service keeps it", foreground() == ["VmService"] and 3 not in notes(), f"{foreground()} {notes()}")
action("STOP")
stopped("knob off")

# On.
store_knob("true")
action("START")
vm, qemu = running("knob on")
first = until("knob on: the console says something", console, 180)[:3]
print("the console's first words: " + repr(first), flush=True)
until("knob on: the notification is the VM process's", lambda: list(notes()) == [3], 20)
ok("knob on: both processes have the guest's RAM", maps_ram(vm) and maps_ram(pid(PKG)))
# The agent is dialled four times a second meanwhile, through the VM's process, and never answers.
was = fds(vm), fds(pid(PKG))
time.sleep(30)
now = fds(vm), fds(pid(PKG))
ok("knob on: neither process gathers descriptors", min(was) > 0 and max(n - w for n, w in zip(now, was, strict=True)) < 15, f"{was} then {now}")

# The app's process ends, with the app out of sight.
adb("shell", "input", "keyevent", "KEYCODE_HOME")
old = pid(PKG)
kill(old)
until("the app's process killed: the notification says what to do", lambda: "reconnect" in notes().get(3, ""), 20)
new = until("the app's process killed: Android starts it again", lambda: (p := pid(PKG)) != old and p, 90)
ok("the app's process killed: the VM stays", pid(VM) == vm and [p for p, _ in qemus()] == [qemu], f":vm {pid(VM)}, QEMU {qemus()}")
until("the app's process killed: the new one takes the VM up", said(r"state=Running"), 60)
ok("the app's process killed: as the VM in its own process", "vm process=own" in dump().splitlines())
ok("the app's process killed: the new one has the guest's RAM", maps_ram(pid(PKG)))
until("the app's process killed: the notification is the app's word again", lambda: 3 in notes() and "reconnect" not in notes()[3], 20)
app()
until("the app's process killed: the console replays", lambda: all(l in console() for l in first), 60)
shot("vmproc-adopted")
answer = adb("shell", "content", "call", "--uri", f"content://{PKG}.provision", "--method", "begin", "--arg", "1048576", check=False)
ok("a provision is refused", "the VM is running" in answer, answer.strip())

# Again, with the knob off by then: the disk's holder decides.
store_knob("false")
kill(pid(PKG))
until("the knob turned off and the app's process killed: the VM is taken up all the same", said(r"state=Running(.|\n)*vm process=own"), 60)
ok("the knob turned off: it's the same VM", [p for p, _ in qemus()] == [qemu], str(qemus()))
store_knob("true")
action("STOP")
stopped("a stop")
ok("a stop: the app let go of the guest's RAM", not maps_ram(pid(PKG)))

# Each start comes as soon as the app says Stopped, when the last VM's process may still be ending.
for n in range(3):
    action("START")
    running(f"restart {n + 1}")
    action("STOP")
    until(f"restart {n + 1}: Stopped", said(r"state=Stopped"), 60)
action("START")
vm, qemu = running("after the restarts")

# The VM's process ends.
main = pid(PKG)
kill(vm)
until("the VM's process killed: the app shows Failed", said(r"phase=Failed.*powered off the VM"), 30)
ok("the VM's process killed: the app stays", pid(PKG) == main)
until("the VM's process killed: QEMU is gone", lambda: not children(), 20)
time.sleep(5)
ok("the VM's process killed: nothing brings it back", not pid(VM) and not foreground() and 3 not in notes(), f":vm {pid(VM)} {foreground()} {notes()}")
action("START")
running("a start after that")
action("STOP")
stopped("the last stop")

store_knob("false")
action("START")
until("the knob off again: Running", said(r"state=Running"), 240)
ok("the knob off again: QEMU is the app's child", [parent for _, parent in qemus()] == [pid(PKG)] and not pid(VM), f"{qemus()}")
action("STOP")
stopped("the knob off again")
crashes = adb("logcat", "-d", "-b", "crash")
ok("no crash", PKG not in crashes, crashes[-6000:] if PKG in crashes else "")
ok("no thread's exception went uncaught", "uncaught in " not in adb("logcat", "-d", "-s", "PocketnixApp"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
