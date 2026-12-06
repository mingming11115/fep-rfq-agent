import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Empty, Table, Tooltip} from 'antd';
import {monitorClient} from '../monitorClient';
import {PageHeading, UiButton} from '../components/AntContent';
import {Activity, RefreshCw} from '../components/icons';
import './monitor-page.css';

const POLL_MS = 30000;
const STAGE_LABEL = {
  DRAFT: '待上传', PARSING: '解析比对中', REVIEWING: '评审确认中',
  APPROVED: '审批完成', EXPORTED: '已导出', CANCELLED: '已归档',
};
const STATUS_LABEL = {
  COMPLETED: '完成', PARTIAL: '部分完成', FAILED: '失败', RUNNING: '进行中',
};
const fmtTime = value => value ? new Date(value).toLocaleString('zh-CN', {hour12: false}) : '—';
const num = value => value == null ? '—' : Number(value).toLocaleString('zh-CN');

function MetricCard({label, value, unit, hint, Icon, tone}) {
  return <div className="monitor-metric">
    <span className={`monitor-metric-icon${tone ? ' ' + tone : ''}`}><Icon size={17}/></span>
    <div className="monitor-metric-body">
      <span className="monitor-metric-label">{label}</span>
      <strong className="monitor-metric-value">{value}<small>{unit}</small></strong>
      {hint && <span className="monitor-metric-hint">{hint}</span>}
    </div>
  </div>;
}

function BusinessCard({label, rate, part, total, tone, tip}) {
  return <div className="monitor-biz-card">
    <Tooltip title={tip}>
      <span className="monitor-biz-label">{label}</span>
    </Tooltip>
    <strong className={`monitor-biz-rate ${tone || ''}`}>{num(rate)}<small>%</small></strong>
    <div className="monitor-biz-track"><span className={tone || ''} style={{width: `${Math.min(100, Math.max(0, Number(rate) || 0))}%`}}/></div>
    <span className="monitor-biz-sub">{num(part)} / {num(total)}</span>
  </div>;
}

function MiniBars({rows}) {
  const data = (rows || []).slice(-14);
  if (!data.length) { return <p className="monitor-muted">近 14 天没有解析记录。</p>; }
  const max = Math.max(1, ...data.map(row => Number(row.total) || 0));
  return <div className="monitor-bars">
    {data.map(row => {
      const total = Number(row.total) || 0;
      const failed = Number(row.failed) || 0;
      const success = Number(row.success) || 0;
      return <Tooltip key={row.day} title={`${row.day} · 共 ${total} 次（成功 ${success} / 失败 ${failed}）`}>
        <div className="monitor-bar-col">
          <div className="monitor-bar-stack" style={{height: `${Math.max(4, total / max * 100)}%`}}>
            <span className="monitor-bar-success" style={{flex: success || 0.0001}}/>
            {failed > 0 && <span className="monitor-bar-failed" style={{flex: failed}}/>}
          </div>
          <span className="monitor-bar-day">{String(row.day).slice(5)}</span>
        </div>
      </Tooltip>;
    })}
  </div>;
}

function Distribution({rows, labelOf}) {
  const data = (rows || []).filter(row => Number(row.value) > 0);
  const total = data.reduce((sum, row) => sum + Number(row.value), 0);
  if (!total) { return <p className="monitor-muted">暂无分布数据。</p>; }
  return <div className="monitor-dist">
    {data.map(row => <div className="monitor-dist-row" key={row.name}>
      <span className="monitor-dist-name">{labelOf(row.name)}</span>
      <div className="monitor-dist-track"><span style={{width: `${Number(row.value) / total * 100}%`}}/></div>
      <span className="monitor-dist-value">{row.value}</span>
    </div>)}
  </div>;
}

