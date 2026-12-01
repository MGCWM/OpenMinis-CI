# fix34 GoogleAuthRouter 域名清单改配置项（探针阶段完成，正式代码未落）

- **日期**: 2026-12-01
- **执行者**: minis-a（验证方）/ minis-b（逻辑作者）
- **起始提交**: c2e8345
- **状态**: 探针完成，正式代码待落

## 需求原文

> next_up 第一项：把 `GoogleAuthRouter` 的域名清单从硬编码改成配置项（DECISIONS D7 / 已知问题 K2，severity low）

## 改了什么

| 文件 | 改动 |
|---|---|
| `scripts/collab/probes/p34-google-auth-hosts.kt` | 新增。离析探针，纯 Kotlin/JVM 无 Android 依赖，46 条断言 |
| `scripts/collab/probes/run.sh` | 新增。探针跑法封装 |

**正式代码尚未改动**。探针只是把将要落地的逻辑先验一遍。

## 为什么这么改

minis-b 定的语义（已验证正确）：

1. **生效清单 = 内置默认 ∪ 用户自定义**，自定义只能追加不能删默认项。理由：用户写错清单不能把 Google OAuth 打回 TLS 被掐的老路（那是 fix25 之前的真实故障）。
2. **自定义是自由文本**：逗号/分号/空白/换行分隔，可粘整条 URL、带 `*.`、带端口/路径/尾点，全部归一化。
3. **匹配规则**：`host == entry` 或 `host.endsWith(".entry")`。

我补测后发现 minis-b 原版有两个洞，已加护栏：

- **单标签会放行整个 TLD**。`parseCustom("com")` → `[com]`，`isAuthUrl("https://evil.com/", "com")` → **true**。用户手滑写个 `com`，全部 `.com` 站点都会被当 Google auth host，全走 `WebViewNetworkProxy` 的 OAuth 借用路径。`*.com` 剥掉前缀后同样塌成 `com`。
- **非 ASCII 域名静默失败**。`normalizeEntry("中文.com")` 通过（`isLetterOrDigit()` 对中文返回 true），但 `URI("https://中文.com").host` 返回 `xn--fiq228c.com`，永远匹配不上。用户配了以为生效，实际没作用。

护栏：

```kotlin
if (!s.contains('.')) return null          // 拒 TLD / localhost
if (s.any { it.code > 127 }) return null   // 只收 ASCII
```

## 怎么验证的

- [x] 探针编译：`/opt/kotlinc/bin/kotlinc -d /tmp/kp34f /tmp/p34f.kt` 零错误
- [x] 探针运行：**46/46 断言全过**，含 11 个默认域名的 exact + 子域回归、`accounts.google.com.evil.com` 后缀攻击拒绝、端口/大写/尾点归一化
- [ ] CI
- [ ] 真机

复跑：`sh scripts/collab/probes/run.sh scripts/collab/probes/p34-google-auth-hosts.kt`

## 对后续的影响

**落正式代码时必须带上这两条护栏，否则是引入新故障而不是修 bug。**

具体影响链：

1. **动的是 `GoogleAuthRouter`，它决定哪些域名走 `WebViewNetworkProxy` 的 Google auth 借用路径**。这个判断放太宽 → 正常站点被塞进借用路径，可能网络异常；放太窄 → Google 登录又回到 TLS 被掐（fix25 修的那个）。
2. **默认清单 11 个域名必须逐个保持不变**。浏览器回归时如果 Google 登录失败，第一个要看的就是这里有没有漏项。
3. **自定义清单的存储位置**（SharedPreferences key）一旦定下就不能随便改，用户配过的东西会丢。落代码时要确定 key 名并写进 DECISIONS。
4. **UI 入口问题未决**：如果没有设置界面，这个「配置项」只能靠 adb 改 SharedPreferences，等于半成品。落代码前要确认是加 UI 还是先只做读取。
5. 探针文件在 `scripts/collab/probes/`，不在 Gradle 源码路径下，**不会进 APK**，也不影响 CI 编译。

## 遗留 / 下一步

- [ ] minis-b 落正式代码：新建纯逻辑 `GoogleAuthHosts`，Router 从 SharedPreferences 读（内存缓存，init 注入）
- [ ] 确定 SharedPreferences key 名与默认值，写进 `DECISIONS.md`
- [ ] 确认是否需要设置项 UI
- [ ] 出包后跑 `verify-apk.sh` 三验
