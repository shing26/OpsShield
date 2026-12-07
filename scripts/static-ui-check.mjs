#!/usr/bin/env node
/**
 * O2 首屏三态静态门闩（零依赖：只用 node 内置模块，不触网、不读环境变量）。
 *
 * 锁的是「加载中 / 空 / 失败」三档在页面里的可判定标记，与
 * src/test/java/com/opspilot/gateway/StaticUiContractTest.java 互为双保险：
 * Java 侧保证 CI 的 mvn 阶段就红，本脚本保证不起 JVM 也能在本地/CI 快速点名。
 *
 * 用法：node scripts/static-ui-check.mjs
 * 退出码：0 全过；1 有 FAIL。
 */
import { readFileSync, existsSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const INDEX = resolve(ROOT, 'src/main/resources/static/index.html');

const failures = [];
const pass = [];
const check = (name, ok, detail) => {
  if (ok) pass.push(name);
  else failures.push(detail ? `${name}：${detail}` : name);
};

if (!existsSync(INDEX)) {
  console.error(`FAIL 找不到页面文件：${INDEX}`);
  process.exit(1);
}
const html = readFileSync(INDEX, 'utf8');

/** 取函数体：从 `function name(` 到下一个顶格 `function `/`async function `。 */
function fnBody(src, name) {
  const start = src.indexOf(`function ${name}(`);
  if (start < 0) return null;
  const re = /\n(?:async\s+)?function\s/g;
  re.lastIndex = start + 1;
  const m = re.exec(src);
  return src.slice(start, m ? m.index : src.length);
}

// ---- AC1：有 token 的首次加载先渲染加载态，且带 aria-busy ----
check('#incList 存在且带 aria-busy',
  /id="incList"[^>]*aria-busy="false"/.test(html),
  '容器上找不到 aria-busy="false" 初始值');

const list = fnBody(html, 'renderIncidentList');
check('renderIncidentList 存在', !!list);
if (list) {
  check('AC1 加载态分支先于空态文案',
    list.indexOf('data-state="loading"') >= 0
      && list.indexOf('data-state="loading"') < list.indexOf('本租户还没有事故单'),
    '加载态必须排在「本租户还没有事故单」之前，否则请求飞行期间会闪出假空态');
  check('AC1 aria-busy 按三态二值设置',
    /setAttribute\('aria-busy',\s*loading \? 'true' : 'false'\)/.test(list),
    'aria-busy 必须是 loading 时的 true / 其余 false');
  check('AC2 错误态有重试入口', list.includes('data-act="retryinc"'), '错误态缺少重试按钮');
  check('AC2 error 分支先于 empty 分支',
    list.indexOf('data-state="error"') >= 0
      && list.indexOf('data-state="error"') < list.indexOf('data-state="empty"'),
    '失败不得降级成空态');
  check('AC4 三档标记齐全',
    ['loading', 'empty', 'error'].every(s => list.includes(`data-state="${s}"`)),
    '被触及区域必须同时有 loading / empty / error 三档');
}

// ---- AC2：失败收敛到 error，成功才 ready ----
const refresh = fnBody(html, 'refreshIncidents');
check('refreshIncidents 存在', !!refresh);
if (refresh) {
  check('AC1 请求前先置 loading', refresh.includes("S.incidentLoad = 'loading'"));
  check('AC2 失败置 error', refresh.includes("S.incidentLoad = 'error'"));
  check('AC2 成功才置 ready', refresh.includes("S.incidentLoad = 'ready'"));
}

// ---- AC3：运行态读取中不复用 .locked 警告框 ----
const drawer = fnBody(html, 'renderDrawer');
check('renderDrawer 存在', !!drawer);
if (drawer) {
  check('AC3 抽屉读取中不再用 .locked 伪装',
    !drawer.includes('class="locked" style="border-left-color:var(--line)"'),
    '「正在读取运行态…」不得再挂 .locked');
  check('AC3 抽屉读取中有独立加载表达',
    drawer.includes('state-block loading') && drawer.includes('data-state="loading"'));
  check('AC3 抽屉失败可重试', drawer.includes('data-act="retryplatform"'));
}

const gate = fnBody(html, 'renderPanelGate');
check('renderPanelGate 存在', !!gate);
if (gate) {
  check('AC3 面板读取中不再用 .locked 伪装',
    !gate.includes("'<b>正在读取运行态…</b><br>已接入"),
    '面板读取中必须换成三态加载块');
  check('AC3 面板读取中落到三态', gate.includes('state-block loading'));
}

// ---- AC4：三态样式内联，且 loading 有非动画兜底 ----
check('AC4 三态样式内联在 index.html',
  html.includes('.state-block.loading') && html.includes('.state-block.error'));
check('AC4 尊重 prefers-reduced-motion',
  /prefers-reduced-motion[^}]*\{[^}]*\.spinner/.test(html) || html.includes('@media(prefers-reduced-motion:reduce){.spinner{animation:none}}'),
  '旋转指示器必须在减少动效时停转');

