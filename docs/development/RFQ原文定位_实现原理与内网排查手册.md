# RFQ 原文定位：实现原理、内网排查与代码落地手册

> 版本：1.0 ｜ 日期：2026-12-24 ｜ 适用：后端 / 前端 / 部署 / 测试 / 内网实施
> 基线：外网 `feat/rfq-pipeline-upgrade` = `7776bb2`（`origin/master` = `367b7f4`），12 条 `flat/*` 平开分支
> 关联文档：`docs/rfq-model-driven-locator-export-spec.md`（改造规格书）、`docs/architecture/RFQ解析与条款抽取技术方案.md`、`合并追踪清单.md`
>
> **说明**：本手册描述的是当前外网仓库的完整实现。内网 master 已与外网分流、且带有内网自己的后端改动，本文所有「内网」章节均为**差异比对与排查方法**，不假定内网具体代码内容；请以第 7 章的检查命令实测确认。

---

## 0. 一分钟结论（先看这里）

现在的原文定位不是「拿模型输出的原文去全文搜」，而是四段式闭环：

1. **代码编号**：后端读 OOXML，给每个段落 / 表格行 / 单元格 / 图片分配结构锚点 `anchor` 和唯一编号 `[S编号]`，建立 `id → (anchor, anchorQuote)` 索引；
2. **模型决策**：模型只输出「选哪个编号」（`primarySourceId` / `supportingSourceIds` / `answerSlotId`），**不负责给定位文本**；
3. **代码查表**：后端严格按编号查表得原生 `SourceRef(anchor, quote)`，JSON 落库 `requirement.source_refs_json`；
4. **编辑器高亮**：前端把 `sourceRefs` 下发给 WordCraft WASM，WASM 按 `anchor` 直接选中整个段落 / 单元格 / 行结构范围（或在该范围内按 `quote` 字面匹配），滚屏高亮并回传状态。

**内网「定位有问题」最高频的 5 个原因**（按顺序查）：

| # | 原因 | 典型症状 | 对应分支 / 检查 |
|---|---|---|---|
| 1 | 后端没合 `flat/06-source-node-grid`，没有 `SourceNodeIndex` / `source_refs_json` | 全部条款只能按引文模糊匹配，复杂表格/控件定位不准 | 第 6.2、7.2 节 |
| 2 | 数据库没跑 `RFQ_MIGRATION_V22`，`requirement` 无 `source_refs_json` 列 | 接口 500 / `sourceRefs` 永远为 null | 第 6.4、8.2 节 |
| 3 | 前端只合了 `flat/03-locator-frontend`，没合 `flat/08-wordcraft-wasm` | 双锚点精确命中退化为文本匹配（合并追踪清单明确列为降级项） | 第 6.2、7.5 节 |
| 4 | WASM / `original-comments.js` / `build.json` 未随前端一起部署 | 页面能开、批注能用，但 `locate` 返回 `unsupported` 或无高亮 | 第 6.5、7.5 节 |
| 5 | 批阅稿与原件结构漂移，或 `anchorQuote` 与 wordcraft 渲染口径不一致 | `missing` / `ambiguous`，修订删除线、勾选框、下拉框处高亮不全 | 第 5、7.6、8.6 节 |

---

## 1. 术语与数据契约

### 1.1 术语表

| 术语 | 含义 |
|---|---|
| `anchor` | OOXML 结构路径，定位的**主依据**，如 `body/7/r3/c2/0` |
| `anchorQuote` | 与 wordcraft 内部 `para.text` **1:1 对齐**的定位文本，定位的**辅依据** |
| `semanticText` / `cleanValidText` | 业务文本：带 `~~删除线~~`、`[已勾选]` 等标记 / 剔除作废内容的净文本。**绝不用于定位** |
| `[S编号]` | 注入临时 DOCX 的唯一标记经 markitdown 转换后的模型可见 ID |
| `SourceRef` | 最终定位对 `(anchor, quote)`，落库为 `requirement.source_refs_json`（JSON 数组） |
| `SourceNode` / `SourceNodeIndex` | 编号到原生定位的查表索引，模型只选编号、后端只查表 |
| `sourceIndex` 参数 | `locate(id, sourceIndex)` 选用第几个 `SourceRef`（主定位 / 补充定位 / 答复槽位） |
| 批阅稿 | `/documents/{id}/download?kind=review` 得到的 DOCX，WordCraft 实际打开的文件；原件 `source.docx` 用于解析 |

### 1.2 anchor 语法规范（必须严格遵守）

```
body/3                      正文第 3 个块（段落或表格）
body/5/r2                   第 5 个表格的第 2 行
body/5/r2/c1                该行第 1 个物理单元格（应答槽位常用）
body/5/r2/c1/0              该单元格内第 0 个段落（模型路径最精细的定位）
body/5/r2/c1/0/image-0      该段落内第 0 张图片
footnote/0/3                第 0 个脚注内第 3 个块
endnote/0/3                 第 0 个尾注内第 3 个块
selection:word:2/0:5-2/0:9  划选范围（PDF 侧为 selection:page:N）
page-3/mineru-0             PDF/MinerU 页-块锚点
```

WordCraft `host_source_matches()` 的解析规则（`wordcraft-classic-comments.patch` L447-495）：
- 首段决定 story：`body` / `footnote` / `endnote`；脚注尾注按顺序取第 N 个 part；
- 后续段 `trim_start_matches(['r','c'])` 后转 `u32`，拼成 `Path`；
- 路径深度按 `% 3` 判断：段落级路径为 `[block]`，表格嵌套为 `table, row, cell, block` 循环；`host_anchor_range()` 用 `depth % 3` 推出覆盖的段落深度（L533-546）；
- `image-` 段特殊处理为内联对象位置；
- **无效 anchor 直接返回 `unsupported`**，不降级为全文搜索。

### 1.3 核心数据结构

```java
// apps/api/src/main/java/com/naura/rfq/model/parse/SourceRef.java
public record SourceRef(String anchor, String quote) {
    public static String encode(List<SourceRef> refs);   // 写 requirement.source_refs_json
    public static List<SourceRef> decode(String stored); // 读，null 返回 null
}

// apps/api/src/main/java/com/naura/rfq/integration/parse/SourceNode.java
public record SourceNode(int id, String anchor, String anchorQuote,
                         String semanticText, boolean isTableCell) {
    public SourceRef sourceRef() {
        return new SourceRef(anchor, anchorQuote == null ? "" : anchorQuote);
    }
}
```

`RawBlock`（`model/parse/RawBlock.java`）中与定位相关的字段：

| 字段 | 用途 |
|---|---|
| `anchor` | 块级结构锚点 |
| `text` | 业务文本（表格行按 ` \| ` 拼接） |
| `anchorQuote` | 段落级 wordcraft 口径定位文本（规则路径使用） |
| `rowAnchorQuotes` | 表格每行按空格拼接的定位文本（vMerge 续接单元格留空，不继承上一行） |
| `cellParagraphAnchors` | `List<CellParagraphAnchor(anchor, text)>`，行内单元格段落级定位（模型路径使用） |

**`SourceNodeIndex` 编号命名空间**（`SourceNodeIndex.java` L18-73）：

| 号段 | 含义 |
|---|---|
| `0 ~ 99999` | 正文块编号（RawBlock.index，0 起递增） |
| `blockId * 100 + ordinal` | 表格行内单元格段落节点（自动登记，如块 12 第 2 个单元格段落 = 1202） |
| `>= 100000`（`CELL_SOURCE_BASE`） | WordMarkdownReader 额外标记的应答槽位单元格（供 `answerSlotId`） |

### 1.4 数据库与接口契约

```sql
-- apps/api/src/main/resources/db/init.sql L423-425：RFQ_MIGRATION_V22
alter table requirement add column source_refs_json json;
```

- `RequirementMapper.xml`：`generatedRequirement` 片段、`insert`（L70）、`update`（L96）均含 `source_refs_json`；`select *` 依赖实体字段自动映射。
- `RequirementView.of()` 用 `SourceRef.decode(requirement.getSourceRefsJson())` 输出 `List<SourceRef> sourceRefs`。
- `GET /api/rfq/documents/{documentId}/blocks` → `List<BlockView>`：`{id, blockIndex, type, sectionPath, customerClauseNo, content, sourceAnchor, provenance, processingStatus}`，供前端 `sourceBlocks` 做旧数据兼容。
- 前端打开批阅稿：`GET /documents/{ref.id}/download?kind=review`（`CraftSourcePane.jsx` L82）。

前端 `configure` 命令下发的 targets 结构（`craftEditorBridge.js` L137-151）：

```js
{
  editable, editDocument, externalOutline: true, externalTools: engine==='wordcraft',
  selectedId,
  scroll: true,
  targets: [{
    id, no, quote, tag,                  // 基础字段（officeClauseTargets）
    sourceRefs: [{anchor, quote}, ...],  // 关键：模型路径的精确双锚点
    title, description,                  // wordcraft 下用于同表行兜底
    page,                                // PDF 页码（0 起）
    editable
  }],
  associations: [{nativeKey, clauseId, ...}]
}
```

