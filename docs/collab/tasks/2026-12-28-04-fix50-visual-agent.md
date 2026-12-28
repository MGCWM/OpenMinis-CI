# fix50 visual_agent 截图重试+防重调

- **日期**: 2026-12-28
- **执行者**: minis-b（诊断：minis-a 真机 audit+logcat）
- **起始提交**: 93e2992
- **状态**: CI 绿（52331621599 attempt 1），verify-apk PASS，真机待验

## 需求原文

cai 真机试 visual_agent「打开设置」视频：回桌面后卡住。minis-a
查 audit（16 条 step 全 OK，3 次 run）+ logcat 定位：每轮都在
home/tap 后下一步截图 5 秒超时（takeScreenshot latch）静默停止，
主模型 LLM 失败重试后整轮重调 visual_agent，home→上滑→点到
Minis 自己图标死循环。minis-a 提议两条补丁，cai 转发。

## 改了什么

| 文件 | 改动 |
|---|---|
| agent/visual/VisualAgentRunner.kt | 截图失败退避重试至 3 次（800/1600ms），每次记 AppLogger；最终失败写 FAIL 审计行（此前静默无痕）；stopped() 结果文案加「Do NOT call visual_agent again for this task…Report to user」 |
| agent/visual/VisualAction.kt + 探针 p49 同步 | step prompt 加：永不点 Minis 图标本身（前台就先 home）；目标不在当前屏就上滑抽屉/翻页，不点无关图标 |

## 为什么这么改

- 截图超时是瞬态（动作后画面切换期），重试即可穿过；静默停止
  是这次排查最费劲的点，失败必须落审计。
- success=true 防重调没拦住主模型，文案明说禁止重调+汇报用户。

## 怎么验证的

- [x] 探针 p49：39 项全过
- [x] kotlinc 语法扫描干净
- [x] CI：52331621599 attempt 1 success
- [ ] 真机：重跑「打开设置」，应一次 run 走完或明确停手汇报，
      不再三轮死循环；audit 里截图重试/失败可见
- [x] 签名核验：verify-apk 全 PASS，基线证书

## 对后续的影响

- 截图最坏多等约 2.4s+两次 5s 超时才停手，换不静默死。

## 遗留 / 下一步

- [ ] CI 绿 + verify-apk + 真机回填（fix45/46/48 亦待验）
