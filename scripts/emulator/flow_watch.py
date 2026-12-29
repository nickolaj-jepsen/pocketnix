#!/usr/bin/env python3
"""Watched machines on an API 34 emulator: a remote over ssh and one over TCP, each an agent this starts on the desktop, beside a local guest that is QEMU on an empty disk. What the entry in the hosts sheet does, what crosses a watch and what doesn't, and how it ends and comes back."""
import atexit
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

PN = os.environ["POCKETNIX_BIN"]
PKG = "dev.nickolaj.pocketnix.debug"
CONTROL = f"content://{PKG}.control"
LOCAL = "Phone VM"
fails = 0
def ok(name, c, detail=""):
    global fails
    fails += 0 if c else 1
    print(f"{time.strftime('%T')} " + ("PASS " if c else "FAIL ") + name + (f": {detail}" if detail else ""), flush=True)
    return c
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
def dump(): return ctl("dump", "--lines", "1")
def said(pat): return lambda: re.search(pat, dump(), re.M)
def pid(): return adb("shell", "pidof", PKG, check=False).strip()
def foreground():
    """The app's services in the foreground, by class."""
    out = adb("shell", "dumpsys", "activity", "services", PKG)
    return sorted(m[1] for r in out.split("* ServiceRecord{")[1:] if "isForeground=true" in r and (m := re.search(r"\.service\.(\w+)", r)))
def notes():
    """The app's notifications up now: tag, channel, title, text, sub text and the text of each opened up."""
    out = []
    for r in re.split(r"\n\s*NotificationRecord\(", adb("shell", "dumpsys", "notification", "--noredact").split("Notification List:")[-1])[1:]:
        m = re.match(r"\S+ pkg=(\S+) .*? id=(-?\d+) tag=(\S+) ", r)
        if not m or m[1] != PKG: continue
        extra = {k: v for k, v in re.findall(r"android\.(title|text|subText|bigText)=\w+ \((.*?)\)\n", r, re.S)}
        out.append({"id": int(m[2]), "tag": m[3], "channel": re.search(r"channel=(\S+)", r)[1], "title": extra.get("title", ""), "text": extra.get("text", ""), "sub": extra.get("subText"), "big": extra.get("bigText", "")})
    return out
def note(**want): return next((n for n in notes() if all(n[k] == v for k, v in want.items())), None)
def ongoing(): return note(id=1, tag="null")
def notice():
    """The ongoing notification's lines, which it has only opened up."""
    return (ongoing() or {}).get("big", "")
def watching(m): return any(l.startswith(f"{m.name} · Disconnected · ") for l in notice().splitlines())
def action(name, *extra): adb("shell", "am", "start", "-n", f"{PKG}/dev.nickolaj.pocketnix.ControlActivity", "-a", f"dev.nickolaj.pocketnix.action.{name}", *extra)
def app(): adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
def focus():
    """The windows that have the focus."""
    return " ".join(l for l in adb("shell", "dumpsys", "window", "displays").splitlines() if "mCurrentFocus" in l)
def home():
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    end = time.time() + 10
    while "Launcher" not in focus():
        if time.time() > end: raise RuntimeError(f"no home screen: {focus()}")
        time.sleep(0.2)
def shade(open_):
    """Opens or closes the shade. Going home closes it too, and may still be at that: then once more."""
    for _ in range(4):
        adb("shell", "cmd", "statusbar", "expand-notifications" if open_ else "collapse"); time.sleep(1)
        if ("NotificationShade" in focus()) == open_: return
    raise RuntimeError(f"the shade isn't {'open' if open_ else 'closed'}: {focus()}")
def press(title, label):
    """Taps button [label] of the notification [title] in the shade, as a thumb does."""
    shade(True)
    for _ in range(8):
        top = next((center(n)[1] for n in nodes() if n.get("text") == title), None)
        below = [center(n) for n in nodes() if n.get("text") == label and top is not None and center(n)[1] > top]
        if below:
            adb("shell", "input", "tap", *map(str, below[0])); time.sleep(1); shade(False)
            return
        # Its own arrow is beside the title, and that of a group Android made of several is above.
        closed = [center(n) for n in nodes() if n.get("content-desc") == "Expand" and top is not None and center(n)[1] < top + 150]
        if closed: adb("shell", "input", "tap", *map(str, max(closed, key=lambda at: at[1])))
        time.sleep(1)
    shot("press-failed")
    raise RuntimeError(f"no {label} under {title} in the shade: {texts()}")
