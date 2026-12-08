"""``ai-eval`` 命令行：canonical JSON、SHA-256 指纹、校验与 memory 离线评测。

``canonicalize`` / ``fingerprint`` / ``verify`` 的命令与退出码由
``ai-collab-ai-worker/README.md`` §7 固定：

- ``canonicalize INPUT [-o FILE]``：输出 canonical 字节（无尾随换行），给 ``-o`` 时写文件；
- ``fingerprint INPUT [--json]``：``sha256=<hex> cases=<n>``，``--json`` 输出单行 JSON；
- ``verify INPUT --sha256 <hex>``：匹配打印 ``OK <hex>``；不匹配退出码 3；
- ``memory SET [--json] [--output FILE] [--matcher exact|semantic]``：Memory 候选离线评测
  （**只有 replay**）：进程内复用 ``parse_candidates``，输出 precision/recall/
  candidateAgreement/duplicateRate/schemaPassRate/confidence；``--matcher exact`` 为默认旧
  行为，``semantic`` 显式启用 D7 词面代理并写 ``matchAudit``（precision/recall 仅诊断）；
- ``memory-arms SET [--json] [--output FILE] [--measure-latency --runs N]``：三组跨会话
  记忆对照骨架（D7-B）：A/B 本地镜像诊断，C DREAMING 未实现 → NOT_VERIFIED；门禁
  NOT_EVALUATED（用法见 ``tests/fixtures/memory_arms/``）；
- ``--evidence LABEL --quality-claim LABEL [--model NAME]``（memory，D10）：
  显式覆盖证据标签与质量声明；默认值保持冻结核不变，空标签退出码 2；真实模型运行必须显式
  传 ``LIVE_VERIFIED``；
- 输入不合法退出码 2（stderr 一行 ``invalid dataset: ...``），任何异常都不打印 traceback。
"""

from __future__ import annotations

import argparse
import io
import json
import os
import sys
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Any, Final

from ai_collab_worker.eval import dev_collab_rag as dev_collab_eval
from ai_collab_worker.eval import e1_duretrieval as e1_eval
from ai_collab_worker.eval import e2_rag as e2_eval
from ai_collab_worker.eval import memory as memory_eval
from ai_collab_worker.eval import memory_arms as memory_arms_eval
from ai_collab_worker.eval.canonical import (
    DatasetError,
    canonicalize_cases,
    canonicalize_document,
    canonicalize_path,
    digest,
    load_dataset,
)

#: 成功。
EXIT_OK: Final[int] = 0
#: 输入不合法、无法读取等可预期失败（CI 用来区分"数据坏了"与"指纹不对"）。
EXIT_INVALID_INPUT: Final[int] = 2
#: 指纹不匹配（``verify`` 专用）。
EXIT_DIGEST_MISMATCH: Final[int] = 3


