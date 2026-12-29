## 中文

### 改进

- Web 验证窗口会提示页面是否就绪，并区分需要登录、访问被拒绝和请求过于频繁等情况。连接短暂中断后，窗口会尝试恢复画面。
- Web 会给加载较慢的验证页面更多时间。完成验证后，可在原页面重试受阻的读取，搜索时保留其他结果和翻页位置。
- Web 连续浏览同一站点时会减少重复加载。站点要求稍后再试时，应用会在等待期间减少重复请求。

### 修复

- 修复了 Web 同时加载多个页面或翻页时，部分站点的会话可能意外失效的问题。
- 修复了 Web 加载封面时可能清除同一站点其他页面登录状态的问题。
- 修复了 Web 可能将含有隐藏验证组件的正常页面误判为需要验证的问题。

## English

### Improvements

- The Web verification window now tells you when a page is ready and distinguishes sign-in requests, access denials and rate limits. It also tries to restore the view after a brief disconnection.
- Web gives slow verification pages more time to load. After verification, you can retry the interrupted request without losing other search results or your place in the list.
- Web reloads fewer pages as you browse a site and reduces repeat requests when the site asks you to wait.

### Fixes

- Fixed an issue that could cause Web to lose a site session when loading several pages at once or moving to the next page.
- Fixed an issue where loading cover images on Web could sign you out of other pages on the same site.
- Fixed an issue where Web could prompt for verification on a normal page with a hidden verification widget.
