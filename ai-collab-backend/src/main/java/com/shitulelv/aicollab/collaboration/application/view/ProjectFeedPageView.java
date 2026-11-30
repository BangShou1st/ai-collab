package com.shitulelv.aicollab.collaboration.application.view;

import java.util.List;

/**
 * Feed 分页结果。
 *
 * @param items      本页条目
 * @param nextCursor 下一页游标；null 表示没有更多
 * @param hasMore    是否还有更多
 */
public record ProjectFeedPageView(
        List<ProjectFeedItemView> items,
        String nextCursor,
        boolean hasMore
) {
}
