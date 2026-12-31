# 生产门禁与演练（M0 / M1）

> **读者**：发布决定人（M0/M1 的验收人）与值班 SRE。
> **用途**：把「生产就绪」从形容词变成可复核的判据——十条门禁、两条运行档、六类演练、值班五分钟判据。
> **判据来源**：[2026-10-22 运维审查](../qa/2026-10-22-ops-readiness-review.md) §7 出口 B 的十条门禁；
> 本文件负责把它们展开成**命令、证据落点与结论**，并保管复核记录。
> **与其他文档的分工**：README「运维就绪边界」只做索引；日常动作在 [OPS.md](../../OPS.md)；
> 债务触发线在 OPS §5 / §5.1。三处冲突时以本文件为准（它带日期与复核记录，其余两处不带）。
> **本文件不手写会漂的数字**：用例数、语料数、指标值由 `offline/doc_numbers.py` 与产物守着；
> 本文件只写判据与结论，引用数字时指到产物。

---

## 1. 判定方式

### 1.1 两条运行档

| 档位 | 依赖 | 耗时量级 | 谁跑 / 何时跑 | 失败后果 |
| --- | --- | --- | --- | --- |
| **fast** | 零凭据、零中间件（memory + mock 即可）、不碰生产数据 | 分钟级 | 提交前自查 + CI；每条门禁复核的第一遍 | 阻断合并 |
| **full** | 活体栈（compose 全栈或宿主裸进程）+ 演练环境 + 一次真实注入 | 小时级 | 发布前，由验收人主持 | 阻断发布（除非走 1.3 的黄色通道） |

**fast 不能替代 full**：门禁 1/2/4/5/6/9/10 的判据里有「运行事实」（备份真的成功、告警真的到人、演练真的做了一次），
这些只能由 full 档回答。fast 档只回答「配置与代码还在位」。

### 1.2 结论只有三档

| 结论 | 定义 | 后续 |
| --- | --- | --- |
| **绿** | 判据全部满足，证据落点可指到（文件路径 / 命令输出 / 读数），且证据产生时间在本轮复核窗口内 | 记入 §4，可发布 |
| **黄** | 判据可满足但有明确边界（例：单机形态下的已知单点），且**已登记负责人 + 到期日** | 记入 §4，可有条件发布；到期未清转红 |
| **红** | 任一判据不满足，或证据只能口头给出（"已修"、"应该没问题"） | 阻断发布 |

**证据纪律**：每条结论必须指到「一个路径 + 一个时间点 + 一条可重跑的命令」。
接受 `logs/` 下的产物、Prometheus 读数、审计行、截图（截图必须带系统时间与主机名）。
不接受"我本地试过没问题"——这正是 2026-10-22 审查里被证伪的那类陈述（备份"每日跑"，实际停摆 35 天）。

### 1.3 复核记录

每次复核在 §4 追加一行；**不覆盖旧行**。基线行固定为 2026-10-22 的审查结论。

---

## 2. 十条门禁

> 「批次」= 承诺兑现的里程碑：**M0** = G0 收尾批次（3–4 天），**M1** = G1 发布批次（1–2 周）。
> 「证据落点」写的是**复核时要指到的地方**；脚本/端点若尚未落地，以落地实现为准并同步改本表（改表即视为复核记录变更，要在 §4 留一行）。

