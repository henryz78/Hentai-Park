// Runs in the host's isolated script world on its own empty document.
const p = JSON.parse(payload);
const controller = new AbortController();
const timeout = setTimeout(() => controller.abort(), p.timeoutMs || 30000);
try {
  const headers = new Headers(p.headers || {});
  const referrer = headers.get('referer');
  headers.delete('referer');
  headers.delete('origin');
  const response = await fetch(p.url, {
    method: p.method,
    headers,
    referrer: referrer || undefined,
    body: p.body ?? undefined,
    credentials: p.credentials || 'same-origin',
    redirect: 'manual',
    signal: controller.signal
  });
  if (response.type === 'opaqueredirect') return JSON.stringify({error: 'BLOCKED'});
  const chunks = [];
  const reader = response.body?.getReader();
  let size = 0;
  while (reader) {
    const {done, value} = await reader.read();
    if (done) break;
    size += value.length;
    if (size > (p.maxBytes || 16777216)) {
      await reader.cancel();
      return JSON.stringify({error: 'LIMIT'});
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.length;
  }
  let confirmationRequired = false;
  let hiddenGate = false;
  let firewallBlocked = false;
  let challenge = false;
  const type = response.headers.get('content-type') || '';
  if ([200,403,429,503].includes(response.status) && /^text\/html\b/i.test(type)) {
    if (response.headers.get('cf-mitigated')?.trim().toLowerCase() === 'challenge') {
      confirmationRequired = true;
      challenge = true;
    }
    const charset = /charset\s*=\s*["']?([^;"'\s]+)/i.exec(type)?.[1];
    let decoder;
    try { decoder = new TextDecoder(charset); } catch { decoder = new TextDecoder(); }
    const html = decoder.decode(bytes.subarray(0, 2097152));
    const sample = html.slice(0, 65536);
    firewallBlocked = response.status === 403 && /cf-error-details/i.test(sample) &&
      /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(sample.replace(/<[^>]+>/g, ' '));
    if (!firewallBlocked) {
      const embedded = /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(sample);
      if (embedded || (p.confirmation?.selector && size <= 2097152)) {
        const doc = new DOMParser().parseFromString(html, 'text/html');
        const ready = p.confirmation?.readySelector && doc.querySelector(p.confirmation.readySelector);
        const gates = p.confirmation?.selector ? Array.from(doc.querySelectorAll(p.confirmation.selector)) : [];
        hiddenGate = Boolean(gates.length && ready && gates.every(el => el.closest('[hidden]') || el.style.display === 'none'));
        confirmationRequired ||= gates.length > 0 && !hiddenGate;
        if (embedded && !ready && !doc.querySelector('article, video, audio') && doc.querySelectorAll('a[href]').length < 25) {
          doc.querySelectorAll('script, style').forEach(el => el.remove());
          if (doc.body.textContent.replace(/\s+/g, ' ').trim().length < 1500) {
            confirmationRequired = true;
            challenge = true;
          }
        }
      }
      if (/(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(sample)) {
        confirmationRequired = true;
        challenge = true;
      }
    }
  }
  const binary = [];
  for (let i = 0; i < size; i += 32768) {
    binary.push(String.fromCharCode(...bytes.subarray(i, i + 32768)));
  }
  return JSON.stringify({status: response.status, url: response.url, headers: Object.fromEntries(response.headers),
    bodyBase64: btoa(binary.join('')), confirmationRequired, hiddenGate, firewallBlocked, challenge, userAgent: navigator.userAgent});
} catch (error) {
  return JSON.stringify({error: error.name === 'AbortError' ? 'RECEIVE_TIMEOUT' : 'NETWORK'});
} finally {
  clearTimeout(timeout);
}
