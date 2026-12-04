# O2 OpsShield 首屏假空态与三态化

## 背景
renderAll() 先于 refreshIncidents() 执行，有 token 的刷新里左栏先显示「本租户还没有事故单」；#incList 无 aria-busy。运行态用 .locked 警告框冒充「正在读取运行态…」；空态有 7 种写法。

## Allowed paths
- src/main/resources/static/index.html（仅内联 style/script）
- src/test/java/**/StaticUiContractTest.java（新增）
- scripts/static-ui-check.mjs（新增，零依赖）
- plans/design-o2-loading-states.md（新增，本契约冻结版）

## Acceptance criteria
AC1 有 token 的首次加载：事故列表在首个 incidents 响应落定前显示加载态且 aria-busy="true"；不得出现「本租户还没有事故单」。
AC2 请求失败显示错误态 + 重试，不得回落成空态；空态只在成功且列表为空时出现。
AC3 运行态读取中不再复用 .locked 警告框，有独立加载表达。
AC4 被触及区域的空态收敛为 loading/empty/error 三档（不要求全站一次改完）。
AC5 不摆假数据；不新增接口。
AC6 mvn 编译/测试通过；零依赖检查脚本通过；人工截图验收（延迟 6s，t=700ms 左栏为加载态；失败路径为错误态）。

## Verification commands
- mvn -q -DskipTests package
- mvn -q test -Dtest=StaticUiContractTest
- node scripts/static-ui-check.mjs
- 人工：延迟 fetch 6s，t=700ms 截图 + 失败路径截图，随 PR 附上

## Forbidden
- 改 Java 接口/后端行为、offline/corpus/**、#129/#137 文件面；加依赖/框架；假数据；改设计语言。

## 契约增补 v1.1（2026-12-04，Cc 批准）
为通过 doc_numbers 真值门闩，允许只同步以下三处计数，720 → 726（java_test_declarations 真值）：
- README.md:15（徽章与 alt 各一处）
- README.md:390
- docs/repo-map.md:28
仅数字变化，不改文案、结构或其他行。
