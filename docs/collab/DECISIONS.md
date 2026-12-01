# 已定决策（DECISIONS）

**不要再讨论已定的事。** 要推翻某条，请在 PROTOCOL 第 7 节的流程下改这条，并写明推翻理由。

---

## D1. 移植方向：merge upstream 进 tall2，不改上游

（2026-10，1.15 合并时定）

upstream Android 侧 147k 行 vs tall2 独有 8.9k 行（65 commits）→ 移植上游。

**约定**：
- 我们的改动全部在 `tall2` 上，upstream 只读
- iOS 79 件、deps 4 件（ffmpeg/lame）**全删**，gradle 不引用
- 冲突时**保住我们的功能**（fast-open / fix19 GC 缓存 / fix20 队列 / fix21 vision / fix18 script_file 上游都没有）
- `versionCode = 1500` / `versionName = "1.15-ubuntu"`，**不吃上游版本号**

---

## D2. 出包标准：CI 全绿 + 签名一致 + dex 符号核验

（2026-10 起）

三件缺一不可，只认 A 级证据。基线证书见 PROTOCOL 第 5 节。

**为什么**：fix22 那次 `add_init_script` 的 schema 漏字段，代码"看着对"但 dex 里没符号，装上才发现。核 dex 是唯一能证明代码真进了包的方法。

---

## D3. 逻辑改动必须先跑离析探针

（2026-10 起，fix20 之后成为硬规矩）

大文件（ChatViewModel 1.1MB、BrowserUseManager 200KB）整体编译极慢且错误被级联淹没。做法：

1. 写 `/tmp/pNN.kt` 独立复刻要验证的**表达式/算法**
2. `kotlinc -d /tmp/kpNN /tmp/pNN.kt` 编译
3. `kotlin -cp /tmp/kpNN probe.PNNKt` 跑语义断言

**为什么**：fix29 的引用计数探针"编译过了"，但语义测试才暴露出首借不计数。编译通过 ≠ 逻辑对。

---

## D4. 长会话窗口：cap 800 / step 200 / 免窗 500 / fast-open tail 800

（2026-10，fix23）

基于用户 21 会话实测分布 + flatten 成本模型（cap 800 ≈ 61ms/tick，占 83ms 预算 73%）。

**已确认不是 bug 的现象**：大会话滑到顶没有"加载更早消息"按钮 —— 因为 `toChatMessages()` 会把工具结果行折叠进相邻气泡，8784 行的会话折叠后只有 271 个气泡，全部可见。详见 `docs/collab/LOG.md` 2026-10-27 条目。

---

## D5. Google OAuth 走"WebView 内 + 借本地入口代理"

（2026-11，fix26 定方向，fix27-33 收口）

**不接受**下面这些方向，都已试过并失败：
- ❌ 跳 Custom Tab —— 登录态落在 Chrome 的 cookie jar，回不来 WebView（fix25 之前）
- ❌ 只改 UA/JS 伪装 —— 根因是 TLS 被掐，不是检测（fix25 绕了两轮）
- ❌ per-host 临时切 UA —— 触发无限重载（fix32 翻车）

**当前正确做法**：
1. `ProxyController.setProxyOverride` 把 WebView 指到本地入口的 HTTP front（SOCKS 不行，Chromium 不支持 SOCKS 认证）
2. 借用要有 owner token（fix30），不是计数器（fix29 有首借不计数缺陷）
3. 407 认证最多 3 次，超限 cancel（fix31）
4. UA 用 `UserAgentProfile.initFromWebView()` 派生的真实版本，全局自洽（fix33）

---

## D6. 内存里的固定坐标（防止上下文长了就忘）

