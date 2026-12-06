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
    QSizePolicy, QGraphicsDropShadowEffect, QMessageBox, QDialog, QFormLayout,
    QDialogButtonBox, QSpinBox, QComboBox, QCheckBox,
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
    client: str = ""
    coming_soon: bool = False
    proc: object = None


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
        Game("sc2", "StarCraft II", "в разработке",
             "Поддержка StarCraft II появится в следующих сборках. Понадобится официальный клиент с Battle.net.",
             "S2", ("#1d3a5c", "#0b1524"), [], [], ["скоро", "карты SC2"], coming_soon=True),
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
        g.client = s.get("client") or ""
        if not g.client and g.key == "wow" and (PROJECT / "Data/common.MPQ").is_file():
            g.client = str(PROJECT / "Data")
        if not g.client and g.key == "lite" and (PROJECT / "Data").is_dir():
            g.client = str(PROJECT)
    return games, raw


def save_config(games: list[Game], raw: dict) -> None:
    raw["games"] = {g.key: {"binary": g.binary, "data": g.data, "client": g.client} for g in games}
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(raw, ensure_ascii=False, indent=2), encoding="utf-8")


def state_of(g: Game) -> tuple[str, str]:
    if g.coming_soon:
        return "в разработке", "#7aa7ff"
    if not g.binary or not Path(g.binary).is_file():
        return "не собрано", RED
    if g.key == "d1" and not (g.data and any(p.name.lower() == "diabdat.mpq" for p in Path(g.data).glob("*"))):
        return "нужны файлы", GOLD
    if g.key in ("wow", "lite", "wc3", "d2") and not g.data:
        return "нужна папка", GOLD
    return "готово", GREEN


def launch(g: Game) -> str:
    if g.coming_soon:
        return "StarCraft II — поддержка в разработке"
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
        cfgroot = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "blizz4a-launcher/wowee"
        cfgroot.mkdir(parents=True, exist_ok=True)
        env["WOWEE_CONFIG_ROOT"] = str(cfgroot)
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
            if cfg.is_file():
                v = _read_kv(cfg)
                v["netdialog"] = "0"   # the PSP network picker has no keyboard on the desktop
                _write_kv(cfg, v)
            # fsInit() takes the folder of argv[0] as the data root: run a
            # relative ./wowee from the data folder, not the absolute build path.
            link = data / "wowee"
            try:
                if not link.exists():
                    link.symlink_to(binary)
            except OSError:
                pass
            binary = link
            cwd = data
            env["WOWEE_SCALE"] = "4"       # 480x360 x4, downsampled to the window
            env["WOWEE_STRETCH"] = "0"     # native 480x272 (16:9); no picture stretching
        else:
            cwd = binary.parent
    elif g.key == "wc3":
        if data:
            args += ["-data", str(data)]
        # The user config may remember windowed mode or a 4:3 window; the
        # command line wins. Native fullscreen and stretch fill the monitor.
        args += ["+set", "vid_fullscreen", "1", "+set", "vid_native", "1",
                 "+set", "ui_canvas_policy", "2"]
    elif g.key == "d2":
        if data:
            args.append(str(data))
            cwd = data
    elif g.key == "d1":
        if data:
            args += ["--data-dir", str(data)]
            cwd = data
    try:
        program = "./wowee" if g.key == "lite" and data and Path(cwd) == data else str(binary)
        g.proc = subprocess.Popen([program, *args], cwd=str(cwd), env=env,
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

        self.detail = QLabel(); self.detail.setObjectName("tiny"); self.detail.setWordWrap(True)
        self.detail.setMinimumWidth(0); self.detail.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Preferred)
        lay.addWidget(self.detail)

        row = QHBoxLayout(); row.setSpacing(8)
        self.play = QPushButton("Играть"); self.play.setObjectName("playSmall")
        self.play.clicked.connect(self.do_play)
        row.addWidget(self.play)
        self.stop = QPushButton("Стоп"); self.stop.setObjectName("ghostSmall")
        self.stop.clicked.connect(self.do_stop)
        row.addWidget(self.stop)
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
        if self.game.coming_soon:
            self.detail.setText("Поддержка появится в следующих сборках. Нужен клиент StarCraft II с Battle.net.")
        else:
            self.detail.setText((self.game.binary or "бинарник не найден") + "\n" + (self.game.data or "папка данных не выбрана"))
        self.play.setEnabled(bool(self.game.binary) and not self.game.coming_soon)
        running = self.game.proc is not None and self.game.proc.poll() is None
        self.stop.setEnabled(running)
        self.play.setText("Запущено" if running else "Играть")

    def do_play(self):
        msg = launch(self.game)
        win = self.window()
        if hasattr(win, "toast"):
            win.toast(msg)
        self.refresh()

    def do_stop(self):
        if hasattr(self.window(), "stop_game"):
            self.window().stop_game(self.game)
        self.refresh()

    def edit(self):
        win = self.window()
        if hasattr(win, "edit_game"):
            win.edit_game(self.game)




