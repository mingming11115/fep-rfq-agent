package com.naura.rfq.integration.parse;

import com.naura.rfq.model.parse.RawBlock;
import com.naura.rfq.model.parse.SourceRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 模型返回的 {@code [S编号]} 到原生 {@code (anchor, anchorQuote)} 的严格查表。
 *
 * <p>模型只负责「选哪个编号」，本类负责把编号翻译成原件定位：编号必须真实存在于索引中，
 * 查不到的一律判为无效引用，绝不拿模型改写的正文当定位 quote。
 */
public final class SourceNodeIndex {
    /** 单元格节点编号起点，与正文块编号（0 起递增）保持独立命名空间。 */
    public static final int CELL_SOURCE_BASE = 100_000;

    private final Map<Integer, SourceNode> nodes;
    private final Map<Integer, RawBlock> blocks;
    private final Map<Integer, Integer> owners;

    private SourceNodeIndex(Map<Integer, SourceNode> nodes, Map<Integer, RawBlock> blocks,
                            Map<Integer, Integer> owners) {
        this.nodes = Map.copyOf(nodes);
        this.blocks = Map.copyOf(blocks);
        this.owners = Map.copyOf(owners);
    }

    /** 只用正文块建索引（段落 / 表格行），用于未做单元格编号的调用方与单测。 */
    public static SourceNodeIndex of(List<RawBlock> blocks) {
        return of(blocks, Map.of(), Map.of());
    }

    /**
     * @param blocks     正文块（段落、表格行、图片）
     * @param cellNodes  读取阶段额外标记的表格单元格节点（应答槽位），编号从 {@link #CELL_SOURCE_BASE} 起
     * @param cellOwners 单元格节点编号到所属正文块编号
     */
    public static SourceNodeIndex of(List<RawBlock> blocks, Map<Integer, SourceNode> cellNodes,
                                     Map<Integer, Integer> cellOwners) {
        Map<Integer, SourceNode> nodes = new LinkedHashMap<>();
        Map<Integer, RawBlock> byId = new LinkedHashMap<>();
        Map<Integer, Integer> owners = new LinkedHashMap<>();
        for (RawBlock block : blocks) {
            byId.put(block.index(), block);
            String text = block.text() == null ? "" : block.text();
            nodes.put(block.index(), new SourceNode(block.index(), block.anchor(), text, text, block.isTable()));
            owners.put(block.index(), block.index());
            // 表格行的每个单元格段落本身就是精确可定位节点，按行内顺序挂到同一个行块上。
            int ordinal = 0;
            for (RawBlock.CellParagraphAnchor anchor : safeAnchors(block)) {
                int id = cellId(block.index(), ordinal++);
                nodes.putIfAbsent(id, new SourceNode(id, anchor.anchor(), anchor.text(), anchor.text(), true));
                owners.putIfAbsent(id, block.index());
            }
        }
        if (cellNodes != null) {
            cellNodes.forEach((id, node) -> {
                nodes.put(id, node);
                Integer owner = cellOwners == null ? null : cellOwners.get(id);
                owners.put(id, owner == null ? -1 : owner);
            });
        }
        return new SourceNodeIndex(nodes, byId, owners);
    }

    /** 表格行内单元格段落的便宜编号：行块编号 * 100 + 序号，与 {@link #CELL_SOURCE_BASE} 段不冲突。 */
    public static int cellId(int blockId, int ordinal) {
        return Math.min(CELL_SOURCE_BASE - 1, blockId * 100 + ordinal);
    }

    private static List<RawBlock.CellParagraphAnchor> safeAnchors(RawBlock block) {
        return block.cellParagraphAnchors() == null ? List.of() : block.cellParagraphAnchors();
    }

    public boolean contains(int id) {
        return nodes.containsKey(id);
    }

    public SourceNode node(int id) {
        return nodes.get(id);
    }

    public Map<Integer, SourceNode> nodes() {
        return nodes;
    }

    /** 单元格节点所属的正文块编号；正文块节点返回自身，未知返回 -1。 */
    public int owningBlock(int id) {
        Integer owner = owners.get(id);
        if (owner != null) { return owner; }
        return nodes.containsKey(id) ? id : -1;
    }

    /** 单元格节点编号集合：这些来源不需要被条款「交代」，统计覆盖度时排除。 */
    public Set<Integer> cellNodeIds() {
        return nodes.values().stream().filter(SourceNode::isTableCell).map(SourceNode::id)
                .collect(Collectors.toUnmodifiableSet());
    }

    public RawBlock block(int id) {
        int owner = owningBlock(id);
        return owner < 0 ? null : blocks.get(owner);
    }

    /**
     * 严格查表：返回该编号对应的原生定位。查不到返回 {@code null}。
     *
     * @param quote 模型给出的条款正文，仅用于在行内挑最贴近的原生单元格段落，绝不直接作为 quote 落库
     */
    public SourceRef resolve(int id, String quote) {
        SourceNode node = nodes.get(id);
        if (node == null) {
            return null;
        }
        RawBlock block = block(id);
        if (block == null) {
            return node.sourceRef();
        }
        if (node.isTableCell() && node.anchor() != null && !node.anchor().equals(block.anchor())) {
            return node.sourceRef();
        }
        return block.sourceRefForQuote(quote);
    }
}
