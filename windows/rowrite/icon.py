"""App icon, painted with Qt (same design as the Android icon)."""
from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QIcon, QImage, QPainter, QPainterPath, QPen, QPixmap


def paint_icon(size: int) -> QImage:
    img = QImage(size, size, QImage.Format_ARGB32)
    img.fill(Qt.transparent)
    p = QPainter(img)
    p.setRenderHint(QPainter.Antialiasing, True)
    s = size / 108.0
    p.scale(s, s)
    bg = QPainterPath()
    bg.addRoundedRect(QRectF(4, 4, 100, 100), 22, 22)
    p.fillPath(bg, QColor("#1F6FEB"))
    pad = QPainterPath()
    pad.addRoundedRect(QRectF(32, 20, 44, 68), 5, 5)
    p.fillPath(pad, QColor("#FFFFFF"))
    pen = QPen(QColor("#9DB8E8"), 3.0)
    pen.setCapStyle(Qt.RoundCap)
    p.setPen(pen)
    p.drawLine(QPointF(39, 32), QPointF(69, 32))
    p.drawLine(QPointF(39, 41), QPointF(59, 41))
    ink = QPainterPath(QPointF(39, 62))
    ink.cubicTo(QPointF(43, 49), QPointF(48, 73), QPointF(53, 59))
    ink.cubicTo(QPointF(57, 50), QPointF(64, 54), QPointF(69, 63))
    pen = QPen(QColor("#1F6FEB"), 4.0)
    pen.setCapStyle(Qt.RoundCap)
    pen.setJoinStyle(Qt.RoundJoin)
    p.setPen(pen)
    p.drawPath(ink)
    pencil = QPainterPath(QPointF(72, 74))
    pencil.lineTo(83, 52)
    pencil.lineTo(88, 55)
    pencil.lineTo(77, 77)
    pencil.closeSubpath()
    p.fillPath(pencil, QColor("#FFC83D"))
    p.end()
    return img


def app_icon() -> QIcon:
    icon = QIcon()
    for sz in (16, 24, 32, 48, 64, 128, 256):
        icon.addPixmap(QPixmap.fromImage(paint_icon(sz)))
    return icon
