import { useEffect, useState } from 'react';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { api } from './api.js';
import { FilePicker } from './file-picker.js';
import { t } from './i18n.js';
import { errorMessage } from './page-ui.js';

// Keep the draft alive across section changes without mounting a hidden file picker.
export function useBackupDraft() {
  const [protectExport, setProtectExport] = useState(true);
  const [backupPassword, setBackupPassword] = useState('');
  const [repeatPassword, setRepeatPassword] = useState('');
  const [restorePassword, setRestorePassword] = useState('');
  const [pendingBackup, setPendingBackup] = useState<Record<string, unknown>>();
  const [pendingParkbakFile, setPendingParkbakFile] = useState<File>();
  const [preview, setPreview] = useState<Awaited<ReturnType<typeof api.backupPreview>>>();
  const [backupMessage, setBackupMessage] = useState('');
  const [include, setInclude] = useState([
    'sourceRegistry',
    'sourceSettings',
    'works',
    'chapters',
    'categories',
    'history',
    'library',
    'subscriptions',
    'subscriptionSeen',
    'subscriptionEvents',
    'eventReadStates',
    'novelNotes',
    'tavernAssets',
    'tavernEdits',
    'tavernConversations',
    'tavernConnections',
    'worldbookTerms',
    'subscriptionEventTargets',
    'settings',
  ]);
  return {
    protectExport, setProtectExport,
    backupPassword, setBackupPassword,
    repeatPassword, setRepeatPassword,
    restorePassword, setRestorePassword,
    pendingBackup, setPendingBackup,
    pendingParkbakFile, setPendingParkbakFile,
    preview, setPreview,
    backupMessage, setBackupMessage,
    include, setInclude,
  };
}

