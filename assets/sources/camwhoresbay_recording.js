(() => {
const menus = new Map();
const pending = new Map();
const select = label => ({key: 'entry', label, default: '', dynamic: true, values: []});
const valid = (key, value) => typeof value === 'string' && (key === 'playlists'
  ? /^[1-9]\d{0,9}\/[a-z0-9_-]{1,180}$/i : /^[a-z0-9_-]{1,180}$/i).test(value);
const period = {key: 'period', label: '周期', default: 'all', values: [
  {value: 'all', label: '全部'}, {value: 'today', label: '今日'}, {value: 'week', label: '本周'}, {value: 'month', label: '本月'}]};
const sort = {key: 'sort', label: '排序', default: '', values: [
  {value: '', label: '默认'}, {value: 'post_date', label: '最新'}, {value: 'video_viewed', label: '最多观看'},
  {value: 'rating', label: '评分'}, {value: 'duration', label: '时长'},
  {value: 'most_commented', label: '评论'}, {value: 'most_favourited', label: '收藏'}]};
function checked(value = '') {
  if (!sort.values.some(x => x.value === value)) throw Park.error('CONFIG', '筛选参数无效');
  return value;
}
Park.register({
  i18n: {
    'zh-Hant': {"分类范围": "分類範圍", "视频数量": "影片數量", 'CamwhoresBay 亚洲录播': 'CamwhoresBay 亞洲錄播', '韩国': '韓國', '日本': '日本', '中国': '中國', '录播请求失败': '錄播請求失敗', '录播数据无效': '錄播資料無效', '录播不存在': '錄播不存在', '录播暂不可用': '錄播暫不可用'},
    ja: {"分类范围": "タグの範囲", "视频数量": "動画数", 'CamwhoresBay 亚洲录播': 'CamwhoresBay アジア録画', '韩国': '韓国', '日本': '日本', '中国': '中国', '录播请求失败': '録画の取得に失敗しました', '录播数据无效': '録画データが無効です', '录播不存在': '録画が見つかりません', '录播暂不可用': '録画は現在利用できません'},
    ko: {"分类范围": "태그 범위", "视频数量": "동영상 수", 'CamwhoresBay 亚洲录播': 'CamwhoresBay 아시아 녹화', '韩国': '한국', '日本': '일본', '中国': '중국', '录播请求失败': '녹화 요청에 실패했습니다', '录播数据无效': '녹화 데이터가 올바르지 않습니다', '录播不存在': '녹화를 찾을 수 없습니다', '录播暂不可用': '현재 녹화를 사용할 수 없습니다'},
    en: {"分类范围": "Tag range", "视频数量": "Video count", 'CamwhoresBay 亚洲录播': 'CamwhoresBay Asian Recordings', '韩国': 'Korea', '日本': 'Japan', '中国': 'China', '录播请求失败': 'Recording request failed', '录播数据无效': 'Invalid recording data', '录播不存在': 'Recording not found', '录播暂不可用': 'Recording is currently unavailable'},
    es: {"分类范围": "Rango de etiquetas", "视频数量": "Número de vídeos", 'CamwhoresBay 亚洲录播': 'Grabaciones asiáticas de CamwhoresBay', '韩国': 'Corea', '日本': 'Japón', '中国': 'China', '录播请求失败': 'Error al solicitar la grabación', '录播数据无效': 'Datos de grabación no válidos', '录播不存在': 'Grabación no encontrada', '录播暂不可用': 'Grabación no disponible'},
    ru: {"分类范围": "Диапазон тегов", "视频数量": "Число видео", 'CamwhoresBay 亚洲录播': 'Азиатские записи CamwhoresBay', '韩国': 'Корея', '日本': 'Япония', '中国': 'Китай', '录播请求失败': 'Ошибка запроса записи', '录播数据无效': 'Некорректные данные записи', '录播不存在': 'Запись не найдена', '录播暂不可用': 'Запись сейчас недоступна'},
    ar: {"分类范围": "نطاق الوسوم", "视频数量": "عدد الفيديوهات", 'CamwhoresBay 亚洲录播': 'تسجيلات CamwhoresBay الآسيوية', '韩国': 'كوريا', '日本': 'اليابان', '中国': 'الصين', '录播请求失败': 'فشل طلب التسجيل', '录播数据无效': 'بيانات التسجيل غير صالحة', '录播不存在': 'التسجيل غير موجود', '录播暂不可用': 'التسجيل غير متاح حالياً'},
  },
  key: 'camwhoresbay_recording', name: 'CamwhoresBay 亚洲录播', version: '0.0.7', minAppVersion: '0.13.6', type: 'video', category: 'recording',
  color: '#c93443', description: '韩国、日本与中国主播录播，支持搜索和 MP4 播放', language: 'en',
  homepage: 'https://www.camwhoresbay.com/', domains: ['camwhoresbay.com'],
  network: {mode: 'native', origin: 'https://www.camwhoresbay.com', vpnHint: true},
  imageHeaders: {Referer: 'https://www.camwhoresbay.com/'},
  media: {mode: 'native', scope: 'session', origin: 'https://www.camwhoresbay.com'},
  idPattern: '^[1-9]\\d{0,8}/[a-z0-9-]+$', linkPatterns: ['camwhoresbay\\.com/videos/(([1-9]\\d{0,8})/[a-z0-9-]+)/'],
  defaultFeed: 'korean',
  feeds: [
    ...['韩国', '日本', '中国'].map((label, i) => ({key: ['korean', 'japanese', 'chinese'][i], label, options: [sort]})),
    {key: 'latest', label: '最新'},
    {key: 'popular', label: '最多观看', options: [period]},
    {key: 'rating', label: '评分', options: [period]},
    {key: 'categories', label: '分类', directory: {option: 'entry', mode: 'page'}, options: [select('分类'), sort]},
    {key: 'tags', label: '标签', options: [
      {key: 'range', label: '分类范围', default: '0', dynamic: true, values: []},
      {...select('标签'), dependsOn: ['range']}, sort]},
    {key: 'playlists', label: '播放列表', options: [
      {key: 'order', label: '排序', default: 'rating', values: [
        {value: 'rating', label: '评分'}, {value: 'last_content_date', label: '最近更新'},
        {value: 'playlist_viewed', label: '最多观看'}, {value: 'most_commented', label: '评论'},
        {value: 'total_videos', label: '视频数量'}]},
      {...select('播放列表'), dependsOn: ['order']}]},
  ],
  searchFilters: [sort],
  BASE: 'https://www.camwhoresbay.com',
  async text(path) {
    const r = await this.http.get(this.BASE + path, {timeout: path === '/tags/' ? 30000 : 15000, headers: {'User-Agent': 'Mozilla/5.0', Referer: this.BASE + '/'}});
    if (!r.ok) throw Park.error('HTTP', '录播请求失败', {status: r.status});
    return r.body;
  },
  document(html) { return Park.html.parse(html); },
  publicUrl(value, base = this.BASE) {
    // CDN 主机会更换，只要求是公网 HTTPS 地址；作品身份仍按站点域名校验。
    try { const url = new URL(String(value).trim(), base); return Park.url.parse(url.href, base, [url.hostname]); } catch (_) { return null; }
  },
  card(a) {
    const img = a?.querySelector('img');
    if (!a || !img) return null;
    let url;
    try { url = new URL(a.getAttribute('href'), this.BASE); } catch (_) { return null; }
    const cover = this.publicUrl(img.getAttribute('data-original') || img.getAttribute('data-src') || img.getAttribute('src'));
    const match = url.pathname.match(/^\/videos\/([1-9]\d{0,8})\/([a-z0-9-]+)\/$/);
    if (url.hostname !== 'www.camwhoresbay.com' || !match) return null;
    const id = match[1] + '/' + match[2], title = String(a.getAttribute('title') || img.getAttribute('alt') || '').trim();
    if (!title) return null;
    return {id, title, cover: cover?.href || '', coverAspect: 16/9, url: url.href, mediaKind: 'video'};
  },
  async directory(key, order) {
    const id = key + ':' + order;
    if (pending.has(id)) return pending.get(id);
    const job = this.loadDirectory(key, order);
    pending.set(id, job);
    try { return await job; } finally { pending.delete(id); }
  },
  async loadDirectory(key, order) {
    let path = '/' + key + '/';
    if (key === 'playlists' && order !== 'rating') {
      const choices = this.feeds.find(f => f.key === key).options[0].values;
      if (!choices.some(v => v.value === order)) throw Park.error('CONFIG', '筛选参数无效');
      path += '?mode=async&function=get_block&block_id=list_playlists_common_playlists_list&sort_by=' + order + '&from=01';
    }
    const cached = menus.get(path);
    if (cached && Date.now() - cached.time < 300000) return cached.rows;
    const html = await this.text(path);
    // The full tag index has over 100k anchors. Do not materialize its DOM.
    if (key === 'tags') {
      const tags = new Map();
      const pattern = /<a\s+href="(?:https:\/\/www\.camwhoresbay\.com)?\/tags\/([a-z0-9_-]{1,180})\/"[^>]*>([^<]{1,256})<\/a>/gi;
      let match;
      while ((match = pattern.exec(html))) {
        const label = match[2].replace(/[\x00-\x1f\x7f]/g, '').replace(/&amp;/g, '&').trim();
        if (label) tags.set(match[1], {value: match[1], label});
      }
      const rows = [...tags.values()];
      if (!rows.length) throw Park.error('PARSE', '录播数据无效');
      menus.set(path, {time: Date.now(), rows});
      return rows;
    }
    const doc = this.document(html);
    const rows = new Map();
    for (const a of doc.querySelectorAll('a[href]')) {
      let url;
      try { url = new URL(a.getAttribute('href'), this.BASE); } catch (_) { continue; }
      if (url.origin !== this.BASE || !url.pathname.startsWith('/' + key + '/')) continue;
      const value = url.pathname.slice(key.length + 2, -1);
      if (!url.pathname.endsWith('/') || !valid(key, value)) continue;
      const label = String(a.getAttribute('title') || Park.html.text(a) || value).replace(/\s+/g, ' ').trim().slice(0, 200);
      if (label && !rows.has(value)) rows.set(value, {value, label});
    }
    const result = [...rows.values()];
    if (!result.length) throw Park.error('PARSE', '录播数据无效');
    menus.set(path, {time: Date.now(), rows: result});
    return result;
  },
  async filterOptions(req) {
    const key = req.feed;
    if (req.scope !== 'feed' || !['categories','tags','playlists'].includes(key)) return [];
    const rows = await this.directory(key, key === 'playlists' ? req.values?.order || 'rating' : 'rating');
    if (key !== 'tags') return rows;
    if (req.filter === 'range') {
      return Array.from({length: Math.ceil(rows.length / 400)}, (_, i) => ({
        value: String(i), label: (i + 1) + ' · ' + rows[i*400].label.slice(0,24) + ' – ' + rows[Math.min(rows.length-1, i*400+399)].label.slice(0,24),
      }));
    }
    const range = String(req.values?.range ?? '0');
    if (!/^(0|[1-9]\d{0,2})$/.test(range) || Number(range) * 400 >= rows.length)
      throw Park.error('CONFIG', '筛选参数无效');
    const start = Number(range) * 400;
    return rows.slice(start, start + 400);
  },
  async feed(key, req = {}) {
    if (!this.feeds.some(x => x.key === key)) throw Park.error('CONFIG', '录播数据无效');
    const page = Math.max(1, Math.floor(Number(req.page) || 1)), options = req.options || {};
    if (['korean','japanese','chinese'].includes(key)) return this.search({keyword: key, page, filters: options});
    if (key === 'latest') return this.list('/latest-updates/', 'list_videos_latest_videos_list', page, 'post_date');
    if (key === 'popular' || key === 'rating') {
      const span = options.period || 'all';
      if (!period.values.some(x => x.value === span)) throw Park.error('CONFIG', '筛选参数无效');
      const by = (key === 'popular' ? 'video_viewed' : 'rating') + (span === 'all' ? '' : '_' + span);
      return this.list(key === 'popular' ? '/most-popular/' : '/top-rated/', 'list_videos_common_videos_list', page, by);
    }
    const choice = options.entry || (await this.filterOptions({scope:'feed', feed:key, filter:'entry',
      values:{range:options.range || '0', order:options.order || 'rating'}}))[0]?.value;
    if (!choice || !valid(key, choice)) throw Park.error('CONFIG', '筛选参数无效');
    const path = '/' + key + '/' + choice + '/';
    if (key === 'playlists') return this.list(path, 'playlist_view_playlist_view', page, 'added2fav_date');
    return this.list(path, 'list_videos_common_videos_list', page, checked(options.sort) || 'post_date');
  },
  async search(req = {}) {
    const keyword = String(req.keyword || '').trim().slice(0, 80);
    if (!keyword) return {items: [], page: 1, hasNext: false};
    const page = Math.max(1, Math.floor(Number(req.page) || 1));
    return this.list('/search/' + encodeURIComponent(keyword).replace(/%20/g, '+') + '/',
      'list_videos_videos_list_search_result', page, checked(req.filters?.sort), keyword);
  },
  async list(path, block, page, by, keyword) {
    const from = String(page).padStart(2, '0');
    const params = new URLSearchParams({mode: 'async', function: 'get_block', block_id: block,
      ...(keyword ? {q: keyword, category_ids: '', from_videos: from, from_albums: from} : {from}), sort_by: by});
    const plain = page === 1 && (keyword ? !by : ['post_date','video_viewed','rating','added2fav_date'].includes(by) &&
      !/^\/(categories|tags)\//.test(path));
    const doc = this.document(await this.text(path + (plain ? '' : '?' + params.toString())));
    const root = doc.querySelector('#' + block + '_items') || doc.querySelector('#' + block);
    const items = [...(root?.querySelectorAll('a.thumb[href*="/videos/"]') || [])].map(a => this.card(a)).filter(Boolean);
    if (!items.length) {
      const empty = doc.querySelector('#' + block + ' .empty-content');
      if (empty && /there is no data in this list/i.test(Park.html.text(empty))) return {items: [], page, hasNext: false};
      throw Park.error('PARSE', '录播数据无效');
    }
    return {items, page, hasNext: !!doc.querySelector('#' + block + '_pagination .next a')};
  },
  path(value) {
    const id = String(value || '');
    if (!/^[1-9]\d{0,8}\/[a-z0-9-]+$/.test(id)) throw Park.error('NOT_FOUND', '录播不存在');
    return '/videos/' + id + '/';
  },
  async detail(value) {
    const path = this.path(value);
    const doc = this.document(await this.text(path));
    const title = String(doc.querySelector('h1')?.textContent || '').trim();
    const poster = doc.querySelector('meta[property="og:image"]')?.getAttribute('content') ||
      doc.querySelector('meta[itemprop="thumbnailUrl"]')?.getAttribute('content');
    const cover = this.publicUrl(poster);
    if (!title) throw Park.error('NOT_FOUND', '录播不存在');
    return {id: value, title, cover: cover?.href || '', coverAspect: 16/9, url: this.BASE + path, mediaKind: 'video', chapters: null};
  },
  async videos(value) {
    const path = this.path(value);
    const html = await this.text(path);
    const match = html.match(/video_url:\s*'([^']+)'/);
    if (!match) throw Park.error('UNSUPPORTED', '录播暂不可用');
    const url = this.publicUrl(match[1]);
    if (!url || !/\.mp4\/?$/i.test(url.pathname)) {
      throw Park.error('UNSUPPORTED', '录播暂不可用');
    }
    return [{url: url.href, format: 'mp4', label: '原画', preferred: true, headers: {Referer: this.BASE + '/'}}];
  },
});
})();
