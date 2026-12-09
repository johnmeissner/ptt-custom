"""PyInstaller entry point. A windowed exe has no console, so startup errors are written to a
file (and shown in a message box) instead of disappearing or blocking on a dialog in CI."""
import os
import sys
import traceback


def _report(tb: str):
    out = os.environ.get("MESH_SELFTEST_OUT") or os.path.join(
        os.environ.get("TEMP") or os.path.expanduser("~"), "mesh-ptt-error.txt")
    try:
        with open(out, "w", encoding="utf-8") as f:
            f.write("selftest FAILED\n" + tb)
    except OSError:
        pass
    if "--selftest" not in sys.argv and sys.platform == "win32":
        try:
            import ctypes

            ctypes.windll.user32.MessageBoxW(None, f"Mesh PTT couldn't start:\n\n{tb[-1500:]}\n\nDetails: {out}",
                                             "Mesh PTT", 0x10)
        except Exception:
            pass


try:
    from mesh_ptt.app import main
except BaseException:
    _report(traceback.format_exc())
    sys.exit(2)

if __name__ == "__main__":
    try:
        sys.exit(main())
    except SystemExit:
        raise
    except BaseException:
        _report(traceback.format_exc())
        sys.exit(2)
