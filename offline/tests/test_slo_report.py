"""门禁 6/7 报表生成器的不变式：读不到就写"无数据"、证明不了就写 UNPROVEN、判定不掺水。

为什么这些测试必须存在：
- 这份报表最终会被抄进门禁复核记录。它一旦把"没抓到"渲染成 0、把旧格式样本当成通过，
  门禁就会被一份看起来很专业的表格骗过——那比没有报表更糟。
- 连续性证据是按周固化的，窗口/UTC/文件名必须可复现，否则第 30 天对不上账。
"""
from __future__ import annotations

import contextlib
import io
import json
import sys
from datetime import date, datetime, timezone
from pathlib import Path

OFFLINE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(OFFLINE))

import slo_report as sr  # noqa: E402


class FakeProm:
    def __init__(self, retention=30.0, values=None, fail=False):
        self.retention = retention
        self.values = values or {}
        self.fail = fail
        self.exprs = []

    def retention_days(self):
        if self.fail:
            raise sr.PrometheusError("boom")
        return self.retention

    def query(self, expr, at):
        self.exprs.append(expr)
        if self.fail:
            raise sr.PrometheusError("boom")
        for key, value in self.values.items():
            if key in expr:
                return value
        return None


def sample(**over) -> dict:
    row = {
        "schema": 2, "concurrency": 20, "started_at": "2026-11-02T10:00:00+0800",
        "load": {"total": 80, "ok": 4, "rejected_429": 76, "other": 0,
                 "retry_after_ok": 76, "retry_after_missing": 0},
        "control": {"total": 5, "ok": 5, "rejected_429": 0, "other": 0},
        "degradation": {"state": 0.0, "level": "L0"},
    }
    row.update(over)
    return row


def write_sample(tmp: Path, name: str, data: dict) -> Path:
    p = tmp / name
    p.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    return p


# ---- 保留期与窗口 ---------------------------------------------------------------

def test_parse_retention_units():
    assert sr.parse_retention("30d") == 30.0
    assert sr.parse_retention("720h") == 30.0
    assert sr.parse_retention("2w") == 14.0
    assert sr.parse_retention("nonsense") is None, "解析不了就返回 None，不猜默认 15d"


def test_weekly_window_is_seven_days_inclusive():
    start, end, days = sr.window_for("weekly", date(2026, 11, 9), None)
    assert (start, end, days) == (date(2026, 11, 3), date(2026, 11, 9), 7)


def test_monthly_window_is_the_calendar_month_with_december_rollover():
    assert sr.window_for("monthly", date(2026, 11, 5), None) == (
        date(2026, 11, 1), date(2026, 11, 30), 30)
    assert sr.window_for("monthly", date(2026, 12, 31), "2026-12") == (
        date(2026, 12, 1), date(2026, 12, 31), 31)


# ---- Prometheus 读取 ------------------------------------------------------------

def test_missing_series_is_none_not_zero():
    client = sr.PromClient("http://x", opener=lambda url, timeout=10: _Resp(
        {"status": "success", "data": {"resultType": "vector", "result": []}}))
    assert client.query("up", sr._window_end(date(2026, 11, 1))) is None, \
        "没有序列 ≠ 0：报表必须显示'无数据'，否则门禁会把没接线当成零故障"


def test_error_status_raises():
    client = sr.PromClient("http://x", opener=lambda url, timeout=10: _Resp(
        {"status": "error", "error": "bad_data"}))
    try:
        client.query("up", sr._window_end(date(2026, 11, 1)))
    except sr.PrometheusError as exc:
        assert "status" in str(exc)
    else:
        raise AssertionError("Prometheus 返回 error 必须抛，不能静默当空")


def test_non_vector_result_is_rejected():
    client = sr.PromClient("http://x", opener=lambda url, timeout=10: _Resp(
        {"status": "success", "data": {"resultType": "matrix", "result": []}}))
    try:
        client.query("up", sr._window_end(date(2026, 11, 1)))
    except sr.PrometheusError:
        pass
    else:
        raise AssertionError("matrix 形状说明查询写错了，应当报错而不是猜")