def main(argv: Sequence[str] | None = None) -> int:
    """CLI 入口；返回进程退出码（console script 会交给 ``sys.exit``）。"""

    parser = _build_parser()
    args = parser.parse_args(argv)
    command: str | None = args.command
    if command is None:
        parser.print_usage(sys.stderr)
        print(
            "ai-eval: 需要子命令（canonicalize / fingerprint / verify / memory / memory-arms）",
            file=sys.stderr,
        )
        return EXIT_INVALID_INPUT

    try:
        if command == "canonicalize":
            return _run_canonicalize(args.input, args.output)
        if command == "fingerprint":
            return _run_fingerprint(args.input, args.json_output)
        if command == "verify":
            return _run_verify(args.input, args.expected_digest)
        if command == "memory":
            return _run_memory(args)
        if command == "memory-arms":
            return _run_memory_arms(args)
        if command == "e2-rag":
            return _run_e2_rag(args)
        if command == "e1-duretrieval":
            return _run_e1_duretrieval(args)
        if command == "dev-collab-rag":
            return _run_dev_collab_rag(args)
        print(f"ai-eval: 未知子命令 {command!r}", file=sys.stderr)
        return EXIT_INVALID_INPUT
    except DatasetError as exc:
        print(f"invalid dataset: {exc}", file=sys.stderr)
        return EXIT_INVALID_INPUT
    except OSError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return EXIT_INVALID_INPUT
    except Exception as exc:  # CLI 边界：任何异常都收敛成一行 stderr + 退出码 2
        print(f"error: {type(exc).__name__}: {exc}", file=sys.stderr)
        return EXIT_INVALID_INPUT


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="ai-eval",
        description="冻结评测集的 canonical JSON、SHA-256 指纹与 memory 离线评测",
    )
    subparsers = parser.add_subparsers(dest="command", metavar="COMMAND")

    canonicalize = subparsers.add_parser("canonicalize", help="输出 canonical JSON 字节")
    canonicalize.add_argument("input", metavar="INPUT", type=Path)
    canonicalize.add_argument(
        "-o",
        "--output",
        metavar="FILE",
        type=Path,
        default=None,
        help="写入文件而不是 stdout（精确字节，无尾随换行）",
    )

    fingerprint = subparsers.add_parser("fingerprint", help="输出 canonical 字节的 SHA-256")
    fingerprint.add_argument("input", metavar="INPUT", type=Path)
    fingerprint.add_argument(
        "--json",
        action="store_true",
        dest="json_output",
        help="输出单行 JSON：{bytes,cases,sha256}",
    )

    verify = subparsers.add_parser("verify", help="校验给定 SHA-256 摘要")
    verify.add_argument("input", metavar="INPUT", type=Path)
    verify.add_argument(
        "--sha256",
        metavar="HEX",
        dest="expected_digest",
        required=True,
        help="期望的 SHA-256 十六进制摘要",
    )

    memory = subparsers.add_parser(
        "memory",
        help="Memory 候选评测：precision / recall / 一致率 / 重复率（replay）",
    )
    memory.add_argument("input", metavar="SET", type=Path)
    memory.add_argument(
        "--json",
        action="store_true",
        dest="json_output",
        help="输出 canonical JSON 报告（含 sha256）而不是人类摘要",
    )
    memory.add_argument(
        "-o",
        "--output",
        metavar="FILE",
        type=Path,
        default=None,
        help="写入文件而不是 stdout（精确字节）",
    )
    memory.add_argument(
        "--matcher",
        choices=(memory_eval.MATCHER_EXACT, memory_eval.MATCHER_SEMANTIC),
        default=memory_eval.MATCHER_EXACT,
        help="标题匹配口径：exact=旧行为（默认）；semantic=D7 确定性词面代理（仅诊断）",
    )
    _add_evidence_options(memory)

    memory_arms = subparsers.add_parser(
        "memory-arms",
        help="三组跨会话记忆对照骨架：A/B 本地镜像诊断，C DREAMING NOT_VERIFIED",
    )
    memory_arms.add_argument("input", metavar="SET", type=Path)
    memory_arms.add_argument(
        "--json",
        action="store_true",
        dest="json_output",
        help="输出 canonical JSON 报告（含 sha256）而不是人类摘要",
    )
    memory_arms.add_argument(
        "-o",
        "--output",
        metavar="FILE",
        type=Path,
        default=None,
        help="写入文件而不是 stdout（精确字节）",
    )
    memory_arms.add_argument(
        "--measure-latency",
        action="store_true",
        dest="measure_latency",
        help="开启本地检索耗时采样（默认不测，保证报告逐字节稳定；结果仅本地、非生产）",
    )
    memory_arms.add_argument(
        "--runs",
        metavar="N",
        type=int,
        default=20,
        help="--measure-latency 时每条 case 的重复次数，默认 20",
    )

    e2_rag = subparsers.add_parser(
        "e2-rag",
        help="P2 E2 39 题泛化评测：校验冻结语料 SHA-256 或调用 /v1/knowledge/search 计分",
    )
    e2_rag.add_argument("--fixtures", type=Path, required=True, help="冻结语料清单所在目录")
    e2_rag.add_argument(
        "--source-manifest",
        type=Path,
        default=None,
        dest="source_manifest",
        help="可选 source-manifest.json，用于二级 SHA-256 校验",
    )
    e2_rag.add_argument("--verify-only", action="store_true", dest="verify_only")
    e2_rag.add_argument("--search-url", default=None, dest="search_url")
    e2_rag.add_argument("--token-file", type=Path, default=None, dest="token_file")
    e2_rag.add_argument("--project-id", default="22222222-2222-4222-8222-222222222222")
    e2_rag.add_argument("--user-id", default="11111111-1111-4111-8111-111111111111")
    e2_rag.add_argument("--strategy", default="HYBRID")
    e2_rag.add_argument("--rerank", default="HEURISTIC")
    e2_rag.add_argument("--embedding-model", default="qwen3-embedding:0.6b")
    e2_rag.add_argument("--pgvector-version", default="0.8.6")
    e2_rag.add_argument("-o", "--output", metavar="FILE", type=Path, default=None)

    e1_du = subparsers.add_parser(
        "e1-duretrieval",
        help="P2 E1 DuRetrieval 10 万语料评测（离线清单校验与在线 PG HNSW 对照）",
    )
    e1_du.add_argument("--manifest", type=Path, required=True, help="sample-manifest.json 路径")
    e1_du.add_argument("--corpus-jsonl", type=Path, default=None, dest="corpus_jsonl")
    e1_du.add_argument("--limit", type=int, default=None)
    e1_du.add_argument("-o", "--output", metavar="FILE", type=Path, default=None)

    dev_collab = subparsers.add_parser(
        "dev-collab-rag",
        help=(
            "RAG-DEV-EVAL-2026-12-07：dev-collab-rag-v1 72 题专项评测"
            "（清单校验 / Arm 1-6 检索消融 / 端砚端到端生成）"
        ),
    )
    dev_collab.add_argument(
        "--fixtures",
        type=Path,
        required=True,
        help="dev-collab-rag-v1 冻结语料与清单所在目录",
    )
    dev_collab.add_argument(
        "--verify-only",
        action="store_true",
        dest="verify_only",
        help="只校验三份冻结清单（canonical JSON / SHA-256 / Schema / 题数分布）",
    )
    dev_collab.add_argument(
        "--split",
        choices=("dev", "holdout", "all"),
        default="dev",
        help="评测 split；holdout 只输出聚合摘要（信息隔离），默认 dev",
    )
    dev_collab.add_argument(
        "--arms",
        default=",".join(dev_collab_eval.DEFAULT_ARMS),
        help=(
            "逗号分隔的消融臂；可选 "
            + ", ".join(dev_collab_eval.ALL_ARMS)
            + "（Stage 1 用 Arm 1-4，Stage 3 用 Arm 1-5）"
        ),
    )
    dev_collab.add_argument(
        "--search-url",
        default=None,
        dest="search_url",
        help="真实 /v1/knowledge/search 端点；缺省则只做清单校验",
    )
    dev_collab.add_argument(
        "--token-file",
        type=Path,
        default=None,
        dest="token_file",
        help="检索端点 Bearer 令牌文件（内容只读入内存，不回显）",
    )
    dev_collab.add_argument(
        "--project-id",
        default="22222222-2222-4222-8222-222222222222",
        dest="project_id",
    )
    dev_collab.add_argument(
        "--user-id",
        default="11111111-1111-4111-8111-111111111111",
        dest="user_id",
    )
    dev_collab.add_argument(
        "--seed",
        type=int,
        default=dev_collab_eval.DEFAULT_SEED,
        help=f"固定随机种子，默认 {dev_collab_eval.DEFAULT_SEED}",
    )
    dev_collab.add_argument(
        "--no-best-of-n-rerun",
        action="store_true",
        dest="no_best_of_n_rerun",
        help="单轮评测，禁止重跑挑高分（Stage 3 盲测强制）",
    )
    dev_collab.add_argument(
        "--iterative-scan",
        choices=dev_collab_eval.ITERATIVE_SCAN_MODES,
        default=None,
        dest="iterative_scan",
        help="T5-ACL-IterScan 子实验：固定 hnsw.iterative_scan 取值",
    )
    dev_collab.add_argument(
        "--generate",
        action="store_true",
        dest="generate",
        help="对核心对比臂跑书生端砚端到端生成（凭据只从环境变量读取）",
    )
    dev_collab.add_argument(
        "--generator-model",
        default=dev_collab_eval.GENERATOR_MODEL,
        dest="generator_model",
    )
    dev_collab.add_argument(
        "--embedding-model",
        default="qwen3-embedding:0.6b",
        dest="embedding_model",
    )
    dev_collab.add_argument(
        "--pgvector-version",
        default="0.8.6",
        dest="pgvector_version",
    )
    dev_collab.add_argument(
        "--output-dir",
        type=Path,
        default=None,
        dest="output_dir",
        help="结果目录（默认 docs/benchmark/<日期>-dev-collab-rag-benchmark/）",
    )
    dev_collab.add_argument(
        "-o",
        "--output",
        metavar="FILE",
        type=Path,
        default=None,
        help="verify-only 时的报告文件（精确 canonical 字节）",
    )
    return parser


