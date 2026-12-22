# FEP RFQ Agent 抽取、入库、召回、定位与导出改造实施文档（开发规格书）

> **用途说明**：本文档面向代码生成与开发实施（可直接交由 WorkBuddy 按模块/阶段逐项实现），所有文件路径、类名、方法名、JSON 字段与 OOXML 规则均已与当前仓库代码对齐。
>
> **基准测试样例**：`评测/demo/复杂Word解析与回填样例_RFQ.docx`（包含自动编号、样式删除线、审阅修订、行内/表格勾选框、下拉框、单元格多段落、纵向合并单元格、Comply/Not Comply 独立列、结论+备注分列）。

---

## 0. 总体约束与目标

1. **零数据库表结构变更**：复用现有 JSON `payload` 与 `source_refs_json`，不修改 `init.sql` 表结构。
2. **不修改 Rust/WASM 编辑器内核**：直接激活 `wordcraft` 补丁中已原生支持的 `sourceRefs: [{ anchor, quote }]` 结构子树定位能力（见 `packages/craft-editors/wordcraft-classic-comments.patch`）。
3. **打通完整闭环**：
   `复杂 Word OOXML 双视图解析` → `结构化原子切块` → `纯净语义入库与索引` → `非阻塞混合精排召回` → `前端抽屉双锚点定位 + Top-N 差异展示` → `原件打勾 / 下拉选值 / Comply 与备注分列回填导出`。

---

## 1. 模块清单与改动范围总览

| 阶段 | 模块 | 文件路径 | 改动类型 |
| :--- | :--- | :--- | :--- |
| **Phase 1** | 定位闭环 & 停用无效索引 | `apps/api/src/main/java/com/naura/rfq/service/MatchEvaluator.java` | 修改（补吐 `originalText`） |
| **Phase 1** | 定位闭环 | `apps/web/src/components/HistoryOriginalPreview.jsx` | 修改（传 `sourceRefs` + 双锚点 + 降级） |
| **Phase 1** | 定位闭环 & Top-N | `apps/web/src/components/RequirementMatchPanel.jsx` | 修改（放开 Top-N + 差异 Tag + 传完整 `candidate`） |
| **Phase 1** | 抽屉式预览 | `apps/web/src/pages/ResponsePage.jsx` | 修改（来源点击改抽屉挂载 `HistoryOriginalPreview`） |
| **Phase 1** | 清理无效入库 | `apps/api/src/main/java/com/naura/rfq/service/CapabilityLibraryService.java` | 修改（移除 `CAPABILITY` 中台 `index.enqueue`） |
| **Phase 2** | 复杂 Word 解析 | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordRichTextExtractor.java` | **新增**（OOXML 双视图解析器） |
| **Phase 2** | 复杂 Word 解析 | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordSourceBody.java` | 修改（递归解包 `CTSdtRun` / `CTSdtCell`） |
| **Phase 2** | 复杂 Word 解析 | `apps/api/src/main/java/com/naura/rfq/integration/parse/DocxBlockReader.java` | 修改（接入 `WordRichTextExtractor` + `vMerge` 展开） |
| **Phase 2** | 切块与 Prompt | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordMarkdownReader.java` | 修改（保留 `row/cell/para` 粒度 + 双视图） |
| **Phase 2** | 切块与 Prompt | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordMarkdownBatches.java` | 修改（合并单元格组与条款原子批） |
| **Phase 2** | Prompt 规则 | `apps/api/src/main/java/com/naura/rfq/integration/parse/RequirementExtractionPrompt.java` | 修改（增加 `~~作废划线~~`、`[已勾选]`、`[下拉选值:]` 规则） |
| **Phase 2** | 原件回填导出 | `apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java` | 修改（`Note` 拆分为 `conclusion` + `remark`） |
| **Phase 2** | 原件回填导出 | `apps/api/src/main/java/com/naura/rfq/integration/export/AnnotatedOriginal.java` | 修改（打勾、下拉选值、结论/备注双列路由、防重复覆盖） |
| **Phase 3** | 召回与精排 | `apps/api/src/main/java/com/naura/rfq/integration/standardreply/StandardReplyIndexClient.java` | 修改（解析返回 `score`） |
| **Phase 3** | 召回与精排 | `apps/api/src/main/java/com/naura/rfq/service/MatchTextScorer.java` | 重构（混合打分 + 软惩罚 + `diffFlags`） |
| **Phase 3** | 召回与精排 | `apps/api/src/main/java/com/naura/rfq/service/MatchEvaluator.java` | 修改（解除单条 `!synced()` 阻塞、能力库不短路、候选回退） |
| **Phase 4** | 中台过滤扩展（按需） | `StandardReplyIndexClient.java`、`HistoryRfqReviewService.java`、`MatchEvaluator.java` | 修改（新增 `filter_fields`，去掉 `id in (100)` 与文本前缀拼接） |

