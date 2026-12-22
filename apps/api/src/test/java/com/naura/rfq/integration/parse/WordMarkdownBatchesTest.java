package com.naura.rfq.integration.parse;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class WordMarkdownBatchesTest {
    @Test void keepsVerticalMergeRowsInOnePrimaryBatch() {
        var content = new WordMarkdownReader.Content("[S0] 表头\n[S1] 合并首行\n[S2] 合并续行\n[S3] 后续行",
                List.of(), Set.of(0, 1, 2, 3), List.of(), List.of(Set.of(1, 2)));
        var batches = new WordMarkdownBatches(content);

        int firstEnd = batches.endOfBatch(0, 1_000, 2);
        int secondEnd = batches.endOfBatch(firstEnd, 1_000, 2);

        assertThat(firstEnd).isEqualTo(1);
        assertThat(secondEnd).isEqualTo(3);
        assertThat(batches.batch(firstEnd, secondEnd, 1_000, false).primary()).containsExactlyInAnyOrder(1, 2);
    }
}
