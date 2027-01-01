# 门禁 6/7 补证：30 天观察清单与周报/月报模板

> **用途**：把 [production-gate.md](production-gate.md) 里门禁 6（准入控制）与门禁 7（延迟分位与 SLO）的
> 「黄（部分）」状态，用 **30 天连续运行证据 + 固定周报/月报**推向「绿」。
> **不承诺日期**：这两条只能由真实流量与运行时长回答，代码侧已无待办（判据见 production-gate §2 第 6/7 行）。
>
> 读者：发布决定人、值班 SRE。执行周期：Day 0 准备 → 每日 5 分钟 → 每周一 15 分钟 → 第 30 天收口。

---

## 0. 完成判定（先写清"怎样算绿"）

| 门禁 | 现状 | 转绿需要 | 证据落点 |
|---|---|---|---|
| 6 准入控制 | 黄（部分）：单次 live 20 并发样本通过 | **≥ 20–30 条对照样本**（多并发档 × 加载/对照租户 × 跨周），且 5xx=0、对照租户降级档不亮、429 带 Retry-After | 周报 `docs/ops/slo-weekly-*.md` + `docs/ops/live-concurrency-*.json` |
| 7 延迟分位与 SLO | 黄（部分）：分位与抓取已接线，样本仅 ~24s | **连续 30 天覆盖留存**（覆盖口径：单日 ≥240 个 **up=1** 抓取点——`up=0` 只证明采集器活着，不证明应用指标被采到，2026-11-16 修订）+ 一份固定格式**月报**（含 SLI 表与 SLO 判定） | 月报 `docs/ops/slo-monthly-YYYY-MM.md` + Prometheus 数据 |

**两条门禁都要求**：证据必须能指到「路径 + 时间点 + 可重跑命令」，不接受口头结论（production-gate §1.2）。

两件工具把"手工抄表"换成"一条命令 + 一份可提交的产物"：

| 工具 | 作用 | 产物 |
|---|---|---|
| `offline/slo_report.py` | 读 Prometheus + 并发样本，生成固定格式周报/月报，并给出逐项判定 | `docs/ops/slo-weekly-<末日>.md/.json`、`slo-monthly-<YYYY-MM>.md/.json` |
| `scripts/check_observation.py` | 只读已提交的 `slo-*.json`，对覆盖天数与样本求并集，收口判定 | 终端/JSON 判定（0=绿，1=红，2=观察期未满） |

**连续性为什么按周固化**：Prometheus 保留期是 30 天，第 30 天回看时第 1 天正好在过期边缘。
每周把当周的 `coverage.covered` 写进 `slo-weekly-*.json`，30 天的覆盖由这些文件求并集证明——
不依赖"30 天后 Prometheus 还记得"。同理，样本判定随报表固化：判据变了也只影响新报表，旧证据不被追溯改写。

---

## 1. Day 0：一次性准备（半天）

- [ ] 部署形态确认：live 栈（Redis + ES + Qdrant + 真实 DashScope key），网关以 systemd/compose 常驻；
- [ ] Prometheus 抓取 `opspilot` 目标为 UP，且保留期 ≥ 30 天（`docker-compose.yml` 已设 `--storage.tsdb.retention.time=30d`；
      用 `python offline/slo_report.py --kind weekly --stdout` 核一遍，报表表头会打印实际保留期，不靠读 compose 猜）；
- [ ] 告警规则加载：`ops/alerting/rules/opspilot.yml`（含 `opspilot:slo_*` 记录规则与 burn-rate 告警）；
- [ ] 备份计划任务/服务在跑（门禁 1 已绿，确认仍绿）；
- [ ] 基线快照：
  - `bash scripts/production_gate.sh --fast` 全绿；
  - `python scripts/check_upstream.py` 三路通过（LLM/embedding/rerank）；
  - 一次 `python scripts/live_concurrency.py --concurrency 20 --seconds 10` 基线样本；
