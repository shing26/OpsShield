# FROZEN CONTRACT — B28-SLO-OBS
SLO 观测口径补强（TTFT 观测数 / 桶区间 / 来源分层）（item 232）

## 冻结前提

- Owner 书面裁决（item 233 e3836，2026-12-18）：B28 Q1–Q5 **全取推荐项**；范围 = item 232 的 R1–R6 + 五项裁决。
- 冻结基线：`a335b5ffa56c91af318b72bc26c7c0db9491b46a`（远端 main 实测，含 B26 合入的 obs 闭环脚本/渲染器/25 条测试/README 726 派生计数/12-24 19-30 真值）。开工第一步必须重查远端 main；若不等于该 SHA，立即停止并回报，不自行 rebase、不改方案。
- 证据：B27 `C:/Users/Shing/AppData/Local/Temp/b27-ttft-recon-report.md`；B28 `C:/Users/Shing/AppData/Local/Temp/b28-slo-obs-recon-report.md`。
- 裁决逐条落定：
  - **Q1 仅增诊断列**：旧 `sli.ttft_p50/p95/p99` 键、值、渲染行与 `P95 < 3s` 判据零改动；新字段只作诊断行/诊断字段；历史可比性不变。
  - **Q2 本批并列诊断展示精确 3.0s 桶**：新增 `aiops_ttft_slo_seconds_count` 与 `le="3.0"` 分子查询，展示“窗口内 ≤3.0s 占比 (n=…)”；标注诊断/参考、非 30d 看板 SLI；旧 P95 行与判据保留；`count=0`/桶缺失写“无数据/口径不可用”；不改 ADR-0055、不改 `OPS.md` 承诺行、`plans/o-p1-monitoring-slo.md` 的 `≤ vs <` 说明零改动；报告须写明 `le` 包含边界与 `<` 的既有边界差及报告窗口 ≠ 看板 30d。
  - **Q3 采样脚本机器标记 + 报告侧归因**：`scripts/live_concurrency.py` 输出增加顶层 `traffic_source:"live_concurrency"`（可选把 `aiops_ttft_seconds_count`/`aiops_ttft_slo_seconds_count` 增量加入样本内计数器）；报告侧用既有 `aiops_llm_calls_total` 与样本的 `metrics_delta`/`started_at` 做解释性归因。**不改** OpsMetrics 标签、ChatRequest.source 枚举、AuditService、Java 代码。
  - **Q4 关单边界零改动**：`check_observation.py` 零 diff、不读 sli、退出码语义不变、不阻断 #56 关单；诊断标注放在周报/月报 §1 紧邻 TTFT 行；§5 仍是人工结论与签收位，机器不自动写 §5；TTFT 口径不足既不授予也不阻断 #56 关单，关单仍按 B26 Q5 四条件。
  - **Q5 向后兼容 schema 1.1**：加法式字段；旧周报 JSON（含 `12-03` 的 NaN、缺新字段）不被修改、仍可被 `check_observation.py` 读取且判定/退出码不变；缺字段/非有限 → 渲染“无数据”、JSON 写 `null`（或字段缺省），**不补 0、不估算、不改退出码**；新输出为标准 JSON（不得含 `NaN`/`Infinity` token）。回退 = revert 单个生成器变更，无数据迁移。

## 交付物（Implementer 在独立 worktree / PR 中完成）

1. `plans/b28-slo-obs.md`：本冻结契约的仓库内副本（标题可加 Markdown `# `，其余规范条款逐字一致）。正文不得实质改动；若发现与 owner 裁决冲突，停止回报。
2. `offline/slo_report.py`：
   - `SLI_QUERIES` 增加诊断查询：`aiops_ttft_seconds_count` 增量、`aiops_ttft_slo_seconds_count` 增量、`aiops_ttft_slo_seconds_bucket{le="3.0"}` 增量分子；Prometheus 单查询失败仍按既有 warnings 语义，不新增硬失败。
   - 周报/月报 JSON 在 `sli` 下新增**可选**诊断键（建议 `ttft_samples`、`ttft_bucket_lower/upper`、`ttft_slo_count`、`ttft_slo_le_3s_ratio`、`ttft_sample_note`；命名在实现中确定并写入契约执行说明），旧三键零改动；缺数据写 `null`，不写 0。
   - `render` 在 §1 TTFT 行后新增**诊断行**：观测数 N、桶区间或“单桶插值”、样本不足标注（N < `SloProperties.minSamplesForConfidence=1000` 对应口径时标注“样本不足，仅作诊断”）、≤3.0s 占比与 n；“TTFT 观测口径说明（机器生成，非判据）”措辞必须明确非 30d 看板 SLI、新直方图自 12-09 起才有数据、`le` 与 `<` 的既有边界差。旧 `P50/P95/P99` 行与 `P95 < 3s` 文案逐字保留。
   - `_fmt` 修复 NaN→“无数据”；`json.dumps` 使用 `allow_nan=False` 或等价处理，保证新产物标准 JSON。
   - `load_samples` 容忍新可选字段但不用于 PASS 判定；`judge_sample` 零改动。
