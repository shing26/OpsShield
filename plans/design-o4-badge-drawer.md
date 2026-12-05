# 契约 — OpsShield 通知徽标对比度 + 抽屉 .facts 遗留（O4，冻结 v1.0）

## 基线
仓库 shing26/OpsShield（本地 D:/OpsPilot — AIOps），base = origin/main `6b0da82`（O3 已合并，2026-12-06 核实）。
事实（冻结前已在 base 上逐条核实）：
- `src/main/resources/static/index.html:79-81`：`.notifbadge{…background:var(--err);color:#fff;font-size:9.5px;…}`；`:32` `--err:#e07a6f` → 白字对比度约 **2.94:1**，远低于 AA 4.5:1。
- `:3804` `renderDrawer()` 仍输出 `'<div class="facts">…'`；`.facts` 规则在 `:156-159`（background、border-left、padding 16px、overflow），还有 `.facts .fact` / `.facts h2/h3` 等嵌套规则——抽屉里的这段会继承右栏面板样式（O3 只处理了 `#degfacts`）。
- `.facts` 同时被 `<aside class="facts" id="facts">`（`:921`）合法使用，不能删这条规则。
- 门禁：`scripts/static-ui-check.mjs`、Java `StaticUiContractTest`、`python offline/doc_numbers.py --show`；**不允许新增 Java @Test**（会改 doc_numbers 真值）；`offline/tests/test_console_contract.py` 断言 `.facts{display:flex` 不得出现。

## Allowed paths
- `src/main/resources/static/index.html`
- `scripts/static-ui-check.mjs`（只追加检查，不改既有检查）
- `plans/design-o4-badge-drawer.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 徽标对比度**：`.notifbadge` 的文字与背景对比度要实算 **≥4.5:1**（贴 oklch/hex→相对亮度换算与比值）；颜色仍走 token（`:root` 里可以新增变量，规则里不得出现 `:root` 之外的裸 hex）；视觉上仍是红色通知徽标。
- **AC2 抽屉去 .facts**：`renderDrawer` 不再输出 `class="facts"`，改用专用类（如 `drawer-facts`），并在样式里给它自己的规则（不再继承 `.facts` 的背景/左边框/padding/overflow）；抽屉内容布局与信息不变（视觉上不劣化）。
- **AC3 `.facts` 只服务右栏**：`<aside class="facts" id="facts">` 与相关规则保持可用；不删 `.facts` 主规则。
- **AC4 门禁加固**：在 `scripts/static-ui-check.mjs` **追加**两条检查（既有检查一行不改）：① `renderDrawer` 函数体不含 `class="facts"`；② `.notifbadge` 规则不含 `color:#fff`（或断言所选 token）。这两条在旧实现上必须 FAIL（PR 写论证）。
- **AC5 门禁全绿**：四条验证命令全过；`doc_numbers` 输出与 base 一致；无新增 @Test；无其它 DOM/JS 行为改动。
- **AC6 不回归**：焦点环、reduced-motion、`#degfacts` 等 O3 成果不变；抽屉的加载/错误/未接入三态不受影响。

## Verification commands（实现方亲自跑，Verifier 重跑）
```
node scripts/static-ui-check.mjs
mvn -q -DskipTests package
mvn -q test -Dtest=StaticUiContractTest
python offline/doc_numbers.py --show
```

## Forbidden
- 新增 Java 测试；改 doc_numbers 基线；改 `offline/tests/**`。
- 改接口/JS 行为/其它页面；删 `.facts` 主规则；合并、关闭 PR。

## 工作要求（O4 / Cc item 94）
1. 在 D:/OpsPilot — AIOps 的独立 worktree/分支工作（建议 feat/design-o4-badge-drawer），不要动主工作树。
2. 第一个 commit 把上面契约原样写入 plans/design-o4-badge-drawer.md。
3. 只改 Allowed paths 内的文件；超出即停并回报。特别注意：不要新增 Java 测试（会触发 doc_numbers 真值门闩）。
4. 亲自跑完全部 Verification commands，贴命令与结果到 PR 描述；对比度换算、旧实现在新检查下 FAIL 的论证一并贴出。
5. 开 PR 指向 main；PR 描述含契约摘要、改动面、验证结果、风险。
6. 你拥有这个 PR 直到可以合并：盯 CI 与 review，失败或被打回自行修，修好再回报。不要合并、不要自行关闭。
7. 完成后回报：分支、HEAD SHA、PR 完整 URL、CI 状态。
8. 不引入新依赖、不改设计语言、不做契约外的顺手重构。

## 实施记录（实现方填写）

分支 `feat/design-o4-badge-drawer`。首版基于 `d005369`（B4 合并），未含 O3；收口时 `git fetch origin` 后以 **merge** 同步 `origin/main`（`6b0da82`，含 O3 PR #149），合并提交 `e779599`，无冲突，O3 的 `#degfacts`/焦点环/reduced-motion 与 O4 改动同时保留。以下验证结果以同步后的 HEAD 为准。

### 改动面
- `index.html`
  - `:root` 新增 `--notif-bg:#b3352b; --notif-fg:#fff;`（仍走 token，规则内无裸 hex）。
  - `.notifbadge` 的 `background:var(--err)` / `color:#fff` 改为 `var(--notif-bg)` / `var(--notif-fg)`。
  - 新增 `.drawer-facts` 规则（flex + wrap + gap，与 `#degfacts` 同口径），不复用 `.facts` 的背景/左边框/padding/overflow。
  - `renderDrawer()` 中降级事实容器 `class="facts"` → `class="drawer-facts"`。
  - `.facts` 主规则与 `<aside class="facts" id="facts">` 原样保留；未改 JS 行为、接口、三态分支。
- `scripts/static-ui-check.mjs`：仅在输出段前追加两条 O4 检查（既有检查一行未改）。

### 对比度实算（WCAG 2.x 相对亮度）
线性化 `c/255<=0.04045 ? c/3294.6 : ((c/255+0.055)/1.055)^2.4`，`L=0.2126R+0.7152G+0.0722B`，`ratio=(L_hi+0.05)/(L_lo+0.05)`。

- 旧：`#fff` on `#e07a6f` → L(bg)=0.309141，L(fg)=1.000000，**2.9236:1**（FAIL AA 4.5）。
- 新：`#fff` on `#b3352b` → L(bg)=0.123043，L(fg)=1.000000，**6.0678:1**（PASS AA）。

### 旧实现在新检查下的 FAIL 证据
先只加检查、不改页面，`node scripts/static-ui-check.mjs` 输出：

```
PASS ...（既有 22 条）
FAIL O4 renderDrawer 不再复用右栏 .facts：抽屉内容必须用专用类（如 drawer-facts），不得复用右栏 .facts 的背景/边框/padding
FAIL O4 通知徽标文字与底色走 token：.notifbadge 不得固定 color:#fff；前景与底色都要用 :root 的语义 token

FAILED · 22 通过 / 2 失败
```

改后同一命令：`OK · 24 通过 / 0 失败`。

### 验证结果（实现方亲跑，merge `origin/main` 后重跑）
| 命令 | 结果 |
| --- | --- |
| `node scripts/static-ui-check.mjs` | OK · 24 通过 / 0 失败 |
| `mvn -q -DskipTests package` | 退出码 0 |
| `mvn -q test -Dtest=StaticUiContractTest` | 退出码 0 |
| `python offline/doc_numbers.py --show` | 退出码 0，全部 `ok` |

`doc_numbers` 的输入（README/OPS/docs/offline/tests/@Test 声明）均未改动，真值不变；未新增 Java @Test。

