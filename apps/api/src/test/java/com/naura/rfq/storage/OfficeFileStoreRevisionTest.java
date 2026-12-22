package com.naura.rfq.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.config.properties.OfficeProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfficeFileStoreRevisionTest {
    @TempDir
    Path tempDir;

    private OfficeFileStore store() {
        return new OfficeFileStore(new OfficeProperties(null, null, null, null, tempDir, 0, null), new ObjectMapper());
    }

    private static OfficeFileStore.Document document(String id, long revision, String savedAt) {
        byte[] review = ("revision " + revision).getBytes(StandardCharsets.UTF_8);
        return new OfficeFileStore.Document(id, "RFQ.docx", "docx", "P", "FILE-1", "V1.0",
                OfficeFileStore.hash("base".getBytes(StandardCharsets.UTF_8)), "key-" + revision, revision,
                savedAt, "", OfficeFileStore.hash(review), "", List.of());
    }

    @Test
    void findsLatestReviewBySourceAndReadsFrozenRevisionBytes() throws Exception {
        OfficeFileStore store = store();
        String older = "11111111-1111-1111-1111-111111111111";
        String newer = "22222222-2222-2222-2222-222222222222";
        var first = document(older, 1, "2026-12-16T00:00:00Z");
        var second = document(newer, 2, "2026-12-16T01:00:00Z");
        store.create(first, "original".getBytes(StandardCharsets.UTF_8), "revision 1".getBytes(StandardCharsets.UTF_8));
        store.create(second, "original".getBytes(StandardCharsets.UTF_8), "revision 2".getBytes(StandardCharsets.UTF_8));

        var latest = store.findLatestBySource("P", "FILE-1", "V1.0");
        assertThat(latest).isPresent();
        assertThat(latest.get().id()).isEqualTo(newer);
        assertThat(latest.get().revision()).isEqualTo(2);
        assertThat(store.findLatestBySource("P", "FILE-1", "1")).isPresent();
        assertThat(store.findLatestBySource("P", "FILE-1", "v1")).isPresent();
        assertThat(store.findLatestBySource("P", "FILE-1", "V9.9")).isEmpty();
        assertThat(store.findLatestBySource("OTHER", "FILE-1", "V1.0")).isEmpty();

        assertThat(store.reviewFile(newer, 2)).isEqualTo(tempDir.resolve(newer).resolve("review-2"));
        assertThat(store.readReviewBytes(newer, 2, second.digest()))
                .isEqualTo("revision 2".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> store.readReviewBytes(newer, 2,
                OfficeFileStore.hash("tampered".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> store.readReviewBytes(newer, 99, ""))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
    }
}
