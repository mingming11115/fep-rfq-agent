package com.naura.rfq.integration.parse;

import com.naura.rfq.model.parse.SourceRef;

/**
 * 一个可被模型引用的原生 Word 节点：{@code id} 即模型输入里的 {@code [S编号]}。
 *
 * <p>{@code anchor} / {@code anchorQuote} 必须来自 OOXML 原样解析结果，绝不能由模型改写的文本回填，
 * 前端 wordcraft 依赖这一对值滚屏高亮。表格单元格节点（{@code isTableCell = true}）指向应答槽位本身，
 * 供模型用 {@code answerSlotId} 精确表达「这里可以打勾/选下拉/填文字」。
 */
public record SourceNode(int id, String anchor, String anchorQuote, String semanticText, boolean isTableCell) {

    public SourceRef sourceRef() {
        return new SourceRef(anchor, anchorQuote == null ? "" : anchorQuote);
    }
}