def _add_evidence_options(parser: argparse.ArgumentParser) -> None:
    """D10：给 memory 增加显式证据标签参数（默认值保持不变）。"""

    parser.add_argument(
        "--evidence",
        metavar="LABEL",
        default=None,
        help="显式证据标签（如 LIVE_VERIFIED）；默认沿用冻结核标签",
    )
    parser.add_argument(
        "--quality-claim",
        metavar="LABEL",
        dest="quality_claim",
        default=None,
        help="显式质量声明（如 QUALITY_OK）；默认 NOT_VERIFIED",
    )
    parser.add_argument(
        "--model",
        metavar="NAME",
        default=None,
        help="写入报告的模型名（可选元数据）",
    )


def _run_canonicalize(input_path: Path, output_path: Path | None) -> int:
    data = canonicalize_path(input_path)
    if output_path is None:
        _write_stdout(data)
    else:
        output_path.write_bytes(data)
    return EXIT_OK


def _run_fingerprint(input_path: Path, json_output: bool) -> int:
    cases = load_dataset(input_path)
    data = canonicalize_cases(cases)
    sha256 = digest(data)
    if json_output:
        payload = {"bytes": len(data), "cases": len(cases), "sha256": sha256}
        line = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        _write_stdout(line.encode("utf-8"))
    else:
        print(f"sha256={sha256} cases={len(cases)}")
    return EXIT_OK


