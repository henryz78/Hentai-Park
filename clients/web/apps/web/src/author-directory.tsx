// 单站作者搜索与主页。用户显式提交后才联网，候选只在抽屉内存中保留。
// 作者和分类地址来自插件，跳转后由站点页复用原有作品列表及翻页逻辑。
import { useEffect, useRef, useState } from 'react';
import {
  // 按站点请求作者候选和识别主页链接。
  api,
  // 区分站点登录要求与普通请求异常。
  ApiError,
  // 接收服务端校验后的作者资料与栏目。
  type AuthorPage,
  // 以独立作者身份展示昵称和头像。
  type SourceAuthor,
} from './api.js';
// 沿用站内导航对修饰键及新标签页的处理。
import { navigateClick } from './app/app-context.js';
// 使用会话授权加载作者头像。
import { CoverImage } from './cover-image.js';
import {
  // 翻译插件声明的作品分类。
  pluginText,
  // 翻译 Web 操作及提示。
  t,
} from './i18n.js';
// 使用统一的错误展示文案。
import { errorMessage } from './page-ui.js';

type DirectoryProps = { source: string; navigate: (to: string) => void };

/** 仅拼接站内路由，原站地址始终作为参数传给插件。 */
function directoryHref(source: string, url: string) {
  return '/source/' + encodeURIComponent(source) + '?' + new URLSearchParams({link: url});
}

/** 头像独立于链接，避免图片重试按钮嵌入可点击的作者名称。 */
function AuthorIdentity({author, href, navigate}: {
  author: SourceAuthor; href?: string; navigate: DirectoryProps['navigate'];
}) {
  const identity = <><strong>{author.name}</strong><small dir="ltr">UID {author.id}</small></>;
  return <div className="author-identity">
    {author.coverAuthorization && <CoverImage authorization={author.coverAuthorization} alt="" className="author-avatar" />}
    {href ? <a href={href} onClick={event => navigateClick(event, navigate, href)}>{identity}</a> : <div>{identity}</div>}
  </div>;
}

/** 新查询取消旧查询，翻页失败时保留已加载的同名候选。 */
export function AuthorSearch({source, navigate, login}: DirectoryProps & {login: () => void}) {
  const [query, setQuery] = useState('');
  const [authors, setAuthors] = useState<SourceAuthor[]>([]);
  const [next, setNext] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>();
  const [empty, setEmpty] = useState(false);
  const stalledPages = useRef(0);
  const composing = useRef(false);
  const current = useRef<AbortController | undefined>(undefined);
  useEffect(() => () => current.current?.abort(), []);

  function reset() {
    current.current?.abort();
    setBusy(false);
    stalledPages.current = 0;
    setAuthors([]);
    setNext(undefined);
    setEmpty(false);
    setError(undefined);
  }
  async function submit(page: number) {
    const keyword = query.trim();
    if (!keyword || composing.current) return;
    if (page === 1) reset();
    const request = new AbortController();
    current.current = request;
    setBusy(true);
    setError(undefined);
    try {
      if (/^https?:\/\//i.test(keyword)) {
        const {items} = await api.resolveSearch(keyword, source, request.signal);
        if (request.signal.aborted) return;
        const target = items.length === 1 ? items[0] : undefined;
        if (target?.type !== 'search' || !target.href?.startsWith('/source/')) {
          throw new Error(t('无法识别作者主页链接'));
        }
        navigate(target.href);
        return;
      }
      const result = await api.searchAuthors(source, {keyword, page}, request.signal);
      if (request.signal.aborted) return;
      const unique = new Map((page === 1 ? [] : authors).map(author => [author.id, author]));
      for (const item of result.items) unique.set(item.id, item);
      setAuthors([...unique.values()]);
      // 单页可能与上一页完全重叠，连续三页没有新增 UID 才停止续查。
      stalledPages.current = unique.size > (page === 1 ? 0 : authors.length) ? 0 : stalledPages.current + 1;
      const more = result.hasNext && stalledPages.current < 3
        && (result.total === undefined || unique.size < result.total);
      setNext(more ? page + 1 : undefined);
      setEmpty(!unique.size && !more);
    } catch (reason) {
      if (!request.signal.aborted) setError(reason);
    } finally {
      if (!request.signal.aborted) setBusy(false);
    }
  }
  const label = t('作者昵称、UID 或主页链接');
  return <div className="author-search">
    <form className="search-box" onSubmit={event => {event.preventDefault(); void submit(1);}}>
      <input type="search" aria-label={label} placeholder={label} autoComplete="off" maxLength={512} value={query}
        onCompositionStart={() => {composing.current = true;}}
        onCompositionEnd={() => {composing.current = false;}}
        onChange={event => {reset(); setQuery(event.target.value);}} />
      <button className="primary-link" disabled={busy || !query.trim()}>{t('搜索')}</button>
    </form>
    {error instanceof ApiError && error.code === 'LOGIN_REQUIRED'
      ? <div className="action-row" role="alert">{t('昵称搜索需要登录，仍可输入 UID 或主页链接。')}
          <button className="chip" onClick={login}>{t('站点登录')}</button>
        </div>
      : error ? <p role="alert">{errorMessage(error)}</p> : null}
    {empty && <p role="status">{t('没有找到匹配的作者')}</p>}
    {authors.map(author => <AuthorIdentity key={author.id} author={author}
      href={directoryHref(source, author.url)} navigate={navigate} />)}
    {busy ? <p role="status">{t('正在搜索…')}</p> : next &&
      <button className="chip" onClick={() => void submit(next)}>{t('加载更多')}</button>}
  </div>;
}

/** 展示真实资料，切换栏目时只带目标地址，避免沿用上一栏目的分页位置。 */
export function AuthorProfile({source, navigate, profile, manifest}: DirectoryProps & {
  profile: AuthorPage; manifest: Record<string, unknown>;
}) {
  const author = profile.items[0];
  if (!author) return null;
  const home = '/source/' + encodeURIComponent(source);
  return <section className="author-profile" aria-label={t('浏览作者主页')}>
    <div className="action-row">
      <AuthorIdentity author={author} navigate={navigate} />
      <a className="chip" href={author.url} target="_blank" rel="noopener noreferrer">{t('打开原站')}</a>
      <a className="chip" href={home} onClick={event => navigateClick(event, navigate, home)}>{t('返回站点')}</a>
    </div>
    <nav className="feed-tabs" aria-label={t('浏览作者作品')}>
      {profile.tabs?.map(tab => {
        const href = directoryHref(source, tab.url);
        const active = profile.selected === tab.url;
        return <a key={tab.url} href={href} aria-current={active ? 'page' : undefined}
          className={active ? 'active' : ''} onClick={event => navigateClick(event, navigate, href)}>
          {pluginText(manifest, tab.label)}
        </a>;
      })}
    </nav>
  </section>;
}
