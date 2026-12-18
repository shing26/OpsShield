# 门禁 6/7 观察闭环 automation（#56）

> **状态**：本文件只定义新 automation 的职责、prompt 约束、证据 worktree 与失败口径。
> **automation 由协调方在 owner 签收、Verifier PASS 后创建，不由本 PR 创建**；本 PR 不调用任何
> automation/issue 写操作。判定仍以 [production-gate.md](production-gate.md) 与
> [gate6-7-30day-observation.md](gate6-7-30day-observation.md) 为准。

## 1. 唯一职责

每周一触发一次**确定性脚本**，把门禁 6/7 的周报证据固化到 main，并把脚本生成的评论正文原样贴到 #56。

- 数字只由脚本从已提交 `docs/ops/slo-*.json` 与 Prometheus/并发样本算出；模型**只触发脚本、校验退出码、
  原样贴脚本产物、非 0 显式报错**，不参与任何计算、改写或判读。
- 不改造每日站会笔记 bot，不把职责塞进 12-31 一次性 automation；与 `scripts/daily_stack.sh`（每日 09:07
  维持栈与幂等周报）分工：本 automation 负责周一完整补样 + 周报 + 评论正文，daily stack 继续只保证“机器在跑”。
- automation 的唯一结果出口：`#56` 周报评论（来自 `--comment-out` 文件）与**协调方 item 228** 的结果回传。

## 2. 触发节奏

| 项 | 值 |
| --- | --- |
| 节奏 | 每周一 09:30 CST（Asia/Shanghai） |
| 避开 | 09:00 站会；09:07 `OpsPilot Daily Stack`（`scripts/daily_stack.sh`） |
| 触发目标 | 专用证据 worktree 中的 `scripts/obs_weekly_cycle.sh` |
| 月报 | 观察期收口按需由 `scripts/obs_monthly_cycle.sh` 执行（不放进周 automation） |

## 3. Prompt 全文约束（自动化执行方必须逐字遵守）

```text
你是「门禁 6/7 周报闭环」单职责 automation。你只做四步，不得增删步骤或改写判据：

1. 在专用证据 worktree 中运行：
   bash <evidence-worktree>/scripts/obs_weekly_cycle.sh --comment-out <仓库外绝对路径>
   不自行运行 live_concurrency.py / slo_report.py / check_observation.py / 任何 PromQL 或手算数字。

2. 校验退出码：记录脚本退出码与 stdout 最后一行结构化摘要 JSON
   （轮次、产物路径、check_observation 退出码、commit SHA 或失败原因）。
   退出码 0 只表示本轮闭环完成且 check_observation 退 0；1/2/其它非 0 均不得解释为通过。

3. 若 --comment-out 指向的评论正文文件已生成，只执行：
   gh issue comment 56 --body-file <该仓库外路径>
   评论正文与幂等标记（日期+文件名+SHA）必须原样贴出，禁止改写、补算、删减数字；
   同一幂等标记已贴过时不得重复贴。

4. 若退出码非 0：显式报错（退出码 + 结构化摘要 + logs/obs-weekly.log 路径）并回报协调方/item 228；
   若脚本产出评论正文，可在报错前按第 3 步原样贴出，但不得宣称通过。

硬禁令：
- 禁止模型算数、估算、编造或改写任何数字；数字只来自脚本产物；
- 禁止修改 SLO 判据、PASS 判据、check_observation.py、slo_report.py、live_concurrency.py；
- 禁止关闭 #56、编辑或删除旧评论、修改 production-gate.md §4；
- 禁止修改/删除/覆盖旧样本、旧周报、旧月报、docs/ops/archive/**；
- 禁止使用覆盖强制参数或 git add -A；禁止在实现/证据之外的分支或主工作树提交；
- 禁止把非 0 / 断档 / 样本不足说成绿或关单；TTFT P95 > 3s 只记边界项，不改判据；
- 禁止读取/打印 .env、token、口令等凭据。
```

## 4. 专用证据 worktree（路径与创建步骤）

**约定路径**：`D:\orca\workspaces\OpsPilot — AIOps\ops-evidence`

主工作树（`D:/OpsPilot — AIOps`）不参与证据提交；证据 worktree 以 `origin/main` 为基线、游离 HEAD
（或 `main` 分支）运行，脚本校验 `git-dir != git-common-dir`（不是主工作树）且 HEAD 在 main 历史上。

一次性创建（在任意终端执行，不读 `.env`）：

```bash
git -C "D:/OpsPilot — AIOps" fetch origin main
git -C "D:/OpsPilot — AIOps" worktree add --detach \
  "D:/orca/workspaces/OpsPilot — AIOps/ops-evidence" origin/main
```

