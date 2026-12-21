# OS-RERANK-1 可选 BGE 重排

本目录提供仓库内可复跑的二阶段 BGE 重排与融合逻辑。模型权重不入库：
`BAAI/bge-large-zh-v1.5` 与 `BAAI/bge-reranker-base` 由 Transformers 从仓库外的
`HF_HOME` / `--cache-dir` 拉取。未安装可选依赖或拿不到权重时，sidecar 返回
`503 model_unavailable`，主服务回退既有精排；不得用 mock 冒充 BGE 结果。

## 安装与启动 sidecar

```bash
python -m pip install -r offline/rerank/requirements-bge.txt
python offline/rerank/server.py --host 127.0.0.1 --port 8077 \
  --model BAAI/bge-reranker-base --cache-dir D:/model-cache/huggingface
```

默认只监听环回。协议：

- `GET /healthz` → `{"status":"ok","model":...,"loaded":bool}`
- `POST /rerank`，请求 `{"query":str,"documents":[str,...]}`，
  响应 `{"model":...,"scores":[float,...]}`；scores 与 documents 等长同下标。

## 主服务开关

```bash
BGE_RERANK_ENABLED=true
BGE_RERANK_ALPHA=0.7
BGE_RERANK_TOP_K=50
BGE_RERANKER_URL=http://127.0.0.1:8077
BGE_RERANKER_TIMEOUT_MS=800
```

默认 `BGE_RERANK_ENABLED=false`。关闭时仍走既有 DashScope/mock 精排；开启后融合分为
`alpha * minmax(BGE) + (1-alpha) * minmax(RRF)`。精确错误码快路径保持在重排之前。

## 复跑与门禁

```bash
bash scripts/rerank_eval.sh
```

脚本在原始 459 chunks / 68 golden 上输出 baseline / pure_rerank / fusion 三档整体、
exact、semantic 的 Recall@5 与 MRR，以及单查询和 4 并发 P95。门禁判据冻结在
`offline/eval/rerank_thresholds.json`；融合低于基线或超延迟预算会非零退出并建议默认关闭。
