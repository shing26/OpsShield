#!/usr/bin/env python3
"""OpsShield 证据回放页（B32-P2 C1 演示入口 + C2 自包含快照）。

定位：一条命令打开浏览器，就能看懂「门禁 6/7 为什么还是黄、证据在哪、
离 24/30 还差什么」。本页**只回放已提交证据并本地复算，非实时抓取**：

- 数据源只读 `docs/ops/slo-weekly-*.json`、`docs/ops/live-concurrency-*.json`、
  `docs/ops/production-gate.md`；不绕开仓库去抓 Prometheus，不读凭据文件。
- 判定一律复用既有模块（唯一真相源），页面内不重写判定逻辑：
  - `scripts/check_observation.py`：并集聚合与门禁 6/7 判定（JSON 输出 + 退出码）；
  - `scripts/render_issue56_comment.py`：逐样本列表与 #56 周报评论预览。
- 纯标准库：`ThreadingHTTPServer` 仅绑 `127.0.0.1`，页面只挂在随机路径 token 下，
  其它路径（含根路径）一律 404；页面零外部资源、零出站网络、零脚本。
- 只读：无写按钮、无表单、无 POST 写路径；POST 由标准库按未实现方法拒绝。
- 失败非 0：证据目录/周报/样本/文档读不到或解析失败时非 0 退出，不伪装成功。

用法：
    python scripts/evidence_replay_demo.py                # 启动本地回放页（打印一次性 URL）
    python scripts/evidence_replay_demo.py --snapshot     # 自包含 HTML 到 stdout
    python scripts/evidence_replay_demo.py --snapshot out.html
    python scripts/evidence_replay_demo.py --selfcheck    # 校验数据面/标注/loopback，通过退 0
"""
from __future__ import annotations

import argparse
import contextlib
import hashlib
import html
import http.client
import io
import json
import math
import secrets
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

REPO_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = Path(__file__).resolve().parent
DEFAULT_DOCS_DIR = REPO_ROOT / "docs" / "ops"
LOOPBACK = "127.0.0.1"
ANNOTATION = "已提交证据回放 / 本地复算，非实时抓取"
CSP = ("default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; "
       "form-action 'none'; frame-ancestors 'none'")

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

# 复用既有模块（判定/渲染的唯一真相源，禁止在本文件重写）
import check_observation  # noqa: E402
import render_issue56_comment  # noqa: E402


class EvidenceError(RuntimeError):
    """证据面读取或渲染失败：调用方必须非 0 退出，不伪装成功。"""


# ---------------------------------------------------------------------------
# 证据加载（只读已提交证据）
# ---------------------------------------------------------------------------

def _run_check_observation(docs_dir: Path) -> tuple[dict, int]:
    """调用既有 check_observation.main(--json)，拿它的 JSON 与退出码。"""
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
        exit_code = check_observation.main(["--dir", str(docs_dir), "--json"])
    raw = buf.getvalue().strip()
    try:
        payload = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise EvidenceError(
            f"check_observation 未产出可解析 JSON（退出码 {exit_code}）：{raw or '无输出'}"
        ) from exc
    if not isinstance(payload, dict) or "gate6" not in payload or "gate7" not in payload \
            or not isinstance(payload.get("aggregate"), dict):
        raise EvidenceError("check_observation 输出缺少 gate6/gate7/aggregate 字段")
    return payload, exit_code


def _latest_weekly(reports: list[dict]) -> dict:
    weeklies = [r for r in reports if r.get("kind") == "weekly"]
    if not weeklies:
        raise EvidenceError("没有找到已提交周报（kind=weekly）")
    return max(weeklies, key=lambda r: (
        str((r.get("window") or {}).get("end") or ""),
        str((r.get("window") or {}).get("start") or ""),
    ))


def _weekly_path(docs_dir: Path, report: dict) -> Path:
    window = report.get("window") or {}
    end = window.get("end")
    start = window.get("start")
    for path in sorted(docs_dir.glob("slo-weekly-*.json")):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        w = data.get("window") or {}
        if data.get("kind") == "weekly" and w.get("end") == end and w.get("start") == start:
            return path
    raise EvidenceError(f"找不到最新周报文件 slo-weekly-*.json（window {start} ~ {end}）")


