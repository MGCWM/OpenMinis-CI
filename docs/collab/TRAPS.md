# 踩坑清单（TRAPS）

**开工前扫一眼这张表。** 每条都是真实踩过的，不是推测。新坑请追加到末尾，格式固定。

---

## 1. `rg -rn` 会污染输出（2026-10）

`rg -rn 'pattern' dir` 里的 `-r` 是**替换标志**（`--replace`），会把你搜到的匹配替换成字面量 `n` 后打印。
→ 表现：输出里出现 `ADD_INIT_SCRIPT("n")` 这类假结果，看起来像代码被改坏了。

**正确**：`rg -n 'pattern' dir`（`-n` 是行号）。要限定文件类型用 `-g '*.kt'`，要列文件名用 `-l`。

---

## 2. `pkill -f "<脚本名>"` 会自杀（2026-11）

`pkill -f "sb-ca2.json"` 会匹配到**自己这条 shell 命令**（命令行含该字符串），直接 SIGTERM 自己。
→ 表现：命令返回 `signal 15`，进程莫名退出。

**正确**：`pkill -f "sing-box run"` 或用 `pgrep -f ... | head -1` 取 PID 后 `kill <pid>`。

---

## 3. git 里的字符串数组 vs 对象数组（2026-11，Xboard）

某面板 rename API 要求 `{"files":[{"from":"a","to":"b"}]}`，传字符串数组 `["a","b"]` 报 422。
→ 通用教训：**API 报「must be an array」时，先确认是对象数组还是字符串数组**，别只看字段名。

---

## 4. WebView：`onPageStarted` 里改 WebSettings = 无限重载（2026-11，fix32）

在 `onPageStarted` 里设 `settings.userAgentString`，Chromium 认为文档身份变了会**重启加载** → 再次进 `onPageStarted` → 无限循环，页面永远打不开。

**规则**：`onPageStarted` / `onPageFinished` 里**只读不写** WebSettings。UA / viewport / 缩放这类必须一次性在 `configureWebView` 或 `Application.onCreate` 设好。

**推论**：任何"伪装"必须**全局自洽**，不要搞 per-host 临时切换。fix33 就是改成了运行时派生真实 UA，一劳永逸。

---

## 5. UA 与 Client Hints 必须版本一致（2026-11，fix32）

Google 判定"此浏览器或应用可能不安全"的直接原因：UA 写死 `Chrome/134`，而 WebView 发的 `Sec-CH-UA` 是 `v="138"`。
→ UA-Reduction 一致性校验会直接判死。

**规则**：UA 的 Chrome 主版本必须从 `WebSettings.getDefaultUserAgent()` 取，不能写死。同时剥掉 `; wv`、`Version/4.0 `、` Build/xxx`。

---

## 6. 浏览器问题先看网络层，再看伪装层（2026-11，fix25 绕了两轮）

看到"Google 登录打不开"第一反应改 UA，实际根因是 `net_error -100`（TLS 被重置）。

**规则**：浏览器异常先 grep 日志里的 `handshake failed` / `net_error` / `ERR_`。有网络错误先修网络，别动伪装。

---

## 7. WebView 的 `ScriptHandler.remove()` 在 138 上静默 no-op（2026-10，fix22c-e）

`addDocumentStartJavaScript` 返回的 `ScriptHandler.remove()` 在 WebView 138 上不报错也不生效。
→ 三轮返工才用 `localStorage` 跨文档标志（kill-guard）绕过。

**规则**：document-start 脚本无法从已加载文档撤销，跨文档撤销必须靠持久化标志。

---

## 8. 手写 ASN.1 解析会算出假证书指纹（2026-11，踩了两次）

APK v2 签名块的层级偏移极易算错（`[u64 size][pairs][u64 size][magic]` 里 block_start 到底怎么算）。
两次手写解析得到两个不同指纹：`5882d70f...`(1383 字节) 和 `67740d38...`(1387 字节)，还据此误判过"签名变了"。

**真值**（openssl 验证 DER 可解析 + subject 确认）：

```
SHA-256: 5882d70f98722fe1834d4b8d05c45d8ee742d1aea89022d7418335c811cfb9c5
DER:     1383 字节
Subject: C=CN, O=MGCWM, OU=Personal, CN=MGCWM OpenMinis Android
```

**规则**：不许手写。用 `scripts/collab/verify-apk.sh`，它内部是"扫描 DER 序列头 -> openssl 试解析 -> 只认能解析成 X.509 的"。机器验证 > 人脑算偏移。

## 9. BusyBox ash 不支持 bash 语法（长期）

`{a,b,c}` 花括号展开、`arr=(...)` 数组、`cat <<EOF` 长 heredoc 都不可靠。
→ 写脚本用 `/bin/sh` POSIX 语法，或先 `file_write` 落到磁盘再 `sh script.sh` 执行。

---

## 10. CI 失败先判"网络抽风"还是"代码错"（2026-11）

已遇到两次纯网络导致：
- jitpack：`Premature end of Content-Length`（下载 AAR 中途断）
- sum.golang.org：`INTERNAL_ERROR`（Go 模块校验）

**规则**：看失败步骤是不是在下载/校验阶段。是 → 重跑一次 job，别改代码。

---

## 11. `shell_execute` 命令长度：没有硬上限，别自己吓自己（2026-12 fix39 复核）

旧说法「单条命令上限 1000 字符、超长会被截断成占位符」在执行路径里**不存在**：`executeShellCommand → ExecutionCoordinator → PersistentShell` 全程没有长度检查，命令走 stdin（一次性进程走 argv，上限 ~128KB）。1000 字只是工具说明里的劝导，它的真实来源是**传输截断**：命令本身是模型输出，响应被 output-token 上限切断时参数 JSON 不完整，会被 ToolJsonRepair 修复或（对 file_write/file_edit）直接拒绝——那是「流被切断」，不是「命令太长被 app 拒」。

**规则**：普通长命令直接发没问题；脚本特别长时仍建议 `file_write` 落文件再跑——为了好重跑、好修改，也为了少占输出 token，不是怕被拒。

### 12. 同一个函数在不同调用点语义相反（2026-12，fix35）

`GoogleAuthRouter.shouldRouteExternally()` 返回 true 时：

- `BrowserUseManager:851`（agent）→ 借用入口代理，**返回 false，留在 WebView 内**
- `WebViewHolder:148` / `MinisSkillsBrowserScreen:178`（用户浏览）→ **openInCustomTab，跳外部 Chrome**

名字说的「externally」只对后一处成立。同一份域名清单驱动两种相反行为，
把它做成配置项时用户无法只选其中一个。

**规则**：改任何「路由/判断」类函数前，`rg -n '<函数名>'` 列出全部调用点，
逐个读上下文确认返回值语义。名字不可信，调用点才可信。
