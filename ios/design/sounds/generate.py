#!/usr/bin/env python3
"""Writes the sound of the "New message" notification (PROTOCOL.md §4.8).

A small bubble rising and a smaller one after it: two sine tones, each
climbing into its pitch and fading at once, softened by a low-pass filter. No
sample and no recording, so the sound is ours to license with the rest of the
code. Under half a second, mono, 44.1 kHz, 16 bit.

    python3 ios/design/sounds/generate.py           # write both files
    python3 ios/design/sounds/generate.py --check   # fail if they are stale

Outputs, the same samples in each platform's container:
    ios/App/Resources/Sounds/new_message.caf       (named in the notification)
    android/live/src/main/res/raw/new_message.wav  (the sound of the channel)
"""

import math
import struct
import sys
from pathlib import Path

RATE = 44_100
SECONDS = 0.45
PEAK = 0.50  # about -6 dBFS: soft; the phone's notification volume does the rest
ATTACK = 0.012
RELEASE = 0.05
# Two one-pole low-pass filters at this frequency take the edge off.
CUTOFF = 3_000

# (the pitch it settles on in Hz, start in seconds, level, decay time in
# seconds, the share of the pitch it starts at, how fast it climbs in seconds)
BUBBLES = [(520.0, 0.00, 1.0, 0.07, 0.62, 0.035), (660.0, 0.15, 0.5, 0.06, 0.70, 0.030)]

ROOT = Path(__file__).resolve().parents[3]
CAF = ROOT / "ios/App/Resources/Sounds/new_message.caf"
WAV = ROOT / "android/live/src/main/res/raw/new_message.wav"


def samples() -> list[int]:
    count = int(RATE * SECONDS)
    wave = [0.0] * count
    for pitch, start, level, decay, low, climb in BUBBLES:
        first = int(start * RATE)
        phase = 0.0
        for index in range(first, count):
            t = (index - first) / RATE
            rising = 1.0 + (low - 1.0) * math.exp(-t / climb)
            phase += 2 * math.pi * pitch * rising / RATE
            attack = 0.5 - 0.5 * math.cos(math.pi * min(t / ATTACK, 1.0))
            wave[index] += level * attack * (math.exp(-t / decay) * math.sin(phase))
    smoothing = 1 - math.exp(-2 * math.pi * CUTOFF / RATE)
    for _ in range(2):
        held = 0.0
        for index, value in enumerate(wave):
            held += smoothing * (value - held)
            wave[index] = held
    release = int(RELEASE * RATE)
    for offset in range(release):
        wave[count - release + offset] *= 0.5 + 0.5 * math.cos(math.pi * offset / release)
    scale = PEAK / max(abs(value) for value in wave)
    return [round(value * scale * 32767) for value in wave]


def pcm(values: list[int]) -> bytes:
    return struct.pack(f"<{len(values)}h", *values)


def wav(data: bytes) -> bytes:
    header = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 36 + len(data), b"WAVE", b"fmt ", 16, 1, 1, RATE, RATE * 2, 2, 16, b"data", len(data))
    return header + data


def caf(data: bytes) -> bytes:
    # Core Audio Format: big-endian headers around little-endian 16-bit PCM.
    little_endian = 2
    description = struct.pack(">d4sIIIII", float(RATE), b"lpcm", little_endian, 2, 1, 1, 16)
    return b"".join([
        struct.pack(">4sHH", b"caff", 1, 0),
        struct.pack(">4sq", b"desc", len(description)), description,
        struct.pack(">4sqI", b"data", 4 + len(data), 0), data,
    ])


def main() -> int:
    data = pcm(samples())
    outputs = {CAF: caf(data), WAV: wav(data)}
    if "--check" in sys.argv[1:]:
        stale = [str(path.relative_to(ROOT)) for path, content in outputs.items() if not path.is_file() or path.read_bytes() != content]
        for path in stale:
            print(f"stale: {path}", file=sys.stderr)
        if not stale:
            print("the notification sound is up to date")
        return 1 if stale else 0
    for path, content in outputs.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        print(f"wrote {path.relative_to(ROOT)} ({len(content)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
