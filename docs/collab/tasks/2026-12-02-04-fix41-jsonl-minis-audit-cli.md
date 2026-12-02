# fix41 审计日志（每会话工具执行 JSONL + minis-audit 只读 CLI）

- **日期**: 2026-12-02
- **执行者**: minis-b
- **起始提交**: 66a6998
- **状态**: 已完成（CI 绿 + verify-apk PASS；待真机验收）

## 需求原文

minis-b 推荐清单第三项「审计日志（agent 干了什么可回看）」：fix40 验收后 minis-b 提出，cai 点选项「开干审计日志」并回复「开干审计日志」。

原始建议口径：agent 跑过哪些命令、动过哪些文件、往外发过什么，一页能看完；敏感动作分级确认另算（见遗留）。

## 改了什么

| 文件 | 改动 |
|---|---|
| `agent/AuditRecorder.kt`（新） | 每会话一份 `filesDir/minis-sessions/<id>/audit.jsonl`：每次工具执行一行（ts/tool/title/digest/ok/ms）。digest 按工具提炼（shell=命令、file=路径、browser=action+url），不含文件内容与完整参数。2MB 轮转一份；写失败全吞，绝不影响工具执行；同时镜像一行到 AppLogger（tag `Audit`），导出的现场日志也带审计线 |
| `ui/chat/ChatViewModel.kt` | 只动 `executeTool` 一个函数：它是全部命名工具的唯一分发漏斗，给 when 计时、在唯一出口记一条——每次执行恰好一行。cai 已在 fix40 批准同类改法，本轮开工消息里已报备 |
| `sandbox/offload/AuditOffloadHandler.kt`（新） | `minis-audit` CLI：`show`（默认调用方会话，支持 --session/--limit/--tool）+ `list`。**只读**：沙箱内没有任何改/删审计的路径 |
| `MinisApp.kt` | AuditRecorder.install(filesDir) + 注册 minis-audit（挨着其他 minis-* 注册，stub 由 PRootKernel 自动生成） |

## 为什么这么改

- **落点选宿主侧、且不在 guest 挂载目录下**：审计的第一性质是不可篡改——放 workspace 里等于让 agent 能改自己的账本。代价是 agent 不能直接 file_read，必须走 minis-audit CLI（宿主 handler 读文件），这正是 offload 架构的用途。
- **钩子选 executeTool 漏斗而不是各工具内**：19 个工具逐个埋点必漏且难维护；漏斗单点保证「执行了就有一行」。已知缺口：preflight 在进漏斗前拒绝的调用（如参数被截断的 file_write）v1 不记录——那类调用本来也没执行任何动作，审计口径是「执行留痕」，可接受，记明在案。
- **digest 不落全量参数**：file_write 的 content、memory 的内容都可能含敏感信息，审计要的是「干了什么」不是「写了什么」；要看内容回聊天记录。
- 没做：敏感动作分级确认（会打断回合、要 UI，是独立大项）；app 内审计查看页（v1 用 CLI，用户问 agent 即可；UI 页留 v2）。

## 怎么验证的

- [x] CI：46895448276 绿（apk job success，含单测）
- [ ] 真机（装 fix41 包后）：
  1. 在一个会话里让 agent 跑两三条命令、读/写一个文件，然后让它跑 `minis-audit show` → 应逐行列出刚才的工具调用（时间、工具、OK、耗时、命令/路径摘要），与实际操作对得上
  2. `minis-audit list` 能看到该会话及条数；`minis-audit show --tool shell_execute` 只出 shell 行
  3. 回归：普通对话、工具调用行为不变（审计是旁路，坏了也不该影响执行——可观察是否有异常报错）
- [x] 签名核验：verify-apk 全 PASS（audit.jsonl + minis-audit 均在 dex），md5 be97e6cf，证书 = 基线

## 对后续的影响

- 以后排查「agent 在某会话里干了什么」先跑 `minis-audit show --session <id>`，别再翻聊天记录或 logcat。
- 子 agent 的工具执行记在**子会话自己**的 audit.jsonl 里（它的 VM 走同一个漏斗），父会话里只有那次 delegate 调用一行——两边对账正好。
- 审计文件随会话目录走，会话删除后文件残留与否取决于 minis-sessions 的清理策略（未核查）；单文件上限 2MB×2 代，不会无限涨。

## 遗留 / 下一步

- [x] CI 绿后 verify-apk 三验 + 登记产物
- [ ] 真机验收（见上 3 条）
- [ ] 独立项（未排期）：敏感动作分级确认；app 内审计查看页；preflight 拒绝也留痕
