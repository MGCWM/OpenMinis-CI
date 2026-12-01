#!/bin/sh
# doctor.sh — 接手前自检。任何 FAIL 都必须先解决再干活。
set -u
cd "$(dirname "$0")/../.." || exit 1
FAIL=0; WARN=0
ok(){ printf '  \033[32mOK\033[0m   %s\n' "$1"; }
info(){ printf '  \033[36m··\033[0m   %s\n' "$1"; }
warn(){ printf '  \033[33mWARN\033[0m %s\n' "$1"; WARN=$((WARN+1)); }
bad(){ printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAIL=$((FAIL+1)); }

echo "== 1. git 身份与远端 =="
R=$(git config --get collab.remote 2>/dev/null || echo "")
[ -n "$R" ] && ok "collab.remote=$R" || warn "collab.remote 未设（将自动探测 ci）"
URL=$(git remote get-url ci 2>/dev/null || echo "")
case "$URL" in
  *OpenMinis-CI*) ok "ci -> $URL" ;;
  "") bad "没有 ci 远端！推送无处可去" ;;
  *) bad "ci 指向异常: $URL" ;;
esac
OURL=$(git remote get-url origin 2>/dev/null || echo "")
case "$OURL" in
  *OpenMinis-CI*) : ;;
  "") : ;;
  *) info "origin=$OURL（另一个仓库；pre-push 已硬拦，别用它 push）" ;;
esac
BR=$(git rev-parse --abbrev-ref HEAD 2>/dev/null)
[ "$BR" = "tall2" ] && ok "分支 tall2" || bad "当前分支是 $BR，应为 tall2"

echo "== 2. AI 身份 =="
A=$(git config --get collab.agent 2>/dev/null || echo "")
[ -n "$A" ] && ok "collab.agent=$A" || warn "collab.agent 未设 —— claim 会被拒绝（git config collab.agent minis-b）"

UN=$(git config user.name 2>/dev/null || echo "")
case "$UN" in
  Minis-A|Minis-B) ok "user.name=$UN（可区分）" ;;
  "") bad "user.name 未设 —— git log 看不出谁提交的" ;;
  *) warn "user.name=$UN —— 同一账号下两个 AI 会都用这个名字，git log 分不清。设成 Minis-A / Minis-B" ;;
esac

echo "== 3. 钩子 =="
H=$(git config --get core.hooksPath 2>/dev/null || echo "")
[ "$H" = ".githooks" ] && ok "core.hooksPath=.githooks" || warn "钩子未启用（git config core.hooksPath .githooks）"
[ -x .githooks/pre-push ] && ok "pre-push 存在且可执行" || warn "pre-push 缺失或不可执行"

echo "== 4. 工具链 =="
for t in python3 openssl git rg; do
  command -v $t >/dev/null 2>&1 && ok "$t" || bad "$t 缺失"
done
[ -x /opt/kotlinc/bin/kotlinc ] && ok "kotlinc (/opt/kotlinc)" || warn "kotlinc 缺失 —— 无法做离析探针编译"

echo "== 5. 产物目录 =="
if [ -d /var/minis/attachments ] && [ -w /var/minis/attachments ]; then
  ok "/var/minis/attachments 可写"
else
  warn "/var/minis/attachments 不可用（可能不是 Minis 环境）"
fi

echo "== 6. 状态一致性 =="
S=$(python3 -c "import json;print(json.load(open('docs/collab/state.json'))['head_commit'])" 2>/dev/null || echo "?")
H2=$(git rev-parse --short HEAD)
if [ "$S" = "$H2" ]; then
  ok "state.json head_commit == HEAD ($H2)"
elif git log --format=%h -5 | grep -qx "$S"; then
  ok "state.json 记 $S（HEAD 前 5 个提交内，可接受——更新它会自己产生新提交）"
else
  warn "state.json 记的是 $S，落后超过 5 个提交（HEAD=$H2），跑 state.sh set --commit $H2"
fi

echo "== 7. 遗留锁 =="
if [ -d docs/collab/locks ] && [ -n "$(ls -A docs/collab/locks 2>/dev/null)" ]; then
  info "有区域锁：$(ls docs/collab/locks | tr '\n' ' ')（只有同时开工才需要，轮流接手可忽略）"
else
  ok "无区域锁"
fi

echo "== 7b. 任务卡 =="
TC=$(ls -1 docs/collab/tasks/*.md 2>/dev/null | grep -v INDEX | wc -l)
if [ "$TC" -gt 0 ]; then
  LAST=$(ls -1t docs/collab/tasks/*.md 2>/dev/null | grep -v INDEX | head -1)
  ok "$TC 张任务卡，最新：$(head -1 "$LAST" | sed 's/^# //')"
else
  warn "还没有任务卡 —— 干完活要写 sh scripts/collab/task.sh new "标题""
fi

echo "== 8. 工作树 =="
if [ -z "$(git status --porcelain)" ]; then ok "干净"
else warn "有未提交改动："; git status --short | sed 's/^/     /'; fi

echo ""
if [ $FAIL -gt 0 ]; then
  printf '\033[31m%d 项 FAIL，%d 项 WARN —— 先修 FAIL 再开工\033[0m\n' $FAIL $WARN; exit 1
elif [ $WARN -gt 0 ]; then
  printf '\033[33m0 项 FAIL，%d 项 WARN —— 可以开工，但看一眼上面\033[0m\n' $WARN
else
  printf '\033[32m全部通过 —— 可以开工\033[0m\n'
fi
