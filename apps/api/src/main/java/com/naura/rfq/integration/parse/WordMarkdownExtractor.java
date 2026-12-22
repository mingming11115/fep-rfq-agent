package com.naura.rfq.integration.parse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.model.parse.BatchAttempt;
import com.naura.rfq.model.parse.ExtractedRequirement;
import com.naura.rfq.model.parse.ExtractionResult;
import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.model.parse.SourceRef;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class WordMarkdownExtractor {
    private static final Pattern SOURCE_ID = Pattern.compile("S([0-9]{1,9})");
    private static final String PROMPT = RequirementExtractionPrompt.RULES + """

        输入为带 [S数字] 来源标记的 Word Markdown。仅返回 JSON 对象，保留示例中的全部字段。
        requirements 每项包含 customerClauseNo（客户条款号）、title（标题）、requirementText（要求正文）、specification（规格），
        以及三个定位决策字段：
        - primarySourceId：主定位。要求正文所在的段落或表格数据行的 [S编号]，只能选一个，必须原样使用输入中的 ID。
        - supportingSourceIds：补充定位的 [S编号] 数组（表头、适用条件、相邻说明等），没有时填 []。
        - answerSlotId：已有答复/待填槽位所在单元格的 [S编号]（表格单元格里的标记，行尾或单元格内可见），没有时填空字符串 ""。
        只用输入中出现过的 ID，禁止编造，也禁止用改写后的正文代替 ID。
        旧格式 sourceRefs 数组仍兼容：未给出 primarySourceId 时取 sourceRefs[0] 为主定位，其余为补充定位。
        ignoredSourceRefs 列出未被任何条款引用的来源 ID。数组无内容时填 []。
        {"requirements":[{"customerClauseNo":"2.1","title":"刻蚀均匀性","requirementText":"片内刻蚀均匀性（WiW, 3σ）不超过 2.5%。","specification":"≤ 2.5%","primarySourceId":"S12","supportingSourceIds":["S10"],"answerSlotId":"S100003"}],"ignoredSourceRefs":[]}
        """;

    /** 单个批次的执行结果：是否成功、主要来源 S 编号、请求字符数与失败原因。 */
    private record Attempt(boolean success, String sources, int chars, String failureReason) {

        Attempt combine(Attempt other, int chars) {
            return new Attempt(success && other.success, mergeSources(sources, other.sources), chars,
                    failureReason != null ? failureReason : other.failureReason);
        }

        private static String mergeSources(String first, String second) {
            var merged = new TreeSet<String>();
            for (String part : new String[] {first, second}) {
                for (String id : part.split(",")) {
                    if (!id.isBlank()) {
                        merged.add(id);
                    }
                }
            }
            return String.join(",", merged);
        }
    }

    @Autowired
    private ParseIntegrationProperties properties;
    @Autowired
    private ParseHttpClient http;
    @Autowired
    private RuleBasedExtractor rules;

    public boolean enabled() {
        return properties.llmEnabled();
    }

    public ExtractionResult extract(WordMarkdownReader.Content content, String runId) throws DocumentReadException {
        return extract(content, runId, null);
    }

    /**
     * 抽取 Word 文档条款，并把文档名带进每条日志，便于按文件核对分批与耗时。
     *
     * @param documentName 客户文档名，仅用于日志；未知时传 null
     */
    public ExtractionResult extract(WordMarkdownReader.Content content, String runId, String documentName)
            throws DocumentReadException {
        var config = properties.getLlm();
        if (config.getModel().isBlank() || config.getUrl().isBlank()) {
            throw new DocumentReadException("Word 模型抽取需要配置模型名称和地址");
        }
        if (content.availableSources().isEmpty()) {
            if (!content.blocks().isEmpty() && content.blocks().stream().allMatch(block -> RawBlock.IMAGE.equals(block.type()))) {
                return new ExtractionResult(List.of(), "markitdown", content.issues());
            }
            throw new DocumentReadException("Markdown 没有可引用的 Word 原文");
        }
        int configuredMax = properties.getWordMarkdown().getMaxChars();
        int maxChars = configuredMax > 0 ? configuredMax : Integer.MAX_VALUE;
        String extractor = "markitdown+llm:" + config.getModel();
        int wholeChars = Math.min(Math.max(1, config.getBatchChars()), maxChars);
        log.info("document.parse.word.llm.start 文档开始调用模型解析 documentName={} parseRunId={} model={}"
                        + " markdownChars={} blocks={} sources={} batchChars={}",
                label(documentName), runId, config.getModel(), content.markdown().length(), content.blocks().size(),
                content.availableSources().size(), wholeChars);
        try {
            if (content.markdown().length() > wholeChars) {
                // 文件超过单批上限直接分批，不先发一次注定超限的整文请求。
                log.info("document.parse.word.llm.batching 文档超过单批上限，改为分批调用模型 documentName={} parseRunId={}"
                                + " reason=input_exceeds_batch_chars batchChars={}",
                        label(documentName), runId, wholeChars);
            } else {
                try {
                    var response = request(content.markdown(), PROMPT, config, runId);
                    var attempts = List.of(new BatchAttempt(1, BatchAttempt.SUCCESS,
                            sources(content.availableSources()), content.markdown().length(), null));
                    var result = validate(response, content, extractor, attempts);
                    log.info("document.parse.word.llm.single 文档整篇调用模型解析完成 documentName={} parseRunId={} 批次=1"
                                    + " chars={} requirements={} issues={}",
                            label(documentName), runId, content.markdown().length(), result.requirements().size(),
                            result.issues().size());
                    return result;
                } catch (LengthLimitException exception) {
                    log.error("Word 模型响应超出长度限制", exception);
                    log.info("document.parse.word.llm.batching 文档响应超出长度上限，改为分批调用模型 documentName={}"
                                    + " parseRunId={} reason={}",
                            label(documentName), runId, exception.getMessage());
                }
            }
            return extractBatches(content, config, runId, maxChars, wholeChars, extractor, documentName);
        } catch (DocumentReadException exception) {
            log.error("Word 模型抽取失败", exception);
            log.warn("document.parse.word.llm.failed 文档模型解析失败 documentName={} parseRunId={} errorType={} reason={}",
                    label(documentName), runId, exception.getClass().getSimpleName(), exception.getMessage());
            throw exception;
        } catch (Exception exception) {
            log.error("Word 模型抽取失败", exception);
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Throwable cause = ParseHttpClient.unwrap(exception);
            String reason = cause instanceof JsonProcessingException ? "模型响应 JSON 无法解析"
                    : ParseHttpClient.reason(exception);
            log.warn("document.parse.word.llm.failed 文档模型解析失败 documentName={} parseRunId={} errorType={} reason={}",
                    label(documentName), runId, cause.getClass().getSimpleName(), reason);
            throw new DocumentReadException("Word 模型抽取失败，请检查模型配置或重试", exception);
        }
    }

    private JsonNode request(String markdown, String prompt, ParseIntegrationProperties.Llm config, String runId) throws Exception {
        var request = Map.of("model", config.getModel(), "stream", false, "messages", List.of(
                Map.of("role", "system", "content", prompt), Map.of("role", "user", "content", markdown)));
        JsonNode response;
        try {
            response = http.post(config, request, runId);
        } catch (Exception exception) {
            log.error("调用 Word 模型接口失败", exception);
            if (ParseHttpClient.requestExceedsLengthLimit(exception)) {
                throw new LengthLimitException("input_length_limit");
            }
            throw exception;
        }
        if ("length".equals(response.path("choices").path(0).path("finish_reason").asText())) {
            throw new LengthLimitException("output_length_limit");
        }
        return http.modelContent(response);
    }

    private ExtractionResult extractBatches(WordMarkdownReader.Content content, ParseIntegrationProperties.Llm config,
            String runId, int maxChars, int batchChars, String extractor, String documentName) throws Exception {
        var batches = new WordMarkdownBatches(content);
        if (batches.size() < 2) {
            throw new DocumentReadException("Word 内容块超出模型长度上限，请拆分文档后重试");
        }
        var validation = new Validation(content, batches.tableHeaders());
        // 末批留一个字符余量，避免批次大小恰好等于整文时被当成单批。
        batchChars = Math.min(batchChars, Math.min(maxChars, content.markdown().strip().length() - 1));
        int batchBlocks = Math.min(Math.max(1, config.getBatchBlocks()), (batches.size() + 1) / 2);
        int total = countBatches(batches, batchChars, batchBlocks);
        log.info("document.parse.word.llm.plan 文档分 {} 批调用模型解析 documentName={} parseRunId={} 内容块={}"
                        + " 来源块={} batchChars={} batchBlocks={}",
                total, label(documentName), runId, batches.size(), content.availableSources().size(), batchChars, batchBlocks);
        int failed = 0;
        int index = 0;
        var attempts = new ArrayList<BatchAttempt>();
        String lastFailure = null;
        for (int start = 0; start < batches.size();) {
            int end = batches.endOfBatch(start, batchChars, batchBlocks);
            index++;
            long startedAt = System.nanoTime();
            Attempt attempt = extractBatch(batches, start, end, batchChars, maxChars, config, runId, validation);
            String status = attempt.sources().isEmpty() ? BatchAttempt.SKIPPED
                    : attempt.success() ? BatchAttempt.SUCCESS : BatchAttempt.FAILED;
            attempts.add(new BatchAttempt(attempts.size() + 1, status, attempt.sources(), attempt.chars(),
                    attempt.failureReason()));
            log.info("document.parse.word.llm.batch 第 {}/{} 批完成 documentName={} parseRunId={} 状态={} 来源={}"
                            + " chars={} durationMs={}",
                    index, total, label(documentName), runId, status, attempt.sources().isEmpty() ? "-" : attempt.sources(),
                    attempt.chars(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            if (!attempt.success() && !attempt.sources().isEmpty()) {
                failed++;
                lastFailure = attempt.failureReason();
            }
            start = end;
        }
        log.info("document.parse.word.llm.batch.summary 文档分批调用模型解析结束 documentName={} parseRunId={} 批次={}"
                        + " 失败={} 条款={} issues={}",
                label(documentName), runId, attempts.size(), failed, validation.requirements.size(), validation.issues.size());
        // 单批失败降级为 issue；全部批次都失败才让整次解析失败。
        if (failed > 0 && validation.isEmpty()) {
            throw new DocumentReadException("Word 模型批次解析全部失败（" + failed + " 批），最后原因：" + lastFailure);
        }
        return validation.result(extractor + "+batched", attempts);
    }

    /** 预走一遍分批边界，只统计批次数，用于日志里说明「分几批调用模型」。 */
    private static int countBatches(WordMarkdownBatches batches, int batchChars, int batchBlocks) {
        int total = 0;
        for (int start = 0; start < batches.size();) {
            start = batches.endOfBatch(start, batchChars, batchBlocks);
            total++;
        }
        return total;
    }

    /** 文档名只用于日志，缺失时统一显示 -，避免日志断列。 */
    private static String label(String documentName) {
        return documentName == null || documentName.isBlank() ? "-" : documentName;
    }

    private static String sources(Set<Integer> ids) {
        return new TreeSet<>(ids).stream().map(id -> "S" + id).collect(Collectors.joining(","));
    }

    /** 执行一个批次并落校验；返回该批执行结果，失败也不抛出（由调用方汇总降级）。 */
    private Attempt extractBatch(WordMarkdownBatches batches, int start, int end, int batchChars, int maxChars,
            ParseIntegrationProperties.Llm config, String runId, Validation validation) throws Exception {
        var batch = batches.batch(start, end, batchChars, true);
        var primary = new TreeSet<>(batch.primary());
        primary.retainAll(validation.content.availableSources());
        if (primary.isEmpty()) {
            return new Attempt(true, "", 0, null);
        }
        // 单元格编号只作为 answerSlotId 候选，不列进「只输出主要来源在此列表内的条款」的约束里。
        String listed = primary.stream().filter(id -> !validation.isCellNode(id))
                .map(id -> "S" + id).collect(Collectors.joining(", "));
        String prompt = PROMPT + "\n本批的主要来源为 " + (listed.isEmpty() ? "（见正文来源标记）" : listed)
                + "。只输出主要来源在此列表内的条款。其他来源可作为表头、条件或相邻正文引用。";
        try {
            if (batch.markdown().length() > maxChars) {
                throw new LengthLimitException("local_length_limit");
            }
            validation.add(request(batch.markdown(), prompt, config, runId), batch.visible(), primary);
            return new Attempt(true, sources(primary), batch.markdown().length(), null);
        } catch (LengthLimitException exception) {
            log.error("Word 模型批次超出模型长度上限", exception);
            if (end - start > 1) {
                int middle = start + (end - start) / 2;
                int smaller = Math.min(batchChars, batch.markdown().length() - 1);
                Attempt first = extractBatch(batches, start, middle, smaller, maxChars, config, runId, validation);
                Attempt second = extractBatch(batches, middle, end, smaller, maxChars, config, runId, validation);
                return first.combine(second, batch.markdown().length());
            }
            var core = batches.batch(start, end, batchChars, false);
            if (core.markdown().length() <= maxChars && !core.markdown().equals(batch.markdown())) {
                try {
                    validation.add(request(core.markdown(), prompt, config, runId), core.visible(), primary);
                    return new Attempt(true, sources(primary), core.markdown().length(), null);
                } catch (LengthLimitException ignored) {
                    log.error("Word 单来源请求仍超出模型长度上限", ignored);
                    // This request already contains just one source unit.
                }
            }
            String reason = "S" + primary.first() + " 超出模型长度上限";
            validation.failed("S" + primary.first(), "超出模型长度上限，请拆分文档后重试");
            return new Attempt(false, sources(primary), batch.markdown().length(), reason);
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String reason = exception instanceof DocumentReadException detail
                    ? detail.getMessage() : ParseHttpClient.reason(exception);
            log.warn("document.parse.word.llm.batch.failed Word 模型批次解析失败 parseRunId={} sources={} reason={}", runId, primary, reason);
            validation.failed("S" + primary.first(), reason);
            return new Attempt(false, sources(primary), batch.markdown().length(), "S" + primary.first() + "：" + reason);
        }
    }

    private static class LengthLimitException extends Exception {
        LengthLimitException(String reason) { super(reason); }
    }

    ExtractionResult validate(JsonNode response, WordMarkdownReader.Content content, String extractor,
            List<BatchAttempt> batches) throws DocumentReadException {
        var validation = new Validation(content, new WordMarkdownBatches(content.markdown()).tableHeaders());
        validation.add(response, content.availableSources(), content.availableSources());
        return validation.result(extractor, batches);
    }

    /** 模型对一条条款给出的三个定位决策，编号均已通过严格查表校验。 */
    private record Selection(int primary, List<Integer> supporting, int answerSlot, boolean invalid) { }

    private class Validation {
        private final WordMarkdownReader.Content content;
        private final Set<Integer> tableHeaders;
        private final List<ExtractedRequirement> requirements = new ArrayList<>();
        private final List<String> issues;
        private final Set<Integer> covered = new HashSet<>();
        private final SourceNodeIndex nodes;

        Validation(WordMarkdownReader.Content content, Set<Integer> tableHeaders) {
            this.content = content;
            this.tableHeaders = tableHeaders;
            this.issues = new ArrayList<>(content.issues());
            this.nodes = content.sourceNodes() == null ? SourceNodeIndex.of(content.blocks()) : content.sourceNodes();
        }

        void add(JsonNode response, Set<Integer> visible, Set<Integer> primarySources) throws DocumentReadException {
            if (response == null || !response.path("requirements").isArray() || !response.path("ignoredSourceRefs").isArray()) {
                throw new DocumentReadException("Word 模型输出缺少条款或来源覆盖字段");
            }
            for (JsonNode ignored : response.path("ignoredSourceRefs")) {
                int index = sourceIndex(ignored);
                if (primarySources.contains(nodes.owningBlock(index))) {
                    covered.add(nodes.owningBlock(index));
                } else if (!visible.contains(index) || !content.availableSources().contains(index)) {
                    issues.add("模型返回了无效的忽略来源");
                }
            }
            for (JsonNode candidate : response.path("requirements")) {
                String requirement = candidate.path("requirementText").asText("").strip();
                if (!candidate.path("requirementText").isTextual() || requirement.isEmpty()) {
                    issues.add("模型返回了空条款");
                    continue;
                }
                Selection selection = select(candidate, visible, primarySources);
                if (selection == null) {
                    continue;
                }
                if (selection.primary() < 0) {
                    // 模型给出的编号全部无法定位：保留条款并标记需核对，绝不猜测或复用改写文本当定位。
                    String invalidMetrics = rules.sourcedMetrics("", candidate.path("specification").asText("").strip());
                    requirements.add(new ExtractedRequirement(requirements.size(), -1, "",
                            candidate.path("customerClauseNo").asText(""), candidate.path("title").asText(""), 1, null,
                            "", requirement, invalidMetrics, null, null, "模型引用缺失或无法定位，请核对原文", List.of()));
                    continue;
                }
                var ordered = new ArrayList<Integer>();
                ordered.add(selection.primary());
                selection.supporting().stream()
                        .sorted(Comparator.comparingInt(this::supportingPriority))
                        .forEach(ordered::add);
                // 严格查表：编号只用来取原生 (anchor, anchorQuote)，绝不用模型改写的 requirementText 覆盖 quote。
                var refs = new ArrayList<SourceRef>();
                SourceRef primaryRef = nodes.resolve(selection.primary(), requirement);
                if (primaryRef == null) {
                    continue;
                }
                refs.add(primaryRef);
                for (int id : ordered.subList(1, ordered.size())) {
                    SourceRef ref = nodes.resolve(id, requirement);
                    if (ref != null && !refs.contains(ref)) {
                        refs.add(ref);
                    }
                }
                int slot = selection.answerSlot();
                if (slot >= 0 && !ordered.contains(slot)) {
                    SourceRef ref = nodes.resolve(slot, "");
                    if (ref != null && !refs.contains(ref)) {
                        refs.add(ref);
                    }
                }
                var blockIndices = new TreeSet<>(ordered);
                if (slot >= 0) {
                    blockIndices.add(slot);
                }
                var ownedBlocks = blockIndices.stream().map(nodes::owningBlock).filter(index -> index >= 0)
                        .collect(Collectors.toCollection(TreeSet::new));
                logMergedTableRows(ownedBlocks);
                covered.addAll(ownedBlocks);
                int primaryBlock = nodes.owningBlock(selection.primary());
                RawBlock primarySource = nodes.block(selection.primary());
                String original = ownedBlocks.stream().map(nodes::block).filter(java.util.Objects::nonNull)
                        .map(RawBlock::text).distinct().collect(Collectors.joining("\n"));
                String metrics = rules.sourcedMetrics(original, candidate.path("specification").asText("").strip());
                String reason = selection.invalid() ? "模型引用缺失或无法定位，请核对原文" : "模型抽取，需核对原文及适用条件";
                requirements.add(new ExtractedRequirement(requirements.size(), primaryBlock,
                        primarySource == null || primarySource.sectionPath() == null ? "" : primarySource.sectionPath(),
                        candidate.path("customerClauseNo").asText(""), candidate.path("title").asText(""), 1, null,
                        original, requirement, metrics, null, null, reason, refs));
            }
        }

        /**
         * 解析 primarySourceId / supportingSourceIds / answerSlotId，并兼容旧的 sourceRefs 数组。
         * 返回 null 表示主来源不在本批（该条款由包含它的批次产出）；主定位 -1 表示编号全部无法定位，
         * 调用方保留条款并标记需核对。
         */
        private Selection select(JsonNode candidate, Set<Integer> visible, Set<Integer> primarySources) {
            boolean invalid = !candidate.path("sourceRefs").isArray() && !candidate.path("primarySourceId").isTextual();
            int primary = sourceIndex(candidate.path("primarySourceId"));
            if (primary < 0) {
                primary = sourceIndex(candidate.path("sourceRefs").path(0));
            }
            var supporting = sourceIds(candidate.path("supportingSourceIds"));
            if (supporting.isEmpty()) {
                var legacy = sourceIds(candidate.path("sourceRefs"));
                if (!legacy.isEmpty()) {
                    supporting = new ArrayList<>(legacy.subList(1, legacy.size()));
                }
            }
            int slot = sourceIndex(candidate.path("answerSlotId"));
            if (primary >= 0 && !resolvable(primary, visible)) {
                primary = -1;
                invalid = true;
            }
            var valid = new ArrayList<Integer>();
            for (int id : supporting) {
                if (id == primary) { continue; }
                if (resolvable(id, visible)) {
                    valid.add(id);
                } else {
                    invalid = true;
                }
            }
            if (slot >= 0 && !resolvable(slot, visible)) {
                slot = -1;
            }
            if (primary < 0 && !valid.isEmpty()) {
                primary = valid.remove(0);
            }
            if (primary < 0) {
                // 没有任何可定位编号：返回空主定位，由调用方保留条款并标记需核对。
                return new Selection(-1, List.of(), slot, true);
            }
            // 表头只是列标签，不能作为主定位：模型把表头当主来源时，改用同一批里的数据来源。
            if (tableHeaders.contains(nodes.owningBlock(primary))) {
                int promoted = -1;
                for (int id : valid) {
                    if (!tableHeaders.contains(nodes.owningBlock(id))) {
                        promoted = id;
                        break;
                    }
                }
                if (promoted < 0) {
                    invalid = true;
                } else {
                    valid.remove(Integer.valueOf(promoted));
                    valid.add(primary);
                    primary = promoted;
                }
            }
            if (!primarySources.contains(nodes.owningBlock(primary))) {
                return null;
            }
            return new Selection(primary, List.copyOf(valid), slot, invalid);
        }

        /** 编号必须同时出现在本批可见集合、全文可用来源与查表索引中，才算可以定位。 */
        private boolean resolvable(int id, Set<Integer> visible) {
            return id >= 0 && visible.contains(id) && content.availableSources().contains(id) && nodes.contains(id);
        }

        private int supportingPriority(int id) {
            int block = nodes.owningBlock(id);
            if (tableHeaders.contains(block)) {
                return 3;
            }
            RawBlock source = nodes.block(id);
            return source == null ? 2 : sourcePriority(source);
        }

        boolean isEmpty() {
            return requirements.isEmpty();
        }

        boolean isCellNode(int id) {
            SourceNode node = nodes.node(id);
            return node != null && node.isTableCell();
        }

        void failed(String firstSource, String reason) {
            issues.add(firstSource + "：Word 模型批次解析失败，" + reason + "，请核对该部分是否遗漏条款");
        }

        ExtractionResult result(String extractor, List<BatchAttempt> batches) {
            long failedBatches = batches.stream().filter(batch -> BatchAttempt.FAILED.equals(batch.status())).count();
            if (failedBatches > 0) {
                // 置顶保证在 message 截断（前 8 条）内仍能看到批次总数与失败数。
                issues.add(0, "模型分批解析共 " + batches.size() + " 批，其中 " + failedBatches + " 批失败");
            }
            // 单元格编号是应答槽位候选，不要求条款「交代」，统计覆盖度时排除。
            long missing = content.availableSources().stream()
                    .filter(index -> !covered.contains(index))
                    .filter(index -> {
                        SourceNode node = nodes.node(index);
                        return node == null || !node.isTableCell();
                    })
                    .count();
            if (missing > 0) {
                issues.add("模型未交代 " + missing + " 处 Word 来源，请核对是否遗漏条款");
            }
            return new ExtractionResult(requirements, extractor, issues, batches);
        }

        /** 同一表格的多行被并进一条条款时留痕，用于核查提示词的逐行约束是否生效。 */
        private void logMergedTableRows(Set<Integer> blockIndices) {
            var rowsByTable = blockIndices.stream()
                    .filter(index -> !tableHeaders.contains(index))
                    .map(nodes::block)
                    .filter(java.util.Objects::nonNull)
                    .filter(RawBlock::isTable)
                    .map(block -> tableKey(block.anchor()))
                    .filter(key -> !key.isEmpty())
                    .collect(Collectors.groupingBy(key -> key, Collectors.counting()));
            rowsByTable.forEach((table, rows) -> {
                if (rows > 1) {
                    log.warn("document.parse.word.table.merged 同一表格多行并入一条条款 table={} rows={}", table, rows);
                }
            });
        }
    }

    /** 表格行的锚点形如 body/5/r3，去掉行号后的前缀标识同一张表。 */
    private static String tableKey(String anchor) {
        int row = anchor.lastIndexOf("/r");
        return row < 0 ? "" : anchor.substring(0, row);
    }

    private static int sourceIndex(JsonNode value) {
        var matcher = SOURCE_ID.matcher(value.asText(""));
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    /** 收集一个 [S编号] 数组里的全部合法编号，顺序保留。 */
    private static List<Integer> sourceIds(JsonNode array) {
        var result = new ArrayList<Integer>();
        if (array == null || !array.isArray()) {
            return result;
        }
        for (JsonNode value : array) {
            int index = sourceIndex(value);
            if (index >= 0 && !result.contains(index)) {
                result.add(index);
            }
        }
        return result;
    }

    private static int sourcePriority(RawBlock block) {
        if (!block.anchor().startsWith("body/") || block.anchor().contains("/image-")) {
            return 2;
        }
        return block.isTable() ? 1 : 0;
    }
}
