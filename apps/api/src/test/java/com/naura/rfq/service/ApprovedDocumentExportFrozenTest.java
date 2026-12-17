package com.naura.rfq.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.integration.export.WordExportPlanner;
import com.naura.rfq.mapper.AppUserMapper;
import com.naura.rfq.mapper.BuMemberProfileMapper;
import com.naura.rfq.mapper.CustomerDocumentMapper;
import com.naura.rfq.mapper.DocumentBlockMapper;
import com.naura.rfq.mapper.ProjectMapper;
import com.naura.rfq.mapper.RequirementMapper;
import com.naura.rfq.mapper.ResponseMapper;
import com.naura.rfq.mapper.UserBuRoleMapper;
import com.naura.rfq.model.entity.AppUser;
import com.naura.rfq.model.entity.BuMemberProfile;
import com.naura.rfq.model.entity.CustomerDocument;
import com.naura.rfq.model.entity.DocumentBlock;
import com.naura.rfq.model.entity.Project;
import com.naura.rfq.model.entity.Requirement;
import com.naura.rfq.model.entity.UserBuRole;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.OfficeFileStore;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ApprovedDocumentExportFrozenTest {
    @Test
    void approvedSnapshotServesTheLockedWordRevisionBytesWithoutRebuildingTheWord() throws Exception {
        var json = new ObjectMapper();
        var project = new Project();
        project.setId("P");
        project.setBuId("BU");
        project.setName("项目");
        project.setStage("APPROVED");
        var actor = new CurrentUser("sr", "张明", false, List.of(new CurrentUser.RoleGrant("BU", "SR")));

        var document = new CustomerDocument();
        document.setId("F1");
        document.setProjectId("P");
        document.setVersion(1);
        document.setStatus("PARSED");
        var requirement = new Requirement();
        requirement.setId("R1");
        requirement.setDocumentId("F1");
        requirement.setOriginalText("要求原文");
        requirement.setCustomerClauseNo("2.1");
        requirement.setTitle("样品");
        requirement.setBlockId("B1");
        requirement.setVersion(1L);
        var block = new DocumentBlock();
        block.setId("B1");
        block.setDocumentId("F1");
        block.setSourceAnchor("paragraph:1");

        ObjectNode snapshot = json.createObjectNode()
                .put("id", "S").put("projectId", "P").put("status", "已批准").put("approvalFingerprint", "fp");
        snapshot.putObject("approvalScope")
                .putArray("sourceVersions").add("F1:V1.0");
        ((ObjectNode) snapshot.path("approvalScope")).putObject("configuration")
                .put("equipment", "设备")
                .putObject("approvalConfig").put("final", "最终审批人");
        ObjectNode finalReview = snapshot.putObject("finalReview")
                .put("policy", "sr-and-technical").put("technicalMode", "all");
        finalReview.putObject("reviewers").put("srId", "sr").putArray("technicalIds").add("t1");
        ObjectNode decisions = finalReview.putObject("decisions");
        decisions.putObject("sr").put("actorId", "sr").put("result", "approved");
        decisions.putObject("technicalByActorId").putObject("t1").put("actorId", "t1").put("result", "approved");
        ObjectNode row = snapshot.putArray("rows").addObject()
                .put("id", "R1").put("clause", "2.1").put("title", "样品").put("original", "要求原文")
                .put("conclusion", "Comply").put("draft", "答复").put("version", 1)
                .put("sourceFileId", "F1").put("sourceVersion", "V1.0");
        snapshot.putArray("frozenDocuments").addObject()
                .put("sourceFileId", "F1").put("sourceVersion", "V1.0").put("fileName", "客户.docx")
                .put("craftDocumentId", "C1").put("revision", 3).put("digest", "digest-3");
        assertThat(row.path("conclusion").asText()).isEqualTo("Comply");

        var responseRecords = mock(ResponseMapper.class);
        var projects = mock(ProjectMapper.class);
        var documents = mock(CustomerDocumentMapper.class);
        var requirements = mock(RequirementMapper.class);
        var blocks = mock(DocumentBlockMapper.class);
        var profiles = mock(BuMemberProfileMapper.class);
        var users = mock(AppUserMapper.class);
        var roles = mock(UserBuRoleMapper.class);
        var originalFiles = mock(DocumentService.class);
        var work = mock(ProjectWorkScope.class);
        var officeFileStore = mock(OfficeFileStore.class);
        var exporter = new ApprovedDocumentExportService(responseRecords, json, projects, documents, requirements, blocks,
                profiles, users, roles, mock(AccessGuard.class), originalFiles, mock(RequirementMatchService.class), work,
                mock(WordExportPlanner.class), officeFileStore);

        when(projects.findById("P")).thenReturn(Optional.of(project));
        when(responseRecords.listSnapshots("P")).thenReturn(List.of(snapshot.toString()));
        when(responseRecords.listResponses("P")).thenReturn(List.of());
        when(responseRecords.listReviews("P")).thenReturn(List.of());
        when(responseRecords.findConfig("P"))
                .thenReturn(List.of("{\"equipment\":\"设备\",\"approvalConfig\":{\"final\":\"最终审批人\"}}"));
        when(work.inactiveDocuments("P")).thenReturn(Set.of());
        when(documents.findByProjectIdOrderByCreatedAtDesc("P")).thenReturn(List.of(document));
        when(requirements.findByProjectIdOrderBySource("P")).thenReturn(List.of(requirement));
        when(blocks.findByDocumentIdOrderByBlockIndex("F1")).thenReturn(List.of(block));
        when(users.findById(anyString())).thenAnswer(invocation -> {
            var account = new AppUser();
            account.setId(invocation.getArgument(0));
            return Optional.of(account);
        });
        when(profiles.findByBuIdAndUserId(eq("BU"), anyString())).thenAnswer(invocation -> {
            var profile = new BuMemberProfile();
            profile.setEnabled(true);
            profile.setCanConfirm(true);
            profile.setCanFinalReview(true);
            return profile;
        });
        when(roles.findByUserIdAndStatus(anyString(), eq("ACTIVE"))).thenAnswer(invocation -> {
            var role = new UserBuRole();
            role.setBuId("BU");
            role.setRole("sr".equals(invocation.getArgument(0)) ? "SR" : "TECH");
            return List.of(role);
        });
        byte[] locked = "locked word bytes".getBytes(StandardCharsets.UTF_8);
        when(officeFileStore.readReviewBytes("C1", 3, "digest-3")).thenReturn(locked);

        var exported = exporter.download(actor, "P", "S", true);

        assertThat(exported.name()).isEqualTo("客户-正式应答.docx");
        assertThat(exported.bytes()).isEqualTo(locked);
        verify(officeFileStore).readReviewBytes("C1", 3, "digest-3");
        verify(originalFiles, never()).download(any(), anyString());
    }
}
