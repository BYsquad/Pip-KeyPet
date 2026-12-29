import {useState} from 'react';
import {AppShell} from '@astryxdesign/core/AppShell';
import {Button} from '@astryxdesign/core/Button';
import {Icon} from '@astryxdesign/core/Icon';
import {MobileNav} from '@astryxdesign/core/MobileNav';
import {SideNavItem, SideNavSection} from '@astryxdesign/core/SideNav';
import {Avatar} from '@astryxdesign/core/Avatar';
import {Divider} from '@astryxdesign/core/Divider';
import pipIcon from '../docs/icons/pip-192.png';
import {Heading, Text} from '@astryxdesign/core/Text';
import {Layout, LayoutContent, VStack, HStack} from '@astryxdesign/core/Layout';
import {TabList, Tab} from '@astryxdesign/core/TabList';

export function Surface({children}) {
  return <AppShell height="auto" variant="wash" mobileNav={false}>{children}</AppShell>;
}

export function Wordmark() {
  return <HStack gap={2} vAlign="center">
    <Avatar src={pipIcon} name="Пип" size={32}/>
    <Text weight="bold">Pip KeyPet</Text>
  </HStack>;
}

export function Frame({children, width = '76rem'}) {
  return <Layout height="auto" padding={4} contentWidth={width} content={<LayoutContent>
    <VStack gap={5} paddingBlock={5}>{children}</VStack>
  </LayoutContent>}/>;
}

export function Section({title, description, children, id}) {
  return <section id={id}><VStack gap={3}>
    <Divider/>
    <VStack gap={1}><Heading level={2}>{title}</Heading>
      {description && <Text type="supporting">{description}</Text>}
    </VStack>
    {children}
  </VStack></section>;
}

export function Navigation({label, pages, value, onChange, panelPrefix = 'pip-page-', drawerOnly = false}) {
  const [open, setOpen] = useState(false);
  return <>
    <section className={drawerOnly ? undefined : 'pip-mobile-nav'} aria-label={label}>
      <Button label="Открыть меню" icon={<Icon icon="menu" color="inherit"/>} variant="ghost"
        onClick={() => setOpen(true)} aria-expanded={open}/>
      <MobileNav header={label} side="start" isOpen={open} onOpenChange={setOpen}>
        <SideNavSection>
          {pages.map(([id, name]) => <SideNavItem key={id} label={name} isSelected={id === value}
            onClick={() => { onChange(id); setOpen(false); }}/>)}
        </SideNavSection>
      </MobileNav>
    </section>
    {!drawerOnly && <section className="pip-desktop-nav">
      <TabList role="tablist" aria-label={label} size="md" layout="fill" hasDivider value={value} onChange={onChange}>
        {pages.map(([id, name]) => <Tab key={id} value={id} label={name} panelId={panelPrefix + id}/>)}
      </TabList>
    </section>}
  </>;
}

export function Metrics({items}) {
  return <HStack gap={4} wrap="wrap">
    {items.map(([name, value, id]) => <VStack gap={0.5} key={name}>
      <Text type="supporting">{name}</Text>
      <Text id={id} type="large" weight="bold" hasTabularNumbers>{value}</Text>
    </VStack>)}
  </HStack>;
}
