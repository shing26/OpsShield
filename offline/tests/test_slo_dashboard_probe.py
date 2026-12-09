# -*- coding: utf-8 -*-
r"""`offline/slo_dashboard_probe.py` 的回归锁。

这份探针是 AC9 的唯一证据生产器。它有两类静默失效路径，两类都不会报错：

  1. **判据恒真**：`scenario_checks` 被改成只看 HTTP 200，于是 partial/no_data/unavailable
     全部「通过」——这正是本项目对空转门闩的前科类型。故每个场景都配一条**反例**：
     把 partial 的 `slo_met` 改成 true、把 no_data 的 `sli` 填成 0，判据必须红。
  2. **复算退化成自证**：`recompute_checks` 不再查 Prometheus、直接拿 API 的值当期望，
     容差 1e-6 就变成恒真。故用注入的 `scalar` 显式给「正确值 / 错误值」两种回答，
     锁住它能分辨 1e-6 的差。

另锁两件安全/口径事：fake Prometheus 只回答探针会发的那几条 PromQL（避免它悄悄变成
Prometheus 模拟器）；报告里不得出现口令或 Authorization。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

OFFLINE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(OFFLINE))
import slo_dashboard_probe as probe  # noqa: E402


# ────────────────────────────── 构造响应形状 ──────────────────────────────

def _alerts():
    return [
        {"name": "OpsPilotSloFastBurn", "state": "inactive", "active_at": None,
         "value": None, "severity": "critical"},
        {"name": "OpsPilotSloSlowBurn", "state": "inactive", "active_at": None,
         "value": None, "severity": "warning"},
        {"name": "OpsPilotDown", "state": "inactive", "active_at": None,
         "value": None, "severity": "critical"},
    ]


def _slo(sid, sli, met, status="ok", reason=None, target=0.995, burn=None,
         queries=None, numerator=1.0, denominator=1000.0):
    return {
        "id": sid, "title": sid, "target": target, "window": "30d",
        "sli": sli, "sli_unit": "ratio", "formula": "x",
        "numerator": {"name": "n", "value": numerator, "query": sid + "_num"},
        "denominator": {"name": "d", "value": denominator, "query": sid + "_den"},
        "error_budget": {"total": 1 - target, "consumed": None, "remaining": None,
                         "remaining_ratio": None},
        "burn": burn or {"5m": None, "1h": None, "6h": None, "30d": None},
        "samples": {"total": denominator}, "confidence": "low",
        "slo_met": met, "status": status, "reason": reason,
        "queries": queries or {w: "%s_%s" % (sid, w) for w in ("5m", "1h", "6h", "30d")},
    }


def _doc(status, ratio, passed, avail, lat, alerts_status="ok", reasons=()):
    return {
        "schema": 1, "scope": "deployment", "tenant": None,
        "window": {"start": "2026-11-09T00:00:00Z", "end": "2026-12-09T00:00:00Z",
                   "duration": "30d", "timezone": "UTC"},
        "evaluated_at": "2026-12-09T00:00:00Z",
        "source": {"kind": "prometheus", "url": "http://127.0.0.1:9090",
                   "job": "opspilot", "query_count": 19, "query_latency_ms": 3},
        "status": status, "reasons": list(reasons),
        "coverage": {"window": "7d", "scrape_ratio": ratio, "up_samples": None,
                     "total_samples": None, "last_scrape_at": None, "gate": 0.995,
                     "passed": passed,
                     "queries": {"up": "cov_up", "total": "cov_total",
                                 "last_scrape": "cov_last"}},
        "slos": [avail, lat],
        "diagnostics": {"http_5xx_ratio": None, "query": "diag"},
        "alerts_status": alerts_status, "alerts": _alerts(),
        "links": {"prometheus_alerts": "http://127.0.0.1:9090/alerts",
                  "runbook": "docs/ops/slo-dashboard.md"},
    }


def _ok_doc():
    return _doc("ok", 1.0, True,
                _slo("availability", 0.999, True),
                _slo("latency_ttft", 0.98, True, target=0.95))


def _partial_doc():
    return _doc("partial", 0.518, False,
                _slo("availability", 1.0, None, status="partial"),
                _slo("latency_ttft", 0.98, None, status="partial", target=0.95),
                reasons=["coverage_below_gate"])


def _no_data_doc():
    return _doc("no_data", None, None,
                _slo("availability", None, None, status="no_data", reason="no_samples"),
                _slo("latency_ttft", None, None, status="no_data", reason="no_samples",
                     target=0.95))


def _lat_unsupported_doc():
    return _doc("partial", 1.0, True,
                _slo("availability", 0.999, True),
                _slo("latency_ttft", None, None, status="unsupported",
                     reason="latency_bucket_missing", target=0.95))


def _alerts_unavailable_doc():
    return _doc("ok", 1.0, True,
                _slo("availability", 0.999, True),
                _slo("latency_ttft", 0.98, True, target=0.95),
                alerts_status="unavailable", reasons=["alerts_unavailable"])


def _unavailable_doc():
    return _doc("unavailable", None, None,
                _slo("availability", None, None, status="no_data"),
                _slo("latency_ttft", None, None, status="no_data", target=0.95),
                alerts_status="unavailable", reasons=["prometheus_unreachable"])


def _ids(checks):
    return {c["id"]: c["ok"] for c in checks}


# ────────────────────────────── 场景判据的极性 ──────────────────────────────

@pytest.mark.parametrize("name,doc", [
    ("ok", _ok_doc()),
    ("partial", _partial_doc()),
    ("no_data", _no_data_doc()),
    ("latency_unsupported", _lat_unsupported_doc()),
    ("alerts_unavailable", _alerts_unavailable_doc()),
    ("unavailable", _unavailable_doc()),
])
def test_each_scenario_document_passes_its_own_checks(name, doc):
    checks = probe.scenario_checks(name, 200, doc)
    assert probe._all_ok(checks), [c for c in checks if not c["ok"]]


def test_partial_cannot_be_green():
    """partial 时任一 slo_met=true 都是假绿：判据必须红。"""
    doc = _partial_doc()
    doc["slos"][0]["slo_met"] = True
    checks = probe.scenario_checks("partial", 200, doc)
    assert not probe._all_ok(checks)
    assert _ids(checks)["both_met_null"] is False


def test_no_data_cannot_be_zero_filled():
    doc = _no_data_doc()
    doc["slos"][0]["sli"] = 0.0
    checks = probe.scenario_checks("no_data", 200, doc)
    assert _ids(checks)["sli_null"] is False


def test_unavailable_cannot_carry_old_numbers():
    doc = _unavailable_doc()
    doc["slos"][1]["sli"] = 0.98
    checks = probe.scenario_checks("unavailable", 200, doc)
    assert _ids(checks)["sli_null"] is False


def test_unsupported_latency_must_not_fall_back():
    doc = _lat_unsupported_doc()
    doc["slos"][1]["sli"] = 0.98           # 用旧直方图 2.863s 近似得到的假值
    checks = probe.scenario_checks("latency_unsupported", 200, doc)
    assert _ids(checks)["lat_unsupported"] is False


def test_alerts_unavailable_must_not_turn_into_ok_facts():
    doc = _alerts_unavailable_doc()
    doc["alerts_status"] = "ok"
    checks = probe.scenario_checks("alerts_unavailable", 200, doc)
    assert _ids(checks)["alerts_status_unavailable"] is False


def test_non_200_and_non_json_are_failures():
    assert not probe._all_ok(probe.scenario_checks("ok", 500, None))
    assert not probe._all_ok(probe.scenario_checks("ok", 200, None))


# ────────────────────────────── 独立复算的极性 ──────────────────────────────

def _recompute_doc():
    avail = _slo("availability", 0.999, True, target=0.995,
                 burn={"5m": 0.2, "1h": 0.2, "6h": 0.2, "30d": 0.2},
                 numerator=1.0, denominator=1000.0)
    lat = _slo("latency_ttft", 0.98, True, target=0.95,
               burn={"5m": 0.4, "1h": 0.4, "6h": 0.4, "30d": 0.4},
               numerator=980.0, denominator=1000.0)
    return _doc("ok", 1.0, True, avail, lat)


def _truth():
    return {
        "availability_30d": 0.999, "availability_num": 1.0, "availability_den": 1000.0,
        "availability_5m": 0.999, "availability_1h": 0.999, "availability_6h": 0.999,
        "latency_ttft_30d": 0.98, "latency_ttft_num": 980.0, "latency_ttft_den": 1000.0,
        "latency_ttft_5m": 0.98, "latency_ttft_1h": 0.98, "latency_ttft_6h": 0.98,
        "cov_up": 6048.0, "cov_total": 6048.0, "cov_last": 1.0,
    }


def _scalar_from(mapping):
    return lambda q, at: mapping.get(q)


def test_recompute_matches_independent_prometheus_values():
    checks = probe.recompute_checks(_recompute_doc(), _scalar_from(_truth()))
    assert probe._all_ok(checks), [c for c in checks if not c["ok"]]


def test_recompute_detects_a_1e_6_drift():
    truth = _truth()
    truth["availability_30d"] = 0.999 + 5e-6       # 超出 1e-6 容差
    checks = probe.recompute_checks(_recompute_doc(), _scalar_from(truth))
    assert _ids(checks)["availability.sli_recompute"] is False


def test_recompute_detects_burn_drift():
    truth = _truth()
    truth["availability_5m"] = 0.99                # burn 应为 2.0，不是 0.2
    checks = probe.recompute_checks(_recompute_doc(), _scalar_from(truth))
    assert _ids(checks)["availability.burn_5m_recompute"] is False


def test_recompute_fails_when_query_raises():
    def boom(q, at):
        raise RuntimeError("prometheus down")
    checks = probe.recompute_checks(_recompute_doc(), boom)
    assert not probe._all_ok(checks)
    assert any("查询失败" in c["detail"] for c in checks)


# ────────────────────────────── live 结构判据 ──────────────────────────────

def test_live_unavailable_is_never_a_pass():
    checks = probe.live_structure_checks(200, _unavailable_doc())
    assert _ids(checks)["live_not_unavailable"] is False


def test_live_coverage_failure_must_null_both():
    doc = _partial_doc()
    doc["slos"][1]["slo_met"] = True
    checks = probe.live_structure_checks(200, doc)
    assert _ids(checks)["coverage_failed_nulls_both"] is False


# ────────────────────────────── fake Prometheus 只回答已知形状 ──────────────────────────────

def test_fake_prometheus_answers_known_queries_only():
    fake = probe.FakePrometheus()
    try:
        fake.state.mode = "ok"
        assert probe._prom_scalar(fake.url, "sum(increase(aiops_requests_failed_total[30d]))",
                                  "2026-12-09T00:00:00Z") == 1.0
        assert probe._prom_scalar(fake.url, "sum(increase(aiops_requests_total[30d]))",
                                  "2026-12-09T00:00:00Z") == 1000.0
        assert probe._prom_scalar(
            fake.url, 'sum(increase(aiops_ttft_slo_seconds_bucket{le="3.0"}[30d]))',
            "2026-12-09T00:00:00Z") == 980.0
        assert probe._prom_scalar(
            fake.url, "sum(sum_over_time(up{job=\"opspilot\"}[7d]))",
            "2026-12-09T00:00:00Z") == 6048.0

        fake.state.mode = "no_data"
        assert probe._prom_scalar(fake.url, "sum(increase(aiops_requests_total[30d]))",
                                  "2026-12-09T00:00:00Z") is None

        fake.state.mode = "latency_unsupported"
        assert probe._prom_scalar(
            fake.url, 'sum(increase(aiops_ttft_slo_seconds_bucket{le="3.0"}[30d]))',
            "2026-12-09T00:00:00Z") is None
        assert probe._prom_scalar(
            fake.url, "sum(increase(aiops_ttft_slo_seconds_count[30d]))",
            "2026-12-09T00:00:00Z") == 1000.0
    finally:
        fake.stop()


def test_query_request_counter_parses_metrics_exposition():
    text = "\n".join([
        '# HELP prometheus_http_requests_total Counter of HTTP requests.',
        'prometheus_http_requests_total{code="200",handler="/api/v1/query"} 75',
        'prometheus_http_requests_total{code="500",handler="/api/v1/query"} 2',
        'prometheus_http_requests_total{code="200",handler="/api/v1/alerts"} 9',
        'prometheus_http_requests_total{code="200",handler="/metrics"} 4',
    ])
    assert probe._sum_query_requests(text) == 77.0
    assert probe._sum_query_requests("") == 0.0


def test_stopped_fake_prometheus_is_unreachable():
    fake = probe.FakePrometheus()
    url = fake.url
    fake.stop()
    with pytest.raises(Exception):
        probe._prom_scalar(url, "up", "2026-12-09T00:00:00Z")


# ────────────────────────────── 报告脱敏 ──────────────────────────────

def test_report_does_not_leak_password_or_authorization():
    password = "pw-should-never-appear"
    report = probe.build_report(None, [], {"gateway": "http://127.0.0.1:8081"})
    assert not probe._contains_secret(report, password)
    assert "Authorization" not in json.dumps(report)

    leaked = json.loads(json.dumps(report))
    leaked["live"] = {"note": password}
    assert probe._contains_secret(leaked, password)


def test_report_result_is_fail_when_any_assertion_fails():
    bad = {"name": "partial", "label": "criterion-control", "source": "fake",
           "http_status": 200, "document": _partial_doc(),
           "checks": probe.scenario_checks("partial", 200, _partial_doc()), "ok": True}
    report = probe.build_report(None, [bad], {})
    assert report["result"] == "PASS"
    bad["checks"][0]["ok"] = False
    report = probe.build_report(None, [bad], {})
    assert report["result"] == "FAIL"


def test_write_report_produces_three_artifacts(tmp_path):
    report = probe.build_report(None, [], {})
    probe.write_report(report, tmp_path)
    for name in ("report.json", "report.md", "summary.txt"):
        assert (tmp_path / name).exists(), name
    assert json.loads((tmp_path / "report.json").read_text(encoding="utf-8"))["schema"] == 1
