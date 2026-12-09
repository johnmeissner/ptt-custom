"""Mesh PTT for Windows: push-to-talk over an encrypted peer-to-peer mesh (interoperates with the Android app)."""
import os

# Set by the build (CI writes _version.py); "dev" when run from source.
try:
    from ._version import __version__  # type: ignore
except ImportError:  # pragma: no cover
    __version__ = os.environ.get("PTT_VERSION", "dev")

APP_NAME = "Mesh PTT"
