package com.naura.rfq.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.common.id.Ids;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.integration.parse.DocumentBlockReader;
import com.naura.rfq.integration.parse.DocumentReadException;
import com.naura.rfq.integration.parse.HybridRequirementExtractor;
import com.naura.rfq.mapper.EvalMapper;
import com.naura.rfq.model.entity.EvalCase;
import com.naura.rfq.model.entity.EvalDataset;
import com.naura.rfq.model.entity.EvalE2EResult;
import com.naura.rfq.model.entity.EvalE2ERun;
import com.naura.rfq.model.parse.ExtractedRequirement;
import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.DocumentStorage;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 端到端评测：以评测集文档为输入，走生产同源的抽取器与真实比对引擎
 * （{@link HybridRequirementExtractor} 抽取 + {@link MatchEvaluator} 比对），
 * 逐条落抽取/命中库/结论等中间产物，再按标准答案验收。只读真实知识库，不写生产数据。
 */
@Service
@Slf4j
public class EvalE2EService {

    /** 标注条款与抽取条款的最佳文本相似度阈值，判定「抽取命中」。 */
    private static final double CLAUSE_HIT_THRESHOLD = 0.70;
    /** 单次端到端评测的标注条数上限，避免误传超大文件拖垮模型与检索。 */
    private static final int MAX_CASES = 500;
    /** 端到端只跑文本召回两库：评测集不含机型上下文，能力库无法给出有效结论。 */
    private static final List<String> E2E_ORDER = List.of(MatchEvaluator.STANDARD, MatchEvaluator.HISTORY);
    /** 阈值留空即回落到 MatchEvaluator 的系统默认值（标准 0.80 / 历史 0.74）。 */
    private static final Map<String, Double> E2E_THRESHOLDS = Map.of();
    /** 应答结论标准取值：真实结论与标准答案都归一到此集合后比较。 */
    private static final Set<String> CONCLUSIONS = Set.of("满足", "有条件满足", "不满足", "不适用", "待确认");

    /** 一次端到端评测请求：评测集、名称与本次抽取用的模型配置。 */
    public record E2ERequest(String datasetId, String name, String model, String endpoint, String apiKey,
            Integer timeoutSeconds) {}
    /** 端到端评测视图：运行汇总与逐条结果。 */
    public record E2EView(EvalE2ERun run, List<EvalE2EResult> results) {}
    /** 单条抽取条款跑完真实比对后的结果：结论、命中库、草稿与中间产物。 */
    private record Outcome(String conclusion, String library, String draft, String detailJson) {}

    @Autowired
    private EvalMapper evalRecords;
    @Autowired
    private DocumentStorage storage;
    @Autowired
    private List<DocumentBlockReader> readers;
    @Autowired
    private HybridRequirementExtractor extractor;
    @Autowired
    private MatchEvaluator evaluator;
    @Autowired
    private AccessGuard access;
    @Autowired
    private ObjectMapper json;
    private final MatchTextScorer scorer = new MatchTextScorer();

    /** 运行一次端到端评测：抽取 → 逐条真实比对 → 按标准答案验收 → 落库。 */
    public EvalE2ERun runE2E(CurrentUser user, E2ERequest request) {
        access.requireSystemAdmin(user);
        EvalDataset dataset = evalRecords.findDataset(request.datasetId());
        if (dataset == null) {
            throw new BusinessException(404, "评测集不存在");
        }
        access.requireBu(user, dataset.getBuId());
        List<EvalCase> cases = evalRecords.listCasesByKind(dataset.getId(), EvalCase.KIND_E2E);
        if (cases.isEmpty()) {
            // 兼容存量评测集：早期解析与端到端共用一份 extraction 标注。
            cases = evalRecords.listCasesByKind(dataset.getId(), EvalCase.KIND_EXTRACTION);
        }
        if (cases.isEmpty()) {
            throw new BusinessException(400, "该评测集没有端到端标注：请上传「端到端」环节的 Excel（含「条款原文」列）");
        }
        if (cases.size() > MAX_CASES) {
            throw new BusinessException(400, "标注条数不能超过 " + MAX_CASES);
        }
        EvalE2ERun run = newRun(user, request, dataset, cases.size());
        try {
            executeRun(run, dataset, cases, buildLlm(request));
        } catch (Exception exception) {
            log.error("eval.e2e.failed 端到端评测失败 runId={}", run.getId(), exception);
            failRun(run, "端到端评测失败：" + exception.getMessage());
        }
        return evalRecords.findE2ERun(run.getId());
    }

