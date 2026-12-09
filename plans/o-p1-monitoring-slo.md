# OpsShield 平台化增量 P1 契约草案：真实监控接入 + SLO 看板

> 状态：**已冻结 v1.0（2026-12-09，Cc 按 §10 冻结决策，owner 已确认覆盖门禁口径）。**
> Task ID：`o-p1-monitoring-slo`
> 基线：`main` @ `80c209b07cbcd8e9f4dc9a681103a6a0ef15090a`；起草时 `git status --short` 为空。
> 判定：**必须走验收链路**——新增对外只读 API、新增架构依赖（网关 → Prometheus）、新增产品面与 ADR，按高一档处理。
> 冻结声明：自此刻起本文件是实现与独立验证的唯一契约。任何口径、路径或 AC 变更必须追加 §11 修订行并写明原因与影响，不得静默改写。
> 本阶段边界：只写本文件；未改源码、测试、配置、文档；未构建、未安装依赖、未启长驻服务、未提交、未推送、未开 PR。

## 1. 一句话

把 OpsShield 从「AIOps 排障助手 + 告警工作台」推进为「可运营的 SLO 平台」：一期只做一条纵切——网关**只读消费已在运行的 Prometheus 时序**，计算**可用性**与**首 token 延迟**两条 SLI/SLO（错误预算、多窗口燃烧率），在现有单页控制台新增第三个 **SLO 页签**，并把既有 SLO 告警状态只读联动到同一屏；**一条命令**产出可复现的 live + degraded 证据卡。

## 2. 背景与范围

### 2.1 为什么现在做

仓库里已经有相当完整的 SLO **素材**，但没有 SLO **产品面**：

- Prometheus 已在抓取网关的 `/actuator/prometheus`，15s 间隔、30 天保留；SLO 记录规则与快/慢烧告警已写好。
- `offline/slo_report.py` 已能生成门禁 6/7 的周报/月报，`scripts/check_observation.py` 已把它们聚合成门禁判定。
- 但所有这些都是**运维脚本与告警配置**，控制台里只有计数器磁贴；没有「目标线 / 错误预算 / 燃烧率 / 数据是否足够」的产品表达。
- 当前真实状态恰好证明了缺口的严重性：网关不在线、30 天 `up` 覆盖率只有 **51.8%**，而「失败数 / 总数」仍是 **0 / 122**，朴素可用性 100%。如果直接把这个 100% 画成绿色 SLO，就是**假绿**。SLO 看板的第一职责不是报喜，而是把「这个数是否可判定」说清楚。

因此本期的产品命题不是「再加一个图表」，而是：**让 SLO 从脚本里的数字，变成值班人敢据此行动、且能看出数据够不够的只读产品面。**

### 2.2 现状盘点（逐条证据）

#### A. 技术栈、模块与启动形态

- Java 21、Spring Boot 4.2.0、单 Maven 模块：`pom.xml:9-10`（parent/version）、`pom.xml:21`（`java.version=21`）、`pom.xml:70-71`（`micrometer-registry-prometheus`）。
- 默认监听 `127.0.0.1:8081`、优雅停机、H2 文件库、Flyway 版本化：`src/main/resources/application.yml:1-6`、`:35-38`、`:46-51`。
- Actuator 只暴露 `health,prometheus`：`application.yml:221-238`。`/actuator/prometheus` 不带凭证，抓取侧网络策略兜底（ADR-0016）。
- 控制台是**单文件静态页**，无前端构建、无路由：`src/main/resources/static/index.html` 共 5446 行（`wc -l`），页签在 `index.html:852-856`，视图切换在 `:4180`；`troubleshoot.html` 只是 35 行跳转薄壳。ADR-0009 定「单页、零 CDN」；ADR-0021 定「一个壳、两个视图」，并警告单文件继续增长要重新评估拆 `shell.js`。
- 启动类：`src/main/java/com/opspilot/OpsPilotApplication.java:14` 显式注册 `OpsPilotProperties/OpsDeployProperties/AdmissionProperties`。

#### B. 身份、多租户与 RBAC

- JWT 过滤器只守 `/api/v1/copilot`、`/api/v1/admin`、`/v1`：`src/main/java/com/opspilot/auth/JwtAuthFilter.java:51-52`。
- token 只提供 `sub`，**每次请求回库**取 `role/auth_level/tenant`，禁用/版本不匹配即吊销：`JwtAuthFilter.java:75-88`；上下文 `UserContext(sub, role, authLevel, tenantId)`：`src/main/java/com/opspilot/auth/UserContext.java:4`。
- 账号 schema：`sub/tenant/auth_level(1..9)/role/disabled/token_ver`：`src/main/resources/db/migration/V1__users.sql:5-14`。
- 平台管理员门禁只有一条：`role == "platform" && authLevel >= 3`，拒绝时落审计：`src/main/java/com/opspilot/gateway/AdminController.java:116-122`。
- 告警台账以 `(tenant, alert_id)` 为主键，tenant 只来自 JWT：`src/main/resources/db/migration/V9__alert_intake.sql:12-25`；`src/main/java/com/opspilot/alert/AlertIntakeService.java:16-22`；写入点是已认证 chat 请求，不是新端点：`src/main/java/com/opspilot/gateway/ChatOrchestrator.java:245-247`。
- 审计是哈希链（`prev_hash` + `hash`），管理动作走 `logAdmin`：`src/main/java/com/opspilot/metrics/AuditService.java:42-49`、`:165`、`:359-363`。

#### C. 真实监控接入口：哪些是真的，哪些只是演示

- **Prometheus 是真的在跑**：compose 服务 `prometheus`（profile `alerting`，镜像 `prom/prometheus:v2.55.1`，`127.0.0.1:9090`，30 天保留，健康检查 `/-/ready`）：`docker-compose.yml:117-143`。
- 抓取配置：`scrape_interval/evaluation_interval: 15s`，job `opspilot`，`metrics_path: /actuator/prometheus`，target `host.docker.internal:8081`，规则目录 `/etc/prometheus/rules/*.yml`：`ops/alerting/prometheus.yml:11-31`。
- Alertmanager 也在 compose 里，但只是 profile `alerting` 的可选服务（`127.0.0.1:9093`）：`docker-compose.yml:145-162`；每日栈脚本只拉起 `redis/qdrant/elasticsearch/prometheus`，**不拉起 Alertmanager**：`scripts/daily_stack.sh:45`。因此本期**不把 Alertmanager 作为依赖**。
- 外部告警的第一真实输入端是 `scripts/alert_bridge.py`：收 Alertmanager webhook `/api/v2/alerts`、摊平、翻译成 `ChatRequest`、经共享投递 seam 打到网关（默认 `127.0.0.1:8089`）：`scripts/alert_bridge.py:28`、`:45`、`:264-305`、`:376`。它是**告警入台账**的链路，不是 SLO 聚合链路；本期不改它。
- 指标口径是真实的 Micrometer 计数器/Timer：`src/main/java/com/opspilot/metrics/OpsMetrics.java:77-132`；TTFT 已有 P50/P95/P99 与直方图：`:85-89`；请求耗时 Timer 已预注册但**没有直方图**：`:81-82`、`:189-192`。
- 现有 TTFT 直方图的桶是 Micrometer 默认集，**没有精确 3.0s 桶**；本期新增一个**独立**的 SLO 直方图（与旧直方图并行记录），理由见 §3.4：把桶直接加到旧直方图上会让 30d 分子只覆盖新观测、分母仍含旧观测，得到系统性偏低的 SLI。
- **没有第二个时序库**：用户/事故/告警在 H2（`application.yml:35-38`、`V1`/`V9`），检索在 Redis/ES/Qdrant（`docs/repo-map.md:26-30`），指标时序只在 Prometheus。`DASHSCOPE_MODE=mock` 是模型演示路径（`application.yml:146`），不是 SLO 数据源。
- MCP server 是 stdio、stdlib-only、3 个只读工具（`docs/repo-map.md:84`），不是时序入口；本期不扩 MCP 工具面。

#### D. 已有的 SLO/可观测资产（必须复用，不能重复造）

- 目标已写死：可用性 **99.5% / 30 天**，错误预算 **0.5%**；分子是应用失败计数，分母是 HTTP 请求计数（排除 `/actuator.*`），4xx 不计入；5xx 作为第二来源用 `or` 连接；快烧 1h/5m 双窗阈值 **0.072（BR 14.4）**，慢烧 6h/1h 双窗阈值 **0.06（BR 12）**：`ops/alerting/rules/slo.yml:1-18`、`:34-56`、`:59-105`。
- 周报/月报生成器：`offline/slo_report.py:54-69` 的 `SLI_QUERIES` 用 `aiops_requests_failed_total / aiops_requests_total`（与 `slo.yml` 的分母**不同**），`MIN_SCRAPES_PER_DAY=240`，`REQUIRED_DAYS=30`；`last_complete_day()` 只判已满 24h 的 UTC 日：`:85-92`。
- 门禁 6/7 聚合：`scripts/check_observation.py:26-27`（24 条对照记录 / 30 天覆盖）、`:90-101`（PASS/INCOMPLETE 判定）。
- 最新周报的真实读数：`docs/ops/slo-weekly-2026-12-06.json` 记录 41 次请求、0 失败、TTFT P95 2.863s、`req_p95=null`、覆盖 7/30 天（门禁 7 黄）。
- OPS §11 的承诺表：TTFT P95 < 3s、可用性 ≥ 99.5%（失败请求数 / 总请求数）：`OPS.md:472-473`。
- **重叠与缺口**：规则、周报、门禁都在；缺的是产品读面。且两个既有可用性口径不一致（`slo_report.py` 用 `aiops` 同族比值，`slo.yml` 用 `aiops 失败 / HTTP 请求 + 5xx or`）。本期必须**选一个**作为看板 `slo_met` 的口径，另一个作为诊断项，**不得再发明第三个**。

