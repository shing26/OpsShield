# -*- coding: utf-8 -*-
"""SLO 页签的浏览器级契约（ADR-0055 / O-P1 AC7）。

锁的是**用户看到的诚实性**，不是像素：

* 非平台身份：锁定态可见、`#slo-main` 不渲染，且**一次 SLO 请求都不发**；
* `partial`：SLI 数字可以显示，但 `slo_met` 必须是「暂不可判定」，整体不得出现「达标」；
* `unavailable`：先看到 ok 数字，再把数据源打断——旧数字必须消失，全部变成 `—`；
* `no_data`：全部 `—`，不得填 0；
* `alerts_status=unavailable`：告警条说「告警状态不可达」，不得把三条 `inactive` 当事实。

fake Prometheus 与证据卡共用 `offline/slo_dashboard_probe.FakePrometheus`，避免两套假数据漂移。
"""
from __future__ import annotations

from playwright.sync_api import expect

from helpers import OWNER, PEER, ui_login


def _set_mode(fake, mode: str, alerts_fail: bool = False, fail_queries: bool = False) -> None:
    fake.state.mode = mode
    fake.state.alerts_fail = alerts_fail
    fake.state.fail_queries = fail_queries


def _open_slo(page) -> None:
    page.locator("#tab-slo").click()
    expect(page.locator("#v-slo")).to_be_visible()


def _state(page, value: str):
    return expect(page.locator("#slo-statusbar")).to_have_attribute(
        "data-slo-state", value, timeout=30000)


def test_non_platform_sees_lock_and_never_requests_summary(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "ok")
    seen: list[str] = []
    page.on("request", lambda r: seen.append(r.url) if "slo/summary" in r.url else None)

    ui_login(page, server, PEER, server.peer_password)
    _open_slo(page)

    expect(page.locator("#slo-lock")).to_be_visible()
    expect(page.locator("#slo-main")).to_be_hidden()
    expect(page.locator("#slo-lock")).to_contain_text("需要平台凭证", timeout=20000)
    page.wait_for_timeout(1500)
    assert seen == [], f"锁定态不得请求 SLO 端点，实际：{seen}"


def test_ok_renders_two_cards_budget_burn_and_alerts(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "ok")
    ui_login(page, server, OWNER, server.owner_password)
    _open_slo(page)
    _state(page, "ok")

    expect(page.locator("#slo-cards .slo-card")).to_have_count(2)
    avail = page.locator('.slo-card[data-slo-id="availability"]')
    lat = page.locator('.slo-card[data-slo-id="latency_ttft"]')
    expect(avail.locator(".slo-big")).to_have_text("99.900%")
    expect(lat.locator(".slo-big")).to_have_text("98.000%")
    expect(avail).to_contain_text("达标")
    expect(lat).to_contain_text("达标")
    expect(avail).to_contain_text("错误预算总额")
    expect(page.locator("#slo-burn")).to_contain_text("5m")
    expect(page.locator("#slo-burn")).to_contain_text("30d")
    expect(page.locator("#slo-coverage")).to_contain_text("通过")
    expect(page.locator("#slo-alerts")).to_contain_text("OpsPilotDown")
    expect(page.locator("#slo-alerts")).to_contain_text("触发中")
    assert page.evaluate("SLO_REFRESH_MS") == 60000


def test_partial_shows_numbers_but_never_green(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "partial")
    ui_login(page, server, OWNER, server.owner_password)
    _open_slo(page)
    _state(page, "partial")

    expect(page.locator("#slo-statusbar")).to_contain_text("部分可判定")
    expect(page.locator('.slo-card[data-slo-id="availability"] .slo-big')).to_have_text("100.000%")
    cards = page.locator("#slo-cards").inner_text()
    assert "暂不可判定" in cards
    assert "达标" not in cards, "partial 时不得出现「达标」绿色结论"
    expect(page.locator("#slo-coverage")).to_contain_text("未通过")


def test_unavailable_discards_previously_shown_numbers(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "ok")
    ui_login(page, server, OWNER, server.owner_password)
    _open_slo(page)
    _state(page, "ok")
    avail = page.locator('.slo-card[data-slo-id="availability"] .slo-big')
    expect(avail).to_have_text("99.900%")

    # 数据源转非 2xx：端点 200 + unavailable；页面必须丢弃旧读数。
    fake.state.fail_queries = True
    page.locator('#slo-statusbar [data-act="slorefresh"]').click()
    _state(page, "unavailable")

    expect(avail).to_have_text("—")
    assert "99.900%" not in page.locator("#slo-cards").inner_text()
    expect(page.locator("#slo-statusbar")).to_contain_text("数据源不可达")


def test_no_data_shows_dashes_not_zero(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "no_data")
    ui_login(page, server, OWNER, server.owner_password)
    _open_slo(page)
    _state(page, "no_data")

    expect(page.locator("#slo-statusbar")).to_contain_text("无数据")
    expect(page.locator('.slo-card[data-slo-id="availability"] .slo-big')).to_have_text("—")
    expect(page.locator('.slo-card[data-slo-id="latency_ttft"] .slo-big')).to_have_text("—")
    cards = page.locator("#slo-cards").inner_text()
    assert "0.000%" not in cards, "缺失不得填 0"
    expect(page.locator("#slo-coverage")).to_contain_text("不可判定")


def test_alerts_unavailable_is_not_rendered_as_three_inactive(page, slo_server):
    server, fake = slo_server
    _set_mode(fake, "ok", alerts_fail=True)
    ui_login(page, server, OWNER, server.owner_password)
    _open_slo(page)
    _state(page, "ok")

    expect(page.locator("#slo-alerts")).to_contain_text("告警状态不可达")
    assert page.locator("#slo-alerts .chip").count() == 0, (
        "告警面不可达时不得把三条 inactive 渲染成「没有告警」的事实")
    # SLO 主体不受告警面失败影响。
    expect(page.locator('.slo-card[data-slo-id="availability"] .slo-big')).to_have_text("99.900%")