### 1.5 定位状态机

| status | 触发条件 | 前端提示 |
|---|---|---|
| `waiting` | 编辑器未就绪 / 未选中条款 | 正在连接原文定位… |
| `matched` | 唯一命中，已设置选区并滚屏 | 已定位当前条款 · 原文与卡片联动 |
| `ambiguous` | 命中 > 1 处 | 原文有多处匹配，请核对条款位置 |
| `missing` | 命中 0 处 | 未找到唯一原文，请核对文件和条款内容 |
| `unsupported` | anchor 非法 / 引擎不支持 | 当前原文暂不支持定位 |
| `page` | PDF 无法唯一定位，按页码跳转 | 已跳转来源页 · 请核对条款位置 |

---

## 2. 总体架构与黄金分工

### 2.1 黄金分工（设计原则，不可破坏）

| 环节 | 代码负责（100% 确定性） | 模型负责 |
|---|---|---|
| 原语解析与编号 | 解析 OOXML 原语（`gridSpan`、`vMerge`、嵌套表、`w14:checkbox`、`dropDownList`、`strike/del`、`txbxContent`），构建逻辑网格并分配唯一 `[S编号]` 与原生 `(anchor, anchorQuote)` | 不参与底层 XML 解析 |
| 抽取与定位决策 | 拿到 `[S编号]` 后**严格查表**取原生 `(anchor, anchorQuote)` 落库；前端据此滚屏高亮。**禁止采纳模型改写文本作为定位 quote** | 决定哪些 `[S]` 合并为一条要求，选出 `primarySourceId` / `supportingSourceIds` / `answerSlotId` |
| 导出回填决策 | 按逻辑列号确定性改写 XML；无把握降级 Word 批注 | 每张表 1 次 LLM 生成 `TableExportPlan` |

### 2.2 全链路

```mermaid
flowchart TD
    A[上传 source.docx] --> B[ParseService.readAndExtract]
    B --> C{reader instanceof DocxBlockReader<br/>且 llmEnabled}
    C -->|是| D[WordMarkdownReader.read<br/>打标 + markitdown]
    C -->|否| E[DocxBlockReader + RuleBasedExtractor<br/>规则路径]
    D --> F[WordRichTextExtractor<br/>semantic / clean / anchorQuote]
    D --> G[WordTableGrid<br/>gridSpan/vMerge 逻辑网格]
    D --> H[SourceNodeIndex<br/>S编号 → 原生 anchor/quote]
    D --> I[带 S编号 的 Markdown]
    I --> J[WordMarkdownExtractor<br/>LLM 输出 primarySourceId 等]
    J --> K[Validation.select 校验<br/>SourceNodeIndex.resolve 严格查表]
    E --> L[RuleBasedExtractor<br/>block.anchorQuote → SourceRef]
    K --> M[ExtractedRequirement.sourceRefs]
    L --> M
    M --> N[ParseService 落库<br/>source_refs_json JSON]
    N --> O[RequirementView.sourceRefs]
    O --> P[craftClauseTargets<br/>清洗兼容旧数据]
    P --> Q[craftEditorBridge.configurationFor<br/>configure/locate 命令]
    Q --> R[original-comments.js postMessage]
    R --> S[WordCraft WASM]
    S --> T[host_anchor_range 结构范围<br/>或 host_source_matches 字面匹配]
    T --> U[selection + scroll + 高亮]
    U --> V[matched/missing/ambiguous/unsupported]
    V --> W[CraftSourcePane 状态提示<br/>missing 时 fallbackQuoteCandidates 重试]
```

### 2.3 时序要点

1. 解析时 `WordMarkdownReader.read()` 同时产出 `RawBlock` 列表与 `SourceNodeIndex`；
2. 模型输出校验与查表发生在**同一次解析请求内**，索引不持久化（随解析运行结束销毁），持久化的是查表结果 `source_refs_json`；
3. 前端每次打开批阅稿后，`CraftSourcePane` 额外拉取 `/blocks`（L96-103）作为 `sourceBlocks`，用于旧数据（无 `sourceRefs`）的表格行兼容；
4. `craftEditorBridge.pump()` 在 `configure` 后或 `selectedId` 变化时发 `locate`；`missing` 时用降级子句重试，最多 4 个候选。

---

## 3. 后端实现（逐步 + 核心代码）

### 3.1 第一步：三视图文本提取 `WordRichTextExtractor`

`read(XWPFParagraph)` 返回 `RichText(semanticText, cleanValidText, anchorQuote, paraId, controls)`。**核心不变量**：`anchorQuote` 必须 1:1 贴合 wordcraft 的 `para.text`，业务文本随便清洗，定位文本不能截断。

```java
// WordRichTextExtractor.java L34-49
public RichText read(XWPFParagraph paragraph) {
    StringBuilder semantic = new StringBuilder();
    StringBuilder clean = new StringBuilder();
    StringBuilder anchor = new StringBuilder();
    StringBuilder bestAnchor = new StringBuilder();
    List<ControlInfo> controls = new ArrayList<>();
    String number = number(paragraph);
    if (!number.isEmpty()) { semantic.append(number).append(' '); clean.append(number).append(' '); }
    Element xml = (Element) paragraph.getCTP().getDomNode();
    readNode(xml, semantic, clean, anchor, bestAnchor, controls);
    return new RichText(semantic.toString().strip(), clean.toString().strip(), anchorQuote(bestAnchor),
            attribute(xml, "paraId").isBlank() ? null : attribute(xml, "paraId"), List.copyOf(controls));
}
```

5 处对齐规则（规格书 §5.5，代码 L64-100、L149-230）：

| Word 元素 | wordcraft `para.text` | 本实现做法 |
|---|---|---|
| `<w:del><w:delText>` | 原样保留，拼成 `500800` | `anchor.append(text)`，不 `resetAnchor`；`semantic` 写 `~~500~~`，`clean` 剔除 |
| `<w:strike/>` 删除线 | 原样保留 | 同上（L68-79） |
| `<w:sdt><w14:checkbox>` | `☒`/`☐` 在文本中 | `anchor.append(runTexts(content))`；`semantic` 输出 `[已勾选]` |
| `<w:dropDownList>` 占位符 | `Choose an item.` 在文本中 | `rawDisplay` 原样进 `anchor`；`showingPlcHdr` 仅把业务 `selected` 置空 |
| 文本框 `<w:txbxContent>` | 不在主段落 `para.text` | 只进 `semantic`/`clean`，**不进 `anchor`** |
| 自动编号 `<w:numPr>` | 不含 | `anchorQuote` 不拼编号 |

```java
// L322-337
private static String anchorQuote(StringBuilder best) {
    return best.toString().replaceAll("[\\r\\n\\t]+", " ").strip();
}
private static void resetAnchor(StringBuilder anchor, StringBuilder best) { anchor.setLength(0); }
private static void rememberAnchor(StringBuilder anchor, StringBuilder best) {
    if (anchor.length() > best.length()) { best.setLength(0); best.append(anchor); }
}
```

> `bestAnchor` 取「最长连续片段」策略：遇到旧式 `ffData` 控件或符号型 `[已勾选]` 时 `resetAnchor` 断开，避免把不可高亮的标记符号混进定位文本。

### 3.2 第二步：逻辑网格 `WordTableGrid`

按 `gridSpan` 横向展开、`vMerge` 标记续接，输出 `Slot(rowIndex, logicalCol, physicalCellIndex, cell, vMergeContinued, colSpan)`；表头识别 `w:tblHeader`（无则默认前 3 行），多级表头按逻辑列纵向拼接。

```java
// WordTableGrid.java L47-64（核心展开）
for (int rowIndex = 0; rowIndex < table.getRows().size(); rowIndex++) {
    XWPFTableRow row = table.getRow(rowIndex);
    if (TBL_HEADER.matcher(row.getCtRow().xmlText()).find()) { headers.add(rowIndex); }
    List<XWPFTableCell> cells = WordSourceBody.cells(row);
    List<Slot> logical = new ArrayList<>();
    for (int physical = 0; physical < cells.size(); physical++) {
        XWPFTableCell cell = cells.get(physical);
        int span = Math.max(1, gridSpan(cell));
        boolean continued = vMergeContinued(cell);
        int start = logical.size();
        for (int offset = 0; offset < span; offset++) {
            logical.add(new Slot(rowIndex, start + offset, physical, cell, continued, span));
        }
    }
    width = Math.max(width, logical.size());
    expanded.add(logical);
}
```

**红线**：任何按列定位（表头、应答列、备注列）都必须 `grid.row(rowIndex).get(logicalCol).cell()`，禁止 `cells.get(colIndex)` 物理下标对齐。构建失败时 `WordMarkdownReader.grid()` 捕获异常退回物理单元格并记 `document.parse.word.grid.failed` 日志，绝不中断解析。

