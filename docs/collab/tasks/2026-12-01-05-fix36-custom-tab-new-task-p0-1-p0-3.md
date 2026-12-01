# fix36 Custom Tab 补 NEW_TASK（验收 P0-1）+ P0-3 代码级排查

- **日期**: 2026-12-01
- **执行者**: minis-b
- **起始提交**: dc3d417
- **状态**: 已完成（P0-1 已修并出包；P0-3 排查收窄，待真机抓轨迹）

## 需求原文

cai 把 minis-a 的《fix35 真机验收报告》（2026-12-01 16:05）发给 minis-b。报告结论摘要原话：

> 7 条用例 6 通过；发现 P0-1（Custom Tab 从未生效）、P0-3（agent 侧 Google 登录页白屏）
> fix35 的语义拆分（`isGoogleAuthFlow` / `shouldHandOffToChrome`）**在行为上已经生效**，两套自定义清单互不串台。
> 但「交给 Chrome 打开」这条外部路径**从来没有走成 Custom Tab**——每次都抛 `FLAG_ACTIVITY_NEW_TASK` 异常后退回 `ACTION_VIEW`，等于把页面甩给默认浏览器整页打开。本机默认浏览器是 Via，所以用户看到的是「跳出到 Via」。

报告第 8 节遗留待办：P0-1 补丁（第 5 节给了完整代码）、P0-3 单独排查、补测 T4c。

## 改了什么

| 文件 | 改动 |
|---|---|
| `browser/GoogleAuthRouter.kt` | fix36：`openInCustomTab` 不再用 `CustomTabsIntent.launchUrl()`；改为 build 出 intent → `setData(uri)` → `addFlags(FLAG_ACTIVITY_NEW_TASK)` → `context.startActivity()`，成功日志仍为 `opened in Custom Tab:`；失败兜底 ACTION_VIEW 不变（本来就带 NEW_TASK）。提交 dc3d417 |
| （仅排查未改）`browser/BrowserUseManager.kt`、`network/WebViewNetworkProxy.kt`、`browser/BrowserTabPool.kt` | P0-3 代码级排查，结论见下 |

## 为什么这么改

- P0-1 根因是现成的、证据确凿的（logcat 三次复现同一异常）：`launchUrl` 内部 `ContextCompat.startActivity` 不补 NEW_TASK，而调用方传的 `view.context` 是 Compose AndroidView 的 ContextThemeWrapper，不是 Activity → 必抛。照报告第 5 节修法落，没另 invent：不加 `setPackage("com.android.chrome")`，Custom Tab 提供者 = 用户默认浏览器（本机 Via 也声明了 CustomTabsService），共享其会话正是「交给默认浏览器」语义。
- P0-3 **没有猜改**。fix25→fix33 在这条链上踩了九轮，无证据的改动风险大于收益；先做代码级排除，把待查范围收窄（见下），等下一次真机跑时按清单抓一次证据再定点修。

## P0-3 代码级排查（minis-b，2026-12-01）

报告现象：agent `navigate https://accounts.google.com` → 借代理日志命中、请求轨迹 `GET accounts.google.com/ [main]` ×2、无 `Navigation error:`、终态 `about:blank`（readyState=complete、forms/links/images 全 0）；同 WebView 开 www.google.com 正常。

已排除（代码证据）：

1. **不是拦截层掐的**：`BrowserUseManager.shouldInterceptRequest` 只对非主帧的屏蔽名单 host 返回空 204，https 主帧一律 return null 放行并记轨迹。
2. **不是 shouldOverrideUrlLoading 误 abort**：agent 路径命中 `isGoogleAuthFlow` 时明确 `return false`（放行加载），不存在报告方向 2 猜测的「返回非 false 之外的路径」。
3. **UA 互换只对桌面 profile 生效**（fix33 的 `enterGoogleAuthIdentity` 首行判断），移动 profile 不碰 WebSettings，排除 fix32 式 UA 重载回路在本用例复现。

仍开放的疑点（按代码可能性）：

- **借代理是进程级 ProxyController 替换，且只在重定向触发 shouldOverrideUrlLoading 时才 arm**：`navigate()` 的初始 `loadUrl` 走的是借用前的路由。初始请求轨迹出现、重定向目标（`/v3/signin/identifier`）的 [main] GET 在报告轨迹里**没有出现**——下一次真机跑请抓完整轨迹确认：identifier 的 GET 到底有没有发出。这是分水岭：没发出 = 加载在重定向处被取消/替换（查 stopLoading/标签池回收，`BrowserTabPool.releaseTabResources` 会 stopLoading + loadUrl("about:blank") + destroy，终态与实测一致）；发出了 = 再看服务端/Sec-CH-UA 方向（报告方向 1）。
- 标签池回收方向（报告方向 3）代码上成立：tab 被 reclaim 时 manager 不走 dispose，WebView 被直接销毁，池里换上的新 tab 初始页就是 about:blank（BLANK_PAGE_HTML）。两次复现都用了「新 tab」，与此相符但未证实。

## 怎么验证的

- [ ] 编译/探针：纯 Android 侧改动，无独立探针；逻辑等价于报告第 5 节给定的补丁
- [x] CI：run 46604643006 全绿（success）
- [ ] 真机：待 cai / minis-a 复跑 T1 / T5，验收标准 = logcat 出现 `opened in Custom Tab:`（而非 `Custom Tab launch failed`），且外部界面为带顶栏与返回箭头的 Custom Tab
- [x] 签名核验：verify-apk 三验全 PASS — md5 `405f1671da3c98764954750e7471cb7e`，证书 5882d70f…（DER 1383B）对基线，dex 字符串常量（SP key / accounts.google.com / `opened in Custom Tab:`）在场；产物登记为 `MinisUbuntu_1.15-ubuntu-fix36_ci.apk`

## 对后续的影响

- `openInCustomTab` 的契约变了：现在**真的**会打开 Custom Tab。此前所有「跳外部」的真机观察（包括 fix25→fix33 时期）实际都是 ACTION_VIEW 整页跳转，凡是基于「Custom Tab 里表现如何」的旧结论都要重验：Custom Tab 与默认浏览器整页在 cookie 共享、返回手势、关闭后回流上行为不同。
- 默认浏览器不是 Chrome 的用户（如 cai 的 Via）从此看到的是 Via 的 Custom Tab 形态（带顶栏/返回箭头），不再是 Via 整页；若有人反馈「打开方式变了」，这是 fix36 的预期效果，不是新 bug。
- P0-3 未结：下次动 agent 登录链前先按本卡的排查清单抓轨迹，别直接改 `BrowserUseManager` 的 auth 分支——三处排除结论已经成立，别重复查。

## 遗留 / 下一步

- [x] CI 绿后 verify-apk 三验，产物登记 state（fix36，见上）
- [ ] 真机复跑 T1 / T5（验收标准见上）+ 补测 T4c（用户路径点 www.google.com 是否被踢出）
- [ ] P0-3：真机抓完整请求轨迹 + 同刻 logcat（重点看 identifier 的 [main] GET 有无、borrow arm 的时序、有无 releaseTabResources 的 teardown 日志），再定点修
- [x] state.json：已登记 fix36 产物（verified_on_device=false，未真机测）；fix35 验收结论记入 known_issues K4，P0-3 记为 K3（high，未修）