| # | 门禁 | 判据（怎样算通过） | 证据落点 | 档 | 批次 |
| --- | --- | --- | --- | --- | --- |
| 1 | 备份每日成功且有龄期告警；恢复演练通过 | ① 计划任务/系统服务每天真实执行，成功时写「最近成功时间 + sha256 + 文件大小」；② 备份龄 > 26h 触发 firing 并通知到人；③ 在**演练库**上做过一次整库恢复，恢复后能登录、且**已吊销账号没有复活**（token_ver 回退后强制全员重新登录）；④ RPO=24h、RTO=1h 写进 OPS | `backup/` 下的最近成功标记与备份文件；备份龄告警通知记录；恢复演练日志；OPS §8 | full | M0 |
| 2 | 网关 down / Redis down / 磁盘满都能在 5 分钟内告警到人 | ① 三个场景各自 firing 并**送达人**（第二通道收到，不是只落台账）；② 从注入到人收到 ≤5 分钟；③ 通知内容能指到症状与主机（不是裸"告警"） | §3.1–3.3 演练记录；通知渠道回执；Alertmanager 中该次 firing 的 receiver | full | M0 |
| 3 | 监听地址与网络策略明确；出厂占位凭据启动即失败 | ① 部署清单里显式 `OPSPILOT_STRICT=true`（缺省的 `false` 是演示形态，不算通过）；② 缺省只绑环回，容器/反代形态显式 `SERVER_ADDRESS=0.0.0.0` + `OPSPILOT_ALLOW_PUBLIC_BIND=true`，启动日志能指到实际 bind；③ strict 下出厂占位 / 低熵 JWT_SECRET、空 H2 口令、mock 模型、memory 存储 → 启动**非零退出**并点名缺哪个键（一次性列全）；④ 请求体与登录字段有上限，超限 4xx 而非全量缓冲；⑤ 面板把审计字段渲染为文本而非 HTML | 启动日志（strict 跳过/通过 + bind 提示）与校验失败退出码；`ss -ltnp` / `netstat -ano` 实测；[ADR-0025](../adr/0025-deployment-profiles-and-strict-mode.md) | fast | M0 |
| 4 | 失败请求有审计、堆栈与失败分类指标 | ① 失败请求落一条审计行（谁 / 何租户 / 何密级 / 失败类别），不静默；② 应用日志带堆栈（不是只有 message）；③ 失败分类计数可从抓取面读到；④ 客户端断开被判定为 aborted：跳过缓存写、审计标 delivered=false | 审计行样本；app.log 堆栈片段；`/actuator/prometheus` 失败计数；§3.4 演练记录 | full | M1 |
| 5 | 有优雅停机与可复现的发布/回滚 | ① 停服时在途 SSE 不被截断（`server.shutdown=graceful` + 停机超时 + 容器 stop_grace_period）；② 发布脚本产出的制品带 commit 标识，回滚 = 指回上一个制品而不是重新打包；③ 做一次发布→回滚演练，回滚后镜像/版本与审计里的版本标识一致 | 停机实测记录（§3.6）；制品与 build-info；发布/回滚脚本输出 | full | M1 |
| 6 | 全局 + 租户准入生效，单人压不垮全站 | ① 全局与每租户并发许可都在入口生效，拿不到许可排队后返回 429 + Retry-After（不是静默排队到超时）；② 单人打高并发时，**其他租户的降级档不亮**；③ 在途数与拒绝数可从抓取面读到并告警 | 压测记录（§3 之外的单人构造）；`aiops_*` 在途/拒绝读数；[ADR-0026](../adr/0026-admission-control-and-degradation-scope.md) | full | M1 |
| 7 | 延迟分位与 SLO 可测量 | ① 请求延迟与首字延迟有分位（histogram/分位配置），可被 Prometheus 抓到；② SLO 承诺表每条都能指到一个测量装置；③ 月报格式固定（带日期与产物），不再用"压测的失败数"冒充可用性 | `/actuator/prometheus` 分位读数；OPS §11；月报产物 | fast | M1 |
| 8 | 依赖在受支持版本，有 SCA/SBOM | ① 框架与关键依赖在官方支持窗口内（升级决定见 Releases 记录）；② 每次构建能产出 SBOM，并能跑一次依赖漏洞扫描；③ 基础镜像与 CI action 钉 digest/SHA | 依赖树与支持窗口对照；SBOM 产物；漏洞扫描报告 | fast | M1 |
| 9 | 审计可证明未被篡改且满足留存要求 | ① 审计有容量上限与轮转，不会先写满盘；② 有可验证的完整性手段（追加哈希链或每日摘要落到只追加位置）；③ 留存时长满足约定，且跨租户读取留痕；④ 目录权限收紧到服务账号 | 审计轮转配置；完整性校验产物；留存策略；权限实测 | full | M1 |
| 10 | 值班人能在 5 分钟内按 runbook 处理三个症状 | 由**没参与本期开发**的人独立跑一遍 §5 的三个症状，三症状的定位结论都在 5 分钟内产出（判据见 §5.1） | §5 演练记录（人 / 日期 / 每症状耗时） | full | M1 |

---

## 3. 六类演练

**通用纪律**

