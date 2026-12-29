import {Journal} from './journal.mjs';
import {confirmAction} from './confirmation.jsx';
import {startDiagnostics} from './debug-runtime.jsx';
import {boardVersion} from './wire.jsx';

export const FEATS = [
  [0, 'Тряска', 'встряхнёшь — закружится голова'],
  [1, 'Подуть', 'подуешь в микрофон — зажмурится'],
  [2, 'Сон экраном вниз', 'положишь экраном вниз — уснёт и погасит экран'],
  [3, 'Звук', 'Пип пищит, мурчит и ворчит'],
  [4, 'Зарядка = еда', 'на зарядке радуется и наедается'],
  [6, 'Громкие звуки', 'хлопок рядом его пугает'],
];

export function startPanel(fields, progress) {
const pwa = window.PipPwa;
const $ = id => fields.get(id) ?? document.getElementById(id);
const debugPage = $('pip-page-dev');
let diagnostics;
function refreshDiagnostics() {
  if (debugPage.hidden || !document.body.classList.contains('linked')) return;
  diagnostics ??= startDiagnostics(debugPage, fields, sendSetting);
  diagnostics.refresh();
}

const serialAvailable = 'serial' in navigator;
$('usb').hidden = serialAvailable === false;
$('nobrowser').hidden = serialAvailable;
$('ble').hidden = !('bluetooth' in navigator);
$('fwinfo').textContent = 'Для прошивки подключите Пипа кабелем напрямую или через USB-шлюз.';
let fw;
async function loadFirmware() {
  if (fw) return fw;
  await new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = './firmware/firmware.js';
    script.onload = resolve;
    script.onerror = () => reject(new Error('Файл прошивки не найден'));
    document.head.append(script);
  });
  return fw = window.PIP_FIRMWARE;
}

