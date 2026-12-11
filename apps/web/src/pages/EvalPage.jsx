import React,{useEffect,useState} from 'react';
import {Collapse,Dropdown,Popconfirm,Select,Table,Tabs,Empty} from 'antd';
import {evalClient} from '../evalClient';
import {UiButton,UiInput,UiTextArea} from '../components/AntContent';
import {Drawer,Modal} from '../components/ui';
import EvalOriginalPreview from '../components/EvalOriginalPreview';
import './eval-page.css';

const pct = value => value == null ? '—' : `${Math.round(value * 100)}%`;
const sim = value => value == null ? '—' : value.toFixed(2);
const trim = (text, max = 60) => {
  const value = (text || '').replace(/\s+/g, ' ').trim();
  return value.length > max ? `${value.slice(0, max)}…` : value || '—';
};
const stamp = value => value ? new Date(value).toLocaleString('zh-CN', {hour12: false}) : '';
const parseJson = (text, fallback) => { try { return text ? JSON.parse(text) : fallback; } catch { return fallback; } };

const rowKind = row => row.caseId == null ? {label: '多抽', cls: 'warn'}
  : row.extractHit ? {label: '命中', cls: 'ok'} : {label: '漏抽', cls: 'bad'};
const METRIC_BARS = [['extractRecall', '召回率'], ['extractPrecision', '精确率'], ['locateRate', '原文定位'], ['answerAccuracy', '应答一致']];
const barTone = key => key === 'extractPrecision' ? ' alt' : key === 'locateRate' ? ' alt2' : '';

// 每个评测环节一行：环节 / 输入 / 标注集（这个环节要用的标注 Excel）
const EVAL_STAGES = [
  {kind: 'extraction', name: '解析', uploadable: true, template: 'extraction',
   templateLabel: '解析模板（条款原文 + 规格 + 应答结论 + 备注）',
   input: '原始 RFQ 文档切块，按抽取 prompt 逐条抽条款',
   labelSet: '条款原文 / 规格 / 应答结论 / 备注 Excel'},
  {kind: 'e2e', name: '端到端', uploadable: true, template: 'e2e',
   templateLabel: '端到端模板（条款原文 + 应答结论 + 备注）',
   input: '原始 RFQ 文档切块 → 真实抽取 → 生产知识库比对',
   labelSet: '条款原文 / 应答结论 / 备注 Excel'},
  {kind: 'answer', name: '生成结论', uploadable: true, template: 'answer',
   templateLabel: '生成结论模板（条款原文 + 参考依据JSON + 应答结论）',
   input: '抽到的条款原文 + 标注里的参考依据(JSON)，送模型判结论',
   labelSet: '条款原文 / 参考依据JSON / 应答结论 Excel'},
  {kind: 'recall', name: '召回', uploadable: true, template: 'recall',
   templateLabel: '召回模板（查询 + 期望文档 + 期望段落）',
   input: '标注里的改写查询 + 全部评测集文档块',
   labelSet: '查询 / 期望文档 / 期望段落 Excel'},
  {kind: 'export', name: '导出', uploadable: false, template: null,
   input: '项目里已批准的应答快照（不用评测集）',
   labelSet: '不用标注集'},
];
const TEMPLATE_ITEMS = EVAL_STAGES.filter(stage => stage.template)
  .map(stage => ({key: stage.template, label: stage.templateLabel}));

function parseColumns() {
  return [
    {title: '判定', dataIndex: 'kind', key: 'kind', width: 80,
      render: (_, row) => { const kind = rowKind(row); return <span className={`eval-tag ${kind.cls}`}>{kind.label}</span>; }},
    {title: '条款原文', dataIndex: 'clause', key: 'clause', ellipsis: true,
      render: (text, row) => row.caseId == null ? <span className="eval-muted">—（模型多抽）</span> : trim(text, 50)},
    {title: '抽取结果', dataIndex: 'extractedText', key: 'extractedText', ellipsis: true, render: text => trim(text, 50)},
    {title: '抽取相似度', dataIndex: 'extractSimilarity', key: 'extractSimilarity', width: 90, render: sim},
    {title: '原文定位', dataIndex: 'locateHit', key: 'locateHit', width: 84,
      render: (value, row) => row.caseId == null || value == null ? <span className="eval-muted">—</span>
        : <span className={`eval-tag ${value ? 'ok' : 'bad'}`}>{value ? '已定位' : '未定位'}</span>},
  ];
}

function answerColumns() {
  return [
    {title: '条款原文', dataIndex: 'clause', key: 'clause', ellipsis: true,
      render: (text, row) => row.caseId == null ? <span className="eval-muted">—（模型多抽）</span> : trim(text, 50)},
    {title: '标准结论', dataIndex: 'expectedAnswer', key: 'expectedAnswer', width: 100, render: text => text || '—'},
    {title: '模型结论', dataIndex: 'conclusion', key: 'conclusion', width: 100, render: text => text || '—'},
    {title: '判断依据', dataIndex: 'actualAnswer', key: 'actualAnswer', ellipsis: true,
      render: (text, row) => row.caseId == null ? <span className="eval-muted">—</span> : trim(text, 40)},
    {title: '结论一致', dataIndex: 'answerHit', key: 'answerHit', width: 90,
      render: (_, row) => row.caseId == null || row.expectedAnswer == null ? <span className="eval-muted">—</span>
        : <span className={`eval-tag ${row.answerHit ? 'ok' : 'bad'}`}>{row.answerHit ? '一致' : '不一致'}</span>},
  ];
}

function MetricCard({label, value, hint, tone}) {
  return <div className="eval-metric">
    <span className="eval-metric-label">{label}</span>
    <strong className={tone ? `eval-metric-value ${tone}` : 'eval-metric-value'}>{value}</strong>
    <span className="eval-metric-hint">{hint}</span>
  </div>;
}

