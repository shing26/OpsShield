from __future__ import annotations

import importlib
import json
import threading
import urllib.error
import urllib.request

REPO_ROOT = __import__("pathlib").Path(__file__).resolve().parents[2]
import sys

sys.path.insert(0, str(REPO_ROOT / "offline"))

server_mod = importlib.import_module("rerank.server")
models = importlib.import_module("rerank.models")


def _start(scorer):
    server = server_mod.build_server(
        "127.0.0.1", 0, scorer, model_name="fake-bge", loaded=lambda: True
    )
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def test_rerank_protocol_returns_scores_in_input_order():
    server, base = _start(lambda q, docs: [0.25, 0.75][:len(docs)])
    try:
        req = urllib.request.Request(
            base + "/rerank",
            data=json.dumps({"query": "q", "documents": ["a", "b"]}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            body = json.load(resp)
        assert body["scores"] == [0.25, 0.75]
    finally:
        server.shutdown()
        server.server_close()


def test_invalid_request_is_400_and_model_unavailable_is_503():
    server, base = _start(lambda q, docs: [0.1] * len(docs))
    try:
        req = urllib.request.Request(
            base + "/rerank",
            data=json.dumps({"query": "", "documents": ["a"]}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            urllib.request.urlopen(req, timeout=5)
            raise AssertionError("空 query 必须 400")
        except urllib.error.HTTPError as exc:
            assert exc.code == 400
            assert json.load(exc)["error"] == "invalid_request"
    finally:
        server.shutdown()
        server.server_close()

    def unavailable(query, docs):
        raise models.ModelUnavailable("weights missing")

    server, base = _start(unavailable)
    try:
        req = urllib.request.Request(
            base + "/rerank",
            data=json.dumps({"query": "q", "documents": ["a"]}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            urllib.request.urlopen(req, timeout=5)
            raise AssertionError("模型不可用必须 503")
        except urllib.error.HTTPError as exc:
            assert exc.code == 503
            assert json.load(exc)["error"] == "model_unavailable"
    finally:
        server.shutdown()
        server.server_close()