#### E. 实测缺口（起草时只读探测，2026-12-09 UTC）

复现命令（只读；起草时实跑，2026-12-09 UTC）：

```bash
curl -sS --max-time 3 -o /dev/null -w 'prometheus=%{http_code}\n' http://127.0.0.1:9090/-/ready
curl -sS --max-time 3 -o /dev/null -w 'gateway=%{http_code}\n' http://127.0.0.1:8081/actuator/health
curl -sS --max-time 3 -o /dev/null -w 'alertmanager=%{http_code}\n' http://127.0.0.1:9093/-/ready
Q() { curl -sS --max-time 5 --data-urlencode "query=$1" http://127.0.0.1:9090/api/v1/query; echo; }
Q 'up{job="opspilot"}'
Q 'sum(increase(aiops_requests_total[30d]))'
Q 'sum(increase(aiops_requests_failed_total[30d]))'
Q 'sum(sum_over_time(up{job="opspilot"}[30d])) / sum(count_over_time(up{job="opspilot"}[30d]))'
Q 'histogram_quantile(0.95, sum(rate(aiops_ttft_seconds_bucket[30d])) by (le))'
Q 'count(aiops_ttft_seconds_bucket{le="3.0"})'
Q 'count(aiops_request_seconds_bucket)'
curl -sS --max-time 5 http://127.0.0.1:9090/api/v1/alerts
```

关键读数：

| 探测 | 结果 | 含义 |
|---|---|---|
| Prometheus `127.0.0.1:9090/-/ready` | `200` | Prometheus 在跑 |
| 网关 `127.0.0.1:8081/actuator/health` | 连接拒绝（curl exit 7） | 网关此刻不在线 |
| Alertmanager `127.0.0.1:9093/-/ready` | 连接拒绝（curl exit 7） | 本期不依赖它 |
| `up{job="opspilot"}` | `0` | Prometheus 抓不到网关 |
| `OpsPilotDown` | `firing`，`activeAt=2026-12-09T04:03:06Z` | 既有 down 告警在真实工作 |
| 30d `sum(increase(aiops_requests_total[30d]))` | `122.0008914870296` | 请求量很小 |
| 30d `sum(increase(aiops_requests_failed_total[30d]))` | `0` | 朴素可用性 100% |
| 30d `up` 覆盖率 | `0.5181601677744997` | **只有 51.8% 的时间有 up=1** |
| 30d TTFT P95 | `8.375186226249998` s | 稀疏数据上的 P95，已超 3s |
| `aiops_ttft_seconds_bucket{le="3.0"}` | 空 | 现有 TTFT 直方图**没有精确 3.0s 桶**（默认最近桶 2.863311529 / 3.22122547） |
| `aiops_ttft_slo_seconds_bucket{le="3.0"}` | 空（指标尚不存在） | 本期要新增的独立 SLO 直方图 |
| `aiops_request_seconds_bucket` | 空 | 请求耗时 P95 不可算（Timer 无直方图） |

结论：

1. 0 失败 / 122 请求 + 51.8% 覆盖 = **不能判绿**。看板必须把覆盖门禁放在与 SLI 同等位置，覆盖不足时 `slo_met=null`。
2. 延迟 SLO 要可判定，必须有一个**与分母同生共死**的精确 3.0s 桶。把桶直接加到旧 `aiops.ttft.seconds` 上，30d 分子只覆盖加桶后的观测、分母仍含加桶前的观测（跨重启的 counter reset 也不会让旧观测进入新桶），SLI 会系统性偏低；因此新增**独立** `aiops.ttft.slo.seconds` 直方图，旧直方图不动。否则只能用 2.863s 近似，等于偷偷改了承诺线。
3. 请求耗时 P95 今天不可算（`req_p95=null` 已出现在周报里）；本期**不承诺**请求耗时 SLI，避免用一个没有直方图的 Timer 编数字。
4. 看板由网关注入，网关宕机时看板本身也不可用；这是**自监控盲区**，必须如实写进边界，由既有 `OpsPilotDown` 告警兜住。

#### F. 既有门禁与真值机制（本期 Verification 必须落在这些上面）

- CI 作业：java/coverage、smoke、redteam、sbom、benchmark、security/Trivy、static-gate、panel-contract、provenance/doc-numbers/public-copy/answer-eval/evidence-pack、e2e Playwright、python pytest、shell 语法：`.github/workflows/ci.yml`（java `:14`、smoke `:36`、static-gate `:156`、panel-contract `:172`、e2e `:225`、python `:263`）。
- 面板字面量契约 10 层：路径↔Controller、指标键↔磁贴、`/state` 键、actuator 暴露、`esc(ev.sub)`、copilot/auth 路径、SSE 帧、请求体字段、`X-Opshilot-Surface`：`scripts/check_panel_contract.sh:1-4`、`:13-20`、`:34-49`、`:51-60`、`:62-67`、`:70-105`、`:108-125`。
- 文档数字契约 `offline/doc_numbers.py`（34 条登记、53 处引用，`--check` 退 0）、对外用词门闩 `scripts/check_public_copy.py`、领域词门闩 `scripts/check_domain_words.py`、报告↔语料同代 `offline/provenance.py --check`。
- 覆盖率地板 `LINE_FLOOR=46.0`：`scripts/check_coverage.py`。
- 当前计数（起草时实测）：Java `@Test` 747、Python `def test_` 678、e2e 12、ADR 54。新增测试后由 `doc_numbers --show` 现算更新 README/repo-map，不写死快照。

### 2.3 本期范围 / 非范围

**做（一条纵切）**

1. 网关新增一个**只读 GET** SLO 汇总端点，服务端只读 Prometheus HTTP API。
2. 新增 `com.opspilot.slo` 领域包：Prometheus 客户端、SLI/SLO 计算、覆盖门禁、缺失数据语义。
3. 新增**独立** `aiops.ttft.slo.seconds` 直方图（精确 3.0s SLO 桶），`ttft()` 同时写旧/新两个 Timer；旧 `aiops.ttft.seconds` 的桶集不动。
4. 控制台新增第三个 **SLO 页签**（平台管理员可见；非平台渲染锁定态）。
5. 只读联动 Prometheus 里既有的 `OpsPilotSloFastBurn` / `OpsPilotSloSlowBurn` / `OpsPilotDown` 状态。
6. 一条命令的 live + 6 个 criterion-control 场景证据卡。
7. ADR-0055、CONTEXT 词条、README/repo-map/运维文档、测试与门禁更新。

**不做（明确边界，理由见第 8 节）**

- 不新建时序库、不改 scrape 配置、不改 Alertmanager、不新增告警规则、不写 silence。
- 不做 per-tenant SLO（现有指标没有 tenant 标签；硬做就是假数）。
- 不做请求耗时 SLI（`aiops_request_seconds_bucket` 无数据）。
- 不做告警处置流、事故建单、自动修复、写端点、DB migration。
- 不改 `offline/slo_report.py`、`scripts/check_observation.py`、门禁 6/7 口径与历史周报。
- 不接生产 Prometheus；只接当前部署的 `127.0.0.1:9090`（可配，但仍限环回）。
- 不引入 Grafana、前端框架、图表库或任何新 Maven/npm 依赖。

## 3. 产品设计

### 3.1 用户故事

1. **平台 SRE**：打开 SLO 页签，先看到「这个结论能不能信」（覆盖、样本量、数据时间），再看到可用性与 TTFT 的目标、当前值、错误预算余额和多窗口燃烧率。
2. **平台 SRE**：当 Prometheus 不可达、序列为空或覆盖不足时，看到明确的**断流/空态/降级**说明与 `—`，而不是一个绿色的 100%。
3. **平台 SRE**：在同一屏看到既有 SLO 快烧/慢烧/down 告警的当前状态，点开能看到 Prometheus 的真实告警页；但这里**不能**确认、静默或建单。
4. **审计/复核者**：跑一条命令，得到 live 真实读数 + 降级对照 + 每个判据的通过/失败，证据里明确标注哪些是 live、哪些是判据级控制。

### 3.2 信息架构与页面

落点：现有单页控制台的第三个页签 **SLO**（`#slo`），不新建 HTML 文件。页签可见性与「维护者面板」一致：非平台身份可见但锁定，锁定态不发请求、不渲染任何数字。

首屏自上而下：

1. **状态条**：`scope=deployment`、SLO 窗口 `30d UTC`、覆盖窗口 `7d`、`evaluated_at`、数据源 URL、状态徽标（`ok/partial/no_data/unavailable`）、手动刷新按钮、60s 自动刷新开关。
2. **两张 SLO 卡**（并排，窄屏堆叠）：
   - 可用性：目标 99.5%、当前 SLI、错误预算总量/已消耗/剩余、`slo_met`、样本量、置信提示。
   - 首 token 延迟：目标「≥95% 的 TTFT ≤ 3.0s」、当前 SLI、预算、`slo_met`、样本量、置信提示。
   - 每张卡都有「口径」展开：分子/分母的 PromQL、窗口、缺失语义。
