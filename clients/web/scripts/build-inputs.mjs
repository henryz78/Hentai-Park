import { createHash } from 'node:crypto';
import { lstat, readFile, readdir } from 'node:fs/promises';
import { resolve } from 'node:path';

export const buildStamp = 'apps/web/dist/.build-inputs.sha256';

const inputPaths = [
  'Cargo.lock', 'Cargo.toml', 'pubspec.yaml', 'native',
  'assets/sources', 'assets/runtime/park_runtime.js',
  'assets/block-vocabulary.json', 'assets/public-contract.json',
  'assets/search/TSCharacters.txt', 'assets/i18n', 'assets/tag_translations',
  'assets/book-art/drawable-nodpi',
  'clients/web/apps', 'clients/web/packages', 'clients/web/scripts',
  'clients/web/package.json', 'clients/web/pnpm-lock.yaml',
  'clients/web/pnpm-workspace.yaml', 'clients/web/tsconfig.base.json',
  'clients/web/tsconfig.json',
];
const outputDirectories = new Set(['node_modules', 'dist', 'target', 'coverage']);

export async function buildInputFingerprint(repository, inputs = inputPaths) {
  const hash = createHash('sha256');
  async function add(relative) {
    if (relative === 'clients/web/packages/domain-model/src/block-vocabulary.generated.json') return;
    const fullPath = resolve(repository, relative);
    const info = await lstat(fullPath);
    if (info.isDirectory()) {
      const names = await readdir(fullPath);
      for (const name of names.sort()) {
        if (name.startsWith('.') || outputDirectories.has(name) || name.endsWith('.tsbuildinfo')) continue;
        await add(relative + '/' + name);
      }
    } else if (info.isFile()) {
      hash.update(relative).update('\0');
      hash.update(createHash('sha256').update(await readFile(fullPath)).digest());
    }
  }
  for (const relative of inputs) await add(relative);
  return hash.digest('hex');
}
