package com.naura.rfq.model.entity;

import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 导出评测运行：只读核对快照可导性、文件生成与读回比对的汇总结果。 */
@Getter
@Setter
@NoArgsConstructor
public class EvalExportRun {

    public static final String RUNNING = "running";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";

    private String id;
    private String name;
    private String projectId;
    private String snapshotId;
    private String status = RUNNING;
    private Boolean exportable;
    private Boolean fileComplete;
    private Boolean clauseComplete;
    private Boolean contentConsistent;
    private Boolean locationCorrect;
    private Integer clauseCount = 0;
    private Integer fileCount = 0;
    private Double fieldPassRate;
    private String message;
    private String createdBy;
    private Instant startedAt;
    private Instant finishedAt;
}