### 3.3 第三步：打标、转 Markdown、建索引 `WordMarkdownReader`

`convertMarked()`（L115-147）：

1. 生成随机前缀 `RFQSOURCE<32位uuid>Z`；
2. `mark()` 遍历 `body` / `footnote` / `endnote` 的 `IBodyElement`：
   - 段落：`anchor = parent + "/" + index`，`rich.anchorQuote()` 优先作为 `quoteText`，`addMarker(paragraph, prefix, sources.size())` 注入标记，`RawBlock.paragraph(...)` 入列表；
   - 表格：`markTable()` 按行 `rowAnchor = anchor + "/r" + rowIndex`，`WordTableGrid` 展开逻辑列文本（`logicalTexts`），记录 `CellParagraphAnchor(rowAnchor + "/c" + cellIndex + "/" + elementIndex, quoteValue)`；
3. 应答槽位判定 `answerSlot()`：单元格 XML 含 `checkbox` / `dropDownList` / `comboBox` / `ffData`，或文本 ≤60 字且命中 `_{3,}|＿{2,}|…{2,}|x{2,}|待填|填写内容|TBD`。表头行不登记槽位；
4. 槽位分配 `cellIds[0]++`（从 `CELL_SOURCE_BASE=100000` 起），`cellNodes.put(id, new SourceNode(id, slot.anchor(), slot.text(), slot.text(), true))`，`cellOwners` 指向所属行块；
5. 写出临时 DOCX 后调用 `python -m markitdown <input> -o <output>`；`savePayloadEnabled()` 时把 Markdown 存到原件旁 `source.md`；
6. `mapMarkdown()` 用正则把 `RFQSOURCE…<id>END` 替换为 `[S<id>]`，收集 `availableSources`，重复标记的 body 块剔除并记 issue，最后 `SourceNodeIndex.of(blocks, cellNodes, cellOwners)`。

```java
// WordMarkdownReader.java L360-362：注入标记
private static void addMarker(XWPFParagraph paragraph, String prefix, int index) {
    paragraph.createRun().setText(" " + prefix + index + "END ");
}

// L379-387：标记 → [S编号]
var matcher = Pattern.compile(Pattern.quote(prefix) + "([0-9]{1,9})END").matcher(markdown);
while (matcher.find()) {
    int index = Integer.parseInt(matcher.group(1));
    if (!available.add(index)) { duplicate.add(index); }
    matcher.appendReplacement(input, "[S" + index + "]");
}
```

图片块：OCR 开启且识别到文字时追加 `\n\n[S<id>] 图片识别：<text>` 并加入 `available`；`vMerge` 跨行的多个来源块登记为 `atomicSourceGroups`，分批时保证同组不被拆开。

### 3.4 第四步：模型决策与严格查表 `WordMarkdownExtractor`

Prompt（`L33-45`）核心约束：

```
输入为带 [S数字] 来源标记的 Word Markdown。仅返回 JSON 对象。
requirements 每项包含 customerClauseNo、title、requirementText、specification，
以及三个定位决策字段：
- primarySourceId：要求正文所在的段落或表格数据行的 [S编号]，只能选一个，必须原样使用输入中的 ID。
- supportingSourceIds：补充定位的 [S编号] 数组（表头、适用条件、相邻说明等），没有时填 []。
- answerSlotId：已有答复/待填槽位所在单元格的 [S编号]，没有时填空字符串 ""。
只用输入中出现过的 ID，禁止编造，也禁止用改写后的正文代替 ID。
旧格式 sourceRefs 数组仍兼容：未给出 primarySourceId 时取 sourceRefs[0] 为主定位。
ignoredSourceRefs 列出未被任何条款引用的来源 ID。
```

`Validation.select()`（L401-459）校验链：

- `sourceIndex()` 用 `S([0-9]{1,9})` 严格匹配，非法返回 -1；
- `resolvable(id, visible)` 要求编号**同时**在「本批可见集合 + 全文 `availableSources` + `SourceNodeIndex`」中（L462-464）；
- 表头不能当主定位：若 `tableHeaders.contains(owningBlock(primary))`，从 `supporting` 里提升第一个非表头来源；
- `primarySources.contains(owningBlock(primary))` 不满足时返回 `null`（该条款由包含它的批次产出，避免跨批重复）；
- 主定位彻底失效时返回 `Selection(-1, ...)`，调用方**保留条款并标记需核对**，绝不猜测。

`Validation.add()`（L332-393）组装 `SourceRef`：

```java
// L350-374（核心：严格查表）
var ordered = new ArrayList<Integer>();
ordered.add(selection.primary());
selection.supporting().stream().sorted(Comparator.comparingInt(this::supportingPriority)).forEach(ordered::add);
var refs = new ArrayList<SourceRef>();
SourceRef primaryRef = nodes.resolve(selection.primary(), requirement);
if (primaryRef == null) { continue; }
refs.add(primaryRef);
for (int id : ordered.subList(1, ordered.size())) {
    SourceRef ref = nodes.resolve(id, requirement);
    if (ref != null && !refs.contains(ref)) { refs.add(ref); }
}
int slot = selection.answerSlot();
if (slot >= 0 && !ordered.contains(slot)) {
    SourceRef ref = nodes.resolve(slot, "");
    if (ref != null && !refs.contains(ref)) { refs.add(ref); }
}
```

`originalText` 由 `ownedBlocks` 的原生 `RawBlock.text()` 去重拼接（**不含模型改写文本**），`reviewReasons` 为「模型抽取，需核对原文及适用条件」或「模型引用缺失或无法定位，请核对原文」。

### 3.5 第五步：查表实现 `SourceNodeIndex.resolve` / `RawBlock.sourceRefForQuote`

```java
// SourceNodeIndex.java L114-127
public SourceRef resolve(int id, String quote) {
    SourceNode node = nodes.get(id);
    if (node == null) { return null; }
    RawBlock block = block(id);
    if (block == null) { return node.sourceRef(); }
    if (node.isTableCell() && node.anchor() != null && !node.anchor().equals(block.anchor())) {
        return node.sourceRef();          // 单元格节点直接返回原生 (anchor, anchorQuote)
    }
    return block.sourceRefForQuote(quote); // 行块：挑最贴近的单元格段落
}
```

`RawBlock.sourceRefForQuote()`（L129-148）：把 `quote` 去空白作为 needle，在 `cellParagraphAnchors` 中找 `folded.contains(needle)` 或 `needle.contains(folded)` 的候选，返回 `new SourceRef(candidate.anchor(), value)`；都不中时取**最长非空单元格段落**，保证 anchor 与 quote 始终同源；无单元格锚点时回退 `new SourceRef(anchor, text)`。

> 这一步是「模型只选编号，代码取原生文本」的落点，也是防止编造原文的关键。

### 3.6 第六步：落库与规则路径

`ParseService.readAndExtract()`（L223-285）：`reader instanceof DocxBlockReader && wordMarkdownExtractor.enabled()` 时走 markitdown 通道，否则走读取器 + 抽取器。`withSourceReview()` 把块级 issue 追加到 `reviewReasons`。落库（L684-693）：

```java
requirement.setOriginalText(candidate.originalText());
if (candidate.sourceRefs() != null) {
    requirement.setSourceRefsJson(SourceRef.encode(candidate.sourceRefs()));
}
```

**规则路径**（LLM 关闭时必须能用）：`DocxBlockReader` 用 `RawBlock.wordParagraph(..., rich.anchorQuote())` 与 `RawBlock.table(..., rowAnchorQuotes)` 保留定位文本；`RuleBasedExtractor`：

```java
// RuleBasedExtractor.java L235-241
private List<SourceRef> sourceRefsFor(RawBlock block, String original) {
    if (block.anchor() == null || block.anchor().isBlank()
            || block.anchorQuote() == null || block.anchorQuote().isBlank()) { return null; }
    return List.of(new SourceRef(block.anchor(), original));
}
// L225-231：表格行
private List<SourceRef> rowRefs(RawBlock block, int rowIndex, List<String> cells, String rowQuote) {
    if (block.anchor() == null || block.anchor().isBlank()) { return null; }
    String quote = rowQuote.isBlank() ? joinCells(cells, WORD_CELL_SEPARATOR) : rowQuote;
    return List.of(new SourceRef(block.anchor() + "/r" + rowIndex, quote));
}
```

> 注意：无 `anchorQuote` 的 block（历史 / MinerU 来源）不生成 `sourceRefs`，前端退化为引文文本匹配，这是**设计内行为**，不是 bug。

### 3.7 第七步：评测侧「原文定位率」

`EvalService.locateExtracted()`（L385-418）：把每个 `RawBlock.text()` 与条款 `originalText` 用 `MatchTextScorer.canonical()` 归一化后做子串包含判断，命中才算「原文能在文档中找到出处」。这与前端高亮定位是**两套独立口径**：评测防编造，前端定位靠结构锚点。

