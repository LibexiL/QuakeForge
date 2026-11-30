"""Colours, themes, icon and text formatting helpers."""
from __future__ import annotations

import time
from datetime import datetime, timezone

from PySide6.QtCore import QPointF, Qt
from PySide6.QtGui import (QBrush, QColor, QIcon, QPainter, QPainterPath, QPalette, QPen,
                           QPixmap, QRadialGradient)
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
        QPalette.ColorRole.Window: "#14181f", QPalette.ColorRole.WindowText: "#e6e9ef",
        QPalette.ColorRole.Base: "#191e26", QPalette.ColorRole.AlternateBase: "#1e242d",
        QPalette.ColorRole.ToolTipBase: "#232a34", QPalette.ColorRole.ToolTipText: "#e6e9ef",
        QPalette.ColorRole.Text: "#e6e9ef", QPalette.ColorRole.Button: "#232a34",
        QPalette.ColorRole.ButtonText: "#e6e9ef", QPalette.ColorRole.BrightText: "#ff453a",
        QPalette.ColorRole.Highlight: "#0a84ff", QPalette.ColorRole.HighlightedText: "#ffffff",
        QPalette.ColorRole.Link: "#64d2ff", QPalette.ColorRole.PlaceholderText: "#7d8590",
        QPalette.ColorRole.Mid: "#2c333e", QPalette.ColorRole.Dark: "#0f1217",
    }
    for role, col in c.items():
        p.setColor(role, QColor(col))
    for role in (QPalette.ColorRole.Text, QPalette.ColorRole.ButtonText, QPalette.ColorRole.WindowText):
        p.setColor(QPalette.ColorGroup.Disabled, role, QColor("#5c6470"))
    app.setPalette(p)
    app.setStyleSheet(_SS_COMMON + _SS_DARK)


_SS_COMMON = """
QToolBar { spacing: 6px; padding: 4px 6px; border: 0; }
QTableView { gridline-color: transparent; selection-background-color: #0a84ff; }
QHeaderView::section { padding: 4px 6px; border: 0; font-weight: 600; }
QLabel#banner { padding: 8px 12px; border-radius: 6px; font-weight: 600; }
QTextBrowser { border: 0; }
"""
_SS_DARK = """
QHeaderView::section { background: #1e242d; color: #aeb5bf; }
QToolTip { color: #e6e9ef; background: #232a34; border: 1px solid #2c333e; }
QSplitter::handle { background: #0f1217; }
"""


def make_icon(size: int = 256) -> QIcon:
    icon = QIcon()
    for s in (16, 24, 32, 48, 64, 128, 256):
        icon.addPixmap(make_pixmap(s))
    return icon


def make_pixmap(s: int) -> QPixmap:
    pm = QPixmap(s, s)
    pm.fill(Qt.GlobalColor.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    g = QRadialGradient(QPointF(s * 0.35, s * 0.3), s * 0.75)
    g.setColorAt(0, QColor("#ff9f0a"))
    g.setColorAt(1, QColor("#d6301f"))
    p.setBrush(QBrush(g))
    p.setPen(Qt.PenStyle.NoPen)
    p.drawEllipse(1, 1, s - 2, s - 2)
    pen = QPen(QColor("white"))
    pen.setWidthF(max(1.2, s * 0.07))
    pen.setCapStyle(Qt.PenCapStyle.RoundCap)
    pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
    p.setPen(pen)
    pts = [(0.14, 0.55), (0.32, 0.55), (0.40, 0.36), (0.50, 0.78), (0.58, 0.22),
           (0.66, 0.62), (0.72, 0.50), (0.86, 0.50)]
    path = QPainterPath(QPointF(pts[0][0] * s, pts[0][1] * s))
    for x, y in pts[1:]:
        path.lineTo(QPointF(x * s, y * s))
    p.drawPath(path)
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