def _run_verify(input_path: Path, expected_digest: str) -> int:
    expected = expected_digest.strip().lower()
    cases = load_dataset(input_path)
    data = canonicalize_cases(cases)
    actual = digest(data)
    if actual != expected:
        print("sha256 mismatch", file=sys.stderr)
        print(f"expected sha256={expected}", file=sys.stderr)
        print(f"actual   sha256={actual}", file=sys.stderr)
        return EXIT_DIGEST_MISMATCH
    print(f"OK {actual}")
    return EXIT_OK


def _run_memory(args: argparse.Namespace) -> int:
    cases = memory_eval.load_memory_set(args.input)
    report = memory_eval.evaluate(cases, matcher=args.matcher)
    document = memory_eval.seal_report(
        memory_eval.report_document(
            report,
            evidence=_cli_label(args.evidence, "--evidence"),
            quality_claim=_cli_label(args.quality_claim, "--quality-claim"),
            model=_cli_label(args.model, "--model"),
        )
    )
    payload = (
        canonicalize_document(document)
        if args.json_output
        else _memory_summary_text(report, document)
    )
    output_path: Path | None = args.output
    if output_path is None:
        _write_stdout(payload)
    else:
        output_path.write_bytes(payload)
    return EXIT_OK


def _run_memory_arms(args: argparse.Namespace) -> int:
    if not isinstance(args.runs, int) or not 1 <= args.runs <= 1000:
        raise DatasetError("--runs 必须在 1–1000 之间")
    dataset = memory_arms_eval.load_memory_arms(args.input)
    report = memory_arms_eval.evaluate_memory_arms(
        dataset,
        measure_latency=args.measure_latency,
        runs=args.runs,
    )
    document = memory_arms_eval.seal_report(memory_arms_eval.report_document(report))
    payload = (
        canonicalize_document(document)
        if args.json_output
        else _memory_arms_summary_text(report, document)
    )
    output_path: Path | None = args.output
    if output_path is None:
        _write_stdout(payload)
    else:
        output_path.write_bytes(payload)
    return EXIT_OK


def _cli_label(value: object, flag: str) -> str | None:
    """CLI 边界校验：空标签直接退出码 2，不进入报告。"""

    if value is None:
        return None
    if not isinstance(value, str):
        raise DatasetError(f"{flag} 必须是字符串")
    cleaned = value.strip()
    if not cleaned:
        raise DatasetError(f"{flag} 不能为空")
    return cleaned


