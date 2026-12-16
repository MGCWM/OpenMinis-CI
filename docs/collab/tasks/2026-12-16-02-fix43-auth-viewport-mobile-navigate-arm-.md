# fix43 auth 域 viewport 钉 mobile + 冷 navigate 预 arm borrow

- **日期**: 2026-12-16
- **执行者**: minis-b
- **起始提交**: 4abf5ab
- **状态**: 真机复测 3/3 PASS，关闭（2026-12-16 minis-a）

## 需求原文

cai 问「浏览器还什么需要优化的地方吗」，minis-b 列三件（auth viewport
残留 / 冷 navigate borrow 预 arm / minis:// 预览），cai 选「做 1+2，
打 fix43」。

## 改了什么

| 文件 | 改动 |
|---|---|
| browser/BrowserTabPool.kt | applyOriginOverrides：auth 域且无 session/global 自定义 viewport 时，wantW/wantH 钉 MOBILE_CHROME 尺寸（412x915），per-origin desktop pin 的 1280x800 不再残留 |
| browser/BrowserUseManager.kt | navigate() 与 loadURL() 在 loadUrl 前若目标命中 isGoogleAuthFlow 先 beginGoogleAuthOverride(borrowToken) 预 arm；日志 "cold navigate/loadURL, borrow pre-armed" |

## 为什么这么改

- fix42 复测实锤：UA 已 mobile、viewport 仍 1280x800。身份只钉一半，
  Google 下次可能拿 viewport 当信号；与 UA 同一护栏一并钉。
  session/global 自定义 viewport 是 agent 显式选择，不覆盖。
- borrow 原只在 shouldOverrideUrlLoading arm，程序化 loadUrl 不触发
  该回调：agent 冷 navigate / 地址栏直达 / 新 tab 初始 URL 到 Google
  auth 域时直连拨号，封锁网络第一跳 TLS reset（fix38 审计遗留）。
  预 arm 与点击路径同一机制；onPageStarted 落非 auth 域自动归还，
  对称性不变。ProxyController 异步生效，预 arm 给它提前量。
- loadURL 调用方：tab 创建初始 URL、BrowserSheet 地址栏——都是
  agent 浏览器面（stay-in-WebView 路径），arm 正确；用户预览面
  WebViewHolder 不走这里，Custom Tab 交接不受影响。

## 怎么验证的

- [x] 编译/探针：两文件 kotlinc 语法扫描干净
- [x] CI 49614048160 attempt 1 success
- [x] 真机复测 3/3 PASS（minis-a 2026-12-16）：viewport 412x915
      （innerWidth/Height 一致，身份全 mobile）；logcat cold
      loadURL + cold navigate pre-armed 均触发（当前无 non-Direct
      scope，staying direct，符合预期）；邮箱提交落 challenge/pwd。
      封锁网络下 borrow 实效仍待有条件时验；pwd 首屏偶发 Loading
      需 reload，SPA 时序已知问题
- [x] 签名核验 verify-apk 全 PASS（dex 含 borrow pre-armed）

## 对后续的影响

- auth 域身份三件套（UA/client hints/viewport）全部 mobile 自洽；
  自定义 viewport 仍可覆盖，agent 截图需求不被堵。
- 冷加载 auth URL 多一次 begin 调用：owner 集合幂等，与点击路径
  重复 arm 无害；归还仍靠 onPageStarted/shouldOverride 的 end。

## 遗留 / 下一步

- [x] 关闭；minis://workspace 预览未指派，pwd 首屏偶发 Loading 未修
