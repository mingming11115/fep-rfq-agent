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
    private static final String REMARK_HEADER = "备注";
    private static final String LOCATION_HEADER = "位置";
    private static final String ANSWER_HEADER = "应答";
    /** 应答结论标准取值：标准化后按此集合直接比对，判定一致。 */
    private static final Set<String> CONCLUSIONS = Set.of("满足", "有条件满足", "不满足", "不适用", "待确认");
    /** 模板下载文件名。 */
    private static final String TEMPLATE_FILE = "RFQ评测标注模板.xlsx";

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
    public record RunRequest(String datasetId, String name, String extractPrompt, String answerPrompt,
            String model, String endpoint, String apiKey, Integer timeoutSeconds) {}
    /** 评测页预填配置：默认 prompt 与当前系统模型配置。 */
    public record DefaultConfig(String extractPrompt, String answerPrompt, String model, String endpoint) {}
    /** 原始文档内容预览：解析出的文本拼接，供页面核对评测输入。 */
    public record DocPreview(String docName, String preview, boolean truncated, int totalChars) {}
    /** 原始文档下载：文件名、MIME 类型与字节，供页面原文查看器渲染。 */
    public record OriginalFile(String name, String contentType, byte[] bytes) {}
    /** 标注模板下载：文件名与 xlsx 字节。 */
    public record TemplateFile(String name, byte[] bytes) {}
    /** 标准 Excel 解析出的一行标注：条款原文、备注、应答结论。 */
    private record EvalCaseRow(String clause, String location, String answer) {}

    // ---------- 评测集管理 ----------

    public DatasetView createDataset(CurrentUser user, String name, String buId, String projectId,
            MultipartFile document, MultipartFile excel) {
        access.requireSystemAdmin(user);
        access.requireBu(user, buId);
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "请填写评测集名称");
        }
        List<EvalCaseRow> rows = parseExcel(excel);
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
            evalCase.setClause(rows.get(i).clause());
            evalCase.setLocation(rows.get(i).location());
            evalCase.setExpectedAnswer(normalizeConclusion(rows.get(i).answer()));
            evalRecords.insertCase(evalCase);
        }
    }

    // ---------- 评测运行 ----------

    public DefaultConfig defaultConfig() {
        var llm = properties.getLlm();
        return new DefaultConfig(HybridRequirementExtractor.defaultEvalPrompt(), EvalAnswerClient.DEFAULT_PROMPT,
                llm.getModel(), llm.getUrl());
    }

    /** 同步执行一次评测：抽取 → 条款判定 → 应答生成 → 应答判定 → 落库。失败置 run 失败并保留原因。 */
    public EvalRun startRun(CurrentUser user, RunRequest request) {
        EvalDataset dataset = requireDataset(user, request.datasetId());
        List<EvalCase> cases = evalRecords.listCases(dataset.getId());
        if (cases.isEmpty()) {
            throw new BusinessException(400, "评测集没有标注用例");
        }
        ParseIntegrationProperties.Llm llm = buildLlm(request);
        EvalRun run = new EvalRun();
        run.setId(Ids.next("EVALR"));
        run.setDatasetId(dataset.getId());
        run.setName(request.name() == null || request.name().isBlank() ? "run-" + run.getId() : request.name().strip());
        run.setPrompt(request.extractPrompt() == null || request.extractPrompt().isBlank()
                ? HybridRequirementExtractor.defaultEvalPrompt() : request.extractPrompt());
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

    public List<EvalRun> listRuns(CurrentUser user, String datasetId, int limit) {
        requireDataset(user, datasetId);
        return evalRecords.listRuns(datasetId, Math.min(Math.max(limit, 1), 100));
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
        var extraction = extractor.extractForEval(blocks, run.getPrompt(), llm);
        List<String> texts = extractedTexts(extraction.requirements());
        List<EvalResult> results = scoreExtraction(cases, texts);
        List<String> issues = new ArrayList<>();
        scoreAnswers(request.answerPrompt(), llm, results, issues);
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
     * 条款判定：每条标注取与全部抽取条款的最佳相似度，≥阈值视为命中（召回口径）；
     * 未被任何标注命中的抽取条款追加为「多抽」附加行（精确口径的分母来源）。
     */
    private List<EvalResult> scoreExtraction(List<EvalCase> cases, List<String> texts) {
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
            if (row.getExtractHit()) {
                matched.add(bestIndex);
            }
            results.add(row);
        }
        appendExtraRows(results, texts, matched);
        return results;
    }

    private void appendExtraRows(List<EvalResult> results, List<String> texts, Set<Integer> matched) {
        int extra = 0;
        for (int t = 0; t < texts.size() && extra < MAX_EXTRA_ROWS; t++) {
            if (!matched.contains(t)) {
                appendExtraRow(results, texts.get(t), extra);
                extra++;
            }
        }
    }

    /** 应答判定：对有标准结论且命中标注的条款，让模型直出应答结论并与标准结论直接比对。 */
    private void scoreAnswers(String answerPrompt, ParseIntegrationProperties.Llm llm,
            List<EvalResult> results, List<String> issues) {
        List<EvalAnswerClient.AnswerInput> inputs = new ArrayList<>();
        Map<Integer, EvalResult> byIndex = new HashMap<>();
        for (EvalResult row : results) {
            if (row.getCaseId() != null && Boolean.TRUE.equals(row.getExtractHit())
                    && row.getExpectedAnswer() != null) {
                byIndex.put(inputs.size(), row);
                inputs.add(new EvalAnswerClient.AnswerInput(inputs.size(), row.getClause()));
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
        results.forEach(evalRecords::insertResult);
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

    private void appendExtraRow(List<EvalResult> results, String text, int offset) {
        EvalResult row = new EvalResult();
        row.setId(Ids.next("EVALRES"));
        row.setSortOrder(EXTRA_ROW_BASE + offset);
        row.setExtractedText(text);
        row.setExtractSimilarity(0.0);
        row.setExtractHit(false);
        row.setAnswerHit(false);
        results.add(row);
    }

    /**
     * 生成标准答案模板：主 sheet 三列（条款原文/应答结论/备注）+ 示例行；
     * 第二个 sheet 说明应答结论的 5 个标准取值与填写规范。
     */
    public TemplateFile templateWorkbook(CurrentUser user) {
        access.requireSystemAdmin(user);
        try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("标准答案");
            writeTemplateHeader(sheet);
            writeTemplateExamples(sheet);
            writeTemplateGuide(workbook.createSheet("填写说明"));
            workbook.write(out);
            return new TemplateFile(TEMPLATE_FILE, out.toByteArray());
        } catch (IOException exception) {
            log.error("eval.template 生成标注模板失败", exception);
            throw new BusinessException(500, "生成标注模板失败");
        }
    }

    private void writeTemplateHeader(Sheet sheet) {
        Row header = sheet.createRow(0);
        header.createCell(0).setCellValue("条款原文");
        header.createCell(1).setCellValue("应答结论");
        header.createCell(2).setCellValue("备注");
        sheet.setColumnWidth(0, 14000);
        sheet.setColumnWidth(1, 5000);
        sheet.setColumnWidth(2, 8000);
    }

    private void writeTemplateExamples(Sheet sheet) {
        Row demo = sheet.createRow(1);
        demo.createCell(0).setCellValue("设备额定负载应不低于 5 kg，并能在连续 8 小时工况下稳定运行。");
        demo.createCell(1).setCellValue("满足");
        demo.createCell(2).setCellValue("示例行，上传前请删除或替换为真实条款");
        Row demo2 = sheet.createRow(2);
        demo2.createCell(0).setCellValue("主轴转速范围应覆盖 8000 rpm 至 24000 rpm，且支持无级调速。");
        demo2.createCell(1).setCellValue("有条件满足");
        demo2.createCell(2).setCellValue("示例行，上传前请删除或替换为真实条款");
    }

    private void writeTemplateGuide(Sheet sheet) {
        sheet.setColumnWidth(0, 5000);
        sheet.setColumnWidth(1, 16000);
        String[][] rows = {
            {"列名", "填写说明"},
            {"条款原文", "从 RFQ 文档逐条抄录的条款原文，一行一条；模型抽取结果与本列比对，算召回率/精确率"},
            {"应答结论", "从 5 个值中选一个：满足 / 有条件满足 / 不满足 / 不适用 / 待确认；模型结论与本列直接比对，算应答一致率"},
            {"备注", "可选，条款位置或补充说明，仅展示不参与打分"},
            {"", ""},
            {"应答结论取值", "说明"},
            {"满足", "客户要求可完全满足"},
            {"有条件满足", "可满足但附带条件或需确认项"},
            {"不满足", "无法满足客户要求"},
            {"不适用", "该条款与本设备无关"},
            {"待确认", "信息不足，暂无法判断"},
            {"", ""},
            {"其他说明", "只用第一个工作表的前三列；第一行是表头，从第二行起逐行填写；条款原文为空的行会被忽略"}
        };
        for (int i = 0; i < rows.length; i++) {
            Row row = sheet.createRow(i);
            row.createCell(0).setCellValue(rows[i][0]);
            row.createCell(1).setCellValue(rows[i][1]);
        }
    }

    private List<EvalCaseRow> parseExcel(MultipartFile excel) {
        if (excel == null || excel.isEmpty()) {
            throw new BusinessException(400, "请上传标准答案 Excel");
        }
        try (var input = excel.getInputStream(); var workbook = new XSSFWorkbook(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            DataFormatter formatter = new DataFormatter();
            Row header = sheet.getRow(sheet.getFirstRowNum());
            int clauseCol = -1;
            int locationCol = -1;
            int answerCol = -1;
            for (Cell cell : header) {
                String text = formatter.formatCellValue(cell).strip();
                if (text.contains(CLAUSE_HEADER)) { clauseCol = cell.getColumnIndex(); }
                else if (text.contains(REMARK_HEADER) || text.contains(LOCATION_HEADER)) { locationCol = cell.getColumnIndex(); }
                else if (text.contains(ANSWER_HEADER)) { answerCol = cell.getColumnIndex(); }
            }
            if (clauseCol < 0) {
                throw new BusinessException(400, "Excel 表头缺少「条款原文」列");
            }
            return readExcelRows(sheet, formatter, clauseCol, locationCol, answerCol);
        } catch (IOException exception) {
            log.error("eval.excel.parse 解析标准 Excel 失败", exception);
            throw new BusinessException(400, "标准 Excel 解析失败，请确认是 .xlsx 文件");
        }
    }

    private List<EvalCaseRow> readExcelRows(Sheet sheet, DataFormatter formatter, int clauseCol,
            int locationCol, int answerCol) {
        List<EvalCaseRow> rows = new ArrayList<>();
        for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null) {
                continue;
            }
            String clause = formatter.formatCellValue(row.getCell(clauseCol)).strip();
            if (clause.isEmpty()) {
                continue;
            }
            String location = locationCol < 0 ? "" : formatter.formatCellValue(row.getCell(locationCol)).strip();
            String answer = answerCol < 0 ? "" : formatter.formatCellValue(row.getCell(answerCol)).strip();
            rows.add(new EvalCaseRow(clause, location, answer));
        }
        if (rows.isEmpty()) {
            throw new BusinessException(400, "Excel 中没有有效的标注条款行");
        }
        return rows;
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