3. **多窗口燃烧率表**：5m / 1h / 6h / 30d 四行 × 两条 SLO 两列；空值显示 `—`；旁边注明「告警阈值以 `ops/alerting/rules/slo.yml` 为准，本页只读展示」。
4. **覆盖与数据质量块**：`up` 覆盖率、up=1 样本数/总样本数、最后抓取时间、覆盖门禁 0.995 是否通过、失败原因列表。
5. **告警联动条**：三条固定告警的当前状态（`inactive/pending/firing`）、`activeAt`、severity；右侧给出 Prometheus 告警页地址（文本；证据卡里给可点的真实链接）。
6. **页脚**：数据源、窗口时区、刷新时间、运行手册 `docs/ops/slo-dashboard.md`、证据命令。

**三态映射（任务要求的空态/断流/降级）**

| 产品态 | API `status` | 触发 | 页面行为 |
|---|---|---|---|
| 空态 | `no_data` | Prometheus 可达，但序列为空 / 分母为 0 | 全部数字 `—`，说明「窗口内没有可用样本」 |
| 断流 | `unavailable` | 连不上 / 超时 / 非 2xx / 响应形状不对 | 全部数字 `—`，显示错误码、数据源、重试；**不保留旧数字当当前值** |
| 降级 | `partial` | 覆盖 < 0.995，或延迟桶缺失（该条 `unsupported`） | 数字可显示但标「暂不可判定」，`slo_met=null`；延迟桶缺失时该卡显示「口径不可用」 |
| 正常 | `ok` | 覆盖通过且两条 SLO 都可判定 | 显示 `slo_met` 的达标/未达标，不把「未达标」画成错误 |

`loading` 是前端独立态（骨架屏），不进入 API 枚举。任何情况下**不得**用 0 填充缺失值、不得把上一次成功读数当当前值。

### 3.3 数据流

```text
[OpsShield 网关 :8081]
  /actuator/prometheus  <--- scrape 15s ---  [Prometheus :9090, 30d retention]
                                                     ^
                                                     |  GET /api/v1/query?query=...&time=<evaluated_at>
                                                     |  GET /api/v1/alerts
[浏览器 SLO 页签] --GET /api/v1/admin/slo/summary--> [AdminController]
                                                       -> SloService
                                                          -> PrometheusClient（环回、http、无重定向、超时）
                                                          -> 计算 SLI / 预算 / 燃烧率 / 覆盖门禁
                                                       <- JSON（数字或 null；200 + status）
[浏览器] 渲染 ok / partial / no_data / unavailable
```

没有写路径、没有新库、没有 Alertmanager 依赖。浏览器**不直连** Prometheus。

### 3.4 SLI/SLO 定义（草案按 Q1 选项 A 写）

#### 可用性

- 窗口：30 天滚动，UTC，`end = evaluated_at`，`start = end - 30d`。
- 分子：`sum(increase(aiops_requests_failed_total[30d]))`。
- 分母：`sum(increase(aiops_requests_total[30d]))`。
- `sli = 1 - failed / total`（`total > 0`；否则 `null`）。
- 若 `failed > total`（超出 `1e-9` 容差）或 `sli` 落在 `[0,1]` 之外：`sli=null`、`status=no_data`、`reason=ratio_out_of_range`；**不夹到 0/1**，因为那会把口径错误伪装成健康。
- 目标 `0.995`；错误预算总量 `1 - 0.995 = 0.005`。
- 这是 `offline/slo_report.py:58-69` 与 `OPS.md:473` 的口径，与门禁 6/7 同族。
- 5xx 诊断项单独展示，不参与 `slo_met`：
  `sum(increase(http_server_requests_seconds_count{job="opspilot",status=~"5..",uri!~"/actuator.*"}[30d])) / sum(increase(http_server_requests_seconds_count{job="opspilot",uri!~"/actuator.*"}[30d]))`。
  因为 `slo.yml` 的告警口径与周报口径不同，本期不把两者混成一个数；API 的 `diagnostics.query` 返回这条 PromQL。

#### 首 token 延迟

- 语义：**≥95% 的 TTFT 观测值 ≤ 3.0s**，等价于 P95 ≤ 3.0s（`le` 为包含边界；承诺原文是 `< 3s`，边界差由 5% 预算吸收）。
- 数据源：**独立** SLO 直方图 `aiops.ttft.slo.seconds`（Prometheus 侧 `aiops_ttft_slo_seconds_*`），由 `OpsMetrics.ttft(ms)` 与旧 TTFT Timer **并行记录同一个值**；旧 `aiops.ttft.seconds` 继续供 P50/P95/P99 与 `offline/slo_report.py` 使用，桶集不动。
- 分子：`sum(increase(aiops_ttft_slo_seconds_bucket{le="3.0"}[30d]))`。
- 分母：`sum(increase(aiops_ttft_slo_seconds_count[30d]))`。
- `sli = good / total`；目标 `0.95`；预算 `0.05`。
- 分母只含**已经产生首 token** 的请求；未产生首 token 的失败由可用性 SLI 覆盖，不在这里重复计。
- 若 `aiops_ttft_slo_seconds_count > 0` 但 `aiops_ttft_slo_seconds_bucket{le="3.0"}` 不存在：`status=unsupported`，`sli=null`，`reason=latency_bucket_missing`；**禁止**退化到旧直方图的 2.863s 桶。
- **为什么不把 3.0s 桶加到旧直方图**：旧 `aiops_ttft_seconds_count` 的 30d `increase` 会包含加桶前的观测，而新桶从 0 开始；两者不同源，SLI 会系统性偏低。独立直方图让分子和分母从同一天开始，30d 窗口内始终一致。代价是新增一组时间序列（一个 Timer 的桶数约 10 条），可忽略。

#### 错误预算与燃烧率

对任一条 SLO、任一窗口 `w`：

```text
budget_total   = 1 - target
consumed(w)    = 1 - sli(w)                 # 失败比例
remaining(w)   = budget_total - consumed(w) # 可为负，表示超支；不截断
remaining_ratio(w) = remaining(w) / budget_total
burn(w)        = consumed(w) / budget_total # 30d 的 burn 即累计消耗倍数
```

- 多窗口：5m、1h、6h、30d 各算一次；分母为 0 时该窗口 `burn=null`。
- 看板**不重新判定**快烧/慢烧；告警状态直接读 Prometheus 的既有规则结果。燃烧率数值旁的阈值说明只作文档引用，不作为第二条告警事实。
- 30d 的 `remaining` 是主数字；5m/1h/6h 用于看趋势。超支时 `remaining` 为负数，UI 显示「超支 X%」，不夹到 0。

#### 缺失数据与可判定性

| 情形 | `sli` | `status` | `slo_met` |
|---|---|---|---|
| 分母 > 0，分子/分母有限 | 数值 | `ok`（若覆盖通过） | `true/false` |
| 分母 = 0 或序列为空 | `null` | `no_data` | `null` |
| 非有限值（NaN/±Inf） | `null` | `no_data`（reason `non_finite`） | `null` |
| `failed > total` 或 `sli` 越界 | `null` | `no_data`（reason `ratio_out_of_range`） | `null` |
| Prometheus 不可达/超时/非 2xx | `null` | `unavailable` | `null` |
| 覆盖 < 0.995 | 数值可保留 | `partial` | `null` |
| 延迟 SLO 直方图的 3.0s 桶缺失且 count>0 | `null` | `unsupported` | `null` |

覆盖门禁失败时，两条 SLO 的 `status` 都置 `partial`（即使公式本身可算），`slo_met=null`；这是唯一会让两条同时不可判定的情形。单条 `no_data`/`unsupported` 只影响该条。

**绝不**把缺失写成 0；**绝不**在 `partial` 时给绿色 `slo_met=true`。

#### 样本量与置信

- `samples.total` 原样返回：可用性 = 窗口内请求总数，延迟 = 窗口内 TTFT 观测数。
- `confidence = "ok"` 当对应样本数 ≥ `min-samples-for-confidence`（默认 1000），否则 `"low"`。
- 这是**展示提示**，不是第三道门禁：`slo_met` 仍由覆盖门禁与公式决定；但 UI 必须显示「样本不足，结论仅供参考」。
- 当前 122 次请求会得到 `confidence=low`，这是事实，不隐藏。

#### 时间与时区

- 所有窗口用 UTC；`evaluated_at` 由网关生成一次，作为 `time` 参数传给**每一条** PromQL，保证同一屏的数字同一求值时刻。
- `start = evaluated_at - window`；周报的「只判已满 24h 的 UTC 日」规则**不适用**于本看板（看板是滚动窗口，不是日终结算），但看板不得把未完结的日终数据写成「日覆盖」结论；覆盖用 `up` 比率表达，不输出「覆盖天数」。
- 网关与 Prometheus 时钟偏差会平移窗口；默认同机/NTP，作为风险登记。

### 3.5 最小 API

`GET /api/v1/admin/slo/summary`

