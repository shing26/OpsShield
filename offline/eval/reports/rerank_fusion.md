# OS-RERANK-1 BGE 融合重排复跑

> 时间：2026-12-21T19:41:26+00:00 ｜ golden 68 ｜ chunks 459 ｜ alpha=0.7 ｜ candidate_depth=50
> 后端：embedding=BAAI/bge-large-zh-v1.5；reranker=BAAI/bge-reranker-base；device=cpu
> 门禁：**FAIL**；建议默认：**off**

| 档位 | 整体 Recall@5 | 整体 MRR | exact Recall@5 | exact MRR | semantic Recall@5 | semantic MRR |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 0.7056 | 0.9092 | 0.6858 | 1.0000 | 0.7255 | 0.8184 |
| pure_rerank | 0.8181 | 0.8933 | 0.8716 | 1.0000 | 0.7647 | 0.7866 |
| fusion | 0.7581 | 0.9065 | 0.7368 | 1.0000 | 0.7794 | 0.8129 |

## 延迟

| 档位 | 单查询 P50 ms | 单查询 P95 ms |
|---|---:|---:|
| baseline | 282.29 | 599.42 |
| pure_rerank | 17092.23 | 25744.93 |
| fusion | 17092.25 | 25744.98 |

并发 4 / 样本 8：fusion P50=60463.93ms、P95=76981.38ms。

## 判据

| 判据 | 实测 | 门槛 | 结果 |
|---|---:|---|---|
| exact_top1_no_regression | no_regression | no_regression | PASS |
| fusion_recall@5_delta | 0.0525 | >= 0.0 | PASS |
| fusion_mrr_delta | -0.0027 | >= 0.0 | FAIL |
| single_query_p95_ms | 25744.98 | <= 800 | FAIL |
| concurrent_p95_ms | 76981.38 | <= 2500 | FAIL |

口径：per-query |expected_docs ∩ top-K doc_ids| / |expected_docs|，对 golden 全量取均值；不改分母；首个命中 expected_docs 的排名倒数；全候选排名，均值。

输入摘要：golden `8e6b7584254b1008f530be2d19bb231e35e61dfcacc3babb12b7ab2742a64d27`；chunks `9024ee4e9c4f0ec57bfe089562ef0c844eb2ddd4e1d2e40b200acde779c11418`；thresholds `2179bd6bb7e41477fcff6da111214015e97ac9f08e211dd3e1c23368c462dc46`。

复跑：`bash scripts/rerank_eval.sh`（模型从仓库外缓存加载；权重不入库）。
