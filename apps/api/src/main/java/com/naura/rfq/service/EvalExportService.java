package com.naura.rfq.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.common.id.Ids;
import com.naura.rfq.integration.export.AnnotatedOriginal;
import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.mapper.CustomerDocumentMapper;
import com.naura.rfq.mapper.EvalMapper;
import com.naura.rfq.mapper.ResponseMapper;
import com.naura.rfq.model.entity.CustomerDocument;
import com.naura.rfq.model.entity.EvalExportResult;
import com.naura.rfq.model.entity.EvalExportRun;
import com.naura.rfq.model.entity.Project;
import com.naura.rfq.mapper.ProjectMapper;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.DocumentStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 导出评测：对已批准快照做只读核对——校验可导性、在内存生成正文写入版 Word、
 * 读回逐条比对条款完整性/内容一致/定位正确。全程不推进项目阶段、不写导出记录。
 */
@Service
@Slf4j
public class EvalExportService {

    /** 结论字段的合法标准值（判定下拉字段）。 */
    private static final Set<String> CONCLUSIONS = Set.of("Comply", "有条件 Comply", "不满足", "不适用");
    /** 字段类型：结论下拉。 */
    private static final String FIELD_CONCLUSION = "下拉·应答结论";
    /** 字段类型：答复直接输入。 */
    private static final String FIELD_DRAFT = "直接输入·答复";
    /** 字段类型：原文定位。 */
    private static final String FIELD_LOCATION = "定位·原文锚点";

    /** 一次导出评测请求：项目、快照与名称。 */
    public record ExportRequest(String projectId, String snapshotId, String name) {}
    /** 导出评测视图：汇总与逐字段结果。 */
    public record ExportView(EvalExportRun run, List<EvalExportResult> results) {}
    /** 前端可选评测对象：项目 + 其已批准快照。 */
    public record SnapshotOption(String projectId, String projectName, String snapshotId, String createdAt, int rowCount) {}
    /** 单条快照行的读回判定结果。 */
    private record RowVerdict(String clause, String fieldType, String expected, String actual, boolean ok, String detail) {}
    /** 一个来源文档的本地生成结果。 */
    private record Rendered(String docName, byte[] bytes) {}

    @Autowired
    private EvalMapper evalRecords;
    @Autowired
    private ResponseMapper responseRecords;
    @Autowired
    private ProjectMapper projects;
    @Autowired
    private CustomerDocumentMapper documents;
    @Autowired
    private DocumentStorage storage;
    @Autowired
    private AccessGuard access;
    @Autowired
    private ObjectMapper json;

    /** 列出可作为导出评测输入的已批准快照。 */
    public List<SnapshotOption> snapshotOptions(CurrentUser user) {
        access.requireSystemAdmin(user);
        List<SnapshotOption> options = new ArrayList<>();
        for (Project project : projects.findAll()) {
            List<JsonNode> snapshots = payloads(responseRecords.listSnapshots(project.getId()));
            for (JsonNode snapshot : snapshots) {
                if (!"已批准".equals(snapshot.path("status").asText())) { continue; }
                options.add(new SnapshotOption(project.getId(), project.getName(),
                        snapshot.path("id").asText(""), snapshot.path("createdAt").asText(""),
                        snapshot.path("rows").size()));
            }
        }
        return options;
    }

    /** 运行一次导出评测：只读生成 Word 并读回比对，落评测库。 */
    public EvalExportRun runExport(CurrentUser user, ExportRequest request) {
        access.requireSystemAdmin(user);
        EvalExportRun run = newRun(user, request);
        try {
            executeRun(run, request);
        } catch (Exception exception) {
            log.error("eval.export.failed 导出评测失败 runId={}", run.getId(), exception);
            failRun(run, "导出评测失败：" + exception.getMessage());
        }
        return evalRecords.findExportRun(run.getId());
    }

    public List<EvalExportRun> listRuns(CurrentUser user, int limit) {
        access.requireSystemAdmin(user);
        return evalRecords.listExportRuns(Math.min(Math.max(limit, 1), 100));
    }

    public ExportView getRun(CurrentUser user, String id) {
        access.requireSystemAdmin(user);
        EvalExportRun run = evalRecords.findExportRun(id);
        if (run == null) { throw new BusinessException(404, "导出评测运行不存在"); }
        return new ExportView(run, evalRecords.listExportResults(id));
    }

