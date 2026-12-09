#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""SLO 看板证据卡：live 真实读数 + 6 个判据级控制场景（ADR-0055 / O-P1 AC9）。

一条命令：

    python offline/slo_dashboard_probe.py --live --scenarios \
        --out "docs/ops/evidence/slo-dashboard-$(date -u +%Y%m%dT%H%M%SZ)"

产物三件：`report.json`（机器可读）、`report.md`（人读表）、`summary.txt`（PASS/FAIL 计数）。

**两段的口径必须分开读**：

* `live`：真实网关 + 真实 Prometheus。用响应里的 `queries` 和 `evaluated_at` 直接再查一次
  Prometheus，逐项比对（容差 `1e-6`），并记录 `/api/v1/query` 请求计数增量——证明网关真的查了
  Prometheus，而不是读缓存或编数。live 不可达或 `status=unavailable` 时**非 0 退出**：
  断流不是通过。
* `scenarios`：判据级控制。探针在进程内起一个 fake Prometheus，再起一个**真实网关**指向它
  （`unavailable` 场景把 fake 停掉，端口关闭），逐一验证 `ok / partial / no_data /
  latency_unsupported / alerts_unavailable / unavailable` 的判定极性。它们**不是生产数据**，
  报告里每个场景都标 `criterion-control`，不得把 fake 的绿色当成 live 绿色。

