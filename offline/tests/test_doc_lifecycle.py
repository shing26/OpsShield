"""K1 文档生命周期：版本标签、归档状态与构建期门闩（ADR-0051）。"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

CHUNKERS = Path(__file__).parent.parent / "chunkers"
sys.path.insert(0, str(CHUNKERS))
import build_chunks  # noqa: E402
import doc_digest as dd  # noqa: E402
import markdown_tree_chunker as md  # noqa: E402

OFFLINE = Path(__file__).parent.parent


def test_doc_version_defaults_to_one():
    assert dd.parse_doc_version({}, where="rb-001.md") == 1


def test_doc_version_accepts_integer_text():
    assert dd.parse_doc_version({"doc_version": "2"}, where="rb-001.md") == 2
    assert dd.parse_doc_version({"doc_version": 9999}, where="rb-001.md") == 9999


@pytest.mark.parametrize("raw", ["0", "-1", "10000", "1.5", "abc", "", [], True, {"v": 1}])
def test_doc_version_rejects_illegal_values_and_names_the_file(raw):
    with pytest.raises(ValueError, match="rb-001-broken.md.*doc_version"):
        dd.parse_doc_version({"doc_version": raw}, where="rb-001-broken.md")


def test_doc_status_defaults_to_active():
    assert dd.parse_doc_status({}, where="rb-001.md") == "active"
    assert dd.parse_doc_status({"doc_status": "archived"}, where="rb-001.md") == "archived"


@pytest.mark.parametrize("raw", ["retired", "", "ACTIVE", ["active"], {"s": "active"}])
def test_doc_status_rejects_illegal_values_and_names_the_file(raw):
    with pytest.raises(ValueError, match="rb-002-broken.md.*doc_status"):
        dd.parse_doc_status({"doc_status": raw}, where="rb-002-broken.md")


def test_markdown_chunks_carry_lifecycle_fields():
    raw = "---\ndoc_version: 2\ndoc_status: archived\n---\n\n# 标题\n\n正文\n"
    chunks = md.chunk_markdown(raw, "rb-999", where="rb-999.md")
    assert chunks[0]["metadata"]["doc_version"] == 2
    assert chunks[0]["metadata"]["doc_status"] == "archived"


def _chunk(doc_id: str, digest: str, version: int, status: str = "active") -> dict:
    return {"chunk_id": f"{doc_id}::x", "doc_id": doc_id,
            "metadata": {"doc_digest": digest, "doc_version": version, "doc_status": status}}


def test_version_gate_rejects_body_change_without_bump():
    with pytest.raises(ValueError, match="rb-001.*1 -> 1"):
        build_chunks.assert_version_bump(
            [_chunk("rb-001", "a" * 12, 1)], [_chunk("rb-001", "b" * 12, 1)])


def test_version_gate_allows_bump_with_unchanged_body():
    build_chunks.assert_version_bump(
        [_chunk("rb-001", "a" * 12, 1)], [_chunk("rb-001", "a" * 12, 2)])


def test_version_gate_treats_legacy_artifact_as_v1():
    legacy = [{"chunk_id": "rb-001::x", "doc_id": "rb-001",
               "metadata": {"doc_digest": "a" * 12}}]
    build_chunks.assert_version_bump(legacy, [_chunk("rb-001", "a" * 12, 1)])


def test_version_gate_allows_new_and_deleted_docs():
    build_chunks.assert_version_bump([_chunk("rb-001", "a" * 12, 1)],
                                     [_chunk("rb-002", "b" * 12, 1)])


def test_version_gate_reads_existing_output(tmp_path):
    out = tmp_path / "chunks.jsonl"
    out.write_text(json.dumps(_chunk("rb-001", "a" * 12, 1)) + "\n", encoding="utf-8")
    assert build_chunks.read_chunks(out)[0]["doc_id"] == "rb-001"
    with pytest.raises(ValueError, match="rb-001"):
        build_chunks.assert_version_bump(build_chunks.read_chunks(out),
                                         [_chunk("rb-001", "c" * 12, 1)])


def test_committed_artifacts_carry_lifecycle_fields():
    for rel in ("corpus/chunks.jsonl", "domains/dba/corpus/chunks.jsonl"):
        for line in (OFFLINE / rel).read_text(encoding="utf-8").splitlines():
            meta = json.loads(line)["metadata"]
            assert isinstance(meta["doc_version"], int)
            assert meta["doc_status"] in ("active", "archived")


def test_golden_never_points_at_archived_docs():
    sys.path.insert(0, str(OFFLINE / "eval"))
    import build_golden  # noqa: E402

    chunks = OFFLINE / "corpus" / "chunks.jsonl"
    samples = [json.loads(line) for line in
               (OFFLINE / "eval" / "golden_dataset.jsonl").read_text(encoding="utf-8").splitlines()]
    build_golden.validate_expected_docs(samples, build_golden.archived_doc_ids(chunks))


def test_golden_gate_names_archived_doc():
    sys.path.insert(0, str(OFFLINE / "eval"))
    import build_golden  # noqa: E402

    with pytest.raises(ValueError, match="rb-001"):
        build_golden.validate_expected_docs(
            [{"expected_docs": ["rb-001", "rb-002"]}], {"rb-001"})
