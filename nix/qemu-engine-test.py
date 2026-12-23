#!/usr/bin/env python3
"""checks.qemu-engine: the QEMU engine's command line against the real image.

Launches as QemuEngine does: guest RAM in a memfd of the launcher's, the two
children, console and QMP on inherited socketpairs, the agent over CONNECT on
vhost-device-vsock's socket. In order: guest RAM at the virt board's base, an
agent Hello, the kernel command line's extra, the guest's clock, a name resolved
through the supplied resolv.conf once the DHCP lease has named the guest's
nameserver, free pages going back to the memfd, a reboot read from QMP and a
Hello after it with logins held back, the console's login still coming with no
failed unit, a poweroff, then the boot menu on hvc0.
"""
import base64
import json
import os
import re
import shutil
import socket
import stat
import struct
import subprocess
import sys
import threading
import time

ENV = os.environ
RAM_MIB = 2048
RUN = os.path.abspath("run")
PROMPT = rb"@[^ ]+:~\]\$"
KERNEL = re.compile(rb"EFI stub: |Booting Linux|Linux version ")
BOOT_MENU = rb"Reboot Into Firmware Interface"
# CSI and two-byte escapes: the prompt's colours, systemd's status lines (`ESC M`, `ESC [K`). A letter
# ending one touches the next output's first character, which hides word boundaries from a parser.
ESCAPE = re.compile(rb"\x1b(?:\[[0-?]*[ -/]*[@-~]|[@-_])")
# What the stub resolver answers, and only it: the sandbox has no other.
NAME, ADDRESS = "q2.pocketnix.test", "192.0.2.77"
LONG = 1800
# The guest's nameserver comes with dhcpcd's lease, and dhcpcd starts after resolvconf.service, about
# when the agent says Hello, which doesn't wait for the network: under TCG the lease can take minutes.
LEASE = 1200
# On a busy machine dhcpcd can need longer than systemd's default to start, and systemd then kills and
# restarts it, lease and all, for as long as the machine is busy.
SLOW_START = "systemd.default_timeout_start_sec=600"
HOLD_LOGINS = base64.b64encode(b"[Service]\nExecStartPre=/run/current-system/sw/bin/sleep 120\n").decode()
T0 = time.monotonic()


def log(*a):
    print(f"[{time.monotonic() - T0:7.1f}s]", *a, flush=True)


def fail(what):
    log("FAILED:", what)
    sys.exit(1)


def render(args, values):
    return [re.sub(r"\{(\w+)\}", lambda m: str(values[m.group(1)]), a) for a in args]


def with_cmdline(args, more):
    return [f"{a} {more}" if "kernel-cmdline-extra=" in a else a for a in args]


class Console:
    """The launcher's end of a console socketpair; keeps everything it reads."""

    def __init__(self, sock):
        self.sock, self.buf, self.cv = sock, bytearray(), threading.Condition()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while True:
            try:
                d = self.sock.recv(65536)
            except OSError:
                return
            if not d:
                return
            sys.stdout.buffer.write(d.replace(b"\r", b""))
            sys.stdout.flush()
            with self.cv:
                self.buf += d
                self.cv.notify_all()

    def send(self, b):
        self.sock.sendall(b)

    def expect(self, rx, timeout, start=0):
        rx = re.compile(rx)
        end = time.monotonic() + timeout
        with self.cv:
            while True:
                m = rx.search(self.buf, start)
                if m:
                    return m
                left = end - time.monotonic()
                if left <= 0:
                    return None
                self.cv.wait(left)

    def run(self, cmd, tag, timeout=LONG):
        """cmd's exit code, and its output's lines without escapes or blank lines.

        The markers around the output are printed, never typed, so neither the tty's echo nor
        readline's redraw of the command line matches them. systemd's status lines, until `shell`
        quiets them, land between them as whole lines and escapes.
        """
        end = time.monotonic() + timeout
        with self.cv:
            start = len(self.buf)
        self.send(f"printf 'BEGIN-%s\\n' {tag}; {cmd}; printf '\\nEND-%s-%d\\n' {tag} $?\r".encode())
        begin = self.expect(rf"BEGIN-{tag}\r?\n".encode(), timeout, start)
        m = begin and self.expect(rf"END-{tag}-(\d+)".encode(), end - time.monotonic(), begin.end())
        if not m:
            fail(f"{tag} timed out")
        with self.cv:
            out = ESCAPE.sub(b"", bytes(self.buf[begin.end():m.start()])).decode(errors="replace")
        return int(m.group(1)), "\n".join(line for line in re.split(r"[\r\n]+", out) if line.strip())


