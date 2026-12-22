"""OS-RERANK-1 可选 BGE sidecar。

协议：
  GET  /healthz -> {"status":"ok","model":...,"loaded":bool}
  POST /rerank  {"query":str,"documents":[str,...]}
             -> {"model":...,"scores":[float,...]}（与 documents 等长、同下标）

默认仅监听 127.0.0.1。模型懒加载；缺依赖/权重返回 503 model_unavailable，不伪装成功。
"""
from __future__ import annotations

import argparse
import json
import math
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    from .models import BgeReranker, ModelUnavailable
except ImportError:  # direct script execution
    from models import BgeReranker, ModelUnavailable


MAX_BODY_BYTES = 4 * 1024 * 1024


class RerankServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, scorer, *, model_name: str, loaded=lambda: True):
        super().__init__(address, RerankHandler)
        self.scorer = scorer
        self.model_name = model_name
        self.loaded = loaded


class RerankHandler(BaseHTTPRequestHandler):
    server: RerankServer

    def _json(self, status: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/healthz":
            self._json(404, {"error": "not_found"})
            return
        self._json(200, {
            "status": "ok",
            "model": self.server.model_name,
            "loaded": bool(self.server.loaded()),
        })

    def do_POST(self):
        if self.path != "/rerank":
            self._json(404, {"error": "not_found"})
            return
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0 or length > MAX_BODY_BYTES:
            self._json(400, {"error": "invalid_body_size"})
            return
        try:
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            query = body.get("query")
            documents = body.get("documents")
            if not isinstance(query, str) or not query.strip():
                raise ValueError("query 必须是非空字符串")
            if not isinstance(documents, list) or any(not isinstance(d, str) for d in documents):
                raise ValueError("documents 必须是字符串数组")
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            self._json(400, {"error": "invalid_request", "detail": str(exc)})
            return
        try:
            scores = list(self.server.scorer(query, documents))
            if len(scores) != len(documents):
                raise ModelUnavailable(
                    f"scorer 返回 {len(scores)} 个分数，期望 {len(documents)} 个"
                )
            if any(not isinstance(s, (int, float)) or not math.isfinite(float(s)) for s in scores):
                raise ModelUnavailable("scorer 返回了非法分数")
        except ModelUnavailable as exc:
            self._json(503, {"error": "model_unavailable", "detail": str(exc)})
            return
        except Exception as exc:
            self._json(500, {"error": "rerank_failed", "detail": str(exc)})
            return
        self._json(200, {
            "model": self.server.model_name,
            "scores": [float(s) for s in scores],
        })

    def log_message(self, fmt, *args):
        # 保持 sidecar 输出安静；异常由客户端状态码和 metrics 暴露。
        return


def build_server(
    host: str,
    port: int,
    scorer,
    *,
    model_name: str,
    loaded=lambda: True,
) -> RerankServer:
    return RerankServer((host, port), scorer, model_name=model_name, loaded=loaded)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="OpsPilot 可选 BGE reranker sidecar")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8077)
    parser.add_argument("--model", default="BAAI/bge-reranker-base")
    parser.add_argument("--cache-dir", default=None)
    parser.add_argument("--device", default=None)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--allow-remote", action="store_true")
    args = parser.parse_args(argv)

    if args.host not in {"127.0.0.1", "localhost", "::1"} and not args.allow_remote:
        parser.error("非环回监听必须显式传 --allow-remote")

    reranker = BgeReranker(
        args.model,
        cache_dir=args.cache_dir,
        device=args.device,
        batch_size=args.batch_size,
    )
    load_lock = threading.Lock()

    def score(query: str, documents: list[str]) -> list[float]:
        if not documents:
            return []
        with load_lock:
            reranker._load()
        return reranker.score_query(query, documents)

    server = build_server(
        args.host, args.port, score,
        model_name=args.model,
        loaded=lambda: reranker.loaded,
    )
    print(
        f"OS-RERANK-1 BGE sidecar listening on http://{args.host}:{args.port} "
        f"model={args.model} cache={args.cache_dir or 'HF_HOME/default'}",
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
