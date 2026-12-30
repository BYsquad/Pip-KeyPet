import {useEffect, useState, useSyncExternalStore} from 'react';
import {Button} from '@astryxdesign/core/Button';
import {Card} from '@astryxdesign/core/Card';
import {Grid} from '@astryxdesign/core/Grid';
import {Heading, Text} from '@astryxdesign/core/Text';
import {HStack, VStack} from '@astryxdesign/core/Layout';
import {Frame, Metrics, Navigation, Section, Surface, Wordmark} from './ui.jsx';
import {Install} from './install.jsx';
import {Games} from './games.jsx';
import {targets, Guide, guideTitle} from './guide.jsx';
import {mount} from './mount.jsx';
import {FEATS, startPanel} from './panel-runtime.js';
import {fields, progress, boardVersion, FirmwareProgress, WireSelector, WireSlider, WireSwitch, WireText} from './wire.jsx';
import {startPwa} from './pwa.js';
import {Confirmation} from './confirmation.jsx';
import {Diagnostics} from './debug.jsx';
import {VersionButton} from './version-button.jsx';
import {version} from './package.json';
import pipIcon from '../docs/icons/pip-512.png';
import {releaseApi, releaseAssets, ReleasePicker} from './releases.jsx';

const pages = [['overview', 'Брелок'], ['settings', 'Настройки'], ['flash', 'Прошивка'], ['games', 'Игры'], ['guide', guideTitle]];
let panel;
const timeout = [[15,'15 секунд'], [30,'30 секунд'], [60,'1 минута'], [120,'2 минуты'], [300,'5 минут'], [0,'Никогда']];

function Actions({children}) {
  return <HStack gap={2} wrap="wrap">{children}</HStack>;
}

function Note({id, children}) {
  return <Text as="p" id={id} type="supporting" aria-live="polite">{children}</Text>;
}

function Device() {
  return <Grid columns={{minWidth: 340, max: 2}} gap={4}>
    <Card variant="yellow" padding={5}><VStack gap={5}>
      <VStack gap={1}>
        <Heading level={2}>Состояние брелока</Heading>
        <Text id="state" aria-live="polite" type="supporting">Не подключён</Text>
      </VStack>
      <Metrics items={[[ 'Настроение', '—', 'mood'], ['Батарея', '—', 'bat'], ['Прошивка', '—', 'ver']]}/>
    </VStack></Card>
    <Section id="target-home" title="Подключение">
      <Actions>
        <Button id="usb" label="Подключить по USB" variant="primary"/>
        <Button id="ble" label="Подключить по Bluetooth"/>
      </Actions>
      <form id="bridge-form">
        <VStack gap={2}>
          <WireText id="bridge-key" label="Ключ USB-шлюза" type="password"/>
          <Button type="submit" label="Подключить через шлюз"/>
        </VStack>
      </form>
    </Section>
  </Grid>;
}

