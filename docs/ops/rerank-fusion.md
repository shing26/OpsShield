# OS-RERANK-1：可选 BGE 融合重排状态与实测

> 决策与权衡见 [ADR-0057](../adr/0057-rerank-fusion.md)；复跑产物见
> `offline/eval/reports/rerank_fusion.json` 与 `offline/eval/reports/rerank_fusion.md`。
> **当前状态：默认关闭（`BGE_RERANK_ENABLED=false`）**。2026-12-22 本机复跑门禁 **FAIL**，
> 融合档 MRR 未达到不低于基线的门槛，且 CPU 延迟远超预算；按契约如实登记负结果，不建议开启。

## 复跑命令

本机实际复跑（Windows，仓库外 venv 与仓库外模型缓存；权重不入库）：

```powershell
$env:HF_HOME='D:\model-cache\huggingface'
D:\tmp\os-rerank-venv\Scripts\python.exe offline\eval\rerank_fusion.py `
  --device cpu --cache-dir D:\model-cache\huggingface `
  --out-json offline\eval\reports\rerank_fusion.json `
  --out-md offline\eval\reports\rerank_fusion.md
```

一键入口（同一入口脚本；默认输出到上述两个报告路径；缺依赖/权重非零退出且不写报告）：

```bash
bash scripts/rerank_eval.sh --device cpu --cache-dir D:/model-cache/huggingface
```

模型：embedding `BAAI/bge-large-zh-v1.5`，reranker `BAAI/bge-reranker-base`，`alpha=0.7`，
`candidate_depth=50`，golden 68 / chunks 459（未改 gold / 语料 / 分母）。

输入摘要：

- golden `8e6b7584254b1008f530be2d19bb231e35e61dfcacc3babb12b7ab2742a64d27`
- chunks `9024ee4e9c4f0ec57bfe089562ef0c844eb2ddd4e1d2e40b200acde779c11418`
- thresholds `2179bd6bb7e41477fcff6da111214015e97ac9f08e211dd3e1c23368c462dc46`

## 三档对照（整体 + 语义分组）

Recall@5 = 每题 Top-5 命中的期望 doc 数 / 该题期望 doc 数（对 68 题取均值，不改分母）；
MRR = 首个命中期望 doc 的排名倒数（对 68 题取均值，全候选排名）。
exact = 34 精确错误码题，semantic = 34 口语化语义题。

| 档位 | 整体 Recall@5 | 整体 MRR | exact Recall@5 | exact MRR | semantic Recall@5 | semantic MRR |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| baseline（bge-large-zh-v1.5 余弦） | 0.7056 | 0.9092 | 0.6858 | 1.0000 | 0.7255 | 0.8184 |
| pure_rerank（Top-50 按 BGE 原始分） | 0.8181 | 0.8933 | 0.8716 | 1.0000 | 0.7647 | 0.7866 |
| fusion（alpha=0.7） | 0.7581 | 0.9065 | 0.7368 | 1.0000 | 0.7794 | 0.8129 |

观察（负结果照登）：

- 纯重排相对 baseline 整体 MRR 下降 `-0.0159`，复现了 2026-12-13 实验「纯重排伤 MRR」的方向；
- 融合档 Recall@5 比 baseline 高 `+0.0525`，MRR 比纯重排高 `+0.0132`，但仍比 baseline 低 `-0.0027`；
- exact Top-1 在三档均为 `1.0000`（未回退）；exact Recall@5 融合低于纯重排（0.7368 vs 0.8716）。
- 按契约，融合档 MRR 不低于基线是硬门槛；本次**未达到**，因此不改 alpha/判据/gold，默认保持关闭。

## 延迟实测（单查询 / 并发分开）

| 档位 | 单查询 P50 ms | 单查询 P95 ms | 均值 ms |
| --- | ---: | ---: | ---: |
| baseline | 282.29 | 599.42 | 323.36 |
| pure_rerank | 17092.23 | 25744.93 | 33295.18 |
| fusion | 17092.25 | 25744.98 | 33295.26 |

- 并发 4 / 样本 8（fusion 重排）：P50 `60463.93ms`、P95 `76981.38ms`。
- 环境：**CPU**（`device=cpu`；本机 RTX 3050 Ti 仅 4GB 显存、可用约 1.9GB，未启用 GPU）。
  延迟绝对值不可与 2026-12-13 Colab GPU 的 `~595ms/query` 直接比较；但按预冻结预算
  （单查询 P95 ≤ 800ms、4 并发 P95 ≤ 2500ms）本次均 **FAIL**。
- 超预算降级开关已由 Java 单测锁定（见下）：BGE 超时/非 2xx/畸形响应不会返回 5xx，
  回退既有精排；既有精排再失败回退 RRF。

## 门禁结论

判据文件 `offline/eval/rerank_thresholds.json` 在运行前冻结，本次未修改：

| 判据 | 实测 | 门槛 | 结果 |
| --- | ---: | --- | --- |
| exact Top-1 不回退 | no_regression | no_regression | PASS |
| fusion Recall@5 delta | +0.0525 | >= 0.0 | PASS |
| fusion MRR delta | -0.0027 | >= 0.0 | FAIL |
| 单查询 fusion P95 | 25744.98 ms | <= 800 ms | FAIL |
| 4 并发 fusion P95 | 76981.38 ms | <= 2500 ms | FAIL |

**总判定：FAIL；脚本非零退出并建议默认关闭（off）。**

## 与 2026-12-13 Colab 实验的口径差异

本次复跑与历史实验共享：459 chunks / 68 golden、`bge-large-zh-v1.5` 向量召回、
`bge-reranker-base` 对 Top-50 候选做 chunk 级交叉编码、`alpha=0.7` 的 min-max 融合、
整体 Recall@5 / MRR 均值口径。

差异（必须随数字一起读）：

1. **baseline 是 dense 余弦召回**：复跑脚本直接对 459 个 chunk 向量算余弦并取 Top-50 候选，
   不包含线上 ES 词法腿、RRF 融合与时效降权；因此融合基础的 `base` 是余弦分而非 RRF 分。
   这隔离了「embedding 召回之后 reranker 的增量」，但与线上 `HybridSearchService` 的绝对指标不可直接比较。
2. **golden 的 expected_docs 是 doc 级 ID**：复跑取 Top-5 chunk、映射为 `doc_id` 后与期望
   文档集合求交（同一文档多个 chunk 进入 Top-5 不会重复计命中）。历史 Colab 的
   `0.873 / 0.920` 基线未随仓库入库，其 Top-K 聚合细节无法逐行核对；本次 baseline 为
   `0.7056 / 0.9092`（MRR 接近，Recall@5 较低），差异已在此书面登记，**不将历史数字当成本次复现结果**。
3. **硬件不同**：历史实验在 Colab GPU 上测得约 595ms/query；本次为本机 CPU 复跑，
   延迟仅用于检验「在当前声明预算下能否放行」，不应外推为 GPU 延迟。

## 开关与降级（运维）

见 [OPS.md](../../OPS.md) §16：`BGE_RERANK_ENABLED` 默认 `false`；`BGE_RERANK_ALPHA` 默认 `0.7`；
`BGE_RERANK_TOP_K` 默认 50；sidecar 默认 `http://127.0.0.1:8077`；
`BGE_RERANKER_TIMEOUT_MS` 默认 800。模型权重只从仓库外 `HF_HOME` / `--cache-dir` 加载。

