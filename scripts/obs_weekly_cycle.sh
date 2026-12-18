#!/usr/bin/env bash
# B26-OPS56-CLOSURE · 门禁 6/7 确定性周一观察闭环（每周一 09:30 CST 由独立 automation 触发）
#
# 为什么存在：周报/样本/评论数字必须由确定性脚本从已提交证据算出，不能由模型生成或改写。
# 本脚本只做一条固定链路，任何一步失败都以非 0 退出并输出结构化摘要：
#   前置校验（专用证据 worktree / 追踪树干净 / 上游三路 / Prometheus up=1 / 保留期 ≥30d）
#   -> 双轮 c4/c8/c20 并发采样（2 轮 × 3 档，产物显式带 r1/r2，同名拒绝覆盖）
#   -> 生成周报（offline/slo_report.py --kind weekly）
#   -> 记录判定（scripts/check_observation.py --json，退出码写入日志；非 0 不写绿）
#   -> 仅提交本轮新增 docs/ops 证据：fetch/rebase 后 commit 并 push 到 main
#   -> 渲染 #56 评论正文到 --comment-out（仓库外），不调用任何 issue/automation 写操作。
#
# 退出码：10 worktree 不符；11 追踪树不干净；12 上游未就绪；13 up≠1；14 保留期不足；
#         2 参数/路径错误；20 同名产物拒绝覆盖；30 采样失败；40 周报/产物校验失败；
#         41 旧证据被改动；50-53 git 操作失败；60 评论渲染失败；
#         1/2 = check_observation 非 0（原样传播，不伪装成功）。
#
# 环境：OPSPILOT_PY 固定解释器；OPSPILOT_PROM 覆盖 Prometheus 地址；
#       OPSPILOT_EVIDENCE_WORKTREE 可固定期望证据 worktree 路径；不读取任何凭据文件。
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO" || exit 10
LOG_DIR="$REPO/logs"
mkdir -p "$LOG_DIR" || exit 10
LOG="$LOG_DIR/obs-weekly.log"
PROM_URL="${OPSPILOT_PROM:-http://127.0.0.1:9090}"
DATE="$(date +%F)"

log() { printf '%s %s\n' "$(date '+%Y-%m-%dT%H:%M:%S%z')" "$*" | tee -a "$LOG"; }

resolve_py() {
  if [ -n "${OPSPILOT_PY:-}" ]; then printf '%s' "$OPSPILOT_PY"; return 0; fi
  if command -v python >/dev/null 2>&1; then printf 'python'; return 0; fi
  if command -v python3 >/dev/null 2>&1; then printf 'python3'; return 0; fi
  if [ -x "E:/anaconda/Anaconda3/python.exe" ]; then printf 'E:/anaconda/Anaconda3/python.exe'; return 0; fi
  return 1
}
PY="$(resolve_py)" || { echo "找不到 Python 解释器" >&2; exit 10; }

git_cmd() {
  if [ -n "${OPSPILOT_GIT:-}" ]; then bash "$OPSPILOT_GIT" "$@"; else git "$@"; fi
}
curl_cmd() {
  if [ -n "${OPSPILOT_CURL:-}" ]; then bash "$OPSPILOT_CURL" "$@"; else curl "$@"; fi
}

SUMMARY_STATUS="failed"
SUMMARY_REASON=""
ROUNDS_DONE=0
SAMPLES=""
ARTIFACTS=""
CHECK_EXIT=""
CHECK_JSON=""
COMMIT_SHA=""
COMMENT_OUT_PATH=""
REPORT_JSON=""

append_line() {
  local var="$1" val="$2"
  if [ -z "${!var:-}" ]; then
    printf -v "$var" '%s' "$val"
  else
    printf -v "$var" '%s\n%s' "${!var}" "$val"
  fi
}

