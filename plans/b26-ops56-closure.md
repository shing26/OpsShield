# FROZEN CONTRACT — B26-OPS56-CLOSURE
OpsShield #56 周/月报闭环补齐（B26 实现契约）

## 冻结前提

- Owner 书面裁决（2026-12-18 handoff）：勘察报告 Q1–Q5 **全取推荐项**。
- 冻结基线：`dc4bb88beb5e437960e2ecb25695480356646156`（B26 只读勘察时 `git ls-remote origin main` 的真值）。开工第一步必须重查 `git ls-remote origin main`；若不等于该 SHA，立即停止并回报，不自行 rebase、不改方案、不继续实现。
- Owner 裁决逐条落定：
  - Q1：**新建独立单职责 automation**。automation prompt 只触发确定性脚本、校验退出码、把脚本生成的评论正文贴到 #56；数字不由模型生成或改写。不改造每日站会笔记 bot，不把职责塞进 12-31 一次性 automation。
  - Q2：**每周双轮已验证的 c4/c8/c20** 补样；不加 c12 默认档；c12 如未来采用须先单独 live 验证 429/PASS。绝不放宽 PASS 判据，不把 c4 的 UNPROVEN 改判通过，不追溯改写旧证据。
  - Q3：**开 TTFT P95 性能专项票**并在周报/月报如实记录为边界项；不改 SLO 判据，不把 `check_observation.py` 退 0 等同于 TTFT 达标。
  - Q4：**独立证据 worktree 自动 push main**。主工作树不参与证据提交；禁止静默「只落盘」；提交只 add 本轮新增 `docs/ops` 文件。
  - Q5：**严格关单**——仅当 `check_observation.py` 退 0 + 月报入库 main + `production-gate.md` §4 两行齐备 + owner 书面签收才关 #56。断档/样本不足则保持 OPEN 或重排观察期，保留并注记旧证据，不追溯改写。

## 交付物（Implementer 在独立 worktree / PR 中完成）

1. `plans/b26-ops56-closure.md`：本冻结契约的仓库内副本，正文不得改动。若发现契约与 owner 裁决冲突，停止回报。
2. `scripts/obs_weekly_cycle.sh`：确定性周一观察闭环入口。必须包含：
   - 前置校验：当前运行位置为专用证据 worktree（不是主工作树）、`git status --short` 已跟踪树干净、`scripts/check_upstream.py` 要求 `up=1`、保留期 ≥30 天；任一失败非 0 退出并写日志，不继续采样。
   - 每轮按 Q2 跑 c4、c8、c20 两组双轮（共 2 轮 × 3 个并发档），沿用 `scripts/live_concurrency.py` 的现有命令形态；**禁止 `--force`、禁止同名覆盖**。若现有 CLI 无区分双轮产物的机制，允许增加最小显式输出后缀参数，但不得削弱既有拒绝覆盖保护。
   - 生成周报：`python offline/slo_report.py --kind weekly`。
   - 记录判定：`python scripts/check_observation.py --json`，把退出码与 JSON 路径写入运行日志；非 0 不伪装成功。
   - 提交：仅在专用证据 worktree 中 `git add` 本轮新增的 `docs/ops/live-concurrency-*.json`、`docs/ops/slo-weekly-<date>.md/.json`，fetch/rebase 后 commit+push 到 main；禁止 `git add -A`，禁止修改/删除旧样本、旧周报、`docs/ops/archive/**`。
   - 输出 #56 评论正文到 `--comment-out <path>`（仓库外路径），不调用 `gh issue comment`、不关单、不改旧评论。
   - 成功/失败均输出结构化摘要（轮次、产物路径、check 退出码、commit SHA 或失败原因）。
3. `scripts/obs_monthly_cycle.sh`：确定性月报入口。按现有 `offline/slo_report.py` 的月报能力生成 `docs/ops/slo-monthly-YYYY-MM.md/.json`，在日志中记录脚本实际采用的窗口（12-31 运行会钳到 12-01~12-30，属既有行为，不手工改数字）；运行 `scripts/check_observation.py --json` 并记录退出码；在专用证据 worktree 中仅提交新增月报两文件到 main；不跑并发样本、不评论 #56、不改 `production-gate.md`、不关单。
4. `scripts/render_issue56_comment.py`：从已提交 `docs/ops/slo-*.json` 读取数字，按观察文档 §3.2 固定模板渲染 #56 周报评论正文；含日期+文件名+SHA 幂等标记；数字逐项来自 JSON，禁止硬编码、估算或模型生成；不调用 `gh`、不写 issue。
5. `docs/ops/observation-automation.md`：写明新 automation 的唯一职责、触发节奏（建议每周一 09:30 CST，避开 09:00 站会与 09:07 Daily Stack）、prompt 全文约束（只触发脚本→校验退出码→用 `gh issue comment 56 --body-file` 贴脚本产物→非 0 显式报错；禁止模型算数、禁止改判据、禁止关单）、专用证据 worktree 路径/创建步骤、失败通知口径。写明 automation 由协调方创建，不由本 PR 创建。
6. `docs/ops/gate6-7-30day-observation.md`：仅追加新闭环入口（weekly/monthly/comment renderer）与 Q2 双轮口径说明；旧判据、旧证据、「旧证据不追溯改写」纪律零改动。
7. 测试：`offline/tests/test_obs_cycle.py`，覆盖：双轮命令序列与无 `--force`、同名产物拒绝覆盖、非 main/栈未就绪/已跟踪树不干净时非 0、check 非 0 不写绿、评论正文数字与 JSON 一致、月报窗口沿用脚本实际值、旧样本零修改。用 mock 隔离 git/gh/Docker/Prometheus，禁止在 CI 真跑 push/comment/live stack。
8. `README.md` 与 `docs/repo-map.md`：仅在新增 Python 测试导致 `offline/doc_numbers.py` 派生计数变化时同步数字/登记；README 的「G1 门禁现状」若需同步，只能写源码与已提交 JSON 支持的真值（当前推演 12/24、19/30、缺月报、TTFT 越线），**禁止写绿、禁止伪造退 0**。`offline/doc_numbers.json` / `offline/doc_numbers.py` 只有在 registry pattern 因措辞变化失配时才允许最小同步，禁止删登记项过闸。
9. TTFT 性能专项票由协调方另开 Orca item；本 PR 只在周报/月报模板与 observation runbook 中留「TTFT P95 > 3s 记事件 / 边界项」字段，不开 GitHub issue、不改 SLO 阈值。

