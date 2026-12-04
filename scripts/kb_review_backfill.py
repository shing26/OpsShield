#!/usr/bin/env python3
"""K0 知识库审查日期基线回填：给 Markdown front matter 补 `reviewed_at`。

为什么需要这份脚本
------------------
K2 的时效降权（`CitationFreshness` / `opspilot.citation.stale-after-days`）要有输入才
判得出 fresh / stale / unknown。回填前 74 篇 Markdown 的 `reviewed_at` 全为 `null`，
459 条主 chunk 全部落在 `unknown`，降权因子对所有结果恒等，live A/B 无法判定。
本脚本只补这份**基线数据**，不改检索代码、不改阈值。

取值来源（优先级从高到低，逐文件；契约 `plans/kb-review-backfill-accept.md` §1）
--------------------------------------------------------------------------
1. front matter 已有 `reviewed_at` → 保留原值，**不覆盖**；
2. front matter 有 `date` → 取该 `date`（postmortem 是事故日期，runbook 是发布日）；
3. 以上都没有 → 该文件最后一次内容提交的作者日期
   （`git log -1 --format=%ad --date=short <baseline> -- <path>`，基线 `cbcb98b`）。

语义边界（契约 §2，**必须原样保留**）
----------------------------------
回填值是**可解释的时效基线**，不是人工复审签字：事故日期、发布日、最后修改日都只说
「这份内容在这一天定稿」，不构成「有人在这一天复核过」的证据。ADR-0053 记录该边界；
任何真实人工复审都应直接覆盖该文件的 `reviewed_at`，不需要迁移或回填。

OpenAPI 例外（契约 §4）
--------------------
`corpus/openapi/*.json` 没有 front matter，也没有可解释的审查日期。本脚本只扫 `.md`，
25 条 `api_endpoint` chunk 保持 `reviewed_at = null`，继续走 `unknown`——宁可显式未知，
不编日期，也不按文件 mtime 填值。

用法
----
    python scripts/kb_review_backfill.py --check            # 只读：复算覆盖率与分布
    python scripts/kb_review_backfill.py --check --as-of 2026-11-30   # 按契约口径复算
    python scripts/kb_review_backfill.py                    # 回填（幂等）
    python scripts/kb_review_backfill.py --as-of 2026-11-30 # 指定参考日期校验未来值

`--check` 不写任何文件；`--as-of` 只影响「分布」与「未来日期」判据，默认取 **UTC** 当日——
本机凌晨时段（东八区 08:00 前）会仍落在前一天，要「当日」口径必须显式传 `--as-of YYYY-MM-DD`。
回填只改 front matter 的 `reviewed_at` 一行，正文一个字节都不动；连续执行两次，第二次
不产生任何改动（规则 1 命中）。
"""
from __future__ import annotations

import argparse
import collections
import re
import subprocess
import sys
from datetime import date, datetime, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
OFFLINE = REPO / "offline"
# 主 chunk 459（markdown_section 434 + api_endpoint 25）、dba 43。
CORPUS_ROOTS = (OFFLINE / "corpus", OFFLINE / "domains" / "dba" / "corpus")
# 契约 §1 的规则 3 基线：取「最后一次内容提交日期」时锚定在这个 commit，
# 这样回填提交本身不会把值往后推，脚本可在任意分支幂等复算。
BASELINE_COMMIT = "cbcb98b"
# 与 `src/main/resources/application.yml` 的 `opspilot.citation.stale-after-days` 默认值一致。
DEFAULT_STALE_AFTER_DAYS = 180

_FRONT_MATTER_RE = re.compile(r"\A---[ \t]*\r?\n(.*?)\r?\n---[ \t]*\r?\n", re.DOTALL)
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_DOC_ID_RE = re.compile(r"([a-z]+-\d+)")


def _utc_today() -> date:
    """与线上 `CitationFreshness` 的 UTC 日界口径保持一致（见 ADR-0039）。"""
    return datetime.now(timezone.utc).date()


def _parse_meta(block: str) -> dict[str, str]:
    """与 `offline/chunkers/markdown_tree_chunker.py` 同形的极简 front matter 解析。"""
    meta: dict[str, str] = {}
    for line in block.splitlines():
        if ":" not in line or line.lstrip().startswith("#"):
            continue
        key, _, val = line.partition(":")
        meta[key.strip()] = val.strip()
    return meta


def _split_front_matter(raw: str) -> tuple[str | None, str, str]:
    """返回 (front matter 内文, 结束分隔符后的正文, 换行符)；无 front matter 时首项为 None。"""
    m = _FRONT_MATTER_RE.match(raw)
    if not m:
        return None, raw, "\n"
    block = m.group(1)
    newline = "\r\n" if "\r\n" in raw[: m.end()] else "\n"
    return block, raw[m.end():], newline


def _doc_id(path: Path) -> str:
    m = _DOC_ID_RE.match(path.stem)
    return m.group(1) if m else path.stem