def _parse_section4(markdown: str) -> list[dict]:
    """只读解析 production-gate.md §4「复核记录」表。"""
    rows: list[dict] = []
    in_section = False
    for line in markdown.splitlines():
        stripped = line.strip()
        if stripped.startswith("## "):
            in_section = stripped.startswith("## 4.") and "复核记录" in stripped
            continue
        if not in_section or not stripped.startswith("|"):
            continue
        cells = [c.strip() for c in stripped.strip("|").split("|")]
        if len(cells) < 7:
            continue
        if cells[0] == "日期" or set(cells[0]) <= set("-: "):
            continue
        rows.append({
            "date": cells[0],
            "batch": cells[1],
            "gate": cells[2],
            "profile": cells[3],
            "conclusion": cells[4],
            "evidence": " | ".join(cells[5:-1]),
            "reviewer": cells[-1],
        })
    return rows


def build_model(docs_dir: Path = DEFAULT_DOCS_DIR) -> dict:
    docs_dir = Path(docs_dir)
    if not docs_dir.is_dir():
        raise EvidenceError(f"证据目录不存在：{docs_dir}")

    gate_payload, exit_code = _run_check_observation(docs_dir)

    try:
        reports = render_issue56_comment.load_reports(docs_dir)
    except ValueError as exc:
        raise EvidenceError(f"周报/月报读取失败：{exc}") from exc
    latest_report = _latest_weekly(reports)
    latest_path = _weekly_path(docs_dir, latest_report)
    cutoff_date = str((latest_report.get("window") or {}).get("end") or "")
    if not cutoff_date:
        raise EvidenceError("最新周报缺少 window.end，无法确定数据截止日期")
    try:
        raw_bytes = latest_path.read_bytes()
    except OSError as exc:
        raise EvidenceError(f"读取最新周报原始字节失败：{exc}") from exc
    sha256 = hashlib.sha256(raw_bytes).hexdigest()

    comment_agg = render_issue56_comment.aggregate(reports)
    live_files = {p.name: p for p in sorted(docs_dir.glob("live-concurrency-*.json"))}
    sample_rows: list[dict] = []
    for name in sorted(comment_agg["samples"]):
        sample = comment_agg["samples"][name]
        detail = None
        detail_note = ""
        path = live_files.get(name)
        if path is None:
            detail_note = "样本 JSON 未找到（不回填、不合成）"
        else:
            try:
                detail = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                detail_note = f"样本 JSON 读取失败：{exc}"
        sample_rows.append({
            "name": name,
            "sample": sample,
            "detail": detail,
            "detail_note": detail_note,
        })

    comment_md = render_issue56_comment.render_comment(
        latest_report, reports, latest_path.name, sha256, commit_sha="", check_exit=exit_code
    )

    gate_path = docs_dir / "production-gate.md"
    try:
        gate_md = gate_path.read_text(encoding="utf-8")
    except OSError as exc:
        raise EvidenceError(f"读取 production-gate.md 失败：{exc}") from exc
    gate_rows = _parse_section4(gate_md)

    weekly_names = [p.name for p in sorted(docs_dir.glob("slo-weekly-*.json"))]
    return {
        "docs_dir": docs_dir,
        "check": gate_payload,
        "exit_code": exit_code,
        "reports": reports,
        "latest_report": latest_report,
        "latest_name": latest_path.name,
        "cutoff_date": cutoff_date,
        "sha256": sha256,
        "comment_md": comment_md,
        "comment_agg": comment_agg,
        "sample_rows": sample_rows,
        "gate_rows": gate_rows,
        "weekly_names": weekly_names,
    }


# ---------------------------------------------------------------------------
# HTML 渲染（零外部资源、零脚本、零写控件）
# ---------------------------------------------------------------------------

def _esc(value) -> str:
    return html.escape(str(value), quote=True)


def _fmt_sli(value) -> str:
    if value is None:
        return "无数据"
    try:
        num = float(value)
    except (TypeError, ValueError):
        return "无数据"
    if not math.isfinite(num):
        return "无数据"
    return f"{num:.3f}"


def _val(mapping, key) -> str:
    if not isinstance(mapping, dict):
        return "未记录"
    value = mapping.get(key)
    if value is None:
        return "未记录"
    return str(value)


