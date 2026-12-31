Park.__native = Object.freeze({
      // 与 Node 运行器（apps/source-runner/src/index.ts）保持一致。
      authorSearch: true,
      mixedNovel: true,
      request: args => __call('request', args),
      chatRequest: args => __call('chatRequest', args),
      crypto: (op, args) => __call('crypto', { op, args }),
      cookies: (op, args) => __call('cookies', { op, args }),
      persist: (source, data, flush) => __call('persist', { source, data, flush }),
      log(){},
    });
