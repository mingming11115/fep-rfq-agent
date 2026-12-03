import React,{useEffect,useState} from 'react';
import {Table} from 'antd';
import {evalClient} from '../evalClient';
import {UiButton,UiInput,UiTextArea} from '../components/AntContent';
import {Modal} from '../components/ui';
import './eval-page.css';

const pct = value => value == null ? '—' : `${Math.round(value * 100)}%`;
const sim = value => value == null ? '—' : value.toFixed(2);
const trim = (text, max = 60) => {
  const value = (text || '').replace(/\s+/g, ' ').trim();
  return value.length > max ? `${value.slice(0, max)}…` : value || '—';
};

const rowKind = row => row.caseId == null ? {label: '多抽', cls: 'warn'}
  : row.extractHit ? {label: '命中', cls: 'ok'} : {label: '漏抽', cls: 'bad'};

const METRIC_BARS = [['extractRecall', '召回率'], ['extractPrecision', '精确率'], ['answerAccuracy', '应答一致']];

function MetricCard({label, value, hint, tone}) {
  return <div className="eval-metric">
    <span className="eval-metric-label">{label}</span>
    <strong className={tone ? `eval-metric-value ${tone}` : 'eval-metric-value'}>{value}</strong>
    <span className="eval-metric-hint">{hint}</span>
  </div>;
}

function RunBars({runs}) {
  const sample = runs.slice(0, 5).reverse();
  if (sample.length < 1) { return null; }
  return <div className="panel panel-body eval-bars">
    <h3>运行对比（最近 {sample.length} 次）</h3>
    <div className="eval-bars-row">
      {sample.map(run => <div key={run.id} className="eval-bars-group">
        <div className="eval-bars-columns">
          {METRIC_BARS.map(([key]) => <div key={key} className="eval-bar-track">
            <div className={`eval-bar-fill${key === 'extractPrecision' ? ' alt' : ''}`}
                 style={{height: `${Math.round((run[key] || 0) * 100)}%`}}/>
          </div>)}
        </div>
        <span className="eval-bars-name">{trim(run.name, 16)}</span>
        <span className="eval-bars-sub">{run.model || ''}</span>
      </div>)}
      <div className="eval-bars-legend">{METRIC_BARS.map(([key, label]) =>
        <span key={key} className={key === 'extractPrecision' ? 'alt' : ''}>{label}</span>)}</div>
    </div>
  </div>;
}

