import {useEffect,useRef,useState} from 'react';
import {Alert,Button,Spin} from 'antd';
import {createKnowledgeLibraryClient} from '../knowledgeLibraryClient';
import '../pages/history-knowledge.css';

const targetId='history-clause';
const validAnchor=/^(?:body\/|footnote\/|endnote\/|selection:word:)/;
const excerpt=value=>String(value||'').trim().slice(0,40);

export default function HistoryOriginalPreview({buId,documentId,row,mode:modeProp}){
 const frame=useRef(null);
 const defaultMode=row?.requirementAnchor?'requirement':'answer';
 const [selectedMode,setSelectedMode]=useState(null);
 const mode=modeProp||selectedMode||defaultMode;
 const [loading,setLoading]=useState(true),[notice,setNotice]=useState(null);
 const rawAnchor=(mode==='answer'?row?.answerAnchor:row?.requirementAnchor)||'';
 const cleanAnchor=rawAnchor.replace(/^(?:main|answer):/,'');
 const canLocate=Boolean(cleanAnchor)&&validAnchor.test(cleanAnchor);
 const fallbackAnchor=cleanAnchor.replace(/\/c\d+(?:\/\d+)?$/,'');
 const part=rawAnchor.startsWith('answer:')?'answer':'main';
 const quote=mode==='answer'?(row?.answer||''):(row?.originalText||row?.requirement||'');
 const fallbackQuote=excerpt(row?.requirement)||excerpt(row?.clauseNo);
 const title=mode==='answer'?'':row?.title||'';
 const description=mode==='answer'?'':row?.requirement||'';
 const pageNumber=Number(/:page-(\d+)(?:\/|$)/.exec(rawAnchor)?.[1]);
 const readablePath=[/\/r(\d+)/.exec(cleanAnchor)?.[1]&&`表格第 ${/\/r(\d+)/.exec(cleanAnchor)[1]} 行`,
  /\/c(\d+)/.exec(cleanAnchor)?.[1]&&`第 ${Number(/\/c(\d+)/.exec(cleanAnchor)[1])+1} 列`,
  row?.clauseNo&&`条款 ${row.clauseNo}`].filter(Boolean).join(' · ');

 useEffect(()=>{
  const viewer=frame.current;
  const abort=new AbortController();
  const origin=window.location.origin;
  const hasQuote=Boolean(quote.trim());
  let engine='',filename='',bytes=null,opened=false,configured=false,timer,documentIdValue;
  function finish(message,type='warning'){
   clearTimeout(timer);
   setLoading(false);
   setNotice(message?{message,type}:null);
  }
  function configure(request,anchor,text){
   const target={id:targetId,quote:text,title,description,editable:false,
    page:pageNumber>0?pageNumber-1:null,
    ...(engine==='wordcraft'&&anchor?{sourceRefs:[{anchor,quote:text}]}:{})};
   viewer.contentWindow.postMessage({type:engine+':review',payload:JSON.stringify({
    document:documentIdValue,request,action:'configure',
    params:{editable:false,editDocument:false,externalTools:engine==='wordcraft',targets:[target],selectedId:targetId},
   })},origin);
  }
  function receive(event){
   if(event.origin!==origin||event.source!==viewer.contentWindow||abort.signal.aborted) { return; }
   const message=event.data;
   if(message?.type===engine+':ready'&&bytes&&!opened){
    opened=true;
    viewer.contentWindow.postMessage({type:engine+':open',name:filename,bytes},origin,[bytes]);
    return;
   }
   if(message?.type===engine+':failed'){
    finish('无法预览原文，请下载原件核对。','error');
    return;
   }
   if(!opened||![engine+':reviewState',engine+':reviewResult'].includes(message?.type)) { return; }
   let payload;
   try{payload=typeof message.payload==='string'?JSON.parse(message.payload):message.payload;}
   catch{finish('无法读取原文定位结果，请在原件中核对。');return;}
   if(message.type===engine+':reviewState'&&payload?.document&&payload.fileName===filename){
    if(configured) { return; }
    configured=true;
    documentIdValue=payload.document;
    if(!hasQuote&&engine!=='wordcraft'){finish();return;}
    configure(1,canLocate?cleanAnchor:'',quote);
   }else if(message.type===engine+':reviewResult'&&configured&&payload?.request===1){
    if(!hasQuote||payload.result?.status==='matched'){finish();return;}
    const canRetry=engine==='wordcraft'&&canLocate&&fallbackAnchor
     &&(/\/c\d+(?:\/\d+)?$/.test(cleanAnchor)||quote!==fallbackQuote);
    if(canRetry&&fallbackQuote){configure(2,fallbackAnchor,fallbackQuote);return;}
    finish(`已打开原件，无法唯一定位该条款${readablePath?`（${readablePath}）`:''}，请在原文中核对。`);
   }else if(message.type===engine+':reviewResult'&&configured&&payload?.request===2){
    finish(payload.result?.status==='matched'?'':`已打开原件，无法唯一定位该条款${readablePath?`（${readablePath}）`:''}，请在原文中核对。`);
   }
  }
  window.addEventListener('message',receive);
  setLoading(true);setNotice(null);
  async function load(){
   try{
    const original=await createKnowledgeLibraryClient(buId).historyOriginal(documentId,part,{signal:abort.signal});
    filename=original.filename;
    bytes=await original.blob.arrayBuffer();
    if(abort.signal.aborted) { return; }
    engine=/\.pdf$/i.test(filename)?'pdfcraft':'wordcraft';
    timer=setTimeout(()=>finish('原文预览或定位超时，请下载原件核对。'),30000);
    viewer.src=`${import.meta.env?.BASE_URL||'/'}craft-editors/${engine}-classic/index.html?host=parent&comments=classic&readonly=1&body=0&tools=host`;
   }catch(cause){
    if(!abort.signal.aborted) { finish(cause.message,'error'); }
   }
  }
  void load();
  return()=>{abort.abort();clearTimeout(timer);window.removeEventListener('message',receive);};
 },[buId,documentId,part,cleanAnchor,canLocate,quote,fallbackAnchor,fallbackQuote,title,description,pageNumber,readablePath]);

 return <div className="history-original-preview">
  {row?.requirementAnchor&&row?.answerAnchor&&!modeProp&&<div className="history-original-mode">
   <Button size="small" type={mode==='requirement'?'primary':'default'} onClick={()=>setSelectedMode('requirement')}>定位到要求原文</Button>
   <Button size="small" type={mode==='answer'?'primary':'default'} onClick={()=>setSelectedMode('answer')}>定位到历史答复</Button>
  </div>}
  {loading&&<Spin tip="正在打开原文并定位"><div className="history-original-progress"/></Spin>}
  {notice&&<Alert showIcon {...notice}/>}
  <div className="history-original-viewport"><iframe ref={frame} title="历史 RFQ 原文"/></div>
 </div>;
}
