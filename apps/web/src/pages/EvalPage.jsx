import React,{useEffect,useState} from 'react';
import {Collapse,Popconfirm,Select,Table,Tabs,Empty} from 'antd';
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

const rowKind = row => row.caseId == null ? {label: '多抽', cls: 'warn'}
  : row.extractHit ? {label: '命中', cls: 'ok'} : {label: '漏抽', cls: 'bad'};

const METRIC_BARS = [['extractRecall', '召回率'], ['extractPrecision', '精确率'], ['answerAccuracy', '应答一致']];

function resultColumns() {
  return [
    {title: '判定', dataIndex: 'kind', key: 'kind', width: 80,
      render: (_, row) => { const kind = rowKind(row); return <span className={`eval-tag ${kind.cls}`}>{kind.label}</span>; }},
    {title: '标准条款', dataIndex: 'clause', key: 'clause', ellipsis: true,
      render: (text, row) => row.caseId == null ? <span className="eval-muted">—（模型多抽）</span> : trim(text, 50)},
    {title: '抽取结果', dataIndex: 'extractedText', key: 'extractedText', ellipsis: true, render: text => trim(text, 50)},
    {title: '相似度', dataIndex: 'extractSimilarity', key: 'extractSimilarity', width: 80, render: sim},
    {title: '标准应答', dataIndex: 'expectedAnswer', key: 'expectedAnswer', ellipsis: true, render: text => trim(text, 40)},
    {title: '生成应答', dataIndex: 'actualAnswer', key: 'actualAnswer', ellipsis: true,
      render: (text, row) => row.caseId == null ? <span className="eval-muted">—</span> : trim(text, 40)},
    {title: '应答一致', dataIndex: 'answerHit', key: 'answerHit', width: 90,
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
            <div className={`eval-bar-fill${key === 'extractPrecision' ? ' alt' : ''}`}
                 style={{height: `${Math.round((run[key] || 0) * 100)}%`}}/>
          </div>)}
        </div>
        <span className="eval-bars-name">{trim(run.name, 16)}</span>
        <span className="eval-bars-sub">{run.model || ''}</span>
      </button>)}
      <div className="eval-bars-legend">{METRIC_BARS.map(([key, label]) =>
        <span key={key} className={key === 'extractPrecision' ? 'alt' : ''}>{label}</span>)}</div>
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
            {title: '条款', dataIndex: 'clause', ellipsis: true, render: text => trim(text, 40)},
            {title: '位置', dataIndex: 'location', ellipsis: true, render: text => trim(text, 30)},
            {title: '标准应答', dataIndex: 'expectedAnswer', ellipsis: true, render: text => trim(text, 50)},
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
          <Table size="small" rowKey="id" columns={resultColumns()} dataSource={view.results || []}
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

