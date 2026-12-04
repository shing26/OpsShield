# B4 OpsShield 状态色收回语义 token

## 背景
:root 已有 8 个语义色（--ok/--warn/--err/--accent 等，橄榄绿+米色），但组件层 29 行仍用上一版 GitHub 调色板字面量（#56d364/#ff7b72/#e3b341/#79c0ff/#06121f/#232a34），同一屏出现两种「成功绿」「危险红」。值班人每分钟扫的状态色失去一致性。

## Allowed paths（D:/OpsPilot — AIOps）
- src/main/resources/static/index.html（仅内联 <style> 块）
- plans/design-b4-status-tokens.md（新增，本契约冻结版）

## Acceptance criteria
- AC1 审计列出的 29 行状态色字面量全部替换为语义 token：:root 增补前景色变量（如 --ok-fg/--warn-fg/--err-fg/--info-fg），左栏 .st.*、诊断卡 .pill.*、.sev.*、.chip.hot 同语义同色；.panel-main .seg 的蓝灰 #06121f/#232a34 一并收口。
- AC2 每一对（前景 token, 背景 token）对比度 ≥ 4.5:1（正文）/ ≥ 3:1（≥18.66px 或粗体），数值随 PR 贴出。
- AC3 grep -nE '#[0-9a-fA-F]{3,8}' 在 style 块内只命中 :root 定义与 rgba() 阴影/遮罩；有意的例外须逐条列出。
- AC4 不改 DOM、JS、接口；不改既有 token 的色值本身（只新增前景色变量并替换字面量）；不做 --muted 提亮（属配色体系调整，另议）。
- AC5 mvn 编译/测试通过；StaticUiContractTest 与 static-ui-check.mjs 全绿；doc_numbers 计数不变（不得新增 @Test，新增会触发真值门闩）。

## Verification commands
- mvn -q -DskipTests package
- mvn -q test -Dtest=StaticUiContractTest
- node scripts/static-ui-check.mjs
- python offline/doc_numbers.py --show
- 截图：诊断台完整走查（结论卡 → 命令清单 → 参考来源 → 处置记录）+ 左栏 4 种状态标签，改前/改后各一张

## Forbidden
- 改 Java 接口/后端行为、offline/corpus/**、新增依赖；改脚本阈值或删检查项；新增 Java 测试；摆假数据。