def popped(title):
    """Whether Android popped [title]'s notification up over the screen; SystemUI's log of it keeps the past ones."""
    key = next((f"|{n['id']}|{n['tag']}|" for n in notes() if n["title"] == title), None)
    if key is None: raise RuntimeError(f"no notification {title}: {notes()}")
    log = adb("shell", "dumpsys", "activity", "service", "com.android.systemui/.SystemUIService", "NotifHeadsUpLog", check=False)
    return any("show notification" in l and key in l for l in log.splitlines())

class Machine:
    """An agent of this run's on the desktop, with a home and a runtime directory of its own, and the guest that reaches it."""
    def __init__(self, agent, ident, name, port, run, listen):
        self.agent, self.id, self.name, self.port, self.run, self.listen = agent, ident, name, port, run, listen
        self.dir = f"{run}/pocketnix"; self.sock = f"{self.dir}/guest.sock"; self.home = f"{run}/home"
        for d in (self.dir, self.home): os.makedirs(d, mode=0o700, exist_ok=True)
        with open(f"{run}/shell", "w") as f: f.write(f"#!/bin/sh\nexport HOME={self.home}\nexec /bin/sh \"$@\"\n")
        os.chmod(f"{run}/shell", 0o700)
        with open(f"{run}/agent.json", "w") as f:
            json.dump({"shell": f"{run}/shell", "filesRoot": self.home, "share": {"directory": self.home}, "terminal": {"profiles": [{"name": "shell"}]}}, f)
        self.process, self.tabs = None, []
    def env(self): return {"HOME": self.home, "XDG_RUNTIME_DIR": self.run, "PATH": os.environ["PATH"], "POCKETNIX_GUEST_SOCKET": self.sock}
    def start(self):
        with open(f"{OUT}/agent-{self.id}.log", "a") as log:
            self.process = subprocess.Popen([self.agent, "--config", f"{self.run}/agent.json", "--listen", self.listen, "--guest-socket", self.sock, "--no-power"], env=self.env(), stdout=log, stderr=log, start_new_session=True)
        end = time.time() + 20
        while True:
            try: self.dial().close(); return
            except OSError:
                if time.time() > end: raise
                time.sleep(0.1)
    def stop(self):
        for t in self.tabs: t.close()
        self.tabs = []
        if self.process: self.process.kill(); self.process.wait(); self.process = None
    def dial(self):
        kind, at = self.listen.split(":", 1)
        s = socket.socket(socket.AF_UNIX if kind == "unix" else socket.AF_INET)
        host, _, port = at.rpartition(":")
        s.connect(at if kind == "unix" else (host, int(port)))
        return s
    def terminal(self, command=None):
        """Opens a terminal there, as an app's tab, and leaves it open."""
        s = self.dial()
        s.sendall((json.dumps({"type": "hello", "version": 1, "stream": "pty", "rows": 24, "cols": 80, "features": {"terminal": 2}, **({"command": command} if command else {})}) + "\n").encode())
        s.settimeout(10); s.recv(4096); self.tabs.append(s)
    def guest(self, *a, inp=None):
        """A `pocketnix-guest` there, until it ends."""
        r = subprocess.run([f"{os.path.dirname(self.agent)}/pocketnix-guest", *a], env=self.env(), input=inp, capture_output=True, text=True, timeout=30)
        return r.returncode, (r.stdout + r.stderr).strip()
    def waiting(self, *a, inp=None):
        """One that waits for the phone."""
        p = subprocess.Popen([f"{os.path.dirname(self.agent)}/pocketnix-guest", *a], env=self.env(), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if inp: p.stdin.write(inp)
        p.stdin.close(); p.stdin = None
        return p
    def sockets(self):
        """The phone's TCP connections to it, those closed in the last minute included: the other end's port, and whether it's up."""
        with open("/proc/net/tcp") as f: rows = [l.split() for l in f][1:]
        ends = [(int(r[1].split(":")[1], 16), int(r[2].split(":")[1], 16), r[3]) for r in rows]
        own = {t.getsockname()[1] for t in self.tabs if t.family == socket.AF_INET}
        return {(b if a == self.port else a, st == "01") for a, b, st in ends if self.port in (a, b) and st != "0A" and not own & {a, b}}
    def connections(self): return sum(1 for _, up in self.sockets() if up)
    def listener(self):
        """What accepts its connections."""
        if self.listen.startswith("tcp"): return self.process.pid
        with open(f"{MACHINE}/sshd{self.port}.bgpid") as f: return int(f.read())
    def carriers(self):
        """The processes of the ssh connections there are: each has a child that holds the socket too."""
        def under(p):
            with open(f"/proc/{p}/task/{p}/children") as f: kids = [int(x) for x in f.read().split()]
            return kids + [g for k in kids for g in under(k)]
        return under(self.listener())
    def state(self): return (re.search(rf"^watch {self.id} state=(.*)$", dump(), re.M) or [None, None])[1]
def untouched(what, *machines, seconds=20):
    """No connection to [machines], not even a short one, for a while."""
    before = {m: m.sockets() for m in machines}
    end = time.time() + seconds
    while time.time() < end:
        for m in machines:
            if m.connections() or m.sockets() - before[m]: return ok(what, False, f"{m.name}: {m.sockets()} after {before[m]}")
        time.sleep(0.1)
    ok(what, True, f"none in {seconds} s")

def guests():
    app()
    if find("Add a machine", True) is None:
        # A question that has just popped up covers the top of the screen, and leaves when the shade opens.
        shade(True); shade(False)
        tap("Menu"); tap("Hosts"); wait("Add a machine", True); time.sleep(0.5)
def done():
    tap("Done"); gone("Add a machine")
def status(m):
    """What the hosts sheet says under [m]'s name."""
    ns = nodes()
    name = next((n for n in ns if n.get("text") == m.name), None)
    if name is None: raise RuntimeError(f"no {m.name}: {texts()}")
    def top(n): return int(re.findall(r"\d+", n.get("bounds"))[1])
    end = int(re.findall(r"\d+", name.get("bounds"))[3])
    # A pixel or two for the rounding of the rows' edges.
    return min((top(n), n.get("text")) for n in ns if n.get("text") and top(n) >= end - 2)[1]
def flip(m):
    """Turns the watch of [m] on or off on its page, from the hosts sheet and back to it."""
    tap(f"Options for {m.name}"); wait("This machine", True); scroll_to("Notifications while disconnected"); tap("Notifications while disconnected")
    adb("shell", "input", "keyevent", "KEYCODE_BACK"); wait("Add a machine", True)
def switch_to(name): guests(); tap(name); gone("Add a machine")
def unlocking(m, what): return m.waiting("claude-hook", inp=json.dumps({"hook_event_name": "PermissionRequest", "session_id": what, "cwd": "/src/pocketnix", "tool_name": "Bash", "tool_input": {"command": what}}))
def answer(p, timeout=20):
    """What a waiting program printed, once it has ended."""
    try: out = p.communicate(timeout=timeout)[0]
    except subprocess.TimeoutExpired: return None
    return p.returncode, out.strip()
def opened():
    """The links Android was asked to open."""
    return "\n".join(l for l in adb("logcat", "-d", "-b", "system", "-s", "ActivityTaskManager").splitlines() if "START u0" in l and "dat=http" in l)
def pasted():
    """What's on the phone's clipboard, by pasting it into the add form."""
    guests(); tap("Add a machine"); x, y = center(wait("Address", True)); adb("shell", "input", "tap", str(x), str(y)); time.sleep(0.5)
    adb("shell", "input", "keyevent", "KEYCODE_PASTE"); time.sleep(1)
    t = [n.get("text") for n in nodes() if n.get("class") == "android.widget.EditText"]
    hide_ime(); tap("Cancel"); gone("Address")
    return " | ".join(x or "" for x in t)
def copy_key():
    guests(); tap("Add a machine"); wait("Address", True); tap("Copy key"); tap("Cancel"); gone("Address")

def prove(m):
    def says(name, c, detail=""): return ok(f"{m.name}: {name}", c, detail)
    def soon(name, get, timeout=60): return until(f"{m.name}: {name}", get, timeout)
    tag = f"guest:{m.id}"

    # The switch. Its listener held still, a dial gets no answer, so connecting lasts long enough to be seen.
    guests()
    says("without a watch it's disconnected", (line := status(m)) == "Disconnected", line)
    os.kill(m.listener(), signal.SIGSTOP)
    try:
        flip(m)
        soon("switched on, it connects", lambda: m.state() == "connecting", 10)
        line = status(m); says("and the line says that it's on", line == "Disconnected · notifications on", line)
        shot(f"watch-connecting-{m.id}")
    finally: os.kill(m.listener(), signal.SIGCONT)
    line = soon("then the line has the open terminals", lambda: "terminal" in (l := status(m)) and l, 40) or status(m)
    says("the terminals are the machine's own", re.fullmatch(r"Disconnected · 2 terminals: (shell, tail -f /dev/null|tail -f /dev/null, shell)", line), line)
    shot(f"watch-dialog-{m.id}"); done()
    says("over one connection", m.connections() == 1, str(m.sockets()))
    says("every guest is off", said(r"^state=Stopped .*")() and said(r"local=Stopped")())
    soon("the service is in the foreground all the same", lambda: foreground() == ["VmService"], 20)
    soon("and its notification names the machine", lambda: watching(m), 20)
    home(); shade(True); shot(f"watch-notice-{m.id}"); shade(False)

    # Beside a local guest.
    action("START", "--ez", "open", "false")
    until(f"{m.name}: the local guest starts beside it", said(r"^state=Running"), 120)
    says("still watched, and the notice says both", m.state() == "up" and LOCAL in notice() and watching(m), notice())
    action("STOP")
    until(f"{m.name}: the local guest stops", said(r"^state=Stopped"), 90)
    time.sleep(3)
    says("the service outlives the guest", foreground() == ["VmService"] and m.state() == "up", f"{foreground()} {m.state()}")

    # What crosses.
    code, out = m.guest("notify", "--title", "Build finished", "All 212 tests passed")
    says("notify is delivered", code == 0, out)
    n = soon("its notification shows", lambda: note(tag=tag, title="Build finished"), 15)
    says("and names the machine", n and n["sub"] == m.name and n["text"] == "All 212 tests passed", str(n))
    shade(True); shot(f"watch-notification-{m.id}"); shade(False)
    p = m.waiting("ask", "--title", "Deploy?", "--choice", "yes=Yes", "--choice", "no=No", "Version 12 to production")
    n = soon("a question shows", lambda: note(tag=tag, title="Deploy?"), 15)
    says("and names the machine too", n and n["sub"] == m.name, str(n))
    soon("it pops up", lambda: popped("Deploy?"), 10); shot(f"watch-popup-{m.id}")
    press("Deploy?", "Version 12 to production"); wait("Not now", True)
    says("a tap opens it with every choice", {"Deploy?", m.name, "Version 12 to production", "Yes", "No"} <= set(texts()), str(texts())); shot(f"watch-question-{m.id}")
    tap("Not now")
    says("Not now leaves it open", p.poll() is None and note(tag=tag, title="Deploy?"))
    press("Deploy?", "No")
    says("its button's answer reaches the program", (a := answer(p)) == (0, "no"), str(a))
    soon("and the question leaves", lambda: not note(tag=tag, title="Deploy?"), 15)
    p = unlocking(m, "make deploy")
    title = "Claude: allow Bash in pocketnix?"
    n = soon("a question that needs the unlock shows", lambda: note(tag=tag, title=title), 15)
    says("on its own channel", n and n["channel"] == "guest-permission", str(n))
    time.sleep(3)
    says("and doesn't pop up", not popped(title)); shot(f"watch-permission-{m.id}")
    press(title, "Allow…")
    wait("make deploy")
    says("the whole request and machine are shown before answering", {title, m.name, "make deploy", "Deny"} <= set(texts()) and p.poll() is None, str(texts()))
    tap("Allow")
    a = answer(p)
    says("Allow reaches the hook", a and a[0] == 0 and '"behavior":"allow"' in a[1], str(a))
    p = m.waiting("ask", "--title", "Overtaken?", "--choice", "yes=Yes", "A question its program gives up")
    soon("one more question shows", lambda: note(tag=tag, title="Overtaken?"), 15)
    press("Overtaken?", "A question its program gives up"); wait("Not now", True)
    p.kill(); p.wait(); gone("Not now")

    # What doesn't.
    copy_key()
    for what, a in (("open", ("open", f"https://{m.id}.example.com/")), ("copy", ("copy", "from the machine")), ("host", ("host",))):
        code, out = m.guest(*a)
        if what == "host": says("host says no app is connected", code == 0 and '"connected":false' in out, out)
        else: says(f"{what} fails there", code == 1 and "isn't connected" in out, f"{code} {out}")
    time.sleep(3)
    says("the phone opened nothing", f"{m.id}.example.com" not in opened(), opened()[-300:])
    has = pasted(); says("and its clipboard is what it was", "restrict,port-forwarding" in has and "from the machine" not in has, has[:80])
    done(); home()

    # The agent goes and comes back, with the app off the screen.
    p = m.waiting("ask", "--title", "Still there?", "--choice", "yes=Yes", "A question its agent takes along")
    soon("a question before the agent's end shows", lambda: note(tag=tag, title="Still there?"), 15)
    was = pid(); m.stop(); answer(p)
    soon("the agent killed: the watch says so", lambda: (m.state() or "").startswith("unreachable reason="), 30)
    says("and the service goes on trying", foreground() == ["VmService"] and watching(m), notice())
    guests(); line = status(m); says("the line says why", ("won't connect to the agent" if m.listen.startswith("unix") else "connection refused") in line, line); shot(f"watch-unreachable-{m.id}"); done(); home()
    m.start()
    soon("the agent back: so is the watch", lambda: m.state() == "up", 60)
    soon("the question that ended with the agent is gone", lambda: not note(tag=tag, title="Still there?"), 15)
    code, out = m.guest("notify", "--title", "Back again", "after a restart")
    soon("and notifications come again", lambda: code == 0 and note(tag=tag, title="Back again", sub=m.name), 15)
    if m.listen.startswith("unix"):
        old = m.sockets()
        for p in m.carriers(): os.kill(p, signal.SIGKILL)
        soon("its ssh connection killed: another one carries the watch", lambda: m.connections() == 1 and not old & m.sockets() and m.state() == "up", 60)
    says("the app's process is the same", pid() == was, f"{was} {pid()}")

    # Active, and back.
    p = m.waiting("ask", "--title", "Across?", "--choice", "left=Left", "--choice", "right=Right", "Asked before a switch")
    soon("a question before a switch shows", lambda: note(tag=tag, title="Across?"), 15)
    switch_to(m.name)
    soon("made active, it connects", said(r"^state=Running .*link=Up"), 60)
    says("and its watch has ended", m.state() == "active", str(m.state()))
    soon("only the active guest's connection is left", lambda: not watching(m) and (m.connections() == 1 if m.listen.startswith("unix") else m.connections() >= 1), 20)
    guests(); line = status(m); says("the line says it's connected", line.startswith("Connected"), line); done()
    says("the question is still there, once", len([n for n in notes() if n["title"] == "Across?"]) == 1)
    code, out = m.guest("copy", "from the active machine"); time.sleep(2); has = pasted(); done()
    says("a copy crosses now", code == 0 and "from the active machine" in has, f"{code} {out} {has[:80]}")
    code, out = m.guest("open", f"https://{m.id}.example.net/")
    soon("and so does an open", lambda: code == 0 and f"{m.id}.example.net" in opened(), 20)
    action("STOP")
    soon("disconnected, it isn't dialed again at once", lambda: said(r"^state=Stopped(.|\n)*^watch \S+ state=waiting")() and not m.connections(), 8)
    says("the service stays for the watch", foreground() == ["VmService"], str(foreground()))
    soon("still in front, it's watched again", lambda: m.state() == "up", 60)
    soon("over one connection again", lambda: m.connections() == 1, 20)
    guests(); line = status(m); says("the line says both", line.startswith("Disconnected · "), line); done()
    def up(): return {at for at, is_up in m.sockets() if is_up}
    was = up(); switch_to(LOCAL); time.sleep(3)
    says("back on the phone's VM, it's the same watch", m.state() == "up" and up() == was, f"{up()} after {was}")
    soon("the question outlived both switches", lambda: note(tag=tag, title="Across?", sub=m.name), 15)
    home(); press("Across?", "Right")
    says("and is answered over the watch", (a := answer(p)) == (0, "right"), str(a))

    # Off.
    p = m.waiting("ask", "--title", "Anyone?", "--choice", "yes=Yes", "Asked before the switch goes off")
    soon("a question before the switch goes off shows", lambda: note(tag=tag, title="Anyone?"), 15)
    guests(); flip(m)
    soon("switched off, the line says it's disconnected", lambda: status(m) == "Disconnected", 15); shot(f"watch-off-{m.id}"); done()
    soon("the connection goes", lambda: m.connections() == 0, 20)
    soon("its question leaves the shade", lambda: not note(tag=tag, title="Anyone?"), 15)
    soon("the service ends, and its notification", lambda: not foreground() and not ongoing(), 20)
    says("the dump has no watch", m.state() is None)
    code, out = m.guest("notify", "nobody sees this"); says("notify fails there again", code == 1 and "isn't connected" in out, f"{code} {out}")
    p.kill(); p.wait()

RUN = f"{MACHINE}/run"
with socket.socket() as s: s.bind(("127.0.0.1", 0)); free = s.getsockname()[1]
desk = Machine(os.environ["POCKETNIX_REMOTE_AGENT"], "10-0-2-2", "10.0.2.2:2298", 2298, RUN, f"unix:{RUN}/pocketnix/agent.sock")
box = Machine(os.environ["POCKETNIX_AGENT"], f"tcp-10-0-2-2-{free}", f"10.0.2.2:{free}", free, f"{MACHINE}/box", f"tcp:127.0.0.1:{free}")
machines = (desk, box)
atexit.register(lambda: [m.stop() for m in machines])
atexit.register(shot, "watch-end")
signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
for m in machines: m.start()

# What's looked for at the end may be from the start.
adb("logcat", "-G", "16M")
app()
adb("shell", "run-as", PKG, "sh", "-c", "'mkdir -p files && { [ -f files/disk.img ] || truncate -s 64M files/disk.img; }'")
ok("the local engine is QEMU", "localEngine=qemu" in dump())
# A normal connect first: a watch pins no host key.
end = time.time() + 30
while not (key := adb("shell", "run-as", PKG, "cat", "files/ssh/id.pub", check=False).strip()) and time.time() < end: time.sleep(1)
with open(f"{MACHINE}/authorized_keys", "a") as f: f.write(f"restrict,port-forwarding {key}\n")
user = subprocess.run(["id", "-un"], capture_output=True, text=True).stdout.strip()
action("DEBUG_ADD_REMOTE", "--es", "host", "10.0.2.2", "--es", "user", user, "--ei", "port", "2298", "--ez", "trust", "true")
until("the ssh machine connects", said(r"^state=Running .*link=Up(.|\n)*guests active=10-0-2-2 "), 90)
action("STOP"); until("and disconnects", said(r"^state=Stopped"), 30)
action("START", "--es", "tcp", f"10.0.2.2:{free}")
until("the TCP machine connects", said(rf"^state=Running .*link=Up(.|\n)*guests active={box.id} "), 60)
action("STOP"); until("and disconnects too", said(r"^state=Stopped"), 30)
action("DEBUG_GUEST", "--es", "guest", "local")
until("back on the phone's guest", said(r"guests active=local "), 30)
until("neither is connected", lambda: not desk.connections() and not box.connections(), 30)

# Off is off.
app()
untouched("switches off, nothing running: no connection", *machines)
action("START", "--ez", "open", "false")
until("the local guest runs", said(r"^state=Running"), 240)
home(); app()
untouched("switches off, the local guest running: no connection", *machines)
ok("and the dump has no watch", not said(r"^watch ")())
action("STOP"); until("the local guest is off", said(r"^state=Stopped"), 90)
until("and no service is left", lambda: not foreground(), 20)

for m in machines:
    # Without the terminals that being active has left there.
    m.stop(); m.start()
    m.terminal(); m.terminal("tail -f /dev/null")
    prove(m)

# What came before stays in the shade, and a swipe sends nothing to a machine that isn't watched, nor says so.
home(); shade(True); tap("Clear all"); shade(False)
until("the old notifications are cleared", lambda: not notes(), 20)

# Both, and the app's process gone under them.
for m in machines: adb("shell", "content", "call", "--uri", CONTROL, "--method", "guest-watch", "--arg", m.id, "--extra", "on:b:true")
until("both are watched", lambda: all(m.state() == "up" for m in machines), 60)
until("the notification names both", lambda: all(map(watching, machines)), 20)
asked = [(m, m.waiting("ask", "--title", f"Who is {m.id}?", "--choice", "me=Me", "--choice", "you=You", "The answer goes to one machine")) for m in machines]
for m, _ in asked: until(f"{m.name}: its question shows", lambda m=m: note(tag=f"guest:{m.id}", title=f"Who is {m.id}?", sub=m.name), 15)
home(); old = pid()
adb("shell", "run-as", PKG, "kill", "-9", old)
until("the app's process is gone", lambda: pid() != old, 30)
until("its connections too", lambda: not any(m.connections() for m in machines), 30)
app()
until("the app opened again: both are watched again", lambda: pid() not in ("", old) and all(m.state() == "up" for m in machines), 60)
until("and the service keeps both", lambda: foreground() == ["VmService"] and all(map(watching, machines)), 20)
time.sleep(2)
ok("each question is there once", sorted(n["title"] for n in notes() if n["title"].startswith("Who is")) == sorted(f"Who is {m.id}?" for m in machines), str(notes()))
home(); shade(True); shot("watch-both"); shade(False)
press(f"Who is {box.id}?", "You")
ok("an answer goes to the machine that asked", (a := answer(asked[1][1])) == (0, "you"), str(a))
ok("and to no other", asked[0][1].poll() is None and note(title=f"Who is {desk.id}?") is not None)
press(f"Who is {desk.id}?", "Me")
ok("the other's to the other", (a := answer(asked[0][1])) == (0, "me"), str(a))
for m in machines: adb("shell", "content", "call", "--uri", CONTROL, "--method", "guest-watch", "--arg", m.id, "--extra", "on:b:false")
until("both off: no connection", lambda: not any(m.connections() for m in machines), 20)
until("and no service", lambda: not foreground(), 20)

# Another machine, as far as the pinned key says: the watch ends for good, and asks nobody.
adb("shell", "content", "call", "--uri", CONTROL, "--method", "guest-watch", "--arg", desk.id, "--extra", "on:b:true")
until("the ssh machine is watched once more", lambda: desk.state() == "up", 60)
old = desk.carriers()
subprocess.run(["bash", f"{HERE}/machine.sh", "rekey"], check=True, env={k: v for k, v in os.environ.items() if k != "LD_LIBRARY_PATH"})
for p in old: os.kill(p, signal.SIGKILL)
until("its host key changed: the watch fails", lambda: "host key changed" in (desk.state() or ""), 60)
until("and the service ends", lambda: not foreground(), 20)
guests(); line = status(desk); ok("the line says why", "host key changed" in line, line); shot("watch-changed-key"); done()
untouched("and nothing is dialled again", desk)

crashes = adb("logcat", "-d", "-b", "crash")
ok("no answer went missing", "NotifyFeature: notify-action" not in adb("logcat", "-d", "-s", "NotifyFeature") and not any("may not have reached" in n["text"] for n in notes()), str(notes()))
ok("no crash", PKG not in crashes, crashes[-6000:] if PKG in crashes else "")
if crashes.strip(): print("the crash buffer:\n" + crashes, flush=True)
ok("no thread's exception went uncaught", "uncaught in " not in adb("logcat", "-d", "-s", "PocketnixApp"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
