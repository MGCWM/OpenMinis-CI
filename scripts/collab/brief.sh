#!/bin/sh
# brief.sh — 开工简报。回答一个问题：「上一个 AI 干了什么，我现在能接着干吗」
#
# 用法: sh scripts/collab/brief.sh [最近任务数，默认 5]
set -u
cd "$(dirname "$0")/../.." || exit 1
N="${1:-5}"

echo "══════════════════════════════════════════════"
echo " 开工简报  $(date '+%Y-%m-%d %H:%M')"
echo "══════════════════════════════════════════════"

echo ""
echo "── 仓库 ──"
echo "  分支   $(git rev-parse --abbrev-ref HEAD 2>/dev/null)"
echo "  HEAD   $(git log -1 --format='%h %s' 2>/dev/null)"
echo "  作者   $(git log -1 --format='%an' 2>/dev/null)"
echo "  未提交 $(git status --porcelain 2>/dev/null | wc -l) 个文件"

if [ -f docs/collab/state.json ]; then
  echo ""
  echo "── 当前状态 (state.json) ──"
  python3 - <<'PY'
import json
try:
    d = json.load(open('docs/collab/state.json'))
except Exception as e:
    print("  读取失败:", e); raise SystemExit
v = d.get('version') or {}
print("  版本     %s / %s" % (v.get('versionName','?'), v.get('versionCode','?')))
a = d.get('latest_artifact') or {}
if a:
    print("  最新产物 %s" % str(a.get('file','?')).split('/')[-1])
    print("           md5=%s ci=%s 真机验证=%s" % (a.get('md5','?'), a.get('ci_run','?'), a.get('verified_on_device','?')))
ws = d.get('working_state') or {}
if ws.get('in_progress'): print("  进行中   %s" % ws['in_progress'])
if ws.get('blocked'):    print("  阻塞     %s" % ws['blocked'])
nu = ws.get('next_up') or d.get('next_up') or []
if nu:
    print("  下一步:")
    for x in nu: print("    - %s" % x)
ki = d.get('known_issues') or []
if ki:
    print("  已知问题:")
    for x in ki:
        if isinstance(x, dict):
            print("    - [%s] %s %s" % (x.get('severity','?'), x.get('id',''), x.get('title','')))
        else:
            print("    - %s" % x)
PY
fi

DIR=docs/collab/tasks
echo ""
echo "── 最近 $N 个任务（上一个 AI 干了什么）──"
if [ -d "$DIR" ] && [ -n "$(ls -1t "$DIR"/*.md 2>/dev/null | grep -v INDEX)" ]; then
  ls -1t "$DIR"/*.md 2>/dev/null | grep -v INDEX | head -"$N" | while read -r f; do
    echo ""
    head -1 "$f" | sed 's|^# |  ■ |'
    grep -m1 '\*\*执行者\*\*' "$f" | sed 's|.*\*\*执行者\*\*: *|    执行者: |'
    grep -m1 '\*\*状态\*\*' "$f" | sed 's|.*\*\*状态\*\*: *|    状态:   |'
    # 「对后续的影响」是下一手最需要的一段
    awk '/^## 对后续的影响/{flag=1;next}/^## /{flag=0}flag' "$f" \
      | grep -v '^\s*$' | grep -v '^<!--' | sed 's/^/    影响: /' | head -4
    awk '/^## 遗留/{flag=1;next}/^## /{flag=0}flag' "$f" \
      | grep -E '^\s*- \[ \] .+' | grep -v '没有就删掉' | sed 's/^\s*- \[ \] /    TODO: /' | head -3
  done
else
  echo "  （还没有任务卡。你做完一件事记得 sh scripts/collab/task.sh new \"标题\"）"
fi

echo ""
echo "── 已知的坑（动之前先扫一眼）──"
if [ -f docs/collab/TRAPS.md ]; then
  grep -E '^### |^## ' docs/collab/TRAPS.md | sed 's/^### /  · /; s/^## /  ◆ /' | head -15
fi

echo ""
echo "── 动手前 ──"
echo "  1) sh scripts/collab/doctor.sh    环境检查"
echo "  2) 读 docs/collab/DECISIONS.md    已定死的决策，别再讨论"
echo "  3) 干完写卡 sh scripts/collab/task.sh new \"标题\""
echo "  4) 推送 sh scripts/collab/push.sh"