---

## 2. Phase 1：定位闭环、前端 Top-N 展示与清理无效入库

### 2.1 后端 `MatchEvaluator.writeCandidates` 补全字段
- **文件**：`apps/api/src/main/java/com/naura/rfq/service/MatchEvaluator.java`（约 L419-L432）
- **改动**：
  1. 在复制给前端 `row` 的字段列表中加入 `"originalText"`（从 `source.payload()` 读取）。
  2. 为后续 Phase 3 预留并透传可选字段：`scoreDetail`（`{ semantic, lexical, final }`）与 `diffFlags`（字符串或对象数组）。

### 2.2 前端激活 `wordcraft` 原生 `sourceRefs` 子树定位 + 双锚点切换
- **文件**：`apps/web/src/components/HistoryOriginalPreview.jsx`
- **背景**：`wordcraft` 补丁（`wordcraft-classic-comments.patch` L1398-L1403, L1496-L1501）已支持从 `target.sourceRefs` 读取 `{ anchor, quote }` 并调用 `host_source_matches(anchor, quote)`，但当前组件只传了 `quote`，导致退化为全文搜索。
- **改动要求**：
  1. 新增 props：`mode`（`'requirement' | 'answer'`，默认按 `row.requirementAnchor ? 'requirement' : 'answer'`），支持组件顶部一键切换 **「定位到要求原文」** / **「定位到历史答复」**（当 `requirementAnchor` 和 `answerAnchor` 都存在时显示切换按钮）。
  2. 根据 `mode` 取对应 `rawAnchor`（`requirementAnchor` 或 `answerAnchor`）：
     - 解析 `part = rawAnchor.startsWith('answer:') ? 'answer' : 'main'`；
     - 剥离前缀得到 `cleanAnchor = rawAnchor.replace(/^(?:main|answer):/, '')`；
     - 取对应 `quote`：`mode === 'answer' ? (row.answer || '') : (row.originalText || row.requirement || '')`。
  3. 当 `engine === 'wordcraft'` 且 `cleanAnchor` 有效（以 `body/`、`footnote/`、`endnote/` 或 `selection:word:` 开头）时，构造 `target` 必须带上：
     ```js
     const target = {
       id: targetId,
       quote,
       title,
       description,
       editable: false,
       page: pageNumber > 0 ? pageNumber - 1 : null,
       ...(engine === 'wordcraft' && cleanAnchor
         ? { sourceRefs: [{ anchor: cleanAnchor, quote }] }
         : {}),
     };
     ```
  4. **二级降级重试**：监听 `wordcraft:reviewResult`（`request === 1`），如果 `payload.result?.status !== 'matched'`，且当前 `cleanAnchor` 包含列/段层级（如 `body/12/r4/c2/0`）或 `quote !== fallbackQuote`：
     - 发送 `request: 2`：把 `anchor` 上移到行级（`cleanAnchor.replace(/\/c\d+(?:\/\d+)?$/, '')`），`quote` 换为 `row.requirement`（取前 40 字有效片段）或 `row.clauseNo`；
     - 若仍未命中，展示友好提示并附带可读路径（如 `cleanAnchor` 解析出的“表格行/条款号”）。

