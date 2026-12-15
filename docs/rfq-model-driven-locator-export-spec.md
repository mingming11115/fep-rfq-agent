# FEP RFQ Agent「代码编号 + 模型决策 + 代码执行」通用文档定位与导出改造规格书

> **用途说明**：本文档面向 WorkBuddy 代码生成与实施，建立在已完成 Phase 1~3 的仓库现状之上。核心目标是在**无法预知客户 Word 文档结构、嵌套层级、表头命名和缩写代号（如 `C/PC/NC`、`○/△/×`、`A/B/C`）**的前提下，实现稳定泛化的抽取、精准定位与零破坏导出。

---

## 0. 核心设计原则（黄金分工）

| 环节 | 代码负责（100% 确定性） | 模型负责（语义理解与选择题） |
| :--- | :--- | :--- |
| **1. 原语解析与编号** | 解析有限的 OOXML 原语（`gridSpan` 横向合并、`vMerge` 纵向合并、嵌套表、`w14:checkbox`、`dropDownList`、`strike/del`、`txbxContent` 文本框），构建逻辑网格并给每个节点分配唯一 `[S编号]` 与原生 `(anchor, anchorQuote)` | 不参与底层 XML 解析 |
| **2. 抽取与定位决策** | 拿到模型返回的 `[S编号]` 后，**严格查表**取原生 `(anchor, anchorQuote)` 落库，前端 `wordcraft` 据此滚屏高亮（禁止采纳模型改写文本作为定位 `quote`） | 决定哪些 `[S]` 合并为一条要求，并从候选 `[S编号]` 中选出：`primarySourceId`（主定位）、`supportingSourceIds`（补充定位）、`answerSlotId`（答复槽位） |
| **3. 导出回填决策** | 按 `TableExportPlan` 中的逻辑列号与映射值，通过 Apache POI 确定性改写勾选框/下拉框/单元格 XML；无把握时自动降级为 Word 批注，绝不写坏原件 | **每张表仅调 1 次模型**：读取文档填写说明/图例 + 多级逻辑表头 + 首行控件选项，输出严格 JSON `TableExportPlan`（列角色 + 缩写/符号映射表） |

---

## 1. 改动文件清单总览