- 认证：`JwtAuthFilter` 既有 JWT；RBAC 复用 `AdminController.requirePlatformAdmin`（`role=platform ∧ auth_level>=3`）。
- 无 token → 401；非平台 → 403 + 既有 `logAdmin(..., "refused", ...)` 审计；成功**不落审计**（60s 轮询不得污染证据流，与 `/state` 同纪律）。
- 参数：`window=30d` 可选，只接受 `30d`（或省略）；其他值 400。不做时间范围任意查询，避免把看板变成 PromQL 代理。
- 读写语义：GET 无副作用，天然幂等；没有写入，故不需要幂等键、去重表或租户归属写入。重复请求可能因 `evaluated_at` 前进而略有不同，`evaluated_at` 就是版本。P1 不做服务端缓存（多标签页各自 60s 轮询可接受）；若未来要加短 TTL 缓存，另立契约。
- 响应头：`Cache-Control: no-store`。
- 上游 Prometheus 不可达/超时用 **HTTP 200 + `status=unavailable`**，不用 5xx：这样 UI 能区分「数据源断流」与「网关自身故障」，并拿到结构化 `reasons`；鉴权失败仍是 401/403。
- 客户端纪律：只允许 `http` + 环回（`127.0.0.1`/`localhost`/`::1`，解析后所有 IP 仍环回）、无 userinfo、不跟随重定向、不发送凭证、响应体上限 1 MiB；非 2xx、超限、JSON 形状错误 → `unavailable`（`reason=prometheus_bad_response`），未预期运行时异常才允许 500，且不得把堆栈或 URL 凭证返回前端。
- 响应体（形状；数值为类型占位，不是实测）：

```json
{
  "schema": 1,
  "scope": "deployment",
  "tenant": null,
  "window": {"start": "<RFC3339 UTC>", "end": "<RFC3339 UTC>", "duration": "30d", "timezone": "UTC"},
  "evaluated_at": "<RFC3339 UTC>",
  "source": {"kind": "prometheus", "url": "http://127.0.0.1:9090", "job": "opspilot", "query_count": 0, "query_latency_ms": 0},
  "status": "ok|partial|no_data|unavailable",
  "reasons": ["<stable_snake_case_code>"],
  "coverage": {
    "window": "7d",
    "scrape_ratio": "<number|null>",
    "up_samples": "<integer|null>",
    "total_samples": "<integer|null>",
    "last_scrape_at": "<RFC3339 UTC|null>",
    "gate": 0.995,
    "passed": "<boolean|null>",
    "queries": {
      "up": "sum(sum_over_time(up{job=\"opspilot\"}[7d]))",
      "total": "sum(count_over_time(up{job=\"opspilot\"}[7d]))",
      "last_scrape": "max(timestamp(up{job=\"opspilot\"}))"
    }
  },
  "slos": [
    {
      "id": "availability",
      "title": "可用性",
      "target": 0.995,
      "window": "30d",
      "sli": "<number|null>",
      "sli_unit": "ratio",
      "formula": "1 - failed / total",
      "numerator": {"name": "failed_requests", "value": "<number|null>", "query": "sum(increase(aiops_requests_failed_total[30d]))"},
      "denominator": {"name": "total_requests", "value": "<number|null>", "query": "sum(increase(aiops_requests_total[30d]))"},
      "error_budget": {"total": 0.005, "consumed": "<number|null>", "remaining": "<number|null>", "remaining_ratio": "<number|null>"},
      "burn": {"5m": "<number|null>", "1h": "<number|null>", "6h": "<number|null>", "30d": "<number|null>"},
      "samples": {"total": "<number|null>"},
      "confidence": "ok|low",
      "slo_met": "<boolean|null>",
      "status": "ok|partial|no_data|unsupported",
      "reason": "<string|null>",
      "queries": {"5m": "<PromQL>", "1h": "<PromQL>", "6h": "<PromQL>", "30d": "<PromQL>"}
    },
    {
      "id": "latency_ttft",
      "title": "首 token 延迟",
      "target": 0.95,
      "threshold_seconds": 3.0,
      "window": "30d",
      "sli": "<number|null>",
      "sli_unit": "ratio",
      "formula": "share of TTFT observations <= 3.0s",
      "numerator": {"name": "ttft_within_3s", "value": "<number|null>", "query": "sum(increase(aiops_ttft_slo_seconds_bucket{le=\"3.0\"}[30d]))"},
      "denominator": {"name": "ttft_count", "value": "<number|null>", "query": "sum(increase(aiops_ttft_slo_seconds_count[30d]))"},
      "error_budget": {"total": 0.05, "consumed": "<number|null>", "remaining": "<number|null>", "remaining_ratio": "<number|null>"},
      "burn": {"5m": "<number|null>", "1h": "<number|null>", "6h": "<number|null>", "30d": "<number|null>"},
      "samples": {"total": "<number|null>"},
      "confidence": "ok|low",
      "slo_met": "<boolean|null>",
      "status": "ok|partial|no_data|unsupported",
      "reason": "<string|null>",
      "queries": {"5m": "<PromQL>", "1h": "<PromQL>", "6h": "<PromQL>", "30d": "<PromQL>"}
    }
  ],
  "diagnostics": {
    "http_5xx_ratio": "<number|null>",
    "query": "sum(increase(http_server_requests_seconds_count{job=\"opspilot\",status=~\"5..\",uri!~\"/actuator.*\"}[30d])) / sum(increase(http_server_requests_seconds_count{job=\"opspilot\",uri!~\"/actuator.*\"}[30d]))"
  },
  "alerts_status": "ok|unavailable",
  "alerts": [
    {"name": "OpsPilotSloFastBurn", "state": "inactive|pending|firing", "active_at": "<RFC3339 UTC|null>", "value": "<string|null>", "severity": "critical|warning"},
    {"name": "OpsPilotSloSlowBurn", "state": "inactive|pending|firing", "active_at": "<RFC3339 UTC|null>", "value": "<string|null>", "severity": "critical|warning"},
    {"name": "OpsPilotDown", "state": "inactive|pending|firing", "active_at": "<RFC3339 UTC|null>", "value": "<string|null>", "severity": "critical"}
  ],
  "links": {"prometheus_alerts": "http://127.0.0.1:9090/alerts", "runbook": "docs/ops/slo-dashboard.md"}
}
```

字段纪律：

- `tenant` 恒为 `null`，`scope` 恒为 `deployment`；这是**显式声明**，不是遗漏。
- `coverage.window` 恒为 `7d`，`slos[].window` 恒为 `30d`；覆盖门禁与 SLO 窗口**不同源**，不得把 7d 覆盖写成 30d。
- `slos` 恰好两条，顺序固定为 `availability`、`latency_ttft`；UI 不按数组顺序猜。
- `alerts` 恰好三条，缺失的告警以 `inactive` 返回，保证 UI 列表稳定。
- 所有数字是 JSON number 或 `null`；禁止字符串数字、`NaN`、`Infinity`。
- `queries[w]` 是该窗口的**比值** PromQL（用于复算 `sli`/`burn`）；30d 的分子/分母另在 `numerator`/`denominator`。三者都返回实际使用的字符串，供复核者手算；不含凭证。
- `source.url` 不含 userinfo（配置校验保证）。

**配置（`application.yml`，全部可被环境变量覆盖；默认值即承诺）**

```yaml
opspilot:
  slo:
    prometheus-url: ${SLO_PROMETHEUS_URL:http://127.0.0.1:9090}
    connect-timeout-ms: ${SLO_CONNECT_TIMEOUT_MS:1000}
    read-timeout-ms: ${SLO_READ_TIMEOUT_MS:2500}
    total-timeout-ms: ${SLO_TOTAL_TIMEOUT_MS:5000}
    coverage-gate: ${SLO_COVERAGE_GATE:0.995}
    availability-target: ${SLO_AVAILABILITY_TARGET:0.995}
    latency-target: ${SLO_LATENCY_TARGET:0.95}
    min-samples-for-confidence: ${SLO_MIN_SAMPLES_FOR_CONFIDENCE:1000}
```

- `window=30d` 与 `threshold_seconds=3.0` 是本期**固定**值（改变它们等于改承诺，另立契约），不做配置。
- `prometheus-url` 必须通过环回校验（`http`、host ∈ `{127.0.0.1, localhost, ::1}`、解析后所有 IP 仍环回、无 userinfo、不跟随重定向）；启动失败即拒绝启动。
- `total-timeout-ms` 是端点总预算；`read-timeout-ms` 是单条 PromQL 的读超时。超预算 → `unavailable`，不重试。
- `SLO_*` 变量名写入 `.env.example`，不写值。

### 3.6 覆盖门禁（**7d**，owner 2026-12-09 选定）

- 门禁窗口固定 **7d**，与 SLO 的 **30d** 窗口分开：门禁回答「数据链路现在是否可靠」，不是「30 天里一分不差」。
- `scrape_ratio = sum(sum_over_time(up{job="opspilot"}[7d])) / sum(count_over_time(up{job="opspilot"}[7d]))`（外层 `sum` 让多实例部署也能得到一个部署级比值）。
- 门禁 `0.995`：低于它时，7d 内的抓取缺口已经足以让读数不具决策力。
- `passed = scrape_ratio >= 0.995`；`scrape_ratio` 为 `null` 时 `passed=null`、`status=no_data`。
- `last_scrape_at` 是最后一条 `up` 样本的时间（**无论 up=0/1**）：它回答「Prometheus 还在抓吗」，与「目标活着吗」由 `up` 值和覆盖率分别回答。
- 覆盖不通过 → 顶层 `status=partial`，**两条** SLO 的 `slo_met=null`；数字可展示但标「暂不可判定」。
- **顶层状态优先级**（按顺序短路）：
  1. Prometheus 不可达/超时/非 2xx → `unavailable`；
  2. 覆盖 `scrape_ratio=null` 或两条 SLO 都是 `no_data` → `no_data`；
  3. 覆盖 `< gate`，或任一条 SLO 是 `no_data`/`unsupported`/`partial` → `partial`；
  4. 否则 → `ok`。
