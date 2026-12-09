# SLO 看板运行手册

> 契约：[plans/o-p1-monitoring-slo.md](../../plans/o-p1-monitoring-slo.md)（冻结 v1.0）
> 决策：[ADR-0055](../adr/0055-slo-dashboard-readonly-prometheus.md)
> 入口：控制台第三个页签 `#slo`（`GET /` 后点「SLO」），数据源 `GET /api/v1/admin/slo/summary`。

## 1. 它是什么 / 不是什么

看板只读消费**本机已在运行的 Prometheus**，展示：

- 可用性 SLI：`1 - failed / total`（30d，`aiops_requests_failed_total` / `aiops_requests_total`）；
- 首 token 延迟 SLI：「≥95% 的 TTFT ≤ 3.0s」，数据源是独立直方图 `aiops.ttft.slo.seconds` 的 `le="3.0"` 桶；
- 错误预算（总量 / 已消耗 / 剩余，剩余可为负）；
- 5m / 1h / 6h / 30d 多窗口燃烧率；
- 7d `up` 抓取覆盖率门禁（0.995）；
- Prometheus 里既有三条告警的当前状态：`OpsPilotDown` / `OpsPilotSloFastBurn` / `OpsPilotSloSlowBurn`。

它**不**做：per-tenant SLO、请求耗时 SLI、告警确认/静默/建单、自动修复、写 Prometheus、
新告警规则、Alertmanager 依赖、任意时间范围查询。浏览器不直连 Prometheus。

## 2. 启动与前置

1. **Prometheus 在环回上运行**（默认 `http://127.0.0.1:9090`）：

   ```bash
   docker compose --profile alerting up -d prometheus
   curl -fsS http://127.0.0.1:9090/-/ready
   ```

2. **网关运行**，且 `SLO_PROMETHEUS_URL` 指向该环回地址（默认即此值）。非环回地址会在启动期被拒：

   ```bash
   # 默认值（application.yml）
   SLO_PROMETHEUS_URL=http://127.0.0.1:9090
   ```

   可调项（全部可用环境变量覆盖）：

   | 变量 | 默认 | 含义 |
   |---|---|---|
   | `SLO_PROMETHEUS_URL` | `http://127.0.0.1:9090` | 只允许 `http` + 环回、无 userinfo、无 query/fragment |
   | `SLO_CONNECT_TIMEOUT_MS` | `1000` | 建连超时 |
   | `SLO_READ_TIMEOUT_MS` | `2500` | 单条 PromQL 读超时（≤ 总预算） |
   | `SLO_TOTAL_TIMEOUT_MS` | `5000` | 一次 `/slo/summary` 的总预算 |
   | `SLO_COVERAGE_GATE` | `0.995` | 7d 覆盖门禁 |
   | `SLO_AVAILABILITY_TARGET` | `0.995` | 可用性目标 |
   | `SLO_LATENCY_TARGET` | `0.95` | TTFT 目标 |
   | `SLO_MIN_SAMPLES_FOR_CONFIDENCE` | `1000` | 置信提示阈值（不是门禁） |

3. **平台身份**：端点要求 `role=platform ∧ auth_level>=3`（与 `/admin/state` 同一门禁）。
   非平台身份能看到页签，但只显示锁定态，**不发请求**。

4. **确认新直方图在抓取面里**（部署后第一次有 TTFT 观测即可见）：

   ```bash
   curl -fsS http://127.0.0.1:8081/actuator/prometheus \
     | grep 'aiops_ttft_slo_seconds_bucket{le="3.0"'
   ```

## 3. 三种非正常态怎么读

| 页面状态 | API `status` | 含义 | 处理 |
|---|---|---|---|
| **无数据** | `no_data` | Prometheus 可达，但窗口内没有样本（分母为 0 / 序列空） | 确认网关已被抓取、`up{job="opspilot"}` 存在；新部署需等样本积累 |
| **数据源不可达** | `unavailable` | 连不上 / 超时 / 非 2xx / 响应形状不对 | 检查 `SLO_PROMETHEUS_URL`、Prometheus 进程与端口；页面**不保留旧数字** |
| **部分可判定** | `partial` | 7d 覆盖 < 0.995，或某条 SLO `no_data`/`unsupported` | 数字可看但 `slo_met` 为 `—`；覆盖不足时两条都不下结论 |

