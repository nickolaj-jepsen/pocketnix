#!/usr/bin/env python3
"""The guest's jobs on an API 34 emulator, with QEMU under the image's translation: Android starts the app for one from a dead process, the app starts the VM, gives up on the agent that never answers there, and powers the VM off. Without the battery exemption nothing is scheduled or started. No job runs, as that takes an agent. With --own-process the VM has a process of its own, which outlives the app's and leaves a job to the next one. On the disk flow_qemu.py set up, or an empty one."""
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ui import *

PN = os.environ["POCKETNIX_BIN"]
PKG = "dev.nickolaj.pocketnix.debug"
VM = f"{PKG}:vm"
OWN = "--own-process" in sys.argv[1:]
PREFS = "shared_prefs/settings.xml"
# Without conditions, so its Android job is 0: what the emulator says of its charger and network is its own.
JOB = {"name": "tidy", "conditions": [], "intervalSeconds": 86400, "limitSeconds": 600}
ID = 0
# Twice JobRunner's wait for QemuEngine.agentLateMs, and the power-off.
GIVE_UP_S = 25 * 60
# Android lets any app start services from the background for a while after it booted.
BOOT_GRACE_S = 30
began = time.time()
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
def dump(): return ctl("dump", "--lines", "3")
def jobs_line(): return next((l for l in dump().splitlines() if l.startswith("jobs ")), "")
# Read from the system alone: asking the app anything starts its process.
def processes():
    rows = [l.split(None, 3) for l in adb("shell", "ps", "-A", "-o", "PID,PPID,NAME,ARGS").splitlines()[1:]]
    return [(int(r[0]), int(r[1]), r[3]) for r in rows if len(r) == 4]
def pid(name=PKG): return next((p for p, _, args in processes() if args.split()[0] == name), 0)
# Its command line starts with the image's translator.
def qemus(): return [(p, parent) for p, parent, args in processes() if "libqemu-system" in args]
def foreground():
    """The app's services in the foreground, by class."""
    out = adb("shell", "dumpsys", "activity", "services", PKG)
    return sorted(m[1] for r in out.split("* ServiceRecord{")[1:] if "isForeground=true" in r and (m := re.search(r"\.service\.(\w+)", r)))
def notices():
    """The app's notifications, as Android dumps them."""
    records = re.split(r"\n\s*NotificationRecord\(", adb("shell", "dumpsys", "notification", "--noredact").split("Notification List:")[-1])[1:]
    return [r for r in records if re.match(rf"\S+ pkg={re.escape(PKG)} ", r)]
def notes():
    """What the app's notifications say now."""
    return " | ".join(t for r in notices() for t in re.findall(r"android\.(?:title|text)=\w+ \((.*?)\)\n", r, re.S))
def muted():
    """The job's notice was posted so as not to sound over the last one (Notification.FLAG_ONLY_ALERT_ONCE)."""
    return any(int(re.search(r"flags=0x(\w+)", r)[1], 16) & 0x8 for r in notices() if f" tag=job:{JOB['name']} " in r)
def awake():
    """The app holds a wake lock."""
    # By its own tag: JobScheduler's, while it has the job, names the app too.
    return any("WAKE_LOCK" in l and "'pocketnix:guest'" in l for l in adb("shell", "dumpsys", "power").splitlines())
def planned():
    """The ids of the Android jobs scheduled for the guest's."""
    return sorted({int(m) for m in re.findall(r"JOB \S*guest-jobs\S*/(\d+)", adb("shell", "dumpsys", "jobscheduler", PKG))})
def app(): adb("shell", "am", "start", "-W", "-n", f"{PKG}/dev.nickolaj.pocketnix.MainActivity")
def home(): adb("shell", "input", "keyevent", "KEYCODE_HOME"); time.sleep(1)
def exempt(on): adb("shell", "dumpsys", "deviceidle", "whitelist", ("+" if on else "-") + PKG)
def crash(*names):
    """Ends these processes of the app's at once, as a crash does: Android keeps its jobs, which a force-stop takes away."""
    if pids := [str(p) for p in map(pid, names) if p]: adb("shell", "run-as", PKG, "kill", "-9", *pids)
