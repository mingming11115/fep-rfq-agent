package com.naura.rfq.service;

import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.common.id.Ids;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.integration.parse.DocumentBlockReader;
import com.naura.rfq.integration.parse.DocumentReadException;
import com.naura.rfq.integration.parse.EvalAnswerClient;
import com.naura.rfq.integration.parse.HybridRequirementExtractor;
import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.mapper.EvalMapper;
import com.naura.rfq.model.entity.EvalCase;
import com.naura.rfq.model.entity.EvalDataset;
import com.naura.rfq.model.entity.EvalResult;
import com.naura.rfq.model.entity.EvalRun;
import com.naura.rfq.model.parse.ExtractedRequirement;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.DocumentStorage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 模型评测服务：评测集（原始文档 + 标准 Excel）管理、按次独立配置（prompt/模型）的评测运行、
 * 条款召回/精确与应答一致率统计。评测不落生产条款表，不影响解析与比对链路。
 */
@Service
@Slf4j
public class EvalService {

    /** 条款命中判定：标准条款与抽取条款的最佳文本相似度阈值。 */
    private static final double CLAUSE_HIT_THRESHOLD = 0.70;
    /** 单个评测集的标注条数上限，防止误传超大文件拖垮模型调用。 */
    private static final int MAX_CASES = 500;
    /** 明细表中「多抽」条目的排序起点，排在全部标注条目之后。 */
    private static final int EXTRA_ROW_BASE = 10000;
    /** 明细表展示的「多抽」条目上限。 */
    private static final int MAX_EXTRA_ROWS = 50;
    /** 文档预览返回的最大字符数，超过部分截断。 */
    private static final int PREVIEW_MAX_CHARS = 12000;

    private static final String CLAUSE_HEADER = "条款";
    /** 解析标注用的「规格」列：标注这条条款的标准规格，供后续字段判定使用。 */
    private static final String SPEC_HEADER = "规格";
    private static final String REMARK_HEADER = "备注";
    private static final String LOCATION_HEADER = "位置";
    private static final String ANSWER_HEADER = "应答";
    /** 生成结论评测用的「参考依据」列：标注这条条款应依据哪条知识。 */
    private static final String CONTEXT_HEADER = "依据";
    /** 召回评测用的 query 列：客户口吻的改写问法。 */
    private static final String QUERY_HEADER = "查询";
    private static final String QUERY_ALTERNATE = "问法";
    /** 召回评测的金标准定位列。 */
    private static final String EXPECT_DOC_HEADER = "期望文档";
    private static final String EXPECT_DOC_ALTERNATE = "来源文档";
    private static final String EXPECT_ANCHOR_HEADER = "期望段落";
    private static final String EXPECT_ANCHOR_ALTERNATE = "期望位置";
    /** 应答结论标准取值：标准化后按此集合直接比对，判定一致。 */
    private static final Set<String> CONCLUSIONS = Set.of("满足", "有条件满足", "不满足", "不适用", "待确认");

    @Autowired
    private EvalMapper evalRecords;
    @Autowired
    private DocumentStorage storage;
    @Autowired
    private List<DocumentBlockReader> readers;
    @Autowired
    private HybridRequirementExtractor extractor;
    @Autowired
    private EvalAnswerClient answerClient;
    @Autowired
    private ParseIntegrationProperties properties;
    @Autowired
    private AccessGuard access;
    private final MatchTextScorer scorer = new MatchTextScorer();

    /** 评测集视图：评测集信息与标注用例列表。 */
    public record DatasetView(EvalDataset dataset, List<EvalCase> cases) {}
    /** 评测运行视图：运行快照与逐条结果。 */
    public record RunView(EvalRun run, List<EvalResult> results) {}
    /** 一次评测运行的请求体：prompt/模型配置全部随运行保存快照。 */
    public record RunRequest(String datasetId, String name, String runType, String extractPrompt, String answerPrompt,
            String model, String endpoint, String apiKey, Integer timeoutSeconds) {}
    /** 评测页预填配置：默认 prompt 与当前系统模型配置。 */
    public record DefaultConfig(String extractPrompt, String answerPrompt, String model, String endpoint) {}
    /** 原始文档内容预览：解析出的文本拼接，供页面核对评测输入。 */
    public record DocPreview(String docName, String preview, boolean truncated, int totalChars) {}
    /** 原始文档下载：文件名、MIME 类型与字节，供页面原文查看器渲染。 */
    public record OriginalFile(String name, String contentType, byte[] bytes) {}
    /** 标注模板下载：文件名与 xlsx 字节。 */
    public record TemplateFile(String name, byte[] bytes) {}
    /** 标准 Excel 解析出的一行标注；kind 由表头识别，决定这份 Excel 服务哪个评测环节。 */
    private record EvalCaseRow(String kind, String clause, String spec, String location, String answer,
            String context, String expectDoc, String expectAnchor) {}

    // ---------- 评测集管理 ----------

