# AGENTS.md — 给任何接手这个仓库的 AI 的入口

> 这是 OpenMinis 安卓版（Ubuntu/PRoot 变体）的分支仓库，分支 `tall2` 是主线。
> **本仓库由多个 AI 协作维护**。改代码前请先读完本页（约 3 分钟），否则会重复踩坑或覆盖别人的工作。

---

## 0. 先做这三件事

```sh
sh scripts/collab/doctor.sh        # 自检：身份/远端/钩子/工具链/状态一致性
sh scripts/collab/sync.sh          # 拉取 + 打印当前状态（谁在做、做到哪、下一步）
```

`doctor.sh` 出现 FAIL 就别往下走——先修它。最常见的是没设身份：

```sh
git config collab.agent minis-b    # 你的身份，必须与另一个 AI 不同
git config user.name "Minis-B"     # 同账号协作必设，否则 git log 分不清作者
git config user.email "minis-b@openminis.local"
```

然后读：

| 文件 | 为什么读 |
|---|---|
| `docs/collab/TRAPS.md` | **最重要的**。已知会咬人的坑，全部是真实踩过的 |
| `docs/collab/DECISIONS.md` | 已定死的技术决策，不要再提"要不要换成 X" |
| `docs/collab/PROTOCOL.md` | 协作协议全文（认领、日志、提交规范、交接） |
| `docs/collab/LOG.md` | 最近发生了什么（倒序看最后几条就够） |
| `docs/collab/HANDOFF.md` | 如果你是**第二个接手的人/AI**，先读这个：拿代码、接手、禁止事项 |

---

## 1. 三条铁律（违反会导致事故）

### 铁律 1：推送目标是 `ci`，不是 `origin`（且必须写全 `git push ci tall2`——本分支没配 upstream 追踪，裸 `git push` 会失败）

```
ci        https://github.com/MGCWM/OpenMinis-CI.git   ← 我们的分支，CI 在这跑
origin    https://github.com/MGCWM/OpenMinis.git      ← 上游原版，别推
upstream  https://github.com/OpenMinis/OpenMinis.git  ← 官方，只 fetch
tall      https://github.com/tall-1997/OpenMinis-Linux.git
```

```sh
git push ci tall2
```

`scripts/collab/*.sh` 已自动探测（`ci` 优先），但手工 push 时别写错。

### 铁律 2：不许手写 ASN.1 / 二进制格式解析

APK v2 签名块解析被手写搞错过两次，算出过两个假证书指纹。
校验一律用脚本：

```sh
sh scripts/collab/verify-apk.sh <apk> [必须出现的dex符号...]
```

### 铁律 3：改 WebView 的 `WebSettings` 前先问"会不会触发重载"

`onPageStarted` / `onPageFinished` 里改 `userAgentString` / viewport / 缩放 → Chromium 会**重启加载** → 可能无限重载。
详见 `TRAPS.md` 第 1 条（fix32 真实事故）。

---

## 2. 工作流程（四步，轮流接手）

**前提：两个 AI 不会同时干活，是同一个人轮流叫。** 所以不需要抢锁，需要的是把上下文留下来。

```sh
# 1) 开工：读简报 —— 上一个 AI 干了什么、现在什么状态、下一步是什么
sh scripts/collab/brief.sh

# 2) 干活（小步提交，每个提交只做一件事）

# 3) 收工：写一张任务卡（这是唯一让下一手不迷失的东西）
sh scripts/collab/task.sh new "fix34 GoogleAuthRouter 域名清单改配置项"
#   编辑生成的 docs/collab/tasks/*.md，重点填：
#   - 需求原文（用户原话）
#   - 为什么这么改（不是 diff，是决策理由）
#   - 对后续的影响（最容易丢，写详细）
#   - 遗留 / 下一步

# 4) 推送
git add -A && git commit && sh scripts/collab/push.sh
```

**`brief.sh` 就是「另一个 AI 干了什么」的答案。** 它打印：当前 HEAD/产物、state.json 的下一步与已知问题、最近 5 张任务卡（含影响和 TODO）、11 条史前踩坑。

### 什么时候才需要认领

只有一种情况：**两个 AI 真的会同时改代码**。

```sh
sh scripts/collab/claim.sh acquire chat "说明"   # 不并发就跳过这步
```

同一个人轮流叫的话，跳过认领——否则忘了释放就把下一手堵 90 分钟。

**提交信息尾部必须带 trailer**（让对方一眼看出是谁改的、怎么验的）：

```
fix(browser): fix34 — 一句话说清

正文：为什么改、改了什么、影响面

Agent: minis-a
Session: 3e655800
Verified: CI 44330892415 绿 + 真机登录成功
Area: browser
```

---

## 3. 出包流程（不能跳步）

```sh
sh scripts/collab/push.sh              # 触发 CI（不用裸 git push）
# 等 CI 绿（github api 查 run 状态）
# 下载 artifact
sh scripts/collab/verify-apk.sh <apk> '<dex符号>'   # md5+证书+符号三验
cp <apk> /var/minis/attachments/MinisUbuntu_1.15-ubuntu-<tag>_ci.apk
sh scripts/collab/state.sh set --artifact <apk> --ci <run_id> --md5 <md5>
```

**没通过 verify 的包不许归档。**

---

## 4. 这个项目的技术坐标

| 项 | 值 |
|---|---|
| 版本 | versionCode `1500` / versionName `1.15-ubuntu` |
| 签名基线 | `5882d70f98722fe1834d4b8d05c45d8ee742d1aea89022d7418335c811cfb9c5`（DER 1383 字节） |
| 设备 | OnePlus PKR110 / Android 16 / WebView 138.0.7204.179 |
| 沙箱 | Ubuntu 24.04 PRoot arm64，kotlinc 在 `/opt/kotlinc/bin/kotlinc` |
| 产物归档 | `/var/minis/attachments/` |

---

## 5. 你现在应该做什么

如果 `sync.sh` 显示 `进行中: 无`，从 `state.json` 的 `next_up` 里挑一个。
如果有人占着你要改的区域，看 `LOG.md` 里他在干什么——能等就等，不能等用 `claim.sh steal <area> "理由"`（会记进历史）。

别开新坑之前不读 `DECISIONS.md` —— 那里面每一条都是有人花时间验证过才定下来的。
