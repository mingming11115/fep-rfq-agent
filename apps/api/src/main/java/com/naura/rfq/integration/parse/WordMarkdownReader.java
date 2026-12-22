package com.naura.rfq.integration.parse;

import static com.naura.rfq.integration.parse.DocxBlockReader.applyHeading;
import static com.naura.rfq.integration.parse.DocxBlockReader.clean;
import static com.naura.rfq.integration.parse.DocxBlockReader.headingLevel;
import static com.naura.rfq.integration.parse.DocxBlockReader.sectionPath;

import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.model.parse.RawBlock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFAbstractFootnoteEndnote;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@Slf4j
@NoArgsConstructor
public class WordMarkdownReader {
    @Autowired
    private ParseIntegrationProperties properties;
    @Autowired
    private DocxBlockReader word;

    public WordMarkdownReader(ParseIntegrationProperties properties, DocxBlockReader word) {
        this.properties = properties;
        this.word = word;
    }

    public record Content(String markdown, List<RawBlock> blocks, Set<Integer> availableSources,
            List<String> issues, List<Set<Integer>> atomicSourceGroups) {
        public Content(String markdown, List<RawBlock> blocks, Set<Integer> availableSources, List<String> issues) {
            this(markdown, blocks, availableSources, issues, List.of());
        }
    }

    /** 标记与 markitdown 转换的中间产物：markdown 全文、来源标记前缀与来源块。 */
    record Marked(String markdown, String prefix, List<RawBlock> sources, List<Set<Integer>> atomicSourceGroups) { }

    /**
     * 读取 Word 并转成带来源标记的 Markdown；payloadTarget 非空且开关允许时，
     * 把转换后的 md 落盘到该路径（生产上为原件 source.docx 旁边的 source.md）。
     */
    public Content read(Path original, int maxBlocks, Path payloadTarget)
            throws IOException, DocumentReadException, InterruptedException {
        Marked marked = convertMarked(original, maxBlocks);
        Content content = mapMarkdown(marked.markdown(), marked.prefix(), marked.sources(), marked.atomicSourceGroups());
        savePayload(content.markdown(), payloadTarget);
        return content;
    }

    /**
     * 与 {@link #read} 使用同一套标记 + markitdown 转换，但只落盘 md 不产出解析内容；
     * 供历史 RFQ 等「自行读块、仅旁路保留中间结果」的链路复用，与项目 RFQ 解析保持一致。
     *
     * @return 落盘的 Markdown 全文（开关关闭或目标为空时不落盘，仅返回转换结果）
     */
    public String saveMarkdown(Path original, int maxBlocks, Path payloadTarget)
            throws IOException, DocumentReadException, InterruptedException {
        Marked marked = convertMarked(original, maxBlocks);
        String markdown = mapMarkdown(marked.markdown(), marked.prefix(), marked.sources(), marked.atomicSourceGroups()).markdown();
        savePayload(markdown, payloadTarget);
        return markdown;
    }

    private boolean savePayloadEnabled() {
        return properties.getWordMarkdown().isSavePayload() || properties.getLlm().isLogPayload();
    }

    private Marked convertMarked(Path original, int maxBlocks)
            throws IOException, DocumentReadException, InterruptedException {
        Path marked = Files.createTempFile("rfq-marked-", ".docx");
        try {
            var sources = new ArrayList<RawBlock>();
            var sections = new ArrayList<String>();
            var images = new int[1];
            var atomicGroups = new ArrayList<Set<Integer>>();
            String prefix = "RFQSOURCE" + UUID.randomUUID().toString().replace("-", "") + "Z";
            try (var input = Files.newInputStream(original); var document = new XWPFDocument(input);
                    var output = Files.newOutputStream(marked)) {
                var extractor = new WordRichTextExtractor(document);
                mark(WordSourceBody.elements(document), "body", prefix, sections, sources, images, extractor, atomicGroups);
                markNotes(document.getFootnotes(), "footnote", prefix, sources, images, extractor, atomicGroups);
                markNotes(document.getEndnotes(), "endnote", prefix, sources, images, extractor, atomicGroups);
                document.write(output);
            }
            if (sources.size() > maxBlocks) {
                throw new DocumentReadException("Word 来源数量超过上限 " + maxBlocks + "，请拆分文档后重试");
            }
            return new Marked(convert(marked), prefix, sources, atomicGroups.stream().map(Set::copyOf).toList());
        } finally {
            Files.deleteIfExists(marked);
        }
    }