| 模块 | 文件路径 | 改动类型 |
| :--- | :--- | :--- |
| **逻辑网格与原语** | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordTableGrid.java` | **新增**（`gridSpan` + `vMerge` 逻辑列网格展开与反查） |
| **原语解析增强** | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordRichTextExtractor.java` | 修改（补充 `<w:txbxContent>` 文本框提取） |
| **原语解析增强** | `apps/api/src/main/java/com/naura/rfq/integration/parse/ParseHttpClient.java` | 修改（`modelContent(JsonNode)` 改为 `public`，供导出规划复用） |
| **模型定位决策** | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordMarkdownReader.java` | 修改（基于 `WordTableGrid` 展开逻辑列，保留单元格级 `[S编号]` 节点映射） |
| **模型定位决策** | `apps/api/src/main/java/com/naura/rfq/integration/parse/WordMarkdownExtractor.java` | 修改（Prompt 增加 `primarySourceId` / `answerSlotId` 决策字段，严格按节点查表生成 `SourceRef`） |
| **模型导出决策** | `apps/api/src/main/java/com/naura/rfq/integration/export/TableExportPlan.java` | **新增**（每张表的结构化导出计划 DTO/Record） |
| **模型导出决策** | `apps/api/src/main/java/com/naura/rfq/integration/export/WordExportPlanner.java` | **新增**（提取文档图例 + 多级表头 + 首行控件样本，每张表调 1 次 LLM 生成 `TableExportPlan`，失败降级规则） |
| **确定性导出执行** | `apps/api/src/main/java/com/naura/rfq/integration/export/WordAnswerWriter.java` | 修改（接入 `WordTableGrid` + `TableExportPlan`、嵌套子表向上回溯主表行、低置信自动转 Word 批注、输出 `ExportReport`） |
| **导出服务与接口** | `apps/api/src/main/java/com/naura/rfq/integration/export/AnnotatedOriginal.java` | 修改（支持传入 `Map<Integer, TableExportPlan>` 并支持单行降级挂批注） |
| **导出服务与接口** | `apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java` | 修改（调用 `WordExportPlanner` 生成计划或接收前端微调后的计划；支持预览计划接口） |
| **导出接口（可选）** | `apps/api/src/main/java/com/naura/rfq/controller/ResponseController.java`（或对应导出 Controller） | 修改（新增 `POST /export/plan` 预览映射表，下载接口支持传入用户确认的 `plans`） |
| **前端确认与回执** | `apps/web/src/pages/ResponsePage.jsx`（及导出弹窗组件） | 修改（导出弹窗展示每张表识别出的缩写映射并允许微调；展示导出回执摘要） |
| **WASM 兜底（可选）** | `packages/craft-editors/wordcraft-classic-comments.patch` | 可选增强（10 行结构路径兜底：节点内 `quote` 未命中时直接高亮整格/整段） |

---

## 2. 模块一：OOXML 逻辑网格与深度嵌套原语层

### 2.1 新增 `WordTableGrid`（彻底解决 `gridSpan` / 多级表头错位）
- **文件**：`apps/api/src/main/java/com/naura/rfq/integration/parse/WordTableGrid.java`
- **职责**：将任意 `XWPFTable` 按 OOXML 的 `<w:gridSpan w:val="N"/>` 与 `<w:vMerge>` 展开为二维逻辑矩阵，使任意一行的逻辑列号 `logicalCol` 与表头的逻辑列号严格对齐。
- **数据结构与方法**：
  ```java
  public final class WordTableGrid {
      public record Slot(int rowIndex, int logicalCol, int physicalCellIndex,
                         XWPFTableCell cell, boolean vMergeContinued, int colSpan) {}

      public static WordTableGrid from(XWPFTable table);

      /** 逻辑总列数（取所有行展开后的最大宽度）。 */
      public int columnCount();

      /** 返回第 rowIndex 行的所有逻辑列槽位（长度等于 columnCount）。 */
      public List<Slot> row(int rowIndex);

      /** 根据物理单元格反查其在逻辑网格中的起始逻辑列号。 */
      public int logicalColumnOf(int rowIndex, XWPFTableCell cell);

      /** 识别前 N 行多级表头（检查 w:tblHeader 或前 1~3 行），按逻辑列纵向拼接各级表头文字（如 "应答情况 / Comply"）。 */
      public List<String> mergedColumnHeaders(WordRichTextExtractor extractor);

      /** 判断某一行是否为全宽合并的章节分隔行（仅 1 个物理单元格且 colSpan == columnCount）。 */
      public boolean isSectionDividerRow(int rowIndex);
  }
  ```
- **展开规则**：
  - 遍历每一行 `WordSourceBody.cells(row)`，读取 `<w:tcPr><w:gridSpan w:val="k"/>`（默认 `k = 1`），在逻辑行中连续填入 `k` 个指向该物理 `cell` 的 `Slot`；
  - 读取 `<w:tcPr><w:vMerge>`：无 `val` 属性表示续接上一行同逻辑列，标记 `vMergeContinued = true`，并可向上溯源找到主单元格文本；
  - **禁止再在 `WordAnswerWriter` 中用物理 `cells.get(colIndex)` 直接对齐表头**，一律通过 `grid.row(rowIndex).get(logicalCol).cell()` 定位真实单元格！

### 2.2 嵌套子表向上回溯 & 文本框支持
1. **嵌套子表向上回溯**（在 `WordAnswerWriter.java` 中）：
   - 当条款定位落在嵌套子表单元格内（例如大表“规格列”单元格中嵌了一张参数子表），检查当前 `XWPFTableRow` 所在 `XWPFTable` 的 `getBody()`：
   - 如果 `currentTable` 没有可写答复列/控件，且 `currentTable.getBody() instanceof XWPFTableCell outerCell`，自动向上回溯到 `outerCell.getTableRow()`，在外层主表行中查找答复列与备注列！
2. **文本框 `<w:txbxContent>` 读取**（在 `WordRichTextExtractor.java` 中）：
   - 遍历 `run` 时若遇到 `<w:drawing>` / `<w:pict>` 下的 `<w:txbxContent>`，递归读取其中的 `<w:p>` 文本并附带在 `semanticText` / `cleanValidText` 中（与普通段落分开，不影响主段落 `anchorQuote` 匹配）。

---

## 3. 模块二：模型决策「怎么抽 + 怎么定」（节点 ID 查表定位）

### 3.1 扩展 `WordMarkdownExtractor` 的定位决策输出
- **文件**：`apps/api/src/main/java/com/naura/rfq/integration/parse/WordMarkdownExtractor.java`
- **背景**：当前 Prompt 让模型输出 `sourceRefs: ["S3", "S4"]`（其中第 1 个为主来源），但面对表格嵌套或主副列分离时，模型无法显式区分“主定位节点”和“已有答复/待填槽位节点”。
- **改造要求**：
  1. 在 `WordMarkdownReader` 构建给模型的 Markdown 表格时，基于 `WordTableGrid` 展开多级表头，并确保每个逻辑数据行/关键单元格带有唯一 `[S编号]`；同时在内存中建立 `Map<Integer, SourceNode>`，每个 `SourceNode` 精确保存：
     ```java
     record SourceNode(int id, String anchor, String anchorQuote, String semanticText, boolean isTableCell) {}
     ```
  2. Prompt 要求模型对每条条款输出：
     ```json
     {
       "requirements": [
         {
           "customerClauseNo": "2.1",
           "title": "刻蚀均匀性",
           "requirementText": "片内刻蚀均匀性（WiW, 3σ）不超过 2.5%...",
           "specification": "≤ 2.5%",
           "primarySourceId": "S12",
           "supportingSourceIds": ["S10"],
           "answerSlotId": "S13"
         }
       ],
       "ignoredSourceRefs": []
     }
     ```
     （同时向后兼容现有 `sourceRefs: ["S12", "S10"]` 数组格式，若未返回 `primarySourceId` 则取 `sourceRefs[0]`）。
  3. **严格查表原则**：后端拿到 `primarySourceId` 后，**只从 `SourceNode` 查表取出原生 `(anchor, anchorQuote)` 写入 `SourceRef`**，绝不拿模型改写的 `requirementText` 覆盖 `SourceRef.quote`。

### 3.2 `wordcraft` 10 行结构路径兜底（可选，彻底根治任何 `missing`）
- **文件**：`packages/craft-editors/wordcraft-classic-comments.patch`（`host_source_matches` 函数，约 L487）
- **说明**：如后续重新构建 `wordcraft` WASM，可在 `host_source_matches` 中增加以下 10 行兜底：
  ```rust
  let matches = self.host_quote_matches_in(quote, story, &path)?;
  if !matches.is_empty() {
      return Ok(matches);
  }
  // 当 anchor 已精确指向单个段落或表格单元格、且 quote 因修订/控件/符号字面失配时，
  // 直接选中并返回该节点子树内的完整起止文本区间，保证 100% 可滚屏高亮。
  let paths: Vec<_> = self.doc.para_paths(story).into_iter()
      .filter(|p| p.0.starts_with(&path))
      .collect();
  if let (Some(first), Some(last)) = (paths.first(), paths.last()) {
      if let Some(last_para) = self.doc.para(story, last) {
          return Ok(vec![(
              Pos::new(story, first.clone(), 0),
              Pos::new(story, last.clone(), last_para.text.len()),
          )]);
      }
  }
  Ok(Vec::new())
  ```
- **未重编 WASM 之前**：继续保留当前已验证通过的前端 `craftClauseTargets.js` + `craftEditorBridge.js` 自动子句降级逻辑。

---

## 4. 模块三：模型决策「怎么导出」（每张表 1 次 LLM 生成 `TableExportPlan`）

### 4.1 导出计划数据结构 `TableExportPlan`
- **新增文件**：`apps/api/src/main/java/com/naura/rfq/integration/export/TableExportPlan.java`
  ```java
  public record TableExportPlan(
      int tableIndex,                             // 文档中第几个表格（从 0 开始）
      String strategy,                            // "independent_checkbox_cols" | "checkbox_group_col" | "dropdown_col" | "text_col" | "comment_fallback"
      int conclusionCol,                          // 逻辑列号（单结论列时有效，否则 -1）
      int remarkCol,                              // 逻辑列号（备注/说明列，无则 -1）
      Map<String, Integer> checkboxCols,          // 独立打勾列映射：系统结论 -> 逻辑列号，如 {"Comply": 3, "不满足": 4}
      Map<String, String> valueMap,               // 结论值/缩写映射：系统结论 -> 原件写入值或控件匹配值
                                                  // 如 {"Comply": "C", "有条件 Comply": "PC", "不满足": "NC", "不适用": "NA"}
                                                  // 或 {"Comply": "○", "有条件 Comply": "△", "不满足": "×"}
      String blankRemarkBehavior,                 // "leave_blank"（默认）| "write_na"
      double confidence,                          // 0.0 ~ 1.0，低于 0.6 自动降级为 comment_fallback
      String reason                               // 简短说明识别依据（如 "依据文首图例：C=完全满足, PC=部分满足, NC=不满足"）
  ) {
      public static final double MIN_CONFIDENCE = 0.60;
      public boolean usableForDirectWrite() {
          return !"comment_fallback".equals(strategy) && confidence >= MIN_CONFIDENCE;
      }
  }
  ```

### 4.2 新增 `WordExportPlanner`（每张表仅调 1 次 LLM）
- **新增文件**：`apps/api/src/main/java/com/naura/rfq/integration/export/WordExportPlanner.java`（Spring `@Component`）
- **依赖**：`ParseHttpClient`、`ParseIntegrationProperties`、`ObjectMapper`
- **输入采集逻辑（针对一个 `.docx` 文档）**：
  1. **提取文档图例/填写说明（`legendText`）**：扫描文档前 30 个段落以及每张表紧邻的上方 3 个段落，筛选包含关键词 `填写说明|图例|Legend|Symbol|Abbreviation|缩写|符号|Comply|C=|PC=|NC=|○|△|×|A=|B=` 的段落，拼接限制在 1500 字符以内。
  2. **提取每张表的结构摘要（`TableSample`）**：
     - 使用 `WordTableGrid.from(table)` 得到 `columnCount` 和 `mergedColumnHeaders`（多级逻辑表头）；
     - 取前 2 条非表头、非章节分隔的数据行，对每个逻辑列采集：文本摘要（截断 60 字）、是否含勾选框及标签列表、是否含下拉框及全部枚举 `options`。
  3. **调用 LLM（每张表 1 次，支持并发或按表循环）**：
     - 如果 `!properties.llmEnabled()` 或 `model` 为空：直接调用 `ruleFallbackPlan(tableIndex, grid, sample)`（走确定性规则逻辑）。
     - System Prompt 核心指令：
       ```text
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
       ```
     - **输出严格校验**：
       - 校验 `conclusionCol`、`remarkCol`、`checkboxCols` 中的所有列号均在 `[0, grid.columnCount() - 1]` 范围内；
       - 校验 `strategy` 为合法枚举；若校验失败或请求异常，记日志并安全降级到 `ruleFallbackPlan(...)`（绝不阻断导出）。

### 4.3 改造 `WordAnswerWriter` 与 `AnnotatedOriginal`（按 `TableExportPlan` 执行 + 低置信转批注）
- **文件**：`apps/api/src/main/java/com/naura/rfq/integration/export/WordAnswerWriter.java`、`AnnotatedOriginal.java`
- **执行流程**：
  1. 新增导出结果记录：
     ```java
     public record ExportReport(
         int total,
         int filledControl,       // 成功打勾/选下拉条数
         int filledText,          // 成功填文字/分列条数
         int fallbackComments,    // 无明确槽位/低置信安全降级为批注条数
         List<TableExportPlan> plans
     ) {}
     ```
  2. **Phase A（全量定位）**：解析所有 `Note` 到 `(paragraph, row, tableIndex)`；若 `row` 位于嵌套子表且该子表无可用答复列，向上回溯至外层主表行。
  3. **Phase B（按计划确定性写入）**：
     - 查表取得该 `tableIndex` 的 `TableExportPlan`（若未传计划则即时调用 `ruleFallbackPlan`）。
     - 如果 `!plan.usableForDirectWrite()`（`strategy == "comment_fallback"` 或 `confidence < 0.6`）：
       - **不修改表格正文**，调用 `AnnotatedOriginal.appendWordComment(document, target.paragraph(), note)` 在该条原文段落挂一条正式 Word 批注，`fallbackComments++`！
     - 如果 `plan.usableForDirectWrite()`：
       - 一律通过 `WordTableGrid` 按**逻辑列号**定位目标 `XWPFTableCell`；
       - 根据 `plan.valueMap().get(conclusion)` 取得目标值 `mappedValue`（如 `"C"`、`"PC"`、`"○"`、`"A"`）：
         - `independent_checkbox_cols`：从 `plan.checkboxCols()` 取目标列打勾、互斥列取消勾选；
         - `checkbox_group_col`：按 `mappedValue` 精确/包含匹配同格勾选框标签打勾、互斥项取消；若匹配不到任何选项 → 降级挂批注；
         - `dropdown_col`：按 `mappedValue` 匹配 `<w:listItem>` / `<w:listEntry>`（优先全等，其次忽略大小写包含），清除 `<w:showingPlcHdr/>` 并更新显示文本；若匹配不到任何枚举 → 不破坏控件，降级写备注列或挂批注；
         - `text_col`：在 `conclusionCol` 用 `setCellText` 替换写入 `mappedValue`；若有 `remarkCol` 则写入 `remark`（`blankRemarkBehavior` 为 `leave_blank` 时空备注留空），无 `remarkCol` 且有 `remark` 时合并写入 `mappedValue + "：" + remark`。
     - 保持 `relaxRowHeight` 与幂等覆盖（重复导出不拼接重复文本）。

---

## 5. 模块四：导出前确认与回执（API + 前端轻量增强）

### 5.1 后端接口
1. **`POST /api/rfq/projects/{projectId}/snapshots/{snapshotId}/export-plan`**（可选，建议提供）：
   - 对当前待导出 Word 原件运行 `WordExportPlanner.plan(bytes)`，返回每张表的 `TableExportPlan` 列表（包含表头摘要、策略、列号、`valueMap`、识别依据 `reason`）。
2. **正式导出接口 `download`**：
   - 支持接收可选参数 `plans`（前端用户微调确认后的 `List<TableExportPlan>` JSON）；未传时后端自动调用 `WordExportPlanner` 生成；
   - 响应头附带 `X-Export-Summary`（或同时提供 JSON 摘要），如 `total=14;filledControl=6;filledText=5;fallbackComments=3`。

### 5.2 前端导出弹窗增强
- **文件**：`apps/web/src/pages/ResponsePage.jsx`（或对应正式导出确认弹窗）
- 当用户选择「正文回填导出（`wordInBody = true`）」时：
  1. 异步调用 `export-plan` 展示每张表的识别结果（紧凑卡片）：
     - 例：`表 1（核心工艺规格表）· 下拉框回填 · Comply → C / 有条件 Comply → PC / 不满足 → NC`
     - 每个映射值提供轻量可编辑输入框（默认直接可用，仅在识别偏差时手动改一个字母）；
     - 对于 `comment_fallback` 的表格，明确标注「未检测到答复列，将自动转为 Word 批注保护原件」。
  2. 导出完成后在 Toast 提示中展示回执统计（如 `导出成功：自动打勾/填表 11 条，转批注 3 条`）。

---

## 5.5 模块五：`anchorQuote` 1:1 对齐 `wordcraft` 渲染口径（解决整句/整格高亮不全）

> **核心原则**：业务文本（`cleanValidText` / `semanticText`）按业务与召回口径清洗；**定位/高亮文本（`anchorQuote`）必须 1:1 贴合 `wordcraft` 内部渲染出来的 `para.text`**，绝不能因为删除线、修订或勾选框而截断句子。

### 需要修改的 5 处对齐规则

| Word 元素 | `wordcraft` 实际 `para.text` 渲染逻辑 | `WordRichTextExtractor` / 抽取层改动要求 |
| :--- | :--- | :--- |
| **1. 审阅删除 `<w:del><w:delText>`**（如 `1.3`：`500`+`800`） | 原样保留在 `para.text` 中，拼成 `500800` | `readNode` 处理 `"del"` 时：**不再调用 `resetAnchor`**，改为 `anchor.append(text); rememberAnchor(anchor, bestAnchor);`（`semanticText` 仍写 `~~500~~`，`cleanValidText` 仍剔除 `500`） |
| **2. 样式删除线 `<w:strike/>` / `<w:dstrike/>`**（如 `1.2` `ISO Class 5`、`2.3` `±50 μm`） | 原样保留在 `para.text` 中 | `readNode` 处理 `deleted == true` 的 `"r"` 时：**不再调用 `resetAnchor`**，改为 `anchor.append(text); rememberAnchor(anchor, bestAnchor);`（`semanticText` 仍写 `~~...~~`，`cleanValidText` 仍剔除） |
| **3. 内容控件勾选框 `<w:sdt><w14:checkbox>`**（如 `1.4`：`☒ FAT ☒ SAT ☐ 第三方`） | `<w:sdtContent>` 内的 `<w:t>`（如 `☒`/`☐`）**就在 `para.text` 中** | `readControl` 处理 `checkbox` 时：**不再调用 `resetAnchor`**，改为读取 `content == null ? "" : text(content)` 追加到 `anchor` 并 `rememberAnchor`（`semanticText` 仍输出 `[已勾选]`/`[未勾选]`） |
| **4. 下拉框占位符 `<w:sdt><w:dropDownList>` 含 `<w:showingPlcHdr/>`**（如 `2.2` `Choose an item.`） | `<w:sdtContent>` 里的占位文字**就在 `para.text` 中** | `readControl` 处理 `dropDownList`/`comboBox` 时：先用 `String rawDisplay = content == null ? "" : text(content).strip();` 追加到 `anchor` 并 `rememberAnchor`；再判断 `showingPlcHdr` 仅把业务用的 `selected` 置空（`semanticText` 仍输出 `[下拉未选]`） |
| **5. 规则抽取路径 `DocxBlockReader` + `RuleBasedExtractor`** | 不含自动编号 `1.1 `；表格行按空格连接单元格，不含 `：` / ` \| ` / `vMerge` 复制词 | ① `RawBlock` 增加可选字段 `String anchorQuote`（或在段落/表格单元格映射中独立保存 `anchorQuote`）；<br>② `DocxBlockReader` 读取段落与表格单元格时，业务 `text` 保留 `cleanValidText`，同时将 `rich.anchorQuote()` 写入 `RawBlock.anchorQuote`（表格单元格不含 `vMerge` 继承的上一行文本）；<br>③ `RuleBasedExtractor` 构建 `ExtractedRequirement` 时，`originalText` / `SourceRef.quote` 优先取 `block.anchorQuote()`（或该数据行对应单元格的 `anchorQuote`），确保规则路径与模型路径在 `wordcraft` 中都能 100% 整句/整格高亮 |

> **无需改动的两项（已与 `wordcraft` 一致）**：
> - **自动编号 `<w:numPr>`**（如 `1.1 `）：`wordcraft` 的 `para.text` 不含自动编号，保持 `anchorQuote` 不拼接编号；
> - **文本框 `<w:txbxContent>`**：不在主段落 `para.text` 中，保持 `anchorQuote` 不混入文本框文字。

---

## 6. 自动化验收测试用例（必须全部跑通）

在 `apps/api/src/test/java/com/naura/rfq/integration/` 新增以下单元测试，并构建对应的内存 `.docx` 测试样例：

1. **`WordTableGridTest`**
   - 构造 **2 行多级表头**（第 0 行 `技术规格` 跨 2 列 `gridSpan=2`，`应答情况` 跨 2 列 `gridSpan=2`；第 1 行拆分为 `项目 | 规格 | Comply | Not Comply`）+ 数据行含 `vMerge` 纵向合并 + 章节分隔行（全宽 `gridSpan=4`）；
   - 验证 `columnCount() == 4`；
   - 验证 `mergedColumnHeaders` 准确返回 `["技术规格 / 项目", "技术规格 / 规格", "应答情况 / Comply", "应答情况 / Not Comply"]`；
   - 验证逻辑列 `2` 映射到正确的 `Comply` 单元格、逻辑列 `3` 映射到 `Not Comply` 单元格，无物理下标错位。

2. **`WordExportPlannerTest`**
   - Mock `ParseHttpClient` 返回针对不同客户图例的 `TableExportPlan`：
     - 用例 A（英文缩写）：图例 `"填写说明：C=完全满足，PC=部分满足，NC=不满足，NA=不适用"` → 验证导出后表格填入 `"C"` / `"PC"` / `"NC"`；
     - 用例 B（日系符号）：下拉框枚举 `["○", "△", "×"]` → 验证导出后选中 `"○"` / `"×"` 且清除 `showingPlcHdr`；
     - 用例 C（自定义字母）：图例 `"A=Fully Comply, B=Deviation, C=Not Comply"` → 验证 `Comply` 填 `"A"`，`不满足` 填 `"C"`（不会误把 `C` 当成 `Comply`！）；
     - 用例 D（LLM 禁用或返回非法越界列号）：验证自动降级回确定性规则而不抛异常。

3. **`WordAnswerWriterAdvancedTest`**
   - **嵌套子表回溯**：锚点落在主表第 2 列单元格内的嵌套子表中，验证写入自动回溯到外层主表的 `Compliance` 与 `Remarks` 列；
   - **低置信度安全降级批注**：传入 `strategy = "comment_fallback"`（或 `confidence = 0.4`），验证表格正文未被污染，且原件中新增了包含正确应答文本的 Word 批注（`document.getComments()` 非空），`ExportReport.fallbackComments() == 1`；
   - **多级 `gridSpan` 表头回填**：验证在多级表头表格中，通过 `WordTableGrid` 逻辑列精准打勾和写备注，无错列。

4. **`WordRichTextExtractorTest` & `DocxBlockReader` 对齐断言（验证 5 处 `wordcraft` 口径）**
   - 对 `phase2-sample.docx`（`复杂Word解析与回填样例_RFQ.docx`）断言：
     - `1.2`：`cleanValidText` 不含 `ISO Class 5`，但 `anchorQuote` 完整保留 `设备洁净度等级应满足 ISO Class 5 ISO Class 4 标准...`（不含 `1.2`）；
     - `1.3`：`cleanValidText` 含 `800` 不含 `500`，但 `anchorQuote` 完整等于 `设备平均无故障时间（MTBF）应不低于 500800 小时，且年度综合稼动率（Uptime）不低于 92%。`；
     - `1.4`：`anchorQuote` 完整保留整句 `验收阶段要求：☒ FAT（出厂验收）    ☒ SAT（现场验收）    ☐ 第三方机构认证`（不被勾选框截断）；
     - `2.2` 下拉框占位单元格：`semanticText` 含 `[下拉未选]`，但 `anchorQuote` 保留 `Choose an item.`；
     - `2.3` 规格单元格：`cleanValidText` 含 `±30 μm` 不含 `±50 μm`，但 `anchorQuote` 完整保留 `晶圆对准定位精度：±50 μm ±30 μm，重复定位精度 ≤ ±10 μm。`；
     - 规则路径 `RuleBasedExtractor.extractWord(new DocxBlockReader().read(SAMPLE))` 产出的 `1.3` 条款，其 `originalText` / `SourceRef.quote` 为 `500800` 完整句（不含 `1.3` 前缀），而 `description` 为干净的 `800 小时`。
