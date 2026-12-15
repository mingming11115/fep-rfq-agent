package com.naura.rfq.integration.parse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFNumbering;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Extracts semantic, clean and source-anchor views from one Word paragraph. */
public class WordRichTextExtractor {
    public static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    public static final String W14_NS = "http://schemas.microsoft.com/office/word/2010/wordml";

    public record RichText(String semanticText, String cleanValidText, String anchorQuote, String paraId,
            List<ControlInfo> controls) {}
    public record ControlInfo(String kind, String tag, String label, boolean checked, String selectedValue,
            List<String> options) {}

    private final XWPFDocument document;
    private final XWPFNumbering numbering;
    private final Map<Integer, int[]> counters = new HashMap<>();

    public WordRichTextExtractor(XWPFDocument document) {
        this.document = document;
        this.numbering = document.getNumbering();
    }

    public RichText read(XWPFParagraph paragraph) {
        StringBuilder semantic = new StringBuilder();
        StringBuilder clean = new StringBuilder();
        StringBuilder anchor = new StringBuilder();
        StringBuilder bestAnchor = new StringBuilder();
        List<ControlInfo> controls = new ArrayList<>();
        String number = number(paragraph);
        if (!number.isEmpty()) {
            semantic.append(number).append(' ');
            clean.append(number).append(' ');
        }
        Element xml = (Element) paragraph.getCTP().getDomNode();
        readNode(xml, semantic, clean, anchor, bestAnchor, controls);
        return new RichText(semantic.toString().strip(), clean.toString().strip(), anchorQuote(bestAnchor),
                attribute(xml, "paraId").isBlank() ? null : attribute(xml, "paraId"), List.copyOf(controls));
    }

