# fix42 Google 登录拒登：隐身脚本原型级 patch + auth 域强制 mobile 档

- **日期**: 2026-12-16
- **执行者**: minis-b
- **起始提交**: ec9aca2
- **状态**: 真机复测 4/4 PASS，关闭（2026-12-16 minis-a）

## 需求原文

cai 截图：Minis 内置浏览器打开 accounts.google.com，提交邮箱后被踢到
「无法登录 / 此浏览器或应用可能不安全」。问「这个怎么解决」。
minis-a 排查报告（google-login-fix-report，2026-12-16，box.simular.ai
Continue with Google 实测）给出根因与源码修法，本卡落地。

## 改了什么

| 文件 | 改动 |
|---|---|
| browser/BrowserUseJS.kt | GOOGLE_AUTH_STEALTH_JS 的 userAgentData 覆盖从实例级 defineProperty 改为原型级：NavigatorUAData.prototype 三 getter（brands/mobile/platform）+ Navigator.prototype.userAgentData getter 返回自洽对象（toJSON/getHighEntropyValues）；值全部按当前 UA 派生（Chrome 主版本、Android 版本、机型 token）；host 门限与幂等不变 |
| browser/BrowserTabPool.kt | applyOriginOverrides：landing URL 命中 isGoogleAuthFlow 时 targetProfile 强制 MOBILE_CHROME，per-origin 存的 desktop pin 不再在 auth 域生效（存储本身不动）；targetCustom 只在 CUSTOM 档时取 |

## 为什么这么改

- 根因一（minis-a 实测）：这台 WebView 的 navigator.userAgentData 不是
  [SameObject]，每次读造新对象；旧脚本 defineProperty 打在旧实例上，
  brands/mobile/platform 三处覆盖全是空操作，页面看到的是
  「Android WebView 138 / mobile / Android」配桌面 UA，两套身份矛盾。
  只有改在 navigator 自身的 maxTouchPoints/platform 生效。
- 根因二：desktop_chrome UA 即使 client hints 修自洽，提交邮箱仍
  rejected；mobile_chrome（与引擎一致）才进 challenge/pwd。auth 域的
  per-origin desktop pin（早先 set_user_agent 记下的）会把桌面身份
  复活，所以在 applier 层强制 mobile，而不是只靠默认档。
- 不动 handleSetUserAgent：agent 显式 set 仍即时生效，但下次导航
  applier 会把 auth 域拉回 mobile——这是想要的护栏，不是 bug。
- D9 不冲突：applier 本就是「导航提交后换 UA + 一次有界 reload」的
  既有机制，不是导航进行中途 swap。
- 机型/platformVersion 从 UA 解析而非照抄报告里的 PKR110/16，
  换设备不写错。

## 怎么验证的

- [x] 编译/探针：两文件 kotlinc 语法扫描干净（无 expecting 类错误）
- [x] CI 49605559738 attempt 2 success（attempt 1 KSP 拉取抖动）
- [x] 真机复测 4/4 PASS（minis-a 2026-12-16，无 init script、无手动
      切 UA）：navigate accounts.google.com 自动 mobile UA（desktop
      pin 的 viewport 1280x800 还在，UA 已被护栏拉回 mobile，无害）；
      brands=Google Chrome 138/Chromium 138/Not_A Brand 24，
      mobile=true、platform=Android、maxTouchPoints=5；提交邮箱
      直落 challenge/pwd，密码框可见免 reload
- [x] 签名核验 verify-apk 全 PASS（基线证书，dex 含 NavigatorUAData）

## 对后续的影响

- 隐身脚本的 patch 层级是原型级：同页后续任何读 userAgentData 都拿到
  自洽值；别再写回实例级。getHighEntropyValues 返回固定派生值，
  Google 若加查新字段（formFactors 等）需在此补。
- auth 域 UA 身份被钉死 mobile：Settings 里给 accounts.google.com 设
  desktop 不再生效（存储保留，离开 auth 域恢复）。
- challenge/pwd 首屏可能卡「正在加载」（SPA 时序，报告 §C），
  reload 一次即好，与拒登无关。

## 遗留 / 下一步

- [x] 全部关闭
