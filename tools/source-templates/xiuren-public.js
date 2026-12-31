  // The site's public JNews next/previous widget serves 30 ranked posts
  // per page. Keep its order and hydrate only the current page through REST.
  async function popular(source, req, path) {
    const page = pageNumber(req.page), filters = req.options || {};
    const sort = path === SITE.week ? 'popular_post_week' :
      path === SITE.month ? 'popular_post_month' : 'popular_post';
    let doc, hasNext;
    if (page === 1) {
      const root = Park.html.parse(await source.http.text(SITE.home + path));
      doc = root.querySelector('.jeg_main_content .jeg_pagination_nextprev');
      if (!doc) throw Park.error('PARSE','未找到图片推荐或热门列表');
      hasNext = !!doc.querySelector('.jeg_block_nav .next:not(.disabled)');
    } else {
      const fields = {
        action:'jnews_module_ajax_jnews_block_15', module:'true',
        'data[filter]':0, 'data[filter_type]':'all', 'data[current_page]':page,
        'data[attribute][pagination_number_post][size]':30,
      };
      for (const [k, v] of Object.entries({post_type:'post', content_type:'all',
        number_post:30, post_offset:0, unique_content:'disable', sort_by:sort,
        pagination_mode:'nextprev', paged:1, column_class:'jeg_col_3o3', class:'jnews_block_15'})) {
        fields['data[attribute][' + k + ']'] = v;
      }
      const body = Object.entries(fields).map(([k,v]) => encodeURIComponent(k) + '=' + encodeURIComponent(v)).join('&');
      const response = source.http.ensureOk(await source.http.post(SITE.home + '/?ajax-request=jnews', {
        readOnly:true, headers:{'Content-Type':'application/x-www-form-urlencoded', 'X-Requested-With':'XMLHttpRequest', Referer:SITE.home + path}, body,
      }));
      const result = response.json();
      if (typeof result?.content !== 'string' || typeof result.next !== 'boolean') throw Park.error('PARSE','图集数据格式无效');
      if (!result.next && !result.content.trim()) return {items:[], page, hasNext:false};
      doc = Park.html.parse(result.content);
      hasNext = result.next;
    }
    const slugs = [];
    for (const link of doc.querySelectorAll('article .jeg_post_title a[href]')) {
      const href = link.getAttribute('href');
      if (!hostAllowed(href)) continue;
      const match = /^\/([^/]+)\/$/.exec(new URL(href).pathname);
      if (!match) continue;
      try { const slug = idValue(match[1]); if (!slugs.includes(slug)) slugs.push(slug); } catch (_) { /* Not an album. */ }
    }
    if (!slugs.length || slugs.length > 30) throw Park.error('PARSE','未找到图片推荐或热门列表');
    const params = filtersFor(source, filters), bySlug = new Map();
    const cards = () => slugs.map(slug=>bySlug.get(slug)).filter(Boolean).map(item).filter(Boolean);
    for (let i = 0; i < slugs.length; i += PAGE_SIZE) {
      const {data} = await posts(source, {per_page:PAGE_SIZE, slug:slugs.slice(i,i+PAGE_SIZE).join(','), ...params});
      for (const post of data) {
        if (allowed(source, post, filters)) bySlug.set(idValue(post.slug), post);
      }
      if (i === 0 && slugs.length > PAGE_SIZE) req.onFirstBatch?.(cards());
    }
    return {items: cards(), page, hasNext};
  }
