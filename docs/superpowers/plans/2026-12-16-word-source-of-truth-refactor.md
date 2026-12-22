# 改造方案：以左侧 Word 批阅稿为唯一真相源（并移除逐条“确认本条”）

> **文档用途**：交付给 WorkBuddy 直接实施的前后端一体化改造规格。
> **目标分支**：当前工作分支（`feat/rfq-pipeline-upgrade`）。

---

## 1. 背景与核心原则

真实客户 RFQ Word 文档存在复杂合并单元格、自定义复选框、段内填空、多样排版等格式，AI 自动解析与结构化回填难以 100% 保证格式准确。此前系统同时维护了“右侧应答表单（数据库）”和“左侧 Word 批阅稿（Craft 文件）”两套状态，并叠加了双向同步（`sync-answers` + `read-answers` + `wordAnswersRef`）与繁琐的逐条「保存草稿 → 确认本条」流程，导致用户心智混乱。

本次改造确立以下 **3 条不可动摇的原则**：

1. **左侧 Word 批阅稿 = 唯一交付正文（Single Source of Truth）**
   - 用户在左侧 Word 里直接修改的文字、表格、勾选框和排版，就是最终审批和导出的内容。
   - 审批快照锁定各来源文件当时的 Word 批阅稿版本；正式导出直接下载锁定版本的 Word 批阅稿，**不再**从空白原件重新运行 `WordAnswerWriter` 覆盖用户手改。
2. **右侧应答卡片 = 辅助副驾（单向写入，不维护平行草稿）**
   - 右侧只保留：条款原文/规格查阅、AI 与知识库匹配、复制话术、快捷结论/备注 + **显式「写入左侧 Word」按钮（做法 1，绝不自动覆盖用户手改）**、发起评审/指派、删除误提取条款、上一条/下一条导航。
   - 彻底删除右侧「保存草稿」按钮、`● 应答未保存` 状态、`wordAnswersRef` 缓存和 `read-answers` 反向回读。
3. **移除逐条「确认本条」流程**
   - 去掉单条/批量确认按钮与强制逐条 `status === '已确认'` 校验。
   - 最终审批与导出的前置门禁收口为两项：**① 无未关闭的评审/澄清事项**；**② 左侧 Word 批阅稿已保存**。

---

## 2. 改造清单总览

| 模块 | 涉及文件 | 改造要点 |
| --- | --- | --- |
| **一、应答工作台（前端）** | `apps/web/src/pages/ResponsePage.jsx`<br>`apps/web/src/components/AssessmentPanel.jsx`<br>`apps/web/src/components/CraftSourcePane.jsx`<br>`apps/web/src/components/SourceDocumentPane.jsx`<br>`apps/web/src/components/ResponseCardFilters.jsx`<br>`apps/web/src/responseCardQueue.js` | 去掉「保存草稿」「确认本条」「再次确认」「批量确认」；去掉双向同步与 `read-answers`；结论/备注改为点「写入左侧 Word」单向写入；精简状态统计标签 |
| **二、审批门禁放开（前后端）** | `apps/web/src/domain.js`<br>`apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java` | 去掉“全部条款必须 `已确认`”和 `validateFinalAnswer()` 的硬拦截；保留未关闭评审检查与来源文件有效性检查 |
| **三、快照锁定 Word 批阅稿（后端）** | `apps/api/src/main/java/com/naura/rfq/storage/OfficeFileStore.java`<br>`apps/api/src/main/java/com/naura/rfq/service/OfficeDocumentService.java`<br>`apps/api/src/main/java/com/naura/rfq/service/FinalSnapshotService.java` | 提交快照时查找并冻结每个来源文件对应的最新 Craft 批阅稿 `(craftDocumentId, revision, digest, fileName)` |
| **四、正式导出直出 Word 批阅稿（前后端）** | `apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java`<br>`apps/web/src/pages/WorkflowPages.jsx` | 导出直接读取快照锁定的 `review-{revision}` 字节（多文件打 ZIP），去掉重跑 `WordAnswerWriter` 和导出前表格识别计划弹窗 |

---

## 3. 详细改造规格

### 模块一：应答工作台大瘦身（前端）

