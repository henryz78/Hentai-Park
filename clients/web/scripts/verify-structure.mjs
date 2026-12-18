import { existsSync, globSync, readFileSync } from 'node:fs';

const required = [
  'apps/web',
  'apps/api',
  'apps/source-runner',
  'apps/task-worker',
  'apps/browser-worker',
  'packages/source-contract',
  'packages/source-runtime',
  'packages/source-host',
  'packages/domain-model',
  'packages/design-system',
];

const missing = required.filter((path) => !existsSync(path));
if (missing.length > 0) {
  console.error(`缺少目录: ${missing.join(', ')}`);
  process.exit(1);
}
if (!readFileSync('.gitignore', 'utf8').split(/\r?\n/).includes('/test/')) {
  throw Error('.gitignore 必须包含 /test/');
}

// 安装依赖时必须已复制所有工作区清单，避免新增子包后漏装依赖。
const dockerfile = readFileSync('Dockerfile', 'utf8');
const deps = dockerfile.split(/^FROM /m).find(stage => /^.* AS deps\s*$/m.test(stage));
if (!deps?.includes('pnpm install')) throw Error('Dockerfile 缺少 deps 依赖安装阶段');
const copies = new Set(deps.split('pnpm install')[0].split(/\r?\n/).map(line => line.trim().replace(/\s+/g, ' ')));
const manifests = globSync(['apps/*/package.json', 'packages/*/package.json']);
for (const file of manifests) {
  const path = file.replaceAll('\\', '/');
  if (!copies.has(`COPY clients/web/${path} ./${path}`)) {
    throw Error(`Dockerfile 需要在 pnpm install 前复制 ${path}`);
  }
}
console.log(`目录结构验证通过（${required.length} 项，${manifests.length} 个工作区清单）`);