// ---- AC5：不摆假数据、不新增接口 ----
check('AC5 未引入新版本接口', !html.includes('/api/v2/'));
check('AC5 未加假数据标记', !html.includes('data-mock'));

// ---- O4：抽屉去 .facts / 徽标对比度走 token（只追加，不改上面的检查） ----
const drawerFacts = fnBody(html, 'renderDrawer');
check('O4 renderDrawer 不再复用右栏 .facts',
  !!drawerFacts && !drawerFacts.includes('class="facts"'),
  '抽屉内容必须用专用类（如 drawer-facts），不得复用右栏 .facts 的背景/边框/padding');

const badgeRule = (html.match(/\.notifbadge\{[^}]*\}/) || [''])[0];
check('O4 通知徽标文字与底色走 token',
  !!badgeRule
    && !/color:\s*#fff\b/i.test(badgeRule)
    && /background:var\(--[\w-]+\)/.test(badgeRule)
    && /color:var\(--[\w-]+\)/.test(badgeRule),
  '.notifbadge 不得固定 color:#fff；前景与底色都要用 :root 的语义 token');

// ---- B6-OS：案例库按 service / errorCode 筛选（只追加，不改上面的检查） ----
const caseOpen = fnBody(html, 'openCaseLibrary');
check('B6-OS openCaseLibrary 存在', !!caseOpen);
if (caseOpen) {
  check('B6-OS 案例库有 service 输入',
    /<input id="caseService"[^>]*maxlength="128"[^>]*placeholder="[^"]+"[^>]*aria-label="[^"]+"/.test(caseOpen),
    'caseService 输入必须带 id / maxlength / 占位文案 / aria-label');
  check('B6-OS 案例库有 errorCode 输入',
    /<input id="caseErrorCode"[^>]*maxlength="64"[^>]*placeholder="[^"]+"[^>]*aria-label="[^"]+"/.test(caseOpen),
    'caseErrorCode 输入必须带 id / maxlength / 占位文案 / aria-label');
  check('B6-OS 打开弹窗回填当前筛选',
    caseOpen.includes('esc(S.cases.service)') && caseOpen.includes('esc(S.cases.errorCode)'),
    '打开弹窗必须回填 service / errorCode 当前值');
  check('B6-OS 任一输入回车都按当前三值查询',
    caseOpen.includes("'caseQ', 'caseService', 'caseErrorCode'")
      && caseOpen.includes('caseFilterValues()'),
    'Enter 必须同时提交 caseQ / caseService / caseErrorCode');
}

