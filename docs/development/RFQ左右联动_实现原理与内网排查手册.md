# RFQ 左右联动：实现原理、内网排查与代码落地手册

> 版本基线：外网 `origin/master` = `367b7f4`，开发分支 `feat/rfq-pipeline-upgrade` = `7776bb2`
> 适用对象：内网合并 / 部署 / 排障的后端、前端、运维同学
> 配套文档：`docs/development/RFQ原文定位_实现原理与内网排查手册.md`（定位是联动的一个子集，本手册聚焦「左 ↔ 右」双向通道）、`合并追踪清单.md`、`RFQ_MVP上线后痛点与迭代梳理.md`
> 文档口径：所有行号、字段、命令字均来自当前工作区源码，可直接检索核对。

---

## 0. 一分钟结论（先看这里）

「左右联动」不是一套独立功能，而是 **6 条数据流共用一个 `postMessage` 命令通道 + 一份 `reviewState` 快照** 的闭环：

| # | 方向 | 用户动作 | 链路（一句话） |
|---|---|---|---|
| 1 | 右 → 左 | 切条款卡片 / 点目录 / 点检索结果 | `ResponsePage.activeSourceAnchor` → `craftEditorBridge.configurationFor()` → `configure{selectedId}` / `locate{id}` → WASM 选中范围并滚屏 → `sourceRanges` 回传 → SVG 高亮 + 连线 |
| 2 | 左 → 右 | 在 Word 里点原文段落 / 批注 | WASM `host_source_state()` 判定选中条款 → `reviewState.source.selectedId` → `craftEditorBridge.receive()` → `onSelectAnchor(makeSourceAnchor(row))` → `ResponsePage.focusSource()` → `hydrate()` + `navigate()` |
| 3 | 左 → 右 | 划选一段原文 | `selection` 命令读 `{text,wordRange}` → `matchClausesInSelection()` → 浮动气泡「设为条款 / 批量无需应答」→ `onExtractSelection` → 拆解弹窗 → 新增条款 |
| 4 | 右 → 左 | 点「写入左侧 Word」 | `writeToWord()` → `editorHandleRef.syncAnswers()` → `POST /api/craft/documents/{id}/sync-answers` → 后端回填 → 前端 `reloadBytes()` 热重载 |
| 5 | 左 ↔ 右 | 左侧批注 ↔ 右侧协作记录 | `mergeNativeComments()` / `planCraftWrites()` / `associations` 双向合并，`upsert`/`draft`/`reply`/`resolve`/`delete` 命令 |
| 6 | 布局 | 拖动分隔条 | `Splitter` + `usePanePreference()` 持久化 `paneShare` |

**黄金分工（不可破坏）**：
- **左侧 Word 批阅稿是唯一真相源（SSOT）**（`c00cd0f` 确立）。右侧是辅助副驾，只允许**显式单向写入**，绝不反向回读左侧内容覆盖右侧，也绝不左右双写。
- **代码做确定性定位，模型不做**：联动只依赖 `id`（条款 ID）与 `anchor`，不依赖模型改写的自然语言文本。
- **WASM 是唯一持有真实排版几何的一方**：所有高亮矩形坐标由 `host_review_snapshot()` 产出，前端只做坐标换算与绘制，不自己算 Word 行位置。

**内网「左右联动不生效」最可能的 5 个原因**（第 7 章展开）：

| 优先 | 原因 | 30 秒验证 |
|---|---|---|
| 1 | 只合了 `flat/03` 前端、没合 `flat/08-wordcraft-wasm` | `合并追踪清单.md` 明确列为降级项：双锚点退化为引文文本匹配，`configure`/`locate`/`sourceRanges` 能力缺失或残缺 |
| 2 | `wordcraft-classic_bg.wasm` / `wordcraft-classic.js` / `original-comments.js` / `build.json` 没随构建部署 | 对比 `build.json` 的 `patchSha256` 与 `prepareCraftEditor` 校验结果；DevTools 看 `wordcraft:reviewState` 是否带 `sourceRanges` |
| 3 | `flat/11` 与 `flat/12` 没成对合 | 12 分支必须与 11 成对，否则 `/sync-answers` 或审批导出卡死；`CraftDocumentController` 无 `/sync-answers` 时第 4 条链路直接断 |
| 4 | `iframe` 的 `host=parent` / `comments=classic` / `tools=host` 参数或同源 `location.origin` 被改 | `craftEditorBridge.receive()` 三重校验（`origin` / `source` / `engine:` 前缀）任一不满足就静默丢弃消息 |
| 5 | 会话 token（`payload.document` / `applied` / `sessionKey`）错位 | 看 `editorState.ready`、`sessionKey===JSON.stringify([reference.id,frameEpoch])`、`snapshot.applied` 是否单调递增 |

**最小合入集合**：`flat/08`（WASM 内核 + 命令通道） + `flat/03`（前端联动 UI） + `flat/11` + `flat/12`（SSOT 与写入） + `flat/06`（若还要 1:1 结构锚点，详见定位手册）。**不要 `git pull`、不要 merge `pr/*` 堆叠分支。**

---

## 1. 术语与数据契约

### 1.1 术语表

| 术语 | 含义 | 首次出现 |
|---|---|---|
| 左侧 / 原文件区 | `CraftSourcePane.jsx` 渲染的 Word/PDF 批阅稿 `iframe` + 批注浮层 + 应答标注侧栏 | `ResponsePage` `<Splitter.Panel>` 第 1 格 |
| 右侧 / 应答工作台 | `ResponsePage` 的条款卡片、目录、批注与记录、差距与应答 | `<Splitter.Panel>` 第 2 格 |
| `source tuple` | `(projectId, fileId, sourceVersion)` 三元组，隔离不同来源会话 | `officeClauseTargets()` |
| `selectedAnchor` | 右侧当前条款映射出的来源锚点，联动的**唯一选中态输入** | `makeSourceAnchor(row)` |
| `targets` | 下发给 WASM 的条款定位目标数组 | `configurationFor()` |
| `configure` / `locate` | WASM 侧两类联动命令：整批下发 / 单条选中 | `host_review_action()` |
| `reviewState` | WASM → 前端的完整状态快照（含几何） | `host_review_snapshot()` |
| `reviewResult` | WASM → 前端的命令应答（按 `request` 号匹配） | `original-comments.js` |
| `sourceRanges` | `reviewState` 中当前条款高亮矩形的屏幕坐标数组 | 快照字段 |
| `geometry` | 前端把 `sourceRanges` + `clip` + `pages` 打包后的对象 | `craftEditorBridge.state()` |
| `paneShare` | 左右分栏百分比（10–90），按 `actorId+projectId+layout` 持久化 | `panePreferences.js` |
| `sessionKey` | `JSON.stringify([reference.id, frameEpoch])`，防止旧 iframe 会话串扰 | `CraftSourcePane` |
| `boundToken` | `payload.document`，编辑器当前文档的唯一 token | `craftEditorBridge.receive()` |

### 1.2 `selectedAnchor` 结构（联动的枢纽）

```js
// apps/web/src/documentAnchors.js:8
export function makeSourceAnchor(row){
 const page=row.sourceRefs?.[0]?.anchor?.match(/^page-(\d+)(?:\/|$)/)?.[1];
 return {
   projectId: row.projectId,
   fileId: row.sourceFileId || row.source || 'manual',
   sourceVersion: String(row.sourceVersion || '1'),
   requirementId: row.id,
   locator: { page: row.sourcePage ?? (page ? Number(page) : undefined),
              sectionPath: row.sectionPath || [],
              quote: clauseSourceQuote(row) }
 };
}
export function clauseSourceQuote(row){
  return row.sourceRefs?.[0]?.quote ?? row.sourceOriginal ?? row.original ?? '';
}
```

右侧生成它的位置（`apps/web/src/pages/ResponsePage.jsx:688`）：

```js
const activeSourceAnchor = {
  ...makeSourceAnchor({ ...active, projectId: project.id }),
  // 从检索/通知/审批跳转进来时，用路由上的来源版本覆盖，避免联动打到旧版原件
  ...(route?.requirementId === active.id
      ? { sourceVersion: route.sourceVersion || String(active.sourceVersion || '1'),
          fileId: route.fileId || active.sourceFileId || active.source || 'manual' }
      : {})
};
```

**红线**：`projectId / fileId / sourceVersion` 三者必须与左侧 `craftSourceKey(source)` 一致，否则 `officeClauseTargets()` 会把该条款从 targets 里过滤掉，联动静默失效（不报错、不滚屏）。

### 1.3 `source tuple` 与 targets 契约

```js
// apps/web/src/officeClauseLink.js:8
export function officeClauseTargets(source, rows) {
  return rows
    .filter(row => row.projectId === source.projectId
      && (row.sourceFileId || row.source || 'manual') === source.fileId
      && String(row.sourceVersion || '1') === String(source.sourceVersion))
    .map(row => ({
      id: row.id,
      no: row.clause || row.no || row.id,
      quote: row.sourceOriginal ?? row.original ?? '',
      tag: 'rfq:' + row.id,
      anchor: makeSourceAnchor(row)
    }));
}
```

`source` 由 `SourceDocumentPane.jsx:15` 从 `selectedAnchor` 拆出：

```js
const source = {
  projectId: props.selectedAnchor.projectId,
  fileId: props.selectedAnchor.fileId,
  sourceVersion: props.selectedAnchor.sourceVersion
};
```

`craftClauseTargets(source, rows, engine, blocks)` 在此基础上做 Word 口径清洗（去自动编号、勾选框标记、表格列拼接，`sourceRefs` 优先）与 PDF 页码口径；`configurationFor()` 再加 `page / editable / title / description`：

```js
// apps/web/src/craftEditorBridge.js:137
function configurationFor(c){
  const rowsById = new Map(c.rows.map(row => [row.id, row]));
  const targets = craftClauseTargets(source, c.rows, engine, c.sourceBlocks)
    .map(({anchor, tag, ...target}) => {
      const row = rowsById.get(target.id);
      const description = engine === 'wordcraft' && row?.requirementText
        ? {description: row.requirementText} : {};
      const override = fallbackQuotes.get(target.id);   // missing 降级重试用
      const patched = override
        ? {...target, quote: override,
           ...(Array.isArray(target.sourceRefs) && target.sourceRefs.length
               ? {sourceRefs: target.sourceRefs.map((ref, idx) => idx === 0 ? {...ref, quote: override} : ref)}
               : {})}
        : target;
      return {...patched, title: row?.title || '', ...description,
        page: Number.isFinite(Number(anchor.locator.page)) ? Math.max(0, Number(anchor.locator.page) - 1) : null,
        editable: Boolean(c.canEditRow?.(row))};
    });
  const linked = (c.comments || [])
    .filter(comment => comment.nativeRef?.documentId === reference.id
                    && comment.nativeRef.key && !comment.nativeDeleted)
    .map(comment => ({nativeKey: comment.nativeRef.key,
                      clauseId: comment.anchor.requirementId,
                      ...permissions({nativeKey: comment.nativeRef.key})}));
  for(const [nativeKey, clauseId] of Object.entries(associations))
    if(!linked.some(item => item.nativeKey === nativeKey)) { linked.push({nativeKey, clauseId}); }
  return {editable: targets.some(t => t.editable) || Boolean(c.editDocument),
          editDocument: Boolean(c.editDocument),
          externalOutline: true, externalTools: engine === 'wordcraft',
          targets, associations: linked};
}
```

### 1.4 命令通道契约（唯一通信方式）

```
前端 craftEditorBridge
  └─ command(action, params) → surface.command() → original-comments.js request()
       └─ frame.contentWindow.postMessage({
            type: namespace + ':review',              // wordcraft:review / pdfcraft:review
            payload: JSON.stringify({
              document: snapshot.document,            // boundToken
              request: ++requestId,
              action,                                 // 命令字
              params
            })
          }, location.origin)
  └─ WASM host_review_action(message) → match action { ... }
       └─ 回 postMessage { type: namespace + ':reviewResult',
                           payload: { request, ok, result | error } }
       └─ 每帧另发 { type: namespace + ':reviewState', payload: host_review_snapshot(zoom) }
```

**完整命令字表**（`wordcraft-classic-comments.patch` `host_review_action`，约 L2194–2319）：

| action | params | 用途 | 联动链路 |
|---|---|---|---|
| `configure` | `{editable,editDocument,externalOutline,externalTools,targets,associations,selectedId,scroll}` | 整批下发目标 + 顺带定位 | 1 |
| `locate` | `{id, sourceIndex, scroll}` | 单条选中并滚屏 | 1 |
| `selection` | `{}` | 读划选 `{text, wordRange}` | 3 |
| `select` | `{id}`（原生批注数值 ID） | 选中某条原生批注并滚屏 | 2 / 5 |
| `heading` | `{revision, index}` | 跳文档标题 | 4（目录） |
| `outline` | `{visible}` | 开关原生导航窗格 | 4 |
| `tools` | `{visible}` | 开关原生格式工具栏 | 布局 |
| `upsert` | 批注写入参数 | 右侧批注 → 左侧 | 5 |
| `draft` / `replyDraft` / `flush` / `reply` / `cancelReply` / `cancelEdit` | — | 批注草稿与回复 | 5 |
| `new` / `previous` / `next` / `resolve` / `delete` / `format` / `save` | — | 原生批注操作与保存 | 5 |

前端封装（`apps/web/src/craftEditorBridge.js:280` 的 `api`）：

```js
const api = {
  checkpointCovers,
  open(name, bytes){...}, reloadBytes(name, bytes, nextRevision){...},
  refresh(){failedConfiguration='';schedule();},
  save:()=>command('save',{}),
  setVisible:value=>surface.setVisible(value),
  readSelection:()=>command('selection',{}),
  setOutline:visible=>engine==='wordcraft'?command('outline',{visible}):Promise.reject(...),
  setEditorTools:visible=>...,
  navigateHeading:target=>...,
  locate:(id=getContext().selectedAnchor?.requirementId, sourceIndex)=>command('locate',{id,sourceIndex}),
  openFileComment(key,{locate=false}={}){...},
  retry(){...}, associate(nativeKey,clauseId){...}, markSaved(meta,review){...}, destroy(){...}
};
```

### 1.5 `reviewState` 快照字段（前端一切联动 UI 的数据源）

`host_review_snapshot(zoom)`（`wordcraft-classic-comments.patch` L2323–2410）返回：

```json
{
  "fileName": "xxx.docx",
  "source": {"selectedId": "R-001", "status": "matched"},
  "document": "<document token>",
  "author": "...", "active": 12,
  "notes": [{"id":12,"nativeKey":"word-comment:12","quote":"...","clauseId":"R-001",
             "author":"...","text":"...","resolved":false,"color":0,
             "ranges":[{"page":0,"x":..,"y":..,"w":..,"h":..}],"replies":[]}],
  "pages": [{"page":0,"x":..,"y":..,"w":..,"h":..,"margin":..}],
  "applied": 42,
  "sourceRanges": [{"page":0,"x":..,"y":..,"w":..,"h":..}],
  "clip": {"x":..,"y":..,"w":..,"h":..},
  "selection": {"x":..,"y":..,"w":..,"h":..},
  "hasTextSelection": true,
  "complete": true,
  "editable": true, "formatting": false, "outlineVisible": false,
  "headingOutline": {"revision": 7, "items":[{"index":0,"level":1,"text":"..."}]},
  "editorToolsControlled": true, "editorToolsVisible": false
}
```

前端 `state()` 把它收敛成 `editorState`（`craftEditorBridge.js:124`）：

```js
const value = {
  ready: Boolean(boundToken), synchronizing: busy,
  outlineVisible: ..., source: snapshot?.source || {status:'waiting'},
  editorToolsControlled: ..., editorToolsVisible: ...,
  documentOutline: {document: boundToken, revision, items, ready, supported},
  geometry: {selectedId: snapshot?.source?.selectedId,
             status: snapshot?.source?.status,
             clip: snapshot?.clip,
             ranges: snapshot?.sourceRanges || [],
             pages: snapshot?.pages || []},
  selectionRect: snapshot?.selection || null,
  nativeNotes: snapshot?.notes || [], nativeActiveId: snapshot?.active,
  hasTextSelection: snapshot?.hasTextSelection === true,
  unlinked: ..., conflicts: ...
};
const key = JSON.stringify(value);
if(key !== lastState){ lastState = key; onState(value); }   // 内容签名去重，避免 render 死循环
```