/* ---------- the link: a USB serial port (Web Serial) or Bluetooth ---------- */
let port = null, reader = null, reading = null, ble = null, bleDevice = null, alive = 0, cfg = null;
let gatewayOnline = false, bridge = null, stopBridge = null, bridgeSession = null;
let generation = 0, selection = 0, timedOut = false, journal = null, journalTimer, retryConfig;
let saving = false, pendingSetting = false, checkpoint = null;
const dirty = new Set();
const names = ['first', 'last', 'org'];
const linkIds = i => ['ls' + i, 'lh' + i, 'lu' + i];
const profileFields = [...names, ...[0,1,2,3].flatMap(linkIds)];
function resetDevice() {
  generation++;
  bridgeSession = null;
  cfg = null;
  $('locksound-setting').hidden = true;
  alive = 0;
  timedOut = false;
  clearInterval(retryConfig);
  retryConfig = null;
  dirty.clear();
  profileFields.forEach(id => $(id).value = '');
  preview();
  $('ver').textContent = '—';
  $('mood').textContent = $('bat').textContent = '—';
  $('needlink').textContent = 'Дождитесь загрузки настроек.';
  profileWait?.reject(new Error('Устройство сменилось'));
  checkpoint?.reject(new Error('Устройство сменилось'));
  finishJournal();
  state('Запрашиваю настройки', false);
}
function requestConfig() {
  alive = Date.now();
  let attempts = 0;
  clearInterval(retryConfig);
  const request = () => {
    if (cfg || ++attempts > 4) {
      clearInterval(retryConfig);
      if (!cfg) state('Нет настроек, подключитесь повторно', false);
    } else send('config').catch(() => {});
  };
  retryConfig = setInterval(request, 1500);
  request();
}
let sendQueue = Promise.resolve(), profileWait = null;
const enc = new TextEncoder();
function send(c) {
  const p = port, g = ble, remote = bridge, epoch = generation, session = bridgeSession;
  const bytes = enc.encode(c + '\n');
  const sent = sendQueue.then(async () => {
    if (!cfg && c !== 'config') throw new Error('Дождитесь загрузки настроек');
    if (epoch !== generation) throw new Error('Устройство сменилось');
    if (p && p === port && p.writable) {
      const w = p.writable.getWriter();
      try { await w.write(bytes); } finally { w.releaseLock(); }
    } else if (g && g === ble) {
      for (let i = 0; i < bytes.length; i += 20) await g.writeValueWithResponse(bytes.subarray(i, i + 20));
    } else if (remote && remote === bridge && session) {
      await pwa.api('command', {command:c, session}, remote);
    } else throw new Error('Брелок отключён');
  });
  sendQueue = sent.catch(() => {});
  return sent;
}
function sendSetting(c) {
  if (c === 'hist') return startJournal('H');
  send(c).catch(e => state(e.message, !!(port || ble || bridge)));
}
function jsonLine(l) {
  try { return JSON.parse(l.slice(3)); } catch { return null; }
}
function onLine(l) {
  if (l === '@P saved') checkpoint?.resolve();
  if (l.startsWith('@E ')) {
    const error = new Error('Брелок отклонил запись (' + l.slice(3) + ')');
    checkpoint?.reject(error);
    if (l.startsWith('@E journal-')) finishJournal(error.message);
    else if (profileWait) profileWait.reject(error);
    else $('needlink').textContent = error.message;
    return;
  }
  if (/^@[JHB] /.test(l)) {
    if (!journal) return;
    try {
      if (journal.accept(l)) {
        const {kind, rows} = journal;
        finishJournal();
        if (kind === 'B') downloadBattery(rows);
        else {
          rows.forEach(row => diagnostics?.onLine(row));
          diagnostics?.onLine('@H end');
        }
      } else armJournal();
    } catch (error) { finishJournal(error.message); }
    return;
  }
  if (!debugPage.hidden) diagnostics?.onLine(l);
  if (l.startsWith('@S ')) {
    const s = jsonLine(l);
    if (!s || typeof s.m !== "string") return;
    alive = Date.now();
    if (timedOut && (port || ble)) {
      timedOut = false;
      if (!cfg) requestConfig();
      else {
        state(port ? 'По кабелю' : 'По Bluetooth', true);
        boardVersion.value = cfg.ver || '';
        send('config').catch(() => {});
      }
    }
    $('mood').textContent = s.m;
    $('bat').textContent = s.bat >= 0 ? `${s.bat}%${s.ch ? ' · заряжается' : ''}` : '—';
  } else if (l.startsWith('@C ')) {
    const next = jsonLine(l);
    if (!Array.isArray(next?.links) || !Array.isArray(next.feat)) return;
    cfg = next;
    clearInterval(retryConfig);
    if (!bridge) state(port ? 'По кабелю' : 'По Bluetooth', true);
    else if (gatewayOnline) state('USB-шлюз подключён', true);
    if (profileWait?.matches(next)) profileWait.resolve();
    fill();
  }
}
function armJournal() {
  clearTimeout(journalTimer);
  journalTimer = setTimeout(() => finishJournal('Выгрузка прервалась, повторите запрос'), 12000);
}
function finishJournal(error) {
  clearTimeout(journalTimer);
  if (error) {
    const label = $(journal?.kind === 'H' ? 'hinfo' : 'batState');
    if (label) { label.textContent = error; label.classList.add('show'); }
  }
  journal = null;
}
function startJournal(kind) {
  if (journal || saving || pendingSetting) return;
  const id = crypto.getRandomValues(new Uint32Array(1))[0] || 1;
  const current = journal = new Journal(kind, id);
  if (!cfg?.journal) return finishJournal('Для проверки журнала нужна прошивка 1.1.3-rc.9 или новее');
  armJournal();
  send((kind === 'B' ? 'bat ' : 'hist ') + id).catch(error => {
    if (journal === current) finishJournal(error.message);
  });
}
function downloadBattery(rows) {
  const csv = 'seq,uptime_s,mv,percent,charging,usb,eco,screen_lit_percent\n' + rows.map(row => {
    const [seq, up, mv, pct, fl, lit] = row.slice(3).split(' ').map(Number);
    return [seq, up, mv, pct, fl & 1, fl >> 1 & 1, fl >> 2 & 1, lit].join(',');
  }).join('\n') + '\n';
  const href = URL.createObjectURL(new Blob([csv], {type:'text/csv'}));
  const a = Object.assign(document.createElement('a'), {href, download:'pip-battery.csv'});
  try { a.click(); } finally { setTimeout(() => URL.revokeObjectURL(href), 1000); }
  $('batState').textContent = rows.length + ' строк, проверено';
  $('batState').classList.add('show');
}
async function readLoop(p) {
  const dec = new TextDecoder();
  let acc = '';
  try {
    while (port === p && p.readable) {
      const current = reader = p.readable.getReader();
      try {
        for (;;) {
          const {value, done} = await current.read();
          if (done) return;
          acc += dec.decode(value, {stream: true});
          let i;
          while ((i = acc.indexOf('\n')) >= 0) {
            const line = acc.slice(0, i).replace(/\r$/, '');
            acc = acc.slice(i + 1);
            onLine(line);
          }
          if (acc.length > 8192) acc = '';
        }
      } catch {
        acc = '';
        break;
      } finally {
        current.releaseLock();
        if (reader === current) reader = null;
      }
    }
  } finally {
    if (port === p) {
      port = null;
      await p.close().catch(() => {});
      resetDevice();
      state('USB отключён', false);
    }
  }
}
async function openPort(p, attempt = selection) {
  if (port) await closePort();
  resetDevice();
  await p.open({baudRate: 115200});
  if (attempt !== selection) { await p.close(); return; }
  port = p;
  try { await p.setSignals({dataTerminalReady: false, requestToSend: false}); } catch {}
  if (port !== p || selection !== attempt) { if (port === p) await closePort(); return; }
  reading = readLoop(p);
  requestConfig();
}
async function closePort() {
  if (!port) return null;
  const p = port;
  port = null;
  await reader?.cancel().catch(() => {});
  await reading;
  await sendQueue;
  await p.close();
  return p;
}
function state(text, on) {
  const joined = on && !document.body.classList.contains('linked');
  $('state').textContent = text;
  document.body.classList.toggle('linked', on);
  $('debug-tools').inert = !on;
  $('debug-offline').hidden = on;
  if (!on) boardVersion.value = '';
  if (joined) refreshDiagnostics();
}
function dropBridge() {
  stopBridge?.();
  stopBridge = null;
  bridge = null;
}
function startBridge(key) {
  dropBridge();
  resetDevice();
  bridge = key;
  stopBridge = pwa.poll(key, onLine, (connected, session, error) => {
    if (session && session !== bridgeSession) {
      resetDevice();
      bridgeSession = session;
    }
    gatewayOnline = connected;
    state(error?.message || (connected ? 'USB-шлюз подключён' : 'Шлюз ждёт Пипа'), connected && !!cfg);
    if (connected && !cfg && !retryConfig) requestConfig();
  }, () => !!(journal || profileWait || flashInProgress));
}
function disconnectBle() {
  const dev = bleDevice;
  bleDevice = ble = null;
  dev?.gatt.disconnect();
}
$('bridge-form').onsubmit = async event => {
  event.preventDefault();
  if (flashInProgress) return;
  const key = $('bridge-key').value.trim(), attempt = ++selection;
  try {
    await pwa.api('config', undefined, key);
    if (selection !== attempt) return;
    await closePort();
    if (selection !== attempt) return;
    disconnectBle();
    pwa.saveToken(key);
    $('bridge-key').value = '';
    startBridge(key);
  } catch (error) { if (selection === attempt) state(error.message, false); }
};
if (pwa.token()) {
  const key = pwa.token();
  pwa.api('config').then(() => { if (!selection) startBridge(key); })
    .catch(error => { if (!selection) state(error.message, false); });
}
for (const [id, action, success] of [
  ['push-enable', pwa.enablePush, 'Уведомления включены'],
  ['push-test', () => pwa.api('test', {}), 'Тест отправлен в очередь шлюза'],
  ['push-disable', pwa.disablePush, 'Уведомления выключены'],
]) {
  $(id).addEventListener('click', async () => {
    $(id).disabled = true;
    try {
      await action();
      $('push-status').textContent = success;
    } catch (error) { $('push-status').textContent = error.message; }
    finally { $(id).disabled = false; }
  });
}
$('usb').addEventListener('click', async () => {
  try {
    if (flashInProgress) return;
    const attempt = ++selection;
    const selected = await navigator.serial.requestPort({filters: [{usbVendorId: 0x303a}]});
    if (selection !== attempt) return;
    dropBridge();
    disconnectBle();
    await openPort(selected, attempt);
  }
  catch (e) { if (e.name !== 'NotFoundError') state('Не вышло: ' + e.message, false); }
});
$('ble').addEventListener('click', async () => {
  const SVC = '50495044-4247-4b45-5950-455400000001', RX = '50495044-4247-4b45-5950-455400000002', TX = '50495044-4247-4b45-5950-455400000003';
  if (flashInProgress) return;
  const attempt = ++selection;
  try {
    const dev = await navigator.bluetooth.requestDevice({filters: [{name: 'Pip'}], optionalServices: [SVC]});
    if (attempt !== selection) return;
    dropBridge();
    await closePort();
    if (attempt !== selection) return;
    disconnectBle();
    resetDevice();
    const epoch = generation;
    bleDevice = dev;
    const svc = await (await dev.gatt.connect()).getPrimaryService(SVC);
    const tx = await svc.getCharacteristic(TX);
    const rx = await svc.getCharacteristic(RX);
    if (epoch !== generation || bleDevice !== dev) return;
    let acc = '', overflow = false;
    const dec = new TextDecoder();
    tx.addEventListener('characteristicvaluechanged', e => {
      if (epoch !== generation || bleDevice !== dev) return;
      for (const char of dec.decode(e.target.value, {stream: true})) {
        if (char === '\n') {
          if (!overflow) onLine(acc.replace(/\r$/, ''));
          acc = '';
          overflow = false;
        } else if (acc.length >= 16384) overflow = true;
        else if (!overflow) acc += char;
      }
    });
    await tx.startNotifications();
    if (epoch !== generation || bleDevice !== dev) return;
    ble = rx;
    dev.addEventListener('gattserverdisconnected', () => {
      if (bleDevice !== dev || epoch !== generation) return;
      resetDevice();
      bleDevice = ble = null;
      if (!bridge && !port) state('Bluetooth отключился', false);
    });
    requestConfig();
  } catch (e) {
    if (attempt === selection && e.name !== 'NotFoundError') {
      disconnectBle();
      resetDevice();
      state('Bluetooth: ' + e.message, false);
    }
  }
});
setInterval(() => {
  if ((port || ble) && alive && !timedOut && !journal && Date.now() - alive > 4000) {
    timedOut = true;
    state('Жду ответа Пипа…', false);
  }
}, 1000);