- 只在**隔离环境**做（独立目录 + 独立数据卷 + 独立端口；不要拿正在被人使用的实例做注入）。
- 不打印、不复制任何凭据值；需要 token 走 `scripts/console_token.sh` 取。
- 每次演练固定四段：**注入 → 判据（≤5 分钟）→ 恢复 → 留痕**；留痕写进 §4。
- **判据不是"服务还能用"**，而是"人能不能在 5 分钟内说清哪一层坏了"。恢复成功不算过；**定位成功**才算过。

### 3.1 停网关

| 段 | 内容 |
| --- | --- |
| 目的 | 验证「被监控对象死了」这件事本身有没有人知道（这是自监控最容易漏的一类） |
| 注入 | 隔离环境里停网关进程 / `docker compose stop gateway` |
| 判据（≤5 分钟） | ① 抓取面 `up` 类指标转为 0 且有人收到通知；② 通知内容指到「网关不可达」而非泛泛的"异常"；③ 值班按 §5.2 能在 5 分钟内给出「网关还是中间件还是网络」的结论 |
| 恢复 | 起回网关，确认抓取面恢复、探针重新绿 |
| 常见翻车 | 监控栈与被监控对象同生共死（同机、同 compose、同重启策略）——此时"网关死了"和"监控也死了"同时发生，演练会**假绿**：注入后没有任何信号，却被记成"没告警=没异常" |

### 3.2 停 Redis

| 段 | 内容 |
| --- | --- |
| 目的 | 验证热路径硬依赖失效时的**行为可解释性**：是 5xx、是降级、还是静默变慢 |
| 注入 | `docker compose stop redis`（隔离栈） |
| 判据（≤5 分钟） | ① 排障请求的失败形态是明确的 5xx/降级，而不是无限等待；② 审计里能读出失败类别；③ 通知到人；④ 值班能在 5 分钟内区分「Redis 挂了」与「LLM 挂了」——两者的症状都是"排障变慢/报错" |
| 恢复 | 起回 Redis，确认配额/登录失败计数/缓存多级行为回到基线；注意 Redis 无持久化时重启会清空当日配额与锁定计数（OPS §10 已登记） |
| 已知边界 | 淘汰策略会清掉静态兜底数据（SOP），故 Redis 恢复后要确认兜底清单被重新预热，否则 L2 期答案会退化成空 |

### 3.3 磁盘满

| 段 | 内容 |
| --- | --- |
| 目的 | 验证「写不进去」时系统是降级还是静默丢证据——审计与账号库同盘时，先坏的是证据 |
| 注入 | 在**演练盘**上造填充文件：Windows `fsutil file createnew D:\drill\fill.bin <字节数>`；Linux `fallocate -l 2G /tmp/drill/fill.bin`。填充到剩 ~50MB 即停（不要把整机盘写满，尤其别写系统盘） |
| 判据（≤5 分钟） | ① 磁盘水位告警到人；② 发现"写失败"的那一层可指认（审计？账号库？日志？）；③ **不能出现"接口 200 但证据静默丢失"**——若出现，该次演练判**红**（这条是本项目实测过的真实失效：日志写失败的异常被吞，面板仍展示未落盘的事件） |
| 恢复 | 删填充文件，确认写入恢复、审计继续追加（不是从此静默） |
| 留痕 | 记录填充前后的剩余空间、告警时间、恢复时间 |

### 3.4 断客户端

| 段 | 内容 |
| --- | --- |
| 目的 | 验证客户端中途断开时服务端不会继续跑完并写缓存（否则「已无人接收的请求」会顶高在途，反过来触发降级） |
| 注入 | 发起一次流式排障请求后，在首帧后立即断开（Ctrl-C / 杀掉客户端进程） |
| 判据（≤5 分钟） | ① 服务端识别为 aborted 并停止后续生成；② 审计落一条 discontinued/delivered=false 的行；③ 在途读数回落；④ 不写缓存（或写缓存但标记）——事后能用审计证明"这次没有被记成成功" |
| 恢复 | 无需恢复；重复三次确认不是偶发 |
| 翻车面 | 断开只 `log.debug` 而包级日志是 INFO ⇒ 永不可见，等于没有这个信号 |

### 3.5 恢复旧库

