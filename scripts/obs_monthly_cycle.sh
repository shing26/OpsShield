#!/usr/bin/env bash
# B26-OPS56-CLOSURE · 门禁 6/7 确定性月报入口（观察期第 30 天 / 按需重跑）
#
# 职责边界（与契约 Q4/Q5 一致）：
#   - 只调用现有 `offline/slo_report.py --kind monthly` 生成 `docs/ops/slo-monthly-YYYY-MM.md/.json`；
#     窗口完全沿用该脚本实际采用值（12-31 运行会钳到 12-01~12-30，属既有行为，不手工改数字），
#     并把实际窗口原样写进日志与结构化摘要；
#   - 运行 `scripts/check_observation.py --json`，把退出码与 JSON 路径写入日志；非 0 不伪装成功；
#   - 仅在专用证据 worktree 中提交新增的两份月报文件，fetch/rebase 后 commit+push 到 main；
#   - 不跑并发样本、不渲染/评论 #56、不改 production-gate.md、不关单。
#
# 退出码：10 worktree 不符；11 追踪树不干净；2 参数错误；20 月报已存在拒绝覆盖；
#         40 月报生成/产物校验失败；41 旧证据被改动；50-53 git 操作失败；
#         1/2 = check_observation 非 0（原样传播，不伪装成功）。
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO" || exit 10
LOG_DIR="$REPO/logs"
mkdir -p "$LOG_DIR" || exit 10
LOG="$LOG_DIR/obs-monthly.log"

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

SUMMARY_STATUS="failed"
SUMMARY_REASON=""
MONTH=""
ARTIFACTS=""
CHECK_EXIT=""
CHECK_JSON=""
COMMIT_SHA=""
REPORT_JSON=""
LOG_WINDOW=""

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
  OBS_MONTH="$MONTH" OBS_ARTIFACTS="$ARTIFACTS" \
  OBS_CHECK_EXIT="$CHECK_EXIT" OBS_CHECK_JSON="$CHECK_JSON" \
  OBS_COMMIT_SHA="$COMMIT_SHA" OBS_REPORT_JSON="$REPORT_JSON" \
  OBS_WINDOW="$LOG_WINDOW" \
  "$PY" - <<'PY' | tee -a "$LOG"
import json, os

def lines(key):
    return [x for x in os.environ.get(key, "").splitlines() if x]

def maybe_int(raw):
    raw = (raw or "").strip()
    return int(raw) if raw.lstrip("-").isdigit() else None

summary = {
    "cycle": "monthly",
    "month": os.environ.get("OBS_MONTH", "") or None,
    "status": os.environ.get("OBS_STATUS", "failed"),
    "reason": os.environ.get("OBS_REASON", "") or None,
    "artifacts": lines("OBS_ARTIFACTS"),
    "check_exit": maybe_int(os.environ.get("OBS_CHECK_EXIT")),
    "check_json": os.environ.get("OBS_CHECK_JSON", "") or None,
    "commit_sha": os.environ.get("OBS_COMMIT_SHA", "") or None,
    "window_log": os.environ.get("OBS_WINDOW", "") or None,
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
while [ "$#" -gt 0 ]; do
  case "$1" in
    --month)
      [ "$#" -ge 2 ] || fail 2 "--month 缺少 YYYY-MM"
      MONTH="$2"; shift 2 ;;
    --month=*)
      MONTH="${1#*=}"; shift ;;
    -h|--help)
      echo "用法: $0 [--month YYYY-MM]"; exit 0 ;;
    *)
      fail 2 "未知参数：$1" ;;
  esac
done
if [ -n "$MONTH" ]; then
  [[ "$MONTH" =~ ^[0-9]{4}-(0[1-9]|1[0-2])$ ]] || fail 2 "--month 须为 YYYY-MM：$MONTH"
fi

# ── 前置校验：专用证据 worktree + 已跟踪树干净 ─────────────────────────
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

preflight_worktree
check_tracked_clean

# ── 拒绝覆盖已有月报（旧证据不追溯改写） ────────────────────────────────
TARGET_MONTH="$MONTH"
if [ -z "$TARGET_MONTH" ]; then
  TARGET_MONTH="$(date -u -d 'yesterday' +%Y-%m 2>/dev/null || true)"
fi
if [ -n "$TARGET_MONTH" ]; then
  for ext in md json; do
    f="docs/ops/slo-monthly-${TARGET_MONTH}.${ext}"
    [ -e "$f" ] && fail 20 "月报已存在，拒绝覆盖旧证据：$f"
  done
fi

BEFORE="$LOG_DIR/.obs-monthly-before.$$"
AFTER="$LOG_DIR/.obs-monthly-after.$$"
NEW_LIST="$LOG_DIR/.obs-monthly-new.$$"
cleanup_tmp() { rm -f "$BEFORE" "$AFTER" "$NEW_LIST"; }
trap cleanup_tmp EXIT
if ! find docs/ops -type f | LC_ALL=C sort > "$BEFORE"; then
  fail 40 "无法枚举 docs/ops 现有产物"
fi

