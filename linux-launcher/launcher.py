#!/usr/bin/env python3
"""Blizz4A Linux Launcher — one desktop window for WoW, WoW Lite, WC3, Diablo and Diablo II."""
from __future__ import annotations

import json
import os
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path

from PyQt5.QtCore import Qt, QTimer, QPoint, QSize
from PyQt5.QtGui import QColor, QFont, QLinearGradient, QPainter, QBrush, QPixmap, QIcon
from PyQt5.QtWidgets import (
    QApplication, QMainWindow, QWidget, QLabel, QPushButton, QVBoxLayout, QHBoxLayout,
    QStackedWidget, QFrame, QFileDialog, QLineEdit, QGridLayout, QScrollArea,
    QSizePolicy, QGraphicsDropShadowEffect, QMessageBox,
)

PROJECT = Path(__file__).resolve().parent.parent
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "blizz4a-launcher" / "config.json"
GOLD = "#d8ab57"
GOLD_DIM = "#8f6f34"
BG = "#0b0d12"
PANEL = "#12151d"
PANEL2 = "#181c26"
TEXT = "#e8e2d6"
MUTED = "#928c7f"
GREEN = "#64c78a"
RED = "#d96b6b"


@dataclass
class Game:
    key: str
    name: str
    subtitle: str
    blurb: str
    initial: str
    colors: tuple[str, str]
    binary_candidates: list[Path]
    data_candidates: list[Path]
    chips: list[str] = field(default_factory=list)
    binary: str = ""
    data: str = ""


def default_games() -> list[Game]:
    return [
        Game("wow", "World of Warcraft", "3.3.5a · полная версия",
             "Полный клиент на Vulkan: Азерот, подземелья, аддоны и офлайн-сервер прямо на ПК.",
             "W", ("#24365c", "#101b33"),
             [PROJECT / "src/build/bin/wowee", PROJECT / "src/build-clang/wowee", PROJECT / "src/build/wowee"],
             [PROJECT / "src/Data", Path.home() / ".local/share/wowee/Data"],
             ["Vulkan", "аддоны", "офлайн"]),
        Game("lite", "WoW Lite", "PSP-порт · лёгкая версия",
             "Тот же мир на лёгком движке: 60 FPS на слабом железе, данные из Kiln.",
             "L", ("#1f5046", "#0d2723"),
             [PROJECT / "ambernic-port/build-host/wowee", PROJECT / "ambernic-port/build/wowee"],
             [PROJECT / "kiln-out", Path.home() / "wowee"],
             ["60 FPS", "PSP-порт", "Kiln"]),
        Game("wc3", "Warcraft III", "Reign of Chaos · The Frozen Throne",
             "OpenRealm: кампании, кастомные карты и DotA на родном движке WarCraft III.",
             "III", ("#5a2d2a", "#261111"),
             [PROJECT / "warcraft3/open-realm/build/bin/openwarcraft3"],
             [PROJECT / "warcraft3/warcraft3_mpq", PROJECT / "warcraft3"],
             ["кампании", "карты", "DotA"]),
        Game("d1", "Diablo", "DevilutionX · первая часть",
             "Ад и Тристрам в открытом порте DevilutionX: оригинальная игра без эмулятора.",
             "I", ("#4a2030", "#1c0b12"),
             [PROJECT / "devilutionx/build-host/devilutionx", PROJECT / "devilutionx/build/devilutionx"],
             [PROJECT / "diablo_files", Path.home() / ".local/share/diasurgical/devilution"],
             ["DevilutionX", "кооп", "моды"]),
        Game("d2", "Diablo II", "Lord of Destruction · рекомпиляция",
             "Diablo II через рекомпиляцию: оригинальные данные, мышь и клавиатура, без эмулятора.",
             "II", ("#3b2447", "#170d1d"),
             [PROJECT / "d2recomp/build/d2recomp"],
             [PROJECT / "diablo_files"],
             ["LoD", "рекомпиляция", "моды"]),
    ]