安全：口令、JWT secret、H2 口令都在进程内随机生成，只经环境变量传给子进程；报告不写
Authorization、不写 `.env`、不写登录请求体。只读边界：除登录与 SLO 端点外，只查 Prometheus
的 `/api/v1/query` 与 `/api/v1/alerts`；不写任何东西、不碰 `/admin` 的其它端点。
"""
from __future__ import annotations

import argparse
import json
import math
import os
import platform
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import contextmanager
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
sys.path.insert(0, str(HERE))
import localapi  # noqa: E402

PROBE_USER = "slo-platform"
PROBE_TENANT = "tenant-internal"
DEFAULT_JAR = REPO / "target" / "opspilot-gateway-1.0.0.jar"
DEFAULT_OUT = REPO / "docs" / "ops" / "evidence" / "slo-dashboard-probe"
SLO_PATH = "/api/v1/admin/slo/summary"
WINDOW_RE = re.compile(r"\[(5m|1h|6h|30d)\]")
SCENARIOS = ("ok", "partial", "no_data", "latency_unsupported",
             "alerts_unavailable", "unavailable")
TOLERANCE = 1e-6

RESULTS: list[dict] = []


def _now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _check(checks: list[dict], cid: str, ok: bool, detail: str = "") -> None:
    checks.append({"id": cid, "ok": bool(ok), "detail": detail})


def _all_ok(checks: list[dict]) -> bool:
    return bool(checks) and all(c["ok"] for c in checks)


# ────────────────────────────── HTTP（复用 localapi 的环回防线） ──────────────────────────────

@contextmanager
def base_at(url: str):
    """临时把 localapi.BASE 指到被测网关；退出时恢复。

    复用 localapi 的 `assert_local`（http + 环回 + 解析后仍环回 + 拒 userinfo）与不跟随越界
    重定向的 opener——探针不自开 HTTP 路径。单线程使用，恢复是 finally 保证的。
    """
    old = localapi.BASE
    localapi.BASE = url.rstrip("/")
    try:
        yield
    finally:
        localapi.BASE = old


def _raw_get(url: str, token: str | None = None, timeout: int = 10) -> tuple[int, bytes]:
    """取状态码与原始字节；不抛 HTTPError（401/403 是判据，不是异常）。"""
    headers = {"Authorization": "Bearer " + token} if token else {}
    req = urllib.request.Request(localapi.assert_local(url), method="GET", headers=headers)
    try:
        with localapi._open(req, timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def _json_get(url: str, token: str | None = None, timeout: int = 10) -> tuple[int, dict | None]:
    status, body = _raw_get(url, token, timeout)
    try:
        return status, json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        return status, None


def _prom_scalar(base: str, promql: str, at: str) -> float | None:
    """直接查 Prometheus（live 独立复算的唯一入口）。空向量返回 None。"""
    url = base.rstrip("/") + "/api/v1/query?" + urllib.parse.urlencode({"query": promql, "time": at})
    status, doc = _json_get(url, timeout=5)
    if status != 200 or not isinstance(doc, dict) or doc.get("status") != "success":
        raise RuntimeError(f"Prometheus 查询失败 HTTP {status}")
    result = (doc.get("data") or {}).get("result") or []
    if not result:
        return None
    value = result[0].get("value") or []
    if len(value) < 2:
        return None
    try:
        parsed = float(value[1])
    except (TypeError, ValueError):
        return None
    # PromQL 的 0/0 会给 "NaN"：它不是读数，等价于缺失；API 侧同样收敛为 null。
    return parsed if math.isfinite(parsed) else None


def _prom_alive(base: str) -> bool:
    try:
        status, _ = _raw_get(base.rstrip("/") + "/-/ready", timeout=3)
        return status == 200
    except Exception:
        return False


def _sum_query_requests(text: str) -> float:
    """从 Prometheus 的 `/metrics` 暴露面累加 `/api/v1/query` 请求数。

    为什么读 `/metrics` 而不是 `/api/v1/query`：Prometheus 默认**不抓自己**，
    `prometheus_http_requests_total` 只在自身暴露面里，不在 TSDB 中；用查询去数查询
    会永远得到空向量（本机 2.55.1 实测）。`/metrics` 是进程级事实，且读它不会增加
    被数的那个 handler 的计数。
    """
    total = 0.0
    for line in text.splitlines():
        if not line.startswith("prometheus_http_requests_total{"):
            continue
        if 'handler="/api/v1/query"' not in line:
            continue
        try:
            total += float(line.rsplit(" ", 1)[1])
        except (ValueError, IndexError):
            continue
    return total


def _prom_query_count(base: str) -> float | None:
    try:
        status, body = _raw_get(base.rstrip("/") + "/metrics", timeout=5)
        if status != 200:
            return None
        return _sum_query_requests(body.decode("utf-8", "replace"))
    except Exception:  # noqa: BLE001
        return None


# ────────────────────────────── 进程内 fake Prometheus ──────────────────────────────

class _FakeState:
    def __init__(self) -> None:
        self.mode = "ok"
        self.alerts_fail = False
        # 非 2xx → HttpPrometheusClient 映射 prometheus_bad_response → 端点 unavailable。
        # e2e 用它把「已经显示过 ok 数字」的页面切到断流态，验证旧读数被丢弃。
        self.fail_queries = False


def _vector(value: float) -> dict:
    return {"status": "success",
            "data": {"resultType": "vector",
                     "result": [{"metric": {}, "value": [0, repr(float(value))]}]}}


EMPTY_VECTOR = {"status": "success", "data": {"resultType": "vector", "result": []}}


class FakePrometheus:
    """进程内 fake：按 PromQL 形状回答，场景由 `state.mode` 切换。

    它不是 Prometheus 的模拟器——只回答 SloService 实际发的那几条查询，用于判据级控制。
    """

    def __init__(self) -> None:
        self.state = _FakeState()
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                parsed = urllib.parse.urlparse(self.path)
                if parsed.path == "/api/v1/alerts":
                    if outer.state.alerts_fail:
                        self._send(500, b"alerts unavailable")
                    else:
                        self._send(200, json.dumps({
                            "status": "success",
                            "data": {"alerts": [{
                                "labels": {"alertname": "OpsPilotDown", "severity": "critical"},
                                "state": "firing",
                                "activeAt": "2026-12-09T04:03:06Z",
                                "value": "0",
                            }]},
                        }).encode("utf-8"))
                    return
                if parsed.path == "/api/v1/query":
                    if outer.state.fail_queries:
                        self._send(500, b"prometheus down")
                        return
                    q = (urllib.parse.parse_qs(parsed.query).get("query") or [""])[0]
                    self._send(200, json.dumps(outer.answer(q)).encode("utf-8"))
                    return
                if parsed.path == "/-/ready":
                    self._send(200, b"ready")
                    return
                self._send(404, b"not found")

            def _send(self, code: int, body: bytes) -> None:
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):  # 静默：探针输出只留判据
                return

        self._httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        self.url = "http://127.0.0.1:%d" % self._httpd.server_address[1]

    def answer(self, promql: str) -> dict:
        mode = self.state.mode
        if mode == "no_data":
            return EMPTY_VECTOR
        failed, total_req = (0.0, 1000.0) if mode == "partial" else (1.0, 1000.0)
        good, count = 980.0, 1000.0
        up, up_total = (518.0, 1000.0) if mode == "partial" else (6048.0, 6048.0)

        if "sum_over_time(up" in promql:
            return _vector(up)
        if "count_over_time(up" in promql:
            return _vector(up_total)
        if "timestamp(up" in promql:
            return _vector(time.time() - 15)
        if "http_server_requests_seconds_count" in promql:
            return _vector(0.001)
        if promql.startswith("1 - sum(increase(aiops_requests_failed_total"):
            return _vector(1.0 - failed / total_req)
        if "aiops_requests_failed_total" in promql:
            return _vector(failed)
        if "aiops_requests_total" in promql:
            return _vector(total_req)
        if "aiops_ttft_slo_seconds_bucket" in promql:
            if mode == "latency_unsupported":
                return EMPTY_VECTOR          # 3.0s 桶缺失：禁止回退旧直方图
            return _vector(good / count if " / " in promql else good)
        if "aiops_ttft_slo_seconds_count" in promql:
            return _vector(good / count if " / " in promql else count)
        return EMPTY_VECTOR

    def stop(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()


# ────────────────────────────── 临时网关（scenario 段） ──────────────────────────────

def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _java_bin() -> str:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.exists():
            return str(candidate)
    return shutil.which("java") or "java"


class TemporaryGateway:
    """起一个真实网关，指向 fake Prometheus；临时 H2 + 随机口令，只用于判据级控制。"""

    def __init__(self, jar: Path, prom_url: str) -> None:
        self.jar = jar
        self.prom_url = prom_url
        self.work = Path(tempfile.mkdtemp(prefix="opspilot-slo-probe-"))
        self.port = _free_port()
        self.base = "http://127.0.0.1:%d" % self.port
        self.password = secrets.token_urlsafe(24)
        self.db_password = secrets.token_urlsafe(24)
        self.jwt_secret = secrets.token_urlsafe(48)
        self.proc: subprocess.Popen | None = None
        self._log = None

    def _env(self) -> dict:
        env = os.environ.copy()
        env.update({
            "STORAGE_MODE": "memory",
            "DASHSCOPE_MODE": "mock",
            "DASHSCOPE_API_KEY": "",
            "SERVER_PORT": str(self.port),
            "SERVER_ADDRESS": "127.0.0.1",
            "H2_DB_URL": "jdbc:h2:file:%s" % (self.work / "data" / "users").as_posix(),
            "H2_DB_PASSWORD": self.db_password,
            "JWT_SECRET": self.jwt_secret,
            "DEMO_PASSWORD": self.password,
            "PROBE_PASSWORD": self.password,
            "SLO_PROMETHEUS_URL": self.prom_url,
            "SLO_CONNECT_TIMEOUT_MS": "500",
            "SLO_READ_TIMEOUT_MS": "1500",
            "SLO_TOTAL_TIMEOUT_MS": "4000",
        })
        return env

    def start(self, timeout_s: int = 90) -> None:
        (self.work / "data").mkdir(parents=True, exist_ok=True)
        env = self._env()
        seed = [_java_bin(), "-cp", str(self.jar),
                "-Dloader.main=com.opspilot.auth.UserAdminCli",
                "org.springframework.boot.loader.launch.PropertiesLauncher", "add",
                "--user", PROBE_USER, "--tenant", PROBE_TENANT,
                "--level", "3", "--role", "platform",
                "--password-env", "PROBE_PASSWORD"]
        r = subprocess.run(seed, env=env, capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError("seed 平台用户失败（exit %d）" % r.returncode)
        self._log = open(self.work / "gateway.log", "wb")
        self.proc = subprocess.Popen([_java_bin(), "-jar", str(self.jar)], env=env,
                                     stdout=self._log, stderr=subprocess.STDOUT)
        deadline = time.time() + timeout_s
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError("临时网关提前退出（exit %s）" % self.proc.returncode)
            try:
                status, _ = _raw_get(self.base + "/actuator/health", timeout=2)
                if status == 200:
                    return
            except Exception:
                pass
            time.sleep(0.5)
        raise RuntimeError("临时网关在 %ds 内未就绪" % timeout_s)

    def stop(self) -> None:
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        if self._log:
            self._log.close()
            self._log = None
        shutil.rmtree(self.work, ignore_errors=True)


# ────────────────────────────── 判据（纯函数，单测直接覆盖） ──────────────────────────────

def _slo(doc: dict, sid: str) -> dict:
    for s in doc.get("slos") or []:
        if s.get("id") == sid:
            return s
    return {}


def _coverage(doc: dict) -> dict:
    return doc.get("coverage") or {}


def _near(actual, expected, tol: float = TOLERANCE) -> bool:
    if actual is None or expected is None:
        return actual is None and expected is None
    try:
        return abs(float(actual) - float(expected)) <= tol
    except (TypeError, ValueError):
        return False


def _no_non_finite(doc: dict) -> bool:
    text = json.dumps(doc)
    return "NaN" not in text and "Infinity" not in text


def scenario_checks(name: str, http_status: int, doc: dict | None) -> list[dict]:
    """把每个场景的期望写成判据；极性错误（假绿/假数）必须在这里红。"""
    checks: list[dict] = []
    _check(checks, "http_200", http_status == 200, "HTTP %s" % http_status)
    if not isinstance(doc, dict):
        _check(checks, "json_body", False, "响应不是 JSON 对象")
        return checks
    _check(checks, "json_body", True)
    _check(checks, "schema", doc.get("schema") == 1, str(doc.get("schema")))
    _check(checks, "scope", doc.get("scope") == "deployment" and doc.get("tenant") is None,
           "%s/%s" % (doc.get("scope"), doc.get("tenant")))
    slos = doc.get("slos") or []
    _check(checks, "two_slos", [s.get("id") for s in slos] == ["availability", "latency_ttft"],
           str([s.get("id") for s in slos]))
    avail, lat = _slo(doc, "availability"), _slo(doc, "latency_ttft")
    cov = _coverage(doc)
    _check(checks, "coverage_window_7d", cov.get("window") == "7d", str(cov.get("window")))
    _check(checks, "slo_window_30d",
           all(s.get("window") == "30d" for s in slos), str([s.get("window") for s in slos]))
    _check(checks, "alerts_three", len(doc.get("alerts") or []) == 3,
           str(len(doc.get("alerts") or [])))
    _check(checks, "no_nan_infinity", _no_non_finite(doc))

    if name == "ok":
        _check(checks, "status_ok", doc.get("status") == "ok", str(doc.get("status")))
        _check(checks, "coverage_passed", cov.get("passed") is True, str(cov.get("passed")))
        _check(checks, "avail_sli_0_999", _near(avail.get("sli"), 0.999), str(avail.get("sli")))
        _check(checks, "lat_sli_0_98", _near(lat.get("sli"), 0.98), str(lat.get("sli")))
        _check(checks, "both_met", avail.get("slo_met") is True and lat.get("slo_met") is True,
               "%s/%s" % (avail.get("slo_met"), lat.get("slo_met")))
    elif name == "partial":
        _check(checks, "status_partial", doc.get("status") == "partial", str(doc.get("status")))
        _check(checks, "coverage_below_gate", cov.get("passed") is False, str(cov.get("passed")))
        _check(checks, "avail_sli_still_visible", _near(avail.get("sli"), 1.0),
               str(avail.get("sli")))
        _check(checks, "both_met_null",
               avail.get("slo_met") is None and lat.get("slo_met") is None,
               "%s/%s" % (avail.get("slo_met"), lat.get("slo_met")))
        _check(checks, "reason_coverage", "coverage_below_gate" in (doc.get("reasons") or []),
               str(doc.get("reasons")))
    elif name == "no_data":
        _check(checks, "status_no_data", doc.get("status") == "no_data", str(doc.get("status")))
        _check(checks, "coverage_unknown", cov.get("passed") is None, str(cov.get("passed")))
        _check(checks, "sli_null", avail.get("sli") is None and lat.get("sli") is None,
               "%s/%s" % (avail.get("sli"), lat.get("sli")))
        _check(checks, "met_null",
               avail.get("slo_met") is None and lat.get("slo_met") is None)
    elif name == "latency_unsupported":
        _check(checks, "top_partial", doc.get("status") == "partial", str(doc.get("status")))
        _check(checks, "lat_unsupported",
               lat.get("status") == "unsupported" and lat.get("sli") is None,
               "%s/%s" % (lat.get("status"), lat.get("sli")))
        _check(checks, "lat_reason", lat.get("reason") == "latency_bucket_missing",
               str(lat.get("reason")))
        _check(checks, "lat_met_null", lat.get("slo_met") is None, str(lat.get("slo_met")))
        _check(checks, "avail_still_judged", avail.get("slo_met") is True,
               str(avail.get("slo_met")))
    elif name == "alerts_unavailable":
        _check(checks, "status_ok", doc.get("status") == "ok", str(doc.get("status")))
        _check(checks, "alerts_status_unavailable",
               doc.get("alerts_status") == "unavailable", str(doc.get("alerts_status")))
        _check(checks, "alerts_inactive_placeholder",
               all(a.get("state") == "inactive" for a in doc.get("alerts") or []))
        _check(checks, "slo_body_unchanged",
               avail.get("slo_met") is True and lat.get("slo_met") is True,
               "%s/%s" % (avail.get("slo_met"), lat.get("slo_met")))
        _check(checks, "reason_alerts", "alerts_unavailable" in (doc.get("reasons") or []),
               str(doc.get("reasons")))
    elif name == "unavailable":
        _check(checks, "status_unavailable",
               doc.get("status") == "unavailable", str(doc.get("status")))
        _check(checks, "sli_null", avail.get("sli") is None and lat.get("sli") is None)
        _check(checks, "met_null",
               avail.get("slo_met") is None and lat.get("slo_met") is None)
        _check(checks, "alerts_unavailable", doc.get("alerts_status") == "unavailable")
    else:
        _check(checks, "known_scenario", False, "未知场景 %s" % name)
    return checks


def live_structure_checks(http_status: int, doc: dict | None) -> list[dict]:
    checks: list[dict] = []
    _check(checks, "http_200", http_status == 200, "HTTP %s" % http_status)
    if not isinstance(doc, dict):
        _check(checks, "json_body", False, "响应不是 JSON 对象")
        return checks
    _check(checks, "json_body", True)
    _check(checks, "schema", doc.get("schema") == 1)
    _check(checks, "scope_deployment", doc.get("scope") == "deployment")
    _check(checks, "tenant_null", doc.get("tenant") is None)
    _check(checks, "status_enum",
           doc.get("status") in {"ok", "partial", "no_data", "unavailable"},
           str(doc.get("status")))
    _check(checks, "two_slos", [s.get("id") for s in doc.get("slos") or []]
           == ["availability", "latency_ttft"])
    _check(checks, "coverage_window_7d", _coverage(doc).get("window") == "7d")
    _check(checks, "slo_window_30d",
           all(s.get("window") == "30d" for s in doc.get("slos") or []))
    _check(checks, "alerts_three", len(doc.get("alerts") or []) == 3)
    _check(checks, "no_nan_infinity", _no_non_finite(doc))
    cov = _coverage(doc)
    if cov.get("passed") is False:
        _check(checks, "coverage_failed_nulls_both",
               all(s.get("slo_met") is None for s in doc.get("slos") or []))
    if doc.get("status") == "unavailable":
        _check(checks, "live_not_unavailable", False,
               "live 读到 unavailable：数据源断流不能当作 live 通过")
    else:
        _check(checks, "live_not_unavailable", True)
    return checks


def recompute_checks(doc: dict, scalar) -> list[dict]:
    """用响应里的 queries + evaluated_at 独立复算；`scalar(promql, at)` 由调用方注入。"""
    checks: list[dict] = []
    at = doc.get("evaluated_at")
    for s in doc.get("slos") or []:
        sid = s.get("id")
        q = (s.get("queries") or {}).get("30d")
        try:
            expected = scalar(q, at)
        except Exception as e:  # noqa: BLE001 - 复算失败就是判据失败
            _check(checks, "%s.sli_recompute" % sid, False, "查询失败: %s" % e)
            continue
        _check(checks, "%s.sli_recompute" % sid, _near(s.get("sli"), expected),
               "api=%s prom=%s" % (s.get("sli"), expected))
        for comp in ("numerator", "denominator"):
            c = s.get(comp) or {}
            try:
                cv = scalar(c.get("query"), at)
            except Exception as e:  # noqa: BLE001
                _check(checks, "%s.%s_recompute" % (sid, comp), False, "查询失败: %s" % e)
                continue
            _check(checks, "%s.%s_recompute" % (sid, comp), _near(c.get("value"), cv),
                   "api=%s prom=%s" % (c.get("value"), cv))
        target = s.get("target")
        for w in ("5m", "1h", "6h"):
            wq = (s.get("queries") or {}).get(w)
            try:
                sli_w = scalar(wq, at)
            except Exception as e:  # noqa: BLE001
                _check(checks, "%s.burn_%s_recompute" % (sid, w), False, "查询失败: %s" % e)
                continue
            expected_burn = None if sli_w is None else (1.0 - sli_w) / (1.0 - target)
            _check(checks, "%s.burn_%s_recompute" % (sid, w),
                   _near((s.get("burn") or {}).get(w), expected_burn),
                   "api=%s prom=%s" % ((s.get("burn") or {}).get(w), expected_burn))

    cov = _coverage(doc)
    try:
        up = scalar((cov.get("queries") or {}).get("up"), at)
        total = scalar((cov.get("queries") or {}).get("total"), at)
        expected_ratio = None if not up or not total else up / total
    except Exception as e:  # noqa: BLE001
        _check(checks, "coverage.recompute", False, "查询失败: %s" % e)
    else:
        _check(checks, "coverage.recompute", _near(cov.get("scrape_ratio"), expected_ratio),
               "api=%s prom=%s" % (cov.get("scrape_ratio"), expected_ratio))
    return checks


# ────────────────────────────── 两段执行 ──────────────────────────────

def run_live(base: str, prom: str, user: str, password: str | None) -> dict:
    out: dict = {"label": "live", "source": "real gateway + real prometheus",
                 "gateway": base, "prometheus": prom, "checks": []}
    checks = out["checks"]
    if not _prom_alive(prom):
        _check(checks, "prometheus_ready", False, "Prometheus /-/ready 不可达: " + prom)
        out["ok"] = False
        return out
    _check(checks, "prometheus_ready", True)

    with base_at(base):
        no_token_status, _ = _json_get(base + SLO_PATH)
        _check(checks, "no_token_401", no_token_status == 401, "HTTP %s" % no_token_status)
        try:
            token = localapi.login(user, password)
        except Exception as e:  # noqa: BLE001
            _check(checks, "login", False, "登录失败: %s" % type(e).__name__)
            out["ok"] = False
            return out
        _check(checks, "login", True)
        before = _prom_query_count(prom)
        http_status, doc = _json_get(base + SLO_PATH, token)
        after = _prom_query_count(prom)

    out["http_status"] = http_status
    out["document"] = doc
    out["links"] = {
        "console": base.rstrip("/") + "/#slo",
        "prometheus_alerts": prom.rstrip("/") + "/alerts",
    }
    if before is not None and after is not None:
        out["prometheus_query_count_delta"] = after - before
        _check(checks, "prometheus_queried_by_gateway", after > before,
               "delta=%s" % (after - before))
    else:
        out["prometheus_query_count_delta"] = None
        _check(checks, "prometheus_queried_by_gateway", False,
               "无法读取 prometheus_http_requests_total")

    checks.extend(live_structure_checks(http_status, doc))
    if isinstance(doc, dict) and doc.get("status") != "unavailable":
        checks.extend(recompute_checks(doc, lambda q, at: _prom_scalar(prom, q, at)))
    else:
        _check(checks, "live_recompute", False, "live 不可判定，跳过复算不构成通过")

    _check(checks, "no_secret_leak", not _contains_secret(out, password))
    out["ok"] = _all_ok(checks)
    return out


def run_scenarios(jar: Path) -> list[dict]:
    scenarios: list[dict] = []
    fake = FakePrometheus()
    gateway = TemporaryGateway(jar, fake.url)
    try:
        gateway.start()
        for name in SCENARIOS[:-1]:
            fake.state.mode = name
            fake.state.alerts_fail = name == "alerts_unavailable"
            with base_at(gateway.base):
                token = localapi.login(PROBE_USER, gateway.password)
                http_status, doc = _json_get(gateway.base + SLO_PATH, token)
            checks = scenario_checks(name, http_status, doc)
            scenarios.append({"name": name, "label": "criterion-control",
                              "source": "fake prometheus", "http_status": http_status,
                              "document": doc, "checks": checks,
                              "ok": _all_ok(checks)})
        # unavailable：停掉 fake，端口关闭；网关仍是真实进程，端点必须 200 + unavailable。
        fake.stop()
        fake = None
        with base_at(gateway.base):
            token = localapi.login(PROBE_USER, gateway.password)
            http_status, doc = _json_get(gateway.base + SLO_PATH, token)
        checks = scenario_checks("unavailable", http_status, doc)
        scenarios.append({"name": "unavailable", "label": "criterion-control",
                          "source": "closed port", "http_status": http_status,
                          "document": doc, "checks": checks, "ok": _all_ok(checks)})
    finally:
        gateway.stop()
        if fake is not None:
            fake.stop()
    return scenarios


# ────────────────────────────── 报告 ──────────────────────────────

def _contains_secret(obj, password: str | None) -> bool:
    if not password:
        return False
    text = json.dumps(obj, ensure_ascii=False)
    return password in text or "Authorization" in text


def _git(args: list[str]) -> str | None:
    try:
        r = subprocess.run(["git", "-C", str(REPO), *args],
                           capture_output=True, text=True, timeout=10)
        return r.stdout.strip() if r.returncode == 0 else None
    except Exception:  # noqa: BLE001
        return None


def _row(label: str, source: str, doc: dict | None) -> str:
    if not isinstance(doc, dict):
        return "| %s | %s | — | — | — | — | — | %s |" % (label, source, label)
    cov = _coverage(doc)
    avail = _slo(doc, "availability")
    lat = _slo(doc, "latency_ttft")
    ratio = cov.get("scrape_ratio")
    coverage = "—" if ratio is None else "%.3f" % ratio
    met = "%s / %s" % (_fmt(avail.get("slo_met")), _fmt(lat.get("slo_met")))
    return "| %s | %s | %s | %s | %s | %s | %s | %s |" % (
        label, source, doc.get("status", "—"), coverage,
        _fmt(avail.get("sli")), _fmt(lat.get("sli")), met, label)


def _fmt(v) -> str:
    if v is None:
        return "—"
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return "%.6f" % v
    return str(v)


def build_report(live: dict | None, scenarios: list[dict], environment: dict) -> dict:
    assertions: list[dict] = []
    for seg, rows in (("live", [live] if live else []),
                      ("scenarios", scenarios)):
        for row in rows:
            for c in row.get("checks") or []:
                assertions.append({"segment": seg, "case": row.get("name", "live"),
                                   "id": c["id"], "ok": c["ok"], "detail": c["detail"]})
    report = {
        "schema": 1,
        "generated_at": _now(),
        "git": {"head": _git(["rev-parse", "HEAD"]),
                "status_short": _git(["status", "--short"])},
        "environment": environment,
        "live": live,
        "scenarios": scenarios,
        "assertions": assertions,
        "result": "PASS" if all(a["ok"] for a in assertions) else "FAIL",
        "notes": [
            "live 段是真实读数；scenario 段是判据级控制（fake Prometheus），不是生产数据。",
            "不得把 fake 场景的绿色当作 live 绿色。",
            "数字为 null 表示缺失，不以 0 填充；partial/no_data/unavailable 不给绿色 slo_met。",
        ],
    }
    return report


def write_report(report: dict, out_dir: Path) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    (out_dir / "report.json").write_text(text + "\n", encoding="utf-8")

    lines = ["# SLO 看板证据卡", "",
             "- 生成时间：%s" % report["generated_at"],
             "- git HEAD：`%s`" % (report["git"]["head"] or "—"),
             "- 结果：**%s**" % report["result"], "",
             "> live 段是真实读数；scenario 段是判据级控制（fake Prometheus），"
             "不是生产数据。不得把 fake 的绿色当作 live 绿色。", "",
             "| 场景 | 数据源 | status | coverage | availability.sli | latency.sli | slo_met | label |",
             "|---|---|---|---|---|---|---|---|"]
    if report.get("live"):
        lines.append(_row("live", report["live"].get("source", "real"), report["live"].get("document")))
    for s in report.get("scenarios") or []:
        lines.append(_row(s["name"], s.get("source", "fake"), s.get("document")))
    lines += ["", "## 断言", ""]
    for a in report["assertions"]:
        lines.append("- %s `%s/%s` %s%s" % (
            "PASS" if a["ok"] else "FAIL", a["segment"], a["case"], a["id"],
            (" — " + a["detail"]) if a["detail"] else ""))
    (out_dir / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    passed = sum(1 for a in report["assertions"] if a["ok"])
    total = len(report["assertions"])
    (out_dir / "summary.txt").write_text(
        "%s  %d/%d assertions passed\n" % (report["result"], passed, total), encoding="utf-8")


# ────────────────────────────── CLI ──────────────────────────────

def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="SLO 看板证据卡（live + 判据级控制场景）")
    ap.add_argument("--live", action="store_true", help="跑真实网关 + 真实 Prometheus 段")
    ap.add_argument("--scenarios", action="store_true", help="跑 6 个 fake Prometheus 控制场景")
    ap.add_argument("--out", default=str(DEFAULT_OUT), help="证据目录（默认 docs/ops/evidence/...）")
    ap.add_argument("--base", default=os.environ.get("OPSPILOT_BASE", "http://127.0.0.1:8081"),
                    help="live 网关基址（仅环回）")
    ap.add_argument("--prometheus", default=os.environ.get("SLO_PROMETHEUS_URL",
                                                           "http://127.0.0.1:9090"),
                    help="live Prometheus 基址（仅环回）")
    ap.add_argument("--user", default=os.environ.get("SLO_PROBE_USER", PROBE_USER),
                    help="live 平台用户名")
    ap.add_argument("--jar", default=str(DEFAULT_JAR), help="网关 fat jar（scenario 段）")
    args = ap.parse_args(argv)

    run_live_seg = args.live or not args.scenarios
    run_scen_seg = args.scenarios or not args.live
    password = os.environ.get("DEMO_PASSWORD")
    environment = {
        "python": platform.python_version(),
        "platform": platform.platform(),
        "gateway": args.base,
        "prometheus": args.prometheus,
    }

    live = None
    scenarios: list[dict] = []
    if run_live_seg:
        if not password:
            print("FAIL  live：DEMO_PASSWORD 未设置（live 段需要平台账号口令）", file=sys.stderr)
            return 2
        live = run_live(args.base.rstrip("/"), args.prometheus.rstrip("/"), args.user, password)
        print("%s  live  status=%s" % ("PASS" if live["ok"] else "FAIL",
                                       (live.get("document") or {}).get("status", "—")))
    if run_scen_seg:
        jar = Path(args.jar)
        if not jar.exists():
            print("FAIL  scenarios：找不到 jar %s（先 mvn -B -DskipTests package）" % jar,
                  file=sys.stderr)
            return 2
        scenarios = run_scenarios(jar)
        for s in scenarios:
            print("%s  scenario %-20s status=%s" % (
                "PASS" if s["ok"] else "FAIL", s["name"],
                (s.get("document") or {}).get("status", "—")))

    report = build_report(live, scenarios, environment)
    out_dir = Path(args.out)
    write_report(report, out_dir)
    passed = sum(1 for a in report["assertions"] if a["ok"])
    total = len(report["assertions"])
    print("%s  %d/%d assertions  -> %s" % (report["result"], passed, total, out_dir))
    return 0 if report["result"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
