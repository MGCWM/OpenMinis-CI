#!/bin/sh
# scripts/collab/sync.sh — 开工前同步 + 状态摘要
#
# 用法：
#   scripts/collab/sync.sh            # fetch + rebase + 打印摘要
#   scripts/collab/sync.sh --check    # 只看状态，不改动工作树
#
# 退出码：0 干净 / 1 有冲突或本地改动未提交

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

BRANCH="${COLLAB_BRANCH:-tall2}"
REMOTE=$(detect_remote)
CHECK_ONLY=0
[ "${1:-}" = "--check" ] && CHECK_ONLY=1

say() { printf '%s\n' "$*"; }
rule() { printf '%s\n' "------------------------------------------------------------"; }

say "== 仓库 =="
say "路径: $(pwd)"
say "分支: $BRANCH"
say "本地 HEAD: $(git rev-parse --short HEAD 2>/dev/null) $(git log -1 --pretty=%s 2>/dev/null)"
rule

# 未提交改动
DIRTY=$(git status --porcelain | wc -l | tr -d ' ')
if [ "$DIRTY" != "0" ]; then
  say "!! 工作树有 $DIRTY 个未提交改动："
  git status --porcelain | head -20
  say "   先提交或 stash，再同步（避免 rebase 丢失）"
  [ "$CHECK_ONLY" = "1" ] || exit 1
fi

if [ "$CHECK_ONLY" = "0" ]; then
  say "== 拉取 =="
  git fetch "$REMOTE" "$BRANCH" 2>&1 | tail -3
  LOCAL=$(git rev-parse HEAD)
  REMOTE_HEAD=$(git rev-parse "$REMOTE/$BRANCH" 2>/dev/null)
  if [ "$LOCAL" = "$REMOTE_HEAD" ]; then
    say "已是最新，无需 rebase"
  else
    AHEAD=$(git rev-list --count "$REMOTE/$BRANCH..HEAD" 2>/dev/null)
    BEHIND=$(git rev-list --count "HEAD..$REMOTE/$BRANCH" 2>/dev/null)
    say "本地领先 $AHEAD 个提交，落后 $BEHIND 个"
    if [ "${BEHIND:-0}" != "0" ]; then
      say "== rebase =="
      if ! git rebase "$REMOTE/$BRANCH"; then
        say ""
        say "!! rebase 冲突。处理步骤："
        say "   1. 看 docs/collab/LOG.md 判断谁的改动更新"
        say "   2. 解冲突 -> git add <files> -> git rebase --continue"
        say "   3. 完全不想管了 -> git rebase --abort"
        exit 1
      fi
      say "rebase 完成"
    fi
  fi
  rule
fi

# 另一半的最新动态
say "== 远端最近 5 个提交 =="
git log --oneline -5 "$REMOTE/$BRANCH" 2>/dev/null
rule

say "== 协作文档摘要 =="
if [ -f docs/collab/state.json ]; then
  python3 - <<'PY'
import json
try:
    d = json.load(open('docs/collab/state.json'))
    print("更新于: %s (by %s)" % (d.get('updated_at'), d.get('updated_by')))
    print("HEAD:   %s %s" % (d.get('head_commit'), d.get('head_subject')))
    a = d.get('latest_artifact') or {}
    print("产物:   %s md5=%s" % (a.get('file','-'), a.get('md5','-')))
    w = d.get('working_state') or {}
    print("进行中: %s" % (w.get('in_progress') or '无'))
    print("阻塞:   %s" % (w.get('blocked') or '无'))
    print("下一步: %s" % '; '.join(w.get('next_up') or ['-']))
except Exception as e:
    print("state.json 读取失败: %s" % e)
PY
else
  say "（无 state.json）"
fi
rule

say "== LOG 最后 3 条标题 =="
grep -n '^## ' docs/collab/LOG.md 2>/dev/null | tail -3
rule

say "== 当前占用 =="
sh scripts/collab/claim.sh status 2>/dev/null || say "（claim.sh 不可用）"
rule

say "== 记得开工前读 =="
say "  docs/collab/PROTOCOL.md   协议"
say "  docs/collab/TRAPS.md      别重复踩坑"
say "  docs/collab/DECISIONS.md  别重复讨论"