function RunBars({runs, onSelect}) {
  const sample = runs.slice(0, 5).reverse();
  if (sample.length < 1) { return null; }
  return <div className="panel panel-body eval-bars">
    <h3>运行对比（最近 {sample.length} 次）</h3>
    <div className="eval-bars-row">
      {sample.map(run => <button key={run.id} type="button" className="eval-bars-group eval-bars-clickable"
          onClick={() => onSelect?.(run.id)} title="点击查看该次运行明细">
        <div className="eval-bars-columns">
          {METRIC_BARS.map(([key]) => <div key={key} className="eval-bar-track">
            <div className={`eval-bar-fill${barTone(key)}`}
                 style={{height: `${Math.round((run[key] || 0) * 100)}%`}}/>
          </div>)}
        </div>
        <span className="eval-bars-name">{trim(run.name, 16)}</span>
        <span className="eval-bars-sub">{run.model || ''}</span>
      </button>)}
      <div className="eval-bars-legend">{METRIC_BARS.map(([key, label]) =>
        <span key={key} className={barTone(key).trim()}>{label}</span>)}</div>
    </div>
  </div>;
}

/** 评测集详情：原始文档（模型输入）+ 标准答案（打分尺子）+ 运行结果（输出）。 */
function DatasetIO({datasetId, onClose, toast}) {
  const [detail, setDetail] = useState(null);
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [openOriginal, setOpenOriginal] = useState(false);
  useEffect(() => {
    Promise.all([evalClient.dataset(datasetId), evalClient.runs(datasetId)])
      .then(([loaded, rows]) => { setDetail(loaded); setRuns(rows); if (rows[0]) { return evalClient.run(rows[0].id).then(setView); } setView(null); })
      .catch(error => toast(error.message, 'error'));
  }, [datasetId]);

  const cases = detail?.cases || [];
  const run = view?.run;
  const runColumns = [
    {title: '运行', dataIndex: 'name', ellipsis: true, render: (text, row) => trim(text, 24)},
    {title: '模型', dataIndex: 'model', ellipsis: true, render: text => trim(text, 20)},
    {title: '召回', dataIndex: 'extractRecall', width: 70, render: pct},
    {title: '应答一致', dataIndex: 'answerAccuracy', width: 80, render: pct},
    {title: '时间', dataIndex: 'startedAt', width: 150, render: stamp},
    {title: '操作', key: 'op', width: 70, render: (_, row) =>
      <UiButton className="btn text-link" onClick={() => evalClient.run(row.id).then(setView).catch(error => toast(error.message, 'error'))}>查看</UiButton>},
  ];
  return <Drawer title={`标注与结果 · ${detail?.dataset?.name || ''}`} onClose={onClose} width={900}>
    <div className="eval-io">
      <section className="panel panel-body eval-io-input">
        <div className="eval-side-head">
          <h3>输入 · 原始文档</h3>
          <UiButton className="btn text-link" onClick={() => setOpenOriginal(true)}>查看原文</UiButton>
        </div>
        <p className="eval-muted">文档：{detail?.dataset?.docName || '—'}（评测时模型读取的就是这份文件，点「查看原文」打开原件）</p>
      </section>
      <section className="panel panel-body eval-io-standard">
        <h3>标准答案 · 标注条款（{cases.length} 条）</h3>
        <p className="eval-muted">从标准答案 Excel 导入，只用于打分，不喂给模型。</p>
        <Table size="small" rowKey="id" dataSource={cases} pagination={{pageSize: 10, hideOnSinglePage: true}}
          columns={[
            {title: '序号', dataIndex: 'sortOrder', width: 60},
            {title: '条款原文', dataIndex: 'clause', ellipsis: true, render: text => trim(text, 40)},
            {title: '规格', dataIndex: 'spec', ellipsis: true, render: text => text ? trim(text, 30) : '—'},
            {title: '应答结论', dataIndex: 'expectedAnswer', width: 100, render: text => text || '—'},
            {title: '备注', dataIndex: 'location', ellipsis: true, render: text => trim(text, 30)},
          ]}/>
      </section>
      <section className="panel panel-body eval-io-output">
        <h3>输出 · 运行结果（{runs.length} 次）</h3>
        <Table size="small" rowKey="id" dataSource={runs} pagination={{pageSize: 10, hideOnSinglePage: true}}
          columns={runColumns} rowClassName={row => row.id === run?.id ? 'eval-io-run-active' : ''}/>
        {run && <>
          <div className="eval-metrics eval-io-metrics">
            <MetricCard label="条款召回率" value={pct(run.extractRecall)} hint={`${run.hitCount} / ${run.caseCount} 条命中`} tone="ok"/>
            <MetricCard label="抽取精确率" value={pct(run.extractPrecision)} hint="命中 / 抽出总数"/>
            <MetricCard label="应答一致率" value={pct(run.answerAccuracy)} hint={`${run.answerHitCount} 条一致`}/>
          </div>
          <h3>逐条结果</h3>
          <Table size="small" rowKey="id" columns={[...parseColumns(), ...answerColumns()]} dataSource={view.results || []}
            pagination={{pageSize: 20, hideOnSinglePage: true}}/>
        </>}
        {!runs.length && <p className="eval-muted">该评测集还没有运行记录。</p>}
      </section>
    </div>
    <Drawer open={openOriginal} title={`原文 · ${detail?.dataset?.docName || ''}`} width="min(1100px, 100vw)"
      onClose={() => setOpenOriginal(false)} footer={<UiButton className="btn" onClick={() => setOpenOriginal(false)}>关闭原文</UiButton>}>
      {openOriginal && <EvalOriginalPreview datasetId={datasetId}/>}
    </Drawer>
  </Drawer>;
}