`CraftSourcePane` 用 `onState` 把它包上 `sessionKey`：`setEditorState({...value, sessionKey: JSON.stringify([reference.id, frameEpoch])})`。所有联动 UI 都先校验 `editorState.sessionKey === JSON.stringify([reference.id, frameEpoch])`，不一致说明是旧 iframe 会话的数据，一律不采信。

### 1.6 定位/联动状态机

```
waiting ──configure/locate──> matched ──用户点别处──> (host_source_state 反查) matched/missing
   │                            │
   │                            ├── scroll=true  → canvas.scroll_to_caret / nav_to_caret
   │                            └── scroll=false → 只高亮不滚屏（热重载用）
   ├──> missing      → 前端 fallbackQuoteCandidates 逐条重试（最多 4 次）→ 再 missing 显示「重新定位」
   ├──> ambiguous    → 提示「原文有多处匹配」
   ├──> unsupported  → 提示「当前原文暂不支持定位」
   └──> page         → PDF 路径，「已跳转来源页」
```

前端提示文案（`CraftSourcePane.jsx:242`）：

```js
const locationText = {
  waiting:'正在连接原文定位…',
  matched:'已定位当前条款 · 原文与卡片联动',
  page:'已跳转来源页 · 请核对条款位置',
  missing:'未找到唯一原文，请核对文件和条款内容',
  ambiguous:'原文有多处匹配，请核对条款位置',
  unsupported:'当前原文暂不支持定位'
}[sourceStatus] || '正在定位条款…';
```

> **「已定位当前条款 · 原文与卡片联动」这行字是内网验收的第一观测点**：出现它说明第 1 条链路从 React → postMessage → WASM → reviewState 全通；一直停在「正在连接原文定位…」说明通道或会话没建立。

---

## 2. 总体架构与黄金分工

### 2.1 分层（自顶向下）

```
┌─ 布局层：ResponsePage <Splitter> + usePanePreference(paneShare) ──────────────┐
│  左 Panel (detail-document-column)          │ 右 Panel (detail-business)      │
├─────────────────────────────────────────────┼─────────────────────────────────┤
│ SourceDocumentPane.jsx（拆 source tuple）    │ ResponsePage 条款卡片/目录/批注 │
│   └─ CraftSourcePane.jsx                    │   activeSourceAnchor            │
│       ├─ iframe (wordcraft/pdfcraft-classic)│   chooseRow / focusSource       │
│       ├─ overlay  original-comments 批注DOM │   writeToWord                   │
│       ├─ CraftResponseAdvice 标注侧栏+SVG   │   guardedDetail(导航守卫)       │
│       └─ editorHandleRef (syncAnswers 等)   │                                 │
├─────────────────────────────────────────────┴─────────────────────────────────┤
│ 桥接层 craftEditorBridge.js：configurationFor / pump / receive / state / api │
│   └─ createOriginalComments (original-comments.js)：request / reviewResult   │
├──────────────────────────────────────────────────────────────────────────────┤
│ 内核层 WASM：host_review_action / configure_host_project /                   │
│   locate_host_clause_source / host_source_state / host_review_snapshot        │
├──────────────────────────────────────────────────────────────────────────────┤
│ 服务层：/api/craft/documents/*  (CraftDocumentController + OfficeDocumentService) │
└──────────────────────────────────────────────────────────────────────────────┘
```

**分工原则**：
1. React 只管业务状态与 UI，**不持有任何 Word 排版坐标**；
2. `craftEditorBridge` 是唯一的状态机与去重层（`configuration` 签名、`requestedSelection`、`minimumApplied`、`applied` 单调）；
3. WASM 唯一持有 `Session` / `Selection` / `layout` / `canvas`，负责把「条款 ID」翻译成「真实选区 + 屏幕矩形」；
4. 后端只负责文档字节、批阅副本版本、`sync-answers` 回填，不参与实时联动。

### 2.2 全链路六条数据流

**① 右 → 左（主链路）**

```
chooseRow(row) / focusSource(anchor)
  → hydrate(row) + navigate('response', row.id, {fileId, sourceVersion})
  → activeSourceAnchor 变化
  → SourceDocumentPane → CraftSourcePane props.selectedAnchor 变化
  → useEffect(..., [selectedAnchor?.requirementId]) → editor.current.refresh()
  → craftEditorBridge.pump()
      ├─ configuration 签名变化 → command('configure', {...config, selectedId, scroll})
      └─ 仅选中变化           → command('locate', {id: selectedId})
  → WASM configure_host_project / locate_host_clause_source
      → host_target_matches()（host_anchor_range → host_source_matches → host_quote_matches → table_field_matches）
      → session.sel = Selection(a,b)；scroll ? scroll_to_caret = true : 保持
      → project.status / selected / located_range
  → 每帧 host_review_snapshot()：source{selectedId,status} + sourceRanges[] + clip + pages
  → craftEditorBridge.receive('reviewState') → state() → CraftSourcePane.setEditorState
  → CraftResponseAdvice adviceGeometry() 画高亮矩形 + 连线
  → locationNotice「已定位当前条款 · 原文与卡片联动」2 秒后淡出
```

**② 左 → 右（反向选中）**

```
用户在 Word 里点段落 / 点原生批注
  → WASM host_source_state()：selection 落在某 target 唯一匹配区间内 → p.selected = 该 id
  → reviewState.source.selectedId 变化（applied 不变，表示不是命令引起的）
  → craftEditorBridge.receive() 计算 editorSelectedClause
        = previous && payload.applied === previous.applied
          && payload.applied >= minimumApplied
          && payload.source?.selectedId !== previous.source?.selectedId
  → 若 status==='matched' 且 id ≠ 当前 selectedAnchor.requirementId：
        onSelectAnchor(makeSourceAnchor(row))
        ├── 返回 false（被守卫拒绝）→ command('locate', {id: 旧 id}) 把左侧拉回
        └── 返回 undefined/true → ResponsePage.focusSource(anchor)
              → revealCard(row) / hydrate(row) / setDetailTab / navigate
  → 右侧卡片切到该条款，链路 ① 再跑一遍（被 requestedSelection 去重，不会循环）
```

> **防环关键**：`editorSelectedClause` 要求 `payload.applied === previous.applied`，即「这一帧没有新命令被执行」。命令引起的选中变化不算用户在左侧点击，不会反向触发 `onSelectAnchor`。这是避免左右互相触发死循环的核心判据，内网若改了 `applied` 语义，联动会立刻出现「卡片来回跳」。

**③ 左 → 右（划选拆解）**

```
WASM selection + hasTextSelection + clip → reviewState
  → editorState.hasTextSelection / selectionRect
  → CraftSourcePane.hasSelectionOverlayActions = true
  → useEffect 180ms 防抖 → editor.current.readSelection()  // command('selection')
       WASM 返回 {text, wordRange: "path:off-path:off"}
  → matchClausesInSelection(rows, selection.text)  // 归一化 + 前缀探针
  → clampFloatingBox(selectionRect, geometry.clip, {width,height}) 定位气泡
  → 气泡：选中 ≥2 条 →「无需应答」批量；否则「设为条款」
  → onExtractSelection(selection) → ResponsePage.selectionAction(file)
       → SelectionExtractionDialog（AI 拆解候选，可编辑）
       → addSelectionRequirements / onExtractSelection 落库 → 新条款进入 rows → 链路 ① 重算 targets
```

**④ 右 → 左（显式写入 + 热重载零跳动）**

```
writeToWord()（用户点按钮才触发，绝不自动）
  → editorHandleRef.current.syncAnswers([{anchor, quote, conclusion, remark, indexedWordSource}])
  → CraftSourcePane.runSync()
       ├─ 若 isDirty() → 先 await saveIfDirty()（最多等 10s）
       ├─ POST /api/craft/documents/{id}/sync-answers  {answers:[...]}
       ├─ 后端 CraftDocumentController.syncAnswers → service.syncCraftAnswers(notes) → 返回新 revision + syncedCount
       ├─ 若 revision 变化且 syncedCount>0：重新 GET /download?kind=review
       ├─ saveQueue.syncRevision(revision); captureFreezeFrame()（冻结当前画布快照）
       └─ editor.current.reloadBytes(name, content, revision)
            → ignoringToken=boundToken; boundToken=''; snapshot=null; configuration=''
            → suppressNextConfigureScroll=true; preserveScrollOnNextOpen=true
            → sendFile() 带 preserveScroll:true 的 wordcraft:open
  → WASM listen()/preserve_open_scroll → canvas.restore_scroll_on_show
       （按滚动比例恢复，不回顶、不跳底）
  → 新 reviewState 到达 → 解除冻结（geometry.status==='matched' 且 selectedId 一致时 releaseFreezeFrame）
  → syncedCount>0：「已写入左侧 Word，可直接在左侧调整格式」
    syncedCount===0：复制「结论：备注」到剪贴板，提示手动粘贴
```

**⑤ 左 ↔ 右（批注合并）**

```
reviewState.notes[] ↔ 业务 comments[]
  → mergeNativeComments({context, snapshot})：按 nativeRef.key / associations 合并，产出 unlinked / conflicts
  → planCraftWrites()：算出需要下发的 upsert / draft / reply / resolve / delete
  → command(op.action, op.params) → WASM 写原生批注
  → onSelectComment(id, anchor, {edit}) → ResponsePage.focusSource(anchor, {commentId})
  → activeCommentId 变化 → pump() 末尾 command('select', {id: note.id}) 让左侧选中对应批注
```

**⑥ 布局**

```
<Splitter onResize={sizes => setPaneShare(sizes[0]/total*100)}>
  → usePanePreference(actorId, projectId, layout, fallback)
  → localStorage key = 'rfq.workbench.share:' + JSON.stringify([actorId,projectId,layout])
  → readPaneShare 只接受 10..90，否则回退
```

### 2.3 时序要点（内网排查常踩）

| 约束 | 代码位置 | 违反后果 |
|---|---|---|
| `configure` 必须先于 `locate` | `pump()` 先 `needsConfiguration` | `unknown clause` 错误 |
| `snapshot.applied >= minimumApplied` 才继续 | `pump()` 入口 | 旧快照覆盖新状态，联动抖动 |
| `requestedSelection !== selectedId` 才发 `locate` | `pump()` L163 | 重复命令导致反复滚屏 |
| `configuration` 用 `JSON.stringify` 签名 | `pump()` L161 | 每行渲染都下发 configure，页面反复回顶 |
| `scroll:false` 只在热重载后的第一次 configure | `reloadBytes()` + `pump()` L169 | 写入后页面跳到条款顶部 |
| `onState` 用内容签名去重 | `state()` L134 | 「refresh → onState → 发布 → 重渲染」死循环 |
| 目录概要按签名去重后发布 | `CraftSourcePane.jsx:145` | 同上，父组件每轮拿到新 state |
| `receive()` 校验 `origin` / `source` / `engine:` 前缀 / `fileName` / `document` / `applied` | `craftEditorBridge.js:240` | 静默丢消息，停在「正在连接原文定位…」 |
| `sessionKey` 必须与 `[reference.id, frameEpoch]` 一致 | `CraftSourcePane.jsx:216` | 旧 iframe 会话状态串扰 |

---

## 3. 右侧 → 左侧：实现逐步与核心代码

### 3.1 第 1 步：右侧产生 `activeSourceAnchor`

`apps/web/src/pages/ResponsePage.jsx`：

```js
// L688
const activeSourceAnchor = {
  ...makeSourceAnchor({ ...active, projectId: project.id }),
  ...(route?.requirementId === active.id
      ? { sourceVersion: route.sourceVersion || String(active.sourceVersion || '1'),
          fileId: route.fileId || active.sourceFileId || active.source || 'manual' }
      : {})
};

// L315：点目录/卡片切条款
function chooseRow(row) {
  if (!row) { return; }
  return guardedDetail(() => {
    setEmptySourceId(null);
    revealCard(row);
    hydrate(row);
    setQuoteDraft(null); setActiveCommentId(null);
    navigate('response', row.id, {
      fileId: row.sourceFileId, sourceVersion: row.sourceVersion,
      taskId: undefined, action: undefined, reviewId: undefined
    });
  }, row);
}

// L706：把 anchor 交给左侧
<SourceDocumentPane ... selectedAnchor={activeSourceAnchor}
   onSelectAnchor={anchor => focusSource(anchor)}
   onSelectComment={(commentId, anchor, options) => focusSource(anchor, {commentId, editComment:Boolean(options?.edit)})}
   onQuote={canEdit ? (quote, anchor) => focusSource(anchor, {quote}) : null} />
```

`guardedDetail` 与全局导航守卫（`App.jsx:126`）：

```js
function guardedDetail(next, sourceRow) {
  const officeSource = sourceRow ? makeSourceAnchor({ ...sourceRow, projectId: project.id }) : undefined;
  const allowed = !window.__rfqRequestNavigation
                  || window.__rfqRequestNavigation(next, { officeSource });
  if (allowed) { next(); }
  return allowed;
}
```

> 守卫是「左侧有未保存修改时禁止切条款」的实现，`window.__rfqRequestNavigation` 由 `App.jsx` 在 `hashchange` 时调用。内网若裁掉了这段，`focusSource` 返回 `false` 的分支会失效，可能出现「左侧已改、右侧却切走」的数据丢失。

### 3.2 第 2 步：`SourceDocumentPane` 拆 source tuple 并选择引擎

```js
// apps/web/src/components/SourceDocumentPane.jsx
const source = {
  projectId: props.selectedAnchor.projectId,
  fileId: props.selectedAnchor.fileId,
  sourceVersion: props.selectedAnchor.sourceVersion
};
// 演示态走 mock-source-preview，真实态走 CraftSourcePane
return <CraftSourcePane
  key={officeSourceKey(source, `${props.officeUser?.id}:${props.canManageOffice}:${Boolean(props.canEditBody)}`)}
  file={props.file} source={source} rows={props.rows}
  selectedAnchor={props.selectedAnchor}
  onSelectAnchor={props.onSelectAnchor}
  editorHandleRef={props.editorHandleRef}
  ... />;
```

注意 `key` 含 `officeSourceKey(source)`：来源三元组一变，整个 `CraftSourcePane` 重建，旧 iframe 与新会话彻底隔离。这是「换文件后联动不乱串」的关键。

### 3.3 第 3 步：`CraftSourcePane` 建立编辑器与刷新驱动

```js
// apps/web/src/components/CraftSourcePane.jsx:112
const instance = createCraftProjectEditor({
  frame: frame.current, root: overlay.current, tools: tools.current,
  source, reference, revision: meta.revision, user, engine, externalSummaries: true,
  getContext: () => latest.current,
  onCommentsChange: publish,
  onState: value => { if(alive.current) { setEditorState({...value, sessionKey: JSON.stringify([reference.id, frameEpoch])}); } },
  onError: message => { if(alive.current) { setError(message); } },
  onDirty: markDirty,
  onSelectAnchor: anchor => latest.current.onSelectAnchor?.(anchor),
  onSelectComment: (id, anchor, options) => latest.current.onSelectComment?.(id, anchor, options),
  onUnlinkedComment: ..., onSave: ...
});
editor.current = instance;
instance.open(meta.name, bytes);
frame.current.src = `${import.meta.env.BASE_URL}craft-editors/${engine}-classic/index.html`
  + `?host=parent&comments=classic&readonly=1&body=0&tools=host&author=${encodeURIComponent(user?.name||'RFQ 用户')}`;
```

`latest` ref 是避免闭包陈旧的技巧（`CraftSourcePane.jsx:43`）：

```js
const latest = useRef();
latest.current = {
  rows,
  sourceBlocks: sourceBlocks?.scope === blockScope ? sourceBlocks.blocks : undefined,
  comments: allComments, people, canEditRow,
  editDocument: effectiveEditBody, selectedAnchor, activeCommentId,
  onProjectCommentsChange, onSelectAnchor, onSelectComment, onUnlinkedComment
};
```

刷新驱动（L142）：

```js
useEffect(() => { editor.current?.refresh(); },
  [allComments, rows, sourceBlocks, blockScope,
   selectedAnchor?.requirementId, activeCommentId, canEditRow, effectiveEditBody]);
```

**只要 `selectedAnchor.requirementId` 变了，就 `refresh()` → `schedule()` → `pump()`**。这是右侧切条款能驱动左侧的总开关。

### 3.4 第 4 步：`pump()` —— 联动状态机核心

`apps/web/src/craftEditorBridge.js:156`：

