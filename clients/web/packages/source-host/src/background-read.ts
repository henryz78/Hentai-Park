import { AsyncLocalStorage } from 'node:async_hooks';

// 首页后台自动加载的读取：不为它启动浏览器。已有共享浏览器可以复用，没有时返回需要验证，等用户手动重试再启动。
export const backgroundRead = new AsyncLocalStorage<true>();