def _memory_arms_summary_text(
    report: memory_arms_eval.MemoryArmsReport, document: Mapping[str, Any]
) -> bytes:
    """人类可读摘要；不打印记忆正文。"""

    lines = [
        f"memory-arms cases={report.case_count} memories={report.memory_count} "
        f"projects={report.project_count} sessions={report.session_count}",
    ]
    for arm in report.arms:
        if arm.arm == memory_arms_eval.ARM_DREAMING:
            lines.append(f"{arm.arm}: status=NOT_VERIFIED（未实现，不得用 stub 冒充）")
            continue
        lines.append(
            f"{arm.arm}: status={arm.status} recallAtK={arm.recall_at_k:.6f} "
            f"citationValidityRate={_format_optional_rate(arm.citation_validity_rate)} "
            f"conflictMisuseRate={_format_optional_rate(arm.conflict_misuse_rate)} "
            f"revocationLeaks={arm.revocation_leaks} "
            f"crossProjectLeaks={arm.cross_project_leaks}"
        )
    lines.append(f"gate={document['gate']['status']} reason={document['gate']['reason']}")
    lines.append(f"evidence={document['evidence']} qualityClaim={document['qualityClaim']}")
    lines.append(f"limitations: {document['limitations']}")
    lines.append(f"sha256={document['sha256']}")
    return ("\n".join(lines) + "\n").encode("utf-8")


def _format_optional_rate(value: float | str | int) -> str:
    return f"{value:.6f}" if isinstance(value, float) else str(value)


def _memory_summary_text(
    report: memory_eval.MemoryEvalReport, document: Mapping[str, Any]
) -> bytes:
    """人类可读摘要；不含候选正文与快照内容。"""

    aggregate = document["aggregate"]
    lines = [
        f"scorer=replay cases={len(report.cases)}",
        f"precision={report.precision:.6f} recall={report.recall:.6f} "
        f"candidateAgreement={report.candidate_agreement:.6f} "
        f"duplicateRate={report.duplicate_rate:.6f}",
        f"schemaPassRate={report.schema_pass_rate:.6f} "
        f"candidates={aggregate['candidates']} confidence={report.confidence}",
        f"invalidSource={aggregate['invalidSource']} invalidDedupe={aggregate['invalidDedupe']} "
        f"evidence={document['evidence']} qualityClaim={document['qualityClaim']}",
        f"limitations: {document['limitations']}",
    ]
    if document.get("matcher") == memory_eval.MATCHER_SEMANTIC:
        lines.insert(
            1,
            f"matcher=semantic audit={len(document.get('matchAudit', []))}"
            "（precision/recall 仅诊断，不设门禁）",
        )
    for case, outcome in report.cases:
        actual = "pass" if outcome.schema_pass else f"fail({outcome.reason})"
        lines.append(
            f"case {case.id}: judged={len(case.judgement)} actual={actual} "
            f"candidates={outcome.candidates} matched={outcome.matched} "
            f"duplicates={outcome.duplicates} invalidSource={outcome.invalid_source} "
            f"invalidDedupe={outcome.invalid_dedupe}"
        )
    lines.append(f"sha256={document['sha256']}")
    return ("\n".join(lines) + "\n").encode("utf-8")


def _run_e2_rag(args: argparse.Namespace) -> int:
    import asyncio
    import uuid

    import httpx

    from ai_collab_worker.contract.knowledge_search import (
        KnowledgeSearchRequest,
        KnowledgeSearchResponse,
        RerankMode,
        RetrievalStrategy,
    )

    dataset = e2_eval.load_and_verify_e2_dataset(
        args.fixtures, source_manifest=args.source_manifest
    )
    if args.verify_only or not args.search_url:
        summary = {
            "verified": True,
            "documents": len(dataset.documents),
            "questions": len(dataset.questions),
            "facts": sum(len(q.facts) for q in dataset.questions),
            "manifestSha256": dataset.manifest_digests,
        }
        payload = canonicalize_document(summary)
        _emit_output(payload, args.output)
        return EXIT_OK

    token = (
        args.token_file.read_text(encoding="utf-8").strip() if args.token_file is not None else ""
    )
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    search_url = str(args.search_url).rstrip("/")

    async def _run() -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=30.0) as client:

            async def _search(req: KnowledgeSearchRequest) -> KnowledgeSearchResponse:
                resp = await client.post(
                    search_url,
                    headers=headers,
                    json=req.model_dump(by_alias=True, mode="json"),
                )
                resp.raise_for_status()
                return KnowledgeSearchResponse.model_validate(resp.json())

            return await e2_eval.run_e2_eval(
                dataset,
                search_runner=_search,
                project_id=uuid.UUID(args.project_id),
                user_id=uuid.UUID(args.user_id),
                strategy=RetrievalStrategy(args.strategy),
                rerank=RerankMode(args.rerank),
                embedding_model=str(args.embedding_model),
                pgvector_version=str(args.pgvector_version),
            )

    report = asyncio.run(_run())
    _emit_output(canonicalize_document(report), args.output)
    return EXIT_OK if report["gate"]["passed"] else EXIT_DIGEST_MISMATCH