    private void savePayload(String markdown, Path target) {
        if (target == null || !savePayloadEnabled()) {
            return;
        }
        try {
            Files.createDirectories(target.toAbsolutePath().getParent());
            Path pending = Files.createTempFile(target.toAbsolutePath().getParent(), "markdown-", ".tmp");
            try {
                Files.writeString(pending, markdown);
                Files.move(pending, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
            log.info("document.parse.word.markdown.saved Word Markdown 载荷已保存 path={}", target);
        } catch (IOException exception) {
            log.error("保存 Word Markdown 载荷失败", exception);
            log.warn("document.parse.word.markdown.save_failed Word Markdown 载荷保存失败 path={} errorType={}",
                    target, exception.getClass().getSimpleName());
        }
    }

    private void mark(List<IBodyElement> elements, String parent, String prefix,
            List<String> sections, List<RawBlock> sources, int[] images, WordRichTextExtractor extractor,
            List<Set<Integer>> atomicGroups) {
        for (int index = 0; index < elements.size(); index++) {
            String anchor = parent + "/" + index;
            if (elements.get(index) instanceof XWPFParagraph paragraph) {
                String text = clean(extractor.read(paragraph).semanticText());
                int level = WordParagraphLayout.read(paragraph, text, headingLevel(paragraph.getStyle())).headingLevel();
                if (level > 0 && !text.isBlank()) {
                    applyHeading(sections, level, text);
                }
                word.readPictures(paragraph, sources, sections, images, anchor);
                if (!text.isBlank()) {
                    addMarker(paragraph, prefix, sources.size());
                    sources.add(RawBlock.paragraph(sources.size(), text, sectionPath(sections), null, anchor));
                }
            } else if (elements.get(index) instanceof XWPFTable table) {
                markTable(table, anchor, prefix, sections, sources, images, extractor, atomicGroups);
            }
        }
    }

    private void markTable(XWPFTable table, String anchor, String prefix, List<String> sections,
            List<RawBlock> sources, int[] images, WordRichTextExtractor extractor,
            List<Set<Integer>> atomicGroups) {
        var rows = table.getRows();
        List<String> previous = List.of();
        Map<Integer, Set<Integer>> verticalGroups = new HashMap<>();
        Map<Integer, Integer> rowSources = new HashMap<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            String rowAnchor = anchor + "/r" + rowIndex;
            var cells = WordSourceBody.cells(rows.get(rowIndex));
            var contents = cells.stream().map(WordSourceBody::elements).toList();
            List<String> cellTexts = new ArrayList<>();
            List<RawBlock.CellParagraphAnchor> paragraphAnchors = new ArrayList<>();
            XWPFParagraph first = null;
            for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                List<String> paragraphs = new ArrayList<>();
                var cellElements = contents.get(cellIndex);
                for (int elementIndex = 0; elementIndex < cellElements.size(); elementIndex++) {
                    if (cellElements.get(elementIndex) instanceof XWPFParagraph paragraph) {
                        String value = clean(extractor.read(paragraph).semanticText());
                        if (!value.isEmpty()) {
                            paragraphs.add(value);
                            paragraphAnchors.add(new RawBlock.CellParagraphAnchor(
                                    rowAnchor + "/c" + cellIndex + "/" + elementIndex, value));
                            if (first == null) { first = paragraph; }
                        }
                    }
                }
                String value = String.join(" / ", paragraphs);
                var merge = cells.get(cellIndex).getCTTc().getTcPr() == null ? null : cells.get(cellIndex).getCTTc().getTcPr().getVMerge();
                if (merge != null) {
                    if (!merge.isSetVal()) {
                        verticalGroups.computeIfAbsent(cellIndex, ignored -> new LinkedHashSet<>()).add(rowIndex);
                    } else {
                        verticalGroups.put(cellIndex, new LinkedHashSet<>(List.of(rowIndex)));
                    }
                }
                if (merge != null && !merge.isSetVal() && cellIndex < previous.size()) { value = previous.get(cellIndex); }
                cellTexts.add(value);
            }
            if (cellTexts.stream().anyMatch(value -> !value.isBlank())) {
                if (first == null) { first = cells.get(0).getParagraphs().get(0); }
                int sourceIndex = sources.size();
                addMarker(first, prefix, sourceIndex);
                sources.add(new RawBlock(sourceIndex, RawBlock.TABLE, String.join(" | ", cellTexts),
                        List.of(cellTexts), sectionPath(sections), null, rowAnchor, "native", null,
                        List.copyOf(paragraphAnchors)));
                rowSources.put(rowIndex, sourceIndex);
                previous = cellTexts;
            }
            for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                String cellAnchor = rowAnchor + "/c" + cellIndex;
                var elements = contents.get(cellIndex);
                for (int index = 0; index < elements.size(); index++) {
                    if (elements.get(index) instanceof XWPFParagraph paragraph) {
                        word.readPictures(paragraph, sources, sections, images, cellAnchor + "/" + index);
                    } else if (elements.get(index) instanceof XWPFTable nested) {
                        markTable(nested, cellAnchor + "/" + index, prefix, sections, sources, images, extractor, atomicGroups);
                    }
                }
            }
        }
        for (var rowsInGroup : verticalGroups.values()) {
            var sourceGroup = rowsInGroup.stream().map(rowSources::get).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            if (sourceGroup.size() > 1) { atomicGroups.add(Set.copyOf(sourceGroup)); }
        }
    }

    private void markNotes(List<? extends XWPFAbstractFootnoteEndnote> notes, String kind, String prefix,
            List<RawBlock> sources, int[] images, WordRichTextExtractor extractor,
            List<Set<Integer>> atomicGroups) {
        int ordinal = 0;
        for (var note : notes) {
            var type = note.getCTFtnEdn().getType();
            if (type != null && !"normal".equals(type.toString())) {
                continue;
            }
            mark(WordSourceBody.elements(note), kind + "/" + ordinal++, prefix, new ArrayList<>(), sources, images, extractor, atomicGroups);
        }
    }

    private static void addMarker(XWPFParagraph paragraph, String prefix, int index) {
        paragraph.createRun().setText(" " + prefix + index + "END ");
    }

    static Content mapMarkdown(String markdown, String prefix, List<RawBlock> blocks) {
        return mapMarkdown(markdown, prefix, blocks, List.of());
    }

    static Content mapMarkdown(String markdown, String prefix, List<RawBlock> blocks,
            List<Set<Integer>> atomicSourceGroups) {
        var issues = new ArrayList<String>();
        var available = new HashSet<Integer>();
        var duplicate = new HashSet<Integer>();
        var matcher = Pattern.compile(Pattern.quote(prefix) + "([0-9]{1,9})END").matcher(markdown);
        StringBuilder input = new StringBuilder();
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            if (!available.add(index)) {
                duplicate.add(index);
            }
            matcher.appendReplacement(input, "[S" + index + "]");
        }
        matcher.appendTail(input);
        for (var block : blocks) {
            // Mammoth can render a shared note once for each reference in the main story.
            if (duplicate.contains(block.index()) && block.anchor().startsWith("body/")) {
                available.remove(block.index());
            }
            if (block.anchor().contains("/image-")) {
                if ("ocr".equals(block.provenance()) && block.hasText()) {
                    input.append("\n\n[S").append(block.index()).append("] 图片识别：").append(block.text());
                    available.add(block.index());
                }
            } else if (!available.contains(block.index())) {
                issues.add("Markdown 缺少唯一来源标记：" + block.anchor());
            }
        }
        return new Content(input.toString(), List.copyOf(blocks), Set.copyOf(available), List.copyOf(issues),
                atomicSourceGroups.stream().map(Set::copyOf).toList());
    }

    private String convert(Path input) throws IOException, DocumentReadException, InterruptedException {
        var settings = properties.getWordMarkdown();
        Path output = Files.createTempFile("rfq-markdown-", ".md");
        try {
            Process process;
            try {
                process = new ProcessBuilder(settings.getPython(), "-m", "markitdown",
                        input.toString(), "-o", output.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
            } catch (IOException exception) {
                log.error("启动 MarkItDown 转换进程失败", exception);
                throw new DocumentReadException("无法启动 MarkItDown，请检查 Python 路径", exception);
            }
            try {
                if (!process.waitFor(settings.getTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new DocumentReadException("MarkItDown 转换超时");
                }
                if (process.exitValue() != 0 || Files.size(output) == 0) {
                    throw new DocumentReadException("MarkItDown 转换失败，请检查文件及 markitdown[docx] 安装");
                }
                return Files.readString(output);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor();
                }
            }
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
