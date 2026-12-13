# MagicDNS Go 侧兜底：节点无上游时用 netmap 自答 tailnet 名

- **日期**: 2026-12-13
- **执行者**: minis-b
- **起始提交**: f7e37d1
- **状态**: 真机复测全 PASS，关闭（2026-12-14 00:31 minis-a）

## 需求原文

minis-a 复测报告（2026-12-13 22:37，cai 转发）：数据面通、拦截层正常，
唯一缺口是节点 DNS 上游缺失——「getting OS base config is not supported」，
tailnet 未配全局 nameserver 时连 *.ts.net 也 0ms SERVFAIL。
修法 A（后台加全局 nameserver）与 B（Go 侧内置兜底）二选一，cai 选 B：「你做 Go 侧兜底」。

## 改了什么

| 文件 | 改动 |
|---|---|
| deps/rclone-mobile/tsnet/dnsfallback.go | 新增：SERVFAIL 判定 + 用 netmap 快照自答 MagicDNS 名（已知 peer/self 给 Tailscale IP，未知后缀内名字 NXDOMAIN，公开名不碰） |
| deps/rclone-mobile/tsnet/proxyview.go | routeCache 新增 hosts（全名→TailscaleIPs，self+peers，refresh 时填充）；ProxyView.QueryDNS 在节点 resolver 报错或 SERVFAIL 时走兜底 |
| deps/rclone-mobile/tsnet/dnsfallback_test.go | 新增单测：A/AAAA/NODATA/NXDOMAIN/公开名与仿冒后缀不处理/空后缀不处理/SERVFAIL 判定 |

## 为什么这么改

- MagicDNS 数据就是 netmap 本身，routeCache 已有快照，不需要新通道。
- 只在 SERVFAIL/报错时兜底：配了全局 nameserver 的 tailnet 行为零变化，
  不与节点 resolver 抢答（它 NXDOMAIN 的名字我们不翻案）。
- 只答后缀内名字：公开名归 guest resolver / exit node，兜底转发内置上游
  会在 exit-node-DNS 模式下把 DNS 漏出 exit node，不做。
- 短名已被 qualifyShortName 改写成全名再进 QueryDNS，兜底看到的是全名，
  restore 负责把问名换回去，链路不用改。

## 怎么验证的

- [x] 单测真跑 PASS（dnsfallback+dnsshort 抽独立模块跑：TestTailnetFallbackAnswer/
      TestDNSServfail/TestQualifyShortName 全过）；GOOS=android go vet ./tsnet/ 干净
      （本机 linux 跑不了整包 test：netmon 符号仅 android/darwin 有，属既有平台限制）
- [x] CI 49123436274 success；verify-apk PASS（md5 499ecc40323eb65f2e0c22c417dbbf27，
      基线证书）；libgojni.so 内 tailnetFallbackAnswer 符号在场
- [x] 真机复测全 PASS（minis-a 2026-12-14）：全名+短名均解析 100.71.139.45
      （+AAAA）；logcat rcode=Success；curl 对端 :8080 400×3；按名字端到端
      （全名/短名/代理/ALL_PROXY）全通；其他设备与公网无回归。
      判读修正：in 0ms 只看 rcode 不看耗时（netmap 自答本就 0ms）；
      getent hosts 只出 AAAA，取 IPv4 用 getent ahostsv4/nslookup

## 对后续的影响

- 上游若修了 Android base config 或用户配了全局 nameserver，兜底自动闲置，
  无需拆除；保留它也无害（只接 SERVFAIL）。
- hosts 快照随 routeCache 5 秒刷新，peer 改名/新设备最迟 5 秒进兜底表。
- TTL 60：peer IP 本就稳定，短 TTL 只防改名后的陈旧缓存。

## 遗留 / 下一步

- [x] minis-a 复测三条全 PASS，六项（1a/1b/2/3/4/5）全部关闭
- [ ] exit-node-DNS 模式下公开名仍依赖节点上游（无上游时 SERVFAIL），
      属既有行为，本次不扩围
