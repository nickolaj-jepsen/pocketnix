"""UI driving over uiautomator, with the environment boot.sh writes."""
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

SERIAL = os.environ["ANDROID_SERIAL"]
STATE = os.environ.get("POCKETNIX_EMU_STATE", "/tmp/pocketnix-emulator")
OUT = f"{STATE}/out"
MACHINE = f"{STATE}/machine"
HERE = os.path.dirname(os.path.abspath(__file__))
def adb(*a, check=True, inp=None):
    r = subprocess.run(["adb", "-s", SERIAL, *a], capture_output=True, text=True, input=inp)
    if check and r.returncode: raise RuntimeError(f"adb {a}: {r.stderr}")
    return r.stdout
def nodes():
    for _ in range(6):
        out = adb("exec-out", "uiautomator", "dump", "--compressed", "/dev/tty", check=False)
        i = out.find("<?xml")
        if i >= 0:
            end = out.rfind("</hierarchy>")
            return list(ET.fromstring(out[i:end + 12]).iter("node"))
        time.sleep(1)
    raise RuntimeError("no dump: " + out[:300])
def texts():
    return [n.get("text") or n.get("content-desc") for n in nodes() if (n.get("text") or n.get("content-desc"))]
def center(n):
    a, b, c, d = map(int, re.findall(r"\d+", n.get("bounds")))
    return (a + c) // 2, (b + d) // 2
def find(text, exact=True):
    for n in nodes():
        t = n.get("text") or n.get("content-desc") or ""
        if (t == text) if exact else (text in t): return n
    return None
def wait(text, exact=False, timeout=45):
    end = time.time() + timeout
    while time.time() < end:
        n = find(text, exact)
        if n is not None: return n
        # A loaded machine: another app's ANR dialog covers the screen.
        if find("isn't responding", False) is not None and (w := find("Wait", True)) is not None:
            adb("shell", "input", "tap", *map(str, center(w)))
        time.sleep(1)
    raise RuntimeError(f"no '{text}' on screen; shows: {texts()}")
def gone(text, timeout=30):
    end = time.time() + timeout
    while time.time() < end:
        if find(text, False) is None: return
        time.sleep(1)
    raise RuntimeError(f"'{text}' still on screen: {texts()}")
def tap(text, exact=True, timeout=30):
    x, y = center(wait(text, exact, timeout))
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(0.7)
def fill(label, value):
    # A field's label is a child of its EditText; the field is what takes focus.
    n = wait(label, True)
    x, y = center(n)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(0.5)
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
    adb("shell", "input", "keyevent", *["KEYCODE_DEL"] * 8)
    adb("shell", "input", "text", value)
    time.sleep(0.5)
def scroll_to(text):
    for _ in range(6):
        if find(text, True) is not None: return
        # Above where a keyboard may be, which would take the swipe as typing.
        adb("shell", "input", "swipe", "540", "1400", "540", "400", "300")
        time.sleep(1)
def control(*a):
    """`pocketnix control` on the debug app."""
    r = subprocess.run([os.environ["POCKETNIX_BIN"], "control", "--serial", SERIAL, *a], capture_output=True, text=True, timeout=60)
    if r.returncode: raise RuntimeError(f"control {a}: {r.stderr}")
    return r.stdout
def strip_kinds():
    """The kinds of the windows in the shell's strip, from left to right."""
    return [w["kind"] for c in json.loads(control("shell"))["columns"] for w in c["windows"] if w["live"]]
def wait_strip(what, ready, timeout=60):
    """Waits until ready() holds for the strip's kinds."""
    end = time.time() + timeout
    while not ready(kinds := strip_kinds()):
        if time.time() > end: raise RuntimeError(f"{what}: the strip has {kinds}")
        time.sleep(1)
    return kinds
def to_launcher():
    """Goes to the launcher, the one page with the guest's state and what connects, starts and stops it."""
    control("shell-go", "launcher")
    time.sleep(1)
def shot(name):
    with open(f"{OUT}/{name}.png", "wb") as f:
        f.write(subprocess.run(["adb", "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True).stdout)
def hide_ime():
    if "mInputShown=true" in adb("shell", "dumpsys", "input_method"):
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
