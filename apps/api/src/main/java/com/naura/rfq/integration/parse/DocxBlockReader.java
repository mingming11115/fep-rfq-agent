package com.naura.rfq.integration.parse;

import com.naura.rfq.model.parse.RawBlock;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Reads DOCX body content in document order. Paragraph and table anchors are used
 * instead of page numbers because Word pagination depends on the rendering environment.
 */
@Component
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class DocxBlockReader implements DocumentBlockReader {

    @Autowired
    private OcrClient ocr;

    private static final Pattern LEVEL = Pattern.compile("(\\d+)");

    @Override
    public boolean supports(String filename, String contentType) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        return name.endsWith(".docx") || (contentType != null && contentType.contains("wordprocessingml"));
    }

    @Override
    public List<RawBlock> read(Path file) throws DocumentReadException {
        try (InputStream input = Files.newInputStream(file);
                XWPFDocument document = new XWPFDocument(input)) {
            List<RawBlock> blocks = new ArrayList<>();
            List<String> sections = new ArrayList<>();
            int[] images = {0};
            readBody(WordSourceBody.elements(document), blocks, sections, images, "body", new WordRichTextExtractor(document));
            return blocks;
        } catch (Exception exception) {
            log.error("读取 DOCX 文档失败 errorType={}", exception.getClass().getSimpleName());
            throw new DocumentReadException("DOCX 读取失败，请确认文件完整且未加密", exception);
        }
    }

    private void readBody(List<IBodyElement> elements, List<RawBlock> blocks, List<String> sections,
            int[] images, String parentAnchor, WordRichTextExtractor extractor) {
        int elementIndex = 0;
        for (IBodyElement element : elements) {
            String anchor = parentAnchor + "/" + elementIndex++;
            if (element instanceof XWPFParagraph paragraph) {
                String rawText = paragraph.getText();
                var rich = extractor.read(paragraph);
                String text = clean(rich.cleanValidText());
                var layout = WordParagraphLayout.read(paragraph, rawText, headingLevel(paragraph.getStyle()));
                int level = layout.headingLevel();
                if (level > 0 && !text.isBlank()) {
                    applyHeading(sections, level, text);
                }
                if (!text.isBlank()) {
                    blocks.add(RawBlock.wordParagraph(blocks.size(), text, sectionPath(sections), anchor, layout,
                            rich.anchorQuote()));
                }
                readPictures(paragraph, blocks, sections, images, anchor);
            } else if (element instanceof XWPFTable table) {
                List<List<String>> rows = new ArrayList<>();
                List<String> rowAnchorQuotes = new ArrayList<>();
                List<String> previous = List.of();
                for (XWPFTableRow row : table.getRows()) {
                    var tableCells = WordSourceBody.cells(row);
                    List<String> cells = new ArrayList<>();
                    List<String> quotes = new ArrayList<>();
                    for (int cellIndex = 0; cellIndex < tableCells.size(); cellIndex++) {
                        var cell = tableCells.get(cellIndex);
                        String value = cellText(cell, extractor);
                        String quote = cellAnchorQuote(cell, extractor);
                        var merge = cell.getCTTc().getTcPr() == null ? null : cell.getCTTc().getTcPr().getVMerge();
                        boolean continued = merge != null && !merge.isSetVal();
                        if (continued && cellIndex < previous.size()) {
                            // 业务文本沿用 vMerge 继承值；定位 quote 留空，不含上一行复制文字。
                            value = previous.get(cellIndex);
                            quote = "";
                        }
                        cells.add(value);
                        quotes.add(quote);
                    }
                    if (cells.stream().anyMatch(c -> !c.isBlank())) {
                        rows.add(cells);
                        rowAnchorQuotes.add(joinQuotes(quotes));
                        previous = cells;
                    }
                }
                if (!rows.isEmpty()) {
                    blocks.add(RawBlock.table(blocks.size(), rows, sectionPath(sections), anchor, rowAnchorQuotes));
                }
                int rowIndex = 0;
                for (XWPFTableRow row : table.getRows()) {
                    int cellIndex = 0;
                    for (XWPFTableCell cell : WordSourceBody.cells(row)) {
                        String cellAnchor = anchor + "/r" + rowIndex + "/c" + cellIndex++;
                        for (XWPFParagraph paragraph : cell.getParagraphs()) readPictures(paragraph, blocks, sections, images, cellAnchor);
                        for (XWPFTable nested : cell.getTables()) readBody(List.of(nested), blocks, sections, images, cellAnchor + "/table", extractor);
                    }
                    rowIndex++;
                }
            }
        }
    }

    void readPictures(XWPFParagraph paragraph, List<RawBlock> blocks, List<String> sections,
            int[] images, String anchor) {
        int pictureIndex = 0;
        for (XWPFRun run : paragraph.getRuns()) {
            for (var picture : run.getEmbeddedPictures()) {
                String location = anchor + "/image-" + pictureIndex++;
                if (++images[0] > ocr.maxImages()) {
                    blocks.add(ocr.pending(blocks.size(), sectionPath(sections), location, "图片超过 OCR 数量上限，待人工核对"));
                    continue;
                }
                var data = picture.getPictureData();
                if (data == null) {
                    blocks.add(ocr.pending(blocks.size(), sectionPath(sections), location, "图片数据缺失，待人工核对"));
                } else {
                    blocks.add(ocr.recognise(blocks.size(), data.getData(), data.getPackagePart().getContentType(), sectionPath(sections), location));
                }
            }
        }
    }

    /** Heading style ids look like "1", "Heading2" or a localized style name containing 标题. */
    static int headingLevel(String style) {
        if (style == null || style.isBlank()) {
            return 0;
        }
        String lower = style.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("heading") && !style.contains("标题") && !lower.equals("title")) {
            return 0;
        }
        Matcher matcher = LEVEL.matcher(lower);
        if (matcher.find()) {
            return Math.min(Integer.parseInt(matcher.group(1)), 6);
        }
        return 1;
    }

    static void applyHeading(List<String> sections, int level, String text) {
        while (sections.size() < level) {
            sections.add("");
        }
        sections.set(level - 1, text);
        while (sections.size() > level) {
            sections.remove(sections.size() - 1);
        }
    }

    static String sectionPath(List<String> sections) {
        String joined = sections.stream().filter(part -> !part.isBlank()).collect(Collectors.joining(" / "));
        return joined.length() > 480 ? joined.substring(0, 480) : joined;
    }

    static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\u00a0', ' ')
                .replaceAll("[\\t\\r]+", " ")
                .replaceAll(" ?\\n ?", " ")
                .replaceAll(" {2,}", " ")
                .trim();
    }

    static String cellText(XWPFTableCell cell, WordRichTextExtractor extractor) {
        return WordSourceBody.elements(cell).stream().filter(XWPFParagraph.class::isInstance)
                .map(XWPFParagraph.class::cast).map(paragraph -> clean(extractor.read(paragraph).cleanValidText()))
                .filter(value -> !value.isEmpty()).collect(Collectors.joining(" / "));
    }

    /** 单元格的 wordcraft 口径定位文本：拼接各段落 anchorQuote，不混入业务清洗或" / "分隔。 */
    static String cellAnchorQuote(XWPFTableCell cell, WordRichTextExtractor extractor) {
        return WordSourceBody.elements(cell).stream().filter(XWPFParagraph.class::isInstance)
                .map(XWPFParagraph.class::cast).map(paragraph -> extractor.read(paragraph).anchorQuote())
                .filter(value -> !value.isEmpty()).collect(Collectors.joining(" "));
    }

    /** 行级定位文本按空格拼接单元格 quote，与 wordcraft 跨单元格检索一致。 */
    static String joinQuotes(List<String> quotes) {
        return quotes.stream().filter(value -> value != null && !value.isBlank())
                .collect(Collectors.joining(" "));
    }

    public static String nativeParagraphText(XWPFParagraph paragraph) {
        return new WordRichTextExtractor(paragraph.getDocument()).read(paragraph).cleanValidText()
                .replaceAll("\\[(?:footnote|endnote)Ref:-?\\d+]", "");
    }
}