3. `scripts/live_concurrency.py`：输出 schema 增加顶层 `traffic_source: "live_concurrency"`；可选把两个 TTFT `_count` 增量加入 `COUNTERS` 采样（若加，必须保持默认拒绝覆盖与 `judge_sample` 判据不变）。不改请求体 `source:"manual"`、不改 `started_at`、不改产物命名规则。
4. 测试（只新增断言，不改/删/弱化既有断言）：
   - `offline/tests/test_slo_report.py`：新字段渲染/JSON 合法性/NaN→无数据/单桶标注/缺字段旧格式兼容。
   - `offline/tests/test_slo_obs_contract.py`（新建）：R5 回归锁——固定旧周报 JSON 哈希（`12-03/12-06/12-09/12-15` 与 `archive/**`、`live-concurrency-*.json`、`production-gate.md`、`check_observation.py`）零改动；混合目录（旧格式+新格式+缺字段+NaN）跑 `check_observation` 聚合结果与基线一致且退出码仍为 2（当前真值 12/24、19/30）。
   - `offline/tests/test_live_concurrency.py`：新顶层字段存在且旧字段不变、拒绝覆盖仍生效。
   - `offline/tests/test_obs_cycle.py`（B26 现有）：仅 additive——诊断字段存在时 `render_issue56_comment.py` 可透传/不报错；现有断言零改动。
   - `offline/tests/test_check_observation.py`：仅当 R5 混合目录用例需要时 additive；既有断言零改动。
5. `scripts/render_issue56_comment.py`：仅最小兼容改动——`_fmt` 同步 NaN→“无数据”；对新增诊断键存在时可原样展示/或不展示均可，但**不改变** `ttft_p95 > 3.0` 的边界句与“非 0 不写绿”逻辑；不调用 `gh`、不关单。
6. 文档（最小同步，不改承诺/判据）：
   - `docs/ops/gate6-7-30day-observation.md`：仅追加 §9（新诊断字段口径与 Q1–Q5 裁决摘要），§0–§8 逐字不变。
   - `docs/ops/observation-automation.md`：仅当 §7 TTFT 边界项需引用新诊断行时同步一句；不改 automation 约束/关单口径。
   - `OPS.md` §11：仅追加观测口径备注，承诺行 `P95 < 3s` 与数字零改动。
   - `docs/repo-map.md`：仅当新脚本/测试描述需要最小登记；不得借机补记 B26 遗留脚本。
   - `README.md`：仅派生测试计数（`:18` badge + alt、`:415` 正文）与必要 registry 引用数同步；G1 现状行禁止写绿。
   - `offline/doc_numbers.json`：仅当措辞变化导致 registry pattern 失配时最小同步；禁止删项/放宽 pattern。

## Allowed paths（仅这些可写）

- `plans/b28-slo-obs.md`
- `offline/slo_report.py`
- `offline/tests/test_slo_report.py`
- `offline/tests/test_slo_obs_contract.py`（新建）
- `offline/tests/test_live_concurrency.py`
- `offline/tests/test_obs_cycle.py`（仅 additive）
- `offline/tests/test_check_observation.py`（仅 additive，若需要）
- `scripts/live_concurrency.py`
- `scripts/render_issue56_comment.py`（仅 NaN 防护/诊断透传）
- `docs/ops/gate6-7-30day-observation.md`（仅追加 §9）
- `docs/ops/observation-automation.md`（仅 §7 一句同步，若需要）
- `OPS.md`（仅 §11 追加备注）
- `docs/repo-map.md`、`README.md`、`offline/doc_numbers.json`（仅计数/registry 最小同步）

## Forbidden（硬边界）

- 不改 `scripts/check_observation.py`；不改 SLO 阈值、`docs/adr/**`、`plans/o-p1-monitoring-slo.md`、`OPS.md` 承诺行、`docs/CONTEXT.md` 术语定义。
- 不改/删/移动任何旧 `docs/ops/slo-weekly-*`、`docs/ops/slo-monthly-*`、`docs/ops/live-concurrency-*.json`、`docs/ops/archive/**`、`docs/ops/production-gate.md`、`docs/ops/evidence/**`。
- 不改 `src/main/**`（含 OpsMetrics/ChatOrchestrator/ChatRequest/AuditService/SloService/application.yml）、`ops/alerting/**`、`docker-compose.yml`、`.github/workflows/ci.yml`、`scripts/daily_stack.sh`、`scripts/register_daily_task.ps1`、`scripts/install_windows_tasks.ps1`、`scripts/obs_weekly_cycle.sh`、`scripts/obs_monthly_cycle.sh`。
- 不在实现 PR 中生成任何新 `docs/ops/slo-*`/`live-concurrency-*` 产物；不运行 `daily_stack.sh`/`obs_*_cycle.sh`/`live_concurrency.py` 的实采样路径；不 push main。
- 不调用 `gh issue comment/close`、不创建/改 automation、不改 #56、不关单。
- 不读/写 `.env`、token、口令；证据/日志不含凭据。
- 不删/弱化断言、不跳测试、不关 lint/typecheck、不自宣验收通过、不合并 PR。

