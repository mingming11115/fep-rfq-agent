package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 导出评测逐条结果：一条应答字段的期望值、读回实际值与判定。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalExportResult {

    private String id;
    private String runId;
    private Integer sortOrder = 0;
    private String clause;
    private String fieldType;
    private String expectedValue;
    private String actualValue;
    private Boolean ok = false;
    private String detailJson;
}
