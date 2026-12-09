"""Renders the app icon (radio glyph) to app.ico for the exe and installer."""
import os
import sys

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from PySide6.QtWidgets import QApplication  # noqa: E402
from PIL import Image  # noqa: E402

from mesh_ptt.ui import style as S  # noqa: E402

app = QApplication(sys.argv)
out = sys.argv[1] if len(sys.argv) > 1 else "app.ico"
icon = S.app_icon()
pngs = []
for s in (16, 24, 32, 48, 64, 128, 256):
    p = f"{out}.{s}.png"
    icon.pixmap(s, s).save(p)
    pngs.append(p)
big = Image.open(pngs[-1])
big.save(out, sizes=[(s, s) for s in (16, 24, 32, 48, 64, 128, 256)])
for p in pngs:
    os.remove(p)
print("wrote", out)
