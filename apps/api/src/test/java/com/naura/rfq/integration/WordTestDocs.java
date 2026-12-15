package com.naura.rfq.integration;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc;

/** 内存 .docx 构件，供定位/导出单测复用。 */
public final class WordTestDocs {
    public static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    private WordTestDocs() {}

    public static XWPFDocument document() { return new XWPFDocument(); }

    public static XWPFTable table(XWPFDocument document, int rows, int columns) {
        return document.createTable(rows, columns);
    }

    public static void text(XWPFTableCell cell, String value) {
        cell.setText(value);
    }

    public static void gridSpan(XWPFTableCell cell, int span) {
        if (cell.getCTTc().getTcPr() == null) { cell.getCTTc().addNewTcPr(); }
        cell.getCTTc().getTcPr().addNewGridSpan().setVal(BigInteger.valueOf(span));
    }

    public static void vMergeContinue(XWPFTableCell cell) {
        if (cell.getCTTc().getTcPr() == null) { cell.getCTTc().addNewTcPr(); }
        cell.getCTTc().getTcPr().addNewVMerge();
    }

    public static void header(XWPFTableRow row) {
        if (row.getCtRow().getTrPr() == null) { row.getCtRow().addNewTrPr(); }
        row.getCtRow().getTrPr().addNewTblHeader();
    }

    public static void removeCell(XWPFTableRow row, int index) { row.removeCell(index); }

    public static void cellXml(XWPFTableCell cell, String tcInnerXml) throws Exception {
        String xml = "<w:tc xmlns:w=\"" + W + "\">" + tcInnerXml + "</w:tc>";
        cell.getCTTc().set(CTTc.Factory.parse(xml));
    }

    public static byte[] bytes(XWPFDocument document) throws Exception {
        try (var output = new ByteArrayOutputStream()) {
            document.write(output);
            return output.toByteArray();
        }
    }

    public static String dropdownCellXml(String placeholder, String... options) {
        StringBuilder items = new StringBuilder();
        for (int index = 0; index < options.length; index++) {
            items.append("<w:listItem w:displayText=\"").append(options[index])
                    .append("\" w:value=\"").append(index + 1).append("\"/>");
        }
        return "<w:tcPr/><w:p><w:r><w:t>" + placeholder + "</w:t></w:r>"
                + "<w:sdt><w:sdtPr><w:dropDownList>" + items + "</w:dropDownList>"
                + "<w:showingPlcHdr/></w:sdtPr>"
                + "<w:sdtContent><w:p><w:r><w:t>" + placeholder + "</w:t></w:r></w:p></w:sdtContent>"
                + "</w:sdt></w:p>";
    }
}
