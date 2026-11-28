"""旅程 7：事故详情启动有界排障 → 运行步骤/预算 → 接管（A3-M3）。"""
from __future__ import annotations

import json
import time
import urllib.error
import urllib.request

from playwright.sync_api import expect

from helpers import api, new_page, ui_login, unique


def _create_only(page, title: str, query: str, service: str = "",
                 error_code: str = "") -> str:
    page.locator(".rail .newbtn").click()
    expect(page.locator("#incDialog")).to_be_visible()
    page.locator("#ni-title").fill(title)
    page.locator("#ni-query").fill(query)
    if service:
        page.locator("#ni-service").fill(service)
    if error_code:
        page.locator("#ni-code").fill(error_code)
    page.locator("#niOnly").click()
    expect(page.locator("#incDialog")).to_be_hidden(timeout=20000)
    expect(page.locator("#topInc")).not_to_have_text("—", timeout=20000)
    return page.locator("#topInc").inner_text().strip()


def _start_and_wait(page, status: str, timeout: int = 60000):
    page.locator('[data-testid="agent-start"]').click()
    card = page.locator('[data-testid="agent-run"]')
    expect(card.locator('[data-run-status="' + status + '"]')).to_be_visible(timeout=timeout)
    return card


def _run_signature(server, token: str, incident_id: str):
    _, data = api(server, "GET",
                  f"/api/v1/copilot/incidents/{incident_id}/agent-runs", token)
    run_id = data["runs"][0]["runId"]
    _, run = api(server, "GET", f"/api/v1/copilot/agent-runs/{run_id}", token)
    return [(s["phase"], s["tool"], s["outcome"], s["calls"]) for s in run["steps"]]


def _raw_api(server, method: str, path: str, token: str, body=None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(server.base_url + path, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace")


def test_bounded_run_is_visible_replayable_and_offers_report(server, browser):
    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        title = unique("E2E 有界排障")
        query = "50012_DB_TIMEOUT 怎么排查"
        first = _create_only(page, title, query, "payment-service", "50012_DB_TIMEOUT")

        card = page.locator('[data-testid="agent-run"]')
        expect(card).to_be_visible()
        expect(card).to_contain_text("尚未启动")

        card = _start_and_wait(page, "done")
        expect(card).to_contain_text("预算")
        steps = card.locator('[data-testid="agent-step"]')
        expect(steps.first).to_be_visible(timeout=20000)
        assert steps.count() >= 1, "完成运行必须至少有一条可回放步骤"
        assert any("triage" == steps.nth(i).get_attribute("data-phase")
                   for i in range(steps.count())), "缺少 triage 步骤"
        expect(card.locator('[data-act="previewreport"]')).to_be_visible()

        token = page.evaluate("sessionStorage.getItem('opspilot.session.jwt.a')")
        first_sig = _run_signature(server, token, first)
        assert first_sig and first_sig[-1] == ("finish", "none", "done", 0)
        assert sum(x[3] for x in first_sig) <= 2

        second = _create_only(page, unique("E2E 有界排障复跑"), query,
                              "payment-service", "50012_DB_TIMEOUT")
        _start_and_wait(page, "done")
        assert _run_signature(server, token, second) == first_sig, (
            "同一事故快照与同一决策路径必须得到一致步骤序列")
    finally:
        context.close()


def test_escalated_run_can_be_handed_off_from_detail(server, browser):
    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        incident_id = _create_only(page, unique("E2E 接管"), "50012_DB_TIMEOUT 怎么排查")
        token = page.evaluate("sessionStorage.getItem('opspilot.session.jwt.a')")
        for attempt in range(4):
            code, run = _raw_api(server, "POST",
                                 f"/api/v1/copilot/incidents/{incident_id}/agent-runs",
                                 token, {})
            if code != 201:
                time.sleep(1)
                continue
            code, _ = _raw_api(server, "POST",
                               f"/api/v1/copilot/agent-runs/{run['runId']}/finish",
                               token, {"status": "escalated", "outcome": "escalated"})
            if code == 200:
                break
            time.sleep(1)
        else:
            raise AssertionError("无法创建 escalated 运行")

        page.locator('[data-act="agentrefresh"]').click()
        card = page.locator('[data-testid="agent-run"]')
        expect(card.locator('[data-run-status="escalated"]')).to_be_visible(timeout=20000)
        handoff = card.locator('[data-act="agenthandoff"]')
        expect(handoff).to_be_visible(timeout=20000)
        handoff.click()

        step = page.locator('[data-testid="agent-step"][data-phase="handoff"]')
        expect(step).to_be_visible(timeout=20000)
        expect(step).to_have_attribute("data-outcome", "escalated")
        expect(page.locator('[data-act="agenthandoff"]')).to_have_count(0)
    finally:
        context.close()


def test_agent_card_shows_error_and_retry_recovers(server, browser):
    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        _create_only(page, unique("E2E 有界排障错误态"), "50012_DB_TIMEOUT 怎么排查")

        def fail(route):
            route.fulfill(status=500, content_type="application/json",
                          body='{"code":"HTTP_500","message":"ledger unavailable"}')

        page.route("**/api/v1/copilot/incidents/*/agent-runs", fail)
        page.locator('[data-act="agentrefresh"]').click()
        card = page.locator('[data-testid="agent-run"]')
        expect(card).to_contain_text("运行记录加载失败", timeout=20000)
        expect(card.locator('[data-act="agentrefresh"]').first).to_be_visible()

        page.unroute("**/api/v1/copilot/incidents/*/agent-runs", fail)
        card.locator('[data-act="agentrefresh"]').first.click()
        expect(card).to_contain_text("尚未启动", timeout=20000)
    finally:
        context.close()
