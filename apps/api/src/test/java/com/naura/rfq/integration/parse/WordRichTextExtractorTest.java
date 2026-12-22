package com.naura.rfq.integration.parse;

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
}
