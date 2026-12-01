# 接手书 —— 给第二个 AI

你要接手一个 Android 应用的二次开发分支。照这份做完就能开工，不用问任何人。

---

## 第一步：拿代码（三选一）

**A. 能访问 GitHub（最优，拿到的是权威最新）**

```sh
git clone -b tall2 https://github.com/MGCWM/OpenMinis-CI.git tall2
```

私有仓库。需要你的 GitHub 账号被加为 collaborator，或用 PAT：

```sh
git clone -b tall2 https://x-access-token:<YOUR_PAT>@github.com/MGCWM/OpenMinis-CI.git tall2
```

**B. 拿到一个 `.bundle` 文件（离线单文件，70MB，含完整历史）**

```sh
git clone -b tall2 /path/to/tall2-handoff.bundle tall2
```

**C. 同一台设备上已有仓库目录** —— 直接用那个路径。

---

## 第二步：接手（顺序不可跳）

```sh
cd tall2
git config collab.agent minis-b      # ← 你的身份，必须与另一个 AI 不同
git config user.name "Minis-B"       # ← 两个 AI 用同一个 GitHub 账号时，
git config user.email "minis-b@openminis.local"   #   不改这里 git log 分不清谁干的
git config collab.remote ci
git config core.hooksPath .githooks
sh scripts/collab/doctor.sh          # 有 FAIL 就先修，别往下走
sh scripts/collab/brief.sh           # ← 核心：上一个 AI 干了什么、现在什么状态
```

**`brief.sh` 是这套东西的重点。** 两个 AI 不会同时干活，是用户轮流叫其中的一个。所以不存在抢锁问题，存在的是「上一个 AI 干了什么我不知道」的问题。`brief.sh` 打印：当前 HEAD 与产物、state.json 的下一步与已知问题、最近 5 张任务卡的「对后续的影响」和 TODO、11 条史前踩坑。

---

## 第三步：读四个文件（约 500 行，必须读）

| 文件 | 为什么 |
|---|---|
| `AGENTS.md` | 入口。三条铁律 + 六步流程 + 技术坐标 |
| `docs/collab/TRAPS.md` | **最重要**。9 条真实踩过的坑，每条都烧过时间 |
| `docs/collab/DECISIONS.md` | D1–D8 已定死。别再提"要不要换成 X" |
| `docs/collab/PROTOCOL.md` | 认领、日志、提交规范、交接 |

---

## 硬性禁止（每条都对应真实事故）

### 1. 推送目标只能是 `ci`

```sh
sh scripts/collab/push.sh        # 正确（这个分支没配 upstream，裸 git push 会失败）
```

- `origin` = `MGCWM/OpenMinis`，**是另一个仓库**，落后 52 个提交。推过去不出产物，还会让两条线分叉。
- `upstream` = 官方仓库，只读。
- 推送一律走 `sh scripts/collab/push.sh`：它自己检查远端/分支/作者，先 fetch+rebase 再推。
  **它是钩子失效时的兜底**——某些云沙箱会把 `core.hooksPath` 清空，`.githooks/pre-push` 就不再生效。

### 2. 不许手写 ASN.1 / APK 签名块解析

用 `scripts/collab/verify-apk.sh`。真实踩过两次：手写偏移算出假指纹 `67740d38...`（1387 字节），据此误判签名变更，白查了一轮。真值是 `5882d70f...` / **1383 字节**。

### 3. 不许在 `onPageStarted` / `onPageFinished` 里写 WebSettings

UA、viewport、缩放都不行。改了会让 Chromium 判定文档身份变化 → 重启加载 → **无限重载，页面永远打不开**。fix32 的真实事故，fix33 才治本（UA 在 `MinisApp.onCreate` 一次性初始化）。

推论：任何伪装必须全局自洽，不许 per-host 临时切换。

### 4. 不许 force push；不许 merge，只许 rebase

保持线性历史。冲突时保住 `tall2` 独有的功能（fast-open / fix18 GC 缓存 / fix20 队列 / fix21 vision / fix18 script_file），上游没有这些。

### 5. 干完必须写任务卡

```sh
sh scripts/collab/task.sh new "fixNN 标题"
```

填四个字段：需求原文（用户原话）、为什么这么改（决策理由，不是 diff）、**对后续的影响**（最容易丢，写详细）、遗留 TODO。

不写卡 = 下一个 AI 从零猜你在干什么。这是这套流程里唯一不可省的一步。

（认领区域锁只有两个 AI **真的同时**改代码时才需要。轮流接手不需要，用了反而会因为忘释放把下一手堵 90 分钟。）

### 6. 不许在 `Verified:` 里写"应该可以"

没验证就写 `Verified: 未验证（原因）`。另一半会把你的"应该"当成"已验证"。

---

## 当前状态（2026-12-01）

| 项 | 值 |
|---|---|
| 最新提交 | `60c9e509`，CI 绿 |
| 版本 | versionCode 1500 / versionName 1.15-ubuntu |
| 签名基线 | `5882d70f98722fe1834d4b8d05c45d8ee742d1aea89022d7418335c811cfb9c5`，DER **1383** 字节 |
| 最新产物 | `MinisUbuntu_1.15-ubuntu-fix33_ci.apk`，md5 `a9560e50e64d7f87a925f201a4f8bf4a` |
| 已完成 | fix25→fix33：Google OAuth 在 WebView 内打通（真根因是 TLS 被掐，不是 UA） |
| 待办 | 见 `docs/collab/state.json` 的 `next_up` |

---

## 改完代码怎么办（七步）

```sh
# 1) 写离析探针验证算法（ChatViewModel.kt 有 2 万行，别整体编译）
/opt/kotlinc/bin/kotlinc -d /tmp/kpNN /tmp/pNN.kt
kotlin -cp /tmp/kpNN probe.PNNKt

# 2) 推送触发 CI
sh scripts/collab/push.sh

# 3) 等 CI 绿，下载 artifact，三验
sh scripts/collab/verify-apk.sh <apk路径>

# 4) 写任务卡（核心）
sh scripts/collab/task.sh new "fixNN 标题"
#   然后编辑 docs/collab/tasks/*.md

# 4b) 写日志（简版流水，可选）
sh scripts/collab/log.sh "fixNN 标题" "改了什么：...
为什么：...
验证：...
下一步：..."

# 5) 更新仪表盘
sh scripts/collab/state.sh set --commit "$(git rev-parse --short HEAD)" \
  --artifact <apk> --ci <run_id> --md5 <md5>

# 6) 释放锁
sh scripts/collab/claim.sh release <area>

# 7) 推送
git add -A && git commit && sh scripts/collab/push.sh
```

---

## 技术坐标

| 项 | 值 |
|---|---|
| 仓库 | `tall2` 分支 |
| 主模块 | `src/android/app/src/main/java/com/openminis/app/` |
| 会话 UI | `ui/chat/ChatViewModel.kt`（20619 行 / 1.2MB） |
| 浏览器 | `browser/` + `network/WebViewNetworkProxy.kt` |
| kotlinc | `/opt/kotlinc/bin/kotlinc` |
| 产物归档 | `/var/minis/attachments/` |
| CI 工作流 | `.github/workflows/android-apk.yml`（触发分支含 tall2） |
