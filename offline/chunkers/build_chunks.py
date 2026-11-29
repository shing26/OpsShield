"""切分入口：扫描 corpus，产出 chunks.jsonl（进 git 的离线产物）。

用法: python chunkers/build_chunks.py [--corpus offline/corpus] [--out offline/corpus/chunks.jsonl]
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import openapi_ast_chunker as oa  # noqa: E402
import markdown_tree_chunker as md  # noqa: E402
from doc_digest import DOC_STATUSES, is_digest  # noqa: E402


def build(corpus_dir: Path) -> list[dict]:
    chunks: list[dict] = []
    # doc_id 是引用/评测/引用标注的文档身份，两个文件自称同一篇会让"参考[1] rb-101"
    # 无法区分是哪篇、golden 的 expected_docs 语义含混（实测：旧 1xx 系列与新本机辖区
    # 系列撞号，两份内容混在同一个 doc_id 下入库才发现）。chunk_id 有内容哈希兜底不会
    # 撞，所以这里的撞号是静默的——必须在产线入口按"文件 → doc_id 声明"比对拦截。
    owner: dict[str, str] = {}
    dupes: list[str] = []

    def claim(file_label: str, cs: list[dict]) -> None:
        chunks.extend(cs)
        for d in {c["doc_id"] for c in cs}:
            prev = owner.setdefault(d, file_label)
            if prev != file_label and d not in dupes:
                dupes.append(d)

    for j in sorted((corpus_dir / "openapi").glob("*.json")):
        claim(f"openapi/{j.name}", oa.chunk_file(str(j), doc_id=j.stem))
    for sub in ("postmortems", "runbooks"):
        for m in sorted((corpus_dir / sub).glob("*.md")):
            claim(f"{sub}/{m.name}", md.chunk_file(str(m)))
    if dupes:
        # 显式 raise 而非 assert：python -O 会剥掉 assert，产线闸门不能建在会被优化掉的原语上
        raise ValueError(f"doc_id 撞号（多个文件自称同一篇）: {dupes}")
    _assert_doc_digests(chunks)
    _assert_lifecycle_fields(chunks)
    return chunks


def _assert_doc_digests(chunks: list[dict]) -> None:
    """同一文档的所有 chunk 必须共享同一版本身份；摘要形状必须可校验。

    这是 S3 的构建期构造保证：如果摘要按 chunk 各算一份，同一篇文档会出现多个"版本"，
    引用面板上同一份 runbook 的两条依据长得像两个版本。
    """
    by_doc: dict[str, str] = {}
    for c in chunks:
        dg = c["metadata"].get("doc_digest")
        if not is_digest(dg):
            raise ValueError(f"chunk 缺少合法 doc_digest（12 位小写 hex）: {c['chunk_id']} -> {dg!r}")
        prev = by_doc.setdefault(c["doc_id"], dg)
        if prev != dg:
            raise ValueError(
                f"同一文档出现多个 doc_digest: {c['doc_id']} {prev} != {dg}（chunk {c['chunk_id']}）")


def _assert_lifecycle_fields(chunks: list[dict]) -> None:
    """每个 chunk 都必须显式带 1..9999 的 doc_version 与 active|archived 的 doc_status。"""
    for c in chunks:
        meta = c["metadata"]
        version = meta.get("doc_version")
        if not isinstance(version, int) or isinstance(version, bool) or not 1 <= version <= 9999:
            raise ValueError(f"chunk 缺少合法 doc_version（1..9999 整数）: {c['chunk_id']} -> {version!r}")
        status = meta.get("doc_status")
        if status not in DOC_STATUSES:
            raise ValueError(f"chunk 缺少合法 doc_status（active|archived）: {c['chunk_id']} -> {status!r}")


def _doc_versions(chunks: list[dict]) -> dict[str, tuple[str, int]]:
    """doc_id → (digest, doc_version)；旧产物缺 doc_version 时视为 1。"""
    out: dict[str, tuple[str, int]] = {}
    for c in chunks:
        meta = c["metadata"]
        raw_version = meta.get("doc_version")
        version = 1 if raw_version is None else int(raw_version)
        current = (meta.get("doc_digest"), version)
        prev = out.setdefault(c["doc_id"], current)
        if prev != current:
            raise ValueError(
                f"同一文档出现多个版本身份: {c['doc_id']} {prev} != {current}（chunk {c['chunk_id']}）")
    return out


def assert_version_bump(existing: list[dict], fresh: list[dict]) -> None:
    """覆盖产物前的版本一致性门闩。

    - 摘要变了、doc_version 未增 → ValueError（点名 doc_id 与新旧版本）；
    - 摘要未变、版本增加 → 允许（重新发布/签字）；
    - 新文档 → 版本可为 1；删除文档 → 不报错。
    旧产物没有 doc_version 时按 1 处理，首次引入字段不会误报。
    """
    old = _doc_versions(existing)
    new = _doc_versions(fresh)
    for doc_id, (new_digest, new_version) in new.items():
        if doc_id not in old:
            continue
        old_digest, old_version = old[doc_id]
        if old_digest != new_digest and new_version <= old_version:
            raise ValueError(
                f"doc_id {doc_id} 正文摘要变化但 doc_version 未增加: "
                f"{old_version} -> {new_version}（应 > {old_version}）")


def read_chunks(path: Path) -> list[dict]:
    """读取当前已存在的产物；文件不存在返回空表（首次生成）。"""
    if not path.exists():
        return []
    out: list[dict] = []
    with path.open(encoding="utf-8") as f:
        for line in f:
            if line.strip():
                out.append(json.loads(line))
    return out


def _contained(p: Path, root: Path, label: str) -> Path:
    """解析路径并强制落在 offline/ 根内，拒绝 .. 越界与任意文件写。"""
    rp = p.resolve()
    if root not in rp.parents and rp != root:
        raise ValueError(f"{label} 路径越出允许目录 {root}: {p}")
    return rp


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default=str(Path(__file__).parent.parent / "corpus"))
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    offline_root = Path(__file__).parent.parent.resolve()
    corpus = _contained(Path(args.corpus), offline_root, "corpus")
    chunks = build(corpus)

    ids = [c["chunk_id"] for c in chunks]
    repeated = sorted({i for i in ids if ids.count(i) > 1})
    if repeated:
        raise ValueError(f"chunk_id 重复: {repeated}")

    out = _contained(Path(args.out), offline_root, "out") if args.out else corpus / "chunks.jsonl"
    # 覆盖前必须读旧产物：版本门闩的事实来源是"当前已提交的 chunks.jsonl"，
    # 而 corpus 里的 front matter 只是一次修改的声明，不能自证版本递增。
    assert_version_bump(read_chunks(out), chunks)
    # newline="\n"：Windows 文本模式会把 \n 翻译成 \r\n，产物摘要跨平台假红（CI 2026-10-06 实测）
    with out.open("w", encoding="utf-8", newline="\n") as f:
        for c in chunks:
            f.write(json.dumps(c, ensure_ascii=False) + "\n")

    by_type: dict[str, int] = {}
    for c in chunks:
        by_type[c["type"]] = by_type.get(c["type"], 0) + 1
    print(f"OK chunks={len(chunks)} -> {out}")
    print(f"by_type={by_type}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