- **单条 SLO 的缺失只影响该条**：一条 `no_data`/`unsupported` 时，另一条仍可给出 `slo_met`；顶层仍是 `partial`，UI 要分别标注。覆盖门禁失败是例外：两条都 `slo_met=null`。
- 7d 覆盖只决定**可判定性**，不修改 30d SLI 与错误预算的计算。
- **不得**为了把当前读数变绿而降低门禁；门禁是承诺的一部分，不是测试开关，也不是配置项。

### 3.7 告警联动

- 只读 `GET {prometheus}/api/v1/alerts`，过滤固定三条：`OpsPilotSloFastBurn`、`OpsPilotSloSlowBurn`、`OpsPilotDown`。
- `state` 原样映射 `inactive/pending/firing`；`activeAt` 转 RFC3339 UTC；`value` 保留 Prometheus 原字符串。
- `/api/v1/alerts` 失败时：`alerts_status=unavailable`，`alerts` 仍返回三条 `inactive`，**不拖垮** SLO 主体（SLO 仍可判定）。UI 在 `alerts_status=unavailable` 时必须把告警条渲染成「告警状态不可达」，**不得**把三条 `inactive` 当成「没有告警」的事实。
- 不调用 Alertmanager，不读 silence，不确认，不建单；链接只作为文本/证据卡里的真实 URL。

### 3.8 证据卡（与 ShopPilot「运营视图」同级）

一条命令：

```bash
python offline/slo_dashboard_probe.py --live --scenarios --out "docs/ops/evidence/slo-dashboard-$(date -u +%Y%m%dT%H%M%SZ)"
```

产物：

- `report.json`：机器可读；含 `git.head`、`git.status_short`、`environment`、`live`、`scenarios[]`、`assertions[]`。
- `report.md`：人读表；每个场景一行，列 `source / status / coverage / availability.sli / latency.sli / slo_met / label`。
- `summary.txt`：`PASS/FAIL` 与通过数。

场景与标签：

| 场景 | 数据源 | 期望 | 标签 |
|---|---|---|---|
| `live` | 真实网关 + 真实 Prometheus | 实际状态（当前应为 `partial` 或 `unavailable`）；记录真实告警 | `live` |
| `ok` | 进程内 fake Prometheus：覆盖 1.0、可用性 0.999、延迟 0.98 | `ok`，两条 `slo_met=true` | `criterion-control` |
| `partial` | fake：覆盖 0.518、可用性 1.0 | `partial`，`slo_met=null` | `criterion-control` |
| `no_data` | fake：全部空向量 | `no_data`，`sli=null` | `criterion-control` |
| `unavailable` | 网关指向关闭端口 | `unavailable`，`sli=null`，HTTP 200 | `criterion-control` |
| `latency_unsupported` | fake：`count>0`、无 `le="3.0"` 桶 | `latency.status=unsupported`，`sli=null` | `criterion-control` |
| `alerts_unavailable` | fake：PromQL 正常、`/api/v1/alerts` 返 500 | `status` 仍可判定，`alerts_status=unavailable`，SLO 主体不变 | `criterion-control` |

live 段必须包含：

- 真实请求：`GET /api/v1/admin/slo/summary`，记录 HTTP 状态与 JSON。
- 独立复算：用响应里的 `queries` + `evaluated_at` 直接查 Prometheus，逐项比对（容差 `1e-6`）。
- 真实告警：`/api/v1/alerts` 的当前状态。
- 真实链接：`http://127.0.0.1:8081/#slo`、`http://127.0.0.1:9090/alerts`。
- Prometheus 侧 `/api/v1/query` 请求计数增量（证明网关确实查询了 Prometheus，而不是读缓存/编数）。

报告必须显式写：**live 段是真实读数；scenario 段是判据级控制（fake Prometheus），不是生产数据。** 不得把 fake 场景的绿色当作 live 绿色。

安全：报告不得包含 token、口令、Authorization 头、`.env` 内容；登录请求体不落盘；`Authorization` 只以 `<redacted>` 形式出现。

## 4. Allowed paths

### 4.1 本期契约与文档

- `plans/o-p1-monitoring-slo.md`（本契约）
- `docs/adr/0055-slo-dashboard-readonly-prometheus.md`（新增）
- `docs/CONTEXT.md`（新增 SLO 域词条：SLI、SLO、错误预算、燃烧率、覆盖门禁；含 `_对外_` 行。建议 canonical/对外：`服务水平目标（SLO）→ SLO`、`服务水平指标（SLI）→ SLI`；错误预算/燃烧率/覆盖门禁用 `_对外_: 无对外别名`，避免 `check_public_copy` 把中文 canonical 当成漏出）
- `docs/repo-map.md`（模块表、ADR 计数、测试计数）
- `README.md`（入口矩阵新增 SLO 行、测试计数、ADR 徽标）
- `docs/ops/slo-dashboard.md`（新增运行手册：启动、三态、证据命令、边界）
- `docs/ops/evidence/slo-dashboard-<UTC-stamp>/`（新增证据产物：`report.json` / `report.md` / `summary.txt`）

### 4.2 后端

- `src/main/java/com/opspilot/slo/`（新包；建议文件：`SloConfiguration.java`、`SloProperties.java`、`PrometheusClient.java`、`SloService.java`、`SloView.java`）
- `src/main/java/com/opspilot/gateway/AdminController.java`（新增 `GET /slo/summary`；注入 `SloService`，保留既有测试便捷构造，新增依赖只在主构造注入，测试用显式 stub，生产路径不得为 null）
- `src/main/java/com/opspilot/metrics/OpsMetrics.java`（新增独立 SLO 直方图 `aiops.ttft.slo.seconds`；旧 TTFT 直方图不动）
- `src/main/resources/application.yml`（`opspilot.slo.*` 配置与默认值）
- `.env.example`（仅新增 `SLO_*` 变量名，不含值）

### 4.3 前端与契约门禁

- `src/main/resources/static/index.html`（第三个页签、SLO 视图、状态渲染、60s 刷新、锁定态）
- `scripts/check_panel_contract.sh`（新增第 11 层：SLO 路径/响应键/前端消费点）

### 4.4 测试

- `src/test/java/com/opspilot/slo/`（新测试：`SloServiceTest.java`、`PrometheusClientTest.java`；用 JDK `HttpServer` 或可注入客户端，不引入新依赖）
- `src/test/java/com/opspilot/gateway/AdminControllerTest.java`（SLO 端点加入既有 3 身份矩阵）
- `src/test/java/com/opspilot/metrics/OpsMetricsTest.java`（断言新 SLO 直方图 `le="3.0"` 存在、`ttft(ms)` 同时写入新旧 Timer、旧直方图桶集不变）
- `src/test/java/com/opspilot/gateway/StaticUiContractTest.java`（SLO 页签/三态/无假数锚点）
- `offline/slo_dashboard_probe.py`（新增；stdlib-only，复用 `localapi`）
- `offline/tests/test_slo_dashboard_probe.py`（新增；fake Prometheus/断言极性）
- `e2e/test_slo_dashboard.py`（新增；Playwright，fake Prometheus fixture）
- `e2e/conftest.py`（**仅当**需要共享 SLO fake-Prometheus fixture 时允许改；不得改其他 e2e 行为）

### 4.5 明确不在 Allowed paths（本次不得改）

`ops/alerting/**`、`docker-compose.yml`、`scripts/daily_stack.sh`、`scripts/alert_bridge.py`、`offline/slo_report.py`、`scripts/check_observation.py`、`src/main/resources/db/migration/**`、`pom.xml`、`src/main/java/com/opspilot/gateway/ChatOrchestrator.java`、`src/main/java/com/opspilot/alert/**`、`src/main/java/com/opspilot/incident/**`、`src/main/java/com/opspilot/config/RestClientConfig.java`、`docs/ops/slo-weekly-*.{json,md}`。

## 5. Acceptance criteria

> 原则：AC 不要求 live 读数为 `ok`。当前真实环境是 `partial`/`unavailable`；验收要求**读数与独立复算一致、状态诚实**。任何一条 AC 不得用改/删/弱化断言换通过。

**AC1 真实数据源，无第二时序库。** 新端点只通过 Prometheus HTTP API 取数；`SloService`/`PrometheusClient` 无 DB 写、无 migration、无新存储。证据：代码审查 + `git diff --name-only origin/main...HEAD -- src/main/resources/db/migration` 为空 + 证据卡记录 Prometheus `/api/v1/query` 请求计数增量 > 0。

