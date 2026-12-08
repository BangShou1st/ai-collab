"""Dev-safe regressions for generic technical identifier routing and filter parsing."""

from __future__ import annotations

import asyncio

import pytest

from ai_collab_worker.retrieval.query.filters import parse as parse_filters
from ai_collab_worker.retrieval.query.models import IllegalArgumentException, RetrievalStrategy
from ai_collab_worker.retrieval.query.routing import QueryRouter, contains_exact_identifier


@pytest.mark.parametrize(
    "identifier",
    [
        "/v2/tasks/{taskId}/complete",
        "KnowledgeSearchPipeline",
        "retry_count",
        "runtime.pool.max_workers",
        "cache:document:index",
    ],
)
def test_exact_identifier_recognizes_generic_technical_syntax(identifier: str) -> None:
    assert contains_exact_identifier(f"inspect {identifier} behavior")


@pytest.mark.parametrize(
    "query",
    [
        "Review the project plan and next steps",
        "A team can review the design after lunch",
        "plain.language",
        "one:two",
    ],
)
def test_identifier_precision_guard_ignores_ordinary_prose(query: str) -> None:
    assert not contains_exact_identifier(query)


def test_multisegment_colon_key_stays_semantic_text_and_routes_exact() -> None:
    query = "inspect cache:document:index"

    parsed = parse_filters(query)
    decision = asyncio.run(QueryRouter().route(query))

    assert parsed.filters == ()
    assert "cache:document:index" in parsed.semantic_query
    assert decision.strategy is RetrievalStrategy.HYBRID
    assert decision.structured_query.filters == ()


def test_known_metadata_filter_still_parses_and_unknown_spaced_field_still_rejects() -> None:
    parsed = parse_filters("status: active")
    assert len(parsed.filters) == 1
    assert parsed.filters[0].field == "status"
    assert parsed.filters[0].value == "active"

    with pytest.raises(IllegalArgumentException):
        parse_filters("customField: value")
