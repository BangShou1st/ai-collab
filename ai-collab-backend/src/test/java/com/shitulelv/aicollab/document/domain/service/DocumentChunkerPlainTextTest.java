package com.shitulelv.aicollab.document.domain.service;

import com.shitulelv.aicollab.document.domain.model.DocumentChunk;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 纯文本（.txt，RST/手册常见硬换行）不得被标题启发式切成碎片。
 * 旧规则把任意 ≤80 字符的短行当标题，导致 34–56 字符的孤立块，语义检索召回不到正文。
 */
class DocumentChunkerPlainTextTest {

    private final DocumentChunker chunker = new DocumentChunker();

    @Test
    void rstHardWrappedBodyIsNotSplitIntoHeadingFragments() {
        String text = """
                =====================
                Database transactions
                =====================

                Django gives you a few ways to control how database
                transactions are managed.

                Performing actions after commit
                ===============================

                You can use on_commit to register callbacks that run
                after the current transaction is committed. This is
                useful for sending emails or invalidating caches only
                when the write actually succeeded.
                """;

        var chunks = chunker.split(text, true);

        assertThat(chunks)
                .filteredOn(chunk -> "STANDARD".equals(chunk.chunkType()))
                .allSatisfy(chunk -> assertThat(chunk.content().length()).isGreaterThan(40));
        assertThat(chunks.stream().map(DocumentChunk::content).toList())
                .anyMatch(content -> content.contains("on_commit"));
    }

    @Test
    void markdownHeadingsStillSplitSections() {
        String text = """
                # 事务边界

                多个 service 调用应放在同一个 atomic 块内。

                ## 提交后回调

                on_commit 只在最外层事务提交后执行。
                """;

        var chunks = chunker.split(text, false);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).heading()).isEqualTo("事务边界");
        assertThat(chunks.get(1).heading()).isEqualTo("提交后回调");
    }
}