---

## 4. 前端实现

### 4.1 从行数据到 targets

```js
// officeClauseLink.js L12-15
export function officeClauseTargets(source,rows) {
  return rows.filter(row=>row.projectId===source.projectId
      && (row.sourceFileId||row.source||'manual')===source.fileId
      && String(row.sourceVersion||'1')===String(source.sourceVersion))
    .map(row=>({id:row.id,no:row.clause||row.no||row.id,
      quote:row.sourceOriginal??row.original??'',tag:'rfq:'+row.id,anchor:makeSourceAnchor(row)}));
}
```

```js
// documentAnchors.js
export function clauseSourceQuote(row){return row.sourceRefs?.[0]?.quote??row.sourceOriginal??row.original??'';}
export function makeSourceAnchor(row){
 const page=row.sourceRefs?.[0]?.anchor?.match(/^page-(\d+)(?:\/|$)/)?.[1];
 return {projectId:row.projectId,fileId:row.sourceFileId||row.source||'manual',
  sourceVersion:String(row.sourceVersion||'1'),requirementId:row.id,
  locator:{page:row.sourcePage??(page?Number(page):undefined),sectionPath:row.sectionPath||[],
           quote:clauseSourceQuote(row)}};
}
```

`craftClauseTargets(source, rows, engine, blocks)`（`craftClauseTargets.js`）：

- `engine==='pdfcraft'`：quote 直接取 `anchor.locator.quote`；
- 有 `row.sourceRefs`：**优先走精确锚点**，用 `cleanWordCraftQuote(ref.quote, ref.anchor)` 清洗后整体替换 `quote` 与 `sourceRefs`（L93-96）；
- 无 `sourceRefs`（旧数据）：用 `/blocks` 的 `sourceBlocks` 构建 `tableQuotes` 映射（`cells.join('：')`、行序列化、去尾空列），把业务拼接文本翻译成 wordcraft 的「单元格空格拼接」原生文本；正文段落已包含 quote 时不动；重复 quote 且条款有 `clause`/`title` 时加前缀 `${clause} ${title}\n${quote}` 辅助消歧；
- `cleanWordCraftQuote()` 兼容规则：anchor 精确到 `/cN` 时从 ` | ` 拼接行取对应列；只在单元格 anchor 下按 ` / ` 拆段；剥离 `~~...~~` 与 `[已勾选]`/`[下拉未选]` 等标记取最长片段；`body/N` 段落去掉自动编号前缀。

### 4.2 下发命令与降级重试

`craftEditorBridge.configurationFor()`（L137-151）把 targets 补上 `title`、`description`（wordcraft 用 `requirementText`）、`page`、`editable`，再经 `surface.command('configure', params)` 发送；`pump()` 协调：

```js
// L163-190（精简）
if (needsConfiguration) {
  const params={...config,selectedId};
  if(suppressNextConfigureScroll){params.scroll=false;suppressNextConfigureScroll=false;}
  await command('configure',params); configuration=key; failedConfiguration='';
} else if (selectedId && snapshot.source?.selectedId!==selectedId){
  await command('locate',{id:selectedId});
}
// missing 时自动降级用最长干净子句重试
if(engine==='wordcraft' && selectedId && snapshot.source?.selectedId===selectedId
   && snapshot.source?.status==='missing'){
  const baseTarget=craftClauseTargets(source,current.rows,engine,current.sourceBlocks)
                     .find(item=>item.id===selectedId);
  const candidates=fallbackQuoteCandidates(baseTarget?.quote);
  const nextIndex=fallbackAttempts.get(selectedId)||0;
  if(nextIndex<candidates.length){
    fallbackAttempts.set(selectedId,nextIndex+1);
    fallbackQuotes.set(selectedId,candidates[nextIndex]);
    schedule(); return;
  }
}
```

`fallbackQuoteCandidates()`（`craftClauseTargets.js` L7-28）依次尝试：表格冒号/竖线切分取最长干净单元格 → 按标点分句 → 按数字切分取最长中文子句，最多 4 个，跳过含 `☐☑☒■□` 的片段与长度 < 6 的片段。专门解决修订拼接（如 `500800`）导致的整句失配。

命令通道：`original-comments.js` L26-31 用 `frame.contentWindow.postMessage({type: namespace+':review', payload: JSON.stringify({document, request, action, params})}, location.origin)`；`createOriginalComments().command` 即 `request`，返回 Promise，WASM 回包后 resolve。

### 4.3 状态提示与手动定位

`CraftSourcePane.jsx`：
- L96-103：`meta.fileType==='docx' && file.backendDocumentId` 时拉 `/documents/{id}/blocks` 存 `sourceBlocks`；
- L204-212：`locateClause(id, sourceIndex)` 调 `instance.locate(id, sourceIndex)`，成功后累加 `locationConfirmation` 触发 2 秒提示；
- L216：`canLocate` 需 `reference && bytes && !loading && ready && sessionKey 一致 && targetId`；
- L242：`locationText` 映射 6 种状态；
- 「定位当前条款」按钮（AimOutlined）触发 `locateClause()`；「返回解析定位本条」等入口由 `selectedAnchor.requirementId` 驱动自动 `configure/locate`。

### 4.4 PDF 路径

`pdfcraft` 下 `craftClauseTargets` 直接取 `anchor.locator.quote`；`locate_host_clause()` 返回 `matched`/`ambiguous`/`page`/`unsupported`，`page` 表示只能跳到页码由人工核对。PDF 没有 OOXML 结构锚点，因此**不做 `host_anchor_range`**。

---

## 5. WordCraft WASM 实现（`wordcraft-classic-comments.patch`）

### 5.1 结构范围定位（当前主路径）

```rust
// L1649-1661
fn host_target_matches(session, target, index) -> Result<Vec<(Pos, Pos)>, String> {
    if let Some(refs) = target.get("sourceRefs").and_then(Value::as_array) {
        let Some(source) = refs.get(index) else { return Ok(Vec::new()) };
        let anchor = source.get("anchor").and_then(Value::as_str).ok_or("missing source anchor")?;
        // 结构锚点直接高亮整个段落/单元格/行，历史或半清洗 quote 不会缩小高亮范围
        if let Some(range) = session.host_anchor_range(anchor)? { return Ok(vec![range]); }
        return session.host_source_matches(anchor,
            source.get("quote").and_then(Value::as_str).ok_or("missing source quote")?);
    }
    session.host_quote_matches(target.get("quote").and_then(Value::as_str).unwrap_or(""))
}
```

`host_anchor_range()`（L500-547）：
- `selection:word:` 与 `image-` 锚点返回 `None`（继续字面匹配）；
- 若 `doc.para(story, &path)` 存在 → 返回整段 `(0, para.text.len())`；
- 否则按 `depth % 3` 推段落深度（`2 → depth+2`，`0 → depth+1`），取所有 `candidate.starts_with(path) && len == paragraph_depth` 的段落路径，返回首段 0 到末段 `text.len()` 的范围（即整行 / 整单元格）。

`host_quote_matches_in_range()`（L553-…）：把范围内 `para.text` 拼成折叠空白的文本（跳过 `OBJ` 内联对象、保持 `char → Pos` 映射），做字面子串匹配，返回最多 2 个结果（**歧义绝不静默选第一个**）。

### 5.2 定位执行与状态

```rust
// L1663-1701（精简）
pub(super) fn locate_host_clause_source(&mut self, id, index, scroll) -> Result<Value, String> {
    self.sync_host_project();
    let target = ...find(|t| t.get("id")==Some(id)).ok_or("unknown clause")?;
    let mut result = Self::host_target_matches(&self.session, target, index);
    if target.get("sourceRefs").is_none() && !matches!(&result, Ok(m) if m.len()==1) {
        let fallback = table_field_matches(&self.session.doc,
            target.get("title")..., target.get("description")...);
        if !fallback.is_empty() { result = Ok(fallback); }
    }
    let status = match result {
        Ok(m) if m.len()==1 => { self.session.sel = Selection{anchor:a, focus:b};
                                 self.canvas.scroll_to_caret=scroll; self.canvas.nav_to_caret=scroll; "matched" }
        Ok(m) if m.is_empty() => "missing",
        Ok(_) => "ambiguous",
        Err(_) => "unsupported",
    };
    p.selected=Some(id); p.status=status.into();
    p.located_range = p.selection.clone().filter(|_| status=="matched");
    Ok(json!({"id":id,"status":status}))
}
```

`configure` 时若带 `selectedId`，直接 `locate_host_clause_source(id, 0, scroll)`（L1638-1645）；`scroll:false` 只高亮不滚动，避免热重载把页面拉回条款顶部。`sync_host_project()`（L1540-1560附近）把 targets 的 `sourceRefs` 同步到项目草稿。批注创建时（L1775-1809）也复用 `host_target_matches` 校验引文是否落在关联条款范围内，防止挂错批注。

