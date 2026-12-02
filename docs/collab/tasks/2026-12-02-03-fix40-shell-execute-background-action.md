# fix40 shell_execute 后台任务（background + action 管理 + 完成回调）

- **日期**: 2026-12-02
- **执行者**: minis-b
- **起始提交**: c0dc68c
- **状态**: 已完成（CI 绿 + verify-apk PASS + 真机验收三项全 PASS，2026-12-02）

## 需求原文

minis-b 推荐清单第二项「后台任务（长命令异步跑 + 完成通知）」，cai 先回「按你推荐的」、fix39 验收后点「开干后台任务」；minis-b 报备必须动 ChatViewModel（仅 executeShellCommand）后，cai 回复：「继续」。

## 改了什么

| 文件 | 改动 |
|---|---|
| `sandbox/ShellJobRegistry.kt`（新） | 后台 job 登记/执行/状态/结果/取消/完成回调组装。每 job 用合成 sessionId `shelljob-<id>` + 宿主 fsSessionId 执行：共享宿主 workspace、独占 shell 池与 stop epoch |
| `tools/AgentTools.kt` | shell_execute 加 `action`（run/status/result/cancel）、`background`、`job_id` 参数与说明；required 放宽为仅 tool_title（同文件委派工具的先例） |
| `ui/chat/ChatViewModel.kt` | 仅 executeShellCommand：参数解析后先分发 action 到新函数 `handleShellJobAction()`（按会话隔离）；background 分支放在 bashism 准备**之后**、前台 execute 之前，命令拿到与前台相同的解释器处理 |
| `MinisApp.kt` | 在 AgentJobRegistry.followUpDispatcher 旁安装 ShellJobRegistry.completionDispatcher（查会话存在 → HeadlessChatRunner.prompt 投递） |

## 为什么这么改

- **不套现有两个重系统**：定时任务是整轮 agent 任务、AgentJobRegistry 是 LLM 委派框架，裸命令套上去都要多跑一轮模型。瘦 registry + 复用它们的**投递通道**（HeadlessChatRunner.prompt，完成消息排队在运行中的回合之后、不打断）是最小改动面。
- **合成 sessionId 是隔离的关键**：job 与会话共用 sessionId 的话，stopCurrentCommand 是按会话全杀——用户在聊天里按 Stop 会误杀 job，取消 job 也会误杀会话的 shell。合成 id + fsSessionId 分工正好把「文件归属」和「进程归属」拆开。
- **background 分支放 bashism 之后**：否则带 bash 语法的长命令在后台会用 sh 跑挂；放这个位置零额外代码复用全部准备逻辑。代价：前台专属的后处理（bash 自愈重试、env 脱敏、bash 提醒）不作用于 job——job 存的是 coordinator 原始结果（含 fix39 落盘）。v1 可接受，卡里记明。
- 上限：每会话同时 RUNNING ≤ 4（防 agent 扇出失控），完成 job 保留最近 20 份供 action=result；job 只存内存——app 重启 shell 本来就没了，落盘恢复是伪命题。

## 怎么验证的

- [x] CI：46889131090 绿（apk job success，含单测）
- [x] 真机（2026-12-02 21:44 验收报告）：三项全过——
  1. `sleep 60 && echo done` 后台跑：job `sj-mx664ynv-1`，回合结束后回调自行注入（非 agent 拉取），`[Background shell job finished]` exit 0 · 1m00s · output = done
  2. `sleep 300` job `sj-mx6651bv-2`：status 显示 RUNNING，cancel 后回调 `[Background shell job cancelled]` exit 130 · 7s；status 观测（DONE exit=0 / CANCELLED exit=130）与回调完全一致，无分歧
  3. 前台命令无回归
- [x] 签名核验：verify-apk 全 PASS（符号用真实字符串 shelljob- 与 "Background shell job started"——本轮代码里没有 [fix40] 字面日志串，教训已记入卡）md5 d0672288，证书 = 基线

## 对后续的影响

- agent 的长命令从此有两条路：前台（要结果才能继续时）和后台（能并行时）。工具说明已写明「别轮询、回合可直接结束」，下一手若发现模型仍在傻等，是提示词问题不是机制问题。
- job 的回调是一条 programmatic prompt，会**触发宿主会话的一轮 agent 回合**（和子 agent 完成回调同性质）——用户不在时也会投递并排队；这是预期行为，但意味着后台 job 完成 = 一次模型调用成本，别拿它跑每秒级的小命令。
- 已知 v1 局限：① job 内的 offload CLI 以 job 的 session 身份解析 /var/minis 路径时，mountedSessionIds 已由 execute() 登记为宿主 fs（附件等目录没问题）；② bash 自愈（exit 119 重装 bash）不覆盖 job，bash 被用户删掉时 job 会直接失败并如实回调；③ job 不跨 app 重启。
- **取消的输出语义（2026-12-02 真机验收定性，别当 bug 再查）**：cancel 杀的是 PRoot vpid 1 进程树根（SIGKILL 整棵树），所以 ① 回调的 exit code 固定是 130（128+SIGINT 的约定值），**不是真实信号码**，别拿它反推被杀方式；② 被取消 job 的 output 会混入 proot 自己的 stderr 噪音（`proot info: vpid 1: terminated with signal 9`）且末尾带 `[Cancelled]` 标记——解析取消结果时不能拿 output 首行当命令输出；正常完成 job 的 output 是干净的。

## 遗留 / 下一步

- [x] CI 绿后 verify-apk 三验 + 登记产物
- [x] 真机验收（2026-12-02 三项全 PASS）
- [ ] 推荐清单第三项：审计日志（agent 操作可回看）