def _read_kv(path: Path) -> dict:
    out = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                k, v = line.split("=", 1)
                out[k.strip()] = v.strip()
    return out


def _write_kv(path: Path, values: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines() if path.is_file() else []
    seen = set()
    out = []
    for line in lines:
        if "=" in line and not line.lstrip().startswith("#"):
            k = line.split("=", 1)[0].strip()
            if k in values:
                out.append(f"{k}={values[k]}")
                seen.add(k)
                continue
        out.append(line)
    for k, v in values.items():
        if k not in seen:
            out.append(f"{k}={v}")
    path.write_text("\n".join(out) + "\n", encoding="utf-8")


class GameSettings(QDialog):
    """The phone launcher's per-game settings, on the desktop: server, picture, camera."""
    def __init__(self, parent, game: Game):
        super().__init__(parent)
        self.game = game
        self.setWindowTitle("Настройки — " + game.name)
        self.resize(520, 560)
        outer = QVBoxLayout(self)
        form = QFormLayout()
        self.widgets = {}
        self.cfg_path = None

        if game.key == "lite":
            root = Path(game.data) if game.data else PROJECT / "kiln-out"
            self.cfg_path = root / "wowee.cfg"
            if not self.cfg_path.is_file():
                tpl = PROJECT / "android-combo/psp/wowee.cfg"
                if tpl.is_file():
                    self.cfg_path.parent.mkdir(parents=True, exist_ok=True)
                    self.cfg_path.write_bytes(tpl.read_bytes())
            v = _read_kv(self.cfg_path)
            self._line(form, "server", "Сервер (realmlist)", v.get("server", ""))
            self._line(form, "port", "Порт", v.get("port", "3724"))
            self._spin(form, "brightness", "Яркость, %", 50, 150, v.get("brightness", "115"))
            self._spin(form, "m2view", "Объекты и деревья, ярд", 100, 800, v.get("m2view", "800"))
            self._spin(form, "npcview", "NPC, ярд", 50, 800, v.get("npcview", "800"))
            self._spin(form, "playerview", "Игроки, ярд", 30, 800, v.get("playerview", "800"))
            self._spin(form, "sharpdist", "Чёткая земля, ярд", 30, 800, v.get("sharpdist", "800"))
            self._combo(form, "framecap", "Кадры", ["30", "60"], v.get("framecap", "60"))
            for key, text in (("classicfog", "Классический туман"), ("weather", "Погода"),
                              ("particles", "Частицы и эффекты"), ("ffxglow", "Свечение"),
                              ("minimappoi", "Метки заданий на миникарте")):
                self._check(form, key, text, v.get(key, "0" if key == "classicfog" else "1"))
        elif game.key == "wow":
            cfgroot = Path(os.environ.get("WOWEE_CONFIG_ROOT",
                            Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "blizz4a-launcher/wowee"))
            self.cfg_path = cfgroot / "settings.cfg"
            v = _read_kv(self.cfg_path)
            self._spin(form, "brightness", "Яркость / гамма (50 = оригинал)", 0, 100, v.get("brightness", "60"))
            self._spin(form, "view_distance", "Дальность прорисовки, ярд", 400, 2400, v.get("view_distance", "700"))
            self._spin(form, "environment_detail", "Детализация, %", 50, 150, v.get("environment_detail", "100"))
            self._spin(form, "particle_density", "Частицы, %", 10, 100, v.get("particle_density", "50"))
            self._spin(form, "ground_clutter_density", "Трава, %", 0, 100, v.get("ground_clutter_density", "0"))
            self._combo(form, "texture_filtering", "Фильтрация", ["Билинейная", "Трилинейная", "Aniso 4x", "Aniso 8x", "Aniso 16x"], v.get("texture_filtering", "2"))
            for key, text in (("shadows", "Тени"), ("water_refraction", "Отражения в воде"),
                              ("normal_mapping", "Рельефные текстуры"), ("weather_detail", "Погода"),
                              ("vsync", "Вертикальная синхронизация")):
                self._check(form, key, text, v.get(key, "0" if key in ("shadows", "water_refraction", "normal_mapping") else "1"))
        elif game.key == "wc3":
            cfgroot = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local/share")) / "warcraft-3"
            self.cfg_path = cfgroot / "config.cfg"
            v = _read_kv(self.cfg_path) if self.cfg_path.is_file() else {}
            self._spin(form, "wc3_camera_default_distance", "Приближение по умолчанию", 700, 3000, v.get("wc3_camera_default_distance", "1200"))
            self._spin(form, "wc3_camera_max_distance", "Максимальный зум", 3000, 7000, v.get("wc3_camera_max_distance", "5000"))
            self._combo(form, "ui_canvas_policy", "Интерфейс", ["Авто", "Растянуть", "Широкий", "4:3 по центру"], v.get("ui_canvas_policy", "2"))
        else:
            note = QLabel("У этой игры нет отдельных настроек в лаунчере. Графика и управление — в самой игре.")
            note.setWordWrap(True); note.setObjectName("body")
            outer.addWidget(note)

        if self.cfg_path is not None:
            scroll = QScrollArea(); scroll.setWidgetResizable(True); scroll.setFrameShape(QFrame.NoFrame)
            holder = QWidget(); holder.setLayout(form); scroll.setWidget(holder)
            outer.addWidget(scroll, 1)
        else:
            outer.addStretch(1)

        box = QDialogButtonBox(QDialogButtonBox.Save | QDialogButtonBox.Cancel)
        box.accepted.connect(self.save); box.rejected.connect(self.reject)
        outer.addWidget(box)

    def _line(self, form, key, label, value):
        w = QLineEdit(str(value)); form.addRow(label, w); self.widgets[key] = w
    def _spin(self, form, key, label, lo, hi, value):
        w = QSpinBox(); w.setRange(lo, hi); w.setValue(int(float(value))); form.addRow(label, w); self.widgets[key] = w
    def _combo(self, form, key, label, values, value):
        w = QComboBox(); w.addItems(values)
        text = str(value)
        if text in values:
            w.setCurrentIndex(values.index(text))
        else:
            try: w.setCurrentIndex(int(float(value)))
            except Exception: pass
        form.addRow(label, w); self.widgets[key] = w
    def _check(self, form, key, label, value):
        w = QCheckBox(); w.setChecked(str(value) not in ("0", "false", "False", "")); form.addRow(label, w); self.widgets[key] = w

    def save(self):
        if self.cfg_path is None:
            self.accept(); return
        values = {}
        for key, w in self.widgets.items():
            if isinstance(w, QLineEdit): values[key] = w.text().strip()
            elif isinstance(w, QSpinBox): values[key] = str(w.value())
            elif isinstance(w, QCheckBox): values[key] = "1" if w.isChecked() else "0"
            elif isinstance(w, QComboBox):
                values[key] = w.currentText() if key == "framecap" else str(w.currentIndex())
        if self.game.key == "lite":
            values.update({"graphicspreset": "4", "adaptive30": "0", "npcmax": "64", "cfgver": "1",
                           "spellfx": values.get("particles", "1")})
        _write_kv(self.cfg_path, values)
        self.accept()


class GameDetail(QWidget):
    """A full page for one game, shown when its name is clicked in the sidebar."""
    def __init__(self, game: Game, parent=None):
        super().__init__(parent)
        self.game = game
        outer = QVBoxLayout(self); outer.setContentsMargins(28, 22, 28, 26); outer.setSpacing(14)
        back = QPushButton("←  Библиотека"); back.setObjectName("ghostSmall")
        back.setFixedWidth(150)
        back.clicked.connect(lambda: self.window()._activate(0))
        outer.addWidget(back, 0, Qt.AlignLeft)

        hero = QFrame(); hero.setObjectName("hero")
        hero.setStyleSheet("QFrame#hero{background:qlineargradient(x1:0,y1:0,x2:1,y2:1,stop:0 %s,stop:1 %s);"
                           "border:1px solid #2a3040;border-radius:16px;}" % game.colors)
        hl = QVBoxLayout(hero); hl.setContentsMargins(28, 24, 28, 24); hl.setSpacing(6)
        mark = QLabel(game.initial); mark.setObjectName("heroMark")
        hl.addWidget(mark)
        title = QLabel(game.name); title.setObjectName("heroTitle"); hl.addWidget(title)
        sub = QLabel(game.subtitle); sub.setObjectName("heroSub"); hl.addWidget(sub)
        hl.addSpacing(10)
        status, color = state_of(game)
        chip = QLabel(status.upper()); chip.setObjectName("chip")
        chip.setStyleSheet("color:%s;background:rgba(0,0,0,0.25);border:1px solid %s;"
                           "border-radius:9px;padding:4px 9px;font-size:10px;font-weight:700;" % (color, color))
        hl.addWidget(chip, 0, Qt.AlignLeft)
        outer.addWidget(hero)

        info = QFrame(); info.setObjectName("card")
        il = QVBoxLayout(info); il.setContentsMargins(18, 16, 18, 16); il.setSpacing(6)
        if game.coming_soon:
            note = QLabel("Поддержка StarCraft II появится в следующих сборках. Понадобится официальный клиент "
                          "StarCraft II с Battle.net (он бесплатный).")
            note.setObjectName("body"); note.setWordWrap(True); il.addWidget(note)
        else:
            b = QLabel("Бинарник: " + (game.binary or "не найден")); b.setObjectName("tiny")
            b.setWordWrap(True); b.setTextInteractionFlags(Qt.TextSelectableByMouse); il.addWidget(b)
            d = QLabel("Данные: " + (game.data or "папка не выбрана")); d.setObjectName("tiny")
            d.setWordWrap(True); d.setTextInteractionFlags(Qt.TextSelectableByMouse); il.addWidget(d)
        outer.addWidget(info)

        if game.key == "lite":
            ctl = QLabel("ПК-управление: WASD/стрелки — движение, X/Space — подтвердить, C/Backspace — назад, "
                         "Z/V — Square/Triangle, Q/E — L/R, Enter — Start, Tab — Select, Esc — меню; "
                         "правая кнопка мыши — камера, левая — подтвердить.")
            ctl.setObjectName("tiny"); ctl.setWordWrap(True); outer.addWidget(ctl)

        row = QHBoxLayout(); row.setSpacing(8)
        self.play = QPushButton("Играть"); self.play.setObjectName("playSmall")
        self.play.clicked.connect(self.do_play)
        row.addWidget(self.play)
        self.stop = QPushButton("Стоп"); self.stop.setObjectName("ghostSmall")
        self.stop.clicked.connect(self.do_stop)
        row.addWidget(self.stop)
        edit = QPushButton("Настроить"); edit.setObjectName("ghostSmall")
        edit.clicked.connect(lambda: self.window().edit_game(game))
        row.addWidget(edit)
        if game.key in ("wow", "lite"):
            prep = QPushButton("Подготовить данные"); prep.setObjectName("ghostSmall")
            prep.clicked.connect(lambda: self.window().run_converter(game))
            row.addWidget(prep)
        row.addStretch(1)
        outer.addLayout(row)
        outer.addStretch(1)

    def do_play(self):
        msg = launch(self.game)
        if hasattr(self.window(), "toast"):
            self.window().toast(msg)
        self.refresh()

    def do_stop(self):
        if hasattr(self.window(), "stop_game"):
            self.window().stop_game(self.game)
        self.refresh()

    def refresh(self):
        running = self.game.proc is not None and self.game.proc.poll() is None
        self.play.setEnabled(bool(self.game.binary) and not self.game.coming_soon)
        self.play.setText("Запущено" if running else "Играть")
        self.stop.setEnabled(running)


class Launcher(QMainWindow):
    def __init__(self):
        super().__init__()
        self.games, self.raw = load_config()
        self.cards: dict[str, Card] = {}
        self.settings_edits: dict[tuple[str, str], QLineEdit] = {}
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
        self.details: dict[str, GameDetail] = {}
        for g in self.games:
            d = GameDetail(g); self.details[g.key] = d; self.pages.addWidget(d)

        self.status = QLabel("Готово")
        self.status.setObjectName("footer")
        self.status.setContentsMargins(24, 0, 24, 10)
        shell_lay.addWidget(self.status)

        self.setStyleSheet(STYLE)
        self._activate(0)
        self.tick = QTimer(self); self.tick.timeout.connect(self._tick); self.tick.start(1000)
        self.convert_proc = None; self.convert_game = None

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
        labels = ["Библиотека", "WoW", "WoW Lite", "Warcraft III", "Diablo", "Diablo II", "StarCraft II", "Настройки"]
        for i, text in enumerate(labels):
            b = QPushButton(text); b.setObjectName("nav"); b.setCheckable(True)
            b.clicked.connect(lambda _=False, idx=i: self._activate(idx))
            lay.addWidget(b); self.nav_buttons.append(b)
        lay.addStretch(1)
        note = QLabel("Данные игр не входят\nв лаунчер.")
        note.setObjectName("sideNote"); lay.addWidget(note)
        return side

    def _activate(self, idx: int):
        # 0 library, 1..6 games, 7 settings; stack: 0 home, 1 settings, 2.. details
        if idx == 0:
            page = 0
        elif idx == 7:
            page = 1
        else:
            page = 1 + idx
        self.pages.setCurrentIndex(page)
        for i, b in enumerate(self.nav_buttons):
            b.setChecked(i == idx)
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
            attrs = [("Бинарник", "binary"), ("Данные", "data")]
            if g.key in ("wow", "lite"):
                attrs.append(("Клиент", "client"))
            for label, attr in attrs:
                row = QHBoxLayout(); row.setSpacing(8)
                lab = QLabel(label); lab.setObjectName("tiny"); lab.setFixedWidth(74)
                row.addWidget(lab)
                edit = QLineEdit(getattr(g, attr)); edit.setObjectName("path")
                edit.textChanged.connect(lambda text, g=g, attr=attr: setattr(g, attr, text))
                self.settings_edits[(g.key, attr)] = edit
                row.addWidget(edit, 1)
                btn = QPushButton("…"); btn.setObjectName("ghostSmall"); btn.setFixedWidth(38)
                btn.clicked.connect(lambda _=False, g=g, attr=attr: self._pick(g, attr))
                row.addWidget(btn)
                bl.addLayout(row)
            lay.addWidget(box)

        conv = QFrame(); conv.setObjectName("card")
        cl = QVBoxLayout(conv); cl.setContentsMargins(16, 14, 16, 14); cl.setSpacing(7)
        ct = QLabel("Подготовка данных (конвертация)"); ct.setObjectName("cardTitle"); cl.addWidget(ct)
        cn = QLabel("WoW: распаковать клиент в формат движка. WoW Lite: собрать данные Kiln для PSP-порта. "
                    "Warcraft III, Diablo и Diablo II читают MPQ напрямую — конвертация не нужна.")
        cn.setObjectName("tiny"); cn.setWordWrap(True); cl.addWidget(cn)
        for g, label in ((self.games[0], "WoW: папка Data клиента"), (self.games[1], "WoW Lite: папка клиента (Wow.exe + Data)")):
            r = QHBoxLayout(); r.setSpacing(8)
            lab = QLabel(label); lab.setObjectName("tiny"); lab.setFixedWidth(230); r.addWidget(lab)
            e = QLineEdit(g.client); e.setObjectName("path")
            e.textChanged.connect(lambda text, g=g: setattr(g, "client", text))
            self.settings_edits[(g.key, "client")] = e
            r.addWidget(e, 1)
            b = QPushButton("…"); b.setObjectName("ghostSmall"); b.setFixedWidth(38)
            b.clicked.connect(lambda _=False, g=g: self._pick(g, "client"))
            r.addWidget(b)
            go = QPushButton("Конвертировать"); go.setObjectName("ghostSmall")
            go.clicked.connect(lambda _=False, g=g: self.run_converter(g))
            r.addWidget(go)
            cl.addLayout(r)
        lay.addWidget(conv)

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
        for g in self.games:
            for attr in ("binary", "data"):
                w = self.settings_edits.get((g.key, attr))
                if w is not None:
                    w.setText(getattr(g, attr))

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

    def _tick(self):
        for c in self.cards.values():
            c.refresh()
        for d in getattr(self, "details", {}).values():
            d.refresh()
        if self.convert_proc is not None and self.convert_proc.poll() is not None:
            rc = self.convert_proc.returncode
            name = self.convert_game.name if self.convert_game else "данные"
            self.convert_proc = None; self.convert_game = None
            self.toast(("Конвертация завершена: " if rc == 0 else "Конвертация с ошибкой: ") + name + f" (код {rc})")

    def stop_game(self, g: Game):
        p = g.proc
        if p is not None and p.poll() is None:
            p.terminate()
            try:
                p.wait(timeout=4)
            except Exception:
                p.kill()
            self.toast(f"{g.name}: закрыто")
        g.proc = None

    def edit_game(self, g: Game):
        dlg = GameSettings(self, g)
        if dlg.exec_() == dlg.Accepted:
            save_config(self.games, self.raw)
            self.toast(f"Настройки {g.name} сохранены")

    def run_converter(self, g: Game):
        if self.convert_proc is not None and self.convert_proc.poll() is None:
            self.toast("Конвертация уже идёт")
            return
        logdir = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "blizz4a-launcher"
        logdir.mkdir(parents=True, exist_ok=True)
        log = open(logdir / ("convert-" + g.key + ".log"), "wb")
        try:
            if g.key == "wow":
                if not g.client or not Path(g.client).is_dir():
                    self.toast("Укажите папку Data клиента WoW"); log.close(); return
                cmd = ["bash", str(PROJECT / "src/extract_assets.sh"), g.client]
                cwd = PROJECT / "src"
            elif g.key == "lite":
                if not g.client or not Path(g.client).is_dir():
                    self.toast("Укажите папку клиента WoW (с Wow.exe и Data)"); log.close(); return
                cmd = ["python3", str(PROJECT / "kiln/kiln.py"), "--game", g.client, "--out", g.data,
                       "--locales", "none", "--fast-models", "--tools", str(PROJECT / "kiln/build"),
                       "--jobs", "4", "--json"]
                cwd = PROJECT / "kiln"
            else:
                self.toast("Этой игре конвертация не нужна"); log.close(); return
            self.convert_proc = subprocess.Popen(cmd, cwd=str(cwd), stdout=log, stderr=subprocess.STDOUT,
                                                 start_new_session=True)
            self.convert_game = g
            self.toast(f"Конвертация запущена: {g.name}. Лог: {log.name}")
        except Exception as e:
            self.toast("Не удалось запустить конвертацию: " + str(e))
        finally:
            log.close()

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
QLabel#heroMark {{ font-size: 68px; font-weight: 900; color: rgba(255,255,255,0.14); }}
QLabel#heroTitle {{ font-size: 34px; font-weight: 800; }}
QLabel#heroSub {{ color: #d8d1c2; font-size: 14px; }}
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