### 5.3 规格书里的「10 行结构路径兜底」

规格书 §3.2 建议在 `host_source_matches` 里加 10 行：节点内 quote 未命中时直接返回该节点子树完整文本区间。**当前补丁已用 `host_anchor_range` 在 `host_target_matches` 层实现等价能力**，无需再改 WASM。若内网 WASM 是旧版（无 `host_anchor_range`），可按 §8.6 打补丁或整体合 `flat/08`。

---

## 6. 内网版本差异矩阵（定位问题首要排查对象）

### 6.1 分支与定位能力对照

| 分支 | 与定位的关系 | 缺失后的症状 |
|---|---|---|
| `flat/02-word-parse` | 复杂 Word 解析底座：`WordRichTextExtractor`、`WordSourceBody`、`RawBlock` 扩展 | `anchorQuote` 不存在，删除线/勾选框/下拉框处定位截断 |
| `flat/06-source-node-grid` | **核心**：`SourceNode`、`SourceNodeIndex`、`WordTableGrid`、`WordMarkdownExtractor` 的 `primarySourceId`/`answerSlotId` 决策、`RuleBasedExtractor` 的 `anchorQuote` 引用、规格书文档 | 后端不产出 `source_refs_json`，前端只能按引文模糊匹配；复杂表格错列 |
| `flat/03-locator-frontend` | **前端闭环**：`sourceRefs` 透传、「定位当前条款」、状态提示、历史原文预览双锚点、划选原文拆解 | 界面无定位提示 / 无手动定位按钮 / 历史答复定位不可用 |
| `flat/08-wordcraft-wasm` | WASM 内核补丁（含 `host_anchor_range`）+ `original-comments.js` + `build.json` + 92.5MB wasm | 双锚点精确命中退化为按引文文本匹配（合并追踪清单 §降级项第 3 条） |
| `flat/01-recall-rerank` | `diffFlags` / `scoreDetail` | 差异标签 / 评分明细判空不显示，与定位无关 |
| `flat/04-requirement-merge` | `/requirements/merge`、`/requirements/batch-exclude` | 按钮报错（有 try/catch），与定位无关 |

**定位能力最小合入集合**：`06`（后端）+ `03`（前端）+ `08`（WASM）+ 数据库 V22 迁移。
`02` 的能力已被 `06` 自带升级版覆盖（`合并追踪清单.md` 注明「06 自带升级版解析文件」），**不要重复合 02 与 06**（4 个高频文件会冲突）。

### 6.2 降级项与症状速查（来自 `合并追踪清单.md` §flat/03 的降级项）

| 降级项 | 依赖 | 降级行为 |
|---|---|---|
| 双锚点精确命中 | `08` 的 `original-comments.js` 补丁 | 退化为按引文文本匹配 |
| 差异标签 / 评分明细 | `01` 的 `diffFlags`、`scoreDetail` | 判空后不显示 |
| 合并条款 / 批量排除 | `04` 的两个接口 | try/catch 后仅弹错误提示 |

### 6.3 合入红线（内网操作）

```bash
git fetch origin                              # 只 fetch，不要 pull（pull 会触发分流合并）
git merge origin/flat/06-source-node-grid
git merge origin/flat/03-locator-frontend
git merge origin/flat/08-wordcraft-wasm
# 不便 fetch 分支时改用补丁
git am merge-kit/06-source-node-grid.patch
git am merge-kit/03-locator-frontend.patch
git am merge-kit/08-wordcraft-wasm.patch     # 13.8MB，可能触发内网大文件限制
```

- 不要 merge `pr/*` 堆叠分支（`pr/03` 树里带着 `01`、`02` 的 23 个后端文件）；
- 4 个高频冲突文件：`WordAnswerWriter.java`、`ApprovedDocumentExportService.java`、`CraftDocumentController.java`、`OfficeDocumentService.java`；
- 每合完一个，按新的内网 master 重新核一次冲突。

### 6.4 数据库与配置开关

| 项 | 值 / 检查 |
|---|---|
| `RFQ_MIGRATION_V22` | `alter table requirement add column source_refs_json json;`（幂等由 `continue-on-error` 跳过报错） |
| `RFQ_LLM_ENABLED` | 默认 `false`。**关闭时走规则路径**，仍可由 `DocxBlockReader`+`RuleBasedExtractor` 产出 `sourceRefs`（前提是合了 06） |
| `RFQ_MARKITDOWN_PYTHON` | 默认 `python`；内网若 Python 路径不同，markitdown 通道启动失败会报「无法启动 MarkItDown，请检查 Python 路径」 |
| `RFQ_WORD_MARKDOWN_SAVE_PAYLOAD` | 默认 `true`，落盘 `source.md`（排查定位的黄金证据） |
| `RFQ_LLM_URL` / `RFQ_LLM_MODEL` / `RFQ_LLM_API_KEY` | 为空抛「Word 模型抽取需要配置模型名称和地址」 |
| `RFQ_LLM_BATCH_CHARS` / `BATCH_BLOCKS` | 默认 60000 / 20，超长文档分批，`[S编号]` 跨批可见性受影响 |
| `RFQ_PARSE_MAX_BLOCKS` | 默认 5000，超限截断并记 `document.parse.read.truncated` |

### 6.5 前端资源部署链（WASM 没更新最常见）

```
packages/craft-editors/site/wordcraft-classic/{index.html, wordcraft-classic.js,
                                              wordcraft-classic_bg.wasm, build.json}
        ↓ npm --prefix apps/web run craft:prepare   (prebuild 自动执行)
apps/web/.generated-public/craft-editors/wordcraft-classic/
        ↓ vite build (prebuild)
apps/web/dist/  →  deploy/frontend-dist/
```

`prepare-craft-editors.mjs` 会强校验 `manifest.patchSha256`（与 `wordcraft-classic-comments.patch` 比对）和每个文件的 sha256；不一致直接报「编辑器补丁已更新，请运行 npm run craft:build（需要 Rust 1.95 与 wasm-bindgen 0.2.129）」。**因此「只合前端源码、不带 08 的 wasm/build.json」会在构建阶段直接失败或部署后仍是旧内核。**

---

## 7. 排查手册（分层法）

> 总原则：**先确认数据有没有，再看前端有没有，再看 WASM 有没有，最后看结构是否漂移。**
> 不要一上来改 `quote` 清洗逻辑——90% 的内网问题是版本/部署/迁移缺失。

### 7.1 症状 → 原因速查表

| 症状 | 最可能原因 | 跳转 |
|---|---|---|
| 所有条款都「未找到唯一原文」 | 无 `source_refs_json`（V22 未跑 / 06 未合） | 7.2 |
| 部分条款定位到错误行/错列 | `WordTableGrid` 缺失，物理下标当逻辑列 | 6.1、7.3 |
| 修订删除线/勾选框/下拉框处高亮半句 | `anchorQuote` 口径不对（02/06 未合或 `resetAnchor` 被改回） | 3.1、8.6 |
| 状态一直 `waiting` / 按钮禁用 | `canLocate` 条件不满足（未关联原件、未 ready、sessionKey 不一致） | 7.4 |
| `unsupported` | anchor 非法、引擎不匹配、WASM 是旧版 | 7.5 |
| `ambiguous` | 同一 quote 多处出现，或 anchor 指向整表、缺 `/cN` | 7.4、8.6 |
| 定位到别的段落 | 批阅稿被编辑过，段落/表格序号漂移 | 7.6 |
| 页面能开、批注能用，但无高亮 | `original-comments.js` / wasm 未更新 | 7.5 |
| 后端解析报「无法启动 MarkItDown」 | Python 路径或 `markitdown[docx]` 未装 | 6.4、7.3 |
| 历史原文预览定位失败 | 03 的 `HistoryOriginalPreview` 双锚点代码未合 | 6.1 |
| 定位率指标低但界面能定位 | 评测口径与前端口径不同（归一化子串） | 3.7 |
| 合入后编译报缺类 | `WordRichTextExtractor` / `WordTableGrid` 等类未随分支进来 | 6.3、8.1 |

### 7.2 第 1 层：数据库 / 接口（先做，5 分钟出结论）

```sql
-- 1) 列是否存在
show columns from requirement like 'source_refs_json';

-- 2) 本次解析是否产出定位
select id, customer_clause_no, title,
       json_length(source_refs_json) as refs,
       left(cast(source_refs_json as char), 300) as refs_sample,
       left(review_reasons, 120) as reasons
from requirement
where document_id = '<DOC_ID>' and extraction_status <> 'EXCLUDED'
order by id limit 30;

-- 3) 定位形状统计（有多少条款根本没定位）
select case when source_refs_json is null then 'null'
            when json_length(source_refs_json)=0 then 'empty'
            else 'has_refs' end as kind, count(*)
from requirement where document_id='<DOC_ID>' group by kind;

-- 4) 块锚点是否连续（对照 source.md / 原件）
select block_index, type, source_anchor, left(content,80)
from document_block where document_id='<DOC_ID>' order by block_index limit 40;
```