def _verdict_badge(verdict) -> str:
    text = str(verdict if verdict is not None else "无数据")
    cls = {"PASS": "pass", "UNPROVEN": "unproven", "FAIL": "fail"}.get(text, "verdict-other")
    return f'<span class="badge {cls}">{_esc(text)}</span>'


def _render_samples_table(model: dict) -> str:
    rows_html: list[str] = []
    notes: list[str] = []
    for row in model["sample_rows"]:
        sample = row["sample"]
        detail = row["detail"] if isinstance(row["detail"], dict) else {}
        load = detail.get("load") if isinstance(detail.get("load"), dict) else {}
        control = detail.get("control") if isinstance(detail.get("control"), dict) else {}
        degradation = detail.get("degradation") if isinstance(detail.get("degradation"), dict) else {}
        if detail:
            load_text = (f"{_val(load, 'ok')} / {_val(load, 'rejected_429')} / "
                         f"{_val(load, 'other')}")
            control_text = f"{_val(control, 'ok')} / {_val(control, 'rejected_429')}"
            degradation_text = _val(degradation, "level")
            retry_missing = _val(load, "retry_after_missing")
        else:
            load_text = "未记录"
            control_text = "未记录"
            degradation_text = "未记录"
            retry_missing = "未记录"
            if row["detail_note"]:
                notes.append(f"`{row['name']}`：{row['detail_note']}")
        reasons = sample.get("reasons") or []
        reasons_text = "；".join(str(r) for r in reasons) if reasons else "—"
        rows_html.append(
            "<tr>"
            f"<td><code>{_esc(row['name'])}</code></td>"
            f"<td>{_esc(sample.get('concurrency', '未记录'))}</td>"
            f"<td>{_esc(sample.get('started_at') or '未记录')}</td>"
            f"<td>{_esc(load_text)}</td>"
            f"<td>{_esc(control_text)}</td>"
            f"<td>{_esc(degradation_text)}（Retry-After 缺失 {_esc(retry_missing)}）</td>"
            f"<td>{_verdict_badge(sample.get('verdict'))}</td>"
            f"<td>{_esc(reasons_text)}</td>"
            "</tr>"
        )
    if not rows_html:
        rows_html.append('<tr><td colspan="8">周报中尚无准入对照样本</td></tr>')
    note_html = ""
    if notes:
        note_html = '<p class="muted">样本明细提示：' + "；".join(_esc(n) for n in notes) + "</p>"
    return (
        "<table>"
        "<thead><tr>"
        "<th>样本文件</th><th>并发</th><th>开始时间</th>"
        "<th>加载租户 ok / 429 / 5xx</th><th>对照租户 ok / 429</th>"
        "<th>压测后降级档</th><th>verdict（周报 JSON）</th><th>判定理由</th>"
        "</tr></thead>"
        f"<tbody>{''.join(rows_html)}</tbody>"
        "</table>"
        f"{note_html}"
    )


def _render_gate7(model: dict) -> str:
    check = model["check"]
    agg = check["aggregate"]
    required_days = check_observation.REQUIRED_DAYS
    days = agg.get("days") or []
    gaps = agg.get("gaps") or []
    retention = agg.get("retention_days")
    retention_text = "无数据" if retention is None else f"{float(retention):.1f} 天"
    gaps_text = "无断档" if not gaps else "断档 " + "、".join(str(g) for g in gaps)
    days_html = "".join(f"<code>{_esc(d)}</code> " for d in days) or "（无覆盖日）"
    remaining_days = max(required_days - len(days), 0)
    return (
        '<div class="tiles">'
        f'<div class="tile"><div class="muted">门禁 7 覆盖进度</div>'
        f'<div class="num">{len(days)}/{required_days}</div>'
        f'<div>距目标还差 {remaining_days} 天</div></div>'
        f'<div class="tile"><div class="muted">覆盖断档</div>'
        f'<div class="num">{len(gaps)} 天</div><div>{_esc(gaps_text)}</div></div>'
        f'<div class="tile"><div class="muted">Prometheus 保留期</div>'
        f'<div class="num">{_esc(retention_text)}</div><div>要求 ≥ {required_days} 天</div></div>'
        '</div>'
        f'<details><summary>已覆盖 {len(days)} 天（{_esc(days[0] if days else "—")} ~ '
        f'{_esc(days[-1] if days else "—")}）</summary>'
        f'<p class="days">{days_html}</p></details>'
    )


