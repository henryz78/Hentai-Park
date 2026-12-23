#!/usr/bin/env node
// 站点插件独立分发，只在构建时共享页面解析器。
import {readFile, writeFile} from 'node:fs/promises';

const root = new URL('../', import.meta.url);
const loader = await readFile(new URL('tools/source-templates/rouvideo-loader.js', root), 'utf8');
const check = process.argv.includes('--check');
for (const key of ['rouvideo', 'rouvideo-drama']) {
  const file = new URL('assets/sources/' + key + '.js', root);
  const code = await readFile(file, 'utf8');
  const start = code.indexOf('  // __ROU_LOADER_START__');
  const end = code.indexOf('  // __ROU_LOADER_END__', start);
  if (start < 0 || end <= start) throw new Error(key + ' 缺少生成位置');
  const output = code.slice(0, start) + loader.trimEnd() + code.slice(end + '  // __ROU_LOADER_END__'.length);
  if (check) {
    if (output !== code) throw new Error(key + ' 的页面解析需要重新生成');
  } else await writeFile(file, output);
}