def test_collect_sli_keeps_none_and_warns():
    client = FakeProm(values={"aiops_requests_total": 100.0})
    sli, warnings = sr.collect_sli(client, date(2026, 11, 3), date(2026, 11, 9), 7)
    assert sli["requests_total"] == 100.0
    assert sli["ttft_p95"] is None
    assert warnings == [], "空向量不是错误：只有查询失败才进 warnings"


def test_coverage_below_threshold_counts_as_missing():
    client = FakeProm(values={"sum_over_time": 10.0})
    covered, missing, notes = sr.scrape_coverage(client, date(2026, 11, 1), date(2026, 11, 2))
    assert covered == [] and len(missing) == 2
    assert any("10 个 up=1 抓取点" in n for n in notes), "要说明为什么判缺失，而不是静默"


def test_coverage_ignores_scrape_points_where_target_is_down():
    # 2026-11-16 实测形态：Prometheus 每 15s 都在抓（一天 5760 个点），但应用已死（up=0）。
    # 旧口径 count_over_time 会把这种日子判成"覆盖"——这正是本次口径修订要消除的假绿。
    client = FakeProm(values={"sum_over_time": 100.0, "count_over_time": 5760.0})
    covered, missing, notes = sr.scrape_coverage(client, date(2026, 11, 10), date(2026, 11, 10))
    assert covered == [] and missing == ["2026-11-10"]
    assert any("100 个 up=1 抓取点" in n for n in notes)


def test_coverage_threshold_boundary_is_inclusive():
    ok = FakeProm(values={"sum_over_time": float(sr.MIN_SCRAPES_PER_DAY)})
    assert sr.scrape_coverage(ok, date(2026, 11, 1), date(2026, 11, 1))[0] == ["2026-11-01"]
    low = FakeProm(values={"sum_over_time": float(sr.MIN_SCRAPES_PER_DAY - 1)})
    assert sr.scrape_coverage(low, date(2026, 11, 1), date(2026, 11, 1))[1] == ["2026-11-01"]


def test_coverage_query_counts_only_up_samples():
    client = FakeProm(values={"sum_over_time": 0.0})
    sr.scrape_coverage(client, date(2026, 11, 1), date(2026, 11, 1))
    assert client.exprs and all("sum_over_time(up" in e for e in client.exprs)
    assert not any("count_over_time(up" in e for e in client.exprs), \
        "up=0 的抓取点不得计入覆盖：那会把停机日算成覆盖日"


# ---- 单样本判定 -----------------------------------------------------------------

def test_healthy_sample_passes():
    assert sr.judge_sample(sample()) == ("PASS", [])


def test_sample_without_429_is_unproven_not_pass():
    # 2026-11-05 live 实测：c4 并发数在许可之内，0×429 是预期，不是违规。
    # 判 FAIL 会让按周固定跑的低并发档永久打红门禁——那是在惩罚按文档办事的人。
    verdict, reasons = sr.judge_sample(sample(load={
        "total": 80, "ok": 80, "rejected_429": 0, "other": 0,
        "retry_after_ok": 0, "retry_after_missing": 0}, concurrency=4))
    assert verdict == "UNPROVEN" and "未触发削峰" in reasons[0]


def test_no_429_with_other_hard_violations_still_fails():
    # UNPROVEN 只兜"证据不够"，不掩盖真违规：5xx 与对照租户被连带仍判 FAIL。
    verdict, reasons = sr.judge_sample(sample(load={
        "total": 80, "ok": 78, "rejected_429": 0, "other": 2,
        "retry_after_ok": 0, "retry_after_missing": 0}, concurrency=4))
    assert verdict == "FAIL" and "非 200/429" in reasons[0]


def test_load_5xx_fails():
    verdict, reasons = sr.judge_sample(sample(load={
        "total": 80, "ok": 4, "rejected_429": 75, "other": 1,
        "retry_after_ok": 75, "retry_after_missing": 0}))
    assert verdict == "FAIL" and "非 200/429" in reasons[0]


def test_control_tenant_must_be_all_200():
    verdict, reasons = sr.judge_sample(sample(control={"total": 5, "ok": 4, "rejected_429": 1, "other": 0}))
    assert verdict == "FAIL" and "对照租户" in reasons[0]