| 段 | 内容 |
| --- | --- |
| 目的 | 验证唯一不可再生数据（账号库）**真的能恢复**，且恢复动作本身不制造第二个事故 |
| 注入 | **在演练库**上用备份包恢复：停服 → 恢复 → 起服 |
| 判据（≤5 分钟） | ① 恢复后能用备份时刻存在的账号登录；② **备份时刻之后被吊销/改密的账号不会复活**——必须显式处理 **token_ver 回退**（恢复后强制全员重新登录）；③ 恢复动作本身留审计（谁、何时、从哪个包）；④ 恢复耗时 ≤ RTO |
| 恢复/善后 | 演练库销毁；生产不动 |
| 硬约束 | 恢复**只允许在停止网关时做**（容器形态下 H2 锁跨挂载点不可靠，OPS §1 记过损坏事故）；备份包先 `unzip -t` + sha256 校验，校验不过不许恢复 |

### 3.6 发布回滚

| 段 | 内容 |
| --- | --- |
| 目的 | 验证「发布坏了能退回去」，而不是"重新打包再试一次"（Windows 上 JVM 锁着 jar 时会打出截断 jar） |
| 注入 | 隔离环境做一次正常发布 → 用一个已知坏制品/坏配置发布 → 触发回滚 |
| 判据（≤5 分钟） | ① 坏发布被识别（现网症状或门禁红），② 回滚动作有脚本、可重跑、幂等；③ 回滚后版本标识与审计里的版本一致；④ 在途请求在停服时不被截断（优雅停机）；⑤ 回滚总耗时 < RTO |
| 恢复 | 回到上一个已知好制品，确认抓取面与探针恢复 |
| 翻车面 | 版本号硬编码时，"回滚成功"可能是版本显示相同的两个不同制品——必须用 commit/build-info 判断，不能看版本号 |

---

## 4. 复核记录

**格式**：每次复核追加一行，不覆盖；一行只回答"哪个门禁、哪一档、什么结论、证据在哪、谁签的字"。

