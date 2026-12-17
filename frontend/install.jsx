import {useState} from 'react';
import {Button} from '@astryxdesign/core/Button';
import {Card} from '@astryxdesign/core/Card';
import {Heading, Text} from '@astryxdesign/core/Text';
import {Link} from '@astryxdesign/core/Link';
import {HStack, VStack} from '@astryxdesign/core/Layout';
import {Grid} from '@astryxdesign/core/Grid';
import {Frame, Navigation, Section, Wordmark} from './ui.jsx';
import {Games} from './games.jsx';
import {Guide, guideTitle} from './guide.jsx';
import pipIcon from '../docs/icons/pip-512.png';

const pages = [['install', 'Установка'], ['games', 'Игры'], ['guide', guideTitle]];

export function Install() {
  const [page, setPage] = useState('install');
  return <section id="install-gate">
    <Frame>
      <header><Wordmark/></header>
      <Card variant="yellow" padding={5}>
        <Grid columns={{minWidth: 280, max: 2}} gap={5}>
          <VStack gap={4} hAlign="start" vAlign="center">
            <Heading level={1} type="display-1">Твой Пип всегда рядом</Heading>
            <Text id="install-note" type="large">Установи панель, чтобы настроить брелок и обновить его прошивку.</Text>
            <HStack gap={2} wrap="wrap">
              <Button id="install-button" label="Установить Пипа" size="lg" variant="primary" hidden/>
              <Button href="#install-guide" label="Инструкции для устройств" size="lg" onClick={() => setPage('install')}/>
            </HStack>
          </VStack>
          <VStack hAlign="center" vAlign="center">
            <img className="pip-portrait" src={pipIcon} width="512" height="512" alt="Пип смотрит с экрана круглого брелока"/>
          </VStack>
        </Grid>
      </Card>
      <section id="install-guide">
        <Navigation label="Пип KeyPet" pages={pages} value={page} onChange={setPage} panelPrefix="pip-public-"/>
      </section>
      <section id="pip-public-install" role="tabpanel" aria-labelledby="install-title" hidden={page !== 'install'}>
        <VStack gap={3}>
          <Heading id="install-title" level={2}>Установи на своё устройство</Heading>
          <Grid columns={{minWidth: 245, max: 3}} gap={4}>
            <Section title="Компьютер" description="В Chrome или Edge выбери «Установить Пипа» в меню браузера. На Mac в Safari выбери «Файл» → «Добавить в Dock»."/>
            <Section title="iPhone и iPad" description="В Safari нажми «Поделиться» → «На экран Домой». Для связи с брелоком используй USB-шлюз."/>
            <Section title="Android" description="Приложение подключается к Пипу по Bluetooth. APK доступен в релизах GitHub.">
              <Link href="https://github.com/BYsquad/Pip-KeyPet/releases">Открыть релизы</Link>
            </Section>
          </Grid>
        </VStack>
      </section>
      <section id="pip-public-games" role="tabpanel" aria-label="Игры" hidden={page !== 'games'}>
        {page === 'games' && <Games/>}
      </section>
      <section id="pip-public-guide" role="tabpanel" aria-label={guideTitle} hidden={page !== 'guide'}>
        {page === 'guide' && <Guide/>}
      </section>
      <footer><Link href="https://github.com/BYsquad/Pip-KeyPet">Исходный код Pip KeyPet</Link></footer>
    </Frame>
  </section>;
}
