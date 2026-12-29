# fix60 WebView代理凭据+blob下载

- **日期**: 2026-12-29
- **执行者**: minis-b
- **起始提交**: 9dcaa2a（fix59）
- **状态**: CI/真机待回填

## 需求原文

富江 fix58 真机报告 FAIL 三条：T1 WebView 外网全断
ERR_TUNNEL_CONNECTION_FAILED、T2 Stop 后 loop 继续、
T9 blob 下载无文件。

## 改了什么

- T1：fix58 answerAuth 要求挑战 host 带端口，真机 WebView 138
  给裸 127.0.0.1，凭据全拒。接受裸 loopback，loopback 页面
  守卫不变；意外 host 记日志。
- T9：fetchBlobDownload 用 webView.post，agent tab 未挂载时
  排队永不执行。下载监听本在 UI 线程，改直接 evaluate + 日志。
- T2：待富江补 [stop-tool]/[stop-choice] logcat 再定。

## 怎么验证的

- [ ] CI
- [ ] 真机：navigate accounts.google.com 打开；blob 下载落盘
- [ ] 签名核验

## 对后续的影响

- answerAuth 伪造面部分恢复，靠 realm+loopback 页面守卫。

## 遗留 / 下一步

- [ ] CI 绿 + verify-apk + 真机回填；T2 证据
