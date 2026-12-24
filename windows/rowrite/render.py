"""Draws pages with QPainter (screen, thumbnails, PNG, PDF) and writes SVG / text.
Same geometry, pen widths and paper patterns as the Android app."""
from __future__ import annotations

import math

from PySide6.QtCore import QMarginsF, QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QImage, QPageLayout, QPageSize, QPainter, QPainterPath, QPdfWriter, QPen

from .model import MAX_PRESSURE, PATTERN_SPACING, SENSOR_H, SENSOR_W, InkStroke, NotePage


class InkSettings:
    smoothing = True
    gamma = 1.0


def stroke_width(stroke: InkStroke, pressure: float, use_pressure: bool) -> float:
    """Width in "1080-wide canvas" units (same formula as ExportHelper.strokeWidth)."""
    if stroke.highlighter:
        return stroke.width * 4.0
    if not use_pressure:
        return stroke.width
    linear = min(max(pressure / MAX_PRESSURE, 0.02), 1.0)
    curved = math.pow(linear, InkSettings.gamma)
    normalized = min(max(curved * 2.0, 0.15), 2.0)
    return min(max(stroke.width * (0.35 + normalized * 0.65), 0.8), 24.0)


def ink_color(stroke: InkStroke) -> QColor:
    c = QColor.fromRgba(stroke.color & 0xFFFFFFFF)
    if stroke.highlighter:
        c.setAlpha(0x60)
    return c


def draw_background(p: QPainter, bg: str, w: float, h: float):
    if bg == "PLAIN":
        return
    color = QColor(0xCB, 0xD5, 0xE1)
    step = PATTERN_SPACING * w / SENSOR_W
    if step <= 1:
        return
    pen = QPen(color, max(w / 1080.0, 0.6))
    p.setPen(pen)
    if bg == "LINED":
        y = step * 2
        while y < h:
            p.drawLine(QPointF(0, y), QPointF(w, y))
            y += step
    elif bg == "GRID":
        x = step
        while x < w:
            p.drawLine(QPointF(x, 0), QPointF(x, h))
            x += step
        y = step
        while y < h:
            p.drawLine(QPointF(0, y), QPointF(w, y))
            y += step
    elif bg == "DOTS":
        r = max(w / 1080.0 * 2.2, 0.8)
        p.setPen(Qt.NoPen)
        p.setBrush(color)
        y = step
        while y < h:
            x = step
            while x < w:
                p.drawEllipse(QPointF(x, y), r, r)
                x += step
            y += step
        p.setBrush(Qt.NoBrush)


def draw_stroke(p: QPainter, stroke: InkStroke, sx: float, sy: float, ws: float,
                use_pressure: bool, max_points: int | None = None, smooth: bool | None = None):
    pts = stroke.points
    if not pts:
        return
    n = len(pts) if max_points is None else min(len(pts), max_points)
    if n <= 0:
        return
    if smooth is None:
        smooth = InkSettings.smoothing
    color = ink_color(stroke)
    pen = QPen(color)
    pen.setCapStyle(Qt.RoundCap)
    pen.setJoinStyle(Qt.RoundJoin)
    p.setBrush(Qt.NoBrush)
    if n == 1:
        pen.setWidthF(stroke_width(stroke, pts[0].pressure, use_pressure) * ws)
        p.setPen(pen)
        p.drawPoint(QPointF(pts[0].x * sx, pts[0].y * sy))
        return
    if stroke.highlighter:
        # One path so overlapping segments don't get darker
        path = QPainterPath(QPointF(pts[0].x * sx, pts[0].y * sy))
        for i in range(1, n):
            path.lineTo(pts[i].x * sx, pts[i].y * sy)
        pen.setWidthF(stroke_width(stroke, 0, False) * ws)
        p.setPen(pen)
        p.drawPath(path)
        return
    if not smooth or n < 3:
        for i in range(1, n):
            a, b = pts[i - 1], pts[i]
            pen.setWidthF(stroke_width(stroke, (a.pressure + b.pressure) * 0.5, use_pressure) * ws)
            p.setPen(pen)
            p.drawLine(QPointF(a.x * sx, a.y * sy), QPointF(b.x * sx, b.y * sy))
        return
    # Quadratic curves through the mid points, width per segment
    for i in range(1, n - 1):
        prev, cur, nxt = pts[i - 1], pts[i], pts[i + 1]
        x0 = prev.x if i == 1 else (prev.x + cur.x) * 0.5
        y0 = prev.y if i == 1 else (prev.y + cur.y) * 0.5
        x1 = nxt.x if i == n - 2 else (cur.x + nxt.x) * 0.5
        y1 = nxt.y if i == n - 2 else (cur.y + nxt.y) * 0.5
        path = QPainterPath(QPointF(x0 * sx, y0 * sy))
        path.quadTo(QPointF(cur.x * sx, cur.y * sy), QPointF(x1 * sx, y1 * sy))
        pen.setWidthF(stroke_width(stroke, cur.pressure, use_pressure) * ws)
        p.setPen(pen)
        p.drawPath(path)