def _git_last_commit_date(path: Path) -> str:
    """规则 3：以 `BASELINE_COMMIT` 为基线取最后一次内容提交的作者日期（YYYY-MM-DD）。"""
    rel = path.relative_to(REPO).as_posix()
    try:
        out = subprocess.check_output(
            ["git", "-C", str(REPO), "log", "-1", "--format=%ad", "--date=short",
             BASELINE_COMMIT, "--", rel],
            text=True, stderr=subprocess.PIPE,
        ).strip()
    except (OSError, subprocess.CalledProcessError) as exc:
        detail = getattr(exc, "stderr", "") or str(exc)
        raise SystemExit(f"FAIL 取 git 日期失败：{rel}（基线 {BASELINE_COMMIT}）：{detail.strip()}")
    if not out:
        raise SystemExit(f"FAIL 文件在基线 {BASELINE_COMMIT} 上无提交记录：{rel}")
    return out


def _validate_date(value: str, *, where: str, as_of: date) -> str:
    """严格 `YYYY-MM-DD`；未来日期即失败（契约 §2：回填值不得晚于参考日）。"""
    if not _DATE_RE.match(value):
        raise SystemExit(f"FAIL {where}: 日期格式必须是 YYYY-MM-DD，实际为 {value!r}")
    try:
        parsed = date.fromisoformat(value)
    except ValueError as exc:
        raise SystemExit(f"FAIL {where}: 不是有效日期 {value!r}（{exc}）")
    if parsed > as_of:
        raise SystemExit(f"FAIL {where}: 未来日期 {value} 晚于参考日 {as_of.isoformat()}")
    return value


def _iter_markdown() -> list[Path]:
    files: list[Path] = []
    for root in CORPUS_ROOTS:
        if not root.is_dir():
            continue
        files.extend(
            p for p in root.rglob("*.md")
            if p.is_file() and not any(part.startswith(".") for part in p.relative_to(root).parts)
        )
    return sorted(files, key=lambda p: p.as_posix())


def _plan(files: list[Path], as_of: date) -> list[dict]:
    """逐文件算出目标值（不写盘）。规则：已有 > `date` > 基线 commit 的最后提交日。

    每个条目同时记录 `source`：目标值与 `date` 相等记 `date`，与基线 commit 的最后
    提交日相等记 `git`，否则记 `existing`。这样**回填后**复算仍能还原取值来源，
    Verifier 不必先 revert 才能核对 42/32 的分布。
    """
    plan: list[dict] = []
    for path in files:
        with path.open(encoding="utf-8", newline="") as fh:
            raw = fh.read()
        block, body, newline = _split_front_matter(raw)
        if block is None:
            raise SystemExit(f"FAIL {path.relative_to(REPO)}: 缺少 front matter，拒绝猜测")
        meta = _parse_meta(block)
        existing = meta.get("reviewed_at", "").strip()
        date_val = meta.get("date", "").strip()
        git_value: str | None = None
        if existing:
            value = _validate_date(existing, where=f"{path.relative_to(REPO)} reviewed_at", as_of=as_of)
            rule = 1
        elif date_val:
            value = _validate_date(date_val, where=f"{path.relative_to(REPO)} date", as_of=as_of)
            rule = 2
        else:
            git_value = _validate_date(
                _git_last_commit_date(path), where=f"{path.relative_to(REPO)} git", as_of=as_of)
            value = git_value
            rule = 3
        if date_val and value == date_val:
            source = "date"
        else:
            if git_value is None:
                git_value = _validate_date(
                    _git_last_commit_date(path), where=f"{path.relative_to(REPO)} git", as_of=as_of)
            source = "git" if value == git_value else "existing"
        plan.append({"path": path, "doc_id": _doc_id(path), "value": value, "rule": rule,
                     "source": source, "raw": raw, "block": block, "body": body,
                     "newline": newline, "has_date": bool(date_val), "existing": existing})
    return plan


def _render(entry: dict) -> str:
    """在 front matter 内插入/替换 `reviewed_at`，正文原样拼回（不碰一个字节）。"""
    if entry["existing"]:
        # 规则 1：已有值一字不改（连行内空白/写法都不动）。
        return entry["raw"]
    block = entry["block"]
    newline = entry["newline"]
    line = f"reviewed_at: {entry['value']}"
    lines = block.splitlines()
    insert_at = len(lines)
    for i, ln in enumerate(lines):
        if ln.split(":", 1)[0].strip() == "date":
            insert_at = i + 1
            break
    lines.insert(insert_at, line)
    rebuilt = f"---{newline}{newline.join(lines)}{newline}---{newline}"
    return rebuilt + entry["body"]


