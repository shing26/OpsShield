"""采样脚本的抓取体解析：门禁 6 的 metrics_delta 全靠这一步，算错就整份证据失真。

为什么单独锁：`aiops_requests_failed_total` 按 `reason` 打标签，抓取体里是多条序列。
只取最后一条会把其它 reason 桶漏掉——"5xx=0"是门禁 6 的硬判据，这一漏就是假绿。
"""
from __future__ import annotations

import sys
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent.parent / "scripts"
sys.path.insert(0, str(SCRIPTS))

import live_concurrency as lc  # noqa: E402

SCRAPE = """\
# HELP aiops_requests_total 总请求
# TYPE aiops_requests_total counter
aiops_requests_total 80.0
# HELP aiops_requests_failed_total 失败请求
# TYPE aiops_requests_failed_total counter
aiops_requests_failed_total{reason="RuntimeException"} 2.0
aiops_requests_failed_total{reason="unknown"} 1.0
aiops_requests_failed_total_created{reason="unknown"} 1.7e9
# TYPE aiops_degradation_state gauge
aiops_degradation_state 1.0
aiops_degradation_state 0.0
aiops_unrelated_metric 42.0
"""


def test_labeled_counters_are_summed_not_overwritten():
    m = lc.parse_metrics(SCRAPE)
    assert m["aiops_requests_failed_total"] == 3.0, "两个 reason 桶必须相加（2+1）"


def test_unlabeled_counter_is_read_as_is():
    assert lc.parse_metrics(SCRAPE)["aiops_requests_total"] == 80.0


def test_gauge_takes_the_last_sample_not_the_sum():
    assert lc.parse_metrics(SCRAPE)["aiops_degradation_state"] == 0.0


def test_created_series_and_unrelated_metrics_are_ignored():
    m = lc.parse_metrics(SCRAPE)
    assert "aiops_requests_failed_total_created" not in m
    assert "aiops_unrelated_metric" not in m


def test_missing_series_stays_absent():
    m = lc.parse_metrics("aiops_requests_total 1.0\n")
    assert "aiops_requests_failed_total" not in m, "没抓到就是没有，不补 0"


def test_malformed_line_does_not_crash_and_later_value_wins():
    m = lc.parse_metrics(
        "aiops_llm_calls_total{reason=\"x\"} not-a-number\n"
        "aiops_llm_calls_total{reason=\"y\"} 4.0\n")
    assert m["aiops_llm_calls_total"] == 4.0


# ---- B28-SLO-OBS：traffic_source 机器标记与 TTFT _count 增量 ---------------------

def test_ttft_count_counters_are_summed_and_buckets_ignored():
    scrape = """\
# TYPE aiops_ttft_seconds_count counter
aiops_ttft_seconds_count{code="200"} 1.0
aiops_ttft_seconds_count{code="200"} 1.0
aiops_ttft_seconds_count_created 1.7e9
# TYPE aiops_ttft_slo_seconds_count counter
aiops_ttft_slo_seconds_count 4.0
aiops_ttft_slo_seconds_bucket{le="3.0"} 3.0
aiops_ttft_slo_seconds_sum 1.2
"""
    m = lc.parse_metrics(scrape)
    assert m["aiops_ttft_seconds_count"] == 2.0
    assert m["aiops_ttft_slo_seconds_count"] == 4.0
    assert "aiops_ttft_seconds_bucket" not in m
    assert "aiops_ttft_slo_seconds_bucket" not in m
    assert "aiops_ttft_seconds_count_created" not in m


def test_main_writes_traffic_source_and_refuses_overwrite(tmp_path, monkeypatch):
    import contextlib
    import io
    import json

    monkeypatch.setattr(lc, "login", lambda user: "tok")
    snapshot_values = {
        "aiops_requests_total": 10.0,
        "aiops_requests_failed_total": 0.0,
        "aiops_admission_rejected_total": 0.0,
        "aiops_llm_calls_total": 2.0,
        "aiops_llm_rate_limited_total": 0.0,
        "aiops_ttft_seconds_count": 5.0,
        "aiops_ttft_slo_seconds_count": 4.0,
        "aiops_degradation_state": 0.0,
    }
    monkeypatch.setattr(lc, "snapshot", lambda: dict(snapshot_values))
    out = tmp_path / "live-concurrency-2026-12-18-c1.json"
    monkeypatch.setattr(sys, "argv", ["live_concurrency.py", "--seconds", "0",
                                      "--concurrency", "1", "--out", str(out)])
    with contextlib.redirect_stdout(io.StringIO()):
        lc.main()
    data = json.loads(out.read_text(encoding="utf-8"))
    assert data["traffic_source"] == "live_concurrency"
    assert data["schema"] == 2
    for key in ("started_at", "elapsed_s", "load_user", "load_tenant", "control_user",
                "control_tenant", "concurrency", "seconds", "load", "control", "metrics",
                "metrics_before", "metrics_delta", "degradation", "raw"):
        assert key in data, f"旧字段缺失：{key}"
    assert data["metrics_delta"]["aiops_requests_total"] == 0.0
    assert data["metrics_delta"]["aiops_llm_calls_total"] == 0.0
    assert data["metrics_delta"]["aiops_ttft_seconds_count"] == 0.0
    assert data["metrics_delta"]["aiops_ttft_slo_seconds_count"] == 0.0
    before = out.read_bytes()
    with contextlib.redirect_stdout(io.StringIO()):
        try:
            lc.main()
        except SystemExit as exc:
            assert "产物已存在" in str(exc)
        else:
            raise AssertionError("同名产物必须拒绝覆盖（默认不传 --force）")
    assert out.read_bytes() == before