**AC2 鉴权与审计。** 无 token → 401；非平台身份（`role != platform` 或 `auth_level < 3`）→ 403，且既有 `logAdmin(..., "refused", ...)` 留痕；平台管理员 → 200；成功不落审计。证据：`AdminControllerTest` 三身份矩阵 + live 401/403（403 用临时 H2 里 seed 的非平台用户）。

**AC3 可用性公式与预算。** `sli = 1 - failed/total`，分子分母分别是 30d `aiops_requests_failed_total` / `aiops_requests_total`，同一 `evaluated_at`；`budget_total=0.005`；`consumed=1-sli`；`remaining=budget_total-consumed`（可为负）；`remaining_ratio=remaining/budget_total`；`slo_met = sli >= 0.995`（仅当可判定）。`failed > total` 或 `sli` 越界 → `null` + `ratio_out_of_range`，不夹值。证据：单测覆盖正常/零分母/超支/越界；证据卡用响应里的 `queries` 独立复算，容差 `1e-6`。

**AC4 延迟公式与独立 3.0s SLO 直方图。** `/actuator/prometheus` 存在 `aiops_ttft_slo_seconds_bucket{le="3.0"}` 与 `aiops_ttft_slo_seconds_count`；旧 `aiops_ttft_seconds_*` 的桶集与语义不变；`sli = new_bucket3s / new_count`；目标 0.95；`new_count>0` 而 3.0s 桶缺失 → `latency.status=unsupported`、`sli=null`，不得回退到旧直方图的 2.863s。理由：旧直方图的 30d 分母含加桶前观测，新桶从 0 开始；独立直方图让分子分母同源。证据：`OpsMetricsTest` 断言新旧两个 Timer 都被写入、新桶存在、旧桶集不变；live `curl /actuator/prometheus | grep 'aiops_ttft_slo_seconds_bucket{le="3.0"}'`；fake 场景 `latency_unsupported`。

**AC5 覆盖门禁（7d）与缺失语义。** `coverage.window="7d"`，`scrape_ratio` 由 `sum(sum_over_time(up[7d])) / sum(count_over_time(up[7d]))` 计算，`slos[].window="30d"` 不得混用；`<0.995` → 顶层 `partial`、两条 `slo_met=null`；序列空/分母 0 → **该条** `no_data`、`sli=null`（两条都空才顶层 `no_data`）；Prometheus 不可达/超时 → HTTP 200 + 顶层 `unavailable`、全部数值 `null`；JSON 中无 `NaN`/`Infinity`。证据：live（网关连续在线不足 7 天时应为 `partial`）+ 响应里 `coverage.queries` 的 7d 独立复算；fake 场景；`grep -E 'NaN|Infinity'` 报告为 0。

**AC6 告警只读联动。** `alerts` 固定三条，状态来自 Prometheus `/api/v1/alerts`；`/api/v1/alerts` 失败只置 `alerts_status=unavailable`，不改变 SLO 主体；不新增告警规则、不依赖 Alertmanager、不写 silence。证据：fake `alerts_unavailable` 场景 + live 当前 `OpsPilotDown=firing` + `git diff -- ops/alerting` 为空。

**AC7 SLO 页签与三态。** 单页控制台新增 `SLO` 页签（`#slo`），非平台渲染锁定态且不发请求；首屏含状态条、两张 SLO 卡、多窗口燃烧率、覆盖块、告警条、页脚；`loading/no_data/unavailable/partial/ok` 五态可区分；`no_data`/`unavailable` 的数值显示 `—`；覆盖门禁导致的 `partial`，两条的 `slo_met` 都显示 `—`，SLI 数字可显示但必须标「暂不可判定」；单条缺失导致的 `partial` 只让该条的 `sli/slo_met` 显示 `—`，另一条可显示结果，但整体仍标 `partial`；`partial` 不得渲染成整体达标；断流时不显示旧数字当当前值；`alerts_status=unavailable` 时告警条显示「告警状态不可达」而不是三条 `inactive`；无新前端库/CDN。证据：`StaticUiContractTest` + Playwright `e2e/test_slo_dashboard.py` + `check_panel_contract.sh` 第 11 层。

**AC8 面板契约第 11 层。** `check_panel_contract.sh` 新增 SLO 层：HTML fetch 的 `/api/v1/admin/slo/summary` 在 `AdminController` 有映射；响应键（`status/coverage/slos/alerts/slo_met/error_budget/burn`）在后端与前端两侧都有字面量消费；改名/删键即红。证据：脚本输出 11 层全 PASS。

**AC9 一条命令的证据卡。** `offline/slo_dashboard_probe.py --live --scenarios` 产出三件产物；live 段真实、scenario 段标 `criterion-control`；live 独立复算容差 `1e-6`；报告无 token/口令；退出码：live 不可达时非 0（不能把断流当通过），scenario 断言失败时非 0。证据：报告文件 + 退出码 + `git status --short` 仅新增证据目录。

**AC10 全量测试与门禁。** `mvn -B test` 全绿；`python -m pytest offline/tests -q` 全绿；`python -m pytest e2e -q` 全绿（需 Playwright/Chromium）；`python offline/doc_numbers.py --check`、`(cd offline && python provenance.py --check)`、`python scripts/check_public_copy.py`、`python scripts/check_domain_words.py`、`bash scripts/check_panel_contract.sh`、`python scripts/check_coverage.py`、`bash scripts/production_gate.sh --fast` 全退 0；覆盖率不低于 46.0。证据：Verifier 亲跑。

**AC11 文档同步。** ADR-0055 记录「只读消费 Prometheus、部署级、无新库/无新告警规则、3.0s 桶、缺失语义」与否决项；CONTEXT 新增词条且有 `_对外_` 行；README 入口矩阵新增 SLO 行、测试计数与 ADR 计数按 `doc_numbers --show` 现算；repo-map 更新模块表；`docs/ops/slo-dashboard.md` 含启动、三态、证据命令、边界。证据：`doc_numbers --check` 0 + 文档审查。

**AC12 变更面封闭。** `git diff --name-only origin/main...HEAD` 只包含 Allowed paths；`ops/alerting/**`、`offline/slo_report.py`、`scripts/check_observation.py`、DB migration、告警/事故/通知代码零改动；无新 Maven/npm 依赖；无新写端点。证据：Verifier 亲跑 `git diff --name-only` 与 `git diff --stat`。

## 6. Verification commands

> 环境前置：Java 21、Maven、Python 3.11+、Node/Playwright（e2e）；Prometheus 在 `127.0.0.1:9090` 运行（`docker compose --profile alerting up -d prometheus`，或每日栈 `scripts/daily_stack.sh`）；网关在 `127.0.0.1:8081` 运行（下面给出临时 H2 的启动方式）；不需要 Alertmanager。所有命令在实现分支的独立 worktree 里执行；Windows 用 Git Bash。

