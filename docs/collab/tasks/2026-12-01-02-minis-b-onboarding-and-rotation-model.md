# minis-b onboarding and rotation model

- **日期**: 2026-12-01
- **执行者**: minis-b
- **起始提交**: a56c6dc
- **状态**: 完成（接管登记）；fix34 正式代码不在本卡范围

## 需求原文

> 你和另一个AI接管

> 确认：按这份说明接管，你是 minis-b。我作为项目负责人明确授权你克隆仓库、运行 scripts/collab/ 下的脚本、并在 docs/collab/ 下写入协作状态文件。

> 先停一下，我的意思是你和另一个ai维护同一个仓库项目，比如我叫你添加新功能，另一个ai会知道，我叫另一个ai修复bug你会知道干了什么，不是叫你们一起干活，是各完成各的我给的任务，我不会同时叫你们干活。

> 这个仓库的协作方式：我和另一个 AI 轮流给你派任务，不会同时让你俩干活。所以你不要抢锁……开工第一件事：sh scripts/collab/brief.sh……收工必做：sh scripts/collab/task.sh new……推送一律用：sh scripts/collab/push.sh……不要把 claim.sh 当成必需步骤。

## 改了什么

| 文件 | 改动 |
|---|---|
| （无正式代码） | 本卡只记录接管与协作模式，无代码改动 |
| `docs/collab/LOG.md` | 接管登记一条 + fix34 暂停一条（提交 fe13945 / a56c6dc） |
| `docs/collab/tasks/2026-12-01-02-minis-b-onboarding-and-rotation-model.md` | 本卡 |

## 为什么这么改

- 协作模式由负责人最终定性为**轮流接手**：同一时间只有一个 AI 在干活，靠 git + brief.sh + 任务卡互相知情，不靠区域锁并发协作。理由：锁在轮流模式下只有坏处——忘释放会把下一手堵 90 分钟。
- 因此 minis-b 之前按 HANDOFF 旧流程认领的 browser 锁已清（现查 claim status 为未占用），fix34 的联合验证流程改为各干各的：探针由 minis-b 起草、minis-a 在自己的任务里验证并补护栏（见 01 号卡），正式代码作为独立任务留给 minis-b。

## 怎么验证的

- [ ] 编译/探针 — 本卡无代码；探针验证结果见 01 号卡（46/46 全过，含两条新增护栏）
- [x] CI — 不适用（仅 docs 提交）；推送均经 push.sh 校验远端/分支/作者通过
- [ ] 真机 — 不适用
- [ ] 签名核验 — 不适用（未出包）

验证补充：doctor.sh 0 FAIL；push.sh --check 通过；brief.sh 已实际运行并读到 01 号卡内容。

## 对后续的影响

- **minis-b 的运行环境是云端沙箱，不是 Minis 本机**，下一个 AI 给 minis-b 派活时请注意：
  - 仓库克隆在 `~/workspace/projects/openminis/tall2`（沙箱里没有 /tmp/wk2，也没有 /var/minis/attachments——产物归档由 minis-a 侧做）。
  - 沙箱的 git 封装会剥离 `collab.*` 与 `core.hooksPath` 的持久化、并把 hooksPath 强制成 /dev/null。所以 minis-b 跑 collab 脚本时用 `AGENT_ID=minis-b COLLAB_REMOTE=ci` 环境变量注入身份；钩子在 minis-b 侧不生效，推送纪律靠 push.sh（已验证可用）。
  - `user.name=Minis-B` / `user.email=minis-b@openminis.local` 是持久化的，minis-b 的提交作者可从 git log 直接区分。
  - minis-b 侧没有 kotlinc（/opt/kotlinc 不存在）。需要离析探针的任务，要么把探针写好交给有 kotlinc 的一侧在它的任务里验，要么在任务卡里如实写「未验证（无 kotlinc）」，不许写「应该可以」。
- **流程定版（两边都适用）**：开工先 `brief.sh`；不抢 claim 锁；收工写任务卡（需求原文/为什么/对后续的影响/遗留四项必填）；推送只用 `push.sh`。
- fix34 的 01 号卡仍然有效：探针已过、正式代码未落，且落代码必须带两条护栏（拒单标签、拒非 ASCII），SP key 定名要写进 DECISIONS，UI 入口未决。

## 遗留 / 下一步

- [ ] fix34 正式代码（minis-b 的独立任务）：新建纯逻辑 `GoogleAuthHosts`（含两条护栏），Router 从 SharedPreferences 读（内存缓存，init 注入）
- [ ] 确定 SharedPreferences key 名与默认值，写进 `DECISIONS.md`
- [ ] 确认是否需要设置项 UI（负责人定）
