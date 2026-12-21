# B32-P2 OpsShield 证据回放页 实现契约 v1.0（冻结 2026-12-21）

> 状态：**已冻结 v1.0（2026-12-21）。** 本文件为 B32-P2 C1 演示入口的实现契约副本 + 数据源清单。
> Task ID：`b32-p2-evidence-replay`
> 基线：`main` @ `9dab995`（当前 worktree 分支 `shing26/b32-p2-opsshield-replay`）；起草时 `git status --short` 为空。
> 判定：**必须走验收链路**——新增只读演示服务与验证脚本，按高一档处理。

## owner 裁决（item 242 e4175）

- **D1=A**：真实已提交证据回放，不用合成 fixture。
- **D2-1 / D2-2**：环境操作，不进本契约。
- **D3=A**：不派 worker。
- 本契约只覆盖 **C1 演示入口实现**（C2 快照并入 `--snapshot`）。

## 交付物（Allowed paths，仅 3 个新文件）

1. `scripts/evidence_replay_demo.py` — 纯 stdlib 演示页：
   - `ThreadingHTTPServer` 仅绑 `127.0.0.1` + 随机路径 token；零外部资源、零网络出站。
   - 数据源只读 `docs/ops/slo-weekly-*.json`、`docs/ops/live-concurrency-*.json`、`docs/ops/production-gate.md`。
   - 判定必须 import/调用现有 `scripts/check_observation.py`（并集聚合）与 `scripts/render_issue56_comment.py`（评论渲染预览），禁止页面内重写判定逻辑（防第二真相源）。
   - 展示：
     - 门禁 6 逐样本 verdict 表（PASS/UNPROVEN）
     - 门禁 7 覆盖进度（19/30、断档）
     - 最新周报 SLI
     - #56 评论预览
     - §4 两行缺口
   - 常驻显眼标注「已提交证据回放 / 本地复算，非实时抓取」+ 数据截止日期。
   - `--snapshot` 选项输出自包含 HTML（C2 并入）；`--selfcheck` 退出 0 校验数据面/标注/loopback。
   - 无任何写按钮、无 POST 写路径；失败非 0，不伪装成功。
2. `scripts/verify_evidence_replay_demo.py` — stdlib `unittest`：
   - 事件/断言覆盖 loopback 绑定、随机 token、标注文案、复用现有模块（源码级断言 import 语句存在）、selfcheck 退出 0、无写按钮。
3. `plans/b32-p2-evidence-replay.md` — 本契约副本 + 数据源清单。

## 验收标准（Verification commands）

- `python scripts/verify_evidence_replay_demo.py` 退出 0
- `python scripts/evidence_replay_demo.py --selfcheck` 退出 0
- 实启动后 curl 页面：
  - 含「回放」「非实时抓取」标注；
  - 门禁 6/7 数字与 `python scripts/check_observation.py` 输出一致（12/24、19/30、INCOMPLETE）；
  - 数据截止日期为最近已提交周报（2026-12-15）。
- `git status --short` 仅上述 3 文件；既有文件 0 行改动。
- 不出现：合成/伪造周报数字、对 `check_observation` 判定逻辑的复制、出站网络调用、Docker 依赖。

## 边界（Forbidden）

- 不改任何既有文件（含 README、`docs/ops/*`、既有脚本与测试、既有断言）。
- 不开 PR 前不合并；PR 只含 3 新文件。
- 不启动 Docker 栈 / `daily_stack.sh`；不读 `.env` / 凭据；不评 issue；不动 ops-evidence worktree。
- 页面不得宣称实时/live；不得引入第二真相源（判定一律复用现有模块）。
- 决策门：PR 开出后由协调方派独立 Verifier 亲跑 Verification，PASS 后呈 owner 四问签收；未签收不合并。

## 流程

Coder 实现（独立 worktree，模型 `opencode-go/deepseek-v4.1-flash[1m]`）→ 开 PR（不合并）→ Codex 新会话独立验证 → 四问签收 → owner 批准后合并。可感效果（12-19 规）：一条命令打开浏览器即可看懂「门禁 6/7 为什么还是黄、证据在哪、离 24/30 还差什么」，交付含 selfcheck 输出与页面片段。

---

## 数据源清单（只读，均来自已提交证据）

### 1. `docs/ops/slo-weekly-*.json`（周报，`check_observation.py` 并集聚合输入）

| 文件 | 窗口 | 说明 |
| --- | --- | --- |
| `docs/ops/slo-weekly-2026-12-03.json` | 2026-11-27 ~ 2026-12-03 | 早期周报（含 NaN 的 TTFT 字段，既有模块按「无数据」处理） |
| `docs/ops/slo-weekly-2026-12-06.json` | 2026-11-30 ~ 2026-12-06 | 覆盖并集输入 |
| `docs/ops/slo-weekly-2026-12-09.json` | 2026-12-03 ~ 2026-12-09 | 含 12-07 c4/c8/c20 样本 |
| `docs/ops/slo-weekly-2026-12-15.json` | 2026-12-09 ~ 2026-12-15 | **最新周报**（数据截止日期 2026-12-15；含 12-10/12-11 c4/c8/c20 样本） |

并集聚合结果（由 `python scripts/check_observation.py` 实算，本契约不手写判定）：
覆盖 19 天（2026-11-27 ~ 2026-12-15）、断档 0 天、保留期 30.0 天；
样本 9 个（PASS 6 / UNPROVEN 3 / FAIL 0）、对照记录 12/24；门禁 6 INCOMPLETE、门禁 7 INCOMPLETE。

> 注：`check_observation.py` 自身读取 `docs/ops/slo-*.json`（排除 `archive/`），演示页只调用它，不另写聚合或判定。

### 2. `docs/ops/live-concurrency-*.json`（准入对照样本明细，演示页只读引用）

| 文件 | 被哪份周报引用 | verdict |
| --- | --- | --- |
| `docs/ops/live-concurrency-2026-12-07-c4.json` | 2026-12-09 | UNPROVEN |
| `docs/ops/live-concurrency-2026-12-07-c8.json` | 2026-12-09 | PASS |
| `docs/ops/live-concurrency-2026-12-07-c20.json` | 2026-12-09 | PASS |
| `docs/ops/live-concurrency-2026-12-10-c4.json` | 2026-12-15 | UNPROVEN |
| `docs/ops/live-concurrency-2026-12-10-c8.json` | 2026-12-15 | PASS |
| `docs/ops/live-concurrency-2026-12-10-c20.json` | 2026-12-15 | PASS |
| `docs/ops/live-concurrency-2026-12-11-c4.json` | 2026-12-15 | UNPROVEN |
| `docs/ops/live-concurrency-2026-12-11-c8.json` | 2026-12-15 | PASS |
| `docs/ops/live-concurrency-2026-12-11-c20.json` | 2026-12-15 | PASS |

演示页只按周报样本条目引用的文件名读取（`docs/ops/` 下 `live-concurrency-*.json`），用于展示加载/对照租户计数与降级档；verdict 仍取自周报 JSON，不在页面重判。

### 3. `docs/ops/production-gate.md`

- 只读解析 §4「复核记录」表，展示门禁 6 / 门禁 7 的最近一行记录与第 30 天待追加的「§4 两行缺口」。

### 4. 复用的既有模块（不复制逻辑）

- `scripts/check_observation.py`：`main(["--json"])` 的聚合与判定输出（门禁 6/7、退出码、并集统计）。
- `scripts/render_issue56_comment.py`：`load_reports` / `aggregate` / `render_comment`，用于逐样本列表与 #56 评论预览。