## 开关关闭回归证明（实现方自检，非独立验收）

- **行为等价**：`BgeRerankFusionTest.switchOffKeepsLegacyRerankAndNeverCallsBge` 断言关闭时
  BGE 零交互、走既有精排顺序、`fusionScore` 恒为 0、`topRelevance` 仍取既有精排 Top-1 分；
  实现里关闭时 `rerankStage` 的候选深度仍为既有 `rerankTopK=20`，代码路径与改造前一致。
- **快路径**：`exactCodeFastPathStillSkipsBothRerankers` 断言精确错误码命中时 BGE 与旧精排均零调用、
  Top-1 不变。
- **失败降级**：`bgeFailureFallsBackToLegacyRerank`、`incompleteBgeScoresFallBackInsteadOfProducingPartialOrder`、
  `bgeAndLegacyFailureFallBackToRrfWithSingleFailureMetric`，以及 `BgeRerankClientTest` 的
  非 2xx、畸形/不完整分数与超时四条封闭失败用例。
- **全量回归**：`mvn -B test` 全绿（详见 PR 的测试结果）；`python -m pytest offline/tests -q`
  中除本机 `bash` 环境说明外全绿，新增的 `test_rerank_fusion.py` / `test_rerank_server.py` 全绿。
  > 本机 `C:\Windows\System32\bash.exe` 指向无发行版的 WSL（`test_obs_cycle.py` 会失败）；
  > 把 `E:\Git\bin` 置于 PATH 后全量 pytest 通过（仅 doc_numbers 在文档更新前曾红，现应绿）。

## 边界与重开

- 本次复跑只证明「在当前 CPU 环境 + 预冻结判据下不能开启」，不证明 BGE 在 GPU 生产环境无价值；
- 开启前需要：满足延迟预算的 sidecar 部署证据 + 独立 Codex 验收 + Shing 书面签收；
- 不得为变绿修改 `offline/eval/rerank_thresholds.json`、golden、chunks、分母或 alpha 默认值。
