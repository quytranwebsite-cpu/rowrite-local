"""Local storage (%APPDATA%\\QUYTM_ROWRITE) and .zip backups compatible with the Android app."""
from __future__ import annotations

import json
import os
import shutil
import zipfile
from pathlib import Path

from .model import DEFAULT_NOTEBOOK, NotePage, now_ms, pages_from_json, pages_to_json

DEFAULT_SETTINGS = {
    "auto_sync": True,
    "auto_wipe": False,
    "smoothing": True,
    "use_pressure": True,
    "gamma": 1.0,
    "theme": "system",
    "default_bg": "PLAIN",
    "mouse_draw": True,
    "pen_color": 0xFF111827,
    "pen_width": 4.0,
    "last_address": None,
    "last_name": None,
    "auto_reconnect": True,
    "onboarded": False,
    "lan_enabled": True,
    "pc_id": None,
}

# Deleted pages are remembered this long so other devices learn about the deletion
TOMBSTONE_DAYS = 180


def default_dir() -> Path:
    base = os.environ.get("APPDATA") or str(Path.home())
    return Path(base) / "QUYTM_ROWRITE"


def _write_atomic(path: Path, text: str):
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


class Store:
    def __init__(self, base_dir: Path | None = None):
        self.dir = Path(base_dir) if base_dir else default_dir()
        self.dir.mkdir(parents=True, exist_ok=True)
        self.pages_file = self.dir / "pages.json"
        self.meta_file = self.dir / "meta.json"
        self.pages: list = []
        self.notebooks: list = [DEFAULT_NOTEBOOK]
        self.active_notebook = DEFAULT_NOTEBOOK
        self.settings = dict(DEFAULT_SETTINGS)
        self.deleted: dict = {}   # uid -> deletedAt (ms)
        self.paired: dict = {}    # phone device id -> {"name", "token", "pairedAt", "lastSync"}
        self.load()

    # ------------------------------------------------------------------ load / save
    def load(self):
        needs_save = False
        if self.pages_file.exists():
            try:
                text = self.pages_file.read_text(encoding="utf-8")
                self.pages = pages_from_json(text)
                # Pages saved by v1.0.0 had no global id: one was just created, keep it
                needs_save = bool(self.pages) and '"uid"' not in text
            except Exception:
                # Keep the unreadable file instead of overwriting it on the next save
                shutil.copy(self.pages_file, self.dir / "pages_broken.json")
                self.pages = []
        if self.meta_file.exists():
            try:
                meta = json.loads(self.meta_file.read_text(encoding="utf-8"))
                for n in meta.get("notebooks", []):
                    if n not in self.notebooks:
                        self.notebooks.append(n)
                self.active_notebook = meta.get("active_notebook", DEFAULT_NOTEBOOK)
                self.settings.update(meta.get("settings", {}))
                self.deleted = {str(k): int(v) for k, v in meta.get("deleted", {}).items()}
                self.paired = dict(meta.get("paired", {}))
            except Exception:
                pass
        for p in self.pages:
            if p.notebook not in self.notebooks:
                self.notebooks.append(p.notebook)
        if self.active_notebook not in self.notebooks:
            self.active_notebook = DEFAULT_NOTEBOOK
        if not self.pages:
            self.pages = [NotePage(id=1, title="Trang 1", notebook=self.active_notebook)]
        if not self.settings.get("pc_id"):
            import uuid
            self.settings["pc_id"] = str(uuid.uuid4())
        limit = now_ms() - TOMBSTONE_DAYS * 86_400_000
        self.deleted = {k: v for k, v in self.deleted.items() if v >= limit}
        if needs_save:
            try:
                self.save_pages()
            except OSError:
                pass

    def page_by_uid(self, uid: str):
        for i, p in enumerate(self.pages):
            if p.uid == uid:
                return i, p
        return -1, None

    def mark_deleted(self, pages: list):
        t = now_ms()
        for p in pages:
            self.deleted[p.uid] = t

    def save_pages(self):
        _write_atomic(self.pages_file, pages_to_json(self.pages))

    def save_meta(self):
        meta = {"notebooks": self.notebooks, "active_notebook": self.active_notebook, "settings": self.settings,
                "deleted": self.deleted, "paired": self.paired}
        _write_atomic(self.meta_file, json.dumps(meta, ensure_ascii=False, indent=1))

    def next_id(self) -> int:
        return max((p.id for p in self.pages), default=0) + 1

    # ------------------------------------------------------------------ backups
    @staticmethod
    def write_backup(path: str, pages: list, notebooks: list):
        meta = {
            "app": "QUYTM ROWRITE",
            "version": 1,
            "createdAt": now_ms(),
            "pageCount": len(pages),
            "notebooks": notebooks,
        }
        with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("meta.json", json.dumps(meta, ensure_ascii=False, indent=2))
            z.writestr("pages.json", pages_to_json(pages))

    @staticmethod
    def read_backup(path: str):
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            if "pages.json" not in names:
                raise ValueError("File không phải bản sao lưu QUYTM ROWRITE")
            pages = pages_from_json(z.read("pages.json").decode("utf-8"))
            notebooks = []
            if "meta.json" in names:
                try:
                    notebooks = [str(n) for n in json.loads(z.read("meta.json").decode("utf-8")).get("notebooks", [])]
                except Exception:
                    notebooks = []
        return pages, notebooks

    def merge_backup(self, pages: list, notebooks: list):
        """Adds pages from a backup; pages already here (same sync key, or same time + title +
        stroke count) are skipped. Returns (added, skipped)."""
        existing = self.pages
        added = []
        nid = self.next_id()
        for p in pages:
            dup = any(
                e.uid == p.uid
                or (p.sync_key is not None and e.sync_key == p.sync_key)
                or (e.created_at == p.created_at and e.title == p.title and len(e.strokes) == len(p.strokes))
                for e in existing + added
            )
            if dup:
                continue
            p.id = nid
            nid += 1
            added.append(p)
        base = existing
        if len(existing) == 1 and not existing[0].strokes and existing[0].sync_key is None and added:
            base = []
        self.pages = base + added
        for n in list(notebooks) + [p.notebook for p in added]:
            if n and n not in self.notebooks:
                self.notebooks.append(n)
        return len(added), len(pages) - len(added)
