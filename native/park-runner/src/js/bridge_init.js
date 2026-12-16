// Rust 宿主按长度处理字符串，二进制串无需转义；保留 __escBin/__unescBin 只为与 Node 运行器的脚本一致。
    const __escBin = s => String(s);
    const __unescBin = s => s;
    globalThis.btoa = s => __hostBtoa(__escBin(s));
    globalThis.atob = s => __unescBin(__hostAtob(String(s)));
    function __bytesToB64(input) {
      if (!input) return '';
      const u8 = ArrayBuffer.isView(input)
        ? new Uint8Array(input.buffer, input.byteOffset, input.byteLength)
        : input instanceof ArrayBuffer
          ? new Uint8Array(input)
          : new Uint8Array(0);
      if (u8.byteLength === 0) return '';
      let bin = '';
      const step = 0x8000;
      for (let i = 0; i < u8.length; i += step) {
        bin += String.fromCharCode.apply(null, u8.subarray(i, i + step));
      }
      return __hostBtoa(__escBin(bin));
    }
    function __b64ToBytes(b64) {
      if (!b64) return new Uint8Array(0);
      const bin = __unescBin(__hostAtob(b64));
      const out = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
      return out;
    }
    globalThis.TextDecoder = class TextDecoder {
      constructor(label = 'utf-8', options = {}) {
        this.encoding = __hostNormalizeEncoding(String(label).trim());
        this.fatal = Boolean(options && options.fatal);
        this.ignoreBOM = Boolean(options && options.ignoreBOM);
      }
      decode(input) {
        if (input === undefined) return '';
        const flags = (this.fatal ? 1 : 0) | (this.ignoreBOM ? 2 : 0);
        return __unescBin(__hostTextDecode(this.encoding, __bytesToB64(input), flags));
      }
    };
    globalThis.TextEncoder = class TextEncoder {
      get encoding() { return 'utf-8'; }
      encode(input = '') {
        return __b64ToBytes(__hostTextEncode(__escBin(input)));
      }
    };
    if (!globalThis.crypto) {
      globalThis.crypto = Object.freeze({
        randomUUID: () => __hostRandomUUID(),
        getRandomValues(typedArray) {
          if (!ArrayBuffer.isView(typedArray) || typedArray.byteLength > 65536) {
            throw new TypeError('Failed to execute getRandomValues');
          }
          const raw = __b64ToBytes(__hostRandomBase64(typedArray.byteLength));
          new Uint8Array(typedArray.buffer, typedArray.byteOffset, typedArray.byteLength).set(raw);
          return typedArray;
        },
      });
    }
    globalThis.__bridge = {
      out: [],
      pending: new Map(),
      results: new Map(),
      sequence: 0,
      settle(id, isError, payloadJson) {
        const pending = __bridge.pending.get(id);
        if (!pending) return;
        __bridge.pending.delete(id);
        const value = JSON.parse(payloadJson);
        if (isError === '1') {
          pending.reject(Object.assign(new Error(value.message || 'host operation failed'), value));
        } else {
          pending.resolve(value);
        }
      },
      drainOut() {
        if (__bridge.out.length === 0) return '[]';
        const out = __bridge.out;
        __bridge.out = [];
        return JSON.stringify(out);
      },
      drainResults() {
        if (__bridge.results.size === 0) return '[]';
        const out = [...__bridge.results.values()];
        __bridge.results.clear();
        return JSON.stringify(out);
      },
      invoke(payloadJson) {
        const p = JSON.parse(payloadJson);
        Promise.resolve().then(async () => {
          if (!globalThis.__setupPromise) {
            globalThis.__setupPromise = Park.setup(p.manifestKey, p.state, { waitForInit: true }).catch(err => {
              globalThis.__setupPromise = undefined;
              throw err;
            });
          }
          await globalThis.__setupPromise;
          const result = globalThis.__modern && !p.special
            ? { ok: true, value: await __definition[p.method].call(__definition, p.rawParams) }
            : await Park.invoke(p.manifestKey, p.pathName, p.args, p.id);
          if (!result.ok) throw result.error;
          await __definition.store?.flush?.();
          if (p.account && (p.operation === 'login' || p.operation === 'enableManaged')) {
            const status = await Park.invoke(p.manifestKey, 'account.status', [], p.id);
            if (!status.ok) throw status.error;
            return status.value;
          }
          return p.account && p.operation === 'logout' ? { loggedIn: false } : result.value;
        }).then(
          result => __bridge.results.set(p.id, { id: p.id, result }),
          error => __bridge.results.set(p.id, {
            id: p.id,
            error: {
              code: error?.code || 'PARSE',
              message: 'Plugin operation failed',
              status: error?.status,
              retryable: error?.retryable,
              diagnostics: error?.diagnostics,
              // 公开读取的确认地址由宿主核对实际请求与站点声明，不直接发给界面。
              confirmationUrl: ['resolveGameResource','feed','search','searchLink','metadataSearch','detail','metadataDetail','voiceDirectory'].includes(p.pathName) && error?.code === 'CONFIRM_REQUIRED'
                && typeof error.url === 'string' && error.url.length <= 8192 ? error.url : undefined,
              details: error?.details,
            },
          })
        );
      }
    };
    globalThis.__call = (operation, args) => new Promise((resolve, reject) => {
      const id = String(++__bridge.sequence);
      __bridge.pending.set(id, { resolve, reject });
      __bridge.out.push({ id, operation, args });
    });
    globalThis.setTimeout = (callback, delay, ...args) => {
      const id = ++__bridge.sequence;
      __call('sleep', { delay: Math.max(0, Math.min(Number(delay) || 0, 30000)), timer: id }).then(() => callback(...args));
      return id;
    };
    globalThis.clearTimeout = id => __bridge.out.push({ id: String(++__bridge.sequence), operation: 'clearTimer', args: { timer: id } });
    globalThis.console = Object.freeze({ log(){}, error(){}, warn(){}, info(){} });