def test_missing_retry_after_fails_schema2():
    verdict, reasons = sr.judge_sample(sample(load={
        "total": 80, "ok": 4, "rejected_429": 76, "other": 0,
        "retry_after_ok": 70, "retry_after_missing": 6}))
    assert verdict == "FAIL" and "缺 Retry-After" in reasons[0]


def test_degradation_above_l0_fails():
    verdict, reasons = sr.judge_sample(sample(degradation={"state": 1.0, "level": "L1"}))
    assert verdict == "FAIL" and "L1" in reasons[0]


def test_schema1_sample_is_unproven_not_pass():
    data = sample(schema=1)
    data.pop("degradation")
    verdict, reasons = sr.judge_sample(data)
    assert verdict == "UNPROVEN" and "schema 1" in reasons[0], \
        "旧样本缺字段：没有证据不等于合规，也不等于违规"


def test_missing_degradation_field_is_unproven():
    data = sample()
    data.pop("degradation")
    verdict, _ = sr.judge_sample(data)
    assert verdict == "UNPROVEN"


# ---- 门禁聚合 -------------------------------------------------------------------

def test_gate6_counts_two_records_per_sample():
    samples = [{"verdict": "PASS"}, {"verdict": "PASS"}, {"verdict": "UNPROVEN"}]
    g6 = sr.gate6(samples)
    assert g6["passing_records"] == 4 and g6["records"] == 6
    assert g6["verdict"] == "INCOMPLETE"


def test_gate6_green_at_twenty_four_records():
    assert sr.gate6([{"verdict": "PASS"}] * 12)["verdict"] == "GREEN"


def test_gate7_needs_both_thirty_days_and_thirty_day_retention():
    covered = [f"2026-11-{d:02d}" for d in range(1, 31)]
    assert sr.gate7(covered, [], 30.0)["verdict"] == "GREEN"
    assert sr.gate7(covered, [], 15.0)["verdict"] == "INCOMPLETE", "保留期不够，连续 30 天站不住"
    assert sr.gate7(covered[:7], [covered[7]], 30.0)["verdict"] == "INCOMPLETE"


# ---- 样本读取与渲染 -------------------------------------------------------------

def test_load_samples_filters_by_window_and_reads_filename_date(tmp_path):
    write_sample(tmp_path, "live-concurrency-2026-11-02-c20.json", sample())
    old = sample(started_at="2026-10-01T10:00:00+0800")
    write_sample(tmp_path, "live-concurrency-2026-10-01-c20.json", old)
    rows = sr.load_samples(tmp_path, date(2026, 11, 1), date(2026, 11, 7))
    assert [r["file"] for r in rows] == ["live-concurrency-2026-11-02-c20.json"]


def test_load_samples_marks_unreadable_file_invalid(tmp_path):
    (tmp_path / "live-concurrency-2026-11-02-c20.json").write_text("{oops", encoding="utf-8")
    rows = sr.load_samples(tmp_path, date(2026, 11, 1), date(2026, 11, 7))
    assert rows[0]["verdict"] == "INVALID"


def _payload(samples=None, covered=7, retention=30.0):
    return {
        "schema": 1, "kind": "weekly",
        "window": {"start": "2026-11-03", "end": "2026-11-09", "days": 7},
        "prometheus": {"url": "http://127.0.0.1:9090", "job": "opspilot"},
        "coverage": {"covered": [f"2026-11-{d:02d}" for d in range(3, 3 + covered)],
                     "missing": [], "notes": [], "retention_days": retention,
                     "min_scrapes_per_day": 240},
        "sli": {"requests_total": 1000.0, "requests_failed": 0.0, "admission_rejected": 600.0,
                "ttft_p50": 1.0, "ttft_p95": 2.0, "ttft_p99": 2.5,
                "req_p95": 3.0, "req_p99": 4.0, "degradation_max": 0.0, "inflight_max": 32.0},
        "samples": samples or [], "gate6": sr.gate6(samples or []),
        "gate7": sr.gate7([f"2026-11-{d:02d}" for d in range(3, 3 + covered)], [], retention),
    }


