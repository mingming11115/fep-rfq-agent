package com.naura.rfq.service;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MatchTextScorerTest {
    private final MatchTextScorer scorer = new MatchTextScorer();

    @Test void normalizesEquivalentNumbersAndUnitsWithoutFalseConflict() {
        var result = scorer.score("不锈钢材质，精度 ≤ 30μm，温度 20℃",
                "温度 20℃，精度不超过 0.03mm，SUS304", 0);
        assertThat(result.finalScore()).isPositive();
        assertThat(result.diffFlags()).as(result.diffSummary())
                .doesNotContain("NUMERIC_DIFF", "NEGATION_DIFF");
    }

    @Test void numericConflictIsPenalizedRatherThanZeroed() {
        var result = scorer.score("精度 ≤ 30μm", "精度 ≤ 50μm", 0);
        assertThat(result.finalScore()).isPositive();
        assertThat(result.finalScore()).isLessThan(scorer.score("精度 ≤ 30μm", "精度 ≤ 30μm", 0).finalScore());
        assertThat(result.diffFlags()).contains("NUMERIC_DIFF");
    }

    @Test void completeNegationPhrasesDoNotMatchOrdinaryChineseCharacters() {
        assertThat(scorer.score("不锈钢材质，无尘室", "不锈钢材质，无尘室", 0).diffFlags())
                .doesNotContain("NEGATION_DIFF");
        assertThat(scorer.score("不得高于 5 μm", "不包含 5 μm", 0).diffFlags())
                .contains("NEGATION_DIFF");
    }

    @Test void sameCustomerAndModelAddContextBonus() {
        var context = new MatchTextScorer.ScoreContext(
                "上海微电子", List.of("M1"), "", "上海微电子装备", "M1-V2", "");
        var result = scorer.score("设备定位精度", "设备定位精度", 0, context);
        assertThat(result.contextBonus()).isEqualTo(0.10);
        assertThat(result.diffFlags()).doesNotContain("CUSTOMER_DIFF");
    }

    @Test void customerMismatchIsFlaggedAndSoftlyPenalized() {
        var mismatch = new MatchTextScorer.ScoreContext("客户A", List.of(), "", "客户B", "", "");
        var same = new MatchTextScorer.ScoreContext("客户A", List.of(), "", "客户A", "", "");
        var result = scorer.score("设备", "设备", 0, mismatch);
        assertThat(result.diffFlags()).contains("CUSTOMER_DIFF");
        assertThat(result.finalScore()).isLessThan(scorer.score("设备", "设备", 0, same).finalScore());
        assertThat(result.finalScore()).isPositive();
    }

    @Test void conditionMismatchIsFlagged() {
        var context = new MatchTextScorer.ScoreContext("", List.of(), "仅适用于 Si", "", "", "适用于 Si / M1");
        assertThat(scorer.score("设备", "设备", 0, context).diffFlags()).contains("CONDITION_DIFF");
    }

    @Test void semanticScoreIsFusedWhenAvailableAndStandardTokensAreWeighted() {
        var fused = scorer.score("设备", "设备", 1.0);
        var localOnly = scorer.score("设备", "设备", 0);
        assertThat(fused.semanticScore()).isEqualTo(1.0);
        assertThat(fused.finalScore()).isGreaterThan(localOnly.finalScore()).isLessThanOrEqualTo(1);
        assertThat(scorer.score("符合 ISO9001 标准", "符合 ISO9001 标准", 0).finalScore())
                .isGreaterThan(scorer.score("符合 ISO9001 标准", "符合 GB 标准", 0).finalScore());
    }
}
