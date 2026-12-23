import {createRequire} from 'node:module';
import {dirname,join,resolve} from 'node:path';
import {mkdir} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';

const root=fileURLToPath(new URL('../',import.meta.url));
// 把 Rust 运行器用的胶水层（清单规范化、调用映射、错误规范）打包成单个脚本；入口是 tsc 编译后的 apps/source-runner/dist/glue.js。
export async function buildGlue(output) {
  const sourceRequire = createRequire(new URL('../apps/source-runner/package.json', import.meta.url));
  const { build } = sourceRequire('esbuild');
  await mkdir(dirname(output), { recursive: true });
  await build({
    // 胶水层只用到 URL，自带一份即可，不必在它的上下文里再执行整套 polyfills（含 HTML 解析库）。
    stdin: {
      contents: "import URL from 'core-js-pure/actual/url/index.js'; globalThis.URL=URL; export * from './dist/glue.js';",
      resolveDir: join(root, 'apps/source-runner'),
    },
    bundle: true,
    platform: 'neutral',
    format: 'iife',
    globalName: '__glue',
    outfile: output,
    logLevel: 'warning',
  });
}
if(process.argv[1] && resolve(process.argv[1])===fileURLToPath(import.meta.url)) await buildGlue(resolve(process.argv[2]));
