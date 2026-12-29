import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import {Journal} from './journal.mjs';

const read = file => readFileSync(new URL(file, import.meta.url), 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));
function panel(overrides = {}) {
  const elements = new Map(), intervals = new Map();
  let time = 10000, linked = false;
  function el(id) {
    if (!elements.has(id)) elements.set(id, {
      hidden: true, textContent: '', value: '', getAttribute() { return id; },
      addEventListener(type, cb) { this[type] = cb; },
      classList: {add() {}, remove() {}},
    });
    return elements.get(id);
  }
  const sent = [];
  const ctx = {
    Journal, TextEncoder, TextDecoder, atob, URL, URLSearchParams, location:{href:"https://test/app/"}, window: {PipPwa:{token: () => ''}},
    navigator: {}, boardVersion: {}, Date: {now: () => time},
    document: {getElementById: el, body: {classList: {
      contains: () => linked, toggle: (_, value) => { linked = value; },
    }}},
    setInterval(fn, ms) { intervals.set(ms, fn); return ms; },
    clearInterval(ms) { intervals.delete(ms); }, setTimeout, clearTimeout,
    device: {writeValueWithResponse: async data => sent.push(new TextDecoder().decode(data))},
  };
  Object.assign(ctx, overrides);
  const src = read('panel-runtime.js')
    .replace(/await import\(.*\.href\)/, 'fakeLoader').replace(/^import .*$/gm, '').replaceAll('export ', '')
    .replace('return {refreshDiagnostics,', 'ble = device; return {onLine, resetDevice, refreshDiagnostics,');
  vm.runInNewContext(src + ';this.panel = startPanel(new Map(), {})', ctx);
  const config = '@C ' + JSON.stringify({first:'Иван', links:Array(4).fill(['a','b','c']), bright:50, feat:[]});
  ctx.panel.onLine(config);
  return {el, config, sent, ...ctx.panel, linked: () => linked, timeout() { time += 5000; intervals.get(1000)(); }};
}

