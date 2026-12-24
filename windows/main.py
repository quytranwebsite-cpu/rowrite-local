"""QUYTM ROWRITE for Windows 10/11.

  QUYTM_ROWRITE.exe                 start the app
  QUYTM_ROWRITE.exe --selftest out  check the packaged app (used by the build) and exit
"""
import asyncio
import os
import sys
import traceback


def _selftest(out_path: str) -> int:
    os.environ["QT_QPA_PLATFORM"] = "offscreen"
    lines = []
    code = 0
    try:
        import tempfile
        from pathlib import Path

        from PySide6.QtWidgets import QApplication

        from rowrite import APP_VERSION, render
        from rowrite.app import MainWindow
        from rowrite.ble import BleManager
        from rowrite.model import InkStroke, NotePage, StrokePoint
        from rowrite.store import Store

        lines.append(f"version {APP_VERSION}")
        import bleak  # noqa: F401
        if sys.platform == "win32":
            import bleak.backends.winrt.client  # noqa: F401
            import bleak.backends.winrt.scanner  # noqa: F401
            lines.append("bleak winrt backend ok")
        app = QApplication([])
        with tempfile.TemporaryDirectory() as d:
            store = Store(Path(d) / "data")
            store.settings["onboarded"] = True
            page = NotePage(id=1, title="Thử", strokes=[InkStroke([StrokePoint(100 * i, 120 * i, 900, i) for i in range(1, 40)])])
            store.pages = [page]
            win = MainWindow(store, BleManager())
            win.show()
            app.processEvents()
            win.touch_start(500, 500, 1000)
            win.touch_move(900, 1200, 1000)
            win.touch_end()
            app.processEvents()
            ok = render.export_pdf(store.pages, str(Path(d) / "t.pdf")) and render.export_png(page, str(Path(d) / "t.png"), width=200)
            lines.append(f"render {'ok' if ok else 'FAILED'}; strokes {len(store.pages[0].strokes)}")
            if not ok:
                code = 2
            win.close()
        lines.append("SELFTEST OK" if code == 0 else "SELFTEST FAILED")
    except Exception:
        lines.append(traceback.format_exc())
        lines.append("SELFTEST FAILED")
        code = 1
    with open(out_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    return code


def main() -> int:
    if len(sys.argv) >= 3 and sys.argv[1] == "--selftest":
        return _selftest(sys.argv[2])

    if sys.platform == "win32":
        # Qt runs a Windows message loop on the GUI thread, which bleak's WinRT callbacks need
        try:
            from bleak.backends.winrt.util import allow_sta
            allow_sta()
        except Exception:
            pass
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("QUYTM.ROWRITE")
        except Exception:
            pass

    import qasync
    from PySide6.QtWidgets import QApplication

    from rowrite import APP_NAME
    from rowrite.app import MainWindow, apply_theme
    from rowrite.ble import BleManager
    from rowrite.icon import app_icon
    from rowrite.store import Store

    app = QApplication(sys.argv)
    app.setApplicationName(APP_NAME)
    app.setWindowIcon(app_icon())
    loop = qasync.QEventLoop(app)
    asyncio.set_event_loop(loop)
    store = Store()
    apply_theme(app, store.settings.get("theme", "system"))
    win = MainWindow(store, BleManager())
    win.show()
    app_close = asyncio.Event()
    app.aboutToQuit.connect(app_close.set)
    with loop:
        loop.run_until_complete(app_close.wait())
    return 0


if __name__ == "__main__":
    sys.exit(main())