def _run_e1_duretrieval(args: argparse.Namespace) -> int:
    queries = e1_eval.load_sample_queries(args.manifest, limit=args.limit)
    corpus_count: int | None = None
    if args.corpus_jsonl is not None:
        corpus_count = sum(
            1 for _ in e1_eval.iter_corpus_passages(args.corpus_jsonl, limit=args.limit)
        )
    summary: dict[str, Any] = {
        "benchmark": "P2-E1-DURETRIEVAL-PREFLIGHT",
        "sampledQueries": len(queries),
        "uniqueRelevantPids": len({pid for q in queries for pid in q.relevant_pids}),
    }
    if corpus_count is not None:
        summary["corpusPassages"] = corpus_count
    _emit_output(canonicalize_document(summary), args.output)
    return EXIT_OK


def _default_output_dir() -> Path:
    """``docs/benchmark/<执行日>-dev-collab-rag-benchmark/``（规格书 §8 交付物 4）。"""

    import datetime as dt

    repo_root = Path(__file__).resolve().parents[4]
    stamp = dt.datetime.now(dt.UTC).date().isoformat()
    return repo_root / "docs" / "benchmark" / f"{stamp}-dev-collab-rag-benchmark"


def _parse_arms(raw: object) -> tuple[str, ...]:
    if not isinstance(raw, str) or not raw.strip():
        raise DatasetError("--arms 必须是非空逗号分隔字符串")
    arms = tuple(item.strip() for item in raw.split(",") if item.strip())
    unknown = [arm for arm in arms if arm not in dev_collab_eval.ALL_ARMS]
    if unknown:
        raise DatasetError(
            f"--arms 含未知消融臂: {', '.join(unknown)}；可选 {', '.join(dev_collab_eval.ALL_ARMS)}"
        )
    return arms