### 2.3 前端比对面板与应答页抽屉预览
- **文件 1**：`apps/web/src/components/RequirementMatchPanel.jsx`
  - 移除 L78 与 L165 的 `stage.library === 'history_rfq' ? stage.candidates?.slice(0, 1) : stage.candidates` 硬截断；
  - 改为：默认直接展示第 1 条候选；当 `stage.candidates.length > 1` 时，在下方提供折叠按钮「展开其余 N 条相似参考」（最多展示前 5 条），每条均支持「采纳为本条参考」与「查看原文」。
  - `onOpenSource` 回调签名改为 `onOpenSource(sourceDocument, candidate)`（把完整 `candidate` 传出去，而不仅仅是 `sourceDocument`）。
  - 在 `Candidate` 头部渲染 `diffFlags` 彩色 `Tag`（如 `NUMERIC_DIFF` 红色、`NEGATION_DIFF` 红色、`CONDITION_DIFF` 橙色、`CUSTOMER_DIFF` 蓝色）及 `scoreDetail` 提示。
- **文件 2**：`apps/web/src/pages/ResponsePage.jsx`（约 L861）
  - 将 `onOpenSource` 从 `navigate('history', ...)` 改为打开当前页右侧 Ant Design `<Drawer>`（宽度建议 `65%` 或 `820px`），内部挂载 `<HistoryOriginalPreview buId={project.buId} documentId={preview.doc.id} row={preview.candidate} />`，避免跳离应答工作台。

### 2.4 停止 `CAPABILITY` 能力库的无效中台索引同步
- **文件**：`apps/api/src/main/java/com/naura/rfq/service/CapabilityLibraryService.java`（L224, L255）
- **改动**：移除 `publish()` 与 `revoke()` 中对 `index.enqueue(Library.CAPABILITY, ...)` 的调用（能力库在 `CapabilityMatch` 中走纯本地结构化查询，不走知识中台）。

---

## 3. Phase 2：复杂 Word 解析、切块与原件回填导出

### 3.1 新增 OOXML 双视图解析器 `WordRichTextExtractor`
- **新增文件**：`apps/api/src/main/java/com/naura/rfq/integration/parse/WordRichTextExtractor.java`
- **核心输出结构**：
  ```java
  public record RichText(
      String semanticText,      // 给 LLM 抽取 & 向量入库用（带 [已勾选]/[未勾选]/[下拉选值:]/~~划线~~ 标记）
      String cleanValidText,    // 剔除所有 ~~划线~~ 后的有效文本（用于向量入库与本地精排）
      String anchorQuote,       // 给 wordcraft 定位用的原件连续未删改可见片段（不含自动编号、不含人为标记）
      String paraId,            // w14:paraId 属性值（可空）
      List<ControlInfo> controls // 段落内识别到的勾选框/下拉框列表（供导出复用）
  ) {}

  public record ControlInfo(
      String kind,              // "checkbox_sdt" | "checkbox_ff" | "checkbox_sym" | "dropdown_sdt" | "dropdown_ff"
      String tag,               // w:tag 或 w:alias（可空）
      String label,             // 紧邻的选项文本（如 "Comply"、"Not Comply"）
      boolean checked,          // checkbox 当前状态
      String selectedValue,     // dropdown 当前选中值（占位符时为 ""）
      List<String> options      // dropdown 可选枚举列表
  ) {}
  ```
