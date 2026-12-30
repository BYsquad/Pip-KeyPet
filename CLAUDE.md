# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

KeyPet: firmware for a Waveshare ESP32-S3-Touch-AMOLED-1.75C keychain (466×466 round AMOLED, CO5300 over QSPI,
CST9217 touch, QMI8658 accelerometer, AXP2101 power, ES8311 speaker, ES7210 mics, 8 MB PSRAM, 32 MB flash).
The character is **Pip** (white eyes, moods driven by a tamagotchi model), plus a menu of apps and an iPhone link
over BLE. The owner speaks Russian: UI text, commit messages and replies are in Russian.

## Three targets, one UI

`ui/` is portable C + LVGL 9.6 and is compiled unchanged into:
- **headless recorder** `pipsim` (sim/main.c) — deterministic runs to PNG/GIF/MP4, used for every visual check;
- **web simulator** (sim/wasm.c → sim/web, Emscripten) — interactive, on a 3D model of the keychain;
- **firmware** (firmware/main, ESP-IDF 6.1.1) — main.c is the board glue (display port, sensors, power, audio),
  ble.c the iPhone link, debug.c the debug link.

When adding a `ui/*.c` file, add it to both `sim/CMakeLists.txt` (`set(UI ...)`) and
`firmware/main/CMakeLists.txt` (`SRCS`). Fonts in `ui/fonts/font_*_*.c` are globbed: after adding one, re-run cmake
(`cmake build`, `cmake build-web`, `idf.py reconfigure`).

## Проверки прошивки и клиентов с rc.11

- Для новой платы сверить разметку и активный OTA-слот. Сохранить рабочий образ. Ошибки NVS требуют восстановления без автоматического стирания.
- `python tools/check_board.py COM3 --version 1.1.3-rc.12` проверяет USB, контрольные суммы и параллельный config без изменения настроек. Указать фактический порт. Ток покоя измерять отдельно без USB-хоста.
- Проверять ручной сон от батареи с отключённым USB. В статистике Пипа нажать «Сон», оставить брелок на 15 минут и разбудить тремя короткими касаниями. Отдельно проверить, что двух касаний и удержания пальца недостаточно.
- `node --test frontend/panel.test.mjs`, `python -m unittest discover -s tools`, `cargo test --locked --manifest-path android/native-ui/Cargo.toml`, из android выполнить `gradlew :app:testDebugUnitTest :app:assembleDebug`.
- Сначала дождаться @C. Один BLE-клиент панели на сеанс. Для bat и hist передать положительный номер запроса при journal=1. Принимать только совпадающие @J, проверять число строк и FNV-1a 32 по ASCII с LF. Старые команды без номера завершаются прежним end.
- Сеанс шлюза меняется при каждом открытии порта. Передавать session при опросе, командах и прошивке. Обновлять шлюз и PWA вместе. Справку синхронизировать в frontend/guide.jsx и android/native-ui/src/guide.json.

## Проверка автономности

- В ручном сне после завершения жеста и отпускания пальца проверьте два полных окна `perf` по USB. Ожидается `touch_reads=0`. Первое касание приходит по INT, отпускания и серию проверяем каждые 12 мс. Снова проверьте пробуждение от батареи через 15 минут. Сервисный тик LVGL 250 мс нужен для таймера.
- На неподвижном QR без звука проверьте `pm`. Блокировки `render`, `face`, `transfer` и I²S должны освобождаться между операциями. Сравните p95, пропуски TE и ошибки SPI. Микрофон нужен только на открытой мордочке без перекрывающего окна, при включённой реакции на шум или дуновение и без эко.
- Настройка `locksound 0|1` передаётся при наличии поля `locksound` в `@C`. Используется бит 2 байта `eco` записи `settings_v1`, размер 12 байт. Проверить чтение старой записи, сохранение после перезапуска, смену эко и «макс.». При `tapwake 1` новое уведомление не включает экран. Сигнал разрешён только при `locksound 1` и включённом звуке. Ручной сон и тихая синхронизация остаются беззвучными. В pipsim использовать `0:w1 0:l1 0:L2 0:z3 5:N1` с `--wav`.

