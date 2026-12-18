# -*- coding: utf-8 -*-
"""B28-SLO-OBS：旧证据零改动回归锁与消费者兼容锁（R5）。

锁两类硬边界：
1. 历史周报 JSON/Markdown、archive、live-concurrency 样本、production-gate、
   evidence 与 check_observation.py 的字节级 SHA-256 不许被本批追溯改写；
2. 混合目录（旧格式 + 新格式 + 缺字段 + 含 NaN 的 12-03）下，`check_observation.py`
   的聚合结果与基线一致、退出码仍为 2（当前真值 12/24、19/30）；渲染器读取旧 NaN
   报表不崩溃且按"无数据"呈现。
"""
from __future__ import annotations

import contextlib
import hashlib
import io
import json
import shutil
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
SCRIPTS = REPO / "scripts"
OFFLINE = REPO / "offline"
sys.path.insert(0, str(SCRIPTS))
sys.path.insert(0, str(OFFLINE))

import check_observation as co  # noqa: E402
import render_issue56_comment as renderer  # noqa: E402

LOCKED_HASHES = {
    "docs/ops/slo-weekly-2026-12-03.json": "7622f1fbc2abcd32cebdeb00dc62e82bf37375b3ef70db61383cd23b55a81997",
    "docs/ops/slo-weekly-2026-12-03.md": "233a09630a8670abbc4ef44a70cd9ccbe43459014b6084705834b94870ebf74f",
    "docs/ops/slo-weekly-2026-12-06.json": "ab97f708d0f7cdd41b71ccf0fc777ecc6149637e68936fd10928de2663d76541",
    "docs/ops/slo-weekly-2026-12-06.md": "fdcb5c082501d6c9d20b357f11251b8a80e835db3b03d13d0eb9535eebdf1fa5",
    "docs/ops/slo-weekly-2026-12-09.json": "26ae9a4452b3a47348d9e871ddd54bd19e730bc0c7b77b981ae7eeff1c7bee31",
    "docs/ops/slo-weekly-2026-12-09.md": "44a54e2503b4b43b7f9b85ff842aff063707a9196ab6cbafa961d4cb6bfc3280",
    "docs/ops/slo-weekly-2026-12-15.json": "8d429ea48ed9dc87c9521876df3527eafc1ca34f13ea19fd97838d3ccbcc560d",
    "docs/ops/slo-weekly-2026-12-15.md": "42cff2a7d75c51afd0f5f24f14ccfe763c21eba4073350a788349f82457249af",
    "docs/ops/production-gate.md": "356fde9149fcda4353122a54590a24d2dfbf38278350e747dd21c06756bf6bd1",
    "scripts/check_observation.py": "1ae36bad851ad43aac178c35c8c829b79551c5f2400fb1aa5aeb304e93eabbed",
    "docs/ops/archive/slo-weekly-2026-11-05.json": "c1ef52070417aec93f3395ada3d525b3dea77ca0649e4f48fbe4b456e873a069",
    "docs/ops/archive/slo-weekly-2026-11-05.md": "f1d1c05155d06e75115d97876f385b193417f633b8e18d7a185183d9142b9ebd",
    "docs/ops/archive/slo-weekly-2026-11-15.json": "4ef2c5499d8bf093b9973c8cfbcb29f686a6aeacc05df3bacd21f1209e5514e3",
    "docs/ops/archive/slo-weekly-2026-11-15.md": "7b4d5408d89ab985e88b266ac4437f50e3081ebe1ea24d22de95747224f5b569",
    "docs/ops/archive/slo-weekly-2026-11-21.json": "a3082d25ee8464c3cbf9cac9a3f45dfcb33cfa83a42cc4bcdfa033d8cdda1f05",
    "docs/ops/archive/slo-weekly-2026-11-21.md": "cf5fdecec3b8d837344561da639a5277fa0dcf0247b1e67e94332474f680bf12",
    "docs/ops/archive/slo-weekly-2026-11-27.json": "b5ffa84b724d80a5a0cb482471dca0f414b9a41a3dee39f1a347fd0e9a4de32b",
    "docs/ops/archive/slo-weekly-2026-11-27.md": "7e7b684ebb2b17d534a821ac5f1e157ddfb7ec0949e18fbe6afc06c3b250bc24",
    "docs/ops/live-concurrency-2026-10-23.json": "89762ca68f81644cf16c1641e9c35caf2278be70d3a405e711ada5498b5b86df",
    "docs/ops/live-concurrency-2026-11-05-c20.json": "e153b92af70996d25530d593354a61848354d8d5289d6077b17212c3beaf7ee0",
    "docs/ops/live-concurrency-2026-11-05-c4.json": "fdf0b13709c9e0a9f63cfcf7e6749d31d2a75a4cab0111111956b6de7bbc29bd",
    "docs/ops/live-concurrency-2026-11-05-c8.json": "6ce193143e64f4e733f63f4dd536f0379de92fbcc041dc6b4f0e3dfea97a214c",
    "docs/ops/live-concurrency-2026-12-07-c20.json": "046d880748f03f47599aa78f6d001e340e819e7d11bfd1fd09cf2634a853a40f",
    "docs/ops/live-concurrency-2026-12-07-c4.json": "4a399b01a065d5f6a1f1ccb4ecc353df76274a9206436d0ea2679fb7c9a527ec",
    "docs/ops/live-concurrency-2026-12-07-c8.json": "ac795c039a1f62be6b506a4d77e1aa4b5b09fe65a0b579bd4ec5c0d12cc339ec",
    "docs/ops/live-concurrency-2026-12-10-c20.json": "580606cb65f7c18d0071e806af3b5857f97bd8b13d474949e872328ce8e88a6b",
    "docs/ops/live-concurrency-2026-12-10-c4.json": "bc4aa8b46f54936541344c3bfab820bd6e94ea1766a68ef9a33cc382d3cdb1b4",
    "docs/ops/live-concurrency-2026-12-10-c8.json": "e3b337f50d9bf683b3c9aeaaf22d5310aeec5dd1a018edff45d3d431f8db9068",
    "docs/ops/live-concurrency-2026-12-11-c20.json": "ff0c457c6952b458859e563ceac9da757842f8ead8d40de99c55fbfe4dc10e44",
    "docs/ops/live-concurrency-2026-12-11-c4.json": "18fc747b65b9be86d5b2c6f74d20c46ff08f3ee2bf580024fdc1a72d4f70e999",
    "docs/ops/live-concurrency-2026-12-11-c8.json": "8f04148868d469331e29fcd9f1f4ef3f40a76fb08197fccd6c3727603e97e30b",
    "docs/ops/evidence/b14-os-run-result-20261212T201236Z/report.md": "9c09d590b8c14b05e2e52f56fd0e58822e34967b4a43e1d77fd7d0121fdeaea8",
    "docs/ops/evidence/b14-os-run-result-20261212T201236Z/result.json": "ef2fa44f3a30f2b5f4ffd7f741d27290bed00b11f6dbb9afb1370296571ba0cb",
    "docs/ops/evidence/b14-os-run-result-20261212T201236Z/summary.txt": "d3e114ee63239a9da45c3ea842e97f0436cc0d784ff2c990b4e76820b4c2cb0a",
    "docs/ops/evidence/dogfood-2026-11-17.jsonl": "90e976015e39fc6a306c62b859a204bb352b883a8805af81aade5b1b644f4aa1",
    "docs/ops/evidence/l1-panel-confirm-audit.jsonl": "113827ed5de7935aab1e0f6d946aae503042018a85f63339f0801be7df06db67",
    "docs/ops/evidence/slo-dashboard-20261209T111535Z/report.json": "7c3f7f2c9e18997abb6b5bc23f7655f920d7a7ca748154777fe827b21455e116",
    "docs/ops/evidence/slo-dashboard-20261209T111535Z/report.md": "be6b54ae723bf266daf2ae74809ca5a1f1cb0c2d095b95a6fe5169db4ee667fc",
    "docs/ops/evidence/slo-dashboard-20261209T111535Z/summary.txt": "572e8ec615270107810c73a61fe22d40984de02a1dcc657b31b262296204f581",
}


