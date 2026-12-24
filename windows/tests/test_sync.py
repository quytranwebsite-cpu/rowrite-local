"""Wi-Fi sync server: pairing, encryption and page merge (no network needed)."""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from rowrite.model import InkStroke, NotePage, StrokePoint, now_ms, page_to_dict  # noqa: E402
from rowrite.store import Store  # noqa: E402
from rowrite import sync_server as S  # noqa: E402


def inked(title, uid=None, t=None):
    t = t or now_ms()
    p = NotePage(id=0, title=title, strokes=[InkStroke([StrokePoint(1, 2, 3, 4), StrokePoint(5, 6, 7, 8)])],
                 created_at=t - 5000, updated_at=t)
    if uid:
        p.uid = uid
    return p


class Phone:
    def __init__(self, server, device="phone-1"):
        self.server = server
        self.device = device
        self.token = None

    def pair(self, code):
        n, d = S.seal(S.pair_key(code), {"name": "Test"}, f"pair:{self.device}")
        r = self.server.dispatch({"v": 1, "kind": "pair", "device": self.device, "n": n, "d": d})
        if r.get("ok"):
            self.token = S.unseal(S.pair_key(code), r["n"], r["d"], f"resp:{self.device}")["token"]
        return r

    def call(self, req, token=None):
        key = S.token_key(token or self.token)
        n, d = S.seal(key, req, f"call:{self.device}")
        r = self.server.dispatch({"v": 1, "kind": "call", "device": self.device, "n": n, "d": d})
        if not r.get("ok"):
            return r
        return S.unseal(key, r["n"], r["d"], f"resp:{self.device}")


class SyncServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(self.tmp.name)
        self.store.pages = [inked("PC page")]
        self.store.pages[0].id = 1
        self.store.save_pages()
        self.server = S.LanSyncServer(self.store)
        self.phone = Phone(self.server)

    def tearDown(self):
        self.tmp.cleanup()

    def test_pairing_rules(self):
        self.assertEqual(self.phone.pair("123456")["error"], "not_pairing")
        code = self.server.start_pairing()
        wrong = "000000" if code != "000000" else "111111"
        self.assertEqual(self.phone.pair(wrong)["error"], "bad_code")
        self.assertTrue(self.phone.pair(code)["ok"])
        self.assertIn("phone-1", self.store.paired)
        # the code works once only
        self.assertEqual(Phone(self.server, "phone-2").pair(code)["error"], "not_pairing")

    def test_code_locked_after_five_bad_tries(self):
        code = self.server.start_pairing()
        wrong = "000000" if code != "000000" else "111111"
        for _ in range(5):
            self.phone.pair(wrong)
        self.assertEqual(self.phone.pair(code)["error"], "not_pairing")

    def test_wrong_token_and_unpair(self):
        self.phone.pair(self.server.start_pairing())
        self.assertEqual(self.phone.call({"op": "manifest"}, token="nope")["error"], "not_paired")
        self.assertIn("pages", self.phone.call({"op": "manifest"}))
        self.server.unpair("phone-1")
        self.assertEqual(self.phone.call({"op": "manifest"})["error"], "not_paired")

    def test_manifest_pull_push_delete(self):
        self.phone.pair(self.server.start_pairing())
        m = self.phone.call({"op": "manifest"})
        self.assertEqual(len(m["pages"]), 1)
        uid = m["pages"][0]["uid"]
        got = self.phone.call({"op": "pull", "uids": [uid]})["pages"]
        self.assertEqual(got[0]["title"], "PC page")

        new = page_to_dict(inked("Phone page"))
        edited = dict(got[0], title="PC page edited", updatedAt=now_ms() + 10)
        r = self.phone.call({"op": "push", "pages": [new, edited], "deleted": {}})
        self.assertTrue(r["ok"])
        self.assertEqual(sorted(p.title for p in self.store.pages), ["PC page edited", "Phone page"])
        self.assertEqual(len({p.id for p in self.store.pages}), 2)

        self.phone.call({"op": "push", "pages": [], "deleted": {uid: now_ms() + 20}})
        self.assertEqual([p.title for p in self.store.pages], ["Phone page"])
        self.assertIn(uid, self.store.deleted)
        # reloading keeps pages, deletion marks and pairing
        again = Store(self.tmp.name)
        self.assertEqual([p.title for p in again.pages], ["Phone page"])
        self.assertIn(uid, again.deleted)
        self.assertIn("phone-1", again.paired)

    def test_blank_pages_not_offered(self):
        self.store.pages.append(NotePage(id=2, title="blank"))
        self.phone.pair(self.server.start_pairing())
        self.assertEqual(len(self.phone.call({"op": "manifest"})["pages"]), 1)


if __name__ == "__main__":
    unittest.main()
