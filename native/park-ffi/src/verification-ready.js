rule => {
  if (window !== window.top || location.protocol !== 'https:' || location.username || location.password ||
      location.port || document.readyState !== 'complete') return false;
  const html = document.documentElement?.outerHTML || '';
  const bodyText = (document.body && (document.body.innerText || document.body.textContent) || '').replace(/\s+/g, ' ').trim();
  if (!bodyText) return false;
  const plain = html.replace(/<[^>]+>/g, ' ');
  const cfBlocked = /cf-error-details/i.test(html) &&
    /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(plain);
  if (cfBlocked) return false;
  const title = (document.title || '').trim();
  const verifyTitle = /^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(title) ||
    (/cloudflare/i.test(html) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(title));
  if (verifyTitle || /(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html) ||
      document.querySelector('#challenge-form, #cf-challenge-running, #cf-error-details')) return false;
  const view = document.defaultView;
  const hiddenEl = el => {
    if (!el || el.closest('[hidden]') || el.style?.display === 'none') return true;
    if (view && typeof view.getComputedStyle === 'function') {
      const style = view.getComputedStyle(el);
      if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return true;
    }
    if (view && typeof el.getClientRects === 'function') {
      const rects = el.getClientRects();
      if (rects && rects.length === 0) return true;
    }
    return false;
  };
  const readySelector = rule && rule.ready ? rule.ready : '';
  const hasReady = !!(readySelector && document.querySelector(readySelector));
  if (!hasReady) {
    const tsSel = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
    const hasTs = /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html) ||
      !!document.querySelector(tsSel);
    if (hasTs) {
      const widgets = [...document.querySelectorAll(tsSel)];
      const anyVisible = widgets.length === 0 || widgets.some(el => (el.tagName === 'INPUT' && el.type === 'hidden') || !hiddenEl(el));
      if (anyVisible && bodyText.length < 1500 &&
          document.querySelectorAll('article, video, audio').length === 0 &&
          document.querySelectorAll('a[href]').length < 25) return false;
    }
  }
  if (!rule) return true;
  if (readySelector && !hasReady) return false;
  if (rule.gate) {
    const gates = [...document.querySelectorAll(rule.gate)];
    if (gates.length > 0) {
      if (!readySelector) return false;
      if (gates.some(el => !hiddenEl(el))) return false;
    }
  }
  return true;
}
