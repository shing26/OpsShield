# -*- coding: utf-8 -*-
"""B26-OPS56-CLOSURE：周/月报闭环脚本与 #56 评论渲染器的回归锁。

这些用例锁的是契约的硬边界，而不是实现细节：
- 双轮 c4/c8/c20 必须按序跑、绝不传覆盖强制开关、同名产物必须拒绝覆盖；
- 前置校验（专用证据 worktree / 追踪树干净 / 上游三路 / Prometheus up=1 / 保留期 ≥30d）
  任一失败都必须非 0 退出、写日志、**不继续采样**；
- check_observation 非 0 不得被写成绿或成功；
- 只 add 本轮新增的 `docs/ops` 文件，旧样本、旧周报、archive 逐字节零修改；
- 评论正文数字逐项来自已提交 JSON，带日期+文件名+SHA 幂等标记，重跑正文不重复；
- 月报沿用 slo_report.py 实际产出的窗口（含 12-31 钳到 12-01~12-30），不自行改数字；
- 所有 git/Prometheus/上游/采样/判定都走 mock，不触网、不 push、不贴评论、不碰 Docker。
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import textwrap
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parent.parent.parent
SCRIPTS = REPO / "scripts"
OFFLINE = REPO / "offline"
sys.path.insert(0, str(SCRIPTS))
sys.path.insert(0, str(OFFLINE))

import render_issue56_comment as renderer  # noqa: E402

BASH = shutil.which("bash")
pytestmark = pytest.mark.skipif(not BASH, reason="需要 bash 运行 shell 闭环脚本")


# ──────────────────────────────────────────────────────────────────────────
# 测试桩：镜像仓库 + 假 git / curl / 外部生成脚本 / 判定脚本
# ──────────────────────────────────────────────────────────────────────────

FAKE_GIT = r"""#!/usr/bin/env bash
printf 'git' >> "$FAKE_LOG"
for a in "$@"; do printf ' %s' "$a" >> "$FAKE_LOG"; done
printf '\n' >> "$FAKE_LOG"
case "$1" in
  rev-parse)
    case "$2" in
      --show-toplevel) printf '%s\n' "${FAKE_GIT_TOP:?}" ;;
      --git-dir) printf '%s\n' "${FAKE_GIT_DIR:?}" ;;
      --git-common-dir) printf '%s\n' "${FAKE_GIT_COMMON_DIR:?}" ;;
      HEAD)
        if [ -f "${FAKE_GIT_STATE:?}/head" ]; then cat "$FAKE_GIT_STATE/head"
        else printf '%s\n' "${FAKE_GIT_HEAD:-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa}"; fi ;;
      *) printf '%s\n' "${FAKE_GIT_HEAD:-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa}" ;;
    esac
    exit 0 ;;
  branch)
    if [ -n "${FAKE_GIT_BRANCH:-}" ]; then printf '%s\n' "$FAKE_GIT_BRANCH"; fi
    exit 0 ;;
  merge-base)
    exit "${FAKE_GIT_ANCESTOR_RC:-0}" ;;
  status)
    if [ -n "${FAKE_GIT_STATUS:-}" ]; then printf '%s\n' "$FAKE_GIT_STATUS"; fi
    exit 0 ;;
  fetch|rebase|push)
    key="FAKE_GIT_$(printf '%s' "$1" | tr 'a-z' 'A-Z')_RC"
    exit "${!key:-0}" ;;
  commit)
    mkdir -p "${FAKE_GIT_STATE:?}"
    printf '%s\n' "${FAKE_GIT_NEW_HEAD:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}" > "$FAKE_GIT_STATE/head"
    exit 0 ;;
  *)
    exit 0 ;;
esac
"""

FAKE_CURL = r"""#!/usr/bin/env bash
printf 'curl' >> "$FAKE_LOG"
for a in "$@"; do printf ' %s' "$a" >> "$FAKE_LOG"; done
printf '\n' >> "$FAKE_LOG"
args="$*"
case "$args" in
  *'/api/v1/status/flags'*)
    printf '{"status":"success","data":{"storage.tsdb.retention.time":"%s"}}\n' "${FAKE_RETENTION:-30d}" ;;
  *'/api/v1/query'*)
    if [ "${FAKE_UP:-1}" = "none" ]; then
      printf '{"status":"success","data":{"resultType":"vector","result":[]}}\n'
    else
      printf '{"status":"success","data":{"resultType":"vector","result":[{"metric":{},"value":[1700000000,"%s"]}]}}\n' "${FAKE_UP:-1}"
    fi ;;
  *)
    printf '{"status":"success","data":{}}\n' ;;
esac
exit 0
"""

FAKE_CHECK_UPSTREAM = """\
import os, sys
open(os.environ["FAKE_LOG"], "a", encoding="utf-8").write(
    "check_upstream " + " ".join(sys.argv[1:]) + "\\n")
sys.exit(int(os.environ.get("FAKE_UPSTREAM_RC", "0")))
"""

FAKE_LIVE = """\
import json, os, sys
args = sys.argv[1:]
open(os.environ["FAKE_LOG"], "a", encoding="utf-8").write(
    "live_concurrency " + " ".join(args) + "\\n")

def opt(name):
    return args[args.index(name) + 1] if name in args and args.index(name) + 1 < len(args) else None

out = opt("--out")
conc = int(opt("--concurrency") or "20")
force = "--force" in args
if os.environ.get("FAKE_LIVE_FAIL_CONCURRENCY") == str(conc):
    print("模拟采样失败", file=sys.stderr)
    sys.exit(3)
