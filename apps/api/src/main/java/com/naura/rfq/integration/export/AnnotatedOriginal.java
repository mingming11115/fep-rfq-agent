package com.naura.rfq.integration.export;

import static com.naura.rfq.integration.parse.DocxBlockReader.nativeParagraphText;

import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.integration.parse.DocxBlockReader;
import com.naura.rfq.integration.parse.WordSourceBody;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHeight;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STHeightRule;

/** Writes answers into a copy of the original, using the parser's source anchors. */
@Slf4j
public final class AnnotatedOriginal {
    private static final String AUTHOR = "RFQ 正式应答";
    private static final Pattern PDF_PAGE = Pattern.compile("(?:page-|selection:page:)(\\d+)(?:/.*)?");
    private static final Pattern WORD_SELECTION = Pattern.compile("selection:word:([0-9/]+):(\\d+)-([0-9/]+):(\\d+)");
    private static final Pattern WORD_BODY = Pattern.compile("body/(\\d+)(?:/r(\\d+)(?:/c(\\d+)(?:(/table/0)|/(\\d+))?)?)?(?:/image-\\d+)?");
    private static final Pattern IMPORTED_PARAGRAPH = Pattern.compile("paragraph:(\\d+)");
    private static final List<String> REPLY_HEADERS = List.of("供应商答复", "供应商应答", "供应商回复", "应答", "答复", "回复");
    private static final List<String> REPLY_EXACT_HEADERS = List.of("rev", "revision");
    private static final Pattern GENERIC_HEADER = Pattern.compile(".*(日期|时间|截止|编号|状态|说明|要求|条款|备注).*");

    private AnnotatedOriginal() {}

    public record Note(String anchor, String quote, String text, String conclusion, String remark,
            boolean indexedWordSource) {
        public Note(String anchor, String quote, String text) {
            this(anchor, quote, text, null, null, false);
        }
        public Note(String anchor, String quote, String text, boolean indexedWordSource) {
            this(anchor, quote, text, null, null, indexedWordSource);
        }
        public Note(String anchor, String quote, String text, String conclusion, String remark, boolean indexedWordSource) {
            this.anchor = anchor;
            this.quote = quote;
            this.text = text;
            this.conclusion = conclusion;
            this.remark = remark;
            this.indexedWordSource = indexedWordSource;
        }
    }

    public static void requireSelectedText(byte[] original, String anchor, String quote) throws IOException {
        var note = new Note(anchor, quote, "");
        var word = WORD_SELECTION.matcher(anchor);
        String text;
        if (word.matches()) {
            try (var document = new XWPFDocument(new ByteArrayInputStream(original))) {
                text = wordSelection(document, note, word).stream().map(SelectedParagraph::text)
                    .collect(Collectors.joining(" "));
            }
        } else {
            var page = PDF_PAGE.matcher(anchor);
            if (!page.matches()) { throw missingAnchor(note); }
            try (var document = Loader.loadPDF(original)) {
                int index = sourceIndex(page.group(1), "", note);
                if (index < 1 || index > document.getNumberOfPages()) { throw missingAnchor(note); }
                var reader = new PDFTextStripper();
                reader.setSortByPosition(true);
                reader.setStartPage(index);
                reader.setEndPage(index);
                text = reader.getText(document);
            }
        }
        String normalized = normalizeQuote(text);
        int offset = 0;
        for (String line : quote.lines().map(AnnotatedOriginal::normalizeQuote).filter(value -> !value.isEmpty()).toList()) {
            int match = normalized.indexOf(line, offset);
            if (match < 0) { throw missingAnchor(note); }
            offset = match + line.length();
        }
        if (offset == 0) { throw missingAnchor(note); }
    }

    public static byte[] wordWithAnswers(byte[] original, List<Note> notes) throws IOException {
        return wordWithAnswersWithReport(original, notes, Map.of()).bytes();
    }

    /** 按每张表的导出计划回填，并返回写入回执；plans 为 null 或缺失的表走确定性规则降级。 */
    public static ExportResult wordWithAnswersWithReport(byte[] original, List<Note> notes,
                                                         Map<Integer, TableExportPlan> plans) throws IOException {
        try (var document = new XWPFDocument(new ByteArrayInputStream(original));
             var output = new ByteArrayOutputStream()) {
            var report = WordAnswerWriter.write(document, notes, plans);
            document.write(output);
            return new ExportResult(output.toByteArray(), report);
        }
    }

