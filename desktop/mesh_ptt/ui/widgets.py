"""Custom widgets: the PTT button, talkgroup rows, badges, the alert banner, history rows."""
from __future__ import annotations

import time

from PySide6.QtCore import QByteArray, QPointF, QRectF, Qt, QVariantAnimation, Signal
from PySide6.QtGui import QColor, QFont, QPainter, QPen, QRadialGradient
from PySide6.QtSvg import QSvgRenderer
from PySide6.QtWidgets import QHBoxLayout, QLabel, QSizePolicy, QVBoxLayout, QWidget, QPushButton

from . import style as S


def section(text: str) -> QLabel:
    lb = QLabel(text.upper())
    lb.setObjectName("section")
    return lb


class Badge(QLabel):
    COLORS = {"tx": S.TX, "rx": S.RX, "on": S.ACCENT_DARK, "wait": S.WAIT, "off": S.OFFLINE}

    def __init__(self, text="", kind="off"):
        super().__init__()
        self.set(text, kind)

    def set(self, text, kind):
        self.setText(text.upper())
        fg = "#1A1300" if kind == "wait" else "white"
        self.setStyleSheet(f"background:{self.COLORS.get(kind, S.OFFLINE)}; color:{fg}; border-radius:10px;"
                           "padding:2px 10px; font-size:11px; font-weight:700; letter-spacing:1px;")


class PttButton(QWidget):
    """The big round push-to-talk button (same design as the Android app)."""

    pressed = Signal()
    released = Signal()
    OFFLINE, IDLE, TRANSMIT, RECEIVE = range(4)
    LABELS = {OFFLINE: "OFFLINE", IDLE: "PUSH TO TALK", TRANSMIT: "TALKING", RECEIVE: "RECEIVING"}

    def __init__(self):
        super().__init__()
        self.mode = self.OFFLINE
        self._down = False
        self._pulse = 0.0
        self.hint = ""
        self.setMinimumSize(170, 170)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        self.setCursor(Qt.PointingHandCursor)
        self._anim = QVariantAnimation(self, startValue=0.0, endValue=1.0, duration=1100, loopCount=-1)
        self._anim.valueChanged.connect(self._tick)
        self._mic = QSvgRenderer(QByteArray(S.svg("mic", "#FFFFFF")))
        self.setAccessibleName("Push to talk")

    def _tick(self, v):
        self._pulse = float(v)
        self.update()

    def set_mode(self, mode: int):
        if mode == self.mode:
            return
        self.mode = mode
        if mode in (self.TRANSMIT, self.RECEIVE):
            if self._anim.state() != QVariantAnimation.Running:
                self._anim.start()
        else:
            self._anim.stop()
            self._pulse = 0.0
        self.update()

    def _color(self) -> QColor:
        return QColor({self.TRANSMIT: S.TX, self.RECEIVE: S.RX, self.IDLE: S.ACCENT}.get(self.mode, S.OFFLINE))

    def _inside(self, pos) -> bool:
        c = QPointF(self.width() / 2, self.height() / 2)
        r = min(self.width(), self.height()) / 2
        d = QPointF(pos) - c
        return d.x() ** 2 + d.y() ** 2 <= r * r

    def mousePressEvent(self, e):
        if e.button() == Qt.LeftButton and self._inside(e.position()) and self.isEnabled():
            self._down = True
            self.update()
            self.pressed.emit()

    def mouseReleaseEvent(self, e):
        if self._down:
            self._down = False
            self.update()
            self.released.emit()

    def leaveEvent(self, e):
        super().leaveEvent(e)

    def paintEvent(self, _):
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        w, h = self.width(), self.height()
        outer = min(w, h) / 2 - 2
        cx, cy = w / 2, h / 2
        r = outer * 0.86 * (0.97 if self._down else 1.0)
        col = self._color()
        if self.mode in (self.TRANSMIT, self.RECEIVE):
            halo = QColor(col)
            halo.setAlphaF(0.65 * (1 - self._pulse))
            p.setPen(QPen(halo, outer * 0.05))
            p.setBrush(Qt.NoBrush)
            hr = r + (outer - r) * self._pulse
            p.drawEllipse(QPointF(cx, cy), hr, hr)
        p.setPen(QPen(col.darker(220), outer * 0.06))
        p.setBrush(Qt.NoBrush)
        p.drawEllipse(QPointF(cx, cy), r, r)
        g = QRadialGradient(QPointF(cx, cy - r * 0.35), r * 1.25)
        g.setColorAt(0, col.lighter(125))
        g.setColorAt(1, col.darker(135))
        p.setPen(Qt.NoPen)
        p.setBrush(g)
        p.drawEllipse(QPointF(cx, cy), r - outer * 0.03, r - outer * 0.03)
        p.setPen(QPen(QColor(255, 255, 255, 60), max(1.0, outer * 0.012)))
        p.setBrush(Qt.NoBrush)
        p.drawEllipse(QPointF(cx, cy), r * 0.8, r * 0.8)
        p.setOpacity(0.55 if self.mode == self.OFFLINE else 1.0)
        icon = r * 0.62
        self._mic.render(p, QRectF(cx - icon / 2, cy - icon * 0.70, icon, icon))
        f = QFont(self.font())
        f.setBold(True)
        f.setPixelSize(max(11, int(r * 0.12)))
        f.setLetterSpacing(QFont.PercentageSpacing, 112)
        p.setFont(f)
        p.setPen(QColor("white"))
        p.drawText(QRectF(cx - r, cy + r * 0.38, 2 * r, r * 0.25), Qt.AlignCenter, self.LABELS[self.mode])
        if self.hint and self.mode == self.IDLE:
            f.setBold(False)
            f.setPixelSize(max(10, int(r * 0.075)))
            f.setLetterSpacing(QFont.PercentageSpacing, 100)
            p.setFont(f)
            p.setPen(QColor(255, 255, 255, 200))
            p.drawText(QRectF(cx - r, cy + r * 0.60, 2 * r, r * 0.2), Qt.AlignCenter, self.hint)


