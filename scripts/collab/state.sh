#!/bin/sh
# scripts/collab/state.sh — 读写 docs/collab/state.json
#
# 用法：
#   state.sh show                                   # 打印摘要
#   state.sh get head_commit                        # 取单个字段（点号路径）
#   state.sh set --commit ABC1234 --ci 12345 --verified "..."
#   state.sh note "一句话进度"
#   state.sh issue add "标题" low "详情"
#   state.sh issue close K2
#
# 所有写入都会重写 updated_at / updated_by。

set -u
cd "$(dirname "$0")/../.." || exit 1

AGENT_ID="${AGENT_ID:-$(hostname 2>/dev/null || echo unknown-agent)}"
STATE="docs/collab/state.json"

[ -f "$STATE" ] || { echo "!! 找不到 $STATE"; exit 1; }

cmd="${1:-show}"; shift 2>/dev/null || true

case "$cmd" in
  show)
    python3 - "$STATE" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
print("更新: %s  by %s" % (d.get("updated_at"), d.get("updated_by")))
print("HEAD: %s  %s" % (d.get("head_commit"), d.get("head_subject")))
a = d.get("latest_artifact") or {}
print("产物: %s" % a.get("file", "-"))
print("      md5=%s  ci=%s(%s)  真机=%s" % (
    a.get("md5","-"), a.get("ci_run","-"), a.get("ci_conclusion","-"),
    a.get("verified_on_device","-")))
w = d.get("working_state") or {}
print("进行中: %s" % (w.get("in_progress") or "无"))
print("阻塞:   %s" % (w.get("blocked") or "无"))
print("下一步: %s" % "; ".join(w.get("next_up") or ["-"]))
iss = d.get("known_issues") or []
if iss:
    print("已知问题 %d 个:" % len(iss))
    for i in iss:
        print("  [%s] %s — %s" % (i.get("id"), i.get("severity"), i.get("title")))
PY
    ;;

  get)
    KEY="${1:-}"
    python3 - "$STATE" "$KEY" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
v = d
for p in sys.argv[2].split("."):
    if isinstance(v, dict):
        v = v.get(p)
    else:
        v = None
        break
print(v if v is not None else "")
PY
    ;;

  set)
    python3 - "$STATE" "$AGENT_ID" "$@" <<'PY'
import json, sys, datetime
path, who = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
d = json.load(open(path))

i = 0
while i < len(args):
    k = args[i]
    v = args[i+1] if i+1 < len(args) else ""
    i += 2
    if k == "--commit":
        d["head_commit"] = v
        import subprocess
        try:
            s = subprocess.check_output(["git","log","-1","--pretty=%s", v],
                                        stderr=subprocess.DEVNULL).decode().strip()
            if s: d["head_subject"] = s
        except Exception:
            pass
    elif k == "--ci":
        d.setdefault("latest_artifact", {})["ci_run"] = int(v) if v.isdigit() else v
    elif k == "--conclusion":
        d.setdefault("latest_artifact", {})["ci_conclusion"] = v
    elif k == "--md5":
        d.setdefault("latest_artifact", {})["md5"] = v
    elif k == "--artifact":
        d.setdefault("latest_artifact", {})["file"] = v
    elif k == "--cert":
        d.setdefault("latest_artifact", {})["signature_sha256"] = v
    elif k == "--verified":
        got = (d.get("latest_artifact") or {}).get("verified_on_device", False)
        d.setdefault("latest_artifact", {})["verified_on_device"] = (
            True if v.strip().lower() in ("true","yes","1") or len(v) > 12 else got)
        d["working_state"] = d.get("working_state") or {}
        d["working_state"]["last_verified"] = v
    elif k == "--note":
        d["working_state"] = d.get("working_state") or {}
        d["working_state"]["in_progress"] = v if v else None
    elif k == "--next":
        d["working_state"] = d.get("working_state") or {}
        d["working_state"]["next_up"] = [x for x in v.split(";") if x.strip()]
    else:
        d[k.lstrip("-").replace("-","_")] = v

d["updated_at"] = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
d["updated_by"] = who
json.dump(d, open(path,"w"), ensure_ascii=False, indent=2)
print("OK state.json 已更新 by %s" % who)
PY
    ;;

  note)
    MSG="${1:-}"
    python3 - "$STATE" "$AGENT_ID" "$MSG" <<'PY'
import json, sys, datetime
path, who, msg = sys.argv[1], sys.argv[2], sys.argv[3]
d = json.load(open(path))
d.setdefault("working_state", {})["in_progress"] = msg or None
d["updated_at"] = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
d["updated_by"] = who
json.dump(d, open(path,"w"), ensure_ascii=False, indent=2)
print("OK 进度: %s" % (msg or "已清空"))
PY
    ;;

  issue)
    SUB="${1:-}"; shift 2>/dev/null || true
    case "$SUB" in
      add)
        TITLE="${1:-}"; SEV="${2:-low}"; DETAIL="${3:-}"
        python3 - "$STATE" "$AGENT_ID" "$TITLE" "$SEV" "$DETAIL" <<'PY'
import json, sys, datetime
path, who, title, sev, detail = sys.argv[1:6]
d = json.load(open(path))
iss = d.setdefault("known_issues", [])
nid = "K%d" % (len(iss) + 1)
iss.append({"id": nid, "severity": sev, "title": title,
            "detail": detail, "owner": who})
d["updated_at"] = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
d["updated_by"] = who
json.dump(d, open(path,"w"), ensure_ascii=False, indent=2)
print("OK 新问题 %s: %s" % (nid, title))
PY
        ;;
      close)
        ID="${1:-}"
        python3 - "$STATE" "$AGENT_ID" "$ID" <<'PY'
import json, sys, datetime
path, who, iid = sys.argv[1:4]
d = json.load(open(path))
iss = d.get("known_issues") or []
before = len(iss)
d["known_issues"] = [i for i in iss if i.get("id") != iid]
d["updated_at"] = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
d["updated_by"] = who
json.dump(d, open(path,"w"), ensure_ascii=False, indent=2)
print("OK 关闭 %s（%d -> %d）" % (iid, before, len(d["known_issues"])))
PY
        ;;
      list)
        python3 - "$STATE" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
for i in d.get("known_issues") or []:
    print("[%s] %-5s %s" % (i.get("id"), i.get("severity"), i.get("title")))
    if i.get("detail"): print("        %s" % i["detail"])
PY
        ;;
      *) echo "用法: state.sh issue {add|close|list} ..." ;;
    esac
    ;;

  *) echo "用法: state.sh {show|get|set|note|issue}" ;;
esac