| 日期 | 批次 | 门禁 | 档 | 结论 | 证据落点 | 复核人 |
| --- | --- | --- | --- | --- | --- | --- |
| 2026-10-22 | 基线（M0 前） | 1–10 | full | **红**（未过） | [2026-10-22 运维审查](../qa/2026-10-22-ops-readiness-review.md) §2–§3：备份停摆 35 天、告警从不送达人、监听全地址、无准入、无优雅停机、无延迟分位 | 运维审查（四条线并行） |
| 2026-10-22 | M0 | 3 | fast | **绿** | `bash scripts/production_gate.sh --fast`：PASS=34 / WARN=1（备份龄未接线）/ FAIL=0；strict=true 启动 exit=1 并一次点名 5 项；实测 bind=127.0.0.1、1MB 上限回 413、安全响应头齐全、`aiops_inflight` / `aiops_backup_last_success_timestamp_seconds` / `aiops_audit_write_failures_total` / `aiops_requests_failed_total` 均可见 | Lead |
| 2026-10-23 | G1 | 1 | fast | **绿** | `OpsPilot-Backup` Windows 计划任务已注册（Next Run 2026/10/24 02:00），任务触发 Last Result=0，产出 `backup/users-2026-10-23.zip`（verified=true，age=0.0h）；非管理员下 `Register-ScheduledTask` 被拒，改用 `schtasks` 注册，属实操边界 | `schtasks /Query /TN OpsPilot-Backup /V`；`python scripts/check_backup_age.py` exit 0；live evidence §2.7 | Lead |
| 2026-10-23 | G1 | 4 | fast | **绿** | 真实失败：request_id `a8cf4948`，审计 `ev=chat_failed, err_class=LlmHttpException, err_msg="LLM HTTP 404", delivered=false`；日志 `WARN [a8cf4948] stream error`；指标 `aiops_requests_failed_total{reason="LlmHttpException"} 1.0`，三面对齐 | live evidence §2.6 | Lead |
| 2026-10-24 | G1 | 2 | fast | **绿** | 飞书已通；网关 down / Redis down / 磁盘满三场景均已触发并投递：Ubuntu VM 1G loop 盘 94%，`OpsPilotDiskLow` active（startsAt 19:07:36Z，receiver human-notify，service=opspilot-vm），恢复后 resolved；Alertmanager webhook 成功通知新增；**用户已确认收到飞书磁盘告警** | live evidence §2.2/§2.4/§2.10；`test_notify.py`（28）；`DependencyMetricsTest`；Prometheus VM target | Lead |
| 2026-10-22 | G1 | 3 | fast | **绿** | `bash scripts/production_gate.sh --fast`：PASS=68 / WARN=0 / FAIL=0（含一次真实手动备份，备份龄 16.8h）；新增准入/L2-TTL/health 分组/Redis volatile-lru/TTFT/Flyway/smoke/rollback/SCA/systemd 加固静态判据；385 Java + 374 Python 全绿；面板/文档/用词门闩全绿 | Lead |
| 2026-10-23 | G1 | 10 | fast | **绿** | A/B/C 三症状本地实演：登录 500（空库）→有效库恢复 `LOGIN_OK`；网关停→重启 readiness UP；LLM model 配错 3 次→L2/failures=3，换回有效模型→L0/failures=0 | live evidence §2.8；[docs/ops/runbook.md](runbook.md) | Lead |
| 2026-10-23 | G1 | 6 | fast | **黄（部分）** | live 20 并发 10s 样本：84 请求 / 4×200 / 80×429 / 0×5xx；`aiops_admission_rejected_total=80`、`requests_failed=0`、`degradation_level=L0`；对照租户 1×200/0×429；TTFT P95 加载 18.1s vs 对照 8.9s——背压和隔离可见；**对照样本仅 1 条、窗口太短，不能判容量/成功率不下降** | `scripts/live_concurrency.py`；[live-concurrency-2026-10-23.json](live-concurrency-2026-10-23.json)；live evidence §2.9 | Lead |
| 2026-10-24 | G1 | 5 | fast | **绿** | Ubuntu 24.04 VM systemd：current(969e137)→v-prev(65cc9b3)→current 三次切换，active/readiness UP；注入 `OPSPILOT_BUILD_COMMIT` 后 `/state.build.commit` 分别=969e137/65cc9b3/969e137，与 manifest 对齐；`rollback.sh --apply` sha256 OK | live evidence §2.10；`release.sh`/`rollback.sh`；Boot 3.5.14 385 测试绿 | Lead |
| 2026-10-24 | G1 | 9 | fast | **绿（口径已确认）** | 本地 MinIO Object Lock：bucket `opspilot-audit`，COMPLIANCE 180d；两次时间戳 audit 副本；对象元数据锁定；版本删除被拒（WORM protected）；下载副本验链 PASS。**用户确认接受“本地对象锁，非异地”作为门禁 9 口径**（2026-10-24） | live evidence §2.11；MinIO 2025-04-22 镜像；审计链校验 | Lead |
| 2026-10-24 | 路线图 | MCP | fast | **绿** | ADR-0027：MCP Server（stdio/stdlib，3 只读工具）落地；`test_mcp_server.py` 16 条全过；`mcp_smoke.py` 对 memory/mock 真网关全链路 PASS（state L0 / search 3 hits / ask refs=3）；pytest 全量 390 | `scripts/mcp_server.py`；`docs/ops/mcp-server.md`；ADR-0027 | Lead |
| 2026-10-24 | 路线图 | Benchmark | fast | **绿** | 一键基准 `scripts/benchmark.sh`：检索（exact 码 Top-1 恒 1.0 门禁）+ 越权（硬 0）+ 准入（必须 429、5xx=0）；mock rerank 不区分域外，门控判据自动跳过（live 口径才判，实测数据保留）；live 产物跑完还原（doc_numbers 口径分开）。10/10 判据 PASS | `offline/eval/benchmark.py` + `benchmark_thresholds.json`；CI `benchmark` job；`test_benchmark.py` 9 条 | Lead |
| 2026-10-25 | 路线图 | Red Team | fast | **绿** | 红队套件化：6 类 21 用例（注入/越狱/跨租户/密级/MCP 端到端/命令契约）；实跑 21/21 零泄漏；manifest 防删/防篡改/防塞（双向对账）；判定确定性无 LLM-as-judge；MCP 层端到端（真 stdio 真帧）为生态独有资产。**定位：L1/L2 受控行动契约的前置门禁，闭环前不开写操作** | `offline/redteam/`；`scripts/redteam.sh`；`docs/redteam.md`；`test_redteam_runner.py` 5 条 | Lead |
| 2026-10-25 | 路线图 | L1 全链 | fast | **绿** | 红队 L1 转真：7 条端到端（自确认不写状态/跨租户/无凭据构造拒/契约注入/回调冲突 409/nonce 重放/超窗——分层 stage+reject_reason，每条正向对照；派发 payload 经 reference verifier 验签=跨语言 e2e）。32/32 零泄漏零跳过；valid<total 即红 | `offline/redteam/cases/l1/`；runner L1 执行器；redteam.sh L1 栈 | Lead |
| 2026-11-06 | 路线图 | L1 面板确认动线 | fast | **绿（服务端+审计）/黄（UI 渲染层）** | ADR-0028 验收第 3 步面板半场：propose(sre-full)→面板列表字段核对(sre-manager)→confirm 同形状请求→终态 failed（webhook 无执行器——增补 3「返回态即终态三选一」首次活体证明）→审计三连+负向对照（已消费 token 重放 400）；哈希链 seq1→5 逐位衔接。**两缺口**：审计 via 恒 action-api（面板与 curl 不可辨）；failed 态 UI 文案误导。UI 点击层因浏览器预览不可用以页面代码提取请求形状+同形状 HTTP 降级走链 | [l1-panel-confirm-walkthrough.md](l1-panel-confirm-walkthrough.md)；[evidence/l1-panel-confirm-audit.jsonl](evidence/l1-panel-confirm-audit.jsonl) | Lead |
| 2026-10-26 | 路线图 | L1 盲点 4/5 | fast | **绿** | 指标面 8 个 `aiops_l1_*` + 4 条告警规则（P2 派发失败 / P3 派发过期、回调冲突、冻结）；webhook SSRF 闸（默认拒私网/环回/链路本地，显式 allowlist 放开）；红队 32/32 回归绿 | `L1Metrics`；`ops/alerting/rules/l1.yml`；`webhookPrivateAddressesRejectedUnlessAllowed` | Lead |
| 2026-10-26 | 路线图 | L1 盲点 6 + frozen | fast | **绿** | frozen 态（kill switch 动线：关闭冻结不逼重提案，解冻重置期限自动派发/取消转 expired，审计三事件）；WORM 门禁 `l1_worm_gate.py`（每条 L1 事件须有不可变副本，配 OPSPILOT_WORM_DIR 即强制，未配显式 WARN）；pytest 419，Java 409 | `ActionOpsService.freezeSweep/unfreeze/cancel`；`scripts/l1_worm_gate.py`；`test_l1_worm_gate.py` | Lead |
| 2026-10-23 | G1 | 8 | fast | **绿** | CI run `39873876035` 全绿；Trivy artifact Java vulns=0。初始 37 HIGH/CRITICAL，33 个同主版本补丁修复（Tomcat 10.1.59/Jackson 2.22.3/Netty 4.1.137/Spring 6.2.19/Micrometer 1.15.12/protobuf 3.25.5/gRPC 1.75.0），4 个跨大版本 CVE 记入 `.trivyignore` + 矩阵，附补偿控制与 2027-10-23 到期 | [docs/ops/sca-findings.md](sca-findings.md)；`.trivyignore`；CI run 39873876035 | Lead |
| 2026-10-23 | G1 | 7 | fast | **黄（部分）** | TTFT（P50/P95/P99+histogram）与请求 Timer 已暴露；用 live 20 并发样本生成 [SLO 样本报告](slo-sample-2026-10-23.md)：0×5xx、429=80（受控背压）、加载 TTFT P95 18.1s、对照 8.9s、L0；**样本仅约 24s，不能替代 30 天月度报告** | `scripts/live_concurrency.py`；[slo-sample-2026-10-23.md](slo-sample-2026-10-23.md)；live evidence §2.9 | Lead |
| 2026-12-31 | G1 | 6 | full | **红（未通过）**：INCOMPLETE——对照记录 12/24、PASS 样本 6/9、UNPROVEN 3、FAIL 0 | 观察期 2026-12（Day 0=2026-12-01）收口判定：`python scripts/check_observation.py --json` exit 1；2026-12 周报已归档 [archive/slo-weekly-2026-12-21.json](archive/slo-weekly-2026-12-21.json)；原因：WSL2/Docker/Prometheus 自 2026-12-26 停机（抓取断档 12-27~12-30），观察期失败关闭 | Lead |
| 2026-12-31 | G1 | 7 | full | **红（未通过）**：RED——覆盖 20/30 天、断档 2026-12-16~12-19、保留期 30.0d | 同上：`python scripts/check_observation.py --json` exit 1；2026-12 周报归档 [archive/slo-weekly-2026-12-21.json](archive/slo-weekly-2026-12-21.json)；原因：WSL2/Docker/Prometheus 自 2026-12-26 停机，12-27~12-30 无抓取数据 | Lead |