- [ ] 建观察 issue（本仓用 GitHub Issues），把 §3 周报模板作为每周评论。

**Day 0 产物**：技术栈与版本、Prometheus 保留期截图/配置、基线样本 JSON、issue 链接。

---

## 2. 每日 5 分钟（建议 cron 09:30 或值班交接时）

| # | 检查 | 命令 / 读法 | 异常动作 |
|---|---|---|---|
| 1 | 进程与就绪 | `curl -fsS localhost:8081/actuator/health/readiness` → `status:UP` | 非 UP：按 runbook「网关不可达」5 分钟判据 |
| 2 | 降级档位 | `aiops_degradation_state`（0=L0,1=L1,2=L2）+ `aiops_inflight` | 常亮 L1/L2 超过 10 分钟：按 runbook「降级常亮」 |
| 3 | 错误面（24h） | `sum(increase(aiops_requests_failed_total[24h]))`；`sum(increase(aiops_admission_rejected_total[24h]))` | 5xx>0 需在周报登记事件；429 属受控背压 |
| 4 | 延迟分位（近 1h） | `histogram_quantile(0.95, sum(rate(aiops_ttft_seconds_bucket[1h])) by (le))`；请求耗时 `aiops_request_seconds` 同法 | TTFT P95 > 3s（SLO 线）记事件 |
| 5 | 备份龄 | `python scripts/check_backup_age.py`（或看 `OpsPilot-Backup` Last Result） | age > 26h 视为备份停摆（门禁 1 复核条件） |
| 6 | 告警送达 | 查收飞书/通知渠道最近 24h 是否有真实告警；无告警属正常，但要确认 `up{job="opspilot"}==1`（周报的覆盖天数也只认 `up=1` 的抓取点） | 抓取目标 DOWN 但面板绿 = 监控失效，按 runbook 人工验证业务面 |
| 7 | 审计链 | `python scripts/verify_audit_chain.py` | 验链失败：立即升级，禁止继续写审计 |
| 8 | 用量行 | `python scripts/daily_usage.py --date yesterday` 追加 `logs/usage.log` | 拒答率超阈值会以非 0 退出并告警 |

> 每日只做"看 + 记"，不在这一步做优化或改配置。任何动作都要留痕（周报"事件与处置"）。

### 2.1 时钟自动化（2026-11-16 起）

"把栈拉起来、验证抓取、周更周报"这一段是确定性的，交给系统计划任务：

- **脚本**：`scripts/daily_stack.sh`——Docker Desktop 未起则拉起并等待 → `docker compose up -d`
  redis/qdrant/elasticsearch/prometheus → 网关未就绪则 `start_gateway.sh` → 校验 readiness、
  `up{job="opspilot"}=1`、保留期 30d → 最近周报距今 ≥7 天则生成并把两份产物提交推送 main。
  幂等：已在跑的不重启。退出码 0/10/20/30/40/50 分段定位失败环节，日志在 `logs/daily-stack.log`。
- **注册**：`powershell -NoProfile -ExecutionPolicy Bypass -File scripts/register_daily_task.ps1`
  注册 Windows 计划任务 `OpsPilot Daily Stack`（每天 09:07，`StartWhenAvailable`；
  卸载：`Unregister-ScheduledTask -TaskName "OpsPilot Daily Stack" -Confirm:$false`）。
- **为什么不用应用内定时任务**：2026-11-07 起它连续 9 次失败——任务绑定的模型 id 被下线后，
  在"选模型"一步静默死掉（每天只留一条 failed run），门禁 7 时钟停摆到 11-16 才被发现。
  换成本地脚本后不依赖任何模型，成与不成只看退出码与日志。
- 表 1–8 项的人工"看 + 记"仍按 §2 执行；本自动化只保证"机器在跑、证据在固化"。

---

## 3. 每周一 15 分钟（周报模板，复制到观察 issue）

### 3.1 本周证据采集（固定 3 组准入样本 + 一条命令出周报）