const clean = s => s.replace(/[|\n\r]/g, ' ').trim();
const preview = () => {
  for (const id of ['first', 'last', 'org']) $('pv' + id[0].toUpperCase() + id.slice(1)).textContent = $(id).value || $(id).placeholder;
};
profileFields.forEach(id => $(id).oninput = () => {
  dirty.add(id);
  if (names.includes(id)) preview();
});
function fill() {
  for (const id of names) if (!dirty.has(id)) $(id).value = cfg[id];
  preview();
  cfg.links.slice(0,4).forEach((link, i) => linkIds(i).forEach((id, k) => {
    if (!dirty.has(id)) $(id).value = link[k];
  }));
  $('power').value = [15, 30, 60, 120, 300, 0].includes(cfg.power) ? cfg.power : 30;
  $('bright').value = cfg.bright;
  $('tapwake').checked = !!cfg.tapwake;
  $('locksound-setting').hidden = cfg.locksound === undefined;
  $('locksound').checked = !!cfg.locksound;
  $('eco').checked = !!cfg.eco;
  $('maxsave').checked = !!cfg.maxsave;
  $('theme').value = cfg.theme; $('privacy').value = cfg.privacy;
  for (const [f] of FEATS) $('f' + f).checked = !!cfg.feat[f];
  $('ver').textContent = cfg.ver || '—';
  boardVersion.value = cfg.ver || '';
  if (!pendingSetting && !$('needlink').textContent.startsWith('Не сохранено'))
    $('needlink').textContent = 'Дождитесь подтверждения записи от брелока.';
}
function readFields(ids, max) {
  return ids.map((id, i) => {
    const value = clean($(id).value);
    const label = $(id).getAttribute('aria-label') || $(id).placeholder;
    if (enc.encode(value).length > max[i]) throw new Error('Поле «' + label + '» длиннее ' + max[i] + ' байт');
    return value;
  });
}
async function saveProfile(command, matches, readBack = false) {
  const epoch = generation;
  if (!cfg || timedOut || (bridge && !gatewayOnline)) throw new Error('Дождитесь подключения и загрузки настроек');
  let timer;
  const reply = new Promise((resolve, reject) => {
    profileWait = {matches, resolve, reject};
    timer = setTimeout(() => reject(new Error('Брелок не подтвердил запись')), 5000);
  });
  try {
    await Promise.all([send(command).then(() => {
      if (readBack && epoch === generation) return send('config');
    }), reply]);
    if (epoch !== generation) throw new Error('Устройство сменилось');
  } finally {
    clearTimeout(timer);
    profileWait = null;
  }
}
async function save(label, action) {
  if (saving || pendingSetting || journal || !cfg || flashInProgress) return;
  saving = true;
  const buttons = [$('saveName'), $('saveLinks')];
  buttons.forEach(b => b.disabled = true);
  const out = $(label);
  out.classList.remove('show');
  try {
    await action();
    out.textContent = 'Сохранено';
    fill();
  } catch (e) {
    out.textContent = e.message;
  } finally {
    out.classList.add('show');
    saving = false;
    buttons.forEach(b => b.disabled = false);
  }
}
$('saveName').addEventListener('click', () => save('savedName', async () => {
  const values = readFields(names, [31, 31, 23]);
  const [first, last, org] = values;
  await saveProfile('name ' + [first, last, org].join('|'), c => c.first === first && c.last === last && c.org === org);
  names.forEach((id, k) => { if (clean($(id).value) === values[k]) dirty.delete(id); });
}));
$('saveLinks').addEventListener('click', () => save('savedLinks', async () => {
  const epoch = generation;
  const links = Array.from({length: 4}, (_, i) => readFields(linkIds(i), [19, 47, 199]));
  const saved = [];
  for (const [i, link] of links.entries()) {
    const matches = c => link.every((v, k) => c.links[i]?.[k] === v);
    if (epoch !== generation) throw new Error('Устройство сменилось');
    if (!matches(cfg)) {
      try {
        await saveProfile('link ' + i + ' ' + link.join('|'), matches);
        saved.push(i + 1);
      } catch (error) {
        if (epoch === generation) send('config').catch(() => {});
        throw new Error('Не подтверждена ссылка №' + (i + 1) + '. ' + error.message +
          (saved.length ? '. Записаны №' + saved.join(', ') : ''));
      }
    }
    linkIds(i).forEach((id, k) => { if (clean($(id).value) === link[k]) dirty.delete(id); });
  }
}));