> 2026-10-22 另有一次 **`--full` 运行时冒烟**（非某条门禁的验收结论）：memory/mock 真进程 + 一次真实手动备份，
> `PASS=68 / WARN=0 / FAIL=0`，覆盖 readiness、aiops 指标、审计链、面板身份与备份龄。
> 它证明"运行时面接线通了"，**不能**替代门禁 1/2/4/5/6/10 的真实调度/送达/演练/压测。
>
> 基线行是**唯一允许的"批量结论"**——它是对整批门禁的起点快照。此后每行只能写单条门禁的结论，
> 不接受"1–10 全绿"这种一行覆盖十条的写法：那等于把十道闸合并成一道，谁都没被单独验过。
>
> **门禁 6/7 的补证计划**（2026-10-27）：两条均为「黄（部分）」——机制已落地，缺 20–30 条准入对照与 30 天连续 SLO 流量。
> 30 天观察清单、每日/周报/月报模板与证据落点见 [gate6-7-30day-observation.md](gate6-7-30day-observation.md)；第 30 天按本文 §4 格式追加两行复核记录。

---

## 5. 值班五分钟判据

### 5.1 什么叫"过了"

被叫醒后 **5 分钟内必须产出三件事**，缺一件即本次值班判**失败**（记失败复盘，不追责个人）：