每组 = 一次加载压测 + 一次对照租户探测，共 6 条对照记录；4 周累计 ≥ 24 条（满足门禁 6 的 20–30 条）。

~~~bash
# 三个并发档（4 / 8 / 20），每档 10s
# 默认产物 docs/ops/live-concurrency-<今天>-c<N>.json；同名已存在会拒绝，避免覆盖历史证据
python scripts/live_concurrency.py --concurrency 4  --seconds 10
python scripts/live_concurrency.py --concurrency 8  --seconds 10
python scripts/live_concurrency.py --concurrency 20 --seconds 10

# 生成本周周报（Prometheus 需在跑）：docs/ops/slo-weekly-<末日>.md 与 .json
python offline/slo_report.py --kind weekly
~~~

周报的每个判定都由工具算出，人只负责复核并补"事件与处置"：

- **样本要求 schema 2**：`retry_after_s`（429 是否带 Retry-After）、`degradation.state`（压测后降级档）、`metrics_delta`（计数增量）。
  旧 schema 1 样本缺后两项，工具判 `UNPROVEN`（证明不了 ≠ 通过），不计入 24 条——旧样本原地保留，不追溯改写。
- **单样本判定**：加载租户出现 429、5xx=0、对照租户全 200 且降级档 L0、429 全部带 Retry-After → `PASS`；
  任一硬判据不满足 → `FAIL`；缺字段 → `UNPROVEN`。
- **读不到就写"无数据"**：Prometheus 没有序列时报表写"无数据"，不补 0——没接线不能被渲染成零故障。
- **末日未完结不判**：报表只判已满 24h 的 UTC 日。生成时若窗口末日还没过完，窗口自动裁到上一日，
  `window.requested_end` 记原始请求末日，notes 里留一条"末日未完结"。理由：Prometheus 把未来的
  求值时间钳到"现在"，对未完结的日子求覆盖会写出一个几小时内就翻转的数字（2026-11-16 实测）。

PromQL 底稿（报表 §1/§2 即由这些查询算出；需手工核对时用）：

~~~promql
sum(increase(aiops_requests_total[7d]))
sum(increase(aiops_requests_failed_total[7d]))
sum(increase(aiops_admission_rejected_total[7d]))
histogram_quantile(0.95, sum(rate(aiops_ttft_seconds_bucket[7d])) by (le))
histogram_quantile(0.99, sum(rate(aiops_ttft_seconds_bucket[7d])) by (le))
max_over_time(aiops_degradation_state[7d])
max_over_time(aiops_inflight[7d])
~~~

> 周报产物直接提交仓库，表格数字以产物为准、不手抄；§3.2 的模板只在观察 issue 里补"事件与处置"与结论时用。

### 3.2 周报模板

~~~markdown
## 门禁 6/7 观察周报 · Week N（YYYY-MM-DD ~ YYYY-MM-DD）

**窗口**：N 天；部署 commit：<sha>；后端：live(dashscope)；Prometheus 保留期：30d

| 指标 | 本周 | 累计（Day 0 起） | SLO/判据 | 结论 |
|---|---|---|---|---|
| 请求总数 | | | — | |
| 5xx / 连接错误 | | | =0 | |
| 429（准入拒绝） | | | 有背压、非故障 | |
| 可用性（剔除 429） | | | ≥ 99.5% | |
| TTFT P50 / P95 / P99 | | | P95 < 3s | |
| 请求耗时 P95 / P99 | | | 观测项 | |
| 降级档位时长（L1/L2） | | | 事件驱动 | |
| 缓存命中率（L1/L2） | | | 观测项 | |
| 错误预算燃烧（1h/6h） | | | 无持续 >阈值 | |
| 备份最近成功时间 / age | | | < 26h | |
| 告警送达（次数/场景） | | | 真实到人 | |
| 审计链校验 | | | PASS | |

### 准入对照（本周 3 组，逐组填）

