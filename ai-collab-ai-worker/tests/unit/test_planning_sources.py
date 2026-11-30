"""P5 规划来源范围与种子字段透传。"""

from __future__ import annotations

import asyncio
import uuid

from ai_collab_worker.contract.planning import PlanContext, PlanLimits, PlanMode, PlanSource
from ai_collab_worker.planning.sources import PlanningRetriever, SourceRegistry


def _context(
    *,
    selected: tuple[uuid.UUID, ...],
    visible: tuple[uuid.UUID, ...],
    seed: PlanSource | None = None,
) -> PlanContext:
    return PlanContext(
        plan_id=uuid.uuid4(),
        attempt_id=uuid.uuid4(),
        project_id=uuid.uuid4(),
        user_id=uuid.uuid4(),
        mode=PlanMode.FULL_GENERATION,
        title="发布计划",
        goal="完成上线",
        plan_start_date="2026-12-01",
        plan_due_date="2026-12-31",
        max_task_count=2,
        selected_document_ids=selected,
        visible_document_ids=visible,
        seed_sources=(seed,) if seed else (),
        limits=PlanLimits(
            max_sources=4,
            source_codepoint_budget=8000,
            max_detail_batch_size=4,
            max_tool_calls=1,
            deadline_ms=60000,
        ),
    )


def test_seed_source_keeps_body_snapshot_id() -> None:
    snapshot = uuid.uuid4()
    document = uuid.uuid4()
    seed = PlanSource(
        ref="S1",
        document_id=document,
        chunk_no=0,
        content_hash="a" * 64,
        body_snapshot_id=snapshot,
        excerpt="发布规范",
    )
    registry = SourceRegistry(_context(selected=(), visible=(document,), seed=seed))
    report = registry.reports()[0]
    assert report.body_snapshot_id == snapshot


def test_tool_retrieval_defaults_to_selected_documents() -> None:
    selected = uuid.uuid4()
    other = uuid.uuid4()
    seen: list[tuple[uuid.UUID, ...]] = []

    class Pipeline:
        async def execute(self, request: object, *, bearer_token: str) -> object:
            _ = bearer_token
            seen.append(request.visible_document_ids)  # type: ignore[attr-defined]
            return type("Response", (), {"hits": ()})()

    context = _context(selected=(selected,), visible=(selected, other))
    retriever = PlanningRetriever(Pipeline())  # type: ignore[arg-type]

    asyncio.run(retriever.search(context, query="发布", top_k=3, bearer_token="token"))
    assert seen == [(selected,)]
