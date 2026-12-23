  // __ROU_LOADER_START__ 由 tools/build_rouvideo_sources.mjs 同步。
  // 只读取 TanStack Router 的数据字面量，遇到未知语法回退到 DOM。
  parseTsr(html) {
    if (typeof html !== 'string' || html.length > 4 * 1024 * 1024) return null;
    const doc = Park.html.parse(html);
    const script = [...doc.querySelectorAll('script[data-tsr-stream-part]')]
      .find(node => /\$_TSR\.router\s*=/.test(node.textContent || ''));
    const src = script?.textContent || '';
    const match = /\$_TSR\.router\s*=\s*\(\s*\$R\s*=>\s*/.exec(src);
    if (!match) return null;
    let i = match.index + match[0].length, remaining = 100000;
    const n = src.length, refs = new Map();
    const skipWs = () => { while (i < n && /\s/.test(src[i])) i++; };
    const isIdChar = c => !!c && /[A-Za-z0-9_$]/.test(c);
    const parseString = () => {
      const quote = src[i++];
      let out = '';
      while (i < n) {
        const ch = src[i++];
        if (ch === quote) return out;
        if (ch === '\\') {
          const esc = src[i++];
          if (esc === 'n') out += '\n';
          else if (esc === 'r') out += '\r';
          else if (esc === 't') out += '\t';
          else if (esc === 'b') out += '\b';
          else if (esc === 'f') out += '\f';
          else if (esc === 'v') out += '\v';
          else if (esc === '0') out += '\0';
          else if (esc === 'u') {
            if (src[i] === '{') {
              const end = src.indexOf('}', i);
              if (end === -1 || !/^[0-9a-f]{1,6}$/i.test(src.slice(i + 1, end))) throw new Error('bad unicode');
              out += String.fromCodePoint(parseInt(src.slice(i + 1, end), 16));
              i = end + 1;
            } else {
              if (!/^[0-9a-f]{4}$/i.test(src.slice(i, i + 4))) throw new Error('escape');
              out += String.fromCharCode(parseInt(src.slice(i, i + 4), 16));
              i += 4;
            }
          } else if (esc === 'x') {
            if (!/^[0-9a-f]{2}$/i.test(src.slice(i, i + 2))) throw new Error('escape');
            out += String.fromCharCode(parseInt(src.slice(i, i + 2), 16));
            i += 2;
          } else out += esc;
        } else out += ch;
      }
      throw new Error('unterminated string');
    };
    const parseIdent = () => { const s = i; while (i < n && isIdChar(src[i])) i++; return src.slice(s, i); };
    const parseValue = (depth) => {
      if (depth > 64 || --remaining < 0) throw new Error('limit');
      skipWs();
      if (i >= n) throw new Error('end');
      const ch = src[i];
      if (ch === '"' || ch === "'") return parseString();
      if (ch === '{') return parseObject(depth + 1);
      if (ch === '[') return parseArray(depth + 1);
      if (ch === '!') { i++; const d = src[i++]; if (d === '0') return true; if (d === '1') return false; throw new Error('bang'); }
      if (src.startsWith('$R[', i)) {
        i += 3;
        const s = i;
        while (i < n && src[i] >= '0' && src[i] <= '9') i++;
        const idx = Number(src.slice(s, i));
        if (i === s || !Number.isSafeInteger(idx) || src[i++] !== ']') throw new Error('ref');
        skipWs();
        if (src[i] === '=') { i++; const val = parseValue(depth + 1); refs.set(idx, val); return val; }
        return refs.get(idx);
      }
      if (src.startsWith('void 0', i) && !isIdChar(src[i + 6])) { i += 6; return undefined; }
      if (src.startsWith('null', i) && !isIdChar(src[i + 4])) { i += 4; return null; }
      if (src.startsWith('true', i) && !isIdChar(src[i + 4])) { i += 4; return true; }
      if (src.startsWith('false', i) && !isIdChar(src[i + 5])) { i += 5; return false; }
      if (src.startsWith('undefined', i) && !isIdChar(src[i + 9])) { i += 9; return undefined; }
      if (src.startsWith('NaN', i) && !isIdChar(src[i + 3])) { i += 3; return NaN; }
      if (src.startsWith('Infinity', i) && !isIdChar(src[i + 8])) { i += 8; return Infinity; }
      if (src.startsWith('Object.create(null)', i)) { i += 19; return Object.create(null); }
      if (src.startsWith('new Date(', i)) {
        i += 9;
        const value = parseValue(depth + 1);
        skipWs();
        if (src[i++] !== ')') throw new Error('date');
        return new Date(value).toISOString();
      }
      const number = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(src.slice(i, i + 40));
      if (number) {
        i += number[0].length;
        return Number(number[0]);
      }
      throw new Error('token');
    };
    const parseObject = (depth) => {
      const obj = Object.create(null);
      i++;
      while (i < n) {
        skipWs();
        if (src[i] === '}') { i++; return obj; }
        let key;
        if (src[i] === '"' || src[i] === "'") key = parseString();
        else if (src[i] >= '0' && src[i] <= '9') { const s = i; while (i < n && /[0-9.]/.test(src[i])) i++; key = src.slice(s, i); }
        else key = parseIdent();
        skipWs();
        if (!key || src[i++] !== ':') throw new Error('obj');
        obj[key] = parseValue(depth);
        skipWs();
        if (src[i] === ',') i++;
        else if (src[i] !== '}') throw new Error('separator');
      }
      throw new Error('unterminated object');
    };
    const parseArray = (depth) => {
      const arr = [];
      i++;
      while (i < n) {
        skipWs();
        if (src[i] === ']') { i++; return arr; }
        arr.push(parseValue(depth));
        skipWs();
        if (src[i] === ',') i++;
        else if (src[i] !== ']') throw new Error('separator');
      }
      throw new Error('unterminated array');
    };
    try {
      const root = parseValue(0);
      const matches = Array.isArray(root?.matches) ? root.matches : [];
      for (let k = matches.length - 1; k >= 0; k--) {
        const m = matches[k];
        if (m && m.i !== '__root__#' && m.l && typeof m.l === 'object') return m.l;
      }
      return null;
    } catch (_) {
      return null;
    }
  },
  // __ROU_LOADER_END__