| 组 | 并发 | 加载租户 ok/429/5xx | Retry-After 存在 | 对照租户 ok/429 | 对照租户降级档 | 判定 |
|---|---|---|---|---|---|---|
| c4  | 4 | | | | | |
| c8  | 8 | | | | | |
| c20 | 20 | | | | | |

判定规则：加载租户必须出现 429（否则削峰无效）；5xx 必须为 0；对照租户必须 200 且降级档为 L0；
`aiops_admission_rejected_total` 必须增长（与 429 数一致）；in-flight 不得超过全局 permits。

### 事件与处置（有则填，无则写"无"）

| 日期 | 症状 | 定层（入口/状态/上游/客户端） | 影响面 | 处置 | 留痕 |
|---|---|---|---|---|---|

### 本周结论

- 门禁 6 进度：__/24 条对照样本；未通过项：
- 门禁 7 进度：连续 __/30 天；月报素材是否齐：
- 下周动作（≤3 条）：
~~~

### 3.3 每周还要顺手做的两件事

- [ ] 检索质量抽检（语料未变时每周 1 次即可）：`cd offline && python eval/evaluate.py`，看 `exact.hit@1=1.0`、`jailbreak.leaked=0`；
- [ ] 上游三路健康：`python scripts/check_upstream.py`（欠费/429 会以非 0 退出，避免在已降级系统上核色）。

---

## 4. 第 30 天：月报与门禁复核

### 4.1 月报（一条命令生成，固定格式，存 `docs/ops/slo-monthly-YYYY-MM.md`）

~~~bash
python offline/slo_report.py --kind monthly --month YYYY-MM
~~~

产物含 SLI 表、抓取覆盖天数、保留期与门禁 6/7 判定，均可重跑复现。下面的模板是它的形状：
**数字不要手改**，需要人写的是 §4 事件复盘与 §5 遗留风险。

~~~markdown
# SLO 月报 · YYYY-MM

> 窗口：YYYY-MM-DD ~ YYYY-MM-DD（连续 N 天）
> 部署：<commit> / <jar sha256>；后端：live(dashscope)；数据源：Prometheus 30d + logs/audit.jsonl + 周报 N 份

## 1. 可用性与流量

| SLI | 30 天值 | SLO | 判定 |
|---|---|---|---|
| 请求总数 / 成功率（剔除 429） | | ≥ 99.5% | |
| 5xx / 连接错误 | | = 0 | |
| 429 比例 | | 受控背压 | |
| TTFT P50/P95/P99 | | P95 < 3s | |
| 请求耗时 P95/P99 | | 观测项 | |
| 降级期失败率 | | = 0 | |
| 权限泄漏（抽检） | | = 0 | |
| 幻觉率（抽检，可选） | | = 0 | |

## 2. 门禁 6 判定（准入）

- 对照样本：__ 条（≥ 20–30）→ 通过/不通过
- 5xx=0：是/否；对照租户降级档：L0（是/否）；429 均带 Retry-After：是/否
- 结论：**绿/黄/红** + 证据文件列表

## 3. 门禁 7 判定（SLO）

- 连续覆盖天数（单日 ≥240 个 up=1 抓取点）：__/30；Prometheus 保留期：__d
- SLO 表逐条 → 测量装置 → 30 天实测（贴 §1 表）
- 月报是否按固定格式产出：是/否
- 结论：**绿/黄/红**

## 4. 事件复盘摘要（本月）

| 日期 | 事件 | 影响 | 根因 | 改进项 |
|---|---|---|---|---|

## 5. 结论与遗留

- 门禁 6：__；门禁 7：__
- 遗留风险（含单节点无 HA 的边界复述）：
~~~

### 4.2 收口判定与写回门禁复核记录

先让聚合器核一遍（只读、不触网、可重跑）：

~~~bash
python scripts/check_observation.py        # 人读；加 --json 给机器
~~~

