from __future__ import annotations

import importlib
import json
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "offline" / "eval"))
sys.path.insert(0, str(REPO / "offline"))

fusion = importlib.import_module("rerank.fusion")
evalmod = importlib.import_module("rerank_fusion")


def test_minmax_handles_constant_vector_and_rejects_nan():
    assert fusion.minmax([0.2, 0.2]) == [0.0, 0.0]
    assert fusion.minmax([1.0, 3.0]) == [0.0, 1.0]
    with pytest.raises(ValueError):
        fusion.minmax([1.0, float("nan")])


def test_fusion_alpha_endpoints_and_default():
    base = [0.9, 0.5, 0.1]
    rerank = [0.1, 0.8, 0.9]
    assert fusion.fuse_scores(base, rerank, 0.0) == fusion.minmax(base)
    assert fusion.fuse_scores(base, rerank, 1.0) == fusion.minmax(rerank)
    fused = fusion.fuse_scores(base, rerank, 0.7)
    assert fused == pytest.approx([0.3, 0.7625, 0.7])


def test_rank_indices_distinguishes_three_arms():
    base = [0.9, 0.8, 0.7]
    rerank = [0.1, 0.8, 0.9]
    assert fusion.rank_indices(base, rerank, arm="baseline") == [0, 1, 2]
    assert fusion.rank_indices(base, rerank, arm="pure_rerank") == [2, 1, 0]
    assert fusion.rank_indices(base, rerank, arm="fusion", alpha=0.3) == [0, 1, 2]


def test_metrics_recall_and_mrr_use_expected_docs_without_changing_denominator():
    sample = {"expected_docs": ["d1", "d2"]}
    ranked = ["x", "d1", "y", "d2", "z"]
    assert evalmod.score_sample(sample, ranked, recall_k=5) == {
        "hit@1": 0.0,
        "recall@5": 1.0,
        "mrr": 0.5,
    }
    ranked = ["x", "y", "d2"]
    assert evalmod.score_sample(sample, ranked, recall_k=5) == {
        "hit@1": 0.0,
        "recall@5": 0.5,
        "mrr": 1.0 / 3.0,
    }


def _fixture():
    golden = [
        {"id": "e1", "type": "exact", "query": "q1", "expected_docs": ["d1"]},
        {"id": "s1", "type": "semantic", "query": "q2", "expected_docs": ["d2"]},
    ]
    chunks = [
        {"chunk_id": "c1", "doc_id": "d1", "text": "t1"},
        {"chunk_id": "c2", "doc_id": "d2", "text": "t2"},
        {"chunk_id": "cx", "doc_id": "dx", "text": "tx"},
    ]
    return golden, chunks


def test_evaluate_arms_outputs_overall_and_groups_with_fake_scorers():
    golden, chunks = _fixture()
    # 基线把正确文档排第二；纯重排把它排第一；融合保持第一。
    vectors = {
        "q1": [1.0, 0.0],
        "q2": [0.0, 1.0],
        "t1": [0.9, 0.1],
        "tx": [1.0, 0.0],
        "t2": [0.1, 0.9],
    }
    rerank_scores = {("q1", "t1"): 0.9, ("q1", "tx"): 0.1, ("q2", "t2"): 0.9, ("q2", "tx"): 0.1}
    out = evalmod.evaluate(
        golden,
        chunks,
        embed_fn=lambda texts, is_query=False: [vectors[t] for t in texts],
        rerank_fn=lambda pairs: [rerank_scores.get((q, d), 0.1) for q, d in pairs],
        alpha=0.7,
        candidate_depth=3,
        recall_k=2,
        latency_queries=2,
    )
    assert out["arms"]["fusion"]["overall"]["recall@2"] == 1.0
    assert out["arms"]["fusion"]["semantic"]["mrr"] == 1.0


def test_gate_failure_recommends_default_off_without_mutating_thresholds():
    thresholds = {
        "fusion": {"recall@5_min_delta": 0.0, "mrr_min_delta": 0.0},
        "latency": {"single_query_p95_budget_ms": 1000, "concurrent_p95_budget_ms": 2500},
    }
    result = evalmod.gate_result(
        baseline={"recall@5": 0.8, "mrr": 0.9},
        fusion_metrics={"recall@5": 0.7, "mrr": 0.9},
        exact_top1_regressed=False,
        latency={
            "single": {"fusion": {"p95_ms": 900}},
            "concurrent": {"fusion": {"p95_ms": 2000}},
        },
        thresholds=thresholds,
    )
    assert result["pass"] is False
    assert result["recommended_default"] == "off"
    assert any(not v["pass"] for v in result["verdicts"])


def test_thresholds_are_frozen_before_model_run():
    data = json.loads((REPO / "offline" / "eval" / "rerank_thresholds.json").read_text(encoding="utf-8"))
    assert data["alpha"] == 0.7
    assert data["candidate_depth"] == 50
    assert data["fusion"]["recall@5_min_delta"] == 0.0
    assert data["fusion"]["mrr_min_delta"] == 0.0
    assert data["latency"]["single_query_p95_budget_ms"] > 0
    assert data["latency"]["concurrent_p95_budget_ms"] >= data["latency"]["single_query_p95_budget_ms"]
