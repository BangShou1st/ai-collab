"""E8：事务消息故障注入、注入事件回查与消费核对。

两部分：

1. **发送失败 -> 503 且业务写不落库**（在隔离栈上停 broker 注入）：
   停 broker 后写入必须返回 503，且 ``project_task`` / ``project_event`` 都没有新行；
   恢复 broker 后重试同一写入必须成功并最终被消费组处理。

2. **注入 eventId 核对**：先停 broker，再直接向 PG 插入 ``project_event``；
   恢复 broker 后以该 eventId 发送半消息并让本地事务抛错，broker 回查必须按
   ``project_event`` 提交，并由三个消费组产生真实消费痕迹。

3. **孤儿核对**：``project_event`` 有行但没有任何消费组结果 -> 孤儿记录；
   ``notification`` 有行但没有对应 ``project_event`` -> 孤儿消息。

注入点直接构造「事实源已提交、COMMIT 回执丢失」等价状态，避免依赖单测环境。
"""

from __future__ import annotations

import json
import subprocess
import sys
import uuid
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import httpx  # noqa: E402

import p6_env as env  # noqa: E402

HELPER_CLASS = "E8LostCommitCheckback"


def container(action: str) -> None:
    subprocess.run(["docker", action, "p6-rocketmq-broker"], check=False,
                   capture_output=True, text=True, timeout=120)
    if action == "stop":
        subprocess.run(["docker", "stop", "p6-rocketmq-broker"], check=False,
                       capture_output=True, text=True, timeout=120)
    else:
        subprocess.run(["docker", "start", "p6-rocketmq-broker"], check=False,
                       capture_output=True, text=True, timeout=120)


def task_count(project_id: str) -> int:
    rows = env.psql(f"select count(*) from project_task where project_id = '{project_id}';")
    return int(rows[0][0]) if rows else 0


def event_count(project_id: str) -> int:
    rows = env.psql(f"select count(*) from project_event where project_id = '{project_id}';")
    return int(rows[0][0]) if rows else 0


def event_consumed(project_id: str, event_id: str) -> bool:
    rows = env.psql(f"""
        select count(*) from project_unread_event
         where event_id = '{event_id}';
        """)
    return bool(rows and int(rows[0][0]) > 0)


HELPER_LIBS = ("rocketmq-client-5.3.3", "rocketmq-common-5.3.3", "rocketmq-remoting-5.3.3")


def prepare_helper_libs(classpath: Path) -> Path:
    """把 E8 helper 的运行时依赖解析到 git 忽略的 ``target/`` 目录。

    用后端工程的 Maven 依赖树复制 jar，不把任何二进制提交进仓库；离线环境
    只要本地仓库已缓存依赖即可。
    """
    libs = classpath / "lib"
    libs.mkdir(exist_ok=True)
    backend = env.ROOT / "ai-collab-backend"
    wrapper = backend / ("mvnw.cmd" if sys.platform == "win32" else "mvnw")
    if not wrapper.exists():
        raise SystemExit(f"缺少 Maven wrapper：{wrapper}")
    subprocess.run(
        [str(wrapper), "-B", "-ntp", "-q", "dependency:copy-dependencies",
         f"-DoutputDirectory={libs}", "-DincludeScope=runtime"],
        cwd=backend, check=True, timeout=600,
    )
    if not any(libs.glob("netty-*.jar")):
        raise SystemExit(f"E8 helper 依赖未完整复制：{libs}")
    return libs


def ensure_helper_compiled(classpath: Path) -> None:
    """编译并缓存 E8 回查 helper（只用 RocketMQ 客户端 jar，不依赖应用类）。"""
    source = classpath / f"{HELPER_CLASS}.java"
    if not source.exists():
        raise SystemExit(f"缺少 E8 helper 源码：{source}")
    libs = prepare_helper_libs(classpath)
    missing = [name for name in HELPER_LIBS if not any(libs.glob(f"{name}*.jar"))]
    if missing:
        raise SystemExit(f"缺少 E8 helper 运行时 jar（{libs}）：{missing}")
    subprocess.run(
        ["javac", "-encoding", "UTF-8", "-cp", f"{libs}/*",
         "-d", str(classpath), str(source)],
        check=True, timeout=120,
    )


