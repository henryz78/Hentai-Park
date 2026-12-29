import type { MouseEventHandler } from 'react';
import { settingsSectionTitles as titles } from './app/app-context.js';
import { languageNames, t } from './i18n.js';
import { PageHeader } from './page-ui.js';

type Section = keyof typeof titles;

const symbols: Record<Section | 'sites', string> = {
  appearance: 'M21 12a9 9 0 1 0-9 9c3 0 0-5 3-5h2q4 0 4-4ZM7 10v1m4-5v1m5 1v1',
  reading: 'M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1Zm0 0v14',
  playback: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM10 8l6 4-6 4Z',
  shortVideo: 'M7 2h10q2 0 2 2v16q0 2-2 2H7q-2 0-2-2V4q0-2 2-2Zm3 6 5 4-5 4Z',
  shelf: 'M3 4v16m4-16v16m4-16v16m4-15 5 14',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0Zm-2 5 6 6',
  tavern: 'M5 3h14l-1 10q-6 4-12 0ZM6 8h12m-6 7v6m-4 0h8',
  network: 'M2 8q10-9 20 0M5 12q7-6 14 0M8 16q4-4 8 0m-4 3v1',
  privacy: 'M12 2 4 5v6q0 6 8 11 8-5 8-11V5Zm-3 9 2 2 4-4',
  subscriptions: 'M4 17h16l-2-3V9a6 6 0 0 0-12 0v5Zm6 3q2 2 4 0',
  filter: 'M3 6h8m4 0h6M3 17h3m4 0h11M11 4h4v4h-4ZM6 15h4v4H6Z',
  sites: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM3 12h18M12 3q-8 9 0 18 8-9 0-18Z',
  storage: 'M4 5q8-5 16 0v14q-8 5-16 0Zm0 0q8 5 16 0M4 12q8 5 16 0',
  backup: 'M6 17C0 17 1 8 6 8a6 6 0 0 1 12 0c5 0 6 9 0 9m-6 4V10m-4 4 4-4 4 4',
  about: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 11v6m0-10v.5',
};

export function SettingsIndex({section, active, settings, link, unsaved}: {
  unsaved: string[];
  section?: Section;
  active: Section;
  settings: Record<string, unknown>;
  link: MouseEventHandler<HTMLAnchorElement>;
}) {
  const summary: Record<string, string> = {
    appearance:
      t(settings.theme === 'system' ? '跟随系统' : settings.theme === 'light' ? '浅色' : '深色') +
      ' · ' +
      (languageNames[String(settings.language ?? '')] ?? t('跟随系统')),
    reading: t('朗读速度') + ' · ' + String(settings.novelSpeechRate ?? 1) + '×',
    playback: t('音视频播放'),
    tavern: t('酒馆'),
    shortVideo: t('预加载') + ' ' + String(settings.shortVideoPreloadCount ?? 3) + ' · ' + t('保留已看') + ' ' + String(settings.shortVideoRetainedCount ?? 2),
    shelf: t('下载') + ' · ' + t('管理分类'),
    search: t('启用内容和多语言搜索翻译'),
    network: t('省流量模式') + ' · ' + t('图片同时加载数'),
    privacy: [settings.incognito ? t('无痕模式') : '', settings.coverBlur ? t('模糊封面') : '', settings.appLockEnabled ? t('应用锁') : ''].filter(Boolean).join(' · '),
    storage: t('缓存与本地数据'),
    subscriptions: t(settings.subscriptionsEnabled === false ? '已关闭' : '自动检查'),
    filter: t('屏蔽词'),
    backup: '.parkbak · JSON',
    about: 'HentaiPark · AGPL-3.0',
  };

  const groups: Array<{ title: string; items: Array<{ key: string; title: string; href: string }> }> = [
    {
      title: '使用',
      items: ['appearance', 'reading', 'playback', 'shortVideo', 'shelf', 'search', 'tavern'].map((key) => ({
        key,
        title: titles[key as Section],
        href: '/settings?section=' + key,
      })),
    },
    {
      title: '连接与隐私',
      items: ['network', 'privacy', 'subscriptions', 'filter'].map((key) => ({
        key,
        title: titles[key as Section],
        href: '/settings?section=' + key,
      })),
    },
    {
      title: '数据',
      items: [
        { key: 'sites', title: '站点', href: '/sources' },
        ...['storage', 'backup', 'about'].map((key) => ({
          key,
          title: titles[key as Section],
          href: '/settings?section=' + key,
        })),
      ],
    },
  ];
  return (
    <aside className="settings-index" aria-label={t('设置分组')}>
      {section ? <h2>{t('设置')}</h2> : <PageHeader title={t('设置')} />}
      {groups.map((group) => (
        <section className="settings-index-group" key={group.title}>
          <h2>{t(group.title)}</h2>
          {group.items.map((item) => (
            <a
              className={'settings-index-link ' + (item.key === active ? 'active' : '')}
              aria-current={section && item.key === active ? 'page' : undefined}
              key={item.key}
              href={item.href}
              onClick={link}
            >
              <svg className="setting-symbol" width="21" height="21" viewBox="0 0 24 24" fill="none"
                stroke="currentColor" strokeLinecap="round" strokeLinejoin="round" strokeWidth="1.7" aria-hidden="true">
                <path d={symbols[item.key as keyof typeof symbols]} />
              </svg>
              <span>
                <strong>{t(item.title)}</strong>
                {unsaved.includes(item.key) ? <small>{t('尚未保存')}</small>
                  : summary[item.key] ? <small className="setting-preview">{summary[item.key]}</small> : null}
              </span>
              <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" aria-hidden="true">
                <path d="m9 5 7 7-7 7" />
              </svg>
            </a>
          ))}
        </section>
      ))}
    </aside>
  );
}
