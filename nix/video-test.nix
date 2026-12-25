# A guest with both GUI backends and one with the video backend alone: the video stream as the app
# drives it (docs/video-protocol.md), with what clients of the desktop saw. `video-probe` runs in
# the guest, one step per run; each opens a stream, and a stream that just ends leaves the desktop.
{
  pkgs,
  self,
}: let
  inherit (pkgs) lib;
  wire = import ./wire.nix;
  sockets = wire.values wire.paths.sockets;
  frames = lib.concatMapStrings (e: "${e.name} = ${toString e.value}\n") (wire.video.frames.entries ++ lib.filter (e: lib.elem e.name ["JSON" "POINTER_MOTION" "POINTER_BUTTON" "POINTER_AXIS" "KEY" "MODIFIERS" "TOUCH_DOWN" "TOUCH_UP" "TOUCH_MOTION" "TOUCH_CANCEL" "TOUCH_FRAME"]) wire.gui.frames.entries);

  probe = pkgs.writers.writePython3Bin "video-probe" {flakeIgnore = ["E501" "E741"];} ''
    import json
    import os
    import pwd
    import re
    import select
    import socket
    import struct
    import subprocess
    import sys
    import tempfile
    import time

    ${frames}
    MAX_UNANSWERED = ${toString (wire.values wire.video.limits).MAX_UNANSWERED}
    VERSION = ${toString (wire.values wire.agent.versions).Version}
    FLAG_KEYFRAME = 1
    BTN_LEFT = 0x110
    KEY_A = 30
    KEY_ENTER = 28
    DK_AE_KEY = 39
    KEY_2 = 3
    KEY_RIGHTALT = 100
    MOD_SHIFT = 1
    MOD_ALT = 4
    AGENT = ("127.0.0.1", 9100)
    RUNTIME = "/run/user/1000"
    # The touch helper's format: the video crate's `contact`, its `SLOTS` and `READY`.
    TOUCH_SLOTS = 10
    TOUCH_READY = 1
    DESKTOP_DIR = f"{RUNTIME}/pocketnix-desktop"
    SWAY = "${pkgs.sway}/bin/swaymsg"
    # Its stdout is a pipe here, which it would otherwise hold back.
    WEV = "${pkgs.coreutils}/bin/stdbuf -oL ${pkgs.wev}/bin/wev"


    def fail(msg):
        sys.exit(f"FAILED: {msg}")


    def user(cmd):
        return ["runuser", "-u", "nixos", "--", "env", f"XDG_RUNTIME_DIR={RUNTIME}", "sh", "-c", cmd]


    def sh(cmd):
        r = subprocess.run(user(cmd), capture_output=True, text=True)
        if r.returncode != 0:
            fail(f"{cmd}: {r.returncode} {r.stderr}")
        return r.stdout


    def display():
        for line in open(f"{DESKTOP_DIR}/env"):
            if line.startswith("WAYLAND_DISPLAY="):
                return line.strip().split("=", 1)[1]
        fail("no display in the desktop's env file")


    def sway(cmd):
        return sh(f"SWAYSOCK={DESKTOP_DIR}/sway.sock {SWAY} {cmd}")


    started = []


    def client(cmd):
        """Starts a client of the desktop as a new transient unit, whose journal is its alone."""
        unit = f"probe-{os.getpid()}-{len(started)}"
        started.append(unit)
        sh(f"systemd-run --user --quiet --collect --unit={unit} -p KillMode=control-group -E WAYLAND_DISPLAY={display()} {cmd}")
        return unit


    def stop_client(unit):
        subprocess.run(user(f"systemctl --user stop {unit}"), capture_output=True)


    def journal(unit):
        return sh(f"journalctl --user -u {unit} -o cat --no-pager")


    def wait_until(what, check, timeout=20):
        end = time.monotonic() + timeout
        while True:
            got = check()
            if got:
                return got
            if time.monotonic() > end:
                fail(f"timed out waiting for {what}")
            time.sleep(0.1)


    class Unit:
        def __init__(self, seq, pts, keyframe, data):
            self.seq, self.pts, self.keyframe, self.data = seq, pts, keyframe, data


    class Stream:
        def __init__(self, width=1280, height=720, scale=1.0, codecs=("h264",), **extra):
            self.s = socket.create_connection(AGENT)
            self.buf = b""
            self.json = []
            self.last_seq = 0
            hello = {"type": "hello", "version": VERSION, "stream": "video", "app": "video-probe", "width": width, "height": height, "scale": scale, "codecs": list(codecs), **extra}
            self.s.sendall(json.dumps(hello).encode() + b"\n")
            line = self.read_line(30)
            self.answer = json.loads(line)

        def fill(self, n, timeout):
            end = time.monotonic() + timeout
            while len(self.buf) < n:
                left = end - time.monotonic()
                if left <= 0 or not select.select([self.s], [], [], left)[0]:
                    return False
                try:
                    b = self.s.recv(1 << 20)
                except (BrokenPipeError, ConnectionResetError):
                    b = b""  # An answer crossed the end; all that was sent before it has been read.
                if not b:
                    raise EOFError
                self.buf += b
            return True

        def read_line(self, timeout):
            end = time.monotonic() + timeout
            while b"\n" not in self.buf:
                if not self.fill(len(self.buf) + 1, end - time.monotonic()):
                    fail("no answer to the Hello")
            line, self.buf = self.buf.split(b"\n", 1)
            return line

        def frame(self, timeout):
            """The next frame's type and payload, or None after timeout. EOFError at the end."""
            if not self.fill(5, timeout):
                return None
            typ, length = struct.unpack(">BI", self.buf[:5])
            if length > 1 << 20:
                fail(f"a frame of {length} bytes")
            self.fill(5 + length, 30) or fail("a frame cut short")
            payload = self.buf[5:5 + length]
            self.buf = self.buf[5 + length:]
            return typ, payload

        def unit(self, timeout=30, stop_at=None):
            """The next whole unit, or None after timeout or a JSON frame of type stop_at. JSON
            frames go to self.json."""
            end = time.monotonic() + timeout
            while True:
                f = self.frame(max(0, end - time.monotonic()))
                if f is None:
                    return None
                typ, p = f
                if typ == JSON:
                    self.json.append(json.loads(p))
                    if self.json[-1]["type"] == stop_at:
                        return None
                    continue
                if typ != UNIT:
                    fail(f"frame type {typ:#x} outside a unit")
                seq, pts, flags, size = struct.unpack(">QQBI", p[:21])
                data = p[21:]
                while len(data) < size:
                    f = self.frame(30)
                    if f is None or f[0] != UNIT_DATA:
                        fail("something other than UNIT_DATA inside a unit")
                    if struct.unpack(">Q", f[1][:8])[0] != seq:
                        fail("UNIT_DATA of another seq")
                    data += f[1][8:]
                if len(data) != size:
                    fail(f"a unit of {len(data)} bytes, said {size}")
                if seq != self.last_seq + 1:
                    fail(f"seq {seq} after {self.last_seq}")
                self.last_seq = seq
                return Unit(seq, pts, bool(flags & FLAG_KEYFRAME), data)

        def send(self, typ, payload=b""):
            self.s.sendall(struct.pack(">BI", typ, len(payload)) + payload)

        def send_json(self, msg):
            self.send(JSON, json.dumps(msg).encode())

        def presented(self, seq):
            try:
                self.send(PRESENTED, struct.pack(">Q", seq))
            except (BrokenPipeError, ConnectionResetError):
                pass  # The stream has ended, and what it said before that is still to be read.

        def want_json(self, kind, timeout=30, answer=True):
            """Reads on, answering units, until a JSON message of this type comes."""
            end = time.monotonic() + timeout
            while True:
                for m in self.json:
                    if m["type"] == kind:
                        self.json.remove(m)
                        return m
                if time.monotonic() > end:
                    fail(f"no {kind} message: {self.json}")
                u = self.unit(0.2, stop_at=kind)
                if u and answer:
                    self.presented(u.seq)

        def settle(self, quiet=1.5, timeout=60):
            """Answers units until none has come for `quiet`: returns the last."""
            end = time.monotonic() + timeout
            last = None
            while time.monotonic() < end:
                u = self.unit(quiet)
                if u is None:
                    return last
                self.presented(u.seq)
                last = u
            fail("the desktop never stopped changing")

        def picture(self):
            """A keyframe showing the desktop now, answered."""
            self.send(KEYFRAME)
            while True:
                u = self.unit(10) or fail("no unit for a KEYFRAME")
                self.presented(u.seq)
                if u.keyframe:
                    return u

        def motion(self, x, y):
            self.send(POINTER_MOTION, struct.pack(">Iff", 1, x, y))

        def button(self, x, y, pressed):
            self.send(POINTER_BUTTON, struct.pack(">IffIB", 1, x, y, BTN_LEFT, pressed))

        def axis(self, x, y, v120y):
            self.send(POINTER_AXIS, struct.pack(">IffBBffii", 1, x, y, 0, 0, 0.0, 0.0, 0, v120y))

        def key(self, code, pressed):
            self.send(KEY, struct.pack(">IIB", 1, code, pressed))

        def touch_down(self, ident, x, y):
            self.send(TOUCH_DOWN, struct.pack(">IIff", 1, ident, x, y))

        def touch_motion(self, ident, x, y):
            self.send(TOUCH_MOTION, struct.pack(">IIff", 1, ident, x, y))

        def touch_up(self, ident):
            self.send(TOUCH_UP, struct.pack(">II", 1, ident))

        def touch_cancel(self):
            self.send(TOUCH_CANCEL, struct.pack(">I", 1))

        def touch_frame(self):
            self.send(TOUCH_FRAME, struct.pack(">I", 1))

        def ended(self, timeout=20):
            """Reads to the end of the stream, answering nothing."""
            end = time.monotonic() + timeout
            try:
                while time.monotonic() < end:
                    self.unit(0.5)
            except EOFError:
                return True
            return False

        def close(self):
            self.s.close()


    def nal_types(data):
        out, i = [], data.find(b"\0\0\1")
        while i >= 0:
            out.append(data[i + 3] & 0x1f)
            i = data.find(b"\0\0\1", i + 3)
        return out


    def write_h264(units):
        f = tempfile.NamedTemporaryFile(suffix=".h264", delete=False)
        for u in units:
            f.write(u.data)
        f.close()
        return f.name


    def probe_frames(units):
        path = write_h264(units)
        out = subprocess.run(["ffprobe", "-v", "error", "-f", "h264", "-show_frames", "-show_entries", "frame=width,height,key_frame,pict_type,pix_fmt,color_space,color_range,color_primaries,color_transfer", "-of", "json", path], capture_output=True, text=True, check=True).stdout
        os.unlink(path)
        return json.loads(out)["frames"]


    def rgb(unit):
        """A keyframe decoded by its own VUI's claims: (width, height, RGB bytes)."""
        path = write_h264([unit])
        w_h = probe_frames([unit])[0]
        out = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "h264", "-i", path, "-frames:v", "1", "-vf", "scale=in_color_matrix=bt601:in_range=tv:out_range=pc:flags=accurate_rnd+full_chroma_int,format=rgb24", "-f", "rawvideo", "-"], capture_output=True, check=True).stdout
        os.unlink(path)
        return w_h["width"], w_h["height"], out


    def pixel(picture, x, y):
        w, _, data = picture
        return tuple(data[(y * w + x) * 3:(y * w + x) * 3 + 3])


    def near(got, want, slack=8):
        return all(abs(a - b) <= slack for a, b in zip(got, want))


    def fullscreen(app_id):
        sway(f"'for_window [app_id=\"{app_id}\"] fullscreen enable'")


    def clock_us():
        return time.clock_gettime_ns(time.CLOCK_MONOTONIC) // 1000


    def step_handshake():
        t = time.monotonic()
        s = Stream(1280, 720)
        print(f"Hello to answer: {(time.monotonic() - t) * 1000:.0f} ms")
        a = s.answer
        if a.get("type") != "hello" or a.get("version") != VERSION:
            fail(f"the answer: {a}")
        if (a["width"], a["height"], a["scale"], a["codec"]) != (1280, 720, 1.0, "h264"):
            fail(f"the answer: {a}")
        if not a.get("instance") or a.get("touch") is not True:
            fail(f"the answer: {a}")
        first = s.unit() or fail("no first unit")
        print(f"Hello to first unit: {(time.monotonic() - t) * 1000:.0f} ms")
        if first.seq != 1 or not first.keyframe:
            fail(f"the first unit: seq {first.seq}, keyframe {first.keyframe}")
        # x264's SEI says how it was set: more threads than one lose on a phone.
        for setting in (b"threads=1", b"sliced_threads=0", b"bframes=0"):
            if setting not in first.data:
                fail(f"x264 runs without {setting}")
        types = nal_types(first.data)
        if not {5, 7, 8} <= set(types) or types.index(7) > types.index(5):
            fail(f"a keyframe's NAL types: {types}")
        if abs(clock_us() - first.pts) > 30_000_000:
            fail(f"pts {first.pts} against the clock's {clock_us()}")
        s.presented(1)
        info = probe_frames([first])[0]
        print(info)
        want = {"width": 1280, "height": 720, "pix_fmt": "yuv420p", "color_range": "tv", "color_space": "smpte170m", "color_primaries": "smpte170m", "color_transfer": "smpte170m", "key_frame": 1}
        for k, v in want.items():
            if info.get(k) != v:
                fail(f"the stream's {k} is {info.get(k)}, want {v}")
        s.settle()
        # An idle desktop sends nothing.
        extra = s.unit(2)
        if extra is not None:
            fail(f"a unit from an idle desktop: {extra.seq}")
        # KEYFRAME makes one, nothing having changed, IDR with its headers.
        s.send(KEYFRAME)
        u = s.unit(5) or fail("no unit for a KEYFRAME")
        if not u.keyframe or not {5, 7, 8} <= set(nal_types(u.data)):
            fail(f"after KEYFRAME: {u.keyframe} {nal_types(u.data)}")
        frames = probe_frames([first, u])
        if len(frames) != 2 or frames[1]["pict_type"] != "I":
            fail(f"decoded {frames}")
        s.close()
        print(json.dumps({"instance": a["instance"]}))


    def step_pointer():
        s = Stream(1280, 720)
        fullscreen("wev")
        wev = client(WEV)
        wait_until("wev's window", lambda: "wev" in sway("-t get_tree"))
        s.settle()
        s.motion(640, 360)
        wait_until("wev's motion", lambda: "x, y: 640.000000, 360.000000" in journal(wev))
        s.button(640, 360, 1)
        s.button(640, 360, 0)
        wait_until("wev's press", lambda: "state: 1 (pressed)" in journal(wev))
        wait_until("wev's release", lambda: "state: 0 (released)" in journal(wev))
        # Half a notch twice is one step.
        s.axis(640, 360, 60)
        time.sleep(0.5)
        if "axis_discrete" in journal(wev) or "value120" in journal(wev):
            fail("half a notch reached the client")
        s.axis(640, 360, 60)
        wait_until("wev's scroll", lambda: "value120: 120" in journal(wev) or "axis_discrete" in journal(wev))
        # At scale 2, a stream's pixel is half a desktop's.
        s.send_json({"type": "output", "width": 1280, "height": 720, "scale": 2.0})
        got = s.want_json("output")
        if got["scale"] != 2.0:
            fail(f"the output in force: {got}")
        s.settle()
        s.motion(400, 200)
        wait_until("wev's motion at scale 2", lambda: "x, y: 200.000000, 100.000000" in journal(wev))
        s.send_json({"type": "output", "width": 1280, "height": 720, "scale": 1.0})
        s.want_json("output")
        # A button held as the stream ends goes up.
        s.settle()
        before = journal(wev).count("state: 0 (released)")
        pressed = journal(wev).count("state: 1 (pressed)")
        s.button(100, 100, 1)
        wait_until("the held press", lambda: journal(wev).count("state: 1 (pressed)") > pressed)
        s.close()
        wait_until("the held button's release", lambda: journal(wev).count("state: 0 (released)") > before)
        stop_client(wev)


    def step_keyboard():
        s = Stream(1280, 720)
        fullscreen("wev")
        wev = client(WEV)
        wait_until("wev's window", lambda: "wev" in sway("-t get_tree"))
        s.settle()
        s.motion(640, 360)
        s.button(640, 360, 1)
        s.button(640, 360, 0)
        s.key(KEY_A, 1)
        s.key(KEY_A, 0)
        wait_until("wev's key", lambda: "sym: a " in journal(wev))
        s.send(MODIFIERS, struct.pack(">IB", 1, MOD_SHIFT))
        wait_until("wev's modifier", lambda: "depressed: 00000001" in journal(wev))
        s.send(MODIFIERS, struct.pack(">IB", 1, 0))
        # Text: a key the keymap has, one needing Shift, and one it lacks.
        s.send_json({"type": "text", "window": 1, "text": "bCé"})
        wait_until("typed text", lambda: all(w in journal(wev) for w in ("sym: b ", "sym: C ", "sym: eacute ")))
        # Another window's text goes nowhere, and neither does an unknown message.
        s.send_json({"type": "text", "window": 2, "text": "z"})
        s.send_json({"type": "future-message"})
        s.send(0x7f, b"future frame")
        s.send_json({"type": "keyboard-layout", "layout": "dk", "variant": ""})
        s.key(DK_AE_KEY, 1)
        s.key(DK_AE_KEY, 0)
        wait_until("the layout's key", lambda: "sym: ae " in journal(wev))
        # AltGr, with the Alt that Android sets for it: Mod5 is level 3, Mod1 would be Alt.
        s.key(KEY_RIGHTALT, 1)
        s.send(MODIFIERS, struct.pack(">IB", 1, MOD_ALT))
        s.key(KEY_2, 1)
        s.key(KEY_2, 0)
        wait_until("AltGr's character", lambda: "sym: at " in journal(wev))
        s.key(KEY_RIGHTALT, 0)
        s.send(MODIFIERS, struct.pack(">IB", 1, 0))
        if "depressed: 00000080" not in journal(wev) or "depressed: 00000008" in journal(wev):
            fail("AltGr held Alt")
        if "sym: z " in journal(wev):
            fail("another window's text arrived")
        s.send_json({"type": "keyboard-layout", "layout": "us", "variant": ""})
        # A key held as the stream ends goes up.
        before = journal(wev).count("state: 0 (released)")
        pressed = journal(wev).count("state: 1 (pressed)")
        s.key(KEY_A, 1)
        wait_until("the held key", lambda: journal(wev).count("state: 1 (pressed)") > pressed)
        s.close()
        wait_until("the held key's release", lambda: journal(wev).count("state: 0 (released)") > before)
        stop_client(wev)


    def step_ime():
        s = Stream(1280, 720)
        fullscreen("probe-ime")
        out = "/tmp/video-ime.txt"
        sh(f"rm -f {out}")
        term = client(f"${pkgs.foot}/bin/foot -a probe-ime sh -c 'cat > {out}'")
        wait_until("foot's window", lambda: "probe-ime" in sway("-t get_tree"))
        s.settle()
        t = s.want_json("text-input")
        while s.json:
            if s.json[0]["type"] == "text-input":
                t = s.json[0]
            s.json.pop(0)
        print(t)
        if t["window"] != 1 or t["session"] < 1 or t["purpose"] not in ("normal", "terminal"):
            fail(f"the text input: {t}")
        # foot takes a `done` behind its own commits for stale, so each waits for it to settle,
        # as the app's rules for a text input with no text have it.
        s.send_json({"type": "ime", "session": t["session"], "serial": 1, "preedit": "h\u00e9"})
        s.settle()
        print(s.json)
        s.send_json({"type": "ime", "session": t["session"], "serial": 2, "commit": "h\u00e9llo ime"})
        s.settle()
        s.key(KEY_ENTER, 1)
        s.key(KEY_ENTER, 0)
        wait_until("the committed text", lambda: "héllo ime" in sh(f"cat {out} 2>/dev/null || true"))
        # A session gone by: its edit goes nowhere.
        s.send_json({"type": "ime", "session": t["session"] + 100, "serial": 3, "commit": "stale"})
        s.settle()
        s.key(KEY_ENTER, 1)
        s.key(KEY_ENTER, 0)
        s.settle()
        if "stale" in sh(f"cat {out}"):
            fail("an old session's edit arrived")
        stop_client(term)
        while s.want_json("text-input")["window"] != 0:
            pass
        s.close()


    def noise():
        """A client that repaints the whole output for as long as it runs."""
        fullscreen("probe-noise")
        u = client("${pkgs.foot}/bin/foot -a probe-noise sh -c 'while :; do head -c 3000 /dev/urandom | base64; done'")
        wait_until("the noise's window", lambda: "probe-noise" in sway("-t get_tree"))
        return u


    def step_flow():
        s = Stream(1280, 720)
        n = noise()
        # Unanswered, it stops at the limit, and skips rather than queues.
        units = []
        while len(units) < MAX_UNANSWERED:
            units.append(s.unit(10) or fail(f"only {len(units)} units before the limit"))
        extra = s.unit(1.5)
        if extra is not None:
            fail(f"a unit past the limit: {extra.seq}")
        # An answer lifts it at once, for a unit showing the desktop now, and answering
        # the last seq answers them all.
        t = time.monotonic()
        s.presented(units[-1].seq)
        u = s.unit(1) or fail("no unit after the answer lifted the limit")
        print(f"answer to next unit: {(time.monotonic() - t) * 1000:.1f} ms")
        for _ in range(MAX_UNANSWERED - 1):
            s.unit(5) or fail("the limit came early")
        extra = s.unit(1.5)
        if extra is not None:
            fail(f"a unit past the limit: {extra.seq}")
        # A hidden app's return: KEYFRAME, then PRESENTED: what the answer lifts is a keyframe.
        s.send(KEYFRAME)
        s.presented(s.last_seq)
        u = s.unit(5) or fail("no unit after the return")
        if not u.keyframe:
            fail("the unit after the return isn't a keyframe")
        # Keyframes come only when asked.
        last, count, key = u, 0, 0
        t, cpu = time.monotonic(), bridge_cpu()
        size = 0
        while time.monotonic() - t < 5:
            s.presented(last.seq)
            last = s.unit(5) or fail("the noise stopped")
            count, key, size = count + 1, key + last.keyframe, size + len(last.data)
        elapsed, used = time.monotonic() - t, bridge_cpu() - cpu
        print(f"1280x720 noise, in this VM: {count / elapsed:.1f} fps, {used / max(count, 1) * 1000:.2f} ms bridge CPU a frame, {size * 8 / elapsed / 1e6:.1f} Mbit/s")
        if key != 0:
            fail(f"{key} keyframes nobody asked for")
        if count < 5:
            fail(f"only {count} units in 5 s of noise")
        frames = probe_frames(units + [])
        if any(f["pict_type"] == "B" for f in frames):
            fail("B-frames")
        s.close()
        # A cap holds on the same noise.
        cap = 1_000_000
        s = Stream(1280, 720, maxBitrate=cap)
        s.presented((s.unit(10) or fail("no first unit")).seq)
        t, size = time.monotonic(), 0
        while time.monotonic() - t < 5:
            u = s.unit(5) or fail("the noise stopped")
            s.presented(u.seq)
            size += len(u.data)
        rate = size * 8 / (time.monotonic() - t)
        print(f"capped at {cap}: {rate / 1e6:.2f} Mbit/s")
        if rate > cap * 1.5:
            fail(f"{rate} bit/s under a cap of {cap}")
        s.close()
        stop_client(n)


    def bridge_cpu():
        pid = sh("systemctl --user show -p MainPID --value pocketnix-video.service").strip()
        fields = open(f"/proc/{pid}/stat").read().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")


    def output_mode():
        o = json.loads(sway("-t get_outputs"))[0]
        return o["current_mode"]["width"], o["current_mode"]["height"], o["scale"]


    def resize(s, w, h, want):
        s.send_json({"type": "output", "width": w, "height": h, "scale": 1.0})
        # Everything up to the answer is at the old size; what follows starts with a keyframe.
        got = None
        end = time.monotonic() + 20
        while got is None:
            u = s.unit(0.5, stop_at="output")
            if u:
                s.presented(u.seq)
            for m in s.json:
                if m["type"] == "output":
                    got = m
                    s.json.remove(m)
            if time.monotonic() > end:
                fail(f"no answer to output {w}x{h}")
        if (got["width"], got["height"]) != want:
            fail(f"output {w}x{h} answered {got}")
        u = s.unit(10) or fail(f"no unit after output {w}x{h}")
        s.presented(u.seq)
        if not u.keyframe:
            fail(f"the unit after output {w}x{h} isn't a keyframe")
        info = probe_frames([u])[0]
        if (info["width"], info["height"]) != want:
            fail(f"after output {w}x{h}, a unit of {info['width']}x{info['height']}")
        if output_mode()[:2] != want:
            fail(f"the desktop's output is {output_mode()}, want {want}")
        return u


    def step_resize():
        s = Stream(1122, 504)
        if (s.answer["width"], s.answer["height"]) != (1122, 504):
            fail(f"the answer: {s.answer}")
        s.settle()
        # A rotation: the Hello's size doesn't bound it, and nothing has to change on screen.
        resize(s, 504, 1122, (504, 1122))
        s.settle()
        resize(s, 1122, 504, (1122, 504))
        s.settle()
        # Odd sizes round down.
        resize(s, 505, 1123, (504, 1122))
        s.settle()
        # The same size is still answered, with a keyframe.
        resize(s, 504, 1122, (504, 1122))
        s.settle()
        # The desktop changing its own output, here to an odd size: the stream follows.
        sway("-- output HEADLESS-1 mode --custom 801x600@60Hz")
        got = s.want_json("output")
        if (got["width"], got["height"]) != (800, 600):
            fail(f"after the desktop's own change: {got}")
        u = s.unit(10) or fail("no unit after the desktop's own change")
        s.presented(u.seq)
        info = probe_frames([u])[0]
        if not u.keyframe or (info["width"], info["height"]) != (800, 600):
            fail(f"after the desktop's own change, {info}")
        resize(s, 504, 1122, (504, 1122))
        s.settle()
        # Input after a rotation lands by the new size.
        fullscreen("wev")
        wev = client(WEV)
        wait_until("wev's window", lambda: "wev" in sway("-t get_tree"))
        s.settle()
        s.motion(252, 900)
        wait_until("wev's motion after rotating", lambda: "x, y: 252.000000, 900.000000" in journal(wev))
        stop_client(wev)
        s.close()


    def step_colour():
        s = Stream(640, 480)
        for name, colour, want in (("red", "ff0000", (255, 0, 0)), ("green", "00ff00", (0, 255, 0)), ("blue", "0000ff", (0, 0, 255))):
            fullscreen("probe-colour")
            u = client(f"${pkgs.foot}/bin/foot -a probe-colour -o colors-dark.background={colour} -o colors-dark.cursor={colour}\\ {colour} sleep 100")
            wait_until("the colour's window", lambda: "probe-colour" in sway("-t get_tree"))
            s.settle()
            got = pixel(rgb(s.picture()), 320, 300)
            print(f"{name}: {got}")
            if not near(got, want):
                fail(f"{name} decoded as {got}")
            stop_client(u)
            wait_until("the colour's window to go", lambda: "probe-colour" not in sway("-t get_tree"))
            s.settle()
        s.close()


    def step_cursor():
        s = Stream(640, 480)
        fullscreen("probe-cursor")
        u = client("${pkgs.foot}/bin/foot -a probe-cursor -o colors-dark.background=000000 sleep 100")
        wait_until("the cursor's window", lambda: "probe-cursor" in sway("-t get_tree"))
        s.settle()
        s.motion(100, 400)
        s.settle()
        a = rgb(s.picture())
        s.motion(500, 400)
        s.settle()
        b = rgb(s.picture())

        def lit(picture, cx, cy):
            return sum(1 for y in range(cy - 2, cy + 30) for x in range(cx - 2, cx + 30) if sum(pixel(picture, x, y)) > 60)

        print(f"lit pixels: at the cursor {lit(a, 100, 400)} then {lit(b, 100, 400)}; at the other spot {lit(a, 500, 400)} then {lit(b, 500, 400)}")
        if lit(a, 100, 400) == 0 or lit(b, 500, 400) == 0:
            fail("the picture has no cursor")
        if lit(b, 100, 400) != 0 or lit(a, 500, 400) != 0:
            fail("the cursor isn't where it was sent")
        s.close()
        stop_client(u)


    def step_replace():
        a = Stream(640, 480)
        instance = a.answer["instance"]
        a.presented((a.unit() or fail("no first unit")).seq)
        b = Stream(640, 480)
        if b.answer["instance"] != instance:
            fail("a new stream changed the instance")
        if not a.ended():
            fail("the old stream didn't end")
        u = b.unit() or fail("no first unit")
        if u.seq != 1 or not u.keyframe:
            fail(f"the new stream's first unit: {u.seq} {u.keyframe}")
        # A dropped link comes back to the same desktop.
        b.close()
        c = Stream(640, 480)
        if c.answer["instance"] != instance:
            fail("a dropped stream changed the instance")
        u = c.unit() or fail("no first unit")
        if u.seq != 1 or not u.keyframe:
            fail(f"after a drop, the first unit: {u.seq} {u.keyframe}")
        c.send(JSON, b"{not json")
        if not c.ended():
            fail("a violation didn't end the stream")
        d = Stream(640, 480)
        if d.answer["instance"] != instance:
            fail("a violation changed the instance")
        d.close()


    def step_refused():
        s = socket.create_connection(AGENT)
        s.sendall(json.dumps({"type": "hello", "version": VERSION, "stream": "video", "width": 640, "height": 480, "codecs": ["av1"]}).encode() + b"\n")
        f = s.makefile()
        a = json.loads(f.readline())
        if a.get("type") != "error" or a.get("code") != "invalid":
            fail(f"no shared codec answered {a}")
        if f.readline() != "":
            fail("a refusal left the stream open")


    def step_unavailable():
        s = Stream(640, 480)
        a = s.answer
        if a.get("type") != "error" or a.get("code") != "unavailable":
            fail(f"a desktop that can't start answered {a}")


    def launcher_running():
        return subprocess.run(["pgrep", "-x", "fuzzel"], capture_output=True).returncode == 0


    def foots():
        return sway("-t get_tree").count('"app_id": "foot"')


    def launcher_started():
        """Whether it starts within what a tap takes; a next tap on Apps would close it again."""
        end = time.monotonic() + 1.5
        while time.monotonic() < end:
            if launcher_running():
                return True
            time.sleep(0.05)
        return False


    def tap_apps(s):
        """The blocks are right-aligned, by fonts this needn't know. From the left, the first to
        answer a tap is the bar's first, Apps."""
        for x in range(400, 1280, 20):
            s.button(x, 28, 1)
            s.button(x, 28, 0)
            if launcher_started():
                return x
        fail("no tap on the bar opened the launcher")


    def step_bar():
        s = Stream(1280, 720)
        s.settle()
        before = rgb(s.picture())
        apps_x = tap_apps(s)
        s.settle(quiet=2)
        if not launcher_running():
            fail("the launcher didn't stay up")
        u = s.picture()
        with open("/tmp/launcher.h264", "wb") as f:
            f.write(u.data)
        after = rgb(u)
        changed = sum(1 for y in range(70, 700, 10) for c in range(0, 1280, 10) if pixel(before, c, y) != pixel(after, c, y))
        print(f"the launcher changed {changed} sampled pixels")
        if changed < 100:
            fail("the launcher doesn't show")
        # Tapping Apps again closes it.
        s.button(apps_x, 28, 1)
        s.button(apps_x, 28, 0)
        wait_until("the second tap to close the launcher", lambda: not launcher_running())
        s.settle()
        # The bar's other blocks, from the right edge: Close ends the focused window, and Terminal
        # opens one.
        count = foots()
        for x in range(1270, 400, -20):
            s.button(x, 28, 1)
            s.button(x, 28, 0)
            s.settle(quiet=0.3)
            if launcher_started():
                fail("the sweep from the right reached Apps before Close did anything")
            if foots() < count:
                break
        else:
            fail("no tap on the bar closed a window")
        count = foots()
        for x in range(x, 400, -20):
            s.button(x, 28, 1)
            s.button(x, 28, 0)
            s.settle(quiet=0.3)
            if foots() > count:
                break
            count = foots()
        else:
            fail("no tap on the bar opened a terminal")
        s.settle()
        # A tap on a row of its list starts that app: the example guest's one is htop, in a
        # terminal. Rows are font-sized, so taps go down from the bar until one lands.
        s.button(apps_x, 28, 1)
        s.button(apps_x, 28, 0)
        launcher_started() or fail("the launcher didn't open again")
        s.settle(quiet=2)
        count = foots()
        for y in range(70, 400, 16):
            s.button(640, y, 1)
            s.button(640, y, 0)
            s.settle(quiet=0.3)
            if not launcher_running():
                break
        else:
            fail("no tap on the list started anything")
        wait_until("the app from the launcher", lambda: foots() > count)
        s.close()


    def step_shot():
        """Writes what a new desktop shows, for a person to look at."""
        s = Stream(1280, 720)
        s.settle(quiet=2)
        with open("/tmp/desktop.h264", "wb") as f:
            f.write(s.picture().data)
        s.close()


    class Finger:
        """One finger on a stream, as the app's Touch mode drives it."""

        def __init__(self, stream):
            self.stream = stream
            self.ident = 0

        def down(self, x, y):
            self.ident += 1
            self.stream.touch_down(self.ident, x, y)
            self.stream.touch_frame()

        def move(self, x, y):
            self.stream.touch_motion(self.ident, x, y)
            self.stream.touch_frame()

        def up(self):
            self.stream.touch_up(self.ident)
            self.stream.touch_frame()

        def tap(self, x, y):
            self.down(x, y)
            time.sleep(0.05)
            self.up()


    FUZZEL_SELECTION = (0x45, 0x47, 0x5a)
    FUZZEL_BACKGROUND = (0x1e, 0x1e, 0x2e)
    # The smallest target Android's accessibility guidance allows, in dp: a desktop pixel is one
    # when the app's scale is the display's density times the stream's size over the view's.
    MIN_TARGET = 48


    def find_apps_by_finger(f, s, size, scale):
        # Its three blocks take under 360 desktop pixels, from the right.
        for x in range(max(0, size[0] - int(360 * scale)), size[0], 24):
            f.tap(x, 28 * scale)
            if launcher_started():
                s.settle(quiet=1.5)
                return x
        fail("no tap on the bar opened the launcher")


    def open_by_finger(f, s, x, size, scale):
        f.tap(x, 28 * scale)
        launcher_started() or fail("a tap on Apps didn't open the launcher")
        s.settle(quiet=1.5)


    def save_png(unit, path):
        h264 = write_h264([unit])
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "h264", "-i", h264, "-frames:v", "1", path], check=True)
        os.unlink(h264)


    def selected_row(picture, size):
        """The top and height of the launcher's selected row."""
        x = size[0] * 4 // 5  # Right of the row's text.
        top = next((y for y in range(size[1]) if near(pixel(picture, x, y), FUZZEL_SELECTION, 4)), None)
        if top is None:
            fail("the launcher shows no selected row")
        height = next((n for n in range(size[1] - top) if not near(pixel(picture, x, top + n), FUZZEL_SELECTION, 4)), 0)
        return top, height


    def check_launcher_fits(picture, size):
        """Its window's background doesn't run off an edge."""
        top, height = selected_row(picture, size)
        middle = top + height // 2
        if near(pixel(picture, 1, middle), FUZZEL_BACKGROUND, 4) or near(pixel(picture, size[0] - 2, middle), FUZZEL_BACKGROUND, 4):
            fail(f"the launcher runs off the sides of {size}")
        if near(pixel(picture, size[0] // 2, size[1] - 2), FUZZEL_BACKGROUND, 4):
            fail(f"the launcher runs off the bottom of {size}")


    def launched():
        return sorted(n for n in os.listdir("/tmp") if n.startswith("launched-"))


    def step_finger():
        """The launcher, by wl_touch at a phone's half size and a density's scale, both ways round."""
        scale = 1.4
        size = (1122, 504)
        s = Stream(*size, scale=scale)
        f = Finger(s)
        s.settle(quiet=2)

        apps_x = find_apps_by_finger(f, s, size, scale)
        u = s.picture()
        save_png(u, "/tmp/finger-landscape.png")
        picture = rgb(u)
        check_launcher_fits(picture, size)
        top, height = selected_row(picture, size)
        print(f"landscape: a row is {height} stream pixels tall, {height / scale:.0f} desktop pixels")
        if height / scale < MIN_TARGET:
            fail(f"a row of {height / scale} desktop pixels is too small for a finger")

        # A tap on the second row starts that app, and closes the list.
        f.tap(size[0] // 2, top + height + height // 2)
        wait_until("the tapped app", lambda: launched() == ["launched-02"])
        wait_until("the launcher to close after a tap", lambda: not launcher_running())
        s.settle()

        # A swipe moves through the list and starts nothing; so does Pointer mode's two-finger drag.
        open_by_finger(f, s, apps_x, size, scale)
        first = rgb(s.picture())
        f.down(size[0] // 2, top + height)
        for step in range(1, 9):
            f.move(size[0] // 2, top + height - step * 5)
            time.sleep(0.02)
        f.up()
        s.settle(quiet=1)
        swiped = rgb(s.picture())
        if swiped[2] == first[2]:
            fail("a swipe changed nothing in the list")
        s.send(POINTER_AXIS, struct.pack(">IffBBffii", 1, size[0] / 2, top + height, 1, 0, 0.0, 120.0, 0, 0))
        s.send(POINTER_AXIS, struct.pack(">IffBBffii", 1, size[0] / 2, top + height, 1, 2, 0.0, 0.0, 0, 0))
        s.settle(quiet=1)
        scrolled = rgb(s.picture())
        if scrolled[2] == swiped[2]:
            fail("a two-finger drag changed nothing in the list")
        if launched() != ["launched-02"] or not launcher_running():
            fail(f"moving through the list did more: {launched()}, running {launcher_running()}")

        # A second tap on Apps closes it.
        f.tap(apps_x, 28 * scale)
        wait_until("Apps to close the launcher", lambda: not launcher_running())
        s.settle()

        # Portrait: the same, and it still fits.
        size = (504, 1122)
        s.send_json({"type": "output", "width": size[0], "height": size[1], "scale": scale})
        s.want_json("output")
        s.settle(quiet=2)
        u = s.picture()
        save_png(u, "/tmp/finger-portrait-desktop.png")
        find_apps_by_finger(f, s, size, scale)
        u = s.picture()
        save_png(u, "/tmp/finger-portrait.png")
        picture = rgb(u)
        check_launcher_fits(picture, size)
        top, height = selected_row(picture, size)
        print(f"portrait: a row is {height} stream pixels tall, {height / scale:.0f} desktop pixels")
        if height / scale < MIN_TARGET:
            fail(f"a row of {height / scale} desktop pixels is too small for a finger")
        s.close()


    def touches(unit):
        """What a wev unit saw of its wl_touch: (event, id, x, y), the last two None where it has none."""
        seen = []
        for line in journal(unit).splitlines():
            m = re.search(r"wl_touch\] (down|up|motion|cancel)\b(.*)", line)
            if not m:
                continue
            ident = re.search(r"\bid: (\d+)", m.group(2))
            at = re.search(r"x, y: (-?[\d.]+), (-?[\d.]+)", m.group(2))
            seen.append((m.group(1), int(ident.group(1)) if ident else None, float(at.group(1)) if at else None, float(at.group(2)) if at else None))
        return seen


    def touched(unit, event, want, slack=1.5):
        """The last `event` the client saw, if it's at `want`."""
        last = [t for t in touches(unit) if t[0] == event]
        return bool(last) and abs(last[-1][2] - want[0]) <= slack and abs(last[-1][3] - want[1]) <= slack


    def step_touch():
        s = Stream(1280, 720)
        fullscreen("wev")
        wev = client(WEV)
        wait_until("wev's window", lambda: "wev" in sway("-t get_tree"))
        s.settle()
        s.touch_down(7, 640, 360)
        s.touch_frame()
        wait_until("wev's touch down", lambda: touched(wev, "down", (640, 360)))
        s.touch_motion(7, 320, 180)
        s.touch_frame()
        wait_until("wev's touch motion", lambda: touched(wev, "motion", (320, 180)))
        s.touch_up(7)
        s.touch_frame()
        wait_until("wev's touch up", lambda: [t for t in touches(wev) if t[0] == "up"])

        # Positions follow the stream's size as it is now.
        resize(s, 504, 1122, (504, 1122))
        s.settle()
        s.touch_down(7, 252, 900)
        s.touch_frame()
        wait_until("wev's touch down after rotating", lambda: touched(wev, "down", (252, 900)))
        s.touch_up(7)
        s.touch_frame()
        wait_until("wev's second touch up", lambda: len([t for t in touches(wev) if t[0] == "up"]) == 2)

        # A cancel lifts every point, and what follows for them reaches nothing.
        s.touch_down(1, 100, 100)
        s.touch_down(2, 200, 200)
        s.touch_frame()
        wait_until("both points down", lambda: len([t for t in touches(wev) if t[0] == "down"]) == 4)
        ups = len([t for t in touches(wev) if t[0] == "up"])
        s.touch_cancel()
        wait_until("the cancel's lifts", lambda: len([t for t in touches(wev) if t[0] == "up"]) == ups + 2)
        moves = len([t for t in touches(wev) if t[0] == "motion"])
        s.touch_motion(1, 300, 300)
        s.touch_frame()
        s.touch_down(3, 400, 400)
        s.touch_frame()
        wait_until("a point after the cancel", lambda: touched(wev, "down", (400, 400)))
        if len([t for t in touches(wev) if t[0] == "motion"]) != moves:
            fail("a cancelled point still moved")
        s.touch_up(3)
        s.touch_frame()

        # A point held as the stream ends goes up.
        s.touch_down(4, 50, 50)
        s.touch_frame()
        wait_until("the held point", lambda: touched(wev, "down", (50, 50)))
        ups = len([t for t in touches(wev) if t[0] == "up"])
        s.close()
        wait_until("the held point's lift", lambda: len([t for t in touches(wev) if t[0] == "up"]) > ups)
        stop_client(wev)


    def step_ended():
        s = Stream(640, 480)
        s.presented((s.unit() or fail("no first unit")).seq)
        # swaymsg may never hear back from a sway that's gone.
        subprocess.run(user(f"SWAYSOCK={DESKTOP_DIR}/sway.sock {SWAY} exit"), capture_output=True)
        got = s.want_json("ended")
        print(got)
        if not s.ended():
            fail("the stream outlasted the desktop")


    def step_close():
        s = Stream(640, 480)
        instance = s.answer["instance"]
        s.presented((s.unit() or fail("no first unit")).seq)
        s.send_json({"type": "close"})
        if not s.ended():
            fail("close left the stream open")
        print(json.dumps({"closed": instance}))


    def step_stranger():
        """As a third uid, past the file modes: the bridge takes nothing from it."""
        path = f"{RUNTIME}/${sockets.VideoSocket}"
        c = socket.socket(socket.AF_UNIX)
        c.connect(path)
        ours, theirs = socket.socketpair()
        hello = json.dumps({"type": "hello", "version": VERSION, "stream": "video", "width": 640, "height": 480, "codecs": ["h264"]}).encode() + b"\n"
        try:
            socket.send_fds(c, [hello], [theirs.fileno()])
        except OSError as e:
            print(f"the send failed: {e}")
        theirs.close()
        c.settimeout(10)
        try:
            if c.recv(1) != b"":
                fail("the bridge's socket answered a third uid")
        except ConnectionError:
            pass
        ours.settimeout(5)
        try:
            b = ours.recv(4096)
        except TimeoutError:
            fail("the bridge held on to a third uid's stream")
        if b != b"":
            fail(f"the bridge answered a third uid's stream: {b}")
        print("refused")


    def touch_socket():
        listen = subprocess.run(["systemctl", "show", "-P", "Listen", "pocketnix-touch.socket"], capture_output=True, text=True, check=True)
        return listen.stdout.split()[0]


    def touch_helper(c, path=None):
        """Connects `c` to the touch helper; whether it said it was ready."""
        c.connect(path or touch_socket())
        c.settimeout(10)
        try:
            return c.recv(1) == bytes([TOUCH_READY])
        except ConnectionError:
            return False


    def step_touch_stranger():
        """As a third uid, past the file modes: the touch helper takes nothing from it."""
        c = socket.socket(socket.AF_UNIX)
        if touch_helper(c):
            fail("the touch helper admitted a third uid")
        print("refused")


    def as_session_user(f):
        """Runs f in a child with the session user's credentials alone."""
        pw = pwd.getpwnam("nixos")
        pid = os.fork()
        if pid == 0:
            try:
                os.setgroups([])
                os.setgid(pw.pw_gid)
                os.setuid(pw.pw_uid)
                f()
                code = 0
            except BaseException as e:
                print(f"in the session user's child: {e}", flush=True)
                code = 1
            os._exit(code)
        _, status = os.waitpid(pid, 0)
        if os.waitstatus_to_exitcode(status) != 0:
            fail("the session user's child failed")


    def step_malformed():
        """Messages the touch helper refuses, each by closing its connection with its own refusal
        logged, and the helper still the same process, with no event written; a well-formed tap after
        them shows that one would have been seen."""
        event = next(e for e in os.listdir("/sys/class/input") if e.startswith("event") and open(f"/sys/class/input/{e}/device/name").read().strip() == "pocketnix touch")
        node = os.open(f"/dev/input/{event}", os.O_RDONLY | os.O_NONBLOCK)

        def written():
            n = 0
            while True:
                try:
                    b = os.read(node, 4096)
                except BlockingIOError:
                    return n
                n += len(b)

        # Kinds: 1 down, 2 move, 3 up, 5 frame.
        def message(kind, slot=0, x=0, y=0):
            return struct.pack("<BBHH", kind, slot, x, y)

        def helper():
            out = subprocess.run(["systemctl", "show", "-p", "MainPID,NRestarts", "pocketnix-touch.service"], capture_output=True, text=True, check=True).stdout
            return sorted(out.split())

        def refusals(token):
            log = subprocess.run(["journalctl", "-u", "pocketnix-touch.service", "-o", "cat", "--no-pager"], capture_output=True, text=True, check=True).stdout
            return sum(1 for line in log.splitlines() if "refused a message" in line and (token is None or token in line))

        path = touch_socket()
        written()
        # The token is the refusal's own: one a case with the guard removed wouldn't log. A message
        # cut short is dropped without a refusal.
        for what, m, token in (
            ("a slot past the device", message(1, TOUCH_SLOTS, 100, 100), f"slot {TOUCH_SLOTS}"),
            ("an unknown kind", message(9), "unknown kind 9"),
            ("a position past the range", message(1, 0, 40000, 100), "position 40000,100"),
            ("a move on a free slot", message(2, 0, 100, 100), "free slot 0"),
            ("a short message, then the end", message(1, 0, 100, 100)[:3], None),
        ):
            before, refused = helper(), refusals(token)
            if "MainPID=0" in before:
                fail("the touch helper wasn't running")

            def send():
                c = socket.socket(socket.AF_UNIX)
                if not touch_helper(c, path):
                    fail("the touch helper didn't say ready")
                c.sendall(m)
                if what.endswith("the end"):
                    c.shutdown(socket.SHUT_WR)
                if c.recv(1) != b"":
                    fail("the connection stayed open")
            as_session_user(send)
            # A device passes events to readers only at a sync, so an unsynced bad event wouldn't show
            # in `written`: the closed connection, the helper staying up and its refusal are the proof.
            if token is not None:
                wait_until(f"{what}'s refusal in the journal", lambda: refusals(token) > refused)
            elif refusals(None) != refused:
                fail(f"{what} was logged as a refusal")
            if helper() != before:
                fail(f"{what} restarted the touch helper: {before} then {helper()}")
            if written():
                fail(f"{what} wrote an event")
            print(f"refused: {what}")

        def tap():
            c = socket.socket(socket.AF_UNIX)
            if not touch_helper(c, path):
                fail("the touch helper didn't say ready")
            c.sendall(message(1, 0, 100, 100) + message(5) + message(3) + message(5))
            c.shutdown(socket.SHUT_WR)
            c.recv(1)
        as_session_user(tap)
        wait_until("the tap's events", lambda: written() > 0)
        print("a tap was written")


    for name in sys.argv[1:]:
        print(f"== {name}", flush=True)
        try:
            globals()[f"step_{name}"]()
        except SystemExit:
            # What the clients saw is what a failure needs read.
            for unit in started:
                print(f"--- {unit}", journal(unit)[-2000:])
            raise
  '';

  node = backends: {
    imports = [self.nixosModules.default ../example/configuration.nix];
    documentation.nixos.enable = false;
    pocketnix.guest = {
      avf.enable = false;
      agent.listen = ["tcp:127.0.0.1:9100"];
      gui = {
        enable = true;
        inherit backends;
      };
      terminal.profiles.env.command = ''printf 'wayland:[%s]\n' "$WAYLAND_DISPLAY"'';
    };
    # A `uinput` group a process may hold: it must not open the node.
    users.groups.uinput = {};
    environment.systemPackages = [probe pkgs.ffmpeg-headless pkgs.wayland-utils pkgs.procps];
    # Neither root nor the session user: the bridge must refuse it.
    users.users.third.isNormalUser = true;
    virtualisation.memorySize = 3072;
    virtualisation.diskSize = 4096;
    virtualisation.cores = 4;
    # The store is the host's, seen through an overlay, and the guest's Nix database
    # registers only the system's closure: the collection in the agent's prune after
    # boot deletes the paths the test script runs. Null skips it.
    pocketnix.guest.updates.keepGenerations = null;
  };
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-video";
    # gui.enable sets an overlay.
    node.pkgsReadOnly = false;

    nodes = {
      phone = node ["wayland" "video"];
      videoonly = node ["video"];
      # More apps than fit for the finger to scroll through, so the launcher is a list to swipe.
      # Without video until the test switches it on.
      fingers = {
        imports = [(node ["wayland"])];
        specialisation.video.configuration.pocketnix.guest.gui.backends = lib.mkForce ["wayland" "video"];
        boot.kernelModules = ["uinput"];
        # Named so they sort, each leaving a file when it starts.
        environment.systemPackages = map (n:
          pkgs.makeDesktopItem {
            name = "probe-app-${n}";
            desktopName = "App ${n}";
            exec = "${pkgs.coreutils}/bin/touch /tmp/launched-${n}";
          }) (map (i: lib.fixedWidthString 2 "0" (toString i)) (lib.range 1 14));
      };
    };

    testScript = ''
      import json


      def user(cmd):
          return f"runuser -u nixos -- env XDG_RUNTIME_DIR=/run/user/1000 {cmd}"


      def unit_state(m, unit):
          return m.execute(user(f"systemctl --user is-active {unit}"))[1].strip()


      def ready(m):
          m.wait_for_unit("multi-user.target")
          m.wait_for_unit("pocketnix-video.socket", "nixos")


      def step(m, *names):
          return m.succeed(f"video-probe {' '.join(names)} 2>&1")


      DESKTOP = "pocketnix-desktop.service"
      BRIDGE = "pocketnix-video.service"
      SOCKET = "/run/user/1000/${sockets.VideoSocket}"

      start_all()
      ready(phone)

      with subtest("the desktop isn't running until a stream opens"):
          phone.wait_for_unit("pocketnix-wayland.socket", "nixos")
          assert unit_state(phone, DESKTOP) == "inactive"
          assert unit_state(phone, BRIDGE) == "inactive"

      with subtest("the compositor serves wayland-0"):
          before = phone.succeed("stat -c %i /run/user/1000/${sockets.WAYLAND_DISPLAY}")
          out = phone.succeed(user("env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} wayland-info"))
          assert "zwlr_virtual_pointer" not in out, out

      with subtest("no shared codec is refused, with no desktop started"):
          step(phone, "refused")
          assert unit_state(phone, DESKTOP) == "inactive"

      with subtest("a desktop that can't start refuses with unavailable"):
          dropin = f"/run/user/1000/systemd/user/{DESKTOP}.d"
          phone.succeed(user(f"mkdir -p {dropin}"))
          phone.succeed(user(f"sh -c 'printf \"[Service]\\nExecStartPre=${pkgs.coreutils}/bin/false\\n\" > {dropin}/fail.conf'"))
          phone.succeed(user("systemctl --user daemon-reload"))
          step(phone, "unavailable")
          phone.succeed(user(f"rm -r {dropin}"))
          phone.succeed(user("systemctl --user daemon-reload"))
          phone.succeed(user(f"systemctl --user reset-failed {DESKTOP}"))

      with subtest("the first stream starts the desktop, and the bridge speaks the protocol"):
          out = step(phone, "handshake")
          print(out)
          assert unit_state(phone, DESKTOP) == "active"
          instance = json.loads(out.strip().splitlines()[-1])["instance"]
          display = phone.succeed("sed -n 's/^WAYLAND_DISPLAY=//p' /run/user/1000/pocketnix-desktop/env").strip()
          assert display != "${sockets.WAYLAND_DISPLAY}", display

      with subtest("the compositor still serves wayland-0 beside it"):
          after = phone.succeed("stat -c %i /run/user/1000/${sockets.WAYLAND_DISPLAY}")
          assert before == after, (before, after)
          out = phone.succeed(user("env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} wayland-info"))
          assert "zwlr_virtual_pointer" not in out, out

      with subtest("a new desktop shows a terminal and a bar with the launcher"):
          out = phone.succeed(user("env SWAYSOCK=/run/user/1000/pocketnix-desktop/sway.sock ${pkgs.sway}/bin/swaymsg -t get_tree"))
          assert '"app_id": "foot"' in out, out
          phone.succeed("pgrep -x swaybar")
          step(phone, "shot")
          phone.succeed("ffmpeg -nostdin -v error -y -f h264 -i /tmp/desktop.h264 -frames:v 1 /tmp/desktop.png")
          phone.copy_from_machine("/tmp/desktop.png")
          status, out = phone.execute("video-probe bar 2>&1")
          print(out)
          # Whichever way it went, the picture is what to look at.
          phone.execute("ffmpeg -nostdin -v error -y -f h264 -i /tmp/launcher.h264 -frames:v 1 /tmp/launcher.png")
          phone.copy_from_machine("/tmp/launcher.png")
          assert status == 0, out

      for s in ("pointer", "touch", "keyboard", "ime", "resize", "colour", "cursor", "flow", "replace"):
          with subtest(f"step: {s}"):
              print(step(phone, s))

      with subtest("a third uid is refused by peer credentials, past the file modes"):
          assert phone.succeed("stat -c %a /run/user/1000").strip() == "700"
          phone.succeed("stat -c %a " + SOCKET + " | grep -x 600")
          # With the modes as they are, it doesn't reach any of them.
          phone.fail("runuser -u third -- video-probe stranger")
          phone.fail(f"runuser -u third -- env XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY={display} wayland-info")
          phone.succeed("chmod 755 /run/user/1000")
          phone.succeed("chmod 666 " + SOCKET)
          print(phone.succeed("runuser -u third -- video-probe stranger 2>&1"))
          phone.succeed("chmod 700 /run/user/1000")
          phone.succeed("chmod 600 " + SOCKET)
          bridge_log = phone.succeed(user(f"journalctl --user -u {BRIDGE} -o cat --no-pager"))
          assert "isn't root or this user" in bridge_log, bridge_log
          # Root still is admitted: the agent's way in.
          step(phone, "replace")

      with subtest("only the touch helper opens /dev/uinput; the session user touches through it"):
          # A group no user has held: one a user once held lives on in processes started before a switch.
          phone.succeed("stat -c '%a %G' /dev/uinput | grep -x '660 pocketnix-uinput'")
          for u in ("nixos", "third"):
              out = phone.fail(f"runuser -u {u} -- sh -c 'exec 3<>/dev/uinput' 2>&1")
              assert "Permission denied" in out, out
          # `id -nG` reads /etc/group, so it can't show a group a process holds: give it one.
          out = phone.fail("setpriv --reuid=third --regid=$(id -g third) --groups=uinput sh -c 'exec 3<>/dev/uinput' 2>&1")
          assert "Permission denied" in out, out
          event = phone.succeed("grep -lx 'pocketnix touch' /sys/class/input/event*/device/name").split("/")[4]
          phone.succeed(f"runuser -u nixos -- sh -c 'exec 3<>/dev/input/{event}'")
          phone.fail(f"runuser -u third -- sh -c 'exec 3<>/dev/input/{event}'")

      with subtest("a third uid is refused by the touch helper, past the file modes"):
          touch = phone.succeed("systemctl show -P Listen pocketnix-touch.socket").split()[0]
          phone.succeed(f"stat -c '%a %U' {touch} | grep -x '600 nixos'")
          out = phone.fail("runuser -u third -- video-probe touch_stranger 2>&1")
          assert "Permission denied" in out, out
          phone.succeed(f"chmod 666 {touch}")
          print(phone.succeed("runuser -u third -- video-probe touch_stranger 2>&1"))
          phone.succeed(f"chmod 600 {touch}")
          # Root too: only the session user's bridge has any business there.
          print(phone.succeed("video-probe touch_stranger 2>&1"))
          helper_log = phone.succeed("journalctl -u pocketnix-touch.service -o cat --no-pager")
          assert "isn't the session user's" in helper_log, helper_log

      with subtest("the touch helper refuses a malformed message, which writes no event"):
          print(step(phone, "malformed"))
          helper_log = phone.succeed("journalctl -u pocketnix-touch.service -o cat --no-pager")
          assert "refused a message" in helper_log, helper_log

      with subtest("a helper that restarted is reconnected: a tap reaches the client again"):
          phone.succeed("systemctl restart pocketnix-touch.service")
          print(step(phone, "touch"))

      with subtest("the clipboard crosses between the two displays"):
          assert unit_state(phone, "pocketnix-desktop-clipboard.service") == "active"
          phone.succeed(user("env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} systemctl --user start pocketnix-clipboard.service"))
          phone.succeed(user(f"env WAYLAND_DISPLAY={display} wl-copy from-desktop"))
          phone.wait_until_succeeds(user("env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} wl-paste -n | grep -x from-desktop"), timeout=20)
          phone.succeed(user("env WAYLAND_DISPLAY=${sockets.WAYLAND_DISPLAY} wl-copy from-compositor"))
          phone.wait_until_succeeds(user(f"env WAYLAND_DISPLAY={display} wl-paste -n | grep -x from-compositor"), timeout=20)
          # Neither bridge echoes the other for good: the journal goes quiet.
          phone.sleep(2)
          count = lambda: phone.succeed(user("journalctl --user -u pocketnix-desktop-clipboard.service -u pocketnix-clipboard.service -o cat --no-pager | wc -l")).strip()
          first = count()
          phone.sleep(3)
          assert count() == first, "the clipboard bridges are still talking"

      with subtest("a user leaving sway: ended, and the bridge exits"):
          print(step(phone, "ended"))
          phone.wait_until_succeeds(user(f"sh -c '! systemctl --user is-active {DESKTOP}'"), timeout=20)
          phone.wait_until_succeeds(user(f"sh -c '! systemctl --user is-active {BRIDGE}'"), timeout=20)
          assert unit_state(phone, "pocketnix-desktop-clipboard.service") == "inactive"

      with subtest("close ends the desktop and its clients; a new one has a new instance"):
          out = step(phone, "close")
          print(out)
          assert unit_state(phone, DESKTOP) == "inactive"
          phone.wait_until_fails("pgrep -x foot", timeout=20)
          phone.wait_until_succeeds(user(f"sh -c '! systemctl --user is-active {BRIDGE}'"), timeout=20)
          out = step(phone, "handshake")
          fresh = json.loads(out.strip().splitlines()[-1])["instance"]
          assert fresh != instance, (fresh, instance)

      ready(videoonly)

      with subtest("video alone: no compositor, and no Wayland display in sessions"):
          assert videoonly.execute(user("systemctl --user cat pocketnix-compositor.service"))[0] != 0
          videoonly.fail("test -e /run/user/1000/${sockets.WAYLAND_DISPLAY}")
          env = videoonly.succeed(user("systemctl --user show-environment"))
          assert "WAYLAND_DISPLAY" not in env, env

      with subtest("video alone: sway takes the first free socket, whichever that is"):
          # A stale display on wayland-1: its lock is what wl_display_add_socket looks at.
          videoonly.succeed(user("systemd-run --user --unit=stale-display ${pkgs.util-linux}/bin/flock /run/user/1000/wayland-1.lock sleep 300"))
          videoonly.wait_until_succeeds("test -e /run/user/1000/wayland-1.lock")
          out = step(videoonly, "handshake")
          print(out)
          display = videoonly.succeed("sed -n 's/^WAYLAND_DISPLAY=//p' /run/user/1000/pocketnix-desktop/env").strip()
          assert display == "wayland-2", display
          print(step(videoonly, "pointer"))

      with subtest("video alone: the clipboard bridge follows the desktop"):
          assert unit_state(videoonly, "pocketnix-desktop-clipboard.service") == "active"
          videoonly.succeed(user(f"env WAYLAND_DISPLAY={display} wl-copy to-agent"))
          videoonly.wait_until_succeeds(user("pocketnix-guest paste | grep -x to-agent"), timeout=20)
          print(step(videoonly, "close"))
          videoonly.wait_until_succeeds(user("sh -c '! systemctl --user is-active pocketnix-desktop-clipboard.service'"), timeout=20)

      with subtest("a switch that adds video gives touch, with no reboot"):
          fingers.wait_for_unit("multi-user.target")
          fingers.fail("systemctl cat pocketnix-touch.socket")
          # As on the AVF kernel, which has uinput built in: the node is there before the switch.
          fingers.succeed("stat -c '%a %G' /dev/uinput | grep -x '600 root'")
          fingers.succeed("/run/current-system/specialisation/video/bin/switch-to-configuration test")
          ready(fingers)
          print(step(fingers, "handshake"))

      with subtest("a finger can use the launcher"):
          status, out = fingers.execute("video-probe finger 2>&1")
          print(out)
          for shot in ("finger-landscape", "finger-portrait", "finger-portrait-desktop"):
              if fingers.execute(f"test -e /tmp/{shot}.png")[0] == 0:
                  fingers.copy_from_machine(f"/tmp/{shot}.png")
          assert status == 0, out
    '';
  }
