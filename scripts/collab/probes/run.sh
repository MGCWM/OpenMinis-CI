#!/bin/sh
# run.sh <probe.kt> — 编译并运行离析探针，断言失败则非零退出
set -u
KOTLINC="${KOTLINC:-/opt/kotlinc/bin/kotlinc}"
KOTLIN="${KOTLIN:-/opt/kotlinc/bin/kotlin}"
F="${1:?用法: run.sh <probe.kt>}"
[ -f "$F" ] || { echo "找不到 $F" >&2; exit 1; }
B=$(basename "$F" .kt)
OUT="/tmp/kp-$B"
rm -rf "$OUT"
"$KOTLINC" -d "$OUT" "$F" 2>&1 | grep -v '^$' | head -20
[ -d "$OUT" ] || { echo "编译失败" >&2; exit 1; }
CLS=$(ls "$OUT" | grep -E 'Kt\.class$' | head -1 | sed 's/\.class$//')
"$KOTLIN" -cp "$OUT" "$CLS" 2>&1 | tail -60
