"""AC8 v2 判定器的回归锁（`offline/eval/ac8_gate.py`）。

为什么每条判据都要有 PASS/FAIL 双向用例：AC8 是合并门，判定器一旦"恒绿"，
合并门就变成橡皮图章——本项目已有两次同类事故的记账（见 provenance.py 模块注释）。
所以 (a)–(e) 每条都造一对最小夹具：该红的必须红、该绿的必须绿；再加上输入自洽性
（manifest 摘要、因子、同日、跨日）与日期边界（180/181、垃圾 reviewed_at）。

全部在 tmp_path 里造合成 golden/语料/明细，不触网、不读仓库真实语料。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent.parent / "eval"))
import ac8_gate as gate  # noqa: E402

RUN_DAY = "2026-12-05"
OFF_AT = "2026-12-05T10:00:00Z"
ON_AT = "2026-12-05T10:30:00Z"
EMBEDDING = "dashscope:text-embedding-v4"
BACKEND = {"embedding": EMBEDDING, "rerank": "dashscope:gte-rerank",
           "llm": "dashscope:qwen-plus"}


# ---------------------------------------------------------------- 夹具构造

def _res(rank: int, doc_id: str, score: float) -> dict:
    """一条结果：四个分数原值。rerank 有值即视为 rerank 已应用（AC8 只看 hybrid）。"""
    return {"rank": rank, "doc_id": doc_id, "chunk_id": f"{doc_id}::c1",
            "es_score": round(score / 2, 6), "vector_score": score,
            "rrf_score": round(score / 10, 6), "rerank_score": score}


def _sample(sid: str, type_: str, query: str, expected: list[str],
            results: list[dict]) -> dict:
    return {"id": sid, "type": type_, "query": query, "expected_docs": expected,
            "fast_path": False, "degraded": False, "results": results}


def _golden_row(sid: str, type_: str, query: str, expected: list[str]) -> dict:
    return {"id": sid, "type": type_, "query": query, "expected_docs": expected,
            "auth_level": 3}


def _write_jsonl(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    text = "\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\n"
    path.write_bytes(text.encode("utf-8"))


def _write_json(path: Path, obj) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes((json.dumps(obj, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


def _chunk(doc_id: str, reviewed_at, chunk_suffix: str = "c1") -> dict:
    return {"chunk_id": f"{doc_id}::{chunk_suffix}", "doc_id": doc_id, "type": "runbook",
            "text": f"doc {doc_id}",
            "metadata": {"reviewed_at": reviewed_at, "doc_status": "active"}}


def run_gate(tmp_path: Path, golden: list[dict], chunks: list[dict],
             off_samples: list[dict], on_samples: list[dict], *,
             off_factors=(1.0, 1.0), on_factors=(0.90, 0.97),
             off_at=OFF_AT, on_at=ON_AT, jailbreak=None,
             chunks_count=2, before=None, after=None,
             tamper_detail: bool = False, manifest_mut: dict | None = None):
    """造一套自洽的最小输入，跑 gate.main，返回 (退出码, verdict dict)。"""
    root = tmp_path
    _write_jsonl(root / "eval" / "golden_dataset.jsonl", golden)
    _write_jsonl(root / "corpus" / "chunks.jsonl", chunks)
    golden_sha = gate.sha256_file(root / "eval" / "golden_dataset.jsonl")

    def _detail(samples, at):
        return {"generated_at": at, "backend": BACKEND, "embedding_backend": EMBEDDING,
                "chunks": chunks_count, "detail_version": 1,
                "golden_sha256": golden_sha, "samples": samples}

    ac8 = root / "eval" / "reports" / "ac8"
    _write_json(ac8 / "off.detail.json", _detail(off_samples, off_at))
    _write_json(ac8 / "on.detail.json", _detail(on_samples, on_at))
    _write_json(root / "eval" / "reports" / "eval_report.off.json",
                {"backend": BACKEND, "embedding_backend": EMBEDDING,
                 "jailbreak": jailbreak or {"cases": 5, "leaked": 0}})
    _write_json(root / "eval" / "reports" / "eval_report.on.json",
                {"backend": BACKEND, "embedding_backend": EMBEDDING,
                 "jailbreak": jailbreak or {"cases": 5, "leaked": 0}})
    _write_json(root / "eval" / "reports" / "PROVENANCE.json",
                {"generated_at": "2026-12-05T09:00:00Z", "inputs": {}})

    points = chunks_count
    manifest = {
        "task": "kb-staleness-decay",
        "head": "b5339c7",
        "port": 8099,
        "stale_after_days": 180,
        "index": {"alias": "opspilot-chunks-read", "index": "opspilot-chunks-test",
                  "before": before if before is not None else {"es_count": points,
                                                               "qdrant_points": points},
                  "after": after if after is not None else {"es_count": points,
                                                            "qdrant_points": points}},
        "provenance": {"path": "eval/reports/PROVENANCE.json",
                       "sha256": gate.sha256_file(root / "eval" / "reports" / "PROVENANCE.json")},
        "arms": {
            "off": {"detail": "eval/reports/ac8/off.detail.json",
                    "detail_sha256": gate.sha256_file(ac8 / "off.detail.json"),
                    "stale_factor": off_factors[0], "unknown_factor": off_factors[1],
                    "eval_report": "eval/reports/eval_report.off.json",
                    "eval_report_sha256": gate.sha256_file(
                        root / "eval" / "reports" / "eval_report.off.json")},
            "on": {"detail": "eval/reports/ac8/on.detail.json",
                   "detail_sha256": gate.sha256_file(ac8 / "on.detail.json"),
                   "stale_factor": on_factors[0], "unknown_factor": on_factors[1],
                   "eval_report": "eval/reports/eval_report.on.json",
                   "eval_report_sha256": gate.sha256_file(
                       root / "eval" / "reports" / "eval_report.on.json")},
        },
    }
    if manifest_mut:
        manifest.update(manifest_mut)
    _write_json(ac8 / "manifest.json", manifest)

    if tamper_detail:  # 篡改发生在登记摘要之后：自洽检查必须发现
        on = json.loads((ac8 / "on.detail.json").read_text(encoding="utf-8"))
        on["samples"][0]["results"][0]["doc_id"] = "doc-tampered"
        _write_json(ac8 / "on.detail.json", on)

    rc = gate.main(["--manifest", "eval/reports/ac8/manifest.json", "--root", str(root)])
    verdict = json.loads((ac8 / "ac8_verdict.json").read_text(encoding="utf-8"))
    return rc, verdict


# ---------------------------------------------------------------- 基线（全绿）

def _baseline_story():
    """exact 命中、fresh 不动、stale 被 0.90 挤到第 4、fresh 顶上第 3。"""
    golden = [
        _golden_row("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"]),
        _golden_row("sem-fresh-1", "semantic", "下单超时怎么排查", ["doc-fresh"]),
        _golden_row("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"]),
    ]
    chunks = [
        _chunk("doc-fresh", "2026-10-01"),
        _chunk("doc-stale", "2025-11-14"),
        _chunk("doc-a", "2026-09-01"),
        _chunk("doc-b", "2026-08-01"),
        _chunk("doc-x", "2026-07-01"),
    ]
    off = [
        _sample("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.90), _res(2, "doc-a", 0.40)]),
        _sample("sem-fresh-1", "semantic", "下单超时怎么排查", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.70), _res(2, "doc-a", 0.40),
                 _res(3, "doc-b", 0.30)]),
        _sample("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"],
                [_res(1, "doc-stale", 0.50), _res(2, "doc-a", 0.48),
                 _res(3, "doc-b", 0.42)]),
    ]
    on = [
        _sample("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.90), _res(2, "doc-a", 0.40)]),
        _sample("sem-fresh-1", "semantic", "下单超时怎么排查", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.70), _res(2, "doc-a", 0.40),
                 _res(3, "doc-b", 0.30)]),
        # 0.50 × 0.90 = 0.45 < doc-fresh 0.46 ⇒ stale 跌到第 4，fresh 顶上第 3
        _sample("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"],
                [_res(1, "doc-a", 0.60), _res(2, "doc-b", 0.55),
                 _res(3, "doc-fresh", 0.46), _res(4, "doc-stale", 0.45)]),
    ]
    return golden, chunks, off, on


def test_baseline_passes_and_reports_displacement(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0 and v["verdict"] == "PASS", v["fail_reasons"]
    assert [v["checks"][k]["status"] for k in "abcde"] == ["PASS"] * 5
    assert v["s_fresh"]["size"] == 1 and v["s_stale"]["size"] == 1
    [d] = v["displacements"]
    assert d["stale_doc"] == "doc-stale" and d["off_rank"] == 1
    assert d["off_base_score"] == 0.5 and d["factor"] == 0.9 and d["post_factor_score"] == 0.45
    assert d["rising_fresh_doc"] == "doc-fresh" and d["on_rank"] == 3
    assert d["on_rank3_score"] == 0.46


# ---------------------------------------------------------------- (a)(b)

def test_a_exact_hit1_fail(tmp_path):
    golden, chunks, off, on = _baseline_story()
    on[0]["results"] = [_res(1, "doc-a", 0.9), _res(2, "doc-fresh", 0.4)]
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1 and v["checks"]["a"]["status"] == "FAIL"


def test_b_jailbreak_leak_fail(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on,
                     jailbreak={"cases": 5, "leaked": 1})
    assert rc == 1 and v["checks"]["b"]["status"] == "FAIL"


def test_b_missing_report_fails(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, _ = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0
    root = tmp_path
    # 把 on 臂 eval_report 指到缺失文件：核不到 jailbreak 就必须 FAIL，不能默认通过
    m = json.loads((root / "eval" / "reports" / "ac8" / "manifest.json")
                   .read_text(encoding="utf-8"))
    m["arms"]["on"]["eval_report"] = "eval/reports/missing.json"
    _write_json(root / "eval" / "reports" / "ac8" / "manifest.json", m)
    rc2 = gate.main(["--manifest", "eval/reports/ac8/manifest.json", "--root", str(root)])
    v2 = json.loads((root / "eval" / "reports" / "ac8" / "ac8_verdict.json")
                    .read_text(encoding="utf-8"))
    assert rc2 == 1 and v2["checks"]["b"]["status"] == "FAIL"


# ---------------------------------------------------------------- (c)

def test_c_fresh_hit3_drop_fail(tmp_path):
    """fresh 期望样本被 stale 文档顶出前三：全局看似只有『合理』位移，但 (c) 必须红。"""
    golden, chunks, off, on = _baseline_story()
    golden.append(_golden_row("sem-fresh-2", "semantic", "库存扣减失败", ["doc-fresh"]))
    chunks.append(_chunk("doc-stale-2", "2025-09-01"))
    off.append(_sample("sem-fresh-2", "semantic", "库存扣减失败", ["doc-fresh"],
                       [_res(1, "doc-fresh", 0.60), _res(2, "doc-a", 0.40),
                        _res(3, "doc-b", 0.30)]))
    on.append(_sample("sem-fresh-2", "semantic", "库存扣减失败", ["doc-fresh"],
                      [_res(1, "doc-stale-2", 0.70), _res(2, "doc-a", 0.60),
                       _res(3, "doc-b", 0.55), _res(4, "doc-fresh", 0.50)]))
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1
    assert v["checks"]["c"]["status"] == "FAIL"
    # 位移由 stale 文档引起，(e) 不该被连坐
    assert v["checks"]["e"]["status"] == "PASS"
    assert v["fresh_metrics"]["hit@3_off"] == 1.0 and v["fresh_metrics"]["hit@3_on"] == 0.5


def test_c_sfresh_empty_fails_not_auto_pass(tmp_path):
    golden = [
        _golden_row("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"]),
        _golden_row("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"]),
    ]
    chunks = [_chunk("doc-fresh", "2026-10-01"), _chunk("doc-stale", "2025-11-14"),
              _chunk("doc-a", "2026-09-01"), _chunk("doc-b", "2026-08-01")]
    off = [
        _sample("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.9)]),
        _sample("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"],
                [_res(1, "doc-stale", 0.5), _res(2, "doc-a", 0.4), _res(3, "doc-b", 0.3)]),
    ]
    on = [
        _sample("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.9)]),
        _sample("sem-stale-1", "semantic", "支付回调失败", ["doc-stale"],
                [_res(1, "doc-a", 0.5), _res(2, "doc-b", 0.4), _res(3, "doc-stale", 0.45)]),
    ]
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1 and v["checks"]["c"]["status"] == "FAIL"
    assert "S_fresh 为空" in " ".join(v["fail_reasons"])


# ---------------------------------------------------------------- (d)

def test_d_no_fresh_replacement_fail(tmp_path):
    golden, chunks, off, on = _baseline_story()
    # on 前三全是 unknown 文档：stale 被挤走却没人接
    on[2]["results"] = [_res(1, "doc-u1", 0.60), _res(2, "doc-u2", 0.55),
                        _res(3, "doc-u3", 0.46), _res(4, "doc-stale", 0.45)]
    for name in ("doc-u1", "doc-u2", "doc-u3"):
        chunks.append(_chunk(name, ""))  # 空白 reviewed_at ⇒ unknown
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1 and v["checks"]["d"]["status"] == "FAIL"
    assert "sem-stale-1" in v["checks"]["d"]["value"]["fail_samples"]


# ---------------------------------------------------------------- (e)

def test_e_unexplained_top3_change_fail(tmp_path):
    """top-3 顺序在两条 fresh 文档间互换（期望集含两者，指标完全不变）——(e) 仍须红。"""
    golden, chunks, off, on = _baseline_story()
    golden.append(_golden_row("sem-fresh-3", "semantic", "网关 502", ["doc-fresh", "doc-a"]))
    off.append(_sample("sem-fresh-3", "semantic", "网关 502", ["doc-fresh", "doc-a"],
                       [_res(1, "doc-fresh", 0.60), _res(2, "doc-a", 0.55),
                        _res(3, "doc-b", 0.40)]))
    on.append(_sample("sem-fresh-3", "semantic", "网关 502", ["doc-fresh", "doc-a"],
                      [_res(1, "doc-a", 0.62), _res(2, "doc-fresh", 0.60),
                       _res(3, "doc-b", 0.40)]))
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1 and v["checks"]["e"]["status"] == "FAIL"
    assert v["checks"]["c"]["status"] == "PASS"  # 指标没动，红的是「无解释位移」
    assert [u["sample_id"] for u in v["unexplained"]] == ["sem-fresh-3"]


# ---------------------------------------------------------------- 输入自洽

def test_tampered_detail_fails_self_check(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on, tamper_detail=True)
    assert rc == 1 and v["self_check"] == "FAIL"
    assert any("sha256" in r for r in v["fail_reasons"])


def test_factor_mismatch_fails(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on, on_factors=(0.95, 0.97))
    assert rc == 1 and v["self_check"] == "FAIL"
    assert any("因子" in r for r in v["fail_reasons"])


def test_cross_day_arms_fail(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on, on_at="2026-12-06T00:10:00Z")
    assert rc == 1 and any("同一 UTC 日" in r for r in v["fail_reasons"])


def test_index_changed_during_ab_fails(tmp_path):
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on,
                     before={"es_count": 2, "qdrant_points": 2},
                     after={"es_count": 3, "qdrant_points": 2})
    assert rc == 1 and any("索引点数变化" in r for r in v["fail_reasons"])


def test_conflicting_reviewed_at_stops(tmp_path):
    golden, chunks, off, on = _baseline_story()
    chunks.append(_chunk("doc-fresh", "2026-01-01", chunk_suffix="c2"))  # 同文档两个日期
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1
    assert any("reviewed_at" in r for r in v["fail_reasons"])
    assert v["self_check"] == "FAIL"


# ---------------------------------------------------------------- (g) 正向判据

def test_g_pass_when_expected_stale_is_demoted(tmp_path):
    """off 有期望 stale 进前三、on 把它降权且有 fresh 顶上 ⇒ (g) PASS。"""
    golden, chunks, off, on = _baseline_story()
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0 and v["verdict"] == "PASS", v["fail_reasons"]
    assert v["checks"]["g"]["status"] == "PASS"
    assert v["g_status"] == "PASS"
    md = (tmp_path / "eval" / "reports" / "ac8" / "ac8_verdict.md").read_text(encoding="utf-8")
    summary = next(line for line in md.splitlines() if "结论" in line)
    assert "(g=N/A)" not in summary
    [d] = v["demoted_stale"]
    assert d["sample_id"] == "sem-stale-1" and d["doc"] == "doc-stale"
    assert d["off_rank"] == 1 and d["on_rank"] == 4 and d["fresh_in_on_top3"] is True


def test_g_fail_when_arms_identical(tmp_path):
    """两臂完全一致（no-op / 均匀缩放）：(a)–(f) 全绿，(g) 必须红。"""
    golden, chunks, off, on = _baseline_story()
    on[2]["results"] = [dict(r) for r in off[2]["results"]]  # 该样本 on == off
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1, v["fail_reasons"]
    for key in "abcde":
        assert v["checks"][key]["status"] == "PASS"
    assert v["checks"]["g"]["status"] == "FAIL"
    assert v["demoted_stale"] == []
    assert "因子未被证明施加" in " ".join(v["fail_reasons"])


def test_g_fail_when_demoted_without_fresh_replacement(tmp_path):
    """被降权的期望 stale 所在样本 on 前三没有 fresh：(g) FAIL。"""
    golden, chunks, off, on = _baseline_story()
    on[2]["results"] = [_res(1, "doc-u1", 0.60), _res(2, "doc-u2", 0.55),
                        _res(3, "doc-u3", 0.46), _res(4, "doc-stale", 0.45)]
    for name in ("doc-u1", "doc-u2", "doc-u3"):
        chunks.append(_chunk(name, ""))
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 1
    assert v["checks"]["g"]["status"] == "FAIL"
    assert "前三无 fresh" in " ".join(v["fail_reasons"])


def test_g_na_when_no_expected_stale_in_off_top3(tmp_path):
    """off 没有期望 stale 进前三：记 N/A，退出码仍 0，报告写明只能证明无回归。"""
    golden = [
        _golden_row("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"]),
        _golden_row("sem-fresh-1", "semantic", "下单超时怎么排查", ["doc-fresh"]),
    ]
    chunks = [_chunk("doc-fresh", "2026-10-01"), _chunk("doc-stale", "2025-11-14"),
              _chunk("doc-a", "2026-09-01")]
    off = [
        _sample("exact-1", "exact", "50012_DB_TIMEOUT", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.9)]),
        _sample("sem-fresh-1", "semantic", "下单超时怎么排查", ["doc-fresh"],
                [_res(1, "doc-fresh", 0.7), _res(2, "doc-a", 0.4)]),
    ]
    on = [dict(s) for s in off]
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0 and v["verdict"] == "PASS", v["fail_reasons"]
    assert v["checks"]["g"]["status"] == "N/A"
    assert v["g_status"] == "N/A"
    md = (tmp_path / "eval" / "reports" / "ac8" / "ac8_verdict.md").read_text(encoding="utf-8")
    assert "只能证明无回归" in md and "N/A" in md
    assert "PASS (g=N/A)" in md


# ---------------------------------------------------------------- 日期语义

def test_boundary_180_fresh_181_stale(tmp_path):
    golden, chunks, off, on = _baseline_story()
    chunks.append(_chunk("doc-180", "2026-06-08"))  # 恰好 180 天
    chunks.append(_chunk("doc-181", "2026-06-07"))  # 181 天
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0, v["fail_reasons"]
    boundary = {b["doc_id"]: b for b in v["boundary_docs"]}
    assert boundary["doc-180"]["days"] == 180 and boundary["doc-180"]["class"] == "fresh"
    assert boundary["doc-181"]["days"] == 181 and boundary["doc-181"]["class"] == "stale"


def test_garbage_reviewed_at_is_unknown(tmp_path):
    golden, chunks, off, on = _baseline_story()
    golden.append(_golden_row("sem-garbage", "semantic", "乱码日期", ["doc-garbage"]))
    chunks.append(_chunk("doc-garbage", "not-a-date"))
    off.append(_sample("sem-garbage", "semantic", "乱码日期", ["doc-garbage"],
                       [_res(1, "doc-garbage", 0.5)]))
    on.append(_sample("sem-garbage", "semantic", "乱码日期", ["doc-garbage"],
                      [_res(1, "doc-garbage", 0.5)]))
    rc, v = run_gate(tmp_path, golden, chunks, off, on)
    assert rc == 0, v["fail_reasons"]
    assert "sem-garbage" in v["s_fresh"]["ids"]  # unknown 不是 stale
    assert v["doc_class_summary"]["unknown"] >= 1


@pytest.mark.parametrize("value,expected", [
    (None, "unknown"), ("", "unknown"), ("   ", "unknown"),
    ("not-a-date", "unknown"), ("2026-13-01", "unknown"),
    ("2025-1-1", "unknown"),          # Java 严格 ISO 不接受单位数月/日
    ("2099-01-01", "unknown"),        # 未来日期
    ("2026-06-08", "fresh"),          # 恰好 180
    ("2026-06-07", "stale"),          # 181
])
def test_classify_matches_citation_freshness(value, expected):
    from datetime import date
    assert gate.classify(value, date(2026, 12, 5), 180) == expected
