#!/bin/sh
# scripts/collab/claim.sh — 区域认领锁
#
# 用法：
#   claim.sh acquire <area> [note]   # 认领（push 成功才算占住）
#   claim.sh release <area>          # 释放
#   claim.sh status                  # 看所有锁
#   claim.sh steal <area> [reason]   # 强行接管过期的锁
#
# 环境变量：
#   AGENT_ID       你的身份，如 minis-a / claude-code-b（默认取 hostname）
#   AGENT_SESSION  会话 id 前 8 位
#   CLAIM_TTL      锁有效期分钟，默认 90
#
# 退出码：0 成功 / 1 失败（被占 / push 冲突）

set -u
cd "$(dirname "$0")/../.." || exit 1

# --- 远端自动探测：优先 collab.remote 配置 > ci > origin ---
detect_remote() {
  if [ -n "${COLLAB_REMOTE:-}" ]; then echo "$COLLAB_REMOTE"; return; fi
  R=$(git config --get collab.remote 2>/dev/null)
  if [ -n "$R" ]; then echo "$R"; return; fi
  for cand in ci origin; do
    if git remote | grep -qx "$cand"; then echo "$cand"; return; fi
  done
  echo origin
}

AGENT_ID="${AGENT_ID:-$(git config --get collab.agent 2>/dev/null || echo "")}"
if [ -z "$AGENT_ID" ]; then
  echo "!! 未设置身份，拒绝执行。" >&2
  echo "   同机两个 AI 靠 hostname 会撞名，所以必须显式声明：" >&2
  echo "     一次性: git config collab.agent minis-b" >&2
  echo "     本次:   AGENT_ID=minis-b sh scripts/collab/claim.sh ..." >&2
  exit 2
fi
AGENT_SESSION="${AGENT_SESSION:-$(printf '%s' "${PPID:-0}")}"
TTL="${CLAIM_TTL:-90}"
LOCK_DIR="docs/collab/locks"
BRANCH="${COLLAB_BRANCH:-tall2}"
REMOTE=$(detect_remote)

now_iso() { date -u +"%Y-%m-%dT%H:%M:%SZ"; }
now_epoch() { date -u +%s; }

mkdir -p "$LOCK_DIR"


# --- area 白名单（与 docs/collab/CLAIMS.md 一致）---
is_valid_area() {
  case "$1" in
    browser|network|chat|ui|go|build|docs) return 0 ;;
    *) return 1 ;;
  esac
}
guard_area() {
  if ! is_valid_area "$1"; then
    echo "!! 未知区域 '$1'" >&2
    echo "   合法值: browser network chat ui go build docs" >&2
    echo "   要新增区域请先改 docs/collab/CLAIMS.md 与 claim.sh 的 is_valid_area" >&2
    exit 2
  fi
}

area_file() { printf '%s/%s.json' "$LOCK_DIR" "$1"; }

# 读锁的字段
lock_field() {
  python3 - "$1" "$2" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[1]))
    v = d.get(sys.argv[2], "")
    print(v if v is not None else "")
except Exception:
    print("")
PY
}

# 剩余秒数（负数=已过期）
remaining() {
  python3 - "$1" <<'PY'
import json, sys, time
try:
    d = json.load(open(sys.argv[1]))
    exp = float(d.get("expires_epoch", 0))
    print(int(exp - time.time()))
except Exception:
    print(-1)
PY
}

