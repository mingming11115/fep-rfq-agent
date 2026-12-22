package com.naura.rfq.integration.export;

import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.parse.WordRichTextExtractor;
import com.naura.rfq.integration.parse.WordSourceBody;
import com.naura.rfq.integration.parse.WordTableGrid;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Two-phase, idempotent routing of approved answers into the original Word controls and columns. */
public final class WordAnswerWriter {
    private static final Pattern COMPLY = Pattern.compile("(?i)^(?:comply|compliant|yes|满足|完全满足)$");
    private static final Pattern NOT_COMPLY = Pattern.compile("(?i)^(?:not[ -]?comply|non[ -]?compliant|no|不满足|偏离)$");
    private static final Pattern PARTIAL = Pattern.compile("(?i)partial|conditional|deviation|with comment|有条件|部分");
    private static final Pattern NOT_APPLICABLE = Pattern.compile("(?i)n/a|not applicable|不适用");
    private static final Pattern REMARK = Pattern.compile("(?i)remark|comment|explanation|deviation|备注|偏离说明|说明");
    private static final Pattern CONCLUSION = Pattern.compile("(?i)compliance|comply|应答结论|应答|答复|回复|status|rev");

    private WordAnswerWriter() {}

    public record ExportReport(int total, int filledControl, int filledText, int fallbackComments,
                               List<TableExportPlan> plans) {}

    private enum WriteKind { CONTROL, TEXT, FALLBACK }
    private record WriteResult(WriteKind kind) {}

    public static ExportReport write(XWPFDocument document, List<Note> notes) {
        return write(document, notes, Map.of());
    }

    /**
     * Phase A 先全量定位（嵌套子表向上回溯），Phase B 再按 TableExportPlan 确定性写入；
     * 计划不可用时单行降级为 Word 批注，绝不污染原件正文。
     */
    public static ExportReport write(XWPFDocument document, List<Note> notes,
                                     Map<Integer, TableExportPlan> plans) {
        return writeInternal(document, notes, plans, false);
    }

    /** 左侧预览实时同步专用：逐条尝试锚点或原文片段定位，单条失配跳过而不中断整体同步。 */
    public static ExportReport writeBestEffort(XWPFDocument document, List<Note> notes,
                                               Map<Integer, TableExportPlan> plans) {
        return writeInternal(document, notes, plans, true);
    }

    private static ExportReport writeInternal(XWPFDocument document, List<Note> notes,
                                              Map<Integer, TableExportPlan> plans, boolean bestEffort) {
        var targets = new ArrayList<Target>(notes.size());
        var activeNotes = new ArrayList<Note>(notes.size());
        for (Note note : notes) {
            Target resolved = bestEffort ? resolveBestEffort(document, note) : target(document, note);
            if (resolved != null) {
                targets.add(resolved);
                activeNotes.add(note);
            }
        }
        int filledControl = 0, filledText = 0, fallbackComments = 0;
        var grids = new HashMap<Integer, WordTableGrid>();
        var usedPlans = new LinkedHashMap<Integer, TableExportPlan>();
        for (int index = 0; index < targets.size(); index++) {
            Target target = targets.get(index);
            Note note = activeNotes.get(index);
            relax(target.row());
            if (note.conclusion() == null || note.conclusion().isBlank()) {
                // 单选被清空/改为待确认：就地清掉上一次回填的应答，不写新值。
                // 计入 filledText 使 revision 递增，前端才会重载清空后的文档。
                if (clearAnswerAtTarget(document, target)) { filledText++; }
                continue;
            }
            if (target.row() == null) {
                writeBodyParagraph(target.paragraph(), note);
                filledText++;
                continue;
            }
            XWPFTable table = target.row().getTable();
            int tableIndex = tableIndex(document, table);
            TableExportPlan plan = plans == null ? null : plans.get(tableIndex);
            if (plan == null) { plan = WordExportPlanner.fallbackFor(tableIndex, table); }
            usedPlans.putIfAbsent(tableIndex, plan);
            if (tableIndex < 0 || !plan.usableForDirectWrite()) {
                AnnotatedOriginal.appendWordComment(document, target.paragraph(), note);
                fallbackComments++;
                continue;
            }
            int rowIndex = table.getRows().indexOf(target.row());
            WordTableGrid grid = grids.computeIfAbsent(tableIndex, ignored -> WordTableGrid.from(table));
            WriteResult result = writePlanned(target, note, plan, grid, rowIndex);
            switch (result.kind()) {
                case CONTROL -> filledControl++;
                case TEXT -> filledText++;
                case FALLBACK -> {
                    AnnotatedOriginal.appendWordComment(document, target.paragraph(), note);
                    fallbackComments++;
                }
            }
        }
        return new ExportReport(activeNotes.size(), filledControl, filledText, fallbackComments,
                List.copyOf(usedPlans.values()));
    }

    private static Target resolveBestEffort(XWPFDocument document, Note note) {
        if (note.anchor() != null && !note.anchor().isBlank()) {
            try { return target(document, note); }
            catch (RuntimeException ignored) { /* 锚点文本失配时尝试直接按结构路径或原文片段定位 */ }
            Target structural = resolveByStructuralAnchor(document, note.anchor());
            if (structural != null) { return structural; }
        }
        String needle = bestNeedle(note.quote());
        if (needle.isEmpty()) { return null; }
        XWPFTableRow matchedRow = null;
        int rowMatches = 0;
        for (XWPFTable table : document.getTables()) {
            for (XWPFTableRow row : table.getRows()) {
                String rowText = normalizeForMatch(WordSourceBody.cells(row).stream()
                        .map(XWPFTableCell::getText).collect(java.util.stream.Collectors.joining(" ")));
                if (rowText.contains(needle)) {
                    matchedRow = row;
                    rowMatches++;
                }
            }
        }
        if (rowMatches == 1 && matchedRow != null) {
            var cells = WordSourceBody.cells(matchedRow);
            var cell = cells.stream().filter(c -> !c.getParagraphs().isEmpty()).findFirst().orElse(null);
            if (cell != null) {
                return new Target(cell.getParagraphs().get(0), matchedRow, cell);
            }
        }
        XWPFParagraph matchedParagraph = null;
        int paraMatches = 0;
        for (XWPFParagraph paragraph : document.getParagraphs()) {
            if (normalizeForMatch(paragraph.getText()).contains(needle)) {
                matchedParagraph = paragraph;
                paraMatches++;
            }
        }
        if (paraMatches == 1 && matchedParagraph != null) {
            return new Target(matchedParagraph, null, null);
        }
        return null;
    }

