"""Notes data, stored in the same JSON format as the Android app (backups work both ways)."""
from __future__ import annotations

import json
import time
import uuid
from dataclasses import dataclass, field

SENSOR_W = 9035.0
SENSOR_H = 12649.0
MAX_PRESSURE = 2047.0
ASPECT = SENSOR_W / SENSOR_H
PATTERN_SPACING = 560.0

DEFAULT_NOTEBOOK = "Sổ chung"
BACKGROUNDS = [("PLAIN", "Trơn"), ("LINED", "Kẻ dòng"), ("GRID", "Ô vuông"), ("DOTS", "Chấm")]
BACKGROUND_LABELS = dict(BACKGROUNDS)
INK_COLORS = [
    0xFF111827, 0xFF2563EB, 0xFFDC2626, 0xFF16A34A,
    0xFF9333EA, 0xFFF59E0B, 0xFF0891B2, 0xFFFACC15,
]
DEFAULT_COLOR = 0xFF111827


def now_ms() -> int:
    return int(time.time() * 1000)


@dataclass
class StrokePoint:
    x: float
    y: float
    pressure: float
    time: int = 0


@dataclass
class InkStroke:
    points: list
    color: int = DEFAULT_COLOR
    width: float = 4.0
    highlighter: bool = False

    def copy(self) -> "InkStroke":
        return InkStroke(list(self.points), self.color, self.width, self.highlighter)


@dataclass
class NotePage:
    id: int
    title: str
    strokes: list = field(default_factory=list)
    created_at: int = field(default_factory=now_ms)
    important: bool = False
    sync_key: str | None = None
    notebook: str = DEFAULT_NOTEBOOK
    background: str = "PLAIN"
    ocr_text: str | None = None
    updated_at: int = field(default_factory=now_ms)
    tags: list = field(default_factory=list)
    # Global id, the same on every device (used by Wi-Fi sync)
    uid: str = field(default_factory=lambda: str(uuid.uuid4()))

    def point_count(self) -> int:
        return sum(len(s.points) for s in self.strokes)


def page_to_dict(p: NotePage) -> dict:
    d = {
        "id": p.id,
        "uid": p.uid,
        "title": p.title,
        "createdAt": p.created_at,
        "important": p.important,
        "notebook": p.notebook,
        "bg": p.background,
        "updatedAt": p.updated_at,
    }
    if p.sync_key is not None:
        d["syncKey"] = p.sync_key
    if p.ocr_text is not None:
        d["ocr"] = p.ocr_text
    if p.tags:
        d["tags"] = list(p.tags)
    d["strokes"] = [
        {
            "color": s.color & 0xFFFFFFFF,
            "width": float(s.width),
            "hl": bool(s.highlighter),
            "points": [[float(pt.x), float(pt.y), float(pt.pressure), int(pt.time)] for pt in s.points],
        }
        for s in p.strokes
    ]
    return d


def page_from_dict(d: dict) -> NotePage:
    strokes = []
    for s in d.get("strokes", []):
        pts = [StrokePoint(float(a[0]), float(a[1]), float(a[2]), int(a[3]) if len(a) > 3 else 0) for a in s.get("points", [])]
        strokes.append(InkStroke(pts, int(s.get("color", DEFAULT_COLOR)) & 0xFFFFFFFF, float(s.get("width", 4.0)), bool(s.get("hl", False))))
    bg = d.get("bg", "PLAIN")
    if bg not in BACKGROUND_LABELS:
        bg = "PLAIN"
    created = int(d.get("createdAt", now_ms()))
    return NotePage(
        id=int(d["id"]),
        title=str(d.get("title", "Trang")),
        strokes=strokes,
        created_at=created,
        important=bool(d.get("important", False)),
        sync_key=d.get("syncKey"),
        notebook=(d.get("notebook") or DEFAULT_NOTEBOOK),
        background=bg,
        ocr_text=d.get("ocr"),
        updated_at=int(d.get("updatedAt", created)),
        tags=[str(t) for t in d.get("tags", [])],
        uid=str(d.get("uid") or uuid.uuid4()),
    )


def pages_to_json(pages: list) -> str:
    return json.dumps([page_to_dict(p) for p in pages], ensure_ascii=False, separators=(",", ":"))


def pages_from_json(text: str) -> list:
    return [page_from_dict(d) for d in json.loads(text)]
