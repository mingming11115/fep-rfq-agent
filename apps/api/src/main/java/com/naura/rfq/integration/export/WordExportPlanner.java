package com.naura.rfq.integration.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.naura.rfq.config.properties.ParseIntegrationProperties;
import com.naura.rfq.integration.parse.ParseHttpClient;
import com.naura.rfq.integration.parse.WordSourceBody;
import com.naura.rfq.integration.parse.WordTableGrid;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * 每张表只调用一次 LLM：读取图例 + 多级逻辑表头 + 首行控件样本，产出严格校验的 TableExportPlan。
 * 未启用 LLM、模型响应非法或调用异常时，一律安全降级为确定性规则，绝不阻断导出。
 */
@Component
public class WordExportPlanner {
    private static final String SYSTEM_PROMPT = """
            你是 RFQ Word 文档应答导出规划器。根据文档填写说明（图例）、表格多级逻辑表头及样张行的控件枚举，
            决定本表如何回填系统标准结论（系统结论固定为 4 种："Comply"、"有条件 Comply"、"不满足"、"不适用"）。

            规则：
            1. 优先遵循文档图例或下拉框/勾选框中的实际缩写与符号（例如 C/PC/NC/NA、Y/P/N、○/△/×、A/B/C、√/×）。
            2. strategy 只能取以下 5 种之一：
               - "independent_checkbox_cols"：存在多个独立的打勾列（如 Comply 列和 Not Comply 列），在 checkboxCols 填逻辑列号。
               - "checkbox_group_col"：单结论列内有多个勾选框选项，conclusionCol 填该逻辑列号，valueMap 填各结论对应的选项标签原文。
               - "dropdown_col"：单结论列内有下拉框，conclusionCol 填该逻辑列号，valueMap 填下拉框 listItem 中最匹配的原文。
               - "text_col"：单结论列为纯文本填写格，conclusionCol 填该逻辑列号，valueMap 填应写入的缩写或文字。
               - "comment_fallback"：该表没有可填写应答的列（如纯参数参考表），应降级为 Word 批注。
            3. 若存在独立的备注/说明/偏离列，remarkCol 填其逻辑列号，否则填 -1。
            4. 所有列号必须为 0 <= col < columnCount 的整数，不得越界。若不确定，将 confidence 设为低于 0.6 或 strategy 设为 "comment_fallback"。
            5. 仅返回严格 JSON 对象，不要输出解释文本。
            """;