def test_render_states_missing_data_instead_of_zero():
    payload = _payload()
    payload["sli"]["ttft_p95"] = None
    text = sr.render(payload, "weekly")
    assert "无数据" in text


def test_render_weekly_has_the_three_sections():
    text = sr.render(_payload(), "weekly")
    assert "# 门禁 6/7 观察周报" in text
    assert "## 2. 抓取连续性" in text and "## 3. 门禁 6" in text and "## 4. 门禁 7" in text


def test_render_monthly_uses_month_title():
    payload = _payload(covered=30)
    payload["window"] = {"start": "2026-11-01", "end": "2026-11-30", "days": 30}
    assert sr.render(payload, "monthly").startswith("# SLO 月报 · 2026-11")


# ---- 末日防呆 -------------------------------------------------------------------

def _payload_of(args, now, monkeypatch, client, tmp_path):
    monkeypatch.setattr(sr, "_now_utc", lambda: now)
    code, text = _run(args + ["--stdout", "--json", "--samples-dir", str(tmp_path)],
                      monkeypatch, client)
    assert code == 0, text
    return json.loads(text)


def test_incomplete_end_day_is_clamped_to_last_complete_day(tmp_path, monkeypatch):
    # 请求末日 11-16 而此刻 UTC 才 11-16T02:00Z：11-16 未满 24h，Prometheus 会把它钳到"现在"，
    # 写进周报的数字几小时内就翻——只能判到 11-15。
    payload = _payload_of(["--end", "2026-11-16"], datetime(2026, 11, 16, 2, 0, tzinfo=timezone.utc),
                          monkeypatch, FakeProm(values={"sum_over_time": 5760.0}), tmp_path)
    assert payload["window"]["end"] == "2026-11-15"
    assert payload["window"]["requested_end"] == "2026-11-16"
    assert payload["window"]["start"] == "2026-11-09" and payload["window"]["days"] == 7, \
        "裁到已完结日之后仍须是完整 7 天窗，不能变成 6 天"
    assert any("末日未完结" in n for n in payload["coverage"]["notes"])


def test_complete_end_day_is_judged_as_requested(tmp_path, monkeypatch):
    payload = _payload_of(["--end", "2026-11-15"], datetime(2026, 11, 16, 0, 5, tzinfo=timezone.utc),
                          monkeypatch, FakeProm(values={"sum_over_time": 5760.0}), tmp_path)
    assert payload["window"]["end"] == payload["window"]["requested_end"] == "2026-11-15"
    assert not any("末日未完结" in n for n in payload["coverage"]["notes"]), \
        "已完结的末日不得被裁剪或标注"


# ---- main ----------------------------------------------------------------------

def _run(args, monkeypatch, client):
    monkeypatch.setattr(sr, "PromClient", lambda url: client)
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        code = sr.main(args)
    return code, buf.getvalue()


def test_main_stdout_writes_no_files(tmp_path, monkeypatch):
    out = tmp_path / "out"
    code, text = _run(["--end", "2026-11-09", "--out", str(out), "--stdout",
                       "--samples-dir", str(tmp_path)], monkeypatch,
                      FakeProm(values={"aiops_requests_total": 10.0, "sum_over_time": 5760.0}))
    assert code == 0 and "门禁 6/7 观察周报" in text
    assert not out.exists(), "--stdout 只打印，不在磁盘留报表"


def test_main_writes_deterministic_names(tmp_path, monkeypatch):
    code, _ = _run(["--end", "2026-11-09", "--out", str(tmp_path), "--samples-dir", str(tmp_path)],
                   monkeypatch,
                   FakeProm(values={"aiops_requests_total": 10.0, "sum_over_time": 5760.0}))
    assert code == 0
    assert (tmp_path / "slo-weekly-2026-11-09.md").exists()
    assert (tmp_path / "slo-weekly-2026-11-09.json").exists()
    raw = (tmp_path / "slo-weekly-2026-11-09.md").read_bytes()
    assert b"\r\n" not in raw, "统一 LF：跨平台 diff 才不会整文件翻新"


