package com.naura.rfq.integration.export;

import com.naura.rfq.integration.export.AnnotatedOriginal.Note;
import com.naura.rfq.integration.parse.WordRichTextExtractor;
import com.naura.rfq.integration.parse.WordSourceBody;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Two-phase, idempotent routing of approved answers into the original Word controls and columns. */
final class WordAnswerWriter {
    private static final Pattern COMPLY = Pattern.compile("(?i)^(?:comply|compliant|yes|满足|完全满足)$");
    private static final Pattern NOT_COMPLY = Pattern.compile("(?i)^(?:not[ -]?comply|non[ -]?compliant|no|不满足|偏离)$");
    private static final Pattern PARTIAL = Pattern.compile("(?i)partial|conditional|deviation|with comment|有条件|部分");
    private static final Pattern NOT_APPLICABLE = Pattern.compile("(?i)n/a|not applicable|不适用");
    private static final Pattern REMARK = Pattern.compile("(?i)remark|comment|explanation|deviation|备注|偏离说明|说明");
    private static final Pattern CONCLUSION = Pattern.compile("(?i)compliance|comply|应答结论|应答|答复|回复|status|rev");

    private WordAnswerWriter() {}

    static void write(XWPFDocument document, List<Note> notes) {
        // Phase A: resolve all source references before any XML mutation can shift quotes.
        var targets = notes.stream().map(note -> target(document, note)).toList();
        // Phase B: route and write using stable row/cell references.
        for (int index = 0; index < targets.size(); index++) {
            var target = targets.get(index);
            relax(target.row());
            Note note = notes.get(index);
            if (note.conclusion() == null || note.conclusion().isBlank()) {
                appendLegacyAnswer(target, note);
            } else if (target.row() != null) {
                writeTableRow(target, note);
            } else {
                writeBodyParagraph(target.paragraph(), note);
            }
        }
    }

    private static Target target(XWPFDocument document, Note note) {
        var paragraph = AnnotatedOriginal.locateWord(document, note, true);
        XWPFTableCell cell = null;
        XWPFTableRow row = null;
        var body = paragraph.getBody();
        if (body instanceof XWPFTableCell current) {
            cell = current;
            row = current.getTableRow();
        }
        return new Target(paragraph, row, cell);
    }

    private static void appendLegacyAnswer(Target target, Note note) {
        XWPFParagraph paragraph = target.row() == null ? target.paragraph()
                : AnnotatedOriginal.redirectToReplyColumn(target.paragraph());
        String answer = note.text() == null ? "" : note.text();
        if (answer.isEmpty() || paragraph.getText().contains(answer)) { return; }
        if (!paragraph.getText().isBlank()) { paragraph.createRun().addBreak(); }
        paragraph.createRun().setText(answer);
    }

    private static void writeTableRow(Target target, Note note) {
        var row = target.row();
        var cells = WordSourceBody.cells(row);
        Columns columns = columns(row.getTable(), cells.size());
        boolean independent = columns.comply >= 0 && columns.notComply >= 0;
        if (independent) {
            int selected = switch (conclusion(note)) {
                case "不满足" -> columns.notComply;
                case "有条件 Comply" -> columns.partial >= 0 ? columns.partial : columns.comply;
                case "不适用" -> -1;
                default -> columns.comply;
            };
            if (selected >= 0 && selected < cells.size()) {
                setIndependentCheckbox(cells.get(selected), true);
                if (columns.partial >= 0 && columns.partial != selected && columns.partial < cells.size()) {
                    setIndependentCheckbox(cells.get(columns.partial), false);
                }
            }
            if (columns.comply >= 0 && columns.comply < cells.size() && columns.comply != selected) {
                setIndependentCheckbox(cells.get(columns.comply), false);
            }
            if (columns.notComply >= 0 && columns.notComply < cells.size() && columns.notComply != selected) {
                setIndependentCheckbox(cells.get(columns.notComply), false);
            }
            writeRemark(cells, columns.remark, note);
            return;
        }
        if (columns.conclusion >= 0 && columns.conclusion < cells.size()) {
            var cell = cells.get(columns.conclusion);
            var xml = parse(cell.getCTTc().xmlText());
            List<Element> checks = checkboxes(xml.getDocumentElement());
            List<Element> dropdowns = dropdowns(xml.getDocumentElement());
            if (checks.size() > 1) {
                setCheckboxGroup(checks, conclusion(note));
                replace(xml, cell.getCTTc());
            } else if (!dropdowns.isEmpty()) {
                setDropdown(dropdowns.get(0), conclusion(note));
                replace(xml, cell.getCTTc());
            } else {
                String value = displayConclusion(note);
                if (columns.remark < 0 && note.remark() != null && !note.remark().isBlank()) {
                    value = value + "：" + note.remark().strip();
                }
                setCellText(cell, value);
            }
            if (columns.remark >= 0) {
                writeRemark(cells, columns.remark, note);
            } else if ((checks.size() > 1 || !dropdowns.isEmpty()) && note.remark() != null && !note.remark().isBlank()) {
                appendRemarkParagraph(cell, note.remark().strip());
            }
            return;
        }
        if (columns.remark >= 0 && columns.remark < cells.size()) {
            String combined = note.remark() == null || note.remark().isBlank()
                    ? displayConclusion(note) : displayConclusion(note) + "：" + note.remark().strip();
            setCellText(cells.get(columns.remark), combined);
            return;
        }
        appendLegacyAnswer(target, note);
    }

    private static void writeRemark(List<XWPFTableCell> cells, int column, Note note) {
        if (column < 0 || column >= cells.size() || column == -1) { return; }
        setCellText(cells.get(column), note.remark() == null ? "" : note.remark());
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
            setDropdown(dropdowns.get(0), conclusion(note));
            replace(xml, paragraph.getCTP());
            return;
        }
        String answer = note.conclusion() == null ? note.text()
                : "[应答：" + note.conclusion() + (note.remark() == null || note.remark().isBlank() ? "" : "：" + note.remark()) + "]";
        if (paragraph.getText().contains(answer)) { return; }
        paragraph.createRun().addBreak();
        paragraph.createRun().setText(answer);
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

    private static void setDropdown(Element control, String value) {
        Element properties = child(control, "sdtPr");
        Element list = child(properties, "dropDownList");
        if (list == null) { list = child(properties, "comboBox"); }
        if (list == null) { return; }
        List<Element> items = descendants(list, "listItem");
        String selected = null;
        for (var item : items) {
            String display = attribute(item, "displayText");
            if (matchesConclusion(display, value)) { selected = display.isBlank() ? attribute(item, "value") : display; break; }
        }
        if (selected == null) { return; }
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