class HoldButton(QPushButton):
    """Round red alert button: hold ~1 s to fire (a click only explains)."""

    fired = Signal()
    clicked_short = Signal()

    def __init__(self):
        super().__init__()
        self.setFixedSize(58, 58)
        self.setIcon(S.icon("alert", S.TX))
        self.setIconSize(self.size() * 0.45)
        self.setToolTip("Hold to send an alert to everyone in this talkgroup")
        self._t0 = 0.0
        self._done = False
        self._anim = QVariantAnimation(self, startValue=0.0, endValue=1.0, duration=1000)
        self._anim.valueChanged.connect(lambda v: self.update())
        self._anim.finished.connect(self._fire)
        self._style(False)

    def _style(self, active):
        self.setStyleSheet(f"QPushButton{{background:{'#4a1414' if active else '#2a1517'};border:2px solid {S.TX};"
                           f"border-radius:29px;}} QPushButton:disabled{{border-color:{S.OFFLINE};}}")

    def mousePressEvent(self, e):
        if e.button() == Qt.LeftButton and self.isEnabled():
            self._done = False
            self._style(True)
            self._anim.start()

    def mouseReleaseEvent(self, e):
        if self._anim.state() == QVariantAnimation.Running:
            self._anim.stop()
            self.clicked_short.emit()
        self._style(False)
        self.update()

    def _fire(self):
        self._done = True
        self._style(False)
        self.fired.emit()

    def paintEvent(self, e):
        super().paintEvent(e)
        if self._anim.state() == QVariantAnimation.Running:
            p = QPainter(self)
            p.setRenderHint(QPainter.Antialiasing)
            p.setPen(QPen(QColor(S.TX), 4))
            p.drawArc(QRectF(3, 3, self.width() - 6, self.height() - 6), 90 * 16,
                      -int(360 * 16 * float(self._anim.currentValue() or 0)))


class TalkgroupRow(QWidget):
    def __init__(self, name: str, depth: int):
        super().__init__()
        self.setAttribute(Qt.WA_StyledBackground, True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 12, 0)
        lay.setSpacing(0)
        self.bar = QWidget()
        self.bar.setFixedSize(4, 30)
        lay.addWidget(self.bar)
        lay.addSpacing(10 + depth * 18)
        self.icon = QLabel()
        self.icon.setFixedSize(22, 22)
        self.icon.setStyleSheet("background:transparent;")
        lay.addWidget(self.icon)
        lay.addSpacing(12)
        self.name = QLabel(name)
        self.name.setStyleSheet("font-size:17px; background:transparent;")
        lay.addWidget(self.name, 1)
        self.count = QLabel("")
        self.count.setStyleSheet(f"color:{S.MUTED}; font-size:13px; background:transparent;")
        lay.addWidget(self.count)
        lay.addSpacing(8)
        self.badge = Badge()
        self.badge.setFixedHeight(22)
        lay.addWidget(self.badge, 0, Qt.AlignVCenter)
        self.setFixedHeight(50)
        self.set_state(False, "")

    def set_count(self, online: int, members: int):
        self.count.setText(f"{online}/{members}" if members else "")
        self.count.setToolTip(f"{online} of {members} radios in this talkgroup online" if members else "")

    def set_state(self, active: bool, badge: str):
        self.setStyleSheet(f"TalkgroupRow{{background:{S.SURFACE_HIGH if active else 'transparent'};border-radius:10px;}}")
        self.bar.setStyleSheet(f"background:{S.ACCENT if active else 'transparent'}; border-radius:2px;")
        self.icon.setPixmap(S.pixmap("group", S.ACCENT if active else S.MUTED, 22))
        self.name.setStyleSheet(f"font-size:17px; background:transparent; color:{S.TEXT if active else S.TEXT2};"
                                f"{'font-weight:600;' if active else ''}")
        if badge:
            self.badge.set({"tx": "TX", "rx": "RX"}.get(badge, "On"), badge if badge in ("tx", "rx") else "on")
            self.badge.show()
        else:
            self.badge.hide()


