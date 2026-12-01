# fix35 GoogleAuthRouter 语义拆分（fix34 前置，必须先做）

- **日期**: 2026-12-01
- **执行者**: minis-a（发现）/ minis-b（待落）
- **起始提交**: bd50839
- **状态**: 待做，阻塞 fix34

## 需求原文

> 用户问：配置项要不要带设置界面？

## 发现的问题

`GoogleAuthRouter.shouldRouteExternally()` 这个名字在撒谎——**同一个返回值，两处调用的行为完全相反**。

### 调用点 1：`browser/BrowserUseManager.kt:851`（agent 后台浏览器）

```kotlin
if (GoogleAuthRouter.shouldRouteExternally(urlStr)) {
    WebViewNetworkProxy.beginGoogleAuthOverride(borrowToken)   // 借用入口代理
    enterGoogleAuthIdentity()
    return false      // ← 留在 WebView 内，不外部跳转
}
```

这里 `true` 的含义是「**留在内部，改用借来的代理**」。

### 调用点 2：`ui/preview/WebViewHolder.kt:148` 和 `ui/settings/MinisSkillsBrowserScreen.kt:178`（用户手动浏览）

```kotlin
if (GoogleAuthRouter.shouldRouteExternally(urlStr)) {
    GoogleAuthRouter.openInCustomTab(view.context, urlStr)   // 打开 Chrome
    return true       // ← 拦截加载，跳外部
}
```

这里 `true` 的含义是「**拦截，丢给 Chrome**」。

### 后果

同一个清单，用户加一个自己的域名（比如公司 SSO `sso.company.com`）会同时发生两件事：

1. **agent 用它浏览时**：借用入口代理（那是给 Google 准备的 TLS 绕行通道），公司的 SSO 不需要也不该走这条，可能直接失败。
2. **用户手动点开时**：被拦截，弹到 Chrome 里打开，用户会问"我的网站怎么突然跳出 app 了"。

两个行为都不是用户想要的，而且**没有任何一处 UI 会告诉他这是同一份清单导致的**。

## 改了什么

还没改代码。这条卡记录问题与方案。

## 为什么这么改（方案）

**先拆语义，再做配置项。** 顺序不能反：

```kotlin
// 拆成两个谓词，各自语义单一
fun isGoogleAuthFlow(url: String?): Boolean      // agent 路径：是否借用入口代理
fun shouldHandOffToChrome(url: String?): Boolean // 用户浏览路径：是否外部打开
```

默认两者用同一份内置清单（Google 确实两边都拦），但**自定义清单必须分开**：

| 配置项 | 作用 | 用户什么时候填 |
|---|---|---|
| 「额外借用代理的域名」 | agent 浏览时也走代理借用 | 目标站点和 Google 一样被 TLS 掐 |
| 「交给 Chrome 打开的域名」 | 用户点开时跳外部浏览器 | 该站点在 WebView 里永远登录不了 |

合成一个输入框就等于把两个相反的决定绑在一起，用户无法只选一个。

## 怎么验证的

- [x] 代码确认：三处调用点逐个读过，语义相反（见上）
- [x] 函数名与行为不符已确认（`shouldRouteExternally` 在 agent 路径返回 false）
- [ ] 拆分后需重跑 p34 探针（匹配逻辑不变，只是分两个清单）
- [ ] 真机验证两条路径各自行为

## 对后续的影响

1. **fix34（把清单改配置项）必须在这个之后做**，否则做出来的配置项有两种隐藏行为，用户配错也不知道错在哪。
2. 拆分后 `BrowserUseManager` 和 `WebViewHolder`/`MinisSkillsBrowserScreen` 各自改调用名，**改错了会让 Google 登录再次失败**——这三处都是 fix25→fix33 踩了九轮才通的路径，动之前先读 TRAPS 第 4/5/6 条。
3. `openInCustomTab` 只被用户浏览路径使用，拆分后它的调用方变清楚。
4. 设置 UI 要两个输入框 + 说明文字，不能合并成一个。

## 遗留 / 下一步

- [ ] minis-b 先做拆分（本条），再回到 fix34 做配置项
- [ ] 设置项位置：`ui/settings/NetworkSettingsScreen.kt`，存储层仿 `network/NetworkSettings.kt` 的 `NetworkSettingsStore`（PREFS="minis_network"）
- [ ] 每个输入框旁必须写清楚该清单会影响哪个路径