def _render_latest_sli(model: dict) -> str:
    report = model["latest_report"]
    window = report.get("window") or {}
    sli = report.get("sli") or {}
    notes = (report.get("coverage") or {}).get("notes") or []
    rows = [
        ("请求总数", sli.get("requests_total")),
        ("5xx / 连接错误", sli.get("requests_failed")),
        ("429（准入拒绝）", sli.get("admission_rejected")),
        ("TTFT P50", sli.get("ttft_p50")),
        ("TTFT P95", sli.get("ttft_p95")),
        ("TTFT P99", sli.get("ttft_p99")),
        ("请求耗时 P95", sli.get("req_p95")),
        ("请求耗时 P99", sli.get("req_p99")),
        ("降级档位峰值 degradation_max", sli.get("degradation_max")),
        ("在途峰值 inflight_max", sli.get("inflight_max")),
    ]
    body = "".join(
        f"<tr><td>{_esc(label)}</td><td><code>{_esc(key)}</code></td>"
        f"<td>{_esc(_fmt_sli(value))}</td></tr>"
        for (label, value), key in zip(rows, [
            "requests_total", "requests_failed", "admission_rejected",
            "ttft_p50", "ttft_p95", "ttft_p99", "req_p95", "req_p99",
            "degradation_max", "inflight_max",
        ])
    )
    notes_html = ""
    if notes:
        notes_html = '<p class="muted">周报备注：' + "；".join(_esc(n) for n in notes) + "</p>"
    return (
        f'<p class="muted">来源：<code>docs/ops/{_esc(model["latest_name"])}</code>；'
        f'窗口 {_esc(window.get("start", "—"))} ~ {_esc(window.get("end", "—"))}'
        f'（{_esc(window.get("days", "—"))} 天）；缺失/非有限值显示「无数据」，不补 0。</p>'
        "<table><thead><tr><th>指标</th><th>字段</th><th>本周值（原始 JSON）</th></tr></thead>"
        f"<tbody>{body}</tbody></table>{notes_html}"
    )


def _row_green(row: dict | None) -> bool:
    if not row:
        return False
    conclusion = str(row.get("conclusion") or "")
    return "绿" in conclusion and "黄" not in conclusion


def _render_section4_gap(model: dict) -> str:
    check = model["check"]
    gate_rows = model["gate_rows"]
    rows6 = [r for r in gate_rows if r["gate"] == "6"]
    rows7 = [r for r in gate_rows if r["gate"] == "7"]
    last6 = rows6[-1] if rows6 else None
    last7 = rows7[-1] if rows7 else None

    def describe(row: dict | None) -> str:
        if not row:
            return "§4 中暂无该门禁记录"
        return (f"{row['date']} / {row['batch']} / {row['profile']} / "
                f"{row['conclusion']}（复核人：{row['reviewer']}）")

    pending = []
    if not _row_green(last6):
        pending.append("门禁 6 复核行")
    if not _row_green(last7):
        pending.append("门禁 7 复核行")
    if pending:
        pending_text = f"{len(pending)} 行待追加：{'、'.join(pending)}"
    else:
        pending_text = "§4 已有门禁 6/7 绿色结论行（仍须按流程签收留痕）"
    verdict_line = (f"当前 <code>check_observation.py</code> 退出码 {model['exit_code']}"
                    f"（门禁 6 {_esc(check['gate6'])} / 门禁 7 {_esc(check['gate7'])}）："
                    "只有退 0 才可写绿并追加 §4 两行。")
    return (
        f'<p class="muted">规则来源：<code>docs/ops/production-gate.md</code> §4 与 '
        '<code>docs/ops/gate6-7-30day-observation.md</code> §4.2：第 30 天按 §4 格式追加两行'
        '（门禁 6、门禁 7 各一行，只写单条门禁，不覆盖旧行）。本页只展示缺口，不改文档。</p>'
        f'<p class="warn-inline"><strong>§4 两行缺口：{_esc(pending_text)}</strong></p>'
        '<table><thead><tr><th>待追加行</th><th>§4 现有最近一行（只读解析）</th>'
        '<th>状态</th></tr></thead><tbody>'
        f'<tr><td>门禁 6 复核行（准入对照 24 条）</td><td>{_esc(describe(last6))}</td>'
        f'<td>{"已见绿色结论" if _row_green(last6) else "待追加"}</td></tr>'
        f'<tr><td>门禁 7 复核行（连续 30 天覆盖）</td><td>{_esc(describe(last7))}</td>'
        f'<td>{"已见绿色结论" if _row_green(last7) else "待追加"}</td></tr>'
        '</tbody></table>'
        f'<p class="muted">{verdict_line}</p>'
    )


