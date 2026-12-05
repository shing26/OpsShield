# 契约 — OpsShield Python 契约守护抽屉事实类（O5，冻结 v1.0）

## 基线
仓库 shing26/OpsShield，base = main `2c946b6`（O4 已合并，2026-12-06 核实）。
事实（冻结前已在 base 上逐条核实）：
- `offline/tests/test_console_contract.py:216` `test_right_rail_facts_do_not_inherit_panel_flex_layout`：断言 `.facts{display:flex` 不出现、`#degfacts{display:flex` 出现；**未守护** O4 新增的抽屉类。
- `src/main/resources/static/index.html`：`:543` `#degfacts{display:flex…}`、`:547-548` `.drawer-facts{…}` / `.drawer-facts b{…}`、`:926` `<aside class="facts" id="facts">`、`:3809` renderDrawer 输出 `class="drawer-facts"`。
- **doc_numbers 有 `python_test_declarations`**：grep `^def test_` 于 `offline/tests/**/*.py`，README 三处引用该数字。**因此本次不得新增 `def test_` 函数**，只能在既有测试函数内追加断言（否则 doc_numbers 必红、README 也要改）。
- CI `python` job：`working-directory: offline; python -m pytest tests/`。

## Allowed paths
- `offline/tests/test_console_contract.py`
- `plans/design-o5-python-guard.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 追加守护**：在 `test_right_rail_facts_do_not_inherit_panel_flex_layout` 内**追加**断言：
  - `.drawer-facts{` 规则存在（抽屉专用类有独立规则）；
  - `renderDrawer` 函数体不含 `class="facts"`（从 `function renderDrawer` 起截到函数结束，再断言无 `class="facts"`）；
  - 既有两条断言一字不改、不删、不弱化。
- **AC2 旧实现会红**：用 `git show 6b0da82:src/main/resources/static/index.html`（O4 之前的版本）跑同样断言，必须失败；把结果写进 PR/plans。
- **AC3 数字不动**：不新增 `def test_`；`python offline/doc_numbers.py --show` 与 base 一致；README 不改。
- **AC4 门禁全绿**：
  ```
  cd offline && python -m pytest tests/test_console_contract.py -q
  python offline/doc_numbers.py --show
  ```
- **AC5 范围**：`git diff --name-only 2c946b6...HEAD` 只允许两个 Allowed 文件；不改 index.html、不改 JS 检查脚本、不改 doc_numbers 基线。

## Forbidden
- 新增 Python 测试函数；改 doc_numbers / README；改实现（index.html / static-ui-check.mjs）；合并、关闭 PR。

## 实施记录（实现方填写）

### 分支与基线
- 分支：`shing26/os-python-guard`，独立 worktree。
- 基线：`2c946b65094397032cbbb402cb777f6f3e00e047`（main，O4 已合并）。
- 动手前 `git status --short`：空（干净）。

### 改动
只改 `offline/tests/test_console_contract.py` 中既有的
`test_right_rail_facts_do_not_inherit_panel_flex_layout`，在原有两条断言之后**追加**两条：

```python
# O4/O5：抽屉里的事实自成一类，不得再借用右栏 `.facts` 的面板样式。
assert ".drawer-facts{" in html, "抽屉事实需要独立规则 .drawer-facts{}，不能继承 .facts 面板样式"
assert 'class="facts"' not in _function_block(html, "function renderDrawer"), \
    "renderDrawer 不得再输出通用 .facts（会继承右栏面板样式），请用 drawer-facts"
```

- `renderDrawer` 切片复用文件内既有 `_function_block()`（从 `function renderDrawer` 起截到
  下一个 `function `，即函数结束），避免 `.*?` 跨函数假绿。
- 既有两条断言一字未改、未删、未弱化。
- **未新增 `def test_`**：`python_test_declarations` 保持 678，README 三处不变。

### 旧实现会红（AC2 证据）
用 `git show 6b0da82:src/main/resources/static/index.html`（O4 之前）以同样的 `_function_block`
切片逻辑跑两条新断言，结果（本地实跑）：

```
FAIL .drawer-facts{ exists
FAIL renderDrawer has no class="facts"
```

即两条新断言在旧实现上都会失败，守护有效。

### 门禁结果（本地实跑）
```
cd offline && python -m pytest tests/test_console_contract.py -q
41 passed in 1.29s

python offline/doc_numbers.py --show
python_test_declarations = 678  → README.md:18 / README.md:398 均 ok
（其余条目全部 ok）

git diff --name-only 2c946b6...HEAD
offline/tests/test_console_contract.py
plans/design-o5-python-guard.md
```

### 未做（按契约 Forbidden）
未改 index.html、static-ui-check.mjs、doc_numbers、README；未合并、未关闭 PR。