export function BackupControls({draft, busy, setBusy, onImported}: {
  draft: ReturnType<typeof useBackupDraft>;
  busy: boolean;
  setBusy: (value: boolean) => void;
  onImported: () => void;
}) {
  const {
    protectExport, setProtectExport,
    backupPassword, setBackupPassword,
    repeatPassword, setRepeatPassword,
    restorePassword, setRestorePassword,
    pendingBackup, setPendingBackup,
    pendingParkbakFile, setPendingParkbakFile,
    preview, setPreview,
    backupMessage, setBackupMessage,
    include, setInclude,
  } = draft;
  const sensitive = include.some(k => ['accounts', 'cookies', 'tavernConnectionSecrets'].includes(k));
  const encrypt = sensitive || protectExport;

  const [showPasswordError, setShowPasswordError] = useState(false);
  useEffect(() => {
    if (!encrypt) {
      setBackupPassword('');
      setRepeatPassword('');
      setShowPasswordError(false);
    }
  }, [encrypt, setBackupPassword, setRepeatPassword]);

  const exportBackup = async (format: 'parkbak' | 'json') => {
    if (encrypt && (!backupPassword || backupPassword !== repeatPassword)) {
      setBackupMessage('');
      setShowPasswordError(true);
      return;
    }
    setShowPasswordError(false);
    if (!encrypt && !(await confirmAction({
      title: t('导出未加密备份？'),
      description: t('文件可能包含聊天记录和浏览历史，请妥善保管。'),
      confirmLabel: t('确认导出'),
      danger: true,
    }))) return;
    setBusy(true);
    try {
      const blob = await api.backupExportFile(include, format, encrypt ? backupPassword : undefined);
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = 'hentai-park-' + new Date().toISOString().slice(0,10) + '.' + format + (encrypt && format === 'json' ? '.hpenc' : '');
      setBackupPassword('');
      setRepeatPassword('');
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      setBackupMessage(t('备份已导出'));
    } catch (error) {
      setBackupMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const importBackup = async (file: File) => {
    setPendingBackup(undefined);
    setPendingParkbakFile(undefined);
    setPreview(undefined);
    setBusy(true);
    setBackupMessage('');
    try {
      if (file.size > 128 * 1024 * 1024 - 4096) throw new Error(t('备份超过128MiB限制，请按分区分别导入。'));
      const encrypted = (await file.slice(0,8).text()) === 'HPENC001';
      const isGzipOrParkbak = encrypted || /\.parkbak$|\.gz$/i.test(file.name) || file.type === 'application/gzip';
      if (isGzipOrParkbak) {
        const value = await api.backupPreviewParkbak(file, encrypted ? restorePassword : undefined);
        setPendingParkbakFile(file);
        setPreview(value);
      } else {
        let backup: Record<string, unknown>;
        try {
          backup = JSON.parse(await file.text()) as Record<string, unknown>;
        } catch {
          throw new Error(t('无法读取备份文件，请选择有效的 .parkbak 或 JSON 备份。'));
        }
        const value = await api.backupPreview(backup);
        setPendingBackup(backup);
        setPreview(value);
      }
      setBackupMessage(t('预览完成，尚未写入当前实例。'));
    } catch (error) {
      setBackupMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const confirmImport = async () => {
    if (!pendingBackup && !pendingParkbakFile) return;
    setBusy(true);
    try {
      const value = pendingParkbakFile
        ? await api.backupImportParkbak(pendingParkbakFile, restorePassword)
        : await api.backupImport(pendingBackup!);
      if (value.imported !== true) throw new Error(t('服务端未确认导入完成'));
      setBackupMessage(t('备份已合并，请加载最新设置和相关页面。'));
      setRestorePassword('');
      setPendingBackup(undefined);
      setPendingParkbakFile(undefined);
      setPreview(undefined);
      onImported();
      showToast(t('备份导入成功'), 'success');
    } catch (error) {
      setBackupMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };
  const backupOptions = [
    ['works', t('作品')],
    ['chapters', t('章节')],
    ['history', t('历史')],
    ['library', t('收藏')],
    ['subscriptions', t('订阅')],
    ['settings', t('应用设置')],
    ['sourceRegistry', t('站点注册')],
    ['sourceSettings', t('站点设置')],
    ['categories', t('分类')],
    ['subscriptionSeen', t('订阅基线')],
    ['subscriptionEvents', t('订阅更新历史')],
    ['eventReadStates', t('事件已读状态')],
    ['novelNotes', t('小说书签与标注')],
    ['tavernEdits', t('文本版本历史')],
    ['tavernAssets', t('酒馆资源')],
    ['tavernConversations', t('酒馆会话')],
    ['tavernConnections', t('模型连接设置')],
    ['worldbookTerms', t('世界书术语词包')],
    ['tavernConnectionSecrets', t('模型API密钥（敏感）')],
    ['subscriptionEventTargets', t('更新关联目标')],
    ['accounts', t('站点账号（敏感）')],
    ['cookies', t('站点Cookie（敏感）')],
    ['downloads', t('下载元数据')],
  ];
  const backupLabels = Object.fromEntries(backupOptions);
  const backupGroups = [
    { title: '作品', keys: ['works', 'chapters', 'history', 'library', 'categories', 'novelNotes', 'downloads'] },
    { title: '订阅', keys: ['subscriptions', 'subscriptionSeen', 'subscriptionEvents', 'eventReadStates', 'subscriptionEventTargets'] },
    { title: '站点设置', keys: ['settings', 'sourceRegistry', 'sourceSettings'] },
    { title: '酒馆', keys: ['tavernAssets','tavernEdits', 'tavernConversations', 'tavernConnections', 'worldbookTerms'] },
    { title: '隐私与安全', keys: ['tavernConnectionSecrets', 'accounts', 'cookies'] },
  ];
  return (
    <>
      <div className="backup-groups">
        {backupGroups.map((group) => (
          <details className="backup-group" key={group.title}>
            <summary>
              <span>{t(group.title)}</span>
              <span className="backup-count">
                {group.keys.filter((key) => include.includes(key)).length} / {group.keys.length}
              </span>
            </summary>
            <fieldset className="backup-options">
              <legend className="sr-only">{t(group.title)}</legend>
              {group.keys.map((key) => (
                <label key={key}>
                  <input
                    type="checkbox"
                    disabled={busy}
                    checked={include.includes(key)}
                    onChange={(event) =>
                      setInclude((values) =>
                        event.target.checked ? [...new Set([...values, key])] : values.filter((value) => value !== key),
                      )
                    }
                  />
                  {backupLabels[key]}
                </label>
              ))}
            </fieldset>
          </details>
        ))}
      </div>
      <p className="muted">{t('包含凭据时必须加密。请单独保管密码，遗失后无法恢复。')}</p>
      <label><input type="checkbox" checked={encrypt} disabled={sensitive || busy}
        onChange={event => setProtectExport(event.target.checked)} />{t('加密备份')}</label>
      {encrypt && showPasswordError && (!backupPassword || backupPassword !== repeatPassword) &&
        <p role="alert">{t('请输入相同的非空备份密码。')}</p>}
      {encrypt && <div className="action-row">
        <label>{t('备份密码')}<input type="password" autoComplete="new-password" disabled={busy}
          value={backupPassword} onChange={event => setBackupPassword(event.target.value)} /></label>
        <label>{t('再次输入备份密码')}<input type="password" autoComplete="new-password" disabled={busy}
          value={repeatPassword} onChange={event => setRepeatPassword(event.target.value)} /></label>
      </div>}
      <div className="action-row">
        <button className="primary-link" disabled={busy || !include.length} onClick={() => void exportBackup('parkbak')}>
          {t('导出 .parkbak 备份')}
        </button>
        <button className="secondary-link" disabled={busy || !include.length} onClick={() => void exportBackup('json')}>
          {t('导出 JSON 备份')}
        </button>
      </div>
      <div className="action-row">
        <label>{t('导入密码（自动备份和旧备份留空）')}
          <input type="password" autoComplete="off" value={restorePassword} disabled={busy || !!preview}
            onChange={event => setRestorePassword(event.target.value)} />
        </label>
        <FilePicker
          label={t('导入备份')}
          accept=".hpenc,.parkbak,.json,application/json,application/gzip"
          disabled={busy}
          onChange={(event) => {
            const file = event.target.files?.[0];
            if (file) void importBackup(file);
            event.target.value = '';
          }}
        />
      </div>
      {preview ? (
        <section aria-label={t('备份合并预览')}>
          <h3>{t('合并预览')}</h3>
          <p>{t('确认时按服务端当时状态重新检查并合并；冲突保留较新记录，恢复的站点保持禁用。')}</p>
          <div className="table-scroll" tabIndex={0} role="region" aria-label={t('备份合并预览')}>
            <table className="backup-preview-table">
              <thead>
                <tr>
                  <th>{t('分区')}</th>
                  <th>{t('输入')}</th>
                  <th>{t('新增')}</th>
                  <th>{t('替换')}</th>
                  <th>{t('保留')}</th>
                  <th>{t('冲突')}</th>
                </tr>
              </thead>
              <tbody>
                {Object.entries(preview.partitions).map(([name, row]) => (
                  <tr key={name}>
                    <th scope="row">{backupLabels[name] ?? name}</th>
                    <td>{row.incoming}</td>
                    <td>{row.added}</td>
                    <td>{row.replaced}</td>
                    <td>{row.retained}</td>
                    <td>{row.conflicts}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="action-row">
            <button className="primary-link" disabled={busy} onClick={() => void confirmImport()}>
              {t('确认合并备份')}
            </button>
            <button
              className="chip"
              disabled={busy}
              onClick={() => {
                setRestorePassword('');
                setPendingBackup(undefined);
                setPendingParkbakFile(undefined);
                setPreview(undefined);
                setBackupMessage(t('已取消导入，当前数据未改变。'));
              }}
            >
              {t('取消导入')}
            </button>
          </div>
        </section>
      ) : null}
      {backupMessage ? <p role="status">{backupMessage}</p> : null}
    </>
  );
}