    /** 左侧预览实时同步专用：尽力匹配并回填已填答复，单条失配不阻塞整体同步。 */
    public static ExportResult wordWithAnswersBestEffort(byte[] original, List<Note> notes) throws IOException {
        try (var document = new XWPFDocument(new ByteArrayInputStream(original));
             var output = new ByteArrayOutputStream()) {
            var report = WordAnswerWriter.writeBestEffort(document, notes, Map.of());
            document.write(output);
            return new ExportResult(output.toByteArray(), report);
        }
    }

    public record ExportResult(byte[] bytes, WordAnswerWriter.ExportReport report) {}

    private static void allowTableRowsToExpand(XWPFParagraph paragraph) {
        var body = paragraph.getBody();
        while (body instanceof XWPFTableCell cell) {
            relaxRowHeight(cell.getTableRow());
            body = cell.getTableRow().getTable().getBody();
        }
    }

    /** EXACT 行高会把写入的答复裁掉；WPS 等工具会写出非法 hRule 值，POI 读取时直接抛枚举异常，这里一并放宽。 */
    private static void relaxRowHeight(XWPFTableRow row) {
        var properties = row.getCtRow().getTrPr();
        if (properties == null) { return; }
        for (var height : properties.getTrHeightArray()) {
            if (!height.isSetHRule() || !isFixedHeight(height)) { continue; }
            height.setHRule(STHeightRule.AT_LEAST);
        }
    }

    private static boolean isFixedHeight(CTHeight height) {
        try {
            return height.getHRule() == STHeightRule.EXACT;
        } catch (IllegalArgumentException invalidValue) {
            log.warn("表格行高规则无法识别，按固定高度放宽：{}", height.xmlText());
            return true;
        }
    }

    public static byte[] word(byte[] original, List<Note> notes) throws IOException {
        try (var document = new XWPFDocument(new ByteArrayInputStream(original));
             var output = new ByteArrayOutputStream()) {
            for (var note : notes) {
                appendWordComment(document, locateWord(document, note, false), note);
            }
            document.write(output);
            return output.toByteArray();
        }
    }

    /** 单行安全降级：在原文段落挂一条正式 Word 批注，不修改表格正文。 */
    public static void appendWordComment(XWPFDocument document, XWPFParagraph paragraph, Note note) {
        var comments = document.getDocComments();
        if (comments == null) {
            comments = document.createComments();
        }
        BigInteger id = comments.getComments().stream().map(XWPFComment::getId).map(BigInteger::new)
                .max(BigInteger::compareTo).orElse(BigInteger.valueOf(-1)).add(BigInteger.ONE);
        var comment = comments.createComment(id);
        comment.setAuthor(AUTHOR);
        for (String line : note.text().split("\\R", -1)) comment.createParagraph().createRun().setText(line);
        var xml = paragraph.getCTP();
        var rangeStart = xml.addNewCommentRangeStart();
        rangeStart.setId(id);
        try (var start = rangeStart.newCursor(); var target = xml.newCursor()) {
            if (target.toFirstChild() && (!xml.isSetPPr() || target.toNextSibling())
                    && !start.isAtSamePositionAs(target)) {
                start.moveXml(target);
            }
        }
        xml.addNewCommentRangeEnd().setId(id);
        paragraph.createRun().getCTR().addNewCommentReference().setId(id);
    }