```js
async function pump(){
  if(!alive || busy || !snapshot || !boundToken || (snapshot.applied||0) < minimumApplied) { return; }
  busy = true;
  try{
    const current = getContext(), selectedId = current.selectedAnchor?.requirementId;
    const config = configurationFor(current), key = JSON.stringify(config);
    const needsConfiguration = configuration !== key;
    if(needsConfiguration || requestedSelection !== selectedId){
      if(needsConfiguration && failedConfiguration === key) { return; }
      requestedSelection = selectedId;
      if(needsConfiguration){
        try{
          const params = {...config, selectedId};
          if(suppressNextConfigureScroll){ params.scroll = false; suppressNextConfigureScroll = false; }
          await command('configure', params);
          configuration = key; failedConfiguration = '';
        } catch(error){ console.error('配置 Craft 批注同步失败', error); failedConfiguration = key; throw error; }
      } else if(selectedId && snapshot.source?.selectedId !== selectedId){
        await command('locate', {id: selectedId});
      }
      if(!alive || (snapshot.applied||0) < minimumApplied) { return; }
      const latest = getContext();
      if(configuration !== JSON.stringify(configurationFor(latest))
         || selectedId !== latest.selectedAnchor?.requirementId) { return; }
    }
    // missing 时用最长干净子句降级重试
    if(engine === 'wordcraft' && selectedId
       && snapshot.source?.selectedId === selectedId && snapshot.source?.status === 'missing'){
      const baseTarget = craftClauseTargets(source, current.rows, engine, current.sourceBlocks)
                           .find(item => item.id === selectedId);
      const candidates = fallbackQuoteCandidates(baseTarget?.quote);
      const nextIndex = fallbackAttempts.get(selectedId) || 0;
      if(nextIndex < candidates.length){
        fallbackAttempts.set(selectedId, nextIndex + 1);
        fallbackQuotes.set(selectedId, candidates[nextIndex]);
        schedule(); return;     // 改 quote → configuration 签名变化 → 重发 configure
      }
    }
    ... // 批注合并、planCraftWrites、activeCommentId → select
  } catch(error){ console.error('同步 Craft 批注失败', error); if(alive) { onError(error.message); } }
  finally{
    busy = false; state();
    if(alive && snapshot && (snapshot.applied||0) >= minimumApplied){
      const latest = getContext(), nextConfiguration = JSON.stringify(configurationFor(latest));
      const needsSync = configuration !== nextConfiguration
        ? failedConfiguration !== nextConfiguration
        : requestedSelection !== latest.selectedAnchor?.requirementId;
      if(needsSync) { schedule(); }
    }
  }
}
```

**四个必须保留的变量**：`configuration`（下发签名）、`requestedSelection`（已请求的选中 ID）、`minimumApplied`（命令序号下界）、`failedConfiguration`（失败签名，避免无限重试）。内网若为了「简化」删掉去重，典型症状是**页面不停滚回条款顶部**。

### 3.5 第 5 步：`receive()` —— 快照校验与反向选中

`craftEditorBridge.js:240`：

```js
function receive(event){
  if(!alive || event.origin !== location.origin || event.source !== frame.contentWindow) { return; }
  const data = event.data;
  if(typeof data?.type !== 'string' || !data.type.startsWith(engine + ':')) { return; }
  const kind = data.type.slice(engine.length + 1);
  if(kind === 'ready'){ ready = true; sendFile(); return; }
  if(kind === 'failed'){ clearStartupTimer(); onError('编辑器启动失败：' + (data.error || '请检查静态资源')); return; }
  if(kind === 'dirty'){ if(data.dirty) { onDirty(); } return; }
  if(kind === 'save'){ ... onSave(...) ...; return; }
  if(kind !== 'reviewState' && kind !== 'reviewResult') { return; }
  let payload;
  try{ payload = typeof data.payload === 'string' ? JSON.parse(data.payload) : data.payload; }
  catch{ console.error('解析编辑器批注数据失败'); onError('批注数据无法读取，请保留修改后重试'); return; }
  if(kind === 'reviewResult'){ surface.receive(kind, payload); return; }
  if(!sent || !payload?.document || !Array.isArray(payload.notes) || payload.fileName !== file?.name) { return; }
  if(ignoringToken && payload.document === ignoringToken) { return; }   // 热重载期间忽略旧文档
  if(ignoringToken && payload.document !== ignoringToken) { ignoringToken = ''; }
  if(boundToken && payload.document !== boundToken){ onError('编辑器已切换到其他文件，请从项目入口打开原件'); return; }
  if(snapshot && (payload.applied||0) < (snapshot.applied||0)) { return; }  // 单调
  clearStartupTimer(); boundToken = payload.document;
  const previous = snapshot; snapshot = payload;
  surface.receive(kind, {...payload, notes: payload.notes.map(note => ({...note, ...permissions(note)}))});
  // 只有「同一 applied 内的 selectedId 变化」才算用户在左侧点了原文
  const editorSelectedClause = previous
    && payload.applied === previous.applied
    && (payload.applied||0) >= minimumApplied
    && payload.source?.selectedId !== previous.source?.selectedId;
  if(configuration && editorSelectedClause
     && payload.source?.status === 'matched'
     && payload.source.selectedId !== getContext().selectedAnchor?.requirementId){
    const row = getContext().rows.find(row => row.id === payload.source.selectedId);
    if(row && onSelectAnchor(makeSourceAnchor(row)) === false) {
      void command('locate', {id: getContext().selectedAnchor?.requirementId})
        .catch(error => { console.error('恢复条款定位失败', error); });
    }
  }
  if(configuration && payload.active !== lastActive && previous){
    const note = payload.notes.find(note => note.id === payload.active);
    const comment = getContext().comments.find(c => c.nativeRef?.documentId === reference.id
                                                && c.nativeRef.key === note?.nativeKey);
    if(comment && !comment.nativeDeleted && discussion?.key !== note?.nativeKey) {
      onSelectComment(comment.id, comment.anchor, {edit:false});
    }
  }
  lastActive = payload.active;
  schedule(); state();
}
```

### 3.6 第 6 步：WASM 执行 `configure` / `locate`

`wordcraft-classic-comments.patch` L1593–1700（关键片段）：

```rust
pub(super) fn configure_host_project(&mut self, params: &Value) -> Result<Value, String> {
    let targets = params.get("targets").and_then(Value::as_array).cloned().unwrap_or_default();
    if targets.len() > 2000 { return Err("too many clause targets".into()); }
    let mut ids = std::collections::BTreeSet::new();
    for t in &targets {
        let id = t.get("id").and_then(Value::as_str)
            .filter(|id| !id.is_empty() && id.len() <= 256).ok_or("invalid clause id")?;
        if !ids.insert(id.to_string()) { return Err("duplicate clause id".into()); }
        if t.get("quote").and_then(Value::as_str).unwrap_or("").len() > 1_048_576 {
            return Err("clause quote is too long".into());
        }
    }
    ... // associations 上限 50000、必须引用已知 clause
    self.set_host_review_permissions(editable, editDocument);
    if params.get("externalOutline").and_then(Value::as_bool) == Some(true) {
        self.session.view.nav_pane = false;             // 目录交给外层 RfqDirectory
    }
    if params.get("externalTools").and_then(Value::as_bool) == Some(true) && !project.external_tools {
        self.set_host_editor_tools(false);              // 工具栏交给宿主
    }
    p.targets = targets; p.revision = None;
    ... // associations 落 p.associations / p.rules
    self.sync_host_project();                          // 重算 matches
    if let Some(id) = params.get("selectedId").and_then(Value::as_str) {
        // 只在新选中条款时滚动；重发同一 configure 不把页面拉回顶部
        let scroll = params.get("scroll").and_then(Value::as_bool).unwrap_or(true)
            && self.comment_drafts.project.selected.as_deref() != Some(id);
        return self.locate_host_clause_source(id, 0, scroll);
    }
    Ok(json!({}))
}

fn host_target_matches(session: &Session, target: &Value, index: usize) -> Result<Vec<(Pos, Pos)>, String> {
    if let Some(refs) = target.get("sourceRefs").and_then(Value::as_array) {
        let Some(source) = refs.get(index) else { return Ok(Vec::new()) };
        let anchor = source.get("anchor").and_then(Value::as_str).ok_or("missing source anchor")?;
        // 结构锚点高亮整个段落/单元格/行，历史或半清洗的 quote 不会把高亮缩成片段
        if let Some(range) = session.host_anchor_range(anchor)? { return Ok(vec![range]); }
        return session.host_source_matches(anchor,
            source.get("quote").and_then(Value::as_str).ok_or("missing source quote")?);
    }
    session.host_quote_matches(target.get("quote").and_then(Value::as_str).unwrap_or(""))
}

pub(super) fn locate_host_clause_source(&mut self, id: &str, index: usize, scroll: bool) -> Result<Value, String> {
    self.sync_host_project();
    let target = project.targets.iter().find(|t| t.get("id").and_then(Value::as_str) == Some(id))
        .ok_or("unknown clause")?;
    let mut result = Self::host_target_matches(&self.session, target, index);
    if target.get("sourceRefs").is_none() && !matches!(&result, Ok(m) if m.len() == 1) {
        let fallback = table_field_matches(&self.session.doc,
            target.get("title").and_then(Value::as_str).unwrap_or(""),
            target.get("description").and_then(Value::as_str).unwrap_or(""));
        if !fallback.is_empty() { result = Ok(fallback); }
    }
    let status = match result {
        Ok(m) if m.len() == 1 => {
            if let Some((a,b)) = m.first() {
                self.session.sel = Selection { anchor: a.clone(), focus: b.clone() };
                if scroll { self.canvas.scroll_to_caret = true; self.canvas.nav_to_caret = true; }
                else      { self.canvas.scroll_to_caret = false; self.canvas.nav_to_caret = false; }
            }
            "matched"
        }
        Ok(m) if m.is_empty() => "missing",
        Ok(_) => "ambiguous",
        Err(_) => "unsupported",
    };
    let p = &mut self.comment_drafts.project;
    p.selected = Some(id.to_string()); p.status = status.into();
    p.selection = Some(self.session.sel.ordered());
    p.located_range = p.selection.clone().filter(|_| status == "matched");
    Ok(json!({"id":id,"status":status}))
}
```

`host_source_state()` 是反向联动（链路 ②）的判定核心：

```rust
pub(super) fn host_source_state(&mut self) -> Value {
    self.sync_host_project();
    let selection = self.session.sel.ordered();
    let p = &self.comment_drafts.project;
    if p.configured && p.selection.as_ref() != Some(&selection) {
        let matches: Vec<String> = p.matches.iter().filter_map(|(id, found)| {
            let (a,b) = found.first()?;
            (found.len() == 1 && selection.0 >= *a && selection.1 <= *b).then(|| id.clone())
        }).collect();
        if matches.len() == 1 {
            p.selected = matches.first().cloned();
            p.status = "matched".into();
            p.located_range = p.selected.as_ref()
                .and_then(|id| p.matches.get(id)).and_then(|r| r.first()).cloned();
        }
        p.selection = Some(selection);
    }
    json!({"selectedId":p.selected,
           "status":if p.status.is_empty(){"unsupported"}else{p.status.as_str()}})
}
```

### 3.7 第 7 步：高亮矩形与连线（用户看得见的「联动」）

WASM 快照产出 `sourceRanges`（L2366–2376）：坐标是 **CSS 像素**，已含滚动与界面缩放 `zoom`、页内 `scale = screen.width()/page.w`：

```rust
let mut source_ranges = Vec::new();
let project = &self.comment_drafts.project;
if project.status == "matched" {
    if let Some((a, b)) = project.located_range.as_ref() {
        for (index, range) in layout.selection_rects(&self.session.doc, a, b, self.session.page_hint) {
            if let (Some(screen), Some(page)) =
                (self.canvas.page_rects.get(index), layout.pages.get(index)) {
                let scale = screen.width() / page.w.max(1.0);
                source_ranges.push(json!({"page":index,
                    "x":(screen.min.x + range.x*scale)*zoom,
                    "y":(screen.min.y + range.y*scale)*zoom,
                    "w":range.w*scale*zoom, "h":range.h*scale*zoom}));
            }
        }
    }
}
```

前端坐标换算（`apps/web/src/craftAdviceGeometry.js`）：

```js
export function adviceGeometry({geometry, activeId, frame, stage, card}){
  const empty = {rects:[], path:''};
  if(geometry?.status !== 'matched' || geometry.selectedId !== activeId
     || !geometry.clip || !frame || !stage) { return empty; }
  const clip = geometry.clip, dx = frame.left - stage.left, dy = frame.top - stage.top;
  const rects = (geometry.ranges || [])
    .filter(r => [r.x,r.y,r.w,r.h].every(Number.isFinite))
    .map(r => {
      const x = Math.max(r.x, clip.x), y = Math.max(r.y, clip.y);
      const right = Math.min(r.x+r.w, clip.x+clip.w), bottom = Math.min(r.y+r.h, clip.y+clip.h);
      return {x:x+dx, y:y+dy, w:right-x, h:bottom-y};
    })
    .filter(r => r.w > 0 && r.h > 0);
  const last = rects.at(-1);
  if(!last || !card) { return {rects, path:''}; }
  const x = last.x + last.w, y = last.y;
  const tx = card.left - stage.left, ty = card.top - stage.top + Math.min(22, card.height/2);
  // 批注栏折叠到正文下方时不画斜穿整个文档的连线
  if(tx <= x || (Number.isFinite(frame.height) && card.top >= frame.top + frame.height - 4)) {
    return {rects, path:''};
  }
  return {rects, path:`M ${x} ${y} H ${Math.max(x, tx-26)} L ${tx} ${ty}`};
}
```

绘制（`CraftResponseAdvice.jsx:71`），注意 `f904112` 的样式口径（**调浅 + 透过文字**）：

```jsx
<svg className="craft-advice-links" aria-label="批注及应答标注与原文联动高亮">
  <g>{link.rects.map((r,i) => <React.Fragment key={i}>
    <rect x={r.x} y={r.y} width={r.w} height={r.h} rx="2"
          fill="#ffe9a0" fillOpacity=".28" style={{mixBlendMode:'multiply'}}/>
    <line x1={r.x} y1={r.y+r.h} x2={r.x+r.w} y2={r.y+r.h} stroke="#faad14" strokeWidth="2"/>
  </React.Fragment>)}</g>
  {link.path && <path d={link.path} fill="none" stroke={color['--wc-color']} strokeWidth="1.15"/>}
  {link.native.map(item => <path key={item.key} d={item.path} fill="none"
      stroke={item.color} strokeWidth="1.15" strokeDasharray={item.active?undefined:'4 4'}/>)}
</svg>
```

配套样式（`craft-source.css`）：

```css
.craft-advice-links{position:absolute;inset:0;width:100%;height:100%;pointer-events:none;z-index:5;overflow:hidden}
.craft-location-notice{position:absolute;inset:auto 12px 36px;z-index:5;...}
.craft-location-notice[data-clause-status=matched]{pointer-events:none}
.rfq-word-selection-bubble{position:absolute;z-index:12;...}
```

`useLayoutEffect` 用 `ResizeObserver` + `requestAnimationFrame` 在容器/卡片/窗口尺寸或滚动变化时重算连线（`CraftResponseAdvice.jsx:35`），这是「拖分隔条后连线不歪」的原因。

### 3.8 第 8 步：状态提示与手动重新定位

`CraftSourcePane.jsx:204`：

```js
async function locateClause(id = latest.current.selectedAnchor?.requirementId, sourceIndex = 0){
  const instance = editor.current;
  if(!canLocate || !instance || !id
     || (locateRequest?.instance === instance && locateRequest.id === id)) { return; }
  const request = {instance, id, sourceIndex};
  setLocateRequest(request); clearLocationNotice();
  const current = () => alive.current && editor.current === instance
                    && latest.current.selectedAnchor?.requirementId === id;
  try{
    const result = await instance.locate(id, sourceIndex);
    if(current() && result?.id === id && result.status === 'matched') {
      setLocationConfirmation(value => value + 1);
    }
  } catch(cause){ console.error('定位 Craft 条款失败', cause); if(current()) { setError(cause.message); } }
  finally{ if(alive.current) { setLocateRequest(value => value === request ? null : value); } }
}
const canLocate = Boolean(reference && bytes && !loading && editorState.ready
  && editorState.sessionKey === JSON.stringify([reference.id, frameEpoch]) && targetId);
```

`matched` 提示 2 秒后自动消失；非 `matched` 常驻并显示「重新定位」按钮（L423–426）。