export default function EvalPage({route, toast, permissionContext}) {
  const buId = route.buId || permissionContext?.buId;
  const [activeTab, setActiveTab] = useState('observe');
  const [datasets, setDatasets] = useState([]);
  const [selectedIds, setSelectedIds] = useState([]);
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [config, setConfig] = useState({model: '', endpoint: '', apiKey: '', extractPrompt: '', answerPrompt: ''});
  const [busy, setBusy] = useState(false);
  const [uploadOpen, setUploadOpen] = useState(false);
  const [upload, setUpload] = useState({name: '', document: null, excel: null});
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
  function loadRuns(ids) {
    if (!ids.length) { setRuns([]); setView(null); return Promise.resolve(); }
    return Promise.all(ids.map(id => evalClient.runs(id).catch(() => []))).then(groups => {
      const merged = groups.flat().sort((a, b) => String(b.startedAt || '').localeCompare(String(a.startedAt || '')));
      setRuns(merged);
      if (merged[0]) { return evalClient.run(merged[0].id).then(setView); }
      setView(null);
    }).catch(error => toast(error.message, 'error'));
  }
  function openRun(id) {
    evalClient.run(id).then(setView).catch(error => toast(error.message, 'error'));
  }
  useEffect(() => { loadDatasets(true); }, [buId]);
  useEffect(() => { loadRuns(selectedIds); }, [selectedKey]);
  useEffect(() => {
    evalClient.defaultConfig().then(defaults => setConfig(current => ({
      ...current, model: current.model || defaults.model, endpoint: current.endpoint || defaults.endpoint,
      extractPrompt: current.extractPrompt || defaults.extractPrompt, answerPrompt: current.answerPrompt || defaults.answerPrompt,
    }))).catch(() => {});
  }, []);

  async function runEval() {
    if (!selectedIds.length || busy) { return; }
    setBusy(true);
    const label = `run-${new Date().toLocaleString('zh-CN', {hour12: false})}`;
    try {
      const created = [];
      for (const datasetId of selectedIds) {
        const name = selectedIds.length > 1 ? `${label} · ${datasets.find(d => d.id === datasetId)?.name || datasetId}` : label;
        const run = await evalClient.startRun({datasetId, name, extractPrompt: config.extractPrompt,
          answerPrompt: config.answerPrompt, model: config.model, endpoint: config.endpoint, apiKey: config.apiKey});
        created.push(run);
      }
      toast(`已完成 ${created.length} 个评测集`);
      await loadRuns(selectedIds);
      if (created.length) { await openRun(created[created.length - 1].id); }
    } catch (error) {
      toast(error.message, 'error');
      await loadRuns(selectedIds);
    } finally {
      setBusy(false);
    }
  }

  function submitUpload() {
    if (!upload.name || !upload.document || !upload.excel) { toast('请填写名称并选择两个文件', 'error'); return; }
    const form = new FormData();
    form.append('name', upload.name);
    if (buId) { form.append('buId', buId); }
    form.append('document', upload.document);
    form.append('excel', upload.excel);
    evalClient.createDataset(form).then(view_ => {
      toast('评测集已创建');
      setUploadOpen(false);
      setUpload({name: '', document: null, excel: null});
      loadDatasets(true);
      setSelectedIds(current => [...new Set([...current, view_.dataset.id])]);
    }).catch(error => toast(error.message, 'error'));
  }

  function removeDataset(id) {
    evalClient.deleteDataset(id).then(() => {
      toast('评测集已删除');
      setSelectedIds(current => current.filter(item => item !== id));
      loadDatasets(true);
    }).catch(error => toast(error.message, 'error'));
  }

  const run = view?.run;
  const results = view?.results || [];
  const datasetOptions = datasets.map(row => ({value: row.id, label: `${row.name}（${row.caseCount} 条标注）`}));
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

  const configPanel = <div className="eval-config-body">
    <div className="eval-config-row">
      <label>模型<input className="input" value={config.model} onChange={e => setConfig({...config, model: e.target.value})} placeholder="例如 deepseek-chat"/></label>
      <label>端点 URL<input className="input" value={config.endpoint} onChange={e => setConfig({...config, endpoint: e.target.value})} placeholder="完整 Chat Completions URL"/></label>
      <label>API Key<input className="input" type="password" value={config.apiKey} onChange={e => setConfig({...config, apiKey: e.target.value})} placeholder="留空表示当前环境已配置"/></label>
    </div>
    <div className="eval-prompt-head"><span>抽取 prompt（决定召回率 / 精确率）</span>
      <UiButton className="btn text-link" onClick={() => evalClient.defaultConfig().then(c => setConfig({...config, extractPrompt: c.extractPrompt})).catch(() => {})}>恢复默认</UiButton></div>
    <UiTextArea rows={5} value={config.extractPrompt} onChange={e => setConfig({...config, extractPrompt: e.target.value})}/>
    <div className="eval-prompt-head"><span>应答 prompt（决定应答一致率）</span>
      <UiButton className="btn text-link" onClick={() => evalClient.defaultConfig().then(c => setConfig({...config, answerPrompt: c.answerPrompt})).catch(() => {})}>恢复默认</UiButton></div>
    <UiTextArea rows={4} value={config.answerPrompt} onChange={e => setConfig({...config, answerPrompt: e.target.value})}/>
    <p className="eval-muted">每次运行独立保存 prompt/模型快照，不影响生产链路；评测为模型直出应答，不依赖知识库。</p>
  </div>;

  const observeTab = <div className="eval-observe">
    <div className="panel panel-body eval-run-bar">
      <label className="eval-dataset-select">评测集（可多选，一次运行覆盖全部所选）
        <Select mode="multiple" allowClear placeholder="选择评测集，可同时选多个" value={selectedIds}
          onChange={setSelectedIds} options={datasetOptions} maxTagCount="responsive"/>
      </label>
      <UiButton className="btn btn-primary" disabled={!selectedIds.length || busy} onClick={runEval}>
        {busy ? '评测中…' : `运行评测${selectedIds.length > 1 ? `（${selectedIds.length} 个）` : ''}`}</UiButton>
      <Collapse ghost size="small" items={[{key: 'config', label: '运行配置：模型 / API Key / 抽取与应答 prompt', children: configPanel}]}/>
    </div>
    {run && <div className="eval-metrics">
      <MetricCard label="条款召回率" value={pct(run.extractRecall)} hint={`${run.hitCount} / ${run.caseCount} 条命中`} tone="ok"/>
      <MetricCard label="抽取精确率" value={pct(run.extractPrecision)} hint="命中 / 抽出总数"/>
      <MetricCard label="应答一致率" value={pct(run.answerAccuracy)} hint={`${run.answerHitCount} 条一致`} tone={run.answerAccuracy != null && run.answerAccuracy < 0.6 ? 'warn' : ''}/>
      <MetricCard label="运行状态" value={run.status === 'completed' ? '完成' : run.status} hint={stamp(run.startedAt)}/>
    </div>}
    <RunBars runs={runs} onSelect={openRun}/>
    {results.length > 0 && <div className="panel panel-body">
      <h3>逐条对比明细 · {trim(run?.name, 30)}</h3>
      <Table size="small" rowKey="id" columns={resultColumns()} dataSource={results} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
    </div>}
    {run?.status === 'failed' && <div className="panel panel-body eval-failed">运行失败：{run.message}</div>}
    {!runs.length && <div className="panel panel-body eval-empty">
      <Empty description="还没有评测结果"/>
      <p className="eval-muted">评测做的事：把「原始 RFQ 文档」交给模型，按你配置的 prompt 抽条款、生成应答，再和 Excel 里标注的「条款/位置/应答」逐条比对，算出召回率、精确率、应答一致率。</p>
      <div className="eval-empty-steps">
        <span><b>1</b> 先在「评测集管理」tab 上传：原始文档 + 标准答案 Excel</span>
        <span><b>2</b> 回到这里选评测集，需要的话展开「运行配置」改模型或 prompt</span>
        <span><b>3</b> 点「运行评测」，指标和逐条明细就会显示在这里</span>
      </div>
      <UiButton className="btn btn-primary" onClick={() => setActiveTab('manage')}>去上传评测集</UiButton>
    </div>}
  </div>;

  const manageTab = <div className="panel panel-body eval-manage">
    <div className="eval-side-head">
      <h3>评测集（{datasets.length}）</h3>
      <UiButton className="btn btn-primary" onClick={() => setUploadOpen(true)}>上传评测集</UiButton>
    </div>
    <p className="eval-muted">每个评测集 = 1 份原始 RFQ 文档（.docx / .pdf，喂给模型的输入）+ 1 份标准答案 Excel（条款 / 位置 / 应答，仅用于打分）。「查看标注与结果」可分别核对原始文档、标准答案与各次运行结果。</p>
    {datasets.length ? <Table size="small" rowKey="id" columns={datasetColumns} dataSource={datasets} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
      : <div className="panel panel-body eval-empty"><Empty description="还没有评测集"/>
        <p className="eval-muted">点右上角「上传评测集」，选一份原始 RFQ 文档和填好「条款 / 位置 / 应答」的 Excel（可用 `评测/RFQ评测标注模板.xlsx`）。</p>
      </div>}
  </div>;

  return <div className="eval-page">
    <Tabs activeKey={activeTab} onChange={setActiveTab} items={[
      {key: 'observe', label: '评测观测', children: observeTab},
      {key: 'manage', label: '评测集管理', children: manageTab},
    ]}/>
    {uploadOpen && <Modal title="上传评测集" onClose={() => setUploadOpen(false)}
        footer={<><UiButton className="btn" onClick={() => setUploadOpen(false)}>取消</UiButton>
          <UiButton className="btn btn-primary" onClick={submitUpload}>创建</UiButton></>}>
      <div className="field"><label>评测集名称<input className="input" value={upload.name} onChange={e => setUpload({...upload, name: e.target.value})}/></label></div>
      <div className="field"><label>原始 RFQ 文档（.docx / .pdf）<input type="file" accept=".docx,.pdf"
        onChange={e => setUpload({...upload, document: e.target.files?.[0] || null})}/></label></div>
      <div className="field"><label>标准答案 Excel（条款 / 位置 / 应答）<input type="file" accept=".xlsx"
        onChange={e => setUpload({...upload, excel: e.target.files?.[0] || null})}/></label></div>
    </Modal>}
    {ioId && <DatasetIO datasetId={ioId} onClose={() => setIoId(null)} toast={toast}/>}
  </div>;
}