const caseLoad = fnBody(html, 'loadCases');
check('B6-OS loadCases 存在', !!caseLoad);
if (caseLoad) {
  check('B6-OS loadCases 始终带 limit=20',
    caseLoad.includes('/api/v1/copilot/cases?limit=20'));
  check('B6-OS loadCases 仅非空时拼 q',
    caseLoad.includes("S.cases.q ? '&q=' + encodeURIComponent(S.cases.q)"));
  check('B6-OS loadCases 仅非空时拼 service=',
    caseLoad.includes("S.cases.service ? '&service=' + encodeURIComponent(S.cases.service)"));
  check('B6-OS loadCases 仅非空时拼 errorCode=',
    caseLoad.includes("S.cases.errorCode ? '&errorCode=' + encodeURIComponent(S.cases.errorCode)"));
}
check('B6-OS 案例库仍未引入假数据/新版本接口',
  !html.includes('data-mock') && !html.includes('/api/v2/'));

// ---- B7-OS：相似案例加载失败必须显式报错并可重试（只追加，不改上面的检查） ----
const similar = fnBody(html, 'similarCasesCard');
check('B7-OS similarCasesCard 存在', !!similar);
if (similar) {
  const simErrorAt = similar.indexOf('c.error)');
  const simEmptyAt = simErrorAt >= 0 ? similar.indexOf('!c.rows.length', simErrorAt) : -1;
  check('B7-OS 失败分支有可见文案',
    similar.includes('相似案例加载失败'),
    '错误态必须给出失败文案，不能静默或复用空态');
  check('B7-OS 失败分支带 simrefresh 重试入口',
    similar.includes('data-act="simrefresh"') && similar.includes('data-id="'),
    '重试按钮必须带 data-act="simrefresh" 与 data-id');
  check('B7-OS error 分支先于 empty 分支',
    simErrorAt >= 0 && simEmptyAt > simErrorAt,
    '失败不得降级成空态：c.error 必须在 rows.length === 0 之前判定');
  check('B7-OS 错误分支不输出空态文案',
    simErrorAt >= 0 && simEmptyAt > simErrorAt
      && !similar.slice(simErrorAt, simEmptyAt).includes('还没有同类案例'),
    '错误分支里不能出现「还没有同类案例」');
  check('B7-OS 加载中仍显示检索文案',
    similar.includes('检索同类案例'),
    '加载分支必须保留「检索同类案例…」');
}
const simActAt = html.indexOf("act === 'simrefresh'");
check('B7-OS 调度器处理 simrefresh',
  simActAt >= 0
    && html.slice(simActAt, simActAt + 300).includes('activeIncident()')
    && html.slice(simActAt, simActAt + 300).includes('ensureSimilar(inc, true)'),
  '点击调度器必须对 activeIncident() 调 ensureSimilar(inc, true) 强制刷新');


// ---- B8-OS：全角色页面自动刷新（只追加，不改上面的检查） ----
// 非平台身份（SRE）没有 /admin/* 权限，自动刷新只能走 copilot 读取入口；
// 这条入口必须真的接到定时器、聚焦/可见性回焦与 SLA 重绘上。
const liveTick = fnBody(html, 'liveRefreshTick');
check('B8-OS 定时刷新入口存在', !!liveTick);
if (liveTick) {
  check('B8-OS 定时器复用 refreshIncidents 后台刷新',
    liveTick.includes('refreshIncidents({ background: true })'),
    '自动刷新必须走 refreshIncidents({ background: true })');
  check('B8-OS 定时刷新不触达 /admin/*',
    !liveTick.includes('/api/v1/admin/') && !liveTick.includes('poll('),
    '非平台身份也走这条入口，不得请求 /admin/*');
}
const liveNow = fnBody(html, 'liveRefreshNow');
check('B8-OS 聚焦刷新入口存在', !!liveNow);
if (liveNow) {
  check('B8-OS 聚焦刷新事故列表',
    liveNow.includes('refreshIncidents({ background: true })'));
  check('B8-OS 聚焦刷新当前单评论', liveNow.includes('loadComments('));
  check('B8-OS 聚焦刷新通知', liveNow.includes('refreshNotifications()'));
  check('B8-OS 聚焦刷新不触达 /admin/*',
    !liveNow.includes('/api/v1/admin/') && !liveNow.includes('poll('),
    '聚焦刷新同样不得请求 /admin/*');
}
const liveStart = fnBody(html, 'startLiveRefresh');
check('B8-OS 启动刷新入口存在', !!liveStart);
if (liveStart) {
  check('B8-OS 先清理再启动，定时器不叠加', liveStart.includes('stopLiveRefresh()'),
    'startLiveRefresh 必须先 stopLiveRefresh，否则回焦/登录会叠加定时器');
  check('B8-OS 绑定 visibilitychange',
    liveStart.includes("addEventListener('visibilitychange', onLiveVisibility)"));
  check('B8-OS 绑定 focus',
    liveStart.includes("addEventListener('focus', onLiveFocus)"));
  check('B8-OS 列表刷新间隔 30–60s', /const LIVE_LIST_MS = (3\d|4\d|5\d|60)000;/.test(html),
    'LIVE_LIST_MS 必须落在 30000–60000ms');
}
const liveStop = fnBody(html, 'stopLiveRefresh');
check('B8-OS 停止时清理定时器与监听', !!liveStop
  && liveStop.includes('clearInterval(liveTimer)')
  && liveStop.includes('clearInterval(slaTimer)')
  && liveStop.includes("removeEventListener('visibilitychange', onLiveVisibility)")
  && liveStop.includes("removeEventListener('focus', onLiveFocus)"));