emit_summary() {
  OBS_STATUS="$SUMMARY_STATUS" OBS_REASON="$SUMMARY_REASON" \
  OBS_DATE="$DATE" OBS_ROUNDS="$ROUNDS_DONE" \
  OBS_SAMPLES="$SAMPLES" OBS_ARTIFACTS="$ARTIFACTS" \
  OBS_CHECK_EXIT="$CHECK_EXIT" OBS_CHECK_JSON="$CHECK_JSON" \
  OBS_COMMIT_SHA="$COMMIT_SHA" OBS_COMMENT_OUT="$COMMENT_OUT_PATH" \
  OBS_REPORT_JSON="$REPORT_JSON" \
  "$PY" - <<'PY' | tee -a "$LOG"
import json, os

def lines(key):
    return [x for x in os.environ.get(key, "").splitlines() if x]

def maybe_int(raw):
    raw = (raw or "").strip()
    return int(raw) if raw.lstrip("-").isdigit() else None

summary = {
    "cycle": "weekly",
    "date": os.environ.get("OBS_DATE", ""),
    "status": os.environ.get("OBS_STATUS", "failed"),
    "reason": os.environ.get("OBS_REASON", "") or None,
    "rounds": maybe_int(os.environ.get("OBS_ROUNDS")) or 0,
    "samples": lines("OBS_SAMPLES"),
    "artifacts": lines("OBS_ARTIFACTS"),
    "check_exit": maybe_int(os.environ.get("OBS_CHECK_EXIT")),
    "check_json": os.environ.get("OBS_CHECK_JSON", "") or None,
    "commit_sha": os.environ.get("OBS_COMMIT_SHA", "") or None,
    "comment_out": os.environ.get("OBS_COMMENT_OUT", "") or None,
}
report_json = os.environ.get("OBS_REPORT_JSON", "")
if report_json and os.path.isfile(report_json):
    try:
        payload = json.load(open(report_json, encoding="utf-8"))
        summary["window"] = payload.get("window")
        summary["ttft_p95"] = (payload.get("sli") or {}).get("ttft_p95")
    except Exception:
        pass
print(json.dumps(summary, ensure_ascii=False))
PY
}

fail() {
  local code="$1" reason="$2"
  SUMMARY_STATUS="failed"
  SUMMARY_REASON="$reason"
  log "FAIL($code) $reason"
  emit_summary
  exit "$code"
}

# ── 参数 ────────────────────────────────────────────────────────────────
COMMENT_OUT=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --comment-out)
      [ "$#" -ge 2 ] || fail 2 "--comment-out 缺少路径参数"
      COMMENT_OUT="$2"; shift 2 ;;
    --comment-out=*)
      COMMENT_OUT="${1#*=}"; shift ;;
    -h|--help)
      echo "用法: $0 --comment-out <仓库外评论正文路径>"; exit 0 ;;
    *)
      fail 2 "未知参数：$1" ;;
  esac
