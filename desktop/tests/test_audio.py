"""Audio mixer regression tests (no sound device needed)."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))

import numpy as np  # noqa: E402

from mesh_ptt import audio  # noqa: E402

eng = audio.AudioEngine()
fails = 0


def check(ok, what):
    global fails
    print(("PASS: " if ok else "FAIL: ") + what)
    fails += not ok


# Rapid PTT: talk-permit (7440 samples) still playing while tx_end (4320) and more tones start.
# 1.0.28 and older crashed here: list.remove() compared the two tone arrays.
out = np.zeros((audio.FRAME, 1), dtype=np.float32)
errors = []
for i in range(200):
    if i % 3 == 0:
        eng.play("talk_permit")
    if i % 3 == 1:
        eng.play("tx_end")
    if i % 7 == 0:
        eng.play("rx_end")
    try:
        eng._mix(audio.FRAME)
    except Exception as e:
        errors.append(e)
    eng._out_cb(out, audio.FRAME, None, None)
check(not errors, f"overlapping tones mix without errors ({errors[:1]})")
for _ in range(50):
    eng._mix(audio.FRAME)
check(eng._effects == [], "finished tones are dropped")

# Odd callback sizes from the host API, voice + tones + siren together
eng.add_voice(1, (np.ones(audio.FRAME * 5) * 1000).astype("<i2").tobytes())
eng.play("talk_permit")
eng.play("tx_end")
eng.siren(1)
for n in (960, 4320, 7440, 441, 1):
    buf = np.zeros((n, 1), dtype=np.float32)
    eng._out_cb(buf, n, None, None)
    check(np.isfinite(buf).all() and np.abs(buf).max() <= 1.0, f"callback of {n} frames")

# Anything that does go wrong in a callback is contained, never raised into PortAudio
eng._effects.append("not a tone")
buf = np.ones((960, 1), dtype=np.float32)
eng._out_cb(buf, 960, None, None)
check(not buf.any(), "a mixer error outputs silence instead of raising")
eng._effects = []
eng.on_mic_frame = lambda b: 1 / 0
eng.transmitting = True
eng._in_cb(np.zeros((960, 1), dtype=np.float32), 960, None, None)
check(True, "a microphone callback error doesn't raise")

print(f"failures: {fails}")
sys.exit(1 if fails else 0)
