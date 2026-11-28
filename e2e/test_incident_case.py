"""旅程 6：复盘报告 → 案例库 → 相似案例（契约 incident-report-case AC-9）。"""
from __future__ import annotations

import json

from playwright.sync_api import expect

from helpers import api, create_incident, login_api, new_page, ui_login, unique

DIAGNOSIS = {
    "answer": "## 问题定位\n连接池耗尽导致 502。\n\n## 处置\n扩容并回滚配置。",
    "refs": [{"chunkId": "chunk-e2e-case", "service": "payment-service",
              "staleness": "fresh"}],
    "actions": [],
    "meta": {"gate": "none", "ms": 12},
}


def _close_incident(server, token, inc: dict) -> dict:
    _, saved = api(server, "PATCH", f"/api/v1/copilot/incidents/{inc['id']}", token, {
        "status": "closed",
        "closeNote": "扩容连接池并回滚配置后恢复",
        "diagnosisJson": json.dumps(DIAGNOSIS, ensure_ascii=False),
        "timelineJson": "[]",
    })
    return saved


def _closed_incident(server, token, title: str, service: str, error_code: str) -> dict:
    inc = create_incident(server, token, title, "支付回调大量超时，502 占比 37%",
                          service=service, errorCode=error_code)
    return _close_incident(server, token, inc)


def test_report_to_case_roundtrip(server, browser):
    token = login_api(server, "e2e-owner", server.owner_password)
    service = unique("svc-case")
    error_code = "E2E-CASE"
    title = unique("E2E 复盘单")
    first = create_incident(server, token, title, "支付回调大量超时，502 占比 37%",
                            service=service, errorCode=error_code)

    ctx, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        row = page.locator(f'button.inc[data-inc="{first["id"]}"]')
        expect(row).to_be_visible(timeout=20000)
        row.click()
        note = page.locator('#wsHead [data-testid="report-gate-note"]')
        expect(note).to_be_visible()
        expect(note).to_contain_text("结单后才能生成复盘报告")

        first = _close_incident(server, token, first)
        page.reload()
        page.locator('#incFilter [data-filter="closed"]').click()
        row = page.locator(f'button.inc[data-inc="{first["id"]}"]')
        expect(row).to_be_visible(timeout=20000)
        row.click()
        expect(page.locator("#wsHead h1")).to_contain_text(title)

        page.locator('#wsHead [data-act="previewreport"]').click()
        expect(page.locator("#reportDialog")).to_be_visible()
        expect(page.locator("#reportBody")).to_contain_text("事故复盘报告", timeout=20000)
        expect(page.locator("#reportBody")).to_contain_text("边界声明")
        expect(page.locator("#reportBody")).to_contain_text("连接池耗尽")

        page.locator('#reportFoot [data-act="archivecase"]').click()
        expect(page.locator("#reportBody")).to_contain_text("已归档为案例", timeout=20000)
        page.locator('#reportDialog .modal-hd [data-close="reportDialog"]').click()
        expect(page.locator("#reportDialog")).to_be_hidden()

        page.locator("#casesbtn").click()
        expect(page.locator("#caseDialog")).to_be_visible()
        page.locator("#caseQ").fill(title)
        page.locator("#caseQ").press("Enter")
        expect(page.locator("#caseList .case-item")).to_have_count(1, timeout=20000)
        case_item = page.locator("#caseList .case-item").filter(has_text=title)
        expect(case_item).to_be_visible(timeout=20000)
        case_item.click()
        expect(page.locator("#caseBody")).to_contain_text("事故复盘报告")
        expect(page.locator("#caseBody")).to_contain_text("边界声明")
        page.locator('#caseDialog .modal-hd [data-close="caseDialog"]').click()

        second = _closed_incident(server, token, unique("E2E 同类单"), service, error_code)
        page.reload()
        page.locator('#incFilter [data-filter="closed"]').click()
        row2 = page.locator(f'button.inc[data-inc="{second["id"]}"]')
        expect(row2).to_be_visible(timeout=20000)
        row2.click()
        card = page.locator('[data-testid="similar-cases"]')
        expect(card).to_be_visible(timeout=20000)
        expect(card).to_contain_text(title, timeout=20000)
        card.locator('[data-case]').filter(has_text=title).click()
        expect(page.locator("#caseDialog")).to_be_visible(timeout=20000)
        expect(page.locator("#caseBody")).to_contain_text("事故复盘报告")
        page.locator('#caseDialog .modal-hd [data-close="caseDialog"]').click()
    finally:
        ctx.close()