退出码：**0** 两条门禁 GREEN；**1** 有硬失败（样本 FAIL / 保留期不足 / 覆盖断档 / 报表读不了）；**2** 观察期未满。
只有退 0 才能写"绿"；退 1 先按 §6 处置；退 2 说明天数还不够，继续观察，不冒充绿。

然后在 `docs/ops/production-gate.md` §4 追加两行（**不覆盖旧行**，格式照现有行）：

~~~markdown
| YYYY-MM-DD | G1 | 6 | full | **绿**（或黄，列边界） | 30 天观察期内 24 条对照样本：加载租户 429+Retry-After、5xx=0、对照租户 L0；证据：月报 §2 + live-concurrency-*.json |
| YYYY-MM-DD | G1 | 7 | full | **绿**（或黄，列边界） | 连续 30 天抓取；月报 `docs/ops/slo-monthly-YYYY-MM.md`：可用性 x%、TTFT P95 y ms、0×5xx；证据：Prometheus 30d 保留 + 月报 |
~~~

> 注意：§4 的纪律是「每行只写单条门禁」，不接受一行覆盖多条。

---

## 5. 证据目录与命名

| 类型 | 路径 | 频率 |
|---|---|---|
| 准入样本 JSON | `docs/ops/live-concurrency-YYYY-MM-DD-cN.json`（schema 2） | 每周 3 个 |
| 周报 | `docs/ops/slo-weekly-YYYY-MM-DD.md/.json`（`slo_report.py --kind weekly`） | 每周 1 次 |
| 周报补充 | 观察 issue 评论（§3.2 的"事件与处置"与结论） | 每周 1 次 |
| 月报 | `docs/ops/slo-monthly-YYYY-MM.md/.json`（`slo_report.py --kind monthly`） | 第 30 天 |
| 收口判定 | `python scripts/check_observation.py` 输出（贴进复核行） | 第 30 天 |
| 每日用量 | `logs/usage.log`（gitignored） | 每日 |
| Prometheus 数据 | 保留期 30d（或远端存储） | 连续 |
| 门禁复核行 | `docs/ops/production-gate.md` §4 | 第 30 天 |

---

## 6. 失败处理（黄转红条件）

- 单周 5xx > 0 且未在 24h 内定位 → 本周记「红事件」，门禁 7 判定不得为绿；
- 备份龄 > 26h 或验链失败 → 门禁 1/9 复核立即重开，观察期暂停；
- 对照租户在加载期出现降级档 ≠ L0 → 门禁 6 判定不得为绿（这是"单人压垮全站"的直接证据）；
- 抓取目标 DOWN 但业务面正常 → 按"监控失效"处理（runbook §5.1），恢复前产出的自动数字不算证据。

---

## 7. 节奏日历

| 时间 | 动作 | 产物 |
|---|---|---|
| Day 0 | §1 准备 + 基线样本 + 建观察 issue | 基线 JSON / issue |
| 每日 | §2 八项检查 | usage.log / 异常记录 |
| 每周一 | §3 三组准入 + `slo_report.py --kind weekly` | 3×JSON + `slo-weekly-*.md/.json` |
| Day 30 | §4 `slo_report.py --kind monthly` + `check_observation.py` 退 0 + 门禁复核行 | `slo-monthly-*` + production-gate §4 两行 |

---

**与既有文档的关系**：门禁判据以 [production-gate.md](production-gate.md) 为准；值班动作以 [OPS.md](../../OPS.md) 为准；
本文件只提供"30 天怎么跑、证据放哪、周报/月报长什么样"。三者冲突时以 production-gate 为准。

---

## 8. 确定性闭环入口（B26-OPS56-CLOSURE，2026-12-18 追加）

> 本节仅追加新闭环入口与 Q2 双轮口径说明；上文 §0–§7 的旧判据、旧证据落点与「旧证据不追溯改写」纪律**零改动**。