    public List<EvalE2ERun> listRuns(CurrentUser user, int limit) {
        access.requireSystemAdmin(user);
        return evalRecords.listE2ERuns(Math.min(Math.max(limit, 1), 100));
    }

    public E2EView getRun(CurrentUser user, String id) {
        access.requireSystemAdmin(user);
        EvalE2ERun run = evalRecords.findE2ERun(id);
        if (run == null) {
            throw new BusinessException(404, "端到端评测运行不存在");
        }
        return new E2EView(run, evalRecords.listE2EResults(id));
    }

    /** 执行：读文档 → 真实抽取 → 每条抽取条款真实比对 → 对齐标注验收 → 汇总。 */
    private void executeRun(EvalE2ERun run, EvalDataset dataset, List<EvalCase> cases,
            ParseIntegrationProperties.Llm llm) throws IOException, DocumentReadException {
        List<RawBlock> blocks = readBlocks(dataset);
        var extraction = extractor.extractForEval(blocks, null, llm);
        List<String> texts = extractedTexts(extraction.requirements());
        List<Outcome> outcomes = new ArrayList<>();
        for (String text : texts) {
            outcomes.add(evaluateOne(dataset, text));
        }
        List<EvalE2EResult> results = scoreCases(cases, texts, outcomes);
        finishRun(run, cases.size(), texts.size(), results, extraction.issues());
        results.forEach(evalRecords::insertE2EResult);
    }

    private List<RawBlock> readBlocks(EvalDataset dataset) throws IOException, DocumentReadException {
        DocumentBlockReader reader = readers.stream()
                .filter(candidate -> candidate.supports(dataset.getDocName(), null))
                .findFirst().orElseThrow(() -> new BusinessException(400, "暂不支持该文档格式：" + dataset.getDocName()));
        try (var lease = storage.open(dataset.getDocRef(), dataset.getDocSize(), dataset.getDocSha256())) {
            return reader.read(lease.path());
        }
    }

    private List<String> extractedTexts(List<ExtractedRequirement> requirements) {
        List<String> texts = new ArrayList<>();
        for (ExtractedRequirement requirement : requirements) {
            String body = requirement.requirementText() == null || requirement.requirementText().isBlank()
                    ? requirement.originalText() : requirement.requirementText();
            String title = requirement.title() == null ? "" : requirement.title();
            String text = (title + " " + body).strip();
            if (!text.isBlank()) {
                texts.add(text);
            }
        }
        return texts;
    }

    /** 对一条抽取条款跑真实比对引擎（生产同源：语义召回 + 本地打分 + 阈值裁剪）。 */
    private Outcome evaluateOne(EvalDataset dataset, String text) {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("title", "");
        snapshot.put("text", text);
        snapshot.putObject("context");
        var input = new MatchEvaluator.Input(dataset.getBuId(), Objects.toString(dataset.getProjectId(), ""),
                "", snapshot, E2E_ORDER, E2E_THRESHOLDS);
        try {
            var evaluation = evaluator.evaluate(input);
            ObjectNode result = evaluation.result();
            String conclusion = normalizeMatchConclusion(result.path("conclusion").asText(""));
            return new Outcome(conclusion, result.path("matchedLibrary").asText(null),
                    result.path("draft").asText(null), strip(result));
        } catch (RuntimeException exception) {
            log.warn("eval.e2e.evaluate 单条比对失败 bu={} type={}", dataset.getBuId(),
                    exception.getClass().getSimpleName());
            ObjectNode detail = json.createObjectNode().put("state", "failed").put("reason", exception.getMessage());
            return new Outcome(null, null, null, detail.toString());
        }
    }