def load_config() -> tuple[list[Game], dict]:
    games = default_games()
    raw = {}
    if CONFIG.is_file():
        try:
            raw = json.loads(CONFIG.read_text(encoding="utf-8"))
        except Exception:
            raw = {}
    saved = raw.get("games", {})
    for g in games:
        s = saved.get(g.key, {})
        g.binary = s.get("binary") or next((str(p) for p in g.binary_candidates if p.is_file()), "")
        g.data = s.get("data") or next((str(p) for p in g.data_candidates if p.is_dir()), "")
    return games, raw


def save_config(games: list[Game], raw: dict) -> None:
    raw["games"] = {g.key: {"binary": g.binary, "data": g.data} for g in games}
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(raw, ensure_ascii=False, indent=2), encoding="utf-8")


def state_of(g: Game) -> tuple[str, str]:
    if not g.binary or not Path(g.binary).is_file():
        return "не собрано", RED
    if g.key == "d1" and not (g.data and any(p.name.lower() == "diabdat.mpq" for p in Path(g.data).glob("*"))):
        return "нужны файлы", GOLD
    if g.key in ("wow", "lite", "wc3", "d2") and not g.data:
        return "нужна папка", GOLD
    return "готово", GREEN


def launch(g: Game) -> str:
    if not g.binary or not Path(g.binary).is_file():
        return "Бинарник не найден. Укажите путь в настройках."
    binary = Path(g.binary)
    env = os.environ.copy()
    args: list[str] = []
    cwd = binary.parent
    data = Path(g.data) if g.data else None
    if g.key == "wow":
        if data:
            env["WOW_DATA_PATH"] = str(data)
    elif g.key == "lite":
        if data:
            env["WOWEE_PSP_ROOT"] = str(data)
            env.setdefault("WOWEE_MS0", str(data / "ms0"))
            (data / "ms0").mkdir(parents=True, exist_ok=True)
            cfg = data / "wowee.cfg"
            if not cfg.is_file():
                template = PROJECT / "android-combo/psp/wowee.cfg"
                if template.is_file():
                    cfg.write_bytes(template.read_bytes())
        cwd = binary.parent
    elif g.key == "wc3":
        if data:
            args += ["-data", str(data)]
    elif g.key == "d2":
        if data:
            args.append(str(data))
            cwd = data
    elif g.key == "d1":
        if data:
            args += ["--data-dir", str(data)]
            cwd = data
    try:
        subprocess.Popen([str(binary), *args], cwd=str(cwd), env=env,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         start_new_session=True)
        return f"Запуск: {g.name}"
    except Exception as e:
        return f"Не удалось запустить: {e}"


