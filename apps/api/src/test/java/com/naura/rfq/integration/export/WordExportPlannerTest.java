package com.naura.rfq.integration.export;

import static com.naura.rfq.integration.WordTestDocs.bytes;
import static com.naura.rfq.integration.WordTestDocs.cellXml;
import static com.naura.rfq.integration.WordTestDocs.document;
import static com.naura.rfq.integration.WordTestDocs.dropdownCellXml;
import static com.naura.rfq.integration.WordTestDocs.header;
import static com.naura.rfq.integration.WordTestDocs.table;
import static com.naura.rfq.integration.WordTestDocs.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.parse.ParseHttpClient;
import com.naura.rfq.integration.parse.WordSourceBody;
import java.util.List;
import java.util.Map;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.junit.jupiter.api.Test;

class WordExportPlannerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void caseAEnglishAbbreviationsAreWrittenVerbatim() throws Exception {
        byte[] original = simpleTable(null);
        WordExportPlanner planner = plannerWithPlan("""
                {"strategy":"text_col","conclusionCol":1,"remarkCol":-1,
                 "valueMap":{"Comply":"C","有条件 Comply":"PC","不满足":"NC","不适用":"NA"},
                 "confidence":0.95,"reason":"依据图例"}
                """);
        var plans = planner.plan(original);
        assertThat(plans).hasSize(1);
        assertThat(plans.get(0).usableForDirectWrite()).isTrue();

        byte[] filled = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(note("body/0/r1/c0", "刻蚀均匀性", "Comply"),
                        note("body/0/r2/c0", "极限真空度", "不满足")), Map.of(0, plans.get(0))).bytes();
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            assertThat(cell(document.getTables().get(0), 1, 1).getText()).isEqualTo("C");
            assertThat(cell(document.getTables().get(0), 2, 1).getText()).isEqualTo("NC");
        }
    }

    @Test
    void caseBJapaneseSymbolsSelectDropdownAndClearPlaceholder() throws Exception {
        byte[] original = simpleTable(dropdownCellXml("请选择", "○", "△", "×"));
        WordExportPlanner planner = plannerWithPlan("""
                {"strategy":"dropdown_col","conclusionCol":1,"remarkCol":-1,
                 "valueMap":{"Comply":"○","有条件 Comply":"△","不满足":"×"},
                 "confidence":0.9,"reason":"依据下拉框枚举"}
                """);
        var plan = planner.plan(original).get(0);
        byte[] filled = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(note("body/0/r1/c0", "刻蚀均匀性", "Comply"),
                        note("body/0/r2/c0", "极限真空度", "不满足")), Map.of(0, plan)).bytes();
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            String complied = cell(document.getTables().get(0), 1, 1).getCTTc().xmlText();
            String failed = cell(document.getTables().get(0), 2, 1).getCTTc().xmlText();
            assertThat(complied).contains("○").doesNotContain("showingPlcHdr");
            assertThat(failed).contains("×").doesNotContain("showingPlcHdr");
        }
    }

    @Test
    void caseCCustomLettersDoNotConfuseComplyWithTokenC() throws Exception {
        byte[] original = simpleTable(null);
        WordExportPlanner planner = plannerWithPlan("""
                {"strategy":"text_col","conclusionCol":1,"remarkCol":-1,
                 "valueMap":{"Comply":"A","不满足":"C"},
                 "confidence":0.9,"reason":"A=Fully Comply, B=Deviation, C=Not Comply"}
                """);
        var plan = planner.plan(original).get(0);
        byte[] filled = AnnotatedOriginal.wordWithAnswersWithReport(original,
                List.of(note("body/0/r1/c0", "刻蚀均匀性", "Comply"),
                        note("body/0/r2/c0", "极限真空度", "不满足")), Map.of(0, plan)).bytes();
        try (var document = new XWPFDocument(new java.io.ByteArrayInputStream(filled))) {
            assertThat(cell(document.getTables().get(0), 1, 1).getText()).isEqualTo("A");
            assertThat(cell(document.getTables().get(0), 2, 1).getText()).isEqualTo("C");
        }
    }

    @Test
    void caseDDisabledLlmAndOutOfRangeColumnsFallBackDeterministically() throws Exception {
        byte[] original = simpleTable(null);
        ParseHttpClient http = mock(ParseHttpClient.class);
        var disabled = new ParseIntegrationProperties(false);
        var planner = new WordExportPlanner(http, disabled, json);
        var rulePlan = planner.plan(original).get(0);
        assertThat(rulePlan.conclusionCol()).isBetween(0, 1);
        assertThat(rulePlan.usableForDirectWrite()).isTrue();
        verify(http, never()).post(any(), any(), any());

        var illegal = new WordExportPlanner(http, enabledProperties(), json);
        when(http.post(any(), any(), any())).thenReturn(json.createObjectNode());
        when(http.modelContent(any())).thenReturn(json.readTree("""
                {"strategy":"text_col","conclusionCol":99,"remarkCol":-1,"confidence":0.9}
                """));
        var fallback = illegal.plan(original).get(0);
        assertThat(fallback.conclusionCol()).isBetween(0, 1);
        assertThat(fallback.strategy()).isEqualTo("text_col");
        assertThat(fallback.reason()).contains("规则识别");
    }

    private WordExportPlanner plannerWithPlan(String planJson) throws Exception {
        ParseHttpClient http = mock(ParseHttpClient.class);
        when(http.post(any(), any(), any())).thenReturn(json.createObjectNode());
        when(http.modelContent(any())).thenReturn(json.readTree(planJson));
        return new WordExportPlanner(http, enabledProperties(), json);
    }

    private ParseIntegrationProperties enabledProperties() {
        var properties = new ParseIntegrationProperties(true);
        properties.getLlm().setModel("planning-model");
        properties.getLlm().setUrl("http://localhost/v1/chat/completions");
        return properties;
    }

    private static byte[] simpleTable(String answerCellXml) throws Exception {
        try (var document = document()) {
            XWPFTable table = table(document, 3, 2);
            header(table.getRow(0));
            text(table.getRow(0).getCell(0), "项目");
            text(table.getRow(0).getCell(1), "应答结论 (Compliance)");
            text(table.getRow(1).getCell(0), "刻蚀均匀性");
            text(table.getRow(1).getCell(1), "");
            text(table.getRow(2).getCell(0), "极限真空度");
            text(table.getRow(2).getCell(1), "");
            if (answerCellXml != null) {
                cellXml(table.getRow(1).getCell(1), answerCellXml);
                cellXml(table.getRow(2).getCell(1), answerCellXml);
            }
            return bytes(document);
        }
    }

    private static Note note(String anchor, String quote, String conclusion) {
        return new Note(anchor, quote, "结论：" + conclusion, conclusion, "", false);
    }

    private static XWPFTableCell cell(XWPFTable table, int row, int column) {
        return WordSourceBody.cells(table.getRow(row)).get(column);
    }
}
