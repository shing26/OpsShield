# 验收契约：OS-RERANK-1 OpsShield 融合重排

> 判定：**必须走链路**——会改变检索业务排序、配置契约与评测门禁。
>
> 批准：Shing 于 2026-12-22 02:11 HKT 在 Muse 聊天批准。冻结基线：`17a408d25edfde7992d563cb85afaf8470efb56f`。
>
> 生成与裁决分离：本文件先于实现提交；实现位于独立 worktree / 分支 `shing26/os-rerank-1`；
> 验收由独立 Codex 会话按本契约复跑，实现方不自宣通过。

## 背景

2026-12-13 Colab 实验：OpsShield 459 chunks、68 golden queries，bge-large-zh-v1.5 基线
Recall@5 0.873 / MRR 0.920；chunk 级 bge-reranker-base 融合 alpha=0.7 时 Recall@5 0.9211 /
MRR 0.9262，50 chunks 约 595ms/query；纯重排伤 MRR。实验未进仓库。本任务将二阶段融合重排、
可复跑评测与门禁、ADR 与状态文档落进仓库；模型权重不入库。

## Allowed paths

- `plans/os-rerank-1.md`（本契约）
- `src/main/java/com/opspilot/llm/BgeRerankClient.java`
- `src/main/java/com/opspilot/retrieval/HybridSearchService.java`
- `src/main/java/com/opspilot/retrieval/ScoredChunk.java`
- `src/main/java/com/opspilot/config/OpsPilotProperties.java`
- `src/main/java/com/opspilot/config/StartupConfigSummary.java`
- `src/main/java/com/opspilot/gateway/SearchController.java`
- `src/main/resources/application.yml`
- `.env.example`
- `src/test/java/com/opspilot/config/OpsPilotPropertiesValidationTest.java`
- `src/test/java/com/opspilot/retrieval/HybridSearchServiceTest.java`
- `src/test/java/com/opspilot/retrieval/BgeRerankFusionTest.java`
- `src/test/java/com/opspilot/llm/BgeRerankClientTest.java`
- `offline/rerank/`
- `offline/eval/rerank_fusion.py`
- `offline/eval/rerank_thresholds.json`
- `offline/eval/reports/rerank_fusion.json`
- `offline/eval/reports/rerank_fusion.md`
- `offline/tests/test_rerank_fusion.py`
- `offline/tests/test_rerank_server.py`
- `scripts/rerank_eval.sh`
- `docs/adr/0057-rerank-fusion.md`
- `docs/ops/rerank-fusion.md`
- `README.md`
- `OPS.md`
- `docs/CONTEXT.md`
- `docs/repo-map.md`

**登记为不得改动**：`offline/eval/golden_dataset.jsonl`、`offline/corpus/chunks.jsonl`、
`offline/eval/reports/eval_report.*`、`offline/eval/reports/PROVENANCE.json`。

## Acceptance criteria

- [ ] **AC-1 二阶段模块。** ES+Qdrant 双路召回与 RRF 之后，可选调用 BGE-Reranker；
      融合分为 `alpha * minmax(rerank) + (1-alpha) * minmax(base)`，`alpha` 默认 `0.7`、
      范围 `[0,1]`、可配置；开关默认关闭，关闭时保留改造前的精排/降级/降权顺序与分数。
- [ ] **AC-2 快路径不变。** 查询含精确错误码且 ES Top-1 命中该码时，不调用 BGE 或云端
      Rerank；非快路径命中后保留精确码 Top-1 回归测试。
- [ ] **AC-3 运行期降级。** BGE 服务未配置/超时/非 2xx/响应不完整时不得返回 5xx：
      回退现有 RerankClient，现有精排再失败则回退 RRF；回退记 `aiops.rerank.fail`。
      模型权重不进入仓库，可选 Python sidecar 从外部缓存加载；依赖或权重缺失时明确报
      `model_unavailable`，不伪装 BGE 成功。
