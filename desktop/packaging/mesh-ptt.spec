# PyInstaller spec for Mesh PTT (Windows). Run from desktop/:  pyinstaller packaging/mesh-ptt.spec
import os

from PyInstaller.utils.hooks import collect_all, collect_submodules

ROOT = os.path.dirname(SPECPATH)  # desktop/

datas, binaries, hiddenimports = [], [], []
for pkg in ("bleak", "sounddevice", "_sounddevice_data", "cryptography"):
    try:
        d, b, h = collect_all(pkg)
        datas += d
        binaries += b
        hiddenimports += h
    except Exception:
        pass
hiddenimports += collect_submodules("winrt") + collect_submodules("pynput")
hiddenimports += collect_submodules("numpy._core") + collect_submodules("numpy.core")
binaries += [(os.path.join(ROOT, "build", "opus.dll"), ".")]

a = Analysis([os.path.join(ROOT, "packaging", "launcher.py")], pathex=[ROOT], binaries=binaries, datas=datas,
             hiddenimports=hiddenimports, excludes=["tkinter", "PySide6.QtQml", "PySide6.QtQuick",
                                                    "PySide6.QtWebEngineCore", "PySide6.Qt3DCore"],
             noarchive=False)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name="Mesh PTT", console=False,
          disable_windowed_traceback=True,
          icon=os.path.join(ROOT, "build", "app.ico"), version=os.path.join(ROOT, "build", "version_info.txt"), upx=False)
coll = COLLECT(exe, a.binaries, a.datas, name="Mesh PTT", upx=False)
