"""规划来源注册表与本地检索。

Python 只使用 Java 下发的可见文档范围；来源正文进入提示词前有码点预算，回传 Java 时只带身份
与摘录，最终正文/哈希由 Java 数据库重验。
"""

from __future__ import annotations

import json
import logging
import uuid
from dataclasses import dataclass
from typing import Any, Final

from ai_collab_worker.contract.common import AppError
from ai_collab_worker.contract.knowledge_search import (
    HeadingFilter,
    KnowledgeSearchRequest,
    QueryRole,
    RerankMode,
    RetrievalStrategy,
    SearchHit,
    SearchIntent,
    SearchQuery,
    SearchRejectedError,
)
from ai_collab_worker.contract.planning import (
    PlanContext,
    PlanMode,
    PlanSource,
    PlanSourceReport,
)
from ai_collab_worker.retrieval.pipeline import KnowledgeSearchPipeline

logger: Final[logging.Logger] = logging.getLogger(__name__)

MAX_RETRIEVAL_DEADLINE_MS: Final[int] = 30_000
PROMPT_EXCERPT_CHARS: Final[int] = 1_200


@dataclass(frozen=True)
class SourceEntry:
    ref: str
    document_id: uuid.UUID
    chunk_no: int | None
    content_hash: str
    body_snapshot_id: uuid.UUID | None
    filename: str
    heading: str | None
    similarity: float | None
    excerpt: str
    reportable: bool

    def report(self) -> PlanSourceReport:
        return PlanSourceReport(
            ref=self.ref,
            document_id=self.document_id,
            chunk_no=self.chunk_no or 0,
            content_hash=self.content_hash,
            body_snapshot_id=self.body_snapshot_id,
            filename=self.filename,
            heading=self.heading,
            similarity=self.similarity,
            excerpt=self.excerpt,
        )


class SourceRegistry:
    def __init__(self, context: PlanContext) -> None:
        self._max_sources = max(1, min(12, context.limits.max_sources))
        self._remaining = max(0, context.limits.source_codepoint_budget)
        self._entries: list[SourceEntry] = []
        self._by_key: dict[tuple[uuid.UUID, int | None], SourceEntry] = {}
        self._hashes: set[str] = set()
        for source in context.seed_sources:
            self._add_seed(source)
        if context.mode is PlanMode.PARTIAL_REPAIR and context.base_version is not None:
            self._reserve_base_refs(context)

    def _add_seed(self, source: PlanSource) -> None:
        if len(self._entries) >= self._max_sources:
            return
        key = (source.document_id, source.chunk_no)
        if key in self._by_key or source.content_hash.lower() in self._hashes:
            return
        excerpt = _consume(source.excerpt, self._remaining)
        self._remaining -= len(excerpt)
        entry = SourceEntry(
            ref=source.ref,
            document_id=source.document_id,
            chunk_no=source.chunk_no,
            content_hash=source.content_hash,
            body_snapshot_id=source.body_snapshot_id,
            filename=source.filename,
            heading=source.heading,
            similarity=source.similarity,
            excerpt=excerpt,
            reportable=True,
        )
        self._entries.append(entry)
        self._by_key[key] = entry
        self._hashes.add(source.content_hash.lower())

    def _reserve_base_refs(self, context: PlanContext) -> None:
        """局部修复保留基准版本已占用的 ref；新来源只使用剩余编号。"""

        assert context.base_version is not None
        for source in context.base_version.draft.sources:
            key = (source.document_id, None)
            self._by_key.setdefault(
                key,
                SourceEntry(
                    ref=source.ref,
                    document_id=source.document_id,
                    chunk_no=None,
                    content_hash=source.content_hash,
                    body_snapshot_id=None,
                    filename=source.document_name,
                    heading=source.heading,
                    similarity=source.similarity,
                    excerpt="",
                    reportable=False,
                ),
            )
            if source.content_hash:
                self._hashes.add(source.content_hash.lower())
            if all(entry.ref != source.ref for entry in self._entries):
                self._entries.append(
                    SourceEntry(
                        ref=source.ref,
                        document_id=source.document_id,
                        chunk_no=None,
                        content_hash=source.content_hash,
                        body_snapshot_id=None,
                        filename=source.document_name,
                        heading=source.heading,
                        similarity=source.similarity,
                        excerpt=_consume(source.quote_text, self._remaining),
                        reportable=False,
                    )
                )

    @property
    def remaining_budget(self) -> int:
        return self._remaining

    def refs(self) -> frozenset[str]:
        return frozenset(entry.ref for entry in self._entries)

    def reports(self) -> tuple[PlanSourceReport, ...]:
        return tuple(entry.report() for entry in self._entries if entry.reportable)

    def prompt_sources(self) -> tuple[dict[str, Any], ...]:
        return tuple(
            {
                "ref": entry.ref,
                "documentId": str(entry.document_id),
                "filename": entry.filename,
                "heading": entry.heading,
                "similarity": entry.similarity,
                "excerpt": entry.excerpt[:PROMPT_EXCERPT_CHARS],
            }
            for entry in self._entries
        )

    def add_hits(self, hits: tuple[SearchHit, ...]) -> tuple[dict[str, Any], ...]:
        added: list[dict[str, Any]] = []
        for hit in hits:
            if len(self._entries) >= self._max_sources or self._remaining <= 0:
                break
            if (hit.document_id, hit.chunk_no) in self._by_key:
                existing = self._by_key[(hit.document_id, hit.chunk_no)]
                added.append(_hit_prompt(existing.ref, hit, existing.excerpt))
                continue
            if hit.content_hash.lower() in self._hashes:
                continue
            ref = self._next_ref()
            if ref is None:
                break
            excerpt = _consume(hit.content, self._remaining)
            if not excerpt:
                break
            entry = SourceEntry(
                ref=ref,
                document_id=hit.document_id,
                chunk_no=hit.chunk_no,
                content_hash=hit.content_hash,
                body_snapshot_id=hit.body_snapshot_id,
                filename="",
                heading=hit.heading,
                similarity=hit.scores.final,
                excerpt=excerpt,
                reportable=True,
            )
            self._entries.append(entry)
            self._by_key[(hit.document_id, hit.chunk_no)] = entry
            self._hashes.add(hit.content_hash.lower())
            self._remaining -= len(excerpt)
            added.append(_hit_prompt(ref, hit, excerpt))
        return tuple(added)

    def _next_ref(self) -> str | None:
        used = {entry.ref for entry in self._entries}
        for number in range(1, self._max_sources + 1):
            ref = f"S{number}"
            if ref not in used:
                return ref
        return None


