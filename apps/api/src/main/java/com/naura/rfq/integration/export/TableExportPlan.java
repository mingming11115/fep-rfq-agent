package com.naura.rfq.integration.export;

import java.util.List;
import java.util.Map;

/**
 * 每张表一份的结构化导出计划：由模型识别缩写/符号/控件后生成，导出阶段确定性执行。
 */
public record TableExportPlan(
        int tableIndex,
        String strategy,
        int conclusionCol,
        int remarkCol,
        Map<String, Integer> checkboxCols,
        Map<String, String> valueMap,
        String blankRemarkBehavior,
        double confidence,
        String reason
) {
    public static final double MIN_CONFIDENCE = 0.60;
    public static final List<String> STRATEGIES = List.of(
            "independent_checkbox_cols", "checkbox_group_col", "dropdown_col", "text_col", "comment_fallback");

    public TableExportPlan {
        checkboxCols = checkboxCols == null ? Map.of() : Map.copyOf(checkboxCols);
        valueMap = valueMap == null ? Map.of() : Map.copyOf(valueMap);
        if (strategy == null || strategy.isBlank()) { strategy = "comment_fallback"; }
        if (blankRemarkBehavior == null || blankRemarkBehavior.isBlank()) { blankRemarkBehavior = "leave_blank"; }
    }

    public boolean usableForDirectWrite() {
        return !"comment_fallback".equals(strategy) && confidence >= MIN_CONFIDENCE;
    }
}