class Qmp:
    def __init__(self, sock):
        self.sock, self.cv = sock, threading.Condition()
        self.shutdown, self.replies = None, []
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        try:
            for line in self.sock.makefile("rb"):
                msg = json.loads(line)
                with self.cv:
                    if msg.get("event") == "SHUTDOWN":
                        self.shutdown = msg["data"]["reason"]
                    elif "return" in msg or "error" in msg:
                        self.replies.append(msg)
                    self.cv.notify_all()
        except OSError:
            pass

    def cmd(self, execute, **args):
        with self.cv:
            n = len(self.replies)
        self.sock.sendall((json.dumps({"execute": execute, "arguments": args}) + "\n").encode())
        with self.cv:
            if not self.cv.wait_for(lambda: len(self.replies) > n, 30):
                fail(f"no answer to {execute}")
            return self.replies[n]


class Vm:
    def __init__(self, tag, cmdline=""):
        self.tag = tag
        for p in ("vhost.sock", "vm.vsock"):
            if os.path.exists(f"{RUN}/{p}"):
                os.unlink(f"{RUN}/{p}")
        self.memfd = os.memfd_create("guest-ram", 0)
        os.ftruncate(self.memfd, RAM_MIB << 20)
        os.pwrite(self.memfd, b"HOST", 1 << 20)
        values = {"dir": RUN, "ramMib": RAM_MIB, "ramFd": self.memfd, "firmware": ENV["FIRMWARE"], **ARGV["values"],
                  "disk": f"{RUN}/disk.img", "nic": "user,model=virtio-net-pci", "clockUsec": int(time.time() * 1e6)}
        self.vsock = subprocess.Popen([ENV["VSOCK"], *render(ARGV["vsock"], values)], stdout=sys.stderr)
        while not os.path.exists(f"{RUN}/vhost.sock"):
            if self.vsock.poll() is not None:
                fail("vhost-device-vsock exited")
            time.sleep(0.05)
        con, qmp = socket.socketpair(), socket.socketpair()
        values |= {"consoleFd": con[1].fileno(), "qmpFd": qmp[1].fileno()}
        env = dict(ENV, SLIRP_RESOLV_CONF=f"{RUN}/resolv.conf", LD_LIBRARY_PATH=ENV["SLIRP_LIB"])
        self.qemu = subprocess.Popen([ENV["QEMU"], *with_cmdline(render(ARGV["qemu"], values), f"{SLOW_START} {cmdline}")], stdin=subprocess.DEVNULL, env=env,
                                     pass_fds=[self.memfd, con[1].fileno(), qmp[1].fileno()])
        con[1].close()
        qmp[1].close()
        self.started = time.monotonic()
        self.launched = int(time.time())
        self.con, self.qmp = Console(con[0]), Qmp(qmp[0])
        self.qmp.cmd("qmp_capabilities")
        log(f"{tag}: QEMU {self.qemu.pid}, vhost-device-vsock {self.vsock.pid}")

    def hello(self):
        """CONNECT, then the app's Hello: fails fast until the guest's agent listens, so it retries."""
        end = time.monotonic() + LONG
        while time.monotonic() < end:
            if self.qemu.poll() is not None:
                fail(f"QEMU exited {self.qemu.returncode}")
            with socket.socket(socket.AF_UNIX) as s:
                s.settimeout(10)
                try:
                    s.connect(f"{RUN}/vm.vsock")
                    s.sendall(f"CONNECT {PORT}\n".encode())
                    f = s.makefile("rb")
                    if not f.readline().startswith(b"OK "):
                        raise OSError("no OK")
                    s.sendall((json.dumps(APP_HELLO) + "\n").encode())
                    h = json.loads(f.readline())
                    if h.get("type") != "hello":
                        fail(f"not a Hello: {h}")
                    log(f"{self.tag}: agent Hello {time.monotonic() - self.started:.1f} s after launch: {h}")
                    return
                except (OSError, ValueError):
                    time.sleep(2)
        fail("no agent Hello")

    def shell(self):
        if not self.con.expect(PROMPT, LONG):
            fail("no shell on hvc0")
        # The kernel's console messages reach hvc0 past the tty's locks, so one can split an output line
        # anywhere, markers included. SIGRTMIN+21 turns PID 1's status lines off.
        rc, _ = self.con.run("sudo dmesg --console-off && sudo kill -s RTMIN+21 1", "QUIET")
        if rc:
            fail(f"couldn't quiet the console: rc {rc}")

    def exits_with(self, reason):
        try:
            self.qemu.wait(300)
        except subprocess.TimeoutExpired:
            fail(f"QEMU is still up, waiting for {reason}")
        with self.qmp.cv:
            self.qmp.cv.wait_for(lambda: self.qmp.shutdown is not None, 10)
        if self.qmp.shutdown != reason:
            fail(f"QMP's SHUTDOWN said {self.qmp.shutdown}, not {reason}")
        log(f"{self.tag}: QEMU exited {self.qemu.returncode}, SHUTDOWN {reason}")
        self.vsock.kill()
        self.vsock.wait()
        os.close(self.memfd)