    static XWPFParagraph locateWord(XWPFDocument document, Note note, boolean acceptRuleQuote) {
        var selection = WORD_SELECTION.matcher(note.anchor());
        if (selection.matches()) {
            StringBuilder text = new StringBuilder();
            for (var paragraph : wordSelection(document, note, selection)) {
                text.append(paragraph.text()).append(' ');
                if (contains(text.toString(), note.quote())) { return paragraph.paragraph(); }
            }
            throw missingAnchor(note);
        }
        if (note.indexedWordSource()) {
            return locateIndexedWord(document, note);
        }
        var imported = IMPORTED_PARAGRAPH.matcher(note.anchor());
        if (imported.matches()) {
            var element = at(document.getBodyElements(), Integer.parseInt(imported.group(1)), note);
            if (element instanceof XWPFParagraph paragraph && contains(paragraph.getText(), note.quote())) {
                return paragraph;
            }
            throw missingAnchor(note);
        }
        var body = WORD_BODY.matcher(note.anchor());
        if (!body.matches()) {
            throw missingAnchor(note);
        }
        IBodyElement element = at(document.getBodyElements(), Integer.parseInt(body.group(1)), note);
        if (element instanceof XWPFParagraph paragraph) {
            return paragraph;
        }
        if (!(element instanceof XWPFTable table)) {
            throw missingAnchor(note);
        }
        if (body.group(2) != null) {
            var row = at(table.getRows(), Integer.parseInt(body.group(2)), note);
            if (body.group(3) == null) {
                if (!rowContains(row, note.quote(), acceptRuleQuote)) { throw missingAnchor(note); }
                return answerParagraph(table, row, () -> longestParagraph(row.getTableCells().stream()
                        .flatMap(cell -> cell.getParagraphs().stream()), note));
            }
            var cell = at(row.getTableCells(), Integer.parseInt(body.group(3)), note);
            if (body.group(5) != null) {
                var selectedElement = at(WordSourceBody.elements(cell), Integer.parseInt(body.group(5)), note);
                if (selectedElement instanceof XWPFParagraph paragraph) { return paragraph; }
                throw missingAnchor(note);
            }
            if (body.group(4) == null) {
                var pictures = cell.getParagraphs().stream().filter(p -> p.getRuns().stream()
                        .anyMatch(run -> !run.getEmbeddedPictures().isEmpty())).toList();
                if (pictures.size() == 1) {
                    return pictures.get(0);
                }
                if (!cell.getParagraphs().isEmpty()) {
                    return cell.getParagraphs().get(0);
                }
                throw missingAnchor(note);
            }
            if (cell.getTables().size() != 1) {
                throw missingAnchor(note);
            }
            table = cell.getTables().get(0);
        }
        var matching = table.getRows().stream().filter(row -> rowContains(row, note.quote(), acceptRuleQuote)).toList();
        if (matching.size() != 1) {
            throw missingAnchor(note);
        }
        return answerParagraph(table, matching.get(0), () -> longestParagraph(matching.get(0).getTableCells().stream()
                .flatMap(cell -> cell.getParagraphs().stream()), note));
    }

    /**
     * 表头带 Rev/应答/答复列时，正文答复一律写入该列对应行的独立单元格，绝不混入原文所在单元格；
     * 没有应答列时保持原行为（写入定位到的单元格）。
     */
    static XWPFParagraph redirectToReplyColumn(XWPFParagraph paragraph) {
        var body = paragraph.getBody();
        if (!(body instanceof XWPFTableCell cell)) {
            return paragraph;
        }
        var row = cell.getTableRow();
        int column = replyColumn(row.getTable(), row);
        int current = row.getTableCells().indexOf(cell);
        if (column < 0 || column >= row.getTableCells().size() || column == current) {
            return paragraph;
        }
        var target = row.getTableCells().get(column);
        return target.getParagraphs().stream().filter(candidate -> !candidate.getText().isBlank())
                .max(java.util.Comparator.comparingInt(candidate -> candidate.getText().length()))
                .orElseGet(target::addParagraph);
    }

    /** 表头带「应答/答复/Rev」列时写入该列（含空白单元格），否则退回原行为：写入行内最长的原文段落。 */
    private static XWPFParagraph answerParagraph(XWPFTable table, XWPFTableRow row,
            java.util.function.Supplier<XWPFParagraph> fallback) {
        int column = replyColumn(table, row);
        if (column < 0 || column >= row.getTableCells().size()) {
            return fallback.get();
        }
        var cell = row.getTableCells().get(column);
        return cell.getParagraphs().stream().filter(paragraph -> !paragraph.getText().isBlank())
                .max(java.util.Comparator.comparingInt(paragraph -> paragraph.getText().length()))
                .orElse(cell.getParagraphs().get(0));
    }

    private static int replyColumn(XWPFTable table, XWPFTableRow row) {
        var header = table.getRow(0);
        if (header == null || row == header) {
            return -1;
        }
        var cells = header.getTableCells();
        for (int i = 0; i < cells.size(); i++) {
            String text = normalizeHeader(cells.get(i).getText());
            if (REPLY_HEADERS.contains(text) || REPLY_EXACT_HEADERS.contains(text)) {
                return i;
            }
        }
        for (int i = 0; i < cells.size(); i++) {
            String text = normalizeHeader(cells.get(i).getText());
            if (!text.isBlank() && !GENERIC_HEADER.matcher(text).matches()
                    && REPLY_HEADERS.stream().anyMatch(text::contains)) {
                return i;
            }
        }
        return -1;
    }

