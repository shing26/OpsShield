#!/usr/bin/env bash
# OS-RERANK-1 一键复跑：459 chunks / 68 golden，三档质量 + 单查询/并发延迟 + 离线门禁。
# 模型权重只落 HF_HOME（默认仓库外缓存），不进仓库；缺依赖/权重会非零退出且不写伪造报告。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PYTHON="${PYTHON:-python3}"
if ! command -v "$PYTHON" >/dev/null 2>&1; then PYTHON=python; fi

exec "$PYTHON" "$ROOT/offline/eval/rerank_fusion.py" "$@"
