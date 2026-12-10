package com.naura.rfq.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.common.id.Ids;
import com.naura.rfq.integration.parse.DocumentBlockReader;
import com.naura.rfq.integration.parse.DocumentReadException;
import com.naura.rfq.mapper.EvalMapper;
import com.naura.rfq.model.entity.EvalCase;
import com.naura.rfq.model.entity.EvalDataset;
import com.naura.rfq.model.entity.EvalRecallResult;
import com.naura.rfq.model.entity.EvalRecallRun;
import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.security.AccessGuard;
import com.naura.rfq.security.CurrentUser;
import com.naura.rfq.storage.DocumentStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 召回评测：以全部评测集上传的文档为召回库，逐条标注检索 Top N 候选，
 * 判定是否召回到正确文档的对应条目。纯本地文本相似度，不调用模型、不写生产数据。
 */
@Service
@Slf4j
public class EvalRecallService {

    /** 候选相似度达到该阈值且来自正确评测集文档，才视为命中。 */
    private static final double HIT_THRESHOLD = 0.70;
    /** 页面可配置的 Top N 上限。 */
    private static final int MAX_TOP_N = 20;

    /** 一次召回评测请求：名称与 Top N。 */
    public record RecallRequest(String name, Integer topN) {}
    /** 召回评测视图：运行汇总与逐条结果。 */
    public record RecallView(EvalRecallRun run, List<EvalRecallResult> results) {}
    /** 召回候选：来源评测集/文档、文本与相似度。 */
    private record Candidate(String datasetId, String docName, String text, double similarity) {}

    @Autowired
    private EvalMapper evalRecords;
    @Autowired
    private DocumentStorage storage;
    @Autowired
    private List<DocumentBlockReader> readers;
    @Autowired
    private AccessGuard access;
    @Autowired
    private ObjectMapper json;

    /** 运行一次召回评测：构建召回语料 → 逐条检索排序 → 判定命中 → 落库。 */
    public EvalRecallRun runRecall(CurrentUser user, RecallRequest request) {
        access.requireSystemAdmin(user);
        int topN = request.topN() == null ? 5 : Math.max(1, Math.min(request.topN(), MAX_TOP_N));
        List<EvalDataset> datasets = evalRecords.listDatasets(null, true);
        List<EvalCase> recallCases = evalRecords.listAllCasesByKind(EvalCase.KIND_RECALL);
        boolean recallMode = !recallCases.isEmpty();
        List<EvalCase> cases = recallMode ? recallCases : collectCases(datasets);
        EvalRecallRun run = newRun(user, request, topN, cases.size(), datasets.size());
        try {
            if (cases.isEmpty()) {
                throw new BusinessException(400, "评测集中没有标注用例");
            }
            executeRun(run, cases, buildCorpus(datasets), topN, recallMode);
        } catch (Exception exception) {
            log.error("eval.recall.failed 召回评测失败 runId={}", run.getId(), exception);
            failRun(run, "召回评测失败：" + exception.getMessage());
        }
        return evalRecords.findRecallRun(run.getId());
    }

    public List<EvalRecallRun> listRuns(CurrentUser user, int limit) {
        access.requireSystemAdmin(user);
        return evalRecords.listRecallRuns(Math.min(Math.max(limit, 1), 100));
    }

    public RecallView getRun(CurrentUser user, String id) {
        access.requireSystemAdmin(user);
        EvalRecallRun run = evalRecords.findRecallRun(id);
        if (run == null) {
            throw new BusinessException(404, "召回评测运行不存在");
        }
        return new RecallView(run, evalRecords.listRecallResults(id));
    }

    /** 汇总全部评测集的标注用例。 */
    private List<EvalCase> collectCases(List<EvalDataset> datasets) {
        List<EvalCase> cases = new ArrayList<>();
        for (EvalDataset dataset : datasets) {
            cases.addAll(evalRecords.listCases(dataset.getId()));
        }
        return cases;
    }

    /** 构建召回语料：每个评测集文档切成有文本的块，每块作为一条候选并带来源。 */
    private List<Candidate> buildCorpus(List<EvalDataset> datasets) {
        List<Candidate> corpus = new ArrayList<>();
        for (EvalDataset dataset : datasets) {
            try {
                for (RawBlock block : readBlocks(dataset)) {
                    if (block.hasText()) {
                        corpus.add(new Candidate(dataset.getId(), dataset.getDocName(),
                                block.text().strip(), 0));
                    }
                }
            } catch (IOException | DocumentReadException exception) {
                log.warn("eval.recall.corpus 跳过无法解析的文档 datasetId={} doc={}",
                        dataset.getId(), dataset.getDocName());
            }
        }
        return corpus;
    }