if out:
    if os.path.exists(out) and not force:
        print("产物已存在：" + out, file=sys.stderr)
        sys.exit(1)
    parent = os.path.dirname(out)
    if parent:
        os.makedirs(parent, exist_ok=True)
    payload = {
        "schema": 2, "started_at": "2026-12-21T09:30:00+0800", "concurrency": conc,
        "load": {"total": 10, "ok": 5, "rejected_429": 5, "other": 0,
                 "retry_after_ok": 5, "retry_after_missing": 0},
        "control": {"total": 2, "ok": 2, "rejected_429": 0, "other": 0},
        "degradation": {"state": 0.0, "level": "L0"},
    }
    with open(out, "w", encoding="utf-8", newline="\\n") as fh:
        json.dump(payload, fh, ensure_ascii=False, indent=2)
sys.exit(0)
"""

FAKE_SLO_REPORT = """\
import glob, json, os, sys
from datetime import date

args = sys.argv[1:]
open(os.environ["FAKE_LOG"], "a", encoding="utf-8").write(
    "slo_report " + " ".join(args) + "\\n")
rc = int(os.environ.get("FAKE_SLO_RC", "0"))
if rc:
    print("模拟报表失败", file=sys.stderr)
    sys.exit(rc)

def opt(name):
    return args[args.index(name) + 1] if name in args and args.index(name) + 1 < len(args) else None

def fenv(name, default):
    return float(os.environ.get(name, default))

kind = opt("--kind") or "weekly"
if kind == "monthly":
    month = opt("--month") or os.environ.get("FAKE_MONTHLY_MONTH", "2026-12")
    start = os.environ.get("FAKE_MONTHLY_START", "2026-12-01")
    end = os.environ.get("FAKE_MONTHLY_END", "2026-12-30")
    requested = os.environ.get("FAKE_MONTHLY_REQUESTED_END", "2026-12-31")
    days = (date.fromisoformat(end) - date.fromisoformat(start)).days + 1
    name = "slo-monthly-" + month
    payload = {
        "schema": 1, "kind": "monthly",
        "window": {"start": start, "end": end, "days": days, "requested_end": requested},
        "prometheus": {"url": "http://127.0.0.1:9090", "job": "opspilot"},
        "coverage": {"covered": [start], "missing": [], "notes": [], "retention_days": 30.0},
        "sli": {"requests_total": 120.0, "requests_failed": 0.0, "admission_rejected": 100.0,
                "ttft_p50": 1.0, "ttft_p95": fenv("FAKE_TTFT95", "3.5"), "ttft_p99": 4.0,
                "req_p95": 2.0, "req_p99": 3.0, "degradation_max": 0.0, "inflight_max": 4.0},
        "samples": [],
        "gate6": {"samples": 0, "passing_samples": 0, "records": 0, "passing_records": 0,
                  "required_records": 24, "verdict": "INCOMPLETE"},
        "gate7": {"days_covered": days, "days_missing": 0, "required_days": 30,
                  "retention_days": 30.0, "verdict": "INCOMPLETE"},
    }
else:
    end = os.environ.get("FAKE_WEEKLY_END", "2026-12-20")
    start = os.environ.get("FAKE_WEEKLY_START", "2026-12-14")
    samples = []
    for path in sorted(glob.glob("docs/ops/live-concurrency-*.json")):
        try:
            data = json.load(open(path, encoding="utf-8"))
        except Exception:
            continue
        samples.append({
            "file": os.path.basename(path), "concurrency": data.get("concurrency"),
            "started_at": data.get("started_at"), "schema": 2,
            "verdict": "PASS", "reasons": [],
        })
    passing = len(samples)
    payload = {
        "schema": 1, "kind": "weekly",
        "window": {"start": start, "end": end, "days": 7, "requested_end": end},
        "prometheus": {"url": "http://127.0.0.1:9090", "job": "opspilot"},
        "coverage": {"covered": [start], "missing": [], "notes": [], "retention_days": 30.0},
        "sli": {
            "requests_total": fenv("FAKE_TOTAL", "140"),
            "requests_failed": fenv("FAKE_FAILED", "0"),
            "admission_rejected": fenv("FAKE_REJECTED", "120"),
            "ttft_p50": fenv("FAKE_TTFT50", "1.2"),
            "ttft_p95": fenv("FAKE_TTFT95", "2.4"),
            "ttft_p99": fenv("FAKE_TTFT99", "2.8"),
            "req_p95": fenv("FAKE_REQP95", "3.0"),
            "req_p99": fenv("FAKE_REQP99", "4.0"),
            "degradation_max": 0.0, "inflight_max": 4.0,
        },
        "samples": samples,
        "gate6": {"samples": len(samples), "passing_samples": passing,
                  "records": len(samples) * 2, "passing_records": passing * 2,
                  "required_records": 24,
                  "verdict": "GREEN" if passing * 2 >= 24 else "INCOMPLETE"},
        "gate7": {"days_covered": 7, "days_missing": 0, "required_days": 30,
                  "retention_days": 30.0, "verdict": "INCOMPLETE"},
    }
    name = "slo-weekly-" + end

os.makedirs("docs/ops", exist_ok=True)
with open("docs/ops/" + name + ".json", "w", encoding="utf-8", newline="\\n") as fh:
    json.dump(payload, fh, ensure_ascii=False, indent=2)
with open("docs/ops/" + name + ".md", "w", encoding="utf-8", newline="\\n") as fh:
    fh.write("# fake report " + name + "\\n")
extra = os.environ.get("FAKE_SLO_EXTRA_FILE")
if extra:
    os.makedirs(os.path.dirname(extra) or ".", exist_ok=True)
    with open(extra, "w", encoding="utf-8", newline="\\n") as fh:
        fh.write("unexpected\\n")
print("已生成：docs/ops/" + name)
sys.exit(0)
"""

FAKE_CHECK_OBS = """\
import json, os, sys
args = sys.argv[1:]
open(os.environ["FAKE_LOG"], "a", encoding="utf-8").write(
    "check_observation " + " ".join(args) + "\\n")
