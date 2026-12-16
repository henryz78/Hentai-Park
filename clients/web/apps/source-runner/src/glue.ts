// Rust 运行器（native/park-runner）使用的可信胶水层：与 index.ts 共用同一套清单规范化、调用映射与错误规范，
// 在独立的 QuickJS 上下文里运行，与插件的全局对象互不可见，只通过 JSON 字符串交换数据。
// handle() 里的校验逻辑须与 index.ts 保持一致。
import { CAPABILITY_NAMES, operationCapability } from '@hentai-park/source-contract';
import type { PluginManifest } from '@hentai-park/source-contract';
import { normalizeRuntimeManifest, legacyInvocation, normalizePluginError } from '@hentai-park/source-runtime';

let manifest: PluginManifest | undefined;
let setup = false;
const state: Record<string, unknown> = {};

const fail = (code: string, message: string) => Object.assign(new Error(message), { code });

function utf8Length(text: string) {
  let length = 0;
  for (const char of text) {
    const code = char.codePointAt(0)!;
    length += code < 0x80 ? 1 : code < 0x800 ? 2 : code < 0x10000 ? 3 : 4;
  }
  return length;
}

export function capabilityNames() {
  return JSON.stringify(CAPABILITY_NAMES);
}

export function normalizeError(errorJson: string) {
  return JSON.stringify(normalizePluginError(JSON.parse(errorJson)));
}

export function initManifest(rawJson: string, declaredJson: string, availableJson: string) {
  try {
    manifest = normalizeRuntimeManifest(JSON.parse(rawJson), JSON.parse(declaredJson), JSON.parse(availableJson));
    return JSON.stringify({ manifest });
  } catch (error) {
    return JSON.stringify({ error: normalizePluginError(error), debug: String((error as Error)?.stack ?? error) });
  }
}

interface Message {
  id?: string;
  method?: string;
  params?: {
    method?: string;
    params?: unknown;
    expectedManifest?: PluginManifest;
    operation?: string;
    values?: Record<string, string>;
    stateSnapshot?: Record<string, unknown>;
    page?: { url: string; html: string };
    query?: {
      scope: 'feed' | 'search';
      feed?: string;
      filter: string;
      values?: Record<string, string | number | boolean>;
      keyword?: string;
    };
  };
}

/** 校验一次调用并生成交给插件桥的载荷；失败时返回已规范化的错误。 */
export function prepareInvoke(messageJson: string, flagsJson: string) {
  try {
    const msg = JSON.parse(messageJson) as Message;
    const flags = JSON.parse(flagsJson) as { reverseResult: boolean; filterOptions: boolean };
    const current = manifest!;
    const account = msg.method === 'account';
    const reverseResult = msg.method === 'reverseSearchResult';
    const filterOptions = msg.method === 'filterOptions';
    if (!msg.params || (!account && !reverseResult && !filterOptions && (msg.method !== 'invoke' || !msg.params.method))) {
      throw fail('CONFIG', 'invalid invocation');
    }
    if (
      account &&
      (!current.account ||
        !['login', 'status', 'logout', 'enableManaged'].includes(msg.params.operation ?? '') ||
        (msg.params.operation === 'enableManaged' && current.account?.managedAccount !== true))
    ) {
      throw fail('UNSUPPORTED', 'account operation is unavailable');
    }
    if (reverseResult && (current.capabilities?.reverseSearch !== true || !flags.reverseResult)) {
      throw fail('UNSUPPORTED', 'reverse search result parser is unavailable');
    }
    if (filterOptions) {
      const query = msg.params.query;
      const declarations =
        query?.scope === 'feed'
          ? current.feeds?.find((value) => value.key === query.feed)?.options
          : query?.scope === 'search'
            ? current.searchFilters
            : undefined;
      if (!declarations?.some((value) => value.dynamic === true && value.key === query?.filter) || !flags.filterOptions) {
        throw fail('UNSUPPORTED', 'dynamic filter query is unavailable');
      }
    }
    if (
      reverseResult &&
      (!msg.params.page ||
        typeof msg.params.page.url !== 'string' ||
        typeof msg.params.page.html !== 'string' ||
        utf8Length(msg.params.page.html) > 4 * 1024 * 1024)
    ) {
      throw fail('CONFIG', 'invalid reverse search page');
    }
    if (!setup) Object.assign(state, msg.params.stateSnapshot ?? {});

    const expected = msg.params.expectedManifest;
    if (expected && (expected.key !== current.key || expected.version !== current.version)) {
      throw fail('INVALID_MANIFEST', 'loaded plugin identity mismatch');
    }

    const method = account
      ? 'account.' + msg.params.operation
      : reverseResult
        ? 'reverseSearchResult'
        : filterOptions
          ? 'filterOptions'
          : msg.params.method!;

    if (
      !account &&
      !reverseResult &&
      !filterOptions &&
      (!operationCapability(method) || current.capabilities?.[operationCapability(method)!] !== true)
    ) {
      throw fail('UNSUPPORTED', 'capability not declared');
    }

    const invocation = account
      ? { path: method, args: [msg.params.values ?? {}] }
      : reverseResult
        ? { path: 'reverseSearchResult', args: [msg.params.page] }
        : filterOptions
          ? { path: 'filterOptions', args: [msg.params.query] }
          : legacyInvocation(current, method, msg.params.params);

    const payload = JSON.stringify({
      id: msg.id,
      manifestKey: current.key,
      state,
      special: Boolean(account || reverseResult || filterOptions || method.includes('.')),
      method,
      rawParams: msg.params.params ?? null,
      pathName: invocation.path,
      args: invocation.args,
      account,
      operation: msg.params.operation ?? null,
    });
    setup = true;
    return JSON.stringify({ payload });
  } catch (error) {
    return JSON.stringify({ error: normalizePluginError(error) });
  }
}

/** 取得已加载的清单，供 manifest 方法与能力检查使用。 */
export function currentManifest() {
  return JSON.stringify(manifest ?? null);
}
