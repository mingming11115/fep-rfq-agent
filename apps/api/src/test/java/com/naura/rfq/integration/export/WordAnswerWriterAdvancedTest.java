package com.naura.rfq.integration.export;

import static com.naura.rfq.integration.WordTestDocs.bytes;
import static com.naura.rfq.integration.WordTestDocs.document;
import static com.naura.rfq.integration.WordTestDocs.gridSpan;
import static com.naura.rfq.integration.WordTestDocs.header;
import static com.naura.rfq.integration.WordTestDocs.removeCell;
import static com.naura.rfq.integration.WordTestDocs.table;
import static com.naura.rfq.integration.WordTestDocs.text;
import static org.assertj.core.api.Assertions.assertThat;

import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.parse.WordSourceBody;
import java.util.List;
import java.util.Map;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.junit.jupiter.api.Test;

class WordAnswerWriterAdvancedTest {

    @Test
    void nestedSubtableBacktracksToOuterComplianceAndRemarksColumns() throws Exception {
        byte[] original;
        try (var document = document()) {
            XWPFTable outer = table(document, 2, 4);
            header(outer.getRow(0));
            text(outer.getRow(0).getCell(0), "项目");
            text(outer.getRow(0).getCell(1), "规格");
            text(outer.getRow(0).getCell(2), "Compliance");
            text(outer.getRow(0).getCell(3), "Remarks");
            text(outer.getRow(1).getCell(0), "规格项");
            var nested = outer.getRow(1).getCell(1).getCTTc().addNewTbl();
            var nestedRow = nested.addNewTr();
            nestedRow.addNewTc().addNewP().addNewR().addNewT().setStringValue("刻蚀均匀性");
            text(outer.getRow(1).getCell(2), "");
            text(outer.getRow(1).getCell(3), "");
            original = bytes(document);
        }
        var plan = new TableExportPlan(0, "independent_checkbox_cols", -1, 3,
                Map.of("Comply", 2), Map.of(), "leave_blank", 0.9, "test");
        byte[] filled = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(new Note("body/0/r1/c1/table/0", "刻蚀均匀性",
                        "结论：Comply\n答复：实测 1.8%", "Comply", "实测 1.8%", false)),
                Map.of(0, plan)).bytes();
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            XWPFTable outer = document.getTables().get(0);
            assertThat(cell(outer, 1, 2).getText()).contains("☑");
            assertThat(cell(outer, 1, 3).getText()).isEqualTo("实测 1.8%");
        }
    }

    @Test
    void lowConfidencePlanLeavesBodyUntouchedAndAppendsWordComment() throws Exception {
        byte[] original;
        try (var document = document()) {
            XWPFTable table = table(document, 2, 2);
            header(table.getRow(0));
            text(table.getRow(0).getCell(0), "项目");
            text(table.getRow(0).getCell(1), "应答结论");
            text(table.getRow(1).getCell(0), "刻蚀均匀性");
            text(table.getRow(1).getCell(1), "原件值");
            original = bytes(document);
        }
        var plan = new TableExportPlan(0, "comment_fallback", -1, -1, Map.of(), Map.of(),
                "leave_blank", 0.4, "低置信");
        var result = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(new Note("body/0/r1/c0", "刻蚀均匀性",
                        "结论：Comply\n答复：安全答复", "Comply", "安全答复", false)),
                Map.of(0, plan));
        assertThat(result.report().fallbackComments()).isEqualTo(1);
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(result.bytes()))) {
            assertThat(cell(document.getTables().get(0), 1, 1).getText()).isEqualTo("原件值");
            assertThat(document.getComments()).hasSize(1);
            assertThat(document.getComments()[0].getText()).contains("安全答复");
        }
    }

    @Test
    void multiLevelGridSpanHeaderWritesConclusionAndRemarkToLogicalColumns() throws Exception {
        byte[] original;
        try (var document = document()) {
            XWPFTable table = table(document, 3, 4);
            var row0 = table.getRow(0);
            removeCell(row0, 3);
            removeCell(row0, 1);
            text(row0.getCell(0), "技术规格");
            text(row0.getCell(1), "应答情况");
            gridSpan(row0.getCell(0), 2);
            gridSpan(row0.getCell(1), 2);
            header(row0);
            var row1 = table.getRow(1);
            text(row1.getCell(0), "项目");
            text(row1.getCell(1), "规格");
            text(row1.getCell(2), "Comply");
            text(row1.getCell(3), "Not Comply");
            header(row1);
            var row2 = table.getRow(2);
            removeCell(row2, 3);
            text(row2.getCell(0), "均匀性");
            gridSpan(row2.getCell(0), 2);
            text(row2.getCell(1), "");
            text(row2.getCell(2), "");
            original = bytes(document);
        }
        var plan = new TableExportPlan(0, "text_col", 2, 3, Map.of(),
                Map.of("不满足", "NC"), "leave_blank", 0.9, "test");
        byte[] filled = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(new Note("body/0/r2/c0", "均匀性",
                        "结论：不满足\n答复：备注X", "不满足", "备注X", false)),
                Map.of(0, plan)).bytes();
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            XWPFTable table = document.getTables().get(0);
            assertThat(cell(table, 2, 0).getText()).isEqualTo("均匀性");
            // 物理列 1 实际是逻辑列 2（结论列），物理列 2 是逻辑列 3（备注列）。
            assertThat(cell(table, 2, 1).getText()).isEqualTo("NC");
            assertThat(cell(table, 2, 2).getText()).isEqualTo("备注X");
        }
    }

    private static XWPFTableCell cell(XWPFTable table, int row, int column) {
        return WordSourceBody.cells(table.getRow(row)).get(column);
    }
}