def _run_dev_collab_rag(args: argparse.Namespace) -> int:
    import asyncio
    import uuid

    import httpx

    from ai_collab_worker.contract.knowledge_search import (
        KnowledgeSearchRequest,
        KnowledgeSearchResponse,
    )

    dataset = dev_collab_eval.load_and_verify_dataset(args.fixtures)
    if args.verify_only or not args.search_url:
        payload = canonicalize_document(dev_collab_eval.verify_dataset(args.fixtures))
        _emit_output(payload, args.output)
        return EXIT_OK

    arms = _parse_arms(args.arms)
    specs = dev_collab_eval.build_arm_specs(arms)
    splits = ("dev", "holdout") if args.split == "all" else (str(args.split),)
    token = (
        args.token_file.read_text(encoding="utf-8").strip() if args.token_file is not None else ""
    )
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    search_url = str(args.search_url).rstrip("/")
    project_id = uuid.UUID(str(args.project_id))
    user_id = uuid.UUID(str(args.user_id))
    output_dir = args.output_dir if args.output_dir is not None else _default_output_dir()

    generator_config = dev_collab_eval.build_generator_config(model=str(args.generator_model))
    generator_key = ""
    if args.generate:
        try:
            generator_key = dev_collab_eval.secret_from_env(dev_collab_eval.ENV_GENERATOR_API_KEY)
        except dev_collab_eval.GenerationCredentialError as exc:
            print(f"error: {exc}", file=sys.stderr)
            return EXIT_INVALID_INPUT

    async def _run() -> dict[str, Any]:
        results: list[Any] = []
        generations: list[Any] = []
        async with httpx.AsyncClient(timeout=120.0) as client:

            async def _search(req: KnowledgeSearchRequest) -> KnowledgeSearchResponse:
                resp = await client.post(
                    search_url,
                    headers=headers,
                    json=req.model_dump(by_alias=True, mode="json"),
                )
                resp.raise_for_status()
                return KnowledgeSearchResponse.model_validate(resp.json())

            for split in splits:
                for question in dataset.questions_of(split):
                    for spec in specs:
                        if spec.arm == dev_collab_eval.ARM2_LEXICAL_ONLY:
                            # 词法臂需要 store 直连；HTTP 端点无法只走词法路，如实标记跳过。
                            continue
                        row = await dev_collab_eval.evaluate_question_arm(
                            question,
                            spec,
                            dataset,
                            search_runner=_search,
                            project_id=project_id,
                            user_id=user_id,
                        )
                        results.append(row)

        if args.generate and generator_key:
            async with httpx.AsyncClient(timeout=300.0) as gen_client:
                by_question: dict[str, dict[str, Any]] = {}
                for row in results:
                    by_question.setdefault(row.question_id, {})[row.arm] = row
                for question in dataset.questions:
                    if question.dataset_split not in splits:
                        continue
                    for arm in (
                        dev_collab_eval.ARM1_DENSE_ONLY,
                        dev_collab_eval.ARM5_ROUTER_FIXED,
                    ):
                        arm_row = by_question.get(question.id, {}).get(arm)
                        sources = list(arm_row.sources) if arm_row is not None else []
                        visible = frozenset(
                            doc.filename
                            for doc in dataset.documents
                            if doc.document_id in {source.document_id for source in sources}
                        )
                        if arm_row is None:
                            payload = {
                                "answer": "",
                                "status": "RETRIEVAL_RESULT_MISSING",
                                "errorReason": "retrieval_result_missing",
                                "model": str(args.generator_model),
                            }
                        elif not sources:
                            payload = {
                                "answer": "",
                                "status": "SKIPPED_NO_SOURCES",
                                "errorReason": "no_retrieved_sources",
                                "model": str(args.generator_model),
                            }
                        else:
                            try:
                                payload = await dev_collab_eval.call_generator(
                                    question,
                                    sources,
                                    config=generator_config,
                                    api_key=generator_key,
                                    client=gen_client,
                                    project_id=project_id,
                                )
                            except Exception as exc:
                                status_code = getattr(
                                    getattr(exc, "response", None), "status_code", None
                                )
                                error_reason = type(exc).__name__
                                if isinstance(status_code, int):
                                    error_reason += f"_HTTP_{status_code}"
                                payload = {
                                    "answer": "",
                                    "status": "GENERATION_FAILED",
                                    "errorReason": error_reason,
                                    "model": str(args.generator_model),
                                }
                        generations.append(
                            dev_collab_eval.build_generation_record(
                                question,
                                arm,
                                payload,
                                visible_filenames=visible,
                                system_prompt=str(payload.get("systemPrompt") or ""),
                            )
                        )

        arm6_status: str | None = None
        if dev_collab_eval.ARM6_ARM5_RERANK in arms:
            arm6_status = dev_collab_eval.ARM6_SKIPPED

        disclosures = dev_collab_eval.build_disclosures(
            seed=int(args.seed),
            no_best_of_n_rerun=bool(args.no_best_of_n_rerun),
            arms=list(arms),
            embedding_model=str(args.embedding_model),
            generator_model=str(args.generator_model),
            generator_provider=(
                os.environ.get(dev_collab_eval.ENV_GENERATOR_PROVIDER, "").strip()
                or dev_collab_eval.GENERATOR_PROVIDER_ID
            ),
            pgvector_version=str(args.pgvector_version),
            arm6_status=arm6_status,
        )

        written: dict[str, Path] = {}
        for split in splits:
            split_rows = [row for row in results if row.dataset_split == split]
            split_generations = [row for row in generations if row.dataset_split == split]
            written.update(
                dev_collab_eval.write_outputs(
                    output_dir,
                    split=split,
                    results=split_rows,
                    generation=split_generations,
                    disclosures=disclosures,
                )
            )
        return {"written": {key: str(value) for key, value in written.items()}}

    outcome = asyncio.run(_run())
    print(
        canonicalize_document(outcome).decode("utf-8"),
        file=sys.stderr,
    )
    return EXIT_OK


def _emit_output(payload: bytes, output_path: Path | None) -> None:
    if output_path is None:
        _write_stdout(payload)
    else:
        output_path.write_bytes(payload)


def _write_stdout(data: bytes) -> None:
    """把字节精确写到 stdout（不追加换行）。

    优先写 ``sys.stdout.buffer``：Windows 控制台的文本层默认是 GBK/CP1252，直接写文本
    会把 canonical JSON 里的中文压成别的编码，破坏跨语言字节一致性。
    """

    if isinstance(sys.stdout, io.TextIOWrapper):
        sys.stdout.buffer.write(data)
        sys.stdout.flush()
        return
    sys.stdout.write(data.decode("utf-8"))
    sys.stdout.flush()


if __name__ == "__main__":
    raise SystemExit(main())
