# Blizz4A Linux Launcher

Одно окно для пяти игр на ПК:

- **World of Warcraft 3.3.5a** — полный клиент (`src/build/bin/wowee`);
- **WoW Lite** — PSP-порт (`ambernic-port/build-host/wowee`);
- **Warcraft III** — OpenRealm (`warcraft3/open-realm/build/bin/openwarcraft3`);
- **Diablo** — DevilutionX (`devilutionx/build-host/devilutionx`);
- **Diablo II** — рекомпиляция (`d2recomp/build/d2recomp`).

## Установка

```sh
python3 -m pip install --user PyQt5
./install.sh          # ярлык в меню приложений
blizz4a-launcher
```

Или без установки: `./run.sh`.

Лаунчер сам находит бинарники в дереве проекта. Пути можно поменять в
«Настройках»: там же выбираются папки с данными (Data для WoW, `kiln-out` для
Lite, MPQ для WC3, `diablo_files` для Diablo II и папка с `DIABDAT.MPQ` для
Diablo). Настройки сохраняются в `~/.config/blizz4a-launcher/config.json`.

## Настройки и конвертеры

- «Настроить» на карточке игры открывает её настройки: для WoW Lite — сервер, порт, яркость и дальности; для WoW — яркость/гамма и качество; для WC3 — камера и интерфейс.
- «Настройки» внизу — пути и **подготовка данных**: WoW распаковывается `extract_assets.sh`, WoW Lite собирается Kiln. Прогресс и ошибки — в `~/.cache/blizz4a-launcher/convert-*.log`.
- «Стоп» на карточке/странице игры закрывает запущенный клиент.
- WoW Lite на ПК: WASD/стрелки — движение, X/Space — подтвердить, C/Backspace — назад, Z/V — Square/Triangle, Q/E — L/R, Enter — Start, Tab — Select, Esc — меню; правая кнопка мыши — камера, левая — подтвердить.

## Данные

Лаунчер не содержит игровых данных. Нужны ваши собственные клиенты:

- WoW: папка `Data` клиента 3.3.5a;
- WoW Lite: данные Kiln (`kiln-out`, рядом `wowee.cfg`);
- WC3: `War3.mpq`, `War3x.mpq` и патчи;
- Diablo: `DIABDAT.MPQ`;
- Diablo II: `d2data.mpq`, `d2exp.mpq` и остальные MPQ + `Game.exe`.

## Сборка игр (если бинарника нет)

```sh
# WoW (Vulkan, SDL3)
cd src && ./build.sh

# WoW Lite (x86-64)
cd ambernic-port && cmake -S . -B build-host -G Ninja -DWOWEE_HOST_DESKTOP=ON && cmake --build build-host -j8

# Warcraft III
cd warcraft3/open-realm && make -j8

# Diablo
cd devilutionx && cmake -S . -B build-host -DBUILD_TESTING=OFF -DDEVILUTIONX_SYSTEM_LIBSODIUM=OFF && cmake --build build-host -j8

# Diablo II
cd d2recomp && make -j8    # или cmake --build build
```