- **OOXML 解析规则（使用 `XmlCursor` 遍历 `CTP` 子节点）**：
  1. **命名空间常量**：
     - `W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"`
     - `W14_NS = "http://schemas.microsoft.com/office/word/2010/wordml"`
  2. **自动编号还原**：检查 `paragraph.getCTP().getPPr().getNumPr()`，借助 `XWPFDocument.getNumbering()` 解析 `numFmt` 与 `lvlText`（如 `1.%1`）并维护层级计数器；还原后的编号拼在 `semanticText` / `cleanValidText` 开头，**不拼入 `anchorQuote`**。
  3. **样式删除线**：若 `<w:rPr>` 包含 `<w:strike/>`（且 `val` 不为 `false`/`0`）或 `<w:dstrike/>`：
     - `semanticText` 输出 `"~~" + text + "~~"`；
     - `cleanValidText` 跳过；
     - `anchorQuote` 截断当前连续片段（取段落中最长的一段非删除线连续文本作为 `anchorQuote`）。
  4. **审阅修订 `<w:del>` 与 `<w:ins>`**：
     - `<w:del>` 内的 `<w:delText>`：`semanticText` 输出 `"~~" + text + "~~"`，`cleanValidText` 与 `anchorQuote` 跳过；
     - `<w:ins>` 内的 `<w:r>`：正常计入全部视图。
  5. **内容控件 `<w:sdt>`（递归处理行内 `CTSdtRun`）**：
     - 若 `<w:sdtPr>` 下存在 `<w14:checkbox>`：读 `<w14:checked w14:val="..."/>`（`"1"` 或 `"true"` 为已勾选），`semanticText` 输出 `"[已勾选]"` 或 `"[未勾选]"`，记录 `ControlInfo("checkbox_sdt", ...)`。
     - 若 `<w:sdtPr>` 下存在 `<w:dropDownList>` 或 `<w:comboBox>`：
       - 读取所有 `<w:listItem w:displayText="..." w:value="..."/>` 作为 `options`；
       - 若 `<w:sdtPr>` 存在 `<w:showingPlcHdr/>`，视为未填写占位符（`selectedValue = ""`，`semanticText` 输出 `"[下拉未选]"`）；
       - 否则读取 `<w:sdtContent>` 文本作为 `selectedValue`，`semanticText` 输出 `"[下拉选值: " + selectedValue + "]"`，`anchorQuote` 保留纯文本 `selectedValue`。
     - 其他普通 `<w:sdt>`：递归遍历 `<w:sdtContent>`。
  6. **旧版窗体域 `<w:fldChar>` + `<w:ffData>`**：
     - `<w:checkBox>`：检查 `<w:checked>`（存在且 `val` 非 `0`/`false`）或 `<w:default>`，输出 `"[已勾选]"` / `"[未勾选]"`；
     - `<w:ddList>`：读 `<w:result w:val="idx"/>` 索引 `<w:listEntry>` 列表，输出 `"[下拉选值: ...]"`.
  7. **Wingdings 符号与 Unicode 勾选符**：
     - `<w:sym w:font="Wingdings..." w:char="F0FE|F0FD|00FE"/>` 或 Unicode `☑`/`☒`/`■` → `"[已勾选]"`；
     - `<w:sym w:font="Wingdings..." w:char="F0A8|F06F|00A8"/>` 或 Unicode `☐`/`□` → `"[未勾选]"`。

### 3.2 改造 `WordSourceBody`、`DocxBlockReader` 与 `WordMarkdownReader`
- **`WordSourceBody.java`**：扩展 `readElements`，除 `CTSdtBlock` 外，表格单元格层兼容 `CTSdtCell`（若表格行内单元格被 `<w:sdt>` 包裹则解包取出 `<w:tc>`）。
- **`DocxBlockReader.java`**：
  - `nativeParagraphText` / `readBody` 改为调用 `WordRichTextExtractor`；
  - 表格读取时解析 `<w:tcPr><w:vMerge>`：当 `vMerge` 存在且 `val == null`（即 `continue`）时，在逻辑文本网格中继承上一行同列的文本，并在表格元数据中标记合并行范围 `[startRow, endRow]`。
- **`WordMarkdownReader.java` & `WordMarkdownBatches.java`**：
  - 表格行不再把所有单元格段落用空格拍扁成单个无边界字符串；在 Markdown 与 `RawBlock` 中保留单元格列分隔，并为含多段落的单元格保留 `rowAnchor + "/c" + cellIndex + "/" + paraIndex` 细粒度锚点。
  - `WordMarkdownBatches` 在切分批次时：
    1. 属于同一个 `vMerge` 纵向合并组的行必须放在同一批的 `primary` 内，禁止拆开；
    2. 优先在 `Heading` 处断开；跨批长表自动带回多级表头；跨批正文保留前后 1 个原子块 overlap。
