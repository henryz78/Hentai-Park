import { useId, useState, type MouseEventHandler } from 'react';
import { preferenceDefinitions as defaults } from '@hentai-park/domain-model';
import { preferenceLabel } from './preference-fields.js';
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

// PreferenceFields already owns the common labels. Index the remaining
// headings and explanatory text without mounting the editors or reading values.
const sectionLabels: Record<string, string[]> = {
  appearance: ['主题', '主题强调色', '自定义强调色', '界面语言', '首页内容与顺序', '站点顺序', '选择展示站点', '测速并自动排序'],
  reading: ['漫画阅读', '小说阅读', '重置滤镜'],
  shelf: ['管理分类', '查看后台下载与进度', '同时下载站点数', '每站同时下载任务数', '每任务同时下载资源数'],
  tavern: ['已保存模型连接', '新连接', '服务地址', 'API密钥', '模型', '拉取模型列表', '系统提示词（可选）'],
  search: ['标签词包', '内容翻译', '启用内容和多语言搜索翻译', '按站点语言补充译词，无痕模式下暂停', '排除聚合搜索站点', '搜索翻译目标语言',
    '手动或自动翻译时，文字会发送至 Google 翻译。若遇限流或连接故障，文字会发送至微软翻译。原文始终保留。'],
  network: ['管理站点与验证状态', '实例网络', '出站代理', '自定义 DoH', '允许内网代理', '允许 TUN Fake-IP', '酒馆模型', '允许回环地址', '可信内网模型地址'],
  privacy: ['暂停记录历史、阅读进度与已读状态', '暂停在线联想和自动联网检查。酒馆临时会话不会保存。',
    '在线搜索联想', '开启后，输入中的关键词、链接或编号会发送给本实例，并可能发送给站点。无痕模式下暂停。',
    '模糊封面', '启用应用锁', '应用锁 PIN', '立即锁定', '已确认18+', '退出会话',
    '应用锁触发时以毛玻璃遮罩锁定画面，不会卸载阅读或播放进度。'],
  subscriptions: ['启用后台订阅检查', '订阅检查周期（分钟）', '订阅更新通知'],
  filter: ['近期屏蔽更改', '隐藏仅预览内容', '屏蔽词（每行一个）', '屏蔽作者（每行一个）', '屏蔽作品（每行一个source:id）',
    '新增屏蔽规则', '屏蔽词别名', '作者关联作品', '启用预设', '同时匹配标题', '启用强规则'],
  storage: ['浏览器缓存', '仅清除当前浏览器中的缓存，不删除收藏或下载。', '清除主页数据缓存', '清除封面缓存',
    '实例下载', '删除已读章节的下载', '书库数据库', '全部下载', '备份文件',
    '清除某个站点的 Cookie', '清除 Cookie 可能使此实例退出所选站点。'],
  backup: ['加密备份', '备份密码', '导出 .parkbak 备份', '导出 JSON 备份', '导入备份', '备份合并预览',
    '下载元数据', '站点Cookie（敏感）'],
  about: ['运行与诊断日志', '开源许可与声明', '关于与诊断'],
};

