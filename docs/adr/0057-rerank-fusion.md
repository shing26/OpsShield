# 可选 BGE 融合重排：保留 RRF 信号，默认关闭，先离线取证再谈开启

## 上下文

2026-12-13 的 Colab 实验（未入库）在 OpsShield 语料（459 chunks / 68 golden）上对比了三档：
`bge-large-zh-v1.5` 向量基线 Recall@5 0.873 / MRR 0.920；chunk 级
`bge-reranker-base` 纯重排会伤 MRR；而把 rerank 分与 RRF 分按 `alpha=0.7` 融合后
Recall@5 0.9211 / MRR 0.9262，50 候选约 595ms/query。结论有两层：交叉编码器
有增量，但不能把向量/RRF 的召回排名整个丢掉；同时延迟预算是真约束，不能因为质量增益就默认开启。

仓库当时只有 DashScope/mock 精排（`RerankClient`），没有 BGE 二阶段能力，也没有可复跑的
三档对照与门禁。若直接在线路里接一个默认开启的模型调用，等于把一次未在仓库内复现的实验
变成生产默认路径，且权重、GPU 与超时风险都不受控。

## 决策

1. **在 RRF 之后、时效降权与 Top-K 裁剪之前增加可选二阶段融合重排**：
   `HybridSearchService` 在 `BGE_RERANK_ENABLED=true` 时取 RRF 前 `BGE_RERANK_TOP_K`（默认 50）
   个候选，调用 BGE sidecar 得到每候选交叉编码分，按
   `alpha * minmax(BGE) + (1 - alpha) * minmax(RRF)` 排序。`alpha` 默认 `0.7`，
   范围 `[0,1]`，`0` 等价 RRF、`1` 等价纯重排；min-max 对退化分数（全相等）统一给 0，
   不凭空造区分度。排序键固定为 fusion 降序 → RRF 降序 → BGE 降序 → chunkId，保证确定性。
2. **保留原始分，不篡改既有字段语义**：`ScoredChunk.Scores` 增加 `fusion`（默认 `0`），
   响应 JSON 增加 `fusion_score`；`rerank_score` 仍是 BGE 原始分，`rrf_score` 不变。
   关闭开关时 `fusion_score` 恒为 `0`，旧字段、排序、降权与门控行为与改造前一致；
   旧 4 参 `Scores` 构造保留。
3. **默认关闭，回滚与降级分开**：`BGE_RERANK_ENABLED=false` 时完全不调用 BGE，
   仍走既有 DashScope/mock 精排。开启后 sidecar 未配置、超时、非 2xx、响应缺字段/长度不符/
   非数值时不得把请求打成 5xx：回退既有 `RerankClient`；既有精排再失败才回退 RRF 顺序。
   任一回退记 `aiops.rerank.fail`，同一次请求最多记一次。精确错误码快路径保持在两套重排之前。
4. **模型权重不进仓库**：BGE 通过可选 Python sidecar（`offline/rerank/server.py`）提供
   `GET /healthz` 与 `POST /rerank`，权重从仓库外 `HF_HOME` / `--cache-dir` 加载；
   依赖或权重不可用时明确返回 `503 model_unavailable`，不伪造 BGE 结果。
   Java 主服务只依赖约定的 HTTP 协议，不引入 Maven 大依赖。
5. **评测门禁先冻结再运行**：`offline/eval/rerank_thresholds.json` 在复跑前写明
   `alpha=0.7`、候选深度 50、融合 Recall@5/MRR 不低基线（delta ≥ 0）、exact Top-1 不回退、
   单查询 P95 ≤ 800ms、4 并发 P95 ≤ 2500ms。`scripts/rerank_eval.sh` 在原始
   459 chunks / 68 golden 上输出 baseline / pure_rerank / fusion 三档整体与 exact/semantic
   分组指标、单查询与并发延迟；任一判据失败以非零退出并建议默认关闭。不得改 gold、分母或判据换绿。
6. **负结果照登**：复跑结果、硬件/口径差异与门禁结论落在
   [docs/ops/rerank-fusion.md](../ops/rerank-fusion.md) 与
   `offline/eval/reports/rerank_fusion.{json,md}`；未达门禁则保持默认关闭。

## 否决项

- **不换向量库、不换 embedding 模型**：本项只在既有召回之后加可选重排，`bge-large-zh-v1.5`
  只用于离线复跑，不替换线上 DashScope embedding。
- **不以纯重排作默认**：2026-12-13 实验已显示纯重排伤 MRR；融合保留 RRF 信号，`alpha<1` 是默认区。
- **不在没有延迟与质量证据时默认开启**：本机 CPU 复跑若超出 800ms/2500ms 预算，
  结论就是默认关闭并保留开关，等有 GPU/sidecar 扩容证据再另开评审。
- **不把权重大模型放进 Git 或镜像构建**：离线降级路径必须明确可用，不静默 mock BGE。
- **不为了通过而改 golden / 分母 / 阈值**，也不把实现方自检写成独立验收结论。

## 后果

- 检索响应多一个 `fusion_score` 字段；旧客户端忽略即可，关闭时值为 `0`。
- 开启 BGE 会增加一次外部推理调用与 sidecar 运维面（模型缓存、健康检查、超时）；
  失败回退保证可用性，但回退期间的排序质量退回既有精排或 RRF，指标上以 `aiops.rerank.fail` 可见。
- 同一次查询最多使用 50 候选而非既有 20，开启档的既有精排回退也按这 50 个候选评分；
  关闭档保持既有 Top-20 不变。
- 复跑脚本需要可选依赖与仓库外权重；无依赖/无权重时非零退出且不写报告，避免假绿。

## 重开条件

当有可复现的 GPU/生产侧 sidecar 证据满足延迟预算，且独立验收确认融合档 Recall@5/MRR
不低于基线、精确码 Top-1 不回退时，再由 Shing 评审是否调整默认开关或 `alpha`/候选深度。