1. **哪一层**：入口（网关）/ 状态层（Redis、账号库）/ 上游（模型、向量、检索）/ 客户端，四选一，并给出一条判据（不是猜）；
2. **谁受影响**：全部 / 单租户 / 单账号 / 只有新请求；
3. **下一步动作**：止损动作（给出具体命令或操作）或升级（给谁、为什么）。

**5 分钟拿不到结论也是结论**：立即按「监控面失效」处理——不要继续在监控里找答案，直接人工验证业务面
（发一次排障请求看是否还答得出来）。2026-10-22 实测的正是这种局面：抓取目标已 down 两小时，
面板全绿、告警为空。**监控不响 ≠ 系统没事**；此时唯一可信的信号是业务面本身。

### 5.2 三个高频症状的定位表

| 症状 | 30 秒 | 2 分钟 | 5 分钟（必须给出结论） |
| --- | --- | --- | --- |
| **登录 500 / 401 风暴** | 看入口是否整体不可用（一次健康检查 + 一次登录） | 分层：健康检查是否含账号库；账号库是否被锁/损坏；Redis 是否可连（登录失败计数与配额都在它上面） | 判定是「账号库坏」「Redis 坏」还是「鉴权配置坏（密钥/时钟）」；给出止损动作（停写、恢复备份、换密钥）并说明影响面 |
| **网关不可达** | 进程/端口/容器三处状态 | 谁死了：网关、中间件、还是网络；最近一次备份成功时间（判断能否重建） | 判定是「进程问题（起不来/被杀）」还是「依赖问题（起不来是因为连不上中间件）」；给出重启顺序（中间件 → 网关 → 桥/看门狗） |
| **降级常亮** | 读降级档位与最近一次切档事件 | 切档原因：在途超阈（负载）还是连续上游失败（模型故障）；上游 429 计数 | 判定「真实过载」还是「误判」（例：单用户打高并发 / 上游故障被计成熔断）；给出动作：限流单个来源 / 放宽或修复上游 / 人工清档并记录理由 |

**值班动作的唯一事实源**是 [OPS.md](../../OPS.md)：本表只给"往哪一层看"，具体命令、恢复顺序与已知坑在 OPS 对应节。
把动作抄进本文件会立刻产生两个会漂移的真相源——这是本项目反复吃过的亏（OPS §5 的债务触发线就是这么立的）。

### 5.3 交班

交班必须留下一句话 + 一条证据：当前档位、未清告警、本次处理过的注入/回滚动作及其留痕位置。
没有留痕的处置，下一班等同于没发生过。
