import {useState} from 'react';
import {Button} from '@astryxdesign/core/Button';
import {Selector} from '@astryxdesign/core/Selector';
import {Text} from '@astryxdesign/core/Text';
import {HStack} from '@astryxdesign/core/Layout';

const repo = 'https://github.com/BYsquad/Pip-KeyPet';
export const releaseApi = 'https://api.github.com/repos/BYsquad/Pip-KeyPet/releases?per_page=60';
const tagPattern = /^v?[0-9]+(?:\.[0-9]+){1,2}(?:-[a-zA-Z0-9.]+)?$/;
const apkPattern = /^Pip-Android-(\d+\.\d+(?:\.\d+)?(?:-rc\.\d+)?)\.apk$/;
const firmwareNames = {
  usb: ['keypet-c-usb.zip'],
  ota: ['keypet-c.bin', 'keypet.bin'],
};

function numbers(version) {
  const match = version?.match(/^v?(\d+)\.(\d+)(?:\.(\d+))?(?:-rc\.(\d+))?$/);
  return match && [+match[1], +match[2], +(match[3] ?? 0), +(match[4] ?? Infinity)];
}

function compare(a, b) {
  const left = numbers(a), right = numbers(b);
  if (!left || !right) return null;
  const difference = left.findIndex((value, i) => value !== right[i]);
  return difference < 0 ? 0 : Math.sign(left[difference] - right[difference]);
}

export function releaseAssets(releases, type) {
  return (releases ?? []).flatMap(release => {
    const tag = release.tag_name;
    if (release.draft || typeof tag !== 'string' || !tagPattern.test(tag) || tag.length > 64) return [];
    return (release.assets ?? []).flatMap(asset => {
      const match = typeof asset.name === 'string' ? asset.name.match(apkPattern) : null;
      if (asset.state !== 'uploaded' || (type === 'app' ? !match : !firmwareNames[type].includes(asset.name))) return [];
      return [{
        id: tag + '/' + asset.name, tag, asset: asset.name, prerelease: release.prerelease,
        url: repo + '/releases/download/' + tag + '/' + asset.name,
        label: (match ? match[1] + ' · ' + tag : tag) +
          (release.prerelease ? ' · пререлиз' : ''),
        version: match ? match[1] : tag, notes: release.body || '',
      }];
    });
  }).sort((a, b) => (compare(b.version, a.version) ?? 0));
}

export function ReleasePicker({releases, type, installed, onInstall, disabled, download, installLabel}) {
  const [picked, setPicked] = useState('');
  const assets = releaseAssets(releases, type);
  const selected = assets.find(asset => asset.id === picked) ?? assets[0];
  if (!selected) return releases ? <Text type="supporting">Подходящих файлов в релизах GitHub нет.</Text> : null;
  const order = compare(selected.version, installed);
  const current = installed && order === 0;
  return <>
    <Selector label={type === 'app' ? 'Версия приложения из GitHub' : 'Прошивка из GitHub'}
      width="100%" value={selected.id} options={assets.map(asset => ({value: asset.id, label: asset.label}))}
      onChange={setPicked} presentation="adaptive" isDisabled={disabled}/>
    {installed && <Text type="supporting">Установлено {installed}{current ? ' · выбрана текущая версия' : order > 0 ? ' · доступно обновление' : order < 0 ? ' · выбрана более ранняя версия' : ''}</Text>}
    <Text as="p" type="supporting" className="release-notes">{selected.notes || 'В релизе нет примечаний.'}</Text>
    <HStack gap={2} wrap="wrap">
      {onInstall && <Button label={installLabel} variant="primary" isDisabled={disabled}
        onClick={() => onInstall(selected)}/>}
      {download && <Button href={selected.url} label={download} isDisabled={disabled}/>}
    </HStack>
  </>;
}
