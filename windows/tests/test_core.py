import os
import sys
import tempfile
import unittest
from pathlib import Path

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from rowrite import protocol as P  # noqa: E402
from rowrite.model import InkStroke, NotePage, StrokePoint, pages_from_json, pages_to_json  # noqa: E402
from rowrite.store import Store  # noqa: E402


def offline_bytes(strokes, ts=1766400000):
    """Builds pad page bytes: points [x][y][p], timestamp after the first pressed point."""
    out = bytearray()
    for pts in strokes:
        for i, (x, y, p) in enumerate(pts):
            out += x.to_bytes(2, "big") + y.to_bytes(2, "big") + p.to_bytes(2, "big")
            if i == 0:
                out += ts.to_bytes(4, "big")
        out += pts[-1][0].to_bytes(2, "big") + pts[-1][1].to_bytes(2, "big") + (0).to_bytes(2, "big")
    return bytes(out)


class ProtocolTest(unittest.TestCase):
    def test_build_command(self):
        self.assertEqual(P.build_command(P.CMD_GET_PAGE, (3).to_bytes(4, "big")), bytes([49, 0, 0, 0, 4, 0, 0, 0, 3]))
        self.assertEqual(list(P.chunks(bytes(45))), [bytes(20), bytes(20), bytes(5)])

    def test_realtime(self):
        rec = (100).to_bytes(2, "big") + (200).to_bytes(2, "big") + (900).to_bytes(2, "big") + (1234).to_bytes(4, "big")
        pts = P.parse_realtime_points(rec * 2 + b"\x01")
        self.assertEqual(len(pts), 2)
        self.assertEqual((pts[0].x, pts[0].y, pts[0].pressure, pts[0].time), (100, 200, 900, 1234))

    def test_offline_page(self):
        data = offline_bytes([[(1000, 1000, 500), (1010, 1005, 600), (1020, 1010, 650)],
                              [(3000, 3000, 400), (3005, 3010, 420)]])
        pts = P.parse_offline_page(data)
        pressed = [p for p in pts if p.pressure > 0]
        self.assertEqual(len(pressed), 5)
        self.assertEqual(len([p for p in pts if p.pressure == 0]), 2)
        self.assertEqual(pressed[0].time, 1766400000)
        self.assertEqual((pressed[3].x, pressed[3].y), (3000, 3000))

    def test_assembler(self):
        payload = bytes([0]) + (2).to_bytes(4, "big") + (30).to_bytes(4, "big") + b"ABCDE" * 6
        frame = bytes([49]) + (len(payload) + 5).to_bytes(4, "big") + payload
        a = P.PacketAssembler()
        self.assertIsNone(a.append(frame[:20]))
        f = a.append(frame[20:])
        self.assertIsNotNone(f)
        self.assertEqual(P.parse_page_frame(f.payload), (0, 2, b"ABCDE" * 6))

    def test_info(self):
        self.assertEqual(P.parse_firmware(bytes([0, 49, 48, 55, 1, 0, 7])), "1.0.7")
        self.assertEqual(P.parse_battery(bytes([0, 82, 1])), (82, True))
        st = bytes([0]) + (16777216).to_bytes(4, "big") + (93056).to_bytes(4, "big") + (9).to_bytes(4, "big")
        self.assertEqual(P.parse_storage(st), (16777216, 93056, 9))


class ModelStoreTest(unittest.TestCase):
    def sample(self):
        s = InkStroke([StrokePoint(10, 20, 800, 5), StrokePoint(30, 40, 900, 6)], 0xFF2563EB, 3.5, False)
        return NotePage(id=3, title="Họp", strokes=[s], tags=["việc"], ocr_text="xin chào", sync_key="abc")

    def test_json_roundtrip(self):
        p = pages_from_json(pages_to_json([self.sample()]))[0]
        self.assertEqual(p.title, "Họp")
        self.assertEqual(p.tags, ["việc"])
        self.assertEqual(p.strokes[0].color, 0xFF2563EB)
        self.assertEqual(p.strokes[0].points[1].x, 30)

    def test_android_json(self):
        text = ('[{"id":1,"title":"Bảng #1","createdAt":1766400000000,"important":true,"notebook":"Sổ chung",'
                '"bg":"GRID","updatedAt":1,"strokes":[{"color":4279308567,"width":4,"hl":false,'
                '"points":[[1,2,3,4],[5,6,7,8]]}]}]')
        p = pages_from_json(text)[0]
        self.assertTrue(p.important)
        self.assertEqual(p.background, "GRID")
        self.assertEqual(p.strokes[0].color, 4279308567)

    def test_backup_merge(self):
        with tempfile.TemporaryDirectory() as d:
            st = Store(Path(d) / "a")
            zip_path = str(Path(d) / "b.zip")
            Store.write_backup(zip_path, [self.sample()], ["Sổ chung", "Công việc"])
            pages, nbs = Store.read_backup(zip_path)
            self.assertEqual(st.merge_backup(pages, nbs), (1, 0))
            self.assertIn("Công việc", st.notebooks)
            pages, nbs = Store.read_backup(zip_path)
            self.assertEqual(st.merge_backup(pages, nbs), (0, 1))
            st.save_pages()
            st.save_meta()
            self.assertEqual(len(Store(Path(d) / "a").pages), 1)


class RenderTest(unittest.TestCase):
    def test_exports(self):
        from PySide6.QtWidgets import QApplication
        from rowrite import render
        app = QApplication.instance() or QApplication([])
        page = ModelStoreTest().sample()
        page.background = "LINED"
        with tempfile.TemporaryDirectory() as d:
            self.assertTrue(render.export_png(page, str(Path(d) / "a.png"), width=300))
            self.assertTrue(render.export_pdf([page, page], str(Path(d) / "a.pdf")))
            self.assertTrue(render.export_svg(page, str(Path(d) / "a.svg")))
            self.assertTrue(render.export_text([page], str(Path(d) / "a.txt"), str))
            self.assertGreater(os.path.getsize(Path(d) / "a.pdf"), 500)
        app.processEvents()


if __name__ == "__main__":
    unittest.main()