```bash
set -euo pipefail

# ---------- 0. 基线绑定 ----------
git fetch origin
BRANCH=feat/o-p1-monitoring-slo
git worktree add --detach /tmp/opspilot-verify-slo "origin/$BRANCH"
cd /tmp/opspilot-verify-slo
git rev-parse HEAD
git status --short                                   # 须为空
git log -1 --format='%H %s'

# ---------- 1. 变更面 ----------
git diff --name-only "origin/main...HEAD" | sort
git diff --name-only "origin/main...HEAD" -- \
  ops/alerting offline/slo_report.py scripts/check_observation.py \
  src/main/resources/db/migration src/main/java/com/opspilot/alert \
  src/main/java/com/opspilot/incident | wc -l        # 须为 0

# ---------- 2. Java 单测 + 覆盖率 ----------
mvn -B test
python scripts/check_coverage.py

# ---------- 3. Python 单测 ----------
python -m pytest offline/tests -q
grep -c '^def test_' offline/tests/*.py | awk -F: '{s+=$2} END {print "python_tests=" s}'

# ---------- 4. 文档/面板/生产门禁 ----------
python offline/doc_numbers.py --check
(cd offline && python provenance.py --check)
python scripts/check_public_copy.py
python scripts/check_domain_words.py
bash scripts/check_panel_contract.sh
bash scripts/production_gate.sh --fast
git diff --check

# ---------- 5. 构建 + smoke ----------
mvn -B -DskipTests package
bash scripts/smoke.sh

# ---------- 6. 启动一个临时网关（memory/mock，临时 H2，随机口令） ----------
WORK="$(mktemp -d)"; mkdir -p "$WORK/data"
export H2_DB_URL="jdbc:h2:file:$WORK/data/users"
export H2_DB_PASSWORD="$(python -c 'import secrets;print(secrets.token_urlsafe(24))')"
export DEMO_PASSWORD="$(python -c 'import secrets;print(secrets.token_urlsafe(24))')"
export JWT_SECRET="$(python -c 'import secrets;print(secrets.token_urlsafe(48))')"
JAR="$PWD/target/opspilot-gateway-1.0.0.jar"
java -cp "$JAR" -Dloader.main=com.opspilot.auth.UserAdminCli \
  org.springframework.boot.loader.launch.PropertiesLauncher add \
  --user slo-platform --tenant tenant-internal --level 3 --role platform \
  --password-env DEMO_PASSWORD
java -cp "$JAR" -Dloader.main=com.opspilot.auth.UserAdminCli \
  org.springframework.boot.loader.launch.PropertiesLauncher add \
  --user slo-tenant --tenant tenant-acme --level 3 --role user \
  --password-env DEMO_PASSWORD
STORAGE_MODE=memory DASHSCOPE_MODE=mock SERVER_PORT=8081 SERVER_ADDRESS=127.0.0.1 \
  DASHSCOPE_API_KEY="" java -jar "$JAR" > "$WORK/gateway.log" 2>&1 &
GW_PID=$!
trap 'kill "$GW_PID" 2>/dev/null || true; rm -rf "$WORK"' EXIT
for _ in $(seq 1 60); do
  curl -fsS --max-time 2 http://127.0.0.1:8081/actuator/health >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS --max-time 3 http://127.0.0.1:8081/actuator/health >/dev/null

# ---------- 7. 鉴权矩阵 ----------
printf '{"username":"slo-platform","password":"%s"}' "$DEMO_PASSWORD" > "$WORK/login-platform.json"
printf '{"username":"slo-tenant","password":"%s"}' "$DEMO_PASSWORD" > "$WORK/login-tenant.json"
TOKEN="$(curl -fsS -X POST http://127.0.0.1:8081/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  --data-binary "@$WORK/login-platform.json" \
  | python -c 'import json,sys;print(json.load(sys.stdin)["token"])')"
TENANT_TOKEN="$(curl -fsS -X POST http://127.0.0.1:8081/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  --data-binary "@$WORK/login-tenant.json" \
  | python -c 'import json,sys;print(json.load(sys.stdin)["token"])')"
curl -sS -o /dev/null -w 'no_token=%{http_code}\n' http://127.0.0.1:8081/api/v1/admin/slo/summary
curl -sS -o /dev/null -w 'tenant=%{http_code}\n' \
  -H "Authorization: Bearer $TENANT_TOKEN" http://127.0.0.1:8081/api/v1/admin/slo/summary
curl -fsS -H "Authorization: Bearer $TOKEN" \
  http://127.0.0.1:8081/api/v1/admin/slo/summary > "$WORK/slo.json"
python - "$WORK/slo.json" <<'PY'
import json, sys
d=json.load(open(sys.argv[1], encoding="utf-8"))
assert d["schema"]==1 and d["scope"]=="deployment" and d["tenant"] is None
assert d["status"] in {"ok","partial","no_data","unavailable"}
assert len(d["slos"])==2 and [s["id"] for s in d["slos"]]==["availability","latency_ttft"]
assert len(d["alerts"])==3
assert d["coverage"]["window"] == "7d" and all(s["window"] == "30d" for s in d["slos"])
assert d["coverage"]["passed"] == (None if d["coverage"]["scrape_ratio"] is None
                                   else d["coverage"]["scrape_ratio"] >= d["coverage"]["gate"])
if d["coverage"]["passed"] is False:
    assert all(s["slo_met"] is None for s in d["slos"])
print("schema_ok", d["status"], d["coverage"]["scrape_ratio"])
PY

# ---------- 8. 独立复算（Prometheus 只读） ----------
python - "$WORK/slo.json" <<'PY'
import json, sys, urllib.parse, urllib.request
d=json.load(open(sys.argv[1], encoding="utf-8"))
t=d["evaluated_at"]
for s in d["slos"]:
    q=s["queries"]["30d"]
    url="http://127.0.0.1:9090/api/v1/query?"+urllib.parse.urlencode({"query":q,"time":t})
    r=json.load(urllib.request.urlopen(url,timeout=5))
    print(s["id"], r["status"], r["data"]["result"][:1])
print("evaluated_at", t)
PY

# ---------- 9. 证据卡 ----------
python offline/slo_dashboard_probe.py --live --scenarios \
  --out "docs/ops/evidence/slo-dashboard-$(date -u +%Y%m%dT%H%M%SZ)"
find docs/ops/evidence -maxdepth 2 -name 'report.*' -o -name 'summary.txt' | tail -5

# ---------- 10. 浏览器级 e2e ----------
python -m pytest e2e/test_slo_dashboard.py -q
python -m pytest e2e -q
```

说明：

- 第 8 步只用于人工复核；证据卡会自动做同样的独立复算并给容差断言。
- live 当前预期：网关起来后 15s 内 `up{job="opspilot"}=1`；7d 覆盖率在连续在线满 7 天前仍低于 0.995，因此 `status=partial`、`slo_met=null`。**这是正确结果，不是失败**；连续在线 7 天后自动转 `ok`。
- 若网关或 Prometheus 不可达，证据卡必须非 0 退出；不得把 `unavailable` 当 PASS 的 live 证据。

## 7. Forbidden

1. 禁止改/删/弱化任何既有断言，禁止跳测试、禁止用 `@Disabled`/`skip` 掩盖失败，禁止降低覆盖率地板 46.0。
2. 禁止关掉 lint/typecheck/门禁/告警来消警；禁止改 `check_panel_contract.sh` 让不存在的键“通过”。
3. 禁止编造数据：禁止把缺失值填 0、禁止 `NaN`/`Infinity`、禁止把 mock/静态数据标成 live、禁止把上一次成功读数当当前值。
4. 禁止在 `partial`/`no_data`/`unavailable` 时给出绿色 `slo_met=true`；禁止为让当前读数变绿而降低覆盖门禁或改目标线。
5. 禁止新增时序库、改 scrape 配置、改 Alertmanager 配置、新增告警规则、写 silence；禁止改 `ops/alerting/**`。
6. 禁止改 `offline/slo_report.py`、`scripts/check_observation.py`、门禁 6/7 口径与历史周报。
7. 禁止新增写端点、DB migration、告警处置流、事故建单、自动修复；禁止改 `ChatOrchestrator` 的告警台账接线。
8. 禁止伪造 per-tenant SLO；禁止把部署级数字标成租户级；禁止跨租户数据进入本端点。
9. 禁止浏览器直连 Prometheus、禁止开 CORS、禁止把 Prometheus 暴露到非环回；禁止在 URL 里放 userinfo。
10. 禁止提交/打印 token、口令、`.env` 内容、审计原文；证据卡必须脱敏。
11. 禁止无关重构、无关格式化、新 Maven/npm 依赖、新前端库/CDN/图表库。
12. 禁止改 `OPS.md` 的承诺线或 `slo.yml` 的阈值来迁就看板；看板跟随承诺，不反向定义承诺。
13. 禁止在**本次草案起草阶段**提交、推送、开 PR；禁止把草案宣称为已冻结。实现阶段的提交/分支/PR 按验收链路另走。

## 8. 风险与边界

**环境依赖**

- 看板由网关提供：网关宕机时 SLO 页本身不可用。这是自监控盲区；由 Prometheus 的 `OpsPilotDown` 告警兜住。证据卡绕过网关直接查 Prometheus，可在网关宕机时仍给出真实读数。
- Prometheus 不可达/超时：端点返回 `unavailable`，不返回旧数；UI 显示断流态。Prometheus 恢复后下一次刷新自动恢复。
- 本期只支持**宿主网关 + 环回 Prometheus**（`127.0.0.1:9090` 或同义环回）。若网关改到 compose 容器内，`prometheus:9090` 不是环回，当前校验会拒绝；容器形态需要另立契约/配置扩展，不在本期。
- Alertmanager 不在每日栈里；本期不依赖它，告警状态从 Prometheus `/api/v1/alerts` 读。

**口径与统计**

- 可用性口径存在两个既有版本（`slo_report.py` 的 `aiops` 同族比值 vs `slo.yml` 的 `aiops 失败 / HTTP 请求 + 5xx or`）。草案按 Q1 选项 A 写；若 owner 选 B，AC3、公式与 OPS §11 的表述需同步修订。看板同时展示 `diagnostics.http_5xx_ratio`，避免把另一口径完全藏起来。
- `increase()` 是 PromQL 的外推估计，不是精确事件计数；计数器重启/抓取缺口会带来偏差。看板不修正，只如实标注。
- 7d 覆盖率门禁只解决「近 7 天抓取是否连续」，不解决「30d 样本量是否足够」。122 次请求/30d 的 `confidence=low` 会显示；`slo_met` 仍可能为布尔值，读者需结合样本量。
- 覆盖门禁用 **7d** 窗口（owner 2026-12-09 选定），SLO 仍为 30d：门禁回答「数据链路现在是否可靠」，历史停机 7 天后滑出。当前 30d 覆盖 51.8% 不再直接拖住看板，但网关需连续在线约 7 天才能转 `ok`。7d 覆盖只决定可判定性，不修改 30d SLI 本身。
- 失败计数在 `audit.logChatFailed` 失败时不会递增（失败计数写在审计成功之后：`ChatOrchestrator.java:530-535`），因此可用性可能**低估**失败。本期不改该接线，作为已知口径缺口登记。
- TTFT 只覆盖已产生首 token 的请求；首 token 前的失败由可用性 SLI 覆盖。两条 SLI 不是同一分母，不能相加。
- 新 SLO 直方图从部署时刻开始积累；30d 延迟 SLO 在满 30 天前不可完整判定，看板显示 `no_data`/`partial`、`confidence=low`，不做回填。旧 TTFT P95 不受影响（旧 Timer 未改）。
- 独立 SLO Timer 会让每个 TTFT 观测多写一次（两个 Timer）；相对一次 LLM 调用可忽略，但确实增加了一组约 5 条时间序列（`_count/_sum/_max` + 两个 `le` 桶）。
- 时区固定 UTC；网关与 Prometheus 时钟偏差会平移窗口，默认同机/NTP。