---

## 4. 左侧 → 右侧：反向选中、划选拆解与批注合并

### 4.1 反向选中（点原文 / 点批注 → 右侧切条款）

已在 §3.5 `receive()` 与 §2.2 链路 ② 说明。补两个入口：

**（a）`CraftResponseAdvice` 侧栏点标注卡片**（`CraftSourcePane.jsx:428`）：

```jsx
<CraftResponseAdvice ...
  activeId={selectedAnchor?.requirementId}
  onSelectAnchor={anchor => {
    const allowed = onSelectAnchor?.(anchor);       // → ResponsePage.focusSource
    if(allowed !== false && editorState.ready) { void locateClause(anchor.requirementId); }
    return allowed;
  }}
  onOpenNativeComment={key => editor.current?.openFileComment(key, {locate:true})} />
```

`CraftResponseAdvice.jsx:19`：

```js
const select = row => { setRevealTarget({kind:'response', key:row.id}); onSelectAnchor?.(makeSourceAnchor(row)); };
```

注意「侧栏点卡片」除了走 `focusSource`，还会**立刻补一次 `locateClause`**：因为它不一定改变 `selectedAnchor`（可能就是当前条款），不会触发 `pump()` 的 `locate`，所以要显式定位一次。

**（b）左侧原生批注被点**（`craftEditorBridge.js:273`）：`payload.active` 变化 → 找到 `nativeRef.key` 对应的业务批注 → `onSelectComment(comment.id, comment.anchor, {edit:false})` → `ResponsePage.focusSource(anchor, {commentId})`。

**`focusSource` 完整实现**（`ResponsePage.jsx:395`）：

```js
function focusSource(anchor, { quote, commentId, editComment=false } = {}) {
  const row = requirements.find(r => r.id === anchor.requirementId);
  if (!row) { return; }
  const next = () => {
    revealCard(row);                 // 若被筛选隐藏，清筛选把它露出来
    setNativeDiscussion(null);
    if (row.id !== active?.id) { hydrate(row); }   // 切右侧表单
    setDetailTab(quote || commentId ? 'activity' : 'response');
    setOutlineOpen(false);
    setActiveCommentId(commentId || null);
    setQuoteDraft(quote ? { quote, anchor } : null);
    if(editComment && commentId) { setCommentEditRequest(...); }
    setProcessTab(quote || commentId ? '批注与记录' : '差距与应答');
    if (quote) { detailSideRef.current?.scrollTo({ top: 0 }); }
    navigate('response', row.id, { fileId: anchor.fileId, sourceVersion: anchor.sourceVersion });
  };
  return guardedDetail(next, row);
}
```

`hydrate(row)`（L259）切 `activeId / form / baseline / rightTab / candidateIndex`，并清脏标记：

```js
function hydrate(row) {
  if (!row) { return; }
  prefilledRun.current = null;
  setActiveId(row.id); setForm(toForm(row));
  baseline.current = {id: row.id, version: row.version, status: row.status};
  clearDirty();
  setRightTab(...); setCandidateIndex(0); setShowMore(false);
  setError(''); setQueueDone(false); setReviewForm(null);
  reviewFormRef.current = null; setInlineReviewId(null); setInlineReviewAction(null);
}
```

### 4.2 划选拆解（左 → 右的第 2 条入口）

**WASM 侧**（`host_review_action` 的 `selection` 分支）：

```rust
"selection" => {
    let (start, end) = self.session.sel.ordered();
    let text = self.session.selected_text();
    if start.story != wordcraft_doc::StoryRef::Body || text.trim().is_empty() {
        return Err("select text in the document body".into());
    }
    let range = format!("{}:{}-{}:{}", start.path, start.off, end.path, end.off);
    Ok(json!({"text":text,"wordRange":range}))
}
```

**前端驱动**（`CraftSourcePane.jsx:243–247, 350–368`）：

```js
const canExtractSelection = Boolean(onExtractSelection && reference
  && editorState.hasTextSelection
  && editorState.sessionKey === JSON.stringify([reference.id, frameEpoch]));
const hasSelectionOverlayActions = Boolean(reference && editorState.hasTextSelection
  && editorState.selectionRect
  && editorState.sessionKey === JSON.stringify([reference.id, frameEpoch])
  && (onExtractSelection || onSelectionBatchAction));

useEffect(() => {
  if(!hasSelectionOverlayActions || !editor.current){ setSelectionSnapshot(null); return; }
  let cancelled = false;
  const instance = editor.current;
  const timer = window.setTimeout(async () => {
    try{
      const selection = await instance.readSelection();      // command('selection')
      if(cancelled || !alive.current || editor.current !== instance) { return; }
      const matchedRows = matchClausesInSelection(latest.current.rows, selection?.text || '');
      setSelectionSnapshot({selection, matchedRows});
    } catch{ if(!cancelled && alive.current) { setSelectionSnapshot(null); } }
  }, 180);   // 防抖，避免划选过程中反复发命令
  return () => { cancelled = true; window.clearTimeout(timer); };
}, [hasSelectionOverlayActions, editorState.selectionRect?.x, ...editorState.selectionRect?.h, rows.length]);
```

**匹配算法**（`apps/web/src/wordSelectionClauses.js:3`）——兼顾「一段划选里框中多条碎片化条款」：

```js
const normalize = value => String(value || '').replace(/\s+/g, ' ').trim().toLowerCase();
export function matchClausesInSelection(rows = [], selectionText = '') {
  const haystack = normalize(selectionText);
  if (!haystack || haystack.length < 2) { return []; }
  return rows.filter(row => {
    const candidates = [row?.original, row?.requirementText,
      ...(Array.isArray(row?.sourceRefs) ? row.sourceRefs.map(ref => ref?.quote) : [])]
      .map(normalize).filter(text => text.length >= 4);
    if (!candidates.length) {
      const title = normalize(row?.title);
      return title.length >= 2 && haystack.includes(title);
    }
    return candidates.some(snippet => {
      if (haystack.includes(snippet)) { return true; }
      if (snippet.length >= 16 && haystack.length >= 12) {
        const probe = snippet.slice(0, Math.min(28, snippet.length));
        if (haystack.includes(probe)) { return true; }   // 前缀探针，容忍修订拼接
      }
      return false;
    });
  });
}
export function clampFloatingBox(rect, clip, {width=260, height=38, offsetY=8}={}) {
  if (!rect || !clip) { return null; }
  const left = Math.max(clip.x+8, Math.min(rect.x, clip.x+clip.w-width-8));
  const above = rect.y - height - offsetY;
  const top = above >= clip.y+6 ? above : Math.min(rect.y+rect.h+offsetY, clip.y+clip.h-height-8);
  return {left, top};
}
export function activeClauseGutterPosition(geometry) { ... }  // 左侧胶囊按钮贴页边距
```

**气泡渲染**（`CraftSourcePane.jsx:413–421`）：`selectionMatchedRows.length >= 2` 且传了 `onSelectionBatchAction` → 显示「已框中 N 条」+「无需应答」批量按钮；否则显示「设为条款」（`onExtractSelection`），并按需显示 `onClauseQuickAction('exclude')` 的快捷排除按钮。`onMouseDown={e => e.preventDefault()}` 防止点击气泡时丢失 Word 选区（否则 `selection` 命令读到空文本）。

`extractSelection()`（L375）：

```js
async function extractSelection(){
  const instance = editor.current;
  if(!instance || !canExtractSelection || readingSelection) { return; }
  setSelectionError(''); setReadingSelection(true);
  try{
    const selection = await instance.readSelection();
    if(alive.current && editor.current === instance) { onExtractSelection(selection); }
  } catch(cause){
    if(alive.current && editor.current === instance) { setSelectionError('无法读取选中的原文，请重新选择。'); }
  } finally{ if(alive.current) { setReadingSelection(false); } }
}
```

右侧 `selectionAction(file)` 接住 `selection` 后打开 `SelectionExtractionDialog`（`flat/12` 里改成了单按钮 + AI 拆解兜底，`RFQ_MVP上线后痛点与迭代梳理.md` §3：「划选手动补条款按钮分裂且无兜底」已修）。

### 4.3 批注双向合并（左 ↔ 右）

`craftCommentSync.js` 的合并规则（`craftCommentSync.test.js` 有 30+ 用例覆盖）：

- 原生批注通过 `nativeRef.key = 'word-comment:<数值ID>'` 稳定标识；`nativeRef.documentId === reference.id` 才属于本会话；
- `sourceMatches(makeSourceAnchor(row), source)` 先按 source tuple 隔离（L95）；
- `associations`（`nativeKey → clauseId`）记录「这条文件批注关联到哪个条款」，来自 `configurationFor().associations` 下发到 WASM；
- `mergeNativeComments()` 产出 `{comments, unlinked, conflicts}`：未关联的批注进 `unlinked` 面板由用户显式关联，不自动挂到当前条款；
- `planCraftWrites()` 只下发必要的 `upsert` / `draft` / `reply` / `resolve` / `delete`，`failures` Map 按 `JSON.stringify(params)` 避免同签名无限重试；
- `checkpointCovers(review)` 用 `review.applied >= lastMutatingSequence` + 逐条比对文本/作者/回复，判断服务端保存是否已覆盖本地待写内容。

`pump()` 末尾把 `activeCommentId` 映射回原生批注并 `select`：

```js
const c = getContext();
if(c.activeCommentId && c.activeCommentId !== lastBusinessSelection){
  const comment = c.comments.find(item => item.id === c.activeCommentId);
  const note = snapshot.notes.find(note => note.nativeKey === comment?.nativeRef?.key);
  if(note){ lastBusinessSelection = c.activeCommentId; await command('select', {id: note.id}); }
}
if(!c.activeCommentId) { lastBusinessSelection = ''; }
```

WASM `select` 分支把光标移到批注位置并 `scroll_to_caret = true`，完成「右侧点协作记录 → 左侧滚到对应批注」。

### 4.4 目录跳转（右侧控制左侧滚动）

`CraftSourcePane` 把 `navigateHeading` 通过 `onDocumentOutlineChange` 发布给父组件，`ResponsePage` 的 `RfqDirectory` 调用它：

```js
// CraftSourcePane.jsx:150
onDocumentOutlineChange?.({
  sourceKey: craftSourceKey(source), ...editorState.documentOutline,
  ready: ..., supported: meta?.fileType==='docx' && Boolean(editorState.documentOutline?.supported),
  navigateHeading: target => editor.current.navigateHeading(target).catch(...)
});
// craftEditorBridge.js:302
navigateHeading: target => {
  const outline = snapshot?.headingOutline;
  if(!alive || engine!=='wordcraft' || !boundToken || target?.document !== boundToken
     || target.revision !== outline?.revision || !Array.isArray(outline?.items)
     || !outline.items.some(item => item.index === target.index)) {
    return Promise.reject(new Error('目录已更新，请在当前文件中重新选择文档标题'));
  }
  return command('heading', {revision: target.revision, index: target.index});
}
// WASM heading 分支
"heading" => {
    if p.get("revision").and_then(Value::as_u64) != Some(self.session.rev()) {
        return Err("the document headings have changed".into());
    }
    let index = ...;
    let (path, _, _) = nav_headings(&self.session.doc).into_iter().nth(index)
        .ok_or("no such document heading")?;
    self.run("caret.set", json!({"pos":Pos{story:Body,path,off:0}}))?;
    self.canvas.nav_to_caret = true;
    self.canvas.scroll_to_caret = false;     // 交给导航滚动，不叠加 caret 滚动
    self.canvas.want_focus = true;
    Ok(json!({"index":index}))
}
```

`revision` 必须等于 `session.rev()`，否则文档结构已变、目录失效 —— 这是内网「点目录没反应」的常见原因（热重载后旧目录未刷新）。

### 4.5 分栏布局

```jsx
// ResponsePage.jsx:704
<div className="response-workbench detail-layout rfq-splitter-layout" ref={detailLayoutRef}>
  <Splitter style={{height: narrowWorkbench ? 1100 : '100%'}}
    className="rfq-workbench-splitter"
    layout={narrowWorkbench ? 'vertical' : 'horizontal'}
    onResize={sizes => {
      const total = sizes.reduce((sum,size)=>sum+size,0);
      if(total) { setPaneShare(sizes[0]/total*100); }
    }}>
    <Splitter.Panel size={paneShare+'%'} min={narrowWorkbench?280:320}>
      <div className="detail-document-column"><SourceDocumentPane .../></div>
    </Splitter.Panel>
    <Splitter.Panel size={(100-paneShare)+'%'} min={narrowWorkbench?360:380}>
      <div className="response-processing detail-business">...</div>
    </Splitter.Panel>
  </Splitter>
</div>
```

`panePreferences.js` 只接受 10–90 的百分比，写 localStorage 失败不影响拖动（注释：`Storage restrictions must not block resizing`）。

---

## 5. 右 → 左写入与「热重载零跳动」

这是最容易在内网出问题的链路（`RFQ_MVP上线后痛点与迭代梳理.md` §2「左右双状态同步崩溃」的历史修复）。

### 5.1 SSOT 原则与单向写入

`docs/superpowers/plans/2026-12-16-word-source-of-truth-refactor.md` 明确：

> 此前系统同时维护了「右侧应答表单（数据库）」和「左侧 Word 批阅稿（Craft 文件）」两套状态，并叠加了双向同步（`sync-answers` + `read-answers` + `wordAnswersRef`）与繁琐的逐条「保存草稿 → 确认本条」流程，导致用户心智混乱。

**当前红线**：
- 切结论单选、编辑备注输入框时 **只更新右侧本地临时状态，不触发 `syncAnswersToWord()`**；
- 只有用户显式点「写入左侧 Word」才调用一次 `syncAnswers([{anchor, quote, conclusion, remark, indexedWordSource}])`（仅当前条款）；
- `syncedCount === 0` 时不重试、不覆盖，改为复制内容到剪贴板提示手动粘贴；
- 审批快照直接锁定 Craft 批阅稿版本直出，不再回读右侧表单。

### 5.2 `writeToWord()`（`ResponsePage.jsx:263`）

```js
async function writeToWord() {
  if (!active || cardBusyRef.current || writingToWord) { return; }
  const handle = editorHandleRef.current;
  if (!handle?.syncAnswers || !activeFile) { return; }
  const primaryRef = Array.isArray(active.sourceRefs) && active.sourceRefs.length ? active.sourceRefs[0] : null;
  const anchor = primaryRef?.anchor || active.sourceAnchor || '';
  const conclusion = RESPONSE_CONCLUSIONS.includes(form.conclusion) ? form.conclusion : '';
  const remark = singleLineReply(form.draft || '');
  if (!conclusion && !remark) { toast('请先选择结论或填写备注，再写入左侧 Word', 'warning'); return; }
  setWritingToWord(true);
  try {
    const quote = primaryRef?.quote || active.originalText || active.original || active.description || '';
    const meta = await handle.syncAnswers([
      { anchor, quote, conclusion, remark, indexedWordSource: Boolean(primaryRef?.anchor) }
    ]);
    const syncedCount = meta?.syncedCount ?? 0;
    if (syncedCount > 0) { clearDirty(); toast('已写入左侧 Word，可直接在左侧调整格式'); }
    else {
      const text = remark ? `${conclusion}：${remark}` : conclusion;
      try { if (navigator.clipboard?.writeText) { await navigator.clipboard.writeText(text); } }
      catch (cause) { console.error('写入剪贴板失败', cause); }
      toast('未自动定位到填报位置，已复制内容，可直接粘贴到左侧 Word（Ctrl+V）');
    }
  } catch (error) { console.error('写入左侧 Word 失败', error); toast(error?.message || '写入左侧 Word 失败', 'error'); }
  finally { if (aliveRef.current) { setWritingToWord(false); } }
}
```

### 5.3 `runSync()`（`CraftSourcePane.jsx:289`）—— 串行、先保存、再回填、再热重载

