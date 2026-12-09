# SLO 看板演示手册（5 分钟）

> 契约：[plans/o-p1-monitoring-slo.md](../../plans/o-p1-monitoring-slo.md)（冻结 v1.0）
> 决策：[ADR-0055](../adr/0055-slo-dashboard-readonly-prometheus.md)
> 运行手册（口径、配置、三态处置）：[slo-dashboard.md](slo-dashboard.md)
> 证据卡：[docs/ops/evidence/slo-dashboard-20261209T111535Z/](evidence/slo-dashboard-20261209T111535Z/report.md)

## 0. 一句话

这个页签证明：SLO 从**脚本里的数字**变成了**敢据此行动、且看得出数据够不够的只读产品面**——
目标、当前值、错误预算、多窗口燃烧率、覆盖门禁和既有告警状态同屏；数据不够时它说“不可判定”，
而不是画一个绿色的 100%。

## 1. 前置

| 项 | 要求 | 检查 |
|---|---|---|
| Prometheus | `http://127.0.0.1:9090`，30d 保留、15s 抓取 | `curl -fsS http://127.0.0.1:9090/-/ready` |
| 网关 | `http://localhost:8081`，`SLO_PROMETHEUS_URL` 默认即环回地址 | `curl -fsS http://localhost:8081/actuator/health` |
| 账号 | 平台管理员（`role=platform ∧ auth_level>=3`，演示账号 `sre-full`）；口令来自 `.env` 的 `DEMO_PASSWORD`，**不写进任何文件** | 页面右上角账号胶囊登录 |
| Alertmanager | **不需要**；告警状态直接读 Prometheus 的 `/api/v1/alerts` | — |

起 Prometheus（若未起）：

```bash
docker compose --profile alerting up -d prometheus
curl -fsS http://127.0.0.1:9090/-/ready
```

起网关（与 `docs/DEMO.md` 同一条）：

```bash
bash scripts/start_gateway.sh          # 就绪判据 = 日志出现 Started OpsPilotApplication
```

## 2. 五分钟脚本

> 形式：**命令/动作 → 看什么 → 解说**。所有数字都来自界面当前读数；口径以运行手册为准。

### 第 1 分钟：打开只读面

| 动作 | 看什么 | 解说 |
|---|---|---|
| 浏览器开 `http://localhost:8081/`，账号胶囊填 `sre-full` + 口令 | 顶栏出现账号名；页面落在排障台 | “这是同一块单页控制台，SLO 是第三个页签；它只读，不写任何东西。” |
| 点顶栏「SLO」（或地址栏 `#slo`） | 标题「SLO · 可用性与首 token 延迟」，顶部状态条 | “两个承诺：可用性 30 天 99.5%，首 token 延迟 30 天内至少 95% 不超过 3 秒。” |

### 第 2 分钟：先看“这个结论能不能信”（状态条）

指状态条，逐项念：

- `范围 deployment`——部署级，不是某个租户；
- `窗口 30d · UTC`——SLO 的滚动窗口；
- `覆盖 7d`——**覆盖门禁**用的是另一个窗口，回答“近 7 天数据链路是否连续”；
- `数据源 http://127.0.0.1:9090` + 本次查询条数/耗时；
- 状态徽标：`正常 / 部分可判定 / 无数据 / 数据源不可达`。

解说：“先看这一条，再看数字。覆盖门禁和 SLO 窗口是两件事：门禁回答数据够不够，
SLO 回答服务好不好。缺数据时看板的第一职责是说‘不可判定’，不是报喜。”

### 第 3 分钟：两张卡

| 卡片 | 现场看什么 | 解说 |
|---|---|---|
| **可用性** | 目标 99.5%、当前 SLI（`1 - failed / total`）、错误预算总额/已消耗/剩余、样本量、置信提示 | “错误预算就是 0.5%；剩余可以为负，超支时不夹到 0。” |
| **首 token 延迟** | 目标「≥95% 的 TTFT ≤ 3.0s」、当前 SLI、预算、样本量 | “延迟用独立的 SLO 直方图的 `le="3.0"` 桶，分子分母同源；桶缺失时这条显示‘口径不可用’，不会偷用旧直方图的 2.863s 近似。” |

