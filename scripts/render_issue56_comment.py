#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""渲染 #56 周报评论正文（只读 JSON、不触网、不写 issue）。

为什么存在：观察期的每周评论必须与已提交证据逐字同源。若由模型或人手算一次，
周报 JSON 与 issue 评论就会成为两份会漂移的真相源——本项目在门禁 1 上已经吃过
"看起来在跑、实际停摆"的亏。故评论只做一件事：读已提交的 `docs/ops/slo-weekly-*.json`
（以及同目录其它 `slo-*.json` 用于进度聚合），按 `gate6-7-30day-observation.md` §3.2
固定模板填数。

硬边界：
- 数字逐项来自 JSON；缺字段写"无数据/未记录"，不补 0、不估算、不硬编码；
- 只读文件、不调用 `gh`、不写 issue、不改 `production-gate.md`；
- 幂等标记 = `日期 + 文件名 + 文件 SHA-256 (+ commit SHA)`：同一份证据重跑得到逐字节
  相同的正文，贴评论方不会产生重复内容；
- 观察期的判定只在 JSON 的 verdict 上如实呈现：未达成就写未达成，绝不写绿。

用法：
    python scripts/render_issue56_comment.py --json docs/ops/slo-weekly-2026-12-15.json \
        --commit-sha <sha> --out /tmp/issue56-comment.md
    python scripts/render_issue56_comment.py --json docs/ops/slo-weekly-2026-12-15.json
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import re
import sys
from pathlib import Path

REPORT_ROOT = Path(__file__).resolve().parent.parent


def _finite(value):
    """非有限值（NaN/Inf）与 None 一律视为缺失：写"无数据"，不补 0、不猜。"""
    if value is None:
        return None
    try:
        num = float(value)
    except (TypeError, ValueError):
        return None
    return num if math.isfinite(num) else None


def _fmt(value, digits: int = 3, suffix: str = "") -> str:
    """与 offline/slo_report.py 保持同一显示口径：None/非有限写无数据，不补 0。"""
    num = _finite(value)
    if num is None:
        return "无数据"
    if digits == 0:
        return f"{int(round(num))}{suffix}"
    return f"{num:.{digits}f}{suffix}"


def load_reports(directory: Path) -> list[dict]:
    """读同目录已提交的 `slo-*.json`（排除 archive 子目录）。坏文件明确报错。"""
    reports: list[dict] = []
    for path in sorted(directory.glob("slo-*.json")):
        try:
            reports.append(json.loads(path.read_text(encoding="utf-8")))
        except (OSError, json.JSONDecodeError) as exc:
            raise ValueError(f"{path.name}: 读取失败：{exc}") from exc
    return reports


def aggregate(reports: list[dict]) -> dict:
    """与 scripts/check_observation.py 同口径求并集：日期并集、样本按文件名去重。"""
    days: set[str] = set()
    samples: dict[str, dict] = {}
    for report in reports:
        coverage = report.get("coverage") or {}
        days.update(str(d) for d in coverage.get("covered") or [])
        for sample in report.get("samples") or []:
            name = str(sample.get("file") or "")
            if name:
                samples[name] = sample
    passed = sorted(n for n, s in samples.items() if s.get("verdict") == "PASS")
    failed = sorted(n for n, s in samples.items() if s.get("verdict") == "FAIL")
    unproven = sorted(n for n, s in samples.items()
                      if s.get("verdict") not in ("PASS", "FAIL"))
    return {
        "days": sorted(days),
        "samples": samples,
        "passed": passed,
        "failed": failed,
        "unproven": unproven,
        "passing_records": len(passed) * 2,
    }


def _required(reports: list[dict], container: str, key: str):
    vals = []
    for report in reports:
        block = report.get(container) or {}
        val = block.get(key)
        if isinstance(val, (int, float)) and _finite(val) is not None:
            vals.append(int(val))
    return max(vals) if vals else None


def _availability(total, failed):
    total_f, failed_f = _finite(total), _finite(failed)
    if total_f is None or failed_f is None:
        return None
    if total_f <= 0:
        return None
    return 1 - failed_f / total_f


def _week_number(reports: list[dict], current: dict) -> int | None:
    current_end = str((current.get("window") or {}).get("end") or "")
    ends = sorted({str((r.get("window") or {}).get("end"))
                   for r in reports if r.get("kind") == "weekly"
                   and (r.get("window") or {}).get("end")})
    if current_end and current_end in ends:
        return ends.index(current_end) + 1
    if current_end and ends:
        return len(ends) + 1
    return None