function Settings() {
  return <VStack gap={4}>
    <VStack gap={1}><Heading level={2}>Настройки брелока</Heading>
      <Note id="needlink">Подключите Пипа, чтобы прочитать текущие настройки.</Note>
    </VStack>
    <Grid columns={{minWidth: 300, max: 2}} gap={4}>
      <Section id="target-display" title="Экран и питание">
        <WireSelector id="power" label="Время до сна" initial={30} options={timeout}/>
        <WireSelector id="theme" label="Оформление" initial={1} options={[[1,'Приборка'],[3,'Диагностика']]}/>
        <WireSlider id="bright" label="Яркость" min={10} max={100} step={5} initial={80} formatValue={n => n + '%'}/>
        <WireSwitch id="tapwake" label="Отключить автопробуждение" description="Спящий Пип проснётся после трёх быстрых касаний экрана."/>
        <div id="locksound-setting" hidden>
          <WireSwitch id="locksound" label="Звук уведомлений при блокировке" description="При отключённом автопробуждении Пип подаст сигнал без включения экрана. Нужны связь с телефоном и включённый звук."/>
        </div>
        <WireSwitch id="eco" label="Энергосбережение" description="Во сне радио отключается, если нет связи с Android и истекли две минуты ожидания повторного подключения."/>
        <WireSwitch id="maxsave" label="Максимальная экономия" description="Яркость до 25%, сон через 10 секунд или раньше. Во сне Bluetooth и шагомер отключены. Для пробуждения трижды коснитесь экрана. Обычные настройки сохраняются."/>
      </Section>
      <Section id="target-privacy" title="Уведомления" description="Подключите iPhone в настройках Bluetooth и подтвердите код верхней кнопкой Пипа.">
        <WireSelector id="privacy" label="Что видно на брелоке" initial={1} options={[[1,'Скрывать текст до открытия'],[0,'Показывать сразу'],[2,'Не показывать']]}/>
      </Section>
      <Section id="target-badge" title="Бейдж">
        <WireText id="first" label="Имя" placeholder="Твоё"/>
        <WireText id="last" label="Фамилия" placeholder="Имя"/>
        <WireText id="org" label="Подпись" placeholder="KeyPet"/>
        <Card variant="muted"><VStack gap={0.5}>
          <Text type="supporting">Предпросмотр бейджа</Text>
          <Text weight="bold" id="pvFirst">Твоё</Text>
          <Text weight="bold" id="pvLast">Имя</Text>
          <Text type="supporting" id="pvOrg">KeyPet</Text>
        </VStack></Card>
        <Actions><Button id="saveName" label="Сохранить бейдж" variant="primary"/><Note id="savedName"/></Actions>
      </Section>
      <Section id="target-reactions" title="Реакции Пипа">
        {FEATS.map(([id, label, note]) => <WireSwitch key={id} id={'f' + id} label={label} description={note}/>)}
      </Section>
    </Grid>
    <Section id="target-qr" title="Ссылки Quick QR" description="Добавьте до четырёх ссылок. Очистите адрес и сохраните, чтобы убрать код. Последний QR всегда ведёт на bysquad.github.io/Pip-KeyPet/.">
      <Grid columns={{minWidth: 240, max: 4}} gap={3}>
        {[0, 1, 2, 3].map(i => <Card key={i} variant="muted"><VStack gap={2}>
          <Heading level={3}>Ссылка {i + 1}</Heading>
          <WireText id={'ls' + i} label="Название" placeholder="Telegram"/>
          <WireText id={'lh' + i} label="Подпись" placeholder="@ник"/>
          <WireText id={'lu' + i} label="Адрес" type="url" placeholder="https://t.me/ник"/>
        </VStack></Card>)}
      </Grid>
      <Actions><Button id="saveLinks" label="Сохранить ссылки" variant="primary"/><Note id="savedLinks"/></Actions>
    </Section>
  </VStack>;
}