- **`RequirementExtractionPrompt.java`**：补充 3 条明确规则：
  - `~~...~~` 包裹的内容为已划掉的作废文字，**不得**作为有效规格或要求抽取；
  - `[已勾选]` / `[未勾选]` 表示勾选框状态，抽取历史答复或客户选项时必须以 `[已勾选]` 项为准；
  - `[下拉选值: X]` 表示下拉框已选值，`[下拉未选]` 表示留空待填。

### 3.3 原件回填导出改造（支持打勾、下拉选值、分列回填与左边标注协调）

#### A. 扩展 `AnnotatedOriginal.Note`（区分结论与备注）
- **文件**：`apps/api/src/main/java/com/naura/rfq/integration/export/AnnotatedOriginal.java`、`apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java`
- **数据结构**：
  ```java
  public record Note(
      String anchor,
      String quote,
      String text,           // 兼容旧模式（完整拼接文本，用于批注模式或无分列场景）
      String conclusion,     // 结构化结论："Comply" | "有条件 Comply" | "不满足" | "不适用"
      String remark,         // 详细说明/偏离条件（draft，可空）
      boolean indexedWordSource
  ) {}
  ```
- 在 `ApprovedDocumentExportService.validateContents` 中，直接从 `row` / `response` 取出 `conclusion` 和 `remark`（`ResponseService.answerDraft(response)`）传入 `Note`。

#### B. 左边标注与右边应答的协调规则
1. **底板文件原则**：正式对外导出（`ApprovedDocumentExportService.download`）始终以**原始未污染客户原件**为底板，左边 `selection:word:...` 仅作为定位锚点使用，不把内部评审讨论批注带给客户。
2. **两阶段执行（保持现有防位移机制）**：
   - **Phase A（全量定位）**：先将所有 `Note` 的 `anchor`（无论来自 `selection:word:...`、`body/...` 还是 `indexedWordSource`）解析为内存中的 `XWPFTableRow` 或 `XWPFParagraph` 引用；
   - **Phase B（统一回填）**：再按槽位路由规则统一改写 XML，避免先写导致后续行文本变化而定位失败。

#### C. 表格行多列槽位路由与控件回填算法（`AnnotatedOriginal.wordWithAnswers`）
当定位结果落在表格某一行 `XWPFTableRow row` 内（无论左边标注的是该行的哪一列），先分析该表表头（合并多级表头）识别 3 类列索引：
- `complyCheckCol` & `notComplyCheckCol`（如表 2 的 `Comply` 列和 `Not Comply` 列，或 `Yes` / `No` 列）；
- `conclusionCol`（单列应答结论，表头匹配 `compliance|comply|应答结论|应答|答复|回复|status|rev`）；
- `remarkCol`（独立备注列，表头匹配 `remark|comment|explanation|deviation|备注|偏离说明|说明`）。

按以下优先级执行回填：

1. **场景 1：存在独立打勾列（`complyCheckCol >= 0 && notComplyCheckCol >= 0`，如样例表 2 `3.1`/`3.2`）**
   - 映射目标列：`Comply` → `complyCheckCol`；`不满足` → `notComplyCheckCol`；`有条件 Comply` → 若存在 `partialCheckCol` 则勾该列，否则按配置勾 `complyCheckCol` 并在备注列注明偏离。
   - 对目标列执行 **`setCheckboxCell(cell, true)`**，对互斥列执行 **`setCheckboxCell(cell, false)`**：
     - 若格内有 `<w:sdt><w14:checkbox>`：修改 `<w14:checked w14:val="1|0"/>`，并将 `<w:sdtContent>` 中 `<w:t>` 设为 `☑`（`\u2612`）或 `☐`（`\u2610`）；
     - 若格内有 `<w:ffData><w:checkBox>`：修改 `<w:checked w:val="1|0"/>`；
     - 若为空白格：目标格写入 `☑`（或 `✓`），互斥格清空。
   - 若 `remarkCol >= 0` 且 `remark` 非空：写入 `remarkCol`（幂等替换，不重复追加）。

