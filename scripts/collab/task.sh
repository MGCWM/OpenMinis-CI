#!/bin/sh
# task.sh — 任务交接卡（不是并发锁，是给下一个 AI 看的记录）
#
#   task.sh new "<标题>"     新建一张任务卡（自动生成模板 + 更新索引）
#   task.sh list [N]         列出最近 N 张（默认 10）
#   task.sh show <文件>      看一张的全文
#
# 为什么需要：两个 AI 不会同时干活，但会话是无状态的。
# 你不写这张卡，下一个接手的 AI 就不知道你改了什么、为什么改、动了哪里。
set -u
cd "$(dirname "$0")/../.." || exit 1
DIR="docs/collab/tasks"
mkdir -p "$DIR"

AGENT="${AGENT_ID:-$(git config --get collab.agent 2>/dev/null || echo unknown)}"
HEAD_SHA=$(git rev-parse --short HEAD 2>/dev/null || echo "?")

case "${1:-list}" in
new)
  TITLE="${2:?用法: task.sh new \"标题\"}"
  DATE=$(date +%Y-%m-%d)
  N=$(ls "$DIR" 2>/dev/null | grep -c "^$DATE-" || true)
  N=$((N+1))
  SEQ=$(printf "%02d" "$N")
  SLUG=$(printf '%s' "$TITLE" | tr 'A-Z' 'a-z' | sed 's/[^a-z0-9]\+/-/g; s/^-//; s/-$//' | cut -c1-40)
  [ -z "$SLUG" ] && SLUG="task"
  F="$DIR/$DATE-$SEQ-$SLUG.md"
  cat > "$F" <<TPL
# $TITLE

- **日期**: $DATE
- **执行者**: $AGENT
- **起始提交**: $HEAD_SHA
- **状态**: 进行中

## 需求原文

<!-- 用户怎么说的，原话，不要转述 -->

## 改了什么

| 文件 | 改动 |
|---|---|
|  |  |

## 为什么这么改

<!-- 关键决策和理由。下一个 AI 最需要的是这个，不是 diff -->

## 怎么验证的

- [ ] 编译/探针
- [ ] CI
- [ ] 真机
- [ ] 签名核验

## 对后续的影响

<!-- 改了这里会影响什么？下次动哪里要注意？这段最容易丢，写详细 -->

## 遗留 / 下一步

- [ ] （没有就删掉这行）
TPL
  echo "已创建 $F"
  echo "填完记得: git add -A && git commit && sh scripts/collab/push.sh"
  ;;
list)
  N="${2:-10}"
  echo "== 最近 $N 张任务卡 =="
  ls -1t "$DIR"/*.md 2>/dev/null | grep -v INDEX | head -"$N" | while read -r f; do
    T=$(head -1 "$f" | sed 's/^# //')
    ST=$(grep -m1 '\*\*状态\*\*' "$f" | sed 's/.*\*\*状态\*\*: *//')
    WHO=$(grep -m1 '\*\*执行者\*\*' "$f" | sed 's/.*\*\*执行者\*\*: *//')
    printf '  [%s] %-24s %s\n' "$ST" "$WHO" "$T"
  done
  ;;
show)
  F="${2:?用法: task.sh show <文件>}"
  [ -f "$F" ] || F=$(ls -1t "$DIR"/*"$2"* 2>/dev/null | head -1)
  sed -n '1,200p' "$F"
  ;;
*)
  echo "用法: task.sh new \"标题\" | list [N] | show <文件>" >&2
  exit 1
  ;;
esac
