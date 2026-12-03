package com.shitulelv.aicollab.document.infrastructure.parser;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PDF 页眉页脚清洗：每页重复的章节名/页码不得留在正文里，
 * 否则会被当成分块 heading，让检索把“章节名”误当内容。
 */
class PdfRunningHeadTest {

    @Test
    void repeatedRunningHeadsAndPageNumbersAreRemoved() throws Exception {
        StringBuilder raw = new StringBuilder();
        List<ParsedDocument.PageBoundary> boundaries = new java.util.ArrayList<>();
        for (int page = 1; page <= 5; page++) {
            boundaries.add(new ParsedDocument.PageBoundary(page, raw.length()));
            raw.append("Backup and Restore\n")
                    .append("This page explains archive_command and pg_basebackup step ").append(page).append(".\n")
                    .append(page).append('\n');
        }

        Method method = TikaDocumentParser.class.getDeclaredMethod(
                "cleanPdfRunningHeads", String.class, List.class);
        method.setAccessible(true);
        String cleaned = (String) method.invoke(null, raw.toString(), boundaries);

        assertThat(cleaned).doesNotContain("Backup and Restore");
        assertThat(cleaned).contains("archive_command and pg_basebackup step 3");
        assertThat(cleaned.lines().noneMatch(line -> line.trim().matches("^\\d{1,5}$"))).isTrue();
    }
}
