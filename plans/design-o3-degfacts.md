# O3 OpsShield #degfacts 样式泄漏 / 焦点环 / reduced-motion

## 背景
#degfacts 元素直接带 class="facts"（base 实测 index.html 中 `<div class="facts" id="degfacts">`），于是继承了侧栏 .facts 的面板样式（surface 背景、左边框、16px padding、overflow）；全局 :focus-visible 规则存在，但局部 :focus 规则会把它抵消；prefers-reduced-motion 只覆盖了 .spinner 一处动效。

## Allowed paths（D:/OpsPilot — AIOps）
- src/main/resources/static/index.html（内联 <style> 块；允许移除 #degfacts 元素上的 facts 类这一处 DOM 属性变更）
- plans/design-o3-degfacts.md（新增，本契约冻结版）

## Acceptance criteria
AC1 #degfacts 不再复用 .facts 面板样式（背景 / 左边框 / padding / overflow 独立定义），作为降级信息条时视觉上不再像一块侧栏面板；.panel-main #degfacts 的既有覆盖同步整理。
AC2 焦点可见：清理局部 `:focus` 覆盖 `:focus-visible` 的规则（以 base 实测为准逐条列出）；键盘 Tab 到 #degfacts 内可聚焦元素与外层按钮时都有可见轮廓。
AC3 prefers-reduced-motion 覆盖本次范围内全部动效（不止 .spinner），逐项列出被覆盖的选择器。
AC4 DOM 变更仅限移除 #degfacts 的 facts 类；不改 JS 行为、不改接口、不改既有 token 色值。
AC5 mvn 编译/测试通过；StaticUiContractTest、static-ui-check.mjs、doc_numbers 全绿；不新增 @Test。

## Verification commands
- mvn -q -DskipTests package
- mvn -q test -Dtest=StaticUiContractTest
- node scripts/static-ui-check.mjs
- python offline/doc_numbers.py --show
- 截图：诊断台降级状态（#degfacts 可见）+ 键盘 focus 环各一张，随 PR 附上

## Forbidden
- 改 Java 接口/后端、新增 Java 测试、改设计语言、加依赖；顺手重排其它面板样式。