- Сценарии и результаты описаны в [аудите питания](docs/power-audit-rc9.md). В симуляторе сравнить 35 секунд покоя, `0:E1 0:W0.6`, `0:E1 0:w1 0:W0.6` и `0:E2 0:W0.6`. Фиксировать `display`, `steps` и время до затемнения. В эко тряска на мордочке больше не сбрасывает таймер.
- На брелоке проверить «Настройки» → «Экономия» → «макс.». По USB сохранить и вернуть исходные настройки. Команда `maxsave 1` ограничивает яркость до 25% и тайм-аут до 10 с. `maxsave 0` возвращает выбранные яркость, тайм-аут, эко и способ пробуждения. В @S поле `level` показывает множитель яркости 100, 25 или 0. Для проверки `pm` после засыпания смотреть блокировки render, lit и обоих i2s_driver.
- При `stream=1` в @C Android может послать `stream 0` в фоне и `stream 1` при возврате. Пауза действует на @S только в текущем BLE-сеансе. Проверить config во время паузы и первый @S при возобновлении.
- На плате раздельно проверить обычный автосон, эко без телефона, эко с подключённым Android в фоне и ручной «Сон». Проверять расход без USB-хоста. Для сравнения оставить одинаковые яркость, тайм-аут и сценарий. Считать отдельно время с включённым экраном, средний ток и задержку пробуждения.
- При изменении частоты телеметрии учитывать тайм-аут панели в 4 секунды. Не останавливать ответы на команды, OTA и передачу событий телефона. Снижение числа отрисовок в симуляторе не даёт процента экономии батареи.

## Commands

```
cmake -S sim -B build -G Ninja && cmake --build build          # pipsim + face_test/voice_test/pet_test
python3 sim/check.py                                           # the smoke suite (must stay all "ok")
./build/pipsim --out out/x.png --secs 1.5 --events "0.05:H1 0.3:oqr 0.6:P"   # one scenario; events listed at the top of sim/main.c
emcmake cmake -S sim -B build-web -G Ninja && cmake --build build-web       # web sim -> sim/web/pip.{js,wasm}
python3 sim/serve.py                                           # web sim on :8466 (also .claude/launch.json "keypet-sim")

idf.py -C firmware build         # in an activated ESP-IDF 6.1.1 environment
firmware/flash.sh [secs]         # macOS: build + flash + log (finds /dev/cu.usbmodem* itself)
python firmware/serlog.py 20 [--reset]   # just the log (needs pyserial from the IDF environment)
tools/pipdebug.sh                 # debug page http://localhost:8765 (USB, or the page's Bluetooth button in Chrome)
```

- A single check is just a pipsim run: the last stdout line is `status: mood=… reaction=… screen=… theme=…`;
  `sim/check.py` is a list of such runs with asserts. Theme in events: `H1` Приборка (default), `H3` Диагностика.
- The debug server holds the USB port: stop it before `flash.sh`.
- Editing `firmware/sdkconfig.defaults` does nothing until `firmware/sdkconfig` is deleted (or edit both).
- Generators: `tools/fonts.sh` (theme fonts from assets/fonts), `tools/release.sh` (the public firmware for the panel:
  `docs/firmware/firmware.js`, built with `KEYPET_PUBLIC=1` in `firmware/build-release`).
- Public vs the owner's build: `private/` is gitignored; if `private/aitu_mark.c` exists the sim and firmware add it and
  define `KEYPET_AITU` (the AITU mark on the badge). Without it the badge draws Pip's eyes. Nothing personal goes in git:
  the badge name and QR links are `ui/profile.c` defaults, set per keychain from the panel and kept in NVS.

## The panel (what end users get)

