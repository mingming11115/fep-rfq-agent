package com.naura.rfq.model.entity;

import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 端到端评测运行：走真实抽取 + 真实比对链路后的汇总指标。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalE2ERun {

    public static final String RUNNING = "running";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";

    private String id;
    private String name;
    private String datasetId;
    private String buId;
    private String orderJson;
    private String thresholdsJson;
    private String status = RUNNING;
    private Integer caseCount = 0;
    private Integer extractedCount = 0;
    private Integer extractHitCount = 0;
    private Integer conclusionHitCount = 0;
    private Integer comparableCount = 0;
    private Integer passCount = 0;
    private Double extractRecall;
    private Double conclusionAccuracy;
    private Double e2ePassRate;
    private String message;
    private String createdBy;
    private Instant startedAt;
    private Instant finishedAt;
}
