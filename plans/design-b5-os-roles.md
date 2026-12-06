# 契约 — OpsShield 协作者可填管理动作，提交后才 403（P2，冻结 v1.0）

## 基线
仓库 shing26/opsshield，base master `937454ea68131f71aaa21e25821b21a13dbb82a5`（第四批合并后）。

审计事实（行号可能漂移，按函数名定位）：
- `src/main/resources/static/index.html`：`canArchive(inc)` 已实现 `platform || createdBy === me || owner === me`，但只用于「启动有界排障/归档」等少数位置。
- 同文件：`prioritySelect` 对任何未结单事故返回可编辑下拉；编辑、分配负责人、转交、结单、重新打开按钮对协作者同样可见；窄屏底栏也有结单/重开。
- 结单流程先 POST `/feedback`（`reportFeedback`），后 `patchIncident({status:'closed'...})`；结单失败但反馈已计入。
- 服务端权限正确：`IncidentService` 对责任字段/转交非管理者返回 403，保留为兜底。

## Allowed paths
- `src/main/resources/static/index.html`
- `offline/tests/test_console_contract.py`（**只允许扩展现有测试函数**，不得新增 `def test_`，保持 python_test_declarations 计数）
- `plans/design-b5-os-roles.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 可见性收敛**：`!canArchive(inc)` 时不再渲染/启用可编辑优先级、编辑、分配负责人、转交、结单、重新打开；桌面与窄屏底栏一致。判定沿用同一 `canArchive`，不得新增第二套身份判断。
- **AC2 保留协作者权限**：评论、诊断补写、时间线追加等协作者本来该有的写入口不得连带隐藏；平台管理员、createdBy、owner 仍可见管理动作（不能出现假阴性）。
- **AC3 结单顺序**：反馈 POST 必须在结单 PATCH 成功之后；PATCH 失败时不上报「结论有效」反馈，并向用户显示失败原因。
- **AC4 服务端兜底不变**：不改 Java；非管理者直接构造请求仍 403。
- **AC5 测试**：扩展 `offline/tests/test_console_contract.py` 现有函数，断言非管理者渲染不含管理控件、有权者仍含、结单路径反馈在 PATCH 之后；旧实现上必须红（断言渲染/调用顺序，不是简单 grep 一个标识符）。
- **AC6 门禁全绿**（仓库根）：
  ```
  node scripts/static-ui-check.mjs
  mvn -q -DskipTests package
  mvn -q test -Dtest=StaticUiContractTest
  python offline/doc_numbers.py --show
  cd offline && python -m pytest tests/
  ```
  `doc_numbers.py --show` 的 Java/Python 测试声明计数不得变化（以实测为准，扩展现有函数即可）。
- **AC7 范围**：diff 只允许上述文件；无新依赖。

## Forbidden
- 只加提示不收敛入口；把 403 当成功；连带隐藏评论/诊断/时间线；改既有断言换绿；新增测试函数绕过计数；合并、关闭 PR。

## 交付
独立 worktree，从 base 起分支；提交 push 并开 PR 到 main；自持 PR 到 CI 全绿；回报冻结 HEAD、CI、门禁原始输出、旧实现红证据、diff 清单。不合并、不关闭。

---

## 实施记录（实现方填写）

### 分支与基线
- 分支：`shing26/b5-os-roles`（独立 worktree `D:\orca\workspaces\OpsPilot — AIOps\b5-os-roles`）。
- 基线：`937454ea68131f71aaa21e25821b21a13dbb82a5`（master，`git rev-parse HEAD` 一致）。
- 动手前 `git status --short`：空。

### 改动
1. `index.html`
   - `prioritySelect(inc, manage)`：`closed || !manage` 时退化为只读 `<span class="tag">`，不再输出可编辑 `<select id="incPriority">`。
   - `incidentHeader(inc)`：顶部 `const manage = canArchive(inc)`（唯一身份判断，未新增第二套）；分配负责人、编辑、转交、结单、重新打开全部用 `manage` 守卫；`diag`（重新诊断）与 `previewreport` 不受影响。非管理者的负责人显示为只读事实标签。
   - `mobileBar(inc)`：同一 `canArchive` 判定；协作者未结单只剩「重新诊断」，已结单没有任何动作时底栏整体隐藏（`hidden` + `has-mbar` 同步）。
   - `emptyDiagnosis(inc)`：「编辑输入」管理动作按 `canArchive` 收起，「开始诊断」保留。
   - `verdict(...)` 的 clarify 分支：「补充标识符后重试」是编辑事故单内容的入口（服务端 Metadata 改动对非管理者 403），同样按 `canArchive` 收起；诊断/反馈/评论/时间线写入不变。
   - `submitClose()`：改为先 `patchIncident({status:'closed'...})`，失败即显示 `lastIncidentError` 并返回；仅成功后、且 `wantFb` 为真时才 POST `/feedback`。反馈失败只 toast 提示，不再把「结论有效」计入失败结单。
2. `offline/tests/test_console_contract.py`（只扩展现有函数，`def test_` 计数不变）
   - 新增内部助手 `_js_render_probe`：用 node 执行页面里抽出的 `canArchive/prioritySelect/incidentHeader/mobileBar/emptyDiagnosis`，按 collab/creator/owner/platform 身份拿真实渲染结果；另有 `_assert_manage_gated` 源码结构兜底（node 缺失时仍可在旧实现上红）。
   - `test_transfer_entry_popover_and_failure_toast`：断言协作者渲染不含六个管理控件、仍含诊断入口，creator/owner/platform 仍含；结单态只读优先级 + 有权者可重开。
   - `test_mobile_facts_and_action_bar_exist`：窄屏底栏按同一判定收敛，协作者保留重新诊断、已结单整体隐藏。
   - `test_verdict_card_precedes_evidence_and_derives_from_answer`：断言 `submitClose` 内 `await patchIncident(` 早于 `/api/v1/copilot/feedback`，失败返回早于反馈，且反馈受 `wantFb` 控制、失败原因可见。
3. 未改 Java；服务端 403 兜底保持原样。

### 旧实现红证据
在 base 版 `index.html` 上运行三条被扩展的测试，结果 `3 failed`：
```
FAILED tests/test_console_contract.py::test_verdict_card_precedes_evidence_and_derives_from_answer
FAILED tests/test_console_contract.py::test_mobile_facts_and_action_bar_exist
FAILED tests/test_console_contract.py::test_transfer_entry_popover_and_failure_toast
3 failed, 38 deselected
```
失败点分别是 `const manage = canArchive(inc);` 缺失、`mobileBar` 未复用 `canArchive`、反馈 fetch 早于 `patchIncident`。
（复现方式：`git show HEAD:src/main/resources/static/index.html` 覆盖工作区文件后跑上述三条 `-k`，结束后恢复实现文件；`git status` 与 diff 清单不变。）

### 门禁结果（本地实跑，HEAD = base + 本分支改动）
```
$ node scripts/static-ui-check.mjs
OK · 24 通过 / 0 失败

$ mvn -q -DskipTests package
(exit 0)

$ mvn -q test -Dtest=StaticUiContractTest
(exit 0)

$ python offline/doc_numbers.py --show
python_test_declarations           = 678      (... README.md:18/398)
     ok  README.md:18 = 678
     ok  README.md:398 = 678
(全部 ok，计数未变)

$ cd offline && python -m pytest tests/
766 passed in 174.27s (0:02:54)
```
说明：首次 `mvn -q test` 曾遇到主机 pagefile 资源不足（CreateProcess error=1455），重跑即通过，与代码无关。

### diff 清单
```
offline/tests/test_console_contract.py
plans/design-b5-os-roles.md
src/main/resources/static/index.html
```

### 未做（按契约 Forbidden）
未改 Java/服务端兜底；未新增依赖；未新增测试函数；未合并、未关闭 PR。
