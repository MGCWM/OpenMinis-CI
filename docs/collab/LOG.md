# 工作日志（LOG）

**追加式，只许在末尾加，不许改别人的条目。** 每条固定四段：改了什么 / 为什么 / 怎么验证 / 下一步 + 坑。

新条目用 `scripts/collab/log.sh "标题" "正文"` 生成，格式自动对齐。

---

## 2026-10-27 · fix23b → 定位"加载更多按钮不出现"

**改了什么**：`ChatViewModel` 加四处 `PerfLongCtx.step` 打点（fastOpen 判定 / tailRows / tailFold / backfillDone）。
**为什么**：用户三次报大会话滑到顶无按钮，旧日志成功路径零输出，无法定位。
**怎么验证**：用户开 141e / 3e65 各一次，日志四行全出。
**结论**：**不是 bug**。`toChatMessages()` 把工具结果行折叠进相邻气泡，8784 行 → 271 气泡，全部低于 500 免窗线，整个会话本就全可见。用户滑到的"顶"经 sessions-cli 核对是 10-03 09:48 的真实首条。
**下一步**：无。fix23b 打点保留（零逻辑改动）。

---

## 2026-10-28 · fix24 —— spill 文件生命周期 + document-start handle 释放

**改了什么**：`spillLargeInlineScript` 文件名改 UUID、调用点 try/finally 删文件；新增 `releaseDocumentStartArtifacts()`，`dispose()` 和 `BrowserTabPool.releaseTabResources()` 双调用。
**为什么**：复检发现 ① 同毫秒时间戳文件名互相覆盖且永不删除 ② 池子回收路径直接 `webView.destroy()` 从不走 `dispose()`，handle 泄漏。
**怎么验证**：离析探针四场景（不碰撞/零残留/legacy purge/幂等）；CI 40621873721 绿；dex +504 字节与 67 行新增吻合。
**下一步**：无。

---

## 2026-10-28 · 合并 upstream（Tailscale exit-node 修复）

**改了什么**：merge `upstream/main` → `tall2`（commit `e13af984`）。唯一冲突是 `build.gradle.kts` 版本号，保留我们的 1500。
**为什么**：upstream 1.15 后只有 2 个实质提交，`ee718c66` 修 exit node 拨号/DNS/离线检测。
**怎么验证**：CI 40736151911 绿；Go so 里 `the exit node is offline (host is down)` 和 `nethub.ExitOnlineReporter` 在场。
**下一步**：无。

---

## 2026-11-18 · fix25→fix33 全链路 —— Google OAuth 打通

**改了什么**（九个提交，按依赖顺序）：

| commit | 内容 |
|---|---|
| fix25 `6dc60a66` | OAuth 改 WebView 内 + 三层伪装（方向错，但留下 stealth JS 骨架） |
| fix26 `dab8d3f8`+`30f4cb7c` | **真根因**：借本地入口代理（ProxyController） |
| fix27 `40b81ef5` | 借用失败不回滚 / 两条销毁路径不归还 / 借用期间配置被吞 |
| fix28 `c5640b1a` | Tailscale+Direct 时借用选错 scope |
| fix29 `22c0d339` | 引用计数（有缺陷） |
| fix30 `44785526` | **owner-token 模型**替换计数器 |
| fix31 `3dd6e890` | 407 认证重试上限 3 次 |
| fix32 `60641bea` | 真实版本 UA（引入 reload bug） |
| fix33 `7336b23f` | **运行时派生真实 UA，全局自洽**（治本） |

**为什么**：用户报 Google 登录转圈/检测页/打不开。逐层扒出：TLS 被掐 → 代理借用机制五个缺陷 → UA/hints 版本矛盾 → onPageStarted 改 UA 引发无限重载。
**怎么验证**：每版 CI 绿 + 证书字节级一致 + dex 符号核验 + 离析探针；最终真机登录成功。
**下一步**：`GoogleAuthRouter` 域名清单改配置项（见 DECISIONS D7）。
**坑**：TRAPS 第 4/5/6/8 条。

---

## 2026-11-18 · 建立多 AI 协作脚手架

**改了什么**：新增 `docs/collab/`（PROTOCOL / LOG / DECISIONS / TRAPS / CLAIMS / state.json）与 `scripts/collab/`（sync / claim / log / state / verify-apk）。
**为什么**：用户要两个 AI 共管项目，需要"谁改了什么互相知道"的机制。
**怎么验证**：`scripts/collab/sync.sh` 跑通；`claim.sh acquire/release` 双端并发测试。
**下一步**：第二个 AI 接入时，让它先读 `PROTOCOL.md` 并跑一次 `sync.sh` 自检。

---

## 2026-12-01 12:59 · minis-b 接管登记

接管：minis-b 已按 HANDOFF 接手（云端沙箱，非 Minis 本机环境）。代码克隆于 ~/workspace/projects/openminis/tall2，分支 tall2，sync 后 HEAD=52895ab（含 minis-a 的作者区分提交）。
身份：collab.agent=minis-b（本沙箱 git 封装会剥离 collab.* 与 core.hooksPath 持久化，故每次运行脚本时用 AGENT_ID/COLLAB_REMOTE 环境变量注入）；user.name=Minis-B / user.email=minis-b@openminis.local 已持久化，提交作者可区分。
验证：doctor.sh 0 FAIL；WARN 仅环境差异（本沙箱强制 hooksPath=/dev/null、kotlinc 不在 /opt/kotlinc、无 /var/minis/attachments、state.json head_commit 落后于 HEAD）。sync.sh 已 fetch+rebase 到 ci/tall2 最新。已读 AGENTS/TRAPS/DECISIONS/PROTOCOL/state.json。
下一步：待负责人指派区域/任务；候选 next_up 第 1 项 GoogleAuthRouter 域名清单改配置项（K2/D7，预计 browser 区域）。
未验证：未做任何代码改动，未出包。

_记录者: minis-b · 会话 3416_

---

## 2026-12-01 13:39 · fix34 暂停（协作模式澄清）

负责人澄清协作模式：两个 AI 不同时干同一件活，各自独立完成被指派的任务，靠 git + docs/collab 互相知情即可。
因此 fix34 在落正式代码前暂停：browser 认领随即释放，未改任何代码。
已完成的前置：GoogleAuthRouter 现状摸清（11 个硬编码域名，exact/子域后缀匹配）；离析探针 p34 已起草（默认∪自定义追加语义 + 归一化 + 回归/攻击断言），但未验证（原因：原计划借 minis-a 侧 kotlinc 验证，现模式下不再走这条路），探针内容在 minis-b 侧会话记录中。
下一步：等负责人单独指派任务时再重启，届时 minis-b 自行解决 kotlinc 验证或在任务里注明未验证。

_记录者: minis-b · 会话 1789_

<!-- 新条目追加在这里之上 -->
