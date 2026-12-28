# fix51 回滚 visual_agent

- **日期**: 2026-12-29
- **执行者**: minis-b
- **起始提交**: 9987d15
- **状态**: CI 绿（52338781903 attempt 1），verify-apk PASS，真机待验

## 需求原文

cai 真机试 fix50 后：「不行比之前更笨了，找不到设置。」「感觉
不如没添加 visual_agent 之前好」→「回滚」。

## 改了什么

- 删除 agent/visual/（VisualAction/VisualAgentRunner）与探针 p49。
- AgentTools/AuditRecorder/ChatViewModel 还原到 fix48 时点
  （774c89a），visual_agent 注册/分发/digest 全摘。
- 未提交的 fix51（launch/tap_text）一并丢弃。
- fix49/fix50 任务卡保留作历史记录。

## 为什么这么改

- 盲循环每步只看一张图，判断弱于主 agent 自己 dump+tap 直操，
  还会把主模型带偏去调它；cai 判定不如没有。

## 怎么验证的

- [x] 全仓 grep visual_agent/VisualAgent = 0
- [x] CI：52338781903 attempt 1 success
- [ ] 真机：工具列表无 visual_agent，富江恢复直操
- [x] 签名核验：verify-apk 全 PASS，基线证书

## 对后续的影响

- 回到 fix48 行为（完成卡喂入前撤回等全保留）。
- 若再做视觉层，先解决主模型直操 vs 盲循环的定位问题。

## 遗留 / 下一步

- [ ] CI 绿 + verify-apk + 真机回填（fix45/46/48 亦待验）