def _canonical_bytes(path: Path) -> bytes:
    """按 git blob 口径（LF）取字节：`*.txt` 未在 .gitattributes 钉 eol，
    Windows 检出会带 CRLF 而 Linux CI 是 LF；锁的应是仓库内容而不是平台行尾。"""
    return path.read_bytes().replace(b"\r\n", b"\n")


def test_locked_historical_evidence_is_byte_identical():
    mismatches = []
    for rel, expected in LOCKED_HASHES.items():
        path = REPO / rel
        assert path.is_file(), f"旧证据文件缺失：{rel}"
        actual = hashlib.sha256(_canonical_bytes(path)).hexdigest()
        if actual != expected:
            mismatches.append(f"{rel}: {actual} != {expected}")
    assert not mismatches, "旧证据被改动（禁止追溯改写）：\n" + "\n".join(mismatches)


def test_real_weekly_2026_12_15_keeps_legacy_ttft_values():
    payload = json.loads((REPO / "docs/ops/slo-weekly-2026-12-15.json").read_text(encoding="utf-8"))
    sli = payload["sli"]
    assert sli["ttft_p50"] == 3.7580963814999997
    assert sli["ttft_p95"] == 3.91915765495
    assert sli["ttft_p99"] == 3.93347421259
    assert payload["gate6"]["passing_records"] == 8
    assert payload["gate7"]["days_covered"] == 7