    public DatasetView createDataset(CurrentUser user, String name, String buId, String projectId,
            MultipartFile document, List<String> kinds, List<MultipartFile> excels) {
        access.requireSystemAdmin(user);
        access.requireBu(user, buId);
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "请填写评测集名称");
        }
        List<MultipartFile> sheets = excels == null ? List.of()
                : excels.stream().filter(file -> file != null && !file.isEmpty()).toList();
        if (sheets.isEmpty()) {
            throw new BusinessException(400, "请至少上传一份标注 Excel");
        }
        List<EvalCaseRow> rows = new ArrayList<>();
        for (int i = 0; i < sheets.size(); i++) {
            String declared = kinds != null && kinds.size() > i ? kinds.get(i) : null;
            rows.addAll(parseExcel(sheets.get(i), declared));
        }
        if (rows.size() > MAX_CASES) {
            throw new BusinessException(400, "标注条数不能超过 " + MAX_CASES);
        }
        String datasetId = Ids.next("EVALDS");
        String docName = document.getOriginalFilename();
        DocumentStorage.StoredFile stored;
        try {
            stored = storage.save(datasetId, document, extensionOf(docName));
        } catch (IOException exception) {
            log.error("eval.dataset.save 保存评测原始文档失败 datasetId={}", datasetId, exception);
            throw new BusinessException(500, "保存原始文档失败");
        }
        EvalDataset dataset = new EvalDataset();
        dataset.setId(datasetId);
        dataset.setName(name.strip());
        dataset.setBuId(buId);
        dataset.setProjectId(projectId == null || projectId.isBlank() ? null : projectId);
        dataset.setDocName(docName);
        dataset.setDocRef(stored.storageRef());
        dataset.setDocSize(stored.size());
        dataset.setDocSha256(stored.sha256());
        dataset.setCaseCount(rows.size());
        dataset.setCreatedBy(user.id());
        dataset.setCreatedAt(Instant.now());
        evalRecords.insertDataset(dataset);
        insertCases(datasetId, rows);
        return new DatasetView(dataset, evalRecords.listCases(datasetId));
    }

    public List<EvalDataset> listDatasets(CurrentUser user, String buId) {
        access.requireSystemAdmin(user);
        if (user.systemAdmin() && (buId == null || buId.isBlank())) {
            return evalRecords.listDatasets(null, true);
        }
        String scope = buId == null || buId.isBlank() ? access.defaultBu(user, null) : buId;
        access.requireBu(user, scope);
        return evalRecords.listDatasets(scope, false);
    }

    public DatasetView getDataset(CurrentUser user, String id) {
        EvalDataset dataset = requireDataset(user, id);
        return new DatasetView(dataset, evalRecords.listCases(id));
    }

    /** 原始文档内容预览：按评测运行同款读取链路解析文本，超长截断。 */
    public DocPreview previewDocument(CurrentUser user, String id) {
        EvalDataset dataset = requireDataset(user, id);
        try {
            List<RawBlock> blocks = readBlocks(dataset);
            StringBuilder builder = new StringBuilder();
            for (RawBlock block : blocks) {
                if (!block.hasText()) {
                    continue;
                }
                if (builder.length() > 0) {
                    builder.append('\n');
                }
                builder.append(block.text().strip());
            }
            String full = builder.toString();
            boolean truncated = full.length() > PREVIEW_MAX_CHARS;
            return new DocPreview(dataset.getDocName(), truncated ? full.substring(0, PREVIEW_MAX_CHARS) : full,
                    truncated, full.length());
        } catch (IOException | DocumentReadException exception) {
            log.error("eval.preview 读取评测原始文档失败 datasetId={}", id, exception);
            throw new BusinessException(500, "读取原始文档失败");
        }
    }

    /** 读取评测集原始文档字节，供页面原文查看器（wordcraft/pdfcraft）渲染。 */
    public OriginalFile originalFile(CurrentUser user, String id) {
        EvalDataset dataset = requireDataset(user, id);
        String name = dataset.getDocName();
        String contentType = name != null && name.toLowerCase().endsWith(".pdf")
                ? "application/pdf"
                : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        try (var lease = storage.open(dataset.getDocRef(), dataset.getDocSize(), dataset.getDocSha256())) {
            return new OriginalFile(name, contentType, Files.readAllBytes(lease.path()));
        } catch (IOException exception) {
            log.error("eval.original 读取评测原始文档失败 datasetId={}", id, exception);
            throw new BusinessException(500, "读取原始文档失败");
        }
    }

    public void deleteDataset(CurrentUser user, String id) {
        EvalDataset dataset = requireDataset(user, id);
        evalRecords.deleteDataset(id);
        evalRecords.deleteCases(id);
        try {
            storage.delete(dataset.getDocRef());
        } catch (IOException exception) {
            log.warn("eval.dataset.delete 删除评测原始文档失败 datasetId={} ref={}", id, dataset.getDocRef());
        }
    }

    private EvalDataset requireDataset(CurrentUser user, String id) {
        access.requireSystemAdmin(user);
        EvalDataset dataset = evalRecords.findDataset(id);
        if (dataset == null) {
            throw new BusinessException(404, "评测集不存在");
        }
        access.requireBu(user, dataset.getBuId());
        return dataset;
    }

    private void insertCases(String datasetId, List<EvalCaseRow> rows) {
        for (int i = 0; i < rows.size(); i++) {
            EvalCase evalCase = new EvalCase();
            evalCase.setId(Ids.next("EVALC"));
            evalCase.setDatasetId(datasetId);
            evalCase.setSortOrder(i);
            evalCase.setKind(rows.get(i).kind());
            evalCase.setClause(rows.get(i).clause());
            evalCase.setSpec(blankToNull(rows.get(i).spec()));
            evalCase.setLocation(rows.get(i).location());
            evalCase.setExpectedAnswer(normalizeConclusion(rows.get(i).answer()));
            evalCase.setContext(blankToNull(rows.get(i).context()));
            evalCase.setExpectDoc(blankToNull(rows.get(i).expectDoc()));
            evalCase.setExpectAnchor(blankToNull(rows.get(i).expectAnchor()));
            evalRecords.insertCase(evalCase);
        }
    }

    // ---------- 评测运行 ----------

    /**
     * 按运行类型取对应环节的标注：解析取 extraction；结论优先取 answer（带参考依据），
     * 没有则回退到带应答结论的 extraction（兼容旧评测集）。
     */
    private List<EvalCase> loadCasesByRunType(String datasetId, String runType) {
        boolean answer = EvalRun.TYPE_ANSWER.equals(runType);
        List<EvalCase> cases = evalRecords.listCasesByKind(datasetId,
                answer ? EvalCase.KIND_ANSWER : EvalCase.KIND_EXTRACTION);
        if (!cases.isEmpty()) {
            return cases;
        }
        if (!answer) {
            throw new BusinessException(400, "该评测集没有解析用的标注：请上传含「条款原文」列的 Excel");
        }
        List<EvalCase> legacy = evalRecords.listCasesByKind(datasetId, EvalCase.KIND_EXTRACTION).stream()
                .filter(row -> row.getExpectedAnswer() != null)
                .toList();
        if (legacy.isEmpty()) {
            throw new BusinessException(400, "该评测集没有可生成结论的标注：请上传含「应答结论」列的 Excel");
        }
        return legacy;
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    public DefaultConfig defaultConfig() {
        var llm = properties.getLlm();
        return new DefaultConfig(HybridRequirementExtractor.defaultEvalPrompt(), EvalAnswerClient.DEFAULT_PROMPT,
                llm.getModel(), llm.getUrl());
    }

    /** 同步执行一次评测：抽取 → 条款判定 → 应答生成 → 应答判定 → 落库。失败置 run 失败并保留原因。 */
    public EvalRun startRun(CurrentUser user, RunRequest request) {
        EvalDataset dataset = requireDataset(user, request.datasetId());
        String runType = EvalRun.TYPE_ANSWER.equals(request.runType()) ? EvalRun.TYPE_ANSWER : EvalRun.TYPE_PARSE;
        List<EvalCase> cases = loadCasesByRunType(dataset.getId(), runType);
        ParseIntegrationProperties.Llm llm = buildLlm(request);
        EvalRun run = new EvalRun();
        run.setId(Ids.next("EVALR"));
        run.setDatasetId(dataset.getId());
        run.setRunType(runType);
        run.setName(request.name() == null || request.name().isBlank() ? "run-" + run.getId() : request.name().strip());
        String activePrompt = EvalRun.TYPE_ANSWER.equals(runType) ? request.answerPrompt() : request.extractPrompt();
        run.setPrompt(activePrompt == null || activePrompt.isBlank()
                ? (EvalRun.TYPE_ANSWER.equals(runType) ? EvalAnswerClient.DEFAULT_PROMPT
                        : HybridRequirementExtractor.defaultEvalPrompt())
                : activePrompt);
        run.setModel(llm.getModel());
        run.setEndpoint(llm.getUrl());
        run.setStatus(EvalRun.RUNNING);
        run.setCaseCount(cases.size());
        run.setCreatedBy(user.id());
        run.setStartedAt(Instant.now());
        evalRecords.insertRun(run);
        try {
            executeRun(run, dataset, cases, request, llm);
        } catch (Exception exception) {
            log.error("eval.run.failed 评测运行失败 runId={}", run.getId(), exception);
            failRun(run, "评测执行失败：" + exception.getMessage());
        }
        return evalRecords.findRun(run.getId());
    }

    public List<EvalRun> listRuns(CurrentUser user, String datasetId, String runType, int limit) {
        requireDataset(user, datasetId);
        return evalRecords.listRuns(datasetId, runType, Math.min(Math.max(limit, 1), 100));
    }

    public RunView getRun(CurrentUser user, String id) {
        EvalRun run = evalRecords.findRun(id);
        if (run == null) {
            throw new BusinessException(404, "评测运行不存在");
        }
        requireDataset(user, run.getDatasetId());
        return new RunView(run, evalRecords.listResults(id));
    }

    // ---------- 评测执行内部流程 ----------

    private void executeRun(EvalRun run, EvalDataset dataset, List<EvalCase> cases,
            RunRequest request, ParseIntegrationProperties.Llm llm) throws Exception {
        List<RawBlock> blocks = readBlocks(dataset);
        boolean answerRun = EvalRun.TYPE_ANSWER.equals(run.getRunType());
        String extractPrompt = answerRun ? HybridRequirementExtractor.defaultEvalPrompt() : run.getPrompt();
        var extraction = extractor.extractForEval(blocks, extractPrompt, llm);
        List<ExtractedRequirement> requirements = extraction.requirements();
        List<String> texts = extractedTexts(requirements);
        List<Boolean> located = locateExtracted(requirements, blocks);
        long locatedCount = located.stream().filter(Boolean::booleanValue).count();
        run.setLocateRate(located.isEmpty() ? 0 : round((double) locatedCount / located.size()));
        List<EvalResult> results = scoreExtraction(cases, texts, located);
        List<String> issues = new ArrayList<>();
        if (answerRun) {
            Map<String, String> contextByCase = new HashMap<>();
            for (EvalCase evalCase : cases) {
                if (evalCase.getContext() != null && !evalCase.getContext().isBlank()) {
                    contextByCase.put(evalCase.getId(), evalCase.getContext());
                }
            }
            scoreAnswers(run.getPrompt(), llm, results, issues, contextByCase);
        }
        finishRun(run, cases.size(), results, issues);
    }

    private List<RawBlock> readBlocks(EvalDataset dataset) throws IOException, DocumentReadException {
        DocumentBlockReader reader = readers.stream().filter(candidate -> candidate.supports(
                dataset.getDocName(), null)).findFirst()
                .orElseThrow(() -> new BusinessException(400, "暂不支持该文档格式：" + dataset.getDocName()));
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
            texts.add((title + " " + body).strip());
        }
        return texts;
    }

    /**
     * 原文定位：把每个文档 block 的文本归一化，判断每条抽取条款的原文（originalText）
     * 能否作为某个 block 归一化文本的子串找到出处。命中表示条款原文确实来自文档，
     * 未命中意味着模型改写/编造了原文，计入定位率分母但不算定位成功。
     */
    private List<Boolean> locateExtracted(List<ExtractedRequirement> requirements, List<RawBlock> blocks) {
        List<String> docTexts = new ArrayList<>();
        for (RawBlock block : blocks) {
            if (block.hasText()) {
                docTexts.add(MatchTextScorer.canonical(block.text()));
            }
        }
        List<Boolean> located = new ArrayList<>();
        for (ExtractedRequirement requirement : requirements) {
            located.add(locateOne(requirement.originalText(), docTexts));
        }
        return located;
    }

    private boolean locateOne(String originalText, List<String> docTexts) {
        if (originalText == null || originalText.isBlank()) {
            return false;
        }
        String needle = MatchTextScorer.canonical(originalText);
        if (needle.isEmpty()) {
            return false;
        }
        for (String doc : docTexts) {
            if (doc.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 条款判定：每条标注取与全部抽取条款的最佳相似度，≥阈值视为命中（召回口径）；
     * 未被任何标注命中的抽取条款追加为「多抽」附加行（精确口径的分母来源）。
     */
    private List<EvalResult> scoreExtraction(List<EvalCase> cases, List<String> texts, List<Boolean> located) {
        List<EvalResult> results = new ArrayList<>();
        Set<Integer> matched = new HashSet<>();
        for (int i = 0; i < cases.size(); i++) {
            EvalCase evalCase = cases.get(i);
            EvalResult row = baseResult(evalCase, i);
            double best = 0;
            int bestIndex = -1;
            for (int t = 0; t < texts.size(); t++) {
                double similarity = scorer.score(evalCase.getClause(), texts.get(t));
                if (similarity > best) {
                    best = similarity;
                    bestIndex = t;
                }
            }
            row.setExtractedText(bestIndex >= 0 ? texts.get(bestIndex) : null);
            row.setExtractSimilarity(round(best));
            row.setExtractHit(best >= CLAUSE_HIT_THRESHOLD);
            row.setLocateHit(bestIndex >= 0 && located != null && bestIndex < located.size()
                    ? located.get(bestIndex) : null);
            if (row.getExtractHit()) {
                matched.add(bestIndex);
            }
            results.add(row);
        }
        appendExtraRows(results, texts, located, matched);
        return results;
    }

    private void appendExtraRows(List<EvalResult> results, List<String> texts, List<Boolean> located,
            Set<Integer> matched) {
        int extra = 0;
        for (int t = 0; t < texts.size() && extra < MAX_EXTRA_ROWS; t++) {
            if (!matched.contains(t)) {
                appendExtraRow(results, texts.get(t), extra,
                        located != null && t < located.size() ? located.get(t) : null);
                extra++;
            }
        }
    }

    /** 应答判定：对有标准结论且命中标注的条款，让模型直出应答结论并与标准结论直接比对。 */
    private void scoreAnswers(String answerPrompt, ParseIntegrationProperties.Llm llm,
            List<EvalResult> results, List<String> issues, Map<String, String> contextByCase) {
        List<EvalAnswerClient.AnswerInput> inputs = new ArrayList<>();
        Map<Integer, EvalResult> byIndex = new HashMap<>();
        for (EvalResult row : results) {
            if (row.getCaseId() != null && Boolean.TRUE.equals(row.getExtractHit())
                    && row.getExpectedAnswer() != null) {
                byIndex.put(inputs.size(), row);
                inputs.add(new EvalAnswerClient.AnswerInput(inputs.size(), row.getClause(),
                        contextByCase.get(row.getCaseId())));
            }
        }
        if (inputs.isEmpty()) {
            return;
        }
        List<EvalAnswerClient.AnswerItem> answers = answerClient.generate(llm, answerPrompt, inputs, issues);
        Map<Integer, EvalAnswerClient.AnswerItem> generated = new HashMap<>();
        for (EvalAnswerClient.AnswerItem item : answers) {
            if (item.index() >= 0 && item.conclusion() != null && !item.conclusion().isBlank()) {
                generated.put(item.index(), item);
            }
        }
        for (Map.Entry<Integer, EvalResult> entry : byIndex.entrySet()) {
            EvalResult row = entry.getValue();
            EvalAnswerClient.AnswerItem item = generated.get(entry.getKey());
            String conclusion = item == null ? null : normalizeConclusion(item.conclusion());
            row.setConclusion(conclusion);
            row.setActualAnswer(item == null ? null : item.answer());
            row.setAnswerHit(conclusion != null && conclusion.equals(row.getExpectedAnswer()));
        }
    }

    private void finishRun(EvalRun run, int caseCount, List<EvalResult> results, List<String> issues) {
        long hits = results.stream().filter(row -> row.getCaseId() != null
                && Boolean.TRUE.equals(row.getExtractHit())).count();
        long extractedTotal = results.stream().filter(row -> row.getCaseId() != null
                && Boolean.TRUE.equals(row.getExtractHit())).count()
                + results.stream().filter(row -> row.getCaseId() == null).count();
        long comparable = results.stream().filter(row -> row.getCaseId() != null
                && row.getExpectedAnswer() != null && row.getConclusion() != null).count();
        long answerHits = results.stream().filter(row -> Boolean.TRUE.equals(row.getAnswerHit())).count();
        run.setStatus(EvalRun.COMPLETED);
        run.setExtractRecall(caseCount == 0 ? 0 : round((double) hits / caseCount));
        run.setExtractPrecision(extractedTotal == 0 ? 0 : round((double) hits / extractedTotal));
        run.setAnswerAccuracy(comparable == 0 ? null : round((double) answerHits / comparable));
        run.setHitCount((int) hits);
        run.setAnswerHitCount((int) answerHits);
        run.setMessage(issues.isEmpty() ? "评测完成" : "评测完成，" + issues.size() + " 项提示：" + String.join("；", issues));
        run.setFinishedAt(Instant.now());
        evalRecords.updateRun(run);
        for (EvalResult row : results) {
            row.setRunId(run.getId());
            evalRecords.insertResult(row);
        }
    }

    private void failRun(EvalRun run, String message) {
        run.setStatus(EvalRun.FAILED);
        run.setMessage(message == null ? "评测执行失败"
                : message.substring(0, Math.min(message.length(), 1900)));
        run.setFinishedAt(Instant.now());
        evalRecords.updateRun(run);
    }

    // ---------- 辅助 ----------

    private ParseIntegrationProperties.Llm buildLlm(RunRequest request) {
        var llm = new ParseIntegrationProperties.Llm();
        llm.setModel(required(request.model(), "请填写模型名"));
        llm.setUrl(required(request.endpoint(), "请填写完整 Chat Completions 端点 URL"));
        llm.setApiKey(request.apiKey() == null ? "" : request.apiKey());
        if (request.timeoutSeconds() != null && request.timeoutSeconds() > 0) {
            llm.setTimeout(Duration.ofSeconds(request.timeoutSeconds()));
        }
        return llm;
    }

    private EvalResult baseResult(EvalCase evalCase, int sortOrder) {
        EvalResult row = new EvalResult();
        row.setId(Ids.next("EVALRES"));
        row.setCaseId(evalCase.getId());
        row.setSortOrder(sortOrder);
        row.setClause(evalCase.getClause());
        row.setLocation(evalCase.getLocation());
        row.setExpectedAnswer(evalCase.getExpectedAnswer());
        row.setDetailJson("{\"remark\":" + jsonQuote(evalCase.getLocation()) + "}");
        return row;
    }

    private void appendExtraRow(List<EvalResult> results, String text, int offset, Boolean locateHit) {
        EvalResult row = new EvalResult();
        row.setId(Ids.next("EVALRES"));
        row.setSortOrder(EXTRA_ROW_BASE + offset);
        row.setExtractedText(text);
        row.setExtractSimilarity(0.0);
        row.setExtractHit(false);
        row.setLocateHit(locateHit);
        row.setAnswerHit(false);
        results.add(row);
    }

    /**
     * 生成某一环节的标注模板：extraction（解析）、e2e（端到端）、answer（生成结论）、recall（召回）。
     * 一份 Excel 只对应一个环节，列结构互不混杂。解析与端到端列相同但各自独立出模板。
     */
    public TemplateFile templateWorkbook(CurrentUser user, String kind) {
        access.requireSystemAdmin(user);
        String normalized = normalizeKind(kind);
        String type = normalized == null ? EvalCase.KIND_EXTRACTION : normalized;
        try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet(templateSheetName(type));
            writeTemplateHeader(sheet, type);
            writeTemplateExamples(sheet, type);
            writeTemplateGuide(workbook.createSheet("填写说明"), type);
            workbook.write(out);
            return new TemplateFile(templateFilename(type), out.toByteArray());
        } catch (IOException exception) {
            log.error("eval.template 生成标注模板失败", exception);
            throw new BusinessException(500, "生成标注模板失败");
        }
    }

    private String templateSheetName(String kind) {
        return switch (kind) {
            case EvalCase.KIND_RECALL -> "召回标注";
            case EvalCase.KIND_ANSWER -> "结论标注";
            case EvalCase.KIND_E2E -> "端到端标注";
            default -> "解析标注";
        };
    }

    private String templateFilename(String kind) {
        return switch (kind) {
            case EvalCase.KIND_RECALL -> "评测标注模板-召回.xlsx";
            case EvalCase.KIND_ANSWER -> "评测标注模板-生成结论.xlsx";
            case EvalCase.KIND_E2E -> "评测标注模板-端到端.xlsx";
            default -> "评测标注模板-解析.xlsx";
        };
    }

    private void writeTemplateHeader(Sheet sheet, String kind) {
        List<String> header = switch (kind) {
            case EvalCase.KIND_RECALL -> List.of("查询", "期望文档", "期望段落", "备注");
            case EvalCase.KIND_ANSWER -> List.of("条款原文", "参考依据", "应答结论");
            case EvalCase.KIND_EXTRACTION -> List.of("条款原文", "规格", "应答结论", "备注");
            default -> List.of("条款原文", "应答结论", "备注");
        };
        Row row = sheet.createRow(0);
        for (int i = 0; i < header.size(); i++) {
            row.createCell(i).setCellValue(header.get(i));
            sheet.setColumnWidth(i, i == 0 ? 14000 : 8000);
        }
    }

    private void writeTemplateExamples(Sheet sheet, String kind) {
        switch (kind) {
            case EvalCase.KIND_RECALL -> {
                writeExampleRow(sheet, 1, "切割机承重能不能到五公斤", "演示RFQ_精密切割设备.docx",
                        "设备额定切割负载应不低于 5 kg", "客户口吻的改写问法，示例行请替换");
                writeExampleRow(sheet, 2, "你们主轴最高转速多少", "演示RFQ_精密切割设备.docx",
                        "主轴转速范围应覆盖 8000 rpm 至 24000 rpm", "客户口吻的改写问法，示例行请替换");
            }
            case EvalCase.KIND_ANSWER -> {
                writeExampleRow(sheet, 1, "设备额定负载应不低于 5 kg，并能在连续 8 小时工况下稳定运行。",
                        "[{\"source\":\"机型能力库\",\"content\":\"本机型额定负载 8 kg，连续工况 12 小时验证通过。\"}]",
                        "满足");
                writeExampleRow(sheet, 2, "切割精度应满足 ±0.02 mm，重复定位精度 ±0.01 mm。",
                        "[{\"source\":\"标准回复\",\"content\":\"标准精度 ±0.03 mm，需选配高精度组件才能达到 ±0.02 mm。\"}]",
                        "有条件满足");
            }
            case EvalCase.KIND_EXTRACTION -> {
                writeExampleRow(sheet, 1, "设备额定负载应不低于 5 kg，并能在连续 8 小时工况下稳定运行。",
                        "额定负载 ≥ 5 kg；连续工况 8 h", "满足", "示例行，上传前请删除或替换为真实条款");
                writeExampleRow(sheet, 2, "主轴转速范围应覆盖 8000 rpm 至 24000 rpm，且支持无级调速。",
                        "转速 8000–24000 rpm；无级调速", "有条件满足", "示例行，上传前请删除或替换为真实条款");
            }
            default -> {
                writeExampleRow(sheet, 1, "设备额定负载应不低于 5 kg，并能在连续 8 小时工况下稳定运行。",
                        "满足", "示例行，上传前请删除或替换为真实条款");
                writeExampleRow(sheet, 2, "主轴转速范围应覆盖 8000 rpm 至 24000 rpm，且支持无级调速。",
                        "有条件满足", "示例行，上传前请删除或替换为真实条款");
            }
        }
    }

    private void writeExampleRow(Sheet sheet, int rowIndex, String... values) {
        Row row = sheet.createRow(rowIndex);
        for (int i = 0; i < values.length; i++) {
            row.createCell(i).setCellValue(values[i]);
        }
    }

    private void writeTemplateGuide(Sheet sheet, String kind) {
        sheet.setColumnWidth(0, 5000);
        sheet.setColumnWidth(1, 18000);
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"本模板用于", templatePurpose(kind)});
        rows.add(new String[]{"列名", "填写说明"});
        rows.addAll(templateColumnGuides(kind));
        if (!EvalCase.KIND_RECALL.equals(kind)) {
            rows.add(new String[]{"", ""});
            rows.add(new String[]{"应答结论取值", "说明"});
            rows.add(new String[]{"满足", "客户要求可完全满足"});
            rows.add(new String[]{"有条件满足", "可满足但附带条件或需确认项"});
            rows.add(new String[]{"不满足", "无法满足客户要求"});
            rows.add(new String[]{"不适用", "该条款与本设备无关"});
            rows.add(new String[]{"待确认", "信息不足，暂无法判断"});
        }
        rows.add(new String[]{"", ""});
        rows.add(new String[]{"一份 Excel 对应一个环节",
            "解析、端到端、生成结论、召回各用一份独立 Excel；上传时逐份指定归属，不要混用"});
        rows.add(new String[]{"其他说明",
            "只用第一个工作表；第一行是表头，从第二行起逐行填写；首列（条款原文 / 查询）为空的行会被忽略"});
        for (int i = 0; i < rows.size(); i++) {
            Row row = sheet.createRow(i);
            row.createCell(0).setCellValue(rows.get(i)[0]);
            row.createCell(1).setCellValue(rows.get(i)[1]);
        }
    }

    private String templatePurpose(String kind) {
        return switch (kind) {
            case EvalCase.KIND_RECALL -> "召回评测：检验知识库检索，看一条改写问法能否命中正确的文档与段落";
            case EvalCase.KIND_ANSWER -> "生成结论评测：检验给定依据下模型能否判对结论";
            case EvalCase.KIND_E2E -> "端到端评测：检验真实抽取 + 生产知识库比对的全链路验收";
            default -> "解析评测：检验条款抽取的召回率与精确率";
        };
    }

    private List<String[]> templateColumnGuides(String kind) {
        return switch (kind) {
            case EvalCase.KIND_RECALL -> List.of(
                new String[]{"查询", "客户口吻的改写问法，不要照抄文档原文（照抄会让相似度虚高）"},
                new String[]{"期望文档", "这条问法应当命中的文档文件名"},
                new String[]{"期望段落", "应当命中的段落原文，命中按它与候选的相似度判定"},
                new String[]{"备注", "可选，仅展示不参与打分"});
            case EvalCase.KIND_ANSWER -> List.of(
                new String[]{"条款原文", "从 RFQ 文档逐条抄录的条款原文，一行一条"},
                new String[]{"参考依据", "JSON 数组字符串，每条含 source/content 等字段；原样注入模型 prompt 作为判断依据。例：[{\"source\":\"机型能力库\",\"content\":\"额定负载 8 kg\"}]；留空则退化为无依据判断"},
                new String[]{"应答结论", "从 5 个值中选一个；模型结论与本列直接比对，算应答一致率"});
            case EvalCase.KIND_E2E -> List.of(
                new String[]{"条款原文", "从 RFQ 文档逐条抄录的条款原文，一行一条；真实抽取结果与本列比对"},
                new String[]{"应答结论", "从 5 个值中选一个；端到端评测用它做最终验收结论"},
                new String[]{"备注", "可选，条款位置或补充说明，仅展示不参与打分"});
            case EvalCase.KIND_EXTRACTION -> List.of(
                new String[]{"条款原文", "从 RFQ 文档逐条抄录的条款原文，一行一条；模型抽取结果与本列比对，算召回率与精确率"},
                new String[]{"规格", "这条条款的标准规格/关键事实（数值、单位、比较符、否定、主体），供后续字段级判定使用；当前不参与打分，仅随标注保存并展示"},
                new String[]{"应答结论", "可选；解析评测只看条款原文，不看这一列（端到端评测请上传「端到端」标注）"},
                new String[]{"备注", "可选，条款位置或补充说明，仅展示不参与打分"});
            default -> List.of(
                new String[]{"条款原文", "从 RFQ 文档逐条抄录的条款原文，一行一条；模型抽取结果与本列比对，算召回率与精确率"},
                new String[]{"应答结论", "可选；解析评测只看条款原文，不看这一列（端到端评测请上传「端到端」标注）"},
                new String[]{"备注", "可选，条款位置或补充说明，仅展示不参与打分"});
        };
    }

    /** 把上传时声明的环节值归一化；auto/空表示交给表头自动识别。 */
    private String normalizeKind(String raw) {
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.strip())) {
            return null;
        }
        String text = raw.strip().toLowerCase();
        if (text.contains("recall") || text.contains("召回")) {
            return EvalCase.KIND_RECALL;
        }
        if (text.contains("answer") || text.contains("结论")) {
            return EvalCase.KIND_ANSWER;
        }
        if (text.contains("e2e") || text.contains("端到端")) {
            return EvalCase.KIND_E2E;
        }
        if (text.contains("extraction") || text.contains("parse") || text.contains("解析")) {
            return EvalCase.KIND_EXTRACTION;
        }
        return null;
    }

    /** 按声明的环节校验必需列，缺列直接报错，避免静默跳过造成"看似没跑"。 */
    private void requireColumns(String kind, String fileName, int clauseCol, int answerCol, int queryCol,
            int expectDocCol, int expectAnchorCol) {
        String name = fileName == null || fileName.isBlank() ? "这份 Excel" : fileName;
        switch (kind) {
            case EvalCase.KIND_RECALL -> {
                if (queryCol < 0) {
                    throw new BusinessException(400, name + " 指定为召回标注，但表头缺少「查询」列");
                }
                if (expectDocCol < 0 && expectAnchorCol < 0) {
                    log.warn("eval.excel.parse 召回标注缺少期望文档/期望段落，命中只能按同集文档块判断 file={}", fileName);
                }
            }
            case EvalCase.KIND_ANSWER -> {
                if (clauseCol < 0) {
                    throw new BusinessException(400, name + " 指定为生成结论标注，但表头缺少「条款原文」列");
                }
                if (answerCol < 0) {
                    throw new BusinessException(400, name + " 指定为生成结论标注，但表头缺少「应答结论」列");
                }
            }
            default -> {
                if (clauseCol < 0) {
                    String stage = EvalCase.KIND_E2E.equals(kind) ? "端到端" : "解析";
                    throw new BusinessException(400, name + " 指定为" + stage + "标注，但表头缺少「条款原文」列");
                }
            }
        }
    }

    /** 解析一份标注 Excel；declaredKind 为上传时指定的环节，为空则按表头自动识别。 */
    private List<EvalCaseRow> parseExcel(MultipartFile excel, String declaredKind) {
        if (excel == null || excel.isEmpty()) {
            throw new BusinessException(400, "请上传标注 Excel");
        }
        try (var input = excel.getInputStream(); var workbook = new XSSFWorkbook(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            DataFormatter formatter = new DataFormatter();
            Row header = sheet.getRow(sheet.getFirstRowNum());
            int clauseCol = -1;
            int specCol = -1;
            int locationCol = -1;
            int answerCol = -1;
            int contextCol = -1;
            int queryCol = -1;
            int expectDocCol = -1;
            int expectAnchorCol = -1;
            for (Cell cell : header) {
                String text = formatter.formatCellValue(cell).strip();
                if (text.isEmpty()) {
                    continue;
                }
                if (text.contains(EXPECT_DOC_HEADER) || text.contains(EXPECT_DOC_ALTERNATE)) {
                    expectDocCol = cell.getColumnIndex();
                } else if (text.contains(EXPECT_ANCHOR_HEADER) || text.contains(EXPECT_ANCHOR_ALTERNATE)) {
                    expectAnchorCol = cell.getColumnIndex();
                } else if (text.contains(QUERY_HEADER) || text.contains(QUERY_ALTERNATE)) {
                    queryCol = cell.getColumnIndex();
                } else if (text.contains(CONTEXT_HEADER)) {
                    contextCol = cell.getColumnIndex();
                } else if (text.contains(CLAUSE_HEADER)) {
                    clauseCol = cell.getColumnIndex();
                } else if (text.contains(SPEC_HEADER)) {
                    specCol = cell.getColumnIndex();
                } else if (text.contains(REMARK_HEADER) || text.contains(LOCATION_HEADER)) {
                    locationCol = cell.getColumnIndex();
                } else if (text.contains(ANSWER_HEADER)) {
                    answerCol = cell.getColumnIndex();
                }
            }
            if (queryCol < 0 && clauseCol < 0) {
                throw new BusinessException(400, "Excel 表头缺少「条款原文」或「查询」列");
            }
            String kind = normalizeKind(declaredKind);
            if (kind == null) {
                kind = expectDocCol >= 0 || expectAnchorCol >= 0 || queryCol >= 0
                        ? EvalCase.KIND_RECALL
                        : (contextCol >= 0 ? EvalCase.KIND_ANSWER : EvalCase.KIND_EXTRACTION);
            }
            requireColumns(kind, excel.getOriginalFilename(), clauseCol, answerCol, queryCol,
                    expectDocCol, expectAnchorCol);
            List<EvalCaseRow> rows = new ArrayList<>();
            for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) {
                    continue;
                }
                String text = read(row, formatter, queryCol >= 0 ? queryCol : clauseCol);
                if (text.isEmpty()) {
                    continue;
                }
                rows.add(new EvalCaseRow(kind, text, read(row, formatter, specCol),
                        read(row, formatter, locationCol), read(row, formatter, answerCol),
                        read(row, formatter, contextCol), read(row, formatter, expectDocCol),
                        read(row, formatter, expectAnchorCol)));
            }
            if (rows.isEmpty()) {
                throw new BusinessException(400, "Excel 中没有有效的标注行");
            }
            return rows;
        } catch (IOException exception) {
            log.error("eval.excel.parse 解析标注 Excel 失败", exception);
            throw new BusinessException(400, "标注 Excel 解析失败，请确认是 .xlsx 文件");
        }
    }

    private String read(Row row, DataFormatter formatter, int column) {
        return column < 0 ? "" : formatter.formatCellValue(row.getCell(column)).strip();
    }

    /**
     * 应答结论标准化：把「满足 / Comply / 符合 / 不满足 / 有条件满足 / 待确认 / 不适用」等写法
     * 归一到 5 个标准取值，便于按枚举直接比对；无法识别时返回 null（该条款不参与应答比对）。
     */
    private String normalizeConclusion(String value) {
        if (value == null) {
            return null;
        }
        String text = value.strip().replaceAll("\\s+", "");
        if (text.isEmpty()) {
            return null;
        }
        if (text.contains("不适用") || text.equalsIgnoreCase("N/A") || text.equalsIgnoreCase("NA")) {
            return "不适用";
        }
        if (text.contains("有条件") || text.contains("部分满足") || text.contains("部分符合")) {
            return "有条件满足";
        }
        if (text.contains("不满足") || text.contains("不符合") || text.toLowerCase().contains("notcomply")) {
            return "不满足";
        }
        if (text.contains("待确认") || text.contains("待定") || text.contains("未确认")) {
            return "待确认";
        }
        if (text.contains("满足") || text.contains("符合") || text.equalsIgnoreCase("Comply")) {
            return "满足";
        }
        return null;
    }

    private String required(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(400, message);
        }
        return value.strip();
    }

    private String extensionOf(String docName) {
        String lower = docName == null ? "" : docName.toLowerCase();
        if (lower.endsWith(".pdf")) {
            return ".pdf";
        }
        if (lower.endsWith(".docx")) {
            return ".docx";
        }
        throw new BusinessException(400, "原始文档仅支持 .docx 或 .pdf");
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static String jsonQuote(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