| 项 | 值 |
|---|---|
| 仓库 | `/tmp/wk`，分支 `tall2` |
| 远端 ci | `https://github.com/MGCWM/OpenMinis-CI.git` |
| push | `git push https://x-access-token:$GITHUB_TOKEN@github.com/MGCWM/OpenMinis-CI.git tall2` |
| 产物归档 | `/var/minis/attachments/MinisUbuntu_1.15-ubuntu-fixNN_ci.apk` |
| kotlinc | `/opt/kotlinc/bin/kotlinc` |
| 设备 | OnePlus PKR110, Android 16, WebView 138.0.7204.179 |

---

## D7. 已知遗留项（不是 bug，是取舍）

| 项 | 状态 | 说明 |
|---|---|---|
| `X-Requested-With` header 去不掉 | 留着 | API 23+ 无法改请求头；实测未触发 Google 检测 |
| `GoogleAuthRouter` 域名清单硬编码 | 待改 | 加站点要重打包，可改配置项 |
| 桌面 profile 进 Google 域仍切移动 UA | **已删（fix38 / D9）** | 实测桌面 UA 被 Google 接受，交换只剩吃导航的害处 |
| 401/407 之外的认证失败静默 | 保留 | 目前只处理代理认证 |

---

## D8. GoogleAuthRouter 双谓词 + 双清单（fix35/fix34 定版）

（2026-12，fix35 拆分 + fix34 配置项）

- 谓词拆分：`isGoogleAuthFlow(url)`（agent 路径：借入口代理、留在 WebView 内）与 `shouldHandOffToChrome(url)`（用户浏览路径：跳 Chrome Custom Tab）。旧名 `shouldRouteExternally` / `hostIsGoogleAuth` 已删除，禁止再引入单一谓词驱动两种行为（TRAPS #12）。
- 两份自定义清单分开存储，**key 名是磁盘契约，不许改名**：
  - PREFS 文件 `minis_network`（与 NetworkSettingsStore 同文件，MODE_PRIVATE）
  - `google_auth.proxy_borrow_extra_hosts`：agent 借代理清单的额外域名（原始自由文本）
  - `google_auth.chrome_handoff_extra_hosts`：用户浏览跳 Chrome 清单的额外域名（原始自由文本）
- 生效清单 = 内置默认 11 个 ∪ 自定义（只能追加不能删默认）；归一化与护栏（必须含点、只收 ASCII）以 `GoogleAuthHosts` 为准，探针 p34 46 条断言是其规格。
- UI 在 设置 > 网络 > 路由页「Google 登录域名」区：两个输入框分开、各自标注影响路径；默认清单只读展示；「恢复默认」= 清空两个自定义 key。

---

## D9. Google 登录路径禁止 UA 交换（fix38 定版，推翻 D7 的「保留」行）

（2026-12，fix37 验收后定版）

- agent 路径命中 Google 域时**只借代理、不换 UA**：`BrowserUseManager` 不再写 `WebSettings.userAgentString` 做 Google 身份伪装（fix32/fix33 的 `enterGoogleAuthIdentity` / `leaveGoogleAuthIdentity` 已整段删除）。
- 依据（真机证据，minis-a 2026-12-01）：fix33 把真实引擎版本烤进 profile UA 后，UA 与 Sec-CH-UA 自洽，桌面 UA 实测被 Google 接受（走完一步登录流程、返回「找不到此账号」而非「浏览器可能不安全」）。而任何在导航期间写 userAgentString 都会让 Chromium 重启当前文档：fix33 形态下与 commit 竞态吃导航（P0-3），fix37 的「吃掉+重发」形态下重发也被重启吞掉且 leave 还原使下一击再交换，形成稳定坏循环（链接点击 2/2 失败）。
- 若未来 Google 改判必须换 UA：只许在**没有 in-flight 导航**时换（如建 tab 时按目标预设），或用单请求 header UA；禁止在 `shouldOverrideUrlLoading` / `onPageStarted` / `onPageFinished` 里改 UA。
- D7 表中「桌面 profile 进 Google 域仍切移动 UA」一行作废，以本条为准。
