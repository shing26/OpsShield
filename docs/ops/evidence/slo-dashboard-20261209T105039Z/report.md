# SLO 看板证据卡

- 生成时间：2026-12-09T10:51:18Z
- git HEAD：`fd53d6b0f2297cd3676398cfbf66a3e82e3215c2`
- 结果：**PASS**

> live 段是真实读数；scenario 段是判据级控制（fake Prometheus），不是生产数据。不得把 fake 的绿色当作 live 绿色。

| 场景 | 数据源 | status | coverage | availability.sli | latency.sli | slo_met | label |
|---|---|---|---|---|---|---|---|
| live | real gateway + real prometheus | partial | 0.515 | 1.000000 | — | — / — | live |
| ok | fake prometheus | ok | 1.000 | 0.999000 | 0.980000 | true / true | ok |
| partial | fake prometheus | partial | 0.518 | 1.000000 | 0.980000 | — / — | partial |
| no_data | fake prometheus | no_data | — | — | — | — / — | no_data |
| latency_unsupported | fake prometheus | partial | 1.000 | 0.999000 | — | true / — | latency_unsupported |
| alerts_unavailable | fake prometheus | ok | 1.000 | 0.999000 | 0.980000 | true / true | alerts_unavailable |
| unavailable | closed port | unavailable | — | — | — | — / — | unavailable |

## 断言

