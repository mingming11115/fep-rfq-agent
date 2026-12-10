package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 评测标注用例：一个评测集可挂多份 Excel，每份按用途打 kind。
 * extraction（解析）用 clause + spec（标准规格）+ expectedAnswer；
 * e2e（端到端）同样用 clause + expectedAnswer，但与解析各自独立上传、互不复用；
 * answer（生成结论）额外用 context 作参考依据；
 * recall（召回）用 clause 作 query，expectDoc / expectAnchor 作金标准定位。
 */
@Getter
@Setter
@NoArgsConstructor
public class EvalCase {

    public static final String KIND_EXTRACTION = "extraction";
    public static final String KIND_E2E = "e2e";
    public static final String KIND_ANSWER = "answer";
    public static final String KIND_RECALL = "recall";

    private String id;
    private String datasetId;
    private Integer sortOrder = 0;
    private String clause;
    private String spec;
    private String location;
    private String expectedAnswer;
    private String kind = KIND_EXTRACTION;
    private String context;
    private String expectDoc;
    private String expectAnchor;
}