def kill():
    """Leaves nothing of the app running. The app's own process goes first, or it would see the VM's end."""
    home()
    crash(PKG, VM)
    until("the app's process is dead", lambda: not pid() and not pid(VM) and not qemus(), 20)
def prefs():
    text = adb("shell", "run-as", PKG, "cat", PREFS, check=False)
    return ET.fromstring(text) if "<map" in text else ET.Element("map")
def store(**values):
    """Writes strings into the app's preferences, with the app dead, which would write its own over them."""
    root = prefs()
    for key, value in values.items():
        for old in root.findall(f"string[@name='{key}']"): root.remove(old)
        ET.SubElement(root, "string", name=key).text = json.dumps(value)
    adb("shell", "run-as", PKG, "sh", "-c", f"'mkdir -p shared_prefs && cat > {PREFS}'", inp=ET.tostring(root, encoding="unicode"))
def record():
    text = next((e.text for e in prefs().findall("string[@name='jobRecords']")), None)
    return json.loads(text or "{}").get(JOB["name"], {})
def ran(hours_ago): store(jobRecords={JOB["name"]: {"last": (int(adb("shell", "date", "+%s")) - hours_ago * 3600) * 1000, "tries": 0}})
def force(): return adb("shell", "cmd", "jobscheduler", "run", "-f", "-n", "guest-jobs", PKG, str(ID), check=False).strip()

app()
adb("shell", "run-as", PKG, "sh", "-c", "'mkdir -p files && { [ -f files/disk.img ] || truncate -s 64M files/disk.img; }'")
ok("the local engine is QEMU", "localEngine=qemu" in dump())
ctl("knob", "vmProcess", str(OWN).lower())
adb("shell", "am", "set-standby-bucket", PKG, "active")
exempt(False)

# The app learned of the job on an earlier connection, and it ran an hour ago.
kill()
store(guestJobs=[JOB])
ran(hours_ago=1)
app()
wait("unrestricted battery use"); shot("jobs-asks")
ok("without the exemption: the banner names the job", JOB["name"] in " | ".join(texts()))
ok("without the exemption: the app says so", jobs_line().startswith("jobs allowed=false running=none"), jobs_line())
ok("without the exemption: nothing is scheduled", planned() == [], str(planned()))

exempt(True)
home(); app()
until("with the exemption: the job is scheduled as the app comes back", lambda: planned() == [ID], 20)
gone("unrestricted battery use"); ok("with the exemption: the banner is gone", True)

kill()
time.sleep(max(0, BOOT_GRACE_S - (time.time() - began)))
print(force(), flush=True)
until("a job that isn't due: Android starts the app", pid, 30)
time.sleep(10)
ok("a job that isn't due: starts no VM", not qemus() and not foreground(), f"{qemus()} {foreground()}")
ok("a job that isn't due: is still scheduled", planned() == [ID], str(planned()))

def job_boots(what):
    """Forces the due job in a dead app, and waits for its VM."""
    kill()
    ran(hours_ago=48)
    print(force(), flush=True)
    until(f"{what}: the VM starts from a dead process", qemus, 60)
    ok(f"{what}: as the child of the right process", [parent for _, parent in qemus()] == [pid(VM if OWN else PKG)], f"the app {pid()}, the VM's {pid(VM)}, {qemus()}")
    until(f"{what}: the app's service keeps it", lambda: foreground() == (["VmHostService", "VmService"] if OWN else ["VmService"]), 20)
    until(f"{what}: the notification names the job", lambda: f"Running the job {JOB['name']}" in notes(), 20)
    ok(f"{what}: the phone is kept awake", awake())
    ok(f"{what}: the app says so", f"running={JOB['name']}" in jobs_line(), jobs_line())
    ok(f"{what}: the run is on disk", "run" in record(), str(record()))

