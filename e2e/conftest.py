from __future__ import annotations

import shutil
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

from helpers import PAGE_ERRORS, Server, start_server  # noqa: E402

ARTIFACTS = Path(__file__).resolve().parent / "artifacts"
_FAILED = {"value": False}


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    outcome = yield
    report = outcome.get_result()
    if report.failed:
        _FAILED["value"] = True


@pytest.fixture(scope="session")
def browser_context_args(browser_context_args):
    return {
        **browser_context_args,
        "viewport": {"width": 1440, "height": 900},
        "locale": "zh-CN",
        "timezone_id": "Asia/Shanghai",
    }


@pytest.fixture(scope="session")
def server() -> Server:
    instance = start_server()
    try:
        yield instance
    finally:
        if _FAILED["value"]:
            ARTIFACTS.mkdir(parents=True, exist_ok=True)
            shutil.copy2(instance.log_path, ARTIFACTS / "server.log")
        instance.stop()
        shutil.rmtree(instance.workdir, ignore_errors=True)


@pytest.fixture(autouse=True)
def _no_page_errors(page):
    PAGE_ERRORS.clear()
    page.on("pageerror", lambda exc: PAGE_ERRORS.append(f"{page.url}: {exc}"))
    yield
    assert not PAGE_ERRORS, "未捕获的页面异常：\n" + "\n".join(PAGE_ERRORS)


@pytest.fixture(scope="session")
def slo_server():
    """SLO 页签专用：真实网关 + 进程内 fake Prometheus（判据可控）。

    不复用 `server`：那个网关指向真实 Prometheus，读数不可控，无法断言 partial/no_data/
    unavailable 的渲染。这里把 `SLO_PROMETHEUS_URL` 指到进程内 fake；fake 只回答 SloService
    实际发的那几条 PromQL（与证据卡共用同一实现，避免两套假数据漂移）。
    """
    import os
    import secrets
    import subprocess
    import tempfile
    import time
    import urllib.error
    import urllib.request

    from helpers import (JAR_NAME, OWNER, PEER, ROOT, Server, _free_port,
                         _java_bin, _seed_user)

    sys.path.insert(0, str(ROOT / "offline"))
    import slo_dashboard_probe as probe  # noqa: E402

    jar = ROOT / "target" / JAR_NAME
    if not jar.exists():
        raise RuntimeError(f"缺少 fat jar：{jar}\n先跑：mvn -DskipTests package")

    fake = probe.FakePrometheus()
    work = Path(tempfile.mkdtemp(prefix="opspilot-e2e-slo-"))
    for name in ("data", "logs", "backup"):
        (work / name).mkdir()
    (work / "offline" / "corpus").mkdir(parents=True)
    shutil.copy2(jar, work / "app.jar")
    shutil.copy2(ROOT / "offline" / "corpus" / "chunks.jsonl",
                 work / "offline" / "corpus" / "chunks.jsonl")

    java = _java_bin()
    db_url = f"jdbc:h2:file:{(work / 'data' / 'users').as_posix()}"
    db_password = secrets.token_urlsafe(24)
    owner_password = secrets.token_urlsafe(18)
    peer_password = secrets.token_urlsafe(18)
    _seed_user(work, java, db_url, db_password, OWNER, "E2E_OWNER_PASSWORD",
               owner_password, 3, "platform")
    _seed_user(work, java, db_url, db_password, PEER, "E2E_PEER_PASSWORD",
               peer_password, 2, "sre")

    port = _free_port()
    base_url = f"http://127.0.0.1:{port}"
    log_path = work / "app.log"
    env = dict(os.environ)
    env.update({
        "H2_DB_URL": db_url,
        "H2_DB_PASSWORD": db_password,
        "STORAGE_MODE": "memory",
        "DASHSCOPE_MODE": "mock",
        "DASHSCOPE_API_KEY": "",
        "SERVER_PORT": str(port),
        "SERVER_ADDRESS": "127.0.0.1",
        "JWT_SECRET": secrets.token_urlsafe(64),
        "SLO_PROMETHEUS_URL": fake.url,
        "SLO_CONNECT_TIMEOUT_MS": "500",
        "SLO_READ_TIMEOUT_MS": "1500",
        "SLO_TOTAL_TIMEOUT_MS": "4000",
        "PYTHONIOENCODING": "utf-8",
    })
    log = log_path.open("w", encoding="utf-8")
    proc = subprocess.Popen([java, "-jar", "app.jar"], cwd=work, env=env,
                            stdout=log, stderr=subprocess.STDOUT)
    log.close()
    server = Server(base_url, work, log_path, work / "offline" / "corpus" / "chunks.jsonl",
                    owner_password, peer_password, proc)

    ready = False
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            break
        try:
            with urllib.request.urlopen(base_url + "/actuator/health", timeout=2) as resp:
                if '"status":"UP"' in resp.read().decode("utf-8"):
                    ready = True
                    break
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(0.5)

    if not ready:
        server.stop()
        fake.stop()
        tail = log_path.read_text(encoding="utf-8", errors="replace")[-4000:]
        shutil.rmtree(work, ignore_errors=True)
        raise RuntimeError(f"SLO 网关 90s 内未就绪\n{tail}")

    try:
        yield server, fake
    finally:
        server.stop()
        fake.stop()
        shutil.rmtree(work, ignore_errors=True)
