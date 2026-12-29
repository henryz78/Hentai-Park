// 从上游响应区分挑战页、明确封禁和普通页面，供原生网络和受控浏览器共用。
import { createRequire } from 'node:module';

// 只有响应里出现验证组件时才需要解析，按需加载可让主进程少占约 10 MB。
const require = createRequire(import.meta.url);
const parseHTML = (html: string) => (require('linkedom') as typeof import('linkedom')).parseHTML(html);

/** The baseline recognises challenge pages, not arbitrary scripts in successful API responses. */
export function firewallPage(body:string):boolean {
  if(!body.includes('cf-error-details'))return false;
  const plain=body.slice(0,65536).replace(/<[^>]+>/g,' ');
  return /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(plain);
}
// Playwright 直接序列化这个函数。静态响应使用无脚本 DOM，已渲染文档以实际布局为准。
export function inspectVerificationDocument(input: { readySelector?: string; doc?: Document }) {
  const doc = input.doc ?? document;
  const live = !input.doc;
  const html = doc.documentElement?.outerHTML ?? '';
  const text = (doc.body?.innerText || doc.body?.textContent || '').trim();
  const widgets = doc.querySelectorAll('iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]');
  let embedded = false;
  if (widgets.length || /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b/i.test(html)) {
    const visible = (el: Element) => {
      // 原生端也将单独残留的响应字段视为待确认，除非已出现插件声明的正文。
      const responseField = el.matches('input[type="hidden"]');
      if (!responseField && live && !el.getClientRects().length) return false;
      for (let node: Element | null = responseField ? el.parentElement : el; node; node = node.parentElement) {
        const style = live ? getComputedStyle(node) : (node as HTMLElement).style;
        if (node.hasAttribute('hidden') || style?.display === 'none' || style?.visibility === 'hidden' ||
            (style?.opacity && Number(style.opacity) === 0)) return false;
      }
      return true;
    };
    let ready = false;
    if (input.readySelector) {
      try { ready = !!doc.querySelector(input.readySelector); }
      catch { /* 静态解析器可能不支持部分浏览器选择器，留给实际页面判断。 */ }
    }
    embedded = !ready && (!widgets.length || Array.from(widgets).some(visible)) &&
      text.replace(/\s+/g, ' ').length < 1500 && !doc.querySelector('article,video,audio') &&
      doc.querySelectorAll('a[href]').length < 25;
  }
  return {
    html, embedded, hasText: !!text, ready: doc.readyState, type: doc.contentType,
    url: live ? location.href : '', documentId: live ? performance.timeOrigin : 0,
  };
}

export function embeddedTurnstileHtml(body:string, readySelector?:string):boolean {
  const sample=body.slice(0,65536);
  if(!/challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(sample))return false;
  const doc = parseHTML(sample).document;
  if (!doc.documentElement) return false;
  return inspectVerificationDocument({ doc, readySelector }).embedded;
}
export function challengePage(body:string):boolean {
  if(firewallPage(body))return false;
  const title=/<title[^>]*>([^<]*)<\/title>/i.exec(body)?.[1]??'';
  return /^\s*(?:Just a moment|Attention Required)\b/i.test(title)||
    /cloudflare/i.test(body)&&/^\s*(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)(?:[\s.…!！]|$)/i.test(title)||
    /(?:window\.)?_cf_chl_opt\s*=|id\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(body)||
    !body.includes('<')&&/^\s*(?:Just a moment|Attention Required)\b/i.test(body);
}
export function responseChallenge(response:{status:number;headers:Record<string,string>;body:string;embedded?:boolean;readySelector?:string},native=false):'BLOCKED'|'CLOUDFLARE'|undefined {
  const {status,headers,body}=response;
  // 认证与付费状态由原业务处理，即使页面含有验证组件也不发起人工重读。
  if(status===401 || status===402)return;
  const isHtml=/text\/html/i.test(headers['content-type']??'');
  const embedded = () => response.embedded ?? (isHtml && embeddedTurnstileHtml(body, response.readySelector));
  if((status===403||isHtml)&&(!native||/cloudflare/i.test(headers.server??''))&&firewallPage(body))return 'BLOCKED';
  // 200 也可能是挑战文档或极简内嵌 Turnstile 拦截页；普通页面侧边组件由 embeddedTurnstileHtml 排除。
  if(native&&![403,429,503].includes(status)){
    if(headers['cf-mitigated']==='challenge'||(isHtml &&
      (/(?:window\.)?_cf_chl_opt\s*=|<form\b[^>]*\bid=["']challenge-form["']|\bid=["']cf-challenge-running["']/i.test(body.slice(0,65536)) ||
        embedded())))return 'CLOUDFLARE';
    return;
  }
  if(headers['cf-mitigated']==='challenge'||(!native||/cloudflare/i.test(headers.server??''))&&challengePage(native?body.slice(0,4096):body))return 'CLOUDFLARE';
  if(embedded())return 'CLOUDFLARE';
}
