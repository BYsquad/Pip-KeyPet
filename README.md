# Пип — питомец в брелоке

Пип живёт в круглом брелоке с экраном: смотрит на тебя, радуется, обижается, засыпает, просит погулять и поесть.
Ещё он показывает уведомления с iPhone, управляет музыкой, показывает бейдж и QR-визитку. В брелоке есть мини-игры.

*English below.*

Для Android 12 и новее есть [приложение Pip](android/README.md). APK, образ для обновления по Bluetooth
и комплект прошивки по USB доступны в [пререлизе 1.1.3-rc.12](https://github.com/BYsquad/Pip-KeyPet/releases/tag/v1.1.3-rc.12).
Настройка USB-шлюза и уведомлений описана в [руководстве веб-панели](docs/pwa-guide.md).
В новых сборках Android может передавать только изменения прошивки. [Как работают дельты и откат](docs/ble-ota.md).

## Что нужно

- **Брелок Waveshare ESP32-S3-Touch-AMOLED-1.75C** (продаётся на AliExpress, Amazon и у Waveshare).
- **Кабель USB-C**, который передаёт данные (не «только для зарядки»).
- **Компьютер** с Windows, macOS или Linux и браузер **Google Chrome** или **Microsoft Edge**.

## Как прошить своего Пипа (3 шага)

**Самый простой путь:** открой в Chrome или Edge **https://bysquad.github.io/Pip-KeyPet/**, подключи брелок
кабелем, установи Пипа как приложение и запусти со значка. Нажми «Подключить по USB», затем **«Прошивка»** → **«Прошить»**.
Веб-панель устанавливает C-прошивку.

Без интернета — так:

1. **Скачай Пипа.** На этой странице нажми зелёную кнопку **Code → Download ZIP** и распакуй архив.
2. **Открой панель.** В распакованной папке дважды щёлкни файл для своей системы:
   - Windows — **`Pip-Windows.bat`**
   - macOS — **`Pip-Mac.command`** (если Mac не даёт открыть: правый клик → «Открыть» → «Открыть»)
   - Linux — **`Pip-Linux.sh`**

   Запустится локальный сервер. Установи Пипа как приложение и запусти со значка.
3. **Прошей.** Подключи брелок кабелем, открой вкладку **«Прошивка»**, нажми **«Прошить»**
   и выбери в списке **USB JTAG/serial**. Через минуту Пип проснётся.

Дальше на вкладке **«Настройки»** впиши своё имя для бейджа и свои ссылки для QR, выбери, через сколько Пип будет
засыпать, и включи или выключи то, что нужно. Всё сохраняется в самом брелоке.

**iPhone:** Настройки → Bluetooth → Pip, затем подтверди код на брелоке верхней кнопкой. Разреши показывать
уведомления, когда iPhone спросит.

## Если что-то не так

- **Брелок не виден в списке.** Попробуй другой кабель или другой USB-порт. На Linux один раз выполни
  `sudo usermod -aG dialout $USER` и перезайди в систему.
- **Прошивка не начинается.** Зажми нижнюю кнопку брелока, коротко нажми верхнюю и отпусти нижнюю — брелок войдёт в
  режим прошивки. Нажми «Прошить» ещё раз.
- **Страница пишет, что браузер не подходит.** Открой её в Chrome или Edge: Safari и Firefox не умеют работать с USB.
- **Батарея быстро садится.** В настройках поставь «засыпать через 15–30 секунд»: экран и рисование лица — почти весь
  расход.

## Что умеет Пип

- **Характер:** около 45 эмоций; настроение складывается из еды, сна, игр, внимания и прогулок, времени суток и того,
  что с ним происходит. Гладь его, тряси, переворачивай экраном вниз, дуй на него, знакомь с людьми (нижняя кнопка).
- **Приложения:** часы, уход за Пипом, Quick QR, бейдж, таймер, секундомер, настройки, Bluetooth,
  уведомления, музыка, камера и диктофон.
- **Игры:** шарик, бесконечные крестики-нолики, шар-восьмёрка, монетка, кубик, лабиринт, фруктовая рулетка
  и колесо «Красное / чёрное». Коснитесь экрана или встряхните Пипа, чтобы запустить рулетку или колесо. Зелёный ноль выпадает с шансом 1 из 361.
- **Энергосбережение:** засыпает сам, просыпается от касания, кнопки, если взять в руку, и при уведомлении.
- **Приватность:** уведомления по умолчанию скрыты до открытия; коды, пароли и банки не хранятся вообще.

## Для разработчиков

`ui/` — переносимый C + LVGL 9.6, общий для трёх сборок: прошивки (ESP-IDF 6.1.1), симулятора в браузере и
консольного рекордера с проверками. Подробности — в [CLAUDE.md](CLAUDE.md).

```
git submodule update --init                                     # LVGL
cmake -S sim -B build -G Ninja && cmake --build build && python3 sim/check.py   # симулятор и проверки
emcmake cmake -S sim -B build-web -G Ninja && cmake --build build-web && python3 sim/serve.py   # веб-симулятор
idf.py -C firmware build                                       # сборка для ESP32-S3 в окружении ESP-IDF 6.1.1
firmware/flash.sh                                               # macOS: сборка, прошивка и лог
tools/release.sh                                                # прошивка для панели: docs/firmware/firmware.js
```

На Windows откройте PowerShell для ESP-IDF 6.1.1 из Espressif Installation Manager. На Linux и macOS активируйте
установленный ESP-IDF 6.1.1. Для прошивки из командной строки добавьте `-p COM3 flash` к `idf.py -C firmware`,
подставив порт своего брелока. Отчёт о миграции и аудите находится в [docs/audit-esp-idf-6.1.1.md](docs/audit-esp-idf-6.1.1.md).
Если в `firmware/sdkconfig` сохранились настройки прежней сборки, проверьте, что основная консоль выбрана как
USB Serial/JTAG, а Wi-Fi выключен в разделе **Pip-KeyPet**. При сборке с чистой конфигурацией действуют эти значения из `sdkconfig.defaults`.

Команды пересборки файла прошивки для панели в PowerShell ESP-IDF.

```powershell
$env:KEYPET_PUBLIC = '1'
idf.py -C firmware -B firmware/build-release build
if ($LASTEXITCODE -eq 0) { python tools/pack_firmware.py }
Remove-Item Env:KEYPET_PUBLIC
```

Исходники интерфейсов сайта и Android на Astryx находятся в `frontend/`. Для пересборки сайта с Node.js 22.13+ выполните
`npm ci` и `npm run build` из этого каталога. Готовая сборка для GitHub Pages находится в `docs/`. Gradle включает
интерфейс Android в APK.

---

## English

**Pip** is a pet living in a round keychain (Waveshare ESP32-S3-Touch-AMOLED-1.75C). Easiest: open
**https://bysquad.github.io/Pip-KeyPet/** in Chrome or Edge. Offline: download this
repository as a ZIP, unzip, double-click `Pip-Windows.bat`, `Pip-Mac.command` or `Pip-Linux.sh`, plug the keychain in
with a USB-C data cable, open **«Прошивка»** (Flash / update) and press **«Прошить»** (Flash), choosing
**USB JTAG/serial**. Chrome or Edge is required (Web Serial). Settings — your badge name, your QR links, sleep timer,
brightness, sounds and reactions — are on the **«Настройки»** (Settings) tab and are stored on the keychain.

## Лицензия / License

MIT — см. [LICENSE](LICENSE).

## Благодарности / Credits

[LVGL](https://lvgl.io) (MIT), [esptool-js](https://github.com/espressif/esptool-js) (Apache-2.0),
шрифты JetBrains Mono и IBM Plex Mono (SIL OFL), иконки [Font Awesome Free](https://fontawesome.com) (SIL OFL / CC BY 4.0).
