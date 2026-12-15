package com.naura.rfq.integration.parse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

/**
 * OOXML 逻辑网格：按 gridSpan / vMerge 把物理单元格展开为二维逻辑矩阵。
 * 所有按列定位（表头、应答列、备注列）必须通过本类，禁止再用物理 cells.get(col) 对齐表头。
 */
public final class WordTableGrid {
    // xmlText() 的命名空间前缀可能是 w: 或 main:，正则一律按本地名匹配。
    private static final String NS = "(?:[\\w.-]+:)?";
    private static final Pattern GRID_SPAN = Pattern.compile("<" + NS + "gridSpan\\b[^>]*?\\b" + NS + "val=\"(\\d+)\"");
    private static final Pattern V_MERGE = Pattern.compile("<" + NS + "vMerge\\b([^>]*)>");
    private static final Pattern V_MERGE_VALUE = Pattern.compile(NS + "val=\"([^\"]+)\"");
    private static final Pattern TBL_HEADER = Pattern.compile("<" + NS + "tblHeader\\b");

    public record Slot(int rowIndex, int logicalCol, int physicalCellIndex, XWPFTableCell cell,
                       boolean vMergeContinued, int colSpan) {}

    private final XWPFTable table;
    private final List<List<Slot>> rows;
    private final int columnCount;
    private final List<Integer> headerRows;

    private WordTableGrid(XWPFTable table, List<List<Slot>> rows, int columnCount, List<Integer> headerRows) {
        this.table = table;
        this.rows = rows;
        this.columnCount = columnCount;
        this.headerRows = headerRows;
    }

    public static WordTableGrid from(XWPFTable table) {
        Objects.requireNonNull(table, "table");
        List<List<Slot>> expanded = new ArrayList<>();
        List<Integer> headers = new ArrayList<>();
        int width = 0;
        for (int rowIndex = 0; rowIndex < table.getRows().size(); rowIndex++) {
            XWPFTableRow row = table.getRow(rowIndex);
            if (row == null) { continue; }
            if (TBL_HEADER.matcher(row.getCtRow().xmlText()).find()) { headers.add(rowIndex); }
            List<XWPFTableCell> cells = WordSourceBody.cells(row);
            List<Slot> logical = new ArrayList<>();
            for (int physical = 0; physical < cells.size(); physical++) {
                XWPFTableCell cell = cells.get(physical);
                int span = Math.max(1, gridSpan(cell));
                boolean continued = vMergeContinued(cell);
                int start = logical.size();
                for (int offset = 0; offset < span; offset++) {
                    logical.add(new Slot(rowIndex, start + offset, physical, cell, continued, span));
                }
            }
            width = Math.max(width, logical.size());
            expanded.add(logical);
        }
        if (headers.isEmpty()) {
            for (int index = 0; index < Math.min(3, expanded.size()); index++) { headers.add(index); }
        }
        // 行宽不足时延续该行最后一个物理单元格，避免物理下标被当成逻辑下标。
        for (List<Slot> logical : expanded) {
            while (logical.size() < width) {
                Slot last = logical.isEmpty() ? null : logical.get(logical.size() - 1);
                if (last == null) { break; }
                logical.add(new Slot(last.rowIndex(), logical.size(), last.physicalCellIndex(), last.cell(),
                        true, last.colSpan()));
            }
        }
        List<List<Slot>> immutable = expanded.stream().map(List::copyOf).toList();
        return new WordTableGrid(table, immutable, width, List.copyOf(headers));
    }

    /** 逻辑总列数（取所有行展开后的最大宽度）。 */
    public int columnCount() { return columnCount; }

    public int rowCount() { return rows.size(); }

    public XWPFTable table() { return table; }

    /** 返回第 rowIndex 行的所有逻辑列槽位（长度等于 columnCount）。 */
    public List<Slot> row(int rowIndex) {
        if (rowIndex < 0 || rowIndex >= rows.size()) { return List.of(); }
        return rows.get(rowIndex);
    }

    /** 根据物理单元格反查其在逻辑网格中的起始逻辑列号；找不到时返回 -1。 */
    public int logicalColumnOf(int rowIndex, XWPFTableCell cell) {
        if (cell == null) { return -1; }
        for (Slot slot : row(rowIndex)) {
            if (slot.cell() == cell || slot.cell().getCTTc() == cell.getCTTc()) { return slot.logicalCol(); }
        }
        return -1;
    }

    /** 表头行下标（w:tblHeader，或前 1~3 行）。 */
    public List<Integer> headerRows() { return headerRows; }

    /**
     * 多级表头按逻辑列纵向拼接（如 "应答情况 / Comply"）。
     * 同一物理单元格的 gridSpan 只取一次前缀，避免 "技术规格 / 技术规格 / 项目"。
     */
    public List<String> mergedColumnHeaders(WordRichTextExtractor extractor) {
        String[] parts = new String[columnCount];
        Arrays.fill(parts, "");
        for (int rowIndex : headerRows) {
            Set<Integer> seen = new HashSet<>();
            for (Slot slot : row(rowIndex)) {
                if (!seen.add(slot.physicalCellIndex())) { continue; }
                String text = cellText(slot.cell(), extractor);
                if (text.isEmpty()) { continue; }
                for (int col = slot.logicalCol(); col < Math.min(columnCount, slot.logicalCol() + slot.colSpan()); col++) {
                    parts[col] = parts[col].isEmpty() ? text : parts[col] + " / " + text;
                }
            }
        }
        return List.of(parts);
    }

    /** 全宽合并的章节分隔行：仅 1 个物理单元格且 colSpan == columnCount。 */
    public boolean isSectionDividerRow(int rowIndex) {
        List<Slot> logical = row(rowIndex);
        if (logical.isEmpty() || columnCount <= 0) { return false; }
        Set<Integer> physical = new HashSet<>();
        for (Slot slot : logical) { physical.add(slot.physicalCellIndex()); }
        return physical.size() == 1 && logical.get(0).colSpan() == columnCount;
    }

    private static String cellText(XWPFTableCell cell, WordRichTextExtractor extractor) {
        if (extractor != null) {
            StringBuilder text = new StringBuilder();
            for (var paragraph : cell.getParagraphs()) {
                String value = extractor.read(paragraph).cleanValidText().strip();
                if (!value.isEmpty()) {
                    if (!text.isEmpty()) { text.append(' '); }
                    text.append(value);
                }
            }
            if (!text.isEmpty()) { return text.toString(); }
        }
        return cell.getText() == null ? "" : cell.getText().strip();
    }

    private static int gridSpan(XWPFTableCell cell) {
        Matcher matcher = GRID_SPAN.matcher(cell.getCTTc().xmlText());
        return matcher.find() ? parseInt(matcher.group(1), 1) : 1;
    }

    private static boolean vMergeContinued(XWPFTableCell cell) {
        Matcher matcher = V_MERGE.matcher(cell.getCTTc().xmlText());
        if (!matcher.find()) { return false; }
        Matcher value = V_MERGE_VALUE.matcher(matcher.group(1));
        return !value.find() || !"restart".equalsIgnoreCase(value.group(1));
    }

    private static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
