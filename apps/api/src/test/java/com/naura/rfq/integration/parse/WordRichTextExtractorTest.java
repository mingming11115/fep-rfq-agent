package com.naura.rfq.integration.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WordRichTextExtractorTest {
    private static final Path SAMPLE = Path.of("src", "test", "resources", "phase2-sample.docx");

    @Test void restoresNumberingStrikeRevisionAndInlineControls() throws Exception {
        try (var input = Files.newInputStream(SAMPLE); var document = new XWPFDocument(input)) {
            var extractor = new WordRichTextExtractor(document);
            var body = WordSourceBody.elements(document);
            var first = extractor.read((XWPFParagraph) body.get(3));
            assertThat(first.semanticText()).startsWith("1.1 ").contains("300 mm");
            assertThat(first.anchorQuote()).doesNotContain("1.1");
            var second = extractor.read((XWPFParagraph) body.get(4));
            assertThat(second.semanticText()).startsWith("1.2 ").contains("~~ISO Class 5~~", "ISO Class 4");
            assertThat(second.cleanValidText()).doesNotContain("ISO Class 5").contains("ISO Class 4", "不锈钢");
            var third = extractor.read((XWPFParagraph) body.get(5));
            assertThat(third.semanticText()).startsWith("1.3 ").contains("~~500~~800");
            assertThat(third.cleanValidText()).contains("800").doesNotContain("500");
            var fifth = extractor.read((XWPFParagraph) body.get(6));
            assertThat(fifth.semanticText()).startsWith("1.4 ");
            assertThat(fifth.controls()).hasSize(3);
            assertThat(fifth.controls()).extracting(control -> control.tag()).containsExactly("cb_fat", "cb_sat", "cb_3rd");
            assertThat(fifth.controls()).extracting(control -> control.checked()).containsExactly(true, true, false);
            var sixth = extractor.read((XWPFParagraph) body.get(7));
            assertThat(sixth.semanticText()).startsWith("1.5 ").contains("[下拉选值: SECS/GEM (E30/E37)]");
            assertThat(sixth.controls().get(0).selectedValue()).isEqualTo("SECS/GEM (E30/E37)");
        }
    }

    @Test void readsParagraphsWhoseXmlRootIsTheFirstRun() throws Exception {
        try (var document = new XWPFDocument(); var output = new java.io.ByteArrayOutputStream()) {
            var paragraph = document.createParagraph();
            paragraph.createRun().setText("普通正文");
            document.write(output);
            try (var copy = new XWPFDocument(new java.io.ByteArrayInputStream(output.toByteArray()))) {
                var rich = new WordRichTextExtractor(copy).read(copy.getParagraphs().get(0));
                assertThat(rich.semanticText()).isEqualTo("普通正文");
                assertThat(rich.cleanValidText()).isEqualTo("普通正文");
                assertThat(rich.anchorQuote()).isEqualTo("普通正文");
            }
        }
    }

    @Test void readsTextboxContentWithoutPollutingAnchorQuote() throws Exception {
        try (var document = new XWPFDocument()) {
            var paragraph = document.createParagraph();
            paragraph.getCTP().set(org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP.Factory.parse(
                    "<w:p xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                            + "<w:r><w:t>正文</w:t><w:drawing><w:txbxContent><w:p><w:r><w:t>框内文字</w:t></w:r></w:p>"
                            + "</w:txbxContent></w:drawing></w:r></w:p>"));
            var rich = new WordRichTextExtractor(document).read(paragraph);
            assertThat(rich.semanticText()).contains("正文", "框内文字");
            assertThat(rich.cleanValidText()).contains("正文", "框内文字");
            assertThat(rich.anchorQuote()).isEqualTo("正文");
        }
    }

    @Test void readsTableCheckboxesDropdownPlaceholderAndVerticalMerge() throws Exception {
        try (var input = Files.newInputStream(SAMPLE); var document = new XWPFDocument(input)) {
            var body = WordSourceBody.elements(document);
            var first = (XWPFTable) body.get(9);
            var second = (XWPFTable) body.get(11);
            var extractor = new WordRichTextExtractor(document);
            var row21 = WordSourceBody.cells(first.getRow(1));
            var answer = row21.get(3).getParagraphs().stream().map(extractor::read).toList();
            assertThat(answer).flatExtracting(rich -> rich.controls()).hasSize(3);
            assertThat(answer).flatExtracting(rich -> rich.controls()).extracting(control -> control.tag())
                    .containsExactly("r21_comply", "r21_partial", "r21_not");
            var row22 = WordSourceBody.cells(first.getRow(2));
            var dropdown = extractor.read(row22.get(3).getParagraphs().get(0));
            assertThat(dropdown.controls()).hasSize(1);
            assertThat(dropdown.controls().get(0).selectedValue()).isEmpty();
            assertThat(dropdown.semanticText()).contains("[下拉未选]");
            var merged = WordSourceBody.cells(second.getRow(2)).get(1);
            assertThat(merged.getCTTc().getTcPr().getVMerge()).isNotNull();
            assertThat(DocxBlockReader.cellText(merged, extractor)).isEmpty();
            var blocks = new DocxBlockReader().read(SAMPLE);
            assertThat(blocks.stream().filter(block -> block.isTable()).flatMap(block -> block.tableRows().stream())
                    .flatMap(List::stream)).contains("EHS 安全规范");
        }
    }

    /**
     * 规格 6-4：anchorQuote 1:1 对齐 wordcraft 渲染口径（删除线 / 修订 / 勾选框 / 下拉占位符）。
     * 业务 cleanValidText 仍按口径清洗，定位文本则完整保留整句，不含自动编号。
     */
    @Test void anchorQuoteAlignsWithWordcraftRendering() throws Exception {
        try (var input = Files.newInputStream(SAMPLE); var document = new XWPFDocument(input)) {
            var body = WordSourceBody.elements(document);
            var extractor = new WordRichTextExtractor(document);

            // 1.2 样式删除线：clean 剔除 ISO Class 5，anchorQuote 完整保留，且不含自动编号 1.2。
            var s12 = extractor.read((XWPFParagraph) body.get(4));
            assertThat(s12.cleanValidText()).doesNotContain("ISO Class 5").contains("ISO Class 4", "不锈钢");
            assertThat(s12.anchorQuote()).contains("设备洁净度等级应满足 ISO Class 5 ISO Class 4 标准")
                    .doesNotContain("1.2");

            // 1.3 审阅删除 delText：clean 含 800 不含 500，anchorQuote 拼成 500800 完整句。
            var s13 = extractor.read((XWPFParagraph) body.get(5));
            assertThat(s13.cleanValidText()).contains("800").doesNotContain("500");
            assertThat(s13.anchorQuote()).isEqualTo(
                    "设备平均无故障时间（MTBF）应不低于 500800 小时，且年度综合稼动率（Uptime）不低于 92%。");

            // 1.4 内容控件勾选框：anchorQuote 保留整句，不被 ☒/☐ 截断。
            var s14 = extractor.read((XWPFParagraph) body.get(6));
            assertThat(s14.anchorQuote()).isEqualTo(
                    "验收阶段要求：☒ FAT（出厂验收）    ☒ SAT（现场验收）    ☐ 第三方机构认证");

            // 2.2 下拉框占位符：semanticText 标记未选，anchorQuote 保留 Choose an item.。
            var firstTable = (XWPFTable) body.get(9);
            var s22 = extractor.read(WordSourceBody.cells(firstTable.getRow(2)).get(3).getParagraphs().get(0));
            assertThat(s22.semanticText()).contains("[下拉未选]");
            assertThat(s22.anchorQuote()).isEqualTo("Choose an item.");

            // 2.3 规格单元格样式删除线：clean 含 ±30 不含 ±50，anchorQuote 完整保留整句。
            var s23 = extractor.read(WordSourceBody.cells(firstTable.getRow(3)).get(2).getParagraphs().get(0));
            assertThat(s23.cleanValidText()).contains("±30 μm").doesNotContain("±50 μm");
            assertThat(s23.anchorQuote()).isEqualTo(
                    "晶圆对准定位精度：±50 μm ±30 μm，重复定位精度 ≤ ±10 μm。");
        }
    }

    /** 规格 6-4：规则路径 RuleBasedExtractor 的 originalText / SourceRef.quote 同样用 wordcraft 口径。 */
    @Test void rulePathUsesAnchorQuoteForOriginalTextAndSourceRef() throws Exception {
        var requirements = new RuleBasedExtractor(new ObjectMapper())
                .extractWord(new DocxBlockReader().read(SAMPLE));
        var clause13 = requirements.stream()
                .filter(r -> "1.3".equals(r.customerClauseNo())).findFirst().orElseThrow();
        // 定位文本为 500800 完整句，不含自动编号 1.3；业务 description 为干净的 800 小时。
        assertThat(clause13.originalText()).isEqualTo(
                "设备平均无故障时间（MTBF）应不低于 500800 小时，且年度综合稼动率（Uptime）不低于 92%。")
                .doesNotContain("1.3");
        assertThat(clause13.requirementText()).contains("800 小时").doesNotContain("500");
        assertThat(clause13.sourceRefs()).singleElement()
                .satisfies(ref -> assertThat(ref.quote()).isEqualTo(clause13.originalText()));
    }
}