## Acceptance criteria

1. 契约副本落在 `plans/b28-slo-obs.md`，Q1–Q5 裁决逐条记录；基线冻结 SHA 为 `a335b5f`，开工前重查一致。
2. Q1：旧 `ttft_p50/p95/p99` 键、值、渲染行、`P95 < 3s` 文案零改动；新字段仅诊断。
3. Q2：新报告展示 `≤3.0s 占比（n=…）` 并标注诊断/非看板 SLI；`count=0`/桶缺失写“无数据/口径不可用”；ADR 与阈值零改动。
4. Q3：样本 JSON 新增顶层 `traffic_source`，旧字段/命名/判据不变；报告侧可用既有信号做解释性归因；指标标签与 Java 枚举零改动。
5. Q4：`check_observation.py` 零 diff；周报/月报 §5 仍人工填写；TTFT 口径不足不授予也不阻断关单。
6. Q5：旧证据零改动；混合目录（旧+新+缺字段+NaN）下 `check_observation` 聚合与退出码同基线（exit 2，12/24、19/30）；新 JSON 无 `NaN`/`Infinity`。
7. 所有门闩命令绿；派生计数同步；实现方仅报 HEAD SHA、`git status --short`、命令与结果，不自宣通过、不合并。

## Verification commands（Verifier 独立重跑）

```bash
git rev-parse HEAD && git status --short
python -m pytest offline/tests/test_slo_report.py offline/tests/test_slo_obs_contract.py offline/tests/test_live_concurrency.py offline/tests/test_obs_cycle.py offline/tests/test_check_observation.py -q
cd offline && PYTHONUTF8=1 python doc_numbers.py --check && cd ..
python scripts/check_public_copy.py --check
bash scripts/production_gate.sh --fast
python scripts/check_observation.py --json
git diff --exit-code a335b5ffa56c91af318b72bc26c7c0db9491b46a..HEAD -- scripts/check_observation.py docs/ops/slo-weekly-2026-12-03.json docs/ops/slo-weekly-2026-12-06.json docs/ops/slo-weekly-2026-12-09.json docs/ops/slo-weekly-2026-12-15.json docs/ops/archive docs/ops/live-concurrency-2026-12-07-c4.json docs/ops/live-concurrency-2026-12-10-c4.json docs/ops/live-concurrency-2026-12-11-c4.json docs/ops/production-gate.md docs/ops/evidence docs/adr plans/o-p1-monitoring-slo.md src/main scripts/daily_stack.sh scripts/obs_weekly_cycle.sh scripts/obs_monthly_cycle.sh .github/workflows/ci.yml
```

补充核对：PR diff 无新增 `docs/ops/slo-*`/`live-concurrency-*` 产物；旧 `P95 < 3s` 文案逐字存在；新 JSON 测试断言无 NaN token；无 `gh`/automation 写、无 main push、无弱断言/跳测试。

## 运行与关单（本 PR 之后，非 Implementer 动作）

- 本 PR 只补观测口径；#56 关单仍按 B26 Q5 四条件，TTFT/TTFT P95 为边界项；item 228 继续跟踪 automation 与证据。
- 若实现期发现 Q1–Q5 推荐前提已变（例如远端 main 已越过 `a335b5f`、或 B26 obs 脚本与诊断字段冲突），立即停止回报 owner，不自行改方案。

## 实现执行说明（Implementer 追加，不改上方冻结条款）

- 新增 `sli` 诊断键（加法式 schema 1.1，`schema` 仍为整数 1）：`ttft_samples`、`ttft_bucket_lower`、`ttft_bucket_upper`、`ttft_single_bucket`、`ttft_sample_note`、`ttft_slo_count`、`ttft_slo_le_3s_count`、`ttft_slo_le_3s_ratio`、`llm_calls`、`ttft_sample_llm_calls`、`ttft_sample_sources`、`ttft_source_note`。缺数据/非有限值一律写 `null`（列表为空 `[]`），不补 0。
- 桶区间查询：`sum by (le) (increase(aiops_ttft_seconds_bucket[{w}]))`（经 `PromClient.query_series` 读取）；只按占用桶推导上下界，单桶时 `ttft_single_bucket=true`，区间在渲染层标注“单桶插值”。
- 样本条目加法式保留 `traffic_source` 与 `llm_calls_delta`（读自样本 `metrics_delta.aiops_llm_calls_total`），不参与 `judge_sample` 判定。
- `scripts/live_concurrency.py` 将 `aiops_ttft_seconds_count`、`aiops_ttft_slo_seconds_count` 加入 `COUNTERS` 采样，并输出顶层 `traffic_source: "live_concurrency"`。
- `scripts/render_issue56_comment.py` 仅做 NaN/非有限值→“无数据”防护，边界判定对有限值仍为 `ttft_p95 > 3.0`，新增诊断键不展示。