export default function PlatformMonitorPage({toast}) {
  const [snapshot, setSnapshot] = useState(null);
  const [loading, setLoading] = useState(false);
  const [polling, setPolling] = useState(true);
  const [updatedAt, setUpdatedAt] = useState(null);
  const timer = useRef(null);

  const load = useCallback(async (silent = false) => {
    if (!silent) { setLoading(true); }
    try {
      const data = await monitorClient.overview();
      setSnapshot(data);
      setUpdatedAt(new Date());
    } catch (error) {
      if (!silent) { toast?.(error.message, 'error'); }
    } finally {
      setLoading(false);
    }
  }, [toast]);

  useEffect(() => {
    load(true);
    return () => clearInterval(timer.current);
  }, [load]);

  useEffect(() => {
    clearInterval(timer.current);
    if (polling) { timer.current = setInterval(() => load(true), POLL_MS); }
    return () => clearInterval(timer.current);
  }, [polling, load]);

  const o = snapshot?.overview || {};
  const runColumns = [
    {title: '项目 / 文档', key: 'doc', ellipsis: true,
      render: (_, row) => <div className="monitor-cell-stack"><strong>{row.projectName || '—'}</strong><small>{row.documentName || row.documentId || '—'}</small></div>},
    {title: '状态', dataIndex: 'status', width: 92,
      render: value => <span className={`monitor-tag monitor-tag-${String(value).toLowerCase()}`}>{STATUS_LABEL[value] || value}</span>},
    {title: '条款', dataIndex: 'requirementCount', width: 64, align: 'right', render: num},
    {title: '问题', dataIndex: 'issueCount', width: 64, align: 'right', render: num},
    {title: '开始时间', dataIndex: 'startedAt', width: 150, render: fmtTime},
  ];
  const eventColumns = [
    {title: '操作', dataIndex: 'action', ellipsis: true},
    {title: '对象', dataIndex: 'objectType', width: 90, render: value => value || '—'},
    {title: '结果', dataIndex: 'result', width: 66,
      render: value => <span className={`monitor-tag ${value === '失败' ? 'monitor-tag-failed' : 'monitor-tag-completed'}`}>{value || '—'}</span>},
    {title: '时间', dataIndex: 'createdAt', width: 150, render: fmtTime},
  ];
  const userColumns = [
    {title: '用户', dataIndex: 'actorId', ellipsis: true},
    {title: '事件数', dataIndex: 'events', width: 76, align: 'right', render: num},
    {title: '失败', dataIndex: 'failed', width: 60, align: 'right', render: num},
    {title: '最近活跃', dataIndex: 'lastAt', width: 150, render: fmtTime},
  ];

  return <div className="monitor-page">
    <PageHeading title="运行监控" description="系统级运行概览，数据每 30 秒自动刷新"
      actions={<div className="monitor-actions">
        {updatedAt && <span className="monitor-updated">更新于 {updatedAt.toLocaleTimeString('zh-CN', {hour12: false})}</span>}
        <UiButton className="btn" onClick={() => setPolling(v => !v)}>{polling ? '暂停轮询' : '恢复轮询'}</UiButton>
        <UiButton className="btn btn-primary" loading={loading} onClick={() => load(false)}><RefreshCw size={13}/>刷新</UiButton>
      </div>}/>

    {!snapshot && !loading && <div className="panel panel-body"><Empty description="暂无监控数据"/></div>}
    {snapshot && <>
      {snapshot.business && <section className="panel monitor-panel monitor-business">
        <div className="monitor-panel-head"><h3>业务转化</h3><span className="monitor-muted">全平台 · 实时口径</span></div>
        <div className="monitor-biz-grid">
          <BusinessCard label="应答覆盖率" rate={snapshot.business.answerRate} part={snapshot.business.answered}
            total={snapshot.business.answerTotal} tone="info"
            tip="写了应答话术的条款数 ÷ 全部有效条款数（不含已删除）"/>
          <BusinessCard label="比对召回率" rate={snapshot.business.recallRate} part={snapshot.business.recalled}
            total={snapshot.business.compared} tone="success"
            tip="比对命中任一知识库的条款数 ÷ 做过比对的条款数"/>
          <BusinessCard label="推荐结论率" rate={snapshot.business.recommendRate} part={snapshot.business.recommended}
            total={snapshot.business.compared} tone="warn"
            tip="比对给出明确推荐结论的条款数 ÷ 做过比对的条款数"/>
          <BusinessCard label="结论采纳率" rate={snapshot.business.adoptRate} part={snapshot.business.adopted}
            total={snapshot.business.adoptBase} tone="info"
            tip="确认结论与推荐结论一致的条款数 ÷ 已确认且给出推荐结论的条款数"/>
        </div>
      </section>}

      <div className="monitor-metrics">
        <MetricCard label="进行中解析" value={num(o.runRunning)} unit="项" hint={`近 7 天 ${num(o.runLast7d)} 次`} Icon={Activity} tone="primary"/>
        <MetricCard label="解析成功率" value={o.runSuccessRate == null ? '—' : o.runSuccessRate} unit="%" hint={`成功 ${num(o.runSuccess)} / 共 ${num(o.runTotal)}`} Icon={Activity} tone="ok"/>
        <MetricCard label="活跃项目" value={num(o.projectActive)} unit="个" hint={`累计 ${num(o.projectTotal)} · 归档 ${num(o.projectArchived)}`} Icon={Activity}/>
        <MetricCard label="需求条款" value={num(o.requirementVisible)} unit="条" hint={`已排除 ${num(o.requirementExcluded)}`} Icon={Activity}/>
        <MetricCard label="近 7 天活跃用户" value={num(o.activeUsers)} unit="人" hint={`事件 ${num(o.totalEvents)} · 失败 ${num(o.failedEvents)}`} Icon={Activity}/>
        <MetricCard label="平均解析耗时" value={o.runAvgSeconds == null ? '—' : o.runAvgSeconds} unit="秒" hint="已完成运行均值" Icon={Activity}/>
      </div>

      <div className="monitor-grid">
        <section className="panel monitor-panel">
          <div className="monitor-panel-head"><h3>解析任务趋势</h3><span className="monitor-muted">近 14 天</span></div>
          <MiniBars rows={snapshot.trend}/>
          <div className="monitor-legend"><span><i className="monitor-dot monitor-dot-ok"/>成功</span><span><i className="monitor-dot monitor-dot-failed"/>失败</span></div>
        </section>
        <section className="panel monitor-panel">
          <div className="monitor-panel-head"><h3>项目阶段分布</h3><span className="monitor-muted">按当前项目</span></div>
          <Distribution rows={snapshot.stages} labelOf={name => STAGE_LABEL[name] || name}/>
        </section>
      </div>

      <section className="panel monitor-panel">
        <div className="monitor-panel-head"><h3>最近解析运行</h3><span className="monitor-muted">最近 {snapshot.recentRuns?.length || 0} 次</span></div>
        <Table size="small" rowKey="id" dataSource={snapshot.recentRuns || []} columns={runColumns}
          pagination={false} scroll={{x: 620}} locale={{emptyText: '暂无解析运行'}}/>
      </section>

      <div className="monitor-grid">
        <section className="panel monitor-panel">
          <div className="monitor-panel-head"><h3>活跃用户</h3><span className="monitor-muted">近 7 天</span></div>
          <Table size="small" rowKey="actorId" dataSource={snapshot.activeUsers || []} columns={userColumns}
            pagination={false} scroll={{x: 420}} locale={{emptyText: '暂无活跃记录'}}/>
        </section>
        <section className="panel monitor-panel">
          <div className="monitor-panel-head"><h3>最近审计事件</h3><span className="monitor-muted">最近 {snapshot.recentEvents?.length || 0} 条</span></div>
          <Table size="small" rowKey="id" dataSource={snapshot.recentEvents || []} columns={eventColumns}
            pagination={false} scroll={{x: 420}} locale={{emptyText: '暂无审计事件'}}/>
        </section>
      </div>

      {snapshot.buStats?.length > 0 && <section className="panel monitor-panel">
        <div className="monitor-panel-head"><h3>各事业部概览</h3></div>
        <div className="monitor-bu-grid">
          {snapshot.buStats.map(row => <div className="monitor-bu-card" key={row.buId}>
            <strong>{row.buName}</strong>
            <span>{row.projects} 个项目 · {row.requirements} 条需求</span>
          </div>)}
        </div>
      </section>}
    </>}
  </div>;
}
