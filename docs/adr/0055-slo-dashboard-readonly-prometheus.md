# SLO 看板：只读消费既有 Prometheus，部署级，不新建库/不新增告警

## 上下文

仓库里已有完整的 SLO 素材：`ops/alerting/rules/slo.yml` 写死了可用性 99.5% / 30 天与快慢烧阈值，
`offline/slo_report.py` 与 `scripts/check_observation.py` 负责门禁 6/7 的周报与观察期收口，
`OpsMetrics` 已把 `aiops.requests.failed` / `aiops.requests.total` / TTFT 直方图暴露到
`/actuator/prometheus`。但这些都只存在于**运维脚本与告警配置**里：控制台只有一个计数器面板，
没有「目标线 / 错误预算 / 燃烧率 / 数据够不够」的产品表达。

当前真实状态恰好暴露了缺口：网关断流时 30 天 `up` 覆盖率只有约 51.8%，而失败数 / 总数仍是
0 / 122，朴素可用性 100%。把这个 100% 直接画成绿色 SLO 就是**假绿**。SLO 看板的第一职责不是
报喜，而是把「这个数是否可判定」说清楚。

同时，延迟 SLO 要可判定，必须有一个与分母同生共死的精确 3.0s 桶。把 `le="3.0"` 直接加到旧
`aiops.ttft.seconds` 上会让 30 天分子只覆盖加桶后的观测、分母仍含加桶前的观测（跨重启的
counter reset 也不会把旧观测补进新桶），SLI 会系统性偏低。

## 决策

1. **只读消费，不建第二个时序库**：新增 `GET /api/v1/admin/slo/summary`，服务端只经
   Prometheus HTTP API（`/api/v1/query`、`/api/v1/alerts`）取数；没有 DB 写、没有 migration、
   没有新存储。浏览器不直连 Prometheus，网关是唯一出口。
2. **部署级、平台管理员**：响应恒 `scope=deployment`、`tenant=null`；RBAC 复用
   `AdminController.requirePlatformAdmin`（`role=platform ∧ auth_level>=3`）。现有指标没有
   tenant 标签，per-tenant SLO 只能造假或大改指标面，本期不做。
3. **可用性口径 = `1 - aiops_requests_failed_total / aiops_requests_total`（30d）**：与
   `offline/slo_report.py`、门禁 6/7、`OPS.md` 的承诺同族；`ops/alerting/rules/slo.yml` 的
   「应用失败 / HTTP 请求 + 5xx or」是**检测**口径，不合并成第三个真相。5xx 比率只作
   `diagnostics` 诊断项展示，不参与 `slo_met`。
4. **延迟口径 = 「≥95% 的 TTFT 观测 ≤ 3.0s」**，数据源是**独立**直方图
   `aiops.ttft.slo.seconds`（`serviceLevelObjectives(3s)`），`ttft(ms)` 与旧 Timer 并行记录同一值。
   旧 `aiops.ttft.seconds` 的桶集与 P50/P95/P99 语义完全不动。`_count > 0` 而 `le="3.0"` 桶
   缺失时该条 `status=unsupported`、`sli=null`；**禁止**退化到旧直方图的 2.863s 桶（那等于
   偷偷改承诺线）。
5. **覆盖门禁用 7d，SLO 窗口仍 30d**：`scrape_ratio = sum(sum_over_time(up{job="opspilot"}[7d]))
   / sum(count_over_time(up{job="opspilot"}[7d]))`，`< 0.995` 时顶层 `partial`、两条
   `slo_met=null`。门禁回答「数据链路现在是否可靠」，不是「30 天一分不差」；历史停机 7 天后
   滑出，但 SLI 公式本身不变。
6. **缺失即 `null`，不填 0**：分母为 0 / 序列为空 → `no_data`；非有限值 → `no_data`
   （`non_finite`）；`failed > total` 或 SLI 越界 → `null` + `ratio_out_of_range`（不夹到
   0/1）；Prometheus 不可达/超时/非 2xx/响应形状错误 → **HTTP 200 + `status=unavailable`**
   （鉴权失败仍是 401/403），不返回旧读数。JSON 中不出现 `NaN` / `Infinity`。
7. **告警只读联动**：只读 `/api/v1/alerts` 里既有的 `OpsPilotSloFastBurn`、
   `OpsPilotSloSlowBurn`、`OpsPilotDown` 状态；不新增规则、不依赖 Alertmanager、不写 silence、
   不确认、不建单。`/api/v1/alerts` 失败只置 `alerts_status=unavailable`，不拖垮 SLO 主体。
8. **客户端纪律**：Prometheus URL 只允许 `http` + 环回（解析后所有 IP 仍环回）、无 userinfo、
   不跟随重定向、不发送凭证、响应体上限 1 MiB、连接/读取/总预算三级超时；启动期校验失败即
   拒绝启动。
9. **一条命令的证据卡**：`offline/slo_dashboard_probe.py --live --scenarios` 产出
   `report.json` / `report.md` / `summary.txt`；live 段是真实读数，scenario 段是判据级控制
   （进程内 fake Prometheus），报告显式区分，不得把 fake 的绿色当 live 绿色。

## 否决项

- **把 3.0s 桶加到旧直方图**（否决）：分子分母不同源，SLI 会系统性偏低到旧观测滑出 30d；
  且旧桶集变化会影响既有 P95/P99 估计。
- **用 2.863s 默认桶近似 3.0s**（否决）：等于把承诺线改成 2.86s，是静默改口径。
- **新建时序库 / 引入 Grafana / 图表库**（否决）：本期只消费既有 Prometheus；前端零新库零 CDN。
- **per-tenant SLO**（否决）：现有指标没有 tenant 标签；硬做只能造假或扩大指标面。
- **把 `slo.yml` 的 5xx OR 口径合并进 `slo_met`**（否决）：会制造第三个可用性真相。
- **为让当前读数变绿而降低 0.995 门禁或改目标线**（禁止）：门禁是承诺的一部分，不是测试开关。
- **让 SLO 端点带写副作用 / 缓存上次成功值**（否决）：GET 必须无副作用；断流时保留旧数字
  当当前值是假绿。
- **浏览器直连 Prometheus / 开 CORS / 把 Prometheus 暴露到非环回**（禁止）。

## 后果

- 新增一个只读端点与一个领域包（`com.opspilot.slo`），无新 Maven/npm 依赖、无 migration。
- 每个 TTFT 观测多写一个 Timer（约 5 条时间序列：`_count/_sum/_max` + 两个 `le` 桶），
  相对一次 LLM 调用可忽略；旧 Timer 不受影响。
- 新直方图从部署时刻开始积累：30 天延迟 SLO 在满 30 天前显示 `no_data`/`partial`、
  `confidence=low`，不做回填。
- 看板由网关注入，网关宕机时 SLO 页本身不可用——这是**自监控盲区**，由既有 `OpsPilotDown`
  告警兜住；证据卡的 live 段绕过网关直接查 Prometheus，仍能给出真实读数。
- 覆盖门禁用 7d 后，网关需连续在线约 7 天看板才转 `ok`；当前环境预期 `partial`，这是正确结果。
- 失败计数写在审计成功之后（`ChatOrchestrator` 既有接线），审计写失败时可用性可能低估失败；
  本期不改该接线，作为已知口径缺口登记。
- 时区固定 UTC；网关与 Prometheus 时钟偏差会平移窗口，默认同机/NTP。
