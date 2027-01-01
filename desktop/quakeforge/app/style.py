"""Colours, themes, icon and text formatting helpers."""
from __future__ import annotations

import time
from datetime import datetime, timezone

from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QIcon, QPainter, QPainterPath, QPalette, QPen, QPixmap
from PySide6.QtWidgets import QApplication

MAG_COLORS = [(2, "#7aa6c2"), (3, "#4caf50"), (4, "#cddc39"), (5, "#ffc107"),
              (6, "#ff9800"), (7, "#f44336"), (99, "#b040e0")]


def mag_color(m) -> QColor:
    if m is None:
        return QColor("#8e8e93")
    for lim, c in MAG_COLORS:
        if m < lim:
            return QColor(c)
    return QColor(MAG_COLORS[-1][1])


def mag_text_color(m) -> QColor:
    if m is None:
        return QColor("white")
    return QColor("#111") if 3 <= m < 6 else QColor("white")


def apply_theme(app: QApplication, theme: str) -> None:
    app.setStyle("Fusion")
    p = QPalette()
    if theme == "light":
        app.setPalette(app.style().standardPalette())
        app.setStyleSheet(_SS_COMMON)
        return
    c = {
        QPalette.ColorRole.Window: "#131314", QPalette.ColorRole.WindowText: "#e8e6e1",
        QPalette.ColorRole.Base: "#19191b", QPalette.ColorRole.AlternateBase: "#1e1e20",
        QPalette.ColorRole.ToolTipBase: "#242427", QPalette.ColorRole.ToolTipText: "#e8e6e1",
        QPalette.ColorRole.Text: "#e8e6e1", QPalette.ColorRole.Button: "#242427",
        QPalette.ColorRole.ButtonText: "#e8e6e1", QPalette.ColorRole.BrightText: "#ff453a",
        QPalette.ColorRole.Highlight: "#45454a", QPalette.ColorRole.HighlightedText: "#ffffff",
        QPalette.ColorRole.Link: "#ff8f4d", QPalette.ColorRole.PlaceholderText: "#8a8883",
        QPalette.ColorRole.Mid: "#2e2e31", QPalette.ColorRole.Dark: "#0b0b0c",
    }
    for role, col in c.items():
        p.setColor(role, QColor(col))
    for role in (QPalette.ColorRole.Text, QPalette.ColorRole.ButtonText, QPalette.ColorRole.WindowText):
        p.setColor(QPalette.ColorGroup.Disabled, role, QColor("#6a6966"))
    app.setPalette(p)
    app.setStyleSheet(_SS_COMMON + _SS_DARK)


_SS_COMMON = """
QToolBar { spacing: 6px; padding: 4px 6px; border: 0; }
QTableView { gridline-color: transparent; }
QHeaderView::section { padding: 4px 6px; border: 0; font-weight: 600; }
QLabel#banner { padding: 8px 12px; border-radius: 6px; font-weight: 600; }
QTextBrowser { border: 0; }
"""
_SS_DARK = """
QTableView { selection-background-color: #45454a; }
QHeaderView::section { background: #1e1e20; color: #a5a39e; }
QToolTip { color: #e8e6e1; background: #242427; border: 1px solid #2e2e31; }
QSplitter::handle { background: #0b0b0c; }
"""


def make_icon(size: int = 256) -> QIcon:
    icon = QIcon()
    for s in (16, 24, 32, 48, 64, 128, 256):
        icon.addPixmap(make_pixmap(s))
    return icon


def make_pixmap(s: int) -> QPixmap:
    """The app mark: an orange seismograph trace across a near-black tile, with a light lead-in and tail."""
    pm = QPixmap(s, s)
    pm.fill(Qt.GlobalColor.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.scale(s / 100, s / 100)
    tile = QPainterPath()
    tile.addRoundedRect(0, 0, 100, 100, 22, 22)
    p.fillPath(tile, QColor("#1a1a1c"))
    p.setClipPath(tile)
    pen = QPen(QColor("#ff7a2b"), 13)
    pen.setCapStyle(Qt.PenCapStyle.FlatCap)
    pen.setJoinStyle(Qt.PenJoinStyle.MiterJoin)
    pen.setMiterLimit(8)
    p.setPen(pen)
    path = QPainterPath(QPointF(-6, 58))
    for x, y in ((22, 58), (38, 18), (58, 88), (74, 44), (81, 58), (106, 58)):
        path.lineTo(x, y)
    p.drawPath(path)
    p.fillRect(QRectF(-2, 51.5, 17, 13), QColor("#e8e6e1"))
    p.fillRect(QRectF(87, 51.5, 15, 13), QColor("#e8e6e1"))
    p.end()
    return pm


def fmt_time(ms: int, utc: bool, h24: bool, with_date: bool = True) -> str:
    dt = datetime.fromtimestamp(ms / 1000, timezone.utc)
    if not utc:
        dt = dt.astimezone()
    t = dt.strftime("%H:%M:%S") if h24 else dt.strftime("%I:%M:%S %p").lstrip("0")
    if with_date:
        today = datetime.now(timezone.utc if utc else None).date()
        if dt.date() != today:
            t = dt.strftime("%b %d ") + t
    return t + (" UTC" if utc else "")


def fmt_full_time(ms: int, h24: bool) -> tuple[str, str]:
    dt = datetime.fromtimestamp(ms / 1000, timezone.utc)
    loc = dt.astimezone()
    f = "%a %b %d %Y, %H:%M:%S" if h24 else "%a %b %d %Y, %I:%M:%S %p"
    return loc.strftime(f) + " " + (loc.tzname() or ""), dt.strftime("%Y-%m-%d %H:%M:%S UTC")


def short_ago(ms: int) -> str:
    s = max(0, int(time.time() - ms / 1000))
    if s < 60:
        return f"{s}s"
    if s < 3600:
        return f"{s // 60}m"
    if s < 86400:
        return f"{s // 3600}h"
    return f"{s // 86400}d"