def test_main_exits_2_when_prometheus_is_unreachable(tmp_path, monkeypatch):
    code, _ = _run(["--end", "2026-11-09", "--out", str(tmp_path)], monkeypatch, FakeProm(fail=True))
    assert code == 2 and not list(tmp_path.glob("slo-*.md"))


class _Resp:
    """最小 HTTP 响应替身：`PromClient._get` 只用 read() 与上下文管理器。"""

    def __init__(self, payload):
        self._body = json.dumps(payload).encode("utf-8")

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


# ---- B28-SLO-OBS：TTFT 诊断列 / 精确 3.0s 桶 / NaN 防护 -------------------------

class BucketProm(FakeProm):
    """在 FakeProm 基础上支持 query_series（桶增量分布）。"""

    def __init__(self, buckets=None, **kw):
        super().__init__(**kw)
        self.buckets = buckets or []
        self.series_exprs = []

    def query_series(self, expr, at):
        self.series_exprs.append(expr)
        if self.fail:
            raise sr.PrometheusError("boom")
        return self.buckets


def test_sli_queries_include_b28_diagnostic_queries_without_changing_legacy():
    exprs = {key: expr for key, expr, _ in sr.SLI_QUERIES}
    assert exprs["ttft_p50"] == "histogram_quantile(0.50, sum(rate(aiops_ttft_seconds_bucket[{w}])) by (le))"
    assert exprs["ttft_p95"] == "histogram_quantile(0.95, sum(rate(aiops_ttft_seconds_bucket[{w}])) by (le))"
    assert exprs["ttft_p99"] == "histogram_quantile(0.99, sum(rate(aiops_ttft_seconds_bucket[{w}])) by (le))"
    assert exprs["ttft_samples"] == "sum(increase(aiops_ttft_seconds_count[{w}]))"
    assert exprs["ttft_slo_count"] == "sum(increase(aiops_ttft_slo_seconds_count[{w}]))"
    assert exprs["ttft_slo_le_3s_count"] == 'sum(increase(aiops_ttft_slo_seconds_bucket{le="3.0"}[{w}]))'
    assert exprs["llm_calls"] == "sum(increase(aiops_llm_calls_total[{w}]))"
    assert sr.TTFT_MIN_SAMPLES == 1000


def test_collect_sli_single_bucket_range_and_slo_ratio():
    buckets = [
        ({"le": "0.5"}, 0.0),
        ({"le": "3.579139411"}, 0.0),
        ({"le": "3.937053352"}, 2.0),
        ({"le": "+Inf"}, 2.0),
    ]
    client = BucketProm(
        buckets=buckets,
        values={
            "aiops_ttft_seconds_count": 2.0,
            "aiops_ttft_slo_seconds_count": 4.0,
            "aiops_ttft_slo_seconds_bucket": 3.0,
            "aiops_llm_calls_total": 5.0,
        })
    sli, warnings = sr.collect_sli(client, date(2026, 12, 9), date(2026, 12, 15), 7)
    assert warnings == []
    assert sli["ttft_samples"] == 2.0
    assert sli["ttft_bucket_lower"] == 3.579139411
    assert sli["ttft_bucket_upper"] == 3.937053352
    assert sli["ttft_single_bucket"] is True
    assert sli["ttft_slo_count"] == 4.0
    assert sli["ttft_slo_le_3s_count"] == 3.0
    assert sli["ttft_slo_le_3s_ratio"] == 0.75
    assert "样本不足，仅作诊断" in sli["ttft_sample_note"]
    assert sli["llm_calls"] == 5.0
    assert any("sum by (le)" in e and "aiops_ttft_seconds_bucket" in e for e in client.series_exprs)
    # 旧三键仍在且由旧查询求得（无对应值时 None，不补 0）
    assert sli["ttft_p50"] is None and sli["ttft_p95"] is None and sli["ttft_p99"] is None


def test_collect_sli_multi_bucket_is_not_marked_single():
    buckets = [
        ({"le": "0.5"}, 0.0),
        ({"le": "1.0"}, 1.0),
        ({"le": "2.0"}, 1.0),
        ({"le": "3.0"}, 4.0),
        ({"le": "+Inf"}, 4.0),
    ]
    lower, upper, single = sr.infer_bucket_range(buckets)
    assert (lower, upper, single) == (0.5, 3.0, False)
    first_bucket = [({"le": "1.0"}, 2.0), ({"le": "+Inf"}, 2.0)]
    assert sr.infer_bucket_range(first_bucket) == (None, 1.0, True)


