#!/usr/bin/env python3
"""OS-RERANK-1 三档复跑与离线门禁。

在原始 459 chunks / 68 golden 上计算：
  baseline   = bge-large-zh-v1.5 余弦召回
  pure_rerank= top-50 候选按 bge-reranker-base 重排
  fusion     = alpha * minmax(rerank) + (1-alpha) * minmax(余弦)

指标口径：Recall@5 = 每题 Top-5 命中的期望 doc 数 / 该题期望 doc 数（对 68 题取均值）；
MRR = 首个期望 doc 的倒排排名（对 68 题取均值）。exact / semantic 使用同一分母，
不改 golden。模型权重仅从仓库外缓存加载；不可用时非零退出，不写伪造报告。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import statistics
import sys
import time
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OFFLINE = ROOT / "offline"
if str(OFFLINE) not in sys.path:
    sys.path.insert(0, str(OFFLINE))

from rerank.fusion import rank_indices  # noqa: E402

ARMS = ("baseline", "pure_rerank", "fusion")
DEFAULT_GOLDEN = ROOT / "offline" / "eval" / "golden_dataset.jsonl"
DEFAULT_CHUNKS = ROOT / "offline" / "corpus" / "chunks.jsonl"
DEFAULT_THRESHOLDS = ROOT / "offline" / "eval" / "rerank_thresholds.json"


def load_jsonl(path: Path) -> list[dict]:
    with path.open(encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def _cosine(left: list[float], right: list[float]) -> float:
    if len(left) != len(right):
        raise ValueError(f"向量维度不一致: {len(left)} != {len(right)}")
    dot = sum(a * b for a, b in zip(left, right))
    ln = math.sqrt(sum(a * a for a in left))
    rn = math.sqrt(sum(b * b for b in right))
    if ln == 0.0 or rn == 0.0:
        return 0.0
    return dot / (ln * rn)


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    pos = max(0, min(len(ordered) - 1, math.ceil(len(ordered) * p) - 1))
    return round(ordered[pos], 2)


def latency_summary(values: list[float]) -> dict:
    return {
        "n": len(values),
        "mean_ms": round(statistics.mean(values), 2) if values else 0.0,
        "p50_ms": percentile(values, 0.50),
        "p95_ms": percentile(values, 0.95),
    }


def score_sample(sample: dict, ranked_doc_ids: list[str], *, recall_k: int = 5) -> dict:
    expected = list(dict.fromkeys(sample["expected_docs"]))
    if not expected:
        raise ValueError(f"样本 {sample.get('id')} 缺 expected_docs，不得改分母")
    top_docs = ranked_doc_ids[:recall_k]
    hit_docs = set(expected).intersection(top_docs)
    first = next((rank for rank, doc in enumerate(ranked_doc_ids, 1) if doc in expected), 0)
    return {
        "hit@1": 1.0 if ranked_doc_ids and ranked_doc_ids[0] in expected else 0.0,
        f"recall@{recall_k}": len(hit_docs) / len(expected),
        "mrr": (1.0 / first) if first else 0.0,
    }


def aggregate(rows: list[dict], recall_key: str) -> dict:
    if not rows:
        return {"n": 0, "hit@1": 0.0, recall_key: 0.0, "mrr": 0.0}
    return {
        "n": len(rows),
        "hit@1": round(statistics.mean(r["hit@1"] for r in rows), 4),
        recall_key: round(statistics.mean(r[recall_key] for r in rows), 4),
        "mrr": round(statistics.mean(r["mrr"] for r in rows), 4),
    }


def _top_indices(scores: list[float], depth: int) -> list[int]:
    return sorted(range(len(scores)), key=lambda i: (-scores[i], i))[:depth]


def evaluate(
    golden: list[dict],
    chunks: list[dict],
    *,
    embed_fn,
    rerank_fn,
    alpha: float,
    candidate_depth: int = 50,
    recall_k: int = 5,
    latency_queries: int = 8,
    concurrency: int = 4,
) -> dict:
    """纯函数评测入口；测试用 fake embed/rerank，正式入口绑定 BGE 模型。"""
    if not golden or not chunks:
        raise ValueError("golden/chunks 不得为空")
    if candidate_depth < recall_k:
        raise ValueError("candidate_depth 不得小于 recall_k")
    if concurrency < 1:
        raise ValueError("concurrency 必须 >=1")

    chunk_texts = [c["text"] for c in chunks]
    doc_ids = [c["doc_id"] for c in chunks]
    chunk_vectors = embed_fn(chunk_texts, is_query=False)
    if len(chunk_vectors) != len(chunks):
        raise ValueError("chunk embedding 数量与语料不一致")

    recall_key = f"recall@{recall_k}"
    rows: dict[str, list[dict]] = {arm: [] for arm in ARMS}
    latencies: dict[str, list[float]] = {arm: [] for arm in ARMS}
    concurrent_samples: list[tuple[str, list[str]]] = []

    for sample in golden:
        query = sample["query"]
        t_embed = time.perf_counter()
        qvec = embed_fn([query], is_query=True)[0]
        embed_ms = (time.perf_counter() - t_embed) * 1000.0
        if len(qvec) != len(chunk_vectors[0]):
            raise ValueError("query/chunk embedding 维度不一致")

        all_scores = [_cosine(qvec, cv) for cv in chunk_vectors]
        candidates = _top_indices(all_scores, candidate_depth)
        base_scores = [all_scores[i] for i in candidates]
        pairs = [(query, chunk_texts[i]) for i in candidates]

        t_rerank = time.perf_counter()
        rerank_scores = list(rerank_fn(pairs))
        rerank_ms = (time.perf_counter() - t_rerank) * 1000.0
        if len(rerank_scores) != len(pairs):
            raise ValueError("rerank 分数数量与候选不一致")

        for arm in ARMS:
            t_rank = time.perf_counter()
            order = rank_indices(
                base_scores, rerank_scores, arm=arm, alpha=alpha
            )
            rank_ms = (time.perf_counter() - t_rank) * 1000.0
            ranked_docs = [doc_ids[candidates[i]] for i in order]
            rows[arm].append(score_sample(sample, ranked_docs, recall_k=recall_k))
            if arm == "baseline":
                latencies[arm].append(embed_ms + rank_ms)
            elif arm == "pure_rerank":
                latencies[arm].append(rerank_ms + rank_ms)
            else:
                latencies[arm].append(rerank_ms + rank_ms)

        if len(concurrent_samples) < latency_queries:
            concurrent_samples.append((query, [chunk_texts[i] for i in candidates]))

    exact_rows = {
        arm: [row for sample, row in zip(golden, rows[arm]) if sample["type"] == "exact"]
        for arm in ARMS
    }
    semantic_rows = {
        arm: [row for sample, row in zip(golden, rows[arm]) if sample["type"] == "semantic"]
        for arm in ARMS
    }
    arms = {}
    for arm in ARMS:
        arms[arm] = {
            "overall": aggregate(rows[arm], recall_key),
            "exact": aggregate(exact_rows[arm], recall_key),
            "semantic": aggregate(semantic_rows[arm], recall_key),
        }

    def run_concurrent(item):
        query, docs = item
        started = time.perf_counter()
        scores = list(rerank_fn([(query, doc) for doc in docs]))
        if len(scores) != len(docs):
            raise ValueError("并发 rerank 分数数量与候选不一致")
        rank_indices([0.0] * len(docs), scores, arm="fusion", alpha=alpha)
        return (time.perf_counter() - started) * 1000.0

    concurrent_latencies: list[float] = []
    if concurrent_samples:
        with ThreadPoolExecutor(max_workers=concurrency) as pool:
            concurrent_latencies = list(pool.map(run_concurrent, concurrent_samples))

    return {
        "golden_samples": len(golden),
        "chunks": len(chunks),
        "alpha": alpha,
        "candidate_depth": candidate_depth,
        "recall_k": recall_k,
        "arms": arms,
        "latency": {
            "single": {arm: latency_summary(latencies[arm]) for arm in ARMS},
            "concurrent": {
                "concurrency": concurrency,
                "queries": len(concurrent_samples),
                "fusion": latency_summary(concurrent_latencies),
            },
        },
    }


def gate_result(
    *,
    baseline: dict,
    fusion_metrics: dict,
    exact_top1_regressed: bool,
    latency: dict,
    thresholds: dict,
) -> dict:
    recall_key = f"recall@{thresholds.get('recall_k', 5)}"
    recall_delta = round(fusion_metrics[recall_key] - baseline[recall_key], 4)
    mrr_delta = round(fusion_metrics["mrr"] - baseline["mrr"], 4)
    single_budget = thresholds["latency"]["single_query_p95_budget_ms"]
    concurrent_budget = thresholds["latency"]["concurrent_p95_budget_ms"]
    single = latency["single"]
    concurrent = latency["concurrent"]
    verdicts = [
        {
            "check": "exact_top1_no_regression",
            "pass": not exact_top1_regressed,
            "observed": "regressed" if exact_top1_regressed else "no_regression",
            "threshold": "no_regression",
        },
        {
            "check": f"fusion_{recall_key}_delta",
            "pass": recall_delta >= thresholds["fusion"][f"{recall_key}_min_delta"],
            "observed": recall_delta,
            "threshold": f">= {thresholds['fusion'][f'{recall_key}_min_delta']}",
        },
        {
            "check": "fusion_mrr_delta",
            "pass": mrr_delta >= thresholds["fusion"]["mrr_min_delta"],
            "observed": mrr_delta,
            "threshold": f">= {thresholds['fusion']['mrr_min_delta']}",
        },
        {
            "check": "single_query_p95_ms",
            "pass": single["fusion"]["p95_ms"] <= single_budget,
            "observed": single["fusion"]["p95_ms"],
            "threshold": f"<= {single_budget}",
        },
        {
            "check": "concurrent_p95_ms",
            "pass": concurrent["fusion"]["p95_ms"] <= concurrent_budget,
            "observed": concurrent["fusion"]["p95_ms"],
            "threshold": f"<= {concurrent_budget}",
        },
    ]
    passed = all(v["pass"] for v in verdicts)
    return {
        "pass": passed,
        "recommended_default": "on" if passed else "off",
        "verdicts": verdicts,
    }


def build_report(
    golden: list[dict],
    chunks: list[dict],
    metrics: dict,
    thresholds: dict,
    thresholds_path: Path,
    golden_path: Path,
    chunks_path: Path,
    backend: dict,
) -> dict:
    recall_key = f"recall@{metrics['recall_k']}"
    base = metrics["arms"]["baseline"]["overall"]
    fusion = metrics["arms"]["fusion"]["overall"]
    gate = gate_result(
        baseline=base,
        fusion_metrics=fusion,
        exact_top1_regressed=(
            metrics["arms"]["fusion"]["exact"]["hit@1"]
            < metrics["arms"]["baseline"]["exact"]["hit@1"]
        ),
        latency=metrics["latency"],
        thresholds=thresholds,
    )
    return {
        "measured_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "backend": backend,
        "golden_sha256": file_sha256(golden_path),
        "chunks_sha256": file_sha256(chunks_path),
        "thresholds_sha256": file_sha256(thresholds_path),
        "metric_definition": {
            "recall": (
                "per-query |expected_docs ∩ top-K doc_ids| / |expected_docs|，"
                "对 golden 全量取均值；不改分母"
            ),
            "mrr": "首个命中 expected_docs 的排名倒数；全候选排名，均值",
            "latency": "候选已定后的单查询/并发排序；重排档包含 BGE 50 对推理",
        },
        "golden_samples": len(golden),
        "chunks": len(chunks),
        "thresholds_path": str(thresholds_path.relative_to(ROOT)),
        **metrics,
        "gate": gate,
    }


def render_markdown(report: dict) -> str:
    recall_key = f"recall@{report['recall_k']}"
    lines = [
        "# OS-RERANK-1 BGE 融合重排复跑",
        "",
        f"> 时间：{report['measured_at']} ｜ golden {report['golden_samples']} ｜ "
        f"chunks {report['chunks']} ｜ alpha={report['alpha']} ｜ "
        f"candidate_depth={report['candidate_depth']}",
        f"> 后端：embedding={report['backend']['embedding']}；"
        f"reranker={report['backend']['reranker']}；device={report['backend']['device']}",
        f"> 门禁：**{'PASS' if report['gate']['pass'] else 'FAIL'}**；"
        f"建议默认：**{report['gate']['recommended_default']}**",
        "",
        f"| 档位 | 整体 Recall@{report['recall_k']} | 整体 MRR | exact Recall@{report['recall_k']} | "
        "exact MRR | semantic Recall@"
        f"{report['recall_k']} | semantic MRR |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for arm in ARMS:
        a = report["arms"][arm]
        lines.append(
            f"| {arm} | {a['overall'][recall_key]:.4f} | {a['overall']['mrr']:.4f} "
            f"| {a['exact'][recall_key]:.4f} | {a['exact']['mrr']:.4f} "
            f"| {a['semantic'][recall_key]:.4f} | {a['semantic']['mrr']:.4f} |"
        )
    single = report["latency"]["single"]
    concurrent = report["latency"]["concurrent"]
    lines += [
        "",
        "## 延迟",
        "",
        "| 档位 | 单查询 P50 ms | 单查询 P95 ms |",
        "|---|---:|---:|",
    ]
    for arm in ARMS:
        lines.append(
            f"| {arm} | {single[arm]['p50_ms']:.2f} | {single[arm]['p95_ms']:.2f} |"
        )
    lines += [
        "",
        f"并发 {concurrent['concurrency']} / 样本 {concurrent['queries']}："
        f"fusion P50={concurrent['fusion']['p50_ms']:.2f}ms、"
        f"P95={concurrent['fusion']['p95_ms']:.2f}ms。",
        "",
        "## 判据",
        "",
        "| 判据 | 实测 | 门槛 | 结果 |",
        "|---|---:|---|---|",
    ]
    for verdict in report["gate"]["verdicts"]:
        lines.append(
            f"| {verdict['check']} | {verdict['observed']} | {verdict['threshold']} "
            f"| {'PASS' if verdict['pass'] else 'FAIL'} |"
        )
    lines += [
        "",
        f"口径：{report['metric_definition']['recall']}；{report['metric_definition']['mrr']}。",
        "",
        f"输入摘要：golden `{report['golden_sha256']}`；chunks `{report['chunks_sha256']}`；"
        f"thresholds `{report['thresholds_sha256']}`。",
        "",
        "复跑：`bash scripts/rerank_eval.sh`（模型从仓库外缓存加载；权重不入库）。",
        "",
    ]
    return "\n".join(lines)


def _parse_args(argv=None):
    parser = argparse.ArgumentParser(description="OS-RERANK-1 三档复跑与离线门禁")
    parser.add_argument("--golden", type=Path, default=DEFAULT_GOLDEN)
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--thresholds", type=Path, default=DEFAULT_THRESHOLDS)
    parser.add_argument("--out-json", type=Path,
                        default=ROOT / "offline" / "eval" / "reports" / "rerank_fusion.json")
    parser.add_argument("--out-md", type=Path,
                        default=ROOT / "offline" / "eval" / "reports" / "rerank_fusion.md")
    parser.add_argument("--embedding-model", default="BAAI/bge-large-zh-v1.5")
    parser.add_argument("--reranker-model", default="BAAI/bge-reranker-base")
    parser.add_argument("--cache-dir", default=None)
    parser.add_argument("--device", default=None)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--quiet", action="store_true")
    return parser.parse_args(argv)


def main(argv=None) -> int:
    args = _parse_args(argv)
    thresholds = json.loads(args.thresholds.read_text(encoding="utf-8"))
    golden = load_jsonl(args.golden)
    chunks = load_jsonl(args.chunks)

    cache_dir = args.cache_dir or os.environ.get("HF_HOME")
    if cache_dir:
        resolved_cache = Path(cache_dir).resolve()
        if ROOT == resolved_cache or ROOT in resolved_cache.parents:
            print("FAIL: 模型缓存目录不得位于仓库内（权重不入库）", file=sys.stderr)
            return 2

    try:
        from rerank.models import BgeEmbedder, BgeReranker, ModelUnavailable

        embedder = BgeEmbedder(
            args.embedding_model,
            cache_dir=args.cache_dir,
            device=args.device,
            batch_size=args.batch_size,
        )
        reranker = BgeReranker(
            args.reranker_model,
            cache_dir=args.cache_dir,
            device=args.device,
            batch_size=args.batch_size,
        )
        metrics = evaluate(
            golden,
            chunks,
            embed_fn=embedder.encode,
            rerank_fn=reranker.score_pairs,
            alpha=float(thresholds["alpha"]),
            candidate_depth=int(thresholds["candidate_depth"]),
            recall_k=int(thresholds.get("recall_k", 5)),
            latency_queries=int(thresholds["latency"].get("queries", 8)),
            concurrency=int(thresholds["latency"].get("concurrency", 4)),
        )
        backend = {
            "embedding": args.embedding_model,
            "reranker": args.reranker_model,
            "device": args.device or os.environ.get("OS_RERANK_DEVICE", "auto"),
            "model_class": "transformers+torch",
        }
    except ModelUnavailable as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        print(
            "未写出 eval/reports/rerank_fusion.*；离线降级请保持 BGE 开关关闭。",
            file=sys.stderr,
        )
        return 2

    report = build_report(
        golden, chunks, metrics, thresholds, args.thresholds,
        args.golden, args.chunks, backend,
    )
    args.out_json.parent.mkdir(parents=True, exist_ok=True)
    args.out_md.parent.mkdir(parents=True, exist_ok=True)
    args.out_json.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    markdown = render_markdown(report)
    args.out_md.write_text(markdown, encoding="utf-8", newline="\n")
    if not args.quiet:
        print(markdown)
    return 0 if report["gate"]["pass"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