/** 单个评测环节的运行发起栏：parse 只配抽取 prompt，answer 只配应答 prompt。 */
function EvalRunBar({mode, datasets, selectedIds, setSelectedIds, config, setConfig, busy, onRun, onConfigReset}) {
  const answerMode = mode === 'answer';
  const options = datasets.map(row => ({value: row.id, label: `${row.name}（${row.caseCount} 条标注）`}));
  const promptField = answerMode ? 'answerPrompt' : 'extractPrompt';
  const configPanel = <div className="eval-config-body">
    <div className="eval-config-row">
      <label>模型<input className="input" value={config.model} onChange={e => setConfig({...config, model: e.target.value})} placeholder="例如 deepseek-chat"/></label>
      <label>端点 URL<input className="input" value={config.endpoint} onChange={e => setConfig({...config, endpoint: e.target.value})} placeholder="完整 Chat Completions URL"/></label>
      <label>API Key<input className="input" type="password" value={config.apiKey} onChange={e => setConfig({...config, apiKey: e.target.value})} placeholder="留空表示当前环境已配置"/></label>
    </div>
    <div className="eval-prompt-head">
      <span>{answerMode
        ? '应答 prompt（决定应答一致率）：让模型输出 conclusion，取值 满足 / 有条件满足 / 不满足 / 不适用 / 待确认'
        : '抽取 prompt（决定召回率 / 精确率 / 原文定位率）'}</span>
      <UiButton className="btn text-link" onClick={() => onConfigReset(promptField)}>恢复默认</UiButton></div>
    <UiTextArea rows={answerMode ? 4 : 5} value={config[promptField]}
      onChange={e => setConfig({...config, [promptField]: e.target.value})}/>
    <p className="eval-muted">{answerMode
      ? '应答为模型直出结论，不依赖知识库；结论与标准答案直接比对算一致率。抽取阶段使用默认 prompt，仅用于定位命中条款作为应答输入。'
      : '把原始 RFQ 文档交给模型按此 prompt 抽条款，与 Excel 标注的「条款原文」逐条比对，算召回率与精确率；原文定位率另行检查每条抽取条款的原文能否回到文档中。'}</p>
    <p className="eval-muted">每次运行独立保存 prompt/模型快照，不影响生产链路。</p>
  </div>;
  return <div className="panel panel-body eval-run-bar">
    <label className="eval-dataset-select">评测集（可多选，一次运行覆盖全部所选）
      <Select mode="multiple" allowClear placeholder="选择评测集，可同时选多个" value={selectedIds}
        onChange={setSelectedIds} options={options} maxTagCount="responsive"/>
    </label>
    <UiButton className="btn btn-primary" disabled={!selectedIds.length || busy} onClick={onRun}>
      {busy ? '评测中…' : `运行${answerMode ? '生成结论' : '解析'}评测${selectedIds.length > 1 ? `（${selectedIds.length} 个）` : ''}`}</UiButton>
    <Collapse ghost size="small" items={[{key: 'config', label: `运行配置：模型 / API Key / ${answerMode ? '应答' : '抽取'} prompt`, children: configPanel}]}/>
  </div>;
}