```bash
# 接口侧（带有效 JWT）
curl -s -H "Authorization: Bearer $TOKEN" \
  "$BASE/api/rfq/documents/<DOC_ID>/blocks" | jq '.[0:5]'
curl -s -H "Authorization: Bearer $TOKEN" \
  "$BASE/api/rfq/projects/<PROJECT_ID>/requirements" | jq '.list[0].sourceRefs'
```

**判读**：
- 列不存在 → 跑 V22（§8.2）；
- 列存在但全 `null` → 后端是旧版（未合 06）或本次解析走的是无 `anchorQuote` 的旧路径 → 重新解析一次并看 §7.3 日志；
- `refs` 有值且 `anchor` 形如 `body/7/r3/c2/0` → 数据层 OK，往下第 3 层；
- `review_reasons` 含「模型引用缺失或无法定位」→ 模型给的编号无效，看 §7.3 的 `model.batch.failed` / `Markdown 缺少唯一来源标记`。

### 7.3 第 2 层：后端日志

| 日志关键字 | 含义 / 处置 |
|---|---|
| `document.parse.read 通道=markitdown` | 走了模型路径；`通道=DocxBlockReader` 表示走了规则路径 |
| `document.parse.word.markdown.saved path=...` | `source.md` 落盘位置，**打开核对 `[S编号]` 分布** |
| `document.parse.word.markdown.save_failed` | 落盘失败，不影响解析但丢排查证据 |
| `document.parse.word.grid.failed` | 逻辑网格构建失败，退回物理单元格 → 复杂表格可能错列 |
| `document.parse.word.llm.start / .single / .plan / .batch.summary` | 分批与来源统计 |
| `document.parse.word.llm.batch.failed` | 单批失败，该批来源条款缺失 |
| `document.parse.word.table.merged` | 同表多行并入一条条款，提示词逐行约束需检查 |
| `Markdown 缺少唯一来源标记：<anchor>` | 标记在 markitdown 转换中丢失/重复，该块不可定位 |
| `模型未交代 N 处 Word 来源` | 来源覆盖度不足 |
| `模型返回了无效的忽略来源` | 模型编造编号（被拦下） |
| `无法启动 MarkItDown` / `MarkItDown 转换超时` / `转换失败` | Python 路径、超时、依赖问题 |
| `Word 模型抽取需要配置模型名称和地址` | `RFQ_LLM_URL`/`MODEL` 为空 |
| `document.parse.failed ... phase=` | 阶段级失败（READ / MARKITDOWN / EXTRACT / SOURCE_REVIEW） |

```bash
# 按 parseRunId 捞全链路
grep "parseRunId=<RUN_ID>" rfq-service.log | head -100
# 只看定位相关
grep -E "document.parse.word|Markdown 缺少唯一来源标记|模型未交代" rfq-service.log | tail -100
```

**`source.md` 核对法**（最有效）：找到落盘的 `source.md`，搜索 `[S` 标记，确认复杂表格行、单元格槽位（`S100000+`）都在；模型看到的输入就是它。若标记缺失 → `addMarker` 注入的 run 被 markitdown 丢弃（常见于段落为空、控件单元格），对应块会记 issue。

### 7.4 第 3 层：前端 DevTools

1. Network 确认 `GET /documents/{id}/blocks` 返回 200 且数组非空；
2. 在 Console 里监听 `message`，或直接看 `wordcraft:review` 的 postMessage：

```js
// 临时挂到页面 Console（排查用，勿提交）
const orig = window.addEventListener;
window.addEventListener('message', e => {
  if (String(e.data?.type||'').endsWith(':review')) {
    const p = JSON.parse(e.data.payload);
    if (['configure','locate'].includes(p.action)) console.log('CMD', p.action, p.params);
  }
}, true);
```

3. 检查 `configure.params.targets[选中条款id]`：
   - 有 `sourceRefs` 且 `anchor` 形如 `body/x/rY/cZ/0` → 前端链路 OK；
   - 只有 `quote` 且与 `originalText` 相同（带 ` | ` 或 `：` 拼接）→ **后端没有 sourceRefs 或前端是旧版**，回到 7.2 / 6.1；
4. 检查 WASM 回包 `status`；`CraftSourcePane` 的 `data-clause-status` 属性与 `locationText` 提示一致；
5. `missing` 时观察是否连续发出多次 `configure`（`fallbackQuoteCandidates` 重试），若每次 `quote` 在变短仍 `missing`，说明 `anchor` 本身不对，看第 4/5 层；
6. `canLocate` 为 false 时逐项看：`reference`、`bytes`、`editorState.ready`、`sessionKey === JSON.stringify([reference.id, frameEpoch])`、`targetId`。

### 7.5 第 4 层：WASM / 静态资源

```bash
# 1) 部署产物里的内核版本与哈希
cat packages/craft-editors/site/wordcraft-classic/build.json
sha256sum packages/craft-editors/site/wordcraft-classic/wordcraft-classic_bg.wasm
sha256sum deploy/frontend-dist/craft-editors/wordcraft-classic/wordcraft-classic_bg.wasm 2>/dev/null
# 2) 补丁与清单一致性（prepare 脚本的校验逻辑）
sha256sum packages/craft-editors/wordcraft-classic-comments.patch
# 3) 前端产物是否包含定位文案
grep -o "正在连接原文定位" deploy/frontend-dist/assets/*.js | head
grep -o "sourceRefs" deploy/frontend-dist/assets/*.js | head
# 4) 重新准备 + 构建（内网按实际路径）
npm --prefix apps/web run craft:prepare
npm --prefix apps/web run build
```

**判读**：
- `build.json` 的 `patchSha256` 与补丁 sha256 不一致 → 08 的补丁和编译产物不成对，必须 `npm run craft:build`（需 Rust 1.95 + wasm-bindgen 0.2.129）或整体合 08；
- 部署目录 wasm 哈希与 `packages/` 下不一致 → 静态资源未更新（`craft:prepare` 未跑 / CDN 缓存 / nginx 指向旧目录）；
- 产物里没有「正在连接原文定位」→ 03 未合或 `dist` 是旧构建；
- `index.html` 里 `frame.src` 指向 `${BASE_URL}craft-editors/wordcraft-classic/index.html?host=parent&comments=classic&readonly=1&body=0&tools=host`，确认该 URL 200 且 `Content-Type` 正确，wasm 能加载（Network 里看 `.wasm` 请求）。

### 7.6 第 5 层：文档结构漂移

`anchor` 是**位置路径**，不是内容 ID。以下情况会让路径失效：

- 用户在 WordCraft 里增删段落 / 表格行后保存批阅稿，导致 `body/N` 序号变化；
- 批阅稿不是由当前原件导入（`importDatabaseOriginal`），或导入了不同版本 / 不同文件；
- 原件重新解析出新版本，但前端仍打开旧 `reference.id` 的批阅稿；
- `markitdown` 版本差异导致空段落/控件段落被合并或丢弃。

**验证方法**：
1. 取 `source_refs_json` 里第一条 `anchor`（如 `body/7/r3/c2/0`）；
2. 在打开的批阅稿里用 WASM 的 `host_anchor_range` 等价逻辑（或 `doc.para_paths`）数一下该路径是否存在；
3. 对照 `GET /blocks` 的 `sourceAnchor` 与 `blockIndex`；
4. 用 `source.md` 与原件结构对照 `r`/`c` 序号。

**修复方向**：重新从原件导入批阅稿（`reopen()` / `importDatabaseOriginal`），或重新解析生成新的 `source_refs_json`；不要手改 anchor 数字硬凑。

### 7.7 最小复现与自动化验证

```bash
# 前端单测（覆盖 sourceRefs 透传、表格兼容、locate 降级）
npm run test:web
node --test --test-concurrency=1 apps/web/src/craftClauseTargets.test.js \
  apps/web/src/craftEditorBridge.test.js apps/web/src/craftSourcePane.test.js \
  apps/web/src/HistoryOriginalPreview.test.js

# 编辑器内核测试
npm run test:editors

# 后端单测（本机无 mvn 时在内网 CI 跑）
mvn -f apps/api/pom.xml test -Dtest=SourceNodeLocatorTest,WordRichTextExtractorTest,WordTableGridTest
```

后端 `SourceNodeLocatorTest` 三条断言即定位契约（可直接当验收）：
1. `primarySourceId` + `answerSlotId` 解析为原生锚点，且 `originalText` 不含模型改写文本「任何工况」；
2. 未知编号 → `blockIndex=-1`、`sourceRefs` 空、`reviewReasons` 含「无法定位」；
3. 旧 `sourceRefs` 数组格式仍兼容。

前端 `craftClauseTargets.test.js` 覆盖：合并条款保留物理引用、PDF 主引文落原页、重复条款用标题消歧、表格行原生单元格文本、`/` 原文不被误拆。

