
export function startPwa(fromGuide = false) {
  const panel = document.querySelector('[data-panel]');
  const gate = document.getElementById('install-gate');
  const mode = matchMedia('(display-mode: standalone)');
  const active = fromGuide || navigator.standalone === true || mode.matches;
  const registration = 'serviceWorker' in navigator && window.isSecureContext
    ? navigator.serviceWorker.register('./sw.js') : Promise.resolve(null);
  registration.catch(console.warn);
  if (active) {
    panel.hidden = false;
    gate.hidden = true;
  }
  mode.addEventListener?.('change', () => location.reload());
  window.addEventListener('appinstalled', () => {
    document.getElementById('install-note').textContent = 'Готово. Запустите Пипа с рабочего стола или из меню приложений.';
  });
  const install = document.getElementById('install-button');
  let prompt;
  window.addEventListener('beforeinstallprompt', event => {
    event.preventDefault();
    prompt = event;
    install.hidden = false;
  });
  install.addEventListener('click', async () => {
    if (!prompt) return;
    await prompt.prompt();
    await prompt.userChoice;
    prompt = null;
    install.hidden = true;
  });
  if (!window.isSecureContext || location.protocol === 'file:') {
    document.getElementById('install-note').textContent = 'Откройте адрес панели по HTTPS или запустите локальный сервер на компьютере.';
  }

  function token() { return localStorage.getItem('pip-panel-token') || ''; }
  function saveToken(value) {
    if (value) localStorage.setItem('pip-panel-token', value);
    else localStorage.removeItem('pip-panel-token');
  }
  async function api(path, body, key = token(), timeout = 8000) {
    const response = await fetch('./api/' + path, {
      method: body === undefined ? 'GET' : 'POST',
      headers: {Authorization: 'Bearer ' + key, ...(body === undefined ? {} : {'Content-Type': 'application/json'})},
      body: body === undefined ? undefined : JSON.stringify(body),
      cache: 'no-store',
      signal: AbortSignal.timeout(timeout),
    });
    if (!response.ok) {
      const detail = await response.json().catch(() => ({}));
      throw Object.assign(new Error(detail.error || 'Шлюз не ответил (' + response.status + ')'), {status: response.status});
    }
    return response.json();
  }
  function poll(key, onLine, connection, busy) {
    let cursor = 0, closed = false, timer, session, reading = false, delay = 850;
    async function read() {
      if (closed || reading || (document.hidden && !busy())) return;
      reading = true;
      try {
        const query = new URLSearchParams({after: cursor});
        if (session) query.set('session', session);
        const response = await api('events?' + query, undefined, key);
        if (closed) return;
        session = response.session;
        connection(response.connected, session);
        for (const line of response.lines) onLine(line);
        cursor = response.cursor;
        delay = response.connected ? 850 : Math.min(delay * 2, 8000);
      } catch (error) {
        if (!closed) connection(false, session, error);
        if (error.status === 401 || error.status === 403) stop();
        delay = Math.min(delay * 2, 30000);
      } finally {
        reading = false;
        if (!closed) timer = setTimeout(read, delay);
      }
    }
    function resume() { clearTimeout(timer); read(); }
    function stop() {
      closed = true;
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', resume);
    }
    document.addEventListener('visibilitychange', resume);
    read();
    return stop;
  }
  function decodeKey(value) {
    return Uint8Array.from(atob(value.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
  }
  async function pushSubscription() {
    if (!('PushManager' in window) || !('Notification' in window)) throw new Error('В этой версии браузера push недоступен');
    if (!await registration) throw new Error('Для push требуется HTTPS');
    return (await navigator.serviceWorker.ready).pushManager;
  }
  async function enablePush() {
    if (!token()) throw new Error('Сначала введите ключ USB-шлюза');
    if (!('Notification' in window) || !('PushManager' in window)) throw new Error('В этой версии браузера push недоступен');
    if (await Notification.requestPermission() !== 'granted') throw new Error('Разрешите уведомления в настройках');
    const config = await api('config');
    if (!config.vapid) throw new Error('На шлюзе не настроен Web Push');
    const manager = await pushSubscription();
    const publicKey = decodeKey(config.vapid);
    let subscription = await manager.getSubscription();
    const previous = new Uint8Array(subscription?.options.applicationServerKey || new ArrayBuffer());
    if (subscription && (previous.length !== publicKey.length || !previous.every((value, i) => value === publicKey[i]))) {
      await subscription.unsubscribe();
      subscription = null;
    }
    subscription ||= await manager.subscribe({userVisibleOnly: true, applicationServerKey: publicKey});
    await api('subscribe', {kind: 'web', value: subscription.toJSON()});
  }
  async function disablePush() {
    const subscription = await (await pushSubscription()).getSubscription();
    if (!subscription) return;
    await api('unsubscribe', {kind: 'web', value: subscription.endpoint});
    await subscription.unsubscribe();
  }
  window.PipPwa = {active, api, token, saveToken, poll, enablePush, disablePush};
}