    private List<RawBlock> readBlocks(EvalDataset dataset) throws IOException, DocumentReadException {
        DocumentBlockReader reader = readers.stream()
                .filter(candidate -> candidate.supports(dataset.getDocName(), null))
                .findFirst().orElseThrow(() -> new BusinessException(400, "不支持的文档格式：" + dataset.getDocName()));
        try (var lease = storage.open(dataset.getDocRef(), dataset.getDocSize(), dataset.getDocSha256())) {
            return reader.read(lease.path());
        }
    }

    /** 逐条检索：对每条标注排序取 Top N，判定命中并落库，最后汇总指标。 */
    private void executeRun(EvalRecallRun run, List<EvalCase> cases, List<Candidate> corpus, int topN,
            boolean recallMode) {
        Map<String, EvalDataset> datasetById = new HashMap<>();
        for (EvalDataset dataset : evalRecords.listDatasets(null, true)) {
            datasetById.put(dataset.getId(), dataset);
        }
        int hits = 0;
        int top1 = 0;
        for (int i = 0; i < cases.size(); i++) {
            EvalCase evalCase = cases.get(i);
            List<Candidate> ranked = rank(evalCase.getClause(), corpus, topN);
            boolean[] flags = judge(ranked, evalCase, recallMode);
            evalRecords.insertRecallResult(resultRow(run, evalCase, i, ranked, datasetById, flags, recallMode));
            if (flags[0]) { hits++; }
            if (flags[1]) { top1++; }
        }
        finishRun(run, cases.size(), corpus.size(), hits, top1);
    }

    /** 按相似度降序取 Top N，过滤掉完全无关（相似度为 0）的候选。 */
    private List<Candidate> rank(String clause, List<Candidate> corpus, int topN) {
        List<Candidate> scored = new ArrayList<>();
        for (Candidate candidate : corpus) {
            double similarity = similarity(clause, candidate.text());
            if (similarity > 0) {
                scored.add(new Candidate(candidate.datasetId(), candidate.docName(), candidate.text(), similarity));
            }
        }
        scored.sort(Comparator.comparingDouble(Candidate::similarity).reversed());
        return scored.size() > topN ? new ArrayList<>(scored.subList(0, topN)) : scored;
    }

    /**
     * 命中判定。召回标注模式（有「查询/期望文档」列）：候选须来自期望文档，
     * 且与「期望段落」相似度达阈值（未填期望段落时退化为查询相似度）；
     * 旧模式（无召回标注）：候选须来自同一评测集且相似度达阈值。
     */
    private boolean[] judge(List<Candidate> ranked, EvalCase evalCase, boolean recallMode) {
        boolean top1 = !ranked.isEmpty() && isHit(ranked.get(0), evalCase, recallMode);
        boolean hit = false;
        for (Candidate candidate : ranked) {
            if (isHit(candidate, evalCase, recallMode)) { hit = true; break; }
        }
        return new boolean[]{hit, top1};
    }

    private boolean isHit(Candidate candidate, EvalCase evalCase, boolean recallMode) {
        if (recallMode) {
            if (!docMatches(candidate.docName(), evalCase.getExpectDoc())) {
                return false;
            }
            if (evalCase.getExpectAnchor() != null && !evalCase.getExpectAnchor().isBlank()) {
                return similarity(evalCase.getExpectAnchor(), candidate.text()) >= HIT_THRESHOLD;
            }
            return candidate.similarity() >= HIT_THRESHOLD;
        }
        return candidate.similarity() >= HIT_THRESHOLD && evalCase.getDatasetId().equals(candidate.datasetId());
    }

    /** 期望文档为空表示不限；否则按文件名互含判定（忽略大小写与空格）。 */
    private static boolean docMatches(String docName, String expectDoc) {
        if (expectDoc == null || expectDoc.isBlank()) {
            return true;
        }
        String left = docName == null ? "" : docName.replaceAll("\\s+", "").toLowerCase();
        String right = expectDoc.replaceAll("\\s+", "").toLowerCase();
        return left.contains(right) || right.contains(left);
    }

