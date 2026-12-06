# OpsShield 新建事故单双击成两张（P1，冻结 v1.0）

- 任务：O7（第三批）
- 实现分支：`shing26/os-incident-double-submit`
- 基线：`faa2d8fb0e53d5127eb6b3a0df69f6ee71da444b`（main，2026-12-06）
- 状态：契约冻结 v1.0；实施记录见文末

## 契约（冻结原文）

### 基线

仓库 shing26/OpsShield，base main `faa2d8fb0e53d5127eb6b3a0df69f6ee71da444b`（2026-12-06）。开工先 fetch 并以该 SHA 为基线。

审计事实：

- `src/main/resources/static/index.html:1787-1792`：`clientId = crypto.randomUUID()` 在 `createIncident()` 内部，每次调用都新生成。
- `:3949-3952` `submitIncident` 开头无 busy/disabled 守卫；`:4909-4915` 提交处理器直接 `await submitIncident(true)`，点击与回车可并发进入。
- 服务端幂等已就绪：`IncidentService.java:338-345` 按 `(tenant, client_id)` 去重，重放返回既有记录（200 而非 201）。告警建单用稳定键 `"alert-"+alertId`，双击安全。
- 文档承诺：`docs/CONTEXT.md:99-100`「双击不会造出两张单」。

### Allowed paths

- `src/main/resources/static/index.html`
- `offline/tests/test_console_contract.py`（**只允许扩展现有测试函数**，不得新增 `def test_`，以保持 python_test_declarations 计数不变）
- `plans/design-b3-os-dup.md`（契约原样 + 实施记录）

### Acceptance criteria

- **AC1 一次填单一个 clientId**：新建模式下 clientId 在「打开对话框」时生成一次，提交重试复用同一个；成功或取消后丢弃，下次打开重新生成。编辑模式行为不变（不因旧键挡住合法二次修改）。
- **AC2 防重入**：提交中按钮禁用且有 in-flight 守卫；点击与回车共享同一守卫；失败分支恢复可提交；成功跳转/关闭逻辑不变。
- **AC3 测试**：扩展现有 console 契约测试，断言：clientId 生成位置在对话框打开路径（不在 createIncident 内每次生成）；submit 路径存在 busy/disabled 守卫。该断言在 base 上必须红（可用临时副本验证或逐条论证，PR 里写清）。
- **AC4 门禁全绿**：
  ```
  node scripts/static-ui-check.mjs
  mvn -q -DskipTests package
  mvn -q test -Dtest=StaticUiContractTest
  python offline/doc_numbers.py --show        # 输出必须与 base 一致（747 java / 678 python）
  cd offline && python -m pytest tests/
  ```
- **AC5 范围**：只改前端与上述测试；不改 Java/DB/接口；快速提问入口与新建弹窗共用路径一并受益，但不得改其业务语义。

### Forbidden

- 改服务端幂等实现、改 doc_numbers 基线、新增 Java/Python 测试函数、改既有断言来变绿；合并、关闭 PR。

### 交付

- 独立 worktree，分支从 base 起；提交并 push，开 PR 到 main；盯 CI 至全绿。
- 回报：冻结 HEAD、CI、五条门禁原始输出、doc_numbers 与 base 逐行一致的证据、旧实现红证据、diff 清单。不合并、不关闭 PR。

## 实施记录

### 设计

1. **幂等键的归属改为「一次填单」**
   - 新增 `newIncidentClientId()`，唯一职责是生成键（`crypto.randomUUID` 或退化实现）。
   - `createIncident(data, clientId)` 不再自己生成键，只消费调用方给的键；服务端 `(tenant, client_id)` 去重因此能在重试时命中。
   - `openIncidentDialog()` 在 `showModal()` 之后生成一次：新建模式 `S.incidentDialogClientId = newIncidentClientId()`；编辑模式置 `null`（编辑走 PATCH 按 id，旧键不参与，不会挡住合法二次修改）。
   - 弹窗 `close` 事件里丢弃键（成功提交与取消都会 close）。重开时 `close` 是异步派发的，监听器用 `if (!open)` 守卫，避免清掉刚为新一次填单生成的键。
2. **防重入**
   - `submitIncident()` 第一条语句是 `if (S.incidentSubmitting) return;`；校验通过后同步置位 `S.incidentSubmitting = true`、`setIncidentSubmitBusy(true)`（`#niGo` 与 `#niOnly` 一起 `disabled`、弹窗 `aria-busy`），全部发生在第一个 `await` 之前。点击（表单 submit）与「仅创建」按钮、回车都进同一个函数，共享同一条守卫。
   - `try/finally` 复位守卫与按钮：失败（创建失败 / 保存失败）后立即可重试；成功路径的 `d.close()` / `cleanAlertParams()` / `renderAll()` 顺序不变，`ask()` 移到守卫释放之后执行，不把诊断流算作提交在途。
