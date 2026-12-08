package com.naura.rfq.controller;

import com.naura.rfq.common.api.ApiResponse;
import com.naura.rfq.model.entity.EvalDataset;
import com.naura.rfq.model.entity.EvalRun;
import com.naura.rfq.security.CurrentUserHolder;
import com.naura.rfq.service.EvalService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/rfq/eval")
@Slf4j
public class EvalController {

    @Autowired
    private EvalService service;
    @Autowired
    private com.naura.rfq.service.EvalRecallService recallService;
    @Autowired
    private com.naura.rfq.service.EvalExportService exportService;

    @PostMapping("/datasets")
    public ApiResponse<EvalService.DatasetView> create(@RequestParam String name,
            @RequestParam String buId, @RequestParam(required = false) String projectId,
            @RequestPart MultipartFile document, @RequestPart MultipartFile excel) {
        try {
            return ApiResponse.success(service.createDataset(CurrentUserHolder.require(), name, buId,
                    projectId, document, excel));
        } catch (Exception exception) {
            log.error("Request failed in eval createDataset", exception);
            throw exception;
        }
    }

    @GetMapping("/datasets")
    public ApiResponse<List<EvalDataset>> datasets(@RequestParam(required = false) String buId) {
        try {
            return ApiResponse.success(service.listDatasets(CurrentUserHolder.require(), buId));
        } catch (Exception exception) {
            log.error("Request failed in eval datasets", exception);
            throw exception;
        }
    }

    @GetMapping("/datasets/{id}")
    public ApiResponse<EvalService.DatasetView> dataset(@PathVariable String id) {
        try {
            return ApiResponse.success(service.getDataset(CurrentUserHolder.require(), id));
        } catch (Exception exception) {
            log.error("Request failed in eval dataset", exception);
            throw exception;
        }
    }