```js
useEffect(() => {
  if(!editorHandleRef) { return; }
  async function runSync(answers){
    if(!alive.current || !reference?.id || meta?.fileType!=='docx'
       || !Array.isArray(answers) || !answers.length) { return null; }
    if(syncingRef.current){ syncPending.current = answers; return null; }   // 串行化，后来的覆盖待处理
    syncingRef.current = true;
    try{
      let currentAnswers = answers, lastMeta = null;
      while(currentAnswers && alive.current){
        syncPending.current = null;
        if(dirtyRef.current || pendingSaves.current > 0){
          const ok = await editorHandleRef.current?.saveIfDirty?.();
          if(!ok || !alive.current) { return lastMeta; }        // 先把未保存正文落盘
        }
        const nextMeta = await craftRequest(
          `/documents/${encodeURIComponent(reference.id)}/sync-answers`, reference, {
            method:'POST', headers:{'Content-Type':'application/json'},
            body: JSON.stringify({answers: currentAnswers})
          });
        lastMeta = nextMeta;
        if(!alive.current) { return lastMeta; }
        if(nextMeta && nextMeta.revision !== meta?.revision
           && (nextMeta.syncedCount == null || nextMeta.syncedCount > 0)){
          const binary = await craftRequest(
            `/documents/${encodeURIComponent(reference.id)}/download?kind=review`,
            reference, {binary:true});
          const content = await binary.arrayBuffer();
          if(alive.current){
            saveQueue.current?.syncRevision(nextMeta.revision);
            setMeta(nextMeta);
            captureFreezeFrame();                               // 冻结旧画布，避免闪页首
            if(!editor.current?.reloadBytes(nextMeta.name || meta?.name || reference.name,
                                            content, nextMeta.revision)){
              setFreezing(false); setBytes(content);             // 降级：整块重建
            }
          }
        }
        currentAnswers = syncPending.current;                   // 处理期间攒下来的新请求
      }
      return lastMeta;
    } catch(cause){ console.error('同步应答到左侧 Word 原件失败', cause); setFreezing(false); return null; }
    finally{ syncingRef.current = false; }
  }
  editorHandleRef.current = {
    isDirty: () => dirtyRef.current || pendingSaves.current > 0,
    saveIfDirty: async () => {
      if(!dirtyRef.current && !pendingSaves.current) { return true; }
      if(!canSaveFile || !editor.current) { return false; }
      const settled = new Promise(resolve => {
        const timer = window.setTimeout(() => resolve(!dirtyRef.current && !pendingSaves.current), 10000);
        saveWaiters.current.push(ok => { window.clearTimeout(timer); resolve(ok); });
      });
      await saveFile();
      if(!dirtyRef.current && !pendingSaves.current) { return true; }
      return settled;                                          // 最多等 10s
    },
    syncAnswers: runSync,
  };
  return () => { if(editorHandleRef.current) { editorHandleRef.current = null; } };
}, [editorHandleRef, canSaveFile, reference?.id, reference?.access, meta?.fileType, meta?.revision]);
```

**后端接口**（`CraftDocumentController.java:147`）：

```java
@PostMapping("/documents/{id}/sync-answers")
public ResponseEntity<?> syncAnswers(@PathVariable String id,
      @RequestHeader(value = "X-Craft-Access", required = false) String access,
      @RequestBody(required = false) SyncAnswersRequest body) throws IOException {
    try {
        store.authorize(id, access);
        List<SyncAnswerItem> items = body == null || body.answers() == null ? List.of() : body.answers();
        List<AnnotatedOriginal.Note> notes = items.stream()
            // 单选语义：结论被清空/改为待确认时也要保留这条 note（带锚点），让后端清掉上一次回填的应答；
            // 只丢弃既无锚点又无结论的无效行。
            .filter(item -> item != null && ((item.conclusion() != null && !item.conclusion().isBlank())
                    || (item.anchor() != null && !item.anchor().isBlank())))
            .map(item -> {
                String conclusion = item.conclusion() == null ? "" : item.conclusion().strip();
                String remark = item.remark() == null ? "" : item.remark().strip();
                String text = remark.isEmpty() ? conclusion : conclusion + "：" + remark;
                return new AnnotatedOriginal.Note(
                        item.anchor() == null ? "" : item.anchor(),
                        item.quote() == null ? "" : item.quote(),
                        text, conclusion, remark, item.indexedWordSource());
            }).toList();
        return metadata(service.syncCraftAnswers(id, access, notes));
    } catch (Exception exception) {
        log.error("Request failed in syncAnswers", exception);
        throw exception;
    }
}
```

请求头 `X-Craft-Access` 由 `craftRequest()` 统一注入（`craftClient.js:15`）；响应 `metadata()` 带 `revision` 与 `syncedCount`。

### 5.4 零跳动四件套

| 机制 | 位置 | 作用 |
|---|---|---|
| `captureFreezeFrame()` | `CraftSourcePane.jsx:250` | 把 `iframe` 内 `wordcraft_canvas` 画到覆盖层 `canvas.craft-freeze-overlay`，`is-frozen` 立即不透明；900ms 兜底释放 |
| `releaseFreezeFrame()` | L273 | 等 2 帧 `requestAnimationFrame` 再揭开，确保 WASM 已绘制新文档 |
| `suppressNextConfigureScroll` | `craftEditorBridge.js:20,169` | 热重载后第一次 `configure` 带 `scroll:false`，不把页面拉回条款顶部 |
| `preserveScrollOnNextOpen` | `craftEditorBridge.js:20,236` + WASM `preserve_open_scroll` | `wordcraft:open` 带 `preserveScroll:true`，WASM 按 `scroll_offset/scroll_max` 比例恢复 |

WASM 侧（`wordcraft-classic-comments.patch` L227–259、L874–898、L961–967、L3041–3043）：

```rust
// listen() 收到 open 时记录是否保持滚动
let preserve_scroll = /* open 消息里的 preserveScroll 且是替换文档 */;
preserve_open_scroll.store(preserve_scroll, Ordering::Relaxed);

// canvas.rs：换文档时按滚动比例保存
let max = self.canvas.scroll_max;
let offset = self.canvas.scroll_offset;
self.canvas.restore_scroll_on_show = Some(ratio);   // offset/max

// 新文档首帧 scroll_max 还是 0，用本帧几何测量后再设置 scroll_request
if let Some(ratio) = app.canvas.restore_scroll_on_show.take() {
    app.canvas.scroll_max = max;
    app.canvas.scroll_request = Some(egui::vec2(ratio.x*max.x, ratio.y*max.y));
    app.canvas.scroll_to_caret = false;
}
```

解除冻结的判据（`CraftSourcePane.jsx:282`）：

```js
useEffect(() => {
  const currentDoc = editorState.documentOutline?.document || '';
  if(freezing && currentDoc && currentDoc !== freezePrevDoc.current
     && editorState.ready
     && editorState.geometry?.status === 'matched'
     && editorState.geometry?.selectedId === selectedAnchor?.requirementId){
    releaseFreezeFrame();
  }
}, [freezing, editorState.documentOutline?.document, editorState.ready,
    editorState.geometry?.status, editorState.geometry?.selectedId,
    editorState.geometry?.ranges, selectedAnchor?.requirementId]);
```

> 内网若只合了 `flat/12` 没合 `flat/08` 的 WASM 补丁，`preserveScroll` 无人消费，现象是「每次写入左侧 Word 后页面跳回顶部 / 跳到底部」——这正是 `RFQ_MVP上线后痛点与迭代梳理.md` §P5 记录的 `9be843a` / `bf69b65` 修复点。

---

## 6. WordCraft WASM 内核实现索引（`wordcraft-classic-comments.patch`）

| 行号（补丁内） | 内容 | 联动作用 |
|---|---|---|
| L133–134 / L227–259 | `listen(inbox, preserve_open_scroll, ctx)`、`wordcraft:open` 的 `preserveScroll` | 零跳动 |
| L447–500 | `host_source_matches(anchor, quote)`、`host_anchor_range(anchor)` | 结构锚点定位（详见定位手册） |
| L636–638 | `host_target_matches` 的锚点优先分支 | 高亮整段/整格/整行 |
| L874–898 | 打开/替换文档时保存滚动比例 `restore_scroll_on_show` | 零跳动 |
| L911–967 | `canvas.rs`：`scroll_max` 可见、`restore_scroll_on_show`、`scroll_request` | 零跳动 |
| L1438 | `project.located_range: Option<(Pos,Pos)>` | 当前条款高亮区间 |
| L1523–1580 | `sync_host_project()`：文档变更清状态、重算 `p.matches`、下发 `set_host_review_access` | configure 前置 |
| L1593–1647 | `configure_host_project()`：校验 targets/associations、`externalOutline`/`externalTools`、`scroll` 判定 | 链路 ① |
| L1649–1660 | `host_target_matches()`：sourceRefs → `host_anchor_range` → `host_source_matches`；无 refs → `host_quote_matches` | 链路 ① |
| L1663–1700 | `locate_host_clause_source()`：`table_field_matches` 兜底、`matched/missing/ambiguous/unsupported`、滚动开关 | 链路 ① |
| L1702–1725 | `host_source_state()`：由真实选区反查唯一 `selectedId` | 链路 ② |
| L1791 | `host_source_matches` 在批注匹配中的复用 | 链路 ⑤ |
| L2194–2319 | `host_review_action()`：完整命令分发 | 全部 |
| L2319–2410 | `host_review_snapshot()`：`source`/`notes`/`pages`/`sourceRanges`/`clip`/`selection`/`headingOutline` | 全部 |
| L1910–1993 | 测试：`sourceRanges` 坐标、`configure`/`locate` 四状态、`scroll:false` 不滚屏 | 验收 |
| L1997 / L2120–2140 | 测试：同表行字段兜底、部分 quote 高亮整段 | 验收 |
| L3037–3043 | `preserve_open_scroll` 字段说明 | 零跳动 |

`original-comments.js`（`packages/craft-editors/site/`）侧：

| 行号 | 内容 |
|---|---|
| L10 | `createOriginalComments({frame, namespace, summaryOnly, externalSummaries, beforeCommand, onSelect, ...})` |
| L26–35 | `request(action, params)`：`postMessage({type: namespace+':review', payload: JSON.stringify({document, request, action, params})}, location.origin)`，`pending` Map + 10s 超时 |
| L38–80 | `receive('reviewResult'/'reviewState')`：`applied` 单调、`active` 跟随原生页点击、`renderNotes()` |
| L155–160 | 绘制原生批注高亮 `[data-native-highlights]`（`mix-blend-mode:multiply`，见 `original-comments.css:11`） |
| L162–174 | `select()` / `navigate()`：点卡片 → `select` 命令 + `reveal` 滚动 |

---

## 7. 内网版本差异矩阵（左右联动问题首要排查对象）

### 7.1 分支与联动能力对照

| 分支 | 文件数 | 改动量 | 对左右联动的作用 | 缺了会怎样 |
|---|---|---|---|---|
| `flat/03-locator-frontend` | 20 | +706 / -78 | 前端联动 UI 主体：`CraftSourcePane`(+119)、`ResponsePage`(+177)、`wordSelectionClauses.js`(新增)、`craft-source.css`、`craftAdviceGeometry` | 无划选气泡/批量、无位置提示、无目录/卡片联动入口 |
| `flat/08-wordcraft-wasm` | 8 | +375 / -112（含 92.5MB wasm） | WASM 内核 + `original-comments.js` + `wordcraft-classic.js` + `build.json` + `classic.html` | **通道残缺**：`configure`/`locate`/`sourceRanges`/`selection`/`preserveScroll` 能力不全，联动退化为引文文本匹配或完全不通 |
| `flat/11-truth-source-api` | 10 | +885 / -70 | `CraftDocumentController` 新增 `/sync-answers`、`OfficeDocumentService`/`OfficeFileStore` 版本能力、审批冻结 | 点「写入左侧 Word」404 或版本错乱 |
| `flat/12-truth-source-frontend` | 33 | +624 / -503 | `ResponsePage`(+287/-…)、`CraftSourcePane`(+195)、`SelectionExtractionDialog`、`writeToWord` 单向写入 | **必须与 11 成对合**，否则审批导出卡死；双写旧逻辑残留会覆盖左侧手改内容 |
| `flat/06-source-node-grid` | — | — | 后端 `SourceNodeIndex` / `source_refs_json` | 无结构锚点，`host_anchor_range` 无用武之地（定位手册详述） |
| `flat/02-word-parse` | — | — | 复杂 Word 解析 | 与 06 有重叠，**不要重复合**（06 自带升级版解析文件） |

`flat/03` 文件清单（合并追踪清单 §降级项也引用）：

```
apps/web/src/App.jsx                              |  53 +-
apps/web/src/HistoryOriginalPreview.test.js       |  74 +
apps/web/src/antd-ui.css                          |   1 +
apps/web/src/components/CraftSourcePane.jsx       | 119 +-
apps/web/src/components/HistoryOriginalPreview.jsx|  66 +-
apps/web/src/components/ProjectWorkspace.jsx      |   6 +-
apps/web/src/components/RequirementMatchPanel.jsx |  69 +-
apps/web/src/components/RequirementOutline.jsx    |  24 +-
apps/web/src/components/SourceDocumentPane.jsx    |   2 +-
apps/web/src/components/craft-source.css          |  14 +-
apps/web/src/craftAdviceGeometry.js               |   2 +
apps/web/src/craftEditorBridge.js                 |   3 +-
apps/web/src/pages/ManagementPages.jsx            |   6 +-
apps/web/src/pages/ResponsePage.jsx               | 177 +-
apps/web/src/pages/history-knowledge.css          |   5 +
apps/web/src/pages/response-page.css              |   3 +-
apps/web/src/pages/rfq-detail.css                 |  13 +
apps/web/src/requirementMatchPanel.test.js        |  58 +
apps/web/src/wordSelectionClauses.js              |  50 +   ← 新增（划选匹配）
apps/web/src/wordSelectionClauses.test.js         |  39 +   ← 新增
```

`flat/08` 文件清单：

```
packages/craft-editors/build_wordcraft.py                          |   8 +
packages/craft-editors/site/classic.html                          |   2 +-
packages/craft-editors/site/original-comments.js                   |   9 +-
packages/craft-editors/site/wordcraft-classic/build.json           |  32 +-
packages/craft-editors/site/wordcraft-classic/index.html           |   8 +
packages/craft-editors/site/wordcraft-classic/wordcraft-classic.js | 122 +-
.../wordcraft-classic/wordcraft-classic_bg.wasm                    | Bin 97052802 -> 97016551
packages/craft-editors/wordcraft-classic-comments.patch             | 306 +-
```

### 7.2 降级项与症状速查（来自 `合并追踪清单.md`）

> `flat/03` 的降级项（不崩，但功能打折）：双锚点精确命中需要 `08` 的 `original-comments.js` 补丁 → 退化为按引文文本匹配。

| 症状 | 最可能缺失 | 说明 |
|---|---|---|
| 一直「正在连接原文定位…」 | `08` 未合 / wasm 未部署 | `reviewState` 根本没到，或 `engine:` 前缀不匹配 |
| 有高亮但不滚屏、不切卡片 | `08` 旧版 wasm | `configure`/`locate` 命令字不存在，`unsupported comment action` |
| 高亮位置偏、只高亮半句 | `08` 旧版 + `06` 未合 | 无 `host_anchor_range`，退回 `host_quote_matches` |
| 划选没气泡 | `03` 未合 | `wordSelectionClauses.js` / `hasSelectionOverlayActions` 不存在 |
| 划选气泡点了没反应 | `08` 旧版 | `selection` 命令不支持，或 `clip` 缺失导致 `clampFloatingBox` 返回 null |
| 写入后页面回顶/跳底 | `08` 未合或 wasm 哈希不符 | `preserveScroll`/`restore_scroll_on_show` 缺失 |
| 「写入左侧 Word」404 | `11` 未合 | `CraftDocumentController` 无 `/sync-answers` |
| 右侧改结论自动覆盖左侧手改 | `12` 未合（旧双写逻辑） | 违反 SSOT，必须合 `12` 删掉 `syncAnswersToWord` 自动调用 |
| 审批导出卡死 | 只合 `12` 没合 `11` | 合并追踪清单标红项 |
| 左右卡片来回跳 | 有人改了 `applied` / `editorSelectedClause` 判据 | 见 §2.3 防环关键 |

### 7.3 合入红线（内网操作）

```
# 1. 不要 git pull（内网 master 与外网分叉，pull 会引入冲突或覆盖）
# 2. 不要 merge pr/* 堆叠分支（pr/03 树里带着 01、02 的 23 个后端文件）
# 3. 不要按顺序合满 12 条平开分支（4 个高频文件从 06 起产生 6 步冲突）
# 4. 最小合入集合：08 + 03 + 11 + 12（+ 06 若要结构锚点；+ V22 迁移）
# 5. 11 与 12 必须成对
# 6. 02 与 06 不要重复合

# 不便 fetch 分支时改用补丁（merge-kit/ 共 12 个单提交补丁，08 占 13.8MB）
git am merge-kit/08-wordcraft-wasm.patch
git am merge-kit/03-locator-frontend.patch
git am merge-kit/11-truth-source-api.patch
git am merge-kit/12-truth-source-frontend.patch
```