STYLE = """
:root { color-scheme: light; }
* { box-sizing: border-box; }
body { margin: 0; font-family: "Segoe UI", system-ui, -apple-system, "PingFang SC",
       "Microsoft YaHei", sans-serif; color: #1f2933; background: #f5f7fa; line-height: 1.55; }
.banner { position: sticky; top: 0; z-index: 10; background: #fff4d6;
          border-bottom: 3px solid #d99b00; padding: 10px 20px;
          display: flex; flex-wrap: wrap; gap: 6px 18px; align-items: baseline;
          box-shadow: 0 1px 4px rgba(0, 0, 0, .08); }
.banner strong { color: #7a4b00; font-size: 1.02rem; letter-spacing: .01em; }
main { max-width: 1200px; margin: 0 auto; padding: 18px 20px 48px; }
h1 { font-size: 1.45rem; margin: 6px 0 4px; }
h2 { font-size: 1.14rem; margin: 28px 0 10px; padding-bottom: 6px;
     border-bottom: 1px solid #d9e2ec; }
.muted { color: #52606d; font-size: .88rem; }
.tiles { display: flex; flex-wrap: wrap; gap: 12px; margin: 10px 0 14px; }
.tile { background: #fff; border: 1px solid #d9e2ec; border-radius: 8px;
        padding: 12px 16px; min-width: 190px; }
.tile .num { font-size: 1.35rem; font-weight: 700; }
table { width: 100%; border-collapse: collapse; background: #fff;
        font-size: .9rem; margin: 8px 0 12px; }
th, td { border: 1px solid #d9e2ec; padding: 6px 8px; text-align: left;
         vertical-align: top; }
th { background: #eef2f7; }
code { background: #eef2f7; padding: 1px 4px; border-radius: 3px;
       font-size: .86em; word-break: break-all; }
.badge { display: inline-block; padding: 2px 8px; border-radius: 999px;
         font-weight: 600; font-size: .8rem; }
.badge.pass { background: #dcfce7; color: #166534; }
.badge.unproven { background: #fef3c7; color: #8a5a00; }
.badge.fail { background: #fee2e2; color: #b91c1c; }
.badge.verdict-other { background: #e5e7eb; color: #374151; }
pre.md { background: #fff; border: 1px solid #d9e2ec; border-radius: 8px;
         padding: 14px; overflow: auto; font-size: .84rem; white-space: pre-wrap;
         word-break: break-word; }
.warn-inline { background: #fff8e6; border: 1px solid #f0c36d; border-radius: 6px;
               padding: 8px 12px; }
.days { line-height: 2; }
"""


def render_html(model: dict) -> str:
    check = model["check"]
    agg = check["aggregate"]
    g6 = check["gate6"]
    g7 = check["gate7"]
    exit_code = model["exit_code"]

    passing_records = agg.get("passing_records")
    required_records = agg.get("required_records")
    records_text = f"{passing_records}/{required_records}"
    remaining_records = max(int(required_records or 0) - int(passing_records or 0), 0)
    remaining_pass_samples = math.ceil(remaining_records / 2) if remaining_records else 0
    unproven = model["comment_agg"].get("unproven") or []
    unproven_names = "、".join(f"<code>{_esc(n)}</code>" for n in unproven) or "无"

    notes_html = ""
    if check.get("notes"):
        notes_html = ('<p class="warn-inline"><strong>check_observation 提示：</strong>'
                      + "；".join(_esc(n) for n in check["notes"]) + "</p>")

    weekly_list = "、".join(f"<code>{_esc(n)}</code>" for n in model["weekly_names"]) or "无"
    sample_names = "、".join(f"<code>{_esc(r['name'])}</code>"
                           for r in model["sample_rows"] if r["detail"]) or "无"
    rows_count = len(model["gate_rows"])

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>OpsShield 证据回放 · 门禁 6/7</title>
<style>{STYLE}</style>
</head>
<body>
<header class="banner">
  <strong>{_esc(ANNOTATION)}</strong>
  <span><strong>数据截止日期：{_esc(model["cutoff_date"])}</strong>
  （最新已提交周报 <code>{_esc(model["latest_name"])}</code>）</span>