#### 1.1 清理双向同步与双份草稿
- **`apps/web/src/pages/ResponsePage.jsx`**
  - 删除 `wordAnswersRef`、`formWithWordAnswer()`、`applyReadWordAnswers()`、`answerSyncTimer`、`pendingAnswerSync`、`cancelAnswerSync()`、`flushAnswerSync()`、`queueAnswerSync()`。
  - 删除 `saveDraft()`、`beginConfirm()`、`confirmOne()`、`batchConfirmRows()`、`pendingConfirmation`、`confirmedLocked`、确认弹窗（`modal === 'confirm'` / `modal === 'confirmation-validation'` / `modal === 'batch-result'`）。
  - 删除传给 `<SourceDocumentPane>` 的 `onReadAnswers` 回调。
  - 删除卡片顶部的 `{dirty && <span ...>● 应答未保存</span>}`（页面只保留左侧 Word 工具栏的保存状态）。
- **`apps/web/src/components/CraftSourcePane.jsx`**
  - 删除加载 docx 后调用 `/documents/{id}/read-answers` 的 `useEffect`（约第 105–120 行）及 `readAnswersScope`、`onReadAnswers` prop。
  - 删除划选浮窗（`rfq-word-selection-bubble`）里的 **「批量确认」** 按钮和 **「确认放行本条（✓）」** 按钮；保留「直接设为条款」「AI 拆解」「无需应答」。
- **`apps/web/src/components/SourceDocumentPane.jsx`**
  - 移除 `onReadAnswers` 透传。

#### 1.2 右侧改为“单向辅助写入”（做法 1）
- **`apps/web/src/components/AssessmentPanel.jsx`**
  - 去掉结论标题上的必填星号 `<i className="response-required">*</i>` 和 `aria-required="true"`。
  - 新增显式操作按钮（或由 `ResponsePage` 传入 `onWriteToWord` / `writingToWord`）：**「写入左侧 Word」**（禁用条件：未选结论且备注为空，或正在写入中）。
- **`apps/web/src/pages/ResponsePage.jsx`**
  - 切换结论单选（`onConclusionChange`）和编辑备注输入框时：**仅更新右侧本地临时状态，不再自动触发 `syncAnswersToWord()`**，绝不误覆盖用户在左侧手改好的内容。
  - 点击 **「写入左侧 Word」** 时：
    1. 仅针对当前条款 `active.id` 调用 `editorHandleRef.current.syncAnswers([{ anchor, quote, conclusion, remark, indexedWordSource }])`；
    2. 写入成功后弹出轻提示（如 `已写入左侧 Word，可直接在左侧调整格式`）；若 `syncedCount === 0`，提示 `未自动定位到填报位置，已复制内容，可直接粘贴到左侧 Word（Ctrl+V）` 并自动复制到剪贴板。
  - 采纳知识库/历史候选（`applyMatch`）时：填入右侧临时结论/备注供用户预览，由用户决定点「写入左侧 Word」或「复制话术」。
  - 切换条款（`hydrate`）时：不再拦截“草稿未保存”（只保留 `officeCanLeave` 检查左侧 Word 是否有未保存编辑）。

#### 1.3 简化底部操作栏与目录/状态筛选
- **`apps/web/src/pages/ResponsePage.jsx`**
  - 底部操作栏（`response-fixed-actions`）仅保留：
    - 左侧导航：`上一条` / `当前序 / 总数` / `下一条`；
    - 右侧操作：`删除误提取条款`（有权限时）、`稍后处理`（可选保留或移除）。
    - **移除**「保存草稿」「确认本条」「再次确认」按钮，以及底部“当前账号无本条确认权限”等提示。
  - 目录面板（`directoryPanel`）：移除「批量确认」按钮，保留「搜索」「筛选」「批量标为无需应答（有管理权限时）」。
- **`apps/web/src/responseCardQueue.js` & `apps/web/src/components/ResponseCardFilters.jsx`**
  - 顶部统计 Tab 不再强调“待确认 / 已确认”（否则去掉确认动作后会一直显示 `0 已确认`），调整为聚焦实际有效状态：**`全部`**、**`评审中`**（存在未关闭评审/澄清事项）、**`普通条款`**（无未关闭评审）。
  - 同步调整 `ResponsePage.jsx` 里调用 `selectResponseCards` / `responseCardStats` 的默认筛选，确保页面加载后所有条款可见。

---

### 模块二：放开审批与导出的“逐条已确认”卡点（前后端）

#### 2.1 前端放开提交审批门禁
- **`apps/web/src/domain.js`**
  - 修改 `getExportIssues(requirements, reviews, projectId)`：
    - **删除** `if (row.status !== '已确认' && !canReviewWithoutManualConfirmation(...))` 这条逐条确认拦截；
    - **保留** 未关闭评审/澄清事项拦截（`!['已关闭', '已取消'].includes(review.status) && blocksConfirmation(review)`）。
