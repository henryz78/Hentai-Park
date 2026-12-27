/* 静态解码已验证的媒体元素百分号字符串，不执行远程脚本。 */
Park.register({
  i18n: {
    "zh-Hant": {"91视频":"91視頻","成人视频社区，支持推荐、搜索和原画播放": "成人影片社群，支援推薦、搜尋和原畫播放", "请求过于频繁，请稍后重试": "請求過於頻繁，請稍後重試"},
    "ja": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "おすすめ・検索・元画質再生に対応した成人向け動画コミュニティ", "请求过于频繁，请稍后重试": "リクエストが多すぎます。しばらくしてから再試行してください"},
    "ko": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "추천, 검색 및 원본 화질 재생을 지원하는 성인 동영상 커뮤니티", "请求过于频繁，请稍后重试": "요청이 너무 많습니다. 잠시 후 다시 시도하세요"},
    "en": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "Adult video community with recommendations, search and original-quality playback", "请求过于频繁，请稍后重试": "Too many requests. Try again later."},
    "es": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "Comunidad de vídeos para adultos con recomendaciones, búsqueda y calidad original", "请求过于频繁，请稍后重试": "Demasiadas solicitudes. Inténtalo más tarde."},
    "ru": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "Сообщество видео для взрослых с рекомендациями, поиском и оригинальным качеством", "请求过于频繁，请稍后重试": "Слишком много запросов. Повторите попытку позже."},
    "ar": {"91视频":"91porn","成人视频社区，支持推荐、搜索和原画播放": "مجتمع فيديوهات للبالغين مع توصيات وبحث وتشغيل بالجودة الأصلية", "请求过于频繁，请稍后重试": "طلبات كثيرة جدًا. حاول مرة أخرى لاحقًا."},
  },
  key: 'porn91', name: '91视频', version: '0.0.20', minAppVersion: '0.13.6', type: 'video', category: 'adult', color: '#D81B60',
  description: '成人视频社区，支持推荐、搜索和原画播放', homepage: 'https://91porn.com', domains: ['91porn.com'], language: 'zh',
  network: {mode: 'auto', vpnHint: true}, imageHeaders: {Referer: 'https://91porn.com/'},
  media: {mode: 'native', scope: 'session', origin: 'https://91porn.com'},
  linkPatterns: ['91porn\\.com/view_video\\.php\\?(?:[^#]*&)?viewkey=([a-zA-Z0-9]{5,64})(?:&|#|$)'],
  idPattern: '^[a-zA-Z0-9]{5,64}$', idExample: '402751768',
  defaultFeed: 'recommend', feeds: [{key: 'recommend', label: '推荐'}, {key: 'categories', label: '分类', directory: {option: 'category', mode: 'page'}, options: [{key: 'category', label: '分类', default: 'category=rf&viewtype=basic', dynamic: true, values: []}]}], searchHint: '搜索作品名或标签', BASE: 'https://91porn.com',
  async filterOptions(req) {
    if (req.scope !== 'feed' || req.feed !== 'categories' || req.filter !== 'category') return [];
    const {doc} = await this.getPage(this.BASE + '/v.php?category=rf&viewtype=basic'), seen = new Set(), values = [];
    for (const a of doc.querySelectorAll('.navbar a[href],nav a[href]')) {
      const u = new URL(a.getAttribute('href'), this.BASE), label = Park.html.text(a);
      if (!this.siteUrl(u) || u.pathname !== '/v.php' || !/^(?:ori|hot|top|long|longer|tf|rf|hd|md|mf)$/.test(u.searchParams.get('category') || '') || !label) continue;
      const params = new URLSearchParams({category: u.searchParams.get('category'), viewtype: 'basic'});
      if (u.searchParams.get('m') === '-1') params.set('m', '-1');
      const value = params.toString(); if (!seen.has(value)) {seen.add(value); values.push({value, label});}
    }
    if (!values.length) throw Park.error('PARSE', '分类列表解析失败'); return values;
  },
  validId(id) {
    const value = String(id);
    if (!/^[a-zA-Z0-9]{5,64}$/.test(value)) throw Park.error('NOT_FOUND', '影片编号无效');
    return value;
  },
  siteUrl(u) { return u.protocol === 'https:' && u.hostname === '91porn.com' && !u.port && !u.username && !u.password && !u.hash; },
  sameListing(u, base, kind) {
    if (!u || !this.siteUrl(u) || u.pathname !== base.pathname) return false;
    const keys = kind === 'search' ? ['search_type', 'search_id'] : ['category', 'm'];
    return keys.every(k => u.searchParams.getAll(k).length <= 1 && u.searchParams.get(k) === base.searchParams.get(k));
  },
  mediaUrl(value) {
    try {
      // 视频 CDN 会更换主机，按会话授权，只校验公网 HTTPS 与 MP4 路径。
      const u = new URL(String(value).trim());
      return !u.hash && Park.url.parse(u.href, u.href, [u.hostname]) && /\.mp4$/i.test(u.pathname) ? u.href : null;
    } catch (_) { return null; }
  },
  // 新上传的视频仅登录会员可看（访客只能看 10 天前的）；页面仍是 200，标题在，但没有播放器和封面。
  membersOnly(doc) { return /New videos are for logged-in members only/i.test(Park.html.text(doc.querySelector('#videodetails')) || ''); },
  async getPage(url, mode = 'auto') {
    const r = await this.http.get(url, {timeout: 30000, document: true, mode});
    if (r.status === 404) throw Park.error('NOT_FOUND', '影片不存在');
    if (!r.ok) throw Park.error('HTTP', '成人视频请求失败', {status: r.status});
    if (!this.siteUrl(new URL(r.url || url))) throw Park.error('BLOCKED', '站点需要在浏览器中确认后访问');
    if (r.body.length > 4 * 1024 * 1024) throw Park.error('PARSE', '影片页面过大');
    const doc = Park.html.parse(r.body);
    if (!doc.querySelector('a[href*="view_video.php"], #videodetails') &&
        (/at least 18 years|请确认您已满|請確認您已滿|cf-chl-|challenge-platform\/h\/[bg]\/orchestrate/i.test(r.body) ||
         doc.querySelector('form#challenge-form, .g-recaptcha, .cf-turnstile')))
      throw Park.error('CONFIRM_REQUIRED', '站点需要在浏览器中确认后访问', {url});
    return {html: r.body, doc, url: r.url || url};
  },
  async workPage(id, mode = 'auto') {
    const page = await this.getPage(this.BASE + '/view_video.php?viewkey=' + this.validId(id), mode);
    const final = new URL(page.url);
    if (/^\/login(?:\.php)?\/?$/i.test(final.pathname)) throw Park.error('LOGIN_REQUIRED', '需要登录');
    if (final.pathname !== '/view_video.php' || final.searchParams.getAll('viewkey').length !== 1 ||
        final.searchParams.get('viewkey') !== id) throw Park.error('PARSE', '成人视频详情解析失败');
    return page;
  },
  cards(doc) {
    const items = [], seen = new Set();
    for (const a of doc.querySelectorAll('a[href*="view_video.php"]')) {
      const link = Park.url.site(this, a.getAttribute('href'), this.BASE);
      const id = link?.searchParams.get('viewkey');
      if (link?.pathname !== '/view_video.php' || !/^[a-zA-Z0-9]{5,64}$/.test(id || '') || seen.has(id)) continue;
      const c = a.closest('.well, .thumbnail, .video-item') || a;
      const img = a.querySelector('img') || c.querySelector('img');
      const title = Park.html.text(c.querySelector('.video-title')) || a.getAttribute('title') ||
        img?.getAttribute('title') || img?.getAttribute('alt') || Park.html.text(a);
      const cover = ['data-src', 'data-original', 'data-lazy-src', 'src']
        .map(key => Park.url.parse(img?.getAttribute(key), this.BASE)?.href).find(Boolean);
      // 插入的推广卡会复用真实影片链接，但封面属于另一影片；必须在去重前排除。
      const videoId = /playvthumb_(\d+)/.exec(c.querySelector('[id^="playvthumb_"]')?.getAttribute('id') || '')?.[1];
      const coverId = /\/thumb\/(\d+)\./.exec(cover || '')?.[1];
      if (videoId && coverId && videoId !== coverId) continue;
      if (!title?.trim() || !cover) continue;
      seen.add(id); items.push({id, title, cover, coverAspect: 16/9, duration: Park.html.text(c.querySelector('.duration'))});
    }
    return items;
  },
  async listing(url, req, kind) {
    const page = Math.max(1, Math.floor(Number(req.page) || 1)), base = new URL(url);
    // Rebuild the URL from the validated query; never navigate to a supplied cursor.
    const target = new URL(url);
    if (page > 1) target.searchParams.set('page', String(page));
    if (req.cursor) {
      const next = Park.url.site(this, req.cursor, this.BASE);
      if (!this.sameListing(next, base, kind) || next.searchParams.get('page') !== String(page))
        throw Park.error('CONFIG', '分页链接无效');
    }
    const {doc, url: finalUrl} = await this.getPage(target.href);
    const actual = new URL(finalUrl);
    if (/\/login(?:\.php)?\/?$/i.test(actual.pathname)) throw Park.error('LOGIN_REQUIRED', '需要登录');
    if (!this.sameListing(actual, base, kind) || Number(actual.searchParams.get('page') || 1) !== page)
      throw Park.error('PARSE', '视频列表地址无效');
    const items = this.cards(doc);
    if (!items.length) {
      const text = Park.html.text(doc.querySelector('body'));
      if (/搜索.{0,12}(?:太快|频繁|頻繁)|请稍后再试|too many requests|try again later/i.test(text))
        throw Park.error('BLOCKED', '请求过于频繁，请稍后重试');
      if (/请先登[录陆]|請先登入|please (?:log|sign) in to search/i.test(text))
        throw Park.error('LOGIN_REQUIRED', '需要登录');
      if (kind === 'search' && /没有(?:找到|搜索到|搜到|相关视频|结果)|沒有(?:找到|搜尋到|相關影片|結果)|未找到|无搜索结果|no (?:matching )?(?:videos|results) (?:were )?found|(?:找到|共)\s*0\s*(?:个|条|部)/i.test(text))
        return {items, page, hasNext: false};
      throw Park.error('PARSE', '站点返回了无效结果');
    }
    let cursor;
    for (const a of doc.querySelectorAll('a[href]')) {
      const u = Park.url.site(this, a.getAttribute('href'), finalUrl);
      if (!u || !this.siteUrl(u) || u.pathname !== base.pathname || u.searchParams.get('page') !== String(page + 1)) continue;
      if (this.sameListing(u, base, kind) || [...u.searchParams.keys()].every(k => k === 'page')) {
        target.searchParams.set('page', String(page + 1));
        cursor = target.href;
        break;
      }
    }
    return {items, page, hasNext: !!cursor, cursor};
  },
  async feed(key, req) {
    if (key === 'categories') {
      const value = String(req.options?.category || 'category=rf&viewtype=basic');
      if (!/^category=(?:ori|hot|top|long|longer|tf|rf|hd|md|mf)&viewtype=basic(?:&m=-1)?$/.test(value)) throw Park.error('CONFIG', '筛选参数无效');
      return this.listing(this.BASE + '/v.php?' + value, req, 'feed');
    }
    if (key !== 'recommend') throw Park.error('CONFIG', '未知视频列表');
    return this.listing(this.BASE + '/v.php?category=rf&viewtype=basic', req, 'feed');
  },
  async search(req) {
    const keyword = String(req.keyword || '').trim();
    if (!keyword) return {items: [], page: 1, hasNext: false};
    return this.listing(this.BASE + '/search_result.php?search_type=search_videos&search_id=' + encodeURIComponent(keyword), req, 'search');
  },
  commentVideoId(detail) {
    return /show_comments2\.php\?VID=(\d+)/.exec(detail.html)?.[1] ||
      [...detail.doc.querySelectorAll('[id="VID"], input[name="VID"]')]
        .map(n => n.getAttribute('value') || Park.html.text(n)).find(v => /^\d+$/.test(v));
  },
  async comments(value, req = {}) {
    const work = this.validId(value), page = Math.max(1, Math.floor(Number(req.page) || 1));
    if (req.parentId || (req.sort && req.sort !== 'default')) throw Park.error('UNSUPPORTED', '评论暂不支持此操作');
    const url = this.BASE + '/view_video.php?viewkey=' + work, detail = await this.workPage(work);
    const vid = this.commentVideoId(detail);
    const maxPage = Number(/\bmax_page["']?\s*[:=]\s*["']?(\d+)/.exec(detail.html)?.[1]);
    if (!vid) throw Park.error('PARSE', '评论数据无效');
    const items = [], seen = new Set();
    let doc = detail.doc;
    // 详情页只内嵌第一页。独立接口有时只返回脚本，改读原站已渲染的同一作品评论。
    if (page !== 1 || !doc.querySelector('.comment-divider .comment-body[id]')) {
      const response = this.http.ensureOk(await this.http.get(this.BASE + '/show_comments2.php', {params: {VID: vid, start: page, comment_per_page: 20}, headers: {Referer: url}}));
      doc = Park.html.parse(response.body);
      if (page === 1 && maxPage >= 1 && !doc.querySelector('.comment-body') && doc.querySelector('script')) {
        const rendered = await this.workPage(work, 'browser');
        if (this.commentVideoId(rendered) !== vid) throw Park.error('PARSE', '评论数据无效');
        doc = rendered.doc;
      }
    }
    for (const row of doc.querySelectorAll('.comment-divider')) {
      const content = row.querySelector('.comment-body[id]'), id = /^comment_format_(\d+)$/.exec(content?.id || '')?.[1];
      if (!id || seen.has(id)) continue;
      const copy = content.cloneNode(true), quotes = [];
      for (const quote of copy.querySelectorAll('.comment_quote')) {quotes.push({type: 'quote', text: Park.html.text(quote)}); quote.remove();}
      // 原站把举报、回复操作放在正文末尾，不能展示成用户发表的链接。
      for (const a of copy.querySelectorAll('a[href]')) {
        const href = a.getAttribute('href') || '';
        const target = Park.comments.url(href, url);
        const parsed = target ? new URL(target) : null;
        if (/javascript:|comment_reply/i.test(href) || (parsed?.origin === this.BASE && parsed.pathname === '/report.php' && parsed.searchParams.get('COMID') === id)) a.remove();
      }
      const body = [...quotes.filter(q => q.text), ...Park.comments.html(copy.innerHTML, url)];
      if (!body.length) continue;
      const author = row.querySelector('td > a'); seen.add(id);
      items.push({id, author: {name: Park.html.text(author), url: Park.comments.url(author?.getAttribute('href'), url)}, body});
    }
    if (doc.querySelector('.comment-body') && !items.length) throw Park.error('PARSE', '评论数据无效');
    if (!items.length && !(Number.isFinite(maxPage) && page > maxPage)) throw Park.error('PARSE', '评论数据无效');
    let previous = [];
    if (req.cursor) {let state; try {state = JSON.parse(req.cursor);} catch (_) {} if (!state || state.work !== work || state.page !== page || !Array.isArray(state.ids)) throw Park.error('CONFIG', '评论参数无效'); previous = state.ids;}
    const fresh = items.filter(item => !previous.includes(item.id)), hasNext = fresh.length > 0 && Number.isFinite(maxPage) && page < maxPage;
    return {items: fresh, page, hasNext, cursor: hasNext ? JSON.stringify({work, page: page + 1, ids: [...previous, ...fresh.map(x => x.id)]}) : null};
  },
  async detail(id, preview) {
    id = this.validId(id);
    const url = this.BASE + '/view_video.php?viewkey=' + id, {doc} = await this.workPage(id);
    const meta = key => doc.querySelector('meta[property="og:' + key + '"]')?.getAttribute('content')?.trim();
    const title = Park.html.text(doc.querySelector('#videodetails > h4, #videodetails h4, #videodetails h1')) ||
      (doc.querySelector('video') && meta('title'));
    // Some detail pages include a title but no player poster. Only reuse the
    // validated thumbnail from the card for this same work.
    let thumbnail;
    if (preview?.id === id && preview.cover && doc.querySelector('#videodetails')) {
      try {
        const candidate = new URL(preview.cover);
        if (candidate.protocol === 'https:' && !candidate.username && !candidate.password &&
            !candidate.port && !candidate.hash && /\/thumb\/\d+\./.test(candidate.pathname)) {
          thumbnail = Park.url.parse(candidate.href, candidate.href, [candidate.hostname])?.href;
        }
      } catch (_) { /* Discard invalid preview URLs. */ }
    }
    const cover = doc.querySelector('video[poster]')?.getAttribute('poster') ||
      (doc.querySelector('#videodetails') && meta('image')) || thumbnail;
    if (!cover && this.membersOnly(doc)) throw Park.error('LOGIN_REQUIRED', '新上传的视频仅登录会员可看');
    if (!title || !cover) throw Park.error('PARSE', '成人视频详情解析失败');
    return {id, title, cover, coverAspect: 16/9, url, description: Park.html.text(doc.querySelector('#v_desc')),
      authors: [Park.html.text(doc.querySelector('#videodetails-content a[href*="UID="] .title'))].filter(Boolean),
      tags: [], related: this.cards(doc).filter(i => i.id !== id)};
  },
  async videos(id) {
    id = this.validId(id);
    const referer = this.BASE + '/view_video.php?viewkey=' + id, {html, doc} = await this.workPage(id);
    const block = /document\.write\(\s*strencode2\(\s*["']((?:%[0-9a-f]{2})+)["']\s*\)\s*\)/i.exec(html);
    let url;
    if (block && block[1].length <= 16384) {
      const fragment = Park.html.parse(block[1].replace(/%([0-9a-f]{2})/gi, (_, hex) => String.fromCharCode(parseInt(hex, 16))));
      url = this.mediaUrl(fragment.querySelector('source[src]')?.getAttribute('src'));
    }
    // 浏览器返回的页面可能已有播放器节点。只读取本片播放器，不扫描推荐区或任意脚本。
    if (!url) {
      const players = doc.querySelectorAll('#videodetails video, video#vid, video#player');
      if (players.length === 1) {
        const player = players[0];
        url = [player, ...player.querySelectorAll('source[src]')]
          .map(el => this.mediaUrl(el.getAttribute('src'))).find(Boolean);
      }
    }
    if (!url && this.membersOnly(doc)) throw Park.error('LOGIN_REQUIRED', '新上传的视频仅登录会员可看');
    if (!url && !block && !doc.querySelector('video, video-js')) {
      // 原站对访客免费观看的天数有限制。没有播放器时，只认作品区域里的完整登录提示。
      for (const section of doc.querySelectorAll('[id="videodetails"]')) {
        const copy = section.cloneNode(true);
        for (const node of copy.querySelectorAll('script, style, nav, form, h1, h4, #v_desc, .comment-body, .video-title, .thumbnail')) node.remove();
        const text = Park.html.text(copy).replace(/\s+/g, ' ');
        if (/\bguests?\b/i.test(text) && /\bcan watch videos?\b/i.test(text) &&
            /\bonly\b/i.test(text) && /\bdays?\b/i.test(text) && /\bfor free\b/i.test(text) &&
            /\bplease log in or\b/i.test(text) && /\bregister\b/i.test(text)) {
          throw Park.error('LOGIN_REQUIRED', '需要登录');
        }
      }
    }
    if (!url) throw Park.error('UNSUPPORTED', '此影片没有可用的 MP4 清晰度');
    return [{quality: 0, label: '原画', url, preferred: true, headers: {Referer: referer}}];
  },
});

// 更新订阅维度由本站插件声明，保留原有浏览入口。
Park.enableUpdateSubscriptions(Park.__pending, {"dimensions":[{"key":"search","label":"搜索关键词","hint":"输入作品、作者或话题关键词"},{"key":"filter","label":"标签或作者筛选","hint":"从详情页标签菜单添加"}]});