class AlertBanner(QWidget):
    dismissed = Signal()

    def __init__(self):
        super().__init__()
        self.setAttribute(Qt.WA_StyledBackground, True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(14, 10, 8, 10)
        ic = QLabel()
        ic.setPixmap(S.pixmap("alert", "white", 30))
        ic.setStyleSheet("background:transparent;")
        lay.addWidget(ic)
        lay.addSpacing(10)
        col = QVBoxLayout()
        col.setSpacing(2)
        self.title = QLabel()
        self.title.setWordWrap(True)
        self.title.setStyleSheet("background:transparent; color:white; font-size:17px; font-weight:700;")
        self.text = QLabel()
        self.text.setWordWrap(True)
        self.text.setStyleSheet("background:transparent; color:#F5D5D5; font-size:14px;")
        col.addWidget(self.title)
        col.addWidget(self.text)
        lay.addLayout(col, 1)
        b = QPushButton("Dismiss")
        b.setStyleSheet("background:transparent; color:white; font-weight:700; padding:8px 10px;")
        b.setCursor(Qt.PointingHandCursor)
        b.clicked.connect(self.dismissed.emit)
        lay.addWidget(b)
        self._alarm = False
        self._anim = QVariantAnimation(self, startValue=QColor(S.TX), endValue=QColor("#6E1010"),
                                       duration=450, loopCount=-1)
        self._anim.valueChanged.connect(self._paint_bg)
        self._key = None
        self.hide()

    def _paint_bg(self, c):
        self.setStyleSheet(f"AlertBanner{{background:{QColor(c).name()}; border-radius:12px;}}")

    def show_entry(self, e):
        if e is None:
            self._anim.stop()
            self._key = None
            self.hide()
            return
        key = (e.when, e.sender)
        if key == self._key:
            return
        self._key = key
        alarm = e.level == "alarm"
        self.title.setText(f"{'ALERT' if alarm else 'NOTICE'} from {e.sender}")
        when = time.strftime("%H:%M", time.localtime(e.when))
        where = f"{e.talkgroup} · {when}" if e.talkgroup else when
        self.text.setText(f"{e.text}\n{where}" if e.text else where)
        if alarm:
            self._anim.start()
        else:
            self._anim.stop()
            self._paint_bg(S.ACCENT_DARK)
        self.show()


class HistoryRow(QWidget):
    def __init__(self, e):
        super().__init__()
        self.setObjectName("card")
        self.setAttribute(Qt.WA_StyledBackground, True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        bar = QWidget()
        bar.setFixedWidth(4)
        color = {"alarm": S.TX, "notice": S.ACCENT}.get(e.level, S.OFFLINE)
        bar.setStyleSheet(f"background:{color}; border-top-left-radius:8px; border-bottom-left-radius:8px;")
        lay.addWidget(bar)
        col = QVBoxLayout()
        col.setContentsMargins(12, 8, 12, 8)
        col.setSpacing(2)
        tag = {"alarm": "\U0001F6A8 ", "notice": "\U0001F4E2 "}.get(e.level, "")
        who = f"You → {e.talkgroup}" if e.outgoing else (f"{e.sender} · {e.talkgroup}" if e.talkgroup else e.sender)
        self.meta = QLabel()
        self.meta.setStyleSheet(f"color:{S.MUTED}; font-size:12px;")
        self._prefix = tag + who
        self._when = e.when
        self.refresh()
        text = QLabel(e.text or "(alert)")
        text.setWordWrap(True)
        text.setTextInteractionFlags(Qt.TextSelectableByMouse)
        text.setStyleSheet(f"font-size:15px; color:{S.ALERT_TEXT if e.level == 'alarm' else S.TEXT};")
        col.addWidget(self.meta)
        col.addWidget(text)
        lay.addLayout(col, 1)

    def refresh(self):
        when = time.strftime("%H:%M", time.localtime(self._when))
        mins = int((time.time() - self._when) // 60)
        ago = "now" if mins < 1 else f"{mins} min ago" if mins < 60 else f"{mins // 60} h ago"
        self.meta.setText(f"{self._prefix} · {when} ({ago})")