</header>
<main>
<h1>OpsShield 门禁 6/7 证据回放页</h1>
<p class="muted">本页只读已提交证据并由现有模块本地复算；不是实时监控，不触网抓取。
判定来自 <code>scripts/check_observation.py</code>，评论预览来自
<code>scripts/render_issue56_comment.py</code>。</p>

<h2>总览：为什么还是黄、离 24/30 还差什么</h2>
<div class="tiles">
  <div class="tile"><div class="muted">门禁 6（准入对照）</div>
    <div class="num">{_esc(g6)}</div>
    <div>PASS 样本 {agg.get("samples_passed")}/{agg.get("samples_total")}；
    对照记录 {records_text}；UNPROVEN {agg.get("samples_unproven")}</div></div>
  <div class="tile"><div class="muted">门禁 7（连续覆盖）</div>
    <div class="num">{_esc(g7)}</div>
    <div>覆盖 {len(agg.get("days") or [])}/{check_observation.REQUIRED_DAYS} 天；
    断档 {len(agg.get("gaps") or [])} 天</div></div>
  <div class="tile"><div class="muted">check_observation 退出码</div>
    <div class="num">{exit_code}</div>
    <div>非 0 不写绿、不伪装成功</div></div>
</div>
<p><strong>还差什么：</strong>门禁 6 还差 {remaining_records} 条对照记录
（按每个 PASS 样本计 2 条，约需再补 {remaining_pass_samples} 个 PASS 样本）；
UNPROVEN 样本 {len(unproven)} 个：{unproven_names}。门禁 7 还差
{max(check_observation.REQUIRED_DAYS - len(agg.get("days") or []), 0)} 天覆盖，
当前断档 {len(agg.get("gaps") or [])} 天。</p>
{notes_html}

<h2>门禁 6 · 逐样本 verdict 表（PASS / UNPROVEN）</h2>
{_render_samples_table(model)}

<h2>门禁 7 · 覆盖进度（{len(agg.get("days") or [])}/{check_observation.REQUIRED_DAYS}、断档）</h2>
{_render_gate7(model)}

<h2>最新周报 SLI（数据截止 {_esc(model["cutoff_date"])}）</h2>
{_render_latest_sli(model)}

<h2>#56 评论预览（render_issue56_comment.py 现场渲染）</h2>
<p class="muted">以下正文由 <code>scripts/render_issue56_comment.py</code> 从已提交 JSON 渲染，
与 #56 周报评论同源；本页只预览，不调用 <code>gh</code>、不写 issue。</p>
<pre class="md">{_esc(model["comment_md"])}</pre>

<h2>§4 两行缺口（production-gate.md）</h2>
{_render_section4_gap(model)}

<h2>数据源（只读）</h2>
<ul>
  <li>周报：{weekly_list}</li>
  <li>样本明细：{sample_names}</li>
  <li>门禁文档：<code>docs/ops/production-gate.md</code> §4（解析到 {rows_count} 行）</li>
  <li>复用模块：<code>scripts/check_observation.py</code>（并集聚合与判定）、
      <code>scripts/render_issue56_comment.py</code>（评论渲染）</li>
  <li>数据截止日期：<strong>{_esc(model["cutoff_date"])}</strong>；
      最新周报 SHA-256：<code>{_esc(model["sha256"])}</code></li>