test('черновики переживают @C и сбрасываются при смене устройства', () => {
  const p = panel();
  for (const id of ['first', 'lu0']) {
    p.el(id).value = 'Новое';
    p.el(id).oninput();
    p.onLine(p.config);
    assert.equal(p.el(id).value, 'Новое');
  }
  p.resetDevice();
  assert.equal(p.el('first').value, '');
  assert.equal(p.linked(), false);
});
test('ошибка NVS не подтверждается последующим снимком', async () => {
  const p = panel(), target = p.el('bright');
  target.value = 90;
  const wait = target.onchange({target});
  await flush();
  assert.deepEqual(p.sent, ['bright 90\n', 'config\n']);
  p.onLine('@E settings-storage');
  p.onLine(p.config);
  await wait;
  assert.match(p.el('needlink').textContent, /Не сохранено/);
  assert.equal(target.value, 50);
});
test('максимальная экономия требует поддержки в @C и подтверждения от Пипа', async () => {
  const p = panel();
  const target = p.el('maxsave');
  target.checked = true;
  await target.onchange({target});
  assert.deepEqual(p.sent, []);
  assert.equal(target.checked, false);
  const cfg = JSON.parse(p.config.slice(3));
  p.onLine('@C ' + JSON.stringify({...cfg, maxsave:0, eco:1}));
  target.checked = true;
  const saved = target.onchange({target});
  await flush();
  assert.deepEqual(p.sent, ['maxsave 1\n', 'config\n']);
  p.onLine('@C ' + JSON.stringify({...cfg, maxsave:1, eco:1}));
  await saved;
  assert.equal(target.checked, true);
  assert.equal(p.el('eco').checked, true);
  assert.equal(p.el('bright').value, 50);
});
test('звук при блокировке доступен по @C и не меняет режим пробуждения', async () => {
  const p = panel();
  const target = p.el('locksound');
  const row = p.el('locksound-setting');
  assert.equal(row.hidden, true);
  target.checked = true;
  await target.onchange({target});
  assert.deepEqual(p.sent, []);
  const cfg = {...JSON.parse(p.config.slice(3)), tapwake:1, locksound:0};
  p.onLine('@C ' + JSON.stringify(cfg));
  assert.equal(row.hidden, false);
  for (const value of [1, 0]) {
    target.checked = !!value;
    const saved = target.onchange({target});
    await flush();
    assert.deepEqual(p.sent.splice(0), ['locksound ' + value + '\n', 'config\n']);
    p.onLine('@C ' + JSON.stringify({...cfg, locksound:value}));
    await saved;
    assert.equal(target.checked, !!value);
    assert.equal(p.el('tapwake').checked, true);
  }
  p.resetDevice();
  assert.equal(row.hidden, true);
});
test('после паузы телеметрия восстанавливает подключение', () => {
  const p = panel();
  p.onLine('@S {"m":"x"}');
  p.timeout();
  assert.equal(p.linked(), false);
  p.onLine('@S {"m":"y"}');
  assert.equal(p.linked(), true);
});
test('нельзя принять пропущенные строки, чужую сессию или неверную сумму', () => {
  const j = new Journal('B', 8);
  assert.throws(() => j.accept('@J B 9 2'));
  j.accept('@J B 8 2');
  j.accept('@B 1 1 3900 40 0 0');
  assert.throws(() => j.accept('@J B 8 end 0'));
  assert.throws(() => j.accept('@B 3 2 3900 40 0 0'));
  j.accept('@B 2 2 3900 40 0 0');
  assert.throws(() => j.accept('@J B 8 end 0'));
  assert.equal(j.accept('@J B 8 end ' + j.hash), true);
});
test('отказ второй ссылки оставляет черновик и сообщает о первой', async () => {
  const p = panel();
  for (const id of ['lu0','lu1']) {
    p.el(id).value = 'новое';
    p.el(id).oninput();
  }
  const saving = p.el('saveLinks').click();
  await flush();
  const cfg = JSON.parse(p.config.slice(3));
  cfg.links[0][2] = 'новое';
  p.onLine('@C ' + JSON.stringify(cfg));
  await flush();
  p.onLine('@E profile-storage');
  await saving;
  assert.match(p.el('savedLinks').textContent, /№2.*№1/);
  assert.equal(p.el('lu1').value, 'новое');
});
test('при отказе загрузчика транспорт закрывается', async () => {
  let closed = 0;
  const port = {open:async()=>{}, setSignals:async()=>{}, close:async()=>{},
    readable:{getReader:() => ({read:() => new Promise(resolve => { port.finish = resolve; }),
      cancel:async () => port.finish({done:true}), releaseLock() {}})},
    writable:{getWriter:() => ({write:async()=>{}, releaseLock(){}})}};
  const p = panel({
    confirmAction:async()=>true,
    navigator:{serial:{requestPort:async()=>port}},
    window:{PipPwa:{token:()=>'', api:async()=>({parts:[{}]})}},
    fakeLoader:{
      Transport:class {async disconnect(){closed++;}},
      ESPLoader:class {async main(){throw Error('test failure');}},
    },
  });
  const result = p.flashRelease({label:'test',tag:'test'});
  await flush();
  p.onLine(p.config);
  await result;
  assert.equal(closed, 1, p.el('flashState').textContent);
  assert.match(p.el('flashState').textContent, /test failure/);
});
test('опрос шлюза останавливается после отказа в доступе', async () => {
  const ctx = {
    URLSearchParams, AbortSignal,
    document:{addEventListener(){}, removeEventListener(){}},
    fetch:async()=>({ok:false, status:401, json:async()=>({})}),
    clearTimeout(){}, setTimeout(){throw Error('unexpected retry');},
  };
  const src = read('pwa.js');
  vm.runInNewContext(src.slice(src.indexOf('async function api'), src.indexOf('function decodeKey')), ctx);
  let status;
  ctx.poll('bad', () => {}, (_,session,error) => { status = error.status; }, () => false);
  await flush();
  assert.equal(status,401);
});
test('ошибка квоты не подменяет сетевой ответ старой копией', async () => {
  const sw = {};
  const self = {registration:{scope:'https://test/app/'}, location:{origin:'https://test'},
    pipAstryxAssets:[], addEventListener:(key, fn) => { sw[key] = fn; }};
  const caches = {open:async () => ({put:async () => { throw Error('quota'); }}),
    match:async () => new Response('stale')};
  vm.runInNewContext(read('../docs/sw.js'), {self, importScripts(){}, URL, Response, caches, fetch:async () => new Response('fresh')});
  let response, saving;
  sw.fetch({request:{method:'GET', url:'https://test/app/firmware/firmware.js'},
    respondWith(r) {response = r;}, waitUntil(r) {saving = r;}});
  await saving;
  assert.equal(await (await response).text(), 'fresh');
});
