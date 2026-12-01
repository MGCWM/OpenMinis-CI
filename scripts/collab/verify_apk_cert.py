#!/usr/bin/env python3
"""从 APK 的 v2 签名块里提取签名证书并算 SHA-256。

不依赖精确的 ASN.1 层级偏移（那容易算错，历史上就因此得出过假指纹）。
做法：定位 v2 块 -> 在块内扫描所有形如 0x30 0x82 LL LL 的 DER 序列头
     -> 用 openssl 试解析成 X.509 -> 取最小那个（签名证书链里第一个）。

用法: verify_apk_cert.py <apk> [baseline_sha256] [expected_der_len]
退出码: 0 匹配/提取成功  1 失败
"""
import sys
import struct
import hashlib
import tempfile
import subprocess
import os

MAGIC = b"APK Sig Block 42"
V2_ID = 0x7109871A


def find_v2_block(data: bytes):
    """返回 v2 签名块的 (value_start, value_end)，找不到返回 None。"""
    tail = data.rfind(MAGIC)
    if tail < 0:
        return None
    # 结构: [u64 size][pairs...][u64 size][magic:16]
    # 尾部 size 紧邻 magic 之前
    trailing_size = struct.unpack("<Q", data[tail - 8:tail])[0]
    block_start = tail + 8 - trailing_size
    if block_start < 0:
        return None
    p = block_start + 8
    limit = tail - 8
    while p + 12 <= limit:
        plen = struct.unpack("<Q", data[p:p + 8])[0]
        if plen < 4 or p + 8 + plen > limit:
            break
        pid = struct.unpack("<I", data[p + 8:p + 12])[0]
        if pid == V2_ID:
            return p + 12, p + 8 + plen
        p += 8 + plen
    return None


def scan_der_candidates(buf: bytes):
    """在 buf 里扫 DER SEQUENCE 头，产出 (offset, candidate_bytes)。"""
    i = 0
    n = len(buf)
    while i + 4 <= n:
        if buf[i] == 0x30 and buf[i + 1] == 0x82:
            total = 4 + ((buf[i + 2] << 8) | buf[i + 3])
            if 200 <= total <= 8192 and i + total <= n:
                yield i, buf[i:i + total]
        i += 1


def openssl_ok(der: bytes) -> bool:
    fd, path = tempfile.mkstemp(suffix=".der")
    try:
        os.write(fd, der)
        os.close(fd)
        r = subprocess.run(
            ["openssl", "x509", "-inform", "DER", "-in", path, "-noout", "-subject"],
            capture_output=True,
        )
        return r.returncode == 0
    except Exception:
        return False
    finally:
        try:
            os.unlink(path)
        except OSError:
            pass


def main():
    if len(sys.argv) < 2:
        print("usage: verify_apk_cert.py <apk> [baseline] [der_len]")
        return 1
    apk = sys.argv[1]
    baseline = sys.argv[2] if len(sys.argv) > 2 else None
    want_len = int(sys.argv[3]) if len(sys.argv) > 3 else None

    data = open(apk, "rb").read()
    block = find_v2_block(data)
    if not block:
        print("FAIL 找不到 v2 (0x7109871a) 签名块")
        return 1
    vs, ve = block
    value = data[vs:ve]
    print("v2 value: offset %d..%d (%d 字节)" % (vs, ve, len(value)))

    certs = []
    for off, der in scan_der_candidates(value):
        if openssl_ok(der):
            sha = hashlib.sha256(der).hexdigest()
            certs.append((len(der), sha, off))

    if not certs:
        print("FAIL 块内没找到可解析的 X.509 证书")
        return 1

    # 去重，按 DER 长度升序（链里签名证书通常最短）
    seen = {}
    for ln, sha, off in certs:
        if sha not in seen:
            seen[sha] = (ln, off)
    uniq = sorted([(ln, sha, off) for sha, (ln, off) in seen.items()])

    print("找到 %d 个不同证书:" % len(uniq))
    for ln, sha, off in uniq:
        print("  DER %4d 字节  %s  (块内偏移 %d)" % (ln, sha, off))

    primary_len, primary_sha, _ = uniq[0]
    print("主签名证书: DER %d 字节, SHA-256 %s" % (primary_len, primary_sha))

    if baseline:
        hit = any(sha == baseline for _, sha, _ in uniq)
        if hit:
            print("PASS 基线证书在场")
            if want_len and primary_len != want_len:
                print("  注意: 主证书 DER %d 字节，基线记录 %d 字节" % (primary_len, want_len))
            return 0
        print("FAIL 基线证书不在块内（期望 %s）" % baseline)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
