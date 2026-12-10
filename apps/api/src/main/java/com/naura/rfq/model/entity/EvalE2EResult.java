package com.naura.rfq.model.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 端到端评测逐条结果：一条标注在真实链路下的抽取、比对命中、结论与验收判定。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalE2EResult {

    private String id;
    private String runId;
    private String caseId;
    private Integer sortOrder = 0;
    private String clause;
    private String expectedAnswer;
    /** 抽取阶段：标注条款是否被抽出及其最佳匹配文本与相似度。 */
    private String extractedText;
    private Double extractSimilarity;
    private Boolean extractHit = false;
    /** 比对阶段：真实比对引擎命中的知识库、结论与草稿。 */
    private String matchedLibrary;
    private String matchedConclusion;
    private String draft;
    /** 验收：结论是否与标准答案一致，端到端是否通过（抽出且结论一致）。 */
    private Boolean conclusionHit = false;
    private Boolean e2ePass = false;
    /** 中间产物下钻：比对阶段各库状态、候选与诊断。 */
    private String detailJson;
}