class Card(QFrame):
    def __init__(self, game: Game, parent=None):
        super().__init__(parent)
        self.game = game
        self.setObjectName("card")
        self.setStyleSheet("QFrame#card{background:%s;border:1px solid #232838;border-radius:14px;}" % PANEL)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(18, 18, 18, 16)
        lay.setSpacing(10)

        top = QHBoxLayout()
        badge = QLabel(game.initial)
        badge.setFixedSize(46, 46)
        badge.setAlignment(Qt.AlignCenter)
        badge.setStyleSheet(
            "background:qlineargradient(x1:0,y1:0,x2:1,y2:1,stop:0 %s,stop:1 %s);"
            "color:#f7efdc;border-radius:12px;font-size:18px;font-weight:800;" % game.colors)
        top.addWidget(badge)
        names = QVBoxLayout()
        names.setSpacing(1)
        title = QLabel(game.name); title.setObjectName("cardTitle")
        sub = QLabel(game.subtitle); sub.setObjectName("muted")
        names.addWidget(title); names.addWidget(sub)
        top.addLayout(names, 1)
        self.state = QLabel(); self.state.setObjectName("chip")
        top.addWidget(self.state)
        lay.addLayout(top)

        desc = QLabel(game.blurb); desc.setWordWrap(True); desc.setObjectName("body")
        lay.addWidget(desc)

        self.detail = QLabel(); self.detail.setObjectName("tiny"); self.detail.setWordWrap(True)
        self.detail.setMinimumWidth(0); self.detail.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Preferred)
        lay.addWidget(self.detail)

        row = QHBoxLayout(); row.setSpacing(8)
        self.play = QPushButton("Играть"); self.play.setObjectName("playSmall")
        self.play.clicked.connect(self.do_play)
        row.addWidget(self.play)
        edit = QPushButton("Настроить"); edit.setObjectName("ghostSmall")
        edit.clicked.connect(self.edit)
        row.addWidget(edit)
        lay.addLayout(row)

        self.refresh()

    def refresh(self):
        status, color = state_of(self.game)
        self.state.setText(status.upper())
        self.state.setStyleSheet("color:%s;background:rgba(255,255,255,0.04);border:1px solid %s;"
                                 "border-radius:9px;padding:3px 8px;font-size:10px;font-weight:700;" % (color, color))
        self.detail.setText((self.game.binary or "бинарник не найден") + "\n" + (self.game.data or "папка данных не выбрана"))
        self.play.setEnabled(bool(self.game.binary))

    def do_play(self):
        msg = launch(self.game)
        win = self.window()
        if hasattr(win, "toast"):
            win.toast(msg)

    def edit(self):
        win = self.window()
        if hasattr(win, "edit_game"):
            win.edit_game(self.game)