补充规则：

- **覆盖门禁失败**是唯一会让两条 SLO 同时不可判定的情形；历史停机在 7 天后滑出窗口，覆盖率恢复后自动转 `ok`。
- **延迟桶缺失**（`count > 0` 但无 `le="3.0"` 桶）→ 该条 `unsupported`，**不会**回退到旧直方图的 2.863s 桶。
- **告警面失败**只把告警条标成「告警状态不可达」，不改变 SLO 主体；此时三条 `inactive` 不是事实。
- 任何缺失都显示 `—`，不填 0、不沿用上次成功读数；`partial` 不给绿色 `slo_met=true`。

## 4. 一条命令产出证据卡

前置：Prometheus 在跑、网关在跑、`DEMO_PASSWORD` 指向一个平台账号口令、fat jar 已构建
（scenario 段需要启动临时网关）。

```bash
mvn -B -DskipTests package

# 先写到仓库外：采集时工作树干净，report.json 的 git.status_short 才为空
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="${TMPDIR:-/tmp}/slo-evidence-$STAMP"
python offline/slo_dashboard_probe.py --live --scenarios --out "$OUT"

# 跑完再把三件产物拷进仓库并提交
mkdir -p "docs/ops/evidence/slo-dashboard-$STAMP"
cp "$OUT"/report.json "$OUT"/report.md "$OUT"/summary.txt \
  "docs/ops/evidence/slo-dashboard-$STAMP/"
```

产物：

- `report.json`：`git.head` / `git.status_short` / `environment` / `live` / `scenarios[]` / `assertions[]`；
- `report.md`：每个场景一行（`source / status / coverage / availability.sli / latency.sli / slo_met / label`）；
- `summary.txt`：`PASS/FAIL` 与通过数。

证据必须绑定干净 HEAD：采集前 `git status --short` 为空，`report.json` 的 `git.head` 等于采集时的
HEAD、`git.status_short` 为空；否则这份卡不能作为该 HEAD 的验收证据。

两段口径必须分开读：

- `live`：真实网关 + 真实 Prometheus；用响应里的 `queries` + `evaluated_at` 独立复算（容差 `1e-6`），
  并记录 `/api/v1/query` 计数增量。live 不可达或 `status=unavailable` → **非 0 退出**。
- `scenarios`：判据级控制（进程内 fake Prometheus + 临时网关），六个场景
  `ok / partial / no_data / latency_unsupported / alerts_unavailable / unavailable`。
  **不是生产数据**，不得把 fake 的绿色当成 live 绿色。

安全：口令与 JWT secret 由探针进程内随机生成，只经环境变量传给子进程；报告不写
Authorization、登录请求体或 `.env` 内容。

## 5. 已知边界

- **自监控盲区**：看板由网关提供；网关宕机时页面本身不可用。由 `OpsPilotDown` 告警兜住。
- **只支持宿主网关 + 环回 Prometheus**：`prometheus:9090`（容器名）不是环回，会被启动校验拒绝。
- **7d 覆盖 ≠ 30d 样本量**：门禁只回答「数据链路现在是否可靠」；样本不足只显示
  `confidence=low`（「样本不足，结论仅供参考」），不改变 `slo_met`。
- **新直方图从部署时开始积累**：30d 延迟 SLO 在满 30 天前可能 `no_data`/`partial`，不做回填。
- **失败计数口径缺口**：`audit.logChatFailed` 失败时失败计数不递增，可用性可能低估失败；
  本期不改该接线（见契约 §8）。
- **`increase()` 是外推估计**：计数器重启/抓取缺口会带来偏差，看板不修正，只如实标注。
- **时间固定 UTC**；网关与 Prometheus 时钟偏差会平移窗口（默认同机/NTP）。
