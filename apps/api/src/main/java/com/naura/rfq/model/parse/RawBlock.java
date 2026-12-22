package com.naura.rfq.model.parse;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigInteger;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A readable unit produced by the document readers and shared by every extractor.
 * Paragraph and image blocks carry text; table blocks additionally carry logical rows.
 */
public record RawBlock(
        int index,
        String type,
        String text,
        List<List<String>> tableRows,
        String sectionPath,
        String clauseNo,
        String anchor,
        String provenance,
        String issue,
        @JsonIgnore ParagraphLayout paragraphLayout,
        @JsonIgnore MineruTable mineruTable,
        @JsonIgnore List<CellParagraphAnchor> cellParagraphAnchors,
        @JsonIgnore String anchorQuote,
        @JsonIgnore List<String> rowAnchorQuotes) {

    public static final String PARAGRAPH = "paragraph";
    public static final String TABLE = "table";
    public static final String IMAGE = "image";

    public record ParagraphLayout(int textStartTwips, int headingLevel, BigInteger listId, int listLevel) { }
    public record MineruTable(String html, int pageIndex, List<Integer> sourceRows, List<List<String>> sourceCells) { }
    public record CellParagraphAnchor(String anchor, String text) { }

    public RawBlock(int index, String type, String text, List<List<String>> tableRows,
            String sectionPath, String clauseNo, String anchor, String provenance, String issue,
            ParagraphLayout paragraphLayout, MineruTable mineruTable) {
        this(index, type, text, tableRows, sectionPath, clauseNo, anchor, provenance, issue,
                paragraphLayout, mineruTable, List.of(), null, List.of());
    }

    public RawBlock(int index, String type, String text, List<List<String>> tableRows,
            String sectionPath, String clauseNo, String anchor, String provenance, String issue,
            ParagraphLayout paragraphLayout) {
        this(index, type, text, tableRows, sectionPath, clauseNo, anchor, provenance, issue, paragraphLayout, null, List.of(), null, List.of());
    }

    public RawBlock(int index, String type, String text, List<List<String>> tableRows,
            String sectionPath, String clauseNo, String anchor, String provenance, String issue,
            List<CellParagraphAnchor> cellParagraphAnchors) {
        this(index, type, text, tableRows, sectionPath, clauseNo, anchor, provenance, issue, null, null, cellParagraphAnchors, null, List.of());
    }

    public RawBlock(int index, String type, String text, List<List<String>> tableRows,
            String sectionPath, String clauseNo, String anchor, String provenance, String issue) {
        this(index, type, text, tableRows, sectionPath, clauseNo, anchor, provenance, issue,
                (ParagraphLayout) null);
    }

    public RawBlock(int index, String type, String text, List<List<String>> tableRows,
            String sectionPath, String clauseNo, String anchor) {
        this(index, type, text, tableRows, sectionPath, clauseNo, anchor, "native", null);
    }

    public static RawBlock paragraph(int index, String text, String sectionPath, String clauseNo, String anchor) {
        return new RawBlock(index, PARAGRAPH, text, List.of(), sectionPath, clauseNo, anchor);
    }

    public static RawBlock wordParagraph(int index, String text, String sectionPath, String anchor, ParagraphLayout layout) {
        return new RawBlock(index, PARAGRAPH, text, List.of(), sectionPath, null, anchor, "native", null, layout);
    }

    /** Word 段落：业务 text 与定位 anchorQuote 分离，确保 wordcraft 可整句高亮。 */
    public static RawBlock wordParagraph(int index, String text, String sectionPath, String anchor,
            ParagraphLayout layout, String anchorQuote) {
        return new RawBlock(index, PARAGRAPH, text, List.of(), sectionPath, null, anchor, "native", null,
                layout, null, List.of(), anchorQuote, List.of());
    }

    public static RawBlock table(int index, List<List<String>> rows, String sectionPath, String anchor) {
        String flattened = rows.stream()
                .map(row -> String.join(" | ", row))
                .collect(Collectors.joining("\n"));
        return new RawBlock(index, TABLE, flattened, rows, sectionPath, null, anchor);
    }

    /** Word 表格：额外保存每行按空格拼接的 anchorQuote（vMerge 续接单元格留空，不继承上一行文本）。 */
    public static RawBlock table(int index, List<List<String>> rows, String sectionPath, String anchor,
            List<String> rowAnchorQuotes) {
        String flattened = rows.stream()
                .map(row -> String.join(" | ", row))
                .collect(Collectors.joining("\n"));
        return new RawBlock(index, TABLE, flattened, rows, sectionPath, null, anchor, "native", null,
                null, null, List.of(), null, rowAnchorQuotes);
    }

    public static RawBlock image(int index, String caption, String sectionPath, String anchor) {
        return new RawBlock(index, IMAGE, caption, List.of(), sectionPath, null, anchor);
    }

    public boolean isTable() {
        return TABLE.equals(type);
    }

    public boolean hasText() {
        return text != null && !text.isBlank();
    }

    /** Uses the most specific table-cell paragraph anchor that contains the extracted quote. */
    public String anchorForQuote(String quote) {
        if (cellParagraphAnchors == null || cellParagraphAnchors.isEmpty() || quote == null || quote.isBlank()) {
            return anchor;
        }
        String needle = quote.replaceAll("\\s+", "");
        for (var candidate : cellParagraphAnchors) {
            String value = candidate.text() == null ? "" : candidate.text().replaceAll("\\s+", "");
            if (!needle.isEmpty() && (value.contains(needle) || value.length() >= 4 && needle.contains(value))) {
                return candidate.anchor();
            }
        }
        return anchor;
    }

    /**
     * Returns a WordCraft-compatible (anchor, quote) pair: when narrowed to a table-cell paragraph,
     * the quote must come from that same paragraph instead of the pipe-joined whole table row.
     */
    public SourceRef sourceRefForQuote(String quote) {
        if (cellParagraphAnchors == null || cellParagraphAnchors.isEmpty()) {
            return new SourceRef(anchor, text);
        }
        String needle = quote == null ? "" : quote.replaceAll("\\s+", "");
        if (!needle.isEmpty()) {
            for (var candidate : cellParagraphAnchors) {
                String value = candidate.text() == null ? "" : candidate.text();
                String folded = value.replaceAll("\\s+", "");
                if (!folded.isEmpty() && (folded.contains(needle) || folded.length() >= 4 && needle.contains(folded))) {
                    return new SourceRef(candidate.anchor(), value);
                }
            }
        }
        // Fallback to the longest non-blank cell paragraph so anchor and quote always stay consistent.
        var longest = cellParagraphAnchors.stream()
                .filter(c -> c.text() != null && !c.text().isBlank())
                .max(java.util.Comparator.comparingInt(c -> c.text().length()));
        return longest.map(c -> new SourceRef(c.anchor(), c.text())).orElseGet(() -> new SourceRef(anchor, text));
    }

    /** 表格数据行对应的 wordcraft 口径定位文本；无记录时返回空串，调用方回退到业务文本。 */
    public String anchorQuoteForRow(int rowIndex) {
        if (rowAnchorQuotes == null || rowIndex < 0 || rowIndex >= rowAnchorQuotes.size()) {
            return "";
        }
        String value = rowAnchorQuotes.get(rowIndex);
        return value == null ? "" : value;
    }
}
