package com.naura.rfq.service;

import com.naura.rfq.common.api.PageView;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.mapper.ProjectMapper;
import com.naura.rfq.mapper.RequirementMapper;
import com.naura.rfq.model.dto.BatchExcludeRequirementsRequest;
import com.naura.rfq.model.dto.MergeRequirementsRequest;
import com.naura.rfq.model.dto.PatchRequirementRequest;
import com.naura.rfq.model.entity.CustomerDocument;
import com.naura.rfq.model.entity.Project;
import com.naura.rfq.model.entity.Requirement;
import com.naura.rfq.model.parse.SourceRef;
import com.naura.rfq.model.query.PageQuery;
import com.naura.rfq.model.vo.RequirementView;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RequirementService {

    @Autowired
    private RequirementMapper requirements;
    @Autowired
    private ProjectMapper projects;
    @Autowired
    private com.naura.rfq.mapper.CustomerDocumentMapper documents;
    @Autowired
    private AccessGuard access;
    @Autowired
    private AuditService audit;
    @Autowired
    private RequirementMatchService matches;
    @Autowired
    private ProjectWorkScope work;

    private record EditableRequirement(Project project, CustomerDocument document, Requirement row) {}

    public PageView<RequirementView> list(CurrentUser user, String projectId,
            int page,
            int size,
            String sort) {
        Project project = projects.findById(projectId).orElseThrow(() -> new BusinessException(404, "项目不存在"));
        access.requireProject(user, project);
        String sortField = sort != null && sort.trim().matches("sortOrder(?:\\s*,.*)?")
                ? sort.trim().replaceFirst("sortOrder", "sourceOrder") : sort;
        PageQuery query = PageQuery.of(page, size, sortField,
                List.of("sourceOrder", "createdAt"), "sourceOrder,asc");
        List<Requirement> data = requirements.findPage(projectId, query);
        long total = requirements.countByProjectId(projectId);
        return PageView.of(data.stream().map(RequirementView::of).toList(),
                total, query.getPage(), query.getSize());
    }

    @Transactional
    public RequirementView patch(CurrentUser user, String id,
            PatchRequirementRequest request) {
        var scope = lockEditable(user, id, request.version());
        var requirement = scope.row();
        if (request.customerClauseNo() != null) {
            requirement.setCustomerClauseNo(request.customerClauseNo());
        }
        if (request.title() != null) {
            requirement.setTitle(request.title());
        }
        if (request.requirementText() != null) {
            requirement.setRequirementText(request.requirementText());
        }
        if (request.reviewReasons() != null) {
            requirement.setReviewReasons(request.reviewReasons());
        }
        // 人工编辑后条款一律按有效处理；历史数据中残留的复核状态在此一并归正。
        requirement.setExtractionStatus("VALID");
        // where 里带旧 version，影响行数为 0 说明在读和写之间被人抢先改过。
        if (requirements.updateWithVersion(requirement) == 0) {
            throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
        }
        requirement.setVersion(requirement.getVersion() + 1);
        matches.corrected(scope.project(), scope.document(), requirement);
        audit.successInBu(user.id(), scope.project().getBuId(), "修正抽取条款", "requirement", id, request.reviewReasons());
        return RequirementView.of(requirement);
    }

    @Transactional
    public void delete(CurrentUser user, String id, long version) {
        var scope = lockEditable(user, id, version);
        var requirement = scope.row();
        requirement.setExtractionStatus("EXCLUDED");
        if (requirements.updateWithVersion(requirement) == 0) {
            throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
        }
        matches.corrected(scope.project(), scope.document(), requirement);
        audit.successInBu(user.id(), scope.project().getBuId(), "删除误提取条款", "requirement", id,
                requirement.getCustomerClauseNo());
    }

    @Transactional
    public RequirementView merge(CurrentUser user, MergeRequirementsRequest request) {
        if (request == null || request.items() == null || request.items().size() < 2) {
            throw new BusinessException(400, "请至少选择两条条款进行合并");
        }
        Map<String, Long> versionsById = new LinkedHashMap<>();
        for (MergeRequirementsRequest.Item item : request.items()) {
            if (item == null || item.id() == null || item.id().isBlank()) {
                throw new BusinessException(400, "合并条款编号无效");
            }
            versionsById.putIfAbsent(item.id().trim(), item.version());
        }
        if (versionsById.size() < 2) {
            throw new BusinessException(400, "请至少选择两条不同的条款进行合并");
        }
        String firstId = versionsById.keySet().iterator().next();
        Requirement probe = requirements.findById(firstId)
                .orElseThrow(() -> new BusinessException(404, "条款不存在"));
        Project project = projects.findByIdForUpdate(probe.getProjectId())
                .orElseThrow(() -> new BusinessException(404, "项目不存在"));
        access.requireProject(user, project);
        access.requireSourceManager(user, project.getBuId());
        access.requireActiveProject(project);
        work.requireEditable(project.getId(), probe.getDocumentId());
        CustomerDocument document = documents.findByIdForUpdate(probe.getDocumentId())
                .orElseThrow(() -> new BusinessException(404, "文档不存在"));

        Map<String, Requirement> locked = new LinkedHashMap<>();
        for (String id : new TreeSet<>(versionsById.keySet())) {
            Requirement row = requirements.findByIdForUpdate(id)
                    .orElseThrow(() -> new BusinessException(409, "所选条款已变更或被移除，请刷新后重试"));
            if (!project.getId().equals(row.getProjectId()) || !document.getId().equals(row.getDocumentId())) {
                throw new BusinessException(400, "仅支持合并同一份原件中的条款");
            }
            Long expected = versionsById.get(id);
            if (expected != null && !expected.equals(row.getVersion())) {
                throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
            }
            locked.put(id, row);
        }

        List<Requirement> ordered = versionsById.keySet().stream().map(locked::get).toList();
        Requirement primary = ordered.get(0);
        List<Requirement> absorbed = ordered.subList(1, ordered.size());

        String mergedOriginal = ordered.stream()
                .map(Requirement::getOriginalText)
                .filter(text -> text != null && !text.isBlank())
                .map(String::strip)
                .distinct()
                .collect(Collectors.joining("\n"));
        String mergedRequirement = ordered.stream()
                .map(Requirement::getRequirementText)
                .filter(text -> text != null && !text.isBlank())
                .map(String::strip)
                .distinct()
                .collect(Collectors.joining("\n"));

        LinkedHashSet<SourceRef> combinedRefs = new LinkedHashSet<>();
        boolean hasStoredRefs = false;
        for (Requirement row : ordered) {
            List<SourceRef> refs = SourceRef.decode(row.getSourceRefsJson());
            if (refs != null && !refs.isEmpty()) {
                hasStoredRefs = true;
                combinedRefs.addAll(refs);
            }
        }

        if (request.customerClauseNo() != null && !request.customerClauseNo().isBlank()) {
            primary.setCustomerClauseNo(limited(request.customerClauseNo().strip(), 64));
        }
        if (request.title() != null && !request.title().isBlank()) {
            primary.setTitle(limited(request.title().strip(), 300));
        }
        if (!mergedOriginal.isEmpty()) {
            primary.setOriginalText(mergedOriginal);
        }
        if (!mergedRequirement.isEmpty()) {
            primary.setRequirementText(mergedRequirement);
        }
        if (hasStoredRefs) {
            primary.setSourceRefsJson(SourceRef.encode(new ArrayList<>(combinedRefs)));
        }
        primary.setExtractionStatus("VALID");
        primary.setReviewReasons("已合并 " + ordered.size() + " 条细分条款");
        if (requirements.updateMergedWithVersion(primary) == 0) {
            throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
        }
        primary.setVersion(primary.getVersion() + 1);

        List<String> absorbedIds = new ArrayList<>();
        for (Requirement secondary : absorbed) {
            secondary.setExtractionStatus("EXCLUDED");
            secondary.setReviewReasons("已合并至条款 " + primary.getId());
            if (requirements.updateWithVersion(secondary) == 0) {
                throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
            }
            matches.corrected(project, document, secondary);
            absorbedIds.add(secondary.getId());
        }
        matches.corrected(project, document, primary);
        audit.successInBu(user.id(), project.getBuId(), "合并拆分条款", "requirement", primary.getId(),
                String.join(",", absorbedIds));
        return RequirementView.of(primary);
    }

    @Transactional
    public List<String> batchExclude(CurrentUser user, BatchExcludeRequirementsRequest request) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw new BusinessException(400, "请至少选择一条条款");
        }
        Map<String, Long> versionsById = new LinkedHashMap<>();
        for (BatchExcludeRequirementsRequest.Item item : request.items()) {
            if (item == null || item.id() == null || item.id().isBlank()) {
                throw new BusinessException(400, "条款编号无效");
            }
            versionsById.putIfAbsent(item.id().trim(), item.version());
        }
        String firstId = versionsById.keySet().iterator().next();
        Requirement probe = requirements.findById(firstId)
                .orElseThrow(() -> new BusinessException(404, "条款不存在"));
        Project project = projects.findByIdForUpdate(probe.getProjectId())
                .orElseThrow(() -> new BusinessException(404, "项目不存在"));
        access.requireProject(user, project);
        access.requireSourceManager(user, project.getBuId());
        access.requireActiveProject(project);

        TreeSet<String> documentIds = new TreeSet<>();
        for (String id : versionsById.keySet()) {
            Requirement found = requirements.findById(id)
                    .orElseThrow(() -> new BusinessException(409, "所选条款已变更或被移除，请刷新后重试"));
            if (!project.getId().equals(found.getProjectId())) {
                throw new BusinessException(400, "只能批量处理同一项目下的条款");
            }
            documentIds.add(found.getDocumentId());
        }
        Map<String, CustomerDocument> lockedDocs = new LinkedHashMap<>();
        for (String docId : documentIds) {
            work.requireEditable(project.getId(), docId);
            lockedDocs.put(docId, documents.findByIdForUpdate(docId)
                    .orElseThrow(() -> new BusinessException(404, "文档不存在")));
        }

        String reason = request.reason() != null && !request.reason().isBlank()
                ? limited(request.reason().strip(), 300)
                : "标记为无需应答";
        List<String> excludedIds = new ArrayList<>();
        for (String id : new TreeSet<>(versionsById.keySet())) {
            Requirement row = requirements.findByIdForUpdate(id)
                    .orElseThrow(() -> new BusinessException(409, "所选条款已变更或被移除，请刷新后重试"));
            Long expected = versionsById.get(id);
            if (expected != null && !expected.equals(row.getVersion())) {
                throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
            }
            row.setExtractionStatus("EXCLUDED");
            row.setReviewReasons(reason);
            if (requirements.updateWithVersion(row) == 0) {
                throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
            }
            matches.corrected(project, lockedDocs.get(row.getDocumentId()), row);
            excludedIds.add(row.getId());
        }
        audit.successInBu(user.id(), project.getBuId(), "批量标记无需应答", "project", project.getId(),
                String.join(",", excludedIds));
        return excludedIds;
    }

    private static String limited(String value, int max) {
        return value == null ? null : value.substring(0, Math.min(value.length(), max));
    }

    private EditableRequirement lockEditable(CurrentUser user, String id, Long version) {
        var requirement = requirements.findById(id)
                .orElseThrow(() -> new BusinessException(404, "条款不存在"));
        var project = projects.findByIdForUpdate(requirement.getProjectId())
                .orElseThrow(() -> new BusinessException(404, "项目不存在"));
        access.requireProject(user, project);
        access.requireSourceManager(user, project.getBuId());
        access.requireActiveProject(project);
        work.requireEditable(project.getId(), requirement.getDocumentId());

        // Use the same document lock as re-parsing so a human correction cannot be lost mid-run.
        var document = documents.findByIdForUpdate(requirement.getDocumentId())
                .orElseThrow(() -> new BusinessException(404, "文档不存在"));
        requirement = requirements.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(409, "条款已变更，请刷新后重试"));
        if (version != null && !version.equals(requirement.getVersion())) {
            throw new BusinessException(409, "条款已被他人修改，请刷新后重试");
        }
        return new EditableRequirement(project, document, requirement);
    }
}