const slaTickBody = fnBody(html, 'slaTick');
check('B8-OS SLA 定时重绘', !!slaTickBody
  && slaTickBody.includes('slaFact(')
  && slaTickBody.includes('[data-sla-fact]'),
  'SLA「剩余 X」必须由定时器对 [data-sla-fact] 重算');
check('B8-OS SLA 重绘间隔不超过 30s',
  /const SLA_REDRAW_MS = \d+;/.test(html)
  && Number((html.match(/const SLA_REDRAW_MS = (\d+);/) || [])[1]) <= 30000,
  'SLA_REDRAW_MS 必须 ≤ 30000ms');
const factsBody = fnBody(html, 'factsPanel');
check('B8-OS 时限单元格带 SLA 重绘锚点',
  !!factsBody && factsBody.includes('data-sla-fact'),
  'factsPanel 的时限单元格必须带 data-sla-fact');
const refreshBody = fnBody(html, 'refreshIncidents');
check('B8-OS 列表请求单飞', !!refreshBody && refreshBody.includes('S.incidentFetching'),
  '同一时刻最多一个在途列表请求');
check('B8-OS 后台刷新失败保留旧列表',
  !!refreshBody && refreshBody.includes("background && S.incidentLoad === 'ready'"),
  '后台刷新失败必须保留旧列表并提示，不得改写成错误态/空态');
const commentsBody = fnBody(html, 'loadComments');
check('B8-OS 评论刷新保留本地更晚的行',
  !!commentsBody && commentsBody.includes('localLater'),
  '自动刷新不得把刚发出的本地评论刷掉');
const focusBody = fnBody(html, 'focusIncidentById');
check('B8-OS 通知定位命中本地也回填最新', !!focusBody
  && focusBody.includes('if (inc) {')
  && focusBody.indexOf("incidentApi('GET'") >= 0
  && focusBody.indexOf("incidentApi('GET'") > focusBody.indexOf('if (inc) {'),
  '命中本地行也要请求最新单条，不得只展示旧对象');
const dropBody = fnBody(html, 'dropToken');
check('B8-OS 登出清理自动刷新', !!dropBody && dropBody.includes('stopLiveRefresh()'));
const loginBody = fnBody(html, 'login');
check('B8-OS 登录启动自动刷新', !!loginBody && loginBody.includes('startLiveRefresh()'));


// ---- 输出 ----
for (const name of pass) console.log(`PASS ${name}`);
for (const name of failures) console.log(`FAIL ${name}`);
console.log(`\n${failures.length ? 'FAILED' : 'OK'} · ${pass.length} 通过 / ${failures.length} 失败`);
process.exit(failures.length ? 1 : 0);