</ul>
</main>
</body>
</html>
"""


# ---------------------------------------------------------------------------
# 本地只读服务（仅 127.0.0.1 + 随机路径 token）
# ---------------------------------------------------------------------------

def new_token() -> str:
    """每次启动生成新的随机路径 token。"""
    return secrets.token_urlsafe(24)


def _make_handler(html_doc: str, token: str) -> type[BaseHTTPRequestHandler]:
    allowed = {f"/{token}", f"/{token}/"}

    class ReplayHandler(BaseHTTPRequestHandler):
        server_version = "EvidenceReplay/1.0"
        sys_version = ""

        def _send(self, status: int, body: str, content_type: str,
                  head_only: bool = False) -> None:
            data = body.encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "no-referrer")
            if status == 200:
                self.send_header("Content-Security-Policy", CSP)
            self.end_headers()
            if not head_only:
                self.wfile.write(data)

        def do_GET(self) -> None:  # noqa: N802
            path = urlsplit(self.path).path
            if path in allowed:
                self._send(200, html_doc, "text/html; charset=utf-8")
            else:
                self._send(404, "404 not found\n", "text/plain; charset=utf-8")

        def do_HEAD(self) -> None:  # noqa: N802
            path = urlsplit(self.path).path
            if path in allowed:
                self._send(200, html_doc, "text/html; charset=utf-8", head_only=True)
            else:
                self._send(404, "404 not found\n", "text/plain; charset=utf-8", head_only=True)

        # 无 do_POST / do_PUT / do_DELETE：写方法交给标准库按未实现拒绝（501）。
        def log_message(self, format: str, *args) -> None:  # noqa: A002
            return

    return ReplayHandler


class ReplayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def create_server(html_doc: str, token: str | None = None, port: int = 0
                  ) -> tuple[ReplayHTTPServer, str]:
    """创建只绑 127.0.0.1 的只读服务；返回 (server, token)。"""
    token = token or new_token()
    server = ReplayHTTPServer((LOOPBACK, port), _make_handler(html_doc, token))
    if server.server_address[0] != LOOPBACK:
        server.server_close()
        raise EvidenceError(f"服务绑定地址不是 loopback：{server.server_address[0]!r}")
    return server, token


# ---------------------------------------------------------------------------
# --selfcheck
# ---------------------------------------------------------------------------

def _local_request(host: str, port: int, method: str, path: str) -> tuple[int, str]:
    conn = http.client.HTTPConnection(host, port, timeout=5)
    try:
        conn.request(method, path)
        resp = conn.getresponse()
        data = resp.read().decode("utf-8", errors="replace")
        return resp.status, data
    except (ConnectionAbortedError, ConnectionResetError, http.client.RemoteDisconnected) as exc:
        return 0, f"connection aborted: {exc}"
    finally:
        conn.close()


def selfcheck(docs_dir: Path = DEFAULT_DOCS_DIR) -> int:
    try:
        model = build_model(docs_dir)
    except EvidenceError as exc:
        print(f"FAIL selfcheck: {exc}", file=sys.stderr)
        return 1

    html_doc = render_html(model)
    check = model["check"]
    agg = check["aggregate"]
    errors: list[str] = []

    for token in ("已提交证据回放", "本地复算", "非实时抓取", ANNOTATION,
                  model["cutoff_date"], f"数据截止日期：{model['cutoff_date']}"):
        if token not in html_doc:
            errors.append(f"页面缺少标注/日期 token：{token}")

    for token in (
        str(check["gate6"]),
        str(check["gate7"]),
        f"{agg.get('passing_records')}/{agg.get('required_records')}",
        f"{len(agg.get('days') or [])}/{check_observation.REQUIRED_DAYS}",
        f"{agg.get('samples_passed')}/{agg.get('samples_total')}",
    ):
        if token not in html_doc:
            errors.append(f"页面缺少复算数值 token：{token}")

    lowered = html_doc.lower()
    for pattern in ("http://", "https://", "@import", "src=\"//", "src='//",
                    "href=\"http://", "href='http://", "<script"):
        if pattern in lowered:
            errors.append(f"页面不应含外部资源/脚本：{pattern}")
    for pattern in ("<form", "<button", "<input", "method=\"post\"", "method='post'"):
        if pattern in lowered:
            errors.append(f"页面不应含写控件：{pattern}")

    for row in model["sample_rows"]:
        if row["detail_note"]:
            errors.append(f"样本数据面不完整：{row['name']}：{row['detail_note']}")
    if not model["gate_rows"]:
        errors.append("production-gate.md §4 未解析到任何复核记录")
    if not any(r["gate"] == "6" for r in model["gate_rows"]) or \
            not any(r["gate"] == "7" for r in model["gate_rows"]):
        errors.append("production-gate.md §4 缺少门禁 6/7 记录")

    server, token = create_server(html_doc)
    try:
        host, port = server.server_address[0], server.server_address[1]
        if host != LOOPBACK:
            errors.append(f"服务未绑定 loopback：{host!r}")
        if len(token) < 16:
            errors.append(f"随机路径 token 过短：{len(token)}")
        if new_token() == token:
            errors.append("随机路径 token 疑似未随机化")

        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        status, body = _local_request(host, port, "GET", f"/{token}/")
        if status != 200 or ANNOTATION not in body:
            errors.append(f"token 路径未返回回放页：status={status}")
        status, _ = _local_request(host, port, "GET", "/")
        if status != 404:
            errors.append(f"根路径应 404，实际 {status}")
        wrong_token = ("A" if token[0] != "A" else "B") + token[1:]
        status, _ = _local_request(host, port, "GET", f"/{wrong_token}/")
        if status != 404:
            errors.append(f"错误 token 应 404，实际 {status}")
        status, _ = _local_request(host, port, "POST", f"/{token}/")
        if status not in (405, 501):
            errors.append(f"POST 写路径应被拒绝（405/501），实际 {status}")
    finally:
        server.shutdown()
        server.server_close()

    if errors:
        for err in errors:
            print(f"FAIL selfcheck: {err}", file=sys.stderr)
        return 1
    print(
        f"OK selfcheck: loopback={LOOPBACK} token=随机({len(token)} 字符) "
        f"数据截止={model['cutoff_date']} "
        f"门禁6={check['gate6']}({agg.get('passing_records')}/{agg.get('required_records')}) "
        f"门禁7={check['gate7']}({len(agg.get('days') or [])}/{check_observation.REQUIRED_DAYS}) "
        f"断档={len(agg.get('gaps') or [])} check_exit={model['exit_code']}"
    )
    return 0


# ---------------------------------------------------------------------------
# 入口
# ---------------------------------------------------------------------------

def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", line_buffering=True)
        except (AttributeError, ValueError, OSError):
            pass
    parser = argparse.ArgumentParser(
        description="OpsShield 证据回放页（已提交证据回放 / 本地复算，非实时抓取；纯只读）"
    )
    parser.add_argument("--dir", default=str(DEFAULT_DOCS_DIR),
                        help="证据目录（默认 docs/ops，只读）")
    parser.add_argument("--snapshot", nargs="?", const="-", default=None,
                        metavar="PATH",
                        help="输出自包含 HTML（省略 PATH 或 - 则写到 stdout）")
    parser.add_argument("--selfcheck", action="store_true",
                        help="校验数据面/标注/loopback，通过退出 0")
    parser.add_argument("--port", type=int, default=0,
                        help="监听端口（默认 0=系统分配，仅绑 127.0.0.1）")
    args = parser.parse_args(argv)

    docs_dir = Path(args.dir)
    if args.selfcheck:
        return selfcheck(docs_dir)

    try:
        model = build_model(docs_dir)
    except EvidenceError as exc:
        print(f"FAIL 证据回放页无法加载数据：{exc}", file=sys.stderr)
        return 1
    html_doc = render_html(model)

    if args.snapshot is not None:
        if args.snapshot == "-":
            sys.stdout.write(html_doc)
            return 0
        out_path = Path(args.snapshot)
        try:
            out_path.parent.mkdir(parents=True, exist_ok=True)
            out_path.write_text(html_doc, encoding="utf-8", newline="\n")
        except OSError as exc:
            print(f"FAIL 写入快照失败：{exc}", file=sys.stderr)
            return 3
        print(f"已写入自包含 HTML 快照：{out_path}（数据截止 {model['cutoff_date']}）")
        return 0

    try:
        server, token = create_server(html_doc, port=args.port)
    except (OSError, EvidenceError) as exc:
        print(f"FAIL 无法启动本地回放服务：{exc}", file=sys.stderr)
        return 1
    host, port = server.server_address[0], server.server_address[1]
    print(ANNOTATION)
    print(f"数据截止日期：{model['cutoff_date']}（最新已提交周报 {model['latest_name']}）")
    print(f"打开浏览器访问（一次性随机路径）：http://{host}:{port}/{token}/")
    print("仅绑定 127.0.0.1、只读、无写路径；Ctrl+C 停止。")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止。")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
