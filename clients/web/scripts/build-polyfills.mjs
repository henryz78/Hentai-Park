import {createRequire} from 'node:module';
import {dirname,join,resolve} from 'node:path';
import {mkdir,readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const root=fileURLToPath(new URL('../',import.meta.url));

// 插件在没有 JIT 的 QuickJS 里执行，linkedom 内置的 HTML 分词器逐字符走状态机，占去解析列表页的大部分时间。
// 构建时只替换下面几处热点，结果与原实现逐字一致；linkedom 版本锁定，找不到原文就让构建失败，不静默退回。
const linkedomPatches=[
  [/    fastForwardTo\(c\) \{\n[\s\S]*?\n    \}\n/,`    fastForwardTo(c) {
        const at = this.buffer.indexOf(String.fromCharCode(c), this.index + 1 - this.offset);
        this.index = (at < 0 ? this.buffer.length - 1 : at) + this.offset;
        return at >= 0;
    }
`],
  // 正文、引号内的属性值和各种名称用 indexOf / 正则一次跳到下一个有意义的字符，再交给原来的状态方法。
  // 两个查找位置都缓存到用过为止，满篇实体的长文本也只扫描一遍。
  [/    parse\(\) \{\n        while \(this\.shouldContinue\(\)\) \{\n[\s\S]*?\n        this\.cleanup\(\);\n    \}\n/,`    parse() {
        const { buffer, offset } = this, size = buffer.length;
        const find = (text, from) => { const at = buffer.indexOf(text, from); return at < 0 ? size : at; };
        let amp = -1, stopText, stopAt = -1;
        while (this.shouldContinue()) {
            const state = this.state, at = this.index - offset, stop = tokenStops[state];
            if (stop !== undefined) {
                if (amp < at) amp = find('&', at);
                if (stopAt < at || stopText !== stop) { stopAt = find(stop, at); stopText = stop; }
                this.index = (amp < stopAt ? amp : stopAt) + offset;
            } else if (state === State.InTagName || state === State.InAttributeName || state === State.InClosingTagName) {
                nameEnd.lastIndex = at;
                this.index = (nameEnd.test(buffer) ? nameEnd.lastIndex - 1 : size) + offset;
            }
            if (this.index - offset >= size) break;
            this[tokenSteps[state]](buffer.charCodeAt(this.index - offset));
            this.index++;
        }
        this.cleanup();
    }
`],
  [/class Tokenizer \{/,`const nameEnd = /[=\\/> \\n\\t\\f\\r]/g;
const tokenStops = { [State.Text]: '<', [State.InAttributeValueDq]: '"', [State.InAttributeValueSq]: "'" };
const tokenSteps = Object.values(State).reduce((steps, state) => {
    if (typeof state === 'number') steps[state] = 'state' + State[state].replace(/Dq$/, 'DoubleQuotes').replace(/Sq$/, 'SingleQuotes').replace(/Nq$/, 'NoQuotes');
    return steps;
}, []);
class Tokenizer {`],
  // 解析时只整理 class 属性的空白和重复项，classList 首次读取时再建。
  [/(  knownSiblings\(end\[PREV\], attribute, end\);\n  if \(attribute\.name === 'class'\)\n)    element\.className = value;\n/,`  knownSiblings(end[PREV], attribute, end);
  if (attribute.name === 'class' && /\\s/.test(value))
    attribute[VALUE] = [...new Set(value.split(/\\s+/))].filter(Boolean).join(' ');
`],
  // 每个节点原本都预建一张监听器表，改为首次监听时才建。
  [/    wm\.set\(this, new Map\);\n/,''],
  [/    const map = wm\.get\(this\);\n    if \(!map\.has\(type\)\)/,`    if (!wm.has(this)) wm.set(this, new Map);
    const map = wm.get(this);
    if (!map.has(type))`],
  [/    const map = wm\.get\(this\);\n    if \(map\.has\(type\)\)/,`    const map = wm.get(this);
    if (map?.has(type))`],
];
const patchLinkedom={name:'linkedom-hot-paths',setup(build){
  build.onLoad({filter:/linkedom[\\/]worker\.js$/},async({path})=>{
    let contents=await readFile(path,'utf8');
    for(const [pattern,replacement] of linkedomPatches){
      if(contents.match(new RegExp(pattern.source,'g'))?.length!==1)throw Error('linkedom changed: '+pattern);
      contents=contents.replace(pattern,()=>replacement);
    }
    return {contents};
  });
}};

export async function buildPolyfills(output) {
  const sourceRequire = createRequire(new URL('../apps/source-runner/package.json', import.meta.url));
  const { build } = sourceRequire('esbuild');
  await mkdir(dirname(output), { recursive: true });
  // URL, URLSearchParams, and DOMParser come from polyfills; TextDecoder/TextEncoder/atob/btoa/crypto
  // are backed by host ICU & Buffer bridges inside source-runner for full multi-charset support (GBK, Shift-JIS, EUC-JP, Big5, UTF-8).
  await build({
    stdin: {
      contents:
        "import URL from 'core-js-pure/actual/url/index.js'; import URLSearchParams from 'core-js-pure/actual/url-search-params/index.js'; import {DOMParser} from 'linkedom/worker'; Object.assign(globalThis,{URL,URLSearchParams,DOMParser});",
      resolveDir: join(root, 'apps/source-runner'),
      sourcefile: 'runtime-polyfills.js',
    },
    bundle: true,
    platform: 'browser',
    format: 'iife',
    plugins: [patchLinkedom],
    outfile: output,
    logLevel: 'warning',
  });
}
if(process.argv[1] && resolve(process.argv[1])===fileURLToPath(import.meta.url)) await buildPolyfills(resolve(process.argv[2]));
