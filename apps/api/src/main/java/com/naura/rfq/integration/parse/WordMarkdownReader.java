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
import java.util.LinkedHashMap;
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
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@Slf4j
@NoArgsConstructor
public class WordMarkdownReader {
    /** 空白填写位（下划线、省略号、xx、待填）也视为应答槽位候选，供模型用 answerSlotId 指认。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("_{3,}|＿{2,}|…{2,}|x{2,}|待填|填写内容|TBD",
            Pattern.CASE_INSENSITIVE);

    @Autowired
    private ParseIntegrationProperties properties;
    @Autowired
    private DocxBlockReader word;

    public WordMarkdownReader(ParseIntegrationProperties properties, DocxBlockReader word) {
        this.properties = properties;
        this.word = word;
    }

    /**
     * @param sourceNodes 模型可见的 [S编号] 到原生 (anchor, anchorQuote) 的查表索引；
     *                    表格行按 {@link WordTableGrid} 逻辑列对齐，应答槽位单元格另有独立编号
     */
    public record Content(String markdown, List<RawBlock> blocks, Set<Integer> availableSources,
            List<String> issues, List<Set<Integer>> atomicSourceGroups, SourceNodeIndex sourceNodes) {
        public Content {
            if (sourceNodes == null) {
                sourceNodes = SourceNodeIndex.of(blocks == null ? List.of() : blocks);
            }
        }

        public Content(String markdown, List<RawBlock> blocks, Set<Integer> availableSources, List<String> issues) {
            this(markdown, blocks, availableSources, issues, List.of(), null);
        }

        public Content(String markdown, List<RawBlock> blocks, Set<Integer> availableSources, List<String> issues,
                List<Set<Integer>> atomicSourceGroups) {
            this(markdown, blocks, availableSources, issues, atomicSourceGroups, null);
        }
    }

    /** 标记与 markitdown 转换的中间产物：markdown 全文、来源标记前缀与来源块。 */
    record Marked(String markdown, String prefix, List<RawBlock> sources, List<Set<Integer>> atomicSourceGroups,
            Map<Integer, SourceNode> cellNodes, Map<Integer, Integer> cellOwners) { }

    /** 应答槽位单元格：记下首个段落用于插标记，anchor 精确到单元格级。 */
    private record CellSlot(XWPFParagraph paragraph, String anchor, String text) { }

    /**
     * 读取 Word 并转成带来源标记的 Markdown；payloadTarget 非空且开关允许时，
     * 把转换后的 md 落盘到该路径（生产上为原件 source.docx 旁边的 source.md）。
     */
    public Content read(Path original, int maxBlocks, Path payloadTarget)
            throws IOException, DocumentReadException, InterruptedException {
        Marked marked = convertMarked(original, maxBlocks);
        Content content = mapMarkdown(marked.markdown(), marked.prefix(), marked.sources(),
                marked.atomicSourceGroups(), marked.cellNodes(), marked.cellOwners());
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
        String markdown = mapMarkdown(marked.markdown(), marked.prefix(), marked.sources(),
                marked.atomicSourceGroups(), marked.cellNodes(), marked.cellOwners()).markdown();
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
            var cellNodes = new LinkedHashMap<Integer, SourceNode>();
            var cellOwners = new LinkedHashMap<Integer, Integer>();
            // 单元格编号从独立号段起分配，避免与正文块编号（0 起递增）混淆。
            var cellIds = new int[] {SourceNodeIndex.CELL_SOURCE_BASE};
            String prefix = "RFQSOURCE" + UUID.randomUUID().toString().replace("-", "") + "Z";
            try (var input = Files.newInputStream(original); var document = new XWPFDocument(input);
                    var output = Files.newOutputStream(marked)) {
                var extractor = new WordRichTextExtractor(document);
                mark(WordSourceBody.elements(document), "body", prefix, sections, sources, images, extractor,
                        atomicGroups, cellIds, cellNodes, cellOwners);
                markNotes(document.getFootnotes(), "footnote", prefix, sources, images, extractor, atomicGroups,
                        cellIds, cellNodes, cellOwners);
                markNotes(document.getEndnotes(), "endnote", prefix, sources, images, extractor, atomicGroups,
                        cellIds, cellNodes, cellOwners);
                document.write(output);
            }
            if (sources.size() > maxBlocks) {
                throw new DocumentReadException("Word 来源数量超过上限 " + maxBlocks + "，请拆分文档后重试");
            }
            return new Marked(convert(marked), prefix, sources, atomicGroups.stream().map(Set::copyOf).toList(),
                    cellNodes, cellOwners);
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
            List<Set<Integer>> atomicGroups, int[] cellIds, Map<Integer, SourceNode> cellNodes,
            Map<Integer, Integer> cellOwners) {
        for (int index = 0; index < elements.size(); index++) {
            String anchor = parent + "/" + index;
            if (elements.get(index) instanceof XWPFParagraph paragraph) {
                var rich = extractor.read(paragraph);
                String text = clean(rich.semanticText());
                String quoteText = clean(!rich.anchorQuote().isBlank() ? rich.anchorQuote()
                        : !rich.cleanValidText().isBlank() ? rich.cleanValidText() : rich.semanticText());
                int level = WordParagraphLayout.read(paragraph, text, headingLevel(paragraph.getStyle())).headingLevel();
                if (level > 0 && !text.isBlank()) {
                    applyHeading(sections, level, text);
                }
                word.readPictures(paragraph, sources, sections, images, anchor);
                if (!text.isBlank()) {
                    addMarker(paragraph, prefix, sources.size());
                    sources.add(RawBlock.paragraph(sources.size(), quoteText, sectionPath(sections), null, anchor));
                }
            } else if (elements.get(index) instanceof XWPFTable table) {
                markTable(table, anchor, prefix, sections, sources, images, extractor, atomicGroups,
                        cellIds, cellNodes, cellOwners);
            }
        }
    }

