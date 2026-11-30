"""Qt models for the event list: incremental updates (no full resets on
every refresh), sortable, filterable."""
from __future__ import annotations

import time

from PySide6.QtCore import (QAbstractTableModel, QModelIndex, QRectF, QSortFilterProxyModel, Qt)
from PySide6.QtGui import QColor, QFont, QPainter
from PySide6.QtWidgets import QStyle, QStyledItemDelegate

from ..core.geo import fmt_distance, haversine_km
from ..core.merge import Catalog, Change
from ..core.model import Event, fmt_mag
from .settings import Settings
from .style import fmt_time, mag_color, mag_text_color, short_ago

KEY_ROLE = Qt.ItemDataRole.UserRole + 1
SORT_ROLE = Qt.ItemDataRole.UserRole
COLS = ["Mag", "Location", "Time", "Depth", "Distance", "Source"]
C_MAG, C_PLACE, C_TIME, C_DEPTH, C_DIST, C_SRC = range(6)
WINDOWS = {"hour": 3_600_000, "day": 86_400_000, "week": 7 * 86_400_000}


class EventTableModel(QAbstractTableModel):
    def __init__(self, catalog: Catalog, settings: Settings, parent=None) -> None:
        super().__init__(parent)
        self.catalog = catalog
        self.s = settings
        self.keys: list[str] = []
        self.row_of: dict[str, int] = {}
        self._bold = QFont()
        self._bold.setBold(True)

    def rowCount(self, parent=QModelIndex()) -> int:  # noqa: N802
        return 0 if parent.isValid() else len(self.keys)

    def columnCount(self, parent=QModelIndex()) -> int:  # noqa: N802
        return 0 if parent.isValid() else len(COLS)

    def headerData(self, section, orientation, role=Qt.ItemDataRole.DisplayRole):  # noqa: N802
        if orientation == Qt.Orientation.Horizontal and role == Qt.ItemDataRole.DisplayRole:
            return COLS[section]
        return None

    def event_at(self, row: int) -> Event | None:
        if 0 <= row < len(self.keys):
            return self.catalog.events.get(self.keys[row])
        return None

    def distance(self, ev: Event):
        a = self.s.alerts
        if a.home_lat is None or a.home_lon is None:
            return None
        return haversine_km(a.home_lat, a.home_lon, ev.lat, ev.lon)

    def data(self, index: QModelIndex, role=Qt.ItemDataRole.DisplayRole):
        ev = self.event_at(index.row())
        if ev is None:
            return None
        c = index.column()
        if role == KEY_ROLE:
            return ev.key
        if role == Qt.ItemDataRole.DisplayRole:
            p = ev.pref
            if c == C_MAG:
                return fmt_mag(ev.mag)
            if c == C_PLACE:
                return ("✖ " if ev.deleted else "") + ev.place
            if c == C_TIME:
                return f"{fmt_time(ev.time, self.s.time_utc, self.s.clock_24h)}  ·  {short_ago(ev.time)}"
            if c == C_DEPTH:
                return "" if p.depth is None else fmt_distance(p.depth, self.s.units)
            if c == C_DIST:
                return fmt_distance(self.distance(ev), self.s.units)
            if c == C_SRC:
                src = "+".join(sorted(ev.solutions, key=lambda x: x != p.source))
                st = "✓" if p.status == "reviewed" else ""
                rv = f"  rev {ev.revision_count}" if ev.revision_count else ""
                flags = ("  🌊" if ev.tsunami else "") + (f"  {ev.alert.upper()}" if ev.alert else "")
                return f"{src}{st}{rv}{flags}"
        elif role == SORT_ROLE:
            if c == C_MAG:
                return -1.0 if ev.mag is None else ev.mag
            if c == C_PLACE:
                return ev.place.lower()
            if c == C_TIME:
                return ev.time
            if c == C_DEPTH:
                return ev.depth if ev.depth is not None else -1.0
            if c == C_DIST:
                d = self.distance(ev)
                return d if d is not None else 1e9
            if c == C_SRC:
                return ev.revision_count
        elif role == Qt.ItemDataRole.ForegroundRole:
            if ev.deleted:
                return QColor("#6b7280")
        elif role == Qt.ItemDataRole.BackgroundRole:
            age = time.time() * 1000 - ev.time
            if not ev.deleted and age < 10 * 60_000:
                return QColor(255, 69, 58, 46)
            if not ev.deleted and time.time() * 1000 - ev.last_change < 3 * 60_000 and ev.revision_count:
                return QColor(10, 132, 255, 38)
        elif role == Qt.ItemDataRole.FontRole:
            if ev.mag is not None and ev.mag >= 5 and c in (C_PLACE, C_MAG):
                return self._bold
        elif role == Qt.ItemDataRole.ToolTipRole:
            p = ev.pref
            lines = [f"M{fmt_mag(ev.mag)} {p.mag_type}  {ev.place}",
                     fmt_time(ev.time, False, self.s.clock_24h) + "  /  " + fmt_time(ev.time, True, True),
                     f"Status: {p.status}  ·  Source: {p.source}"]
            if ev.revisions and ev.revision_count:
                lines.append("Last change: " + ev.revisions[-1].text)
            return "\n".join(lines)
        elif role == Qt.ItemDataRole.TextAlignmentRole:
            if c in (C_MAG, C_DEPTH, C_DIST):
                return int(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        return None

    # ---------------------------------------------------------- updates
    def reset_all(self) -> None:
        self.beginResetModel()
        self.keys = list(self.catalog.events.keys())
        self.row_of = {k: i for i, k in enumerate(self.keys)}
        self.endResetModel()

    def apply_changes(self, changes: list[Change]) -> None:
        new_keys = []
        min_row, max_row = None, None
        for ch in changes:
            k = ch.event.key
            r = self.row_of.get(k)
            if r is None:
                if k not in new_keys:
                    new_keys.append(k)
            else:
                min_row = r if min_row is None else min(min_row, r)
                max_row = r if max_row is None else max(max_row, r)
        if min_row is not None:
            self.dataChanged.emit(self.index(min_row, 0), self.index(max_row, len(COLS) - 1))
        new_keys = [k for k in new_keys if k in self.catalog.events]
        if new_keys:
            start = len(self.keys)
            self.beginInsertRows(QModelIndex(), start, start + len(new_keys) - 1)
            for i, k in enumerate(new_keys):
                self.keys.append(k)
                self.row_of[k] = start + i
            self.endInsertRows()

    def refresh_all_rows(self) -> None:
        if self.keys:
            self.dataChanged.emit(self.index(0, 0), self.index(len(self.keys) - 1, len(COLS) - 1))


class EventFilterProxy(QSortFilterProxyModel):
    def __init__(self, settings: Settings, parent=None) -> None:
        super().__init__(parent)
        self.s = settings
        self.search = ""
        self.setSortRole(SORT_ROLE)
        self.setDynamicSortFilter(True)

    def set_search(self, text: str) -> None:
        self.search = text.strip().lower()
        self.invalidateFilter()

    def accepts(self, ev: Event, now: float | None = None) -> bool:
        s = self.s
        if ev.deleted and not s.show_deleted:
            return False
        if s.alerts.earthquakes_only and ev.pref.event_type != "earthquake":
            return False
        m = ev.mag if ev.mag is not None else -9
        if m < s.list_min_mag:
            return False
        now = now or time.time() * 1000
        if now - ev.time > WINDOWS.get(s.list_window, WINDOWS["day"]):
            return False
        if s.near_me_only:
            a = s.alerts
            if a.home_lat is None:
                return False
            if haversine_km(a.home_lat, a.home_lon, ev.lat, ev.lon) > a.local_radius_km:
                return False
        if self.search and self.search not in ev.place.lower():
            return False
        return True

    def filterAcceptsRow(self, row: int, parent: QModelIndex) -> bool:  # noqa: N802
        ev = self.sourceModel().event_at(row)
        return ev is not None and self.accepts(ev)


class MagDelegate(QStyledItemDelegate):
    def paint(self, painter: QPainter, option, index) -> None:
        if option.state & QStyle.StateFlag.State_Selected:
            painter.fillRect(option.rect, option.palette.highlight())
        else:
            bg = index.data(Qt.ItemDataRole.BackgroundRole)
            if bg is not None:
                painter.fillRect(option.rect, bg)
        txt = index.data(Qt.ItemDataRole.DisplayRole) or ""
        try:
            m = float(txt)
        except ValueError:
            m = None
        painter.save()
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        r = QRectF(option.rect).adjusted(5, 4, -5, -4)
        w = min(r.width(), 46.0)
        r = QRectF(r.right() - w, r.top(), w, r.height())
        painter.setPen(Qt.PenStyle.NoPen)
        painter.setBrush(mag_color(m))
        painter.drawRoundedRect(r, 5, 5)
        f = painter.font()
        f.setBold(True)
        painter.setFont(f)
        painter.setPen(mag_text_color(m))
        painter.drawText(r, Qt.AlignmentFlag.AlignCenter, txt)
        painter.restore()
