package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 逐条评测结果：标准标注 vs 本次抽取/比对的实际输出，及判定明细。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalResult {

    private String id;
    private String runId;
    private String caseId;
    private Integer sortOrder = 0;
    private String clause;
    private String location;
    private String expectedAnswer;
    private String extractedText;
    private Double extractSimilarity;
    private Boolean extractHit = false;
    private String conclusion;
    private String actualAnswer;
    private Double answerSimilarity;
    private Boolean answerHit = false;
    private String detailJson;
}