    /** 组装一条召回结果，候选明细序列化进 detail_json。 */
    private EvalRecallResult resultRow(EvalRecallRun run, EvalCase evalCase, int order,
            List<Candidate> ranked, Map<String, EvalDataset> datasetById, boolean[] flags, boolean recallMode) {
        EvalRecallResult row = new EvalRecallResult();
        row.setId(Ids.next("EVALRR"));
        row.setRunId(run.getId());
        row.setCaseId(evalCase.getId());
        row.setSortOrder(order);
        row.setClause(evalCase.getClause());
        row.setSourceDataset(evalCase.getDatasetId());
        EvalDataset owner = datasetById.get(evalCase.getDatasetId());
        row.setSourceDocName(recallMode && evalCase.getExpectDoc() != null
                ? evalCase.getExpectDoc() : (owner == null ? null : owner.getDocName()));
        row.setHit(flags[0]);
        row.setTop1Hit(flags[1]);
        row.setDetailJson(candidatesJson(ranked, evalCase, recallMode));
        return row;
    }

    private String candidatesJson(List<Candidate> ranked, EvalCase evalCase, boolean recallMode) {
        ArrayNode array = json.createArrayNode();
        int rank = 1;
        for (Candidate candidate : ranked) {
            ObjectNode item = array.addObject();
            boolean hit = isHit(candidate, evalCase, recallMode);
            item.put("rank", rank++);
            item.put("text", candidate.text());
            item.put("similarity", round(candidate.similarity()));
            item.put("sourceDoc", candidate.docName());
            item.put("sourceId", candidate.datasetId());
            item.put("correctFile", recallMode
                    ? docMatches(candidate.docName(), evalCase.getExpectDoc())
                    : evalCase.getDatasetId().equals(candidate.datasetId()));
            if (recallMode && evalCase.getExpectAnchor() != null && !evalCase.getExpectAnchor().isBlank()) {
                item.put("anchorSimilarity", round(similarity(evalCase.getExpectAnchor(), candidate.text())));
            }
            item.put("hit", hit);
        }
        return array.toString();
    }

    private EvalRecallRun newRun(CurrentUser user, RecallRequest request, int topN, int cases, int docs) {
        EvalRecallRun run = new EvalRecallRun();
        run.setId(Ids.next("EVALRLR"));
        run.setName(request.name() == null || request.name().isBlank() ? "recall-" + run.getId() : request.name().strip());
        run.setTopN(topN);
        run.setCaseCount(cases);
        run.setDocCount(docs);
        run.setStatus(EvalRecallRun.RUNNING);
        run.setCreatedBy(user.id());
        run.setStartedAt(Instant.now());
        evalRecords.insertRecallRun(run);
        return run;
    }

    private void finishRun(EvalRecallRun run, int cases, int docs, int hits, int top1) {
        run.setDocCount(docs);
        run.setHitCount(hits);
        run.setTop1Count(top1);
        run.setRecallRate(cases == 0 ? 0 : round((double) hits / cases));
        run.setTop1Rate(cases == 0 ? 0 : round((double) top1 / cases));
        run.setStatus(EvalRecallRun.COMPLETED);
        run.setMessage("召回评测完成");
        run.setFinishedAt(Instant.now());
        evalRecords.updateRecallRun(run);
    }

    private void failRun(EvalRecallRun run, String message) {
        run.setStatus(EvalRecallRun.FAILED);
        run.setMessage(message == null ? "召回评测失败" : message.substring(0, Math.min(message.length(), 1900)));
        run.setFinishedAt(Instant.now());
        evalRecords.updateRecallRun(run);
    }

    /** 召回专用相似度：忽略序号/标点/空格的 bigram Dice，不用生产比对的 critical 硬门槛。 */
    private static double similarity(String current, String candidate) {
        String left = MatchTextScorer.canonical(current);
        String right = MatchTextScorer.canonical(candidate);
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        if (left.equals(right)) {
            return 1;
        }
        Set<String> a = bigrams(left);
        Set<String> b = bigrams(right);
        int total = a.size() + b.size();
        if (total == 0) {
            return 0;
        }
        a.retainAll(b);
        return 2.0 * a.size() / total;
    }

    private static Set<String> bigrams(String value) {
        Set<String> result = new HashSet<>();
        int[] points = value.codePoints().toArray();
        for (int i = 1; i < points.length; i++) {
            result.add(new String(points, i - 1, 2));
        }
        return result;
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
