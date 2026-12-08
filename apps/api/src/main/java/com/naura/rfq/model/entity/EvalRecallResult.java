package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 召回评测逐条结果：一条标注的 Top N 候选及命中判定。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalRecallResult {

    private String id;
    private String runId;
    private String caseId;
    private Integer sortOrder = 0;
    private String clause;
    private String sourceDataset;
    private String sourceDocName;
    private Boolean hit = false;
    private Boolean top1Hit = false;
    private String detailJson;
}