def draw_page(p: QPainter, page: NotePage, w: float, h: float, use_pressure: bool = True,
              max_points: int | None = None, smooth: bool | None = None, paper: bool = True):
    p.setRenderHint(QPainter.Antialiasing, True)
    if paper:
        p.fillRect(QRectF(0, 0, w, h), QColor(255, 255, 255))
        draw_background(p, page.background, w, h)
    sx = w / SENSOR_W
    sy = h / SENSOR_H
    ws = w / 1080.0 * 2.0
    remaining = max_points
    for s in page.strokes:
        if remaining is not None and remaining <= 0:
            break
        draw_stroke(p, s, sx, sy, ws, use_pressure, remaining, smooth)
        if remaining is not None:
            remaining -= len(s.points)


def render_image(page: NotePage, width: int, use_pressure: bool = True, smooth: bool | None = None) -> QImage:
    height = int(round(width * SENSOR_H / SENSOR_W))
    img = QImage(width, height, QImage.Format_ARGB32)
    img.fill(QColor(255, 255, 255))
    p = QPainter(img)
    draw_page(p, page, width, height, use_pressure, smooth=smooth)
    p.end()
    return img


def export_png(page: NotePage, path: str, use_pressure: bool = True, width: int = 1440) -> bool:
    return render_image(page, width, use_pressure).save(path, "PNG")


def export_pdf(pages: list, path: str, use_pressure: bool = True) -> bool:
    """One A5 page per note, in the given order."""
    if not pages:
        return False
    writer = QPdfWriter(path)
    writer.setResolution(200)
    writer.setPageLayout(QPageLayout(QPageSize(QPageSize.A5), QPageLayout.Portrait, QMarginsF(0, 0, 0, 0)))
    writer.setTitle(pages[0].title if len(pages) == 1 else f"{len(pages)} trang")
    writer.setCreator("QUYTM ROWRITE")
    p = QPainter()
    if not p.begin(writer):
        return False
    try:
        for i, page in enumerate(pages):
            if i:
                writer.newPage()
            w = writer.width()
            h = writer.height()
            # Keep the pad's aspect ratio inside the A5 page
            ph = min(h, w / (SENSOR_W / SENSOR_H))
            pw = ph * SENSOR_W / SENSOR_H
            p.save()
            p.translate((w - pw) / 2, (h - ph) / 2)
            draw_page(p, page, pw, ph, use_pressure)
            p.restore()
    finally:
        p.end()
    return True


def _hex(c: int) -> str:
    return "#%06X" % (c & 0xFFFFFF)


def export_svg(page: NotePage, path: str, use_pressure: bool = True) -> bool:
    w, h = int(SENSOR_W), int(SENSOR_H)
    ws = SENSOR_W / 1080.0 * 2.0
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="148mm" height="210mm">',
           '  <rect width="100%" height="100%" fill="#FFFFFF"/>']
    for s in page.strokes:
        if not s.points:
            continue
        d = "M" + " L".join(f"{pt.x:.0f} {pt.y:.0f}" for pt in s.points)
        avg = sum(pt.pressure for pt in s.points) / len(s.points)
        sw = stroke_width(s, avg, use_pressure) * ws
        opacity = ' stroke-opacity="0.38"' if s.highlighter else ""
        out.append(f'  <path d="{d}" fill="none" stroke="{_hex(s.color)}"{opacity} stroke-width="{sw:.1f}" '
                   f'stroke-linecap="round" stroke-linejoin="round"/>')
    out.append("</svg>")
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(out))
        return True
    except OSError:
        return False


def export_text(pages: list, path: str, fmt_time) -> bool:
    parts = []
    for p in pages:
        parts.append(f"=== {p.title} ({fmt_time(p.created_at)}) ===")
        parts.append((p.ocr_text or "").strip() or "(Trang này chưa được nhận dạng chữ)")
        parts.append("")
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(parts))
        return True
    except OSError:
        return False
