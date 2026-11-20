#!/usr/bin/env bash
# 抓取 Spring Boot 应用 /actuator/info 的构建信息（分支、版本、提交、构建时间）。
# 用法:
#   ./fetch-build-info.sh <IP>[,<IP>...] [端口或范围...]
# 示例:
#   ./fetch-build-info.sh 10.0.101.144
#   ./fetch-build-info.sh 10.0.101.144 9000-9100
#   ./fetch-build-info.sh 10.0.101.144,10.0.106.110 8080 9001 9010 9011 9015 9032 9036 9037 9040
# 选项:
#   -t <秒>   单次请求超时，默认 2
#   -j <数>   并发数，默认 20
#   --tsv     输出 TSV（便于导入 Excel）
#   --json    输出 JSON 数组
#   -v        列出所有未命中端口
# 默认端口: 8080 与 9000-9100，能抓到多少算多少。
# 依赖: curl；解析优先 jq，其次 python3，最后 sed（字段不全时降级为 -）。

set -u

TIMEOUT=2
CONCURRENCY=20
FORMAT=table
VERBOSE=0
TARGET=""
PORT_ARGS=()

usage() {
  sed -n '2,/^# 依赖:/p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    -t) TIMEOUT="${2:-2}"; shift 2 ;;
    -j) CONCURRENCY="${2:-20}"; shift 2 ;;
    --tsv) FORMAT=tsv; shift ;;
    --json) FORMAT=json; shift ;;
    -v|--verbose) VERBOSE=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "未知选项: $1" >&2; usage; exit 2 ;;
    *)
      if [ -z "$TARGET" ]; then TARGET="$1"; else PORT_ARGS+=("$1"); fi
      shift ;;
  esac
done

if [ -z "$TARGET" ]; then
  usage >&2
  exit 2
fi

# 展开端口参数，支持 9000-9100 这样的范围
expand_ports() {
  local args=()
  if [ ${#PORT_ARGS[@]} -eq 0 ]; then
    args=(8080 9000-9100)
  else
    args=("${PORT_ARGS[@]}")
  fi
  for arg in "${args[@]}"; do
    case "$arg" in
      *-*)
        start=${arg%%-*}; end=${arg##*-}
        case "$start$end" in
          *[!0-9]*) echo "端口范围非法: $arg" >&2; continue ;;
        esac
        while [ "$start" -le "$end" ]; do
          printf '%s\n' "$start"
          start=$((start + 1))
        done
        ;;
      *)
        case "$arg" in
          *[!0-9]*) echo "端口非法: $arg" >&2; continue ;;
        esac
        printf '%s\n' "$arg"
        ;;
    esac
  done
}

fmt_epoch() {
  if [ -z "$1" ] || [ "$1" = "-" ] || [ "$1" = "null" ]; then
    printf '%s' "-"
    return
  fi
  date -d "@$1" '+%Y-%m-%d %H:%M:%S' 2>/dev/null || printf '%s' "$1"
}