function Flash({active}) {
  const installed = useSyncExternalStore(boardVersion.subscribe, () => boardVersion.value);
  const [releases, setReleases] = useState(null);
  const [loading, setLoading] = useState(false);
  const [writing, setWriting] = useState(false);
  const [installer, setInstaller] = useState(false);
  const [error, setError] = useState('');
  const [help, setHelp] = useState(false);
  const check = async () => {
    setLoading(true);
    setError('');
    try {
      const response = await fetch(releaseApi, {signal: AbortSignal.timeout(12000)});
      if (response.status === 429 || (response.status === 403 && response.headers.get('X-RateLimit-Remaining') === '0')) {
        throw new Error('GitHub временно ограничил число запросов. Повторите проверку позже.');
      }
      if (!response.ok) throw new Error('GitHub ответил HTTP ' + response.status);
      const items = await response.json();
      if (!Array.isArray(items)) throw new Error('GitHub вернул неверный список релизов');
      setReleases(items);
    } catch (e) {
      setError(e instanceof TypeError || e.name === 'TimeoutError'
        ? 'Не удалось связаться с GitHub. Проверьте подключение к интернету и повторите попытку.'
        : e.message || 'Не удалось получить релизы GitHub');
    } finally { setLoading(false); }
  };
  useEffect(() => {
    if (!active) return;
    if (!releases && !loading) check();
    let closed = false;
    fetch('./api/release-firmware', {signal: AbortSignal.timeout(3000)})
      .then(reply => reply.ok ? reply.json() : null)
      .then(info => { if (!closed) setInstaller(info?.available === true); })
      .catch(() => { if (!closed) setInstaller(false); });
    return () => { closed = true; };
  }, [active]);
  return <Section id="target-updates" title="Обновление прошивки">
    <Button label="Проверить обновления" isLoading={loading} isDisabled={writing} onClick={check}/>
    {error && <Note>{error}</Note>}
    <ReleasePicker releases={releases} type="usb" installed={installed}
      onInstall={installer ? async asset => {
        setWriting(true);
        try { await panel?.flashRelease(asset); } finally { setWriting(false); }
      } : undefined} disabled={writing} download="Скачать USB ZIP с GitHub" installLabel="Загрузить и прошить"/>
    {!installer && <Note>Для записи релиза откройте панель через локальный USB-шлюз или скачайте архив с GitHub.</Note>}
    <Note id="fwinfo"/>
    <ol>
      <li>Подключите Пипа кабелем USB-C с передачей данных.</li>
      <li>При прямом подключении выберите порт USB JTAG/serial, когда браузер откроет окно выбора порта.</li>
      <li>Дождитесь окончания записи и перезагрузки брелока.</li>
    </ol>
    <Button id="flash" label="Прошить встроенный образ" isDisabled={writing}/>
    <FirmwareProgress/>
    <Note id="flashState">Питомец, настройки и Bluetooth-сопряжения сохраняются.</Note>
    <Button label="Помощь с подключением" variant="ghost" aria-expanded={help} aria-controls="flash-help"
      onClick={() => setHelp(!help)}/>
    <section id="flash-help" hidden={!help}><VStack gap={2}>
      <Note>Попробуйте другой кабель или USB-порт. На Linux проверьте доступ пользователя к serial-порту.</Note>
      <Note>Если запись не начинается, зажмите нижнюю кнопку, коротко нажмите верхнюю и отпустите нижнюю. Затем снова нажмите «Прошить».</Note>
    </VStack></section>
  </Section>;
}

function Push() {
  return <Section title="Push от USB-шлюза" description="Шлюз сообщает о заряде, потере связи и завершении прошивки.">
    <Actions>
      <Button id="push-enable" label="Включить"/>
      <Button id="push-test" label="Отправить тест"/>
      <Button id="push-disable" label="Выключить" variant="ghost"/>
    </Actions>
    <Note id="push-status"/>
  </Section>;
}

function Developer() {
  return <Grid columns={{minWidth: 280, max: 3}} gap={4}>
    <Section title="Режим разработчика" description="Каркас глаз и области перерисовки на экране Пипа.">
      <Actions><Button id="devOn" label="Включить"/><Button id="devOff" label="Выключить"/></Actions>
    </Section>
    <Section title="Журнал батареи" description="Пип записывает заряд и напряжение каждую минуту.">
      <Actions><Button id="batGet" label="Скачать CSV"/><Button id="batClear" label="Очистить" variant="destructive"/></Actions>
      <Note id="batState"/>
    </Section>
  </Grid>;
}

const target = location.hash.slice(1);
const destination = targets.get(target)?.web;

