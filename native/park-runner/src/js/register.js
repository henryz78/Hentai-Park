if (globalThis.__moduleExport) {
      const x = __moduleExport;
      globalThis.__modern = !!(x.manifest || x.implementation);
      globalThis.__definition = x.implementation ? { ...x.manifest, ...x.implementation } : x.manifest ? { ...x.manifest, ...x } : x;
      if (__modern) Park.register(__definition);
    } else {
      globalThis.__definition = Park.__pending;
    }
    if (!__definition) throw Error('plugin did not register');
