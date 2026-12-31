import { forwardRef, useImperativeHandle } from 'react';
import { useConversationInput } from './conversation-input.js';
import { t } from './i18n.js';

export type ComposerHandle = Pick<ReturnType<typeof useConversationInput>, 'flush' | 'afterSave'> & {
  discard: () => void;
};

type Props = {
  asset: string;
  conversation?: string;
  connected: boolean;
  busy: boolean;
  note: string;
  assistant: boolean;
  hasHistory: boolean;
  variantsFull: boolean;
  onStart: (text: string, continuation?: boolean, regenerate?: boolean) => void;
  onCancel: () => void;
};

/** Draft edits stay in this subtree, independent of the transcript and session settings. */
export const TavernComposer = forwardRef<ComposerHandle, Props>(function TavernComposer({
  asset, conversation, connected, busy, note, assistant, hasHistory, variantsFull, onStart, onCancel,
}, ref) {
  const input = useConversationInput(asset, conversation);
  const draft = input.value;
  useImperativeHandle(ref, () => ({
    flush: input.flush,
    discard: () => input.change('', true),
    afterSave: input.afterSave,
  }));
  const send = () => {
    input.flush();
    onStart(draft);
  };
  return (
    <div className="tavern-composer">
      <label className="tavern-message-field">
        <span className="sr-only">{t('消息')}</span>
        <textarea
          rows={2}
          placeholder={t('输入消息…')}
          aria-label={t('消息')}
          onKeyDown={(event) => {
            if (
              (event.ctrlKey || event.metaKey) &&
              event.key === 'Enter' &&
              !event.nativeEvent.isComposing &&
              !busy &&
              connected &&
              draft.trim()
            ) {
              event.preventDefault();
              send();
            }
          }}
          disabled={busy || !input.ready}
          value={draft}
          maxLength={100000}
          onChange={(e) => input.change(e.target.value)}
        />
      </label>
      {input.failed && <p role="alert">{t('操作失败，请重试')} <button className="chip" onClick={() => input.flush()}>{t('重试保存')}</button></p>}
      <div className="action-row">
        {!busy && <button
          className="primary-link compose-action compose-send"
          disabled={busy || !draft.trim() || !connected}
          onClick={send}
        >
          {t('发送')}
        </button>}
        {assistant && !busy && connected && <>
          <button
            className="chip"
            disabled={busy || !assistant || !connected}
            onClick={() => onStart('', true)}
          >
            {t('续写')}
          </button>
          <button
            className="chip"
            disabled={busy || !assistant || !hasHistory || variantsFull || !connected}
            onClick={() => onStart('', false, true)}
          >
            {t('重新生成')}{variantsFull?' (8/8)':''}
          </button>
        </>}
        {busy ? (
          <>
          <button className="chip compose-action compose-stop" onClick={onCancel}>
            {t('取消生成')}
          </button>
          <span role="status">{t('正在生成')}</span>
          </>
        ) : null}
      </div>
      {note ? <p role="status">{note}</p> : null}
    </div>
  );
});