2. **场景 2：单结论列内含多选勾选框组（如样例表 1 `2.1`：`☐ Comply / ☐ Partial Comply / ☐ Not Comply`）**
   - 扫描该单元格内所有勾选框及其紧邻标签文本，按**结论语义映射表**匹配目标项：
     - `Comply` ↔ `comply|compliant|yes|满足|完全满足`（排除含 `not|non|partial|不|部分`）
     - `有条件 Comply` ↔ `partial|conditional|deviation|with comment|有条件|部分`
     - `不满足` ↔ `not comply|non-compliant|no|不满足|偏离`
     - `不适用` ↔ `n/a|not applicable|不适用`
   - 命中项置勾选（`1` / `☑`），同格内其余互斥勾选框置未勾选（`0` / `☐`）。
   - 若 `remarkCol >= 0` 且 `remark` 非空，写入 `remarkCol`。

3. **场景 3：单结论列内含下拉框（如样例表 1 `2.2`）**
   - `<w:sdt><w:dropDownList>`：遍历 `<w:listItem>`，按上述语义映射表找到匹配项 `matchedDisplayText`；删除 `<w:sdtPr>` 下的 `<w:showingPlcHdr/>`；把 `<w:sdtContent>` 中首个 `<w:t>` 更新为 `matchedDisplayText`（删除多余 `<w:r>`，保留原字体样式）。
   - `<w:ffData><w:ddList>`：在 `<w:listEntry>` 中找到匹配下标 `idx`，写入 `<w:result w:val="idx"/>`。
   - 若所有下拉选项都无法匹配：降级为不破坏下拉控件，改为写入 `remarkCol` 或挂一条 Word 批注。

4. **场景 4：单结论列为纯文本单元格（如样例表 1 `2.3`）**
   - 若存在 `remarkCol` 且 `remarkCol != conclusionCol`：
     - `conclusionCol` 写入简洁结论（如原件为英文表头写 `Comply` / `Partial Comply` / `Not Comply`，中文表头写 `Comply` / `有条件 Comply` / `不满足`）；
     - `remarkCol` 写入 `remark`（`Comply` 且无偏离时留空，避免无意义冗余）。
   - 若无独立 `remarkCol`：在 `conclusionCol` 写入 `remark.isBlank() ? conclusion : conclusion + "：" + remark`。
   - **幂等防重复**：若单元格原有文本与待写入文本归一化后一致则跳过；若不一致且为旧历史答复则先清空再写入。

5. **场景 5：非表格正文段落（如样例第 1 章 `1.1 ~ 1.5`）**
   - `wordInBody == true`：若段落内本身存在未填的应答控件则按上述规则回填；否则在段末换行追加 `[应答：Comply]` 及备注。
   - `wordInBody == false`（批注模式）：直接挂在定位到的段落/精确选区上生成正式 Word 批注（保留现有 `AnnotatedOriginal.word` 行为）。

---

## 4. Phase 3：召回与可解释精排重构

### 4.1 保留中台语义相似度分
- **文件**：`apps/api/src/main/java/com/naura/rfq/integration/standardreply/StandardReplyIndexClient.java`
- **改动**：
  - `SearchHit` 扩展为 `record SearchHit(String id, int version, double score)`；
  - 解析 `hit.path("score").asDouble(0.0)`（兼容 `similarity` 字段名，若中台返回 0~100 则归一化到 0~1）。

### 4.2 重构 `MatchTextScorer`（混合打分 + 软惩罚 + 差异标签）
- **文件**：`apps/api/src/main/java/com/naura/rfq/service/MatchTextScorer.java`
- **版本号升级**：`VERSION = "rfq-hybrid-v2"`
- **返回结构**：
  ```java
  record ScoreResult(
      double finalScore,
      double semanticScore,
      double lexicalScore,
      double contextBonus,
      List<String> diffFlags,   // 如 "NUMERIC_DIFF", "NEGATION_DIFF", "CUSTOMER_DIFF", "CONDITION_DIFF"
      String diffSummary        // 人类可读差异摘要，如 "数值差异: 30μm vs 50μm"
  ) {}
  ```