    /** 标注条款对齐抽取条款：取最佳相似度，命中则沿用该抽取条款的比对结果验收结论。 */
    private List<EvalE2EResult> scoreCases(List<EvalCase> cases, List<String> texts, List<Outcome> outcomes) {
        List<EvalE2EResult> results = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            EvalCase evalCase = cases.get(i);
            EvalE2EResult row = baseResult(evalCase, i);
            int bestIndex = bestMatch(evalCase.getClause(), texts);
            if (bestIndex >= 0) {
                String matched = texts.get(bestIndex);
                double similarity = scorer.score(evalCase.getClause(), matched);
                row.setExtractedText(matched);
                row.setExtractSimilarity(round(similarity));
                row.setExtractHit(similarity >= CLAUSE_HIT_THRESHOLD);
                Outcome outcome = outcomes.get(bestIndex);
                row.setMatchedLibrary(outcome.library());
                row.setDraft(outcome.draft());
                row.setMatchedConclusion(outcome.conclusion());
                row.setDetailJson(outcome.detailJson());
            }
            judge(row, evalCase.getExpectedAnswer());
            results.add(row);
        }
        return results;
    }

    private int bestMatch(String clause, List<String> texts) {
        int bestIndex = -1;
        double best = 0;
        for (int i = 0; i < texts.size(); i++) {
            double similarity = scorer.score(clause, texts.get(i));
            if (similarity > best) {
                best = similarity;
                bestIndex = i;
            }
        }
        return bestIndex;
    }

    /** 验收：结论是否与标准答案一致；端到端通过要求既抽出又结论一致。 */
    private void judge(EvalE2EResult row, String expectedAnswer) {
        String expected = normalizeAnswer(expectedAnswer);
        boolean conclusionHit = expected != null && expected.equals(row.getMatchedConclusion());
        row.setConclusionHit(conclusionHit);
        row.setE2ePass(Boolean.TRUE.equals(row.getExtractHit()) && conclusionHit);
    }

    private EvalE2EResult baseResult(EvalCase evalCase, int sortOrder) {
        EvalE2EResult row = new EvalE2EResult();
        row.setId(Ids.next("EVALE2ERES"));
        row.setCaseId(evalCase.getId());
        row.setSortOrder(sortOrder);
        row.setClause(evalCase.getClause());
        row.setExpectedAnswer(evalCase.getExpectedAnswer());
        return row;
    }

    private void finishRun(EvalE2ERun run, int caseCount, int extractedCount, List<EvalE2EResult> results,
            List<String> issues) {
        int extractHits = (int) results.stream().filter(row -> Boolean.TRUE.equals(row.getExtractHit())).count();
        int comparable = (int) results.stream().filter(row -> row.getMatchedConclusion() != null).count();
        int conclusionHits = (int) results.stream().filter(row -> Boolean.TRUE.equals(row.getConclusionHit())).count();
        int passed = (int) results.stream().filter(row -> Boolean.TRUE.equals(row.getE2ePass())).count();
        run.setStatus(EvalE2ERun.COMPLETED);
        run.setExtractedCount(extractedCount);
        run.setExtractHitCount(extractHits);
        run.setConclusionHitCount(conclusionHits);
        run.setComparableCount(comparable);
        run.setPassCount(passed);
        run.setExtractRecall(caseCount == 0 ? 0 : round((double) extractHits / caseCount));
        run.setConclusionAccuracy(comparable == 0 ? null : round((double) conclusionHits / comparable));
        run.setE2ePassRate(caseCount == 0 ? 0 : round((double) passed / caseCount));
        run.setMessage(issues == null || issues.isEmpty() ? "端到端评测完成"
                : "端到端评测完成，" + issues.size() + " 项提示：" + String.join("；", issues));
        run.setFinishedAt(Instant.now());
        evalRecords.updateE2ERun(run);
    }

    private EvalE2ERun newRun(CurrentUser user, E2ERequest request, EvalDataset dataset, int caseCount) {
        EvalE2ERun run = new EvalE2ERun();
        run.setId(Ids.next("EVALE2E"));
        run.setName(request.name() == null || request.name().isBlank() ? "e2e-" + run.getId() : request.name().strip());
        run.setDatasetId(dataset.getId());
        run.setBuId(dataset.getBuId());
        run.setOrderJson(json.valueToTree(E2E_ORDER).toString());
        run.setThresholdsJson(json.valueToTree(MatchEvaluator.DEFAULT_THRESHOLDS).toString());
        run.setCaseCount(caseCount);
        run.setStatus(EvalE2ERun.RUNNING);
        run.setCreatedBy(user.id());
        run.setStartedAt(Instant.now());
        evalRecords.insertE2ERun(run);
        return run;
    }

    private void failRun(EvalE2ERun run, String message) {
        run.setStatus(EvalE2ERun.FAILED);
        run.setMessage(message == null ? "端到端评测失败" : message.substring(0, Math.min(message.length(), 1900)));
        run.setFinishedAt(Instant.now());
        evalRecords.updateE2ERun(run);
    }

    private ParseIntegrationProperties.Llm buildLlm(E2ERequest request) {
        var llm = new ParseIntegrationProperties.Llm();
        llm.setModel(required(request.model(), "请填写抽取模型名"));
        llm.setUrl(required(request.endpoint(), "请填写完整 Chat Completions 端点 URL"));
        llm.setApiKey(request.apiKey() == null ? "" : request.apiKey());
        if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            llm.setTimeout(Duration.ofSeconds(request.timeoutSeconds()));
        }
        return llm;
    }

    private static String required(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(400, message);
        }
        return value.strip();
    }

    /** 真实比对结论归一到标准取值：Comply→满足、有条件 Comply→有条件满足，其余同名。 */
    private String normalizeMatchConclusion(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if ("Comply".equalsIgnoreCase(text) || "满足".equals(text)) {
            return "满足";
        }
        if ("有条件 Comply".equalsIgnoreCase(text) || "有条件满足".equals(text)) {
            return "有条件满足";
        }
        return CONCLUSIONS.contains(text) && !"待确认".equals(text) ? text : null;
    }

    /** 标准答案归一：兼容「满足 / Comply / 有条件满足 / 不适用 / 待确认」等写法。 */
    private String normalizeAnswer(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip().replaceAll("\\s+", "");
        if (text.contains("不适用") || text.equalsIgnoreCase("N/A") || text.equalsIgnoreCase("NA")) {
            return "不适用";
        }
        if (text.contains("有条件") || text.contains("部分满足") || text.contains("部分符合")) {
            return "有条件满足";
        }
        if (text.contains("不满足") || text.contains("不符合")) {
            return "不满足";
        }
        if (text.contains("待确认") || text.contains("待定")) {
            return "待确认";
        }
        if (text.contains("满足") || text.contains("符合") || text.equalsIgnoreCase("Comply")) {
            return "满足";
        }
        return null;
    }

    /** 中间产物精简：保留各库状态、原因与命中候选摘要，附失败/跳过标记，控制体积。 */
    private String strip(JsonNode result) {
        ObjectNode detail = json.createObjectNode();
        detail.put("conclusion", result.path("conclusion").asText(""));
        if (result.hasNonNull("matchedLibrary")) {
            detail.put("matchedLibrary", result.path("matchedLibrary").asText());
        }
        if (result.path("knowledgeGap").asBoolean(false)) {
            detail.put("knowledgeGap", true);
        }
        if (result.path("skipped").asBoolean(false)) {
            detail.put("skipped", true);
        }
        var stages = detail.putObject("stages");
        result.path("stages").fields().forEachRemaining(entry -> {
            ObjectNode stage = stages.putObject(entry.getKey());
            stage.put("status", entry.getValue().path("status").asText(""));
            if (entry.getValue().hasNonNull("reason")) {
                stage.put("reason", entry.getValue().path("reason").asText());
            }
            var candidates = entry.getValue().path("candidates");
            if (candidates.isArray() && !candidates.isEmpty()) {
                var top = stage.putObject("top");
                JsonNode first = candidates.get(0);
                top.put("similarity", first.path("businessSimilarity").asDouble());
                top.put("requirement", trim(first.path("requirement").asText(""), 120));
                if (first.hasNonNull("answer")) {
                    top.put("answer", trim(first.path("answer").asText(""), 120));
                }
            }
        });
        return detail.toString();
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
