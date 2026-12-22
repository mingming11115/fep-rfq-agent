import {officeClauseTargets} from './officeClauseLink.js';
const fold=value=>value.trim().replace(/\s+/g,' ');
const MARKER_SPLIT=/~~[^~]*~~|\[(?:已勾选|未勾选|下拉未选|下拉选值:\s*[^\]]*)\]/g;
const LEADING_AUTO_NUM=/^\d+(?:\.\d+)*\s+/;
const CHECKBOX_CHARS=/[☐☑☒■□]/;

export function fallbackQuoteCandidates(value){
  const raw=String(value||'').trim();
  if(!raw){return [];}
  const seen=new Set([fold(raw)]);
  const out=[];
  const push=item=>{
    const cleaned=fold(String(item||'').replace(LEADING_AUTO_NUM,''));
    if(cleaned.length>=6&&!CHECKBOX_CHARS.test(cleaned)&&!seen.has(cleaned)){
      seen.add(cleaned);
      out.push(cleaned);
    }
  };
  // 1. 表格冒号/竖线拼接：优先取最长的干净单元格（跳过勾选框列）
  if(raw.includes('：')||raw.includes(' | ')){
    raw.split(/：|\s*\|\s*/).map(s=>s.trim()).sort((a,b)=>b.length-a.length).forEach(push);
  }
  // 2. 按标点分句：绕过句中 <w:del><w:ins> 修订拼接（如 500800）导致的整句失配
  raw.split(/[，。；！？\n]+/).map(s=>s.trim()).sort((a,b)=>b.length-a.length).forEach(push);
  // 3. 若句内含数字，取数字前/后最长中文子句兜底
  raw.split(/\d+(?:[.,]\d+)?/).map(s=>s.replace(/^[，。；、\s]+|[，。；、\s]+$/g,'')).sort((a,b)=>b.length-a.length).forEach(push);
  return out.slice(0,4);
}

function cleanWordCraftQuote(value,anchor=''){
  let raw=String(value||'').trim();
  if(!raw){return '';}
  // 兼容旧解析数据：表格行若带 " | " 分隔且 anchor 已精确到列 /cN，先取对应列文本。
  if(raw.includes(' | ')){
    const cols=raw.split(/\s*\|\s*/).map(s=>s.trim());
    const colMatch=/\/c(\d+)(?:\/|$)/.exec(String(anchor||''));
    if(colMatch){
      const idx=Number(colMatch[1]);
      if(idx>=0&&idx<cols.length&&cols[idx]){raw=cols[idx];}
    }
    if(raw.includes(' | ')){
      raw=cols.filter(Boolean).sort((a,b)=>b.length-a.length)[0]||raw;
    }
  }
  // 仅旧表格单元格多段拼接（anchor 精确到 /cN）才按「 / 」拆段；正文里的「SEMI S2 / S8」是原文，不能切。
  if(raw.includes(' / ')&&/\/c\d+(?:\/|$)/.test(String(anchor||''))){
    raw=raw.split(/\s+\/\s+/).map(s=>s.trim()).filter(Boolean).sort((a,b)=>b.length-a.length)[0]||raw;
  }
  const hasMarkers=MARKER_SPLIT.test(raw);
  MARKER_SPLIT.lastIndex=0;
  if(hasMarkers){
    const parts=raw.split(MARKER_SPLIT).map(s=>fold(s.replace(LEADING_AUTO_NUM,''))).filter(Boolean);
    parts.sort((a,b)=>b.length-a.length);
    return parts[0]||fold(raw.replace(MARKER_SPLIT,' '));
  }
  // 去掉 Word 自动编号前缀（如 "1.1 "），避免在 wordcraft 段落内字面失配。
  if(/^body\/\d+$/.test(String(anchor||''))&&LEADING_AUTO_NUM.test(raw)){
    return fold(raw.replace(LEADING_AUTO_NUM,''));
  }
  return raw;
}

export function craftClauseTargets(source,rows,engine,blocks=[]){
  const targets=officeClauseTargets(source,rows);
  if(engine==='pdfcraft') {
    return targets.map(target=>({...target,quote:target.anchor.locator.quote}));
  }
  if(engine!=='wordcraft') { return targets; }
  const tableQuotes=new Map(),tableRows=[],paragraphs=[];
  for(const {type,content} of blocks){
    if(!content) { continue; }
    if(type==='paragraph') { paragraphs.push(fold(content)); }
    if(type!=='table') { continue; }
    for(const line of content.split('\n')){
      const fields=line.split(' | ');
      const cells=fields.filter(cell=>cell.trim());
      if(cells.length<2) { continue; }
      // Extraction uses colons or pipes between cells. WordCraft searches across cells with spaces.
      const native=fold(cells.join(' '));
      const serialized=fold(line);
      const lastTextCell=fields.findLastIndex(cell=>cell.trim());
      const withoutTrailingEmptyCells=fold(fields.slice(0,lastTextCell+1).join(' | '));
      tableRows.push({serialized,native});
      for(const extracted of [fold(cells.join('：')),serialized,withoutTrailingEmptyCells]){
        tableQuotes.set(extracted,tableQuotes.has(extracted)&&tableQuotes.get(extracted)!==native?null:native);
      }
    }
  }
  const counts=new Map(),byId=new Map(rows.map(row=>[row.id,row]));
  for(const target of targets){const quote=fold(target.quote);counts.set(quote,(counts.get(quote)||0)+1);}
  return targets.map(target=>{
    const row=byId.get(target.id);
    if(Array.isArray(row?.sourceRefs)){
      const cleanedRefs=row.sourceRefs.map(ref=>({...ref,quote:cleanWordCraftQuote(ref.quote,ref.anchor)}));
      return {...target,quote:cleanedRefs[0]?.quote||'',sourceRefs:cleanedRefs};
    }
    const quote=fold(target.quote);
    let native=tableQuotes.get(quote);
    if(native===undefined&&quote.endsWith(' |')){
      const matches=tableRows.filter(row=>row.serialized.startsWith(quote+' '));
      if(matches.length===1) { native=matches[0].native; }
    }
    if(native&&!paragraphs.some(text=>text.includes(quote))) { return {...target,quote:native}; }
    // 正文段落里自带「：」「☒」是原文标点，整句已在原文中找到，不能当成表格拼接再拆段。
    if(!native&&paragraphs.some(text=>text.includes(quote))) { return target; }
    // 兼容表格冒号拼接 + 勾选框/下拉框导致未命中 tableQuotes 的情况：直接取最长干净单元格作为定位片段。
    if(!native&&(quote.includes('：')||CHECKBOX_CHARS.test(quote))){
      const cell=quote.split(/：|\s*\|\s*/).map(s=>fold(s)).filter(s=>s.length>=6&&!CHECKBOX_CHARS.test(s)).sort((a,b)=>b.length-a.length)[0];
      if(cell){return {...target,quote:cell};}
    }
    if(quote&&row?.title&&row?.clause&&counts.get(quote)>1){
      return {...target,quote:`${row.clause} ${row.title}\n${target.quote}`};
    }
    return target;
  });
}
