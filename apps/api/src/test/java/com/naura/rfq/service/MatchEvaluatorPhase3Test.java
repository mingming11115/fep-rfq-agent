package com.naura.rfq.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.integration.standardreply.StandardReplyIndexClient;
import com.naura.rfq.integration.standardreply.StandardReplyIndexClient.SearchHit;
import com.naura.rfq.integration.standardreply.StandardReplyIndexClient.SearchResult;
import com.naura.rfq.mapper.KnowledgeRecordMapper;
import com.naura.rfq.mapper.KnowledgeRecordMapper.PublishedSource;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Phase 3 编排单测：不依赖 Spring 上下文，直接注入依赖调用 evaluate()。 */
class MatchEvaluatorPhase3Test {
    private final ObjectMapper json = new ObjectMapper();
    private MatchEvaluator evaluator;
    private KnowledgeRecordMapper records;
    private StandardReplyIndexClient search;
    private CapabilityMatch capability;
    private KnowledgeGroupService groups;
    private HistoryRecallScope historyRecall;

    @BeforeEach
    void setUp() throws Exception {
        evaluator = new MatchEvaluator();
        records = mock(KnowledgeRecordMapper.class);
        search = mock(StandardReplyIndexClient.class);
        capability = mock(CapabilityMatch.class);
        groups = mock(KnowledgeGroupService.class);
        historyRecall = mock(HistoryRecallScope.class);
        inject("json", json);
        inject("knowledgeRecords", records);
        inject("search", search);
        inject("capability", capability);
        inject("groups", groups);
        inject("historyRecall", historyRecall);
        when(groups.scopeIds(anyString(), anyString())).thenReturn(List.of());
        when(historyRecall.allowed(anyString(), anyString(), anyList())).thenReturn(true);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = MatchEvaluator.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(evaluator, value);
    }

    private ObjectNode snapshot(String text) {
        var snapshot = json.createObjectNode();
        snapshot.put("text", text);
        snapshot.put("customer", "客户A");
        snapshot.putArray("models").add("M1");
        return snapshot;
    }

    private PublishedSource source(String id, boolean synced, String requirement, String answer,
            String customer, String model) {
        var payload = json.createObjectNode().put("status", "已发布").put("validity", "有效")
                .put("requirement", requirement).put("answer", answer)
                .put("customer", customer).put("model", model)
                .put("requirementAnchor", "body/0");
        return new PublishedSource(id, 1, 1, null, "BU共享", payload.toString(), synced, "s1");
    }

    private MatchEvaluator.Input input(ObjectNode snapshot, List<String> order, Map<String, Double> thresholds) {
        return new MatchEvaluator.Input("BU", "P", "G", snapshot, order, thresholds, "run-1", "req-1");
    }

    @Test
    void unsyncedSourceJoinsLocalPoolWithoutBlocking() {
        when(records.listPublishedSources(eq(true), anyString(), anyString(), anyString()))
                .thenReturn(List.of(source("H1", false, "设备应支持自动上料", "历史答复", "客户A", "M1")));
        var outcome = evaluator.evaluate(input(snapshot("设备应支持自动上料"), List.of(MatchEvaluator.HISTORY), Map.of()));
        var stage = outcome.result().path("stages").path(MatchEvaluator.HISTORY);
        assertThat(stage.path("status").asText()).isEqualTo("hit");
        assertThat(stage.path("partialIndex").asBoolean()).isTrue();
        assertThat(stage.path("unsyncedCount").asInt()).isEqualTo(1);
        verify(search, never()).search(anyString(), anyBoolean(), anyString(), anyList());
    }

    @Test
    void staleIndexHitIsSkippedAndLatestLocalVersionRecalled() {
        var payload = json.createObjectNode().put("status", "已发布").put("validity", "有效")
                .put("requirement", "设备应支持自动上料").put("answer", "本地最新答复");
        when(records.listPublishedSources(eq(false), anyString(), anyString(), anyString()))
                .thenReturn(List.of(new PublishedSource("S1", 1, 1, null, "BU共享", payload.toString(), true, "s1")));
        when(search.search(anyString(), anyBoolean(), anyString(), anyList()))
                .thenReturn(new SearchResult(List.of(new SearchHit("S1", 2, 0.9)), "req-1", 1));

        var stage = evaluator.evaluate(input(snapshot("设备应支持自动上料"),
                List.of(MatchEvaluator.STANDARD), Map.of())).result().path("stages").path(MatchEvaluator.STANDARD);
        assertThat(stage.path("status").asText()).isEqualTo("hit");
        assertThat(stage.path("draft").asText()).isEqualTo("本地最新答复");
        assertThat(stage.path("candidates").path(0).path("id").asText()).isEqualTo("S1");
    }

    @Test
    void customerAndNumericDiffDowngradeConclusionToPending() {
        var payload = json.createObjectNode().put("status", "已发布").put("validity", "有效")
                .put("requirement", "精度 ≤ 30μm").put("answer", "可以").put("customer", "其他客户")
                .put("requirementAnchor", "body/1");
        when(records.listPublishedSources(eq(true), anyString(), anyString(), anyString()))
                .thenReturn(List.of(new PublishedSource("H1", 1, 1, null, "BU共享", payload.toString(), true, "s1")));
        when(search.search(eq("BU"), eq(true), anyString(), anyList()))
                .thenReturn(new SearchResult(List.of(new SearchHit("H1", 1, 0.98)), "req", 1));
        var snapshot = snapshot("精度 ≤ 50μm");
        snapshot.put("customer", "目标客户");

        var result = evaluator.evaluate(input(snapshot, List.of(MatchEvaluator.HISTORY),
                Map.of(MatchEvaluator.HISTORY, 0.3))).result();
        assertThat(result.path("conclusion").asText()).isEqualTo("待确认");
        var row = result.path("stages").path(MatchEvaluator.HISTORY).path("candidates").path(0);
        assertThat(row.path("diffFlags").toString()).contains("NUMERIC_DIFF", "CUSTOMER_DIFF");
    }

    @Test
    void capabilityStillRunsWhenTextHitsWithDeviceMetrics() throws Exception {
        var payload = json.createObjectNode().put("status", "已发布").put("validity", "有效")
                .put("requirement", "设备应支持自动上料").put("answer", "支持");
        when(records.listPublishedSources(anyBoolean(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(new PublishedSource("S1", 1, 1, null, "BU共享", payload.toString(), true, "s1")));
        when(search.search(anyString(), anyBoolean(), anyString(), anyList()))
                .thenReturn(new SearchResult(List.of(new SearchHit("S1", 1, 0.9)), "req", 1));
        var capabilityStage = json.createObjectNode().put("status", "hit").put("conclusion", "不满足");
        when(capability.evaluate(anyString(), anyString(), anyString(), any(), anyBoolean())).thenReturn(capabilityStage);

        var snapshot = snapshot("设备应支持自动上料");
        snapshot.putObject("context").putArray("devices").addObject().put("deviceId", "D1");
        var result = evaluator.evaluate(input(snapshot,
                List.of(MatchEvaluator.STANDARD, MatchEvaluator.CAPABILITY), Map.of())).result();
        assertThat(result.path("matchedLibrary").asText()).isEqualTo(MatchEvaluator.CAPABILITY);
        assertThat(result.path("conclusion").asText()).isEqualTo("不满足");
        assertThat(result.path("stages").path(MatchEvaluator.CAPABILITY).path("status").asText()).isEqualTo("hit");
    }
}