3. **非弹窗入口**
   - 快速提问、预设、对照用例原本直接调 `createIncident()`（每次调用生成新键）。现在显式传 `newIncidentClientId()`，行为与改动前等价（每次入口一个键），不改变其业务语义。
   - 告警深链走 `openIncidentDialog({mode:'create'})`，自动获得「打开时生成 + 重试复用」。
4. **测试**
   - 只扩展 `offline/tests/test_console_contract.py::test_dialogs_are_keyboard_dismissible`，未新增 `def test_`：断言键的生成点在 `openIncidentDialog`、`createIncident` 内不再出现 `randomUUID`/`newIncidentClientId`、提交守卫在第一个 `await` 之前置位、提交复用 `S.incidentDialogClientId`、按钮 disabled 且能恢复。

### 变更文件

- `src/main/resources/static/index.html`
  - `S` 新增 `incidentDialogClientId` / `incidentSubmitting`。
  - 新增 `newIncidentClientId()`；`createIncident(data, clientId)` 改为消费外部键。
  - `openIncidentDialog()` 打开时生成键；新增 `setIncidentSubmitBusy()`。
  - `submitIncident()` 增加在途守卫、按钮禁用与 `finally` 复位。
  - 快速提问 / 预设 / 对照用例三处 `createIncident` 调用显式传入新键。
  - 新增 `#incDialog` 的 `close` 监听，关闭后丢弃键。
- `offline/tests/test_console_contract.py`
  - 仅扩展 `test_dialogs_are_keyboard_dismissible`（原 #30 断言保留）。
- `plans/design-b3-os-dup.md`
  - 本文件（契约原文 + 实施记录）。

### 旧实现红证据（AC3）

把**改动后的测试文件**与 **base 的 `index.html`**（`git show faa2d8f:src/main/resources/static/index.html`）放进临时目录镜像（`src/main/resources/static/` + `offline/tests/`），运行：

```
python -m pytest tests/test_console_contract.py::test_dialogs_are_keyboard_dismissible -q
```

结果：`1 failed`（`PYTEST_EXIT=1`），失败点为 `createIncident` 块仍含 `crypto.randomUUID`：

```
E  && crypto.randomUUID)
E      ? crypto.randomUUID()
E      : 'c-' + Date.now() + '-' + Math.random().toString(16).slice(2, 10);
E  let inc;
E  ...
tests\test_console_contract.py:177: AssertionError
```

同一测试在改动后的工作树上通过（见下方 pytest 门禁）。

### 门禁原始输出

冻结 HEAD：本次提交（见 PR）。以下均在提交前的工作树（内容与本提交一致）上重跑。

**1）`node scripts/static-ui-check.mjs`**（exit 0）

```
...
PASS O4 renderDrawer 不再复用右栏 .facts
PASS O4 通知徽标文字与底色走 token

OK · 24 通过 / 0 失败
```

**2）`mvn -q -DskipTests package`**（exit 0）

```
（-q 无输出）
MVN_EXIT=0
产物：target/opspilot-gateway-1.0.0.jar
```

**3）`mvn -q test -Dtest=StaticUiContractTest`**（exit 0）

```
Test set: com.opspilot.gateway.StaticUiContractTest
-------------------------------------------------------------------------------
Tests run: 6, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.657 s
```

**4）`python offline/doc_numbers.py --show`：与 base 逐行一致**

在 base（`faa2d8f`）的临时 worktree 与本分支分别运行 `--show`，`diff -u` 输出为空：

```
DIFF_EMPTY: 逐行一致
```

计数行（两处相同）：

```
java_test_declarations             = 747
python_test_declarations           = 678
e2e_test_declarations              = 9
```

`python offline/doc_numbers.py --check`（exit 0）：

```
OK   34 条文档数字与产物一致（53 处引用全部命中且相符）
```

**5）`cd offline && python -m pytest tests/`**（exit 0）

```
766 passed, 2 warnings in 82.80s (0:01:22)
PYTEST_EXIT=0
```

本机补充了两个只影响运行环境、不影响测试内容的变量（取值与 CI 的干净 `%TEMP%` 等价）：

- `PYTEST_DEBUG_TEMPROOT=<全新空目录>`：本机 `%TEMP%\pytest-of-<user>` 里残留的目录树让 pytest 在
  sessionfinish 清理时长时间递归；换新根目录即恢复正常（与代码无关）。
- `PYTHONUNBUFFERED=1`：让 `-q` 进度实时落盘，避免长跑时看不到输出。

2 条 warning 是 Windows 中文代码页下子进程 reader 线程的 `UnicodeDecodeError`
（`_pytest.threadexception`），不影响任何用例结果；CI 为 UTF-8 环境。

