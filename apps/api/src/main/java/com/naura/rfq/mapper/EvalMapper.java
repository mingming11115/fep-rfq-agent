package com.naura.rfq.mapper;

import com.naura.rfq.model.entity.EvalCase;
import com.naura.rfq.model.entity.EvalDataset;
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

    void insertCase(EvalCase evalCase);

    void deleteCases(@Param("datasetId") String datasetId);

    List<EvalRun> listRuns(@Param("datasetId") String datasetId, @Param("limit") int limit);

    EvalRun findRun(@Param("id") String id);

    void insertRun(EvalRun run);

    void updateRun(EvalRun run);

    List<EvalResult> listResults(@Param("runId") String runId);

    void insertResult(EvalResult result);
}