---

## 8. 代码怎么写（落地指南）

### 8.1 场景 A：内网后端没有源节点索引（最常见）

**推荐**：整体合 `flat/06-source-node-grid`（自带升级版解析文件，勿再合 02）。

```bash
git fetch origin
git merge origin/flat/06-source-node-grid
# 或离线：git am merge-kit/06-source-node-grid.patch
mvn -f apps/api/pom.xml -q -DskipTests package   # 内网编译验证
mvn -f apps/api/pom.xml test -Dtest=SourceNodeLocatorTest
```

合完检查这些类是否存在（缺一即未合 full）：
`SourceNode.java`、`SourceNodeIndex.java`、`WordTableGrid.java`、`WordRichTextExtractor.java`、`RuleBasedExtractor.java`（含 `anchorQuote` 分支）、`WordMarkdownExtractor.java`（含 `primarySourceId` Prompt）。

### 8.2 场景 B：数据库缺 V22（补迁移 + 实体 + Mapper + VO）

```sql
-- 幂等迁移（MySQL 8；重复执行报错由 continue-on-error 跳过）
alter table requirement add column source_refs_json json null;
```

```java
// 1) 实体：apps/api/.../model/entity/Requirement.java
private String sourceRefsJson;
public String getSourceRefsJson() { return sourceRefsJson; }
public void setSourceRefsJson(String value) { this.sourceRefsJson = value; }

// 2) VO：model/vo/RequirementView.java
public record RequirementView(..., List<SourceRef> sourceRefs) {
    public static RequirementView of(Requirement requirement) {
        return new RequirementView(..., SourceRef.decode(requirement.getSourceRefsJson()));
    }
}

// 3) Mapper：resources/mapper/RequirementMapper.xml
//    insert 列清单追加 source_refs_json；update 追加 source_refs_json = #{sourceRefsJson}
//    generatedRequirement 片段：
//    (parse_run_id is not null or block_id is not null or source_refs_json is null)

// 4) 落库：service/ParseService.java L688-690
if (candidate.sourceRefs() != null) {
    requirement.setSourceRefsJson(SourceRef.encode(candidate.sourceRefs()));
}
```

**不要**在 `SourceRef.decode()` 里吞异常：当前实现遇非法 JSON 抛 `IllegalStateException("无法读取原文定位")` 并记日志，这是数据污染的显式信号。

### 8.3 场景 C：前端是旧版（最小补丁思路）

整体合 `flat/03-locator-frontend`。若只能手工改，必须补齐这 4 处：

```js
// ① 行数据透传 sourceRefs（数据映射层，参考 03 patch L67）
.map(item=>item.id===mapped.id?{...item,...mapped,
   original:mapped.original,requirementText:mapped.requirementText,
   sourceRefs:mapped.sourceRefs,backendVersion:mapped.backendVersion}:item)

// ② craftClauseTargets：优先精确锚点
if(Array.isArray(row?.sourceRefs)){
  const cleanedRefs=row.sourceRefs.map(ref=>({...ref,quote:cleanWordCraftQuote(ref.quote,ref.anchor)}));
  return {...target,quote:cleanedRefs[0]?.quote||'',sourceRefs:cleanedRefs};
}

// ③ craftEditorBridge.configurationFor：把 sourceRefs 放进 configure targets
const targets=craftClauseTargets(source,c.rows,engine,c.sourceBlocks)
  .map(({anchor,tag,...target})=>({...target,
    title:row?.title||'', ...(engine==='wordcraft'&&row?.requirementText?{description:row.requirementText}:{}),
    page:Number.isFinite(Number(anchor.locator.page))?Math.max(0,Number(anchor.locator.page)-1):null,
    editable:Boolean(c.canEditRow?.(row))}));

// ④ CraftSourcePane：状态提示 + 定位按钮
const locationText={waiting:'正在连接原文定位…',matched:'已定位当前条款 · 原文与卡片联动',
  page:'已跳转来源页 · 请核对条款位置',missing:'未找到唯一原文，请核对文件和条款内容',
  ambiguous:'原文有多处匹配，请核对条款位置',unsupported:'当前原文暂不支持定位'}[sourceStatus];
async function locateClause(id, sourceIndex=0){ await editor.current.locate(id, sourceIndex); }
```

划选抽取条款时也要构造 `sourceRefs`（03 patch L493）：
```js
...(engine==='wordcraft'&&anchor?{sourceRefs:[{anchor,quote:text}]}:{})
```

### 8.4 场景 D：WASM 旧版

```bash
git merge origin/flat/08-wordcraft-wasm       # 或 git am merge-kit/08-wordcraft-wasm.patch
npm --prefix apps/web run craft:prepare        # 校验 patchSha256 + 文件 sha256，生成 .generated-public
npm --prefix apps/web run build                # prebuild 会自动再跑一次 craft:prepare
# 把 dist 同步到 deploy/frontend-dist，确认 wasm 哈希一致
```

若内网无法传 92.5MB wasm：可只合补丁 + `build_wordcraft.py`，在内网用 Rust 1.95 / wasm-bindgen 0.2.129 执行 `npm run craft:build` 自编译，但必须与 `wordcraft-classic-comments.patch` 的 `patchSha256` 对齐，否则 `craft:prepare` 会拒绝。

### 8.5 场景 E：从 0 写一个定位器（最小参考实现）

后端（Java，核心 30 行）：

```java
public record SourceRef(String anchor, String quote) {}

// 1. 编号：遍历 OOXML，给每个块分配 id 与结构 anchor
int id = blocks.size();
String anchor = parent + "/" + index;               // 段落
String rowAnchor = anchor + "/r" + rowIndex;        // 表格行
String cellAnchor = rowAnchor + "/c" + cellIndex + "/" + elementIndex; // 单元格段落
Map<Integer, SourceRef> index = new LinkedHashMap<>();
index.put(id, new SourceRef(anchor, rich.anchorQuote()));   // anchorQuote 必须 1:1 对齐渲染文本

// 2. 打标 → Markdown
paragraph.createRun().setText(" " + prefix + id + "END ");
markdown = markitdown(markedDocx).replaceAll(Pattern.quote(prefix)+"(\\d+)END", "[S$1]");

// 3. 模型只返回 {"primarySourceId":"S12", ...}；严格查表
SourceRef ref = index.get(parseId(modelOutput));     // 查不到 → 条款标记「无法定位」，跳过
requirement.setSourceRefsJson(JSON.writeValueAsString(List.of(ref)));
```

前端（JS，核心 20 行）：

```js
const targets = rows.map(row => ({
  id: row.id,
  no: row.clause,
  quote: row.sourceRefs?.[0]?.quote ?? row.original,
  sourceRefs: row.sourceRefs,        // 关键：把 (anchor, quote) 原样下发
  title: row.title,
  page: pdfPage(row)
}));
await editor.command('configure', {targets, selectedId: currentId});
await editor.command('locate', {id: currentId});
```

WASM（Rust，核心 15 行）：

```rust
fn locate(session: &Session, target: &Value) -> &'static str {
    let ranges = if let Some(r) = target["sourceRefs"][0]["anchor"].as_str()
        .and_then(|a| session.host_anchor_range(a).ok().flatten()) {
        vec![r]                                   // 结构锚点：整段/整格/整行
    } else {
        session.host_quote_matches(target["quote"].as_str().unwrap_or("")).unwrap_or_default()
    };
    match ranges.len() { 1 => { session.sel = ranges[0].clone().into(); "matched" },
                         0 => "missing", _ => "ambiguous" }
}
```

### 8.6 常见修复代码片段

**(1) `anchorQuote` 被删除线/控件截断**：确认 `readNode()` 中 `del` / `deleted==true` / `checkbox` / `dropDownList` 分支**不调用 `resetAnchor`**，而是 `anchor.append(text); rememberAnchor(anchor, bestAnchor);`（§3.1 表）。

**(2) `missing` 自动降级**（前端）：
```js
export function fallbackQuoteCandidates(value){
  const raw=String(value||'').trim(); if(!raw){return [];}
  const seen=new Set([raw.replace(/\s+/g,' ')]), out=[];
  const push=item=>{const s=String(item||'').trim().replace(/\s+/g,' ');
    if(s.length>=6&&!/[☐☑☒■□]/.test(s)&&!seen.has(s)){seen.add(s);out.push(s);}};
  if(raw.includes('：')||raw.includes(' | '))
    raw.split(/：|\s*\|\s*/).sort((a,b)=>b.length-a.length).forEach(push);
  raw.split(/[，。；！？\n]+/).sort((a,b)=>b.length-a.length).forEach(push);
  raw.split(/\d+(?:[.,]\d+)?/).sort((a,b)=>b.length-a.length).forEach(push);
  return out.slice(0,4);
}
```

