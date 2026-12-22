"""BGE 分数与检索基础分的确定性融合。

口径与 2026-12-13 chunk 级实验一致：两路分数各自在本次候选池内做 min-max，
然后 ``alpha * rerank + (1-alpha) * base``。常数向量归一为全 0，避免“所有分数
相同却产生虚假差异”。
"""
from __future__ import annotations

import math
from collections.abc import Sequence


def _check_alpha(alpha: float) -> float:
    value = float(alpha)
    if not math.isfinite(value) or value < 0.0 or value > 1.0:
        raise ValueError(f"alpha 必须在 [0,1]，实际={alpha}")
    return value


def minmax(values: Sequence[float]) -> list[float]:
    if not values:
        return []
    vals = [float(v) for v in values]
    if any(not math.isfinite(v) for v in vals):
        raise ValueError("分数必须是有限数")
    lo, hi = min(vals), max(vals)
    if hi - lo <= 1e-12:
        return [0.0 for _ in vals]
    return [(v - lo) / (hi - lo) for v in vals]


def fuse_scores(base: Sequence[float], rerank: Sequence[float], alpha: float = 0.7) -> list[float]:
    alpha = _check_alpha(alpha)
    if len(base) != len(rerank):
        raise ValueError(f"候选基数不一致: base={len(base)} rerank={len(rerank)}")
    b = minmax(base)
    r = minmax(rerank)
    return [alpha * rv + (1.0 - alpha) * bv for bv, rv in zip(b, r)]


def rank_indices(
    base: Sequence[float],
    rerank: Sequence[float],
    *,
    arm: str,
    alpha: float = 0.7,
) -> list[int]:
    """返回候选下标排序；同分按 base、rerank、原下标稳定定序。"""
    if len(base) != len(rerank):
        raise ValueError(f"候选基数不一致: base={len(base)} rerank={len(rerank)}")
    if arm == "baseline":
        primary = [float(v) for v in base]
    elif arm == "pure_rerank":
        primary = [float(v) for v in rerank]
    elif arm == "fusion":
        primary = fuse_scores(base, rerank, alpha)
    else:
        raise ValueError(f"未知档位: {arm}")
    return sorted(
        range(len(primary)),
        key=lambda i: (-primary[i], -float(base[i]), -float(rerank[i]), i),
    )
