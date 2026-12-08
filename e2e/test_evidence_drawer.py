"""B9-C：引用正文抽屉的模态语义——焦点陷阱、背景 inert、Escape 还原。"""
from __future__ import annotations

from playwright.sync_api import expect

from helpers import new_page, ui_login, unique


def test_evidence_drawer_traps_focus_and_inerts_background(server, browser):
    context, page = new_page(browser)
    try:
        ui_login(page, server, "e2e-owner", server.owner_password)
        # 复用排障主链路：左栏新建对话框的「创建并诊断」。
        page.locator(".rail .newbtn").click()
        expect(page.locator("#incDialog")).to_be_visible()
        page.locator("#ni-title").fill(unique("E2E 引用抽屉"))
        page.locator("#ni-query").fill("50012_DB_TIMEOUT 怎么排查")
        page.locator("#niGo").click()
        expect(page.locator("#incDialog")).to_be_hidden()

        diagnosis = page.locator('[data-testid="diagnosis"]')
        expect(diagnosis).to_be_visible(timeout=60000)
        expect(diagnosis.locator('[data-act="copymd"]')).to_be_visible(timeout=90000)

        refs = page.locator("#canvas [data-ref-item]")
        expect(refs.first).to_be_visible(timeout=30000)

        row = refs.first
        row.click()
        drawer = page.locator("#evdrawer")
        expect(drawer).to_be_visible()
        # AC4：打开后的初始焦点仍是 #evclose。
        expect(page.locator("#evclose")).to_be_focused()

        def focus_inside() -> bool:
            return page.evaluate(
                "() => document.getElementById('evdrawer').contains(document.activeElement)")

        # AC1：Tab / Shift+Tab 在抽屉内循环，焦点不落到背景。
        assert focus_inside(), "打开引用正文后焦点不在抽屉内"
        for _ in range(6):
            page.keyboard.press("Tab")
            assert focus_inside(), "Tab 后焦点跑出了引用正文抽屉"
        page.keyboard.press("Shift+Tab")
        assert focus_inside(), "Shift+Tab 后焦点跑出了引用正文抽屉"

        # AC2：背景处于 inert 子树中；抽屉自身与身份失效弹窗不得被隔离。
        assert page.evaluate(
            "() => !!document.querySelector('main.workspace').closest('[inert]')"
        ), "引用正文打开时背景未置为 inert"
        assert page.evaluate(
            "() => !document.getElementById('evdrawer').closest('[inert]')"
        ), "引用正文自身不得被 inert"
        assert page.evaluate(
            "() => !document.getElementById('auth').closest('[inert]')"
        ), "身份失效弹窗不得被 inert 冻结"

        # AC3/AC4：Escape 关闭、背景还原、焦点回到被点击的引用行。
        page.keyboard.press("Escape")
        expect(drawer).to_be_hidden()
        assert page.evaluate("() => !document.querySelector('[inert]')"), \
            "关闭引用正文后仍有元素停留在 inert"
        expect(row).to_be_focused()
    finally:
        context.close()