# ── 月报（不跑并发样本，不评论，不改 §4） ───────────────────────────────
REPORT_ARGS=(--kind monthly)
if [ -n "$MONTH" ]; then REPORT_ARGS+=(--month "$MONTH"); fi
log "report: offline/slo_report.py --kind monthly${MONTH:+ --month $MONTH}"
"$PY" offline/slo_report.py "${REPORT_ARGS[@]}" >>"$LOG" 2>&1 || fail 40 "slo_report.py 生成月报失败"
if ! find docs/ops -type f | LC_ALL=C sort > "$AFTER"; then
  fail 40 "无法枚举 docs/ops 新增产物"
fi

st_now="$(git_cmd status --short --untracked-files=no 2>/dev/null)" || fail 41 "无法读取 git status"
if [ -n "$st_now" ]; then
  printf '%s\n' "$st_now" >>"$LOG"
  fail 41 "检测到已跟踪文件被修改（禁止改写旧证据/§4）：$st_now"
fi

LC_ALL=C comm -13 "$BEFORE" "$AFTER" > "$NEW_LIST" || fail 40 "无法计算本轮新增产物"
NEW_FILES=()
while IFS= read -r line; do
  [ -n "$line" ] && NEW_FILES+=("$line")
done < "$NEW_LIST"
[ "${#NEW_FILES[@]}" -eq 2 ] || fail 40 "月报新增产物应恰为 2 个文件，实际 ${#NEW_FILES[@]} 个"
MONTHLY_JSON=""
MONTHLY_MD=""
for f in "${NEW_FILES[@]}"; do
  if [[ "$f" =~ ^docs/ops/slo-monthly-[0-9]{4}-[0-9]{2}\.json$ ]]; then
    MONTHLY_JSON="$f"
  elif [[ "$f" =~ ^docs/ops/slo-monthly-[0-9]{4}-[0-9]{2}\.md$ ]]; then
    MONTHLY_MD="$f"
  else
    fail 40 "轮次出现非预期新增文件：$f"
  fi
done
[ -n "$MONTHLY_JSON" ] && [ -n "$MONTHLY_MD" ] || fail 40 "本轮未产出完整月报 md/json"
[ "${MONTHLY_JSON%.json}.md" = "$MONTHLY_MD" ] || fail 40 "月报 md/json 文件名不配对：$MONTHLY_JSON / $MONTHLY_MD"
REPORT_JSON="$MONTHLY_JSON"
REPORT_MONTH="$(basename "$MONTHLY_JSON" .json | sed 's/^slo-monthly-//')"
MONTH="$REPORT_MONTH"
for f in "${NEW_FILES[@]}"; do
  append_line ARTIFACTS "$f"
  log "artifact: $f"
done

# 记录 slo_report.py 实际采用的窗口（不从命令行参数推导、不手工改数字）
LOG_WINDOW="$("$PY" - "$MONTHLY_JSON" <<'PY'
import json, sys
try:
    payload = json.load(open(sys.argv[1], encoding="utf-8"))
    w = payload.get("window") or {}
    sli = payload.get("sli") or {}
    print("start=%s end=%s days=%s requested_end=%s ttft_p95=%s" % (
        w.get("start"), w.get("end"), w.get("days"), w.get("requested_end"), sli.get("ttft_p95")))
except Exception as exc:
    print("整窗读取失败：%s" % exc)
PY
)"
log "月报实际窗口（slo_report.py 产物）：$LOG_WINDOW"

# ── 判定记录（退出码原样记录与传播，非 0 不写绿） ──────────────────────
CHECK_JSON="$LOG_DIR/obs-monthly-${REPORT_MONTH}-check.json"
"$PY" scripts/check_observation.py --json >"$CHECK_JSON" 2>>"$LOG"
CHECK_EXIT=$?
log "check_observation: exit=$CHECK_EXIT json=$CHECK_JSON"
if [ "$CHECK_EXIT" -eq 0 ]; then
  log "check_observation: GREEN（退 0）"
else
  log "check_observation: 非 0（退出码 $CHECK_EXIT）——不伪装成功、不写绿"
fi

# ── 仅提交新增月报两文件到 main：fetch/rebase 后 commit+push ───────────
git_cmd fetch origin main >>"$LOG" 2>&1 || fail 50 "git fetch origin main 失败"
log "git: fetch origin main OK"
git_cmd rebase origin/main >>"$LOG" 2>&1 || fail 50 "git rebase origin/main 失败"
log "git: rebase origin/main OK"
git_cmd add -- "${NEW_FILES[@]}" >>"$LOG" 2>&1 || fail 51 "git add 月报两文件失败"
log "git: add 仅 ${#NEW_FILES[@]} 个新增月报文件"
git_cmd commit -m "chore(slo): 月报 ${REPORT_MONTH} —— 门禁 6/7 证据" >>"$LOG" 2>&1 \
  || fail 52 "git commit 失败"
COMMIT_SHA="$(git_cmd rev-parse HEAD 2>/dev/null)" || fail 52 "无法读取 commit SHA"
[ -n "$COMMIT_SHA" ] || fail 52 "commit SHA 为空"
log "git: commit ${COMMIT_SHA}"
git_cmd push origin HEAD:main >>"$LOG" 2>&1 || fail 53 "git push origin HEAD:main 失败"
log "git: push origin HEAD:main OK"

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
