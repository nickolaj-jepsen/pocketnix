#!/usr/bin/env python3
"""The remote UI on an API 34 emulator without AVF: the first screen, the tile, the add form, fingerprints, scripted actions, the hosts sheet, going between two machines."""
import json
import os
import re
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

M = MACHINE; E = OUT
PN = os.environ["POCKETNIX_BIN"]
PKG = os.environ.get("PKG", "dev.nickolaj.pocketnix.debug")
user = subprocess.run(["id", "-un"], capture_output=True, text=True).stdout.strip()
results = []
def ok(name, cond, detail=""):
    results.append((name, bool(cond)))
    print(("PASS " if cond else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
    return cond
def ctl(*a, timeout=120):
    r = subprocess.run([PN, "control", "--serial", SERIAL, *a], capture_output=True, text=True, timeout=timeout)
    return r.stdout + r.stderr
def dump(lines=5): return ctl("dump", "--lines", str(lines))
def await_dump(pat, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        d = dump()
        if re.search(pat, d): return d
        time.sleep(1)
    raise RuntimeError(f"no {pat} in {dump()[:800]}")
def authorize():
    line = adb("shell", "run-as", PKG, "cat", "files/ssh/id.pub").strip()
    with open(f"{M}/authorized_keys", "a") as f: f.write(f"restrict,port-forwarding {line}\n")
    return line
fp1 = open(f"{M}/fp2298").read().strip(); fp2 = open(f"{M}/fp2299").read().strip()

# Setup: no AVF.
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
n = wait("Connect to a machine", True); time.sleep(1); shot("setup"); t = " | ".join(texts()); open(f"{E}/setup.txt", "w").write(t)
ok("setup offers a machine", "Connect to a machine" in t)
ok("setup says why", "can't run a VM" in t)
ok("setup names no host", "No machine yet" in t and "Phone VM" not in t)
ok("no grant step", "pm grant" not in t and "Grant " not in t)
ok("no setup form", "Download and set up" not in t)

# The tile can't start a VM here, and asks for no adb: it opens the app.
tile = f"{PKG}/dev.nickolaj.pocketnix.service.VmTileService"
adb("shell", "cmd", "statusbar", "add-tile", tile)
adb("shell", "input", "keyevent", "KEYCODE_HOME"); gone("Connect to a machine")
adb("shell", "cmd", "statusbar", "click-tile", tile)
wait("Connect to a machine", True); adb("shell", "cmd", "statusbar", "collapse"); time.sleep(1)
d = dump(); ok("the tile opens the app and starts nothing", "state=Stopped" in d, d.splitlines()[0][:80])

# The add form.
tap("Connect to a machine"); wait("Address", True); time.sleep(2); shot("add-form")
form = " | ".join(texts()); open(f"{E}/add-form.txt", "w").write(form)
pub = adb("shell", "run-as", PKG, "cat", "files/ssh/id.pub").strip()
ok("the form shows the key line", "restrict,port-forwarding " + pub in form, pub[:40])
ok("the form has no socket field", "Agent socket" not in form)
fill("Address", "10.0.2.2"); fill("User", user); fill("Port", "2298")
time.sleep(1); shot("add-form-filled")
# The keyboard leaves room for the fields and the buttons alone.
hide_ime(); tap("Copy key"); tap("Connect")
# First use.
wait("Trust this machine?"); time.sleep(1); shot("first-use"); t = " | ".join(texts()); open(f"{E}/first-use.txt", "w").write(t)
ok("first use shows the fingerprint", fp1 in t, fp1)
d = dump(); ok("nothing connected before the yes", "state=Failed" in d, d.splitlines()[0][:160])
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json"))
rec = [x for x in g["guests"] if x["kind"] == "remote"][0]
ok("not pinned", "hostKey" not in rec); ok("record", rec["port"] == 2298 and rec["user"] == user and rec["host"] == "10.0.2.2")
tap("Not now"); gone("Trust this machine?"); wait("needs your confirmation"); shot("declined")
tap("Review"); wait("Trust this machine?"); tap("Trust and connect"); gone("Trust this machine?")
# The key isn't authorized yet.
wait("refused the app's SSH key", timeout=60); time.sleep(1); shot("key-refused"); t = " | ".join(texts())
ok("a refused key says so", "Copy key" in t)
ok("a machine has no console to open", "Console" not in t)
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json")); rec = [x for x in g["guests"] if x["kind"] == "remote"][0]
ok("pinned the shown key", rec.get("hostKey") == fp1, rec.get("hostKey"))
authorize()
tap("Try again"); d = await_dump(r"state=Running.*link=Up"); ok("connected", True, d.splitlines()[0][:60])
# The first terminal takes the focus from the launcher.
kinds = wait_strip("a first terminal", lambda k: "terminal" in k)
ok("the strip has the first terminal alone", kinds == ["terminal"], str(kinds))
time.sleep(2); shot("connected"); to_launcher(); t = texts(); open(f"{E}/connected.txt", "w").write(" | ".join(t))
ok("Disconnect", "Disconnect" in t)
tab = ctl("tab", "--timeout", "60s", "sh -c 'echo r4-$((6*7)); uname -n'").strip().splitlines()[-1]; print("tab", tab)
w = ctl("wait", "--tab", tab, "--timeout", "60s", "--lines", "40", "^r4-42$"); hn = os.uname().nodename
ok("a tab echoes on the machine", "r4-42" in w and hn in w)
m = ctl("menu", "--main"); open(f"{E}/menu-remote.txt", "w").write(m)
ok("menu has no phone things", not re.search(r"System and updates|Reboot|boot menu|Packages and services", m), " / ".join(l.split("\t")[0] for l in m.splitlines()))
ok("menu has Hosts", "Hosts" in m)

# A window over the stream.
foot = subprocess.run(["nix", "build", "--no-link", "--print-out-paths", "nixpkgs#foot"], capture_output=True, text=True).stdout.strip().splitlines()[-1]
ctl("type", "--tab", tab, f"sh -c '{foot}/bin/foot & echo footpid=$!'")
gui = None
for _i in range(45):
    d = ctl("dump", "--lines", "2")
    gui = [l for l in d.splitlines() if l.startswith("gui ")]
    if any(l.startswith("gui window") for l in gui): break
    time.sleep(1)
open(f"{E}/gui.txt", "w").write("\n".join(gui or []))
ok("the dump lists a window", any(l.startswith("gui window") for l in gui or []))
st = ctl("stats"); open(f"{E}/stats.txt", "w").write(st)
ok('stats has "guestRam": false', json.loads(st.strip().splitlines()[-1]).get("guestRam") is False, st[:200])
time.sleep(1); shot("window")
m = re.search(r"^\|\d+\| footpid=(\d+)", ctl("dump", "--tab", tab, "--lines", "60"), re.M)
ok("found the window's pid", m is not None)
if m: ctl("type", "--tab", tab, f"kill {m.group(1)}")

# A changed key. The terminals still run, so Disconnect asks first.
wait_strip("the window goes", lambda k: "window" not in k)
to_launcher(); tap("Disconnect"); wait("Disconnect from 10.0.2.2:2298?"); shot("disconnect-question")
ok("Disconnect asks while a terminal runs", "state=Running" in dump()); tap("Disconnect"); await_dump(r"state=Stopped")
subprocess.run(["bash", f"{HERE}/machine.sh", "rekey"], check=True)
fp1new = open(f"{M}/fp2298.new").read().strip()
tap("Connect"); wait("This machine's key changed"); time.sleep(1); shot("changed"); t = " | ".join(texts()); open(f"{E}/changed.txt", "w").write(t)
ok("a changed key shows both", fp1 in t and fp1new in t)
d = dump(); ok("refused", "state=Failed" in d)
tap("Keep refusing"); gone("This machine's key changed"); wait("host key changed"); shot("kept-refusing")
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json")); rec = [x for x in g["guests"] if x["kind"] == "remote"][0]
ok("the pin stayed", rec.get("hostKey") == fp1)
tap("Review"); wait("This machine's key changed"); tap("Use the new key")
d = await_dump(r"state=Running.*link=Up"); ok("re-pinned and connected", True, d.splitlines()[0][:120])
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json")); rec = [x for x in g["guests"] if x["kind"] == "remote"][0]
ok("the pin is the new key", rec.get("hostKey") == fp1new)

# Scripted actions.
CA = f"{PKG}/dev.nickolaj.pocketnix.ControlActivity"
adb("shell", "am", "start", "-n", CA, "-a", "dev.nickolaj.pocketnix.action.DEBUG_GUEST", "--es", "guest", "local")
d = await_dump(r"guests active=local"); ok("DEBUG_GUEST local", True, [l for l in d.splitlines() if l.startswith("guests")][0])
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
wait("Connect to a machine", True); shot("back-local"); ok("the card again on the local guest", True)
adb("shell", "am", "start", "-n", CA, "-a", "dev.nickolaj.pocketnix.action.DEBUG_ADD_REMOTE", "--es", "host", "10.0.2.2", "--es", "user", user, "--ei", "port", "2299", "--ez", "trust", "true")
d = await_dump(r"state=Running.*link=Up"); ok("DEBUG_ADD_REMOTE trust", True, d.splitlines()[0][:120])
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json")); recs = [x for x in g["guests"] if x["kind"] == "remote"]
rec2 = [x for x in recs if x["port"] == 2299][0]
ok("trust pinned the first key", rec2.get("hostKey") == fp2)
tab2 = ctl("tab", "--timeout", "60s", "sh -c 'echo r4b-$((6*7))'").strip().splitlines()[-1]
ok("a new tab echoes", "r4b-42" in ctl("wait", "--tab", tab2, "--timeout", "60s", "--lines", "40", "^r4b-42$"))
adb("shell", "am", "start", "-n", CA, "-a", "dev.nickolaj.pocketnix.action.DEBUG_ADD_REMOTE", "--es", "host", "10.0.2.2", "--es", "user", user, "--es", "port", "2299")
time.sleep(2)
g = json.loads(adb("shell", "run-as", PKG, "cat", "files/guests.json"))
ok("the same address is the same record", len([x for x in g["guests"] if x["kind"] == "remote"]) == 2, str([x["id"] for x in g["guests"]]))
adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")

# Through the hosts sheet itself: a tap switches, both stay connected, and Back returns.
def hosts_open():
    if find("Add a machine", True) is None:
        tap("Menu"); tap("Hosts"); wait("Add a machine", True); time.sleep(1)
def active(): return re.search(r"guests active=(\S+) all=(\S+)", dump()).groups()
def remove(name):
    hosts_open(); tap(f"Options for {name}"); wait("This machine", True); scroll_to("Remove…"); tap("Remove…"); wait(f"Remove {name}?"); shot("remove-question"); tap("Remove")
def back(): adb("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1.5)
hosts_open(); shot("hosts"); tap("10.0.2.2:2298"); gone("Add a machine")
d = await_dump(r"state=Running.*link=Up(.|\n)*guests active=10-0-2-2 "); ok("a tap on a host switches, without a question", True)
tabid = ctl("tab", "--timeout", "60s", "sh -c 'echo r4c-$((6*7))'").strip().splitlines()[-1]
ok("and a tab echoes there", "r4c-42" in ctl("wait", "--tab", tabid, "--timeout", "60s", "--lines", "40", "^r4c-42$"))
hosts_open(); ok("the one that was left stays connected", find("Disconnect 10.0.2.2:2299", True) is not None, str(texts()))
tap("Options for 10.0.2.2:2299"); wait("Go to 10.0.2.2:2299", True); shot("page-behind"); t = texts()
ok("its page says it's connected, and has nothing of the phone's VM", "Disconnect" in t and not {"Console", "Reboot…", "System and updates"} & set(t), str(t))
ok("looking at it goes nowhere", active()[0] == "10-0-2-2", str(active()))
tap("Go to 10.0.2.2:2299"); gone("Go to 10.0.2.2:2299"); await_dump(r"guests active=10-0-2-2-2 ")
ok("and leaves no sheet behind", find("Add a machine", True) is None, str(texts()))
ok("its terminal is still there", f"tab {tab2} " in dump() and "terminal" in strip_kinds(), str(strip_kinds()))
back(); ok("Back returns to the host the switch came from", active()[0] == "10-0-2-2", str(active()))
tap("Overview"); time.sleep(1); shot("overview-hosts"); t = texts()
ok("the overview names the other connected host", any("10.0.2.2:2299" in x for x in t), str(t))
back(); ok("Back closes the overview where it was opened", active()[0] == "10-0-2-2", str(active()))
remove("10.0.2.2:2299"); gone("10.0.2.2:2299")
ok("Remove takes another guest", "10-0-2-2-2" not in active()[1], str(active()))
ok("the active guest stayed", active()[0] == "10-0-2-2")
remove("10.0.2.2:2298"); time.sleep(2)
ok("Remove takes the active guest, to the phone's", active() == ("local", "local"), str(active()))
if find("Done", True) is not None: tap("Done")
wait("Connect to a machine", True); ok("back at the card", True); shot("after-remove")

d = ctl("dump", "--lines", "3"); open(f"{E}/final-dump.txt", "w").write(d)
line = [l for l in d.splitlines() if l.startswith("ssh ")][0]
ok("the dump names the key's mechanism", "key=keystore-" in line, line)
lc = adb("logcat", "-d"); open(f"{E}/logcat.txt", "w").write(lc)
n = len(re.findall(r"BEGIN OPENSSH PRIVATE KEY|PRIVATE KEY-----", lc))
ok("no private key in logcat", n == 0, str(n))
ok("no crash", "FATAL EXCEPTION" not in adb("logcat", "-d", "-b", "crash"))
bad = [n for n, c in results if not c]
print(f"\n{len(results) - len(bad)} of {len(results)} passed" + (f"; FAILED: {bad}" if bad else ""))
print("EXIT", 1 if bad else 0)
sys.exit(1 if bad else 0)