| 入口 | 作用 | 输出 |
|---|---|---|
| `scripts/obs_weekly_cycle.sh --comment-out <仓库外路径>` | 周一确定性闭环：前置校验（专用证据 worktree / 已跟踪树干净 / 上游三路 / Prometheus `up=1` / 保留期 ≥30 天）→ Q2 双轮采样 → 周报 → `check_observation.py --json` → 仅提交本轮新增证据到 main → 渲染评论正文 | 6 个 `live-concurrency-<date>-r{1,2}-c{4,8,20}.json` + `slo-weekly-<date>.md/.json` + 仓库外评论正文 + 结构化摘要 |
| `scripts/obs_monthly_cycle.sh [--month YYYY-MM]` | 月报入口：调用现有 `slo_report.py --kind monthly`，日志记录脚本实际采用窗口；`check_observation.py --json` 记录退出码；仅在专用证据 worktree 提交新增月报两文件到 main；不跑采样/不评论/不改 §4/不关单 | `slo-monthly-YYYY-MM.md/.json` + 结构化摘要 |
| `scripts/render_issue56_comment.py --json docs/ops/slo-weekly-*.json [--commit-sha <sha>] --out <仓库外路径>` | 从已提交 `slo-*.json` 逐项取数，按 §3.2 固定模板渲染 #56 周报评论正文；含日期+文件名+SHA 幂等标记；缺字段写“无数据/未记录”，不调用任何 issue 写操作 | 仓库外评论正文（供 automation 原样 `gh issue comment 56 --body-file`） |

**Q2 双轮口径**：每周按 **2 轮 × c4/c8/c20** 补样，产物显式命名为
`docs/ops/live-concurrency-YYYY-MM-DD-r1-*.json` 与 `-r2-*.json`（沿用 `live_concurrency.py --out`，
不传覆盖强制参数；同名已存在即拒绝覆盖）。不加 c12 默认档；c4 未触发削峰仍按 §3.1 记 `UNPROVEN`，
绝不放宽 PASS 判据、不把 c4 改判通过、不追溯改写旧证据。提交只 add 本轮新增的 6 个样本与周报两文件，
fetch/rebase 后 commit+push 到 main；主工作树与 `docs/ops/archive/**` 不参与。

**判定与关单纪律**：`check_observation.py --json` 的退出码与 JSON 路径写入运行日志，非 0 不伪装成功、
不写绿；只有退 0 才可进入 Q5 关单条件（另需月报入库 main + `production-gate.md` §4 两行齐备 + owner
书面签收）。断档或样本不足时保持 #56 OPEN、保留并注记旧证据、不自行重排 Day 0。

**TTFT P95 边界项（> 3s 记事件 / 边界项）**：周报评论固定保留该字段（数值取自周报 JSON 的
`sli.ttft_p95`；缺失写“无数据”），月报按既定 TTFT P95 行如实呈现并由月度日志记录 `ttft_p95`；
`> 3s` 记事件/边界项，**不改 SLO 判据**，也不把 `check_observation.py` 退 0 等同于 TTFT 达标；
TTFT 性能专项票由协调方另开，不在此闭环里开 GitHub issue 或改阈值。

**自动化与证据 worktree**：新 automation（独立单职责、每周一 09:30 CST）与专用证据 worktree 的创建
步骤、prompt 约束与失败通知口径见 [observation-automation.md](observation-automation.md)；automation 由
协调方在 Verifier PASS / owner 签收后创建，不由实现 PR 创建。

---

## 9. TTFT 观测口径补强（B28-SLO-OBS，2026-12-18 追加）

> 本节仅追加诊断口径说明与 Q1–Q5 裁决摘要；上文 §0–§8 的旧判据、模板、旧证据纪律与关单条件**零改动**。

### 9.1 裁决摘要（Q1–Q5，owner 2026-12-18 全取推荐项）