### 7.4 前端资源部署链（联动失效最常见）

```
packages/craft-editors/site/wordcraft-classic/*  （编译产物 + build.json）
   ↓ apps/web/scripts/prepare-craft-editors.mjs → prepareCraftEditor()
   ↓ 校验 patchSha256 == sha256(wordcraft-classic-comments.patch)（兼容 CRLF）
   ↓ 逐个校验 manifest.files 的 sha256
   ↓ 复制到 apps/web/.generated-public/craft-editors/wordcraft-classic/
   ↓ vite build → deploy/frontend-dist/craft-editors/wordcraft-classic/
   ↓ iframe src = BASE_URL + 'craft-editors/wordcraft-classic/index.html?host=parent&comments=classic&readonly=1&body=0&tools=host&author=...'
```

`build.json` 当前值（**内网比对基准**）：

```json
{
  "editor": "wordcraft",
  "version": "0.18.1",
  "patchSha256": "b7497aef44b39ad58b252fd582c16d0860617f8b31ec24c80bb0e6c5dc8b0aaf",
  "files": {
    "index.html": "7abaaa9a4223156b7ab562b6cbfac8da0449e31cc96ac43a9acdbd635baabca6",
    "wordcraft-classic.js": "beb9ef03adb9d32265d58f0696d28812fe01f90b0a69e4288ca9aaae4e1adeab",
    "wordcraft-classic_bg.wasm": "9f94518266156f6e024d62379ac5ddb2f33693de18aa7fdf0103fa133253f613",
    ...
  }
}
```

`prepareCraftEditor()` 的失败信息是很好的排查锚点：

```js
if(![digest(patchBytes), digest(patchBytes.toString('utf8').replace(/\r\n/g,'\n'))]
     .includes(manifest.patchSha256)) {
  throw new Error(`${editor} 编辑器补丁已更新，请运行 npm run craft:build。`);
}
for(const [name, hash] of files)
  if(digest(await readFile(path.join(source,name))) !== hash) {
    throw new Error(`${editor} 编译文件校验失败，请重新构建。`);
  }
```

> `npm run craft:build` 需要 Rust 1.95 与 wasm-bindgen 0.2.129（见 `prepare-craft-editors.mjs` 报错文案）。内网若无 Rust 环境，**必须整包复制外网已编译的 `site/wordcraft-classic/` 目录**，不要只合 `.patch` 文件——`.patch` 是 Rust 源码补丁，不重编 wasm 就不会生效。

### 7.5 后端接口与配置开关

| 项 | 值 / 位置 |
|---|---|
| 控制器 | `CraftDocumentController.java:37` → `@RequestMapping("/api/craft")` |
| 上传 | `POST /api/craft/documents`（`uploadCraftFile`） |
| 读取批阅副本 | `GET /api/craft/documents/{id}/download?kind=review`（`binary:true`） |
| 保存批阅稿 | `PUT /api/craft/documents/{id}/review` + `If-Match: "<revision>"` |
| 应答回填 | `POST /api/craft/documents/{id}/sync-answers`（`flat/11`） |
| 权限头 | `X-Craft-Access`（`craftClient.js:15`） |
| 文档关联 | `localStorage['fep-rfq-craft-source:' + craftSourceKey(source)]` |
| 未保存标记 | `window.__rfqOfficeUnsaved = {key, sourceKey, dirty}` |
| 导航守卫 | `window.__rfqRequestNavigation`（`App.jsx:126/143/147`） |
| 分栏比例 | `localStorage['rfq.workbench.share:' + JSON.stringify([actorId,projectId,layout])]` |

---

## 8. 排查手册（分层法）

按 **接口/服务 → 前端 DevTools 消息通道 → React 状态 → WASM 资源 → 会话/文档结构** 五层走，每层给出可复制的命令与判据。先做第 1 层，5 分钟能排除一半问题。

### 8.1 症状 → 原因速查表

| 症状 | 首选排查层 | 关键判据 |
|---|---|---|
| 左侧一直「正在打开原文件…」 | 1、4 | `GET /api/craft/documents/{id}/download?kind=review` 是否 200；iframe `index.html` 是否 404 |
| 一直「正在连接原文定位…」 | 2、3、4 | 有无 `wordcraft:reviewState` 消息；`editorState.ready`；`sessionKey` |
| 右侧切条款左侧不动 | 2、3 | 有无 `wordcraft:review` 且 `action=configure`/`locate`；`requestedSelection` |
| 左侧点原文右侧不切 | 2、3 | `reviewState.source.selectedId` 是否变；`applied` 是否相等；`onSelectAnchor` 是否被守卫拒绝 |
| 高亮不显示 / 连线歪 | 3、4 | `geometry.ranges` 是否非空；`clip` / `frame` / `stage` 的 `getBoundingClientRect` |
| 高亮遮住文字 | 3 | `fill="#ffe9a0" fillOpacity=".28"` + `mixBlendMode:'multiply'`（`f904112`） |
| 划选没气泡 | 2、3、4 | `hasTextSelection` / `selectionRect` / `clip`；`selection` 命令返回 |
| 点目录不跳 | 2、4 | `headingOutline.revision === session.rev()` |
| 写入后跳顶/跳底 | 4 | `build.json` wasm 哈希；`preserveScroll` 是否在 open 消息里 |
| 写入左侧 Word 报 404 | 1 | `CraftDocumentController` 是否有 `/sync-answers` |
| 卡片来回跳 / 无限滚屏 | 3 | `applied` 单调、`configuration` 签名去重、`editorSelectedClause` 判据 |
| 换文件后联动串到旧文件 | 3、5 | `boundToken` / `ignoringToken` / `SourceDocumentPane` 的 `key` |

### 8.2 第 1 层：接口与服务（先做）

```bash
# 1) 后端是否有联动写入接口（flat/11）
grep -n "sync-answers" apps/api/src/main/java/com/naura/rfq/controller/CraftDocumentController.java
# 无输出 → 11 未合

# 2) 文档元数据（替换真实 id 与 access）
curl -s -H "X-Craft-Access: $ACCESS" "http://<内网>/api/craft/documents/$ID" | jq .
# 期望 code=0，data.projectId/fileId/sourceVersion 与页面 source tuple 一致

# 3) 批阅副本能否下载
curl -s -o /tmp/review.docx -w "%{http_code} %{size_download}\n" \
  -H "X-Craft-Access: $ACCESS" \
  "http://<内网>/api/craft/documents/$ID/download?kind=review"

# 4) sync-answers 手工打一发（验证后端回填与 syncedCount）
curl -s -X POST -H "Content-Type: application/json" -H "X-Craft-Access: $ACCESS" \
  -d '{"answers":[{"anchor":"body/3","quote":"示例条款","conclusion":"Comply","remark":"测试","indexedWordSource":true}]}' \
  "http://<内网>/api/craft/documents/$ID/sync-answers" | jq .
# 期望 data.revision 递增、data.syncedCount >= 0

# 5) 静态资源是否随构建部署
curl -s -o /dev/null -w "index:%{http_code}\n" "http://<内网>/craft-editors/wordcraft-classic/index.html"
curl -s -o /dev/null -w "wasm:%{http_code} %{size_download}\n" "http://<内网>/craft-editors/wordcraft-classic/wordcraft-classic_bg.wasm"
curl -s "http://<内网>/craft-editors/wordcraft-classic/build.json" | jq '{version,patchSha256}'
```

**判据**：`/api/craft` 前缀必须被反代转发到后端（不是静态目录）；`index.html` 与 `wasm` 都必须 200 且 `wasm` 约 97MB；`build.json` 的 `version` / `patchSha256` 与 §7.4 基准一致。

### 8.3 第 2 层：前端 DevTools 消息通道（最有效）

在 Console 里插一个监听，然后切一次右侧条款：

```js
// 粘贴到 Console，观察 wordcraft:review / reviewResult / reviewState
(() => {
  const orig = window.addEventListener;
  window.addEventListener('message', e => {
    const t = e.data?.type;
    if (typeof t !== 'string' || !/craft:/.test(t)) return;
    let p = e.data.payload;
    try { p = typeof p === 'string' ? JSON.parse(p) : p; } catch {}
    if (t.endsWith(':reviewState')) {
      console.log('%c[reviewState]', 'color:#07f', {
        document: p?.document, applied: p?.applied,
        source: p?.source, ranges: p?.sourceRanges?.length,
        clip: p?.clip, hasTextSelection: p?.hasTextSelection,
        notes: p?.notes?.length, headingRevision: p?.headingOutline?.revision
      });
    } else if (t.endsWith(':review')) {
      console.log('%c[review →]', 'color:#f80', p?.action, p?.request,
        p?.action === 'configure'
          ? {selectedId: p?.params?.selectedId, scroll: p?.params?.scroll,
             targets: p?.params?.targets?.length,
             first: p?.params?.targets?.[0]}
          : p?.params);
    } else if (t.endsWith(':reviewResult')) {
      console.log('%c[reviewResult]', 'color:#0a0', p);
    } else console.log('['+t+']', e.data);
  });
})();
```

**正常联动一次应看到**：

```
[review →] configure  N  {selectedId:'R-xxx', scroll:true, targets: 37, first:{id:'R-xxx', quote:'...', sourceRefs:[...], page:null, editable:true}}
[reviewResult] {request:N, ok:true, result:{id:'R-xxx', status:'matched'}}
[reviewState] {document:'...', applied:N, source:{selectedId:'R-xxx',status:'matched'}, ranges:2, clip:{...}, ...}
```

**异常对照**：

| 观察 | 结论 |
|---|---|
| 只有 `wordcraft:ready` / `wordcraft:failed` | iframe 启动了但没打开文档，或 `origin` 不匹配消息被丢 |
| 完全没有 `wordcraft:review` | 前端没走到 `pump()`；查 `editorState.ready`、`snapshot`、`boundToken` |
| 有 `review` 无 `reviewResult` | WASM 不支持该命令字或 `document` 不匹配（`the document has changed`）；查 `build.json` 哈希 |
| `reviewResult` 里 `ok:false, error:'unknown clause'` | `configure` 没先发，或 `selectedId` 不在 `targets`；查 `officeClauseTargets` 的 source tuple |
| `reviewResult` 里 `error:'unsupported comment action'` | **08 未合 / wasm 旧版** |
| `reviewState` 无 `sourceRanges` 字段 | 同上，或 `status !== 'matched'` |
| `configure` 每帧都发（request 号暴涨） | `configuration` 签名不稳定，查 `configurationFor()` 里是否有每次渲染新对象 |
| `scroll` 一直 `true` 且 `selectedId` 不变 | 有人删了 `p.selected.as_deref() != Some(id)` 判定，页面反复回顶 |

再补一个「React 侧状态」检查：

```js
// 在 Console 里查未保存标记与分栏比例
window.__rfqOfficeUnsaved           // {key, sourceKey, dirty}
Object.keys(localStorage).filter(k => k.startsWith('rfq.workbench.share:'))
Object.keys(localStorage).filter(k => k.startsWith('fep-rfq-craft-source:'))
```

### 8.4 第 3 层：React 状态与去重逻辑

在 `craftEditorBridge.js` 的 `pump()` / `receive()` / `state()` 里临时打点（内网可用源码映射或临时 console）：

```js
// pump 入口
console.log('[pump]', {alive, busy, applied: snapshot?.applied, minimumApplied,
  selectedId: getContext().selectedAnchor?.requirementId,
  needsConfiguration: configuration !== JSON.stringify(configurationFor(getContext())),
  requestedSelection});
// receive 里
console.log('[receive]', {kind, origin: event.origin, same: event.source === frame.contentWindow,
  document: payload?.document, boundToken, applied: payload?.applied,
  editorSelectedClause, source: payload?.source});
// state 里
console.log('[state]', {ready: Boolean(boundToken), geometry: value.geometry,
  hasTextSelection: value.hasTextSelection, sessionKey: ...});
```

**逐项判据**：

| 变量 | 期望 | 异常含义 |
|---|---|---|
| `alive` | true | 组件已卸载仍在收消息 |
| `busy` | 短暂 true | 长期 true = 某个 `command` 永不 resolve（10s 超时未生效） |
| `snapshot.applied >= minimumApplied` | true | 否则 `pump` 直接 return，联动停摆 |
| `configuration` | 稳定字符串 | 每次渲染都变 → 死循环下发 |
| `requestedSelection === selectedAnchor.requirementId` | 稳定后相等 | 不等 → `locate` 反复发 |
| `sessionKey === JSON.stringify([reference.id, frameEpoch])` | true | 旧 iframe 会话，`canLocate` 为 false |
| `editorSelectedClause` | 仅用户点原文那一帧为 true | 命令帧也 true → `applied` 语义被改，会来回跳 |

### 8.5 第 4 层：WASM / 静态资源哈希

```bash
# 1) 部署产物里的内核版本与哈希
sha256sum deploy/frontend-dist/craft-editors/wordcraft-classic/wordcraft-classic_bg.wasm
sha256sum deploy/frontend-dist/craft-editors/wordcraft-classic/wordcraft-classic.js
sha256sum packages/craft-editors/site/wordcraft-classic/wordcraft-classic_bg.wasm
# 三者应与 build.json 的 files 对应项一致：
#   wasm = 9f94518266156f6e024d62379ac5ddb2f33693de18aa7fdf0103fa133253f613
#   js   = beb9ef03adb9d32265d58f0696d28812fe01f90b0a69e4288ca9aaae4e1adeab

# 2) 补丁与清单一致性（prepare 脚本的校验逻辑）
sha256sum packages/craft-editors/wordcraft-classic-comments.patch
# 应为 b7497aef44b39ad58b252fd582c16d0860617f8b31ec24c80bb0e6c5dc8b0aaf
# 若 Windows CRLF 导致不同，用 tr -d '\r' 后再算（脚本已兼容）

# 3) 前端产物是否含联动文案/命令字
for s in "configure" "locate" "sourceRanges" "已定位当前条款" "原文与卡片联动" "设为条款" "preserveScroll"; do
  printf "%s: " "$s"; grep -o "$s" deploy/frontend-dist/assets/index-*.js | wc -l
done

# 4) 重新准备 + 构建（内网按实际路径）
cd apps/web && npm run craft:prepare     # 或 node scripts/prepare-craft-editors.mjs
npm run build
# 把 dist 同步到 deploy/frontend-dist，确认 wasm 哈希一致
```

**关键提醒**：`.patch` 文件是 Rust 源码补丁；只合 `.patch` 不重编 wasm，`host_review_action` 里新增的命令字不会出现在已部署的 `wordcraft-classic_bg.wasm` 中。内网无 Rust 1.95 环境时，直接整包替换 `packages/craft-editors/site/wordcraft-classic/` 下所有编译产物。

### 8.6 第 5 层：会话 token 与文档结构漂移

```bash
# 前端 /blocks 接口（sourceBlocks 用于 craftClauseTargets 的表格口径）
curl -s "http://<内网>/api/documents/<backendDocumentId>/blocks" | jq 'length, .[0]'
```

检查项：

1. `boundToken`（`reviewState.document`）与 `configurationFor` 下发的 `document` 一致；换文档时 `sync_host_project()` 会清空 `targets/matches/selected/located_range` 并把 `status` 置 `unsupported`；
2. `ignoringToken` 只在 `reloadBytes()` 期间短暂非空，若长期非空说明热重载没完成（旧文档消息一直被忽略）；
3. `headingOutline.revision === session.rev()`，否则 `heading` 命令直接返回 `the document headings have changed`；
4. `source tuple` 三方一致：右侧 `activeSourceAnchor` 的 `(projectId,fileId,sourceVersion)`、左侧 `craftSourceKey(source)`、`/api/craft/documents/{id}` 返回的 `projectId/fileId/sourceVersion`；
5. 若批阅稿被外部改过（合并单元格、修订、自动编号），`anchorQuote` 口径会漂移 → 先回到定位手册 §7.6 的「文档结构漂移」排查，再回来看联动。

### 8.7 最小复现与自动化验证

