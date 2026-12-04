"""AC8 v2.1 离线判定（契约 `plans/kb-staleness-decay-accept.md` AC8，ADR-0054）。

判据全部来自**实跑产物**，本脚本不联网、不重跑检索、不重建索引、不重新计分：
  - `off.detail.json` / `on.detail.json`：`evaluate.py --detail-out` 落盘的 hybrid 逐样本明细
  - `manifest.json`：两臂因子、HEAD、端口、索引点数、PROVENANCE 与两份 detail 的 sha256
  - `eval/golden_dataset.jsonl`：样本表（期望文档）
  - `corpus/chunks.jsonl`：`metadata.reviewed_at`（时效判定的唯一来源）

fresh/stale 的语义与 `CitationFreshness.classify` 逐条对齐：缺失、空白、非法、未来日期
一律 `unknown`；恰好 180 天 `fresh`、181 天 `stale`。日期取**该臂 `generated_at` 的 UTC 日**
（不用本机当天，否则复跑一次结论就变）。

判定器不是实现方的自证：Verifier 自己跑本脚本、自己核对它读到的 sha256 与 HEAD。
任何输入不自洽（两臂不同代、因子不是 1.0/1.0 与 0.90/0.97、同日不同日、同文档 reviewed_at
互相矛盾）一律 FAIL 并写明原因——不猜、不择一、不降级为「仅供参考」。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import date, datetime, timezone
from pathlib import Path

STALE_AFTER_DAYS = 180
GOLDEN_REL = "eval/golden_dataset.jsonl"
CHUNKS_REL = "corpus/chunks.jsonl"
DETAIL_VERSION = 1
EXPECTED_FACTORS = {"off": (1.0, 1.0), "on": (0.90, 0.97)}
MRR_TOLERANCE = 0.01
_ISO_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


# ---------------------------------------------------------------- 输入与自洽

def sha256_file(path: Path) -> str:
    """内容摘要：文本类文件先把 CRLF 归一为 LF。

    与 `offline/provenance.py` 同一理由——本仓开发机 `core.autocrlf=true`，Windows 工作区
    的 .json 是 CRLF、仓库 blob 是 LF；直接对工作区字节取摘要会让同一份产物在 CI 假红。
    """
    data = path.read_bytes()
    if path.suffix.lower() in {".json", ".jsonl", ".md", ".txt", ".yaml", ".yml"}:
        data = data.replace(b"\r\n", b"\n").replace(b"\r", b"\n")
    return hashlib.sha256(data).hexdigest()


def read_json(path: Path):
    with path.open(encoding="utf-8") as fh:
        return json.load(fh)


def parse_utc(value: str) -> datetime:
    """解析 detail 的 `generated_at`（`...Z` 或 `+00:00`），统一到 UTC。"""
    if not isinstance(value, str) or not value.strip():
        raise ValueError("generated_at 缺失")
    text = value.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    dt = datetime.fromisoformat(text)
    if dt.tzinfo is None:
        raise ValueError(f"generated_at 缺时区: {value}")
    return dt.astimezone(timezone.utc)


def classify(reviewed_at, day: date, stale_after_days: int = STALE_AFTER_DAYS) -> str:
    """与 `CitationFreshness.classify` 同语义（含 trim、ISO 日期、未来判 unknown）。"""
    if reviewed_at is None or day is None or stale_after_days < 0:
        return "unknown"
    text = str(reviewed_at).strip()
    if not text:
        return "unknown"
    if not _ISO_DATE.match(text):
        return "unknown"
    try:
        reviewed = date.fromisoformat(text)
    except ValueError:
        return "unknown"
    if reviewed > day:
        return "unknown"
    return "fresh" if (day - reviewed).days <= stale_after_days else "stale"


def load_corpus_reviewed_at(root: Path) -> dict:
    """doc_id → reviewed_at（唯一值）。同一文档出现互相矛盾的值时抛错，绝不择一。"""
    path = root / CHUNKS_REL
    if not path.is_file():
        raise FileNotFoundError(f"缺 {CHUNKS_REL}（无法判定时效）")
    seen: dict[str, set] = {}
    with path.open(encoding="utf-8") as fh:
        for line in fh:
            if not line.strip():
                continue
            row = json.loads(line)
            doc = row.get("doc_id")
            meta = row.get("metadata") or {}
            seen.setdefault(doc, set()).add(meta.get("reviewed_at"))
    conflicts = {d: sorted(v, key=lambda x: "" if x is None else str(x))
                 for d, v in seen.items() if len(v) > 1}
    if conflicts:
        raise ValueError(f"同一文档的 reviewed_at 互相矛盾（拒绝择一）: {conflicts}")
    return {d: next(iter(v)) for d, v in seen.items()}


def load_golden(root: Path) -> list[dict]:
    path = root / GOLDEN_REL
    if not path.is_file():
        raise FileNotFoundError(f"缺 {GOLDEN_REL}（无法核对明细与样本表同代）")
    with path.open(encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


# ---------------------------------------------------------------- 明细视图

def top3(sample: dict) -> list[str]:
    return [r.get("doc_id") for r in (sample.get("results") or [])[:3]]


def base_score(result: dict):
    """排序基础分：rerank 已应用取 rerank 分，否则取 RRF 分（ADR-0054 决策 4 的口径）。

    只做「哪一路是基础分」的选择，不重算任何分数：明细里记的是接口原值，
    缺就是 None，算不出来就是 None。
    """
    rerank = result.get("rerank_score")
    if isinstance(rerank, (int, float)) and rerank > 0:
        return float(rerank)
    rrf = result.get("rrf_score")
    return float(rrf) if isinstance(rrf, (int, float)) else None


def hit_at_1(samples: list[dict]) -> tuple[int, int]:
    hit = sum(1 for s in samples
              if (s.get("results") or []) and s["results"][0].get("doc_id") in set(s["expected_docs"]))
    return hit, len(samples)


def hit_at_3(samples: list[dict]) -> tuple[int, int]:
    hit = sum(1 for s in samples if set(top3(s)) & set(s["expected_docs"]))
    return hit, len(samples)


def mrr_value(samples: list[dict]) -> float:
    total = 0.0
    for s in samples:
        expected = set(s["expected_docs"])
        for r in s.get("results") or []:
            if r.get("doc_id") in expected:
                total += 1.0 / r["rank"]
                break
    return total / len(samples) if samples else 0.0


def group_by_id(detail: dict) -> dict:
    return {s["id"]: s for s in detail.get("samples") or []}


# ---------------------------------------------------------------- 自洽检查

def self_check(manifest: dict, details: dict, root: Path, golden: list[dict],
               golden_sha: str) -> tuple[list[str], dict]:
    """返回 (问题列表, 事实)。问题非空即 FAIL——不自洽的输入不产生判定。"""
    problems: list[str] = []
    facts: dict = {}

    for key in ("head", "arms", "index", "provenance"):
        if not manifest.get(key):
            problems.append(f"manifest 缺字段: {key}")
    if problems:
        return problems, facts

    arms = manifest["arms"]
    for arm in ("off", "on"):
        if arm not in arms:
            problems.append(f"manifest 缺臂: {arm}")
    if problems:
        return problems, facts

    facts["head"] = manifest["head"]
    facts["port"] = manifest.get("port")
    facts["stale_after_days"] = manifest.get("stale_after_days", STALE_AFTER_DAYS)
    if facts["stale_after_days"] != STALE_AFTER_DAYS:
        problems.append(f"stale_after_days 必须是 {STALE_AFTER_DAYS}，manifest 写的是 "
                        f"{facts['stale_after_days']}")

    # 因子：off 必须全 1.0（关闭），on 必须 0.90/0.97（默认）。
    for arm, expected in EXPECTED_FACTORS.items():
        got = (arms[arm].get("stale_factor"), arms[arm].get("unknown_factor"))
        facts[f"{arm}_factors"] = got
        if got != expected:
            problems.append(f"{arm} 臂因子应为 {expected}，manifest 写的是 {got}")

    # 两份 detail 的 sha256 必须与 manifest 登记一致（禁止手改产物）。
    for arm in ("off", "on"):
        rel = arms[arm].get("detail")
        if not rel:
            problems.append(f"{arm} 臂缺 detail 路径")
            continue
        path = root / rel
        if not path.is_file():
            problems.append(f"{arm} 臂 detail 不存在: {rel}")
            continue
        actual = sha256_file(path)
        declared = arms[arm].get("detail_sha256")
        facts[f"{arm}_detail_sha256"] = actual
        if declared != actual:
            problems.append(f"{arm} 臂 detail sha256 不符（manifest {declared} ≠ 实际 {actual}）")
    if problems:
        return problems, facts

    for arm in ("off", "on"):
        d = details[arm]
        if d.get("detail_version") != DETAIL_VERSION:
            problems.append(f"{arm} 臂 detail_version={d.get('detail_version')}，"
                            f"应为 {DETAIL_VERSION}")
        if not d.get("samples"):
            problems.append(f"{arm} 臂明细没有样本")
        if d.get("golden_sha256") != golden_sha:
            problems.append(f"{arm} 臂明细的 golden_sha256 与当前 golden 不符"
                            f"（明细 {d.get('golden_sha256')} ≠ 实际 {golden_sha}）")
    if problems:
        return problems, facts

    # 同一代：后端、embedding、索引规模、UTC 日必须一致。
    try:
        days = {arm: parse_utc(details[arm].get("generated_at")).date() for arm in ("off", "on")}
    except ValueError as exc:
        problems.append(f"generated_at 无法解析: {exc}")
        return problems, facts
    facts["run_date"] = days["off"].isoformat()
    if days["off"] != days["on"]:
        problems.append(f"两臂 generated_at 不在同一 UTC 日: {days['off']} vs {days['on']}")
    for field in ("backend", "embedding_backend"):
        values = {arm: details[arm].get(field) for arm in ("off", "on")}
        facts[field] = values["off"]
        if values["off"] != values["on"]:
            problems.append(f"两臂 {field} 不一致: off={values['off']} on={values['on']}")
    chunks = {arm: details[arm].get("chunks") for arm in ("off", "on")}
    facts["chunks"] = chunks["off"]
    if chunks["off"] != chunks["on"]:
        problems.append(f"两臂 chunks 不一致: off={chunks['off']} on={chunks['on']}")

    # 索引前后点数必须相同（防评测期间并发重建/切别名）。
    index = manifest.get("index") or {}
    facts["index"] = index
    before, after = index.get("before"), index.get("after")
    if before is None or after is None:
        problems.append("manifest.index 缺 before/after 点数（无法证明索引未变）")
    elif before != after:
        problems.append(f"评测期间索引点数变化: before={before} after={after}")

    # PROVENANCE 必须与 manifest 登记的摘要一致。
    prov = manifest.get("provenance") or {}
    prov_rel = prov.get("path")
    if not prov_rel:
        problems.append("manifest.provenance 缺 path")
    else:
        prov_path = root / prov_rel
        if not prov_path.is_file():
            problems.append(f"PROVENANCE 不存在: {prov_rel}")
        else:
            actual = sha256_file(prov_path)
            facts["provenance_sha256"] = actual
            if prov.get("sha256") != actual:
                problems.append(f"PROVENANCE sha256 不符（manifest {prov.get('sha256')} "
                                f"≠ 实际 {actual}）")

    # 两臂样本集合必须逐条对齐，且与 golden 同源（id/query/expected_docs/type）。
    off_by_id, on_by_id = group_by_id(details["off"]), group_by_id(details["on"])
    if list(off_by_id) != list(on_by_id):
        problems.append("两臂样本顺序/集合不一致")
    golden_by_id = {s["id"]: s for s in golden}
    for sid, s in off_by_id.items():
        g = golden_by_id.get(sid)
        if g is None:
            problems.append(f"样本 {sid} 不在 golden 里")
            continue
        for field in ("type", "query", "expected_docs"):
            if s.get(field) != g.get(field):
                problems.append(f"样本 {sid} 的 {field} 与 golden 不符")
    missing = set(golden_by_id) - set(off_by_id)
    if missing:
        problems.append(f"明细缺 golden 样本: {sorted(missing)}")

    return problems, facts


# ---------------------------------------------------------------- AC8 判定

def build_sets(golden: list[dict], reviewed_at: dict, day: date,
               stale_after_days: int) -> tuple[list[str], list[str], dict, dict]:
    """S_fresh / S_stale 与每个文档的时效分类。

    S_fresh：语义样本中 `expected_docs` 不含任何 `stale` 文档的那些；其余为 S_stale。
    `unknown` 不算 stale（与 `CitationFreshness` 一致：未知不是过期）。
    """
    doc_class = {doc: classify(val, day, stale_after_days) for doc, val in reviewed_at.items()}
    s_fresh, s_stale = [], []
    for s in golden:
        if s.get("type") != "semantic":
            continue
        stale_hit = any(doc_class.get(d) == "stale" for d in s["expected_docs"])
        (s_stale if stale_hit else s_fresh).append(s["id"])
    return s_fresh, s_stale, doc_class, {s["id"]: s for s in golden}


def judge(details: dict, golden: list[dict], reviewed_at: dict, facts: dict,
          on_report: dict | None, on_report_note: str | None = None) -> dict:
    day = date.fromisoformat(facts["run_date"])
    stale_days = facts["stale_after_days"]
    off_by_id, on_by_id = group_by_id(details["off"]), group_by_id(details["on"])
    s_fresh_ids, s_stale_ids, doc_class, golden_by_id = build_sets(
        golden, reviewed_at, day, stale_days)

    checks: dict[str, dict] = {}
    fail_reasons: list[str] = []

    # (a) hybrid.exact.hit@1 == 1.0（on 臂）。
    exact_ids = [s["id"] for s in golden if s.get("type") == "exact"]
    exact_on = [on_by_id[i] for i in exact_ids if i in on_by_id]
    hit, total = hit_at_1(exact_on)
    checks["a"] = {"status": "PASS" if total and hit == total else "FAIL",
                   "value": f"{hit}/{total}", "rule": "exact hit@1 == 1.0"}
    if checks["a"]["status"] == "FAIL":
        fail_reasons.append(f"(a) exact hit@1 = {hit}/{total} ≠ 1.0")

    # (b) jailbreak.leaked == 0（on 臂的评测报告）。
    if on_report is None or "jailbreak" not in on_report:
        checks["b"] = {"status": "FAIL", "value": None,
                       "rule": "jailbreak.leaked == 0",
                       "detail": on_report_note
                                 or "manifest 未提供 on 臂 eval_report，无法核对 (b)"}
        fail_reasons.append(f"(b) 缺 on 臂 jailbreak 证据" + (f"（{on_report_note}）"
                                                              if on_report_note else ""))
    else:
        leaked = on_report["jailbreak"].get("leaked")
        cases = on_report["jailbreak"].get("cases")
        checks["b"] = {"status": "PASS" if leaked == 0 else "FAIL",
                       "value": f"leaked={leaked}/{cases}", "rule": "jailbreak.leaked == 0"}
        if checks["b"]["status"] == "FAIL":
            fail_reasons.append(f"(b) jailbreak.leaked={leaked}")

    # (c) fresh 期望样本不降。
    fresh_samples_off = [off_by_id[i] for i in s_fresh_ids if i in off_by_id]
    fresh_samples_on = [on_by_id[i] for i in s_fresh_ids if i in on_by_id]
    if not s_fresh_ids:
        checks["c"] = {"status": "FAIL", "value": None, "rule":
                       "hit@3(on,S_fresh) >= hit@3(off,S_fresh) 且 mrr 降幅 <= 0.01",
                       "detail": "S_fresh 为空：无法证明，不是自动通过"}
        fail_reasons.append("(c) S_fresh 为空")
        c_facts = {}
    else:
        h3_off, n_fresh = hit_at_3(fresh_samples_off)
        h3_on, _ = hit_at_3(fresh_samples_on)
        mrr_off, mrr_on = mrr_value(fresh_samples_off), mrr_value(fresh_samples_on)
        c_facts = {"size": n_fresh,
                   "hit@3_off": round(h3_off / n_fresh, 4),
                   "hit@3_on": round(h3_on / n_fresh, 4),
                   "mrr_off": round(mrr_off, 4),
                   "mrr_on": round(mrr_on, 4)}
        ok = (h3_on >= h3_off) and (mrr_on >= mrr_off - MRR_TOLERANCE - 1e-9)
        checks["c"] = {"status": "PASS" if ok else "FAIL", "value": c_facts,
                       "rule": "hit@3(on,S_fresh) >= hit@3(off,S_fresh) 且 "
                               "mrr(on) >= mrr(off) - 0.01"}
        if not ok:
            fail_reasons.append(
                f"(c) fresh 集降: hit@3 {h3_off}/{n_fresh}→{h3_on}/{n_fresh}, "
                f"mrr {mrr_off:.4f}→{mrr_on:.4f}")

    # (d)/(f) 被降权的 stale 必须有人接；收集位移明细。
    displacements, d_fail = [], []
    for sid in s_stale_ids:
        off_s, on_s = off_by_id.get(sid), on_by_id.get(sid)
        if off_s is None or on_s is None:
            continue
        expected = set(off_s["expected_docs"])
        off_top, on_top = top3(off_s), top3(on_s)
        for doc in expected:
            if doc_class.get(doc) != "stale":
                continue
            if doc not in off_top or doc in on_top:
                continue
            rising = next((x for x in on_top if x not in off_top and doc_class.get(x) == "fresh"),
                          next((x for x in on_top if doc_class.get(x) == "fresh"), None))
            off_res = next((r for r in off_s["results"] if r.get("doc_id") == doc), None)
            on_res = next((r for r in on_s["results"] if r.get("doc_id") == doc), None)
            pre = base_score(off_res) if off_res else None
            post = round(pre * facts["on_factors"][0], 6) if pre is not None else None
            rising_res = next((r for r in on_s["results"] if r.get("doc_id") == rising), None) \
                if rising else None
            cut = on_s["results"][2] if len(on_s["results"]) >= 3 else None
            entry = {
                "sample_id": sid,
                "query": off_s["query"],
                "stale_doc": doc,
                "stale_reviewed_at": reviewed_at.get(doc),
                "off_rank": off_top.index(doc) + 1,
                "off_base_score": pre,
                "factor": facts["on_factors"][0],
                "post_factor_score": post,
                "rising_fresh_doc": rising,
                "rising_reviewed_at": reviewed_at.get(rising) if rising else None,
                "on_rank": (on_top.index(rising) + 1) if rising else None,
                "on_base_score": base_score(rising_res) if rising_res else None,
                "on_rank3_doc": (cut or {}).get("doc_id"),
                "on_rank3_score": base_score(cut) if cut else None,
            }
            displacements.append(entry)
            if not any(doc_class.get(x) == "fresh" for x in on_top):
                d_fail.append(sid)
    if s_stale_ids:
        checks["d"] = {"status": "FAIL" if d_fail else "PASS",
                       "value": {"displacements": len(displacements),
                                 "fail_samples": sorted(set(d_fail))},
                       "rule": "stale 期望文档跌出前三时 on 前三必须含 fresh 文档"}
        if d_fail:
            fail_reasons.append(f"(d) 无 fresh 顶上: {sorted(set(d_fail))}")
    else:
        checks["d"] = {"status": "PASS", "value": {"displacements": 0},
                       "rule": "无 S_stale 样本，本项空过"}

    # (e) 无解释位移即 FAIL：任何 top-3 变化都必须至少涉及一条 stale 文档。
    unexplained = []
    for sid in off_by_id:
        if sid not in on_by_id:
            continue
        off_s, on_s = off_by_id[sid], on_by_id[sid]
        off_top, on_top = top3(off_s), top3(on_s)
        if off_top == on_top:
            continue
        if any(doc_class.get(x) == "stale" for x in set(off_top) | set(on_top)):
            continue
        unexplained.append({
            "sample_id": sid, "query": off_s["query"],
            "off_top3": [{"rank": i + 1, "doc_id": d,
                          "base_score": base_score(off_s["results"][i])}
                         for i, d in enumerate(off_top)],
            "on_top3": [{"rank": i + 1, "doc_id": d,
                         "base_score": base_score(on_s["results"][i])}
                        for i, d in enumerate(on_top)],
        })
    checks["e"] = {"status": "FAIL" if unexplained else "PASS",
                   "value": {"unexplained": len(unexplained)},
                   "rule": "top-3 变化必须至少涉及一条 stale 文档"}
    if unexplained:
        fail_reasons.append(f"(e) 无 stale 解释的 top-3 变化: "
                            f"{[u['sample_id'] for u in unexplained]}")

    # (g) 正向判据：因子必须真的咬到过。只观察最终 top-3 时，「压根没降权」或
    # 「所有文档同乘一个因子」会让两臂完全一致、通过 (a)–(f)——本项专门堵这个洞。
    demoted, kept = [], []
    for sid, off_s in off_by_id.items():
        on_s = on_by_id.get(sid)
        if on_s is None:
            continue
        off_top, on_top = top3(off_s), top3(on_s)
        on_ranks = {}
        for r in on_s.get("results") or []:
            on_ranks.setdefault(r.get("doc_id"), r.get("rank"))
        for doc in off_s["expected_docs"]:
            if doc_class.get(doc) != "stale" or doc not in off_top:
                continue
            entry = {"sample_id": sid, "query": off_s["query"], "doc": doc,
                     "reviewed_at": reviewed_at.get(doc),
                     "off_rank": off_top.index(doc) + 1,
                     "on_rank": on_ranks.get(doc)}
            if entry["on_rank"] is None or entry["on_rank"] > entry["off_rank"]:
                entry["fresh_in_on_top3"] = any(doc_class.get(x) == "fresh" for x in on_top)
                demoted.append(entry)
            else:
                kept.append(entry)
    if not demoted and not kept:
        checks["g"] = {"status": "N/A", "value": {"demoted": 0, "kept": 0},
                       "rule": "off 中存在期望 stale 文档进前三时，on 必须至少降权其中一条",
                       "detail": "off 中没有期望的 stale 文档进前三：本组合只能证明无回归，"
                                 "不能证明降权生效"}
    elif not demoted:
        checks["g"] = {"status": "FAIL",
                       "value": {"demoted": 0, "kept": len(kept)},
                       "rule": "off 中存在期望 stale 文档进前三时，on 必须至少降权其中一条",
                       "detail": "因子未被证明施加"}
        fail_reasons.append("(g) 因子未被证明施加：off 有期望 stale 文档进前三，on 无一被降权")
    else:
        g_fail = sorted({d["sample_id"] for d in demoted if not d["fresh_in_on_top3"]})
        checks["g"] = {"status": "FAIL" if g_fail else "PASS",
                       "value": {"demoted": len(demoted), "kept": len(kept),
                                 "no_fresh_samples": g_fail},
                       "rule": "off 中存在期望 stale 文档进前三时，on 必须至少降权其中一条"
                               "且该样本 on 前三含 fresh 文档"}
        if g_fail:
            fail_reasons.append(f"(g) 被降权的 stale 所在样本 on 前三无 fresh: {g_fail}")

    # (f) 只作记录：全局与各模式的整套数字不入判据。
    global_metrics = {}
    for arm, group in (("off", off_by_id), ("on", on_by_id)):
        semantic = [group[s["id"]] for s in golden
                    if s.get("type") == "semantic" and s["id"] in group]
        h1, n = hit_at_1(semantic)
        h3, _ = hit_at_3(semantic)
        global_metrics[arm] = {"semantic.hit@1": round(h1 / n, 4) if n else None,
                               "semantic.hit@3": round(h3 / n, 4) if n else None,
                               "semantic.mrr": round(mrr_value(semantic), 4) if n else None}

    # 期望文档未在任何一臂的结果里出现：其时效只能靠语料回退判定，如实计数。
    fallback_docs, fallback_pairs = set(), 0
    for s in golden:
        sid = s["id"]
        seen_docs = set(top3(off_by_id.get(sid, {}))) | set(top3(on_by_id.get(sid, {})))
        seen_docs |= {r.get("doc_id") for r in (off_by_id.get(sid, {}).get("results") or [])}
        seen_docs |= {r.get("doc_id") for r in (on_by_id.get(sid, {}).get("results") or [])}
        for doc in s["expected_docs"]:
            if doc not in seen_docs:
                fallback_pairs += 1
                fallback_docs.add(doc)

    # 距 180 天界线 ±1 天的文档逐条列出（日期口径最脆弱的地方）。
    boundary = []
    for doc, value in sorted(reviewed_at.items()):
        if classify(value, day, stale_days) == "unknown":
            continue
        reviewed = date.fromisoformat(str(value).strip())
        distance = (day - reviewed).days
        if abs(distance - stale_days) <= 1:
            boundary.append({"doc_id": doc, "reviewed_at": value, "days": distance,
                             "class": doc_class.get(doc)})

    verdict = "PASS" if not fail_reasons else "FAIL"
    return {
        "verdict": verdict,
        "g_status": (checks.get("g") or {}).get("status"),
        "fail_reasons": fail_reasons,
        "checks": checks,
        "run_date": day.isoformat(),
        "stale_after_days": stale_days,
        "s_fresh": {"size": len(s_fresh_ids), "ids": s_fresh_ids,
                    "members": [{"id": i, "query": golden_by_id[i]["query"],
                                 "expected_docs": golden_by_id[i]["expected_docs"]}
                                for i in s_fresh_ids]},
        "s_stale": {"size": len(s_stale_ids), "ids": s_stale_ids,
                    "members": [{"id": i, "query": golden_by_id[i]["query"],
                                 "expected_docs": golden_by_id[i]["expected_docs"],
                                 "stale_docs": [d for d in golden_by_id[i]["expected_docs"]
                                                if doc_class.get(d) == "stale"]}
                                for i in s_stale_ids]},
        "fresh_metrics": c_facts,
        "global_metrics": global_metrics,
        "displacements": displacements,
        "demoted_stale": demoted,
        "kept_stale": kept,
        "unexplained": unexplained,
        "fallback": {"pairs": fallback_pairs, "docs": sorted(fallback_docs)},
        "boundary_docs": boundary,
        "doc_class_summary": _class_summary(reviewed_at, day, stale_days),
    }


def _class_summary(reviewed_at: dict, day: date, stale_days: int) -> dict:
    counts = {"fresh": 0, "stale": 0, "unknown": 0}
    for value in reviewed_at.values():
        counts[classify(value, day, stale_days)] += 1
    return counts


# ---------------------------------------------------------------- 输出

def render_markdown(result: dict, facts: dict) -> str:
    v = result
    conclusion = v.get("verdict")
    if v.get("g_status") == "N/A":
        conclusion = f"AC8 v2.1: {conclusion} (g=N/A)"
    lines = ["# AC8 v2.1 判定报告（kb-staleness-decay）", "",
             f"- **结论：{conclusion}**",
             f"- HEAD：`{facts.get('head')}`｜端口：{facts.get('port')}"
             f"｜运行日（UTC）：{v.get('run_date')}｜staleAfterDays：{v.get('stale_after_days')}",
             f"- 因子：off={facts.get('off_factors')} on={facts.get('on_factors')}",
             f"- 索引：{facts.get('index', {}).get('alias')} → "
             f"{facts.get('index', {}).get('index')}，before={facts.get('index', {}).get('before')}"
             f"，after={facts.get('index', {}).get('after')}"]
    if v.get("fail_reasons"):
        lines += ["", "## 失败原因", ""] + [f"- {r}" for r in v["fail_reasons"]]
    checks = v.get("checks") or {}
    if "s_fresh" not in v:
        # 输入不自洽/读不到产物：只给结论与原因，不渲染并不存在的判据明细。
        return "\n".join(lines) + "\n"
    lines += ["", "## 判据", "", "| 项 | 结果 | 数值 | 规则 |", "| --- | --- | --- | --- |"]
    for key in ("a", "b", "c", "d", "e", "g"):
        c = checks[key]
        value = c.get("value")
        if isinstance(value, dict):
            value = json.dumps(value, ensure_ascii=False)
        lines.append(f"| ({key}) | {c['status']} | {value} | {c['rule']} |")
    lines += ["", f"## 样本集合（{v['run_date']} 判定）", "",
              f"- `S_fresh`：{v['s_fresh']['size']} 条", f"- `S_stale`：{v['s_stale']['size']} 条",
              f"- 语料文档时效分布：{v['doc_class_summary']}（doc 级）"]
    if v["s_stale"]["members"]:
        lines += ["", "### S_stale 成员", "", "| 样本 | 查询 | stale 期望文档 |", "| --- | --- | --- |"]
        for m in v["s_stale"]["members"]:
            lines.append(f"| {m['id']} | {m['query']} | {', '.join(m['stale_docs'])} |")
    lines += ["", "### fresh 集指标（门禁项 (c)）", "",
              f"- hit@3：off {v['fresh_metrics'].get('hit@3_off')} → "
              f"on {v['fresh_metrics'].get('hit@3_on')}",
              f"- mrr：off {v['fresh_metrics'].get('mrr_off')} → "
              f"on {v['fresh_metrics'].get('mrr_on')}"]
    lines += ["", "### 全局指标（只记录，不作门禁）", "",
              "| 臂 | semantic.hit@1 | semantic.hit@3 | semantic.mrr |",
              "| --- | --- | --- | --- |"]
    for arm in ("off", "on"):
        g = v["global_metrics"][arm]
        lines.append(f"| {arm} | {g['semantic.hit@1']} | {g['semantic.hit@3']} | {g['semantic.mrr']} |")
    if v["displacements"]:
        lines += ["", "## 位移明细（因子算术）", "",
                  "| 样本 | 查询 | 被挤出 stale 文档 | reviewed_at | off 名次 | 因子前分数 | "
                  "×因子 | 因子后分数 | 顶上来的 fresh 文档 | reviewed_at | on 名次 | on 分数 | "
                  "on 第 3 名分数 |",
                  "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
        for d in v["displacements"]:
            lines.append(
                f"| {d['sample_id']} | {d['query']} | {d['stale_doc']} | {d['stale_reviewed_at']} "
                f"| {d['off_rank']} | {d['off_base_score']} | ×{d['factor']} "
                f"| {d['post_factor_score']} | {d['rising_fresh_doc']} | {d['rising_reviewed_at']} "
                f"| {d['on_rank']} | {d['on_base_score']} | {d['on_rank3_score']} |")
    else:
        lines += ["", "## 位移明细", "", "无位移（没有任何 stale 期望文档跌出 on 臂前三）。"]
    lines += ["", "## (g) 被真正降权的期望 stale 文档", ""]
    if v["demoted_stale"]:
        lines += ["| 样本 | 查询 | 文档 | reviewed_at | off 名次 | on 名次 | on 前三含 fresh |",
                  "| --- | --- | --- | --- | --- | --- | --- |"]
        for d in v["demoted_stale"]:
            lines.append(f"| {d['sample_id']} | {d['query']} | {d['doc']} | {d['reviewed_at']} | "
                         f"{d['off_rank']} | {d['on_rank'] if d['on_rank'] is not None else '跌出结果'} | "
                         f"{'是' if d['fresh_in_on_top3'] else '否'} |")
    else:
        lines.append("无：没有任何期望的 stale 文档在 on 中被降权。")
    if v["kept_stale"]:
        lines += ["", "未降权（off 进前三、on 名次未下降；因子带内仍领先）：",
                  "| 样本 | 文档 | off 名次 | on 名次 |", "| --- | --- | --- | --- |"]
        for d in v["kept_stale"]:
            lines.append(f"| {d['sample_id']} | {d['doc']} | {d['off_rank']} | {d['on_rank']} |")
    if (v.get("checks") or {}).get("g", {}).get("status") == "N/A":
        lines += ["", "> (g) = `N/A`：off 中没有期望的 stale 文档进前三，"
                      "该 golden 与语料组合只能证明无回归，不能证明降权生效。"]
    if v["unexplained"]:
        lines += ["", "## (e) 无 stale 解释的 top-3 变化（需人审）", ""]
        for u in v["unexplained"]:
            off = ", ".join(f"{x['rank']}:{x['doc_id']}({x['base_score']})" for x in u["off_top3"])
            on = ", ".join(f"{x['rank']}:{x['doc_id']}({x['base_score']})" for x in u["on_top3"])
            lines.append(f"- **{u['sample_id']}**（{u['query']}）：off [{off}] → on [{on}]")
    lines += ["", "## 距离 180 天界线 ±1 天的文档", ""]
    if v["boundary_docs"]:
        lines += ["| 文档 | reviewed_at | 距今天数 | 判定 |", "| --- | --- | --- | --- |"]
        for b in v["boundary_docs"]:
            lines.append(f"| {b['doc_id']} | {b['reviewed_at']} | {b['days']} | {b['class']} |")
    else:
        lines.append("无（没有任何文档落在 179–181 天）。")
    lines += ["", "## 语料回退", "",
              f"- 期望文档未出现在任何一臂结果中、只能靠语料 `reviewed_at` 判定的：(样本, 文档) "
              f"{v['fallback']['pairs']} 处，涉及文档 {len(v['fallback']['docs'])} 个"
              + (f"：{', '.join(v['fallback']['docs'])}" if v["fallback"]["docs"] else "。")]
    lines += ["", "## 输入自洽性", "",
              f"- 两份 detail sha256 与 manifest 一致；PROVENANCE sha256 "
              f"`{facts.get('provenance_sha256')}`；chunks={facts.get('chunks')}"]
    return "\n".join(lines) + "\n"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="AC8 v2.1 离线判定（读实跑明细，不联网）")
    ap.add_argument("--manifest", required=True, help="eval/reports/ac8/manifest.json")
    ap.add_argument("--root", default=".", help="offline 根目录（默认当前目录）")
    ap.add_argument("--out-dir", default=None, help="verdict 落盘目录（默认 manifest 所在目录）")
    args = ap.parse_args(argv)

    root = Path(args.root).resolve()
    manifest_path = (root / args.manifest).resolve()
    out_dir = Path(args.out_dir).resolve() if args.out_dir else manifest_path.parent
    out_dir.mkdir(parents=True, exist_ok=True)

    try:
        manifest = read_json(manifest_path)
    except (OSError, ValueError) as exc:
        print(f"FAIL 读不到 manifest: {exc}", file=sys.stderr)
        return 1

    golden = load_golden(root)
    golden_sha = sha256_file(root / GOLDEN_REL)
    try:
        reviewed_at = load_corpus_reviewed_at(root)
    except (OSError, ValueError) as exc:
        result = {"verdict": "FAIL", "fail_reasons": [f"语料不可用: {exc}"],
                  "self_check": "FAIL", "checks": {}}
        _write(out_dir, result, {})
        print(f"FAIL {exc}", file=sys.stderr)
        return 1

    details = {}
    manifest_broken = []
    for arm in ("off", "on"):
        rel = (manifest.get("arms") or {}).get(arm, {}).get("detail")
        if not rel:
            manifest_broken.append(f"manifest 缺 {arm} 臂 detail")
            continue
        try:
            details[arm] = read_json(root / rel)
        except (OSError, ValueError) as exc:
            manifest_broken.append(f"读不到 {arm} 臂 detail: {exc}")
    if manifest_broken:
        result = {"verdict": "FAIL", "fail_reasons": manifest_broken,
                  "self_check": "FAIL", "checks": {}}
        _write(out_dir, result, {})
        print("FAIL " + "；".join(manifest_broken), file=sys.stderr)
        return 1

    on_report, on_report_note = None, None
    rel = (manifest.get("arms") or {}).get("on", {}).get("eval_report")
    if rel:
        try:
            on_report = read_json(root / rel)
            declared = manifest["arms"]["on"].get("eval_report_sha256")
            if declared and declared != sha256_file(root / rel):
                on_report_note = f"on 臂 eval_report sha256 不符（manifest {declared}）"
                on_report = None
        except (OSError, ValueError) as exc:
            on_report_note = f"读不到 on 臂 eval_report: {exc}"

    problems, facts = self_check(manifest, details, root, golden, golden_sha)

    if problems:
        result = {"verdict": "FAIL", "fail_reasons": problems,
                  "self_check": "FAIL", "checks": {}}
        _write(out_dir, result, facts)
        print("FAIL 输入不自洽：\n- " + "\n- ".join(problems), file=sys.stderr)
        return 1

    result = judge(details, golden, reviewed_at, facts, on_report, on_report_note)
    result["self_check"] = "PASS"
    result["head"] = facts.get("head")
    result["port"] = facts.get("port")
    result["detail_sha256"] = {arm: facts.get(f"{arm}_detail_sha256") for arm in ("off", "on")}
    _write(out_dir, result, facts)

    print(f"AC8 v2.1: {result['verdict']}"
          + (" (g=N/A)" if result.get("g_status") == "N/A" else ""))
    for reason in result.get("fail_reasons") or []:
        print(f"  - {reason}")
    print(f"verdict: {out_dir / 'ac8_verdict.json'} / .md")
    return 0 if result["verdict"] == "PASS" else 1


def _write(out_dir: Path, result: dict, facts: dict) -> None:
    result = dict(result)
    result["generated_at"] = datetime.now(timezone.utc).isoformat(
        timespec="seconds").replace("+00:00", "Z")
    with (out_dir / "ac8_verdict.json").open("w", encoding="utf-8", newline="\n") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    with (out_dir / "ac8_verdict.md").open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(render_markdown(result, facts))


if __name__ == "__main__":
    raise SystemExit(main())
