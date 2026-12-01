# 多 AI 协作协议（OpenMinis-CI / tall2）

两个（或多个）AI 共管本仓库时的唯一权威约定。**任何 AI 开工前必须先读这一页**，读完再读 `LOG.md` 的最后 5 条和 `docs/collab/state.json`。

---

## 0. 一句话原则

> **git 是共享内存，`docs/collab/` 是共享笔记，`docs/collab/state.json` 是共享仪表盘。**
> 没有写进这三处的东西，等于没发生过。

---

## 1. 开工前必做（固定顺序，不要跳）

```sh
# 1) 拉最新，永远 rebase 不 merge（保持线性、避免互相踩）
git fetch ci && git rebase ci/tall2

# 2) 读三件套
cat docs/collab/state.json          # 现在到哪了（最新 commit / 产物 md5 / CI run / 已知问题）
tail -n 5 docs/collab/LOG.md        # 另一个 AI 最后做了什么
cat docs/collab/CLAIMS.md           # 谁正占着哪块

# 3) 认领你要动的区域（见第 3 节）
scripts/collab/claim.sh acquire browser
```

**没读第 2 步就动代码 = 违反协议。** 因为另一半的工作可能已经改了你正要改的那行。

---

## 2. 提交规范（强制，CI 不检查但另一个 AI 靠它认人）

每个 commit message 末尾必须带三个 trailer：

```
<type>(<scope>): <subject>

<body —— 说"为什么"，不说"改了什么"，diff 自己会说>

Agent: <你的身份，如 minis-a / claude-code-b>
Session: <会话 id 前 8 位，便于溯源>
Verified: <你怎么验证的，如 "CI 44330892415 绿 + 真机登录成功" 或 "离析探针 p33 四场景过">
```

例：

```
fix(browser): fix33 — real engine version baked into profile UAs

fix32 swapped the UA inside onPageStarted, which makes Chromium restart
the load -> infinite reload. Bake the real version in at startup instead.

Agent: minis-a
Session: 3e655800
Verified: CI 44330892415 绿；真机点 Google 登录成功
```

**`Verified:` 行不许写"应该可以""理论上"。** 没验证就写 `Verified: 未验证（原因）`，这比撒谎强一万倍。

---

## 3. 认领锁（避免两人同时改同一块）

区域划分见 `docs/collab/CLAIMS.md` 的表格。认领 = 在 git 里提交一个锁文件，**push 成功才算占住**（乐观锁，push 失败说明别人抢先了，重新读再决定）。

```sh
scripts/collab/claim.sh acquire browser     # 占 browser 区域
scripts/collab/claim.sh release browser     # 干完必须放
scripts/collab/claim.sh status              # 看谁占着什么
```

规则：

- 锁默认 TTL **90 分钟**，超时视为失效，任何人都可以 `claim.sh steal <area>` 接管（会把原主写进 LOG）。
- 改**跨区域**的东西（如同时动 browser + network），要么两个都占，要么在 LOG 里写清楚并在 `CLAIMS.md` 加一行「跨区域任务」。
- 干完立刻 `release`。**带着锁 push 完不放 = 堵死另一半。**
- 抢同一个区域时**不要硬抢**：先看对方的 `LOG.md` 条目在干什么，能等的等，不能等的发一条 LOG 说明你要接管的原因。

---

## 4. 干完必做（固定顺序）

```sh
# 1) 跑验证（见第 5 节），把真实结果记下来
# 2) 更新仪表盘
scripts/collab/state.sh set --commit $(git rev-parse --short HEAD) \
                          --verified "CI xxxx 绿 + 真机验证" \
                          --note "fix33: UA 全局自洽，登录打通"

# 3) 追加日志（append-only，不许改别人的条目）
scripts/collab/log.sh "fix33 完成" "$(cat <<'EOF'
改了什么：UserAgentProfile.initFromWebView 运行时派生 UA；删除 onPageStarted 里的 UA 切换
为什么：onPageStarted 改 UA 会让 Chromium 重启加载 -> 无限 reload
验证：CI 44330892415 绿，证书与基线一致（5882d70f...），真机登录成功
下一步：GoogleAuthRouter 域名清单改配置项（未做）
坑：见 TRAPS.md 第 7 条
EOF
)"

# 4) 释放锁
scripts/collab/claim.sh release browser

# 5) push（rebase 后再推，冲突自己解，不要 force push 别人的提交）
git push ci tall2
```