export function SettingsIndex({ server, section, active, settings, link, unsaved, keyGroups }: {
  keyGroups: Record<string, string[]>;
  server: boolean;
  unsaved: string[];
  section?: Section;
  active: Section;
  settings: Record<string, unknown>;
  link: MouseEventHandler<HTMLAnchorElement>;
}) {
  const saving = settings.dataSavingMode === 'super' ? t('站点也不自动加载作品')
    : settings.dataSavingMode === 'standard' ? t('主页只显示站点入口') : t('已关闭');
  const summary: Record<string, string> = {
    appearance:
      t(settings.theme === 'system' ? '跟随系统' : settings.theme === 'light' ? '浅色' : '深色') +
      ' · ' +
      (languageNames[String(settings.language ?? '')] ?? t('跟随系统')),
    reading: t('朗读速度') + ' · ' + String(settings.novelSpeechRate ?? 1) + '×',
    playback: t('播放速度') + ' · ' + String(settings.playbackRate ?? defaults.playbackRate.default) + '×',
    tavern: t('AI连接设置'),
    shortVideo: t('预加载') + ' ' + String(settings.shortVideoPreloadCount ?? defaults.shortVideoPreloadCount.default) + ' · ' + t('保留已看') + ' ' + String(settings.shortVideoRetainedCount ?? defaults.shortVideoRetainedCount.default),
    shelf: t('自动下载新章节') + ' · ' + t(settings.autoDownloadNew ? '已启用' : '已关闭')
      + (settings.deleteAfterRead ? ' · ' + t('读完后删除下载') : ''),
    search: t('启用内容和多语言搜索翻译') + ' · ' + t(settings.contentTranslationEnabled ? '已启用' : '已关闭'),
    network: t('省流量模式') + ' · ' + saving + ' · ' + t('图片同时加载数') + ' ' + String(settings.imageConcurrency ?? defaults.imageConcurrency.default),
    privacy: [settings.incognito ? t('无痕模式') : '', settings.coverBlur ? t('模糊封面') : '', settings.appLockEnabled ? t('应用锁') : ''].filter(Boolean).join(' · ') || t('无痕模式') + ' · ' + t('已关闭'),
    storage: t('缓存与本地数据') + ' · ' + String(settings.cacheLimitMb ?? defaults.cacheLimitMb.default) + ' MiB',
    subscriptions: t(settings.subscriptionsEnabled === false ? '已关闭' : '自动检查'),
    filter: t('屏蔽词') + ' · ' + (Array.isArray(settings.blockedWords) ? settings.blockedWords.length : 0),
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
  const [query, setQuery] = useState('');

  const term = query.trim().toLocaleLowerCase();
  const matches = (text: string) => text.toLocaleLowerCase().includes(term);
  const results = groups.map(group => ({
    ...group,
    items: group.items.flatMap(item => {
      const key = item.key;
      const preview = summary[key] ?? '';
      const dirty = unsaved.includes(key);
      if (matches(t(group.title)) || matches(t(item.title)) || matches(preview) || (dirty && matches(t('尚未保存')))) {
        return [{ ...item, preview: dirty && !term ? '' : preview }];
      }
      const labels = [...(keyGroups[key] ?? []).map(preferenceLabel), ...(sectionLabels[key] ?? [])];
      if (server && key === 'privacy') labels.push('实例账号', '用户名', '新密码');
      const hit = labels.find(label => label && matches(t(label)));
      return hit ? [{ ...item, preview: t(hit) }] : [];
    }),
  })).filter(group => group.items.length);
  const indexId = useId();
  const Group = section ? 'div' : 'section';
  const Label = section ? 'strong' : 'h2';
  return (
    <nav className="settings-index" aria-label={t('设置分组')}>
      {section ? <strong>{t('设置')}</strong> : <PageHeader title={t('设置')} />}
      <input className="settings-search" type="search" autoComplete="off" spellCheck={false}
        aria-label={t('搜索设置')} placeholder={t('搜索设置')} value={query}
        onChange={event => setQuery(event.currentTarget.value)} />
      {!results.length && <p role="status">{t('没有结果')}</p>}
      {results.map((group, index) => (
        <Group className="settings-index-group" key={group.title}
          role={section ? 'group' : undefined} aria-labelledby={section ? indexId + index : undefined}>
          <Label className="settings-group-label" id={indexId + index}>{t(group.title)}</Label>
          {group.items.map((item) => (
            <a
              className={'settings-index-link ' + (item.key === active ? 'active' : '')}
              aria-current={section && item.key === active ? 'page' : undefined}
              key={item.key}
              href={item.href}
              onClick={event => {
                link(event);
                if (event.defaultPrevented && !window.matchMedia('(max-width: 900px)').matches) setQuery('');
              }}
            >
              <svg className="setting-symbol" width="21" height="21" viewBox="0 0 24 24" fill="none"
                stroke="currentColor" strokeLinecap="round" strokeLinejoin="round" strokeWidth="1.7" aria-hidden="true">
                <path d={symbols[item.key as keyof typeof symbols]} />
              </svg>
              <span>
                <strong>{t(item.title)}</strong>
                {unsaved.includes(item.key) && <small>{t('尚未保存')}</small>}
                {item.preview &&
                  <small className={term ? 'settings-match' : 'setting-preview'}>{item.preview}</small>}
              </span>
              <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" aria-hidden="true">
                <path d="m9 5 7 7-7 7" />
              </svg>
            </a>
          ))}
        </Group>
      ))}
    </nav>
  );
}