function Site() {
  const [page, setPage] = useState(destination || 'overview');
  useEffect(() => {
    if (!destination) return;
    const frame = requestAnimationFrame(() => {
      const section = document.getElementById('target-' + (target === 'power' ? 'display' : target))
        || document.getElementById('pip-page-' + destination);
      section.scrollIntoView({block: 'center'});
      section.classList.add('guide-focus');
      section.addEventListener('animationend', () => section.classList.remove('guide-focus'), {once: true});
    });
    return () => cancelAnimationFrame(frame);
  }, []);
  const installed = useSyncExternalStore(boardVersion.subscribe, () => boardVersion.value);
  const [debugEnabled, enableDebug] = useState(false);
  useEffect(() => {
    if (page !== 'dev') return;
    panel?.refreshDiagnostics();
    document.getElementById('pip-page-dev').focus();
  }, [page]);
  const openDebug = () => { enableDebug(true); setPage('dev'); };
  const closeDebug = () => { enableDebug(false); setPage('overview'); };
  return <Surface><Install/><section data-panel hidden><Frame>
    <header><VStack gap={3}>
      <Wordmark/>
      <Heading level={1} type="display-2">Мой Пип</Heading>
    </VStack></header>
    <Navigation label="Панель Пипа" pages={debugEnabled ? [...pages, ['dev', 'Диагностика']] : pages} value={page} onChange={setPage}/>
    <section id="pip-page-overview" role="tabpanel" aria-label="Брелок" hidden={page !== 'overview'}>
      <VStack gap={4}>
        <Device/>
        <section id="nobrowser" hidden><Text type="supporting">Для прямого USB-подключения используйте Chrome или Edge на компьютере. На iPhone и iPad используйте USB-шлюз.</Text></section>
      </VStack>
    </section>
    <section id="pip-page-settings" role="tabpanel" aria-label="Настройки" hidden={page !== 'settings'}><Settings/></section>
    <section id="pip-page-flash" role="tabpanel" aria-label="Прошивка" hidden={page !== 'flash'}><Flash active={page === 'flash'}/></section>
    <section id="pip-page-games" role="tabpanel" aria-label="Игры" hidden={page !== 'games'}>
      {page === 'games' && <Games connected={Boolean(installed)} onLaunch={id => panel.openGame(id)}/>}
    </section>
    <section id="pip-page-guide" role="tabpanel" aria-label={guideTitle} hidden={page !== 'guide'}>
      {page === 'guide' && <Guide/>}
    </section>
    <section id="pip-page-dev" tabIndex={-1} role="tabpanel" aria-label="Диагностика" hidden={page !== 'dev'}>
      <VStack gap={4}>
        <Button label="Закрыть диагностику" onClick={closeDebug}/>
        <section id="debug-offline"><Text type="supporting">Подключите Пипа, чтобы открыть диагностику.</Text></section>
        <Push/>
        <section id="debug-tools" inert><VStack gap={4}><Developer/><Diagnostics/></VStack></section>
      </VStack>
    </section>
    <VersionButton label={'Версия сайта ' + version} onUnlock={openDebug}/>
  </Frame></section><Confirmation/></Surface>;
}

function AndroidDownload() {
  const [apk, setApk] = useState(null);
  const [checked, setChecked] = useState(false);
  useEffect(() => {
    fetch(releaseApi, {signal: AbortSignal.timeout(10000)})
      .then(response => response.ok ? response.json() : [])
      .then(data => setApk(releaseAssets(data, 'app')[0]))
      .catch(() => setApk(null)).finally(() => setChecked(true));
  }, []);
  const url = apk?.url || 'https://github.com/BYsquad/Pip-KeyPet/releases/download/v1.1.3-rc.12/Pip-Android-1.1-rc.12.apk';
  return <Surface><Frame width="32rem">
    <Wordmark/>
    <Card variant="yellow" padding={5}><VStack gap={4} hAlign="center">
      <img src={pipIcon} width="144" height="144" alt="Пип"/>
      <Heading level={1}>Пип для Android</Heading>
      <Text>На Android 12 и новее настройте брелок и обновите прошивку по Bluetooth в приложении Pip.</Text>
      <Button href={checked ? url : undefined} isLoading={!checked} label="Скачать APK" variant="primary" size="lg"/>
      <Text type="supporting">{apk?.label || (checked ? 'Не удалось проверить обновления. Доступен APK 1.1-rc.12.' : 'Проверяем релизы GitHub…')}</Text>
      <a className="guide-link" href="https://github.com/BYsquad/Pip-KeyPet/releases">Все релизы GitHub ↗</a>
      <a className="guide-link" href={'pip://open/' + (targets.has(target) ? target : 'guide')}>Открыть в приложении ↗</a>
    </VStack></Card>
  </Frame></Surface>;
}

if (/Android/i.test(navigator.userAgentData?.platform || '') || /Android/i.test(navigator.userAgent)) {
  mount(<AndroidDownload/>);
} else {
  mount(<Site/>);
  startPwa(Boolean(destination));
  if (window.PipPwa.active) panel = startPanel(fields, progress);
}