- [ ] **AC-4 一键评测。** `scripts/rerank_eval.sh` 在 459 chunks、原 68 golden queries 上
      不修改 gold/分母，输出基线、纯重排、融合三档的整体、exact、semantic Recall@5 与 MRR，
      以及单查询和并发延迟；复跑口径与 2026-12-13 实验一致；任何差异写入报告。
- [ ] **AC-5 固定门禁。** `offline/eval/rerank_thresholds.json` 在运行前写明判据：
      精确码 Top-1 不降；融合 Recall@5/MRR 不低于基线；BGE 50 chunks 单查询 P95 与
      4 并发 P95 不超过延迟预算。任一失败脚本非零退出并输出“建议默认关闭”，不得改判据、
      gold 或分母；阈值文件只允许在独立评审后修订。
- [ ] **AC-6 回归与测试。** 新增 Java/Python 测试覆盖 alpha 边界、关闭等价、快路径、
      BGE 正常/超时/畸形响应回退、门禁失败与不改 gold；既有测试断言不得删弱。
      `mvn -B test` 与 `python -m pytest offline/tests -q` 全绿，CI 配置不放宽。
- [ ] **AC-7 ADR 与状态。** ADR 说明为什么选择融合而非纯重排、归一化与 alpha、延迟预算、
      默认关闭策略、回滚开关；README/OPS/状态文档记录开关、实测负结果与已知边界。
- [ ] **AC-8 范围与证据。** 变更只在 Allowed paths；`git status --short` 干净；
      PR 描述包含 HEAD SHA、复跑命令/表、开关关闭回归证明与测试/CI 结果，并标注
      “未经 Shing 批准不合并”。

## Verification commands

环境前置：JDK 21、Maven、Python 3.11；实际 BGE 复跑还需
`python -m pip install -r offline/rerank/requirements-bge.txt`，权重由 Hugging Face /
ModelScope 缓存拉取，禁止复制进仓库。

```bash
git rev-parse HEAD
git status --short                                           # 须为空
git diff --name-only origin/main...HEAD                      # 对照 Allowed paths
git diff --check

mvn -B -Dtest=OpsPilotPropertiesValidationTest,HybridSearchServiceTest,StalenessDecayRankingTest,BgeRerankFusionTest,BgeRerankClientTest test
mvn -B test

python -m pytest offline/tests/test_rerank_fusion.py offline/tests/test_rerank_server.py -q
python -m pytest offline/tests -q

# AC-3：sidecar 无模型时必须明确失败；Java 单测锁定非 2xx/超时/畸形响应回退
python -m pytest offline/tests/test_rerank_server.py -q

# AC-4/AC-5：真实 BGE 复跑 + 离线门禁；无模型/依赖时须非零退出，不得伪造结果
bash scripts/rerank_eval.sh
python offline/eval/rerank_fusion.py \
  --thresholds offline/eval/rerank_thresholds.json \
  --out-json offline/eval/reports/rerank_fusion.json \
  --out-md offline/eval/reports/rerank_fusion.md

# AC-6/AC-8：现有离线护栏与 CI 同口径检查
python offline/doc_numbers.py --check
python scripts/check_public_copy.py --check
bash scripts/production_gate.sh --fast
git status --short                                           # 仍须为空
```

## Forbidden

- 不换向量库、不换 embedding 模型、不同时改 Aftercare；不触碰登记为不得改动的语料、
  golden、历史评测报告与 provenance。
- 模型权重/大模型缓存不得进入仓库或提交；不得把 mock/词法打分冒充 BGE 结果。
- 不改/删/弱化既有断言，不跳测试不登记，不关 lint/typecheck 消警；不为变绿改 gold、
  分母、alpha 或门禁判据。
- 不把未独立验收的自检写成验收结论；不绕过 Shing 签收；PR 未经批准不得合并、不得部署。
- 不在没有性能证据时把融合开关改为默认开启；不得把精确码快路径改成重排后再保位。

## 契约修订记录

- 无。冻结后仅 Planner 可按规范记录修订。