/** 召回评测：Top N 配置 + 运行 + 指标 + 逐条候选。 */
function RecallTab({toast}) {
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [topN, setTopN] = useState(5);
  const [busy, setBusy] = useState(false);
  const load = () => evalClient.recallRuns().then(setRuns).catch(error => toast(error.message, 'error'));
  useEffect(() => { load(); }, []);
  async function run() {
    setBusy(true);
    try {
      const created = await evalClient.startRecall({name: `recall-${new Date().toLocaleString('zh-CN', {hour12: false})}`, topN});
      toast('召回评测完成');
      await load();
      const detail = await evalClient.recallRun(created.id);
      setView(detail);
    } catch (error) { toast(error.message, 'error'); } finally { setBusy(false); }
  }
  const run0 = view?.run;
  const candidateColumns = [
    {title: '名次', dataIndex: 'rank', width: 60},
    {title: '相似度', dataIndex: 'similarity', width: 80, render: sim},
    {title: '候选条目', dataIndex: 'text', ellipsis: true, render: text => trim(text, 60)},
    {title: '来源文档', dataIndex: 'sourceDoc', width: 160, render: text => trim(text, 22)},
    {title: '正确文件', dataIndex: 'correctFile', width: 90, render: v => <span className={`eval-tag ${v ? 'ok' : 'bad'}`}>{v ? '是' : '否'}</span>},
  ];
  const resultColumns = [
    {title: '命中', dataIndex: 'hit', width: 80, render: (_, row) =>
      <span className={`eval-tag ${row.top1Hit ? 'ok' : row.hit ? 'warn' : 'bad'}`}>{row.top1Hit ? 'Top1' : row.hit ? 'TopN' : '未命中'}</span>},
    {title: '标注条款', dataIndex: 'clause', ellipsis: true, render: text => trim(text, 50)},
    {title: '来源文档', dataIndex: 'sourceDocName', width: 160, render: text => trim(text, 22)},
    {title: '候选 Top N', key: 'candidates', width: 100, render: (_, row) =>
      <UiButton className="btn text-link" onClick={() => setView({...view, openRow: row.id})}>查看</UiButton>},
  ];
  const openCandidates = (view?.openRow && (view.results || []).find(r => r.id === view.openRow)) || null;
  return <div className="eval-observe">
    <div className="panel panel-body eval-run-bar eval-inline-run">
      <label className="eval-inline-field">Top N
        <input className="input" type="number" min={1} max={20} value={topN} onChange={e => setTopN(Math.max(1, Math.min(20, Number(e.target.value) || 5)))}/>
      </label>
      <UiButton className="btn btn-primary" disabled={busy} onClick={run}>{busy ? '检索中…' : '运行召回评测'}</UiButton>
      <p className="eval-muted">召回库 = 全部评测集上传的文档。若上传过带「查询 / 期望文档 / 期望段落」列的召回标注，则用这些标注：查询按改写问法检索，命中要求来源文档匹配且期望段落相似度 ≥ 0.70；否则退化为「标注原文 → 同评测集文档块」的自检口径。</p>
    </div>
    {run0 && <div className="eval-metrics">
      <MetricCard label="检索命中率" value={pct(run0.recallRate)} hint={`${run0.hitCount} / ${run0.caseCount} 条命中`} tone="ok"/>
      <MetricCard label="Top1 命中率" value={pct(run0.top1Rate)} hint={`${run0.top1Count} / ${run0.caseCount} 条首位命中`}/>
      <MetricCard label="召回库文档" value={run0.docCount} hint="参与检索的评测集文档数"/>
      <MetricCard label="运行状态" value={run0.status === 'completed' ? '完成' : run0.status} hint={stamp(run0.startedAt)}/>
    </div>}
    {runs.length > 0 && <div className="panel panel-body">
      <h3>召回评测运行（最近 {runs.length} 次）</h3>
      <Table size="small" rowKey="id" dataSource={runs} pagination={{pageSize: 8, hideOnSinglePage: true}}
        columns={[
          {title: '运行', dataIndex: 'name', ellipsis: true, render: (text, row) => trim(text, 24)},
          {title: '命中率', dataIndex: 'recallRate', width: 80, render: pct},
          {title: 'Top1', dataIndex: 'top1Rate', width: 80, render: pct},
          {title: '时间', dataIndex: 'startedAt', width: 150, render: stamp},
          {title: '操作', key: 'op', width: 70, render: (_, row) =>
            <UiButton className="btn text-link" onClick={() => evalClient.recallRun(row.id).then(d => setView(d)).catch(e => toast(e.message, 'error'))}>查看</UiButton>},
        ]} rowClassName={row => row.id === run0?.id ? 'eval-io-run-active' : ''}/>
    </div>}
    {view && <div className="panel panel-body">
      <h3>逐条召回结果 · {trim(run0?.name, 30)}</h3>
      <Table size="small" rowKey="id" columns={resultColumns} dataSource={view.results || []}
        pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {openCandidates && <div className="panel panel-body">
      <div className="eval-side-head"><h3>命中候选 · {trim(openCandidates.clause, 40)}</h3>
        <UiButton className="btn text-link" onClick={() => setView({...view, openRow: null})}>收起</UiButton></div>
      <Table size="small" rowKey="rank" columns={candidateColumns}
        dataSource={parseJson(openCandidates.detailJson, [])} pagination={false}/>
    </div>}
    {!runs.length && <div className="panel panel-body eval-empty"><Empty description="还没有召回评测结果"/>
      <p className="eval-muted">先在「评测集管理」上传若干评测集（每份文档一个），再运行召回评测，查看每条标注召回到了哪些文档条目。</p></div>}
  </div>;
}

/** 导出评测：只读核对快照 + 内存生成 Word + 读回比对三类字段。 */
function ExportTab({toast}) {
  const [snapshots, setSnapshots] = useState([]);
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [snapshotId, setSnapshotId] = useState(null);
  const [busy, setBusy] = useState(false);
  const load = () => Promise.all([evalClient.exportSnapshots(), evalClient.exportRuns()])
    .then(([snaps, history]) => { setSnapshots(snaps); setRuns(history); if (snaps[0] && !snapshotId) setSnapshotId(snaps[0].snapshotId); })
    .catch(error => toast(error.message, 'error'));
  useEffect(() => { load(); }, []);
  async function run() {
    if (!snapshotId) { toast('请选择已批准快照', 'error'); return; }
    setBusy(true);
    try {
      const chosen = snapshots.find(s => s.snapshotId === snapshotId);
      const created = await evalClient.startExport({projectId: chosen.projectId, snapshotId,
        name: `export-${new Date().toLocaleString('zh-CN', {hour12: false})}`});
      toast('导出评测完成');
      await load();
      const detail = await evalClient.exportRun(created.id);
      setView(detail);
    } catch (error) { toast(error.message, 'error'); } finally { setBusy(false); }
  }
  const run0 = view?.run;
  const snapOptions = snapshots.map(s => ({value: s.snapshotId, label: `${s.projectName} · ${trim(s.snapshotId, 16)}（${s.rowCount} 条）`}));
  const fieldColumns = [
    {title: '判定', dataIndex: 'ok', width: 80, render: v => <span className={`eval-tag ${v ? 'ok' : 'bad'}`}>{v ? '通过' : '不通过'}</span>},
    {title: '条款', dataIndex: 'clause', width: 90, render: text => text || '—'},
    {title: '字段类型', dataIndex: 'fieldType', width: 140},
    {title: '期望值', dataIndex: 'expectedValue', ellipsis: true, render: text => trim(text, 44)},
    {title: '读回实际', dataIndex: 'actualValue', ellipsis: true, render: text => trim(text, 44)},
  ];
  const check = (label, value) => <span className={`eval-tag ${value ? 'ok' : 'bad'}`}>{value == null ? '—' : value ? '通过' : '不通过'}</span>;
  return <div className="eval-observe">
    <div className="panel panel-body eval-run-bar eval-inline-run">
      <label className="eval-inline-field eval-export-select">已批准快照
        <Select showSearch placeholder="选择项目快照" value={snapshotId} onChange={setSnapshotId}
          options={snapOptions} optionFilterProp="label" style={{minWidth: 340}}/>
      </label>
      <UiButton className="btn btn-primary" disabled={busy || !snapshots.length} onClick={run}>{busy ? '核对中…' : '运行导出评测'}</UiButton>
      <p className="eval-muted">只读核对：校验快照可导性 → 内存生成正文写入版 Word → 读回逐条比对。全程不推进项目阶段、不写正式导出记录。勾选/下拉字段需客户模板含 Word 控件，当前按结论枚举与答复文本判定。</p>
    </div>
    {run0 && <div className="panel panel-body">
      <div className="eval-side-head"><h3>核对结论</h3><span>{check('可导出性', run0.exportable)}</span></div>
      <div className="eval-export-checks">
        <div><span>文件完整</span>{check(null, run0.fileComplete)}</div>
        <div><span>条款完整</span>{check(null, run0.clauseComplete)}</div>
        <div><span>内容一致</span>{check(null, run0.contentConsistent)}</div>
        <div><span>定位正确</span>{check(null, run0.locationCorrect)}</div>
        <div><span>字段通过率</span><b>{pct(run0.fieldPassRate)}</b></div>
        <div><span>条款 / 文件</span><b>{run0.clauseCount} / {run0.fileCount}</b></div>
      </div>
    </div>}
    {runs.length > 0 && <div className="panel panel-body">
      <h3>导出评测运行（最近 {runs.length} 次）</h3>
      <Table size="small" rowKey="id" dataSource={runs} pagination={{pageSize: 8, hideOnSinglePage: true}}
        columns={[
          {title: '运行', dataIndex: 'name', ellipsis: true, render: (text, row) => trim(text, 24)},
          {title: '可导出', dataIndex: 'exportable', width: 80, render: v => check(null, v)},
          {title: '一致', dataIndex: 'contentConsistent', width: 80, render: v => check(null, v)},
          {title: '字段通过', dataIndex: 'fieldPassRate', width: 90, render: pct},
          {title: '时间', dataIndex: 'startedAt', width: 150, render: stamp},
          {title: '操作', key: 'op', width: 70, render: (_, row) =>
            <UiButton className="btn text-link" onClick={() => evalClient.exportRun(row.id).then(d => setView(d)).catch(e => toast(e.message, 'error'))}>查看</UiButton>},
        ]} rowClassName={row => row.id === run0?.id ? 'eval-io-run-active' : ''}/>
    </div>}
    {view && <div className="panel panel-body">
      <h3>逐字段核对明细 · {trim(run0?.name, 30)}</h3>
      <Table size="small" rowKey="id" columns={fieldColumns} dataSource={view.results || []}
        pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {!snapshots.length && <div className="panel panel-body eval-empty"><Empty description="没有可评测的已批准快照"/>
      <p className="eval-muted">导出评测选取项目里已批准的最终评审快照。先在 RFQ 流程中完成评审并批准快照，再回来运行。</p></div>}
  </div>;
}

/** 端到端评测：真实抽取 → 真实比对 → 按标准答案验收，逐条可下钻中间产物。 */
function E2ETab({datasets, config, toast}) {
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [datasetId, setDatasetId] = useState(null);
  const [busy, setBusy] = useState(false);
  const [openRow, setOpenRow] = useState(null);
  const load = () => evalClient.e2eRuns().then(setRuns).catch(error => toast(error.message, 'error'));
  useEffect(() => { load(); }, []);
  useEffect(() => { if (datasets[0] && !datasetId) { setDatasetId(datasets[0].id); } }, [datasets]);
  async function run() {
    if (!datasetId) { toast('请选择评测集', 'error'); return; }
    setBusy(true);
    try {
      const name = `e2e-${new Date().toLocaleString('zh-CN', {hour12: false})}`;
      const created = await evalClient.startE2E({datasetId, name, model: config?.model,
        endpoint: config?.endpoint, apiKey: config?.apiKey});
      toast('端到端评测完成');
      await load();
      setView(await evalClient.e2eRun(created.id));
    } catch (error) { toast(error.message, 'error'); } finally { setBusy(false); }
  }
  const run0 = view?.run;
  const optionList = datasets.map(d => ({value: d.id, label: d.name}));
  const libraryLabel = value => ({standard_reply: '标准回复', history_rfq: '历史 RFQ'}[value] || value || '—');
  const resultColumns = [
    {title: '验收', dataIndex: 'e2ePass', width: 80, render: (_, row) =>
      <span className={`eval-tag ${row.e2ePass ? 'ok' : row.extractHit ? 'warn' : 'bad'}`}>
        {row.e2ePass ? '通过' : row.extractHit ? '结论不符' : '漏抽'}</span>},
    {title: '标注条款', dataIndex: 'clause', ellipsis: true, render: text => trim(text, 42)},
    {title: '抽取', dataIndex: 'extractHit', width: 64, render: v =>
      <span className={`eval-tag ${v ? 'ok' : 'bad'}`}>{v ? '命中' : '漏抽'}</span>},
    {title: '相似度', dataIndex: 'extractSimilarity', width: 74, render: sim},
    {title: '命中库', dataIndex: 'matchedLibrary', width: 90, render: libraryLabel},
    {title: '比对结论', dataIndex: 'matchedConclusion', width: 100, render: text => text || '—'},
    {title: '标准结论', dataIndex: 'expectedAnswer', width: 100, render: text => text || '—'},
    {title: '中间产物', key: 'detail', width: 90, render: (_, row) => row.detailJson
      ? <UiButton className="btn text-link" onClick={() => setOpenRow(row)}>下钻</UiButton>
      : <span className="eval-muted">—</span>},
  ];
  const detailRows = openRow ? Object.entries(parseJson(openRow.detailJson, {}).stages || {}).map(([library, stage]) => ({
    library, status: stage.status, reason: stage.reason,
    similarity: stage.top?.similarity, requirement: stage.top?.requirement, answer: stage.top?.answer,
  })) : [];
  return <div className="eval-observe">
    <div className="panel panel-body eval-run-bar eval-inline-run">
      <label className="eval-inline-field">评测集
        <Select showSearch placeholder="选择评测集" value={datasetId} onChange={setDatasetId}
          options={optionList} optionFilterProp="label" style={{minWidth: 220}}/>
      </label>
      <UiButton className="btn btn-primary" disabled={busy || !datasetId} onClick={run}>
        {busy ? '链路评测中…' : '运行端到端评测'}</UiButton>
      <p className="eval-muted">用评测集里「端到端」环节的标注（未上传时兼容旧的解析标注）。走生产同源链路：真实抽取器抽条款 → 真实比对引擎（标准回复/历史 RFQ 语义召回 + 本地打分）→ 按标准答案验收。只读知识库，不写生产数据；能力库需机型上下文，此处不参与。</p>
    </div>
    {run0 && <div className="eval-metrics">
      <MetricCard label="端到端通过率" value={pct(run0.e2ePassRate)} hint={`${run0.passCount} / ${run0.caseCount} 条全链路通过`} tone="ok"/>
      <MetricCard label="条款抽出率" value={pct(run0.extractRecall)} hint={`${run0.extractHitCount} / ${run0.caseCount} 条抽出`}/>
      <MetricCard label="结论一致率" value={pct(run0.conclusionAccuracy)} hint={`${run0.conclusionHitCount} / ${run0.comparableCount} 条可比对`}/>
      <MetricCard label="抽出条款" value={run0.extractedCount} hint="真实抽取器抽出的条款数"/>
    </div>}
    {run0 && <div className="panel panel-body eval-e2e-status">
      <span>运行状态：{run0.status === 'completed' ? '完成' : run0.status}</span>
      <span>知识库顺序：标准回复 → 历史 RFQ</span>
      <span>{stamp(run0.startedAt)}</span>
      {run0.message && <span className="eval-muted">{trim(run0.message, 120)}</span>}
    </div>}
    {runs.length > 0 && <div className="panel panel-body">
      <h3>端到端评测运行（最近 {runs.length} 次）</h3>
      <Table size="small" rowKey="id" dataSource={runs} pagination={{pageSize: 8, hideOnSinglePage: true}}
        columns={[
          {title: '运行', dataIndex: 'name', ellipsis: true, render: (text, row) => trim(text, 24)},
          {title: '端到端通过', dataIndex: 'e2ePassRate', width: 100, render: pct},
          {title: '抽出率', dataIndex: 'extractRecall', width: 80, render: pct},
          {title: '结论一致', dataIndex: 'conclusionAccuracy', width: 90, render: pct},
          {title: '时间', dataIndex: 'startedAt', width: 150, render: stamp},
          {title: '操作', key: 'op', width: 70, render: (_, row) =>
            <UiButton className="btn text-link" onClick={() => evalClient.e2eRun(row.id).then(d => { setView(d); setOpenRow(null); }).catch(e => toast(e.message, 'error'))}>查看</UiButton>},
        ]} rowClassName={row => row.id === run0?.id ? 'eval-io-run-active' : ''}/>
    </div>}
    {view && <div className="panel panel-body">
      <h3>逐条验收 · {trim(run0?.name, 30)}</h3>
      <Table size="small" rowKey="id" columns={resultColumns} dataSource={view.results || []}
        pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {openRow && <div className="panel panel-body">
      <div className="eval-side-head"><h3>中间产物 · {trim(openRow.clause, 40)}</h3>
        <UiButton className="btn text-link" onClick={() => setOpenRow(null)}>收起</UiButton></div>
      <Table size="small" rowKey="library" columns={[
        {title: '知识库', dataIndex: 'library', width: 120, render: libraryLabel},
        {title: '状态', dataIndex: 'status', width: 100, render: text => text || '—'},
        {title: '原因', dataIndex: 'reason', width: 160, render: text => text || '—'},
        {title: '首条相似度', dataIndex: 'similarity', width: 100, render: sim},
        {title: '首条候选', dataIndex: 'requirement', ellipsis: true, render: text => trim(text, 50)},
      ]} dataSource={detailRows} pagination={false}/>
    </div>}
    {!runs.length && <div className="panel panel-body eval-empty"><Empty description="还没有端到端评测结果"/>
      <p className="eval-muted">选一个上传了「端到端」标注的评测集，点「运行端到端评测」，用真实抽取 + 真实比对跑完整条链路，按 Excel 标准答案验收。</p></div>}
  </div>;
}

export default function EvalPage({route, toast, permissionContext}) {
  const buId = route.buId || permissionContext?.buId;
  const [activeTab, setActiveTab] = useState(() => sessionStorage.getItem('rfq.eval.tab') || 'parse');
  const [datasets, setDatasets] = useState([]);
  const [selectedIds, setSelectedIds] = useState([]);
  const [parseRuns, setParseRuns] = useState([]);
  const [parseView, setParseView] = useState(null);
  const [answerRuns, setAnswerRuns] = useState([]);
  const [answerView, setAnswerView] = useState(null);
  const [config, setConfig] = useState({model: '', endpoint: '', apiKey: '', extractPrompt: '', answerPrompt: ''});
  const [busy, setBusy] = useState({parse: false, answer: false});
  const [uploadOpen, setUploadOpen] = useState(false);
  const [upload, setUpload] = useState({name: '', document: null, sheets: {}});
  const [ioId, setIoId] = useState(null);
  const selectedKey = selectedIds.join(',');

  function loadDatasets(keepSelection) {
    evalClient.datasets(buId).then(rows => {
      setDatasets(rows);
      setSelectedIds(current => {
        const valid = keepSelection ? current.filter(id => rows.some(row => row.id === id)) : [];
        return valid.length ? valid : (rows[0] ? [rows[0].id] : []);
      });
    }).catch(error => toast(error.message, 'error'));
  }
  function loadRuns(ids, runType) {
    const setList = runType === 'answer' ? setAnswerRuns : setParseRuns;
    const setCurrent = runType === 'answer' ? setAnswerView : setParseView;
    if (!ids.length) { setList([]); setCurrent(null); return Promise.resolve(); }
    return Promise.all(ids.map(id => evalClient.runs(id, runType).catch(() => []))).then(groups => {
      const merged = groups.flat().sort((a, b) => String(b.startedAt || '').localeCompare(String(a.startedAt || '')));
      setList(merged);
      if (merged[0]) { return evalClient.run(merged[0].id).then(setCurrent); }
      setCurrent(null);
    }).catch(error => toast(error.message, 'error'));
  }
  function openRun(id, runType) {
    const setCurrent = runType === 'answer' ? setAnswerView : setParseView;
    evalClient.run(id).then(setCurrent).catch(error => toast(error.message, 'error'));
  }
  useEffect(() => { sessionStorage.setItem('rfq.eval.tab', activeTab); }, [activeTab]);
  useEffect(() => { loadDatasets(true); }, [buId]);
  useEffect(() => { loadRuns(selectedIds, 'parse'); loadRuns(selectedIds, 'answer'); }, [selectedKey]);
  useEffect(() => {
    evalClient.defaultConfig().then(defaults => setConfig(current => ({
      ...current, model: current.model || defaults.model, endpoint: current.endpoint || defaults.endpoint,
      extractPrompt: current.extractPrompt || defaults.extractPrompt, answerPrompt: current.answerPrompt || defaults.answerPrompt,
    }))).catch(() => {});
  }, []);
  function resetConfig(field) {
    evalClient.defaultConfig().then(c => setConfig(current => ({...current, [field]: c[field]}))).catch(() => {});
  }

  async function runEval(runType) {
    if (!selectedIds.length || busy[runType]) { return; }
    setBusy(current => ({...current, [runType]: true}));
    const label = `${runType === 'answer' ? 'answer' : 'parse'}-${new Date().toLocaleString('zh-CN', {hour12: false})}`;
    try {
      const created = [];
      for (const datasetId of selectedIds) {
        const name = selectedIds.length > 1 ? `${label} · ${datasets.find(d => d.id === datasetId)?.name || datasetId}` : label;
        const run = await evalClient.startRun({datasetId, name, runType, extractPrompt: config.extractPrompt,
          answerPrompt: config.answerPrompt, model: config.model, endpoint: config.endpoint, apiKey: config.apiKey});
        created.push(run);
      }
      toast(`已完成 ${created.length} 个评测集`);
      await loadRuns(selectedIds, runType);
      if (created.length) { await openRun(created[created.length - 1].id, runType); }
    } catch (error) {
      toast(error.message, 'error');
      await loadRuns(selectedIds, runType);
    } finally { setBusy(current => ({...current, [runType]: false})); }
  }

  function submitUpload() {
    const sheets = Object.entries(upload.sheets || {}).filter(([, file]) => file);
    if (!upload.name || !upload.document || !sheets.length) { toast('请填写名称、选原始文档，并至少填一行环节的 Excel', 'error'); return; }
    const form = new FormData();
    form.append('name', upload.name);
    if (buId) { form.append('buId', buId); }
    form.append('document', upload.document);
    sheets.forEach(([kind, file]) => {
      form.append('excels', file);
      form.append('kinds', kind);
    });
    evalClient.createDataset(form).then(view_ => {
      toast('评测集已创建');
      setUploadOpen(false);
      setUpload({name: '', document: null, sheets: {}});
      loadDatasets(true);
      setSelectedIds(current => [...new Set([...current, view_.dataset.id])]);
    }).catch(error => toast(error.message, 'error'));
  }

  function setSheetFile(kind, file) {
    setUpload(current => ({...current, sheets: {...current.sheets, [kind]: file}}));
  }

  function removeDataset(id) {
    evalClient.deleteDataset(id).then(() => {
      toast('评测集已删除');
      setSelectedIds(current => current.filter(item => item !== id));
      loadDatasets(true);
    }).catch(error => toast(error.message, 'error'));
  }

  function downloadTemplate(kind) {
    evalClient.template(kind).then(({filename, blob}) => {
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = filename;
      document.body.appendChild(link);
      link.click();
      link.remove();
      URL.revokeObjectURL(url);
    }).catch(error => toast(error.message, 'error'));
  }

  const parseRun = parseView?.run;
  const parseResults = parseView?.results || [];
  const answerRun = answerView?.run;
  const answerResults = answerView?.results || [];
  const datasetColumns = [
    {title: '评测集', dataIndex: 'name', ellipsis: true},
    {title: '标注数', dataIndex: 'caseCount', width: 80},
    {title: '原始文档', dataIndex: 'docName', ellipsis: true, render: text => trim(text, 40)},
    {title: '创建时间', dataIndex: 'createdAt', width: 150, render: stamp},
    {title: '操作', key: 'op', width: 170, render: (_, row) => <span className="eval-row-actions">
      <UiButton className="btn text-link" onClick={() => setIoId(row.id)}>查看标注与结果</UiButton>
      <Popconfirm title="删除该评测集及其全部运行记录？" onConfirm={() => removeDataset(row.id)}>
        <UiButton className="btn text-link">删除</UiButton>
      </Popconfirm>
    </span>},
  ];

  const parseTab = <div className="eval-observe">
    <EvalRunBar mode="parse" datasets={datasets} selectedIds={selectedIds} setSelectedIds={setSelectedIds}
      config={config} setConfig={setConfig} busy={busy.parse} onRun={() => runEval('parse')} onConfigReset={resetConfig}/>
    {parseRun && <div className="eval-metrics">
      <MetricCard label="条款召回率" value={pct(parseRun.extractRecall)} hint={`${parseRun.hitCount} / ${parseRun.caseCount} 条命中`} tone="ok"/>
      <MetricCard label="抽取精确率" value={pct(parseRun.extractPrecision)} hint="命中 / 抽出总数"/>
      <MetricCard label="原文定位率" value={pct(parseRun.locateRate)} hint="原文能在文档中找到出处的条款 / 抽出总数" tone="ok"/>
      <MetricCard label="运行状态" value={parseRun.status === 'completed' ? '完成' : parseRun.status} hint={stamp(parseRun.startedAt)}/>
      <MetricCard label="参与标注" value={parseRun.caseCount} hint="标准答案条款数"/>
    </div>}
    <RunBars runs={parseRuns} onSelect={id => openRun(id, 'parse')}/>
    {parseResults.length > 0 && <div className="panel panel-body">
      <h3>解析逐条明细 · {trim(parseRun?.name, 30)}</h3>
      <Table size="small" rowKey="id" columns={parseColumns()} dataSource={parseResults} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {parseRun?.status === 'failed' && <div className="panel panel-body eval-failed">运行失败：{parseRun.message}</div>}
    {!parseRuns.length && <div className="panel panel-body eval-empty"><Empty description="还没有解析评测结果"/>
      <p className="eval-muted">把原始 RFQ 文档交给模型按抽取 prompt 抽条款，与 Excel 标注的「条款原文」逐条比对，算条款召回率与抽取精确率；另检查每条抽取条款的原文能否在原始文档中找到出处，算原文定位率（防编造）。本环节只评解析，不生成结论。</p>
      <div className="eval-empty-steps">
        <span><b>1</b> 在「评测集管理」上传：原始文档 + 标准答案 Excel</span>
        <span><b>2</b> 这里选评测集，展开「运行配置」按需改模型或抽取 prompt</span>
        <span><b>3</b> 点「运行解析评测」，指标与明细出现在这里</span>
      </div>
      <UiButton className="btn btn-primary" onClick={() => setActiveTab('manage')}>去上传评测集</UiButton>
    </div>}
  </div>;

  const answerTab = <div className="eval-observe">
    <EvalRunBar mode="answer" datasets={datasets} selectedIds={selectedIds} setSelectedIds={setSelectedIds}
      config={config} setConfig={setConfig} busy={busy.answer} onRun={() => runEval('answer')} onConfigReset={resetConfig}/>
    {answerRun && <div className="eval-metrics">
      <MetricCard label="应答一致率" value={pct(answerRun.answerAccuracy)} hint={`${answerRun.answerHitCount} 条一致`}
        tone={answerRun.answerAccuracy != null && answerRun.answerAccuracy < 0.6 ? 'warn' : 'ok'}/>
      <MetricCard label="已比对条款" value={answerRun.answerHitCount} hint="有标准结论且模型已结论"/>
      <MetricCard label="标注总数" value={answerRun.caseCount} hint="标准答案条款数"/>
      <MetricCard label="运行状态" value={answerRun.status === 'completed' ? '完成' : answerRun.status} hint={stamp(answerRun.startedAt)}/>
    </div>}
    <RunBars runs={answerRuns} onSelect={id => openRun(id, 'answer')}/>
    {answerResults.length > 0 && <div className="panel panel-body">
      <h3>生成结论逐条明细 · {trim(answerRun?.name, 30)}</h3>
      <p className="eval-muted">应答为模型直出结论（满足 / 有条件满足 / 不满足 / 不适用 / 待确认），与标准答案结论直接比对；不依赖知识库。</p>
      <Table size="small" rowKey="id" columns={answerColumns()} dataSource={answerResults} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {answerRun?.status === 'failed' && <div className="panel panel-body eval-failed">运行失败：{answerRun.message}</div>}
    {!answerRuns.length && <div className="panel panel-body eval-empty"><Empty description="还没有结论评测结果"/>
      <p className="eval-muted">选评测集、配应答 prompt，点「运行生成结论评测」。模型直出结论与标准答案逐条比对，抽取阶段用默认 prompt 仅定位命中条款。</p>
      <div className="eval-empty-steps">
        <span><b>1</b> 标准答案 Excel 需含「参考依据」列（JSON 数组，含 source/content，原样注入模型）与「应答结论」列</span>
        <span><b>2</b> 选评测集，展开「运行配置」按需改应答 prompt</span>
        <span><b>3</b> 点「运行生成结论评测」，指标与明细出现在这里</span>
      </div>
      <UiButton className="btn btn-primary" onClick={() => setActiveTab('manage')}>去上传评测集</UiButton>
    </div>}
  </div>;

  const manageTab = <div className="panel panel-body eval-manage">
    <div className="eval-side-head">
      <h3>评测集（{datasets.length}）</h3>
      <span className="eval-head-actions">
        <Dropdown menu={{items: TEMPLATE_ITEMS, onClick: ({key}) => downloadTemplate(key)}}>
          <UiButton className="btn">下载模板</UiButton>
        </Dropdown>
        <UiButton className="btn btn-primary" onClick={() => setUploadOpen(true)}>上传评测集</UiButton>
      </span>
    </div>
    <div className="eval-stage-map">
      <div className="eval-stage-map-head"><span>评测环节</span><span>输入</span><span>标注集</span></div>
      {EVAL_STAGES.map(stage => <div className="eval-stage-map-row" key={stage.kind}>
        <span className="eval-stage-name">{stage.name}</span>
        <span>{stage.input}</span>
        <span>{stage.labelSet}</span>
      </div>)}
    </div>
    <p className="eval-muted">每个评测集 = 1 份原始 RFQ 文档（共用输入）+ 各环节的标注 Excel。上传时逐行填对应文件，不用猜归属；导出评测用项目快照，不传评测集。</p>
    {datasets.length ? <Table size="small" rowKey="id" columns={datasetColumns} dataSource={datasets} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
      : <div className="panel panel-body eval-empty"><Empty description="还没有评测集"/>
        <p className="eval-muted">点右上角「上传评测集」，选一份原始 RFQ 文档，再按环节逐行上传对应 Excel；每行右侧的「模板」按钮可下载该环节的填写模板。</p>
      </div>}
  </div>;

  return <div className="eval-page">
    <Tabs activeKey={activeTab} onChange={setActiveTab} items={[
      {key: 'parse', label: '解析评测', children: parseTab},
      {key: 'recall', label: '召回评测', children: <RecallTab toast={toast}/>},
      {key: 'answer', label: '生成结论评测', children: answerTab},
      {key: 'e2e', label: '端到端评测', children: <E2ETab datasets={datasets} config={config} toast={toast}/>},
      {key: 'export', label: '导出评测', children: <ExportTab toast={toast}/>},
      {key: 'manage', label: '评测集管理', children: manageTab},
    ]}/>
    {uploadOpen && <Modal title="上传评测集" onClose={() => setUploadOpen(false)}
        footer={<><UiButton className="btn" onClick={() => setUploadOpen(false)}>取消</UiButton>
          <UiButton className="btn btn-primary" onClick={submitUpload}>创建</UiButton></>}>
      <div className="field"><label>评测集名称<input className="input" value={upload.name} onChange={e => setUpload({...upload, name: e.target.value})}/></label></div>
      <div className="field"><label>原始 RFQ 文档（.docx / .pdf）<input type="file" accept=".docx,.pdf"
        onChange={e => setUpload({...upload, document: e.target.files?.[0] || null})}/></label></div>
      <div className="field eval-upload-stage-label"><label>各环节标注集（每行对应一个环节，按需上传）</label></div>
      <div className="eval-stage-upload">
        <div className="eval-stage-upload-head"><span>评测环节</span><span>输入</span><span>标注集（上传）</span></div>
        {EVAL_STAGES.filter(stage => stage.uploadable).map(stage => {
          const file = upload.sheets[stage.kind];
          return <div className="eval-stage-upload-row" key={stage.kind}>
            <span className="eval-stage-name">{stage.name}</span>
            <span className="eval-stage-input">{stage.input}</span>
            <span className="eval-stage-labelset">
              <span className="eval-stage-labelset-hint">{stage.labelSet}
                <UiButton className="btn text-link eval-stage-tpl" onClick={() => downloadTemplate(stage.template)}>模板</UiButton>
              </span>
              <input type="file" accept=".xlsx" onChange={e => setSheetFile(stage.kind, e.target.files?.[0] || null)}/>
              {file && <span className="eval-sheet-name" title={file.name}>✓ {file.name}</span>}
            </span>
          </div>;
        })}
      </div>
    </Modal>}
    {ioId && <DatasetIO datasetId={ioId} onClose={() => setIoId(null)} toast={toast}/>}
  </div>;
}