- **核心算法**：
  1. **废除 `[不无未]` 单字正则**：否定词正则改为完整否定/禁止短语：
     `(?:禁止|不得|不能|不可|不含|不包含|不得高于|不得低于|不超过|不低于|不少于|不大于|无须|无需|\b(?:cannot|can['’]t|must not|shall not|not allowed|without|exclude|no longer)\b)`
     彻底避免误杀“不锈钢”、“无尘室”、“未固化”。
  2. **数值与单位集合归一化**：
     - 复用 `CapabilityMatch` 单位换算系数（`μm`/`mm`/`m`、`Pa`/`kPa`/`MPa`、`g`/`kg`、`s`/`min`/`h`）；
     - 比较符归一化（`≤`/`<=`/`不超过`/`不大于` → `LE`；`≥`/`>=`/`不低于`/`不少于` → `GE`）；
     - 改为**无序集合比对**，不再要求出现顺序完全一致。
  3. **融合打分公式**：
     - `lexicalScore`：中英文词元 + 型号/标准号（如 `[A-Z]{2,}[-\s]?\d+`）加权 Dice 系数；
     - `contextBonus`：同客户（使用互含 `related` 逻辑，支持全称/简称）+0.05，同机型 +0.05；
     - 冲突惩罚 `penalty`：存在 `NUMERIC_DIFF` 扣 `0.12`，存在 `NEGATION_DIFF` 扣 `0.20`（**不再直接归零**）；
     - 若有中台 `semanticScore > 0`：`finalScore = clamp(0.65 * semanticScore + 0.25 * lexicalScore + contextBonus - penalty, 0, 1)`；
     - 若无中台分（本地兜底未同步条目）：`finalScore = clamp(0.85 * lexicalScore + contextBonus - penalty, 0, 1)`。

### 4.3 `MatchEvaluator` 编排与非阻塞优化
- **文件**：`apps/api/src/main/java/com/naura/rfq/service/MatchEvaluator.java`
- **改动**：
  1. **解除单条 `!synced()` 阻塞整库**：移除 L278-L281 的整库 `INDEX_NOT_READY` 拦截；改为仅对 `synced == true` 的记录发中台检索，把少量 `synced == false` 的记录直接并入本地 `ids` 候选池参与精排，并在 `stage` 中写入 `partialIndex: true`、`unsyncedCount: N`。
  2. **命中单条版本不一致不阻塞整库**：L303-L306 遇到 `hit.version() != source.version()` 时跳过该旧索引命中（并将本地最新版补入候选池），不直接整库 `blocked`。
  3. **客户名宽松匹配**：`contextReason()` 中 `customer` 不再因 `!sameText` 直接硬淘汰，改为在 `MatchTextScorer` 中降权并标 `CUSTOMER_DIFF`。
  4. **存在 `diffFlags` 降级自动结论**：若最高分候选带有 `NUMERIC_DIFF` / `NEGATION_DIFF` / `CONDITION_DIFF`，自动预填结论强制为 `"待确认"`（不自动填 `"Comply"`）。
  5. **标准回复支持候选回退**：`writeCandidates` 中 `standard_reply` 的 `limit` 改为 `5`；若 Top-1 `conditions` 不兼容，标记 `conditionStatus = "different"` 并检查后续候选，不再直接整库 `miss`。
  6. **能力库不被文本库短路**：`evaluate()` 中，若 `input.order()` 包含 `CAPABILITY` 且上下文有设备指标，即使前面文本库命中也继续执行 `CAPABILITY` 阶段，并在结果中展示能力核验结论（防止硬指标 `不满足` 被掩盖）。

---

## 5. Phase 4：中台元数据过滤扩展（按需，突破 100/800 条上限）

> 前置条件：需确认知识中台 `:search` 的 `filter` 支持 `or` 组合，且支持更新或重建数据集 `filter_fields`。

1. **`StandardReplyIndexClient.addDatasetConfig`**：
   - `filter_fields` 扩展为：`bu_id`, `group_id`, `document_id`, `scope`, `project_id`, `validity`, `locatable`, `record_version`。
