ARG BASE_IMAGE=node:24.22.3-bookworm-slim
FROM rust:1.97.1-bookworm AS daemon
ARG TARGETARCH
WORKDIR /app
COPY Cargo.toml Cargo.lock ./
COPY native ./native
COPY clients/linux ./clients/linux
COPY tools/park-bindgen ./tools/park-bindgen
COPY assets/public-contract.json ./assets/
COPY assets/i18n ./assets/i18n
COPY assets/search/TSCharacters.txt ./assets/search/
COPY assets/sources/index.json ./assets/sources/
COPY clients/web/packages/domain-model/src/block-vocabulary.json ./clients/web/packages/domain-model/src/block-vocabulary.json
# BuildKit checks content, but Cargo can treat older source timestamps as unchanged.
# Rebuild workspace crates on a layer miss while retaining third-party dependencies.
RUN --mount=type=cache,id=hpweb-cargo-reg-${TARGETARCH},target=/usr/local/cargo/registry,sharing=locked \
    --mount=type=cache,id=hpweb-cargo-target-${TARGETARCH},target=/app/target,sharing=locked \
    cargo clean --locked --release --workspace && \
    cargo build --release --locked -p park-daemon -p park-runner && \
    mkdir -p /out && cp /app/target/release/park-daemon /app/target/release/park-runner /out/

FROM --platform=$BUILDPLATFORM ${BASE_IMAGE} AS deps
WORKDIR /app/clients/web
RUN npm install -g pnpm@10.33.2
COPY clients/web/.nvmrc clients/web/package.json clients/web/pnpm-lock.yaml clients/web/pnpm-workspace.yaml clients/web/tsconfig.json clients/web/tsconfig.base.json ./
COPY clients/web/packages/design-system/package.json ./packages/design-system/package.json
COPY clients/web/packages/domain-model/package.json ./packages/domain-model/package.json
COPY clients/web/packages/source-contract/package.json ./packages/source-contract/package.json
COPY clients/web/packages/source-host/package.json ./packages/source-host/package.json
COPY clients/web/packages/source-runtime/package.json ./packages/source-runtime/package.json
COPY clients/web/apps/api/package.json ./apps/api/package.json
COPY clients/web/apps/browser-worker/package.json ./apps/browser-worker/package.json
COPY clients/web/apps/source-runner/package.json ./apps/source-runner/package.json
COPY clients/web/apps/task-worker/package.json ./apps/task-worker/package.json
COPY clients/web/apps/web/package.json ./apps/web/package.json
RUN --mount=type=cache,id=hpweb-pnpm-store,target=/root/.local/share/pnpm/store \
    pnpm install --frozen-lockfile

FROM deps AS prod-deps
# 清空后重装：直接 --prod 会把构建工具留在 node_modules/.pnpm。前端依赖已打包进 dist，运行时用不到。
RUN --mount=type=cache,id=hpweb-pnpm-store,target=/root/.local/share/pnpm/store \
    rm -rf node_modules apps/*/node_modules packages/*/node_modules && \
    CI=true pnpm install --prod --frozen-lockfile --offline --filter '!@hentai-park/web' --filter '!@hentai-park/design-system'

FROM deps AS build
COPY clients/web/packages ./packages
COPY clients/web/apps ./apps
COPY clients/web/scripts ./scripts
COPY assets /app/assets
COPY pubspec.yaml /app/pubspec.yaml
RUN node scripts/build.mjs --external-daemon
RUN --mount=type=cache,id=hpweb-pnpm-store,target=/root/.local/share/pnpm/store \
    CI=true pnpm install --prod --frozen-lockfile --offline && \
    find packages apps -name 'src' -type d -prune -exec rm -rf '{}' +

FROM ${BASE_IMAGE} AS runtime
ARG TARGETARCH
ARG APT_MIRROR=""
ENV PARK_RUNNER=rust NODE_ENV=production HOST=0.0.0.0 PORT=8787 DATA_DIR=/data DOWNLOAD_DIR=/data/downloads WEB_SESSION_MODE=server PLAYWRIGHT_BROWSERS_PATH=/opt/browsers
WORKDIR /app/clients/web
COPY --from=prod-deps --chown=node:node /app/clients/web/node_modules ./node_modules
COPY --from=prod-deps --chown=node:node /app/clients/web/apps/browser-worker/node_modules ./apps/browser-worker/node_modules
RUN --mount=type=cache,id=hpweb-apt-${TARGETARCH},target=/var/cache/apt,sharing=locked \
    --mount=type=cache,id=hpweb-playwright-${TARGETARCH},target=/browser-cache \
    if [ -n "$APT_MIRROR" ] && [ -f /etc/apt/sources.list.d/debian.sources ]; then sed -i "s|deb.debian.org|$APT_MIRROR|g" /etc/apt/sources.list.d/debian.sources; fi && \
    apt-get update && apt-get install -y --no-install-recommends tini ca-certificates && \
    PLAYWRIGHT_BROWSERS_PATH=/browser-cache node ./apps/browser-worker/node_modules/playwright/cli.js install --no-shell chromium && \
    mkdir -p /opt/browsers && cp -a /browser-cache/chromium-* /browser-cache/ffmpeg-* /opt/browsers/ && \
    node ./apps/browser-worker/node_modules/playwright/cli.js install-deps chromium && \
    rm -rf /var/lib/apt/lists/* && \
    mkdir -p /data /var/lib/park-keys && chown -R node:node /var/lib/park-keys /data /opt/browsers /app
COPY --from=build --chown=node:node /app/pubspec.yaml /app/pubspec.yaml
COPY --from=build --chown=node:node /app/clients/web/.nvmrc /app/clients/web/package.json /app/clients/web/pnpm-workspace.yaml ./
COPY --from=build --chown=node:node /app/clients/web/assets ./assets
COPY --from=build --chown=node:node /app/clients/web/scripts ./scripts
COPY --from=build --chown=node:node /app/clients/web/packages ./packages
COPY --from=build --chown=node:node /app/clients/web/apps ./apps
COPY --from=daemon --chown=node:node /out/park-daemon ./apps/api/dist/park-daemon
COPY --from=daemon --chown=node:node /out/park-runner ./apps/source-runner/dist/park-runner
# 固定脚本预编译成字节码，插件进程启动时不必每次重新编译。
RUN ./apps/source-runner/dist/park-runner --precompile assets/runtime
# 大块缓冲用完即还给系统，并限制 glibc 的分配区数量，减少主服务用过之后占着不放的内存。
ENV MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=131072 MALLOC_TRIM_THRESHOLD_=131072
USER node
VOLUME ["/data"]
EXPOSE 8787
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/$PORT && printf 'GET /health HTTP/1.1\\r\\nHost: 127.0.0.1\\r\\nConnection: close\\r\\n\\r\\n' >&3 && read -r _ code _ <&3 && [ \"$code\" = 200 ]"]
ENTRYPOINT ["/usr/bin/tini", "-s", "--"]
CMD ["node", "--max-semi-space-size=4", "scripts/start-web.mjs"]
