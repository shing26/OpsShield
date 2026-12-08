"""旅程 12：跨标签页换号身份一致——别的标签页改写共享 localStorage 不影响本标签页身份。"""
from __future__ import annotations

from playwright.sync_api import expect

from helpers import new_page, ui_login


def test_tab_identity_survives_shared_storage_rewrite(server, browser):
    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        expect(page.locator("#acct")).to_contain_text("e2e-owner")

        # 模拟另一个标签页用同一浏览器上下文换号：只改写共享 localStorage。
        page.evaluate("localStorage.setItem('opspilot.userA', 'e2e-peer')")
        page.reload()

        expect(page.locator("#acct")).to_contain_text("e2e-owner", timeout=20000)
        page.locator("#acct").click()
        expect(page.locator("#acctpop .who")).to_have_text("e2e-owner")
        assert page.evaluate("S.a.tokenUser") == "e2e-owner", "tokenUser 必须与 token 同源"
        assert page.evaluate("S.a.user") == "e2e-owner", "恢复身份必须优先本标签页 sessionStorage"
    finally:
        context.close()
