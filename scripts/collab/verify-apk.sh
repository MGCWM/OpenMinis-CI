#!/bin/sh
# scripts/collab/verify-apk.sh — APK 三件套核验（md5 / 证书 / dex 符号）
#
# 用法：
#   verify-apk.sh <apk路径> [dex符号1 dex符号2 ...]
#
# 检查项：
#   1. md5 + 文件大小
#   2. 签名证书：调用 verify_apk_cert.py（扫描 DER + openssl 验证，不手写偏移）
#      基线 SHA-256 = 5882d70f...，DER 1383 字节，subject=CN=MGCWM OpenMinis Android
#   3. 可选：classes.dex 里必须出现的字符串（证明代码真进了包）
#
# 退出码：0 全部通过 / 1 有失败项

set -u
APK="${1:-}"
[ -z "$APK" ] && { echo "用法: verify-apk.sh <apk> [symbol...]"; exit 1; }
[ -f "$APK" ] || { echo "!! 文件不存在: $APK"; exit 1; }
shift

BASELINE="5882d70f98722fe1834d4b8d05c45d8ee742d1aea89022d7418335c811cfb9c5"
DER_LEN="1383"
HERE=$(dirname "$0")
FAIL=0

say() { printf '%s\n' "$*"; }
rule() { printf '%s\n' "----------------------------------------"; }

say "== 1. 文件 =="
MD5=$(md5sum "$APK" | cut -d' ' -f1)
SIZE=$(stat -c %s "$APK" 2>/dev/null || wc -c < "$APK")
say "路径: $APK"
say "md5 : $MD5"
say "大小: $SIZE"
rule

say "== 2. 签名证书 =="
if python3 "$HERE/verify_apk_cert.py" "$APK" "$BASELINE" "$DER_LEN"; then
  :
else
  FAIL=1
fi
rule

# 3. dex 符号
if [ $# -gt 0 ]; then
  say "== 3. dex 符号 =="
  TMP=$(mktemp -d)
  if unzip -o -q "$APK" 'classes*.dex' -d "$TMP" 2>/dev/null; then
    for SYM in "$@"; do
      if strings "$TMP"/classes*.dex 2>/dev/null | grep -qF "$SYM"; then
        say "PASS $SYM"
      else
        say "FAIL 缺少符号: $SYM"
        FAIL=1
      fi
    done
  else
    say "FAIL 无法解出 dex"
    FAIL=1
  fi
  rm -rf "$TMP"
  rule
fi

if [ "$FAIL" = "0" ]; then
  say "结果: 全部通过"
  exit 0
else
  say "结果: 有失败项 —— 不要归档这个包"
  exit 1
fi