def _distribution(plan: list[dict], *, stale_after_days: int, as_of: date) -> dict:
    """用官方 chunker 现建 chunks，再按文档套上目标 `reviewed_at` 复算分布。"""
    sys.path.insert(0, str(OFFLINE / "chunkers"))
    import build_chunks  # noqa: E402  # 官方构建器，避免另写一套切分

    by_doc = {e["doc_id"]: e["value"] for e in plan}
    out = {}
    for root in CORPUS_ROOTS:
        chunks = build_chunks.build(root)
        counter: collections.Counter = collections.Counter()
        unknown_types: collections.Counter = collections.Counter()
        stale_chunks: collections.Counter = collections.Counter()
        fresh_docs, stale_docs = set(), set()
        for c in chunks:
            value = by_doc.get(c["doc_id"])
            if value is None:
                counter["unknown"] += 1
                unknown_types[c["type"]] += 1
                continue
            days = (as_of - date.fromisoformat(value)).days
            if days < 0:
                counter["unknown"] += 1
                unknown_types[c["type"]] += 1
            elif days <= stale_after_days:
                counter["fresh"] += 1
                fresh_docs.add(c["doc_id"])
            else:
                counter["stale"] += 1
                stale_docs.add(c["doc_id"])
                stale_chunks[c["doc_id"]] += 1
        non_null = sum(1 for c in chunks if by_doc.get(c["doc_id"]))
        values = sorted({by_doc[c["doc_id"]] for c in chunks if by_doc.get(c["doc_id"])})
        out[root] = {
            "chunks": len(chunks),
            "non_null": non_null,
            "by_type": dict(collections.Counter(c["type"] for c in chunks)),
            "distribution": dict(counter),
            "unknown_types": dict(unknown_types),
            "fresh_docs": len(fresh_docs),
            "stale_docs": sorted(stale_docs),
            "stale_chunks": dict(sorted(stale_chunks.items())),
            "unique_dates": {"count": len(values), "min": values[0] if values else None,
                             "max": values[-1] if values else None},
        }
    return out


def _print_report(plan: list[dict], dist: dict, *, as_of: date, stale_after_days: int,
                  wrote: int, check: bool) -> None:
    rules = collections.Counter(e["rule"] for e in plan)
    sources = collections.Counter(e["source"] for e in plan)
    unique = sorted({e["value"] for e in plan})
    print(f"参考日期 as-of={as_of.isoformat()}，stale-after-days={stale_after_days}")
    print(f"Markdown 文件：{len(plan)} 篇；本次取值规则 1/2/3 = "
          f"{rules.get(1, 0)}/{rules.get(2, 0)}/{rules.get(3, 0)}")
    print(f"取值来源（回填后可复算）：date={sources.get('date', 0)} "
          f"git={sources.get('git', 0)} existing={sources.get('existing', 0)}")
    print(f"唯一日期：{len(unique)} 个，范围 {unique[0]}～{unique[-1]}")
    if wrote:
        print(f"已写入 {wrote} 个文件")
    elif check:
        print("未写文件（--check 只读）")
    else:
        print("无待写文件（已是最新）")
    for root, d in dist.items():
        rel = root.relative_to(REPO).as_posix()
        dis = d["distribution"]
        print(f"[{rel}] chunks={d['chunks']} reviewed_at 非空={d['non_null']} "
              f"by_type={d['by_type']}")
        print(f"  分布：fresh={dis.get('fresh', 0)} stale={dis.get('stale', 0)} "
              f"unknown={dis.get('unknown', 0)}")
        ud = d["unique_dates"]
        print(f"  唯一日期：{ud['count']} 个，范围 {ud['min']}～{ud['max']}")
        if d["unknown_types"]:
            print(f"  unknown 类型：{d['unknown_types']}")
        if d["stale_chunks"]:
            total = sum(d["stale_chunks"].values())
            print(f"  stale={len(d['stale_docs'])} 篇 / {total} chunks："
                  f"{d['stale_docs']} → {d['stale_chunks']}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="K0 知识库审查日期基线回填（只改 front matter 的 reviewed_at）")
    ap.add_argument("--check", action="store_true", help="只读：复算覆盖率与分布，不写文件")
    ap.add_argument("--as-of", default=None,
                    help="参考日期 YYYY-MM-DD（默认 UTC 当日；要本机「当日」口径必须显式传入）")
    ap.add_argument("--stale-after-days", type=int, default=DEFAULT_STALE_AFTER_DAYS,
                    help=f"时效阈值（默认 {DEFAULT_STALE_AFTER_DAYS}，与 application.yml 一致）")
    args = ap.parse_args(argv)

    if args.stale_after_days < 0:
        raise SystemExit("FAIL --stale-after-days 不能为负")
    if args.as_of:
        try:
            as_of = date.fromisoformat(args.as_of)
        except ValueError as exc:
            raise SystemExit(f"FAIL --as-of 不是有效日期 {args.as_of!r}（{exc}）")
    else:
        as_of = _utc_today()

    files = _iter_markdown()
    plan = _plan(files, as_of)

    wrote = 0
    if not args.check:
        for entry in plan:
            new_raw = _render(entry)
            if new_raw != entry["raw"]:
                with entry["path"].open("w", encoding="utf-8", newline="") as fh:
                    fh.write(new_raw)
                wrote += 1

    dist = _distribution(plan, stale_after_days=args.stale_after_days, as_of=as_of)
    _print_report(plan, dist, as_of=as_of, stale_after_days=args.stale_after_days,
                  wrote=wrote, check=args.check)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