## Allowed paths（仅这些可写）

- `plans/b26-ops56-closure.md`
- `scripts/obs_weekly_cycle.sh`
- `scripts/obs_monthly_cycle.sh`
- `scripts/render_issue56_comment.py`
- `offline/tests/test_obs_cycle.py`
- `docs/ops/observation-automation.md`
- `docs/ops/gate6-7-30day-observation.md`（仅追加）
- `README.md`（仅状态真值与派生计数同步）
- `docs/repo-map.md`、`offline/doc_numbers.json`、`offline/doc_numbers.py`（仅派生计数/registry 最小同步）

## Forbidden（硬边界）

- 不改 `scripts/check_observation.py`、`offline/slo_report.py`、`scripts/live_concurrency.py`、`scripts/daily_stack.sh`、`scripts/register_daily_task.ps1`、`scripts/install_windows_tasks.ps1` 的既有判据与断言。
- 不改/删/移动任何旧 `docs/ops/slo-weekly-*`、`docs/ops/slo-monthly-*`、`docs/ops/live-concurrency-*.json`、`docs/ops/archive/**`。
- 不改 `.github/workflows/ci.yml`、`docs/ops/production-gate.md`、`docs/CONTEXT.md`、`src/main/resources/static/**`、其余 `offline/tests/*` 既有断言。
- 不调用 `gh issue comment/close`、`orca automations create/update/remove`；不创建/修改/关闭 GitHub issue #56 或任何 automation。
- 不在实现 PR 中跑 live 采样、不 `git commit/push` 到 main、不生成 `docs/ops/slo-*`/`live-concurrency-*` 新产物（这些由运行时脚本产生）。
- 不读/写 `.env`、token、口令；证据与日志不得含凭据。
- 不删/弱化断言、不跳测试、不关 lint/typecheck、不自宣验收通过、不合并 PR。

## Acceptance criteria

1. 冻结基线与 owner Q1–Q5 逐条写入仓库内契约副本；正文与冻结文本一致。
2. weekly 脚本的 mock 测试证明：双轮 c4/c8/c20、同名拒绝覆盖、失败非 0、只提交新增 `docs/ops` 文件、评论正文来自 JSON、无 issue/automation 写操作。
3. monthly 脚本的 mock 测试证明：沿用 `slo_report.py` 实际窗口、只提交月报两文件、无采样/评论/§4/关单。
4. 评论渲染测试证明数字来自 JSON 且带幂等标记；重跑不产生重复正文。
5. 所有既有静态真值门禁通过；新增测试若改变派生计数，README/repo-map/registry 同步且无失配。
6. 实现方只报 HEAD SHA、`git status --short`、命令与结果；不宣称验收通过，不合并。

## Verification commands（Verifier 独立重跑）

```bash
git rev-parse HEAD && git status --short
bash -n scripts/obs_weekly_cycle.sh scripts/obs_monthly_cycle.sh
PYTHONUTF8=1 pytest offline/tests/test_obs_cycle.py offline/tests/test_slo_report.py offline/tests/test_check_observation.py -q
cd offline && PYTHONUTF8=1 python doc_numbers.py --check && cd ..
python scripts/check_public_copy.py --check
bash scripts/production_gate.sh --fast
git diff origin/main -- scripts/check_observation.py offline/slo_report.py scripts/live_concurrency.py scripts/daily_stack.sh docs/ops/production-gate.md docs/ops/archive --exit-code
```

Verifier 另核对：PR 未含任何 `docs/ops/slo-*`/`live-concurrency-*` 新产物；未调用 `gh`/automation 写操作；README 无「绿/退 0/4/24」伪真值；契约正文未被改动。

## 运行与关单（本 PR 之后，非 Implementer 动作）

- 协调方在 owner 签收合并、Verifier PASS 后，用 `orca automations trigger-options --bot cc` 选周节奏触发器，创建**独立单职责 automation**（每周一 09:30 CST，结果发回 item 228 与 #56），并把 automation id/快照写入 item。
- #56 关单仍按 Q5 严格条件执行；本 PR 与 automation 的落地不等于关单。TTFT 专项票另开、另验收。
- 若 runner 发现 12-16/17 断档已坐实或双轮样本无法在 12-31 前达到 24，立即停下回报 owner，不自行重排 Day 0 或改说明性关单。
