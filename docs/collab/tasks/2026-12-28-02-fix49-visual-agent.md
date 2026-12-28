# fix49 visual_agent 视觉 agent 层

- **日期**: 2026-12-28
- **执行者**: minis-b
- **起始提交**: 774c89a
- **状态**: CI 绿（52302851148 attempt 1），verify-apk PASS，真机待验

## 需求原文

cai 主聊天问 Minis 还缺什么、AutoGLM 式自动点击值不值得加，
确认模型不写死可更换后说「做吧」；方案经 cai 确认开工。

## 改了什么

| 文件 | 改动 |
|---|---|
| agent/visual/VisualAction.kt（新，287 行） | 纯逻辑：动作 JSON 解析（围栏/散文提取、拒猜、坐标钳制 0–1000）、坐标换算、步数钳制（默认 30/上限 100）、FNV 画面哈希、NoChangeTracker（连续 3 张不变判停）、step prompt、dump 截断 |
| agent/visual/VisualAgentRunner.kt（新，372 行） | 循环：截图 0.5 缩放 PNG + 紧凑 ui dump → 当前会话模型 → 解析（失败纠正重试 1 次）→ 无障碍执行 → 600ms settle；tap/swipe/input/back/home/wait/done/fail |
| tools/AgentTools.kt | 注册 visual_agent（task 必填、max_steps 可选），helper 不可见，不按视觉能力隐藏 |
| ui/chat/ChatViewModel.kt | 分发一处 + executeVisualAgentTool（动 ChatViewModel 已事先说明） |
| agent/AuditRecorder.kt | digest 只记 task 长度/max_steps；每步审计行由 runner 写 |
| scripts/collab/probes/p49-visual-action.kt | 39 项断言探针 |

## 为什么这么改

- 模型用当前会话选的（entry+instance+credential 经
  ProviderFactory 新建，同 VisionGroupResolver.describeOnce 模式，
  不怕 fallback 改 model），零新配置；纯文本模型
  （currentModelHasNativeVision=false）明确报错点名停手。
- 无障碍直用 MinisAccessibilityService 内部 API，但过同一道
  OffloadGate("a11y_cli") 权限闸，与 offload 面一致。
- fail/卡死/步数到顶 success=true 带停止原因与动作清单，防模型
  整任务重试重复点按；前置拒绝 success=false。
- 取消：ensureActive + CancellationException 上抛，点停止即停。

## 怎么验证的

- [x] 探针 p49：39 项断言全过（逻辑与 VisualAction.kt 逐字
      一致，改一处须同步另一处）
- [x] 五个触碰文件 kotlinc 语法扫描干净
- [x] CI：52302851148 attempt 1 success
- [ ] 真机：简单任务（如打开设置点某项）、纯文本模型报错、
      步数上限、停止中断、ASK_ONCE 弹窗体验
- [x] 签名核验：verify-apk 全 PASS，基线证书

## 对后续的影响

- 已知取舍：只默认显示器；input 是替换焦点字段不是追加；
  截图固定 0.5 缩放；Minis 自身在前台靠 prompt 引导先 home。

## 遗留 / 下一步

- [ ] CI 绿 + verify-apk + 真机回填（fix45/46/48 亦待验）