两张卡都可展开「口径（分子/分母/缺失语义）」，把 PromQL 原文给观众看。下面「多窗口燃烧率」
一张表列 5m / 1h / 6h / 30d；空值显示 `—`，阈值以 `ops/alerting/rules/slo.yml` 为准，
**本页只读展示、不重新判定告警**。

### 第 4 分钟：覆盖块——为什么现在是 `partial`，而且这是正确结果

指「覆盖与数据质量」块：

- `7d 抓取覆盖率` 约 **51%**（当前证据卡读数 `0.51297` = 19950 / 38891）；
- 门禁 `99.5%`，结论「未通过」；
- 原因列表：`zero_denominator`、`coverage_below_gate`；
- 因此两条 SLO 的 `slo_met` 都是 `—`（暂不可判定），SLI 数字仍显示。

解说（照读）：“这不是故障，是门禁在说真话：网关过去 7 天只在约一半时间被 Prometheus 抓到，
用这样的数据判绿等于假绿。历史停机在 7 天后滑出窗口，覆盖率恢复、且连续在线约 7 天，
状态会自动转 `正常`。门禁是承诺的一部分，不为了把今天变绿而调低。”

### 第 5 分钟：告警条、锁定态与证据卡

- **告警联动条**：`OpsPilotSloFastBurn` / `OpsPilotSloSlowBurn` / `OpsPilotDown` 的当前状态
  （`未触发 / 触发中 / 不可达`）与 `activeAt`。解说：“只读联动既有三条规则；这里不能确认、
  不能静默、不能建单，历史在审计与台账里。”
- **非平台账号**：用 `sre-limited`（level 1，非 platform）登录，点 SLO 页签 → 只显示
  「需要平台凭证」锁定态，页面**不发一次 SLO 请求**。解说：“权限边界在网关，不在前端彩蛋。”
- **证据卡**（一条命令，写到仓库外目录，避免污染工作树）：

  ```bash
  python offline/slo_dashboard_probe.py --live --scenarios --out <仓库外目录>/slo-evidence-$(date -u +%Y%m%dT%H%M%SZ)
  ```

  产出 `report.json` / `report.md` / `summary.txt`。`live` 段是真实网关 + 真实 Prometheus，
  用响应里的 `queries` 与 `evaluated_at` 独立复算（容差 `1e-6`），并记录 Prometheus
  `/api/v1/query` 计数增量；`scenarios` 段是判据级控制（进程内 fake Prometheus + 临时真实网关），
  六个场景各钉一个判据：

  | 场景 | 钉住的判据 |
  |---|---|
  | `ok` | 覆盖 1.0、两条 `slo_met=true` |
  | `partial` | 覆盖 0.518 < 0.995 → 两条 `slo_met=null`，SLI 仍可见 |
  | `no_data` | 序列为空 → 全部 `—`，不填 0 |
  | `latency_unsupported` | `count>0` 但 `le="3.0"` 桶缺失 → 该条 `unsupported`，不回退旧桶 |
  | `alerts_unavailable` | 告警面 500 只把告警条标为不可达，SLO 主体不变 |
  | `unavailable` | Prometheus 端口关闭 → HTTP 200 + `unavailable`，全部数值 `null` |

  解说：“live 的 `partial` 和 fake 的绿色是两段口径：fake 只能证明判据极性，不能当成生产数据。”

## 3. 真实读数（来自已合并证据卡）

以下数字抄自 `docs/ops/evidence/slo-dashboard-20261209T111535Z/report.json`
（`git.head=51605b3`，采集时 `git.status_short` 为空，`113/113` 条断言 PASS）：