    private static final Pattern LEGEND_KEYWORD = Pattern.compile(
            "填写说明|图例|legend|symbol|abbreviation|缩写|符号|comply|c=|pc=|nc=|○|△|×|a=|b=",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGEND_PAIR = Pattern.compile(
            "(?:^|[\\s,，;；、])([A-Za-z○△×√]{1,5})\\s*[=:：]\\s*([^,，;；、\\n]+)");
    private static final Pattern NOT_COMPLY = Pattern.compile("(?i)not[ -]?comply|non[ -]?compliant|不满足|不符合|^n\\/?c$");
    private static final Pattern PARTIAL = Pattern.compile("(?i)partial|conditional|deviation|with comment|有条件|部分");
    private static final Pattern NOT_APPLICABLE = Pattern.compile("(?i)n/?a|not applicable|不适用");
    private static final Pattern REMARK = Pattern.compile("(?i)remark|comment|explanation|deviation|备注|偏离说明|说明");
    private static final Pattern COMPLY = Pattern.compile("(?i)^comply$|^compliant$|^yes$|^y$|^满足$|^完全满足$");
    private static final Pattern CONCLUSION = Pattern.compile("(?i)compliance|comply|应答结论|应答|答复|回复|status|rev");

    private final ParseHttpClient http;
    private final ParseIntegrationProperties properties;
    private final ObjectMapper json;

    public WordExportPlanner(ParseHttpClient http, ParseIntegrationProperties properties, ObjectMapper json) {
        this.http = http;
        this.properties = properties;
        this.json = json;
    }

    public record CellSample(String text, List<String> checkboxLabels, List<String> dropdownOptions) {}
    public record TableSample(int columnCount, List<String> headers, List<List<CellSample>> rows) {}

    /** 一张表的计划 + 供前端确认弹窗展示的多级表头摘要。 */
    public record TablePlan(int tableIndex, String headerSummary, int columnCount, TableExportPlan plan) {}

    /** 对一个文档内的所有顶层表格逐一生成计划；任何异常都退化为规则计划。 */
    public List<TableExportPlan> plan(byte[] docx) {
        return planWithHeaders(docx).stream().map(TablePlan::plan).toList();
    }

    /** 与 {@link #plan} 相同，但额外带上表头摘要与列数，供导出前确认接口返回。 */
    public List<TablePlan> planWithHeaders(byte[] docx) {
        try (var document = new XWPFDocument(new ByteArrayInputStream(docx))) {
            String legend = legendText(document);
            List<TablePlan> plans = new ArrayList<>();
            var tables = document.getTables();
            for (int index = 0; index < tables.size(); index++) {
                XWPFTable table = tables.get(index);
                WordTableGrid grid = WordTableGrid.from(table);
                String headers = String.join(" | ", grid.mergedColumnHeaders(null)).strip();
                if (headers.length() > 120) { headers = headers.substring(0, 120); }
                plans.add(new TablePlan(index, headers, grid.columnCount(), plan(index, table, legend)));
            }
            return plans;
        } catch (Exception failure) {
            return List.of();
        }
    }

    /** 每张表 1 次 LLM 调用；失败/非法一律规则降级。 */
    public TableExportPlan plan(int tableIndex, XWPFTable table, String legendText) {
        WordTableGrid grid = WordTableGrid.from(table);
        TableSample sample = sample(table, grid);
        var config = properties.getLlm();
        if (!properties.llmEnabled() || config == null || config.getModel() == null || config.getModel().isBlank()
                || config.getUrl() == null || config.getUrl().isBlank()) {
            return ruleFallbackPlan(tableIndex, grid, sample, legendText);
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("legendText", legendText == null ? "" : legendText);
            payload.put("tableIndex", tableIndex);
            payload.put("columnCount", grid.columnCount());
            payload.put("mergedHeaders", sample.headers());
            payload.put("samples", sample.rows());
            var request = Map.of("model", config.getModel(), "stream", false, "messages", List.of(
                    Map.of("role", "system", "content", SYSTEM_PROMPT),
                    Map.of("role", "user", "content", json.writeValueAsString(payload))));
            JsonNode response = http.post(config, request, null);
            JsonNode output = http.modelContent(response);
            TableExportPlan parsed = parse(output, tableIndex, grid.columnCount());
            if (parsed == null) { return ruleFallbackPlan(tableIndex, grid, sample, legendText); }
            return parsed;
        } catch (Exception failure) {
            return ruleFallbackPlan(tableIndex, grid, sample, legendText);
        }
    }

    /** 写入阶段未收到外部计划时使用：纯规则，不依赖 LLM。 */
    public static TableExportPlan fallbackFor(int tableIndex, XWPFTable table) {
        WordTableGrid grid = WordTableGrid.from(table);
        return ruleFallbackPlan(tableIndex, grid, sample(table, grid), "");
    }

    public static TableExportPlan ruleFallbackPlan(int tableIndex, WordTableGrid grid, TableSample sample) {
        return ruleFallbackPlan(tableIndex, grid, sample, "");
    }

    public static TableExportPlan ruleFallbackPlan(int tableIndex, WordTableGrid grid, TableSample sample,
                                                   String legendText) {
        Map<String, String> legend = legendValueMap(legendText == null ? "" : legendText);
        List<String> headers = sample.headers();
        int comply = -1, notComply = -1, partial = -1, remark = -1, conclusion = -1;
        for (int col = 0; col < grid.columnCount(); col++) {
            String header = normalize(col < headers.size() ? headers.get(col) : "");
            if (header.isEmpty()) { continue; }
            if (NOT_COMPLY.matcher(header).find()) { notComply = col; }
            else if (REMARK.matcher(header).find()) { remark = col; }
            else if (PARTIAL.matcher(header).find()) { partial = col; }
            else if (COMPLY.matcher(header).matches()) { comply = col; }
            else if (CONCLUSION.matcher(header).find()) { conclusion = col; }
        }
        if (comply >= 0 && notComply >= 0) {
            Map<String, Integer> columns = new LinkedHashMap<>();
            columns.put("Comply", comply);
            if (partial >= 0) { columns.put("有条件 Comply", partial); }
            columns.put("不满足", notComply);
            return new TableExportPlan(tableIndex, "independent_checkbox_cols", -1, remark, columns,
                    legend, "leave_blank", 0.95, "规则识别：存在独立应答勾选列");
        }
        if (conclusion < 0) {
            return new TableExportPlan(tableIndex, "comment_fallback", -1, remark, Map.of(), Map.of(),
                    "leave_blank", 0.2, "规则识别：未检测到应答列，保护原件转批注");
        }
        final int answerCol = conclusion;
        boolean groupCheckboxes = sample.rows().stream().anyMatch(row -> answerCol < row.size()
                && row.get(answerCol).checkboxLabels().size() > 1);
        boolean dropdown = sample.rows().stream().anyMatch(row -> answerCol < row.size()
                && !row.get(answerCol).dropdownOptions().isEmpty());
        String strategy = "text_col";
        Map<String, String> values = new LinkedHashMap<>(legend);
        if (groupCheckboxes) {
            strategy = "checkbox_group_col";
            for (List<CellSample> row : sample.rows()) {
                if (conclusion >= row.size()) { continue; }
                for (String label : row.get(conclusion).checkboxLabels()) {
                    String mapped = conclusionOf(label);
                    if (mapped != null) { values.putIfAbsent(mapped, label.strip()); }
                }
            }
        } else if (dropdown) {
            strategy = "dropdown_col";
            for (List<CellSample> row : sample.rows()) {
                if (conclusion >= row.size()) { continue; }
                for (String option : row.get(conclusion).dropdownOptions()) {
                    String mapped = conclusionOf(option);
                    if (mapped != null) { values.putIfAbsent(mapped, option); }
                }
            }
        }
        values.putIfAbsent("Comply", "Comply");
        values.putIfAbsent("有条件 Comply", "Partial Comply");
        values.putIfAbsent("不满足", "Not Comply");
        values.putIfAbsent("不适用", "N/A");
        return new TableExportPlan(tableIndex, strategy, conclusion, remark, Map.of(), values,
                "leave_blank", 0.9, "规则识别：单应答列，按控件样本与图例回填");
    }

    /** 从文档前 30 段及每张表上方 3 段提取图例/填写说明，限制 1500 字。 */
    static String legendText(XWPFDocument document) {
        StringBuilder result = new StringBuilder();
        Set<XWPFParagraph> seen = new HashSet<>();
        List<IBodyElement> elements = WordSourceBody.elements(document);
        int scanned = 0;
        for (IBodyElement element : elements) {
            if (scanned >= 30) { break; }
            if (element instanceof XWPFParagraph paragraph) {
                scanned++;
                appendLegend(result, seen, paragraph);
            }
        }
        for (int index = 0; index < elements.size(); index++) {
            if (!(elements.get(index) instanceof XWPFTable)) { continue; }
            for (int before = Math.max(0, index - 3); before < index; before++) {
                if (elements.get(before) instanceof XWPFParagraph paragraph) { appendLegend(result, seen, paragraph); }
            }
        }
        String text = result.toString().strip();
        return text.length() <= 1500 ? text : text.substring(0, 1500);
    }

    private static void appendLegend(StringBuilder output, Set<XWPFParagraph> seen, XWPFParagraph paragraph) {
        if (!seen.add(paragraph)) { return; }
        String text = paragraph.getText() == null ? "" : paragraph.getText().strip();
        if (text.isEmpty() || !LEGEND_KEYWORD.matcher(text).find()) { return; }
        if (!output.isEmpty()) { output.append('\n'); }
        output.append(text);
    }

    public static TableSample sample(XWPFTable table, WordTableGrid grid) {
        List<List<CellSample>> rows = new ArrayList<>();
        for (int rowIndex = 0; rowIndex < grid.rowCount() && rows.size() < 2; rowIndex++) {
            if (grid.headerRows().contains(rowIndex) || grid.isSectionDividerRow(rowIndex)) { continue; }
            List<CellSample> cells = new ArrayList<>();
            Set<Integer> physical = new HashSet<>();
            for (WordTableGrid.Slot slot : grid.row(rowIndex)) {
                if (!physical.add(slot.physicalCellIndex())) { continue; }
                cells.add(cellSample(slot.cell()));
            }
            rows.add(cells);
        }
        return new TableSample(grid.columnCount(), grid.mergedColumnHeaders(null), rows);
    }

    private static CellSample cellSample(XWPFTableCell cell) {
        String summary = cell.getText() == null ? "" : cell.getText().strip();
        if (summary.length() > 60) { summary = summary.substring(0, 60); }
        List<String> checks = new ArrayList<>();
        List<String> options = new ArrayList<>();
        var xml = parse(cell.getCTTc().xmlText());
        for (Element control : descendants(xml.getDocumentElement(), "sdt")) {
            Element properties = child(control, "sdtPr");
            if (properties == null) { continue; }
            if (child(properties, "checkbox") != null || descendant(properties, "checkBox") != null) {
                checks.add(label(control).strip());
            }
            Element list = child(properties, "dropDownList");
            if (list == null) { list = child(properties, "comboBox"); }
            if (list != null) {
                for (Element item : descendants(list, "listItem")) {
                    String value = attribute(item, "displayText");
                    if (value.isBlank()) { value = attribute(item, "value"); }
                    if (!value.isBlank()) { options.add(value); }
                }
            }
            Element legacy = child(properties, "ffData");
            if (legacy != null) {
                Element ddList = child(legacy, "ddList");
                if (ddList != null) {
                    for (Element item : descendants(ddList, "listEntry")) {
                        String value = attribute(item, "val");
                        if (!value.isBlank()) { options.add(value); }
                    }
                }
            }
        }
        return new CellSample(summary, List.copyOf(checks), List.copyOf(options));
    }

    private static TableExportPlan parse(JsonNode node, int tableIndex, int columnCount) {
        if (node == null || !node.isObject()) { return null; }
        String strategy = node.path("strategy").asText("");
        if (!TableExportPlan.STRATEGIES.contains(strategy)) { return null; }
        int conclusion = node.hasNonNull("conclusionCol") ? node.path("conclusionCol").asInt(-1) : -1;
        int remark = node.hasNonNull("remarkCol") ? node.path("remarkCol").asInt(-1) : -1;
        if (!validColumn(conclusion, columnCount) || !validColumn(remark, columnCount)) { return null; }
        Map<String, Integer> checkboxCols = new LinkedHashMap<>();
        JsonNode checks = node.path("checkboxCols");
        if (checks.isObject()) {
            checks.fields().forEachRemaining(entry -> {
                int col = entry.getValue().asInt(-1);
                if (!validColumn(col, columnCount)) { checkboxCols.put("\u0000invalid", col); }
                else { checkboxCols.put(entry.getKey(), col); }
            });
        }
        if (checkboxCols.containsKey("\u0000invalid")) { return null; }
        Map<String, String> values = new LinkedHashMap<>();
        JsonNode valueMap = node.path("valueMap");
        if (valueMap.isObject()) {
            valueMap.fields().forEachRemaining(entry -> values.put(entry.getKey(), entry.getValue().asText()));
        }
        if ("independent_checkbox_cols".equals(strategy) && checkboxCols.isEmpty()) { return null; }
        if (!"independent_checkbox_cols".equals(strategy) && !"comment_fallback".equals(strategy)
                && !validColumn(conclusion, columnCount)) { return null; }
        double confidence = node.path("confidence").asDouble(0);
        String behavior = node.path("blankRemarkBehavior").asText("leave_blank");
        String reason = node.path("reason").asText("");
        return new TableExportPlan(tableIndex, strategy, conclusion, remark, checkboxCols, values,
                behavior, confidence, reason);
    }

    private static boolean validColumn(int col, int columnCount) { return col == -1 || col >= 0 && col < columnCount; }

    /** 图例 token -> 系统结论，例如 C=完全满足、PC=部分满足、NC=不满足、A=Fully Comply。 */
    static Map<String, String> legendValueMap(String legend) {
        Map<String, String> result = new LinkedHashMap<>();
        if (legend == null || legend.isBlank()) { return result; }
        var matcher = LEGEND_PAIR.matcher(legend);
        while (matcher.find()) {
            String token = matcher.group(1).strip();
            String conclusion = conclusionOf(matcher.group(2));
            if (conclusion != null && !token.isBlank()) { result.putIfAbsent(token, conclusion); }
        }
        return result;
    }

    /** 把图例/控件标签文字映射到 4 种系统结论；映射不出来返回 null。 */
    static String conclusionOf(String text) {
        String value = normalize(text);
        if (value.isEmpty()) { return null; }
        if (NOT_APPLICABLE.matcher(value).find()) { return "不适用"; }
        if (NOT_COMPLY.matcher(value).find()) { return "不满足"; }
        if (PARTIAL.matcher(value).find()) { return "有条件 Comply"; }
        if (COMPLY.matcher(value).matches() || "yes".equals(value) || "y".equals(value)
                || "true".equals(value) || "√".equals(value) || "○".equals(value)) { return "Comply"; }
        return null;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("[\\s（）()：:/]", "").toLowerCase(Locale.ROOT);
    }

    private static org.w3c.dom.Document parse(String xml) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("无法读取 Word 表格控件 XML", failure);
        }
    }

    private static List<Element> descendants(Element root, String name) {
        List<Element> result = new ArrayList<>();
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

    private static List<Element> checkboxes(Element root) {
        List<Element> result = new ArrayList<>();
        for (Element control : descendants(root, "sdt")) {
            Element properties = child(control, "sdtPr");
            if (properties != null && (child(properties, "checkbox") != null
                    || descendant(properties, "checkBox") != null)) { result.add(control); }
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

    private static void appendText(Node node, StringBuilder output) {
        if (node.getNodeType() == Node.TEXT_NODE) { output.append(node.getNodeValue()); return; }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) { appendText(child, output); }
    }

    private static String attribute(Element element, String name) {
        if (element == null) { return ""; }
        for (int index = 0; index < element.getAttributes().getLength(); index++) {
            Node item = element.getAttributes().item(index);
            if (name.equals(item.getLocalName()) || name.equals(item.getNodeName())
                    || name.equals(item.getNodeName().replaceFirst("^.*:", ""))) { return item.getNodeValue(); }
        }
        return "";
    }

    private static String local(Element element) {
        return element.getLocalName() == null ? element.getTagName().replaceFirst("^.*:", "") : element.getLocalName();
    }
}
