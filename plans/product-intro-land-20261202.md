# OpsShield 控制台过渡展示补丁（2026-12-02）

任务 ID：`product-intro-land-20261202`
冻结时间：2026-12-02
裁决来源：owner 于 2026-12-02 在 Orca item 9 选择「按建议逐项落」，其中 OpsPilot/OpsShield 一项的建议是「提交（过渡补丁）」。

## 背景

`product-intro-opspilot` worktree 里有一处从未裁决的单文件展示层改动（`src/main/resources/static/index.html`，+126/−30）。只读复核结论：无文本冲突、未被后续提交取代、不涉及 API 或状态机，只读文案门闩 `scripts/check_public_copy.py --check` 实跑 EXIT=0。

这是一笔**过渡补丁**：把「值班路径优先、维护者靠后」先落到现网演示里；将来 OpsShield 真实产品面（item 13）落地时该页面大概率整体重写。owner 已知并接受这一点。

本任务把这批改动落成 PR，**不合并**。

## Allowed paths

只允许改动/新增以下文件：

- `src/main/resources/static/index.html`
- `plans/product-intro-land-20261202.md`（本契约文件）

**禁止**：
- 不提交 `docs/PRODUCT_INTRO.md`（当前 untracked，属介绍文档，与本补丁无关，留在磁盘）。
- 不改任何 Java 源码、测试、CI 配置、依赖、`.env`。
- 不碰上述清单以外的任何文件。若发现必须越界才能完成，停下来 `ask`。

## Acceptance criteria

### A1 — 改动内容与复核结论一致
- 标题/品牌改为「值班排障工作台」；「运行面板」改名「维护者面板」。
- 顶栏把「运行态 / 高级 / 打开面板」收进默认折叠的「维护工具」`<details>`；400px 断点**不再 `display:none` 藏入口**，改为顶栏换行。
- 诊断卡的处理参数（cache/降级/门禁/TTFT）改为折叠摘要；审计事件流精简，原始 JSON 收进折叠；Agent 运行标识折叠。
- 新增「怎么开始：一条本地可复现的演示路径」折叠块；`pollstate` / `lastts` / 身份弹层文案人话化。
- 嵌入 JS 的渲染逻辑变化仅限 `maintstate` 状态、`xdetails` 拼接、切视图时关闭维护菜单。

### A2 — 不涉及 API 或状态机
diff 中不得出现任何后端接口路径、请求/响应字段、状态机转移、鉴权逻辑的变更。若发现需要，停下 `ask`。

### A3 — 只读文案门闩绿
```sh
python scripts/check_public_copy.py --check
```
退出码 0。这是本仓库对控制台公开文案的硬门闩。

### A4 — 控制台契约测试绿
```sh
python -m pytest offline/tests/test_console_contract.py -v
```
退出码 0。复核已确认该测试未断言被改掉的「运行面板/高级/轮询中」等字符串；若实际失败，如实报告，**不得**改测试或断言来迁就。

### A5 — 单元测试不回归
```sh
mvn -B test
```
退出码 0。若该命令耗时超过 20 分钟或环境不具备（缺 JDK/依赖），停下 `ask` 报告实际情况，不要伪造结论。

## Verification commands（Verifier 独立重跑）

Verifier 在同一 worktree、同一 HEAD 上亲自重跑 A3 / A4 / A5。证据必须绑定：

- `git rev-parse HEAD`
- `git status --short`（应为空）
- `git diff --numstat origin/main..HEAD`
- 每条命令的完整输出尾部与退出码

实现方贴的日志与自评**不构成证据**。

## Forbidden

- 改/删/弱化任何断言、测试或文案门闩来换通过
- 跳过测试且不记录
- 关闭 lint/typecheck 消除告警
- 实现方自宣通过
- 越出 Allowed paths
- 合并 PR 或改动仓库设置

## 交付物

- 分支 `shing26/product-intro-opspilot` 推送到 origin
- PR 指向 `main`，标题 `feat(console): 值班路径优先 + 维护工具折叠（过渡补丁）`，body 含本契约路径、A3–A5 结果、以及「真实产品面落地后会整体重写」的说明
- 报告中给出：HEAD SHA、commit、A3/A4/A5 的退出码与关键输出

## 未覆盖的风险（须在 PR body 里写明）

折叠区默认态与 400px 顶栏换行**没有自动化覆盖**。合并前建议人工或 Playwright 冒烟一次，重点看这两处。

## 回退

```sh
git -C "D:/orca/workspaces/OpsPilot — AIOps/product-intro-opspilot" restore .
git -C "D:/orca/workspaces/OpsPilot — AIOps/product-intro-opspilot" clean -fd
```
