package com.naura.rfq.service;

import com.naura.rfq.mapper.ResponseMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.integration.export.AnnotatedOriginal;
import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.export.TableExportPlan;
import com.naura.rfq.integration.export.WordAnswerWriter;
import com.naura.rfq.integration.export.WordExportPlanner;
import com.naura.rfq.mapper.AppUserMapper;
import com.naura.rfq.mapper.BuMemberProfileMapper;
import com.naura.rfq.mapper.CustomerDocumentMapper;
import com.naura.rfq.mapper.DocumentBlockMapper;
import com.naura.rfq.mapper.ProjectMapper;
import com.naura.rfq.mapper.RequirementMapper;
import com.naura.rfq.mapper.UserBuRoleMapper;
import com.naura.rfq.model.entity.AppUser;
import com.naura.rfq.model.entity.CustomerDocument;
import com.naura.rfq.model.entity.DocumentBlock;
import com.naura.rfq.model.entity.Project;
import com.naura.rfq.model.entity.ProjectStage;
import com.naura.rfq.model.entity.Requirement;
import com.naura.rfq.model.parse.SourceRef;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.OfficeFileStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class ApprovedDocumentExportService {
    @Autowired
    private ResponseMapper responseRecords;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private ProjectMapper projects;
    @Autowired
    private CustomerDocumentMapper documents;
    @Autowired
    private RequirementMapper requirements;
    @Autowired
    private DocumentBlockMapper blocks;
    @Autowired
    private BuMemberProfileMapper profiles;
    @Autowired
    private AppUserMapper users;
    @Autowired
    private UserBuRoleMapper roles;
    @Autowired
    private AccessGuard access;
    @Autowired
    private DocumentService originalFiles;
    @Autowired
    private RequirementMatchService matches;
    @Autowired
    private ProjectWorkScope work;
    @Autowired
    private WordExportPlanner planner;
    @Autowired
    private OfficeFileStore officeFileStore;

    public record ExportFile(String name, String contentType, byte[] bytes, ExportSummary summary) {
        public ExportFile(String name, String contentType, byte[] bytes) {
            this(name, contentType, bytes, null);
        }
    }

    /** 正文回填导出回执：与响应头 X-Export-Summary 一一对应。 */
    public record ExportSummary(int total, int filledControl, int filledText, int fallbackComments) {
        public static final ExportSummary EMPTY = new ExportSummary(0, 0, 0, 0);

        public ExportSummary plus(ExportSummary other) {
            return other == null ? this : new ExportSummary(total + other.total, filledControl + other.filledControl,
                    filledText + other.filledText, fallbackComments + other.fallbackComments);
        }

        public String header() {
            return "total=" + total + ";filledControl=" + filledControl + ";filledText=" + filledText
                    + ";fallbackComments=" + fallbackComments;
        }

        static ExportSummary of(WordAnswerWriter.ExportReport report) {
            return report == null ? EMPTY : new ExportSummary(report.total(), report.filledControl(),
                    report.filledText(), report.fallbackComments());
        }
    }

    /** 导出前确认：某张表的识别结果与可微调的计划。 */
    public record TablePlanView(int tableIndex, String headerSummary, int columnCount, TableExportPlan plan) {}

    /** 导出前确认：一份来源原件的全部表格计划。 */
    public record DocumentPlanView(String sourceFileId, String fileName, List<TablePlanView> tables) {}

    @Transactional
    public ExportFile download(CurrentUser user, String projectId, String snapshotId, boolean wordInBody) throws IOException {
        return download(user, projectId, snapshotId, wordInBody, Map.of());
    }

    /**
     * @param plans 前端确认/微调后的导出计划，按来源文件 ID 分组；空字符串键表示对所有文件生效。
     *              未提供某张表的计划时，写入阶段会即时退化为确定性规则，绝不阻断导出。
     */
    @Transactional
    public ExportFile download(CurrentUser user, String projectId, String snapshotId, boolean wordInBody,
            Map<String, List<TableExportPlan>> plans) throws IOException {
        var project = requireExporter(user, projectId);
        var snapshot = requireExportableSnapshot(projectId, snapshotId);
        validateReviewers(project, snapshot.path("finalReview").path("reviewers"));
        var notes = validateContents(project, snapshot);
        ExportFile result;
        if (snapshot.path("frozenDocuments").isArray() && !snapshot.path("frozenDocuments").isEmpty()) {
            // 新模式：直接交付审批通过时锁定的左侧 Word 批阅稿字节，不再从空白原件重跑 WordAnswerWriter。
            result = exportFrozenDocuments(user, project, snapshot.path("frozenDocuments"));
        } else {
            // 向后兼容：历史旧快照没有 frozenDocuments，沿用原有回填/批注导出分支。
            if (wordInBody) {
                notes = inlineAnswers(notes);
            }
            Map<String, List<TableExportPlan>> requested = plans == null ? Map.of() : plans;
            if (notes.size() == 1) {
                var entry = notes.entrySet().iterator().next();
                result = exportDocument(user, entry.getKey(), entry.getValue(), wordInBody,
                        plansFor(entry.getKey(), requested));
            } else {
                result = exportZip(user, project, notes, wordInBody, requested);
            }
        }
        markExported(project);
        return result;
    }

    /**
     * 逐个来源文件交付审批时冻结的批阅稿：锁定的 Craft 文档直接读取 review-{revision} 字节；
     * 未批阅过的文件回退到原始上传文件。单文件直接返回，多文件打包为 ZIP。
     */
    private ExportFile exportFrozenDocuments(CurrentUser user, Project project, JsonNode frozenDocuments)
            throws IOException {
        List<ExportFile> files = new ArrayList<>();
        for (JsonNode entry : frozenDocuments) {
            String craftId = entry.path("craftDocumentId").asText("");
            String sourceFileId = entry.path("sourceFileId").asText();
            String name = safeName(entry.path("fileName").asText(sourceFileId));
            byte[] bytes;
            String contentType;
            if (!craftId.isBlank()) {
                long revision = entry.path("revision").asLong(-1);
                String digest = entry.path("digest").asText("");
                bytes = officeFileStore.readReviewBytes(craftId, revision, digest);
                contentType = name.toLowerCase(Locale.ROOT).endsWith(".pdf")
                        ? "application/pdf"
                        : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            } else {
                var original = originalFiles.download(user, sourceFileId);
                bytes = original.content();
                name = safeName(original.name());
                contentType = original.contentType();
            }
            files.add(new ExportFile(insertSuffix(name, "-正式应答"), contentType, bytes));
        }
        if (files.isEmpty()) {
            throw new BusinessException(409, "快照未锁定任何可交付文件，请重新提交审批");
        }
        if (files.size() == 1) {
            return files.get(0);
        }
        try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
            Set<String> filenames = new HashSet<>();
            for (ExportFile file : files) {
                String name = file.name();
                for (int number = 2; !filenames.add(name.toLowerCase(Locale.ROOT)); number++) {
                    name = insertSuffix(file.name(), "-" + number);
                }
                zip.putNextEntry(new ZipEntry(name));
                zip.write(file.bytes());
                zip.closeEntry();
            }
            zip.finish();
            return new ExportFile(safeName(project.getName()) + "-正式应答.zip", "application/zip", bytes.toByteArray());
        }
    }

    /**
     * 导出前确认：对本次要导出的每份 Word 原件逐表生成 {@code TableExportPlan}，
     * 返回表头摘要、策略、逻辑列号与缩写映射，供前端展示并微调。
     */
    public List<DocumentPlanView> exportPlan(CurrentUser user, String projectId, String snapshotId) throws IOException {
        var project = requireExporter(user, projectId);
        var snapshot = requireExportableSnapshot(projectId, snapshotId);
        validateReviewers(project, snapshot.path("finalReview").path("reviewers"));
        var notes = validateContents(project, snapshot);
        var views = new ArrayList<DocumentPlanView>();
        for (String sourceId : notes.keySet()) {
            var original = originalFiles.download(user, sourceId);
            String name = safeName(original.name());
            if (!name.toLowerCase(Locale.ROOT).endsWith(".docx")) {
                continue;
            }
            var tables = planner.planWithHeaders(original.content()).stream()
                    .map(table -> new TablePlanView(table.tableIndex(), table.headerSummary(), table.columnCount(),
                            table.plan()))
                    .toList();
            views.add(new DocumentPlanView(sourceId, name, tables));
        }
        return views;
    }

    private Project requireExporter(CurrentUser user, String projectId) {
        var project = projects.findById(projectId).orElseThrow(() -> new BusinessException(404, "项目不存在"));
        access.requireProject(user, project);
        boolean sales = user.roles().stream().anyMatch(grant -> grant.buId().equals(project.getBuId()) && grant.role().equals("SR"));
        var profile = profiles.findByBuIdAndUserId(project.getBuId(), user.id());
        if (user.systemAdmin() || !sales || profile != null && !profile.isEnabled()) {
            throw new BusinessException(403, "正式文档仅由具有项目权限的 SR 导出");
        }
        return project;
    }

    private JsonNode requireExportableSnapshot(String projectId, String snapshotId) {
        var snapshot = latestSnapshot(projectId);
        if (snapshot == null || !snapshotId.equals(snapshot.path("id").asText()) || !approved(snapshot)) {
            throw new BusinessException(409, "当前版本的最终评审尚未通过，请刷新后核对");
        }
        return snapshot;
    }

    /** 合并「对所有文件生效」与「指定文件」的计划，指定文件的优先级更高。 */
    private static Map<Integer, TableExportPlan> plansFor(String sourceId, Map<String, List<TableExportPlan>> plans) {
        Map<Integer, TableExportPlan> merged = new LinkedHashMap<>();
        for (var plan : plans.getOrDefault("", List.of())) {
            merged.put(plan.tableIndex(), plan);
        }
        for (var plan : plans.getOrDefault(sourceId, List.of())) {
            merged.put(plan.tableIndex(), plan);
        }
        return merged;
    }

    private ExportFile exportZip(CurrentUser user, Project project, Map<String, List<Note>> notes, boolean wordInBody,
            Map<String, List<TableExportPlan>> plans) throws IOException {
        try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
            Set<String> filenames = new HashSet<>();
            ExportSummary summary = ExportSummary.EMPTY;
            for (var entry : notes.entrySet()) {
                var file = exportDocument(user, entry.getKey(), entry.getValue(), wordInBody,
                        plansFor(entry.getKey(), plans));
                summary = summary.plus(file.summary());
                String name = file.name();
                for (int number = 2; !filenames.add(name.toLowerCase(Locale.ROOT)); number++) {
                    name = insertSuffix(file.name(), "-" + number);
                }
                zip.putNextEntry(new ZipEntry(name));
                zip.write(file.bytes());
                zip.closeEntry();
            }
            zip.finish();
            return new ExportFile(safeName(project.getName()) + "-正式应答.zip", "application/zip", bytes.toByteArray(),
                    summary);
        }
    }

    /**
     * 正式导出成功后推进项目阶段：→ 已导出（EXPORTED）。
     * 已导出或已归档（CANCELLED）的项目保持原阶段；本方法在文件成功生成后调用，与导出同事务提交。
     */
    private void markExported(Project project) {
        String stage = project.getStage();
        if (ProjectStage.EXPORTED.name().equals(stage) || !ProjectStage.isActive(stage)) {
            return;
        }
        project.setStage(ProjectStage.EXPORTED.name());
        project.setUpdatedAt(Instant.now());
        projects.update(project);
        log.info("project.stage.advanced 正式应答导出完成，项目进入已导出 projectId={} from={} to={}",
                project.getId(), stage, ProjectStage.EXPORTED);
    }

    Map<String, List<Note>> validateContents(Project project, JsonNode snapshot) {
        return validateContents(project, snapshot, false);
    }

    Map<String, List<Note>> validateContents(Project project, JsonNode snapshot, boolean pinSources) {
        String projectId = project.getId();
        if (snapshot.has("workVersion") && snapshot.path("workVersion").asLong() != work.version(projectId)) {
            throw changed();
        }
        var excluded = work.inactiveDocuments(projectId);
        var sourceFiles = documents.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .filter(file -> !excluded.contains(file.getId()))
                .collect(Collectors.toMap(CustomerDocument::getId, Function.identity()));
        var sourceRows = requirements.findByProjectIdOrderBySource(projectId).stream()
                .filter(row -> sourceFiles.containsKey(row.getDocumentId()))
                .collect(Collectors.toMap(Requirement::getId, Function.identity()));
        if (payloads(responseRecords.listReviews(projectId)).stream()
                .anyMatch(review -> (review.path("requirementId").asText().isBlank() || sourceRows.containsKey(review.path("requirementId").asText()))
                        && !Set.of("已关闭", "已取消").contains(review.path("status").asText()))) {
            throw changed();
        }
        var responses = payloads(responseRecords.listResponses(projectId)).stream()
                .collect(Collectors.toMap(row -> row.path("id").asText(), Function.identity()));
        JsonNode scope = snapshot.path("approvalScope");
        validateScope(projectId, scope, sourceFiles);
        if (sourceRows.isEmpty() || snapshot.path("rows").size() != sourceRows.size()) {
            throw changed();
        }

        Map<String, List<Note>> notes = new LinkedHashMap<>();
        Map<String, Map<String, DocumentBlock>> anchors = new LinkedHashMap<>();
        Set<String> seenRows = new HashSet<>();
        for (var row : snapshot.path("rows")) {
            String id = row.path("id").asText();
            var requirement = sourceRows.get(id);
            var response = responses.get(id);
            // 右侧数据库应答记录不再作为交付真相源：允许为空（例如用户只在左侧 Word 批阅稿中作答）。
            // 仅保留条款必须存在、抽取状态有效、来源文件版本一致等结构性检查。
            if (!seenRows.add(id) || requirement == null
                    || requirement.getExtractionStatus() != null && !"VALID".equals(requirement.getExtractionStatus())) {
                throw changed();
            }
            var source = sourceFiles.get(requirement.getDocumentId());
            if (source == null || !source.getId().equals(row.path("sourceFileId").asText())
                    || !version(source).equals(row.path("sourceVersion").asText())) {
                throw changed();
            }
            var refs = SourceRef.decode(requirement.getSourceRefsJson());
            var primary = refs == null || refs.isEmpty() ? null : refs.get(0);
            String sourceAnchor;
            if (primary != null && primary.anchor() != null && primary.anchor().startsWith("selection:")) {
                sourceAnchor = primary.anchor();
            } else {
                var documentAnchors = anchors.computeIfAbsent(source.getId(), fileId -> blocks.findByDocumentIdOrderByBlockIndex(fileId)
                        .stream().collect(Collectors.toMap(DocumentBlock::getId, Function.identity())));
                var block = documentAnchors.get(requirement.getBlockId());
                if (block == null || block.getSourceAnchor() == null || block.getSourceAnchor().isBlank()) {
                    throw new BusinessException(409, "条款缺少原文定位：" + row.path("clause").asText(id));
                }
                sourceAnchor = block.getSourceAnchor();
            }
            if (pinSources && row instanceof ObjectNode frozen) {
                frozen.put("sourceAnchor", sourceAnchor);
                frozen.put("sourceRequirementVersion", requirement.getVersion());
                frozen.put("section", requirement.getSectionPath());
                if (response != null && response.hasNonNull("matchReference")) {
                    frozen.set("matchReference", response.get("matchReference"));
                } else {
                    frozen.remove("matchReference");
                }
            }
            // 无数据库应答记录时以快照行自身的应答字段兜底，保证旧导出分支不出现空引用。
            JsonNode answerSource = response != null ? response : row;
            String conclusion = answerSource.path("conclusion").asText("");
            String remark = ResponseService.answerRemark(answerSource);
            notes.computeIfAbsent(source.getId(), ignored -> new ArrayList<>())
                    .add(primary == null
                            ? new Note(sourceAnchor, requirement.getOriginalText(), answerText(row), conclusion, remark, false)
                            : new Note(primary.anchor(), primary.quote(), answerText(row), conclusion, remark, true));
        }

        return notes;
    }

    JsonNode latestSnapshot(String projectId) {
        var snapshots = payloads(responseRecords.listSnapshots(projectId));
        Set<String> superseded = snapshots.stream().map(row -> row.path("revisionOf").asText(""))
                .collect(Collectors.toSet());
        return snapshots.stream().filter(row -> !superseded.contains(row.path("id").asText()))
                .sorted(Comparator.comparing(ApprovedDocumentExportService::createdAt).reversed()).findFirst().orElse(null);
    }

    private static Instant createdAt(JsonNode snapshot) {
        try { return Instant.parse(snapshot.path("createdAt").asText()); }
        catch (java.time.format.DateTimeParseException e) {
            log.error("解析导出记录的创建时间失败 errorType={}", e.getClass().getSimpleName());
            return Instant.EPOCH;
        }
    }

    static boolean approved(JsonNode snapshot) {
        if (!"已批准".equals(snapshot.path("status").asText()) || snapshot.path("stale").asBoolean()
                || snapshot.path("approvalFingerprint").asText().isBlank()) {
            return false;
        }
        var review = snapshot.path("finalReview");
        var reviewers = review.path("reviewers");
        var decisions = review.path("decisions");
        String sr = reviewers.path("srId").asText();
        if (!"sr-and-technical".equals(review.path("policy").asText()) || !vote(decisions.path("sr"), sr)) {
            return false;
        }
        Set<String> technical = new HashSet<>();
        for (var reviewer : reviewers.path("technicalIds")) {
            String id = reviewer.asText();
            if (id.isBlank() || id.equals(sr) || !technical.add(id)) {
                return false;
            }
        }
        var technicalVotes = decisions.path("technicalByActorId");
        return switch (review.path("technicalMode").asText()) {
            case "all" -> !technical.isEmpty() && technical.stream().allMatch(id -> vote(technicalVotes.path(id), id));
            case "representative" -> {
                String id = reviewers.path("technicalRepresentativeId").asText();
                yield technical.contains(id) && vote(technicalVotes.path(id), id);
            }
            default -> false;
        };
    }

    private static boolean vote(JsonNode vote, String reviewer) {
        return !reviewer.isBlank() && reviewer.equals(vote.path("actorId").asText())
                && "approved".equals(vote.path("result").asText());
    }

    void validateReviewers(Project project, JsonNode reviewers) {
        validateReviewer(project, reviewers.path("srId").asText(), Set.of("SR"));
        for (var reviewer : reviewers.path("technicalIds")) {
            validateReviewer(project, reviewer.asText(), Set.of("TECH", "APPROVER"));
        }
    }

    private void validateReviewer(Project project, String id, Set<String> expectedRoles) {
        var account = users.findById(id).filter(AppUser::isActive).orElseThrow(ApprovedDocumentExportService::changed);
        var profile = profiles.findByBuIdAndUserId(project.getBuId(), id);
        var grants = roles.findByUserIdAndStatus(id, "ACTIVE").stream()
                .filter(grant -> project.getBuId().equals(grant.getBuId()) && expectedRoles.contains(grant.getRole()))
                .map(grant -> new CurrentUser.RoleGrant(grant.getBuId(), grant.getRole())).toList();
        if (account.isSystemAdmin() || profile == null || !profile.isEnabled()
                || !profile.isCanConfirm() || !profile.isCanFinalReview() || grants.isEmpty()) {
            throw changed();
        }
        try { access.requireProject(new CurrentUser(id, account.getDisplayName(), false, grants), project); }
        catch (BusinessException e) {
            log.error("验证审批导出复核权限失败", e);
            throw changed();
        }
    }

    private void validateScope(String projectId, JsonNode scope, Map<String, CustomerDocument> sourceFiles) {
        var versions = new ArrayList<String>();
        for (var version : scope.path("sourceVersions")) versions.add(version.asText());
        if (versions.size() != sourceFiles.size() || !new HashSet<>(versions).equals(sourceFiles.values().stream()
                .map(file -> file.getId() + ":" + version(file)).collect(Collectors.toSet()))) {
            throw changed();
        }
        if (sourceFiles.values().stream().anyMatch(file -> Set.of("PARSING", "FAILED").contains(file.getStatus()))) {
            throw changed();
        }
        var config = payloads(responseRecords.findConfig(projectId));
        var frozen = scope.path("configuration");
        if (config.size() != 1 || !config.get(0).path("approvalConfig").equals(frozen.path("approvalConfig"))
                || !config.get(0).path("equipment").asText("").equals(frozen.path("equipment").asText(""))) {
            throw changed();
        }
        if (config.get(0).has("technicalReviewSettings")
                && !config.get(0).path("technicalReviewSettings").equals(frozen.path("personnel").path("settings"))) {
            throw changed();
        }
    }

    private static String version(CustomerDocument file) { return "V" + file.getVersion() + ".0"; }

    private static String answerText(JsonNode row) {
        String clause = row.path("clause").asText("");
        String draft = ResponseService.answerDraft(row);
        return (clause.isBlank() ? "" : "条款 " + clause + "\n") + "结论：" + row.path("conclusion").asText()
                + (draft.isBlank() ? "" : "\n答复：" + draft);
    }

    private static Map<String, List<Note>> inlineAnswers(Map<String, List<Note>> notes) {
        var inline = new LinkedHashMap<String, List<Note>>();
        notes.forEach((key, list) -> inline.put(key, list.stream().map(ApprovedDocumentExportService::inlineAnswer).toList()));
        return inline;
    }

    /** 正文写入版的段落答复沿用历史 RFQ 文件「=> 结论」的前缀书写习惯；批注版仍用「结论：」。 */
    private static Note inlineAnswer(Note note) {
        String text = note.text().replaceFirst("(?m)^结论：", "=> ");
        return text.equals(note.text()) ? note : new Note(note.anchor(), note.quote(), text, note.conclusion(), note.remark(), note.indexedWordSource());
    }

    private ExportFile exportDocument(CurrentUser user, String sourceId, List<Note> notes, boolean wordInBody)
            throws IOException {
        return exportDocument(user, sourceId, notes, wordInBody, Map.of());
    }

    private ExportFile exportDocument(CurrentUser user, String sourceId, List<Note> notes, boolean wordInBody,
            Map<Integer, TableExportPlan> plans) throws IOException {
        var original = originalFiles.download(user, sourceId);
        String name = safeName(original.name());
        byte[] bytes;
        ExportSummary summary = null;
        if (name.toLowerCase(Locale.ROOT).endsWith(".docx")) {
            if (wordInBody) {
                var result = AnnotatedOriginal.wordWithAnswersWithReport(original.content(), notes, plans);
                bytes = result.bytes();
                summary = ExportSummary.of(result.report());
            } else {
                bytes = AnnotatedOriginal.word(original.content(), notes);
            }
        } else if (name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            bytes = AnnotatedOriginal.pdf(original.content(), notes);
        } else {
            throw new BusinessException(409, "原件格式不支持正式导出：" + name);
        }
        return new ExportFile(insertSuffix(name, "-正式应答"), original.contentType(), bytes, summary);
    }

    private List<JsonNode> payloads(List<String> payloads) {
        return payloads.stream().map(payload -> {
            try { return json.readTree(payload); }
            catch (IOException e) {
                log.error("解析导出的业务记录失败 errorType={}", e.getClass().getSimpleName());
                throw new IllegalStateException("数据库业务记录格式异常", e);
            }
        }).toList();
    }

    private static String safeName(String name) { return name.replaceAll("[/\\\\\\p{Cntrl}]", "_"); }

    private static String insertSuffix(String name, String suffix) {
        int extension = name.lastIndexOf('.');
        return name.substring(0, extension) + suffix + name.substring(extension);
    }

    private static BusinessException changed() {
        return new BusinessException(409, "原件、条款或评审范围已变化，请刷新并核对当前版本");
    }
}
