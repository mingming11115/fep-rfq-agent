package com.naura.rfq.model.entity;

import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 评测运行：一次实验的 prompt/模型/阈值快照与汇总指标。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalRun {

    public static final String RUNNING = "running";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";
    public static final String TYPE_PARSE = "parse";
    public static final String TYPE_ANSWER = "answer";

    private String id;
    private String datasetId;
    private String runType = TYPE_PARSE;
    private String name;
    private String prompt;
    private String model;
    private String endpoint;
    private String thresholdsJson;
    private String orderJson;
    private String status = RUNNING;
    private Double extractRecall;
    private Double extractPrecision;
    /** 原文定位率：抽取条款的原文能在原始文档中找到出处的比例。 */
    private Double locateRate;
    private Double answerAccuracy;
    private Integer caseCount = 0;
    private Integer hitCount = 0;
    private Integer answerHitCount = 0;
    private String message;
    private String createdBy;
    private Instant startedAt;
    private Instant finishedAt;
}