class PlanningRetriever:
    def __init__(self, pipeline: KnowledgeSearchPipeline | None) -> None:
        self._pipeline = pipeline

    async def search(
        self,
        context: PlanContext,
        *,
        query: str,
        top_k: int,
        visible_document_ids: tuple[uuid.UUID, ...] | None = None,
        bearer_token: str,
    ) -> tuple[SearchHit, ...]:
        if self._pipeline is None:
            return ()
        visible = (
            self.initial_visible(context)
            if visible_document_ids is None
            else tuple(visible_document_ids)
        )
        if not visible or not query.strip():
            return ()
        top_k = max(1, min(20, top_k))
        request = KnowledgeSearchRequest(
            request_id=uuid.uuid4(),
            project_id=context.project_id,
            user_id=context.user_id,
            intent=SearchIntent.PLANNING_TOOL_LOOKUP,
            strategy=RetrievalStrategy.HYBRID,
            queries=(SearchQuery(text=query[:2000], role=QueryRole.PRIMARY),),
            original_query=query[:2000],
            visible_document_ids=visible,
            top_k=top_k,
            candidate_pool=min(50, max(top_k, top_k * 3)),
            heading_filter=HeadingFilter(),
            rerank=RerankMode.HEURISTIC,
            deadline_ms=min(MAX_RETRIEVAL_DEADLINE_MS, context.limits.deadline_ms),
        )
        try:
            response = await self._pipeline.execute(request, bearer_token=bearer_token)
            return response.hits
        except (SearchRejectedError, AppError) as exc:
            logger.warning("planning retrieval unavailable reason=%s", _safe_reason(exc))
            return ()
        except Exception as exc:
            logger.warning("planning retrieval failed type=%s", type(exc).__name__)
            return ()

    @staticmethod
    def initial_visible(context: PlanContext) -> tuple[uuid.UUID, ...]:
        if context.selected_document_ids:
            selected = set(context.selected_document_ids)
            return tuple(doc for doc in context.visible_document_ids if doc in selected)
        return context.visible_document_ids


def source_queries(context: PlanContext) -> list[str]:
    values = [
        f"{context.title}\n{context.goal}\n{context.constraints}".strip(),
        "关键约束、验收标准、里程碑、依赖与风险",
    ]
    result: list[str] = []
    seen: set[str] = set()
    for value in values:
        if value and value not in seen:
            seen.add(value)
            result.append(value[:2000])
    return result


def _hit_prompt(ref: str, hit: SearchHit, excerpt: str) -> dict[str, Any]:
    return {
        "sourceRef": ref,
        "documentId": str(hit.document_id),
        "chunkNo": hit.chunk_no,
        "filename": "",
        "heading": hit.heading,
        "similarity": hit.scores.final,
        "excerpt": excerpt[:PROMPT_EXCERPT_CHARS],
    }


def _consume(value: str, remaining: int) -> str:
    if remaining <= 0:
        return ""
    return value[:remaining]


def _safe_reason(exc: object) -> str:
    reason = getattr(exc, "reason", None)
    if isinstance(reason, str) and reason:
        return reason
    return type(exc).__name__


def sources_json(registry: SourceRegistry) -> str:
    return json.dumps(registry.prompt_sources(), ensure_ascii=False, separators=(",", ":"))


__all__ = [
    "PlanningRetriever",
    "SourceEntry",
    "SourceRegistry",
    "source_queries",
    "sources_json",
]
