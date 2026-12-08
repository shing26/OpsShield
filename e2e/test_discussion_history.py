"""旅程 11：讨论区查看更早——22 条评论先显示最近 20 条，展开后补齐且按钮消失。"""
from __future__ import annotations

from playwright.sync_api import expect

from helpers import api, create_incident, login_api, new_page, ui_login, unique


def test_discussion_shows_earlier_comments(server, browser):
    token = login_api(server, "e2e-owner", server.owner_password)
    title = unique("E2E 讨论历史")
    incident = create_incident(server, token, title, "50012_DB_TIMEOUT 怎么排查")
    incident_id = incident["id"]
    for i in range(22):
        api(server, "POST", f"/api/v1/copilot/incidents/{incident_id}/comments",
            token, {"body": f"第 {i + 1:02d} 条评论 · {title}", "mentions": []})

    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        page.locator(f'button.inc[data-inc="{incident_id}"]').click()
        expect(page.locator("#wsHead h1")).to_contain_text(title)

        card = page.locator("section.card", has=page.locator(".cm-list"))
        rows = card.locator(".cm-list > .cm")
        expect(rows).to_have_count(20, timeout=20000)
        expect(card.locator(".card-hd .pill")).to_have_text("22 条")
        expect(card.locator(".card-hd .vsub")).to_have_text("最近 20 条 · 倒序")

        more = card.locator('[data-act="morecomments"]')
        expect(more).to_be_visible()
        expect(more).to_contain_text("还有 2 条")

        seen_before = page.evaluate("sessionStorage.getItem('opspilot.comments.seen')")
        more.click()
        expect(rows).to_have_count(22)
        expect(card.locator('[data-act="morecomments"]')).to_have_count(0)
        expect(card.locator(".card-hd .vsub")).to_have_text("最近 22 条 · 倒序")
        seen_after = page.evaluate("sessionStorage.getItem('opspilot.comments.seen')")
        assert seen_after == seen_before, "查看更早不得推进未读水位"
    finally:
        context.close()
