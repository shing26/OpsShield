# 有界运行结果落账：单列 result_json，聊天诊断优先，失败诚实收口

## 上下文

A3（`plans/agent-bounded-productization-a3.md`）把有界排障做成了可回放的账本：预算 2、步骤
append-only、状态单向向前。但账本只记「做了什么」，不记「得出了什么」。结论产生在两处、
都不在账本里：面板聊天流把 SSE `done` 帧写进 `incidents.diagnosis_json`；上游编排器
`offline/agent_upstream_demo.py` 把 markdown 结论只打印到 stdout，bounded 模式 finish 只发
`{status,outcome}`。于是「演示里 agent 排障完成」和「复盘报告能引用这次排障」是两件事：
链断在 finish 与 diagnosis_json 之间，按钮可见却拿到 409。

同时必须正视一个 fidelity 风险：`/v1/chat/completions`（OpenAI 兼容面）没有结构化 refs/actions
帧位，`OpenAiChatSink` 用 markdown 注入正文；其 `refLine()`/`actionMarkdown()` 格式与编排器的
解析正则并不完全同构。因此「解析出空 refs 仍写 done」会把失败伪装成成功。

## 决策

1. **单列承载结构化结论**：`agent_runs` 新增 `result_json TEXT NULL`（V16，纯加列、可空、旧行 NULL），
   承载 `answer/refs/actions/trace/finished_at` 五个固定键；不拆多列。`Finish` DTO 与
   `AgentRunService.finish()` 接收可选字段，`RunView.result` 暴露；`result=null` 表示「无结论」，
   与 `answer=""` 严格区分。
2. **finish 与 status 同一 UPDATE**：`AgentRunStore.finish()` 一次写
   `status/outcome/steps_json/result_json/finished_at`；并发终结仍由返回 0 → 409 判定，不允许
   分两次写造成「状态先变、结论后补」的中间态。
3. **done 从严**：`status=done` 必须 `answer.text` 非空且 `refs` 非空数组，否则 400；
   案例准入继续拒绝空引用，不为运行结果开例外。超时 / 进程异常 / 预算耗尽 / 上游异常帧保持
   `failed|escalated`，可带部分结果但绝不 `done`，面板标「未采信」。
4. **解析同形优先、失败升级**：先把解析正则对齐 `OpenAiChatSink.refLine()` / `actionMarkdown()`
   的真实格式，并有正向 fixture 用例；真实网关仍解析不出 refs/actions 时运行升级
   `escalated|failed`，绝不静默 `done`。改走 `chat/stream` done 帧（选项 A）不在本期，另开独立项。
5. **来源优先级：聊天诊断优先，运行结果回退**：closed 事故且聊天 `diagnosis_json` 非空合法时，
   preview/archive 行为与现状字节一致；仅缺失/为空时，用 `done+diagnosed` 且满足门槛的运行
   结果构造等价 diagnosis 快照（含 `meta.gate=none`）。回退报告必须在边界声明标明
   「来源：有界运行结果（非聊天诊断）」，让人可核对。
6. **治理**：`result_json` 只能经 `AgentRunStore.find/lock` 按 tenant 查询；`get` 走 `loadRun`
   （租户内已认证读者可读运行元数据），`result` 字段只对触发人/createdBy/owner/platform 可见，
   其他已认证读者 `result=null`；推进路径继续走 `loadManagedRun` 判定，不变。大小 UTF-8 ≤ 64KB，
   超限 413 且行不变、不截断；字段级上限 answer 32KB、refs 50 项/32KB、actions 20 项。
   落账前服务端脱敏（JWT / 口令 / Authorization 头 / `.env` 值 / 完整 PII 一律不落），
   审计 detail 只记 runId/traceId/outcome 与 result 有无，不记正文。
7. **保留期随既有 90 天**：终态行清扫时连同结果删除，`running` 行不受影响，不新增删除端点。
8. **`reportSha256` 确定性**：渲染器不读环境、不取随机数；同一快照 + 同一时钟 → 字节相同的
   Markdown，回退快照与聊天快照共用同一渲染路径。

## 否决项

- **不扩 L1 受控动作面**：refs/actions 只展示不执行，agent 与编排器都不运行任何命令，
  只读定位（ADR-0013）不变。
- **不写 corpus / ES / Qdrant / IngestionRunner**：案例仍是人工 `confirm=true` 的既有归档端点，
  不把运行结果自动注入 RAG 语料。
- **不把空结果/部分结果写成 done**：不为运行结果降低案例准入门槛；不静默吞掉 fidelity 失败。
- **不改 V1–V15 已发布迁移、不引入手工 SQL、不新增生产依赖、不新增对外写端点**：
  只加 V16；无新 Maven/npm 库；面板最小接线不改 SLO 页签与 dashboard 端点。

## 重开条件

若 `/v1` 面 markdown 注入格式再次变化导致同形解析长期失效，或产品决定让 agent 直接消费
`chat/stream` 的结构化 `done` 帧，应另开 ADR 重新评估选项 A，并复核本 ADR 的 fidelity 收口口径。