- **Q1 仅增诊断列**：旧 `sli.ttft_p50/p95/p99` 的查询、键、值、渲染行与 `P95 < 3s` 判据**零改动**；新增字段只作诊断行/诊断字段，历史周报可比性不变。
- **Q2 精确 3.0s 桶并列诊断**：新增 `aiops_ttft_slo_seconds_count` 与 `aiops_ttft_slo_seconds_bucket{le="3.0"}` 分子诊断查询，报告展示“窗口内 ≤3.0s 占比（n=…）”，明确标注诊断/参考、**非 30d 看板 SLI**；`count=0` 或桶缺失写“无数据/口径不可用”，不回退旧直方图近似桶；不改 ADR-0055、`OPS.md` 承诺行、`plans/o-p1-monitoring-slo.md` 的 `≤ vs <` 说明。
- **Q3 采样脚本机器标记 + 报告侧归因**：`scripts/live_concurrency.py` 输出顶层 `traffic_source: "live_concurrency"`，并可选把 `aiops_ttft_seconds_count`/`aiops_ttft_slo_seconds_count` 加入样本内计数器；报告侧用既有 `aiops_llm_calls_total` 与样本 `metrics_delta`/`started_at` 做解释性归因。不改 OpsMetrics 标签、`ChatRequest.source` 枚举、AuditService、Java 代码。
- **Q4 关单边界零改动**：`scripts/check_observation.py` 零 diff、不读 `sli`、退出码语义不变；诊断标注放在周报/月报 §1 紧邻 TTFT 行；§5 仍是人工结论与签收位，机器不自动写 §5；TTFT 口径不足既不授予也不阻断 #56 关单，关单仍按 B26 Q5 四条件。
- **Q5 向后兼容 schema 1.1**：加法式字段；旧周报 JSON（含 `12-03` 的 NaN、缺新字段）不修改、仍可被 `check_observation.py` 读取且判定/退出码不变；缺字段/非有限 → 渲染“无数据”、JSON 写 `null`（或字段缺省），不补 0、不估算、不改退出码；新输出为标准 JSON（不含 `NaN`/`Infinity` token）；回退 = revert 单个生成器变更，无数据迁移。

### 9.2 新增诊断字段（`sli.*`，schema 1.1 加法式）

| 字段 | 含义 | 缺失/非有限 |
|---|---|---|
| `ttft_samples` | `sum(increase(aiops_ttft_seconds_count[{w}]))`，窗口内 TTFT 观测数 | `null`（不补 0） |
| `ttft_bucket_lower` / `ttft_bucket_upper` | 旧直方图占用桶区间（按 `le` 累积桶增量差分推导，下界为前一桶边） | `null` |
| `ttft_single_bucket` | 是否只有一个占用桶（渲染标“单桶插值”） | `null` |
| `ttft_sample_note` | 样本量诊断标注（N < 1000 时“样本不足，仅作诊断”，阈值对应 `SloProperties.minSamplesForConfidence=1000`） | 说明“无数据” |
| `ttft_slo_count` | `sum(increase(aiops_ttft_slo_seconds_count[{w}]))`，精确 ≤3.0s 口径分母 | `null` |
| `ttft_slo_le_3s_count` | `sum(increase(aiops_ttft_slo_seconds_bucket{le="3.0"}[{w}]))`，分子 | `null` |
| `ttft_slo_le_3s_ratio` | `within / count`；`count<=0` 或桶缺失 → `null`（“口径不可用”） | `null` |
| `llm_calls` | 窗口内 `aiops_llm_calls_total` 增量（解释性归因） | `null` |
| `ttft_sample_llm_calls` / `ttft_sample_sources` | 窗口内样本 `metrics_delta.aiops_llm_calls_total` 合计与 `traffic_source` 标记集合（旧样本记“未记录”） | `null` / `[]` |
| `ttft_source_note` | 报告侧来源归因说明（解释性，非精确对账、非判据） | 无样本时仍给出说明 |

### 9.3 渲染口径

