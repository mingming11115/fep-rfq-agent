import { UiCheckbox } from './AntContent';
import React from 'react';
import {sectionLabel} from '../documentStructure';
import {StatusBadge} from './ui';

export default function RequirementOutline({rows,selectedId,onSelect,selected=[],onCheck,isCheckable=()=>true,checkTitle=()=>'',getStatusLabel=row=>row.status,onConfirmSection,onMergeSection,busy=false}){
  const groups=[];
  for(const row of rows){
    const label=sectionLabel(row);
    const last=groups.at(-1);
    if(last&&last.label===label) { last.items.push(row); }
    else { groups.push({label,items:[row]}); }
  }
  return <nav className="source-outline" aria-label="原文目录">{groups.map(group=>{
    const confirmable=group.items.filter(item=>item.status!=='已确认'&&isCheckable(item));
    return <React.Fragment key={group.label+':'+group.items[0].id}>
      <div className="source-outline-section">
        <h3>{group.label}<span>（{group.items.length}）</span></h3>
        <span className="source-outline-section-actions">
          {onConfirmSection&&confirmable.length>0&&<button type="button" className="source-outline-group-btn" disabled={busy} title={`将本节 ${confirmable.length} 条未确认项统一标记 Comply 并放行`} onClick={()=>onConfirmSection(confirmable,group.label)}>整组放行</button>}
          {onMergeSection&&group.items.length>=2&&<button type="button" className="source-outline-group-btn" disabled={busy} title={`将本节 ${group.items.length} 条合并为 1 条`} onClick={()=>onMergeSection(group.items,group.label)}>合并整组</button>}
        </span>
      </div>
      {group.items.map(r=><div key={r.id} className={r.id===selectedId?'active':''}>{onCheck&&<UiCheckbox type="checkbox" aria-label={`选择条款 ${r.clause||'无编号'} ${r.title}`} checked={selected.includes(r.id)} disabled={!isCheckable(r)} title={checkTitle(r)} onChange={e=>onCheck(r.id,e.target.checked)}/>}<button onClick={()=>onSelect(r)}><span>{r.clause||'无编号'} <StatusBadge status={getStatusLabel(r)}/></span><strong>{r.title}</strong></button></div>)}
    </React.Fragment>;
  })}{!rows.length&&<p className="muted">当前筛选下暂无条款。</p>}</nav>;
}
