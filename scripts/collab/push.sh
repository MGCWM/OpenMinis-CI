#!/bin/sh
# push.sh — 唯一允许的推送入口。不依赖 git 钩子（某些沙箱会把 core.hooksPath 清空）。
# 用法: sh scripts/collab/push.sh [--check]
set -u
cd "$(dirname "$0")/../.." || exit 1
CHECK=0
[ "${1:-}" = "--check" ] && CHECK=1

REMOTE=$(git config --get collab.remote 2>/dev/null || echo ci)
BR=$(git rev-parse --abbrev-ref HEAD 2>/dev/null)
URL=$(git remote get-url "$REMOTE" 2>/dev/null || echo "")

# 1) 远端必须是 OpenMinis-CI
case "$URL" in
  *OpenMinis-CI*) : ;;
  *) echo "✗ $REMOTE 指向 '$URL'，不是 OpenMinis-CI。拒绝推送。" >&2
     echo "  修: git remote set-url $REMOTE https://github.com/MGCWM/OpenMinis-CI.git" >&2
     exit 1 ;;
esac

# 2) 分支必须是 tall2
[ "$BR" = "tall2" ] || { echo "✗ 当前分支 $BR，只能推 tall2" >&2; exit 1; }

# 3) 作者必须可区分
UN=$(git config user.name 2>/dev/null || echo "")
case "$UN" in
  Minis-A|Minis-B) : ;;
  *) echo "✗ user.name='$UN'，必须是 Minis-A 或 Minis-B（否则 git log 分不清）" >&2; exit 1 ;;
esac

# 4) 工作树必须干净
if [ -n "$(git status --porcelain)" ]; then
  echo "✗ 有未提交改动，先 commit" >&2; git status --short >&2; exit 1
fi

echo "== 同步 =="
git fetch "$REMOTE" tall2 --quiet || { echo "✗ fetch 失败" >&2; exit 1; }
BASE=$(git merge-base HEAD "$REMOTE/tall2")
REMOTE_HEAD=$(git rev-parse "$REMOTE/tall2")
if [ "$BASE" != "$REMOTE_HEAD" ]; then
  if [ "$(git rev-parse HEAD)" = "$BASE" ]; then
    echo "  远端有新提交，快进中…"; git merge --ff-only "$REMOTE/tall2" || exit 1
  else
    echo "  远端有新提交，rebase 中…"; git rebase "$REMOTE/tall2" || { echo "✗ rebase 冲突，手动解决" >&2; exit 1; }
  fi
else
  echo "  已是最新"
fi

[ $CHECK -eq 1 ] && { echo "== --check 通过，未推送 =="; exit 0; }

echo "== 推送 =="
GIT_TERMINAL_PROMPT=0 git push "$REMOTE" tall2 2>&1 | tail -3
echo "  HEAD=$(git rev-parse --short HEAD)"
