package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 评测标注用例：来自标准 Excel 的「条款原文 / 应答结论 / 备注」三列。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalCase {

    private String id;
    private String datasetId;
    private Integer sortOrder = 0;
    private String clause;
    private String location;
    private String expectedAnswer;
}