**产品与前端**

- `index.html` 已 5446 行；新增第三个视图会继续增长。ADR-0021 已给出单文件阈值警告；本期不做拆分（拆分需要改面板契约硬编码路径，属另一契约）。若增长超过维护阈值，下一期单独立项拆 `shell.js`。
- 无图表库：燃烧率用表格 + CSS 条形；不引入图表依赖。
- 告警联动是当前态，不是历史；历史告警在台账/审计里（ADR-0035/0047），本期不做 join。
- 60s 自动刷新只在 SLO 视图可见且页面可见时运行；切走即停，避免后台轮询。
- 非平台身份看到锁定态，不发请求；401/403 与网络错误分别渲染，不把 403 误报成“没有数据”。

**未找到 / 需 owner 确认**

- 生产环境是否另有 Prometheus/Alertmanager、是否有长期保留与多副本：**未找到，需 owner 确认**；本期只按仓库内 compose 的本地形态设计。
- owner 是否要求 per-tenant SLO、是否要求把 5xx 口径作为主口径：见第 10 节 Q1/Q4。
- 独立 SLO Timer 的 `serviceLevelObjectives(3s)` 导出行为需在实现时用 `/actuator/prometheus` 实测确认；契约只锁定结果（`aiops_ttft_slo_seconds_bucket{le="3.0"}` 存在、`_count` 与桶同源、旧 `aiops_ttft_seconds_*` 桶集不变），不假设 Micrometer API 细节。若 Micrometer 把 3 秒导出成 `le="3"` 或 `le="3.000000"`，实现必须让实际标签可被 `le="3.0"` 精确选中（或把实际标签写进 `queries` 并在 ADR 记录），不得用模糊匹配。
- 默认 URL 用 `127.0.0.1` 而不是 `localhost`：`localhost` 可能先解析到 `::1`，而 compose 只把 Prometheus 发布在 IPv4 环回；用 `localhost` 的部署需自行确认 IPv6 监听。

## 9. 实施顺序

1. **冻结契约**：owner 回答第 10 节 5 个问题；Cc 写 `plans/<task-id>.md` 冻结版；确定分支与 Task ID。
2. **ADR-0055 + CONTEXT 词条**：先写决策与词汇，再写代码；不写“实现后再补”的 ADR。
3. **指标**：`OpsMetrics` 新增独立 `aiops.ttft.slo.seconds` 直方图（3.0s SLO 桶），`ttft()` 双写；`OpsMetricsTest` 钉住新旧两个 Timer；启动网关，`curl /actuator/prometheus | grep 'aiops_ttft_slo_seconds_bucket{le="3.0"}'` 实测。
4. **SLO 领域包**：`SloProperties/SloConfiguration`、`PrometheusClient`、`SloService`、`SloView`；用可注入 fake 客户端写单测（正常/空/超时/非有限/覆盖不足/桶缺失）。
5. **端点**：`AdminController` 新增 `GET /slo/summary`，复用 `requirePlatformAdmin`；`AdminControllerTest` 加 3 身份矩阵。
6. **前端**：第三个页签、`setView`/hash、锁定态、五态渲染、60s 刷新；`check_panel_contract.sh` 第 11 层；`StaticUiContractTest`。
7. **证据卡**：`offline/slo_dashboard_probe.py` + fake Prometheus + 6 场景 + `offline/tests`；先跑 `--scenarios`，再跑 `--live`。
8. **E2E**：Playwright SLO 旅程（锁定态、partial、断流、无假数）。
9. **文档与门禁**：README/repo-map/doc_numbers/runbook；跑第 6 节全部命令。
10. **独立验证**：全新会话的 `verifier` 在独立 worktree 亲跑所有命令；证据绑定 HEAD SHA + `git status --short`；人审四问后签收。

## 10. 决策与开放问题（最多 5 个，owner 只回答这 5 个）

> **冻结决策（2026-12-09）**：Q1–Q5 均按推荐选项 **A** 冻结；另 owner 选定**覆盖门禁窗口 = 7d**（SLO 窗口仍 30d）。以下选项保留为决策记录，不再开放。

### Q1 可用性 SLI 用哪个既有口径？

- **A（推荐）**：`1 - aiops_requests_failed_total / aiops_requests_total`（30d）。与 `offline/slo_report.py:58-69`、门禁 6/7、`OPS.md:473` 同族；5xx 比率只作诊断项。
- **B**：沿用 `ops/alerting/rules/slo.yml` 的「应用失败 / HTTP 请求」+ 5xx `or`。与告警规则一致，但分子分母不同族，解释成本高。
- **C**：两条都展示，不输出单一 `slo_met`。最诚实但产品上“没有结论”。

**推荐 A 的理由**：同一指标族、与现有真值门禁一致、与 OPS §11 的「失败请求数 / 总请求数」逐字对应；告警规则的 OR 是**检测**口径，不是 SLI 定义，强行合并会制造第三个真相。

### Q2 延迟 SLO 用什么目标？

- **A（推荐）**：TTFT「≥95% 的观测 ≤3.0s」（等价 P95 ≤3s），与 OPS §11 的承诺一致，且 TTFT 已经在 `OpsMetrics.ttft(ms)` 有观测出口。
- **B**：请求耗时 P95（当前 `aiops_request_seconds_bucket` 无数据；要先给请求 Timer 加直方图，扩大本期范围）。
- **C**：本期不做延迟 SLO，只做可用性。

**推荐 A 的理由**：已有承诺线、已有直方图、只差一个精确桶；B 会混入“快速失败”的请求且当前不可算；C 让“错误预算 + 燃烧率”只剩一半。

### Q3 精确 3.0s 桶用“独立直方图”还是“加到旧直方图”？

- **A（推荐）**：新增**独立** `aiops.ttft.slo.seconds` 直方图（`serviceLevelObjectives(3s)`），`ttft(ms)` 同时写旧/新两个 Timer；延迟 SLI 用新直方图的 `_bucket{le="3.0"}` / `_count`。旧直方图与 P50/P95 完全不动。
- **B**：把 `le="3.0"` 桶直接加到旧 `aiops.ttft.seconds` 上。改动更小，但 30d 分子只覆盖加桶后的观测、分母仍含加桶前的观测，SLI 会系统性偏低；且旧直方图的桶集会变，影响既有 P95/P99 估计。
- **C**：用最近的默认桶 `2.863311529` 近似，或本期只显示 P95、不算延迟预算。前者等于把承诺线偷偷改成 2.86s；后者砍掉本期一半产品。

**推荐 A 的理由**：分子分母同源，30d 窗口从第一天起就是一致口径；代价只是多一个 Timer 的约 5 条序列（`_count/_sum/_max` + 两个 `le` 桶）。B 的偏差会持续到旧观测滑出 30d，正好覆盖 SLO 最需要可信的第一年；C 改承诺线或砍产品。

### Q4 SLO 给谁看、按什么粒度？

- **A（推荐）**：部署级（`scope=deployment`、`tenant=null`），仅平台管理员（`role=platform ∧ auth_level>=3`）。
- **B**：per-tenant SLO。需要给指标加 tenant 标签或另建聚合，当前没有；硬做只能造假或大改指标面。
- **C**：所有已认证用户都能看部署级 SLO。

**推荐 A 的理由**：现有指标没有 tenant 标签，复用既有 admin 门禁是最小且正确的边界；C 会把部署健康/容量暴露给租户，且没有租户隔离收益。

### Q5 告警联动做到哪一步？

- **A（推荐）**：只读 Prometheus `/api/v1/alerts` 里既有的 `OpsPilotSloFastBurn`、`OpsPilotSloSlowBurn`、`OpsPilotDown` 状态；不新增规则、不依赖 Alertmanager。
- **B**：为延迟新增快/慢烧告警规则（要改 `ops/alerting/**`，另立契约）。
- **C**：SLO 越线自动建事故单/触发处置（写路径，撞 ADR-0013 的边界）。

**推荐 A 的理由**：真实、已有、零新增告警行为；B/C 都扩大范围，且需要各自的验收与回滚设计。

## 11. 契约修订记录

- **v1（2026-12-09，草案）**：基于 `main@80c209b` 的只读勘察；记录现有 Prometheus/SLO 资产、当前断流与 51.8% 覆盖实测、两种可用性口径的冲突、3.0s 桶缺失；给出部署级只读 SLO 看板的纵切设计、Allowed paths、12 条 AC、Verification、Forbidden、风险与 5 个 owner 决策。**未冻结，未实现。**
- **冻结 v1.0（2026-12-09）**：Cc 按 §10 冻结——Q1 可用性口径 = `1 - aiops_requests_failed_total / aiops_requests_total`（30d，5xx 仅诊断）；Q2 延迟 SLO = 「≥95% 的 TTFT ≤ 3.0s」；Q3 新增**独立** `aiops.ttft.slo.seconds` 直方图（精确 3.0s 桶，旧直方图不动）；Q4 部署级、仅平台管理员；Q5 只读联动既有三条告警。**owner 另选定覆盖门禁窗口 = 7d**（SLO 仍 30d），据此改 §3.2/§3.5/§3.6/AC5/§6 预期与 §8 风险；影响：看板在连续在线满 7 天后转 `ok`，历史 30d 停机不再直接拖住可判定性，SLI 公式不变。
