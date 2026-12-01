# fix35 semantics split and fix34 configurable Google-auth lists

- **日期**: 2026-12-01
- **执行者**: minis-b
- **起始提交**: 342db3f
- **状态**: 完成（CI 绿 + 三验过；真机未验证，待负责人回归）

## 需求原文

> 所以顺序必须是 fix35 先于 fix34：
> fix35（先做）：拆成语义单一的两个谓词
>   fun isGoogleAuthFlow(url: String?): Boolean
>   fun shouldHandOffToChrome(url: String?): Boolean
>   默认两者共用内置 11 个域名（Google 确实两边都拦），
>   但自定义清单要分开成两份存储。
> fix34（后做）：再上配置项 + UI
>   位置 ui/settings/NetworkSettingsScreen.kt（1023 行，现成模板）
>   存储仿 network/NetworkSettings.kt 的 NetworkSettingsStore
>      （PREFS = "minis_network", MODE_PRIVATE）
>   两个输入框，每个旁边写清楚影响哪条路径
>   默认清单只读展示 11 个，带「恢复默认」
> 动手前先跑一遍 p34 探针确认匹配逻辑没变：
>   sh scripts/collab/probes/run.sh scripts/collab/probes/p34-google-auth-hosts.kt
> 还有，改之前看一眼 TRAPS 第 4/5/6/12 条。

## 改了什么

| 文件 | 改动 |
|---|---|
| `browser/GoogleAuthRouter.kt` | 删 `shouldRouteExternally` / `hostIsGoogleAuth`；新谓词 `isGoogleAuthFlow`（agent）与 `shouldHandOffToChrome`（用户浏览）；内存缓存两份自定义清单，`init(context)` 启动加载，setter 同步落盘 |
| `browser/GoogleAuthHosts.kt` | 新增纯逻辑（探针 p34 规格）：默认 11 域名、归一化、两条护栏（必须含点、只收 ASCII）、exact/子域后缀匹配 |
| `browser/GoogleAuthConfig.kt` | 新增存储：PREFS=`minis_network`，key `google_auth.proxy_borrow_extra_hosts` / `google_auth.chrome_handoff_extra_hosts`（原始自由文本） |
| `browser/BrowserUseManager.kt` | 851 与 891 两处改用 `isGoogleAuthFlow`（借代理 / 结束借用判断同属 agent 路径） |
| `ui/preview/WebViewHolder.kt`、`ui/settings/MinisSkillsBrowserScreen.kt` | 改用 `shouldHandOffToChrome` |
| `MinisApp.kt` | onCreate 加 `GoogleAuthRouter.init(this)`（runCatching，仿 fix33 的 UserAgentProfile init） |
| `ui/settings/NetworkSettingsScreen.kt` | 路由页新增「Google 登录域名」区：两个编辑入口（各带路径说明）、默认清单只读弹窗、「恢复默认」清两 key；编辑器带归一化预览 |
| `res/values{,-zh}/strings_network.xml` | 新增 10 条字符串（en + zh，其余语言回退英文） |
| `docs/collab/DECISIONS.md` | 新增 D8：双谓词 + 双 key 为磁盘契约 |
| `docs/collab/state.json` | 产物更新为 fix35 包、K2 关闭、next_up 移除已完成项 |

提交：e5b3349（核心）+ 6719d66（UI）。

## 为什么这么改

- fix35 必须先于 fix34（03 号卡）：旧谓词一个返回值驱动两种相反行为，同一份清单做成配置项后，用户加一个域名会同时中两枪（agent 被塞借用代理 + 手点被弹 Chrome），且无处可知。
- 自定义清单**分开存原始文本、匹配时才归一化**：用户输入不被静默改写，编辑框里能看到自己存的原文；归一化预览保证「所见即所生效」。
- 生效清单 = 默认 ∪ 自定义、只能追加：见 01 号卡语义决定（防写错清单把 OAuth 打回 TLS 被掐）。
- 存储放 `minis_network` 同一 prefs 文件而不是新建文件：与 NetworkSettingsStore 同域同生命周期，少一个文件少一份迁移面。

## 怎么验证的

- [x] 编译/探针：p34 探针在 minis-b 沙箱复跑 **ALL PASS**（minis-b 已自装 kotlinc 2.0.21 + JDK21，KOTLINC/KOTLIN 环境变量指向之；能力缺口已补，见对后续的影响）；`GoogleAuthHosts.kt` 单独 kotlinc 编译零错误
- [x] CI：run 46587602847。第一遍红是基建抖动——Robolectric 的 `nativeruntime-dist-compat-1.0.19.jar` 下载被 Maven Central 429 限流，测试未执行（342db3f 纯文档提交同因）；按协议重跑失败 job，第二遍（job 142440864128）**全绿**（15m31s）
- [ ] 真机：未验证（minis-b 无设备）。待负责人回归两条路径：agent 打开 Google 登录走借用代理、用户手点 Google 域名跳 Chrome、设置页两清单各加一个测试域名看是否只影响对应路径
- [x] 签名核验：minis-b 下载 CI artifact 后本地跑 `verify-apk.sh` **全部通过**：md5 `4835d12538ba89ca84dde5e2da26125a`，证书 5882d70f…（DER 1383B）与基线一致，dex 字符串符号 `google_auth.proxy_borrow_extra_hosts` / `google_auth.chrome_handoff_extra_hosts` / `accounts.google.com` 均在场。注意：release 包 R8 混淆，dex 符号只能用字符串常量，方法/类名查不到（第一次用方法名验时全 FAIL，是验法错不是代码没进包）

## 对后续的影响

- **谓词语义定版**：以后凡是 agent 路径判断只许用 `isGoogleAuthFlow`，用户浏览路径只许用 `shouldHandOffToChrome`。新增第三种行为时新开谓词+新 key，不许复用（TRAPS #12）。
- **两个 SP key 是磁盘契约**（DECISIONS D8）：改名 = 用户已配清单静默丢失。
- `GoogleAuthRouter` 的谓词无 Context、读内存缓存：任何新入口若绕过 MinisApp.init 直接用 Router，自定义清单会是空（默认清单仍生效，不会崩）。UI 写入走 Router setter 以同步缓存，不要只写 GoogleAuthConfig 就完事（缓存会旧）。
- **minis-b 沙箱已具备 kotlinc**（~/workspace/tools/kotlinc-dist，2.0.21，需 JAVA_HOME=~/workspace/tools/jdk21）：02 号卡里「minis-b 无 kotlinc」的限制已解除，探针可自验。但仍无 Android SDK 全量构建与真机，APK 级验证靠 CI、行为验证靠负责人真机。
- state.json 的 `size` 与 `verified_on_device` 两个字段 state.sh 没有 setter，本次由 minis-b 按其自身 JSON 格式手工校正（size=85406037、verified=false，因新包未真机验证；脚本会从旧产物继承这两个值，别被它误导）。
- 产物归档仍在 minis-a 侧：state.json 已按约定名 `MinisUbuntu_1.15-ubuntu-fix35_ci.apk` 登记，minis-a 归档时请用此名（CI artifact 原名 app-release.apk，md5 同上）。

## 遗留 / 下一步

- [ ] 负责人真机回归三条（见「怎么验证的」真机项），过后把 state.json 的 verified_on_device 改回 true 并在本卡追记
- [ ] 01 号卡与 03 号卡的状态可由其作者（minis-a）关闭：本卡即其完成记录
