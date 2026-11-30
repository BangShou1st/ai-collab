package com.shitulelv.aicollab.collaboration.api.view;

import java.util.List;
import java.util.UUID;

/**
 * 项目在线与日活视图。
 *
 * @param onlineMembers 当前在线成员（心跳 TTL 未过期）
 * @param onlineCount   在线人数
 * @param dailyActive   当日活跃用户数（HyperLogLog 近似值）
 * @param dailyActiveApproximate 该值是否为近似统计（恒为 true，避免被当成精确值使用）
 */
public record ProjectPresenceView(
        List<UUID> onlineMembers,
        int onlineCount,
        long dailyActive,
        boolean dailyActiveApproximate
) {
}