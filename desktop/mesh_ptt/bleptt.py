"""Bluetooth LE speaker mics and PTT buttons (port of the Android app's BlePttClient).

Connects to the first device whose name contains one of the configured substrings, subscribes
to every notifying characteristic and decodes the known PTT protocols:

* BTECH BS-22: GAIA characteristic 00001102-d102-11e1-9b23-00025b00a5a5, 100a01011010 / …11
* Inrico B02/BT02: 894c8042-…, 01 / 00
* PTT-Z01 / HM-10 style: FFE1, 01 / 00
* ASCII "+PTT=P" / "+PTT=R" on any characteristic (Inrico)

Voice still uses Windows' own Bluetooth headset audio (pick the speaker mic as input/output).
"""
from __future__ import annotations

import asyncio
import threading

GAIA = "00001102-d102-11e1-9b23-00025b00a5a5"
INRICO = "894c8042-e841-461c-a5c9-5a73d25db08e"
HM10 = "0000ffe1-0000-1000-8000-00805f9b34fb"
BS22_DOWN = bytes([0x10, 0x0A, 0x01, 0x01, 0x10, 0x10])
BS22_UP = bytes([0x10, 0x0A, 0x01, 0x01, 0x10, 0x11])


def decode(uuid: str, value: bytes):
    """True = pressed, False = released, None = not a PTT event."""
    if not value:
        return None
    text = value.decode("ascii", "ignore")
    p, r = text.rfind("+PTT=P"), text.rfind("+PTT=R")
    if p >= 0 or r >= 0:
        return p > r
    uuid = uuid.lower()
    if uuid == GAIA:
        if value == BS22_DOWN:
            return True
        if value == BS22_UP:
            return False
        return None
    if uuid in (INRICO, HM10):
        if value[0] == 0x01:
            return True
        if value[0] == 0x00:
            return False
    return None


class BlePtt:
    def __init__(self, on_down, on_up):
        self.on_down, self.on_up = on_down, on_up
        self.status = "off"
        self._names: list = []
        self._thread = None
        self._loop = None
        self._stop = None

    def start(self, names: str):
        self.stop()
        self._names = [n.strip().lower() for n in (names or "").split(";") if n.strip()]
        try:
            import bleak  # noqa: F401
        except Exception as e:
            self.status = f"unavailable: {e}"
            return
        self.status = "searching…"
        self._thread = threading.Thread(target=self._run, name="ble-ptt", daemon=True)
        self._thread.start()

    def stop(self):
        if self._loop is not None and self._stop is not None:
            self._loop.call_soon_threadsafe(self._stop.set)
        if self._thread is not None:
            self._thread.join(timeout=3)
        self._thread = self._loop = self._stop = None
        self.status = "off"

    def _run(self):
        self._loop = asyncio.new_event_loop()
        self._stop = asyncio.Event()
        try:
            self._loop.run_until_complete(self._main())
        except Exception as e:
            self.status = f"error: {e}"
        finally:
            self._loop.close()

    async def _main(self):
        from bleak import BleakClient, BleakScanner

        while not self._stop.is_set():
            self.status = "searching…"
            dev = None
            try:
                found = await BleakScanner.discover(timeout=6.0)
                for d in found:
                    n = (d.name or "").lower()
                    if n and any(k in n for k in self._names):
                        dev = d
                        break
            except Exception as e:
                self.status = f"Bluetooth unavailable: {e}"
            if dev is None:
                await self._sleep(8)
                continue
            self.status = f"connecting to {dev.name}…"
            pressed = False
            gone = asyncio.Event()
            try:
                async with BleakClient(dev, disconnected_callback=lambda c: gone.set()) as client:
                    count = 0
                    for svc in client.services:
                        for ch in svc.characteristics:
                            if "notify" in ch.properties or "indicate" in ch.properties:
                                def handler(_c, data, _u=ch.uuid):
                                    nonlocal pressed
                                    v = decode(_u, bytes(data))
                                    if v is None or v == pressed:
                                        return
                                    pressed = v
                                    (self.on_down if v else self.on_up)()
                                try:
                                    await client.start_notify(ch, handler)
                                    count += 1
                                except Exception:
                                    pass
                    self.status = f"connected to {dev.name}"
                    stop_task = asyncio.ensure_future(self._stop.wait())
                    gone_task = asyncio.ensure_future(gone.wait())
                    await asyncio.wait({stop_task, gone_task}, return_when=asyncio.FIRST_COMPLETED)
                    for t in (stop_task, gone_task):
                        t.cancel()
            except Exception as e:
                self.status = f"{dev.name}: {e}"
            if pressed:
                self.on_up()
            await self._sleep(3)

    async def _sleep(self, s):
        try:
            await asyncio.wait_for(self._stop.wait(), timeout=s)
        except asyncio.TimeoutError:
            pass
