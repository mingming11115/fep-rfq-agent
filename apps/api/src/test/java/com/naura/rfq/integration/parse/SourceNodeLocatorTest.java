package com.naura.rfq.integration.parse;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.model.parse.ExtractedRequirement;
import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.model.parse.SourceRef;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 第 3 节：模型只选 [S编号]，后端严格查表取原生 (anchor, anchorQuote) 生成 SourceRef。
 */
class SourceNodeLocatorTest {
    private final ObjectMapper json = new ObjectMapper();

    /** 一行三列的应答表：应答槽位单元格另外分配了 S100000。 */
    private WordMarkdownReader.Content tableContent() {
        var row = new RawBlock(1, RawBlock.TABLE, "额定负载 | 5 kg | ○ △ ×",
                List.of(List.of("额定负载", "5 kg", "○ △ ×")), "", null, "body/3/r1", "native", null,
                List.of(new RawBlock.CellParagraphAnchor("body/3/r1/c0/0", "额定负载"),
                        new RawBlock.CellParagraphAnchor("body/3/r1/c2/0", "○ △ ×")));
        var slot = new SourceNode(100_000, "body/3/r1/c2", "○ △ ×", "○ △ ×", true);
        String markdown = "| [S1] 额定负载 | 5 kg | [S100000] ○ △ × |";
        return new WordMarkdownReader.Content(markdown, List.of(row), Set.of(1, 100_000), List.of(), List.of(),
                SourceNodeIndex.of(List.of(row), Map.of(100_000, slot), Map.of(100_000, 1)));
    }

    private WordMarkdownExtractor extractor() {
        return new WordMarkdownExtractor(new ParseIntegrationProperties(false), new ParseHttpClient(json),
                new RuleBasedExtractor(json));
    }

    @Test
    void primarySupportingAndAnswerSlotResolveToNativeAnchorsInsteadOfModelText() throws Exception {
        var output = json.readTree("""
                {"requirements":[{"customerClauseNo":"","title":"额定负载",
                  "requirementText":"额定负载在任何工况下都不小于 5 kg。","specification":"5 kg",
                  "primarySourceId":"S1","supportingSourceIds":[],"answerSlotId":"S100000"}],
                  "ignoredSourceRefs":[]}
                """);

        var result = extractor().validate(output, tableContent(), "markitdown+llm:test", List.of());

        assertThat(result.requirements()).singleElement().satisfies(clause -> {
            assertThat(clause.blockIndex()).isEqualTo(1);
            // 主定位取原生单元格段落文字，槽位单独追加，绝不采用模型改写的 requirementText。
            assertThat(clause.sourceRefs()).containsExactly(
                    new SourceRef("body/3/r1/c0/0", "额定负载"),
                    new SourceRef("body/3/r1/c2", "○ △ ×"));
            assertThat(clause.originalText()).doesNotContain("任何工况");
        });
    }

    @Test
    void unknownIdsKeepTheClauseUnlocatedInsteadOfGuessing() throws Exception {
        var output = json.readTree("""
                {"requirements":[{"title":"额定负载","requirementText":"额定负载为 5 kg。",
                  "primarySourceId":"S999","supportingSourceIds":["S998"],"answerSlotId":"S997"}],
                  "ignoredSourceRefs":[]}
                """);

        var result = extractor().validate(output, tableContent(), "markitdown+llm:test", List.of());

        assertThat(result.requirements()).singleElement().satisfies(clause -> {
            assertThat(clause.blockIndex()).isEqualTo(-1);
            assertThat(clause.sourceRefs()).isEmpty();
            assertThat(clause.reviewReasons()).contains("无法定位");
        });
    }

    @Test
    void legacySourceRefsArrayStillWorksWhenOnlyTheArrayIsReturned() throws Exception {
        var output = json.readTree("""
                {"requirements":[{"title":"额定负载","requirementText":"额定负载为 5 kg。",
                  "sourceRefs":["S1","S100000"]}],"ignoredSourceRefs":[]}
                """);

        var result = extractor().validate(output, tableContent(), "markitdown+llm:test", List.of());

        assertThat(result.requirements()).singleElement()
                .extracting(ExtractedRequirement::sourceRefs)
                .isEqualTo(List.of(new SourceRef("body/3/r1/c0/0", "额定负载"),
                        new SourceRef("body/3/r1/c2", "○ △ ×")));
    }
}
