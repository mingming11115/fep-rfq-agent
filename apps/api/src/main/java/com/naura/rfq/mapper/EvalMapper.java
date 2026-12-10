package com.naura.rfq.mapper;

import com.naura.rfq.model.entity.EvalCase;
import com.naura.rfq.model.entity.EvalDataset;
import com.naura.rfq.model.entity.EvalE2EResult;
import com.naura.rfq.model.entity.EvalE2ERun;
import com.naura.rfq.model.entity.EvalExportResult;
import com.naura.rfq.model.entity.EvalExportRun;
import com.naura.rfq.model.entity.EvalRecallResult;
import com.naura.rfq.model.entity.EvalRecallRun;
import com.naura.rfq.model.entity.EvalResult;
import com.naura.rfq.model.entity.EvalRun;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface EvalMapper {

    List<EvalDataset> listDatasets(@Param("buId") String buId, @Param("includeAllBu") boolean includeAllBu);

    EvalDataset findDataset(@Param("id") String id);

    void insertDataset(EvalDataset dataset);

    void deleteDataset(@Param("id") String id);

    List<EvalCase> listCases(@Param("datasetId") String datasetId);

    List<EvalCase> listCasesByKind(@Param("datasetId") String datasetId, @Param("kind") String kind);

    List<EvalCase> listAllCasesByKind(@Param("kind") String kind);

    void insertCase(EvalCase evalCase);

    void deleteCases(@Param("datasetId") String datasetId);

    List<EvalRun> listRuns(@Param("datasetId") String datasetId, @Param("runType") String runType,
            @Param("limit") int limit);

    EvalRun findRun(@Param("id") String id);

    void insertRun(EvalRun run);

    void updateRun(EvalRun run);

    List<EvalResult> listResults(@Param("runId") String runId);

    void insertResult(EvalResult result);

    // ---------- 召回评测 ----------
    List<EvalRecallRun> listRecallRuns(@Param("limit") int limit);

    EvalRecallRun findRecallRun(@Param("id") String id);

    void insertRecallRun(EvalRecallRun run);

    void updateRecallRun(EvalRecallRun run);

    List<EvalRecallResult> listRecallResults(@Param("runId") String runId);

    void insertRecallResult(EvalRecallResult result);

    // ---------- 导出评测 ----------
    List<EvalExportRun> listExportRuns(@Param("limit") int limit);

    EvalExportRun findExportRun(@Param("id") String id);

    void insertExportRun(EvalExportRun run);

    void updateExportRun(EvalExportRun run);

    List<EvalExportResult> listExportResults(@Param("runId") String runId);

    void insertExportResult(EvalExportResult result);

    // ---------- 端到端评测 ----------
    List<EvalE2ERun> listE2ERuns(@Param("limit") int limit);

    EvalE2ERun findE2ERun(@Param("id") String id);

    void insertE2ERun(EvalE2ERun run);

    void updateE2ERun(EvalE2ERun run);

    List<EvalE2EResult> listE2EResults(@Param("runId") String runId);

    void insertE2EResult(EvalE2EResult result);
}
