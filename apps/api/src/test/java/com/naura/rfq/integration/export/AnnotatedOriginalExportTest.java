package com.naura.rfq.integration.export;

import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.parse.WordSourceBody;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AnnotatedOriginalExportTest {
    private static final Path SAMPLE = Path.of("src", "test", "resources", "phase2-sample.docx");

    @Test void fillsCheckboxesDropdownAndSeparateConclusionRemarkColumnsIdempotently() throws Exception {
        byte[] original = Files.readAllBytes(SAMPLE);
        var notes = List.of(
                note("body/9/r1/c2", "片内刻蚀均匀性", "Comply", "实测 WiW 1.8%"),
                note("body/9/r2/c2", "极限真空度", "Comply", ""),
                note("body/9/r3/c2", "激光对准", "Comply", "激光对准 ±20 μm"),
                note("selection:word:11/1/2/0:0-11/1/2/0:3", "设", "Comply", ""),
                note("body/11/r2/c2", "急停按钮", "不满足", "切断时间 0.8s"));
        byte[] filled = AnnotatedOriginal.wordWithAnswers(original, notes);
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            var first = document.getTables().get(0);
            var second = document.getTables().get(1);
            assertThat(checked(cell(first, 1, 3), "r21_comply")).isTrue();
            assertThat(checked(cell(first, 1, 3), "r21_partial")).isFalse();
            assertThat(checked(cell(first, 1, 3), "r21_not")).isFalse();
            assertThat(text(cell(first, 1, 3))).contains("☑");
            assertThat(text(cell(first, 1, 4))).isEqualTo("实测 WiW 1.8%");
            assertThat(dropdown(cell(first, 2, 3))).contains("Comply").doesNotContain("showingPlcHdr");
            assertThat(text(cell(first, 2, 4))).isEmpty();
            assertThat(text(cell(first, 3, 3))).isEqualTo("Comply");
            assertThat(text(cell(first, 3, 4))).isEqualTo("激光对准 ±20 μm");
            assertThat(checked(cell(second, 1, 3), "r31_yes")).as(cell(second, 1, 3).getCTTc().xmlText()).isTrue();
            assertThat(checked(cell(second, 1, 4), "r31_no")).isFalse();
            assertThat(text(cell(second, 1, 3))).contains("☑");
            assertThat(text(cell(second, 1, 4))).contains("☐");
            assertThat(checked(cell(second, 2, 3), "r32_yes")).isFalse();
            assertThat(checked(cell(second, 2, 4), "r32_no")).isTrue();
            assertThat(text(cell(second, 2, 4))).contains("☑");
            assertThat(text(cell(second, 2, 5))).isEqualTo("切断时间 0.8s");
        }
        byte[] repeated = AnnotatedOriginal.wordWithAnswers(filled, notes);
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(repeated))) {
            assertThat(text(cell(document.getTables().get(0), 1, 4))).isEqualTo("实测 WiW 1.8%");
            assertThat(text(cell(document.getTables().get(1), 2, 5))).isEqualTo("切断时间 0.8s");
        }
        // 覆盖已有备注时应替换而非追加。
        var updatedNotes = List.of(
                note("body/9/r1/c2", "片内刻蚀均匀性", "Comply", "复测 WiW 1.5%"),
                note("body/11/r2/c2", "急停按钮", "Comply", "已整改至 0.3s"));
        byte[] overwritten = AnnotatedOriginal.wordWithAnswers(filled, updatedNotes);
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(overwritten))) {
            assertThat(text(cell(document.getTables().get(0), 1, 4))).isEqualTo("复测 WiW 1.5%");
            assertThat(checked(cell(document.getTables().get(1), 2, 3), "r32_yes")).isTrue();
            assertThat(checked(cell(document.getTables().get(1), 2, 4), "r32_no")).isFalse();
            assertThat(text(cell(document.getTables().get(1), 2, 5))).isEqualTo("已整改至 0.3s");
        }
    }

    private static Note note(String anchor, String quote, String conclusion, String remark) {
        return new Note(anchor, quote, "结论：" + conclusion + "\n答复：" + remark, conclusion, remark, false);
    }

    private static org.apache.poi.xwpf.usermodel.XWPFTableCell cell(org.apache.poi.xwpf.usermodel.XWPFTable table,
            int row, int column) {
        return WordSourceBody.cells(table.getRow(row)).get(column);
    }

    private static String text(org.apache.poi.xwpf.usermodel.XWPFTableCell cell) {
        return cell.getText().strip();
    }

    private static String dropdown(org.apache.poi.xwpf.usermodel.XWPFTableCell cell) {
        return cell.getCTTc().xmlText();
    }

    private static boolean checked(org.apache.poi.xwpf.usermodel.XWPFTableCell cell, String tag) {
        String xml = cell.getCTTc().xmlText();
        int start = xml.indexOf("w:val=\"" + tag + "\"");
        assertThat(start).as("control %s", tag).isNotNegative();
        int control = xml.lastIndexOf("<w:sdt>", start);
        int end = xml.indexOf("</w:sdt>", start);
        String body = xml.substring(control, end);
        return body.contains("w14:checked w14:val=\"1\"") || body.contains("w14:checked w14:val=\"true\"");
    }
}