def test_real_weekly_2026_12_03_still_contains_nan_token_and_is_readable():
    raw = (REPO / "docs/ops/slo-weekly-2026-12-03.json").read_text(encoding="utf-8")
    assert "NaN" in raw, "旧 12-03 的非标准 token 原地保留，不得迁移改写"
    payload = json.loads(raw)
    assert payload["sli"]["ttft_p50"] != payload["sli"]["ttft_p50"]  # NaN


def _run_check(directory: Path) -> tuple[int, dict]:
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = co.main(["--dir", str(directory), "--json"])
    return code, json.loads(out.getvalue())


def test_mixed_directory_aggregate_and_exit_code_match_baseline(tmp_path):
    base = tmp_path / "baseline"
    mixed = tmp_path / "mixed"
    base.mkdir()
    mixed.mkdir()
    old_names = [
        "slo-weekly-2026-12-03.json",
        "slo-weekly-2026-12-06.json",
        "slo-weekly-2026-12-09.json",
        "slo-weekly-2026-12-15.json",
    ]
    for name in old_names:
        src = REPO / "docs/ops" / name
        shutil.copyfile(src, base / name)
        shutil.copyfile(src, mixed / name)
    # 新格式（含 B28 诊断键、标准 JSON）但与旧报告同覆盖/同样本（空增量），不改变聚合
    new_format = {
        "schema": 1, "kind": "weekly",
        "window": {"start": "2026-08-01", "end": "2026-08-07", "days": 7},
        "coverage": {"covered": [], "missing": [], "notes": [], "retention_days": 30.0},
        "sli": {
            "requests_total": None, "requests_failed": None, "admission_rejected": None,
            "ttft_p50": None, "ttft_p95": None, "ttft_p99": None,
            "ttft_samples": None, "ttft_bucket_lower": None, "ttft_bucket_upper": None,
            "ttft_single_bucket": None, "ttft_sample_note": "无数据（TTFT 观测数缺失）",
            "ttft_slo_count": 0.0, "ttft_slo_le_3s_count": None, "ttft_slo_le_3s_ratio": None,
            "ttft_sample_llm_calls": None, "ttft_sample_sources": [],
        },
        "samples": [],
    }
    (mixed / "slo-weekly-2026-08-07.json").write_text(
        json.dumps(new_format, ensure_ascii=False, indent=2), encoding="utf-8")
    # 缺字段旧格式：只有 coverage/samples，无 sli
    (mixed / "slo-weekly-2026-08-14.json").write_text(
        json.dumps({"coverage": {"covered": [], "samples": []}}), encoding="utf-8")

    base_code, base_out = _run_check(base)
    mixed_code, mixed_out = _run_check(mixed)
    assert base_code == mixed_code == 2
    assert base_out["aggregate"] == mixed_out["aggregate"]
    assert base_out["gate6"] == mixed_out["gate6"] == "INCOMPLETE"
    assert base_out["gate7"] == mixed_out["gate7"] == "INCOMPLETE"
    agg = mixed_out["aggregate"]
    assert agg["passing_records"] == 12 and agg["required_records"] == 24
    assert len(agg["days"]) == 19


def test_renderer_reads_old_nan_weekly_without_crashing_or_printing_nan(tmp_path):
    out = tmp_path / "comment.md"
    rc = renderer.main(["--json", str(REPO / "docs/ops/slo-weekly-2026-12-03.json"),
                        "--out", str(out)])
    assert rc == 0
    text = out.read_text(encoding="utf-8")
    assert "nan" not in text.lower()
    assert "无数据（无法判定是否 > 3s）" in text
    assert "无数据" in text
