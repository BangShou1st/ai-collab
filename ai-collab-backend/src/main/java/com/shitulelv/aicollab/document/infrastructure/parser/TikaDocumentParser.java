package com.shitulelv.aicollab.document.infrastructure.parser;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import jakarta.annotation.PreDestroy;
import org.apache.tika.exception.TikaException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class TikaDocumentParser implements DocumentParser {
    private static final int MAX_CHARACTERS = 2_000_000;
    private static final long PARSE_TIMEOUT_SECONDS = 60;
    private static final long SLOT_WAIT_SECONDS = 5;
    private static final AtomicInteger THREAD_NUMBER = new AtomicInteger();
    private final Semaphore parserSlots = new Semaphore(2);
    private final ExecutorService parserExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable,
                "document-parser-" + THREAD_NUMBER.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    @Override
    public ParsedDocument parse(byte[] content, String filename, String mimeType) {
        try {
            if (!parserSlots.tryAcquire(SLOT_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED, "文档解析服务繁忙，请稍后重试");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED);
        }
        Future<ParsedDocument> future;
        try {
            future = parserExecutor.submit(() -> {
                try {
                    try (InputStream input = new ByteArrayInputStream(content)) {
                        return parseInternal(input, filename, mimeType);
                    }
                } finally {
                    parserSlots.release();
                }
            });
        } catch (RuntimeException exception) {
            parserSlots.release();
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED);
        }
        try {
            return future.get(PARSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            future.cancel(true);
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED, "文档解析超时");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED);
        }
    }

    @PreDestroy
    public void shutdownParserExecutor() {
        parserExecutor.shutdownNow();
    }

    private ParsedDocument parseInternal(InputStream input, String filename, String mimeType) {
        String extension = extension(filename);
        try {
            if ("pdf".equals(extension)) {
                return parsePdfWithPageTracking(input, filename, mimeType);
            }
            String text = switch (extension) {
                case "txt", "md", "markdown" -> decodeUtf8(input);
                case "docx" -> parseWithTika(input, filename, mimeType);
                default -> throw new BusinessException(ErrorCode.DOCUMENT_UNSUPPORTED_TYPE);
            };
            String cleaned = clean(text);
            if (cleaned.isBlank()) {
                throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED,
                        "未提取到可索引文本，暂不支持扫描版文档");
            }
            return new ParsedDocument(extension.toUpperCase(Locale.ROOT), cleaned);
        } catch (BusinessException exception) {
            throw exception;
        } catch (IOException | TikaException | SAXException exception) {
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED);
        }
    }

    private ParsedDocument parsePdfWithPageTracking(InputStream input, String filename, String mimeType)
            throws IOException, TikaException, SAXException {
        AutoDetectParser parser = new AutoDetectParser();
        PageTrackingHandler handler = new PageTrackingHandler(MAX_CHARACTERS);
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
        metadata.set(Metadata.CONTENT_TYPE, mimeType);
        ParseContext context = new ParseContext();
        context.set(EmbeddedDocumentExtractor.class, new EmbeddedDocumentExtractor() {
            @Override public boolean shouldParseEmbedded(Metadata embeddedMetadata) { return false; }
            @Override public void parseEmbedded(InputStream stream, ContentHandler embeddedHandler,
                                                Metadata embeddedMetadata, boolean outputHtml) {
            }
        });
        parser.parse(input, handler, metadata, context);
        String raw=handler.toString();
        StringBuilder pageText=new StringBuilder();
        List<ParsedDocument.PageBoundary> cleanedBoundaries=new ArrayList<>();
        var boundaries=handler.getPageBoundaries();
        for(int i=0;i<boundaries.size();i++) {
            var boundary=boundaries.get(i);
            int end=i+1<boundaries.size()?boundaries.get(i+1).charOffset():raw.length();
            String page=clean(raw.substring(Math.min(boundary.charOffset(),raw.length()),Math.min(end,raw.length())));
            if(!pageText.isEmpty()) pageText.append("\n\n");
            cleanedBoundaries.add(new ParsedDocument.PageBoundary(boundary.pageNumber(),pageText.length()));
            pageText.append(page);
        }
        String cleaned=boundaries.isEmpty()?clean(raw):cleanPdfRunningHeads(pageText.toString(), boundaries);
        if (cleaned.isBlank()) {
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED,
                    "未提取到可索引文本，暂不支持扫描版文档");
        }
        return new ParsedDocument("PDF", cleaned,cleanedBoundaries);
    }

    private String parseWithTika(InputStream input, String filename, String mimeType)
            throws IOException, TikaException, SAXException {
        AutoDetectParser parser = new AutoDetectParser();
        BodyContentHandler handler = new BodyContentHandler(MAX_CHARACTERS);
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
        metadata.set(Metadata.CONTENT_TYPE, mimeType);
        ParseContext context = new ParseContext();
        context.set(EmbeddedDocumentExtractor.class, new EmbeddedDocumentExtractor() {
            @Override public boolean shouldParseEmbedded(Metadata embeddedMetadata) { return false; }
            @Override public void parseEmbedded(InputStream stream, ContentHandler embeddedHandler,
                                                Metadata embeddedMetadata, boolean outputHtml) {
                // 本阶段不解析附件，防止压缩包递归和外部资源扩张。
            }
        });
        parser.parse(input, handler, metadata, context);
        return handler.toString();
    }

    private static String decodeUtf8(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_CHARACTERS * 4 + 1);
        if (bytes.length > MAX_CHARACTERS * 4) {
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED, "文档文本超过安全解析上限");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED, "TXT 与 Markdown 必须使用 UTF-8 编码");
        }
    }

    private static String clean(String value) {
        String normalized = value.replace("\r\n", "\n").replace('\r', '\n')
                .replace("\u0000", "").replace("\uFEFF", "");
        normalized = normalized.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "")
                .replaceAll("[ \\t]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        if (normalized.length() > MAX_CHARACTERS) {
            throw new BusinessException(ErrorCode.DOCUMENT_PARSE_FAILED, "文档文本超过安全解析上限");
        }
        return normalized;
    }

    /**
     * 去掉 PDF 每页重复出现的页眉/页脚行（书名、章节名、页码）。
     *
     * <p>这些行会进入正文并成为分块 heading，导致检索把“章节名”当内容匹配，
     * 大手册里尤其明显。只删除在 ≥30% 页面重复且长度 ≤80 的行，不猜测版式。</p>
     */
    private static String cleanPdfRunningHeads(String value, List<ParsedDocument.PageBoundary> boundaries) {
        if (boundaries == null || boundaries.size() < 4) {
            return clean(value);
        }
        List<String> pages = new ArrayList<>();
        for (int i = 0; i < boundaries.size(); i++) {
            int start = Math.min(boundaries.get(i).charOffset(), value.length());
            int end = i + 1 < boundaries.size()
                    ? Math.min(boundaries.get(i + 1).charOffset(), value.length())
                    : value.length();
            pages.add(value.substring(start, end));
        }
        Map<String, Integer> counts = new java.util.HashMap<>();
        for (String page : pages) {
            for (String line : page.split("\\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.length() > 80) continue;
                counts.merge(trimmed, 1, Integer::sum);
            }
        }
        int threshold = Math.max(2, (int) Math.ceil(pages.size() * 0.3));
        java.util.Set<String> running = new java.util.HashSet<>();
        counts.forEach((line, count) -> {
            if (count >= threshold && !line.matches("^\\d{1,5}$")) running.add(line);
        });
        if (running.isEmpty()) {
            return clean(value);
        }
        StringBuilder kept = new StringBuilder(value.length());
        for (String page : pages) {
            for (String line : page.split("\\n", -1)) {
                String trimmed = line.trim();
                if (running.contains(trimmed) || trimmed.matches("^\\d{1,5}$")) continue;
                kept.append(line).append('\n');
            }
            kept.append('\n');
        }
        return clean(kept.toString());
    }

    private static String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * 自定义 ContentHandler，跟踪 PDF 的页面边界。
     * PDFBox 通过 div[type=page] 元素标记页面边界。
     */
    private static class PageTrackingHandler implements ContentHandler {
        private final BodyContentHandler delegate;
        private final List<ParsedDocument.PageBoundary> pageBoundaries = new ArrayList<>();
        private int currentPage = 0;
        private int charOffset = 0;

        PageTrackingHandler(int maxCharacters) {
            this.delegate = new BodyContentHandler(maxCharacters);
        }

        List<ParsedDocument.PageBoundary> getPageBoundaries() {
            return List.copyOf(pageBoundaries);
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts)
                throws SAXException {
            // PDFBox uses <div class="page"> or <div type="page"> for page boundaries
            if ("div".equals(qName)) {
                String type = atts.getValue("type");
                String cssClass = atts.getValue("class");
                if ("page".equals(type) || (cssClass != null && cssClass.contains("page"))) {
                    currentPage++;
                    pageBoundaries.add(new ParsedDocument.PageBoundary(currentPage, delegate.toString().length()));
                }
            }
            delegate.startElement(uri, localName, qName, atts);
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            delegate.endElement(uri, localName, qName);
        }

        @Override
        public void characters(char[] ch, int start, int length) throws SAXException {
            charOffset += length;
            delegate.characters(ch, start, length);
        }

        @Override
        public void setDocumentLocator(Locator locator) { delegate.setDocumentLocator(locator); }

        @Override
        public void startDocument() throws SAXException { delegate.startDocument(); }

        @Override
        public void endDocument() throws SAXException { delegate.endDocument(); }

        @Override
        public void startPrefixMapping(String prefix, String uri) throws SAXException {
            delegate.startPrefixMapping(prefix, uri);
        }

        @Override
        public void endPrefixMapping(String prefix) throws SAXException {
            delegate.endPrefixMapping(prefix);
        }

        @Override
        public void ignorableWhitespace(char[] ch, int start, int length) throws SAXException {
            delegate.ignorableWhitespace(ch, start, length);
        }

        @Override
        public void processingInstruction(String target, String data) throws SAXException {
            delegate.processingInstruction(target, data);
        }

        @Override
        public void skippedEntity(String name) throws SAXException {
            delegate.skippedEntity(name);
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }
}