# A crash in the middle takes the VM along, and must not bring the job back.
job_boots("a job cut off")
adb("shell", "cmd", "statusbar", "expand-notifications"); time.sleep(2); shot("jobs-notice")
adb("shell", "cmd", "statusbar", "collapse")
kill()
app()
until("a job cut off: the user is told", lambda: "The VM went down while it ran" in notes(), 30)
home(); time.sleep(10)
ok("a job cut off: isn't started again", not qemus() and "run" not in record(), f"{qemus()} {record()}")
ok("a job cut off: counts as a run", record().get("tries") == 0 and planned() == [ID], f"{record()} {planned()}")

# The agent never answers here, so this is the whole way: there, waiting, and back.
job_boots("a job without an agent")
if OWN:
    # The app's process alone: the VM's has Android start it again, and it has the same run to see to.
    before, run, first = qemus(), record()["run"]["ref"], pid()
    crash(PKG)
    until("a crash of the app: Android starts it again", lambda: pid() not in (0, first), 60)
    until("a crash of the app: the job goes on", lambda: f"running={JOB['name']}" in jobs_line(), 30)
    until("a crash of the app: its service is back", lambda: foreground() == ["VmHostService", "VmService"], 30)
    ok("a crash of the app: the VM never noticed", qemus() == before, f"{before} {qemus()}")
    ok("a crash of the app: it's the same run", record().get("run", {}).get("ref") == run, str(record()))
    ok("a crash of the app: nobody is told yet", f"{JOB['name']} couldn't start" not in notes(), notes())
start = time.time()
until("a job without an agent: the VM is powered off", lambda: not qemus(), GIVE_UP_S)
print(f"given up on after {time.time() - start:.0f} s", flush=True)
until("a job without an agent: the user is told", lambda: f"{JOB['name']} couldn't start" in notes(), 20)
ok("a job without an agent: that sounds, over the last notice", not muted())
adb("shell", "cmd", "statusbar", "expand-notifications"); time.sleep(2); shot("jobs-told")
adb("shell", "cmd", "statusbar", "collapse")
until("a job without an agent: no service is left", lambda: not foreground(), 20)
until("a job without an agent: the phone may sleep", lambda: not awake(), 20)
ok("a job without an agent: it's to be tried again, later", record().get("tries") == 1 and "run" not in record() and planned() == [ID], f"{record()} {planned()}")
ok("a job without an agent: the VM is off in the app's eyes", "state=Stopped" in dump() and "running=none" in jobs_line(), dump()[:200])

if OWN:
    # The VM's process alone, before any agent could be asked: the app lives to see it, and the job never started.
    job_boots("a crash of the VM")
    crash(VM)
    until("a crash of the VM: no service is left", lambda: not foreground() and not qemus(), 30)
    until("a crash of the VM: the user is told why", lambda: "The VM's process ended" in notes(), 20)
    ok("a crash of the VM: the same news again is silent", muted())
    time.sleep(10)
    ok("a crash of the VM: it isn't started again at once", not qemus() and record().get("tries") == 1 and planned() == [ID], f"{qemus()} {record()} {planned()}")

# The user takes the exemption back, which nothing tells the app of: what's still scheduled comes to nothing.
kill()
ran(hours_ago=48)
exempt(False)
print(force(), flush=True)
until("the exemption taken back: Android starts the app", pid, 30)
until("the exemption taken back: nothing is scheduled", lambda: planned() == [], 30)
ok("the exemption taken back: no VM starts", not qemus() and not foreground(), f"{qemus()} {foreground()}")

kill()
store(guestJobs=[])
crashes = adb("logcat", "-d", "-b", "crash")
ok("no crash", PKG not in crashes, crashes[-6000:] if PKG in crashes else "")
ok("no thread's exception went uncaught", "uncaught in " not in adb("logcat", "-d", "-s", "PocketnixApp"))
print("EXIT", 1 if fails else 0)
sys.exit(1 if fails else 0)
