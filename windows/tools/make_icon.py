"""Writes the .ico used for the .exe (run with QT_QPA_PLATFORM=offscreen)."""
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PySide6.QtGui import QGuiApplication  # noqa: E402

from rowrite.icon import paint_icon  # noqa: E402

app = QGuiApplication([])
out = Path(sys.argv[1] if len(sys.argv) > 1 else "build/icon.ico")
out.parent.mkdir(parents=True, exist_ok=True)
ok = paint_icon(256).save(str(out), "ICO")
if not ok:
    paint_icon(256).save(str(out.with_suffix(".png")), "PNG")
print("icon", out, ok)
sys.exit(0 if ok else 1)
