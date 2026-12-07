package com.opspilot.gateway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * O2 首屏假空态与三态化的静态契约锁。
 *
 * <p>锁的是「加载中 / 空 / 失败」三档在页面里的可判定标记，而不是像素：
 * ① 有 token 的首次渲染发生在 {@code refreshIncidents()} 之前，所以列表必须在请求飞行期间就是
 * loading + {@code aria-busy="true"}，不能先摆出「本租户还没有事故单」；
 * ② 失败必须落到 error 三态并给重试入口，绝不能降级成空态；
 * ③ 运行态「正在读取」不能复用 {@code .locked} 警告框——那是凭证不足的语义，不是进行中。
 *
 * <p>这是构造性检查，不是运行时替代：真实首屏行为由人工截图验收（延迟 6s，t≈700ms）。
 */
class StaticUiContractTest {

    private static final Path INDEX = Path.of("src", "main", "resources", "static", "index.html");

    private static String html() throws IOException {
        assertTrue(Files.exists(INDEX), "找不到页面文件：" + INDEX.toAbsolutePath());
        return Files.readString(INDEX);
    }

    /** 取出一个函数体（从 {@code function name(} 到下一个顶格 {@code function } / 顶层注释）。 */
    private static String functionBody(String src, String name) {
        int start = src.indexOf("function " + name + "(");
        assertTrue(start >= 0, "页面里找不到函数 " + name);
        int end = src.indexOf("\nfunction ", start + 1);
        assertTrue(end > start, "无法确定函数 " + name + " 的边界");
        return src.substring(start, end);
    }

    @Test
    void incidentListDeclaresBusyStateAndThreeStateSlots() throws IOException {
        String src = html();
        assertTrue(src.contains("id=\"incList\""), "左栏容器必须仍叫 #incList");
        assertTrue(src.contains("id=\"incList\" class=\"inc-list\" aria-busy=\"false\""),
                "AC1：#incList 必须带 aria-busy，且默认不忙");
        assertTrue(src.contains("data-state=\"loading\"") && src.contains("data-state=\"empty\"")
                        && src.contains("data-state=\"error\""),
                "AC4：被触及区域必须有三档可判定标记 loading / empty / error");
    }

    @Test
    void incidentListRendersLoadingBeforeAnyEmptyCopy() throws IOException {
        String body = functionBody(html(), "renderIncidentList");
        int loadingAt = body.indexOf("data-state=\"loading\"");
        int emptyAt = body.indexOf("本租户还没有事故单");
        assertTrue(loadingAt >= 0, "AC1：左栏必须渲染加载态");
        assertTrue(emptyAt > loadingAt,
                "AC1：加载态分支必须先于空态文案——否则请求飞行期间会闪出「本租户还没有事故单」");
        assertTrue(body.contains("aria-busy"), "AC1：aria-busy 必须由列表渲染按三态设置");
        assertTrue(body.contains("'true' : 'false'") || body.contains("\"true\" : \"false\""),
                "AC1：aria-busy 必须是 true/false 二值，而不是常量");
    }

    @Test
    void failedRequestGetsErrorStateWithRetryAndNeverFallsBackToEmpty() throws IOException {
        String src = html();
        String refresh = functionBody(src, "refreshIncidents");
        assertTrue(refresh.contains("S.incidentLoad = 'loading'"),
                "AC1/AC2：请求发起时必须先置 loading");
        assertTrue(refresh.contains("S.incidentLoad = 'error'"),
                "AC2：catch 分支必须收敛到 error，而不是把列表清空");
        assertTrue(refresh.contains("S.incidentLoad = 'ready'"),
                "AC2：只有成功响应才允许置 ready（空态的前置条件）");

        String list = functionBody(src, "renderIncidentList");
        assertTrue(list.contains("data-act=\"retryinc\""),
                "AC2：错误态必须提供重试入口");
        int errorAt = list.indexOf("data-state=\"error\"");
        int emptyAt = list.indexOf("data-state=\"empty\"");
        assertTrue(errorAt >= 0 && emptyAt > errorAt,
                "AC2：error 分支必须独立于 empty 分支且先被判定，失败不得降级成空态");

        // B7-OS：相似案例卡片的失败态同样不得冒充空态，且必须可重试。
        String similar = functionBody(src, "similarCasesCard");
        assertTrue(similar.contains("相似案例加载失败"),
                "B7-OS AC1：相似案例失败必须有可见文案");
        assertTrue(similar.contains("data-act=\"simrefresh\"") && similar.contains("data-id="),
                "B7-OS AC1：失败态必须带 data-act=\"simrefresh\" 与 data-id 的重试入口");
        int simErrorAt = similar.indexOf("c.error)");
        int simEmptyAt = simErrorAt >= 0 ? similar.indexOf("!c.rows.length", simErrorAt) : -1;
        assertTrue(simErrorAt >= 0 && simEmptyAt > simErrorAt,
                "B7-OS AC1/AC2：c.error 必须在 rows.length === 0 之前判定，失败不得落成空态");
        assertFalse(similar.substring(simErrorAt, simEmptyAt).contains("还没有同类案例"),
                "B7-OS AC1：错误分支不得输出「还没有同类案例」");
        assertTrue(similar.contains("检索同类案例"),
                "B7-OS AC2：加载中仍要显示「检索同类案例…」");

        int simActAt = src.indexOf("act === 'simrefresh'");
        assertTrue(simActAt >= 0, "B7-OS AC3：点击调度器必须处理 simrefresh");
        String simAct = src.substring(simActAt, Math.min(src.length(), simActAt + 300));
        assertTrue(simAct.contains("activeIncident()") && simAct.contains("ensureSimilar(inc, true)"),
                "B7-OS AC3：simrefresh 必须对 activeIncident() 调 ensureSimilar(inc, true) 强制刷新");
    }