- PASS `live/live` prometheus_ready
- PASS `live/live` no_token_401 — HTTP 401
- PASS `live/live` login
- PASS `live/live` prometheus_queried_by_gateway — delta=14.0
- PASS `live/live` http_200 — HTTP 200
- PASS `live/live` json_body
- PASS `live/live` schema
- PASS `live/live` scope_deployment
- PASS `live/live` tenant_null
- PASS `live/live` status_enum — partial
- PASS `live/live` two_slos
- PASS `live/live` coverage_window_7d
- PASS `live/live` slo_window_30d
- PASS `live/live` alerts_three
- PASS `live/live` no_nan_infinity
- PASS `live/live` coverage_failed_nulls_both
- PASS `live/live` live_not_unavailable
- PASS `live/live` availability.sli_recompute — api=1.0 prom=1.0
- PASS `live/live` availability.numerator_recompute — api=0.0 prom=0.0
- PASS `live/live` availability.denominator_recompute — api=122.00089143491795 prom=122.00089143491795
- PASS `live/live` availability.burn_5m_recompute — api=None prom=None
- PASS `live/live` availability.burn_1h_recompute — api=None prom=None
- PASS `live/live` availability.burn_6h_recompute — api=None prom=None
- PASS `live/live` latency_ttft.sli_recompute — api=None prom=None
- PASS `live/live` latency_ttft.numerator_recompute — api=0.0 prom=0.0
- PASS `live/live` latency_ttft.denominator_recompute — api=0.0 prom=0.0
- PASS `live/live` latency_ttft.burn_5m_recompute — api=None prom=None
- PASS `live/live` latency_ttft.burn_1h_recompute — api=None prom=None
- PASS `live/live` latency_ttft.burn_6h_recompute — api=None prom=None
- PASS `live/live` coverage.recompute — api=0.5154538441758807 prom=0.5154538441758807
- PASS `live/live` no_secret_leak
- PASS `scenarios/ok` http_200 — HTTP 200
- PASS `scenarios/ok` json_body
- PASS `scenarios/ok` schema — 1
- PASS `scenarios/ok` scope — deployment/None
- PASS `scenarios/ok` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/ok` coverage_window_7d — 7d
- PASS `scenarios/ok` slo_window_30d — ['30d', '30d']
- PASS `scenarios/ok` alerts_three — 3
- PASS `scenarios/ok` no_nan_infinity
- PASS `scenarios/ok` status_ok — ok
- PASS `scenarios/ok` coverage_passed — True
- PASS `scenarios/ok` avail_sli_0_999 — 0.999
- PASS `scenarios/ok` lat_sli_0_98 — 0.98
- PASS `scenarios/ok` both_met — True/True
- PASS `scenarios/partial` http_200 — HTTP 200
- PASS `scenarios/partial` json_body
- PASS `scenarios/partial` schema — 1
- PASS `scenarios/partial` scope — deployment/None
- PASS `scenarios/partial` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/partial` coverage_window_7d — 7d
- PASS `scenarios/partial` slo_window_30d — ['30d', '30d']
- PASS `scenarios/partial` alerts_three — 3
- PASS `scenarios/partial` no_nan_infinity
- PASS `scenarios/partial` status_partial — partial
- PASS `scenarios/partial` coverage_below_gate — False
- PASS `scenarios/partial` avail_sli_still_visible — 1.0
- PASS `scenarios/partial` both_met_null — None/None
- PASS `scenarios/partial` reason_coverage — ['coverage_below_gate']
- PASS `scenarios/no_data` http_200 — HTTP 200
- PASS `scenarios/no_data` json_body
- PASS `scenarios/no_data` schema — 1
- PASS `scenarios/no_data` scope — deployment/None
- PASS `scenarios/no_data` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/no_data` coverage_window_7d — 7d
- PASS `scenarios/no_data` slo_window_30d — ['30d', '30d']
- PASS `scenarios/no_data` alerts_three — 3
- PASS `scenarios/no_data` no_nan_infinity
- PASS `scenarios/no_data` status_no_data — no_data
- PASS `scenarios/no_data` coverage_unknown — None
- PASS `scenarios/no_data` sli_null — None/None
- PASS `scenarios/no_data` met_null
- PASS `scenarios/latency_unsupported` http_200 — HTTP 200
- PASS `scenarios/latency_unsupported` json_body
- PASS `scenarios/latency_unsupported` schema — 1
- PASS `scenarios/latency_unsupported` scope — deployment/None
- PASS `scenarios/latency_unsupported` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/latency_unsupported` coverage_window_7d — 7d
- PASS `scenarios/latency_unsupported` slo_window_30d — ['30d', '30d']
- PASS `scenarios/latency_unsupported` alerts_three — 3
- PASS `scenarios/latency_unsupported` no_nan_infinity
- PASS `scenarios/latency_unsupported` top_partial — partial
- PASS `scenarios/latency_unsupported` lat_unsupported — unsupported/None
- PASS `scenarios/latency_unsupported` lat_reason — latency_bucket_missing
- PASS `scenarios/latency_unsupported` lat_met_null — None
- PASS `scenarios/latency_unsupported` avail_still_judged — True
- PASS `scenarios/alerts_unavailable` http_200 — HTTP 200
- PASS `scenarios/alerts_unavailable` json_body
- PASS `scenarios/alerts_unavailable` schema — 1
- PASS `scenarios/alerts_unavailable` scope — deployment/None
- PASS `scenarios/alerts_unavailable` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/alerts_unavailable` coverage_window_7d — 7d
- PASS `scenarios/alerts_unavailable` slo_window_30d — ['30d', '30d']
- PASS `scenarios/alerts_unavailable` alerts_three — 3
- PASS `scenarios/alerts_unavailable` no_nan_infinity
- PASS `scenarios/alerts_unavailable` status_ok — ok
- PASS `scenarios/alerts_unavailable` alerts_status_unavailable — unavailable
- PASS `scenarios/alerts_unavailable` alerts_inactive_placeholder
- PASS `scenarios/alerts_unavailable` slo_body_unchanged — True/True
- PASS `scenarios/alerts_unavailable` reason_alerts — ['alerts_unavailable']
- PASS `scenarios/unavailable` http_200 — HTTP 200
- PASS `scenarios/unavailable` json_body
- PASS `scenarios/unavailable` schema — 1
- PASS `scenarios/unavailable` scope — deployment/None
- PASS `scenarios/unavailable` two_slos — ['availability', 'latency_ttft']
- PASS `scenarios/unavailable` coverage_window_7d — 7d
- PASS `scenarios/unavailable` slo_window_30d — ['30d', '30d']
- PASS `scenarios/unavailable` alerts_three — 3
- PASS `scenarios/unavailable` no_nan_infinity
- PASS `scenarios/unavailable` status_unavailable — unavailable
- PASS `scenarios/unavailable` sli_null
- PASS `scenarios/unavailable` met_null
- PASS `scenarios/unavailable` alerts_unavailable
