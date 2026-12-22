package com.naura.rfq.integration.parse;

import static com.naura.rfq.integration.WordTestDocs.document;
import static com.naura.rfq.integration.WordTestDocs.gridSpan;
import static com.naura.rfq.integration.WordTestDocs.header;
import static com.naura.rfq.integration.WordTestDocs.removeCell;
import static com.naura.rfq.integration.WordTestDocs.table;
import static com.naura.rfq.integration.WordTestDocs.text;
import static com.naura.rfq.integration.WordTestDocs.vMergeContinue;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

class WordTableGridTest {

    @Test
    void expandsMultiLevelHeadersGridSpanVMergeAndSectionDivider() {
        XWPFTable table = table(document(), 5, 4);
        // 第 0 行：技术规格(gridSpan=2) + 应答情况(gridSpan=2)
        var row0 = table.getRow(0);
        removeCell(row0, 3);
        removeCell(row0, 1);
        text(row0.getCell(0), "技术规格");
        text(row0.getCell(1), "应答情况");
        gridSpan(row0.getCell(0), 2);
        gridSpan(row0.getCell(1), 2);
        header(row0);
        // 第 1 行：项目 | 规格 | Comply | Not Comply
        var row1 = table.getRow(1);
        String[] names = {"项目", "规格", "Comply", "Not Comply"};
        for (int index = 0; index < names.length; index++) { text(row1.getCell(index), names[index]); }
        header(row1);
        // 第 2 行：数据行，两个应答单元格带可辨认文本
        var row2 = table.getRow(2);
        text(row2.getCell(0), "均匀性");
        text(row2.getCell(1), "≤2.5%");
        text(row2.getCell(2), "Comply 单元格");
        text(row2.getCell(3), "Not Comply 单元格");
        // 第 3 行：列 0 为 vMerge 续接
        var row3 = table.getRow(3);
        text(row3.getCell(1), "真空度");
        text(row3.getCell(2), "另一 Comply 单元格");
        text(row3.getCell(3), "另一 Not Comply 单元格");
        vMergeContinue(row3.getCell(0));
        // 第 4 行：全宽章节分隔行（单物理单元格 gridSpan=4）
        var row4 = table.getRow(4);
        removeCell(row4, 3);
        removeCell(row4, 2);
        removeCell(row4, 1);
        text(row4.getCell(0), "附录");
        gridSpan(row4.getCell(0), 4);

        WordTableGrid grid = WordTableGrid.from(table);

        assertThat(grid.columnCount()).isEqualTo(4);
        assertThat(grid.mergedColumnHeaders(null)).containsExactly(
                "技术规格 / 项目", "技术规格 / 规格", "应答情况 / Comply", "应答情况 / Not Comply");
        assertThat(grid.row(2)).hasSize(4);
        assertThat(grid.row(2).get(2).cell().getText()).isEqualTo("Comply 单元格");
        assertThat(grid.row(2).get(3).cell().getText()).isEqualTo("Not Comply 单元格");
        assertThat(grid.logicalColumnOf(2, WordSourceBody.cells(row2).get(2))).isEqualTo(2);
        assertThat(grid.logicalColumnOf(2, WordSourceBody.cells(row2).get(3))).isEqualTo(3);
        assertThat(grid.row(3).get(0).vMergeContinued()).isTrue();
        assertThat(grid.isSectionDividerRow(4)).isTrue();
        assertThat(grid.isSectionDividerRow(2)).isFalse();
        // 段首跨 2 列的两个逻辑槽位指向同一物理单元格。
        assertThat(grid.row(0).get(0).cell()).isSameAs(grid.row(0).get(1).cell());
        assertThat(grid.row(0).get(2).cell()).isSameAs(grid.row(0).get(3).cell());
        assertThat(List.of("技术规格", "应答情况")).containsExactly(
                grid.row(0).get(0).cell().getText(), grid.row(0).get(2).cell().getText());
    }
}