```bash
# 前端单测（联动相关）
node --test apps/web/src/craftEditorBridge.test.js \
            apps/web/src/craftSourcePane.test.js \
            apps/web/src/craftAdviceGeometry.test.js \
            apps/web/src/craftCommentSync.test.js \
            apps/web/src/wordSelectionClauses.test.js \
            apps/web/src/craftClauseTargets.test.js \
            apps/web/src/officeClauseLink.test.js \
            apps/web/src/documentAnchors.test.js \
            apps/web/src/craftClient.test.js

# 或走 package.json 的 test 脚本（见根目录 / apps/web 的 scripts）
npm test

# 编辑器内核测试（Rust，内网有工具链时）
# 覆盖：project_word_source_ranges_follow_native_page_coordinates_and_hide_ambiguous_quotes
#       project_word_locate_unique_ambiguous_missing_and_native_selection
#       project_word_configure_scroll_false_locates_highlight_without_scrolling_the_page
#       project_word_locate_falls_back_to_fields_in_the_same_table_row

# 后端单测（内网 CI）
# CraftDocumentController 相关 / OfficeDocumentService / ApprovedDocumentExportFrozenTest
```

`craftEditorBridge.test.js` 的 `'project editor coordinates native and collaboration comments within one source session'` 是最接近端到端的用例：它模拟 `reviewState` 与命令应答，验证 `configure`/`locate`/批注合并的协同，内网改桥接层后优先跑它。

---

## 9. 代码怎么写（落地指南）

### 9.1 场景 A：内网 WASM 是旧版（最常见，完整合 08）

```bash
# 方式 1：能 fetch 分支
git merge flat/08-wordcraft-wasm

# 方式 2：离线补丁（注意补丁只含源码+产物元数据，产物目录要一并带上）
git am merge-kit/08-wordcraft-wasm.patch
# 然后确保以下 6 个文件与外网一致（尤其 97MB 的 wasm 与 build.json）：
#   packages/craft-editors/site/classic.html
#   packages/craft-editors/site/original-comments.js
#   packages/craft-editors/site/wordcraft-classic/build.json
#   packages/craft-editors/site/wordcraft-classic/index.html
#   packages/craft-editors/site/wordcraft-classic/wordcraft-classic.js
#   packages/craft-editors/site/wordcraft-classic/wordcraft-classic_bg.wasm
#   packages/craft-editors/build_wordcraft.py

cd apps/web && npm run craft:prepare && npm run build
# 用 §8.5 的哈希命令验收，再重启/刷新静态服务
```

`08` 中 `original-comments.js` 的 9 行改动是「双锚点精确命中」的关键，合并追踪清单把它列为 `flat/03` 的降级依赖；`classic.html` 2 行、`index.html` 8 行是 `host=parent` 宿主模式的挂载点，缺了 iframe 起不来。

### 9.2 场景 B：内网前端是旧版（最小 4 处补丁思路）

若内网已有自己的前端改动，不适合整支合 `03`，按链路补齐 4 个能力点：

```js
// ① selectedAnchor 刷新驱动（CraftSourcePane.jsx）
useEffect(() => { editor.current?.refresh(); },
  [allComments, rows, sourceBlocks, blockScope,
   selectedAnchor?.requirementId, activeCommentId, canEditRow, effectiveEditBody]);

// ② 配置下发 + 单条定位（craftEditorBridge.js pump）
if(needsConfiguration){
  const params = {...config, selectedId};
  if(suppressNextConfigureScroll){ params.scroll = false; suppressNextConfigureScroll = false; }
  await command('configure', params);
  configuration = key; failedConfiguration = '';
} else if(selectedId && snapshot.source?.selectedId !== selectedId){
  await command('locate', {id: selectedId});
}

// ③ 反向选中（craftEditorBridge.js receive）
const editorSelectedClause = previous && payload.applied === previous.applied
  && (payload.applied||0) >= minimumApplied
  && payload.source?.selectedId !== previous.source?.selectedId;
if(configuration && editorSelectedClause && payload.source?.status === 'matched'
   && payload.source.selectedId !== getContext().selectedAnchor?.requirementId){
  const row = getContext().rows.find(row => row.id === payload.source.selectedId);
  if(row && onSelectAnchor(makeSourceAnchor(row)) === false) {
    void command('locate', {id: getContext().selectedAnchor?.requirementId}).catch(...);
  }
}

// ④ 右侧焦点入口（ResponsePage.jsx）
function focusSource(anchor, {quote, commentId, editComment=false} = {}) {
  const row = requirements.find(r => r.id === anchor.requirementId);
  if(!row) { return; }
  return guardedDetail(() => {
    revealCard(row); setNativeDiscussion(null);
    if(row.id !== active?.id) { hydrate(row); }
    setDetailTab(quote || commentId ? 'activity' : 'response');
    setActiveCommentId(commentId || null);
    navigate('response', row.id, {fileId: anchor.fileId, sourceVersion: anchor.sourceVersion});
  }, row);
}
```

再补 `wordSelectionClauses.js`（50 行，§4.2 已给完整实现）与 `craft-source.css` 的 14 行（气泡、位置提示、连线、冻结层），划选链路才完整。

### 9.3 场景 C：补 `11` + `12` 的写入链路

后端最小新增（`CraftDocumentController.java`）：

```java
@PostMapping("/documents/{id}/sync-answers")
public ResponseEntity<?> syncAnswers(@PathVariable String id,
        @RequestHeader(value = "X-Craft-Access", required = false) String access,
        @RequestBody(required = false) SyncAnswersRequest body) throws IOException {
    store.authorize(id, access);
    List<SyncAnswerItem> items = body == null || body.answers() == null ? List.of() : body.answers();
    List<AnnotatedOriginal.Note> notes = items.stream()
        .filter(item -> item != null && ((item.conclusion()!=null && !item.conclusion().isBlank())
                                     || (item.anchor()!=null && !item.anchor().isBlank())))
        .map(item -> new AnnotatedOriginal.Note(
                item.anchor()==null?"":item.anchor(),
                item.quote()==null?"":item.quote(),
                item.remark()==null||item.remark().isBlank()
                  ? (item.conclusion()==null?"":item.conclusion().strip())
                  : item.conclusion().strip()+"："+item.remark().strip(),
                item.conclusion(), item.remark(), item.indexedWordSource()))
        .toList();
    return metadata(service.syncCraftAnswers(id, access, notes));
}
```

配套 `SyncAnswersRequest` / `SyncAnswerItem` 记录类（含 `anchor/quote/conclusion/remark/indexedWordSource`），以及 `OfficeDocumentService.syncCraftAnswers` 与 `OfficeFileStore` 的 revision 能力。**必须与 `12` 同时合**。

前端最小新增（`ResponsePage.jsx` 的 `writeToWord` + `CraftSourcePane.jsx` 的 `editorHandleRef`，§5.2 / §5.3 已给完整实现），并**删除**旧的自动同步调用：

```diff
-  conclusion={form.conclusion} onConclusionChange={value => { edit('conclusion', value); syncAnswersToWord(active.id, { conclusion: value, draft: form.draft }); }}
+  conclusion={form.conclusion} onConclusionChange={value => edit('conclusion', value)}
-  syncAnswersToWord(active.id, patch);
```

### 9.4 场景 D：WASM 命令字扩展（自己加一条联动命令）

在 `host_review_action` 的 `match action` 里加分支，例如「跳到下一处高亮」：

```rust
"nextSource" => {
    let p = &mut self.comment_drafts.project;
    let Some(current) = p.selected.clone() else { return Err("no clause selected".into()) };
    let idx = p.targets.iter().position(|t| t.get("id").and_then(Value::as_str) == Some(current.as_str()))
        .ok_or("unknown clause")?;
    let next = p.targets.get(idx + 1).and_then(|t| t.get("id")).and_then(Value::as_str)
        .ok_or("no next clause")?.to_string();
    self.locate_host_clause_source(&next, 0, true)
}
```

前端加对应封装：

```js
// craftEditorBridge.js api
nextSource:()=>command('nextSource',{}),
```

注意 `wordcraft-classic-comments.patch` 改了之后，必须重跑 `npm run craft:build` 更新 `patchSha256` 与所有产物哈希，否则 `prepareCraftEditor` 会直接抛「编辑器补丁已更新，请运行 npm run craft:build」。

### 9.5 场景 E：从 0 写一个最小联动桥（参考实现）

若内网要自研或重构，下面是 60 行的最小可用骨架，保留全部防环与去重要点：

```js
export function createMinimalLink({frame, engine, getRows, getSelectedId, onSelectRow}) {
  let snapshot = null, configuration = '', requestedSelection, appliedFloor = 0, busy = false;
  const pending = new Map(); let requestId = 0;

  const command = (action, params={}) => new Promise((resolve, reject) => {
    if(!snapshot) { reject(new Error('编辑器还未就绪')); return; }
    const request = ++requestId;
    appliedFloor = Math.max(appliedFloor, request);
    frame.contentWindow.postMessage({
      type: engine + ':review',
      payload: JSON.stringify({document: snapshot.document, request, action, params})
    }, location.origin);
    const timer = setTimeout(() => { pending.delete(request); reject(new Error('命令超时')); }, 10000);
    pending.set(request, {resolve, reject, timer});
  });

  const targetsFor = rows => rows.map(row => ({
    id: row.id, quote: row.sourceRefs?.[0]?.quote ?? row.sourceOriginal ?? row.original ?? '',
    editable: false
  }));

  async function pump() {
    if(busy || !snapshot || (snapshot.applied||0) < appliedFloor) { return; }
    busy = true;
    try {
      const selectedId = getSelectedId();
      const config = {targets: targetsFor(getRows()), selectedId};
      const key = JSON.stringify(config);
      if(configuration !== key) { await command('configure', config); configuration = key; }
      else if(selectedId && snapshot.source?.selectedId !== selectedId) {
        await command('locate', {id: selectedId});
      }
      requestedSelection = selectedId;
    } finally { busy = false; }
  }

  function receive(event) {
    if(event.origin !== location.origin || event.source !== frame.contentWindow) { return; }
    const type = event.data?.type;
    if(typeof type !== 'string' || !type.startsWith(engine+':')) { return; }
    const kind = type.slice(engine.length+1);
    let payload;
    try { payload = typeof event.data.payload === 'string'
                    ? JSON.parse(event.data.payload) : event.data.payload; } catch { return; }
    if(kind === 'reviewResult') {
      const item = pending.get(payload.request);
      if(!item) { return; }
      clearTimeout(item.timer); pending.delete(payload.request);
      payload.ok ? item.resolve(payload.result) : item.reject(new Error(payload.error));
      return;
    }
    if(kind !== 'reviewState' || !Array.isArray(payload?.notes)) { return; }
    const previous = snapshot;
    if(snapshot && (payload.applied||0) < (snapshot.applied||0)) { return; }
    snapshot = payload;
    // 只有「同一 applied 内的 selectedId 变化」才算用户在左侧点了原文
    const userSelected = previous && payload.applied === previous.applied
      && (payload.applied||0) >= appliedFloor
      && payload.source?.status === 'matched'
      && payload.source?.selectedId !== previous.source?.selectedId;
    if(userSelected && payload.source.selectedId !== getSelectedId()) {
      if(onSelectRow(payload.source.selectedId) === false) {
        void command('locate', {id: getSelectedId()}).catch(()=>{});
      }
    }
    void pump();
  }
  window.addEventListener('message', receive);
  return {pump, destroy:()=>window.removeEventListener('message', receive)};
}
```

> 真实实现还必须补：`sessionKey`/`boundToken`/`ignoringToken` 会话隔离、`fallbackQuoteCandidates` 降级、`associations` 批注关联、`scroll:false` 热重载、`sourceRanges → SVG` 绘制。上面骨架只用于验证「命令通道 + 防环」是否成立。

### 9.6 常见修复代码片段

**（1）`configure` 带 `scroll:false`，避免热重载后回顶**

```js
// craftEditorBridge.js pump
const params = {...config, selectedId};
if(suppressNextConfigureScroll){ params.scroll = false; suppressNextConfigureScroll = false; }
await command('configure', params);
```

**（2）WASM 侧只在「新选中条款」时滚动**

```rust
let scroll = params.get("scroll").and_then(Value::as_bool).unwrap_or(true)
    && self.comment_drafts.project.selected.as_deref() != Some(id);
return self.locate_host_clause_source(id, 0, scroll);
```

**（3）`onState` 内容签名去重，避免刷新死循环**

```js
const key = JSON.stringify(value);
if(key !== lastState){ lastState = key; onState(value); }
```

**（4）目录概要签名去重（父组件每轮新对象会导致死循环）**

```js
const outlineSignature = JSON.stringify([craftSourceKey(source),
  editorState.documentOutline || null, editorState.ready, loading,
  Boolean(bytes), meta?.fileType || null]);
const publishedOutlineSignature = useRef('');
useEffect(() => {
  if(!alive.current || publishedOutlineSignature.current === outlineSignature) { return; }
  publishedOutlineSignature.current = outlineSignature;
  onDocumentOutlineChange?.({...});
}, [outlineSignature, onDocumentOutlineChange]);
```

**（5）高亮透过文字（`f904112` 口径，别改回去）**

```jsx
<rect ... fill="#ffe9a0" fillOpacity=".28" style={{mixBlendMode:'multiply'}}/>
```

**（6）划选气泡不吞掉 Word 选区**

```jsx
<div className="rfq-word-selection-bubble" onMouseDown={event => event.preventDefault()}>
```

**（7）`missing` 降级重试（前端自动绕过修订拼接）**

```js
if(engine === 'wordcraft' && selectedId
   && snapshot.source?.selectedId === selectedId && snapshot.source?.status === 'missing'){
  const baseTarget = craftClauseTargets(source, current.rows, engine, current.sourceBlocks)
                       .find(item => item.id === selectedId);
  const candidates = fallbackQuoteCandidates(baseTarget?.quote);
  const nextIndex = fallbackAttempts.get(selectedId) || 0;
  if(nextIndex < candidates.length){
    fallbackAttempts.set(selectedId, nextIndex+1);
    fallbackQuotes.set(selectedId, candidates[nextIndex]);
    schedule(); return;
  }
}
```

**（8）会话/文件切换时清空 WASM 侧联动状态**

```rust
if p.document != document {
    p.document = document;
    p.targets.clear(); p.associations.clear(); p.rules.clear(); p.matches.clear();
    p.revision = None; p.selected = None; p.selection = None; p.located_range = None;
    p.status = "unsupported".into(); p.tools_visible = false;
    let _ = self.session.run("view.webLayout", &json!({}));
}
```

---

## 10. 验收与回归清单

### 10.1 合入后必跑

```bash
# 1) 资源哈希一致（§8.5）
sha256sum deploy/frontend-dist/craft-editors/wordcraft-classic/wordcraft-classic_bg.wasm
# 2) build.json / patch 一致
cat packages/craft-editors/site/wordcraft-classic/build.json | jq '{version,patchSha256}'
# 3) 后端接口存在
grep -n "sync-answers" apps/api/src/main/java/com/naura/rfq/controller/CraftDocumentController.java
# 4) 前端单测
npm test
# 5) 产物含联动文案
grep -o "原文与卡片联动" deploy/frontend-dist/assets/index-*.js | wc -l
```

### 10.2 端到端手工验收（12 条，用 `RFQ-中英文表格解析样例.docx` 或 `phase2-sample.docx`）

| # | 操作 | 期望 |
|---|---|---|
| 1 | 打开应答页 | 左侧 iframe 加载完成，出现「已定位当前条款 · 原文与卡片联动」（2 秒后淡出） |
| 2 | 右侧点第 2 条卡片 | DevTools 出现 `configure` 或 `locate`，左侧滚到对应段落并高亮整段，连线指向右侧标注卡片 |
| 3 | 右侧目录点另一条 | 同上，`activeSourceAnchor` 更新，无重复 `configure` 风暴 |
| 4 | 左侧点另一条款所在段落 | `reviewState.source.selectedId` 变化且 `applied` 不变 → 右侧卡片切过去，不来回跳 |
| 5 | 左侧点原生批注 | 右侧切到「批注与记录」并定位到该协作记录 |
| 6 | 右侧点协作记录 | `select` 命令发出，左侧滚到对应批注 |
| 7 | 左侧划选一段含 2 条条款的文字 | 气泡出现「已框中 2 条」+「无需应答」；`clampFloatingBox` 保证气泡不越界 |
| 8 | 左侧划选一段新原文，点「设为条款」 | `selection` 命令返回 `{text,wordRange}`，弹拆解窗，确认后新条款出现在右侧与 targets |
| 9 | 右侧选结论 + 填备注，点「写入左侧 Word」 | `POST /sync-answers` 200，`revision` 递增，左侧批阅稿出现回填内容，**页面不回顶不跳底** |
| 10 | 写入后立即再切两条条款 | `restore_scroll_on_show` 生效，冻结层正常揭开，无白屏/闪页首 |
| 11 | 拖动左右分隔条后刷新 | `paneShare` 保持；SVG 连线不歪（`ResizeObserver` 重算） |
| 12 | 故意把一个条款的 quote 改错 | 状态变 `missing`，前端 `fallbackQuoteCandidates` 重试；仍失败显示「未找到唯一原文」+「重新定位」按钮 |