def _sample_label(name: str) -> str:
    match = re.search(r"-(r\d+-c\d+)\.json$", name)
    if match:
        return match.group(1)
    match = re.search(r"-(c\d+)\.json$", name)
    return match.group(1) if match else name


def _gaps(days: list[str]) -> list[str]:
    from datetime import date, timedelta
    if len(days) < 2:
        return []
    try:
        parsed = [date.fromisoformat(d) for d in days]
    except ValueError:
        return []
    missing: list[str] = []
    for a, b in zip(parsed, parsed[1:]):
        cur = a + timedelta(days=1)
        while cur < b:
            missing.append(cur.isoformat())
            cur += timedelta(days=1)
    return missing


def effective_verdicts(reports: list[dict], agg: dict) -> tuple[str, str]:
    """与 scripts/check_observation.py 同口径的聚合判定（只从 JSON 数字现算）。

    必须算聚合而非只看当前周报：若旧周报里有 FAIL 样本，聚合器退 1，
    评论就不能因为本周周报恰好没 FAIL 而写"绿"。
    """
    required_records = _required(reports, "gate6", "required_records")
    if agg["failed"]:
        g6 = "RED"
    elif required_records is not None and agg["passing_records"] >= required_records:
        g6 = "GREEN"
    else:
        g6 = "INCOMPLETE"
    retention = None
    for report in reports:
        val = (report.get("coverage") or {}).get("retention_days")
        if isinstance(val, (int, float)) and _finite(val) is not None:
            retention = max(retention or 0, float(val))
    required_days = _required(reports, "gate7", "required_days")
    if retention is not None and required_days is not None and retention < required_days:
        g7 = "RED"
    elif _gaps(agg["days"]):
        g7 = "RED"
    elif required_days is not None and len(agg["days"]) >= required_days:
        g7 = "GREEN"
    else:
        g7 = "INCOMPLETE"
    return g6, g7


def _verdict_cn(verdict, check_exit=None) -> str:
    if check_exit is not None and check_exit != 0:
        return f"check_observation 退出码 {check_exit}（非 0：不写绿）"
    return {"GREEN": "GREEN（绿）", "INCOMPLETE": "INCOMPLETE（未达成）",
            "RED": "RED（红）"}.get(str(verdict), str(verdict) if verdict is not None else "无数据")