export default function EvalPage({route, toast, permissionContext}) {
  const buId = route.buId || permissionContext?.buId;
  const [datasets, setDatasets] = useState([]);
  const [datasetId, setDatasetId] = useState(null);
  const [runs, setRuns] = useState([]);
  const [view, setView] = useState(null);
  const [config, setConfig] = useState({model: '', endpoint: '', apiKey: '', extractPrompt: '', answerPrompt: ''});
  const [busy, setBusy] = useState(false);
  const [uploadOpen, setUploadOpen] = useState(false);
  const [upload, setUpload] = useState({name: '', document: null, excel: null});

  function loadDatasets(keepId) {
    evalClient.datasets(buId).then(rows => {
      setDatasets(rows);
      setDatasetId(current => keepId && rows.some(row => row.id === current) ? current : rows[0]?.id || null);
    }).catch(error => toast(error.message, 'error'));
  }
  function loadRuns(id) {
    if (!id) { setRuns([]); setView(null); return; }
    evalClient.runs(id).then(rows => {
      setRuns(rows);
      if (rows[0]) { return evalClient.run(rows[0].id).then(setView); }
      setView(null);
    }).catch(error => toast(error.message, 'error'));
  }
  useEffect(() => { loadDatasets(true); }, [buId]);
  useEffect(() => { loadRuns(datasetId); }, [datasetId]);
  useEffect(() => {
    evalClient.defaultConfig().then(defaults => setConfig(current => ({
      ...current, model: current.model || defaults.model, endpoint: current.endpoint || defaults.endpoint,
      extractPrompt: current.extractPrompt || defaults.extractPrompt, answerPrompt: current.answerPrompt || defaults.answerPrompt,
    }))).catch(() => {});
  }, []);

  function runEval() {
    if (!datasetId || busy) { return; }
    setBusy(true);
    evalClient.startRun({datasetId, name: `run-${new Date().toLocaleString('zh-CN', {hour12: false})}`,
      extractPrompt: config.extractPrompt, answerPrompt: config.answerPrompt,
      model: config.model, endpoint: config.endpoint, apiKey: config.apiKey})
      .then(run => { toast('评测完成'); return loadRuns(datasetId).then(() => evalClient.run(run.id).then(setView)); })
      .catch(error => toast(error.message, 'error'))
      .finally(() => setBusy(false));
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
      setDatasetId(view_.dataset.id);
    }).catch(error => toast(error.message, 'error'));
  }

  const run = view?.run;
  const results = view?.results || [];
  const columns = [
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

  return <div className="eval-page">
    <aside className="panel panel-body eval-side">
      <div className="eval-side-head">
        <h3>评测集</h3>
        <UiButton className="btn" onClick={() => setUploadOpen(true)}>上传</UiButton>
      </div>
      {datasets.map(row => <button key={row.id} type="button"
          className={`eval-card${row.id === datasetId ? ' active' : ''}`} onClick={() => setDatasetId(row.id)}>
        <strong>{row.name}</strong>
        <span>{row.caseCount} 条标注 · {row.docName}</span>
      </button>)}
      {!datasets.length && <p className="eval-muted">还没有评测集，点击「上传」创建（原始文档 + 标准 Excel）。</p>}
      <h3>运行历史</h3>
      <div className="eval-runs">
        {runs.map(row => <button key={row.id} type="button"
            className={`eval-card${view?.run?.id === row.id ? ' active' : ''}`} onClick={() => evalClient.run(row.id).then(setView).catch(error => toast(error.message, 'error'))}>
          <strong>{row.name}</strong>
          <span>{row.model} · {row.status === 'completed' ? `召回 ${pct(row.extractRecall)}` : row.status}</span>
        </button>)}
        {!runs.length && <p className="eval-muted">还没有运行记录。</p>}
      </div>
    </aside>
    <section className="eval-main">
      <div className="panel panel-body">
        <div className="eval-side-head">
          <h3>本次运行配置</h3>
          <UiButton className="btn btn-primary" disabled={!datasetId || busy} onClick={runEval}>{busy ? '评测中…' : '运行评测'}</UiButton>
        </div>
        <div className="eval-config-row">
          <label>模型<input className="input" value={config.model} onChange={e => setConfig({...config, model: e.target.value})} placeholder="例如 deepseek-chat"/></label>
          <label>端点 URL<input className="input" value={config.endpoint} onChange={e => setConfig({...config, endpoint: e.target.value})} placeholder="完整 Chat Completions URL"/></label>
          <label>API Key<input className="input" type="password" value={config.apiKey} onChange={e => setConfig({...config, apiKey: e.target.value})} placeholder="留空表示无需密钥"/></label>
        </div>
        <div className="eval-prompt-head"><span>抽取 prompt（决定召回率 / 精确率）</span>
          <UiButton className="btn text-link" onClick={() => evalClient.defaultConfig().then(c => setConfig({...config, extractPrompt: c.extractPrompt})).catch(() => {})}>恢复默认</UiButton></div>
        <UiTextArea rows={5} value={config.extractPrompt} onChange={e => setConfig({...config, extractPrompt: e.target.value})}/>
        <div className="eval-prompt-head"><span>应答 prompt（决定应答一致率）</span>
          <UiButton className="btn text-link" onClick={() => evalClient.defaultConfig().then(c => setConfig({...config, answerPrompt: c.answerPrompt})).catch(() => {})}>恢复默认</UiButton></div>
        <UiTextArea rows={4} value={config.answerPrompt} onChange={e => setConfig({...config, answerPrompt: e.target.value})}/>
        <p className="eval-muted">每次运行独立保存 prompt/模型快照，不影响生产链路；评测为模型直出应答，不依赖知识库。</p>
      </div>
      {run && <div className="eval-metrics">
        <MetricCard label="条款召回率" value={pct(run.extractRecall)} hint={`${run.hitCount} / ${run.caseCount} 条命中`} tone="ok"/>
        <MetricCard label="抽取精确率" value={pct(run.extractPrecision)} hint="命中 / 抽出总数"/>
        <MetricCard label="应答一致率" value={pct(run.answerAccuracy)} hint={`${run.answerHitCount} 条一致`} tone={run.answerAccuracy != null && run.answerAccuracy < 0.6 ? 'warn' : ''}/>
        <MetricCard label="运行状态" value={run.status === 'completed' ? '完成' : run.status}
          hint={run.startedAt ? new Date(run.startedAt).toLocaleString('zh-CN', {hour12: false}) : ''}/>
      </div>}
      {run && <RunBars runs={runs}/>}
      {results.length > 0 && <div className="panel panel-body">
        <h3>逐条对比明细</h3>
        <Table size="small" rowKey="id" columns={columns} dataSource={results} pagination={{pageSize: 20, hideOnSinglePage: true}}/>
      </div>}
      {run?.status === 'failed' && <div className="panel panel-body eval-failed">运行失败：{run.message}</div>}
    </section>
    {uploadOpen && <Modal title="上传评测集" onClose={() => setUploadOpen(false)}
        footer={<><UiButton className="btn" onClick={() => setUploadOpen(false)}>取消</UiButton>
          <UiButton className="btn btn-primary" onClick={submitUpload}>创建</UiButton></>}>
      <div className="field"><label>评测集名称<input className="input" value={upload.name} onChange={e => setUpload({...upload, name: e.target.value})}/></label></div>
      <div className="field"><label>原始 RFQ 文档（.docx / .pdf）<input type="file" accept=".docx,.pdf"
        onChange={e => setUpload({...upload, document: e.target.files?.[0] || null})}/></label></div>
      <div className="field"><label>标准答案 Excel（条款 / 位置 / 应答）<input type="file" accept=".xlsx"
        onChange={e => setUpload({...upload, excel: e.target.files?.[0] || null})}/></label></div>
    </Modal>}
  </div>;
}