---

## 5. 验证底线（两个 AI 必须用同一套标准）

**只认这三种证据，其余都算"未验证"**：

| 级别 | 证据 | 适用 |
|---|---|---|
| A | CI run 全绿 + 产物 md5 + 签名证书 SHA-256 与基线一致 + dex 内符号核验 | 出包必过 |
| B | 离析编译探针（`/tmp/pNN.kt` 形式）+ 语义断言全过 | 逻辑改动 |
| C | 真机行为实测（用户确认或日志佐证） | 交互类改动 |

基线证书（**唯一正确值**，2026-11-18 三版交叉验证）：

```
SHA-256: 5882d70f98722fe1834d4b8d05c45d8ee742d1aea89022d7418335c811cfb9c5
DER 字节数: 1383
```

> 历史坑：曾两次手写 v2 块解析算出假指纹（`67740d38...` 1387 字节），并据此误判签名变更。**别照抄 1387，那是错的**。
> **正确做法**：用 `scripts/collab/verify-apk.sh`（内部调 `verify_apk_cert.py`，用 openssl 验证 DER 后才认）。别自己手写 ASN.1 层级解析。

出包脚本：

```sh
scripts/collab/verify-apk.sh <apk路径>    # 校验 md5 + 证书 + 可选 dex 符号
```

---

## 6. 两个 AI 的物理位置（两种部署）

### 方案 A：同一个 Minis 实例（推荐，最省事）

两个会话跑在同一台手机上，共享 `/var/minis/` 文件系统。除了上面的 git 协议，还能额外用：

- `/var/minis/shared/collab/` —— 实时留言板（不用 push 就能读到，延迟最低）
- `/var/minis/memory/YYYY-MM-DD.md` —— 自动注入上下文，但**只对你自己的会话生效**，所以**不能替代 `docs/collab/LOG.md`**

### 方案 B：不同机器 / 不同工具（Claude Code、Cursor、另一台手机）

只能靠 git 交换。所以 `docs/collab/` 里的东西必须**全部提交进仓库**，不许放本地。同步节奏：

- 开工前 `git fetch && git rebase ci/tall2`（必做）
- 每次 push 后立刻 `git fetch` 确认另一半有没有新提交
- 冲突处理：**先看 `LOG.md` 判断谁的改动更新**，新的保留，旧的用 `git rebase -i` 放到前面

---

## 7. 冲突与翻车处理

| 情况 | 做法 |
|---|---|
| push 被拒 | `git fetch && git rebase ci/tall2`，解冲突后重推。**禁 force push** |
| 锁被抢 | 看 LOG 里对方在干什么。对方明显跑偏才 `claim.sh steal`，并在 LOG 写明理由 |
| 改到一半要停 | **必须** `claim.sh release` + LOG 写「未完成，卡在哪」，否则另一半会一直等 |
| 发现对方引入 bug | 不直接 revert。先 LOG 记录，再 `claim.sh acquire <area>`，修完在 LOG 引用对方的条目 |
| CI 因网络挂 | 重跑 job 一次（`curl -X POST .../rerun`），仍挂才当代码问题排查。历史: jitpack / sum.golang.org 抽风各一次 |

---

## 8. 目录速查

```
docs/collab/
  PROTOCOL.md    ← 本文件，权威约定
  LOG.md         ← 追加式工作日志（谁做了什么、下一步、卡在哪）
  DECISIONS.md   ← 已定决策，防止重复讨论
  TRAPS.md       ← 踩坑清单，防止重复踩
  CLAIMS.md      ← 区域划分表 + 当前占用
  state.json     ← 机器可读仪表盘（最新 commit / 产物 / CI / 已知问题）
scripts/collab/
  sync.sh        ← fetch+rebase+状态摘要
  claim.sh       ← 认领/释放/偷锁
  log.sh         ← 追加日志（自动格式）
  state.sh       ← 读写 state.json
  verify-apk.sh  ← APK md5+证书+dex 核验
```