class Launcher(QMainWindow):
    def __init__(self):
        super().__init__()
        self.games, self.raw = load_config()
        self.cards: dict[str, Card] = {}
        self.setWindowTitle("Blizz4A")
        self.setMinimumSize(1060, 660)
        self.resize(1240, 760)
        self.setWindowFlag(Qt.FramelessWindowHint)
        self.setAttribute(Qt.WA_TranslucentBackground)
        self._drag: QPoint | None = None

        root = QWidget(); root.setObjectName("root")
        self.setCentralWidget(root)
        outer = QVBoxLayout(root); outer.setContentsMargins(0, 0, 0, 0); outer.setSpacing(0)

        shell = QFrame(); shell.setObjectName("shell")
        outer.addWidget(shell)
        shell_lay = QVBoxLayout(shell); shell_lay.setContentsMargins(0, 0, 0, 0); shell_lay.setSpacing(0)

        shell_lay.addWidget(self._titlebar())
        body = QHBoxLayout(); body.setContentsMargins(0, 0, 0, 0); body.setSpacing(0)
        shell_lay.addLayout(body, 1)
        body.addWidget(self._sidebar(), 0)

        self.pages = QStackedWidget(); self.pages.setObjectName("pages")
        body.addWidget(self.pages, 1)

        self.home = self._home_page()
        self.pages.addWidget(self.home)
        self.settings = self._settings_page()
        self.pages.addWidget(self.settings)

        self.status = QLabel("Готово")
        self.status.setObjectName("footer")
        self.status.setContentsMargins(24, 0, 24, 10)
        shell_lay.addWidget(self.status)

        self.setStyleSheet(STYLE)
        self._activate(0)

    # ---------------------------------------------------------------- chrome
    def _titlebar(self) -> QWidget:
        bar = QFrame(); bar.setObjectName("titlebar"); bar.setFixedHeight(52)
        lay = QHBoxLayout(bar); lay.setContentsMargins(20, 0, 12, 0); lay.setSpacing(10)
        dot = QLabel("◆"); dot.setObjectName("logoDot")
        lay.addWidget(dot)
        name = QLabel("BLIZZ4A"); name.setObjectName("brand")
        lay.addWidget(name)
        ver = QLabel("LINUX  ·  1.0"); ver.setObjectName("brandSub")
        lay.addWidget(ver)
        lay.addStretch(1)
        minbtn = QPushButton("—"); minbtn.setObjectName("winbtn"); minbtn.clicked.connect(self.showMinimized)
        close = QPushButton("✕"); close.setObjectName("winbtnClose"); close.clicked.connect(self.close)
        lay.addWidget(minbtn); lay.addWidget(close)
        bar.mousePressEvent = self._press
        bar.mouseMoveEvent = self._move
        bar.mouseReleaseEvent = self._release
        return bar

    def _press(self, e):
        if e.button() == Qt.LeftButton:
            self._drag = e.globalPos() - self.frameGeometry().topLeft()

    def _move(self, e):
        if self._drag is not None and e.buttons() & Qt.LeftButton:
            self.move(e.globalPos() - self._drag)

    def _release(self, e):
        self._drag = None

    def _sidebar(self) -> QWidget:
        side = QFrame(); side.setObjectName("sidebar"); side.setFixedWidth(232)
        lay = QVBoxLayout(side); lay.setContentsMargins(16, 20, 16, 18); lay.setSpacing(6)
        logo = QLabel("B4A"); logo.setObjectName("logo")
        logo.setAlignment(Qt.AlignCenter); logo.setFixedSize(54, 54)
        lay.addWidget(logo, 0, Qt.AlignLeft)
        tag = QLabel("ЛАУНЧЕР ИГР"); tag.setObjectName("sideTag")
        lay.addWidget(tag)
        lay.addSpacing(18)

        self.nav_buttons: list[QPushButton] = []
        labels = [("WoW", 0), ("WoW Lite", 0), ("Warcraft III", 0), ("Diablo", 0), ("Diablo II", 0), ("Настройки", 1)]
        for i, (text, page) in enumerate(labels):
            b = QPushButton(text); b.setObjectName("nav"); b.setCheckable(True)
            b.clicked.connect(lambda _=False, idx=i: self._activate(idx))
            lay.addWidget(b); self.nav_buttons.append(b)
        lay.addStretch(1)
        note = QLabel("Данные игр не входят\nв лаунчер.")
        note.setObjectName("sideNote"); lay.addWidget(note)
        return side

    def _activate(self, idx: int):
        page = 1 if idx == 5 else 0
        self.pages.setCurrentIndex(page)
        for i, b in enumerate(self.nav_buttons):
            b.setChecked(i == idx)
        if page == 0 and idx < 5:
            card = list(self.cards.values())[idx]
            card.play.setFocus()
        self.current = idx

    # ---------------------------------------------------------------- home
    def _home_page(self) -> QWidget:
        scroll = QScrollArea(); scroll.setWidgetResizable(True); scroll.setFrameShape(QFrame.NoFrame)
        scroll.setObjectName("scroll"); scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        inner = QWidget(); inner.setObjectName("pageInner")
        lay = QVBoxLayout(inner); lay.setContentsMargins(28, 24, 28, 26); lay.setSpacing(16)
        head = QHBoxLayout()
        h = QLabel("Библиотека"); h.setObjectName("h1"); head.addWidget(h)
        head.addStretch(1)
        self.hint = QLabel("Выберите игру и нажмите «Играть»"); self.hint.setObjectName("muted")
        head.addWidget(self.hint)
        lay.addLayout(head)

        grid = QGridLayout(); grid.setHorizontalSpacing(14); grid.setVerticalSpacing(14)
        for i, g in enumerate(self.games):
            c = Card(g); self.cards[g.key] = c
            grid.addWidget(c, i // 2, i % 2)
        lay.addLayout(grid)
        lay.addStretch(1)
        scroll.setWidget(inner)
        return scroll

    # ---------------------------------------------------------------- settings
    def _settings_page(self) -> QWidget:
        scroll = QScrollArea(); scroll.setWidgetResizable(True); scroll.setFrameShape(QFrame.NoFrame)
        scroll.setObjectName("scroll"); scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        inner = QWidget(); inner.setObjectName("pageInner")
        lay = QVBoxLayout(inner); lay.setContentsMargins(28, 24, 28, 26); lay.setSpacing(14)
        h = QLabel("Настройки"); h.setObjectName("h1"); lay.addWidget(h)
        sub = QLabel("Пути к бинарникам и папкам с данными. Всё сохраняется автоматически.")
        sub.setObjectName("muted"); lay.addWidget(sub)

        for g in self.games:
            box = QFrame(); box.setObjectName("card")
            bl = QVBoxLayout(box); bl.setContentsMargins(16, 14, 16, 14); bl.setSpacing(7)
            t = QLabel(g.name); t.setObjectName("cardTitle"); bl.addWidget(t)
            for label, attr in (("Бинарник", "binary"), ("Данные", "data")):
                row = QHBoxLayout(); row.setSpacing(8)
                lab = QLabel(label); lab.setObjectName("tiny"); lab.setFixedWidth(74)
                row.addWidget(lab)
                edit = QLineEdit(getattr(g, attr)); edit.setObjectName("path")
                edit.textChanged.connect(lambda text, g=g, attr=attr: setattr(g, attr, text))
                row.addWidget(edit, 1)
                btn = QPushButton("…"); btn.setObjectName("ghostSmall"); btn.setFixedWidth(38)
                btn.clicked.connect(lambda _=False, g=g, attr=attr: self._pick(g, attr))
                row.addWidget(btn)
                bl.addLayout(row)
            lay.addWidget(box)

        row = QHBoxLayout()
        save = QPushButton("Сохранить"); save.setObjectName("playSmall")
        save.clicked.connect(self._save)
        row.addWidget(save)
        reset = QPushButton("Сбросить пути"); reset.setObjectName("ghostSmall")
        reset.clicked.connect(self._reset)
        row.addWidget(reset)
        row.addStretch(1)
        lay.addLayout(row)
        lay.addStretch(1)
        scroll.setWidget(inner)
        return scroll

    def _pick(self, g: Game, attr: str):
        if attr == "binary":
            path, _ = QFileDialog.getOpenFileName(self, "Выберите бинарник", g.binary or str(PROJECT))
        else:
            path = QFileDialog.getExistingDirectory(self, "Выберите папку данных", g.data or str(PROJECT))
        if path:
            setattr(g, attr, path)
            self._save()
            self._reload_settings()
            for c in self.cards.values():
                c.refresh()

    def _reload_settings(self):
        # Rebuild the settings page so the line edits show the new values.
        old = self.settings
        self.settings = self._settings_page()
        self.pages.insertWidget(1, self.settings)
        self.pages.removeWidget(old)
        old.deleteLater()

    def _save(self):
        save_config(self.games, self.raw)
        for c in self.cards.values():
            c.refresh()
        self.toast("Сохранено")

    def _reset(self):
        for g, d in zip(self.games, default_games()):
            g.binary = next((str(p) for p in d.binary_candidates if p.is_file()), "")
            g.data = next((str(p) for p in d.data_candidates if p.is_dir()), "")
        self._save()
        self._reload_settings()

    def edit_game(self, g: Game):
        self._activate(5)
        self.toast(f"Укажите пути для {g.name}")

    def toast(self, text: str):
        self.status.setText(text)
        QTimer.singleShot(6000, lambda: self.status.setText("Готово"))


STYLE = f"""
* {{ font-family: 'Inter', 'Segoe UI', 'Noto Sans', sans-serif; color: {TEXT}; }}
QWidget#root {{ background: transparent; }}
QFrame#shell {{ background: {BG}; border: 1px solid #262b38; border-radius: 16px; }}
QFrame#titlebar {{ background: #0e1118; border-top-left-radius: 16px; border-top-right-radius: 16px; }}
QLabel#logoDot {{ color: {GOLD}; font-size: 18px; }}
QLabel#brand {{ font-size: 15px; font-weight: 800; letter-spacing: 2px; }}
QLabel#brandSub {{ color: {MUTED}; font-size: 10px; letter-spacing: 1px; }}
QPushButton#winbtn, QPushButton#winbtnClose {{ background: transparent; border: none; color: {MUTED};
    font-size: 14px; width: 32px; height: 28px; border-radius: 6px; }}
QPushButton#winbtn:hover {{ background: #1b2030; color: {TEXT}; }}
QPushButton#winbtnClose:hover {{ background: #3a1c22; color: #ffb4b4; }}
QFrame#sidebar {{ background: #0e1118; border-right: 1px solid #202533;
    border-bottom-left-radius: 16px; }}
QLabel#logo {{ background: qlineargradient(x1:0,y1:0,x2:1,y2:1,stop:0 {GOLD}, stop:1 #8b5e1f);
    color: #1b1306; border-radius: 15px; font-size: 18px; font-weight: 900; }}
QLabel#sideTag {{ color: {MUTED}; font-size: 9px; letter-spacing: 2px; margin-top: 6px; }}
QLabel#sideNote {{ color: #5e5a51; font-size: 10px; line-height: 1.4; }}
QPushButton#nav {{ text-align: left; padding: 10px 12px; border: none; border-radius: 9px;
    color: {MUTED}; font-size: 13px; background: transparent; }}
QPushButton#nav:hover {{ background: #171c28; color: {TEXT}; }}
QPushButton#nav:checked {{ background: #1c2230; color: {GOLD}; font-weight: 700;
    border-left: 3px solid {GOLD}; padding-left: 9px; }}
QLabel#h1 {{ font-size: 26px; font-weight: 800; letter-spacing: -0.5px; }}
QLabel#muted {{ color: {MUTED}; font-size: 12px; }}
QLabel#body {{ color: #b9b3a6; font-size: 12px; line-height: 1.45; }}
QLabel#tiny {{ color: #7d786c; font-size: 10px; }}
QLabel#chip {{ font-size: 10px; font-weight: 700; }}
QLabel#cardTitle {{ font-size: 15px; font-weight: 700; }}
QPushButton#playSmall {{ background: qlineargradient(x1:0,y1:0,x2:1,y2:0,stop:0 {GOLD}, stop:1 #b8873a);
    color: #171006; border: none; border-radius: 9px; padding: 8px 18px; font-weight: 800; font-size: 12px; }}
QPushButton#playSmall:hover {{ background: #e6bd6b; }}
QPushButton#playSmall:disabled {{ background: #2a2e39; color: #6f6a5f; }}
QPushButton#ghostSmall {{ background: #1a1f2b; color: {TEXT}; border: 1px solid #2a3040;
    border-radius: 9px; padding: 8px 14px; font-size: 12px; }}
QPushButton#ghostSmall:hover {{ border-color: {GOLD_DIM}; color: {GOLD}; }}
QLineEdit#path {{ background: #0d1017; border: 1px solid #262c3a; border-radius: 8px;
    padding: 7px 10px; color: #cfc8b8; font-size: 11px; }}
QLineEdit#path:focus {{ border-color: {GOLD_DIM}; }}
QLabel#footer {{ color: #6f6a5f; font-size: 10px; }}
QScrollArea#scroll {{ background: transparent; border: none; }}
QWidget#pageInner {{ background: transparent; }}
QScrollBar:vertical {{ background: transparent; width: 8px; margin: 4px; }}
QScrollBar::handle:vertical {{ background: #2a3040; border-radius: 4px; min-height: 30px; }}
QScrollBar::add-line, QScrollBar::sub-line {{ height: 0; }}
QToolTip {{ background: #141924; color: {TEXT}; border: 1px solid #2a3040; }}
"""


def main():
    app = QApplication(sys.argv)
    app.setApplicationName("Blizz4A Launcher")
    win = Launcher()
    win.show()
    sys.exit(app.exec_())


if __name__ == "__main__":
    main()
