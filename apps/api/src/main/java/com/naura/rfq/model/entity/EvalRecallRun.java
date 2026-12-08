package com.naura.rfq.model.entity;

import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 召回评测运行：一次召回检索的汇总指标。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalRecallRun {

    public static final String RUNNING = "running";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";

    private String id;
    private String name;
    private Integer caseCount = 0;
    private Integer docCount = 0;
    private Integer topN = 5;
    private Integer hitCount = 0;
    private Integer top1Count = 0;
    private Double recallRate;
    private Double top1Rate;
    private String status = RUNNING;
    private String message;
    private String createdBy;
    private Instant startedAt;
    private Instant finishedAt;
}
