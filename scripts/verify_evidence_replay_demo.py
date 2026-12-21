#!/usr/bin/env python3
"""证据回放页验证（B32-P2）：纯 stdlib unittest。

覆盖：
- loopback 绑定（仅 127.0.0.1）
- 随机路径 token（非固定、长度充足、错误路径 404）
- 常驻标注文案（「已提交证据回放 / 本地复算，非实时抓取」+ 数据截止日期）
- 复用现有模块（源码级断言 import 语句存在、未复制判定逻辑）
- 门禁 6/7 数字与 `python scripts/check_observation.py` 输出一致
- `--selfcheck` 退出 0；数据面失败非 0，不伪装成功
- 无写按钮 / 无 POST 写路径 / 零外部资源 / 零出站网络 / 零 Docker 依赖

用法：python scripts/verify_evidence_replay_demo.py
"""
from __future__ import annotations

import http.client
import importlib.util
import json
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
DEMO_PATH = SCRIPTS_DIR / "evidence_replay_demo.py"
CHECK_PATH = SCRIPTS_DIR / "check_observation.py"
DOCS_OPS = REPO_ROOT / "docs" / "ops"
ANNOTATION = "已提交证据回放 / 本地复算，非实时抓取"

_DEMO_MODULE = None


def load_demo():
    global _DEMO_MODULE
    if _DEMO_MODULE is None:
        spec = importlib.util.spec_from_file_location("evidence_replay_demo", DEMO_PATH)
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        _DEMO_MODULE = module
    return _DEMO_MODULE


def run_script(script: Path, *args: str, timeout: int = 60) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(script), *args],
        cwd=str(REPO_ROOT),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )


def expected_check_payload() -> dict:
    proc = run_script(CHECK_PATH, "--json")
    return json.loads(proc.stdout)


def latest_weekly_end() -> str:
    ends = []
    for path in sorted(DOCS_OPS.glob("slo-weekly-*.json")):
        data = json.loads(path.read_text(encoding="utf-8"))
        end = (data.get("window") or {}).get("end")
        if data.get("kind") == "weekly" and end:
            ends.append(str(end))
    assert ends, "docs/ops 下没有已提交周报"
    return max(ends)


def local_request(host: str, port: int, method: str, path: str) -> tuple[int, str]:
    conn = http.client.HTTPConnection(host, port, timeout=5)
    try:
        conn.request(method, path)
        resp = conn.getresponse()
        data = resp.read().decode("utf-8", errors="replace")
        return resp.status, data
    except (ConnectionAbortedError, ConnectionResetError, http.client.RemoteDisconnected) as exc:
        return 0, f"connection aborted: {exc}"
    finally:
        conn.close()


class SnapshotTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.proc = run_script(DEMO_PATH, "--snapshot")
        cls.html = cls.proc.stdout
        cls.payload = expected_check_payload()
        cls.cutoff = latest_weekly_end()

    def test_snapshot_exit_zero(self):
        self.assertEqual(self.proc.returncode, 0, self.proc.stderr)

    def test_annotation_and_cutoff_date(self):
        for token in ("回放", "已提交证据回放", "本地复算", "非实时抓取", ANNOTATION):
            self.assertIn(token, self.html)
        self.assertIn(f"数据截止日期：{self.cutoff}", self.html)
        # 最新已提交周报确为 2026-12-15
        self.assertEqual(self.cutoff, "2026-12-15")

    def test_gate_numbers_match_check_observation(self):
        check = self.payload
        agg = check["aggregate"]
        required_days = 30
        self.assertIn(str(check["gate6"]), self.html)
        self.assertIn(str(check["gate7"]), self.html)
        self.assertEqual(check["gate6"], "INCOMPLETE")
        self.assertEqual(check["gate7"], "INCOMPLETE")
        self.assertIn(f"{agg['passing_records']}/{agg['required_records']}", self.html)
        self.assertEqual(f"{agg['passing_records']}/{agg['required_records']}", "12/24")
        self.assertIn(f"{len(agg['days'])}/{required_days}", self.html)
        self.assertEqual(f"{len(agg['days'])}/{required_days}", "19/30")
        self.assertIn(f"{agg['samples_passed']}/{agg['samples_total']}", self.html)
        self.assertIn("2026-12-15", self.html)

    def test_required_sections_present(self):
        for token in (
            "门禁 6 · 逐样本 verdict 表（PASS / UNPROVEN）",
            "门禁 7 · 覆盖进度",
            "最新周报 SLI",
            "#56 评论预览",
            "§4 两行缺口",
            "PASS",
            "UNPROVEN",
            "断档",
        ):
            self.assertIn(token, self.html)

    def test_self_contained_zero_external_resources(self):
        lowered = self.html.lower()
        for pattern in (
            "http://", "https://", "<script", "<link", "@import",
            "src=\"http", "src='http", "href=\"http", "href='http",
        ):
            self.assertNotIn(pattern, lowered)

    def test_no_write_buttons_or_forms(self):
        lowered = self.html.lower()
        for pattern in ("<form", "<button", "<input", "<textarea", "<select",
                        "method=\"post\"", "method='post'"):
            self.assertNotIn(pattern, lowered)
        # 页面不是"实时/live"宣称：非实时抓取之外不出现"实时抓取"正向表述
        self.assertIn("非实时抓取", self.html)
        self.assertNotIn("实时抓取页面", self.html)

    def test_snapshot_to_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "replay.html"
            proc = run_script(DEMO_PATH, "--snapshot", str(out))
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertTrue(out.is_file())
            html_text = out.read_text(encoding="utf-8")
            self.assertIn(ANNOTATION, html_text)
            self.assertNotIn("http://", html_text.lower())


class SourceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = DEMO_PATH.read_text(encoding="utf-8")

    def test_reuses_existing_modules_by_import(self):
        self.assertIn("import check_observation", self.source)
        self.assertIn("import render_issue56_comment", self.source)
        self.assertIn("check_observation.main(", self.source)
        self.assertIn("render_issue56_comment.render_comment(", self.source)
        self.assertIn("render_issue56_comment.aggregate(", self.source)

    def test_does_not_copy_verdict_logic(self):
        for token in (
            "def verdicts(",
            "def aggregate(",
            "def _gaps(",
            "REQUIRED_RECORDS =",
            "REQUIRED_DAYS =",
            "samples_failed",
            "passing_records = len",
        ):
            self.assertNotIn(token, self.source)

    def test_no_post_write_path(self):
        for token in ("def do_POST", "def do_PUT", "def do_DELETE", "def do_PATCH"):
            self.assertNotIn(token, self.source)

    def test_no_outbound_network_or_docker_dependency(self):
        for token in (
            "urllib.request",
            "urlopen",
            "requests.",
            "httpx",
            "socket.create_connection",
            "subprocess",
            "docker",
            "daily_stack",
            ".env",
        ):
            self.assertNotIn(token, self.source)

    def test_only_reads_allowed_data_sources(self):
        self.assertIn("slo-weekly-*.json", self.source)
        self.assertIn("live-concurrency-*.json", self.source)
        self.assertIn("production-gate.md", self.source)


class ServerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.demo = load_demo()
        cls.model = cls.demo.build_model(DOCS_OPS)
        cls.html = cls.demo.render_html(cls.model)

    def _start(self):
        server, token = self.demo.create_server(self.html)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server, token

    def test_binds_loopback_only(self):
        server, _ = self.demo.create_server(self.html)
        try:
            self.assertEqual(server.server_address[0], "127.0.0.1")
        finally:
            server.server_close()

    def test_token_is_random_and_not_guessable_path(self):
        t1 = self.demo.new_token()
        t2 = self.demo.new_token()
        self.assertNotEqual(t1, t2)
        self.assertGreaterEqual(len(t1), 16)
        srv_a, tok_a = self.demo.create_server(self.html)
        srv_b, tok_b = self.demo.create_server(self.html)
        try:
            self.assertNotEqual(tok_a, tok_b)
        finally:
            srv_a.server_close()
            srv_b.server_close()

    def test_token_path_serves_page_other_paths_404(self):
        server, token = self._start()
        host, port = server.server_address[0], server.server_address[1]
        status, body = local_request(host, port, "GET", f"/{token}/")
        self.assertEqual(status, 200)
        self.assertIn(ANNOTATION, body)
        self.assertIn(f"数据截止日期：{self.model['cutoff_date']}", body)
        wrong_token = ("A" if token[0] != "A" else "B") + token[1:]
        for path in ("/", "/index.html", f"/{wrong_token}/", "/robots.txt"):
            status, body = local_request(host, port, "GET", path)
            self.assertEqual(status, 404, path)
            self.assertNotIn(ANNOTATION, body)

    def test_no_post_write_path(self):
        server, token = self._start()
        host, port = server.server_address[0], server.server_address[1]
        status, body = local_request(host, port, "POST", f"/{token}/")
        self.assertIn(status, (405, 501))
        self.assertNotIn(ANNOTATION, body)

    def test_selfcheck_exit_zero(self):
        proc = run_script(DEMO_PATH, "--selfcheck")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("OK selfcheck", proc.stdout)
        self.assertIn("loopback=127.0.0.1", proc.stdout)
        self.assertIn(f"数据截止={self.model['cutoff_date']}", proc.stdout)
        self.assertIn("门禁6=INCOMPLETE(12/24)", proc.stdout)
        self.assertIn("门禁7=INCOMPLETE(19/30)", proc.stdout)
        self.assertIn("断档=0", proc.stdout)

    def test_failure_is_nonzero(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = run_script(DEMO_PATH, "--selfcheck", "--dir", tmp)
            self.assertNotEqual(proc.returncode, 0)
            self.assertNotIn("OK selfcheck", proc.stdout)
            proc = run_script(DEMO_PATH, "--snapshot", "--dir", tmp)
            self.assertNotEqual(proc.returncode, 0)
            self.assertEqual(proc.stdout.strip(), "")

    def test_missing_production_gate_is_nonzero(self):
        with tempfile.TemporaryDirectory() as tmp:
            for path in DOCS_OPS.glob("slo-weekly-*.json"):
                shutil.copy(path, Path(tmp) / path.name)
            for path in DOCS_OPS.glob("live-concurrency-*.json"):
                shutil.copy(path, Path(tmp) / path.name)
            proc = run_script(DEMO_PATH, "--snapshot", "--dir", tmp)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("production-gate.md", proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
