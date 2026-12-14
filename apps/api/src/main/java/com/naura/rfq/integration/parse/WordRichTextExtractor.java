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
        return new RichText(semantic.toString().strip(), clean.toString().strip(), bestAnchor.toString().strip(),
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
            if ("r".equals(name)) {
                String text = runText(element);
                if (text.isEmpty()) { continue; }
                boolean deleted = struck(element);
                if (deleted) {
                    semantic.append("~~").append(text).append("~~");
                    resetAnchor(anchor, bestAnchor);
                } else {
                    semantic.append(text);
                    clean.append(text);
                    anchor.append(text);
                    rememberAnchor(anchor, bestAnchor);
                }
            } else if ("del".equals(name)) {
                String text = text(element);
                semantic.append("~~").append(text).append("~~");
                resetAnchor(anchor, bestAnchor);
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
            resetAnchor(anchor, bestAnchor);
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
            String selected = content == null ? "" : text(content).strip();
            if (child(properties, "showingPlcHdr") != null) { selected = ""; }
            controls.add(new ControlInfo(kind, tag, "", false, selected, List.copyOf(options)));
            semantic.append(selected.isEmpty() ? "[下拉未选]" : "[下拉选值: " + selected + "]");
            if (!selected.isEmpty()) {
                clean.append(selected);
                anchor.append(selected);
                rememberAnchor(anchor, bestAnchor);
            } else { resetAnchor(anchor, bestAnchor); }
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
