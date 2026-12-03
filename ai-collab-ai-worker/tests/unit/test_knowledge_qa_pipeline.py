"""问答流对检索拒绝的错误透明度回归。"""

from __future__ import annotations

import asyncio
import json
import logging
import uuid
from typing import cast

import pytest

from ai_collab_worker.contract.knowledge_qa import KnowledgeQaRequest
from ai_collab_worker.contract.knowledge_search import RerankMode, SearchRejectedError
from ai_collab_worker.models.kernel import ModelKernel
from ai_collab_worker.prompts.store import PromptStore
from ai_collab_worker.qa.pipeline import KnowledgeQaPipeline
from ai_collab_worker.retrieval.pipeline import (
    CODE_INDEX_GENERATION_UNAVAILABLE,
    CODE_RERANK_UNAVAILABLE,
    CODE_RETRIEVAL_DENSE_UNAVAILABLE,
    CODE_RETRIEVAL_LEXICAL_UNAVAILABLE,
)


@pytest.mark.parametrize(
    ("code", "expected_message"),
    [
        (
            CODE_RETRIEVAL_DENSE_UNAVAILABLE,
            "知识库向量检索服务暂不可用，请确认向量模型服务已启动并可用",
        ),
        (CODE_RETRIEVAL_LEXICAL_UNAVAILABLE, "知识库全文检索暂不可用，请稍后重试"),
        (CODE_RERANK_UNAVAILABLE, "重排模型服务暂不可用，请检查管理台重排配置"),
        (CODE_INDEX_GENERATION_UNAVAILABLE, "项目文档索引尚未就绪，请先确认文档已解析完成"),
        ("OTHER_REJECTION", "检索拒绝的安全提示"),
    ],
)
def test_stream_events_keeps_search_rejection_readable(
    code: str,
    expected_message: str,
    caplog: pytest.LogCaptureFixture,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    pipeline = KnowledgeQaPipeline(
        kernel=cast(ModelKernel, None),
        prompt_store=cast(PromptStore, None),
        search_pipeline=None,
        plan_service=None,
    )
    rejected = SearchRejectedError(
        status=503,
        code=code,
        reason="provider_unavailable",
        message="检索拒绝的安全提示",
    )

    async def reject(
        _request: KnowledgeQaRequest,
        *,
        bearer_token: str,
        emit: asyncio.Queue[bytes | None],
    ) -> None:
        raise rejected

    monkeypatch.setattr(pipeline, "_run", reject)
    request = KnowledgeQaRequest(
        request_id=uuid.uuid4(),
        project_id=uuid.uuid4(),
        user_id=uuid.uuid4(),
        session_id=uuid.uuid4(),
        question="如何检索？",
        visible_document_ids=(uuid.uuid4(),),
        rerank=RerankMode.HEURISTIC,
        deadline_ms=1000,
    )
    caplog.set_level(logging.WARNING, logger="ai_collab_worker.qa.pipeline")

    async def collect() -> list[bytes]:
        return [event async for event in pipeline.stream_events(request, bearer_token="test-token")]

    frames = asyncio.run(collect())
    payload = json.loads(frames[0].decode().split("data: ", maxsplit=1)[1])

    assert len(frames) == 1
    assert payload == {"code": code, "message": expected_message}
    warning_records = [
        record for record in caplog.records if record.name == "ai_collab_worker.qa.pipeline"
    ]
    assert len(warning_records) == 1
    assert warning_records[0].levelno == logging.WARNING
    assert f"code={code} reason=provider_unavailable status=503" in warning_records[0].getMessage()