    private static String normalizeHeader(String text) {
        return text.replaceAll("[\\s（）()]", "").replaceAll("\\.+$", "").toLowerCase(Locale.ROOT);
    }

    private static XWPFParagraph longestParagraph(java.util.stream.Stream<XWPFParagraph> paragraphs, Note note) {
        return paragraphs.filter(paragraph -> !paragraph.getText().isBlank())
                .max(java.util.Comparator.comparingInt(paragraph -> paragraph.getText().length()))
                .orElseThrow(() -> missingAnchor(note));
    }

    private record ParagraphPath(int[] path, XWPFParagraph paragraph) {}
    private record SelectedParagraph(String text, XWPFParagraph paragraph) {}

    private static List<SelectedParagraph> wordSelection(XWPFDocument document, Note note, Matcher range) {
        int[] start = Arrays.stream(range.group(1).split("/")).mapToInt(segment -> sourceIndex(segment, "", note)).toArray();
        int[] end = Arrays.stream(range.group(3).split("/")).mapToInt(segment -> sourceIndex(segment, "", note)).toArray();
        List<ParagraphPath> paragraphs = new ArrayList<>();
        selectionParagraphs(WordSourceBody.elements(document), new int[0], start, end, paragraphs);
        if (paragraphs.isEmpty() || !Arrays.equals(paragraphs.get(0).path(), start)
                || !Arrays.equals(paragraphs.get(paragraphs.size() - 1).path(), end)) {
            throw missingAnchor(note);
        }
        var selected = new ArrayList<SelectedParagraph>();
        for (ParagraphPath paragraph : paragraphs) {
            byte[] bytes = nativeParagraphText(paragraph.paragraph()).getBytes(StandardCharsets.UTF_8);
            int from = Arrays.equals(paragraph.path(), start) ? sourceIndex(range.group(2), "", note) : 0;
            int to = Arrays.equals(paragraph.path(), end) ? sourceIndex(range.group(4), "", note) : bytes.length;
            if (from > to || to > bytes.length) { throw missingAnchor(note); }
            try {
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, from, to - from)).toString();
                selected.add(new SelectedParagraph(text, paragraph.paragraph()));
            } catch (CharacterCodingException exception) {
                log.error("解码 Word 选区文字失败", exception);
                throw missingAnchor(note);
            }
        }
        return selected;
    }

    private static void selectionParagraphs(List<IBodyElement> elements, int[] parent, int[] start, int[] end,
                                            List<ParagraphPath> selected) {
        int depth = parent.length;
        for (int index = 0; index < elements.size(); index++) {
            int[] path = Arrays.copyOf(parent, depth + 1);
            path[depth] = index;
            if (Arrays.compare(path, end) > 0) { break; }
            if (Arrays.compare(path, 0, path.length, start, 0, Math.min(start.length, path.length)) < 0) { continue; }
            var element = elements.get(index);
            if (element instanceof XWPFParagraph paragraph && Arrays.compare(path, start) >= 0) {
                selected.add(new ParagraphPath(path, paragraph));
            } else if (element instanceof XWPFTable table) {
                for (int row = 0; row < table.getRows().size(); row++) {
                    var cells = table.getRow(row).getTableCells();
                    for (int col = 0; col < cells.size(); col++) {
                        int[] cell = Arrays.copyOf(path, path.length + 2);
                        cell[path.length] = row;
                        cell[path.length + 1] = col;
                        selectionParagraphs(WordSourceBody.elements(cells.get(col)), cell, start, end, selected);
                    }
                }
            }
        }
    }

    private static XWPFParagraph locateIndexedWord(XWPFDocument document, Note note) {
        var parts = note.anchor().split("/");
        int index = 1;
        List<IBodyElement> elements = WordSourceBody.elements(document);
        if ("footnote".equals(parts[0]) || "endnote".equals(parts[0])) {
            var notes = "footnote".equals(parts[0]) ? document.getFootnotes() : document.getEndnotes();
            var normal = notes.stream().filter(item -> {
                var type = item.getCTFtnEdn().getType();
                return type == null || "normal".equals(type.toString());
            }).toList();
            elements = WordSourceBody.elements(at(normal, sourceIndex(parts[index++], "", note), note));
        } else if (!"body".equals(parts[0])) {
            throw missingAnchor(note);
        }
        while (index < parts.length) {
            var element = at(elements, sourceIndex(parts[index++], "", note), note);
            if (element instanceof XWPFParagraph paragraph) {
                if (index == parts.length && contains(nativeParagraphText(paragraph), note.quote())) {
                    return paragraph;
                }
                if (index == parts.length - 1 && parts[index].startsWith("image-")) {
                    int picture = sourceIndex(parts[index], "image-", note);
                    var pictures = paragraph.getRuns().stream().flatMap(run -> run.getEmbeddedPictures().stream()).toList();
                    at(pictures, picture, note);
                    return paragraph;
                }
            }
            if (element instanceof XWPFTable table && index < parts.length) {
                var row = at(table.getRows(), sourceIndex(parts[index++], "r", note), note);
                if (index == parts.length) {
                    var paragraphs = row.getTableCells().stream().flatMap(cell -> WordSourceBody.elements(cell).stream())
                            .filter(XWPFParagraph.class::isInstance).map(XWPFParagraph.class::cast).toList();
                    var quote = paragraphs.stream().map(DocxBlockReader::nativeParagraphText)
                            .collect(Collectors.joining(" "));
                    if (contains(quote, note.quote())) {
                        return answerParagraph(table, row, () -> longestParagraph(paragraphs.stream(), note));
                    }
                } else {
                    elements = WordSourceBody.elements(at(row.getTableCells(), sourceIndex(parts[index++], "c", note), note));
                    continue;
                }
            }
            throw missingAnchor(note);
        }
        throw missingAnchor(note);
    }

    private static int sourceIndex(String segment, String prefix, Note note) {
        if (!segment.startsWith(prefix) || !segment.substring(prefix.length()).matches("[0-9]{1,9}")) {
            throw missingAnchor(note);
        }
        return Integer.parseInt(segment.substring(prefix.length()));
    }

    private static boolean rowContains(XWPFTableRow row, String quote, boolean acceptRuleQuote) {
        var cells = row.getTableCells().stream().map(XWPFTableCell::getText).toList();
        return contains(String.join(" ", cells), quote)
                || acceptRuleQuote && contains(cells.stream().filter(cell -> !cell.isBlank()).collect(Collectors.joining("：")), quote);
    }

    private static boolean contains(String text, String quote) {
        String needle = normalizeQuote(quote);
        return !needle.isEmpty() && normalizeQuote(text).contains(needle);
    }

    private static String normalizeQuote(String quote) {
        return quote.replaceAll("[\\s\\p{Zs}|]+", "");
    }

    private static <T> T at(List<T> list, int index, Note note) {
        if (index >= list.size()) {
            throw missingAnchor(note);
        }
        return list.get(index);
    }

    public static byte[] pdf(byte[] original, List<Note> notes) throws IOException {
        try (var document = Loader.loadPDF(original); var output = new ByteArrayOutputStream()) {
            Map<Integer, Integer> notesPerPage = new HashMap<>();
            for (var note : notes) {
                var match = PDF_PAGE.matcher(note.anchor());
                if (!match.matches()) {
                    throw missingAnchor(note);
                }
                int pageNumber = Integer.parseInt(match.group(1));
                if (pageNumber < 1 || pageNumber > document.getNumberOfPages()) {
                    throw missingAnchor(note);
                }
                var page = document.getPage(pageNumber - 1);
                var box = page.getCropBox();
                int index = notesPerPage.merge(pageNumber, 1, Integer::sum) - 1;
                int perColumn = Math.max(1, (int) ((box.getHeight() - 12) / 20));
                float x = Math.max(box.getLowerLeftX(), box.getUpperRightX() - 24 - 20 * (index / perColumn));
                float y = Math.max(box.getLowerLeftY(), box.getUpperRightY() - 24 - 20 * (index % perColumn));
                var annotation = new PDAnnotationText();
                annotation.setName(PDAnnotationText.NAME_COMMENT);
                annotation.setTitlePopup(AUTHOR);
                annotation.setContents(note.text() + "\n客户原文：" + note.quote());
                annotation.setRectangle(new PDRectangle(x, y, 18, 18));
                annotation.setPage(page);
                page.getAnnotations().add(annotation);
            }
            document.save(output);
            return output.toByteArray();
        }
    }

    private static BusinessException missingAnchor(Note note) {
        return new BusinessException(409, "无法在原件定位条款：" + note.quote());
    }
}