# 解析 /actuator/info，输出 7 列 TSV: app branch version commit build_time commit_time dirty
parse_info() {
  local body=$1
  if ! grep -qE '"git"[[:space:]]*:|"build"[[:space:]]*:' "$body" 2>/dev/null; then
    return 1
  fi
  if command -v jq >/dev/null 2>&1; then
    jq -r '
      [
        ((.build.artifact // .build.name) // "-" | tostring),
        (.git.branch // "-" | tostring),
        ((.build.version // .git.build.version) // "-" | tostring),
        ((.git.commit.id | if type == "object" then (.full // .abbrev) else . end) // "-" | tostring),
        ((.build.time.epochSecond // .git.build.time.epochSecond) // "-" | tostring),
        (.git.commit.time.epochSecond // "-" | tostring),
        (.git.dirty // "-" | tostring)
      ] | @tsv' "$body" 2>/dev/null && return 0
  fi
  if command -v python3 >/dev/null 2>&1; then
    python3 - "$body" <<'PY' 2>/dev/null && return 0
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    sys.exit(1)
g = d.get("git") or {}
b = d.get("build") or {}
cid = (g.get("commit") or {}).get("id")
if isinstance(cid, dict):
    cid = cid.get("full") or cid.get("abbrev")
def s(v):
    return "-" if v in (None, "") else str(v)
def epoch(obj):
    v = (obj or {}).get("epochSecond")
    return s(v)
print("\t".join([
    s(b.get("artifact") or b.get("name")),
    s(g.get("branch")),
    s(b.get("version") or (g.get("build") or {}).get("version")),
    s(cid),
    epoch(b.get("time")),
    epoch((g.get("commit") or {}).get("time")),
    s(g.get("dirty")),
]))
PY
    return 0
  fi
  # 无 jq 与 python3 时的降级解析，时间字段可能缺失
  local branch version commit
  branch=$(sed -n 's/.*"branch"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$body" | head -1)
  version=$(sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$body" | head -1)
  commit=$(sed -n 's/.*"full"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$body" | head -1)
  [ -n "$commit" ] || commit=$(sed -n 's/.*"id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$body" | head -1)
  if [ -z "$branch$version$commit" ]; then
    return 1
  fi
  printf '%s\t%s\t%s\t%s\t-\t-\t-\n' \
    "-" "${branch:--}" "${version:--}" "${commit:--}"
}

probe_one() {
  local ip=$1 port=$2 body code parsed app branch version commit btime ctime dirty
  body="$TMP_DIR/body.$ip.$port"
  code=$(curl -sS -m "$TIMEOUT" -o "$body" -w '%{http_code}' "http://$ip:$port/actuator/info" 2>/dev/null) || code="000"
  if [ "$code" != "200" ]; then
    printf '%s\t%s\t%s\n' "$ip" "$port" "HTTP $code" > "$TMP_DIR/result.$ip.$port"
    return
  fi
  if ! parsed=$(parse_info "$body"); then
    printf '%s\t%s\t%s\n' "$ip" "$port" "非Actuator" > "$TMP_DIR/result.$ip.$port"
    return
  fi
  IFS=$'\t' read -r app branch version commit btime ctime dirty <<< "$parsed"
  if [ "$app$branch$version$commit" = "----" ]; then
    printf '%s\t%s\t%s\n' "$ip" "$port" "无构建信息" > "$TMP_DIR/result.$ip.$port"
    return
  fi
  [ -n "$app" ] || app="-"
  printf '%s\t%s\tOK\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$ip" "$port" "$app" "$branch" "$version" "$commit" \
    "$(fmt_epoch "$btime")" "$(fmt_epoch "$ctime")" "$dirty" > "$TMP_DIR/result.$ip.$port"
}

TMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/build-info.XXXXXX") || exit 1
trap 'rm -rf "$TMP_DIR"' EXIT

PORT_LIST=$(expand_ports | sort -n | uniq)
PORT_COUNT=$(printf '%s\n' "$PORT_LIST" | grep -c '^[0-9]')

IFS=',' read -ra IP_LIST <<< "$TARGET"

running=0
for ip in "${IP_LIST[@]}"; do
  ip=$(printf '%s' "$ip" | tr -d '[:space:]')
  [ -z "$ip" ] && continue
  for port in $PORT_LIST; do
    probe_one "$ip" "$port" &
    running=$((running + 1))
    if [ "$running" -ge "$CONCURRENCY" ]; then
      wait
      running=0
    fi
  done
done
wait

ALL=$(cat "$TMP_DIR"/result.* 2>/dev/null | sort -t $'\t' -k1,1 -k2,2n)
OK_ROWS=$(printf '%s\n' "$ALL" | awk -F'\t' '$3=="OK"' )
OK_COUNT=$(printf '%s\n' "$OK_ROWS" | grep -c . || true)

print_md_table() {
  echo "| IP | 端口 | 应用 | 分支 | 版本 | 提交 | 构建时间 | 提交时间 | dirty |"
  echo "|---|---|---|---|---|---|---|---|---|"
  printf '%s\n' "$OK_ROWS" | while IFS=$'\t' read -r ip port st app branch version commit btime ctime dirty; do
    printf '| %s | %s | %s | %s | %s | %s | %s | %s | %s |\n' \
      "$ip" "$port" "$app" "$branch" "$version" "$commit" "$btime" "$ctime" "$dirty"
  done
}

# 按显示宽度对齐，中文按 2 列计算
print_aligned_table() {
  python3 - "$1" <<'PY'
import sys, unicodedata

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

def width(s):
    return sum(2 if unicodedata.east_asian_width(c) in ("W", "F") else 1 for c in s)

def pad(s, n):
    return s + " " * (n - width(s))

rows = []
with open(sys.argv[1], encoding="utf-8") as f:
    for line in f:
        line = line.rstrip("\n")
        if not line:
            continue
        p = (line.split("\t") + [""] * 10)[:10]
        ip, port, _st, app, branch, version, commit, btime, ctime, dirty = p
        if commit and commit not in ("-", "null") and len(commit) > 8:
            commit = commit[:8]
        rows.append([ip, port, app, branch, version, commit, btime, ctime, dirty])

header = ["IP", "端口", "应用", "分支", "版本", "提交", "构建时间", "提交时间", "dirty"]
widths = [max(width(header[i]), *(width(r[i]) for r in rows)) for i in range(len(header))]

def emit(cells):
    print("  ".join(pad(c, widths[i]) for i, c in enumerate(cells)).rstrip())

emit(header)
print("  ".join("-" * w for w in widths))
for r in rows:
    emit(r)
PY
}

emit_table() {
  echo
  echo "构建信息采集：${IP_LIST[*]}  端口 $PORT_COUNT 个，发现应用 $OK_COUNT 个"
  echo
  if [ "$OK_COUNT" -eq 0 ]; then
    echo "未发现可用的 /actuator/info。"
  else
    printf '%s\n' "$OK_ROWS" > "$TMP_DIR/ok.tsv"
    if command -v python3 >/dev/null 2>&1 && print_aligned_table "$TMP_DIR/ok.tsv"; then
      :
    else
      print_md_table
    fi
  fi
  NO_INFO=$(printf '%s\n' "$ALL" | awk -F'\t' '$3!="OK" && $3!="HTTP 000"' | grep -c . || true)
  if [ "$NO_INFO" -gt 0 ]; then
    echo
    echo "有响应但未取到构建信息的端口："
    printf '%s\n' "$ALL" | awk -F'\t' '$3!="OK" && $3!="HTTP 000" {printf "  %s:%s  %s\n", $1, $2, $3}'
  fi
  NO_RESP=$(printf '%s\n' "$ALL" | awk -F'\t' '$3=="HTTP 000"' | grep -c . || true)
  NO_RESP_PORTS=$(printf '%s\n' "$ALL" | awk -F'\t' '$3=="HTTP 000" {printf "%s ", $2}')
  if [ "${NO_RESP:-0}" -gt 0 ]; then
    echo
    if [ "$VERBOSE" -eq 1 ]; then
      echo "未响应端口（$NO_RESP 个）：$NO_RESP_PORTS"
    else
      echo "未响应端口 $NO_RESP 个（加 -v 查看明细）"
    fi
  fi
}

emit_tsv() {
  printf 'ip\tport\tstatus\tapp\tbranch\tversion\tcommit\tbuild_time\tcommit_time\tdirty\n'
  printf '%s\n' "$ALL"
}

emit_json() {
  if command -v jq >/dev/null 2>&1; then
    printf '%s\n' "$ALL" | jq -R -s '
      split("\n") | map(select(length > 0) | split("\t"))
      | map({ip:.[0], port:(.[1]|tonumber), status:.[2], app:.[3], branch:.[4],
             version:.[5], commit:.[6], build_time:.[7], commit_time:.[8], dirty:.[9]})'
    return
  fi
  if command -v python3 >/dev/null 2>&1; then
    printf '%s\n' "$ALL" > "$TMP_DIR/all.tsv"
    python3 - "$TMP_DIR/all.tsv" <<'PY'
import json, sys
rows = []
with open(sys.argv[1], encoding="utf-8") as f:
    for line in f:
        line = line.rstrip("\n")
        if not line:
            continue
        p = (line.split("\t") + [""] * 10)[:10]
        rows.append({"ip": p[0],
                     "port": int(p[1]) if p[1].isdigit() else p[1],
                     "status": p[2], "app": p[3],
                     "branch": p[4], "version": p[5], "commit": p[6],
                     "build_time": p[7], "commit_time": p[8], "dirty": p[9]})
print(json.dumps(rows, ensure_ascii=False, indent=2))
PY
    return
  fi
  echo "[]"
}

echo
case "$FORMAT" in
  table) emit_table ;;
  tsv) emit_tsv ;;
  json) emit_json ;;
esac

[ "$OK_COUNT" -gt 0 ]