- §1 在旧 `TTFT P50 / P95 / P99` 行（判据 `P95 < 3s`，逐字保留）之后紧跟两行诊断：观测数 N / 样本状态 / 桶区间（单桶标“单桶插值”）；窗口内 ≤3.0s 占比（n=…）。两者均标注“诊断/参考，非 30d 看板 SLI”。
- 报告内固定输出“**TTFT 观测口径说明（机器生成，非判据）**”，写明：本报告窗口（周报 7 天 / 月报整月）≠ 看板 30d；新直方图 `aiops_ttft_slo_seconds` 自 2026-12-09 起才有数据；`le="3.0"` 按 PromQL 包含边界统计，与承诺口径 `< 3s` 存在既有边界差（由 5% 预算吸收，见 `plans/o-p1-monitoring-slo.md`）。
- 本诊断行不进入 `check_observation.py`、不改变 `gate6`/`gate7` 判定与退出码，不作为 #56 关单授予或阻断条件。

---

## 10. 2026-12 观察期失败收口与新观察期规则（2026-12-31 追加）

> 本节记录 2026-12 观察期失败关闭（owner 决定）与新观察期规则；上文 §0–§9 的旧判据、模板与
> 「旧证据不追溯改写」纪律**零改动**。

### 10.1 2026-12 观察期失败收口（Day 0=2026-12-01，窗口 12-01~12-30）

- **结论**：门禁 6/7 均未通过，2026-12 观察期关闭为失败，不满足 #56 关单条件。
  - 门禁 6：INCOMPLETE——对照记录 12/24、PASS 样本 6/9、UNPROVEN 3、FAIL 0；
  - 门禁 7：RED——覆盖 20/30 天、保留期 30.0d、断档 12-16~12-19。
- **证据**：`python scripts/check_observation.py --json` 退出码 1（失败时点判定）；2026-12 周报
  `slo-weekly-2026-12-03/06/09/15/21` 已移入 `docs/ops/archive/`（纯移动、未删改）；
  `docs/ops/live-concurrency-2026-12-*.json` 原始样本保留原位，不随归档移动、不删除。
- **原因**：WSL2/Docker/Prometheus 自 2026-12-26 起停机（wslflt 驱动缺失、Docker 引擎无法启动），
  每日栈任务 12-26~12-31 连续 FAIL(10)（`logs/daily-stack.log`），抓取断档 12-27~12-30；
  12-16~12-19 断档为停机前既有缺口。
- **§4 留痕**：`docs/ops/production-gate.md` §4 已按 2026-12-31 追加门禁 6/7 两行复核记录（不覆盖旧行）。

### 10.2 新观察期规则（owner 决定，2026-12-31）

- **暂停**：2026-12-31 曾确定新 Day 0=2027-01-01（UTC），但 2027-01-01 07:30 HKT 前置检查仍失败
  （Prometheus/gateway 不可达、wslflt.sys 缺失、com.docker.service Stopped、Docker Desktop 进程 0）。
  owner 决定**暂停观察期**，等待 WSL2/Docker/Prometheus 基础设施稳定。
- **新 Day 0**：TBD。待基础设施稳定、验证 `up{job="opspilot"}=1` 与保留期 `30d` 后，由 owner 确认；
  **不自动起算、不自动顺延到固定日期**。
- **基线清零**：门禁 6 的旧 12 条对照记录**不沿用**，新窗口重新累计（每周 3 组 × 4 周 ≥ 24 条）；
  门禁 7 覆盖天数从新 Day 0 起重新累计。`check_observation.py` 只聚合 `docs/ops` 下非递归
  `slo-*.json`，2026-12 周报归档移出后聚合基线已清零（空聚合退出码 2=证据不足）。
- **流程照旧**：§1 Day 0 准备（含基线样本与验证）→ §2 每日 → §3 每周三组准入 + 周报 →
  新 Day 0+30 月报与 §4 两行；归档先例沿用 12-01 重置（`docs/ops/{ => archive}/slo-weekly-*.json/.md`）。
- 旧证据保留于 `docs/ops/archive/` 与 `docs/ops/live-concurrency-*.json`，不删除、不追溯改写。
