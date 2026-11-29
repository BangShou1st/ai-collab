"""E9：知识问答首 token 延迟（TTFT）实测。

口径（契约 §8.2 / 总方案 §15 E9）：

- 同库同模型同题集，对知识问答流式端点发 N 轮请求，测「POST 发出 → 第一个
  ``event: token``」的间隔，汇总 P50 / P99；
- 本脚本只测**当前中继链路**（Java 中继 → worker ``qa:stream``）。
  迁移前基线（``ed8a0218`` 的 Java 生成路径）若无法在同环境启动，按契约要求
  **如实记录偏差、只报告当前绝对值，不虚构对比数字**（见输出的 ``baseline`` 字段）；
- 前置：``e9_seed.py`` 已把语料上传并等待索引 READY（否则 TTFT 里会混入
  "无检索结果"的退化路径，不是目标口径）。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402

QUESTIONS = [
    "资产管理的审批流程是什么？",
    "服务交接的时限规定是什么？",
    "资产盘点争议如何处理？",
    "技术变更评审需要哪些材料？",
    "审计证据如何管理？",
]


def load_seed() -> tuple[str, str, str]:
    bench = p4_env.bench_dir()
    return (
        (bench / "e9_jwt.txt").read_text(encoding="utf-8").strip(),
        (bench / "e9_project.txt").read_text(encoding="utf-8").strip(),
        (bench / "e9_session.txt").read_text(encoding="utf-8").strip(),
    )


def measure_ttft(base: str, token: str, project: str, session: str,
                 question: str, timeout: float = 180.0) -> dict:
    """发一次流式问答，返回首个 token / 首个事件 / 总耗时。"""

    body = json.dumps({"question": question, "documentIds": []}).encode()
    request = urllib.request.Request(
        f"{base}/api/v1/projects/{project}/knowledge/sessions/{session}/questions/stream",
        data=body, method="POST",
        headers={"Content-Type": "application/json",
                 "Authorization": f"Bearer {token}",
                 "Accept": "text/event-stream"})
    t_send = time.perf_counter()
    first_event = None
    first_token = None
    tokens = 0
    terminal = None
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            buffer = ""
            while True:
                chunk = response.read(256)
                if not chunk:
                    break
                buffer += chunk.decode("utf-8", errors="replace")
                while "\n\n" in buffer:
                    frame, buffer = buffer.split("\n\n", 1)
                    event_name = None
                    data_lines: list[str] = []
                    for line in frame.split("\n"):
                        if line.startswith("event:"):
                            event_name = line[6:].strip()
                        elif line.startswith("data:"):
                            data_lines.append(line[5:].strip())
                    if not data_lines and event_name is None:
                        continue
                    if first_event is None:
                        first_event = time.perf_counter()
                    if event_name == "token":
                        tokens += 1
                        if first_token is None:
                            first_token = time.perf_counter()
                    if event_name in ("done", "error", "finalize"):
                        terminal = event_name
                if terminal:
                    break
    except urllib.error.HTTPError as error:
        return {"error": f"HTTP {error.code}", "firstTokenMs": None,
                "terminal": "error", "tokenCount": 0}
    except Exception as error:  # noqa: BLE001 - 单轮失败如实记录
        return {"error": f"{type(error).__name__}", "firstTokenMs": None,
                "terminal": "error", "tokenCount": 0}
    end = time.perf_counter()
    return {
        "firstTokenMs": round((first_token - t_send) * 1000, 1) if first_token else None,
        "firstEventMs": round((first_event - t_send) * 1000, 1) if first_event else None,
        "totalMs": round((end - t_send) * 1000, 1),
        "tokenCount": tokens,
        "terminal": terminal,
    }


def percentile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, round(q * (len(ordered) - 1))))
    return round(ordered[index], 1)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18080")
    parser.add_argument("--rounds", type=int, default=10)
    parser.add_argument("--out", required=True)
    parser.add_argument("--label", default="p4-relay")
    parser.add_argument("--baseline-note", default=None,
                        help="迁移前基线的实测状态说明（不可运行时的偏差记录）")
    args = parser.parse_args()

    token, project, session = load_seed()
    samples: list[dict] = []
    for index in range(args.rounds):
        question = QUESTIONS[index % len(QUESTIONS)]
        result = measure_ttft(args.base, token, project, session, question)
        result.update({"round": index, "question": question})
        samples.append(result)
        print(f"[{index + 1}/{args.rounds}] ttft={result['firstTokenMs']}ms "
              f"tokens={result['tokenCount']} terminal={result['terminal']}")
        time.sleep(0.3)

    ttfts = [s["firstTokenMs"] for s in samples if s.get("firstTokenMs") is not None]
    summary = {
        "label": args.label,
        "rounds": len(samples),
        "ttftP50Ms": percentile(ttfts, 0.50),
        "ttftP99Ms": percentile(ttfts, 0.99),
        "ttftMeanMs": round(sum(ttfts) / len(ttfts), 1) if ttfts else None,
        "failures": sum(1 for s in samples if s.get("terminal") not in ("done", "finalize")),
        "totalTokens": sum(int(s.get("tokenCount") or 0) for s in samples),
    }
    report = {
        "summary": summary,
        "samples": samples,
        "base": args.base,
        "environment": {
            "chain": "Java relay -> worker qa:stream",
            "embedding": os.environ.get("E9_EMBEDDING_DESC",
                                        "qwen3-embedding:0.6b (1024 dims, local Ollama)"),
            "chat": os.environ.get("E9_CHAT_DESC", "mock OpenAI-compatible LLM (19090)"),
        },
        "baseline": {
            "status": "not_run",
            "note": args.baseline_note or (
                "迁移前 Java 生成路径（ed8a0218 worktree）未在本机同环境启动，"
                "按契约 §8.2 只报告当前绝对值，不虚构对比数字。"),
        },
        "timestamp": datetime.now().isoformat(),
    }
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=2),
                             encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
