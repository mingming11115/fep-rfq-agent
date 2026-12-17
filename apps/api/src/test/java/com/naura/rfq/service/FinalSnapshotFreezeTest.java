package com.naura.rfq.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.mapper.CustomerDocumentMapper;
import com.naura.rfq.model.entity.CustomerDocument;
import com.naura.rfq.storage.OfficeFileStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class FinalSnapshotFreezeTest {
    private static CustomerDocument document(String id, String name, int version) {
        var document = new CustomerDocument();
        document.setId(id);
        document.setProjectId("P");
        document.setName(name);
        document.setVersion(version);
        return document;
    }

    private static OfficeFileStore.Document craft(String id, String fileId, String sourceVersion, long revision) {
        return new OfficeFileStore.Document(id, "批阅稿.docx", "docx", "P", fileId, sourceVersion,
                "access", "key-" + revision, revision, "2026-12-16T00:00:00Z", "",
                OfficeFileStore.hash(("review-" + revision).getBytes()), "", List.of());
    }

    @Test
    void submitFreezesLatestCraftRevisionPerActiveSourceFileAndFallsBackToOriginalWhenNeverReviewed() {
        var service = new FinalSnapshotService();
        var work = mock(ProjectWorkScope.class);
        var documents = mock(CustomerDocumentMapper.class);
        var store = mock(OfficeFileStore.class);
        ReflectionTestUtils.setField(service, "work", work);
        ReflectionTestUtils.setField(service, "customerDocuments", documents);
        ReflectionTestUtils.setField(service, "officeFileStore", store);

        var reviewed = document("F1", "已批阅原件.docx", 2);
        var unreviewed = document("F2", "未批阅原件.docx", 1);
        var excluded = document("F3", "已剔除旧版.docx", 1);
        when(work.inactiveDocuments("P")).thenReturn(Set.of("F3"));
        when(documents.findByProjectIdOrderByCreatedAtDesc("P")).thenReturn(List.of(reviewed, unreviewed, excluded));
        var latest = craft("C1", "F1", "V2.0", 3);
        when(store.findLatestBySource("P", "F1", "V2.0")).thenReturn(Optional.of(latest));
        when(store.findLatestBySource("P", "F2", "V1.0")).thenReturn(Optional.empty());

        var snapshot = new ObjectMapper().createObjectNode();
        ReflectionTestUtils.invokeMethod(service, "freezeWordReviews", "P", snapshot);

        var frozen = snapshot.path("frozenDocuments");
        assertThat(frozen).hasSize(2);
        assertThat(frozen.get(0).path("sourceFileId").asText()).isEqualTo("F1");
        assertThat(frozen.get(0).path("sourceVersion").asText()).isEqualTo("V2.0");
        assertThat(frozen.get(0).path("fileName").asText()).isEqualTo("已批阅原件.docx");
        assertThat(frozen.get(0).path("craftDocumentId").asText()).isEqualTo("C1");
        assertThat(frozen.get(0).path("revision").asLong()).isEqualTo(3);
        assertThat(frozen.get(0).path("digest").asText()).isEqualTo(latest.digest());

        assertThat(frozen.get(1).path("sourceFileId").asText()).isEqualTo("F2");
        assertThat(frozen.get(1).has("craftDocumentId")).isTrue();
        assertThat(frozen.get(1).path("craftDocumentId").isNull()).isTrue();
        assertThat(frozen.get(1).path("fileName").asText()).isEqualTo("未批阅原件.docx");
    }
}