    /** 执行核对：可导性 → 内存生成 → 读回 → 逐字段判定 → 汇总。 */
    private void executeRun(EvalExportRun run, ExportRequest request) {
        JsonNode snapshot = loadSnapshot(request);
        List<JsonNode> rows = new ArrayList<>();
        snapshot.path("rows").forEach(rows::add);
        boolean exportable = "已批准".equals(snapshot.path("status").asText()) && !snapshot.path("stale").asBoolean();
        List<Rendered> rendered = exportable ? renderDocuments(rows) : List.of();
        String readback = joinText(rendered);
        List<RowVerdict> verdicts = exportable ? verifyRows(rows, readback) : List.of();
        persistVerdicts(run, rows, verdicts);
        finishRun(run, rows.size(), rendered.size(), exportable, rendered, verdicts);
    }

    /** 读快照 JSON。 */
    private JsonNode loadSnapshot(ExportRequest request) {
        List<String> payloads = responseRecords.findSnapshot(request.projectId(), request.snapshotId());
        if (payloads.isEmpty()) { throw new BusinessException(404, "快照不存在"); }
        try { return json.readTree(payloads.get(0)); }
        catch (IOException exception) { throw new BusinessException(500, "快照格式异常"); }
    }

    /** 按来源文档分组，在内存生成正文写入版 Word，不落盘、不推进阶段。 */
    private List<Rendered> renderDocuments(List<JsonNode> rows) {
        Map<String, List<Note>> byFile = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            String anchor = row.path("sourceAnchor").asText("");
            String original = row.path("original").asText("");
            if (anchor.isBlank() || original.isBlank()) { continue; }
            String fileId = row.path("sourceFileId").asText("");
            Note note = new Note(anchor, original, answerText(row));
            byFile.computeIfAbsent(fileId, ignored -> new ArrayList<>()).add(note);
        }
        List<Rendered> result = new ArrayList<>();
        for (Map.Entry<String, List<Note>> entry : byFile.entrySet()) {
            byte[] original = originalBytes(entry.getKey());
            if (original == null) { continue; }
            try {
                result.add(new Rendered(entry.getKey(), AnnotatedOriginal.wordWithAnswers(original, entry.getValue())));
            } catch (IOException exception) {
                log.warn("eval.export.render 生成失败 file={}", entry.getKey());
            }
        }
        return result;
    }

    /** 读原文件字节；失败返回 null 并在汇总里体现为文件不完整。 */
    private byte[] originalBytes(String fileId) {
        CustomerDocument document = documents.findById(fileId).orElse(null);
        if (document == null) { return null; }
        try (var lease = storage.open(document.getStorageRef(), document.getSizeBytes(), document.getSha256())) {
            return Files.readAllBytes(lease.path());
        } catch (IOException exception) {
            log.warn("eval.export.original 读取原件失败 file={}", fileId);
            return null;
        }
    }

    /** 读回生成文档的全部正文文本。 */
    private String joinText(List<Rendered> rendered) {
        StringBuilder builder = new StringBuilder();
        for (Rendered item : rendered) {
            try (var document = new XWPFDocument(new ByteArrayInputStream(item.bytes()))) {
                for (XWPFParagraph paragraph : document.getParagraphs()) {
                    builder.append(paragraph.getText()).append('\n');
                }
                for (var table : document.getTables()) {
                    for (var row : table.getRows()) {
                        for (var cell : row.getTableCells()) {
                            builder.append(cell.getText()).append('\n');
                        }
                    }
                }
            } catch (IOException exception) {
                log.warn("eval.export.readback 读回失败 file={}", item.docName());
            }
        }
        return builder.toString();
    }

    /** 逐条判定三类字段：下拉结论、直接输入答复、原文定位。 */
    private List<RowVerdict> verifyRows(List<JsonNode> rows, String readback) {
        String normalized = normalize(readback);
        List<RowVerdict> verdicts = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            JsonNode row = rows.get(i);
            String clause = row.path("clause").asText("");
            String conclusion = row.path("conclusion").asText("");
            String draft = row.path("draft").asText("");
            String original = row.path("original").asText("");
            verdicts.add(new RowVerdict(clause, FIELD_CONCLUSION, conclusion,
                    CONCLUSIONS.contains(conclusion) && normalized.contains(normalize(conclusion)) ? conclusion : "读回未匹配",
                    CONCLUSIONS.contains(conclusion) && normalized.contains(normalize(conclusion)),
                    "结论需为合法枚举且出现在导出文件中"));
            verdicts.add(new RowVerdict(clause, FIELD_DRAFT, draft,
                    draft.isBlank() || normalized.contains(normalize(draft)) ? draft : "读回未匹配",
                    draft.isBlank() || normalized.contains(normalize(draft)),
                    "答复文本需在导出文件中逐字出现"));
            verdicts.add(new RowVerdict(clause, FIELD_LOCATION, original,
                    original.isBlank() || normalized.contains(normalize(original)) ? original : "原文缺失",
                    !original.isBlank() && normalized.contains(normalize(original)),
                    "原文锚点对应内容须保留在导出文件中"));
        }
        return verdicts;
    }

    /** 落逐字段结果。 */
    private void persistVerdicts(EvalExportRun run, List<JsonNode> rows, List<RowVerdict> verdicts) {
        for (int i = 0; i < verdicts.size(); i++) {
            RowVerdict verdict = verdicts.get(i);
            EvalExportResult row = new EvalExportResult();
            row.setId(Ids.next("EVALEXR"));
            row.setRunId(run.getId());
            row.setSortOrder(i);
            row.setClause(verdict.clause());
            row.setFieldType(verdict.fieldType());
            row.setExpectedValue(verdict.expected());
            row.setActualValue(verdict.actual());
            row.setOk(verdict.ok());
            row.setDetailJson(detail(verdict));
            evalRecords.insertExportResult(row);
        }
    }

    /** 汇总五项核对结果与字段通过率。 */
    private void finishRun(EvalExportRun run, int clauseCount, int fileCount, boolean exportable,
            List<Rendered> rendered, List<RowVerdict> verdicts) {
        long passed = verdicts.stream().filter(RowVerdict::ok).count();
        boolean fileComplete = !rendered.isEmpty() && rendered.stream().allMatch(item -> item.bytes().length > 0);
        boolean clauseComplete = verdicts.size() == clauseCount * 3;
        boolean contentConsistent = !verdicts.isEmpty() && verdicts.stream()
                .filter(v -> FIELD_DRAFT.equals(v.fieldType())).allMatch(RowVerdict::ok);
        boolean locationCorrect = !verdicts.isEmpty() && verdicts.stream()
                .filter(v -> FIELD_LOCATION.equals(v.fieldType())).allMatch(RowVerdict::ok);
        run.setExportable(exportable);
        run.setFileComplete(exportable && fileComplete);
        run.setClauseComplete(exportable && clauseComplete);
        run.setContentConsistent(exportable && contentConsistent);
        run.setLocationCorrect(exportable && locationCorrect);
        run.setClauseCount(clauseCount);
        run.setFileCount(fileCount);
        run.setFieldPassRate(verdicts.isEmpty() ? null : round((double) passed / verdicts.size()));
        run.setStatus(EvalExportRun.COMPLETED);
        run.setMessage(exportable ? "导出评测完成" : "快照不可导出，负例符合预期");
        run.setFinishedAt(Instant.now());
        evalRecords.updateExportRun(run);
    }

    private EvalExportRun newRun(CurrentUser user, ExportRequest request) {
        EvalExportRun run = new EvalExportRun();
        run.setId(Ids.next("EVALEX"));
        run.setName(request.name() == null || request.name().isBlank() ? "export-" + run.getId() : request.name().strip());
        run.setProjectId(request.projectId());
        run.setSnapshotId(request.snapshotId());
        run.setStatus(EvalExportRun.RUNNING);
        run.setCreatedBy(user.id());
        run.setStartedAt(Instant.now());
        evalRecords.insertExportRun(run);
        return run;
    }

    private void failRun(EvalExportRun run, String message) {
        run.setStatus(EvalExportRun.FAILED);
        run.setMessage(message == null ? "导出评测失败" : message.substring(0, Math.min(message.length(), 1900)));
        run.setFinishedAt(Instant.now());
        evalRecords.updateExportRun(run);
    }

    /** 快照应答文本，沿用正式导出 answerText 的书写习惯。 */
    private static String answerText(JsonNode row) {
        String clause = row.path("clause").asText("");
        String draft = row.path("draft").asText("");
        return (clause.isBlank() ? "" : "条款 " + clause + "\n") + "结论：" + row.path("conclusion").asText()
                + (draft.isBlank() ? "" : "\n答复：" + draft);
    }

    private static String detail(RowVerdict verdict) {
        ObjectNode node = new ObjectMapper().createObjectNode();
        node.put("rule", verdict.detail());
        node.put("ok", verdict.ok());
        return node.toString();
    }

    private List<JsonNode> payloads(List<String> values) {
        List<JsonNode> result = new ArrayList<>();
        for (String value : values) {
            try { result.add(json.readTree(value)); }
            catch (IOException exception) { log.warn("eval.export.payload 忽略异常 JSON"); }
        }
        return result;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
