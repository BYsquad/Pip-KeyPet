import {Collapsible, CollapsibleGroup} from '@astryxdesign/core/Collapsible';
import {VStack} from '@astryxdesign/core/Layout';
import {Text} from '@astryxdesign/core/Text';
import {Section} from './ui.jsx';
import {MoodAtlas} from './mood-atlas.jsx';

import guide from '../android/native-ui/src/guide.json';

export const guideTitle = 'Как пользоваться';

export const targets = new Map(Object.entries(guide.targets));

function instructions(text) {
  return text.split(/(\[[^\]]+\]\(\w+\))/g).map((part, i) => {
    const match = part.match(/^\[([^\]]+)\]\((\w+)\)$/);
    if (!match) return part;
    const [, label, target] = match;
    const app = !targets.get(target)?.web;
    return <a key={i} className="guide-link" href={app ? 'pip://open/' + target : '#' + target}
      target={app ? undefined : '_blank'} rel="noopener noreferrer"
      title={app ? 'Открыть в Pip для Android' : 'Открыть раздел в новой вкладке'}>
      {label}<span aria-hidden="true"> 🔗</span></a>;
  });
}

export function Guide() {
  return <VStack gap={4}>
    <Section title="Как пользоваться Пипом">
      <CollapsibleGroup type="multiple" defaultValue={['start']} hasDividers>
        {guide.topics.map(([id, title, tips]) => <Collapsible key={id} value={id} trigger={title}>
          <VStack gap={3} paddingBlock={2}>
            {tips.map(([label, explanation]) => <VStack key={label} gap={0.5}>
              <Text as="p" weight="semibold">{label}</Text>
              <Text as="p">{instructions(explanation)}</Text>
            </VStack>)}
          </VStack>
        </Collapsible>)}
      </CollapsibleGroup>
    </Section>
    <MoodAtlas/>
  </VStack>;
}