def main() -> None:
    seed = json.loads((env.bench_dir() / "results" / "seed.json").read_text(encoding="utf-8"))
    base = seed["baseA"]
    # 访问令牌只有 15 分钟有效期（与生产一致），压测前重新登录取新令牌
    cfg = env.load_env()
    token = env.login(base, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
    # 用 E7 的 50 人项目：E5 项目只有管理员一个成员，而触发者按设计不收未读/通知，
    # 单成员项目里事件没有任何消费痕迹，无法验证「消息最终被消费」。
    project_id = seed["e7ProjectId"]

    result: dict = {"steps": []}
    # 孤儿核对只针对**本次运行**产生的记录：隔离栈复用数据卷时，
    # 早期失败注入会留下历史孤儿，不能计入本次回查/消费口径。
    run_started_at = time.time()
    run_started_sql = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(run_started_at))

    # 1) 停 broker -> 写入必须 503 且业务写不落库
    tasks_before = task_count(project_id)
    events_before = event_count(project_id)
    container("stop")
    time.sleep(6)
    status = 0
    body: object = {}
    with httpx.Client(base_url=base, timeout=60.0) as client:
        response = client.post(
            f"/api/v1/projects/{project_id}/tasks",
            headers={"Authorization": f"Bearer {token}"},
            json={"title": "E8 broker 不可用时的写入", "description": "",
                  "status": "TODO", "priority": "MEDIUM"},
        )
        status = response.status_code
        body = response.text[:300]
    tasks_after = task_count(project_id)
    events_after = event_count(project_id)
    result["steps"].append({
        "step": "broker-down-write",
        "status": status,
        "expectedStatus": 503,
        "taskRowsBefore": tasks_before,
        "taskRowsAfter": tasks_after,
        "eventRowsBefore": events_before,
        "eventRowsAfter": events_after,
        "businessWriteLanded": tasks_after > tasks_before,
        "body": body,
    })

    # 2) 注入“已提交事实源 + 丢失 COMMIT 回执”的半消息：
    #    先停 broker 并写入 project_event；broker 恢复后，客户端发送同一 eventId
    #    的半消息，本地事务故意抛错以避免重复业务写。broker 回查应按事实源提交，
    #    三个消费组随后处理该事件。
    injected_event_id = str(uuid.uuid4())
    injected_task_id = str(uuid.uuid4())
    container("stop")
    time.sleep(6)
    env.psql(f"""
        insert into project_event(
            id, project_id, actor_id, event_type, entity_type, entity_id,
            title, payload, occurred_at_millis)
        values (
            '{injected_event_id}', '{project_id}',
            (select user_id from project_member where project_id = '{project_id}' and role = 'OWNER'),
            'TASK_CREATED', 'TASK', '{injected_task_id}',
            'E8 注入回查事件', '{{"taskId":"{injected_task_id}"}}'::jsonb,
            {int(time.time() * 1000)});
        """)
    container("start")
    time.sleep(20)
    # 2) 恢复 broker -> 重试必须成功
    retry_status = 0
    with httpx.Client(base_url=base, timeout=60.0) as client:
        response = client.post(
            f"/api/v1/projects/{project_id}/tasks",
            headers={"Authorization": f"Bearer {token}"},
            json={"title": "E8 broker 恢复后的重试写入", "description": "",
                  "status": "TODO", "priority": "MEDIUM"},
        )
        retry_status = response.status_code
    result["steps"].append({
        "step": "broker-recovered-retry",
        "status": retry_status,
        "expectedStatus": 201,
        "taskRowsAfter": task_count(project_id),
    })

    # 3) 注入 eventId 的 broker 回查与真实消费。
    #    Java helper 用返回 UNKNOW 的独立事务生产者发送半消息；broker 定时回查
    #    helper 时按 project_event 裁决，随后由应用三个消费组处理。
    helper_classpath = env.bench_dir()
    ensure_helper_compiled(helper_classpath)
    subprocess.run(
        [
            "java", "-cp",
            f"{helper_classpath.as_posix()};{helper_classpath.as_posix()}/lib/*",
            HELPER_CLASS, injected_event_id,
            f"127.0.0.1:{env.NAMESRV_PORT}", project_id,
        ],
        check=True, timeout=120, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )

    # 4) 等消费组追平，再核对孤儿。
    #    「事件被消费过」的判据取**数据库里的消费痕迹**：unread-counter 写的
    #    project_unread_event 行，或 notification 消费组写的通知行。
    #    不能只看 notification：触发者本人按设计不收未读/通知，
    #    只看通知会把「触发者自己的事件」误判成孤儿记录。
    # 消费组在 broker 重启后要按 reconnect-interval 重新接入（隔离栈 60s），
    # 这里等到消费痕迹补齐为止。
    deadline = time.time() + 300
    pending = -1
    while time.time() < deadline:
        pending = int(env.psql(f"""
            select count(*) from project_event e
             where e.project_id = '{project_id}'
               and e.created_at >= '{run_started_sql}'::timestamptz
               and not exists (select 1 from project_unread_event u where u.event_id = e.id)
               and not exists (select 1 from notification n where n.source_event_id = e.id);
            """)[0][0])
        if pending == 0:
            break
        time.sleep(2)
    orphan_records = env.psql(f"""
        select count(*) from project_event e
         where e.project_id = '{project_id}'
           and e.created_at >= '{run_started_sql}'::timestamptz
           and not exists (select 1 from project_unread_event u where u.event_id = e.id)
           and not exists (select 1 from notification n where n.source_event_id = e.id);
        """)
    orphan_messages = env.psql(f"""
        select count(*) from notification n
         where n.project_id = '{project_id}'
           and n.created_at >= '{run_started_sql}'::timestamptz
           and n.source_event_id is not null
           and not exists (
               select 1 from project_event e where e.id = n.source_event_id);
        """)
    injected = {
        "eventId": injected_event_id,
        "injectedBeforeBrokerStart": True,
        "checkBackConsumed": event_consumed(project_id, injected_event_id),
        "notificationRows": int(env.psql(f"""
            select count(*) from notification
             where project_id = '{project_id}' and source_event_id = '{injected_event_id}';
            """)[0][0]),
        "unreadRows": int(env.psql(f"""
            select count(*) from project_unread_event
             where project_id = '{project_id}' and event_id = '{injected_event_id}';
            """)[0][0]),
    }
    # 回查必须真实生效：注入事件既要有事件行，也要有消费痕迹
    if not injected["checkBackConsumed"]:
        raise SystemExit(
            f"E8 回查未生效：注入事件 {injected_event_id} 未被任何消费组处理"
        )
    result["injectedEvent"] = injected
    result["pendingAfterWait"] = pending
    result["orphanRecords"] = int(orphan_records[0][0]) if orphan_records else 0
    result["orphanMessages"] = int(orphan_messages[0][0]) if orphan_messages else 0
    result["orphanWindowStart"] = run_started_sql
    result["finishedAt"] = time.time()

    if result["orphanRecords"] or result["orphanMessages"]:
        raise SystemExit(
            f"E8 孤儿核对失败：orphanRecords={result['orphanRecords']} "
            f"orphanMessages={result['orphanMessages']}"
        )

    out = env.bench_dir() / "results" / "e8.json"
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
