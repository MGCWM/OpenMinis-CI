#!/bin/sh
# scripts/collab/log.sh — 追加工作日志
#
# 用法：
#   log.sh "标题" "正文"
#   log.sh "标题"     # 正文从 stdin 读
#
# 例：
#   log.sh "fix34 完成" "改了什么：...
#   为什么：...
#   验证：..."
#
# 只追加到 docs/collab/LOG.md 末尾的标记之前，永不修改已有条目。

set -u
cd "$(dirname "$0")/../.." || exit 1

AGENT_ID="${AGENT_ID:-$(hostname 2>/dev/null || echo unknown-agent)}"
AGENT_SESSION="${AGENT_SESSION:-${PPID:-0}}"
LOG="docs/collab/LOG.md"
MARKER='<!-- 新条目追加在这里之上 -->'

TITLE="${1:-}"
if [ -z "$TITLE" ]; then
  echo "用法: log.sh \"标题\" [\"正文\"]"
  exit 1
fi

if [ -n "${2:-}" ]; then
  BODY="$2"
else
  BODY=$(cat)
fi

if [ -z "$BODY" ]; then
  echo "!! 正文为空。日志必须有内容（改了什么/为什么/验证/下一步）"
  exit 1
fi

STAMP=$(date +"%Y-%m-%d %H:%M")

# 构造新条目
NEW=$(mktemp)
{
  printf -- '---\n\n'
  printf '## %s · %s\n\n' "$STAMP" "$TITLE"
  printf '%s\n\n' "$BODY"
  printf '_记录者: %s · 会话 %s_\n\n' "$AGENT_ID" "$AGENT_SESSION"
} > "$NEW"

# 插到标记之前；没有标记就追加到末尾
if grep -qF "$MARKER" "$LOG" 2>/dev/null; then
  TMP=$(mktemp)
  awk -v marker="$MARKER" -v newfile="$NEW" '
    { if (index($0, marker) > 0) { while ((getline line < newfile) > 0) print line; close(newfile) } print }
  ' "$LOG" > "$TMP"
  mv "$TMP" "$LOG"
else
  cat "$NEW" >> "$LOG"
fi
rm -f "$NEW"

echo "OK 已追加日志: $TITLE"
echo "   （记得 git add docs/collab/LOG.md 并提交）"
