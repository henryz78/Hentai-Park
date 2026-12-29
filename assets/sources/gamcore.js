(function () {
  'use strict';
  const BASE = 'https://gamcore.com';
  const feeds = {
    latest: '/new', popular: '/best', games: '/games', html: '/html_games', flash: '/flash',
    chinese: '/chinese', hentai: '/hentai_games', rpg: '/rpg_maker',
  };
  const orders = [
    {value: 'best', label: '推荐'},
    {value: 'popular', label: '热门'},
    {value: 'top_rated', label: '评分'},
    {value: 'top_favourites', label: '收藏'},
    {value: 'best_this_week', label: '本周推荐'},
    {value: 'popular_this_week', label: '本周热门'},
    {value: 'top_rated_this_week', label: '本周评分'},
    {value: 'top_favourites_this_week', label: '本周收藏'},
    {value: 'last_rated', label: '最近评分'},
  ];
  const fail = () => Park.error('PARSE', '加载失败');
  let titleIndex;
  // 搜索框的公开联想词表，按原站顺序搜索标题。不执行远端脚本。
  async function searchTitles(source, query, page) {
    if (!titleIndex || Date.now() - titleIndex.time >= 300000) {
      const body = await source.http.text(BASE + '/ajax/search_tokens.js');
      if (body.length > 2 * 1024 * 1024) throw fail();
      const data = /^\s*var\s+t\s*=\s*(\[[\s\S]*\])\s*;?\s*$/.exec(body);
      if (!data) throw fail();
      let rows;
      try { rows = JSON.parse(data[1].replace(/\\'/g, "'")); } catch (_) { throw fail(); }
      if (!Array.isArray(rows) || !rows.length || rows.length > 30000) throw fail();
      const titles = new Map();
      for (const row of rows) {
        if (!Array.isArray(row) || typeof row[0] !== 'string' || !/^[a-z0-9_]{1,150}$/i.test(row[0]) ||
            typeof row[1] !== 'string' || !row[1].trim() || row[1].length > 512) continue;
        titles.set(row[0], Park.html.unescape(row[1]).trim());
      }
      if (!titles.size) throw fail();
      titleIndex = {time: Date.now(), titles};
    }
    const needle = query.toLowerCase(), offset = (page - 1) * 30, items = [];
    let count = 0;
    for (const [id, title] of titleIndex.titles) {
      if (!title.toLowerCase().includes(needle)) continue;
      if (count++ < offset) continue;
      if (items.length === 30) return {items, page, hasNext: true};
      const folder = /^\d/.test(id) ? 'a' : id[0].toLowerCase();
      const cover = BASE + '/f/w/' + folder + '/' + id + '.webp';
      items.push({id, title, cover, mediaKind: 'game', contentDomain: 'onlineGame'});
    }
    return {items, page, hasNext: false};
  }
  function pageOf(value) {
    const page = Number(value || 1);
    if (!Number.isSafeInteger(page) || page < 1 || page > 100000) throw Park.error('CONFIG', '访问受限');
    return page;
  }
  function idOf(value) {
    const id = String(value || '');
    if (!/^[a-z0-9_]{1,150}$/i.test(id)) throw Park.error('NOT_FOUND', '内容不存在');
    return id;
  }
  function siteUrl(value) {
    if (!value) return '';
    try {
      const url = new URL(value, BASE);
      return url.protocol === 'https:' && url.hostname === 'gamcore.com' && !url.port && !url.username && !url.password ? url.href : '';
    } catch (_) { return ''; }
  }
  function gameUrl(value) {
    try {
      const url = new URL(value, BASE);
      return url.protocol === 'https:' && !url.port && !url.username && !url.password &&
        (url.hostname === 'fgn.cdn.serverable.com' || url.hostname.endsWith('.fgn.cdn.serverable.com')) ? url.href : '';
    } catch (_) { return ''; }
  }
  const meta = (doc, name) => doc.querySelector(`meta[${name}]`)?.getAttribute('content')?.trim() || '';
  const text = node => (node?.textContent || '').trim();
  function items(doc) {
    return [...doc.querySelectorAll('.all_items .item')].map(row => {
      const a = row.querySelector('h3 a[href^="/games/"]');
      const match = /^\/games\/([a-z0-9_]+)$/i.exec(a?.getAttribute('href') || '');
      if (!match || !text(a)) return null;
      const image = row.querySelector('.image img[src]');
      return {id: match[1], title: text(a), subtitle: text(row.querySelector('.text p')),
        cover: siteUrl(image?.getAttribute('src') || ''), mediaKind: 'game', contentDomain: 'onlineGame'};
    }).filter(Boolean);
  }
  function results(doc, page, search = false) {
    const container = doc.querySelector('.all_items');
    if (!container) throw fail();
    const rows = items(doc);
    const noResults = search && !!container.querySelector('#search-form') &&
      [...container.querySelectorAll('p')].some(p => /did not match anything/i.test(text(p)));
    if (!rows.length && !noResults) throw fail();
    const hasNext = [...doc.querySelectorAll('a[href]')].some(a => {
      try { return new URL(a.getAttribute('href'), BASE).searchParams.get('page') === String(page + 1); }
      catch (_) { return false; }
    });
    return {items: rows, page, hasNext};
  }
  Park.register({
    key: 'gamcore', name: 'Gamcore', version: '0.0.6', minAppVersion: '0.13.0',
    type: 'game', category: 'onlineGame', color: '#F5681B',
    description: '在线 HTML 与 Flash 游戏，支持分类和搜索', homepage: BASE, language: 'multi',
    domains: ['gamcore.com'], network: {mode: 'auto', vpnHint: true},
    linkPatterns: ['https?://(?:www\\.)?gamcore\\.com/games/([a-z0-9_]+)'],
    idPattern: '^([a-z0-9_]+)$', idExample: 'orbeffect',
    defaultFeed: 'popular',
    feeds: [
      {key: 'popular', label: '热门', options: [{key: 'sort', label: '排序', default: 'best', values: orders}]},
      {key: 'latest', label: '最新'}, {key: 'games', label: '全部'},
      {key: 'html', label: 'HTML'}, {key: 'flash', label: 'Flash'},
      {key: 'chinese', label: '中文'}, {key: 'hentai', label: 'Hentai'},
      {key: 'rpg', label: 'RPG Maker'},
    ],
    i18n: {
      'zh-Hant': {"本周推荐": "本週推薦", "本周评分": "本週評分", "本周收藏": "本週收藏", "最近评分": "最近評分", '在线 HTML 与 Flash 游戏，支持分类和搜索': '線上 HTML 與 Flash 遊戲，支援分類和搜尋'},
      ja: {"本周推荐": "今週のおすすめ", "本周评分": "今週の高評価", "本周收藏": "今週のお気に入り数", "最近评分": "最近評価された作品", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'HTML と Flash のオンラインゲーム、カテゴリと検索に対応'},
      ko: {"本周推荐": "이번 주 추천", "本周评分": "이번 주 높은 평점", "本周收藏": "이번 주 즐겨찾기순", "最近评分": "최근 평가순", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'HTML 및 Flash 온라인 게임, 분류와 검색 지원'},
      en: {"本周推荐": "Recommended this week", "本周评分": "Top rated this week", "本周收藏": "Most saved this week", "最近评分": "Recently rated", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'Online HTML and Flash games with categories and search'},
      es: {"本周推荐": "Recomendados esta semana", "本周评分": "Mejor valorados esta semana", "本周收藏": "Más guardados esta semana", "最近评分": "Valorados recientemente", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'Juegos HTML y Flash en línea con categorías y búsqueda'},
      ru: {"本周推荐": "Рекомендации недели", "本周评分": "Лучшие по оценкам за неделю", "本周收藏": "Чаще в избранном за неделю", "最近评分": "Недавно оценённые", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'Онлайн-игры HTML и Flash с категориями и поиском'},
      ar: {"本周推荐": "توصيات الأسبوع", "本周评分": "الأعلى تقييمًا هذا الأسبوع", "本周收藏": "الأكثر حفظًا هذا الأسبوع", "最近评分": "آخر التقييمات", '在线 HTML 与 Flash 游戏，支持分类和搜索': 'ألعاب HTML وFlash عبر الإنترنت مع تصنيفات وبحث'},
    },
    async document(url) {
      const response = this.http.ensureOk(await this.http.get(url));
      if (!siteUrl(response.url || url)) throw fail();
      const doc = Park.html.parse(response.body);
      if (new URL(url).pathname === '/search' && !doc.querySelector('.all_items') &&
          /captcha/i.test(response.body) && /challenge/i.test(response.body)) {
        throw Park.error('BLOCKED', '访问受限');
      }
      return doc;
    },
    async feed(key, {page = 1, options = {}} = {}) {
      page = pageOf(page);
      if (!Object.hasOwn(feeds, key)) throw Park.error('CONFIG', '访问受限');
      const order = options.sort || 'best';
      if (key === 'popular' && !orders.some(v => v.value === order)) throw Park.error('CONFIG', '筛选参数无效');
      const url = new URL(key === 'popular' ? '/' + order : feeds[key], BASE);
      if (page > 1) url.searchParams.set('page', page);
      return results(await this.document(url.href), page);
    },
    async search({keyword, page = 1} = {}) {
      page = pageOf(page);
      const q = String(keyword || '').trim();
      if (!q || q.length > 200) throw Park.error('CONFIG', '访问受限');
      const url = new URL('/search', BASE);
      url.searchParams.set('q', q);
      if (page > 1) url.searchParams.set('page', page);
      if (titleIndex && Date.now() - titleIndex.time < 300000) return searchTitles(this, q, page);
      try {
        return results(await this.document(url.href), page, true);
      } catch (error) {
        if (error.code !== 'BLOCKED' && (error.code !== 'HTTP' || error.status !== 403)) throw error;
        return searchTitles(this, q, page);
      }
    },
    async detail(value, preview) {
      const id = idOf(value), url = BASE + '/games/' + id;
      const doc = await this.document(url);
      const title = text(doc.querySelector('h1')) || meta(doc, 'property="og:title"');
      if (!title || !doc.querySelector('#game')) throw fail();
      const cover = preview?.id === id && preview.cover ? siteUrl(preview.cover) : '';
      return {id, title, url, cover, description: meta(doc, 'itemprop="description"'),
        mediaKind: 'game', contentDomain: 'onlineGame'};
    },
    async onlineGame(value) {
      const id = idOf(value), doc = await this.document(BASE + '/games/' + id);
      const iframe = doc.querySelector('#game iframe#nf_game');
      const frame = gameUrl(iframe?.getAttribute('src') || '') || gameUrl(iframe?.getAttribute('data-src') || '');
      if (frame) return {kind: 'html', url: frame, resourceDomains: ['fgn.cdn.serverable.com']};
      const scripts = [...doc.querySelectorAll('#game script')];
      const swf = scripts.map(script => /player\.load\(["']([^"']+\.swf(?:\?[^"']*)?)["']\)/i.exec(script.textContent || '')?.[1]).find(Boolean);
      const ruffle = scripts.map(script => script.getAttribute('src')).find(src => /\/ruffle[^/]*\/ruffle\.js(?:\?|$)/i.test(src || ''));
      const url = gameUrl(swf || ''), player = gameUrl(ruffle || '');
      if (url && player) return {kind: 'flash', url, player};
      throw Park.error('UNSUPPORTED', '该游戏暂不支持，请在原站打开');
    },
  });
})();
