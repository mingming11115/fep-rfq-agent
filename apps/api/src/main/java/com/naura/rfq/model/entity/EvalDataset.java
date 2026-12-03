package com.naura.rfq.model.entity;

import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 评测集：一份原始 RFQ 文档 + 一份标准 Excel 标注。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalDataset {

    private String id;
    private String name;
    private String buId;
    private String projectId;
    private String docName;
    private String docRef;
    private Long docSize = 0L;
    private String docSha256;
    private Integer caseCount = 0;
    private String createdBy;
    private Instant createdAt;
}