rc = int(os.environ.get("FAKE_CHECK_RC", "0"))
g6, g7 = {0: ("GREEN", "GREEN"), 1: ("RED", "INCOMPLETE"),
          2: ("INCOMPLETE", "INCOMPLETE")}.get(rc, ("INCOMPLETE", "INCOMPLETE"))
print(json.dumps({"gate6": g6, "gate7": g7, "aggregate": {"days": []}, "notes": []},
                 ensure_ascii=False))
sys.exit(rc)
"""


def _write(path: Path, text: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")
    return path


def make_mirror(tmp_path: Path, *, old_files: dict[str, str] | None = None) -> dict:
    """把待测脚本与外部依赖桩放进 tmp 仓库镜像；绝不触碰真实仓库。"""
    root = tmp_path / "repo"
    for name in ("obs_weekly_cycle.sh", "obs_monthly_cycle.sh", "render_issue56_comment.py"):
        src = SCRIPTS / name
        dst = root / "scripts" / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_bytes(src.read_bytes())
    _write(root / "scripts" / "check_upstream.py", FAKE_CHECK_UPSTREAM)
    _write(root / "scripts" / "live_concurrency.py", FAKE_LIVE)
    _write(root / "scripts" / "check_observation.py", FAKE_CHECK_OBS)
    _write(root / "offline" / "slo_report.py", FAKE_SLO_REPORT)
    (root / "docs" / "ops").mkdir(parents=True, exist_ok=True)
    (root / "docs" / "ops" / "production-gate.md").write_text(
        "# gate sentinel\n", encoding="utf-8", newline="\n")
    for rel, content in (old_files or {}).items():
        _write(root / rel, content)
    (root / ".git" / "worktrees" / "evidence").mkdir(parents=True, exist_ok=True)
    fake_git = _write(tmp_path / "fake_git.sh", FAKE_GIT)
    fake_curl = _write(tmp_path / "fake_curl.sh", FAKE_CURL)
    git_state = tmp_path / "gitstate"
    git_state.mkdir()
    return {
        "root": root,
        "log": tmp_path / "calls.log",
        "fake_git": fake_git,
        "fake_curl": fake_curl,
        "git_state": git_state,
        "tmp": tmp_path,
    }


def run_cycle(ctx: dict, script: str, args: list[str], overrides: dict | None = None) -> subprocess.CompletedProcess:
    root = ctx["root"]
    if ctx["log"].exists():
        ctx["log"].unlink()
    env = os.environ.copy()
    env.update({
        "OPSPILOT_PY": Path(sys.executable).as_posix(),
        "OPSPILOT_GIT": ctx["fake_git"].as_posix(),
        "OPSPILOT_CURL": ctx["fake_curl"].as_posix(),
        "OPSPILOT_PROM": "http://127.0.0.1:9999",
        "PYTHONUTF8": "1",
        "FAKE_LOG": ctx["log"].as_posix(),
        "FAKE_GIT_TOP": root.as_posix(),
        "FAKE_GIT_DIR": (root / ".git" / "worktrees" / "evidence").as_posix(),
        "FAKE_GIT_COMMON_DIR": (root / ".git").as_posix(),
        "FAKE_GIT_BRANCH": "",
        "FAKE_GIT_ANCESTOR_RC": "0",
        "FAKE_GIT_STATUS": "",
        "FAKE_GIT_STATE": ctx["git_state"].as_posix(),
        "FAKE_GIT_HEAD": "1" * 40,
        "FAKE_GIT_NEW_HEAD": "2" * 40,
    })
    for key, value in (overrides or {}).items():
        env[key] = value
    script_path = root / "scripts" / script
    return subprocess.run(
        [BASH, script_path.as_posix(), *args],
        cwd=str(root), env=env, capture_output=True, text=True, encoding="utf-8",
        errors="replace",
    )


def calls(ctx: dict) -> list[str]:
    if not ctx["log"].exists():
        return []
    return [ln for ln in ctx["log"].read_text(encoding="utf-8").splitlines() if ln.strip()]


def summary(result: subprocess.CompletedProcess) -> dict:
    rows = [ln for ln in result.stdout.splitlines() if ln.strip().startswith("{")]
    assert rows, f"结构化摘要缺失；stdout={result.stdout!r} stderr={result.stderr!r}"
    return json.loads(rows[-1])


def git_calls(ctx: dict) -> list[list[str]]:
    return [c.split()[1:] for c in calls(ctx) if c.startswith("git ")]


def comment_path(ctx: dict) -> str:
    return (ctx["tmp"] / "out" / "issue56-comment.md").as_posix()


# ──────────────────────────────────────────────────────────────────────────
# 评论渲染器
# ──────────────────────────────────────────────────────────────────────────

def _report_payload(**over) -> dict:
    payload = {
        "schema": 1, "kind": "weekly",
        "window": {"start": "2026-12-14", "end": "2026-12-20", "days": 7,
                   "requested_end": "2026-12-20"},
        "prometheus": {"url": "http://127.0.0.1:9090", "job": "opspilot"},
        "coverage": {"covered": ["2026-12-14"], "missing": [], "notes": [],
                     "retention_days": 30.0},
        "sli": {"requests_total": 140.0, "requests_failed": 0.0,
                "admission_rejected": 120.0, "ttft_p50": 1.2, "ttft_p95": 2.4,
                "ttft_p99": 2.8, "req_p95": 3.0, "req_p99": 4.0,
                "degradation_max": 0.0, "inflight_max": 4.0},
        "samples": [
            {"file": "live-concurrency-2026-12-20-r1-c4.json", "concurrency": 4,
             "started_at": "2026-12-20T09:30:00+0800", "schema": 2,
             "verdict": "UNPROVEN", "reasons": ["并发 4 未触发削峰（无 429）"]},
            {"file": "live-concurrency-2026-12-20-r1-c8.json", "concurrency": 8,
             "started_at": "2026-12-20T09:31:00+0800", "schema": 2,
             "verdict": "PASS", "reasons": []},
        ],
        "gate6": {"samples": 2, "passing_samples": 1, "records": 4,
                  "passing_records": 2, "required_records": 24, "verdict": "INCOMPLETE"},
        "gate7": {"days_covered": 7, "days_missing": 0, "required_days": 30,
                  "retention_days": 30.0, "verdict": "INCOMPLETE"},
    }
    payload.update(over)
    return payload


def _write_report(tmp_path: Path, payload: dict, name: str = "slo-weekly-2026-12-20.json") -> Path:
    return _write(tmp_path / name, json.dumps(payload, ensure_ascii=False, indent=2))


def test_render_comment_numbers_match_json(tmp_path):
    report = _report_payload()
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    rc = renderer.main(["--json", str(path), "--commit-sha", "abc123", "--out", str(out)])
    assert rc == 0
    text = out.read_text(encoding="utf-8")
    assert "| 请求总数 | 140 |" in text
    assert "| 5xx / 连接错误 | 0 |" in text
    assert "| 429（准入拒绝） | 120 |" in text
    assert "100.00%" in text, "可用性由 JSON 的 total/failed 现算"
    assert "1.200 / 2.400 / 2.800 s" in text
    assert "3.000 / 4.000 s" in text
    assert "2/24 条对照样本" in text, "进度来自 JSON 聚合，不硬编码"
    assert "WEEKLY" not in text.upper() or "Week 1" in text


def test_render_comment_missing_values_are_not_fabricated(tmp_path):
    report = _report_payload()
    report["sli"]["ttft_p95"] = None
    report["sli"]["req_p95"] = None
    report["sli"]["requests_failed"] = None
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    assert renderer.main(["--json", str(path), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert "1.200 / 无数据 / 2.800 s" in text
    assert "无数据 / 4.000 s" in text
    assert "无数据（无法判定是否 > 3s）" in text
    assert "=0 达标" not in text, "失败数缺失时不能凭 0 写达标"


def test_render_comment_idempotency_marker_and_rerun_stability(tmp_path):
    report = _report_payload()
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    args = ["--json", str(path), "--commit-sha", "cafe" * 10, "--out", str(out)]
    assert renderer.main(args) == 0
    first = out.read_text(encoding="utf-8")
    assert renderer.main(args) == 0
    second = out.read_text(encoding="utf-8")
    assert first == second, "同一输入重跑必须逐字节相同"
    marker = re.search(r"<!-- opspilot:issue56-weekly ([^>]+) -->", first)
    assert marker, "缺幂等标记"
    body = marker.group(1)
    assert "date=2026-12-20" in body
    assert "file=slo-weekly-2026-12-20.json" in body
    assert f"sha256={sha}" in body
    assert "commit=" + "cafe" * 10 in body
    assert first.count("opspilot:issue56-weekly") == 1
    assert first.count("## 门禁 6/7 观察周报") == 1, "重跑不得追加重复正文"


def test_render_comment_aggregates_progress_from_all_committed_json(tmp_path):
    a = _report_payload()
    a["window"] = {"start": "2026-12-07", "end": "2026-12-13", "days": 7}
    a["coverage"]["covered"] = ["2026-12-07", "2026-12-08"]
    a["samples"] = [{"file": "s1.json", "concurrency": 8, "verdict": "PASS", "reasons": []}]
    a["gate6"]["passing_records"] = 2
    b = _report_payload()
    b["window"] = {"start": "2026-12-14", "end": "2026-12-20", "days": 7}
    b["coverage"]["covered"] = ["2026-12-08", "2026-12-09"]
    b["samples"] = [
        {"file": "s1.json", "concurrency": 8, "verdict": "PASS", "reasons": []},
        {"file": "s2.json", "concurrency": 20, "verdict": "PASS", "reasons": []},
    ]
    b["gate6"]["passing_records"] = 4
    _write_report(tmp_path, a, "slo-weekly-2026-12-13.json")
    path = _write_report(tmp_path, b, "slo-weekly-2026-12-20.json")
    out = tmp_path / "comment.md"
    assert renderer.main(["--json", str(path), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert "Week 2" in text
    assert "4/24 条对照样本" in text, "同一 s1.json 去重后 2 个 PASS 样本 = 4 条记录"
    assert "连续 3/30 天" in text, "覆盖日按并集去重（12-07/08/09）"
    assert "未产出（缺 slo-monthly-*.json）" in text


def test_render_comment_never_green_when_check_exit_nonzero(tmp_path):
    report = _report_payload(gate6={**_report_payload()["gate6"], "verdict": "GREEN"})
    report["samples"] = report["samples"] * 12
    report["gate6"]["passing_records"] = 24
    report["coverage"]["covered"] = [f"2026-12-{d:02d}" for d in range(1, 31)]
    report["gate7"] = {"days_covered": 30, "days_missing": 0, "required_days": 30,
                       "retention_days": 30.0, "verdict": "GREEN"}
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    assert renderer.main(["--json", str(path), "--out", str(out), "--check-exit", "1"]) == 0
    text = out.read_text(encoding="utf-8")
    assert "check_observation 退出码 1（非 0：不写绿）" in text
    assert "GREEN（绿）" not in text, "check 非 0 绝不能写绿"


def test_render_comment_ttft_p95_boundary_field(tmp_path):
    high = _report_payload()
    high["sli"]["ttft_p95"] = 3.919
    p = _write_report(tmp_path, high, "slo-weekly-2026-12-20.json")
    out = tmp_path / "c1.md"
    assert renderer.main(["--json", str(p), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert "TTFT P95 边界项（> 3s 记事件 / 边界项）" in text
    assert "3.919 s > 3s" in text and "越线" in text
    low_dir = tmp_path / "low"
    low = _report_payload()
    low["sli"]["ttft_p95"] = 2.4
    p2 = _write_report(low_dir, low)
    out2 = tmp_path / "c2.md"
    assert renderer.main(["--json", str(p2), "--out", str(out2)]) == 0
    assert "未越线" in out2.read_text(encoding="utf-8")


def test_render_comment_real_committed_weekly_json(tmp_path):
    real = REPO / "docs" / "ops" / "slo-weekly-2026-12-15.json"
    payload = json.loads(real.read_text(encoding="utf-8"))
    out = tmp_path / "real-comment.md"
    assert renderer.main(["--json", str(real), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert f"| 请求总数 | {round(payload['sli']['requests_total'])} |" in text
    assert f"| 429（准入拒绝） | {round(payload['sli']['admission_rejected'])} |" in text
    p95 = payload["sli"]["ttft_p95"]
    assert f"{payload['sli']['ttft_p50']:.3f} / {p95:.3f} / {payload['sli']['ttft_p99']:.3f} s" in text
    assert "越线" in text, "真实 JSON 的 TTFT P95 3.919s > 3s 必须记边界项"
    assert "file=slo-weekly-2026-12-15.json" in text
    assert "未产出（缺 slo-monthly-*.json）" in text


def test_render_comment_rejects_non_weekly_json(tmp_path):
    path = _write_report(tmp_path, _report_payload(kind="monthly"))
    assert renderer.main(["--json", str(path), "--out", str(tmp_path / "x.md")]) == 2
    assert not (tmp_path / "x.md").exists()


# ──────────────────────────────────────────────────────────────────────────
# 周报闭环脚本
# ──────────────────────────────────────────────────────────────────────────

def _assert_no_force_or_issue_writes(ctx: dict, result: subprocess.CompletedProcess) -> None:
    all_calls = calls(ctx)
    assert not any("--force" in c for c in all_calls), "禁止把覆盖强制开关传给采样脚本"
    assert not any(c.startswith("gh ") for c in all_calls), "脚本不得调用 gh"
    assert not any("orca automations" in c for c in all_calls), "脚本不得调用 automation 写操作"
    assert not any(c.startswith("docker ") for c in all_calls), "脚本不得调用 Docker"


def test_weekly_happy_path_double_round_sequence_and_no_force(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_CHECK_RC": "0"})
    assert result.returncode == 0, result.stdout + result.stderr
    live = [c for c in calls(ctx) if c.startswith("live_concurrency ")]
    assert len(live) == 6, "必须跑 2 轮 × c4/c8/c20 = 6 个样本"
    concs = [int(re.search(r"--concurrency (\d+)", c).group(1)) for c in live]
    assert concs == [4, 8, 20, 4, 8, 20], "round1 c4/c8/c20 后 round2 c4/c8/c20"
    outs = [re.search(r"--out (\S+)", c).group(1) for c in live]
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r1-c4\.json$", outs[0])
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r1-c8\.json$", outs[1])
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r1-c20\.json$", outs[2])
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r2-c4\.json$", outs[3])
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r2-c8\.json$", outs[4])
    assert re.match(r"docs/ops/live-concurrency-\d{4}-\d{2}-\d{2}-r2-c20\.json$", outs[5])
    assert all("--seconds 10" in c for c in live)
    _assert_no_force_or_issue_writes(ctx, result)
    # 前置校验确实命中 mock 上游与 Prometheus
    assert any(c.startswith("check_upstream ") for c in calls(ctx))
    assert any(c.startswith("curl ") and "/api/v1/query" in c for c in calls(ctx))
    assert any(c.startswith("curl ") and "/api/v1/status/flags" in c for c in calls(ctx))
    assert any(c.startswith("slo_report --kind weekly") for c in calls(ctx))
    assert any(c.startswith("check_observation --json") for c in calls(ctx))


def test_weekly_happy_path_commits_only_new_docs_ops_and_renders_comment(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_CHECK_RC": "0", "FAKE_TOTAL": "140", "FAKE_REJECTED": "120"})
    assert result.returncode == 0, result.stdout + result.stderr
    s = summary(result)
    assert s["cycle"] == "weekly" and s["rounds"] == 2
    assert s["status"] == "ok" and s["check_exit"] == 0
    assert s["commit_sha"] == "2" * 40
    assert len(s["samples"]) == 6 and len(s["artifacts"]) == 8
    assert all(a.startswith("docs/ops/") for a in s["artifacts"])
    # git add 显式列出本轮 8 个新增文件，不含 -A / 旧文件
    adds = [c[1:] for c in git_calls(ctx) if c and c[0] == "add"]
    assert len(adds) == 1
    assert adds[0][0] == "--" and len(adds[0]) == 9, adds
    assert not any(arg in ("-A", "--all", ".") for arg in adds[0])
    assert all(a.startswith("docs/ops/") for a in adds[0][1:])
    git_ops = [c[0] for c in git_calls(ctx) if c]
    assert git_ops.index("fetch") < git_ops.index("commit") < git_ops.index("push"), \
        "fetch/rebase 后 commit+push"
    assert ["push", "origin", "HEAD:main"] in git_calls(ctx)
    # 评论正文存在、来自生成的周报 JSON 且带幂等标记
    comment = Path(comment_path(ctx))
    assert comment.exists()
    text = comment.read_text(encoding="utf-8")
    weekly_json = ctx["root"] / "docs" / "ops" / "slo-weekly-2026-12-20.json"
    payload = json.loads(weekly_json.read_text(encoding="utf-8"))
    assert f"| 请求总数 | {round(payload['sli']['requests_total'])} |" in text
    sha = hashlib.sha256(weekly_json.read_bytes()).hexdigest()
    assert f"file={weekly_json.name}" in text and f"sha256={sha}" in text
    assert f"commit={'2' * 40}" in text
    assert "check_observation.py` 退出码：0" in text


@pytest.mark.parametrize("scenario,overrides", [
    ("primary", {"FAKE_GIT_DIR": "{root}/.git", "FAKE_GIT_COMMON_DIR": "{root}/.git"}),
    ("branch", {"FAKE_GIT_BRANCH": "feature/x"}),
    ("detached", {"FAKE_GIT_ANCESTOR_RC": "1"}),
    ("dirty", {"FAKE_GIT_STATUS": " M docs/ops/old.json"}),
    ("upstream", {"FAKE_UPSTREAM_RC": "1"}),
    ("up_zero", {"FAKE_UP": "0"}),
    ("up_none", {"FAKE_UP": "none"}),
    ("retention", {"FAKE_RETENTION": "15d"}),
])
def test_weekly_preflight_failures_exit_nonzero_without_sampling(tmp_path, scenario, overrides):
    ctx = make_mirror(tmp_path)
    resolved = {k: v.format(root=ctx["root"].as_posix()) for k, v in overrides.items()}
    result = run_cycle(ctx, "obs_weekly_cycle.sh",
                       ["--comment-out", comment_path(ctx)], resolved)
    assert result.returncode != 0, f"{scenario} 必须非 0 退出"
    assert not any(c.startswith("live_concurrency ") for c in calls(ctx)), \
        f"{scenario}: 前置校验失败后不得继续采样"
    assert not any(c.startswith("git ") and " commit" in c for c in calls(ctx))
    s = summary(result)
    assert s["status"] == "failed" and s["reason"], f"{scenario} 缺失败原因"
    log = ctx["root"] / "logs" / "obs-weekly.log"
    assert log.exists() and "FAIL(" in log.read_text(encoding="utf-8")


def test_weekly_refuses_overwrite_of_existing_sample_without_force(tmp_path):
    ctx = make_mirror(tmp_path)
    # 先算目标名需要和脚本同一天（本地日期）
    import datetime
    day = datetime.date.today().isoformat()
    existing = ctx["root"] / "docs" / "ops" / f"live-concurrency-{day}-r1-c4.json"
    existing.write_text("{\"old\": true}\n", encoding="utf-8", newline="\n")
    before = existing.read_bytes()
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)])
    assert result.returncode == 20, result.stdout + result.stderr
    assert existing.read_bytes() == before, "同名旧产物必须原样保留"
    assert not any(c.startswith("live_concurrency ") for c in calls(ctx)), \
        "发现同名产物必须在采样前拒绝"
    assert "--force" not in result.stdout
    _assert_no_force_or_issue_writes(ctx, result)
    assert summary(result)["status"] == "failed"


def test_weekly_live_failure_exits_nonzero_and_skips_commit(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_LIVE_FAIL_CONCURRENCY": "8"})
    assert result.returncode == 30, result.stdout + result.stderr
    assert not any(c[0] in ("commit", "push") for c in git_calls(ctx))
    s = summary(result)
    assert s["status"] == "failed" and "live_concurrency" in s["reason"]
    assert not any(c.startswith("slo_report ") for c in calls(ctx))


@pytest.mark.parametrize("rc", [1, 2])
def test_weekly_check_nonzero_is_not_green_and_propagates(tmp_path, rc):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_CHECK_RC": str(rc)})
    assert result.returncode == rc, result.stdout + result.stderr
    s = summary(result)
    assert s["check_exit"] == rc
    assert s["status"] != "ok", "check 非 0 不得报告成功"
    log = (ctx["root"] / "logs" / "obs-weekly.log").read_text(encoding="utf-8")
    assert f"check_observation: exit={rc} json=" in log
    assert "不伪装成功、不写绿" in log
    assert "GREEN（退 0）" not in log
    text = Path(comment_path(ctx)).read_text(encoding="utf-8")
    assert f"check_observation 退出码 {rc}（非 0：不写绿）" in text
    assert "GREEN（绿）" not in text


def test_weekly_old_evidence_is_not_modified(tmp_path):
    old_files = {
        "docs/ops/live-concurrency-2026-12-10-c4.json": "{\"schema\": 2, \"old\": true}\n",
        "docs/ops/slo-weekly-2026-12-09.md": "# old weekly\n",
        "docs/ops/slo-weekly-2026-12-09.json": "{\"old\": true}\n",
        "docs/ops/archive/2026-11-05.json": "{\"archived\": true}\n",
    }
    ctx = make_mirror(tmp_path, old_files=old_files)
    before = {rel: (ctx["root"] / rel).read_bytes() for rel in old_files}
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_CHECK_RC": "0"})
    assert result.returncode == 0, result.stdout + result.stderr
    for rel, content in before.items():
        assert (ctx["root"] / rel).read_bytes() == content, f"旧证据被改动：{rel}"
    adds = [c[1:] for c in git_calls(ctx) if c and c[0] == "add"][0]
    assert not any("archive" in a or "2026-12-09" in a or "2026-12-10-c4" in a for a in adds)
    assert all(re.search(r"docs/ops/(live-concurrency-\d{4}-\d{2}-\d{2}-r[12]-c(4|8|20)\.json|slo-weekly-\d{4}-\d{2}-\d{2}\.(md|json))$", a) for a in adds[1:])
    assert len(adds[1:]) == 8
    # 旧文件保持已跟踪状态不被 git add
    assert (ctx["root"] / "docs/ops/production-gate.md").read_text(encoding="utf-8") == "# gate sentinel\n"


def test_weekly_rejects_comment_out_inside_repo(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_weekly_cycle.sh",
                       ["--comment-out", "docs/ops/issue56-comment.md"])
    assert result.returncode == 2, result.stdout + result.stderr
    assert not (ctx["root"] / "docs" / "ops" / "issue56-comment.md").exists()
    assert not any(c.startswith("live_concurrency ") for c in calls(ctx))
    assert summary(result)["status"] == "failed"


def test_weekly_rejects_unexpected_new_artifact(tmp_path):
    ctx = make_mirror(tmp_path)
    extra = (ctx["root"] / "docs" / "ops" / "unexpected.txt").as_posix()
    result = run_cycle(ctx, "obs_weekly_cycle.sh", ["--comment-out", comment_path(ctx)],
                       {"FAKE_CHECK_RC": "0", "FAKE_SLO_EXTRA_FILE": extra})
    assert result.returncode == 40, result.stdout + result.stderr
    assert not any(c[0] in ("add", "commit", "push") for c in git_calls(ctx))
    assert summary(result)["status"] == "failed"


# ──────────────────────────────────────────────────────────────────────────
# 月报闭环脚本
# ──────────────────────────────────────────────────────────────────────────

def test_monthly_happy_path_uses_actual_window_and_commits_two_files(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-12"],
                       {"FAKE_MONTHLY_START": "2026-12-01",
                        "FAKE_MONTHLY_END": "2026-12-30",
                        "FAKE_MONTHLY_REQUESTED_END": "2026-12-31",
                        "FAKE_TTFT95": "3.919", "FAKE_CHECK_RC": "0"})
    assert result.returncode == 0, result.stdout + result.stderr
    slo_calls = [c for c in calls(ctx) if c.startswith("slo_report ")]
    assert slo_calls == ["slo_report --kind monthly --month 2026-12"]
    assert not any(c.startswith("live_concurrency ") for c in calls(ctx)), "月报不跑并发样本"
    assert not any(c.startswith("curl ") for c in calls(ctx))
    assert not any(c.startswith("gh ") for c in calls(ctx))
    s = summary(result)
    assert s["cycle"] == "monthly" and s["status"] == "ok" and s["check_exit"] == 0
    assert s["window"]["start"] == "2026-12-01"
    assert s["window"]["end"] == "2026-12-30"
    assert s["window"]["requested_end"] == "2026-12-31"
    assert s["ttft_p95"] == 3.919
    log = (ctx["root"] / "logs" / "obs-monthly.log").read_text(encoding="utf-8")
    assert "月报实际窗口（slo_report.py 产物）：start=2026-12-01 end=2026-12-30" in log
    assert "requested_end=2026-12-31" in log
    adds = [c[1:] for c in git_calls(ctx) if c and c[0] == "add"]
    assert len(adds) == 1 and adds[0] == [
        "--", "docs/ops/slo-monthly-2026-12.json", "docs/ops/slo-monthly-2026-12.md"]
    assert ["push", "origin", "HEAD:main"] in git_calls(ctx)
    assert not any(c.startswith("check_upstream ") for c in calls(ctx))
    assert Path(comment_path(ctx)).exists() is False
    gate = (ctx["root"] / "docs" / "ops" / "production-gate.md").read_text(encoding="utf-8")
    assert gate == "# gate sentinel\n", "月报不得改 production-gate.md"


def test_monthly_clamped_december_window_is_logged_verbatim(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-12"],
                       {"FAKE_MONTHLY_START": "2026-12-01",
                        "FAKE_MONTHLY_END": "2026-12-30",
                        "FAKE_MONTHLY_REQUESTED_END": "2026-12-31",
                        "FAKE_CHECK_RC": "0"})
    assert result.returncode == 0, result.stdout + result.stderr
    log = (ctx["root"] / "logs" / "obs-monthly.log").read_text(encoding="utf-8")
    assert "start=2026-12-01 end=2026-12-30" in log, "12-31 钳到 12-30 属既有行为，日志照实记录"
    s = summary(result)
    assert s["window"]["requested_end"] == "2026-12-31"
    assert s["window"]["end"] == "2026-12-30"


def test_monthly_check_nonzero_propagates_not_green(tmp_path):
    ctx = make_mirror(tmp_path)
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-12"],
                       {"FAKE_CHECK_RC": "2"})
    assert result.returncode == 2, result.stdout + result.stderr
    s = summary(result)
    assert s["status"] != "ok" and s["check_exit"] == 2
    log = (ctx["root"] / "logs" / "obs-monthly.log").read_text(encoding="utf-8")
    assert "check_observation: exit=2 json=" in log
    assert "不伪装成功、不写绿" in log
    assert "GREEN（退 0）" not in log


@pytest.mark.parametrize("scenario,overrides", [
    ("primary", {"FAKE_GIT_DIR": "{root}/.git", "FAKE_GIT_COMMON_DIR": "{root}/.git"}),
    ("branch", {"FAKE_GIT_BRANCH": "feature/x"}),
    ("dirty", {"FAKE_GIT_STATUS": " M docs/ops/old.md"}),
])
def test_monthly_preflight_failures_exit_nonzero(tmp_path, scenario, overrides):
    ctx = make_mirror(tmp_path)
    resolved = {k: v.format(root=ctx["root"].as_posix()) for k, v in overrides.items()}
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-12"], resolved)
    assert result.returncode != 0, scenario
    assert not any(c.startswith("slo_report ") for c in calls(ctx))
    assert summary(result)["status"] == "failed"


def test_monthly_refuses_existing_monthly_report_overwrite(tmp_path):
    old = {
        "docs/ops/slo-monthly-2026-12.json": "{\"old\": true}\n",
        "docs/ops/slo-monthly-2026-12.md": "# old monthly\n",
    }
    ctx = make_mirror(tmp_path, old_files=old)
    before = {rel: (ctx["root"] / rel).read_bytes() for rel in old}
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-12"])
    assert result.returncode == 20, result.stdout + result.stderr
    for rel, content in before.items():
        assert (ctx["root"] / rel).read_bytes() == content
    assert not any(c.startswith("slo_report ") for c in calls(ctx))
    assert summary(result)["status"] == "failed"


def test_monthly_does_not_sample_comment_or_touch_gate_or_archive(tmp_path):
    old = {"docs/ops/archive/old-monthly.json": "{\"archived\": true}\n"}
    ctx = make_mirror(tmp_path, old_files=old)
    before = {rel: (ctx["root"] / rel).read_bytes() for rel in old}
    result = run_cycle(ctx, "obs_monthly_cycle.sh", ["--month", "2026-11"],
                       {"FAKE_MONTHLY_MONTH": "2026-11",
                        "FAKE_MONTHLY_START": "2026-11-01",
                        "FAKE_MONTHLY_END": "2026-11-30",
                        "FAKE_MONTHLY_REQUESTED_END": "2026-11-30",
                        "FAKE_CHECK_RC": "0"})
    assert result.returncode == 0, result.stdout + result.stderr
    assert not any(c.startswith("live_concurrency ") for c in calls(ctx))
    assert not any(c.startswith("gh ") for c in calls(ctx))
    assert not any("comment" in c for c in calls(ctx))
    assert (ctx["root"] / "docs/ops/production-gate.md").read_text(encoding="utf-8") == "# gate sentinel\n"
    for rel, content in before.items():
        assert (ctx["root"] / rel).read_bytes() == content
    adds = [c[1:] for c in git_calls(ctx) if c and c[0] == "add"][0]
    assert adds == ["--", "docs/ops/slo-monthly-2026-11.json", "docs/ops/slo-monthly-2026-11.md"]


# ──────────────────────────────────────────────────────────────────────────
# 契约与静态边界
# ──────────────────────────────────────────────────────────────────────────

def test_obs_scripts_forbid_force_add_all_and_issue_automation_writes():
    weekly = (SCRIPTS / "obs_weekly_cycle.sh").read_text(encoding="utf-8")
    monthly = (SCRIPTS / "obs_monthly_cycle.sh").read_text(encoding="utf-8")
    render = (SCRIPTS / "render_issue56_comment.py").read_text(encoding="utf-8")
    for src in (weekly, monthly):
        assert "--force" not in src
        assert "git add -A" not in src and "add --all" not in src
        assert not re.search(r"(^|[\s;|&`])(?:gh|docker)\s", src)
        assert "orca automations" not in src
        assert "production-gate.md" not in src.replace("不改 production-gate.md", "")
    assert not re.search(r"(?:^|\s)(?:source|\.)\s+[^\n]*\.env\b", weekly + monthly)
    assert '".env"' not in weekly + monthly and "'.env'" not in weekly + monthly
    assert "gh issue" not in render
    assert "subprocess" not in render


def test_contract_copy_contains_frozen_baseline_and_owner_decisions():
    plan = (REPO / "plans" / "b26-ops56-closure.md").read_text(encoding="utf-8")
    assert "dc4bb88beb5e437960e2ecb25695480356646156" in plan
    for marker in ("Q1：", "Q2：", "Q3：", "Q4：", "Q5：",
                   "scripts/obs_weekly_cycle.sh", "scripts/obs_monthly_cycle.sh",
                   "scripts/render_issue56_comment.py"):
        assert marker in plan, f"契约副本缺 {marker}"


# ──────────────────────────────────────────────────────────────────────────
# B28-SLO-OBS：诊断字段兼容（仅 additive，不改既有断言）
# ──────────────────────────────────────────────────────────────────────────

def test_render_comment_tolerates_b28_diagnostic_fields(tmp_path):
    report = _report_payload()
    report["sli"].update({
        "ttft_samples": 2.0,
        "ttft_bucket_lower": 3.579139411,
        "ttft_bucket_upper": 3.937053352,
        "ttft_single_bucket": True,
        "ttft_sample_note": "样本不足，仅作诊断（N=2 < 1000）",
        "ttft_slo_count": 2.0,
        "ttft_slo_le_3s_count": 2.0,
        "ttft_slo_le_3s_ratio": 1.0,
        "llm_calls": 2.0,
        "ttft_sample_llm_calls": 2.0,
        "ttft_sample_sources": ["live_concurrency"],
    })
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    assert renderer.main(["--json", str(path), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert "| TTFT P50 / P95 / P99 | 1.200 / 2.400 / 2.800 s |" in text
    assert "未在 JSON 中记录 | P95 < 3s | ≤3s 未越线（边界项观测） |" in text
    assert "TTFT P95 边界项（> 3s 记事件 / 边界项）" in text


def test_renderer_nan_ttft_is_no_data_not_boundary_pass(tmp_path):
    assert renderer._fmt(float("nan")) == "无数据"
    assert renderer._fmt(float("inf")) == "无数据"
    report = _report_payload()
    report["sli"]["ttft_p50"] = float("nan")
    report["sli"]["ttft_p95"] = float("nan")
    path = _write_report(tmp_path, report)
    out = tmp_path / "comment.md"
    assert renderer.main(["--json", str(path), "--out", str(out)]) == 0
    text = out.read_text(encoding="utf-8")
    assert "nan" not in text.lower()
    assert "无数据（无法判定是否 > 3s）" in text
    assert "未越线" not in text