`docs/index.html`: connect (Web Serial, VID 0x303A, or Web Bluetooth), settings (badge, QR links, sleep timer,
brightness, theme, features, notification privacy) and flashing with esptool-js (parts at their own addresses, so NVS -
pet, settings, bonds - survives). Works as a plain file (`Pip-Windows.bat` / `Pip-Mac.command` / `Pip-Linux.sh` open it
in Chrome/Edge) and from GitHub Pages. `docs/debug.html` is the developer page (USB/Bluetooth buttons, or served by
`tools/pipdebug.py`). Board commands for settings: `name first|last|org`, `link i service|handle|url`, `power s`,
`bright %`, `theme i`, `privacy i`, `feat i 0|1`, `eco 0|1`, `maxsave 0|1`, `tapwake 0|1`, `locksound 0|1`. Настройки хранятся в NVS. Ответ на `config` начинается с `@C`.
При выключенном экране задачи отпускают блокировки процессора, экрана и звука. Датчики опрашиваются раз в 50 мс в обычном сне, 100 мс в эко, 200 или 500 мс при пробуждении только касаниями. Касание вызывает прерывание. BLE использует modem sleep на основном кварце.
Light sleep isolates pins unless listed in `pm_keep_pins()`; with a USB host on the debug port it never light-sleeps.
`pm` dumps the sleep locks over USB Serial/JTAG. The console logs frame p50/p95, submitted pixels, SPI and TE
errors, UI lock wait/hold, minimum heap, largest DMA block and stack high-water marks.
Эко отключает наклон глаз и микрофоны. Во сне сохраняется активная связь с Android и окно переподключения. В максимальном и ручном сне BLE прекращает рекламу и разрывает соединения, кроме периода обновления.
`bat [clear]` dumps the minute-by-minute battery log (`@B`) using the journal at 192 KiB in `storage`.

## Architecture worth knowing before editing