    private static Target resolveByStructuralAnchor(XWPFDocument document, String anchor) {
        var matcher = Pattern.compile("^(?:main:|answer:)?body/(\\d+)(?:/r(\\d+)(?:/c(\\d+))?)?").matcher(anchor.strip());
        if (!matcher.find()) { return null; }
        int bodyIdx = Integer.parseInt(matcher.group(1));
        var elements = WordSourceBody.elements(document);
        if (bodyIdx < 0 || bodyIdx >= elements.size()) { return null; }
        var element = elements.get(bodyIdx);
        if (element instanceof XWPFParagraph paragraph && matcher.group(2) == null) {
            return new Target(paragraph, null, null);
        }
        if (element instanceof XWPFTable table && matcher.group(2) != null) {
            int rowIdx = Integer.parseInt(matcher.group(2));
            if (rowIdx < 0 || rowIdx >= table.getRows().size()) { return null; }
            var row = table.getRows().get(rowIdx);
            var cells = WordSourceBody.cells(row);
            int colIdx = matcher.group(3) != null ? Integer.parseInt(matcher.group(3)) : 0;
            var cell = colIdx >= 0 && colIdx < cells.size() ? cells.get(colIdx)
                    : cells.stream().filter(c -> !c.getParagraphs().isEmpty()).findFirst().orElse(null);
            if (cell != null && !cell.getParagraphs().isEmpty()) {
                return new Target(cell.getParagraphs().get(0), row, cell);
            }
        }
        return null;
    }

    private static String normalizeForMatch(String value) {
        return normalize(value == null ? "" : value.replaceAll("[☐☑☒■□]", ""));
    }

    private static String bestNeedle(String quote) {
        if (quote == null || quote.isBlank()) { return ""; }
        String best = "";
        for (String part : quote.split("：|\\s*\\|\\s*|[\\r\\n]+|[☐☑☒■□]+")) {
            String cleaned = part.replaceFirst("^\\d+(?:\\.\\d+)*\\s+", "").strip();
            String norm = normalizeForMatch(cleaned);
            if (norm.length() > best.length()) { best = norm; }
        }
        if (best.length() >= 4) { return best; }
        return normalizeForMatch(quote);
    }

    private static Target target(XWPFDocument document, Note note) {
        var paragraph = AnnotatedOriginal.locateWord(document, note, true);
        XWPFTableCell cell = null;
        XWPFTableRow row = null;
        if (paragraph.getBody() instanceof XWPFTableCell current) {
            row = current.getTableRow();
            cell = current;
            // 嵌套子表无应答列/控件时，回溯到外层主表行（规格子表 -> 主表的 Compliance / Remarks 列）。
            while (row != null && row.getTable().getBody() instanceof XWPFTableCell outerCell
                    && !hasAnswerColumn(row.getTable(), row)) {
                cell = outerCell;
                row = outerCell.getTableRow();
            }
        }
        return new Target(paragraph, row, cell);
    }