def test_tTFT_sample_threshold_boundary_999_is_insufficient_1000_is_ok():
    sli_999, _ = sr.collect_sli(FakeProm(values={"aiops_ttft_seconds_count": 999.0}),
                                date(2026, 12, 9), date(2026, 12, 15), 7)
    assert "样本不足，仅作诊断" in sli_999["ttft_sample_note"]
    sli_1000, _ = sr.collect_sli(FakeProm(values={"aiops_ttft_seconds_count": 1000.0}),
                                 date(2026, 12, 9), date(2026, 12, 15), 7)
    assert "样本不足" not in sli_1000["ttft_sample_note"]
    assert "样本量达标" in sli_1000["ttft_sample_note"]


def test_slo_count_zero_or_bucket_missing_is_null_not_zero():
    zero, _ = sr.collect_sli(
        FakeProm(values={"aiops_ttft_slo_seconds_count": 0.0, "aiops_ttft_slo_seconds_bucket": 0.0}),
        date(2026, 12, 9), date(2026, 12, 15), 7)
    assert zero["ttft_slo_count"] == 0.0
    assert zero["ttft_slo_le_3s_ratio"] is None
    missing_bucket, _ = sr.collect_sli(
        FakeProm(values={"aiops_ttft_slo_seconds_count": 5.0}),
        date(2026, 12, 9), date(2026, 12, 15), 7)
    assert missing_bucket["ttft_slo_count"] == 5.0
    assert missing_bucket["ttft_slo_le_3s_count"] is None
    assert missing_bucket["ttft_slo_le_3s_ratio"] is None
    text = sr.render(_payload_with_sli(missing_bucket), "weekly")
    assert "口径不可用" in text
    assert "2.863" not in text, "禁止回退旧直方图的近似 3.0s 桶"


def _payload_with_sli(sli: dict) -> dict:
    payload = _payload()
    payload["sli"] = sli
    return payload


def test_non_finite_values_become_none_and_warn():
    client = FakeProm(values={"aiops_ttft_seconds_bucket": float("nan"),
                              "aiops_requests_total": float("inf")})
    sli, warnings = sr.collect_sli(client, date(2026, 12, 9), date(2026, 12, 15), 7)
    assert sli["ttft_p50"] is None and sli["ttft_p95"] is None and sli["ttft_p99"] is None
    assert sli["requests_total"] is None
    assert any("requests_total" in w and "非有限值" in w for w in warnings)


def test_fmt_maps_nan_and_inf_to_no_data():
    assert sr._fmt(float("nan")) == "无数据"
    assert sr._fmt(float("inf")) == "无数据"
    assert sr._fmt(None) == "无数据"
    assert sr._fmt(1.2345, 2) == "1.23"
    assert sr._fmt(2.0, 0) == "2"


def test_render_diagnostic_rows_single_bucket_and_legacy_ttft_line_verbatim():
    payload = _payload()
    payload["sli"].update({
        "ttft_samples": 2.0,
        "ttft_bucket_lower": 3.579139411,
        "ttft_bucket_upper": 3.937053352,
        "ttft_single_bucket": True,
        "ttft_sample_note": "样本不足，仅作诊断（N=2 < 1000）",
        "ttft_slo_count": 2.0,
        "ttft_slo_le_3s_count": 2.0,
        "ttft_slo_le_3s_ratio": 1.0,
    })
    text = sr.render(payload, "weekly")
    assert "| TTFT P50 / P95 / P99 | 1.000 / 2.000 / 2.500 s | P95 < 3s |" in text
    assert "N=2" in text and "样本不足，仅作诊断" in text
    assert "(3.579, 3.937]（单桶插值）" in text
    assert "100.00%（n=2）" in text
    assert "诊断/参考，非 30d 看板 SLI" in text
    assert "TTFT 观测口径说明（机器生成，非判据）" in text
    assert "不是 30d 看板 SLI" in text
    assert "2026-12-09" in text
    assert "le" in text and "< 3s" in text