2. **`HistoryRfqReviewService.publish`**：
   - 去掉 `recallContext()` 对 `requirement_text` 的 `"客户：…；机型：…"` 文本拼接，保持语义向量纯净；
   - “仅当前项目”的历史条款同步入中台，设置 `scope="仅当前项目"`, `project_id=<projectId>`；BU 共享设置 `scope="BU共享"`, `project_id="__BU__"`。
3. **`MatchEvaluator.textStage` & `StandardReplyIndexClient.search`**：
   - 移除 `MAX_SEARCH_IDS = 100` / `MAX_SCOPED_SEARCH_IDS = 800` 及 `id in (...)` 分批循环；
   - 改为单次服务端元数据过滤查询（`top_k = 40`），再用返回 ID 批量回查 MySQL 权威表。

---

## 6. 自动化验收测试用例（基于基准样例）

实施完成后，必须针对 `评测/demo/复杂Word解析与回填样例_RFQ.docx` 编写并跑通以下单元测试（放在 `apps/api/src/test/java/com/naura/rfq/`）：

1. **`WordRichTextExtractorTest`**
   - `1.1 ~ 1.5`：还原自动编号 `1.1`~`1.5`，且 `anchorQuote` 不含编号；
   - `1.2`：`semanticText` 含 `~~ISO Class 5~~` 与 `ISO Class 4`，`cleanValidText` 不含 `ISO Class 5` 且保留 `ISO Class 4` 与 `不锈钢`；
   - `1.3`：`cleanValidText` 含 `800` 且不含 `500`；
   - `1.4`：识别出 3 个勾选框，`FAT=true`、`SAT=true`、`第三方机构认证=false`；
   - `1.5`：识别出下拉框已选值 `SECS/GEM (E30/E37)`；
   - `2.2`：识别出下拉框为占位符（`selectedValue == ""`）；
   - `3.1` & `3.2`：`3.2` 正确继承纵向合并列 `EHS 安全规范`。
2. **`AnnotatedOriginalExportTest`**
   - 输入 `复杂Word解析与回填样例_RFQ.docx`，分别传入以下模拟定稿结果并执行 `wordWithAnswers`：
     - `2.1`（锚点指向规格列）：`conclusion="Comply"`, `remark="实测 WiW 1.8%"` → 验证导出后 `r21_comply` 的 `w14:checked="1"` 且显示 `☑`，其余两项为 `0`/`☐`，`Remarks` 列写入 `"实测 WiW 1.8%"`；
     - `2.2`：`conclusion="Comply"`, `remark=""` → 验证 `r22_dd` 的 `showingPlcHdr` 已删除且文本为 `Comply`，`Remarks` 列为空；
     - `2.3`：`conclusion="Comply"`, `remark="激光对准 ±20 μm"` → 验证 `Compliance` 列为 `Comply`，`Remarks` 列为 `"激光对准 ±20 μm"`；
     - `3.1`（锚点模拟 `selection:word:...` 指向条款列）：`conclusion="Comply"` → 验证 `Comply` 列 `r31_yes` 为 `1`/`☑`，`Not Comply` 列 `r31_no` 为 `0`/`☐`；
     - `3.2`：`conclusion="不满足"`, `remark="切断时间 0.8s"` → 验证 `Not Comply` 列 `r32_no` 为 `1`/`☑`，`Comply` 列 `r32_yes` 为 `0`/`☐`，`Comments` 列写入 `"切断时间 0.8s"`；
   - 验证导出后的 `.docx` 可被 Apache POI 重新无错加载，且再次执行相同导出不会产生重复文本。
3. **`MatchTextScorerTest`**
   - 验证 `"不锈钢材质，精度 ≤ 30μm，温度 20℃"` 与 `"温度 20℃，精度不超过 0.03mm，SUS304"` 不再返回 0 分，且无 `NUMERIC_DIFF`；
   - 验证 `"精度 ≤ 30μm"` 与 `"精度 ≤ 50μm"` 不归零，但产出 `NUMERIC_DIFF` 且分数被惩罚降权。