**(3) WASM 结构兜底**（规格书 §3.2，旧内核没有 `host_anchor_range` 时加到 `host_source_matches` 末尾）：
```rust
let matches = self.host_quote_matches_in(quote, story, &path)?;
if !matches.is_empty() { return Ok(matches); }
let paths: Vec<_> = self.doc.para_paths(story).into_iter()
    .filter(|p| p.0.starts_with(&path)).collect();
if let (Some(first), Some(last)) = (paths.first(), paths.last()) {
    if let Some(last_para) = self.doc.para(story, last) {
        return Ok(vec![(Pos::new(story, first.clone(), 0),
                        Pos::new(story, last.clone(), last_para.text.len()))]);
    }
}
Ok(Vec::new())
```

**(4) 表格行 anchor 必须精确到行**（规则路径）：`new SourceRef(block.anchor() + "/r" + rowIndex, quote)`；quote 用行级 `anchorQuoteForRow()`（空格拼接单元格，不含 `：` / ` | ` / vMerge 继承词），否则 wordcraft 的跨单元格空格检索匹配不到。

---

## 9. 验收与回归清单

### 9.1 合入后必跑

| # | 检查 | 命令 / 方法 | 期望 |
|---|---|---|---|
| 1 | 数据库列 | `show columns from requirement like 'source_refs_json'` | 存在 |
| 2 | 后端编译 | `mvn -f apps/api/pom.xml -q -DskipTests package` | 成功，无缺类 |
| 3 | 后端定位单测 | `mvn ... -Dtest=SourceNodeLocatorTest,WordRichTextExtractorTest,WordTableGridTest` | 全绿 |
| 4 | 前端单测 | `npm run test:web` | 全绿 |
| 5 | 编辑器资源 | `npm --prefix apps/web run craft:prepare` | 无 sha256 / patchSha256 报错 |
| 6 | 构建 | `npm --prefix apps/web run build` | 产物含定位文案与新 wasm |
| 7 | 静态资源 | 对比 `build.json` 与部署 wasm 哈希 | 一致 |

### 9.2 端到端手工验收（用复杂样例 `RFQ-中英文表格解析样例.docx` / `phase2-sample.docx`）

| # | 场景 | 期望 |
|---|---|---|
| 1 | 上传 DOCX、解析 | 日志 `通道=markitdown`；`source.md` 含 `[S编号]`；`source_refs_json` 非空 |
| 2 | 点条款卡片 | 左侧原文滚屏并高亮整段/整格，状态 `matched` |
| 3 | 合并单元格 / 多级表头行 | 定位到正确逻辑列，不串列 |
| 4 | 含删除线（`500800`）的段落 | 高亮整句，不半句截断 |
| 5 | 勾选框 `☒ FAT ☒ SAT ☐ 第三方` | 整句高亮，不被控件截断 |
| 6 | 下拉框占位 `Choose an item.` | 单元格可定位 |
| 7 | 同文重复引文的两条条款 | 不 `ambiguous`，各自定位到自己位置 |
| 8 | 点「定位当前条款」 | 与自动定位一致，`locationConfirmation` 提示出现 |
| 9 | 历史原文预览「定位到要求原文 / 定位到历史答复」 | 分别落到不同 `sourceRefs` 锚点 |
| 10 | 编辑批阅稿增删段落后 | 能看到 `missing` 提示（结构漂移属预期，需重新导入） |
| 11 | PDF 原件 | `page` 状态可跳页，不报 `unsupported` |
| 12 | 评测页「原文定位率」 | 与抽样核对一致（防编造口径） |

### 9.3 回归红线

- 禁止把 `requirementText`（模型改写）写进 `SourceRef.quote`；
- 禁止用物理 `cells.get(col)` 对齐逻辑表头；
- 禁止在 `anchorQuote` 里混入自动编号、文本框文字、`[已勾选]` 等语义标记；
- 禁止把 `ambiguous` 静默处理成第一个命中；
- 禁止跳过 `craft:prepare` 直接发布前端产物。

---

## 附录 A：文件索引

| 层 | 文件 | 关键位置 |
|---|---|---|
| 后端·文本 | `apps/api/.../integration/parse/WordRichTextExtractor.java` | L34-49、L64-100、L149-230、L322-337 |
| 后端·网格 | `WordTableGrid.java` | L42-79、L89-134 |
| 后端·打标 | `WordMarkdownReader.java` | L115-147、L170-195、L197-289、L360-407 |
| 后端·索引 | `SourceNode.java` / `SourceNodeIndex.java` | 全文 / L18-73、L109-127 |
| 后端·决策 | `WordMarkdownExtractor.java` | L33-45、L295-459、L462-464 |
| 后端·数据 | `SourceRef.java` / `RawBlock.java` / `ExtractedRequirement.java` | 全文 / L110-158 |
| 后端·规则 | `DocxBlockReader.java` / `RuleBasedExtractor.java` | L77-78、L110、L195-199 / L127-145、L225-241 |
| 后端·服务 | `ParseService.java` / `RequirementView.java` / `EvalService.java` | L223-285、L684-693 / 全文 / L385-418 |
| 后端·配置 | `application.yml` / `db/init.sql` / `mapper/RequirementMapper.xml` | L86-120 / L423-425 / L7、L70、L96 |
| 前端·锚点 | `documentAnchors.js` / `officeClauseLink.js` | 全文 |
| 前端·目标 | `craftClauseTargets.js` | L7-28、L30-61、L63-116 |
| 前端·桥接 | `craftEditorBridge.js` | L137-151、L156-191、L307 |
| 前端·界面 | `components/CraftSourcePane.jsx` | L96-103、L204-242 |
| 编辑器 | `packages/craft-editors/site/original-comments.js` | L26-37 |
| WASM 补丁 | `packages/craft-editors/wordcraft-classic-comments.patch` | L447-547、L1540-1560、L1638-1701、L1775-1809 |
| 部署 | `apps/web/scripts/prepare-craft-editors.mjs` | 全文 |
| 规格 | `docs/rfq-model-driven-locator-export-spec.md` | §0、§3、§5.5、§6 |
| 分支 | `合并追踪清单.md` / `merge-kit/*.patch` | §一、§flat/03 降级项、§三 |

## 附录 B：日志关键字速查

`document.parse.start` / `document.parse.read` / `document.parse.read.truncated` / `document.parse.extract` / `document.parse.failed`
`document.parse.word.markdown.saved` / `.save_failed` / `.grid.failed`
`document.parse.word.llm.start` / `.single` / `.batching` / `.plan` / `.batch` / `.batch.summary` / `.batch.failed` / `.failed`
`document.parse.word.table.merged`
`document.parse.llm.skipped` / `document.parse.llm.summary`
`Markdown 缺少唯一来源标记` / `模型未交代 N 处 Word 来源` / `模型返回了无效的忽略来源` / `模型返回了空条款`

## 附录 C：配置速查

`RFQ_LLM_ENABLED`（false）、`RFQ_LLM_URL`、`RFQ_LLM_MODEL`、`RFQ_LLM_API_KEY`、`RFQ_LLM_BATCH_CHARS`（60000）、`RFQ_LLM_BATCH_BLOCKS`（20）、`RFQ_MARKITDOWN_PYTHON`（python）、`RFQ_MARKITDOWN_TIMEOUT`（60s）、`RFQ_WORD_MARKDOWN_SAVE_PAYLOAD`（true）、`RFQ_WORD_MARKDOWN_MAX_CHARS`（0=不限）、`RFQ_PARSE_MAX_BLOCKS`（5000）、`RFQ_LLM_LOG_PAYLOAD`（false）。

## 附录 D：FAQ

**Q：关掉 LLM 还能定位吗？** 能，前提是合了 `06`。规则路径由 `DocxBlockReader` 写 `anchorQuote` / `rowAnchorQuotes`，`RuleBasedExtractor` 生成 `SourceRef`；只是没有模型的多编号决策与 `answerSlotId`。

**Q：为什么 `sourceRefs` 有值还是 `missing`？** 按 7.4 → 7.5 → 7.6 顺序查：targets 是否带 `sourceRefs`、WASM 是否是新版、批阅稿结构是否漂移。

**Q：能不能直接把 `requirementText` 当 quote？** 不能。它是模型改写文本，wordcraft 里找不到，也是「原文定位率」要防的编造来源。

**Q：定位率 100% 但界面高亮不全？** 两套口径：评测是归一化子串包含（§3.7），高亮靠 anchor/quote 结构匹配（§5）。查 `anchorQuote` 与 `para.text` 的 1:1 对齐。

**Q：合 06 后又合 02 会怎样？** 4 个高频文件冲突，且 06 已自带升级版解析文件，不要重复合。

**Q：`answerSlotId` 是干嘛的？** 指向可打勾/选下拉/填文字的单元格，作为额外的 `SourceRef` 追加，供导出回填定位（详见规格书 §4）；也用于历史答复定位。

---

_本手册随代码演进更新；改动定位链路后请同步更新第 6 章差异矩阵与第 9 章验收清单。_