核对（应看到证据 worktree 且 `git status --short` 为空）：

```bash
git -C "D:/orca/workspaces/OpsPilot — AIOps/ops-evidence" rev-parse --show-toplevel
git -C "D:/orca/workspaces/OpsPilot — AIOps/ops-evidence" status --short
```

运行示例（`--comment-out` 必须在仓库外）：

```bash
bash "D:/orca/workspaces/OpsPilot — AIOps/ops-evidence/scripts/obs_weekly_cycle.sh" \
  --comment-out "C:/Users/Shing/AppData/Local/OpsPilot/issue56-weekly-comment.md"
```

月报入口（观察期第 30 天/按需；不跑采样、不评论、不改 §4、不关单）：

```bash
bash "D:/orca/workspaces/OpsPilot — AIOps/ops-evidence/scripts/obs_monthly_cycle.sh" --month YYYY-MM
```

前置环境（由 runner/计划任务提供，脚本本身不读 `.env`、不打印凭据）：

- `scripts/daily_stack.sh` 已在 09:07 维持网关/Prometheus 运行；
- 运行环境已导出 `DASHSCOPE_API_KEY`（供 `scripts/check_upstream.py` 三路探活）；
- 证据 worktree 的 git 身份可提交、可 push 到 `origin main`；`gh` 仅由 automation 在第 3 步使用；
- 可用 `OPSPILOT_EVIDENCE_WORKTREE` 固定期望证据 worktree 路径，`OPSPILOT_PROM` 覆盖 Prometheus 地址。

脚本退出码（周报）：`10` worktree 不符；`11` 追踪树不干净；`12` 上游未就绪；`13` `up≠1`；
`14` 保留期 <30 天；`20` 同名产物拒绝覆盖；`30` 采样失败；`40` 周报/产物校验失败；`41` 旧证据被改动；
`50–53` git 操作失败；`60` 评论渲染失败；`1/2` 为 `check_observation.py` 非 0 原样传播。

## 5. Q2 双轮口径

- 每周跑 **2 轮 × c4/c8/c20**，默认产物名：
  `docs/ops/live-concurrency-YYYY-MM-DD-r{1,2}-c{4,8,20}.json`（显式 `--out`，不传覆盖强制参数）。
- 不加 c12 默认档；c12 如未来采用须先单独 live 验证 429/PASS。
- c4 未触发削峰仍按既有判据记 `UNPROVEN`，**不改判通过**；PASS 判据不放宽；旧证据不追溯改写。
- 提交只 `git add` 本轮新增的 6 个样本 JSON + `slo-weekly-<date>.md/.json`，fetch/rebase 后 commit 并
  `git push origin HEAD:main`；禁止 `git add -A` 与修改/删除旧样本、旧周报、`docs/ops/archive/**`。

## 6. 失败通知口径

- 脚本无论成功/失败都把结构化摘要 JSON 打到 stdout 并追加到 `logs/obs-weekly.log`（月报为
  `logs/obs-monthly.log`）；`check_observation.py --json` 输出保存到 `logs/obs-*-check.json` 且路径与
  退出码写入日志。
- automation 遇到非 0 退出码必须显式报错：回报退出码、摘要 JSON、日志路径与最后产物状态，结果发回
  item 228 与 #56；不得静默、不得“只落盘不提交”、不得把非 0 改成成功。
- 关单严格按 Q5：仅当 `check_observation.py` 退 0 + 月报入库 main + `production-gate.md` §4 两行齐备 +
  owner 书面签收才关 #56。断档或样本不足时保持 #56 OPEN，保留并注记旧证据，不追溯改写。
- 若发现 12-16/17 断档已坐实，或双轮样本无法在 12-31 前达到 24 条，立即停下回报 owner，不自行重排
  Day 0、不改说明性关单。

## 7. TTFT P95 边界项

- 周报评论固定包含「TTFT P95 边界项（> 3s 记事件 / 边界项）」字段；数值取自周报 JSON 的
  `sli.ttft_p95`，缺失写“无数据”，不估算。
- 月报按其固定模板的 TTFT P95 行如实呈现，并在 `logs/obs-monthly.log` 摘要记录 `ttft_p95`；
  `> 3s` 记事件/边界项，**不改 SLO 判据**，也不把 `check_observation.py` 退 0 等同于 TTFT 达标。
- 周报/月报 §1 的 TTFT 诊断行（观测数/桶区间/样本不足/窗口内 ≤3.0s 占比）仅作诊断，非 30d 看板 SLI，不替代上述边界项判定，也不改变关单口径。
- TTFT 性能专项票由协调方另开 Orca item；本闭环不开 GitHub issue、不改 SLO 阈值。
