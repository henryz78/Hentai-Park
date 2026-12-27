import type { MouseEventHandler } from 'react';
import { settingsSectionTitles as titles } from './app/app-context.js';
import { languageNames, t } from './i18n.js';
import { PageHeader } from './page-ui.js';

type Section = keyof typeof titles;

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
              <span>
                <strong>{t(item.title)}</strong>
                {unsaved.includes(item.key) ? <small>{t('尚未保存')}</small>
                  : summary[item.key] ? <small>{summary[item.key]}</small> : null}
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