def render_comment(report: dict, reports: list[dict], json_name: str,
                   sha256: str, commit_sha: str = "", check_exit: int | None = None) -> str:
    window = report.get("window") or {}
    start = window.get("start")
    end = window.get("end")
    days = window.get("days")
    sli = report.get("sli") or {}
    coverage = report.get("coverage") or {}
    gate6 = report.get("gate6") or {}
    gate7 = report.get("gate7") or {}
    agg = aggregate(reports)
    eff_g6, eff_g7 = effective_verdicts(reports, agg)

    total = sli.get("requests_total")
    failed = sli.get("requests_failed")
    rejected = sli.get("admission_rejected")
    ttft_p50 = sli.get("ttft_p50")
    ttft_p95 = sli.get("ttft_p95")
    ttft_p99 = sli.get("ttft_p99")
    req_p95 = sli.get("req_p95")
    req_p99 = sli.get("req_p99")
    degradation_max = sli.get("degradation_max")
    availability = _availability(total, failed)

    week = _week_number(reports, report)
    week_label = f"Week {week}" if week is not None else "Week 未知"
    retention = coverage.get("retention_days")
    retention_text = _fmt(retention, 0, "d") if retention is not None else "无数据"

    if availability is None:
        availability_text = "无数据"
        availability_verdict = "无数据"
    else:
        availability_text = f"{availability * 100:.2f}%"
        availability_verdict = "达标" if availability >= 0.995 else "未达标"

    failed_num = _finite(failed)
    if failed_num is None:
        failed_verdict = "无数据"
    elif failed_num == 0:
        failed_verdict = "=0 达标"
    else:
        failed_verdict = "未达标（有失败请求）"

    p95 = _finite(ttft_p95)
    if p95 is None:
        ttft_boundary = "无数据（无法判定是否 > 3s）"
        ttft_verdict = "无数据"
    else:
        if p95 > 3.0:
            ttft_boundary = f"{_fmt(ttft_p95)} s > 3s → 越线，记边界项/事件（不改 SLO 判据）"
            ttft_verdict = ">3s 越线，记边界项/事件"
        else:
            ttft_boundary = f"{_fmt(ttft_p95)} s ≤ 3s → 未越线（仍记作边界项观测）"
            ttft_verdict = "≤3s 未越线（边界项观测）"

    commit_text = commit_sha or "未提供（--commit-sha）"
    marker = (f"<!-- opspilot:issue56-weekly date={end or 'unknown'} "
              f"file={json_name} sha256={sha256} commit={commit_sha or 'none'} -->")

    lines: list[str] = []
    add = lines.append
    add(marker)
    add("")
    add(f"## 门禁 6/7 观察周报 · {week_label}（{start} ~ {end}）")
    add("")
    add(f"**窗口**：{days} 天；部署 commit：{commit_text}；后端：live(dashscope)；"
        f"Prometheus 保留期：{retention_text}")
    add("")
    add("| 指标 | 本周 | 累计（Day 0 起） | SLO/判据 | 结论 |")
    add("|---|---|---|---|---|")
    add(f"| 请求总数 | {_fmt(total, 0)} | 未在 JSON 中记录 | — | — |")
    add(f"| 5xx / 连接错误 | {_fmt(failed, 0)} | 未在 JSON 中记录 | =0 | {failed_verdict} |")
    add(f"| 429（准入拒绝） | {_fmt(rejected, 0)} | 未在 JSON 中记录 | 有背压、非故障 | "
        f"{'受控背压' if _finite(rejected) is not None else '无数据'} |")
    add(f"| 可用性（剔除 429） | {availability_text} | 未在 JSON 中记录 | ≥ 99.5% | "
        f"{availability_verdict} |")
    add(f"| TTFT P50 / P95 / P99 | {_fmt(ttft_p50)} / {_fmt(ttft_p95)} / {_fmt(ttft_p99)} s | "
        f"未在 JSON 中记录 | P95 < 3s | {ttft_verdict} |")
    add(f"| 请求耗时 P95 / P99 | {_fmt(req_p95)} / {_fmt(req_p99)} s | 未在 JSON 中记录 | 观测项 | — |")
    add(f"| 降级档位时长（L1/L2） | 未在 JSON 中记录时长；峰值 degradation_max="
        f"{_fmt(degradation_max, 0)} | 未在 JSON 中记录 | 事件驱动 | — |")
    add("| 缓存命中率（L1/L2） | 未在 JSON 中记录 | 未在 JSON 中记录 | 观测项 | — |")
    add("| 错误预算燃烧（1h/6h） | 未在 JSON 中记录 | 未在 JSON 中记录 | 无持续 >阈值 | — |")
    add("| 备份最近成功时间 / age | 未在 JSON 中记录 | 未在 JSON 中记录 | < 26h | — |")
    add("| 告警送达（次数/场景） | 未在 JSON 中记录 | 未在 JSON 中记录 | 真实到人 | — |")
    add("| 审计链校验 | 未在 JSON 中记录 | 未在 JSON 中记录 | PASS | — |")
    add("")
    add("### 准入对照（本周 3 组，逐组填）")
    add("")
    add(f"> Q2 双轮口径：c4/c8/c20 各跑两轮，共 {len(report.get('samples') or [])} 个样本；"
        "逐样本判定与理由来自周报 JSON，旧样本不追溯改写。")
    add("")
    add("| 组 | 并发 | 加载租户 ok/429/5xx | Retry-After 存在 | 对照租户 ok/429 | 对照租户降级档 | 判定 |")
    add("|---|---|---|---|---|---|---|")
    samples = report.get("samples") or []
    if samples:
        for sample in samples:
            name = str(sample.get("file") or "")
            add(f"| {_sample_label(name)} | {sample.get('concurrency', '—')} | "
                "未记录（见样本 JSON） | 未记录（见样本 JSON） | 未记录（见样本 JSON） | "
                f"未记录（见样本 JSON） | {sample.get('verdict', '—')} |")
    else:
        add("| — | — | — | — | — | — | 窗口内无样本 |")
    add("")
    for sample in samples:
        reasons = sample.get("reasons") or []
        if reasons:
            add(f"- `{sample.get('file')}`：{'；'.join(str(r) for r in reasons)}")
    if samples:
        add("")
    add("判定规则：加载租户必须出现 429（否则削峰无效）；5xx 必须为 0；对照租户必须 200 且降级档为 L0；"
        "`aiops_admission_rejected_total` 必须增长（与 429 数一致）；in-flight 不得超过全局 permits。")
    add("")
    add("### 事件与处置（有则填，无则写\"无\"）")
    add("")
    add("| 日期 | 症状 | 定层（入口/状态/上游/客户端） | 影响面 | 处置 | 留痕 |")
    add("|---|---|---|---|---|---|")
    add("| 无 | — | — | — | — | — |")
    add("")
    add(f"- TTFT P95 边界项（> 3s 记事件 / 边界项）：{ttft_boundary}")
    add("")
    add("### 本周结论")
    add("")
    add(f"- 本周期判定（来自周报 JSON，不手改）：门禁 6 {_verdict_cn(eff_g6, check_exit)} / "
        f"门禁 7 {_verdict_cn(eff_g7, check_exit)}")
    if check_exit is not None:
        if check_exit != 0:
            check_text = "（非 0：不伪装成功、不写绿）"
        elif eff_g6 == "GREEN" and eff_g7 == "GREEN":
            check_text = "（两条门禁 GREEN）"
        else:
            check_text = "（JSON 聚合判定未达 GREEN，以 JSON 判定为准）"
        add(f"- `check_observation.py` 退出码：{check_exit}{check_text}")
    required_records = _required(reports, "gate6", "required_records")
    records_text = (f"{agg['passing_records']}/{required_records}"
                    if required_records is not None else f"{agg['passing_records']}/未知")
    bad_parts = []
    if agg["failed"]:
        bad_parts.append("FAIL：" + "、".join(f"`{n}`" for n in agg["failed"]))
    else:
        bad_parts.append("无 FAIL 样本")
    if agg["unproven"]:
        bad_parts.append(f"UNPROVEN {len(agg['unproven'])} 个（"
                         + "、".join(f"`{n}`" for n in agg["unproven"]) + "）")
    add(f"- 门禁 6 进度：{records_text} 条对照样本；未通过项：{'；'.join(bad_parts)}")
    required_days = _required(reports, "gate7", "required_days")
    days_text = (f"{len(agg['days'])}/{required_days}" if required_days is not None
                 else f"{len(agg['days'])}/未知")
    monthly_present = any(r.get("kind") == "monthly" for r in reports)
    add(f"- 门禁 7 进度：连续 {days_text} 天；月报素材是否齐："
        f"{'已产出（同目录存在 slo-monthly-*.json）' if monthly_present else '未产出（缺 slo-monthly-*.json）'}")
    add(f"- TTFT P95 边界项：{ttft_boundary}")
    add("- 下周动作（≤3 条）：")
    add("  - 按 Q2 继续每周双轮 c4/c8/c20 补样，不加 c12 默认档；")
    add("  - 仅按已提交 JSON 与 `check_observation.py` 退出码记录进度，不改判据、不改判旧证据；")
    add("  - 样本/断档不足时保持 #56 OPEN，不自行重排 Day 0、不冒充关单。")
    add("")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="从已提交 slo-*.json 渲染 #56 周报评论正文（只读，不触网）")
    ap.add_argument("--json", dest="json_path", required=True, help="slo-weekly-*.json 路径")
    ap.add_argument("--out", help="输出正文路径（省略则打印到 stdout）")
    ap.add_argument("--commit-sha", default="", help="证据提交的 commit SHA（写入模板与幂等标记）")
    ap.add_argument("--check-exit", type=int, default=None,
                    help="check_observation.py 的退出码；非 0 时正文不得写绿")
    args = ap.parse_args(argv)

    report_path = Path(args.json_path)
    try:
        raw = report_path.read_bytes()
        report = json.loads(raw.decode("utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"无法读取周报 JSON：{exc}", file=sys.stderr)
        return 2
    if report.get("kind") != "weekly":
        print(f"只渲染周报（kind=weekly）；实际 kind={report.get('kind')!r}", file=sys.stderr)
        return 2
    try:
        reports = load_reports(report_path.parent)
    except ValueError as exc:
        print(f"同目录 slo-*.json 读取失败：{exc}", file=sys.stderr)
        return 2
    # 确保当前报告在列表中（避免调用方给入未落盘的路径时聚合缺当前样本）
    if all((r.get("window") or {}).get("end") != (report.get("window") or {}).get("end")
           or r.get("kind") != "weekly" for r in reports):
        reports.append(report)

    sha256 = hashlib.sha256(raw).hexdigest()
    text = render_comment(report, reports, report_path.name, sha256, args.commit_sha,
                          args.check_exit)
    if args.out:
        out_path = Path(args.out)
        try:
            out_path.parent.mkdir(parents=True, exist_ok=True)
            out_path.write_text(text, encoding="utf-8", newline="\n")
        except OSError as exc:
            print(f"写入评论正文失败：{exc}", file=sys.stderr)
            return 3
        print(f"已渲染 #56 周报评论正文：{out_path}")
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