def dns_stub():
    """Answers A queries for NAME with ADDRESS, and anything else with NXDOMAIN."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("127.0.0.1", 53))

    def serve():
        while True:
            q, peer = s.recvfrom(512)
            i, labels = 12, []
            while q[i]:
                labels.append(q[i + 1:i + 1 + q[i]].decode())
                i += 1 + q[i]
            question = q[12:i + 5]
            qtype = struct.unpack(">H", q[i + 1:i + 3])[0]
            known = ".".join(labels) == NAME
            answer = known and qtype == 1
            head = q[:2] + struct.pack(">HHHHH", 0x8180 if known else 0x8183, 1, int(answer), 0, 0)
            rr = struct.pack(">HHHIH", 0xC00C, 1, 1, 60, 4) + socket.inet_aton(ADDRESS) if answer else b""
            s.sendto(head + question + rr, peer)

    threading.Thread(target=serve, daemon=True).start()


def timestamp(con, cmd, tag):
    rc, out = con.run(cmd, tag)
    found = re.findall(r"^\d{10}$", out, re.M)
    if rc or not found:
        fail(f"{cmd}: rc {rc}: {out!r}")
    return int(found[-1])


def blocks_mib(fd):
    return os.fstat(fd).st_blocks * 512 >> 20


def main():
    os.makedirs(RUN)
    disk = f"{RUN}/disk.img"
    raw = next(f for f in os.listdir(ENV["IMAGE"]) if f.endswith(".raw"))
    subprocess.run(["cp", "--sparse=always", f"{ENV['IMAGE']}/{raw}", disk], check=True)
    os.chmod(disk, stat.S_IRUSR | stat.S_IWUSR)
    os.truncate(disk, 8 << 30)
    dns_stub()
    with open(f"{RUN}/resolv.conf", "w") as f:
        f.write("nameserver 127.0.0.1\n")

    vm = Vm("first boot")
    seen = vm.qmp.cmd("human-monitor-command", **{"command-line": "xp /4bx 0x40100000"})["return"]
    if "0x48 0x4f 0x53 0x54" not in seen:
        fail(f"the memfd isn't guest RAM from 0x4000_0000: {seen}")
    log("guest RAM: the memfd's offset 1 MiB reads at 0x40100000")
    vm.hello()
    vm.shell()
    rc, out = vm.con.run("cat /proc/cmdline", "CMDLINE")
    if rc or "rd.systemd.default_device_timeout_sec=600" not in out:
        fail(f"SMBIOS's kernel command line extra isn't in {out}")
    # The launch's time, and nothing here corrects it: the sandbox has no NTP.
    behind = time.time() - timestamp(vm.con, "date +%s", "CLOCK")
    if not -5 <= behind < time.monotonic() - vm.started:
        fail(f"the guest's clock is {behind:.0f} s behind the host's, {time.monotonic() - vm.started:.0f} s after the launch")
    log(f"the guest's clock is {behind:.0f} s behind the host's")
    activated = timestamp(vm.con, "stat -c %Y /run/current-system", "ACTIVATED")
    if not vm.launched - 5 <= activated <= time.time():
        fail(f"activation's clock read {activated}, launched at {vm.launched}")
    rc, _ = vm.con.run(f"timeout {LEASE} sh -c 'until grep -q ^nameserver /etc/resolv.conf; do sleep 1; done'", "LEASE")
    if rc:
        _, out = vm.con.run("systemctl status --no-pager -l dhcpcd; journalctl -b --no-pager -o short-monotonic -u dhcpcd | tail -n 60; ip addr", "DHCPCD")
        log(out)
        fail(f"the guest's resolv.conf had no nameserver from the DHCP lease within {LEASE} s: rc {rc}")
    log("the guest's resolv.conf has the lease's nameserver")
    rc, out = vm.con.run(f"getent ahostsv4 {NAME}", "DNS")
    if rc or ADDRESS not in out:
        fail(f"{NAME} didn't resolve through resolv.conf: rc {rc}: {out}")
    log(f"{NAME} resolved to {ADDRESS} through the supplied resolv.conf")
    rc, _ = vm.con.run("sudo dd if=/dev/zero of=/dev/shm/fill bs=1M count=800 status=none", "FILL")
    if rc:
        fail("couldn't fill guest memory")
    full = blocks_mib(vm.memfd)
    rc, _ = vm.con.run("sudo rm /dev/shm/fill", "FREE")
    end = time.monotonic() + 300
    while blocks_mib(vm.memfd) > full - 400:
        if time.monotonic() > end:
            fail(f"free page reporting left the memfd at {blocks_mib(vm.memfd)} MiB from {full} MiB")
        time.sleep(2)
    log(f"free page reporting: the memfd went from {full} MiB to {blocks_mib(vm.memfd)} MiB")
    vm.con.send(b"sudo systemctl reboot\r")
    vm.exits_with("guest-reset")

    # As on a guest whose home-manager holds logins back: past `login`'s own timeout, which would leave no console.
    vm = Vm("after the reboot, logins held back", f"systemd.set_credential_binary=systemd.unit-dropin.systemd-user-sessions.service:{HOLD_LOGINS}")
    vm.hello()
    vm.shell()
    rc, _ = vm.con.run("test $(systemctl --failed --plain --no-legend | wc -l) = 0", "FAILED")
    if rc:
        fail("a unit failed")
    log("hvc0's login came once logins opened, and no unit failed")
    vm.con.send(b"sudo systemctl poweroff\r")
    vm.exits_with("guest-shutdown")

    vm = Vm("boot menu")
    end = time.monotonic() + LONG
    while not vm.con.expect(BOOT_MENU, 0):
        if time.monotonic() > end:
            fail("no boot menu on hvc0")
        if vm.con.expect(KERNEL, 0):
            fail("the kernel started: spaces on hvc0 didn't hold the boot menu")
        vm.con.send(b" ")
        time.sleep(0.05)
    log(f"boot menu on hvc0, {time.monotonic() - vm.started:.1f} s after launch")
    time.sleep(10)
    if vm.con.expect(KERNEL, 0):
        fail("the boot menu didn't hold")
    vm.con.send(b"\r")
    if not vm.con.expect(KERNEL, 300):
        fail("Enter on the boot menu didn't boot")
    vm.qmp.cmd("quit")
    vm.exits_with("host-qmp-quit")
    shutil.rmtree(RUN)
    log("PASS")


with open(ENV["ARGV"]) as f:
    ARGV = json.load(f)
PORT = ENV["PORT"]
APP_HELLO = {"type": "hello", "version": 1, "minVersion": 1, "app": "qemu-engine-test", "stream": "control"}
main()