    @Test
    void runtimeLoadingUsesDedicatedStateNotLockedWarning() throws IOException {
        String drawer = functionBody(html(), "renderDrawer");
        assertTrue(drawer.contains("if (S.platform === null)"), "AC3：抽屉必须区分「读取中」这一档");
        // 旧写法是用 .locked 警告框冒充进行中；这条锁住它不会回潮。
        assertFalse(drawer.contains("class=\"locked\" style=\"border-left-color:var(--line)\""),
                "AC3：运行态读取中不得再用 .locked 伪装");
        assertTrue(drawer.contains("state-block loading") && drawer.contains("data-state=\"loading\""),
                "AC3：运行态读取中必须有独立加载表达");
        assertTrue(drawer.contains("正在读取运行态"), "AC3：加载文案必须明确说在读取");
        assertTrue(drawer.contains("data-act=\"retryplatform\""),
                "AC3：读取失败要能在抽屉里重试，而不是永远停在读取中");
    }

    @Test
    void panelGateLoadingIsNotLockedEither() throws IOException {
        String gate = functionBody(html(), "renderPanelGate");
        assertTrue(gate.contains("S.platform === null"), "AC3：面板门禁同样要区分读取中");
        assertFalse(gate.contains("'<b>正在读取运行态…</b><br>已接入"),
                "AC3：面板「正在读取运行态」不得继续用 .locked 伪装");
        assertTrue(gate.contains("state-block loading") && gate.contains("正在读取运行态…已接入"),
                "AC3：面板读取中要落到独立加载三态");
    }

    @Test
    void noFakeDataOrNewEndpointsWereIntroduced() throws IOException {
        String src = html();
        // AC5：不新增接口——页面只允许出现已知的既有端点前缀。
        assertFalse(src.contains("/api/v2/"), "AC5：不得引入新版本接口");
        assertFalse(src.contains("data-mock"), "AC5：不得摆假数据标记");
        // 三态 CSS 必须是内联 style（Allowed paths 只允许 index.html 的内联 style/script）。
        assertTrue(src.contains(".state-block.loading") && src.contains(".state-block.error"),
                "AC4：三态样式必须内联在 index.html 里");

        // B6-OS：案例库在 q 之外提供 service / errorCode 入口，参数只在非空时经编码拼接。
        String caseOpen = functionBody(src, "openCaseLibrary");
        assertTrue(caseOpen.contains("id=\"caseService\"") && caseOpen.contains("id=\"caseErrorCode\""),
                "AC1：案例库必须提供 service / errorCode 两个筛选输入");
        assertTrue(caseOpen.contains("aria-label=") && caseOpen.contains("maxlength="),
                "AC1：两个输入必须带 aria-label 与 maxlength");
        assertTrue(caseOpen.contains("esc(S.cases.service)") && caseOpen.contains("esc(S.cases.errorCode)"),
                "AC1：打开弹窗必须回填 service / errorCode 当前筛选值");
        assertTrue(caseOpen.contains("'caseQ', 'caseService', 'caseErrorCode'")
                        && caseOpen.contains("caseFilterValues()"),
                "AC3：任一输入回车都必须按当前三个筛选值查询");

        String caseLoad = functionBody(src, "loadCases");
        assertTrue(caseLoad.contains("/api/v1/copilot/cases?limit=20"),
                "AC2：案例库请求必须始终带 limit=20");
        assertTrue(caseLoad.contains("S.cases.q ? '&q=' + encodeURIComponent(S.cases.q)"),
                "AC2/AC4：q 必须仅在非空时经 encodeURIComponent 拼接");
        assertTrue(caseLoad.contains("S.cases.service ? '&service=' + encodeURIComponent(S.cases.service)"),
                "AC2/AC4：service 必须仅在非空时经 encodeURIComponent 拼接");
        assertTrue(caseLoad.contains("S.cases.errorCode ? '&errorCode=' + encodeURIComponent(S.cases.errorCode)"),
                "AC2/AC4：errorCode 必须仅在非空时经 encodeURIComponent 拼接");
    }
}
