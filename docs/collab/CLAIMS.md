# 区域划分与占用（CLAIMS）

认领 = 在 `docs/collab/locks/<area>.json` 提交一个锁文件并 push 成功。
下面的表是**区域定义**（改这里要谨慎）；实时占用看 `scripts/collab/claim.sh status`。

---

## 区域定义

| area | 覆盖范围 | 典型文件 |
|---|---|---|
| `browser` | WebView 容器、导航、UA、代理借用、tab 池 | `browser/*.kt`（BrowserUseManager / BrowserTabPool / BrowserAction / BrowserUseJS） |
| `network` | 本地入口、路由、ProxyController 胶水 | `network/*.kt`（WebViewNetworkProxy / NetworkRuntime / NetworkSettings） |
| `chat` | 会话加载、窗口切分、消息折叠、fast-open | `ui/chat/ChatViewModel.kt`、`ChatScreen.kt` |
| `ui` | 除 chat 外的 Compose 界面、设置页 | `ui/**`（不含 `ui/chat`） |
| `go` | rclone-mobile / nethub / gomobile 绑定 | `deps/rclone-mobile/**` |
| `build` | gradle、CI workflow、签名 | `build.gradle.kts`、`.github/workflows/**` |
| `docs` | 协作文档本身、release notes | `docs/**` |

**跨区域改动**：占多个区域，或在本文件末尾加一行「跨区域任务」。例：改 UA 派生动静（`browser` + `network`）要两个都占。

---

## 当前占用

<!-- claim.sh 会维护这段，手工改也可以但要保持格式 -->
| area | agent | session | since | ttl | note |
|---|---|---|---|---|---|
| （空） | | | | | |

---

## 历史接管记录

| 时间 | area | 从谁 | 到谁 | 理由 |
|---|---|---|---|---|
| （暂无） | | | | |
