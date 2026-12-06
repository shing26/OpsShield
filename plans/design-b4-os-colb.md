# OpsShield 对比模式反馈记错栏（P2，冻结 v1.0）

- 任务：O8（第四批）
- 实现分支：`shing26/os-feedback-column`
- 基线：`113035134bb073abc0a19a2b8465af5a2a579bcc`（main，2026-12-06）
- 状态：契约冻结 v1.0；实施记录见文末

## 契约（冻结原文）

### 基线

仓库 shing26/OpsShield，base main `113035134bb073abc0a19a2b8465af5a2a579bcc`（2026-12-06）。

审计事实：

- `src/main/resources/static/index.html:2331` 与 `:2353` 两处反馈按钮带 `data-k`。
- `:2359-2361` `reportFeedback` 固定 `const s = S.a, r = s.r;`，token 也取 `s.token`；`:2383-2385` `reportGap` 固定 `S.a.r`。
- `:4797-4803` `reportdown` 处理分支未读 `t.dataset.k`；对照 `:4794` `copymd` 读取 `t.dataset.k || 'a'`。
- `:3036` 渲染时已按列传 `k`。

### Allowed paths

- `src/main/resources/static/index.html`
- `offline/tests/test_console_contract.py`（只允许扩展现有测试函数，不得新增 `def test_`）
- `plans/design-b4-os-colb.md`（契约原样 + 实施记录）

### Acceptance criteria

- **AC1 按列取身份**：`reportFeedback` 与 `reportGap` 从触发按钮读取 `data-k`（缺省 'a'），用该列的 `r`（指纹）与 `token`；B 栏提交的必须是 B 栏结论指纹。
- **AC2 A 栏不变**：A 栏行为、事件时间线（仍写当前事故单）与接口不变。
- **AC3 测试**：扩展现有 console 契约测试，断言这两个处理函数读取 `dataset.k` 且不再固定 `S.a`；在 base 上必须红。
- **AC4 门禁全绿**：
  ```
  node scripts/static-ui-check.mjs
  mvn -q -DskipTests package
  mvn -q test -Dtest=StaticUiContractTest
  python offline/doc_numbers.py --show      # 与 base 逐行一致（747/678/9）
  cd offline && python -m pytest tests/
  ```
- **AC5 范围**：不改后端/接口/其它逻辑；diff 只允许上述文件。

### Forbidden

- 改服务端反馈端点；新增测试函数；改 doc_numbers 基线；合并、关闭 PR。

### 交付

独立 worktree，从 base 起分支；提交 push 并开 PR 到 main；自持 PR 到 CI 全绿；回报冻结 HEAD、CI、五门禁输出、旧实现红证据、diff 清单。不合并、不关闭。

## 实施记录

### 改动

**1）`reportFeedback`：按触发按钮取列**

```diff
 async function reportFeedback(verdictV, note, btn) {
-  const s = S.a, r = s.r;
+  const s = S[(btn && btn.dataset.k) || 'a'], r = s.r;
```

指纹与 `token` 都从该列的 `s` 读取，所以 B 栏按钮（`data-k="b"`）提交的是
`S.b.r.meta.fingerprint` 与 `S.b.token`。

**2）`reportGap`：同列取指纹并把按钮传下去**

```diff
 async function reportGap(btn) {
   const inc = activeIncident();
-  const r = S.a.r;
-  const ok = await reportFeedback('down', '覆盖缺口：' + ((inc && inc.query) || (r && r.q) || ''));
+  const r = S[(btn && btn.dataset.k) || 'a'].r;
+  const ok = await reportFeedback('down', '覆盖缺口：' + ((inc && inc.query) || (r && r.q) || ''), btn);
```

两处读同一个 `btn.dataset.k`，避免「缺口文案取 B、指纹取 A」的错配。`reportGap`
的事件时间线仍写 `activeIncident()`，接口与 A 栏行为不变（AC2）。

**3）测试**：扩展既有函数 `test_verdict_card_precedes_evidence_and_derives_from_answer`
（未新增 `def test_`）。新增断言：

- 两处按钮渲染仍带 `data-k="' + k + '"`；
- `reportFeedback` 与 `reportGap` 都包含 `(btn && btn.dataset.k) || 'a'`；
- 两个函数体内都不再出现 `S.a`；
- `reportGap` 调用 `reportFeedback` 时传入 `btn`。

### 旧实现红证据

仅应用测试改动、`index.html` 保持 base 时：

```
$ python -m pytest tests/test_console_contract.py -k verdict_card_precedes -q
PYTEST_EXIT=1
E       AssertionError: reportFeedback 必须从触发按钮读 data-k（缺省 a），否则 B 栏会上报 A 栏指纹
E       assert "(btn && btn.dataset.k) || 'a'" in "async function reportFeedback(verdictV, note, btn) {
  const s = S.a, r = s.r; ..."
1 failed, 40 deselected
```

失败信息直接打印出 base 的 `const s = S.a`，证明断言命中的正是旧实现。

### 五条门禁（本地，分支 `shing26/os-feedback-column`）

**1）`node scripts/static-ui-check.mjs`（exit 0）**

```
OK · 24 通过 / 0 失败
```

**2）`mvn -q -DskipTests package`（exit 0）**

```
MVN_PACKAGE_EXIT=0
```

**3）`mvn -q test -Dtest=StaticUiContractTest`（exit 0）**

```
MVN_STATICUI_EXIT=0
```

**4）`python offline/doc_numbers.py --show`：与 base 逐行一致**

base 与本分支的输出各存一份后 `diff -u`：

```
DIFF_EXIT=0
0 /c/Users/Shing/AppData/Local/Temp/o8-evidence/doc_numbers.diff.txt
```

计数行（两处相同）：

```
java_test_declarations             = 747
python_test_declarations           = 678
e2e_test_declarations              = 9
```

**5）`cd offline && python -m pytest tests/`（exit 0）**

```
766 passed in 145.22s (0:02:25)
PYTEST_ALL_EXIT=0
```

### diff 清单

```
offline/tests/test_console_contract.py | 16 ++++++++++++++++
src/main/resources/static/index.html   |  6 +++---
plans/design-b4-os-colb.md             | 新增
```