**Pip** (`ui/pip.c`): moods are a table of eye shapes + behaviour (`moods[]`); every frame springs chase the
target shape, `face.c` rasterizes the two eyes. Base mood comes from `pet.c` (`pet_mood_why`, first match wins:
asleep → a rare card (stoned/pinkeye, ~once a month) → the body (battery) → an aftertaste of an event (won, lost,
fright, notification flood, sulking…) → a need under its line (near-equal needs take turns, a long spell shows the
urge's other face) → tired night → a situation (just woke, walking, charging) → the day's palette by valence, calmer
in the evening, weighted, never the same twice running). `pet_settle()` remembers what it showed (palette hysteresis,
how long an urge has held). Every threshold is a knob in `pet_tune`, named in `pet_knobs[]` (debug `set`, pipsim
`K<name>=<v>`). Reactions (`react()`) override it for seconds. Touch, IMU (`imu.c`: tilt, shake, face-down, upside
down, free fall, steps), mic (`mic.c`: dB, blowing; a bang in `pip.c`), battery, the phone (`pip_phone`, `pip_note`),
games (`pip_game`), `pip_seen()` and `pip_wake_up()` (power-on intro) feed it. `pip_feature()` switches inputs off.
Left alone for `pip_power()` seconds (default 30; touch, buttons, lifting him, notifications count) the screen dims, then sleeps; apps with `.awake` hold it on. Face down for 1 s the screen sleeps (`pip_display_on()`: main.c turns the panel off, pip.c stops drawing, pipsim
renders black and prints `display=0`); turning it over or any button wakes it (that press does nothing else).

**Shell** (`ui/shell.c`): Pip ⇄ menu ⇄ apps, side buttons (top = open, bottom = back/meet). `apps[]` in
`ui/apps.c`: the first `app_count` are the menu; apps with `.group` (the games) follow and are shown by the
list menu when their owner row ("games") is opened. An app gets `.imu` (accelerometer, g) and `.gyro` (deg/s,
QMI8658 on the board, event `g` in pipsim) while it is open. The maze's physics is plain C in `ui/maze.c`
(`maze_test` checks it). Menu styles: list wheel (Приборка/Диагностика), honeycomb and
carousel (themes hidden today). List rows are pre-rendered A8 masks at every size (rows_build/shrink) — never scale
text live, it costs ~45 ms a frame on the board.

**Themes** (`ui/theme.c`): `th->…` colours/fonts; `TH_TERMINAL` (Диагностика) draws with a cell kit
(`th_cells`, `th_header` with cursor, `th_plate`), the other themes must not show those terminal elements.
The chosen theme persists in NVS (main.c `theme_load/theme_keep`).

**iPhone** (`ui/phone.c` UI model ↔ `firmware/main/ble.c`, `sim/fakephone.c` in the sim): NimBLE peripheral
advertising as a HID keyboard "Pip"; ANCS notifications/calls, AMS music, CTS time, HID volume-up = camera shutter.
Three connections: the phone, the debug page (whoever writes the debug service within 4 s is the page) and a computer
(it bonds without ANCS/AMS; known computers' addresses are kept in NVS). The computer gets a second HID service,
appended last so the iPhone's cached handles stay valid: mouse + keyboard + media keys, but its report map holds the
keyboard only for the computer's connection (iOS hides its on-screen keyboard if it sees one). Remote app: top =
Page Down, bottom tap = Page Up, bottom held + tilt = wheel (`WHEEL_SIGN` assumes macOS natural scrolling), a finger
held + the gyroscope = pointer, a tap = click. The music app sends media keys to the computer when one is connected
(a tap switches to the iPhone). The bottom key's release reaches apps as `shell_button_up` (`.button_up`).
In the sim the computer is `fakephone.c` too (event `X0/1/2`, `B<s>` holds the bottom key; the status ends with
`host=… nexts=… prevs=… clicks=… mx=… my=… scroll=… media=…`).

**Board display port** (firmware/main/main.c): own LVGL port, DIRECT mode into one PSRAM frame buffer
(RGB565_SWAPPED), flush waits for the panel's TE pulse and streams a bounded rectangle in 8 KB DMA chunks at 80 MHz QSPI;
LVGL on core 0, the face renderer splits rows across both cores (hot loops in IRAM, `-O2`). Pip's canvas is drawn in
the panel's byte order (`face_t.swapped`), so LVGL copies it with a plain memcpy; pipsim's display is RGB565_SWAPPED
too, so the sim runs the same paths. In `face.c` keep libm (`sinf`, `atan2f`, `sqrtf`, `fminf`…) out of per-pixel code:
use `sin_fast`/`atan2_fast`/`sqrt_fast`/`mn`/`mx`.
The status log every 5 s prints fps, render ms, face ms, free internal/PSRAM and the worst frame of those 5 s with
what was on screen (`pip_frame_worst`; also `fw` in `@S`) — check it after visual changes.

**Debug link** (firmware/main/debug.c ↔ tools/pipdebug.*): `@S` JSON status each second, `@H` mood history
(a minute per row, a flash ring in the `storage` partition, survives reboots), text commands in
(`mood`, `react`, `need`, `urge`, `set`, `rare`, `game`, `feat`, `demo`, `hist`, `open`, `btn`…); the knobs go out as
`@K` lines then `@T`. A new branch of the tree needs its `why` text in tools/pipdebug.html and a check in sim/check.py.

## Board constraints that bite

- Internal RAM is the scarce one (~80 KB free); allocations ≥ 2 KB go to PSRAM automatically
  (`CONFIG_SPIRAM_MALLOC_ALWAYSINTERNAL=2048`). Never use `__thread` for buffers (it broke boot).
- No FPU divide/sqrt on the ESP32-S3: avoid them in per-pixel loops (see face.c, the dice rasterizer in apps.c).
- Big LVGL circles/transforms/opacity layers are slow; prefer pre-rendered images (cup, grid background, QR codes).
- Dark greys in RGB565 tint green; quantize channels to 5 bits (see the dice cup) or use multiples of 8.
- Measure on the board before claiming performance; the sim is not representative.

## Conventions

- Verify visually with pipsim renders (contact sheets via PIL) and keep `sim/check.py` green; extend it when
  adding reactions/apps (`app_ids` list).
- Commit messages in Russian, summary line + short bullet list.
- macOS `seq 1 0` counts down — careful in shell loops building event strings.

## Quick QR, переходы из справки и Android

- В профиле и протоколе остаются четыре личных ссылки. Сайт https://bysquad.github.io/Pip-KeyPet/ добавляется при показе после всех непустых адресов. Не меняйте регистр пути. После сборки симулятора запустите `./build/profile_test` для всех 16 комбинаций слотов.
- Общие инструкции находятся в `android/native-ui/src/guide.json`, формат ссылки — `[Название](qr)`. При добавлении цели проверьте `frontend/guide.jsx`, `frontend/site.jsx` и `RustPanel.kt`. Ссылка `#qr` открывает настройки сайта, `pip://open/qr` открывает профиль в Android. Переходы не должны выполнять команды устройства.
- Проверяйте Android в обычной вкладке и установленной PWA. Должна появляться только страница APK. При выпуске обновите запасную ссылку в AndroidDownload и проверьте её при недоступном API GitHub. После изменений собирайте сайт командой `npm run build` из frontend.

## Обновления Android и откат Пипа

- Для пререлиза rc.12 версии прошивки и панели равны `1.1.3-rc.12`, версия Android — `1.1-rc.12`, `versionCode` — 13. При следующем выпуске обновите также обе версии в запасной ссылке AndroidDownload и оба README.
- Перед публикацией сравните сертификат APK с предыдущим выпуском через `apksigner verify --print-certs`. Соберите прошивку с `KEYPET_PUBLIC=1`. Сверьте `keypet-c.bin` с `keypet.bin` внутри `keypet-c-usb.zip` и с образом приложения в `docs/firmware/firmware.js`. Адреса всех четырёх частей должны совпадать с `flash_args`.

- Проверяйте версии APK по имени Pip-Android-<версия>.apk, прошивки по тегу GitHub и полю ver из @C. Сравнивайте rc.9 и rc.10 как числа. При запуске сначала предлагайте приложение, затем при актуальном APK и известной версии брелока проверяйте прошивку.
- На главной предлагайте ближайший более ранний релиз прошивки. Перед записью проверяйте подключение и подтверждение пользователя. При отмене записи дождитесь ответа на текущий пакет, отправьте OTA_ABORT и проверьте otaErase в @C. Значение 1 означает очистку, 0 означает завершение, −1 означает ошибку. При отсутствии поля не подтверждайте удаление. После отправки OTA_FINISH отмена недоступна.
- На Android проверяйте отказ в разрешении на установку APK, возврат из настроек, отмену загрузки, потерю связи до записи и повторное подключение. После перезапуска Пипа сверяйте версию по @C.

## Дельты Bluetooth OTA

- Для обновления старых плат сохранять полный `keypet-c.bin` и команды 32–35. Патчи доступны при `otaFast=1`, совпадающем `otaBase` и размере GATT-записи от 77 байт. При отсутствии новой характеристики 13 передавать фрагменты с ответом по 11.
- `tools/release.sh` использует uv и detools 0.53.1. К релизу вместе с полным образом приложить все прямые и обратные `.delta` из выведенного каталога. Не смешивать файлы разных сборок. Проверить совпадение встроенного хеша базы и SHA-256 всего целевого файла. Порядок подготовки и испытаний описан в [протоколе OTA](docs/ble-ota.md).
- После изменения транспорта проверять обе стороны обновления, старый APK и старую плату, неудачный CRC блока, отсутствие PSRAM, отмену при приёме и записи, потерю ответа на завершение и версию после перезапуска. Время передачи и восстановления измерять отдельно на плате.