### 10.3 回归红线（改联动代码时务必保护）

1. **SSOT 不破坏**：右侧改结论/备注不得自动写左侧；不得恢复 `read-answers` 反向回读或 `wordAnswersRef` 双写；
2. **防环判据不破坏**：`applied` 单调、`editorSelectedClause` 要求 `applied` 相等、`configuration` 签名去重；
3. **零跳动不破坏**：`scroll:false`、`preserveScroll`、`captureFreezeFrame` 三件套；
4. **会话隔离不破坏**：`sessionKey`、`boundToken`、`ignoringToken`、`SourceDocumentPane` 的 `key`；
5. **source tuple 不放松**：`officeClauseTargets` 的三元组过滤，避免跨文件联动串扰；
6. **命令字契约不漂移**：`configure` 必须先于 `locate`；`targets` ≤ 2000、`associations` ≤ 50000；
7. **高亮口径不改回**：`#ffe9a0 / .28 / multiply`；
8. **不要 `git pull`、不要 merge `pr/*`、`11` 与 `12` 成对合、`02` 与 `06` 不重复合**。

---

## 附录 A：文件索引（含关键行号）

### 前端（React / JS）

| 文件 | 关键位置 | 联动职责 |
|---|---|---|
| `apps/web/src/pages/ResponsePage.jsx` | L259 `hydrate`、L263 `writeToWord`、L315 `chooseRow`、L395 `focusSource`、L688 `activeSourceAnchor`、L704 `Splitter`、L706 `SourceDocumentPane` | 右侧焦点、单向写入、分栏布局 |
| `apps/web/src/components/SourceDocumentPane.jsx` | L15 `source`、L17 `select`、L20 `CraftSourcePane` 与 `key` | 拆 source tuple、会话 key |
| `apps/web/src/components/CraftSourcePane.jsx` | L43 `latest`、L112 `createCraftProjectEditor`、L139 iframe src、L142 `refresh`、L145 目录去重、L204 `locateClause`、L216 `canLocate`、L242 提示文案、L250 `captureFreezeFrame`、L273 `releaseFreezeFrame`、L282 解冻、L289 `runSync`/`editorHandleRef`、L350 划选防抖、L375 `extractSelection`、L393 渲染、L413 气泡、L428 `CraftResponseAdvice` | 左侧容器、状态提示、写入热重载、划选 |
| `apps/web/src/craftEditorBridge.js` | L137 `configurationFor`、L152 `command`、L156 `pump`、L180 missing 降级、L201 `planCraftWrites`、L214 `activeCommentId→select`、L240 `receive`、L267 `editorSelectedClause`、L280 `api`、L283 `reloadBytes`、L302 `navigateHeading` | **桥接状态机核心** |
| `apps/web/src/components/CraftResponseAdvice.jsx` | L19 `select`、L35 连线 `useLayoutEffect`、L71 SVG 绘制 | 标注侧栏 + 高亮矩形 + 连线 |
| `apps/web/src/craftAdviceGeometry.js` | 全文 20 行 | 坐标换算与连线路径 |
| `apps/web/src/documentAnchors.js` | L1 `clauseSourceQuote`、L8 `makeSourceAnchor`、L13 `resolveSourceAnchor` | 锚点生成 |
| `apps/web/src/officeClauseLink.js` | L3 `officeRouteSource`、L8 `officeClauseTargets`、L17 `createOfficeClauseLink` | source tuple 过滤、旧插件通道 |
| `apps/web/src/craftClauseTargets.js` | L7 `fallbackQuoteCandidates`、L30 `cleanWordCraftQuote`、L63 `craftClauseTargets` | targets 口径清洗 |
| `apps/web/src/wordSelectionClauses.js` | L3 `matchClausesInSelection`、L27 `clampFloatingBox`、L35 `activeClauseGutterPosition` | 划选匹配与气泡定位 |
| `apps/web/src/craftCommentSync.js` | L95 `sourceMatches`、L214 生成业务批注 | 批注合并（30+ 单测） |
| `apps/web/src/craftClient.js` | L12 `craftRequest`、L32 `saveCraftReview`、L71 `createCraftSaveQueue` | Craft 服务请求、串行保存队列 |
| `apps/web/src/panePreferences.js` / `components/usePanePreference.js` | 全文 | 分栏比例持久化 |
| `apps/web/src/responseAdvice.js` | L8 `selectSourceResponseAnnotations` | 应答标注筛选 |
| `apps/web/src/App.jsx` | L126 `hashchange` 守卫、L147 `guarded` | `window.__rfqRequestNavigation` |
| `apps/web/src/components/craft-source.css` | L4 连线层、L27 冻结层、L31 提示、L62 气泡 | 样式 |
| `apps/web/src/components/onlyoffice-source.css` | L8 `office-clause-status` | 状态条底色 |
| `apps/web/scripts/prepare-craft-editors.mjs` | L8 `prepareCraftEditor`、L34 `preparePublicAssets` | 资源校验与部署准备 |

### 编辑器内核

| 文件 | 关键位置 |
|---|---|
| `packages/craft-editors/site/original-comments.js` | L10 工厂、L26 `request`、L38 `receive`、L155 原生高亮、L162 `select` |
| `packages/craft-editors/site/original-comments.css` | L11 `[data-native-highlights]` `mix-blend-mode:multiply` |
| `packages/craft-editors/site/classic.html` | `#original-comments` / `#review-tools` 模板 |
| `packages/craft-editors/site/wordcraft-classic/build.json` | `version 0.18.1`、`patchSha256`、文件哈希 |
| `packages/craft-editors/wordcraft-classic-comments.patch` | 见 §6 索引表 |
| `packages/craft-editors/build_wordcraft.py` | 重编脚本 |

### 后端

| 文件 | 关键位置 |
|---|---|
| `apps/api/src/main/java/com/naura/rfq/controller/CraftDocumentController.java` | L37 `@RequestMapping("/api/craft")`、L147 `/sync-answers`、L130 `/read-answers` |
| `.../service/OfficeDocumentService.java` | `syncCraftAnswers` / `readCraftAnswers` |
| `.../storage/OfficeFileStore.java` | revision / authorize / bytes |
| `.../service/ApprovedDocumentExportService.java` | 审批快照锁定 Craft 版本 |

### 文档 / 追踪

| 文件 | 用途 |
|---|---|
| `合并追踪清单.md` | 12 分支合入状态、`flat/03` 降级项、合入红线 |
| `RFQ_MVP上线后痛点与迭代梳理.md` | §2 左右双状态同步崩溃、§3 划选按钮、§P5 WASM 滚动修复、提交时间线 |
| `docs/superpowers/plans/2026-12-16-word-source-of-truth-refactor.md` | SSOT 设计决策原文 |
| `docs/development/RFQ原文定位_实现原理与内网排查手册.md` | 定位子集（anchor / sourceRefs / V22 迁移） |
| `docs/product/FEP销售RFQ提效Agent_交互设计.md` | §7 解析成功自动同步、原始章节联动 |
| `merge-kit/{03,08,11,12}-*.patch` | 离线合入补丁 |

---

## 附录 B：日志 / 消息关键字速查

| 关键字 | 来源 | 含义 |
|---|---|---|
| `配置 Craft 批注同步失败` | `craftEditorBridge.pump` | `configure` 失败，记入 `failedConfiguration` |
| `同步 Craft 批注失败` | `craftEditorBridge.pump` | pump 整体异常 |
| `解析编辑器批注数据失败` | `craftEditorBridge.receive` | `reviewState.payload` 非 JSON |
| `编辑器已切换到其他文件，请从项目入口打开原件` | `receive` | `document !== boundToken` |
| `恢复条款定位失败` | `receive` | 导航守卫拒绝后回拉失败 |
| `写入 Craft 批注失败` | `pump` | `planCraftWrites` 某条命令失败 |
| `定位 Craft 条款失败` | `CraftSourcePane.locateClause` | 手动重新定位异常 |
| `同步应答到左侧 Word 原件失败` | `CraftSourcePane.runSync` | `/sync-answers` 或重下载异常 |
| `写入左侧 Word 失败` | `ResponsePage.writeToWord` | 写入入口异常 |
| `无法读取选中的原文，请重新选择` | `extractSelection` | `selection` 命令失败 |
| `批注操作未收到响应，请先保存后刷新` | `original-comments.request` | 10s 超时（通道断了） |
| `执行原件批注操作失败` | `original-comments.run` | 命令被拒 |
| `编辑器启动失败：...` | `receive('failed')` | 静态资源/wasm 问题 |
| `文档打开超时` / `编辑器资源加载超时` | `sendFile` 的 `startTimeout` | 60s / 180s 兜底 |
| `批注数据无法读取` / `保存来源已变化` | `receive` | 快照/保存校验 |
| `打开 Craft 文档失败` / `读取 Word 原文定位内容失败` | `CraftSourcePane.load` | 文档/`/blocks` 接口 |
| `读取文档关联失败` / `保存文档关联失败` | `read`/`remember` | localStorage 关联 |
| `跳转文档标题失败` | `onDocumentOutlineChange` | `heading` 命令 |
| `Request failed in syncAnswers` | `CraftDocumentController.syncAnswers` | 后端回填异常 |
| `unknown clause` / `duplicate clause id` / `too many clause targets` | `configure_host_project` | WASM 参数校验 |
| `unsupported comment action` | `host_review_action` | **命令字不存在 → 08 未合** |
| `the document has changed` | `host_review_action` | `document` token 不匹配 |
| `the document headings have changed` | `heading` | 目录 revision 过期 |
| `select text in the document body` | `selection` | 未选中正文文本 |
| `编辑器补丁已更新，请运行 npm run craft:build` | `prepareCraftEditor` | patchSha256 不一致 |
| `编译文件校验失败，请重新构建` | `prepareCraftEditor` | 产物哈希不一致 |

**消息类型**：`wordcraft:review` / `wordcraft:reviewResult` / `wordcraft:reviewState` / `wordcraft:ready` / `wordcraft:failed` / `wordcraft:dirty` / `wordcraft:save` / `wordcraft:open`（PDF 引擎为 `pdfcraft:` 前缀）。

---

## 附录 C：配置 / 常量速查

| 项 | 值 |
|---|---|
| iframe 参数 | `?host=parent&comments=classic&readonly=1&body=0&tools=host&author=<urlencoded>` |
| 引擎选择 | `meta.fileType === 'pdf' ? 'pdfcraft' : 'wordcraft'` |
| `startTimeout` | 资源加载 180000ms、文档打开 60000ms |
| 命令超时 | 10000ms（`original-comments.js`） |
| 划选防抖 | 180ms |
| 自动保存左侧 | 停顿 2000ms（失败态不自动重试） |
| `saveIfDirty` 等待上限 | 10000ms |
| 冻结画布兜底释放 | 900ms |
| `matched` 提示时长 | 2000ms |
| WASM 限制 | `targets ≤ 2000`、`associations ≤ 50000`、`id ≤ 256`、`quote ≤ 1MB`、批注线程 ≤ 2000 |
| `paneShare` 合法区间 | 10–90 |
| 高亮色 | `#ffe9a0` / `fillOpacity .28` / `multiply`；下划线 `#faad14`；连线 `palette[n%3]['--wc-color']` |
| `build.json` | version `0.18.1`，`patchSha256 = b7497aef...` |
| 构建工具链 | Rust 1.95 + wasm-bindgen 0.2.129 |

---

## 附录 D：FAQ

**Q1：内网只合前端 `03` 行不行？**
不行。`03` 的所有联动都通过 `configure`/`locate`/`selection`/`sourceRanges` 这些 `08` 提供的 WASM 能力工作。合并追踪清单已把「双锚点精确命中需要 `08` 的 `original-comments.js` 补丁 → 退化为按引文文本匹配」列为明确降级项。最小集合是 `08 + 03 + 11 + 12`（+ `06` 若要结构锚点）。

**Q2：为什么切条款时页面反复滚回顶部？**
`configure` 每次都带 `selectedId` 且 WASM 默认 `scroll=true`。正常实现有两层保护：`pump` 用 `configuration` 签名去重（配置没变只发 `locate`），WASM 用 `p.selected != Some(id)` 判定（重选同一条款不滚）。若两层任一被删，就会回顶。热重载场景还要 `scroll:false` + `preserveScroll`。

**Q3：为什么在左侧点原文，右侧卡片会来回跳？**
`editorSelectedClause` 必须要求 `payload.applied === previous.applied`，即排除「命令引起的选中变化」。如果 `applied` 被改成每帧递增、或 `minimumApplied` 逻辑被删，命令回传也会被当成用户点击，形成左右互相触发的环。

**Q4：`sourceRanges` 有值但页面看不到高亮？**
按顺序查：① `geometry.status === 'matched'` 且 `geometry.selectedId === activeId`（`adviceGeometry` 第一行就拦）；② `clip` / `frame` / `stage` 的 `getBoundingClientRect` 是否拿到（iframe 未布局时为 0）；③ `.craft-advice-links` 是否被 `.craft-comments-hidden` 隐藏（`craft-source.css:20`）；④ `z-index:5` 是否被覆盖层盖住；⑤ `mixBlendMode:'multiply'` 与浅色 `.28` 在深色主题下是否不明显。

**Q5：`11` 和 `12` 为什么必须成对？**
`12` 把右侧改成「显式单向写入 + 精简工作台」，依赖 `11` 新增的 `/sync-answers`、`OfficeFileStore` revision、审批冻结能力；反过来 `11` 的冻结/门禁放开需要 `12` 的前端配合。合并追踪清单标注「必须与 11 成对合，否则审批导出卡死」。

**Q6：能不能恢复「右侧改结论自动同步到左侧」？**
不能，这是 `c00cd0f` 明确废除的设计（左右双状态同步崩溃是最核心的数据信任危机）。允许的是「用户显式点一次写入」+「未命中时复制内容手动粘贴」。左侧 Word 批阅稿是唯一真相源，手工排版与修改必须保留。

**Q7：内网没有 Rust 工具链怎么更新 WASM？**
直接整包复制外网 `packages/craft-editors/site/wordcraft-classic/` 下全部编译产物（`build.json` / `index.html` / `wordcraft-classic.js` / `wordcraft-classic_bg.wasm` / `snippets/`），再跑 `npm run craft:prepare && npm run build`。**只合 `.patch` 文件不会改变已编译 wasm 的行为**。

**Q8：换文件后联动串到上一个文件，怎么定位？**
查三处会话隔离：`SourceDocumentPane` 的 `key={officeSourceKey(source, ...)}`（换来源必须重建 `CraftSourcePane`）、`craftEditorBridge` 的 `boundToken`/`ignoringToken`、WASM `sync_host_project()` 里 `p.document != document` 的清空分支。还要确认 `src` iframe 的 `key={frameEpoch}` 在 `reopen()` 时递增。

**Q9：目录点了不跳，但联动高亮正常？**
`heading` 命令要求 `target.revision === session.rev()`，`navigateHeading` 还要求 `target.document === boundToken`。热重载/写入后 `session.rev()` 变了但父组件 `documentOutline` 因签名去重没更新，就会拿到旧目录。刷新目录或触发 `onDocumentOutlineChange` 重新发布即可。

**Q10：这份手册和「原文定位」手册怎么配合看？**
定位手册讲「条款 ID → 原生 `SourceRef(anchor, quote)` → WASM `host_anchor_range/host_source_matches`」，是链路 ① 内部的一个环节；本手册讲「左右两侧如何通过 `postMessage` 通道、`reviewState` 快照与 React 状态机协同」，覆盖全部 6 条链路。排查顺序建议：先用定位手册确认 `source_refs_json` / WASM 结构锚点没问题，再用本手册 §8 排查通道与状态机。

---

_文档结束。所有代码与行号基于 `feat/rfq-pipeline-upgrade` (`7776bb2`) 工作区源码；内网合入后请以实际分支为准重新核对行号。_

