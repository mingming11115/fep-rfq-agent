package com.naura.rfq.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.common.api.ApiResponse;
import com.naura.rfq.security.CurrentUserHolder;
import com.naura.rfq.service.ApprovedDocumentExportService;
import com.naura.rfq.service.BusinessRecordService;
import com.naura.rfq.service.FinalSnapshotService;
import com.naura.rfq.service.KnowledgeGroupService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/rfq")
@Slf4j
public class BusinessRecordController {
    @Autowired
    private BusinessRecordService service;
    @Autowired
    private ApprovedDocumentExportService exports;
    @Autowired
    private FinalSnapshotService snapshots;
    @Autowired
    private KnowledgeGroupService groups;
    @GetMapping("/projects/{id}/workflow-records")
    public ApiResponse<Map<String,Object>> workflow(@PathVariable String id){
        try {
            return ApiResponse.success(service.workflow(CurrentUserHolder.require(),id));
        } catch (Exception exception) {
            log.error("Request failed in workflow", exception);
            throw exception;
        }
    }
    @GetMapping("/business-units/{buId}/resources")
    public ApiResponse<Map<String,Object>> resources(@PathVariable String buId){
        try {
            return ApiResponse.success(service.resources(CurrentUserHolder.require(),buId));
        } catch (Exception exception) {
            log.error("Request failed in resources", exception);
            throw exception;
        }
    }

    @PutMapping("/business-units/{buId}/knowledge-groups")
    public ApiResponse<ObjectNode> saveGroups(@PathVariable String buId, @RequestBody ObjectNode request) {
        try {
            return ApiResponse.success(groups.save(CurrentUserHolder.require(), buId, request));
        } catch (Exception exception) {
            log.error("Request failed in saveGroups", exception);
            throw exception;
        }
    }

    @PatchMapping("/business-units/{buId}/knowledge-groups/{kind}/{id}/versions/{version}")
    public ApiResponse<ObjectNode> assignGroup(@PathVariable String buId, @PathVariable String kind, @PathVariable String id,
            @PathVariable int version, @RequestBody KnowledgeGroupService.Membership request) {
        try {
            return ApiResponse.success(groups.assign(CurrentUserHolder.require(), buId, kind, id, version, request));
        } catch (Exception exception) {
            log.error("Request failed in assignGroup", exception);
            throw exception;
        }
    }

    @PutMapping("/projects/{projectId}/final-review-config")
    public ApiResponse<ObjectNode> configureReview(@PathVariable String projectId, @RequestBody FinalSnapshotService.Reviewers request) {
        try {
            return ApiResponse.success(snapshots.configure(CurrentUserHolder.require(), projectId, request));
        } catch (Exception exception) {
            log.error("Request failed in configureReview", exception);
            throw exception;
        }
    }

    @PostMapping("/projects/{projectId}/snapshots")
    public ApiResponse<ObjectNode> submitSnapshot(@PathVariable String projectId, @RequestBody ObjectNode request) {
        try {
            return ApiResponse.success(snapshots.submit(CurrentUserHolder.require(), projectId, request));
        } catch (Exception exception) {
            log.error("Request failed in submitSnapshot", exception);
            throw exception;
        }
    }

    @PostMapping("/projects/{projectId}/snapshots/{snapshotId}/vote")
    public ApiResponse<ObjectNode> vote(@PathVariable String projectId, @PathVariable String snapshotId,
            @RequestBody FinalSnapshotService.Vote request) {
        try {
            return ApiResponse.success(snapshots.vote(CurrentUserHolder.require(), projectId, snapshotId, request));
        } catch (Exception exception) {
            log.error("Request failed in vote", exception);
            throw exception;
        }
    }

    @GetMapping("/projects/{projectId}/snapshots/{snapshotId}/annotated-export")
    public ResponseEntity<byte[]> annotatedExport(@PathVariable String projectId, @PathVariable String snapshotId,
            @RequestParam(defaultValue = "false") boolean wordInBody) throws IOException {
        try {
            return download(exports.download(CurrentUserHolder.require(), projectId, snapshotId, wordInBody));
        } catch (Exception exception) {
            log.error("Request failed in annotatedExport", exception);
            throw exception;
        }
    }

    /** 导出前确认：逐表返回识别出的策略与缩写映射，供前端展示并微调。 */
    @PostMapping("/projects/{projectId}/snapshots/{snapshotId}/export-plan")
    public ApiResponse<java.util.List<ApprovedDocumentExportService.DocumentPlanView>> exportPlan(
            @PathVariable String projectId, @PathVariable String snapshotId) throws IOException {
        try {
            return ApiResponse.success(exports.exportPlan(CurrentUserHolder.require(), projectId, snapshotId));
        } catch (Exception exception) {
            log.error("Request failed in exportPlan", exception);
            throw exception;
        }
    }

    /** 正式导出：可携带前端确认后的计划（fileId 为空表示对所有原件生效）。 */
    @PostMapping("/projects/{projectId}/snapshots/{snapshotId}/annotated-export")
    public ResponseEntity<byte[]> annotatedExportWithPlans(@PathVariable String projectId, @PathVariable String snapshotId,
            @RequestBody(required = false) ExportRequest request) throws IOException {
        try {
            boolean wordInBody = request == null || request.wordInBody() == null || request.wordInBody();
            return download(exports.download(CurrentUserHolder.require(), projectId, snapshotId, wordInBody,
                    groupPlans(request == null ? null : request.plans())));
        } catch (Exception exception) {
            log.error("Request failed in annotatedExportWithPlans", exception);
            throw exception;
        }
    }

    /** 前端微调后的计划条目；fileId 为空时对所有本文档的该表生效。 */
    public record PlanEntry(String fileId, Integer tableIndex, String strategy, Integer conclusionCol,
            Integer remarkCol, Map<String, Integer> checkboxCols, Map<String, String> valueMap,
            String blankRemarkBehavior, Double confidence, String reason) {

        com.naura.rfq.integration.export.TableExportPlan toPlan() {
            return new com.naura.rfq.integration.export.TableExportPlan(tableIndex == null ? 0 : tableIndex,
                    strategy, conclusionCol == null ? -1 : conclusionCol, remarkCol == null ? -1 : remarkCol,
                    checkboxCols == null ? Map.of() : checkboxCols, valueMap == null ? Map.of() : valueMap,
                    blankRemarkBehavior, confidence == null ? 0 : confidence, reason == null ? "" : reason);
        }
    }

    public record ExportRequest(Boolean wordInBody, java.util.List<PlanEntry> plans) { }

    private static Map<String, java.util.List<com.naura.rfq.integration.export.TableExportPlan>> groupPlans(
            java.util.List<PlanEntry> plans) {
        Map<String, java.util.List<com.naura.rfq.integration.export.TableExportPlan>> grouped = new java.util.LinkedHashMap<>();
        if (plans == null) {
            return grouped;
        }
        for (PlanEntry entry : plans) {
            if (entry == null) { continue; }
            String key = entry.fileId() == null ? "" : entry.fileId();
            grouped.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(entry.toPlan());
        }
        return grouped;
    }

    private static ResponseEntity<byte[]> download(ApprovedDocumentExportService.ExportFile file) {
        var summary = file.summary();
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Export-Summary", summary == null ? "" : summary.header())
                .header("Content-Disposition", ContentDisposition.attachment().filename(file.name(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .contentLength(file.bytes().length)
                .body(file.bytes());
    }
}
