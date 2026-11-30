-- P4 契约 §5.7：工具账本"预订 → 执行 → 收口"三段账。
-- V67 的 dispatch_* 三列只表达"工具可能已执行"的副作用证据，必须全有或全无；
-- 预订代次是另一件事（崩溃前未派发的 PENDING 行允许新代次原子接管），因此单独成列。
ALTER TABLE agent_tool_invocation ADD COLUMN reservation_epoch integer;

COMMENT ON COLUMN agent_tool_invocation.reservation_epoch IS
    'P4 预订该调用时的 claim_version；新代次可接管"未登记 dispatch 证据"的旧 PENDING 行';

CREATE INDEX idx_agent_tool_invocation_pending_reservation
    ON agent_tool_invocation(run_id, reservation_epoch)
    WHERE status='PENDING';