    private static boolean hasAnswerColumn(XWPFTable table, XWPFTableRow row) {
        var cells = WordSourceBody.cells(row);
        var columns = columns(table, cells.size());
        if (columns.comply >= 0 || columns.notComply >= 0 || columns.partial >= 0
                || columns.conclusion >= 0 || columns.remark >= 0) { return true; }
        for (var cell : cells) {
            var xml = parse(cell.getCTTc().xmlText());
            if (!checkboxes(xml.getDocumentElement()).isEmpty() || !dropdowns(xml.getDocumentElement()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static WriteResult writePlanned(Target target, Note note, TableExportPlan plan,
                                            WordTableGrid grid, int rowIndex) {
        List<WordTableGrid.Slot> logical = grid.row(rowIndex);
        if (logical.isEmpty()) { return new WriteResult(WriteKind.FALLBACK); }
        String conclusion = conclusion(note);
        String mapped = plan.valueMap().get(conclusion);
        if (mapped == null || mapped.isBlank()) { mapped = displayConclusion(note); }
        if ("independent_checkbox_cols".equals(plan.strategy())) {
            Integer column = plan.checkboxCols().get(conclusion);
            var columns = columns(target.row().getTable(), grid.columnCount());
            if (column == null) {
                column = switch (conclusion) {
                    case "不满足" -> columns.notComply;
                    case "有条件 Comply" -> columns.partial >= 0 ? columns.partial : columns.comply;
                    case "不适用" -> -1;
                    default -> columns.comply;
                };
            }
            if (column == null || column < 0 || column >= grid.columnCount()) {
                return new WriteResult(WriteKind.FALLBACK);
            }
            setIndependentCheckbox(logical.get(column).cell(), true);
            Set<Integer> others = new HashSet<>(plan.checkboxCols().values());
            if (columns.comply >= 0) { others.add(columns.comply); }
            if (columns.notComply >= 0) { others.add(columns.notComply); }
            if (columns.partial >= 0) { others.add(columns.partial); }
            for (int other : others) {
                if (other >= 0 && other < grid.columnCount() && other != column) {
                    setIndependentCheckbox(logical.get(other).cell(), false);
                }
            }
            writeRemarkByGrid(note, plan, grid, rowIndex, logical.get(column).cell());
            return new WriteResult(WriteKind.CONTROL);
        }
        int column = plan.conclusionCol();
        if (column < 0 || column >= grid.columnCount()) { return new WriteResult(WriteKind.FALLBACK); }
        var cell = logical.get(column).cell();
        var xml = parse(cell.getCTTc().xmlText());
        List<Element> checks = checkboxes(xml.getDocumentElement());
        List<Element> dropdowns = dropdowns(xml.getDocumentElement());
        if (checks.size() > 1) {
            int selected = selectCheckbox(checks, mapped, conclusion);
            if (selected < 0) { return new WriteResult(WriteKind.FALLBACK); }
            for (int index = 0; index < checks.size(); index++) { setCheckbox(checks.get(index), index == selected); }
            replace(xml, cell.getCTTc());
            writeRemarkByGrid(note, plan, grid, rowIndex, cell);
            return new WriteResult(WriteKind.CONTROL);
        }
        if (!dropdowns.isEmpty()) {
            int selected = selectDropdown(dropdowns.get(0), mapped);
            if (selected < 0) {
                // 不破坏未知控件；有备注列时退而写备注，否则挂批注。
                if (plan.remarkCol() >= 0 && plan.remarkCol() < grid.columnCount()
                        && note.remark() != null && !note.remark().isBlank()) {
                    setCellText(logical.get(plan.remarkCol()).cell(), note.remark().strip());
                    return new WriteResult(WriteKind.TEXT);
                }
                return new WriteResult(WriteKind.FALLBACK);
            }
            setDropdown(dropdowns.get(0), selected);
            replace(xml, cell.getCTTc());
            writeRemarkByGrid(note, plan, grid, rowIndex, cell);
            return new WriteResult(WriteKind.CONTROL);
        }
        String value = mapped;
        if (plan.remarkCol() < 0 && note.remark() != null && !note.remark().isBlank()) {
            value = mapped + "：" + note.remark().strip();
        }
        setCellText(cell, value);
        writeRemarkByGrid(note, plan, grid, rowIndex, cell);
        return new WriteResult(WriteKind.TEXT);
    }

    private static void writeRemarkByGrid(Note note, TableExportPlan plan, WordTableGrid grid, int rowIndex,
                                          XWPFTableCell conclusionCell) {
        int column = plan.remarkCol();
        String remark = note.remark() == null ? "" : note.remark().strip();
        if (column >= 0 && column < grid.columnCount()) {
            String value = remark.isEmpty() && "write_na".equals(plan.blankRemarkBehavior()) ? "N/A" : remark;
            setCellText(grid.row(rowIndex).get(column).cell(), value);
        } else if (!remark.isEmpty()) {
            appendRemarkParagraph(conclusionCell, remark);
        }
    }

    private static int tableIndex(XWPFDocument document, XWPFTable table) {
        var tables = document.getTables();
        for (int index = 0; index < tables.size(); index++) {
            if (tables.get(index).getCTTbl() == table.getCTTbl()) { return index; }
        }
        return -1;
    }

    private static void appendLegacyAnswer(Target target, Note note) {
        XWPFParagraph paragraph = target.row() == null ? target.paragraph()
                : AnnotatedOriginal.redirectToReplyColumn(target.paragraph());
        String answer = note.text() == null ? "" : note.text();
        if (answer.isEmpty() || answerPresent(paragraph, answer, note.conclusion())) { return; }
        if (!paragraph.getText().isBlank()) { paragraph.createRun().addBreak(); }
        paragraph.createRun().setText(answer);
    }

    /**
     * 同段内或回车拆出的紧邻下一段已是同一应答时，不再重复追加应答行。
     * 回车后原应答行会成为独立段落，仅检查当前段落会误判为尚未应答。
     */
    private static boolean answerPresent(XWPFParagraph paragraph, String answer, String conclusion) {
        String text = paragraph.getText();
        if (text.contains(answer)) { return true; }
        String conclusionText = conclusion == null ? "" : normalize(conclusion);
        if (!conclusionText.isEmpty()) {
            String[] lines = text.split("\\R");
            for (int line = 1; line < lines.length; line++) {
                if (normalize(lines[line]).equals(conclusionText)) { return true; }
            }
        }
        var paragraphs = paragraph.getBody().getParagraphs();
        int index = -1;
        for (int position = 0; position < paragraphs.size(); position++) {
            if (paragraphs.get(position).getCTP() == paragraph.getCTP()) { index = position; break; }
        }
        if (index < 0) { return false; }
        for (int next = index + 1; next < paragraphs.size(); next++) {
            String nextText = paragraphs.get(next).getText().strip();
            if (nextText.isEmpty()) { continue; }
            return nextText.equals(answer) || (!conclusionText.isEmpty() && normalize(nextText).equals(conclusionText));
        }
        return false;
    }

    private static void writeBodyParagraph(XWPFParagraph paragraph, Note note) {
        var xml = parse(paragraph.getCTP().xmlText());
        var checks = checkboxes(xml.getDocumentElement());
        var dropdowns = dropdowns(xml.getDocumentElement());
        if (checks.size() > 1) {
            setCheckboxGroup(checks, conclusion(note));
            replace(xml, paragraph.getCTP());
            return;
        }
        if (!dropdowns.isEmpty()) {
            setDropdownLegacy(dropdowns.get(0), conclusion(note));
            replace(xml, paragraph.getCTP());
            return;
        }
        String answer = note.conclusion() == null ? note.text()
                : "[应答：" + note.conclusion() + (note.remark() == null || note.remark().isBlank() ? "" : "：" + note.remark()) + "]";
        clearExistingBodyAnswer(paragraph);
        paragraph.createRun().addBreak();
        paragraph.createRun().setText(answer);
    }

    /**
     * 正文条款应答改为"清空再重写"：先把该条款下已有的应答行清掉（保留原文），
     * 再写入当前结论。这样结论或备注变化时能就地改掉旧行，也不会重复追加。
     * 覆盖同段软换行尾行、回车拆出的紧邻独立段落，以及用户手打的纯结论行。
     */
    /** 就地清除指定 target 上已有的应答（正文段落或表格结论列），返回是否真的改动。 */
    private static boolean clearAnswerAtTarget(XWPFDocument document, Target target) {
        if (target.row() == null) {
            String before = target.paragraph().getCTP().xmlText();
            clearExistingBodyAnswer(target.paragraph());
            return !before.equals(target.paragraph().getCTP().xmlText());
        }
        XWPFTable table = target.row().getTable();
        int tableIndex = tableIndex(document, table);
        int rowIndex = table.getRows().indexOf(target.row());
        WordTableGrid grid = WordTableGrid.from(table);
        TableExportPlan plan = WordExportPlanner.fallbackFor(tableIndex, table);
        String before = rowText(target.row());
        clearPlannedAnswer(target, plan, grid, rowIndex);
        return !before.equals(rowText(target.row()));
    }

    private static String rowText(XWPFTableRow row) {
        var cells = WordSourceBody.cells(row);
        StringBuilder text = new StringBuilder();
        for (XWPFTableCell cell : cells) { text.append(cell.getText()).append('\u0001'); }
        return text.toString();
    }

    /** 表格行：按计划清掉结论列与备注列里上次写入的值（勾选取消、下拉归位、文字清空）。 */
    private static void clearPlannedAnswer(Target target, TableExportPlan plan, WordTableGrid grid, int rowIndex) {
        List<WordTableGrid.Slot> logical = grid.row(rowIndex);
        if (logical.isEmpty()) { return; }
        Set<Integer> answerCols = new HashSet<>();
        if ("independent_checkbox_cols".equals(plan.strategy())) {
            answerCols.addAll(plan.checkboxCols().values());
        } else if (plan.conclusionCol() >= 0) {
            answerCols.add(plan.conclusionCol());
        }
        if (plan.remarkCol() >= 0) { answerCols.add(plan.remarkCol()); }
        for (int column : answerCols) {
            if (column < 0 || column >= logical.size()) { continue; }
            XWPFTableCell cell = logical.get(column).cell();
            var xml = parse(cell.getCTTc().xmlText());
            List<Element> checks = checkboxes(xml.getDocumentElement());
            List<Element> dropdowns = dropdowns(xml.getDocumentElement());
            if (!checks.isEmpty()) {
                for (Element check : checks) { setCheckbox(check, false); }
                replace(xml, cell.getCTTc());
            } else if (!dropdowns.isEmpty()) {
                // 下拉没有"空选项"原文，清空显示文本并恢复占位提示。
                restoreDropdownPlaceholder(dropdowns.get(0));
                replace(xml, cell.getCTTc());
            } else {
                setCellText(cell, "");
            }
        }
    }

    private static void clearExistingBodyAnswer(XWPFParagraph paragraph) {
        // 循环清理：连续切换结论时可能叠加多行应答，直到没有可清的为止。
        while (clearTrailingAnswerRuns(paragraph) || clearNextAnswerParagraph(paragraph)) { /* repeat */ }
    }

    /** 删除段落末尾"软换行 + 应答行"对应的 run，保留前面的条款原文；返回是否删除。 */
    private static boolean clearTrailingAnswerRuns(XWPFParagraph paragraph) {
        var runs = paragraph.getRuns();
        // WordCraft 重存文档时会把一行应答拆成多个 run。只看最后一个 run 的文本会漏掉
        // "[应答：" + "Comply" + "]" 这类拆行，于是切换结论时旧行清不掉、新行不断追加。
        // 以最后一个 <w:br/> 为界，把后面的文本拼起来判断整行是否为应答。
        int breakRun = -1;
        for (int index = runs.size() - 1; index >= 0; index--) {
            if (runs.get(index).getCTR().sizeOfBrArray() > 0) { breakRun = index; break; }
        }
        if (breakRun < 0) { return false; }
        // WordCraft 还会把 <w:br/> 和应答文本合并进同一个 run（<w:r><w:br/><w:t>[应答：…]</w:t></w:r>）。
        // 此时应答文本在 breakRun 自身里，只从下一个 run 开始拼会漏判，导致旧应答清不掉、新应答追加。
        // 因此先把 breakRun 中"最后一个 <w:br/> 之后"的文本纳入，再拼后续 run。
        StringBuilder trailing = new StringBuilder(textAfterLastBreak(runs.get(breakRun)));
        for (int index = breakRun + 1; index < runs.size(); index++) {
            String value = runs.get(index).text();
            if (value != null) { trailing.append(value); }
        }
        if (!isAnswerLine(trailing.toString())) { return false; }
        XWPFRun breakRunRef = runs.get(breakRun);
        // 原文也可能与换行、应答合并进同一个 run（<w:r><w:t>原文</w:t><w:br/><w:t>[应答：…]</w:t></w:r>）。
        // 此时不能整段删除该 run，否则 br 之前的条款原文会被一起删掉；只删 run 内的应答尾部。
        if (!textBeforeBreak(breakRunRef).isEmpty()) {
            stripRunTailAfterLastBreak(breakRunRef);
            for (int index = runs.size() - 1; index > breakRun; index--) { paragraph.removeRun(index); }
            return true;
        }
        for (int index = runs.size() - 1; index >= breakRun; index--) { paragraph.removeRun(index); }
        return true;
    }

    /** 取单个 run 中最后一个 &lt;w:br/&gt; 之后的文本，避免把换行前的条款原文算进应答行。 */
    private static String textAfterLastBreak(XWPFRun run) {
        var root = parse(run.getCTR().xmlText()).getDocumentElement();
        StringBuilder tail = new StringBuilder();
        boolean afterBreak = false;
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element element)) { continue; }
            String name = local(element);
            if ("br".equals(name)) { tail.setLength(0); afterBreak = true; }
            else if ("t".equals(name) && afterBreak) { tail.append(element.getTextContent()); }
        }
        return tail.toString();
    }

    /** 取单个 run 中第一个 &lt;w:br/&gt; 之前的文本，用于判断原文是否与应答合并进同一 run。 */
    private static String textBeforeBreak(XWPFRun run) {
        var root = parse(run.getCTR().xmlText()).getDocumentElement();
        StringBuilder head = new StringBuilder();
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element element)) { continue; }
            String name = local(element);
            if ("br".equals(name)) { break; }
            else if ("t".equals(name)) { head.append(element.getTextContent()); }
        }
        return head.toString();
    }

    /** 用 XML 游标删除 run 内最后一个 &lt;w:br/&gt; 及其后的应答内容，保留换行前的原文节点。 */
    private static void stripRunTailAfterLastBreak(XWPFRun run) {
        var ctr = run.getCTR();
        var cursor = ctr.newCursor();
        int lastBreakIndex = -1;
        int count = 0;
        try {
            if (cursor.toFirstChild()) {
                do {
                    if (cursor.getName() != null && "br".equals(cursor.getName().getLocalPart())) {
                        lastBreakIndex = count;
                    }
                    count++;
                } while (cursor.toNextSibling());
            }
        } finally { cursor.close(); }
        if (lastBreakIndex < 0) { return; }
        // 从后往前删，避免索引漂移；保留索引小于 lastBreakIndex 的原文节点。
        for (int index = count - 1; index >= lastBreakIndex; index--) {
            var removal = ctr.newCursor();
            try {
                removal.toFirstChild();
                for (int step = 0; step < index; step++) { removal.toNextSibling(); }
                removal.removeXml();
            } finally { removal.close(); }
        }
    }

    /** 紧邻的独立段落若整行是应答，删除该段落，避免回车拆段后残留旧应答；返回是否删除。 */
    private static boolean clearNextAnswerParagraph(XWPFParagraph paragraph) {
        var paragraphs = paragraph.getBody().getParagraphs();
        int index = -1;
        for (int position = 0; position < paragraphs.size(); position++) {
            if (paragraphs.get(position).getCTP() == paragraph.getCTP()) { index = position; break; }
        }
        if (index < 0 || index + 1 >= paragraphs.size()) { return false; }
        XWPFParagraph next = paragraphs.get(index + 1);
        if (!isAnswerLine(next.getText())) { return false; }
        var body = paragraph.getBody();
        if (body instanceof XWPFDocument document) {
            var elements = document.getBodyElements();
            for (int position = 0; position < elements.size(); position++) {
                if (elements.get(position) instanceof XWPFParagraph item && item.getCTP() == next.getCTP()) {
                    document.removeBodyElement(position);
                    return true;
                }
            }
        } else if (body instanceof XWPFTableCell cell) {
            var cellParagraphs = cell.getParagraphs();
            for (int position = 0; position < cellParagraphs.size(); position++) {
                if (cellParagraphs.get(position).getCTP() == next.getCTP()) {
                    cell.removeParagraph(position);
                    return true;
                }
            }
        }
        return false;
    }

    /** 整行是否为应答：系统标记 [应答：...]，或纯结论词（含用户手打）。 */
    private static boolean isAnswerLine(String value) {
        String text = value == null ? "" : value.strip();
        if (text.startsWith("[应答：") && text.endsWith("]")) { return true; }
        return COMPLY.matcher(text).matches()
                || NOT_COMPLY.matcher(text).matches()
                || NOT_APPLICABLE.matcher(text).matches()
                || PARTIAL.matcher(text).matches()
                || "partial comply".equalsIgnoreCase(text)
                || "有条件 comply".equalsIgnoreCase(text);
    }

    private static Columns columns(XWPFTable table, int width) {
        int comply = -1, notComply = -1, partial = -1, remark = -1, conclusion = -1;
        var firstRow = table.getRow(0);
        if (firstRow == null) { return new Columns(-1, -1, -1, -1, -1); }
        var headers = WordSourceBody.cells(firstRow);
        for (int index = 0; index < Math.min(width, headers.size()); index++) {
            String text = normalize(headers.get(index).getText());
            if (text.isEmpty()) { continue; }
            if (NOT_COMPLY.matcher(text).matches() || text.matches("(?i)^(?:not comply|no|不满足)$")) { notComply = index; }
            else if (REMARK.matcher(text).find()) { remark = index; }
            else if (PARTIAL.matcher(text).find()) { partial = index; }
            else if (COMPLY.matcher(text).matches() || text.matches("(?i)^comply$|^yes$")) { comply = index; }
            else if (CONCLUSION.matcher(text).find()) { conclusion = index; }
        }
        return new Columns(comply, notComply, partial, conclusion, remark);
    }

    private static void setIndependentCheckbox(XWPFTableCell cell, boolean checked) {
        var xml = parse(cell.getCTTc().xmlText());
        var checks = checkboxes(xml.getDocumentElement());
        if (checks.isEmpty()) {
            if (checked) { setCellText(cell, "☑"); }
            else if (cell.getText().matches("[☑☒■✓]")) { setCellText(cell, ""); }
            return;
        }
        for (var check : checks) { setCheckbox(check, checked); }
        replace(xml, cell.getCTTc());
    }

    private static int selectCheckbox(List<Element> checks, String mapped, String conclusion) {
        String target = normalize(mapped);
        for (int index = 0; index < checks.size(); index++) {
            if (target.equals(normalize(label(checks.get(index))))) { return index; }
        }
        for (int index = 0; index < checks.size(); index++) {
            if (!target.isEmpty() && normalize(label(checks.get(index))).contains(target)) { return index; }
        }
        for (int index = 0; index < checks.size(); index++) {
            if (matchesConclusion(label(checks.get(index)), conclusion)) { return index; }
        }
        return -1;
    }

    private static void setCheckboxGroup(List<Element> checks, String value) {
        for (var check : checks) {
            String label = normalize(label(check));
            boolean selected = switch (value) {
                case "不满足" -> NOT_COMPLY.matcher(label).matches();
                case "有条件 Comply" -> PARTIAL.matcher(label).find();
                case "不适用" -> NOT_APPLICABLE.matcher(label).find();
                default -> COMPLY.matcher(label).matches();
            };
            setCheckbox(check, selected);
        }
    }

    private static void setCheckbox(Element control, boolean checked) {
        Element properties = child(control, "sdtPr");
        if (properties == null) { return; }
        Element box = child(properties, "checkbox");
        if (box == null) { box = descendant(properties, "checkBox"); }
        if (box != null) {
            Element state = child(box, "checked");
            if (state != null) { setAttribute(state, "val", checked ? "1" : "0"); }
        }
        Element content = child(control, "sdtContent");
        if (content != null) {
            var texts = descendants(content, "t");
            for (int index = 0; index < texts.size(); index++) {
                setText(texts.get(index), index == 0 ? (checked ? "☑" : "☐") : "");
            }
        }
    }

    private static List<Element> listItems(Element control) {
        Element properties = child(control, "sdtPr");
        if (properties == null) { return List.of(); }
        Element list = child(properties, "dropDownList");
        if (list == null) { list = child(properties, "comboBox"); }
        return list == null ? List.of() : descendants(list, "listItem");
    }

    private static int selectDropdown(Element control, String mapped) {
        String target = normalize(mapped);
        var items = listItems(control);
        for (int index = 0; index < items.size(); index++) {
            if (target.equals(normalize(attribute(items.get(index), "displayText")))
                    || target.equals(normalize(attribute(items.get(index), "value")))) { return index; }
        }
        for (int index = 0; index < items.size(); index++) {
            String display = normalize(attribute(items.get(index), "displayText"));
            String value = normalize(attribute(items.get(index), "value"));
            if (!target.isEmpty() && (display.contains(target) || value.contains(target))) { return index; }
        }
        return -1;
    }

    private static void setDropdown(Element control, int selectedIndex) {
        var items = listItems(control);
        if (selectedIndex < 0 || selectedIndex >= items.size()) { return; }
        String display = attribute(items.get(selectedIndex), "displayText");
        String selected = display.isBlank() ? attribute(items.get(selectedIndex), "value") : display;
        Element properties = child(control, "sdtPr");
        Element placeholder = child(properties, "showingPlcHdr");
        if (placeholder != null) { placeholder.getParentNode().removeChild(placeholder); }
        Element content = child(control, "sdtContent");
        if (content == null) { return; }
        var texts = descendants(content, "t");
        if (!texts.isEmpty()) {
            setText(texts.get(0), selected);
            for (int index = 1; index < texts.size(); index++) { setText(texts.get(index), ""); }
        } else {
            Element run = add(content, "r", "http://schemas.openxmlformats.org/wordprocessingml/2006/main");
            Element text = add(run, "t", "http://schemas.openxmlformats.org/wordprocessingml/2006/main");
            setText(text, selected);
        }
    }

    private static void setDropdownLegacy(Element control, String value) {
        int selected = -1;
        var items = listItems(control);
        for (int index = 0; index < items.size(); index++) {
            if (matchesConclusion(attribute(items.get(index), "displayText"), value)
                    || matchesConclusion(attribute(items.get(index), "value"), value)) { selected = index; break; }
        }
        setDropdown(control, selected);
    }

    /** 清空结论下拉：抹掉显示文字（控件显示为空即回到未选/占位态），不触碰列表项定义。 */
    private static void restoreDropdownPlaceholder(Element control) {
        Element content = child(control, "sdtContent");
        if (content == null) { return; }
        var texts = descendants(content, "t");
        for (Element text : texts) { setText(text, ""); }
    }

    private static boolean matchesConclusion(String label, String value) {
        String text = normalize(label);
        return switch (value) {
            case "不满足" -> NOT_COMPLY.matcher(text).matches();
            case "有条件 Comply" -> PARTIAL.matcher(text).find();
            case "不适用" -> NOT_APPLICABLE.matcher(text).find();
            default -> COMPLY.matcher(text).matches();
        };
    }

    private static String conclusion(Note note) {
        return note.conclusion() == null || note.conclusion().isBlank() ? "Comply" : note.conclusion();
    }

    /** 从已回填的批阅稿中读回每条条款当前应答，用于刷新/重进入后右侧回显（含尚未落库的历史应答）。 */
    public record ReadBack(String conclusion, String remark) {}

    private static final List<String> READ_CONCLUSIONS = List.of("Comply", "有条件 Comply", "不满足", "不适用");

    public static Map<String, ReadBack> readAnswers(XWPFDocument document, Map<String, Note> notes) {
        var answers = new LinkedHashMap<String, ReadBack>();
        for (var entry : notes.entrySet()) {
            try {
                Target target = resolveBestEffort(document, entry.getValue());
                if (target == null) { continue; }
                ReadBack answer = target.row() == null ? readBodyParagraph(target.paragraph()) : readTableRow(document, target);
                if (answer != null && answer.conclusion() != null && !answer.conclusion().isBlank()) {
                    answers.put(entry.getKey(), answer);
                }
            } catch (RuntimeException ignored) { /* 单条读回失败不阻塞其余条款 */ }
        }
        return answers;
    }

    private static ReadBack readBodyParagraph(XWPFParagraph paragraph) {
        var xml = parse(paragraph.getCTP().xmlText());
        var root = xml.getDocumentElement();
        var checks = checkboxes(root);
        if (checks.size() > 1) {
            for (Element check : checks) {
                if (isChecked(check)) {
                    String conclusion = conclusionFromLabel(label(check), null);
                    return conclusion == null ? null : new ReadBack(conclusion, "");
                }
            }
            return null;
        }
        var dropdowns = dropdowns(root);
        if (!dropdowns.isEmpty()) {
            String selected = controlText(dropdowns.get(0)).strip();
            if (!selected.isEmpty()) {
                String conclusion = conclusionFromLabel(selected, null);
                return conclusion == null ? null : new ReadBack(conclusion, "");
            }
        }
        String text = paragraph.getText();
        if (text == null) { return null; }
        String[] lines = text.split("\\R");
        for (int index = lines.length - 1; index >= 0; index--) {
            ReadBack parsed = parseAnswerLine(lines[index]);
            if (parsed != null) { return parsed; }
        }
        return null;
    }

    private static ReadBack parseAnswerLine(String value) {
        String line = value == null ? "" : value.strip();
        if (line.isEmpty()) { return null; }
        if (line.startsWith("[应答：") && line.endsWith("]")) {
            String inner = line.substring("[应答：".length(), line.length() - 1).strip();
            if (inner.isEmpty()) { return null; }
            int split = inner.indexOf('：');
            String conclusion = split < 0 ? inner : inner.substring(0, split).strip();
            String remark = split < 0 ? "" : inner.substring(split + 1).strip();
            return new ReadBack(conclusion, remark);
        }
        // 只认系统写入的应答标记。原文条款里单独一行的 "Comply" 等结论词不是应答，
        // 误读会让右侧预填一个用户没选过的结论，再点同值单选时不会触发 onChange、左侧也看不到回填。
        return null;
    }

    private static ReadBack readTableRow(XWPFDocument document, Target target) {
        XWPFTable table = target.row().getTable();
        int tableIndex = tableIndex(document, table);
        if (tableIndex < 0) { return null; }
        int rowIndex = table.getRows().indexOf(target.row());
        if (rowIndex < 0) { return null; }
        TableExportPlan plan = WordExportPlanner.fallbackFor(tableIndex, table);
        if (!plan.usableForDirectWrite()) { return null; }
        WordTableGrid grid = WordTableGrid.from(table);
        List<WordTableGrid.Slot> logical = grid.row(rowIndex);
        if (logical.isEmpty()) { return null; }
        String remark = plan.remarkCol() >= 0 && plan.remarkCol() < logical.size()
                ? logical.get(plan.remarkCol()).cell().getText().strip() : "";
        if ("independent_checkbox_cols".equals(plan.strategy())) {
            for (var entry : plan.checkboxCols().entrySet()) {
                Integer column = entry.getValue();
                if (column == null || column < 0 || column >= logical.size()) { continue; }
                if (cellChecked(logical.get(column).cell())) { return new ReadBack(entry.getKey(), remark); }
            }
            return null;
        }
        int column = plan.conclusionCol();
        if (column < 0 || column >= logical.size()) { return null; }
        XWPFTableCell conclusionCell = logical.get(column).cell();
        var xml = parse(conclusionCell.getCTTc().xmlText());
        var root = xml.getDocumentElement();
        var checks = checkboxes(root);
        if (checks.size() > 1) {
            for (Element check : checks) {
                if (isChecked(check)) {
                    String conclusion = conclusionFromLabel(label(check), plan);
                    return conclusion == null ? null : new ReadBack(conclusion, remark);
                }
            }
            return null;
        }
        var dropdowns = dropdowns(root);
        if (!dropdowns.isEmpty()) {
            String selected = controlText(dropdowns.get(0)).strip();
            String conclusion = conclusionFromLabel(selected, plan);
            return conclusion == null ? null : new ReadBack(conclusion, remark);
        }
        String text = conclusionCell.getText() == null ? "" : conclusionCell.getText().strip();
        if (text.isEmpty()) { return null; }
        String extra = remark;
        if (extra.isEmpty()) {
            int split = text.indexOf('：');
            if (split >= 0) {
                extra = text.substring(split + 1).strip();
                text = text.substring(0, split).strip();
            }
        }
        String conclusion = conclusionFromLabel(text, plan);
        return conclusion == null ? null : new ReadBack(conclusion, extra);
    }

    private static String conclusionFromLabel(String text, TableExportPlan plan) {
        String value = text == null ? "" : text.strip();
        if (value.isEmpty()) { return null; }
        String norm = normalize(value);
        if (plan != null && plan.valueMap() != null) {
            for (var entry : plan.valueMap().entrySet()) {
                String mapped = normalize(entry.getValue());
                if (mapped.isEmpty()) { continue; }
                if (norm.equals(mapped) || (mapped.length() >= 4 && norm.contains(mapped))) { return entry.getKey(); }
            }
        }
        if (NOT_APPLICABLE.matcher(value).find() || norm.equals("na") || norm.equals("n/a")) { return "不适用"; }
        if (NOT_COMPLY.matcher(norm).matches() || norm.equals("notcomply") || norm.equals("noncompliant")) { return "不满足"; }
        if (PARTIAL.matcher(value).find() || norm.equals("partialcomply") || norm.equals("有条件comply")) { return "有条件 Comply"; }
        if (COMPLY.matcher(norm).matches()) { return "Comply"; }
        for (String candidate : READ_CONCLUSIONS) {
            if (matchesConclusion(value, candidate)) { return candidate; }
        }
        return null;
    }

    private static boolean cellChecked(XWPFTableCell cell) {
        var xml = parse(cell.getCTTc().xmlText());
        var checks = checkboxes(xml.getDocumentElement());
        if (!checks.isEmpty()) {
            for (Element check : checks) {
                if (isChecked(check)) { return true; }
            }
            return false;
        }
        String text = cell.getText() == null ? "" : cell.getText();
        return text.contains("☑") || text.contains("☒") || text.contains("■") || text.contains("✓") || text.contains("✔");
    }

    private static boolean isChecked(Element control) {
        Element properties = child(control, "sdtPr");
        Element box = properties == null ? null : child(properties, "checkbox");
        if (box == null && properties != null) { box = descendant(properties, "checkBox"); }
        if (box != null) {
            Element state = child(box, "checked");
            if (state != null) {
                String value = attribute(state, "val");
                if (!value.isBlank()) {
                    return !Set.of("0", "false", "off").contains(value.toLowerCase(Locale.ROOT));
                }
            }
        }
        Element content = child(control, "sdtContent");
        if (content == null) { return false; }
        var text = new StringBuilder();
        appendText(content, text);
        String value = text.toString();
        return value.contains("☑") || value.contains("☒") || value.contains("■") || value.contains("✓") || value.contains("✔");
    }

    private static String controlText(Element control) {
        Element content = child(control, "sdtContent");
        if (content == null) { return ""; }
        var text = new StringBuilder();
        appendText(content, text);
        return text.toString();
    }

    private static String displayConclusion(Note note) {
        return switch (conclusion(note)) {
            case "不满足" -> "Not Comply";
            case "有条件 Comply" -> "Partial Comply";
            case "不适用" -> "N/A";
            default -> "Comply";
        };
    }

    private static void setCellText(XWPFTableCell cell, String value) {
        String text = value == null ? "" : value;
        if (normalize(cell.getText()).equals(normalize(text))) { return; }
        // Apache POI 的 cell.setText() 会追加文本而非替换，需先清空原有段落与 run。
        for (int index = cell.getParagraphs().size() - 1; index > 0; index--) {
            cell.removeParagraph(index);
        }
        XWPFParagraph paragraph = cell.getParagraphs().isEmpty() ? cell.addParagraph() : cell.getParagraphs().get(0);
        for (int index = paragraph.getRuns().size() - 1; index >= 0; index--) {
            paragraph.removeRun(index);
        }
        if (text.isEmpty()) { return; }
        var run = paragraph.createRun();
        String[] lines = text.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            if (index > 0) { run.addBreak(); }
            run.setText(lines[index]);
        }
    }

    private static void appendRemarkParagraph(XWPFTableCell cell, String remark) {
        if (remark.isEmpty() || normalize(cell.getText()).contains(normalize(remark))) { return; }
        cell.addParagraph().createRun().setText(remark);
    }

    private static List<Element> checkboxes(Element root) {
        var result = new ArrayList<Element>();
        for (var control : descendants(root, "sdt")) {
            var properties = child(control, "sdtPr");
            if (properties != null && (child(properties, "checkbox") != null || descendant(properties, "checkBox") != null)) {
                result.add(control);
            }
        }
        return result;
    }

    private static List<Element> dropdowns(Element root) {
        var result = new ArrayList<Element>();
        for (var control : descendants(root, "sdt")) {
            var properties = child(control, "sdtPr");
            if (properties != null && (child(properties, "dropDownList") != null || child(properties, "comboBox") != null)) {
                result.add(control);
            }
        }
        return result;
    }

    private static String label(Element control) {
        StringBuilder text = new StringBuilder();
        for (Node node = control.getNextSibling(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && "sdt".equals(local(element))) { break; }
            appendText(node, text);
        }
        return text.toString();
    }

    private static void relax(XWPFTableRow row) {
        if (row == null || row.getCtRow().getTrPr() == null) { return; }
        for (var height : row.getCtRow().getTrPr().getTrHeightArray()) {
            if (height.isSetHRule()) {
                try { height.setHRule(org.openxmlformats.schemas.wordprocessingml.x2006.main.STHeightRule.AT_LEAST); }
                catch (IllegalArgumentException ignored) { }
            }
        }
    }

    private static org.w3c.dom.Document parse(String xml) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("无法读取 Word 回填 XML", failure);
        }
    }

    private static void replace(org.w3c.dom.Document document, CTTc cell) {
        try { cell.set(CTTc.Factory.parse(serialize(document))); }
        catch (org.apache.xmlbeans.XmlException failure) { throw new IllegalStateException("无法保存 Word 单元格 XML", failure); }
    }

    private static void replace(org.w3c.dom.Document document, CTP paragraph) {
        try { paragraph.set(CTP.Factory.parse(serialize(document))); }
        catch (org.apache.xmlbeans.XmlException failure) { throw new IllegalStateException("无法保存 Word 段落 XML", failure); }
    }

    private static String serialize(org.w3c.dom.Document document) {
        try {
            var transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8");
            var output = new java.io.ByteArrayOutputStream();
            transformer.transform(new javax.xml.transform.dom.DOMSource(document), new javax.xml.transform.stream.StreamResult(output));
            String xml = output.toString(StandardCharsets.UTF_8);
            StringBuilder escaped = new StringBuilder(xml.length());
            xml.codePoints().forEach(code -> escaped.append(code > 127 ? "&#" + code + ";" : String.valueOf((char) code)));
            return escaped.toString();
        } catch (Exception failure) {
            throw new IllegalStateException("无法保存 Word 回填 XML", failure);
        }
    }

    private static List<Element> descendants(Element root, String name) {
        var result = new ArrayList<Element>();
        collect(root, name, result);
        return result;
    }

    private static void collect(Element root, String name, List<Element> result) {
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element element)) { continue; }
            if (name.equals(local(element))) { result.add(element); }
            collect(element, name, result);
        }
    }

    private static Element descendant(Element root, String name) {
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element element)) { continue; }
            if (name.equals(local(element))) { return element; }
            Element found = descendant(element, name);
            if (found != null) { return found; }
        }
        return null;
    }

    private static Element child(Element parent, String name) {
        if (parent == null) { return null; }
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(local(element))) { return element; }
        }
        return null;
    }

    private static Element add(Element parent, String name, String namespace) {
        var element = parent.getOwnerDocument().createElementNS(namespace, "w:" + name);
        parent.appendChild(element);
        return element;
    }

    private static void appendText(Node node, StringBuilder output) {
        if (node.getNodeType() == Node.TEXT_NODE) { output.append(node.getNodeValue()); return; }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) { appendText(child, output); }
    }

    private static void setText(Element element, String value) {
        while (element.hasChildNodes()) { element.removeChild(element.getFirstChild()); }
        element.appendChild(element.getOwnerDocument().createTextNode(value));
    }

    private static void setAttribute(Element element, String name, String value) {
        String namespace = element.getNamespaceURI();
        String prefix = WordRichTextExtractor.W14_NS.equals(namespace) ? "w14" : "w";
        element.setAttributeNS(namespace, prefix + ":" + name, value);
    }

    private static String attribute(Element element, String name) {
        if (element == null) { return ""; }
        for (int index = 0; index < element.getAttributes().getLength(); index++) {
            var item = element.getAttributes().item(index);
            if (name.equals(item.getLocalName()) || name.equals(item.getNodeName().replaceFirst("^.*:", ""))) {
                return item.getNodeValue();
            }
        }
        return "";
    }

    private static String local(Element element) {
        return element.getLocalName() == null ? element.getTagName().replaceFirst("^.*:", "") : element.getLocalName();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("[\\s（）()]", "").toLowerCase(Locale.ROOT);
    }

    private record Target(XWPFParagraph paragraph, XWPFTableRow row, XWPFTableCell cell) {}
    private record Columns(int comply, int notComply, int partial, int conclusion, int remark) {}
}