| 字段 | 读数 |
|---|---|
| 顶层 `status` | `partial` |
| `reasons` | `["zero_denominator", "coverage_below_gate"]` |
| 7d 覆盖率 `coverage.scrape_ratio` | `0.512972152940269`（19950 / 38891） |
| 覆盖门禁 `gate` / `passed` | `0.995` / `false` |
| 可用性 SLI | `1.0`（失败 0 / 总请求约 122） |
| 可用性 `slo_met` | `null` |
| 延迟 SLI | `null`（`zero_denominator`） |
| 延迟 `slo_met` | `null` |
| 两条 `confidence` | `low`（样本约 122 请求 / 0 条 TTFT 观测） |
| 告警状态 | 快烧/慢烧 `inactive`，`OpsPilotDown` `firing` |
| Prometheus `/api/v1/query` 计数增量 | `14` |

> 截图是另一次 live 采集（2026-12-09T12:23Z），现场覆盖率是 `50.696%`（19716 / 38891）；
> live 数字随时间滑动，**对外引用以上表证据卡读数为准**，截图的职责是证明界面形态。

## 4. 截图

三张均为真实界面截图（Playwright 1440×900，仓库 `e2e/` 同款基础设施），可用
`docs/assets/` 下的文件直接讲：

| 文件 | 状态 | 数据源 | 说明 |
|---|---|---|---|
| [`slo-dashboard-live-partial.png`](../assets/slo-dashboard-live-partial.png) | `partial` | 真实网关 + 真实 Prometheus | 覆盖率约 50.7%，两张卡可见、`slo_met` 为 `—` |
| [`slo-dashboard-ok.png`](../assets/slo-dashboard-ok.png) | `ok` | 进程内 fake Prometheus（判据级控制） | 覆盖 100%、可用性 99.9%、延迟 98.0%；状态条里的数据源端口是临时 fake，**不是生产数据** |
| [`slo-dashboard-unavailable.png`](../assets/slo-dashboard-unavailable.png) | `unavailable` | fake 被切断 | 全部数字 `—`，提示「Prometheus 不可达」，不保留旧读数 |

`ok` / `unavailable` 两张的数据源 URL 是临时 fake 端口，这一点在画面上可见，属有意保留的诚实标记：
它们证明渲染与降级判据，不证明生产健康。

## 5. 诚实边界（被问到就照这条答）

- **自监控盲区**：看板由网关自己提供，网关挂了页面也不可用；由既有的 `OpsPilotDown` 告警兜住。
- **7d 门禁要连续在线约 7 天**才会转 `ok`；历史停机 7 天后滑出窗口，覆盖率自动恢复。
- **样本量低**：30 天只有约 122 次请求，`confidence=low` 会一直显示；这不阻止 `slo_met` 的布尔判定，
  但读数只能“仅供参考”。样本门槛是提示，不是第三道门禁。
- **`increase()` 是外推估计**：计数器重启与抓取缺口会带来偏差，看板不修正，只如实标注。
- **新直方图从部署起积累**：30d 延迟 SLO 在满 30 天前可能 `no_data`/`partial`，不做回填。
- **只支持宿主网关 + 环回 Prometheus**：`prometheus:9090`（容器名）不是环回，启动期会被拒绝。
- **失败计数口径缺口**：`audit.logChatFailed` 失败时失败计数不递增，可用性可能低估失败；
  本期不改该接线（契约 §8 已登记）。
- **时间固定 UTC**：网关与 Prometheus 时钟偏差会平移窗口（默认同机/NTP）。

## 6. 与其它文档的分工

- 本页只讲**怎么演**；启动参数、三态处置、证据命令的前置条件见 [slo-dashboard.md](slo-dashboard.md)。
- 口径与禁止项以 [契约](../../plans/o-p1-monitoring-slo.md) 和 [ADR-0055](../adr/0055-slo-dashboard-readonly-prometheus.md) 为准。
- 六幕主线演示见 [docs/DEMO.md](../DEMO.md)；SLO 页签是独立的一条 5 分钟支线，不占主线时长。
