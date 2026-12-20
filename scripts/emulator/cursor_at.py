"""cursor_at.py <raw screencap> <x> <y>: exits 0 when TrackpadCursor's arrow has its tip at (x, y), drawn at scale 1."""
import struct
import sys

raw = open(sys.argv[1], "rb").read()
x, y = int(sys.argv[2]), int(sys.argv[3])
# screencap's header: width, height, pixel format (1 is RGBA), colour space.
width, height, form, _ = struct.unpack_from("<4I", raw)
if form != 1 or len(raw) != 16 + width * height * 4: sys.exit(f"not a raw RGBA screenshot: {width}x{height}, format {form}, {len(raw)} bytes")
box = [raw[16 + (row * width + col) * 4:][:3] for row in range(y, min(y + 20, height)) for col in range(x, min(x + 12, width))]
white, black = box.count(b"\xff\xff\xff"), box.count(b"\0\0\0")
print(f"at {x},{y}: {white} white, {black} black of {len(box)}")
sys.exit(0 if white > 10 and black > 10 else 1)