    private void markTable(XWPFTable table, String anchor, String prefix, List<String> sections,
            List<RawBlock> sources, int[] images, WordRichTextExtractor extractor,
            List<Set<Integer>> atomicGroups, int[] cellIds, Map<Integer, SourceNode> cellNodes,
            Map<Integer, Integer> cellOwners) {
        var rows = table.getRows();
        WordTableGrid grid = grid(table);
        List<List<String>> history = new ArrayList<>();
        Map<Integer, Set<Integer>> verticalGroups = new HashMap<>();
        Map<Integer, Integer> rowSources = new HashMap<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            String rowAnchor = anchor + "/r" + rowIndex;
            var cells = WordSourceBody.cells(rows.get(rowIndex));
            var contents = cells.stream().map(WordSourceBody::elements).toList();
            List<String> physicalTexts = new ArrayList<>();
            List<RawBlock.CellParagraphAnchor> paragraphAnchors = new ArrayList<>();
            List<CellSlot> answerSlots = new ArrayList<>();
            XWPFParagraph first = null;
            for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                List<String> paragraphs = new ArrayList<>();
                boolean slot = answerSlot(cells.get(cellIndex));
                XWPFParagraph slotParagraph = null;
                var cellElements = contents.get(cellIndex);
                for (int elementIndex = 0; elementIndex < cellElements.size(); elementIndex++) {
                    if (cellElements.get(elementIndex) instanceof XWPFParagraph paragraph) {
                        var rich = extractor.read(paragraph);
                        String value = clean(rich.semanticText());
                        String quoteValue = clean(!rich.anchorQuote().isBlank() ? rich.anchorQuote()
                                : !rich.cleanValidText().isBlank() ? rich.cleanValidText() : rich.semanticText());
                        if (slot && slotParagraph == null) { slotParagraph = paragraph; }
                        if (!value.isEmpty()) {
                            paragraphs.add(value);
                            if (!quoteValue.isEmpty()) {
                                paragraphAnchors.add(new RawBlock.CellParagraphAnchor(
                                        rowAnchor + "/c" + cellIndex + "/" + elementIndex, quoteValue));
                            }
                            if (first == null) { first = paragraph; }
                        }
                    }
                }
                String value = String.join(" / ", paragraphs);
                var merge = cells.get(cellIndex).getCTTc().getTcPr() == null ? null
                        : cells.get(cellIndex).getCTTc().getTcPr().getVMerge();
                if (merge != null) {
                    if (!merge.isSetVal()) {
                        verticalGroups.computeIfAbsent(cellIndex, ignored -> new LinkedHashSet<>()).add(rowIndex);
                    } else {
                        verticalGroups.put(cellIndex, new LinkedHashSet<>(List.of(rowIndex)));
                    }
                }
                if (slot && slotParagraph != null) {
                    answerSlots.add(new CellSlot(slotParagraph, rowAnchor + "/c" + cellIndex, value));
                }
                physicalTexts.add(value);
            }
            List<String> cellTexts = logicalTexts(grid, rowIndex, physicalTexts, history);
            if (cellTexts.stream().anyMatch(value -> !value.isBlank())) {
                if (first == null) { first = cells.get(0).getParagraphs().get(0); }
                int sourceIndex = sources.size();
                addMarker(first, prefix, sourceIndex);
                sources.add(new RawBlock(sourceIndex, RawBlock.TABLE, String.join(" | ", cellTexts),
                        List.of(cellTexts), sectionPath(sections), null, rowAnchor, "native", null,
                        List.copyOf(paragraphAnchors)));
                rowSources.put(rowIndex, sourceIndex);
                // 表头行不登记应答槽位：表头是列标签，不是可填写位置。
                if (grid == null || !grid.headerRows().contains(rowIndex)) {
                    for (CellSlot slot : answerSlots) {
                        int id = cellIds[0]++;
                        addMarker(slot.paragraph(), prefix, id);
                        cellNodes.put(id, new SourceNode(id, slot.anchor(), slot.text(), slot.text(), true));
                        cellOwners.put(id, sourceIndex);
                    }
                }
            }
            history.add(physicalTexts);
            for (int cellIndex = 0; cellIndex < cells.size(); cellIndex++) {
                String cellAnchor = rowAnchor + "/c" + cellIndex;
                var elements = contents.get(cellIndex);
                for (int index = 0; index < elements.size(); index++) {
                    if (elements.get(index) instanceof XWPFParagraph paragraph) {
                        word.readPictures(paragraph, sources, sections, images, cellAnchor + "/" + index);
                    } else if (elements.get(index) instanceof XWPFTable nested) {
                        markTable(nested, cellAnchor + "/" + index, prefix, sections, sources, images, extractor,
                                atomicGroups, cellIds, cellNodes, cellOwners);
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

    private static WordTableGrid grid(XWPFTable table) {
        try {
            return WordTableGrid.from(table);
        } catch (RuntimeException failure) {
            // 逻辑网格只影响列对齐，构建失败时退回物理单元格，绝不中断解析。
            log.warn("document.parse.word.grid.failed Word 表格逻辑网格构建失败，退回物理单元格 errorType={}",
                    failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 按逻辑列取单元格文字，保证表头与数据行严格同列对齐（gridSpan 合并单元格在每一列都取到同一文字，
     * vMerge 续行向上继承主单元格文字）。
     */
    private static List<String> logicalTexts(WordTableGrid grid, int rowIndex, List<String> physical,
            List<List<String>> history) {
        if (grid == null) { return physical; }
        List<String> values = new ArrayList<>();
        for (var slot : grid.row(rowIndex)) {
            String text = physicalText(physical, slot.physicalCellIndex());
            if (text.isBlank()) { text = inheritedText(grid, rowIndex, slot.logicalCol(), history); }
            values.add(text);
        }
        return values.isEmpty() ? physical : values;
    }

    private static String inheritedText(WordTableGrid grid, int rowIndex, int col, List<List<String>> history) {
        for (int row = rowIndex - 1; row >= 0; row--) {
            var slots = grid.row(row);
            if (col >= slots.size()) { continue; }
            var upper = slots.get(col);
            String text = physicalText(row < history.size() ? history.get(row) : List.of(), upper.physicalCellIndex());
            if (!text.isBlank()) { return text; }
            if (!upper.vMergeContinued()) { return ""; }
        }
        return "";
    }

    private static String physicalText(List<String> texts, int index) {
        return index >= 0 && index < texts.size() ? texts.get(index) : "";
    }

    /** 应答槽位：含勾选框/下拉框/旧式表单域，或文本本身就是空白填写位。 */
    private static boolean answerSlot(XWPFTableCell cell) {
        String xml = cell.getCTTc().xmlText();
        if (xml.contains("checkbox") || xml.contains("dropDownList") || xml.contains("comboBox")
                || xml.contains("ffData")) {
            return true;
        }
        String text = cell.getText() == null ? "" : cell.getText().strip();
        return !text.isEmpty() && text.length() <= 60 && PLACEHOLDER.matcher(text).find();
    }

    private void markNotes(List<? extends XWPFAbstractFootnoteEndnote> notes, String kind, String prefix,
            List<RawBlock> sources, int[] images, WordRichTextExtractor extractor,
            List<Set<Integer>> atomicGroups, int[] cellIds, Map<Integer, SourceNode> cellNodes,
            Map<Integer, Integer> cellOwners) {
        int ordinal = 0;
        for (var note : notes) {
            var type = note.getCTFtnEdn().getType();
            if (type != null && !"normal".equals(type.toString())) {
                continue;
            }
            mark(WordSourceBody.elements(note), kind + "/" + ordinal++, prefix, new ArrayList<>(), sources, images,
                    extractor, atomicGroups, cellIds, cellNodes, cellOwners);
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
        return mapMarkdown(markdown, prefix, blocks, atomicSourceGroups, Map.of(), Map.of());
    }

    static Content mapMarkdown(String markdown, String prefix, List<RawBlock> blocks,
            List<Set<Integer>> atomicSourceGroups, Map<Integer, SourceNode> cellNodes,
            Map<Integer, Integer> cellOwners) {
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
                atomicSourceGroups.stream().map(Set::copyOf).toList(),
                SourceNodeIndex.of(blocks, cellNodes == null ? Map.of() : cellNodes,
                        cellOwners == null ? Map.of() : cellOwners));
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
