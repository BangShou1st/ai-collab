"""Regression tests for sentence chunks sharing a parent block."""

from __future__ import annotations

from uuid import UUID

from ai_collab_worker.qa import assembly
from ai_collab_worker.qa.assembly import (
    CandidateHit,
    ContextDropReason,
    build_with_token_budget,
)


def _sentence(
    *,
    hit_id: int,
    document_id: UUID,
    parent_chunk_no: int,
    chunk_no: int,
) -> CandidateHit:
    return CandidateHit(
        id=UUID(int=hit_id),
        document_id=document_id,
        original_filename=f"doc-{document_id.int}.md",
        heading="操作说明",
        content=f"有独立信息的句子片段 {hit_id}",
        content_hash=f"hash-{hit_id}",
        similarity=0.9 - hit_id / 1000,
        metadata={
            "chunkType": "SENTENCE",
            "parentChunkNo": parent_chunk_no,
            "chunkNo": chunk_no,
        },
    )


def test_same_parent_sentences_are_collapsed_before_source_quota() -> None:
    document_a = UUID(int=101)
    document_b = UUID(int=202)
    hits = [
        _sentence(hit_id=1, document_id=document_a, parent_chunk_no=10, chunk_no=101),
        _sentence(hit_id=2, document_id=document_a, parent_chunk_no=10, chunk_no=102),
        _sentence(hit_id=3, document_id=document_a, parent_chunk_no=11, chunk_no=111),
        # Parent number alone is not a sufficient dedupe key across documents.
        _sentence(hit_id=4, document_id=document_b, parent_chunk_no=10, chunk_no=201),
        _sentence(hit_id=5, document_id=UUID(int=303), parent_chunk_no=30, chunk_no=301),
    ]

    built = build_with_token_budget(hits, max_sources=3, token_budget=1000)

    assert [source.chunk_id for source in built.context.sources] == [
        hits[0].id,
        hits[2].id,
        hits[3].id,
    ]
    assert built.drop_reasons[hits[1].id] is ContextDropReason.OVERLAPPING_CHUNK


def test_parent_dedupe_only_collapses_sentence_candidates() -> None:
    document_id = UUID(int=404)
    sentence = _sentence(hit_id=10, document_id=document_id, parent_chunk_no=9, chunk_no=91)
    standard = CandidateHit(
        id=UUID(int=11),
        document_id=document_id,
        original_filename="standard.md",
        heading="总体",
        content="标准块内容",
        content_hash="standard-hash",
        similarity=0.8,
        metadata={"chunkType": "STANDARD", "parentChunkNo": 9, "chunkNo": 9},
    )

    dropped: dict[UUID, ContextDropReason] = {}
    deduped = assembly._dedupe_sentence_chunks_by_parent([sentence, standard], dropped)

    assert [hit.id for hit in deduped] == [sentence.id, standard.id]
    assert dropped == {}