- **`apps/web/src/pages/WorkflowPages.jsx`**
  - 在 `ExportPage` 提交最终审批前，检查是否存在未保存的左侧 Word 变更（`window.__rfqOfficeUnsaved?.dirty`），若有则提示用户先保存左侧 Word 批阅稿再提交。
  - 移除页面上“尚有 X 条未确认，无法提交审批”的阻塞提示和 `UnconfirmedComplyList` 阻断展示。

#### 2.2 后端放开逐条确认校验
- **`apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java`**
  - 修改 `validateContents(Project project, JsonNode snapshot, boolean pinSources)`（约第 249–329 行）：
    - **保留**：`workVersion` 一致性检查、来源文档范围 `validateScope()` 检查、**无未关闭评审事项检查**（第 261–265 行）、条款来源文件版本一致性检查。
    - **移除**：
      - `!"已确认".equals(response.path("status").asText())` 拦截；
      - `response == null` 必须存在已保存应答记录的强制拦截；
      - `!sameAnswer(row, requirement, response)` 拦截；
      - `validateFinalAnswer(response)` 拦截（不再要求右侧数据库里必须填写 conclusion/draft/evidence）。

---

### 模块三：审批快照改为锁定 Word 批阅稿（后端）

`OfficeFileStore` 已经把每一次保存的批阅稿按不可变文件 `review-{revision}` 持久化在磁盘上（见 `OfficeFileStore.java` 第 62 行：`directory(doc.id()).resolve("review-" + doc.revision())`），且 `metadata.json` 记录了 `projectId`、`fileId`、`sourceVersion`、`revision`、`digest`。可直接复用这一机制冻结定稿文件。

#### 3.1 `OfficeFileStore` 增加按来源定位最新批阅稿与按版本读字节的能力
- **`apps/api/src/main/java/com/naura/rfq/storage/OfficeFileStore.java`**
  - 新增方法：
    1. `public Optional<Document> findLatestBySource(String projectId, String fileId, String sourceVersion)`：扫描 `root` 目录下合法 UUID 子目录的 `metadata.json`，筛选 `projectId`、`fileId`、`sourceVersion` 匹配（`fileId` 匹配 `CustomerDocument.id`），按 `savedAt` / `revision` 降序取最新一条。
    2. `public Path reviewFile(String id, long revision)`：返回 `directory(id).resolve("review-" + revision)`。
    3. `public byte[] readReviewBytes(String id, long revision, String expectedDigest)`：读取 `review-{revision}` 字节；若 `expectedDigest` 非空，校验 `SHA-256` 一致，缺失或校验失败抛 `BusinessException(409, "已锁定的 Word 批阅稿缺失或已损坏，请重新提交审批")`。

#### 3.2 `FinalSnapshotService` 在提交快照时冻结 Word 批阅稿引用
- **`apps/api/src/main/java/com/naura/rfq/service/FinalSnapshotService.java`**
  - 在 `submit(CurrentUser user, String projectId, ObjectNode incoming)` 中：
    - 遍历本项目当前有效来源文件（`documents.findByProjectIdOrderByCreatedAtDesc(projectId)` 过滤 `work.inactiveDocuments(projectId)`）。
    - 对每个来源文件，调用 `officeFileStore.findLatestBySource(projectId, doc.getId(), version(doc))`：
      - 若找到对应 Craft 批阅稿，将其冻结进快照数组 `snapshot.putArray("frozenDocuments")`：
        ```json
        {
          "sourceFileId": "<CustomerDocument.id>",
          "sourceVersion": "<version>",
          "fileName": "<doc.name()>",
          "fileType": "<doc.fileType()>",
          "craftDocumentId": "<doc.id()>",
          "revision": 12,
          "digest": "<sha256>"
        }
        ```
      - 若未找到（例如该文件从未在 Craft 中修改过），记录 `craftDocumentId: null`，导出时回退到原始上传文件。
    - 将 `frozenDocuments` 纳入 `approvalFingerprint` 或在提交前防重复逻辑中一并比对，确保用户修改并保存左侧 Word 后，可以正常发起新一轮审批而不会被误判为“当前版本已在最终评审中”。

---

### 模块四：正式导出直接交付锁定的 Word 批阅稿（前后端）