    /** 返回评测集原始文档字节，供页面用 wordcraft/pdfcraft 查看器渲染原件。 */
    @GetMapping("/datasets/{id}/original")
    public ResponseEntity<byte[]> original(@PathVariable String id) throws Exception {
        var original = service.originalFile(CurrentUserHolder.require(), id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(original.contentType()))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(original.name(), StandardCharsets.UTF_8).build().toString())
                .body(original.bytes());
    }

    @GetMapping("/datasets/{id}/document-preview")
    public ApiResponse<EvalService.DocPreview> documentPreview(@PathVariable String id) {
        try {
            return ApiResponse.success(service.previewDocument(CurrentUserHolder.require(), id));
        } catch (Exception exception) {
            log.error("Request failed in eval documentPreview", exception);
            throw exception;
        }
    }

    @DeleteMapping("/datasets/{id}")
    public ApiResponse<Void> deleteDataset(@PathVariable String id) {
        try {
            service.deleteDataset(CurrentUserHolder.require(), id);
            return ApiResponse.success(null);
        } catch (Exception exception) {
            log.error("Request failed in eval deleteDataset", exception);
            throw exception;
        }
    }

    /** 下载标准答案标注模板（xlsx）：「条款原文 / 应答结论 / 备注」三列 + 示例 + 结论取值说明。 */
    @GetMapping("/template")
    public ResponseEntity<byte[]> template() {
        var template = service.templateWorkbook(CurrentUserHolder.require());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(template.name(), StandardCharsets.UTF_8).build().toString())
                .body(template.bytes());
    }

    @GetMapping("/default-config")
    public ApiResponse<EvalService.DefaultConfig> defaultConfig() {
        try {
            return ApiResponse.success(service.defaultConfig());
        } catch (Exception exception) {
            log.error("Request failed in eval defaultConfig", exception);
            throw exception;
        }
    }

    /** 同步执行评测：抽取 + 应答生成可能耗时数分钟，前端以运行详情轮询兜底。 */
    @PostMapping("/runs")
    public ApiResponse<EvalRun> startRun(@RequestBody EvalService.RunRequest request) {
        try {
            return ApiResponse.success(service.startRun(CurrentUserHolder.require(), request));
        } catch (Exception exception) {
            log.error("Request failed in eval startRun", exception);
            throw exception;
        }
    }

    @GetMapping("/runs")
    public ApiResponse<List<EvalRun>> runs(@RequestParam String datasetId,
            @RequestParam(defaultValue = "20") int limit) {
        try {
            return ApiResponse.success(service.listRuns(CurrentUserHolder.require(), datasetId, limit));
        } catch (Exception exception) {
            log.error("Request failed in eval runs", exception);
            throw exception;
        }
    }

    @GetMapping("/runs/{id}")
    public ApiResponse<EvalService.RunView> run(@PathVariable String id) {
        try {
            return ApiResponse.success(service.getRun(CurrentUserHolder.require(), id));
        } catch (Exception exception) {
            log.error("Request failed in eval run", exception);
            throw exception;
        }
    }

    // ---------- 召回评测 ----------

    @PostMapping("/recall-runs")
    public ApiResponse<com.naura.rfq.model.entity.EvalRecallRun> startRecall(
            @RequestBody com.naura.rfq.service.EvalRecallService.RecallRequest request) {
        try {
            return ApiResponse.success(recallService.runRecall(CurrentUserHolder.require(), request));
        } catch (Exception exception) {
            log.error("Request failed in eval startRecall", exception);
            throw exception;
        }
    }

    @GetMapping("/recall-runs")
    public ApiResponse<java.util.List<com.naura.rfq.model.entity.EvalRecallRun>> recallRuns(
            @RequestParam(defaultValue = "20") int limit) {
        try {
            return ApiResponse.success(recallService.listRuns(CurrentUserHolder.require(), limit));
        } catch (Exception exception) {
            log.error("Request failed in eval recallRuns", exception);
            throw exception;
        }
    }

    @GetMapping("/recall-runs/{id}")
    public ApiResponse<com.naura.rfq.service.EvalRecallService.RecallView> recallRun(@PathVariable String id) {
        try {
            return ApiResponse.success(recallService.getRun(CurrentUserHolder.require(), id));
        } catch (Exception exception) {
            log.error("Request failed in eval recallRun", exception);
            throw exception;
        }
    }

    // ---------- 导出评测 ----------

    @GetMapping("/export-snapshots")
    public ApiResponse<java.util.List<com.naura.rfq.service.EvalExportService.SnapshotOption>> exportSnapshots() {
        try {
            return ApiResponse.success(exportService.snapshotOptions(CurrentUserHolder.require()));
        } catch (Exception exception) {
            log.error("Request failed in eval exportSnapshots", exception);
            throw exception;
        }
    }

    @PostMapping("/export-runs")
    public ApiResponse<com.naura.rfq.model.entity.EvalExportRun> startExport(
            @RequestBody com.naura.rfq.service.EvalExportService.ExportRequest request) {
        try {
            return ApiResponse.success(exportService.runExport(CurrentUserHolder.require(), request));
        } catch (Exception exception) {
            log.error("Request failed in eval startExport", exception);
            throw exception;
        }
    }

    @GetMapping("/export-runs")
    public ApiResponse<java.util.List<com.naura.rfq.model.entity.EvalExportRun>> exportRuns(
            @RequestParam(defaultValue = "20") int limit) {
        try {
            return ApiResponse.success(exportService.listRuns(CurrentUserHolder.require(), limit));
        } catch (Exception exception) {
            log.error("Request failed in eval exportRuns", exception);
            throw exception;
        }
    }

    @GetMapping("/export-runs/{id}")
    public ApiResponse<com.naura.rfq.service.EvalExportService.ExportView> exportRun(@PathVariable String id) {
        try {
            return ApiResponse.success(exportService.getRun(CurrentUserHolder.require(), id));
        } catch (Exception exception) {
            log.error("Request failed in eval exportRun", exception);
            throw exception;
        }
    }
}
