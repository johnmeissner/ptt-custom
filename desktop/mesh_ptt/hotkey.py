"""Global hold-to-talk key: works while the window is in the background or minimised to the tray.

Key names: "f1".."f24", "pause", "scroll_lock", "insert", "ctrl_r", "alt_r", "shift_r", "caps_lock",
"menu", a single character, or a mouse side button "mouse_x1" / "mouse_x2".
"""
from __future__ import annotations

KEY_CHOICES = [
    ("", "None"),
    ("f8", "F8"), ("f9", "F9"), ("f10", "F10"), ("f11", "F11"), ("f12", "F12"),
    ("f13", "F13"), ("f14", "F14"), ("f15", "F15"),
    ("pause", "Pause"), ("scroll_lock", "Scroll Lock"), ("insert", "Insert"),
    ("ctrl_r", "Right Ctrl"), ("alt_r", "Right Alt"), ("shift_r", "Right Shift"),
    ("caps_lock", "Caps Lock"), ("menu", "Menu key"),
    ("mouse_x1", "Mouse back button"), ("mouse_x2", "Mouse forward button"),
]


class GlobalPtt:
    def __init__(self, on_down, on_up):
        self.on_down, self.on_up = on_down, on_up
        self._kb = self._mouse = None
        self._pressed = False
        self.error = ""
        self.name = ""

    def set_key(self, name: str):
        self.stop()
        self.name = (name or "").strip().lower()
        if not self.name:
            return
        try:
            from pynput import keyboard, mouse
        except Exception as e:  # no display (CI) or missing backend
            self.error = f"global hotkey unavailable: {e}"
            return
        if self.name.startswith("mouse_"):
            want = {"mouse_x1": getattr(mouse.Button, "x1", None),
                    "mouse_x2": getattr(mouse.Button, "x2", None)}.get(self.name)
            if want is None:
                self.error = "this mouse button isn't supported here"
                return

            def on_click(x, y, button, pressed):
                if button == want:
                    self._set(pressed)
            self._mouse = mouse.Listener(on_click=on_click)
            self._mouse.start()
            return
        target = getattr(keyboard.Key, self.name, None)
        if target is None and len(self.name) == 1:
            target = keyboard.KeyCode.from_char(self.name)
        if target is None:
            self.error = f"unknown key {self.name!r}"
            return

        def match(k):
            return k == target or (isinstance(k, keyboard.KeyCode) and isinstance(target, keyboard.KeyCode)
                                   and (k.char or "").lower() == (target.char or "").lower())

        self._kb = keyboard.Listener(on_press=lambda k: match(k) and self._set(True),
                                     on_release=lambda k: match(k) and self._set(False))
        self._kb.start()

    def _set(self, down: bool):
        if down == self._pressed:  # ignore auto-repeat
            return
        self._pressed = down
        (self.on_down if down else self.on_up)()

    def stop(self):
        for l in (self._kb, self._mouse):
            if l is not None:
                try:
                    l.stop()
                except Exception:
                    pass
        self._kb = self._mouse = None
        if self._pressed:
            self._pressed = False
            self.on_up()