def test_render_old_payload_without_diagnostic_keys_uses_no_data():
    text = sr.render(_payload(), "weekly")
    assert "| TTFT P50 / P95 / P99 | 1.000 / 2.000 / 2.500 s | P95 < 3s |" in text
    assert "TTFT 诊断：观测数 / 桶区间 | N=无数据；无数据；桶区间：无数据" in text
    assert "TTFT 诊断：≤3.0s 占比（窗口内） | 无数据" in text


def test_render_payload_with_nan_renders_no_data_not_nan():
    payload = _payload()
    payload["sli"]["ttft_p50"] = float("nan")
    payload["sli"]["ttft_p95"] = float("inf")
    payload["sli"]["ttft_samples"] = float("nan")
    text = sr.render(payload, "weekly")
    assert "nan" not in text.lower()
    assert "无数据" in text


def test_main_json_output_is_standard_json_without_nan_token(tmp_path, monkeypatch):
    values = {
        "aiops_requests_total": 10.0,
        "aiops_ttft_seconds_bucket": float("nan"),
        "sum_over_time": 5760.0,
    }
    code, text = _run(["--end", "2026-11-09", "--stdout", "--json",
                       "--samples-dir", str(tmp_path)], monkeypatch, FakeProm(values=values))
    assert code == 0
    assert "NaN" not in text and "Infinity" not in text
    payload = json.loads(text)
    assert payload["schema"] == 1
    sli = payload["sli"]
    assert sli["ttft_p50"] is None and sli["ttft_p95"] is None and sli["ttft_p99"] is None
    assert "ttft_samples" in sli and sli["ttft_samples"] is None
    assert sli["ttft_slo_le_3s_ratio"] is None
    assert sli["ttft_bucket_lower"] is None and sli["ttft_bucket_upper"] is None


def test_load_samples_tolerates_new_optional_fields_without_changing_verdict(tmp_path):
    new = sample(started_at="2026-11-05T10:00:00+0800", traffic_source="live_concurrency",
                 metrics_delta={"aiops_llm_calls_total": 2.0, "aiops_ttft_seconds_count": 2.0})
    write_sample(tmp_path, "live-concurrency-2026-11-05-c20.json", new)
    old = sample(started_at="2026-11-06T10:00:00+0800")
    write_sample(tmp_path, "live-concurrency-2026-11-06-c20.json", old)
    rows = sr.load_samples(tmp_path, date(2026, 11, 3), date(2026, 11, 9))
    assert [r["verdict"] for r in rows] == ["PASS", "PASS"]
    assert rows[0]["traffic_source"] == "live_concurrency"
    assert rows[0]["llm_calls_delta"] == 2.0
    assert rows[1]["traffic_source"] is None
    assert rows[1]["llm_calls_delta"] is None
    assert sr.judge_sample(new) == ("PASS", [])


def test_report_side_ttft_attribution_uses_sample_metrics_and_traffic_source(tmp_path, monkeypatch):
    write_sample(tmp_path, "live-concurrency-2026-11-05-c20.json",
                 sample(started_at="2026-11-05T10:00:00+0800", traffic_source="live_concurrency",
                        metrics_delta={"aiops_llm_calls_total": 2.0}))
    write_sample(tmp_path, "live-concurrency-2026-11-06-c20.json",
                 sample(started_at="2026-11-06T10:00:00+0800"))
    values = {"aiops_llm_calls_total": 3.0, "sum_over_time": 5760.0}
    code, text = _run(["--end", "2026-11-09", "--stdout", "--json",
                       "--samples-dir", str(tmp_path)], monkeypatch, FakeProm(values=values))
    assert code == 0
    sli = json.loads(text)["sli"]
    assert sli["llm_calls"] == 3.0
    assert sli["ttft_sample_llm_calls"] == 2.0
    assert sli["ttft_sample_sources"] == ["live_concurrency", "未记录"]
    assert "aiops_llm_calls_total" in sli["ttft_source_note"]
    rendered = sr.render(json.loads(text), "weekly")
    assert "TTFT 来源归因（解释性）" in rendered