function setting(id, command, read, toggle = false) {
  $(id).onchange = async ({target}) => {
    const note = $('needlink');
    if (!cfg || saving || pendingSetting || journal || flashInProgress) {
      if (cfg) fill();
      note.textContent = 'Подождите завершения текущей операции';
      return;
    }
    const value = Number(toggle ? target.checked : target.value);
    const previous = cfg;
    pendingSetting = true;
    note.textContent = 'Сохраняю…';
    try {
      if (read(cfg) === undefined) throw new Error('Обновите прошивку брелока');
      await saveProfile(command + ' ' + value, c => Number(read(c)) === value, true);
      note.textContent = 'Настройка сохранена';
    } catch (error) {
      if (cfg === previous) fill();
      note.textContent = 'Не сохранено. ' + error.message;
    } finally { pendingSetting = false; }
  };
}
for (const id of ['power', 'bright', 'tapwake', 'locksound', 'eco', 'maxsave', 'theme', 'privacy'])
  setting(id, id, c => c[id], ['tapwake', 'locksound', 'eco', 'maxsave'].includes(id));
for (const [f] of FEATS) setting('f' + f, 'feat ' + f, c => c.feat[f], true);

$('devOn').addEventListener('click', () => sendSetting('dev 1'));
$('batGet').addEventListener('click', () => startJournal('B'));
$('batClear').addEventListener('click', async () => {
  if (journal) return;
  const epoch = generation;
  if (await confirmAction('Очистить журнал батареи?', 'Все записи о заряде будут удалены с брелока.', 'Очистить')) {
    if (epoch === generation && cfg && !journal) sendSetting('bat clear');
  }
});
$('devOff').addEventListener('click', () => sendSetting('dev 0'));

