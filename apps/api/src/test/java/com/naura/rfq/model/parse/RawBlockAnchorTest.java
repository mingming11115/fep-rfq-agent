package com.naura.rfq.model.parse;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RawBlockAnchorTest {
    @Test void usesCellParagraphAnchorOnlyForMatchingText() {
        var block = new RawBlock(0, RawBlock.TABLE, "1 | 规格 | 答复", List.of(List.of("1", "规格", "答复")),
                "", null, "body/0/r1", "native", null,
                List.of(new RawBlock.CellParagraphAnchor("body/0/r1/c0/0", "1"),
                        new RawBlock.CellParagraphAnchor("body/0/r1/c1/0", "精度不超过 0.03 mm")));

        assertThat(block.anchorForQuote("精度不超过 0.03 mm")).isEqualTo("body/0/r1/c1/0");
        assertThat(block.anchorForQuote("完全不同的表述")).isEqualTo("body/0/r1");
    }
}
