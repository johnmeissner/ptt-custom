"""Microphone capture, mixed playback of received voice, radio tones and the alarm siren.

Everything is 48 kHz mono 16-bit, in 20 ms frames (960 samples); Opus is done by the client.
Works without audio devices too (e.g. on a CI runner): it then just doesn't play or record.
"""
from __future__ import annotations

import collections
import logging
import threading
import time

import numpy as np

log = logging.getLogger(__name__)

RATE = 48000
FRAME = 960  # 20 ms

try:
    import sounddevice as sd
except Exception as e:  # PortAudio missing
    sd = None
    _SD_ERROR = str(e)
else:
    _SD_ERROR = ""


def _tone(freqs, ms, gain=0.25, fade=4):
    """A sequence of (frequency, milliseconds) beeps as float32."""
    parts = []
    for f, d in zip(freqs, ms):
        n = int(RATE * d / 1000)
        t = np.arange(n) / RATE
        w = np.sin(2 * np.pi * f * t) * gain if f else np.zeros(n)
        k = min(n // 2, int(RATE * fade / 1000))
        if k:
            env = np.ones(n)
            env[:k] = np.linspace(0, 1, k)
            env[-k:] = np.linspace(1, 0, k)
            w = w * env
        parts.append(w)
    return np.concatenate(parts).astype(np.float32)


TONES = {
    "talk_permit": _tone([1200, 0, 1600], [60, 25, 70]),
    "tx_end": _tone([900], [90], 0.2),
    "rx_start": _tone([1000], [50], 0.15),
    "rx_end": _tone([700, 0, 700], [60, 30, 60], 0.18),
    "denied": _tone([400, 0, 400], [150, 60, 150], 0.25),
    "notice": _tone([880, 0, 1175, 0, 1568], [120, 20, 120, 20, 220], 0.35),
    "sent": _tone([1400, 0, 1400], [60, 40, 60], 0.2),
}


def devices():
    """(inputs, outputs) as lists of device names."""
    if sd is None:
        return [], []
    try:
        devs = sd.query_devices()
    except Exception:
        return [], []
    ins = [d["name"] for d in devs if d["max_input_channels"] > 0]
    outs = [d["name"] for d in devs if d["max_output_channels"] > 0]
    return ins, outs


def _device_index(name: str, kind: str):
    if not name or sd is None:
        return None
    try:
        for i, d in enumerate(sd.query_devices()):
            key = "max_input_channels" if kind == "input" else "max_output_channels"
            if d["name"] == name and d[key] > 0:
                return i
    except Exception:
        pass
    return None


class AudioEngine:
    def __init__(self):
        self._lock = threading.Lock()
        self._voices: dict = {}       # session -> deque of float32 frames
        self._prebuffered: set = set()
        self._ended: set = set()
        self._effects: list = []      # [array, position]
        self._siren_until = 0.0
        self._siren_phase = 0
        self.output_gain = 1.0
        self.input_gain = 1.0
        self.on_mic_frame = None      # callback(bytes) while transmitting
        self.transmitting = False
        self.test_tone = False        # CI: send a tone instead of the microphone
        self.out_stream = None
        self.in_stream = None
        self.error = _SD_ERROR
        self._fake_thread = None
        self._running = False

    # ----------------------------------------------------------------- devices
    def start(self, input_name="", output_name=""):
        self.stop()
        self._running = True
        self.error = _SD_ERROR
        if sd is not None:
            try:
                self.out_stream = sd.OutputStream(samplerate=RATE, channels=1, dtype="float32",
                                                  blocksize=FRAME, latency="low",
                                                  device=_device_index(output_name, "output"),
                                                  callback=self._out_cb)
                self.out_stream.start()
            except Exception as e:
                self.out_stream = None
                self.error = f"speaker: {e}"
            try:
                self.in_stream = sd.InputStream(samplerate=RATE, channels=1, dtype="float32",
                                                blocksize=FRAME, latency="low",
                                                device=_device_index(input_name, "input"),
                                                callback=self._in_cb)
                self.in_stream.start()
            except Exception as e:
                self.in_stream = None
                self.error = (self.error + "; " if self.error else "") + f"microphone: {e}"
        if self.in_stream is None:
            # No microphone: keep a 20 ms clock so the test tone / silence path still works.
            self._fake_thread = threading.Thread(target=self._fake_input, daemon=True)
            self._fake_thread.start()

    def stop(self):
        self._running = False
        for s in (self.in_stream, self.out_stream):
            if s is not None:
                try:
                    s.stop()
                    s.close()
                except Exception:
                    pass
        self.in_stream = self.out_stream = None

    @property
    def has_output(self) -> bool:
        return self.out_stream is not None

    # ----------------------------------------------------------------- capture
    def _fake_input(self):
        t = 0
        nxt = time.monotonic()
        while self._running and self.in_stream is None:
            nxt += FRAME / RATE
            if self.transmitting and self.test_tone:
                n = np.arange(t, t + FRAME)
                frame = (0.3 * np.sin(2 * np.pi * 440 * n / RATE)).astype(np.float32)
                self._deliver(frame)
            t += FRAME
            time.sleep(max(0.0, nxt - time.monotonic()))

    def _in_cb(self, indata, frames, time_info, status):
        try:
            if self.transmitting:
                self._deliver(indata[:, 0])
        except Exception:  # never let an error escape into PortAudio's thread
            log.exception("microphone callback")

    def _deliver(self, frame):
        cb = self.on_mic_frame
        if cb is None:
            return
        x = np.clip(frame * self.input_gain, -1.0, 1.0)
        cb((x * 32767).astype("<i2").tobytes())

    # ----------------------------------------------------------------- playback
    def add_voice(self, session: int, pcm: bytes):
        x = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
        with self._lock:
            q = self._voices.setdefault(session, collections.deque(maxlen=50))  # ≤ 1 s
            for i in range(0, len(x), FRAME):
                q.append(x[i:i + FRAME])

    def end_voice(self, session):
        """The stream finished: drop its queue once it has played out."""
        with self._lock:
            self._ended.add(session)

    def play(self, name: str, gain: float = 1.0):
        t = TONES.get(name)
        if t is not None:
            with self._lock:
                self._effects.append([t * gain, 0])

    def siren(self, seconds: float):
        with self._lock:
            self._siren_until = time.monotonic() + seconds

    def stop_siren(self):
        with self._lock:
            self._siren_until = 0.0

    @property
    def siren_on(self) -> bool:
        return time.monotonic() < self._siren_until

    def _out_cb(self, outdata, frames, time_info, status):
        try:
            outdata[:, 0] = self._mix(frames)
        except Exception:  # never let an error escape into PortAudio's thread
            log.exception("speaker callback")
            outdata.fill(0)

    def _mix(self, frames):
        mix = np.zeros(frames, dtype=np.float32)
        with self._lock:
            for s, q in list(self._voices.items()):
                # 40 ms jitter buffer before a talker starts playing
                if s not in self._prebuffered:
                    if len(q) < 2 and s not in self._ended:
                        continue
                    self._prebuffered.add(s)
                if q:
                    f = q.popleft()
                    mix[:len(f)] += f[:frames]
                else:
                    self._prebuffered.discard(s)
                    if s in self._ended:
                        del self._voices[s]
                        self._ended.discard(s)
            mix *= self.output_gain
            # Rebuild the list rather than list.remove(): that compares entries with ==, which
            # for two overlapping tones of different lengths compares numpy arrays and raises.
            playing = []
            for e in self._effects:
                arr, pos = e
                chunk = arr[pos:pos + frames]
                mix[:len(chunk)] += chunk
                e[1] = pos + frames
                if e[1] < len(arr):
                    playing.append(e)
            self._effects = playing
            if time.monotonic() < self._siren_until:
                # two-tone siren, 0.5 s per tone
                n = np.arange(self._siren_phase, self._siren_phase + frames)
                f = np.where((n // (RATE // 2)) % 2 == 0, 960.0, 770.0)
                mix += (0.45 * np.sign(np.sin(2 * np.pi * f * n / RATE)) * 0.6).astype(np.float32)
                self._siren_phase += frames
        return np.clip(mix, -1.0, 1.0)
