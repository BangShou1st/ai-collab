package com.shitulelv.aicollab.collaboration.domain.model;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 稳定游标（{@code (score, member)} 二元组）的编码与容错。 */
class FeedCursorTest {

    @Test
    void roundTripsScoreAndMember() {
        UUID member = UUID.randomUUID();
        FeedCursor cursor = new FeedCursor(1793265600000L, member.toString());

        FeedCursor decoded = FeedCursor.decode(cursor.encode());

        assertThat(decoded.score()).isEqualTo(1793265600000L);
        assertThat(decoded.member()).isEqualTo(member.toString());
        assertThat(decoded.isFirst()).isFalse();
    }

    @Test
    void nullAndBlankFallBackToFirstPage() {
        assertThat(FeedCursor.decode(null).isFirst()).isTrue();
        assertThat(FeedCursor.decode("").isFirst()).isTrue();
        assertThat(FeedCursor.decode("   ").isFirst()).isTrue();
        assertThat(FeedCursor.first().isFirst()).isTrue();
    }

    @Test
    void malformedCursorFallsBackToFirstPageInsteadOfThrowing() {
        assertThat(FeedCursor.decode("not-base64!!").isFirst()).isTrue();
        assertThat(FeedCursor.decode("bm9waXBl").isFirst()).isTrue();
        // score 不是数字
        assertThat(FeedCursor.decode(java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("abc|def".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isFirst()).isTrue();
        // member 不是 UUID
        assertThat(FeedCursor.decode(java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("100|not-a-uuid".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isFirst()).isTrue();
    }

    @Test
    void encodedCursorIsOpaqueAndUrlSafe() {
        String encoded = new FeedCursor(1L, UUID.randomUUID().toString()).encode();
        assertThat(encoded).doesNotContain("|").doesNotContain("+").doesNotContain("/");
    }
}