#### 4.1 后端导出逻辑改造
- **`apps/api/src/main/java/com/naura/rfq/service/ApprovedDocumentExportService.java`**
  - 修改 `download(CurrentUser user, String projectId, String snapshotId, boolean wordInBody, Map<String, List<TableExportPlan>> plans)`：
    - 校验项目权限、`requireExportableSnapshot()`、`validateReviewers()`、`validateContents()`（已移除逐条确认校验）。
    - **新逻辑**：若快照中存在 `frozenDocuments`（非空数组）：
      - 逐个文件读取字节：
        - 若 `craftDocumentId` 非空：直接调用 `officeFileStore.readReviewBytes(craftDocumentId, revision, digest)`，输出文件名保持原名或 `<baseName>-正式应答.<ext>`；
        - 若 `craftDocumentId` 为空：回退 `originalFiles.download(user, sourceFileId)` 返回原件字节。
      - 单文件直接返回 `.docx` / `.pdf`；多文件打成 `<项目名>-正式应答.zip`。
      - **不再调用 `WordAnswerWriter` 从空白原件重新回填**。
    - **向后兼容**：若历史旧快照没有 `frozenDocuments` 字段，保留原有导出分支，避免旧数据报错。
    - 导出成功后照常调用 `markExported(project)` 推进项目阶段到 `EXPORTED`。

#### 4.2 前端导出页精简
- **`apps/web/src/pages/WorkflowPages.jsx`**
  - 在 `ExportPage` 点击「导出正式应答文档」时：
    - 直接调用下载接口下载快照锁定的 Word 批阅稿，**不再**弹出 `ExportPlanDialog`（表格识别策略/缩写映射确认弹窗）和调用 `/export-plan`。
    - 导出区文案同步更新为清晰提示：`导出内容为审批通过时锁定的左侧 Word 批阅稿（保留全部手工排版与修改）`。
  - 审批人查看待审批快照时，若快照包含 `frozenDocuments`，提供直接下载/预览锁定 Word 批阅稿的入口（或在说明中明确展示锁定的文件名与修订号 `revision`）。

---

## 4. 顺带清理项（可选，建议一并完成）

1. **左侧 Word 自动防抖保存（推荐）**：在 `CraftSourcePane.jsx` 中，当编辑器触发 `onDirty` 且停顿 2 秒无新输入时，自动调用 `saveFile()`，降低用户忘记 `Ctrl+S` 的风险。
2. **后端 `/read-answers` 清理**：确认前端不再调用 `POST /api/craft/documents/{id}/read-answers` 后，可一并移除 `CraftDocumentController.readAnswers` 与 `OfficeDocumentService.readCraftAnswers`（或先标 `@Deprecated` 留一轮观察）。
3. **项目列表/看板进度显示**：检查 `ProjectsPage.jsx`、`BuProjectOverview.jsx` 等处，若展示“已确认条款数”，确保去掉确认按钮后不会误导用户（可改为展示项目阶段 / 评审中数量）。

---

## 5. 验收与测试清单

改动完成后，请按以下顺序验证（包含自动化测试 + 浏览器端到端自测）：

### 自动化测试
1. **后端**：`mvn -f apps/api/pom.xml test`（重点覆盖 `FinalSnapshotService`、`ApprovedDocumentExportService`、`OfficeFileStore` 新增单测：提交快照冻结 `revision` → 再次修改 Word 保存新 `revision` → 导出旧已批准快照仍返回旧 `revision` 的字节）。
2. **前端**：更新受影响的既有单测（移除对「保存草稿」「确认本条」「批量确认」和 `read-answers` 的旧断言，新增「写入左侧 Word」单向写入断言），确保前端单测全部通过。

### 浏览器端到端验收（5 个核心场景）
1. **右侧选结论不覆盖左侧**：在左侧 Word 手改一段文字并保存 → 在右侧切换结论单选 → 左侧手改文字**原封不动**。
2. **点「写入左侧 Word」才写入**：在右侧选结论 + 填备注 → 点「写入左侧 Word」→ 左侧对应位置写入成功，刷新页面后左侧内容仍在。
3. **无“确认本条”直接走审批**：不点任何单条确认，直接进审批/导出页 → 若有未关闭评审则拦截；评审全部关闭后可顺利点「提交最终审批」。
4. **快照锁定防篡改**：提交审批并审批通过后，再回左侧 Word 随便改几个字并保存 → 点「正式导出」→ 下载下来的 Word 仍是**审批通过那一刻的版本**，不含审批后的改动。
5. **所改即所导**：打开下载的正式导出 `.docx`，手工调整的表格、复选框、新增段落和排版 100% 与审批前左侧 Word 一致。
