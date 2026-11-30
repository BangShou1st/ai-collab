package com.shitulelv.aicollab.collaboration.domain.model;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * Feed 稳定游标：{@code (score, member)} 二元组。
 *
 * <p>ZSET 的 score 是毫秒时间戳，同一毫秒内的多条事件 score 相同。只用 score 翻页会
 * 在同毫秒边界上漏读或重读；把 member（事件 ID，UUID，天然唯一且稳定）一起纳入比较，
 * 才能得到「严格降序、不漏不重」的分页。</p>
 *
 * <p>对外编码为 {@code base64url("{score}|{member}")} 的不透明字符串，解析失败一律当作首页。</p>
 */
public record FeedCursor(long score, String member) {

    private static final String SEPARATOR = "|";

    /** 首页游标：score 为负无穷语义位，member 为空串。 */
    public static FeedCursor first() {
        return new FeedCursor(Long.MIN_VALUE, "");
    }

    /** 编码为不透明游标字符串。 */
    public String encode() {
        String raw = score + SEPARATOR + member;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 解码游标；{@code null}、空串或非法内容一律回落到首页（不抛异常）。
     *
     * <p>非法游标回落到首页而不是报错：游标是客户端持有的不透明串，客户端版本差异、
     * 手工篡改都会产生非法值；此时从首页重来是安全且可预期的行为。</p>
     */
    public static FeedCursor decode(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return first();
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            int separator = raw.indexOf(SEPARATOR);
            if (separator <= 0) {
                return first();
            }
            long score = Long.parseLong(raw.substring(0, separator));
            String member = raw.substring(separator + 1);
            if (member.isEmpty()) {
                return first();
            }
            // member 必须是合法 UUID，避免把畸形 member 带进 Lua 比较
            UUID.fromString(member);
            return new FeedCursor(score, member);
        } catch (IllegalArgumentException malformed) {
            return first();
        }
    }

    /** 是否为首页游标。 */
    public boolean isFirst() {
        return member == null || member.isEmpty();
    }
}
