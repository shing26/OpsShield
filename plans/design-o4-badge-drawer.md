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
（待实现完成后填写。）