cmd_acquire() {
  AREA="${1:-}"; NOTE="${2:-}"
  [ -z "$AREA" ] && { echo "用法: claim.sh acquire <area> [note]"; exit 1; }
  guard_area "$AREA"
  F=$(area_file "$AREA")

  if [ -f "$F" ]; then
    OWNER=$(lock_field "$F" agent)
    REM=$(remaining "$F")
    if [ "$OWNER" = "$AGENT_ID" ]; then
      echo "已持有 $AREA（本 agent），续期 TTL=${TTL}m"
    elif [ "$REM" -gt 0 ] 2>/dev/null; then
      echo "!! $AREA 被 $OWNER 占用，剩余 $((REM/60)) 分钟"
      echo "   看 docs/collab/LOG.md 里 $OWNER 最近在干什么；能等就等，"
      echo "   不能等用: claim.sh steal $AREA \"理由\""
      exit 1
    else
      echo "锁已过期（$OWNER），自动接管"
    fi
  fi

  EXP=$(( $(now_epoch) + TTL * 60 ))
  cat > "$F" <<EOF
{
  "area": "$AREA",
  "agent": "$AGENT_ID",
  "session": "$AGENT_SESSION",
  "since": "$(now_iso)",
  "expires_epoch": $EXP,
  "ttl_minutes": $TTL,
  "note": "$NOTE",
  "host": "$(hostname 2>/dev/null || echo -)"
}
EOF

  git add "$F" >/dev/null 2>&1
  if git commit -q -m "chore(collab): claim $AREA by $AGENT_ID

Agent: $AGENT_ID
Session: $AGENT_SESSION
Verified: 本地锁文件写入成功" >/dev/null 2>&1; then
    if git push -q "$REMOTE" "$BRANCH" 2>/dev/null; then
      echo "OK 占住 $AREA（TTL ${TTL}m），已 push"
    else
      echo "!! 本地提交成功但 push 失败 —— 可能别人抢先占了这个区域"
      echo "   执行: git pull --rebase $REMOTE $BRANCH  然后 claim.sh status"
      exit 1
    fi
  else
    echo "（锁文件无变化，跳过提交）"
  fi
}

cmd_release() {
  AREA="${1:-}"
  [ -z "$AREA" ] && { echo "用法: claim.sh release <area>"; exit 1; }
  F=$(area_file "$AREA")
  if [ ! -f "$F" ]; then echo "$AREA 未被占用"; return 0; fi
  OWNER=$(lock_field "$F" agent)
  if [ "$OWNER" != "$AGENT_ID" ]; then
    echo "!! $AREA 属于 $OWNER，不是你的锁。要强行释放用 claim.sh steal"
    exit 1
  fi
  git rm -q --cached "$F" >/dev/null 2>&1
  rm -f "$F"
  git commit -q -m "chore(collab): release $AREA by $AGENT_ID

Agent: $AGENT_ID
Session: $AGENT_SESSION
Verified: 锁文件已删除" >/dev/null 2>&1
  git push -q "$REMOTE" "$BRANCH" 2>/dev/null && echo "OK 释放 $AREA" || echo "!! 释放已提交但 push 失败，稍后重试"
}

cmd_steal() {
  guard_area "${1:-}"
  AREA="${1:-}"; REASON="${2:-未说明}"
  [ -z "$AREA" ] && { echo "用法: claim.sh steal <area> \"理由\""; exit 1; }
  F=$(area_file "$AREA")
  OLD="(无)"
  if [ -f "$F" ]; then OLD=$(lock_field "$F" agent); fi
  echo "接管 $AREA：$OLD -> $AGENT_ID（理由：$REASON）"
  # 记历史
  printf '| %s | %s | %s | %s | %s |\n' "$(now_iso)" "$AREA" "$OLD" "$AGENT_ID" "$REASON" \
    >> docs/collab/CLAIMS.md
  rm -f "$F"
  TTL="$TTL" cmd_acquire "$AREA" "stolen from $OLD: $REASON"
}

cmd_status() {
  printf '%-10s %-16s %-10s %-8s %s\n' AREA AGENT SESSION REMAIN NOTE
  printf '%-10s %-16s %-10s %-8s %s\n' "----------" "----------------" "----------" "--------" "----"
  FOUND=0
  for F in "$LOCK_DIR"/*.json; do
    [ -f "$F" ] || continue
    FOUND=1
    A=$(basename "$F" .json)
    O=$(lock_field "$F" agent)
    S=$(lock_field "$F" session)
    N=$(lock_field "$F" note)
    R=$(remaining "$F")
    if [ "$R" -gt 0 ] 2>/dev/null; then RS="$((R/60))m"; else RS="过期"; fi
    printf '%-10s %-16s %-10s %-8s %s\n' "$A" "$O" "$S" "$RS" "$N"
  done
  if [ "$FOUND" = "0" ]; then echo "（当前无人占用）"; fi
  return 0
}

case "${1:-}" in
  acquire) shift; cmd_acquire "$@" ;;
  release) shift; cmd_release "$@" ;;
  steal)   shift; cmd_steal "$@" ;;
  status)  cmd_status ;;
  *) echo "用法: claim.sh {acquire|release|status|steal} <area> [note]"; exit 1 ;;
esac