done
[ -n "$COMMENT_OUT" ] || fail 2 "必须提供 --comment-out <仓库外路径>"
COMMENT_OUT_PATH="$COMMENT_OUT"
if [ "$("$PY" -c 'import os,sys
a=os.path.realpath(sys.argv[1]); b=os.path.realpath(sys.argv[2])
print("1" if a == b or a.startswith(b + os.sep) else "0")' "$COMMENT_OUT" "$REPO")" = "1" ]; then
  fail 2 "--comment-out 必须是仓库外路径：$COMMENT_OUT"
fi

# ── 前置校验 ────────────────────────────────────────────────────────────
preflight_worktree() {
  local top gd common branch want
  top="$(git_cmd rev-parse --show-toplevel 2>/dev/null)" || fail 10 "无法读取 git toplevel"
  top="$(cd "$top" 2>/dev/null && pwd)" || fail 10 "git toplevel 不可访问：$top"
  [ "$top" = "$REPO" ] || fail 10 "脚本所在目录与当前 worktree 不一致（top=$top repo=$REPO）"
  gd="$(git_cmd rev-parse --git-dir 2>/dev/null)" || fail 10 "无法读取 git-dir"
  common="$(git_cmd rev-parse --git-common-dir 2>/dev/null)" || fail 10 "无法读取 git-common-dir"
  gd="$(cd "$gd" 2>/dev/null && pwd)" || fail 10 "git-dir 不可访问：$gd"
  common="$(cd "$common" 2>/dev/null && pwd)" || fail 10 "git-common-dir 不可访问：$common"
  [ "$gd" != "$common" ] || fail 10 "当前是主工作树（git-dir == git-common-dir），必须在专用证据 worktree 运行"
  branch="$(git_cmd branch --show-current 2>/dev/null || true)"
  if [ -n "$branch" ]; then
    [ "$branch" = "main" ] || fail 10 "证据 worktree 分支不是 main：$branch"
  else
    git_cmd merge-base --is-ancestor HEAD origin/main >/dev/null 2>&1 \
      || fail 10 "证据 worktree 处于游离 HEAD 且不在 main 历史上"
  fi
  if [ -n "${OPSPILOT_EVIDENCE_WORKTREE:-}" ]; then
    want="$(cd "$OPSPILOT_EVIDENCE_WORKTREE" 2>/dev/null && pwd)" || fail 10 "OPSPILOT_EVIDENCE_WORKTREE 不可访问"
    [ "$want" = "$REPO" ] || fail 10 "当前目录不是约定证据 worktree：$REPO（期望 $want）"
  fi
  log "preflight: 专用证据 worktree OK（$REPO，branch=${branch:-detached}）"
}

check_tracked_clean() {
  local st
  st="$(git_cmd status --short --untracked-files=no 2>/dev/null)" || fail 11 "无法读取 git status"
  if [ -n "$st" ]; then
    printf '%s\n' "$st" >>"$LOG"
    fail 11 "已跟踪树不干净（git status --short --untracked-files=no 非空）"
  fi
  log "preflight: 已跟踪树干净"
}

check_upstream() {
  local out rc
  out="$("$PY" scripts/check_upstream.py --quiet 2>&1)"; rc=$?
  printf '%s\n' "$out" >>"$LOG"
  [ "$rc" -eq 0 ] || fail 12 "check_upstream.py 退出码 $rc（DashScope 三路未全通过）"
  log "preflight: check_upstream.py 通过"
}

check_prometheus() {
  local up raw ret_days
  up="$(curl_cmd -s -m 5 --get --data-urlencode 'query=up{job="opspilot"}' \
        "$PROM_URL/api/v1/query" | "$PY" -c 'import json,sys
try:
    rows = json.load(sys.stdin).get("data", {}).get("result", [])
    print(rows[0]["value"][1] if rows else "none")
except Exception:
    print("none")')"
  [ "$up" = "1" ] || fail 13 "Prometheus up{job=\"opspilot\"}=$up（须为 1）"
  raw="$(curl_cmd -s -m 5 "$PROM_URL/api/v1/status/flags")"
  ret_days="$(printf '%s' "$raw" | "$PY" -c 'import json,sys
try:
    raw = str(json.load(sys.stdin).get("data", {}).get("storage.tsdb.retention.time", "")).strip().lower()
    units = [("ms", 0.0), ("y", 365.0), ("w", 7.0), ("d", 1.0), ("h", 1.0 / 24), ("m", 1.0 / 1440), ("s", 1.0 / 86400)]
    days = -1.0
    for unit, factor in units:
        if raw.endswith(unit):
            days = float(raw[: -len(unit)]) * factor
            break
    print(round(days, 3))
except Exception:
    print(-1)')"
  "$PY" -c 'import sys
try:
    sys.exit(0 if float(sys.argv[1]) >= 30 else 1)
except Exception:
    sys.exit(1)' "$ret_days" || fail 14 "Prometheus 保留期 ${ret_days} 天 < 30 天"
  log "preflight: Prometheus up=1，保留期=${ret_days} 天"
}

preflight_worktree
check_tracked_clean
check_upstream
check_prometheus

# ── 同名产物拒绝覆盖（不传任何覆盖强制开关） ───────────────────────────
for r in 1 2; do
  for c in 4 8 20; do
    out="docs/ops/live-concurrency-${DATE}-r${r}-c${c}.json"
    [ -e "$out" ] && fail 20 "同名产物已存在，拒绝覆盖：$out"
  done
done

BEFORE="$LOG_DIR/.obs-weekly-before.$$"
AFTER="$LOG_DIR/.obs-weekly-after.$$"
NEW_LIST="$LOG_DIR/.obs-weekly-new.$$"
cleanup_tmp() { rm -f "$BEFORE" "$AFTER" "$NEW_LIST"; }
trap cleanup_tmp EXIT
if ! find docs/ops -type f | LC_ALL=C sort > "$BEFORE"; then
  fail 40 "无法枚举 docs/ops 现有产物"
fi

# ── 双轮采样：2 轮 × c4/c8/c20 ──────────────────────────────────────────
for r in 1 2; do
  for c in 4 8 20; do
    out="docs/ops/live-concurrency-${DATE}-r${r}-c${c}.json"
    log "sample: round=$r concurrency=$c out=$out"
    "$PY" scripts/live_concurrency.py --concurrency "$c" --seconds 10 --out "$out" >>"$LOG" 2>&1 \
      || fail 30 "live_concurrency 失败（round=$r c=$c）"
    [ -f "$out" ] || fail 30 "采样未产出文件：$out"
    append_line SAMPLES "$out"
  done
  ROUNDS_DONE="$r"
done

# ── 周报 ────────────────────────────────────────────────────────────────
log "report: offline/slo_report.py --kind weekly"
"$PY" offline/slo_report.py --kind weekly >>"$LOG" 2>&1 || fail 40 "slo_report.py 生成周报失败"
if ! find docs/ops -type f | LC_ALL=C sort > "$AFTER"; then
  fail 40 "无法枚举 docs/ops 新增产物"
fi

# 旧证据零修改：已跟踪文件不得有任何变化
st_now="$(git_cmd status --short --untracked-files=no 2>/dev/null)" || fail 41 "无法读取 git status"
if [ -n "$st_now" ]; then
  printf '%s\n' "$st_now" >>"$LOG"
  fail 41 "检测到已跟踪文件被修改（禁止改写旧样本/旧周报/archive）：$st_now"
fi

LC_ALL=C comm -13 "$BEFORE" "$AFTER" > "$NEW_LIST" || fail 40 "无法计算本轮新增产物"
NEW_FILES=()
while IFS= read -r line; do
  [ -n "$line" ] && NEW_FILES+=("$line")
done < "$NEW_LIST"
[ "${#NEW_FILES[@]}" -gt 0 ] || fail 40 "本轮未产生任何新增产物"
SAMPLE_NEW=0
WEEKLY_JSON=""
WEEKLY_MD=""
for f in "${NEW_FILES[@]}"; do
  if [[ "$f" =~ ^docs/ops/live-concurrency-${DATE}-r[12]-c(4|8|20)\.json$ ]]; then
    SAMPLE_NEW=$((SAMPLE_NEW + 1))
  elif [[ "$f" =~ ^docs/ops/slo-weekly-[0-9]{4}-[0-9]{2}-[0-9]{2}\.json$ ]]; then
    [ -z "$WEEKLY_JSON" ] || fail 40 "本轮出现多份新周报 JSON：$f"
    WEEKLY_JSON="$f"
  elif [[ "$f" =~ ^docs/ops/slo-weekly-[0-9]{4}-[0-9]{2}-[0-9]{2}\.md$ ]]; then
    [ -z "$WEEKLY_MD" ] || fail 40 "本轮出现多份新周报 MD：$f"
    WEEKLY_MD="$f"
  else
    fail 40 "本轮出现非预期新增文件：$f"
  fi
done
[ "$SAMPLE_NEW" -eq 6 ] || fail 40 "新增并发样本应为 6 个，实际 $SAMPLE_NEW"
[ -n "$WEEKLY_JSON" ] && [ -n "$WEEKLY_MD" ] || fail 40 "本轮未产出完整周报 md/json"
[ "${WEEKLY_JSON%.json}.md" = "$WEEKLY_MD" ] || fail 40 "周报 md/json 文件名不配对：$WEEKLY_JSON / $WEEKLY_MD"
REPORT_JSON="$WEEKLY_JSON"
for f in "${NEW_FILES[@]}"; do
  append_line ARTIFACTS "$f"
  log "artifact: $f"
done

# ── 判定记录（退出码原样记录与传播，非 0 不写绿） ──────────────────────
CHECK_JSON="$LOG_DIR/obs-weekly-${DATE}-check.json"
"$PY" scripts/check_observation.py --json >"$CHECK_JSON" 2>>"$LOG"
CHECK_EXIT=$?
log "check_observation: exit=$CHECK_EXIT json=$CHECK_JSON"
if [ "$CHECK_EXIT" -eq 0 ]; then
  log "check_observation: GREEN（退 0）"
else
  log "check_observation: 非 0（退出码 $CHECK_EXIT）——不伪装成功、不写绿"
fi

# ── 提交：fetch/rebase 后仅 add 本轮新增文件，commit+push 到 main ───────
git_cmd fetch origin main >>"$LOG" 2>&1 || fail 50 "git fetch origin main 失败"
log "git: fetch origin main OK"
git_cmd rebase origin/main >>"$LOG" 2>&1 || fail 50 "git rebase origin/main 失败"
log "git: rebase origin/main OK"
git_cmd add -- "${NEW_FILES[@]}" >>"$LOG" 2>&1 || fail 51 "git add 本轮新增证据失败"
log "git: add 仅 ${#NEW_FILES[@]} 个本轮新增 docs/ops 文件"
REPORT_END="$(basename "$WEEKLY_JSON" .json | sed 's/^slo-weekly-//')"
git_cmd commit -m "chore(slo): 周报 ${REPORT_END} —— 门禁 6/7 观察闭环" >>"$LOG" 2>&1 \
  || fail 52 "git commit 失败"
COMMIT_SHA="$(git_cmd rev-parse HEAD 2>/dev/null)" || fail 52 "无法读取 commit SHA"
[ -n "$COMMIT_SHA" ] || fail 52 "commit SHA 为空"
log "git: commit ${COMMIT_SHA}"
git_cmd push origin HEAD:main >>"$LOG" 2>&1 || fail 53 "git push origin HEAD:main 失败"
log "git: push origin HEAD:main OK"

# ── 渲染 #56 评论正文（仅写仓库外文件；不贴评论、不关单） ──────────────
"$PY" scripts/render_issue56_comment.py --json "$WEEKLY_JSON" \
  --commit-sha "$COMMIT_SHA" --check-exit "$CHECK_EXIT" --out "$COMMENT_OUT" >>"$LOG" 2>&1 \
  || fail 60 "render_issue56_comment.py 失败"
[ -s "$COMMENT_OUT" ] || fail 60 "评论正文未产出：$COMMENT_OUT"
log "comment: 已渲染到 $COMMENT_OUT（仓库外；未贴到 issue）"

if [ "$CHECK_EXIT" -ne 0 ]; then
  SUMMARY_STATUS="check_nonzero"
  SUMMARY_REASON="check_observation exit=$CHECK_EXIT（非 0 不写绿）"
  emit_summary
  exit "$CHECK_EXIT"
fi
SUMMARY_STATUS="ok"
SUMMARY_REASON=""
emit_summary
exit 0