/* ---------- flashing (esptool-js) ---------- */
let flashInProgress = false;
$('flash').addEventListener('click', () => flashRelease());
async function saveCheckpoint() {
  let timer;
  try {
    const saved = new Promise((resolve, reject) => {
      checkpoint = {resolve, reject};
      timer = setTimeout(() => reject(new Error('Пип не подтвердил сохранение')), 8000);
    });
    await Promise.all([send('checkpoint'), saved]);
  } finally { clearTimeout(timer); checkpoint = null; }
}
async function flashRelease(selected) {
  if (!bridge && !serialAvailable) {
    $('flashState').textContent = 'Подключите USB-шлюз.';
    return;
  }
  if (saving || pendingSetting || journal || flashInProgress) return;
  const requested = generation;
  if (!await confirmAction(selected ? 'Установить ' + selected.label + '?' : 'Обновить Пипа?', 'Оставьте брелок подключённым к USB до конца записи.', 'Прошить', 'primary')) return;
  const b64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0));
  if (flashInProgress || requested !== generation) return;
  ++selection;
  let transport;
  flashInProgress = true;
  $('flash').disabled = true;
  try {
    $('flashState').textContent = 'Готовлюсь...';
    if (bridge) {
      if (!bridgeSession) throw new Error('Дождитесь ответа шлюза');
      if (cfg?.journal) await saveCheckpoint();
      if (requested !== generation) throw new Error('Устройство сменилось');
      await pwa.api('flash', selected ? {confirm:true, session:bridgeSession, tag:selected.tag, asset:selected.asset} : {confirm:true, session:bridgeSession}, bridge);
      $('flashState').textContent = selected ? 'Шлюз загружает релиз и прошивает Пипа…' : 'Шлюз записывает прошивку. Не отключайте кабель.';
      progress.value = '20%';
      const until = Date.now() + 180000;
      while (Date.now() < until) {
        await new Promise(resolve => setTimeout(resolve, 1200));
        const result = await pwa.api('flash', undefined, bridge);
        if (result.running) continue;
        if (result.result !== 'ok') throw new Error(result.error || 'Шлюз не смог записать прошивку');
        progress.value = '100%';
        $('flashState').textContent = 'Готово. Пип перезагружается.';
        return;
      }
      throw new Error('Шлюз ещё не подтвердил запись');
    }
    if (!port) {
      const writablePort = await navigator.serial.requestPort({filters: [{usbVendorId: 0x303a}]});
      disconnectBle();
      await openPort(writablePort);
    }
    const targetPort = port;
    if (selected) $('flashState').textContent = 'Загружаю прошивку с GitHub…';
    const bundle = selected ? await pwa.api('release-firmware?' + new URLSearchParams({
      tag: selected.tag, asset: selected.asset,
    }), undefined, undefined, 45000) : await loadFirmware();
    if (!bundle?.parts?.length) throw new Error('Образ прошивки отсутствует');
    const {ESPLoader, Transport} = await import(/* @vite-ignore */ new URL('./vendor/esptool-0.7.1.js', location.href).href);
    /* ask Pip to show "Обновление" first: the screen keeps that frame while the chip is in the flasher.
       Firmware that is not Pip's (a factory one, an empty chip) never answers: then just go on after a few seconds. */
    $('flashState').textContent = 'Связываюсь с Пипом...';
    for (let t = 0; !cfg && t < 60; t++) await new Promise(r => setTimeout(r, 100));
    if (!targetPort || port !== targetPort) throw new Error('Устройство сменилось');
    if (!selected && !await confirmAction('Записать версию ' + bundle.version + '?',
      'Используется комплект панели, который мог сохраниться в кэше браузера.', 'Прошить', 'primary')) return;
    if (cfg?.journal) await saveCheckpoint();
    if (cfg) { await send('update'); await new Promise(r => setTimeout(r, 600)); }
    const p = await closePort();
    resetDevice();
    if (p !== targetPort) throw new Error('Устройство отключено');
    transport = new Transport(p, true);
    const loader = new ESPLoader({transport, baudrate: 921600, terminal: {clean() {}, writeLine() {}, write() {}}});
    $('flashState').textContent = 'Связываюсь с брелоком...';
    await loader.main();
    const total = bundle.parts.reduce((n, x) => n + x.data.length * 0.75, 0);
    let done = 0, last = 0;
    await loader.writeFlash({
      fileArray: bundle.parts.map(x => ({data: b64(x.data), address: x.address})),
      flashMode: 'keep', flashFreq: 'keep', flashSize: 'keep', eraseAll: false, compress: true,
      reportProgress: (i, written, size) => {
        if (written < last) done += last;
        last = written;
        progress.value = Math.min(100, (done + written) / total * 100) + '%';
        $('flashState').textContent = 'Прошиваю... не отключай кабель';
      },
    });
    /* esptool-js 0.6.1 'hard_reset' only lets RTS go, it never pulls it: the chip stayed in the flasher with the last
       frame on screen. Pull EN low with RTS (DTR low keeps GPIO0 high: a normal boot), then let go. */
    await transport.setDTR(false);
    await transport.setRTS(true);
    await new Promise(r => setTimeout(r, 150));
    await transport.setRTS(false);

    progress.value = '100%';
    $('flashState').textContent = 'Готово! Пип перезагружается. Через несколько секунд нажми «Подключить по USB», чтобы настроить его.';
    state('Не подключён', false);
  } catch (e) {
    $('flashState').textContent = 'Не получилось: ' + (e.message || e) + '. Загляни в «Не получается?» ниже.';
  } finally {
    if (transport) {
      try { await transport.disconnect(); }
      catch (error) { $('flashState').textContent += ' Ошибка закрытия USB. ' + error.message; }
    }
    flashInProgress = false;
    $('flash').disabled = false;
  }
}
return {refreshDiagnostics, flashRelease, openGame: id => send('open ' + id)};
}
