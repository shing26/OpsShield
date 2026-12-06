# B6-OS 契约与实施记录（冻结 v1.0，2026-12-07）

- 仓库：shing26/OpsShield
- base：`334ad2ac4751d8efc9b0610dd47ae8d70d2c22e5`
- 任务：案例库补上后端已支持的 `service` / `errorCode` 筛选入口

## 背景与证据（base 实测）
- `src/main/resources/static/index.html:3351`：案例库只有单个 `caseQ` 输入（标题/症状）。
- `:3370-3371`：`loadCases` 只拼 `q`，请求 `/api/v1/copilot/cases?limit=20`。
- `src/main/java/com/opspilot/incident/IncidentCaseController.java:71-75`：GET `/cases` 已接受 `q/service/errorCode/limit`。
- 页面无 `caseService` / `caseErrorCode` 状态与输入。

## Allowed paths
- `src/main/resources/static/index.html`
- `scripts/static-ui-check.mjs`
- `src/test/java/com/opspilot/gateway/StaticUiContractTest.java`（只扩展现有测试函数，不新增 `@Test`）
- `offline/doc_numbers.py` 与 `README.md`（仅当测试声明数/文档计数变化时同步数字）
- `plans/b6-os-case-filter.md`

## Acceptance criteria
1. **入口**：案例库弹窗在 `caseQ` 之外新增 `service` 与 `errorCode` 两个输入，带 `id`（`caseService` / `caseErrorCode`）、`aria-label`、`maxlength`、占位文案；打开弹窗时回填当前筛选值。
2. **请求**：`loadCases` 按非空条件拼接 URL 编码参数，`q`、`service`、`errorCode` 均仅在非空时出现，始终带 `limit=20`；三个条件可同时生效。
3. **交互**：搜索按钮与任一输入框 Enter 都用当前三个输入值发起查询；`S.cases.{q,service,errorCode}` 在会话内保留，重新打开弹窗仍显示上次筛选；加载/失败/空态分支与重试语义不变（失败不得降级成空态，不得新增假数据）。
4. **安全**：所有值经 `encodeURIComponent`；不引入 `/api/v2/`、`data-mock` 或新依赖。
5. **静态门闩**：`scripts/static-ui-check.mjs` 新增可点名检查；`StaticUiContractTest` 在现有测试函数内补等价断言（不新增 `@Test`）。
6. **行为级红**：只回退 `index.html` 实现时，门闩与对应测试必须失败；恢复后全绿。
7. **门禁**：`node scripts/static-ui-check.mjs`、`mvn -q -DskipTests package`、`mvn -q test -Dtest=StaticUiContractTest`、`python offline/doc_numbers.py --show`、`cd offline && python -m pytest tests/ -q` 全过，文档数字一致。

## Forbidden
- 改后端 controller/service/API 契约。
- 用自由文本把 service/errorCode 拼进 `q` 冒充筛选。
- 新增 `@Test` 改变测试声明数。
- 删除/弱化既有断言、跳过测试、关闭门禁、加假数据。

---

## 实施记录（实现方填写）

### 分支与基线
- 分支：`b6-os-case-filter`（独立 worktree `D:\orca\workspaces\OpsPilot — AIOps\b6-os-case-filter`）。
- 基线：`334ad2ac4751d8efc9b0610dd47ae8d70d2c22e5`。
- 动手前 `git status --short`：空。

### 改动
1. `index.html`
   - `S.cases` 增加 `service` / `errorCode` 两个会话态。
   - `caseFilterValues()`：统一读取三个输入框当前值。
   - `openCaseLibrary(q)`：仅在显式传入字符串时覆盖 `q`，打开弹窗按 `S.cases.{q,service,errorCode}` 回填三个输入；三个输入框共用 `onEnter`，任一 Enter 都按当前三值查询。
   - `loadCases(q, service, errorCode)`：三个条件分别落回 `S.cases`，URL 仅在非空时拼 `q= / service= / errorCode=` 且均经 `encodeURIComponent`，始终带 `limit=20`；加载/失败分支保持原样。
   - `opencases` 入口不再把缺省的 `data-q` 当成空串清掉 `q`（改为传 `t.dataset.q`），配合上面的保留语义；`casesearch` 与 `caseback` 同样保留三值。
2. `scripts/static-ui-check.mjs`
   - 追加 B6-OS 检查：两个输入（id / maxlength / placeholder / aria-label）、打开弹窗回填、任一 Enter 三值查询、`loadCases` 的 `limit=20` 与三条件非空拼接、无假数据/新版本接口。
3. `StaticUiContractTest.noFakeDataOrNewEndpointsWereIntroduced`
   - 在现有测试函数内补等价断言，未新增 `@Test`；测试声明数仍为 747，`doc_numbers` 与 README 无需改动。
4. 未改后端 API。

### 行为级红证据
复现：把 `index.html` 覆盖为 base 版（`git show <base>:src/main/resources/static/index.html`），保留门闩与测试。

`node scripts/static-ui-check.mjs`（原始尾部）：
```
PASS B6-OS openCaseLibrary 存在
PASS B6-OS loadCases 存在
PASS B6-OS loadCases 始终带 limit=20
PASS B6-OS loadCases 仅非空时拼 q
PASS B6-OS 案例库仍未引入假数据/新版本接口
FAIL B6-OS 案例库有 service 输入：caseService 输入必须带 id / maxlength / 占位文案 / aria-label
FAIL B6-OS 案例库有 errorCode 输入：caseErrorCode 输入必须带 id / maxlength / 占位文案 / aria-label
FAIL B6-OS 打开弹窗回填当前筛选：打开弹窗必须回填 service / errorCode 当前值
FAIL B6-OS 任一输入回车都按当前三值查询：Enter 必须同时提交 caseQ / caseService / caseErrorCode
FAIL B6-OS loadCases 仅非空时拼 service=
FAIL B6-OS loadCases 仅非空时拼 errorCode=

FAILED · 29 通过 / 6 失败
```
`mvn test -Dtest=StaticUiContractTest`（surefire 报告原文）：
```
Tests run: 6, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.259 s <<< FAILURE! -- in com.opspilot.gateway.StaticUiContractTest
com.opspilot.gateway.StaticUiContractTest.noFakeDataOrNewEndpointsWereIntroduced -- Time elapsed: 0.032 s <<< FAILURE!
org.opentest4j.AssertionFailedError: AC1：案例库必须提供 service / errorCode 两个筛选输入 ==> expected: <true> but was: <false>
	at org.junit.jupiter.api.Assertions.assertTrue(Assertions.java:232)
	at com.opspilot.gateway.StaticUiContractTest.noFakeDataOrNewEndpointsWereIntroduced(StaticUiContractTest.java:120)
```
恢复实现后：`node scripts/static-ui-check.mjs` → `OK · 35 通过 / 0 失败`；`StaticUiContractTest` → `Tests run: 6, Failures: 0`；`git status --short` 空。

### 门禁结果（本地实跑）
```
$ node scripts/static-ui-check.mjs
OK · 35 通过 / 0 失败

$ mvn -q -DskipTests package
(exit 0)

$ mvn -q test -Dtest=StaticUiContractTest
Tests run: 6, Failures: 0, Errors: 0, Skipped: 0

$ python offline/doc_numbers.py --show
java_test_declarations = 747（README.md:397、docs/repo-map.md:28、README.md:17 均 ok）
... 全部 ok，exit 0

$ cd offline && python -m pytest tests/ -q
766 passed in 98.32s
```
