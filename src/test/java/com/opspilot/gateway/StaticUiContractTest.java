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

    /** 取出一个函数体（从 {@code function name(} 到下一个顶格 {@code function } / {@code async function }）。 */
    private static String functionBody(String src, String name) {
        int start = src.indexOf("function " + name + "(");
        assertTrue(start >= 0, "页面里找不到函数 " + name);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\n(?:async\\s+)?function\\s").matcher(src);
        int end = m.find(start + 1) ? m.start() : src.length();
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

        // B8-C AC2/AC6：后台自动刷新不闪加载态、失败保留旧列表并提示；评论合并保留本地更晚的行；
        // 同一时刻最多一个在途列表请求，重绘后原位恢复滚动与焦点。
        assertTrue(refresh.contains("S.incidentFetching"),
                "B8-C AC6：同一时刻最多一个在途列表请求");
        assertTrue(refresh.contains("background && S.incidentLoad === 'ready'"),
                "B8-C AC6：后台刷新失败必须保留旧列表并提示，不得降级成错误态/空态");
        assertTrue(refresh.contains("snapshotLiveView()") && refresh.contains("restoreLiveView(view)"),
                "B8-C AC2：后台刷新后要原位恢复滚动与焦点");
        assertTrue(functionBody(src, "loadComments").contains("localLater"),
                "B8-C AC2：自动刷新不得把刚发出的本地评论刷掉");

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

        // B8-C：全角色自动刷新只走 copilot 读取入口——非平台 SRE 没有 /admin/* 权限，
        // 新增的定时器与聚焦刷新一旦触达 /admin/*，就等于让每条页面都多打一次 403。
        String liveTick = functionBody(src, "liveRefreshTick");
        assertTrue(liveTick.contains("refreshIncidents({ background: true })"),
                "B8-C AC1：定时器必须复用 refreshIncidents 的后台刷新入口");
        assertFalse(liveTick.contains("/api/v1/admin/") || liveTick.contains("poll("),
                "B8-C AC1：定时刷新不得请求 /admin/*");

        String liveNow = functionBody(src, "liveRefreshNow");
        assertTrue(liveNow.contains("refreshIncidents({ background: true })")
                        && liveNow.contains("loadComments(")
                        && liveNow.contains("refreshNotifications()"),
                "B8-C AC4：聚焦/可见性恢复必须刷新列表、当前单评论与通知");
        assertFalse(liveNow.contains("/api/v1/admin/") || liveNow.contains("poll("),
                "B8-C AC1：聚焦刷新同样不得请求 /admin/*");

        String liveStart = functionBody(src, "startLiveRefresh");
        assertTrue(liveStart.contains("stopLiveRefresh()"),
                "B8-C AC4/AC6：启动前必须先停止，定时器与监听不得叠加");
        assertTrue(liveStart.contains("addEventListener('visibilitychange', onLiveVisibility)")
                        && liveStart.contains("addEventListener('focus', onLiveFocus)"),
                "B8-C AC4：visibilitychange 与 focus 都要接到刷新入口");

        String liveStop = functionBody(src, "stopLiveRefresh");
        assertTrue(liveStop.contains("clearInterval(liveTimer)") && liveStop.contains("clearInterval(slaTimer)")
                        && liveStop.contains("removeEventListener('visibilitychange', onLiveVisibility)")
                        && liveStop.contains("removeEventListener('focus', onLiveFocus)"),
                "B8-C AC6：登出/切换身份必须清理定时器与监听");

        java.util.regex.Matcher listMs = java.util.regex.Pattern
                .compile("const LIVE_LIST_MS = (\\d+);").matcher(src);
        assertTrue(listMs.find(), "B8-C AC1：缺少列表自动刷新间隔常量");
        int listInterval = Integer.parseInt(listMs.group(1));
        assertTrue(listInterval >= 30000 && listInterval <= 60000,
                "B8-C AC1：列表刷新间隔必须落在 30–60s，实际 " + listInterval);

        String slaTick = functionBody(src, "slaTick");
        assertTrue(slaTick.contains("slaFact(") && slaTick.contains("[data-sla-fact]"),
                "B8-C AC3：SLA「剩余 X」必须由定时器对 [data-sla-fact] 重算");
        java.util.regex.Matcher slaMs = java.util.regex.Pattern
                .compile("const SLA_REDRAW_MS = (\\d+);").matcher(src);
        assertTrue(slaMs.find() && Integer.parseInt(slaMs.group(1)) <= 30000,
                "B8-C AC3：SLA 重绘间隔必须 ≤ 30s");
        assertTrue(functionBody(src, "factsPanel").contains("data-sla-fact")
                        && functionBody(src, "mobileFacts").contains("data-sla-fact"),
                "B8-C AC3：桌面与窄屏的时限单元格都要带 data-sla-fact 锚点");

        String focus = functionBody(src, "focusIncidentById");
        int localBranch = focus.indexOf("if (inc) {");
        assertTrue(localBranch >= 0 && focus.indexOf("incidentApi('GET'", localBranch) > localBranch,
                "B8-C AC5：命中本地行也要回填最新单条，不得展示旧状态");

        assertTrue(functionBody(src, "dropToken").contains("stopLiveRefresh()"),
                "B8-C AC6：登出必须清理自动刷新");
        assertTrue(functionBody(src, "login").contains("startLiveRefresh()"),
                "B8-C AC6：登录/切换身份成功后要启动自动刷新");
    }

    @Test
    void agentRunCardDeclaresResultStatesAndReportButtonReason() throws IOException {
        String src = html();
        String card = functionBody(src, "agentRunCard");
        assertTrue(card.contains("data-run-result=\"trusted\"") && card.contains("有结论"),
                "B14-OS AC7：运行卡必须有「有结论」态");
        assertTrue(card.contains("data-run-result=\"none\"") && card.contains("暂无结论"),
                "B14-OS AC7：运行卡必须有「暂无结论」态");
        assertTrue(card.contains("data-run-result=\"partial\"") && card.contains("未采信（部分）"),
                "B14-OS AC7：运行卡必须有「未采信（部分）」态");
        assertTrue(card.contains("data-report-reason="),
                "B14-OS AC7：报告按钮不可用时必须给出原因");
        // 不新增写端点：页面只允许既有前缀。
        assertFalse(src.contains("/api/v2/"), "B14-OS AC7：不得引入新版本接口");
    }

    /**
     * ADR-0055 / O-P1 AC7–AC11：SLO 是第三个页签，五态可判定，锁定态零请求，
     * 断流丢弃旧读数，且不引入任何新库/CDN。
     */
    @Test
    void sloDashboardHasThirdTabFiveStatesAndNoRequestWhenLocked() throws IOException {
        String src = html();
        assertTrue(src.contains("id=\"tab-slo\"") && src.contains("data-view=\"slo\"")
                        && src.contains("aria-controls=\"v-slo\""),
                "AC7：SLO 必须是第三个页签，且带 aria-controls");
        assertTrue(src.contains("id=\"v-slo\"") && src.contains("role=\"tabpanel\""),
                "AC7：必须有独立的 v-slo 视图容器");
        assertTrue(src.contains("id=\"slo-statusbar\"") && src.contains("data-slo-state"),
                "AC8：状态条必须带 data-slo-state，供五态断言");

        // 五态文案必须都在页面上有落点：ok / partial / no_data / unavailable + 请求失败 error。
        for (String state : new String[]{"ok", "partial", "no_data", "unavailable"}) {
            assertTrue(src.contains(state),
                    "AC8：五态缺少可判定分支 " + state);
        }
        assertTrue(functionBody(src, "renderSlo").contains("st.state === 'error'"),
                "AC8：请求失败必须独立于四档数据状态");

        // 锁定态零请求：守卫必须出现在 fetch 之前。
        String load = functionBody(src, "loadSlo");
        int guardAt = load.indexOf("if (!S.a.token || S.platform !== true)");
        int fetchAt = load.indexOf("api('/api/v1/admin/slo/summary')");
        assertTrue(guardAt >= 0, "AC9：loadSlo 必须先判定身份/平台");
        assertTrue(fetchAt > guardAt, "AC9：锁定态不得触达 SLO 端点");
        assertTrue(functionBody(src, "renderSloGate").contains("不会向端点发请求"),
                "AC9：锁定态文案要说明不发请求，避免把无权限误读成无数据");

        // 断流丢弃旧 data；partial/no_data/unavailable 一律显示 —。
        assertTrue(load.contains("state: 'error', data: null"),
                "AC10：读取失败必须丢弃旧 data，不得把上次读数当当前值");
        String render = functionBody(src, "renderSlo");
        assertTrue(render.contains("d.status === 'no_data' || d.status === 'unavailable'"),
                "AC10：no_data/unavailable 必须走盲态，数字显示 —");
        assertTrue(functionBody(src, "sloCard").contains("blind ? '—'"),
                "AC10：盲态卡片不得回填数字");
        assertTrue(functionBody(src, "sloAlerts").contains("d.alerts_status !== 'ok'"),
                "AC11：告警面不可达时不得把 inactive 当事实");

        assertTrue(src.contains("const SLO_REFRESH_MS = 60000;"),
                "AC12：刷新间隔必须是 60s");
        String tick = src.substring(src.indexOf("sloTimer = setInterval"),
                src.indexOf("}, SLO_REFRESH_MS);"));
        assertTrue(tick.contains("S.view === 'slo'") && tick.contains("visibilityState === 'visible'"),
                "AC12：60s 刷新只在 SLO 视图可见时执行");
        assertFalse(src.contains("<script src") || src.contains("cdn.") || src.contains("unpkg"),
                "AC12：SLO 看板不得引入新库/CDN");
    }
}