    private void readNode(Node node, StringBuilder semantic, StringBuilder clean, StringBuilder anchor,
            StringBuilder bestAnchor, List<ControlInfo> controls) {
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) { continue; }
            String name = localName(element);
            if ("pPr".equals(name) || "rPr".equals(name) || "sdtPr".equals(name) || "bookmarkStart".equals(name)
                    || "bookmarkEnd".equals(name) || "proofErr".equals(name) || "commentRangeStart".equals(name)
                    || "commentRangeEnd".equals(name) || "commentReference".equals(name)) { continue; }
            if ("drawing".equals(name) || "pict".equals(name) || "txbxContent".equals(name)) {
                // 文本框文字进入语义/净文本，但不进入 anchorQuote，避免破坏原文定位。
                readTextboxes(element, semantic, clean);
                continue;
            }
            if ("r".equals(name)) {
                String text = runText(element);
                if (!text.isEmpty()) {
                    boolean deleted = struck(element);
                    if (deleted) {
                        // 5.5-2 样式删除线：wordcraft 的 para.text 原样保留该类文字，
                        // anchorQuote 必须同步保留，避免高亮句子被截断；业务文本仍以 ~~ 标记剔除。
                        semantic.append("~~").append(text).append("~~");
                        anchor.append(text);
                        rememberAnchor(anchor, bestAnchor);
                    } else {
                        semantic.append(text);
                        clean.append(text);
                        anchor.append(text);
                        rememberAnchor(anchor, bestAnchor);
                    }
                }
                // 文本框通常嵌在 run 的 w:drawing / w:pict 内，需要单独递归读取。
                readTextboxes(element, semantic, clean);
            } else if ("del".equals(name)) {
                // 5.5-1 审阅删除 delText：wordcraft 的 para.text 原样保留并拼成 500800，
                // anchorQuote 同步保留；cleanValidText 仍剔除删除文字。
                String text = text(element);
                semantic.append("~~").append(text).append("~~");
                anchor.append(text);
                rememberAnchor(anchor, bestAnchor);
            } else if ("p".equals(name) || "xml-fragment".equals(name) || "ins".equals(name) || "smartTag".equals(name) || "customXml".equals(name)
                    || "sdtContent".equals(name) || "hyperlink".equals(name) || "fldSimple".equals(name)) {
                readNode(element, semantic, clean, anchor, bestAnchor, controls);
            } else if ("sdt".equals(name)) {
                readControl(element, semantic, clean, anchor, bestAnchor, controls);
            } else if ("sym".equals(name)) {
                String symbol = symbolText(element);
                semantic.append(symbol);
                if (symbol.startsWith("[")) { resetAnchor(anchor, bestAnchor); }
                else { clean.append(symbol); anchor.append(symbol); rememberAnchor(anchor, bestAnchor); }
            }
        }
    }

    /** 递归读取 drawing / pict 下的 w:txbxContent 文本框段落；不改动 anchor 缓冲。 */
    private static void readTextboxes(Element node, StringBuilder semantic, StringBuilder clean) {
        for (Element box : textboxContents(node)) {
            StringBuilder text = new StringBuilder();
            for (Element paragraph : descendants(box, "p")) {
                String value = text(paragraph).strip();
                if (value.isEmpty()) { continue; }
                if (!text.isEmpty()) { text.append(' '); }
                text.append(value);
            }
            if (text.isEmpty()) { continue; }
            semantic.append("[文本框:").append(text).append(']');
            clean.append(text);
        }
    }

    private static List<Element> textboxContents(Element node) {
        List<Element> result = new ArrayList<>();
        if ("txbxContent".equals(localName(node))) { result.add(node); }
        collectTextboxes(node, result);
        return result;
    }

    private static void collectTextboxes(Element root, List<Element> result) {
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) { continue; }
            if ("txbxContent".equals(localName(element))) { result.add(element); }
            collectTextboxes(element, result);
        }
    }

    private static List<Element> descendants(Element root, String name) {
        List<Element> result = new ArrayList<>();
        collectDescendants(root, name, result);
        return result;
    }

    private static void collectDescendants(Element root, String name, List<Element> result) {
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) { continue; }
            if (name.equals(localName(element))) { result.add(element); }
            collectDescendants(element, name, result);
        }
    }

    private void readControl(Element control, StringBuilder semantic, StringBuilder clean, StringBuilder anchor,
            StringBuilder bestAnchor, List<ControlInfo> controls) {
        Element properties = child(control, "sdtPr");
        Element content = child(control, "sdtContent");
        if (properties == null) {
            if (content != null) { readNode(content, semantic, clean, anchor, bestAnchor, controls); }
            return;
        }
        Element checkbox = child(properties, "checkbox");
        String tag = value(child(properties, "tag"), "val");
        if (tag.isBlank()) { tag = value(child(properties, "alias"), "val"); }
        if (checkbox != null) {
            Element checked = child(checkbox, "checked");
            boolean state = truthy(value(checked, "val"));
            controls.add(new ControlInfo("checkbox_sdt", tag, "", state, "", List.of()));
            semantic.append(state ? "[已勾选]" : "[未勾选]");
            // 5.5-3 勾选框：w:sdtContent 内的 ☒/☐ 就在 wordcraft 的 para.text 中，
            // anchorQuote 必须保留，否则整句被控件截断。业务文本仍输出勾选状态。
            // 只取 <w:t> 文本，避免把 XML 格式化缩进（裸空白节点）混入 anchorQuote。
            anchor.append(content == null ? "" : runTexts(content));
            rememberAnchor(anchor, bestAnchor);
            return;
        }
        Element dropdown = child(properties, "dropDownList");
        String kind = "dropdown_sdt";
        if (dropdown == null) { dropdown = child(properties, "comboBox"); kind = "combo_sdt"; }
        if (dropdown != null) {
            List<String> options = new ArrayList<>();
            for (Node item = dropdown.getFirstChild(); item != null; item = item.getNextSibling()) {
                if (item instanceof Element element && "listItem".equals(localName(element))) {
                    String display = attribute(element, "displayText");
                    options.add(display.isBlank() ? attribute(element, "value") : display);
                }
            }
            // 5.5-4 下拉框：sdtContent 内的显示文字（含 showingPlcHdr 占位符）就在
            // wordcraft 的 para.text 中，rawDisplay 原样进入 anchorQuote；
            // showingPlcHdr 仅影响业务 selected（置空 → [下拉未选]），不截断定位文本。
            String rawDisplay = content == null ? "" : runTexts(content).strip();
            anchor.append(rawDisplay);
            rememberAnchor(anchor, bestAnchor);
            String selected = rawDisplay;
            if (child(properties, "showingPlcHdr") != null) { selected = ""; }
            controls.add(new ControlInfo(kind, tag, "", false, selected, List.copyOf(options)));
            semantic.append(selected.isEmpty() ? "[下拉未选]" : "[下拉选值: " + selected + "]");
            if (!selected.isEmpty()) {
                clean.append(selected);
            }
            return;
        }
        Element field = child(properties, "ffData");
        if (field != null) {
            Element legacyCheckbox = child(field, "checkBox");
            if (legacyCheckbox != null) {
                Element checked = child(legacyCheckbox, "checked");
                Element fallback = child(legacyCheckbox, "default");
                boolean state = checked != null
                        ? (value(checked, "val").isEmpty() || truthy(value(checked, "val")))
                        : (fallback != null && truthy(value(fallback, "val")));
                controls.add(new ControlInfo("checkbox_ff", tag, "", state, "", List.of()));
                semantic.append(state ? "[已勾选]" : "[未勾选]");
                resetAnchor(anchor, bestAnchor);
                return;
            }
            Element legacyDropdown = child(field, "ddList");
            if (legacyDropdown != null) {
                List<String> options = new ArrayList<>();
                for (Node item = legacyDropdown.getFirstChild(); item != null; item = item.getNextSibling()) {
                    if (item instanceof Element element && "listEntry".equals(localName(element))) {
                        options.add(value(element, "val"));
                    }
                }
                int index = parseIndex(value(child(legacyDropdown, "result"), "val"));
                String selected = index >= 0 && index < options.size() ? options.get(index) : "";
                controls.add(new ControlInfo("dropdown_ff", tag, "", false, selected, List.copyOf(options)));
                semantic.append(selected.isEmpty() ? "[下拉未选]" : "[下拉选值: " + selected + "]");
                if (!selected.isEmpty()) { clean.append(selected); anchor.append(selected); rememberAnchor(anchor, bestAnchor); }
                else { resetAnchor(anchor, bestAnchor); }
                return;
            }
        }
        if (content != null) { readNode(content, semantic, clean, anchor, bestAnchor, controls); }
    }

    private String number(XWPFParagraph paragraph) {
        BigInteger numId = paragraph.getNumID(), level = paragraph.getNumIlvl();
        if (numbering == null || numId == null || level == null || numId.signum() <= 0) { return ""; }
        int depth = Math.min(level.intValue(), 8);
        int[] values = counters.computeIfAbsent(numId.intValue(), ignored -> new int[depth + 1]);
        if (values.length <= depth) {
            int[] expanded = new int[depth + 1];
            System.arraycopy(values, 0, expanded, 0, values.length);
            values = expanded;
            counters.put(numId.intValue(), values);
        }
        values[depth]++;
        for (int index = depth + 1; index < values.length; index++) { values[index] = 0; }
        var num = numbering.getNum(numId);
        var abstractNum = num == null ? null : numbering.getAbstractNum(num.getCTNum().getAbstractNumId().getVal());
        if (abstractNum == null) { return ""; }
        var xml = abstractNum.getCTAbstractNum();
        for (var lvl : xml.getLvlArray()) {
            if (lvl.getIlvl().intValue() != depth || lvl.getNumFmt() == null) { continue; }
            if ("bullet".equals(lvl.getNumFmt().getVal().toString())) { return "•"; }
            String pattern = lvl.getLvlText() == null ? "%" + (depth + 1) : lvl.getLvlText().getVal();
            StringBuilder result = new StringBuilder();
            for (int index = 0; index < pattern.length(); index++) {
                if (pattern.charAt(index) == '%' && index + 1 < pattern.length()
                        && Character.isDigit(pattern.charAt(index + 1))) {
                    int target = Character.digit(pattern.charAt(++index), 10) - 1;
                    result.append(target <= depth ? values[target] : 1);
                } else { result.append(pattern.charAt(index)); }
            }
            return result.toString();
        }
        return "";
    }

    /** 递归收集元素内所有 <w:t>/<w:delText> 文本，忽略 XML 格式化产生的裸空白节点。 */
    private static String runTexts(Element element) {
        StringBuilder text = new StringBuilder();
        collectRunTexts(element, text);
        return text.toString();
    }

    private static void collectRunTexts(Element parent, StringBuilder text) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) { continue; }
            String name = localName(element);
            if ("t".equals(name) || "delText".equals(name)) { text.append(nodeText(element)); }
            else if ("tab".equals(name)) { text.append('\t'); }
            else if ("br".equals(name) || "cr".equals(name)) { text.append('\n'); }
            else if ("noBreakHyphen".equals(name)) { text.append('‑'); }
            else if ("softHyphen".equals(name)) { text.append('\u00ad'); }
            else if (!"rPr".equals(name) && !"sdtPr".equals(name) && !"pPr".equals(name)) {
                collectRunTexts(element, text);
            }
        }
    }

    private static String runText(Element run) {
        StringBuilder text = new StringBuilder();
        for (Node child = run.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) { continue; }
            String name = localName(element);
            if ("t".equals(name) || "delText".equals(name)) { text.append(nodeText(element)); }
            else if ("tab".equals(name)) { text.append('\t'); }
            else if ("br".equals(name) || "cr".equals(name)) { text.append('\n'); }
            else if ("noBreakHyphen".equals(name)) { text.append('‑'); }
            else if ("softHyphen".equals(name)) { text.append('\u00ad'); }
            else if ("sym".equals(name)) { text.append(symbolText(element)); }
        }
        return text.toString();
    }

    private static String symbolText(Element symbol) {
        String character = attribute(symbol, "char").toUpperCase(Locale.ROOT);
        if (character.matches("F0FE|F0FD|00FE")) { return "[已勾选]"; }
        if (character.matches("F0A8|F06F|00A8")) { return "[未勾选]"; }
        String text = nodeText(symbol);
        return text.matches("[☑☒■]") ? "[已勾选]" : text.matches("[☐□]") ? "[未勾选]" : text;
    }

    private static boolean struck(Element run) {
        Element properties = child(run, "rPr");
        if (properties == null) { return false; }
        Element strike = child(properties, "strike");
        if (strike != null) {
            String value = attribute(strike, "val");
            if (!value.matches("(?i)false|0|off")) { return true; }
        }
        return child(properties, "dstrike") != null;
    }

    /**
     * anchorQuote 必须 1:1 贴合 wordcraft 的 para.text。wordcraft 把 \r\n\t 都视作空白，
     * 这里把这些控制空白规整为普通空格，但保留原文连续空格（如 1.4 的四个空格），
     * 只 strip 首尾，确保定位文本连贯且不被控件/删除线截断。
     */
    private static String anchorQuote(StringBuilder best) {
        return best.toString().replaceAll("[\\r\\n\\t]+", " ").strip();
    }

    private static void resetAnchor(StringBuilder anchor, StringBuilder best) {
        anchor.setLength(0);
    }

    private static void rememberAnchor(StringBuilder anchor, StringBuilder best) {
        if (anchor.length() > best.length()) { best.setLength(0); best.append(anchor); }
    }

    private static String text(Element element) {
        StringBuilder result = new StringBuilder();
        appendText(element, result);
        return result.toString();
    }

    private static void appendText(Node node, StringBuilder result) {
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                result.append(child.getNodeValue());
            } else if (child instanceof Element element) {
                String name = localName(element);
                if ("t".equals(name) || "delText".equals(name)) {
                    for (Node text = element.getFirstChild(); text != null; text = text.getNextSibling()) {
                        if (text.getNodeType() == Node.TEXT_NODE || text.getNodeType() == Node.CDATA_SECTION_NODE) {
                            result.append(text.getNodeValue());
                        }
                    }
                }
                else if ("tab".equals(name)) { result.append('\t'); }
                else if ("br".equals(name) || "cr".equals(name)) { result.append('\n'); }
                else if (!"pPr".equals(name) && !"sdtPr".equals(name) && !"rPr".equals(name)) { appendText(element, result); }
            }
        }
    }

    private static Element child(Element parent, String name) {
        if (parent == null) { return null; }
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(localName(element))) { return element; }
        }
        return null;
    }

    private static String nodeText(Node node) {
        StringBuilder result = new StringBuilder();
        appendText(node, result);
        return result.toString();
    }

    private static String localName(Element element) {
        String name = element.getLocalName();
        return name == null ? element.getTagName().replaceFirst("^.*:", "") : name;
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

    private static String value(Element element, String name) { return attribute(element, name); }

    private static int parseIndex(String value) {
        if (value == null || !value.strip().matches("\\d{1,6}")) { return -1; }
        return Integer.parseInt(value.strip());
    }

    private static boolean truthy(String value) { return value.matches("(?i)1|true|on"); }
}
