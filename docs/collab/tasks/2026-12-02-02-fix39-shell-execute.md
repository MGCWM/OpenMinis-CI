# fix39 shell_execute 解限（伪上限澄清）+ 输出溢出落文件

- **日期**: 2026-12-02
- **执行者**: minis-b
- **起始提交**: 7a13862
- **状态**: 已完成（CI 绿 + verify-apk PASS；待真机验溢出落盘）

## 需求原文

cai 问「作为AI agent你觉得哪里需要优化或者添加什么功能」，minis-b 给出浏览器外的大清单并推荐顺序（先 `shell_execute` 解限 + 输出落文件，再后台任务，再审计日志），cai 回复：「按你推荐的」。

## 改了什么

| 文件 | 改动 |
|---|---|
| `tools/AgentTools.kt` | shell_execute 的 command 说明：删掉假的「Keep under 1000 chars」，改为如实说明（无 app 侧上限；长脚本建议落文件是为好重跑 + 防输出 token 切断参数流） |
| `sandbox/ExecutionCoordinator.kt` | 新增 `withOverflowSpill()`：输出超 50k 被截断时，全量（sanitize 后）写进会话 workspace `shell-output-<毫秒>.txt`，结果末尾附 guest 路径；fresh / warm 两条路径都接上 |
| `sandbox/TerminalSanitizer.kt` | 50_000 提取为具名常量 `TRUNCATE_MAX_CHARS`，截断与落盘判定共用 |
| `docs/collab/TRAPS.md` | 第 11 条重写：1000 字符上限不存在于执行路径（证据链），真实风险是传输截断；规则更新 |

## 为什么这么改

- **先查证再动手**：全链路静态复核（executeShellCommand → ExecutionCoordinator → PersistentShell/ShellExecutor）没有任何长度检查；命令走 stdin，一次性进程走 argv（~128KB）。所谓上限只是 schema 劝导 + TRAPS 口耳相传，源头是 ToolJsonRepair 处理的「参数流被 output-token 切断」——把假上限写在工具说明里，会让每个 agent 都自我阉割到 1000 字。所以「解限」的实质是**澄清 + 改文案**，不是删某个常量（没有常量可删）。
- **落文件补的是真缺口**：>50k 的输出此前头尾各留 25k、中间直接丢弃且无处可寻；agent 只能重跑命令碰运气。落盘点选会话 workspace（agent 用 file_read 按 guest 路径就能读），文件名带毫秒时间戳避免覆盖；落盘失败静默退化为旧行为（只截断），不让新功能拖垮主路径。
- 没动 ChatViewModel（按 cai 的规矩，动它先打招呼；本轮也确实不需要）。

## 怎么验证的

- [x] CI：46875368787 绿（apk job success，含单测）
- [ ] 真机：跑一条产生 >50k 输出的命令（如 `seq 1 20000`），结果末尾应出现 `[full output: … saved to /var/minis/workspace/shell-output-*.txt …]`，且 file_read 该文件能读到中间被省略的行；再跑一条普通命令确认无附带说明
- [x] 签名核验：verify-apk 全 PASS，md5 bde42c84，证书 = 基线

## 对后续的影响

- agent 以后写长命令不必再拆段；但注意输出 token 截断参数流的风险仍然存在（那是模型侧的事），长脚本落文件仍是好习惯——TRAPS #11 已按这个口径重写，下一手别再按旧规则劝导。
- workspace 会多出 `shell-output-*.txt` 文件（每次溢出一份，不自动清理）。量级 = 用户自己命令的输出，可接受；若以后嫌多，再加按会话保留最近 N 份的清理。
- 推荐清单的后续项（后台任务、审计日志、浏览器导航回执等）未动，仍按 cai 的「按你推荐的」顺序排队，等他点下一项。

## 遗留 / 下一步

- [x] CI 绿后 verify-apk 三验 + 登记产物
- [ ] 真机验溢出落盘（见上）
