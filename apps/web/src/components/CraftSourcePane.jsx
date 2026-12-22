import React,{useEffect,useRef,useState} from 'react';
import {Alert,Button,Dropdown,Empty,Spin} from 'antd';
import {FullscreenOutlined,FullscreenExitOutlined} from '@ant-design/icons';
import {Check,FileText,MoreHorizontal,Pencil,Plus,Upload,X} from './icons';
import {craftRequest,craftSourceKey,craftDemoAsset,loadCraftDemo,uploadCraftFile,importOfficeReview,assertCraftSource,createCraftSaveQueue,saveCraftReview,downloadCraftFile,downloadCraftBlob,supportsCraft} from '../craftClient';
import {createCraftProjectEditor} from '../craftEditorBridge';
import {importDatabaseOriginal} from '../databaseSource.js';
import {api} from '../authClient.js';
import {clampFloatingBox,matchClausesInSelection} from '../wordSelectionClauses';
import CraftResponseAdvice from './CraftResponseAdvice';
import {AnnotationFilterView} from './annotationFilterView';
import classicTemplate from '../../../../packages/craft-editors/site/classic.html?raw';
import '../../../../packages/craft-editors/site/original-comments.css';
import './onlyoffice-source.css';
import './craft-source.css';

const read=key=>{try{return JSON.parse(localStorage.getItem(key)||'null');}catch{ console.error('读取本地文档关联失败'); return null;}};
const emptyComments=[];

export default function CraftSourcePane({file,source,canManage=false,canEditBody,user,rows=[],selectedAnchor,allComments=emptyComments,people=[],canEditRow=()=>false,onProjectCommentsChange,onSelectAnchor,onSelectComment,onUnlinkedComment,activeCommentId,showResponses=true,responsePreview,onQuote,onExtractSelection,onDirectAddSelection,onSelectionBatchAction,onClauseQuickAction,activeClauseMeta,editorHandleRef,onDocumentOutlineChange,onReadAnswers,toolbar,directory}){
  const effectiveEditBody = canEditBody ?? canManage;
  const bindingKey='fep-rfq-craft-source:'+craftSourceKey(source);
  const [reference,setReference]=useState(()=>file?.craft||read(bindingKey));
  const [meta,setMeta]=useState(null),[bytes,setBytes]=useState(null),[loading,setLoading]=useState(true),[error,setError]=useState('');
  const [sourceBlocks,setSourceBlocks]=useState(null);
  const [selectionError,setSelectionError]=useState('');
  const [readingSelection,setReadingSelection]=useState(false);
  const [selectionSnapshot,setSelectionSnapshot]=useState(null);
  const [dirty,setDirty]=useState(false),[saving,setSaving]=useState(false),[expanded,setExpanded]=useState(false),[retry,setRetry]=useState(0);
  const [editorState,setEditorState]=useState({ready:false,source:{status:'waiting'},unlinked:[],conflicts:[]});
  const [locationNotice,setLocationNotice]=useState(null),[locationConfirmation,setLocationConfirmation]=useState(0),[locateRequest,setLocateRequest]=useState(null);
  const locationTimer=useRef(null);
  const [backup,setBackup]=useState(null),[frameEpoch,setFrameEpoch]=useState(0);
  const [moreOpen,setMoreOpen]=useState(false),[requestingSave,setRequestingSave]=useState(false),[saveFailed,setSaveFailed]=useState(false),[downloading,setDownloading]=useState(false),[downloadError,setDownloadError]=useState(null);
  const [freezing,setFreezing]=useState(false);
  const freezeCanvas=useRef(null),freezeTimer=useRef(null),freezeToken=useRef(0),freezePrevDoc=useRef(''),syncPending=useRef(null),syncingRef=useRef(false);
  const moreTrigger=useRef(null),saveRequest=useRef(false),downloadRequest=useRef(false);
  const frame=useRef(null),overlay=useRef(null),tools=useRef(null),picker=useRef(null),editor=useRef(null),saveQueue=useRef(null);
  const alive=useRef(true),generation=useRef(0),dirtyRef=useRef(false),pendingSaves=useRef(0),abortLoad=useRef(null),saveWaiters=useRef([]);
  const resolveSaveWaiters=ok=>{saveWaiters.current.splice(0).forEach(done=>done(ok));};
  const blockScope=JSON.stringify([file?.backendDocumentId,file?.lastRunId,file?.status,user?.id]);
  const latest=useRef();latest.current={rows,sourceBlocks:sourceBlocks?.scope===blockScope?sourceBlocks.blocks:undefined,comments:allComments,people,canEditRow,editDocument:effectiveEditBody,selectedAnchor,activeCommentId,onProjectCommentsChange,onSelectAnchor,onSelectComment,onUnlinkedComment,onReadAnswers};
  const readAnswersScope=useRef('');
  const identity=craftSourceKey(source,user?.id);
  function markDirty(){if(!alive.current) { return; } generation.current++;dirtyRef.current=true;setDirty(true);if(window.__rfqOfficeUnsaved?.key===identity) { window.__rfqOfficeUnsaved.dirty=true; }}
  function publish(update){
    const next=typeof update==='function'?update(latest.current.comments):update;
    latest.current={...latest.current,comments:next};latest.current.onProjectCommentsChange?.(update);
  }
  function remember(value){
    setReference(value);
    try{localStorage.setItem(bindingKey,JSON.stringify(value));}catch (error){ console.error('保存文档关联失败', error); setError('文件已上传，但当前浏览器未能保存关联。请保留页面并下载备份。');}
  }
  useEffect(()=>{
    alive.current=true;window.__rfqOfficeUnsaved={key:identity,sourceKey:craftSourceKey(source),dirty:false};
    const unload=event=>{if(dirtyRef.current||pendingSaves.current){event.preventDefault();event.returnValue='';}};
    window.addEventListener('beforeunload',unload);
    return()=>{alive.current=false;abortLoad.current?.abort();window.removeEventListener('beforeunload',unload);if(window.__rfqOfficeUnsaved?.key===identity) { delete window.__rfqOfficeUnsaved; }};
  },[identity]);
  useEffect(()=>{
    const abort=new AbortController();abortLoad.current=abort;setLoading(true);setError('');
    async function load(){
      try{
        let ref=reference;
        if(!ref){
          const old=file?.office||read('fep-rfq-office-source:'+craftSourceKey(source));
          if(file?.backendDocumentId) { ref=await importDatabaseOriginal(file,source,abort.signal); }
          else if(old) { ref=await importOfficeReview(old,source,abort.signal); }
          else if(craftDemoAsset(source)) { ref=await loadCraftDemo(source,abort.signal); }
          else if(file?.realSource&&file.localUrl){
            const url=new URL(file.localUrl,location.origin);
            if(url.origin===location.origin&&/\.pdf$/i.test(url.pathname)){
              const response=await fetch(url.href,{signal:abort.signal});if(!response.ok) { throw new Error('项目原始 PDF 读取失败'); }
              ref=await uploadCraftFile(new File([await response.blob()],file.name||'RFQ.pdf'),source,{signal:abort.signal});
            }
          }
          if(abort.signal.aborted) { return; }
          if(!ref){setLoading(false);return;}
          remember(ref);return;
        }
        const value=assertCraftSource(await craftRequest(`/documents/${ref.id}`,ref,{signal:abort.signal}),source);
        const binary=await craftRequest(`/documents/${ref.id}/download?kind=review`,ref,{binary:true,signal:abort.signal});
        const content=await binary.arrayBuffer();if(abort.signal.aborted) { return; }
        setMeta(value);setBytes(content);setLoading(false);
      }catch(cause){ console.error('打开 Craft 文档失败', cause); if(!abort.signal.aborted){
        if(cause.status===404&&craftDemoAsset(source)&&!dirtyRef.current&&!pendingSaves.current){
          try{const restored=await loadCraftDemo(source,abort.signal);if(!abort.signal.aborted) { remember(restored); } return;}
          catch(recoveryError){ console.error('恢复示例文档失败', recoveryError); if(abort.signal.aborted) { return; } setError(recoveryError.message);}
        }else { setError(cause.message); }
        setLoading(false);
      }}
    }
    void load();return()=>abort.abort();
  },[reference?.id,retry]);

  useEffect(()=>{
    if(meta?.fileType!=='docx'||!file?.backendDocumentId) { return; }
    let current=true;
    api.get(`/documents/${encodeURIComponent(file.backendDocumentId)}/blocks`).then(blocks=>{
      if(current&&Array.isArray(blocks)) { setSourceBlocks({scope:blockScope,blocks}); }
    }).catch(cause=>{if(current) { console.error('读取 Word 原文定位内容失败', cause); }});
    return()=>{current=false;};
  },[blockScope,meta?.fileType]);

  useEffect(()=>{
    if(!reference?.id||!meta||meta.fileType!=='docx'||!bytes||!rows?.length) { return; }
    const scope=JSON.stringify([reference.id,meta.revision]);
    if(readAnswersScope.current===scope) { return; }
    readAnswersScope.current=scope;
    const items=rows.map(row=>{
      const primaryRef=Array.isArray(row.sourceRefs)&&row.sourceRefs.length?row.sourceRefs[0]:null;
      const anchor=primaryRef?.anchor||row.sourceAnchor||'';
      const quote=primaryRef?.quote||row.originalText||row.original||row.description||'';
      return {id:row.id,anchor,quote};
    }).filter(item=>item.anchor||item.quote);
    if(!items.length) { return; }
    craftRequest(`/documents/${encodeURIComponent(reference.id)}/read-answers`,reference,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({items})})
      .then(result=>{if(alive.current&&readAnswersScope.current===scope&&Array.isArray(result?.answers)) { latest.current.onReadAnswers?.(result.answers); }})
      .catch(cause=>{console.error('读取左侧 Word 已填应答失败', cause);});
  },[reference?.id,meta?.revision,meta?.fileType,bytes,rows]);

  useEffect(()=>{
    if(!bytes||!meta||!reference||!frame.current||!overlay.current||!tools.current) { return; }
    const abort=new AbortController();
    const template=new DOMParser().parseFromString(classicTemplate,'text/html');
    overlay.current.innerHTML=template.getElementById('original-comments').innerHTML;
    tools.current.innerHTML=template.getElementById('review-tools').innerHTML;
    const engine=meta.fileType==='pdf'?'pdfcraft':'wordcraft';
    const instance=createCraftProjectEditor({frame:frame.current,root:overlay.current,tools:tools.current,source,reference,revision:meta.revision,user,engine,externalSummaries:true,
      getContext:()=>latest.current,onCommentsChange:publish,onState:value=>{if(alive.current) { setEditorState({...value,sessionKey:JSON.stringify([reference.id,frameEpoch])}); }},onError:message=>{if(alive.current) { setError(message); }},onDirty:markDirty,
      onSelectAnchor:anchor=>latest.current.onSelectAnchor?.(anchor),onSelectComment:(id,anchor,options)=>latest.current.onSelectComment?.(id,anchor,options),
      onUnlinkedComment:onUnlinkedComment?value=>latest.current.onUnlinkedComment?.(value):undefined,
      onSave:packet=>{
        if(!alive.current) { return; }
        const blob=new Blob([packet.bytes],{type:meta.fileType==='pdf'?'application/pdf':'application/vnd.openxmlformats-officedocument.wordprocessingml.document'});
        setBackup({blob,name:packet.name});
        if(!packet.review||packet.review.document!==packet.document){markDirty();setSaveFailed(true);setError('无法确认这份批阅稿的来源，已保留本地备份。请下载备份后重新打开项目原件。');resolveSaveWaiters(false);return;}
        const serial=generation.current;pendingSaves.current++;setSaving(true);setSaveFailed(false);
        return saveQueue.current.enqueue(packet.bytes,serial,{review:packet.review}).catch(cause=>{
          console.error('保存 Craft 文档失败', cause);
          if(alive.current){dirtyRef.current=true;setDirty(true);setSaveFailed(true);setError(cause.status===409?'原文件已有更新，当前修改已保留。请先下载本地备份，再重新打开最新批阅稿。':cause.message);}
          resolveSaveWaiters(false);
        }).finally(()=>{pendingSaves.current--;if(alive.current) { setSaving(pendingSaves.current>0); }});
      }});
    editor.current=instance;
    const queue=createCraftSaveQueue({reference,revision:meta.revision,getGeneration:()=>generation.current,
      persist:(ref,content,revision)=>saveCraftReview(ref,content,revision,abort.signal),
      onSaved:(saved,details)=>{
        if(!alive.current) { return; }
        setMeta(saved);instance.markSaved(saved,details.review);setError('');setSaveFailed(false);
        if(details.clean&&instance.checkpointCovers(details.review)){dirtyRef.current=false;setDirty(false);if(window.__rfqOfficeUnsaved?.key===identity) { window.__rfqOfficeUnsaved.dirty=false; } resolveSaveWaiters(true);}
        else{dirtyRef.current=true;setDirty(true);if(window.__rfqOfficeUnsaved?.key===identity) { window.__rfqOfficeUnsaved.dirty=true; } resolveSaveWaiters(false);}
      }});
    saveQueue.current=queue;
    instance.open(meta.name,bytes);
    frame.current.src=`${import.meta.env.BASE_URL}craft-editors/${engine}-classic/index.html?host=parent&comments=classic&readonly=1&body=0&tools=host&author=${encodeURIComponent(user?.name||'RFQ 用户')}`;
    return()=>{abort.abort();queue.dispose();instance.destroy();if(editor.current===instance) { editor.current=null; } if(saveQueue.current===queue) { saveQueue.current=null; }};
  },[bytes,meta?.id,reference?.id,user?.id,frameEpoch]);
  useEffect(()=>{editor.current?.refresh();},[allComments,rows,sourceBlocks,blockScope,selectedAnchor?.requirementId,activeCommentId,canEditRow,effectiveEditBody]);
  // 对外发布目录概要前按内容签名去重：编辑器回发的 documentOutline 每次都是新对象，
  // 直接发布会让父组件每轮渲染都拿到新 state，形成「refresh → onState → 发布 → 重渲染」死循环。
  const outlineSignature=JSON.stringify([craftSourceKey(source),editorState.documentOutline||null,editorState.ready,loading,Boolean(bytes),meta?.fileType||null]);
  const publishedOutlineSignature=useRef('');
  useEffect(()=>{
    if(!alive.current||publishedOutlineSignature.current===outlineSignature) { return; }
    publishedOutlineSignature.current=outlineSignature;
    onDocumentOutlineChange?.({sourceKey:craftSourceKey(source),...editorState.documentOutline,
      ready:loading?false:!bytes?true:Boolean(editorState.ready),
      supported:meta?.fileType==='docx'&&Boolean(editorState.documentOutline?.supported),
      navigateHeading:target=>{
        if(!editor.current) { return Promise.resolve(false); }
        return editor.current.navigateHeading(target).catch(cause=>{ console.error('跳转文档标题失败', cause); if(alive.current) { setError(cause.message); } return false;});
      }});
  },[outlineSignature,onDocumentOutlineChange]);

  async function attach(event){
    const original=event.target.files?.[0];event.target.value='';if(!original||!canManage) { return; }
    if(!supportsCraft(original.name)){setError('请选择 DOCX 或 PDF；旧 DOC 请先另存为 DOCX');return;}
    abortLoad.current?.abort();const abort=new AbortController();abortLoad.current=abort;setLoading(true);setError('');
    try{const value=await uploadCraftFile(original,source,{signal:abort.signal});if(alive.current&&!abort.signal.aborted) { remember(value); }}
    catch(cause){ console.error('上传 Craft 文档失败', cause); if(alive.current&&cause.name!=='AbortError'){setError(cause.message);setLoading(false);}}
  }
  function reopen(){
    if(saving||loading||saveRequest.current) { return; }
    if(dirtyRef.current&&!window.confirm('重新打开会放弃未保存的正文及未关联批注；协作记录中的批注会保留并重新同步。请先下载本地备份；仍要重新打开吗？')) { return; }
    generation.current++;dirtyRef.current=false;setDirty(false);
    if(window.__rfqOfficeUnsaved?.key===identity) { window.__rfqOfficeUnsaved.dirty=false; }
    setBytes(null);setMeta(null);setSaveFailed(false);setEditorState({ready:false,source:{status:'waiting'},unlinked:[],conflicts:[]});
    setFrameEpoch(value=>value+1);setRetry(value=>value+1);
  }
  async function saveFile(){
    if(!canSaveFile||saveRequest.current||pendingSaves.current) { return; }
    saveRequest.current=true;setRequestingSave(true);
    try{await editor.current.save();}
    catch(cause){ console.error('提交编辑器保存请求失败', cause); if(alive.current){setSaveFailed(true);setError(cause.message);} resolveSaveWaiters(false);}
    finally{saveRequest.current=false;if(alive.current) { setRequestingSave(false); }}
  }
  function retryFile(){
    if(saveFailed||backup&&dirty){void saveFile();return;}
    setError('');if(editor.current&&!editorState.ready) { setFrameEpoch(value=>value+1); } else if(editor.current) { editor.current.retry(); } else { setRetry(value=>value+1); }
  }
  async function downloadFile(kind){
    if(!canDownloadFile||downloadRequest.current) { return; }
    downloadRequest.current=true;setDownloading(true);setDownloadError(null);
    try{await downloadCraftFile({...reference,name:meta.name},kind);}
    catch(cause){ console.error('下载 Craft 文档失败', cause); if(alive.current) { setDownloadError({kind,message:cause.message}); }}
    finally{downloadRequest.current=false;if(alive.current) { setDownloading(false); }}
  }
  useEffect(()=>setMoreOpen(false),[expanded]);
  useEffect(()=>{
    if(!moreOpen) { return; }
    const element=frame.current;let owner;
    const close=()=>setMoreOpen(false);
    const unbind=()=>{owner?.removeEventListener('pointerdown',close);owner?.removeEventListener('focusin',close);};
    const bind=()=>{unbind();try{owner=element?.contentDocument;}catch (error){ console.error('访问编辑器内嵌文档失败', error); owner=null;}owner?.addEventListener('pointerdown',close);owner?.addEventListener('focusin',close);};
    bind();element?.addEventListener('load',bind);
    return()=>{unbind();element?.removeEventListener('load',bind);};
  },[moreOpen]);
  function clearLocationNotice(){window.clearTimeout(locationTimer.current);locationTimer.current=null;setLocationNotice(null);}
  async function locateClause(id=latest.current.selectedAnchor?.requirementId,sourceIndex=0){
    const instance=editor.current;
    if(!canLocate||!instance||!id||(locateRequest?.instance===instance&&locateRequest.id===id)) { return; }
    const request={instance,id,sourceIndex};setLocateRequest(request);clearLocationNotice();
    const current=()=>alive.current&&editor.current===instance&&latest.current.selectedAnchor?.requirementId===id;
    try{const result=await instance.locate(id,sourceIndex);if(current()&&result?.id===id&&result.status==='matched') { setLocationConfirmation(value=>value+1); }}
    catch(cause){ console.error('定位 Craft 条款失败', cause); if(current()) { setError(cause.message); }}
    finally{if(alive.current) { setLocateRequest(value=>value===request?null:value); }}
  }
  const targetId=selectedAnchor?.requirementId;
  const sourceStatus=targetId&&editorState.source?.selectedId===targetId?editorState.source.status||'waiting':'waiting';
  const locationKey=JSON.stringify([identity,reference?.id,targetId,frameEpoch]);
  const canLocate=Boolean(reference&&bytes&&!loading&&editorState.ready&&editorState.sessionKey===JSON.stringify([reference.id,frameEpoch])&&targetId);
  const locating=Boolean(locateRequest&&locateRequest.id===targetId&&locateRequest.instance===editor.current);
  useEffect(()=>{
    if(!canLocate||sourceStatus!=='matched'){setLocationNotice(null);return;}
    const notice={key:locationKey};setLocationNotice(notice);
    const timer=window.setTimeout(()=>{if(locationTimer.current===timer) { locationTimer.current=null; } setLocationNotice(value=>value===notice?null:value);},2000);
    locationTimer.current=timer;
    return()=>{window.clearTimeout(timer);if(locationTimer.current===timer) { locationTimer.current=null; }};
  },[canLocate,sourceStatus,locationKey,locationConfirmation]);
  const showLocationNotice=canLocate&&sourceStatus!=='waiting'&&(sourceStatus!=='matched'||!locating&&locationNotice?.key===locationKey);
  const canSaveFile=Boolean(reference&&bytes&&!loading&&editorState.ready&&editorState.sessionKey===JSON.stringify([reference.id,frameEpoch])&&(effectiveEditBody||rows.some(row=>canEditRow(row))));
  const canDownloadFile=Boolean(reference&&meta&&!loading);
  const fileState=loading?'loading':!reference?'missing':!bytes?'unopened':saving||requestingSave?'saving':saveFailed?'failed':dirty?'dirty':'saved';
  const fileStateText={loading:'文件加载中',missing:'未关联原件',unopened:'文件未打开',saving:'文件保存中',failed:'文件保存失败',dirty:'文件未保存',saved:'文件已保存'}[fileState];
  const fileName=meta?.name||reference?.name||file?.name||'客户原文件';
  const accessText=effectiveEditBody?'可编辑原文':rows.some(row=>canEditRow(row))?'条款批注':'只读';
  const locationText={waiting:'正在连接原文定位…',matched:'已定位当前条款 · 原文与卡片联动',page:'已跳转来源页 · 请核对条款位置',missing:'未找到唯一原文，请核对文件和条款内容',ambiguous:'原文有多处匹配，请核对条款位置',unsupported:'当前原文暂不支持定位'}[sourceStatus]||'正在定位条款…';
  const canExtractSelection=Boolean(onExtractSelection&&reference&&editorState.hasTextSelection
    &&editorState.sessionKey===JSON.stringify([reference.id,frameEpoch]));
  const hasSelectionOverlayActions=Boolean(reference&&editorState.hasTextSelection&&editorState.selectionRect
    &&editorState.sessionKey===JSON.stringify([reference.id,frameEpoch])
    &&(onDirectAddSelection||onExtractSelection||onSelectionBatchAction));
  const showFormatToolbarControl=Boolean(canEditBody&&meta?.fileType==='docx'&&editorState.editorToolsControlled);

  function captureFreezeFrame(){
    const overlayCanvas=freezeCanvas.current;
    const sourceCanvas=frame.current?.contentDocument?.getElementById('wordcraft_canvas');
    if(!overlayCanvas||!sourceCanvas||!sourceCanvas.width||!sourceCanvas.height){return false;}
    try{
      overlayCanvas.width=sourceCanvas.width;
      overlayCanvas.height=sourceCanvas.height;
      const ctx=overlayCanvas.getContext('2d');
      ctx.clearRect(0,0,overlayCanvas.width,overlayCanvas.height);
      ctx.drawImage(sourceCanvas,0,0,overlayCanvas.width,overlayCanvas.height);
      // 同步显示冻结画布，避免在 React 下一帧渲染前 wordcraft:open 已清空画布闪出页首。
      overlayCanvas.hidden=false;
      window.clearTimeout(freezeTimer.current);
      freezeToken.current++;
      freezePrevDoc.current=editorState.documentOutline?.document||'';
      setFreezing(true);
      // 兜底释放：最多冻结 900ms，避免任何异常情况下画面卡住。
      const token=freezeToken.current;
      freezeTimer.current=window.setTimeout(()=>{if(alive.current&&freezeToken.current===token){setFreezing(false);}},900);
      return true;
    }catch{return false;}
  }
  function releaseFreezeFrame(){
    if(!freezing){return;}
    const token=freezeToken.current;
    window.clearTimeout(freezeTimer.current);
    // 等 2 帧确保 wordcraft 已把新文档滚回当前条款并完成 WebGL 绘制后再揭开冻结层。
    requestAnimationFrame(()=>requestAnimationFrame(()=>{
      if(alive.current&&freezeToken.current===token){setFreezing(false);}
    }));
  }
  useEffect(()=>{
    const currentDoc=editorState.documentOutline?.document||'';
    if(freezing&&currentDoc&&currentDoc!==freezePrevDoc.current&&editorState.ready&&editorState.geometry?.status==='matched'&&editorState.geometry?.selectedId===selectedAnchor?.requirementId){
      releaseFreezeFrame();
    }
  },[freezing,editorState.documentOutline?.document,editorState.ready,editorState.geometry?.status,editorState.geometry?.selectedId,editorState.geometry?.ranges,selectedAnchor?.requirementId]);

  useEffect(()=>{
    if(!editorHandleRef) { return; }
    async function runSync(answers){
      if(!alive.current||!reference?.id||meta?.fileType!=='docx'||!Array.isArray(answers)||!answers.length) { return null; }
      if(syncingRef.current){syncPending.current=answers;return null;}
      syncingRef.current=true;
      try{
        let currentAnswers=answers,lastMeta=null;
        while(currentAnswers&&alive.current){
          syncPending.current=null;
          if(dirtyRef.current||pendingSaves.current>0){
            const ok=await editorHandleRef.current?.saveIfDirty?.();
            if(!ok||!alive.current) { return lastMeta; }
          }
          const nextMeta=await craftRequest(`/documents/${encodeURIComponent(reference.id)}/sync-answers`,reference,{
            method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({answers:currentAnswers}),
          });
          lastMeta=nextMeta;
          if(!alive.current) { return lastMeta; }
          if(nextMeta&&nextMeta.revision!==meta?.revision&&(nextMeta.syncedCount==null||nextMeta.syncedCount>0)){
            const binary=await craftRequest(`/documents/${encodeURIComponent(reference.id)}/download?kind=review`,reference,{binary:true});
            const content=await binary.arrayBuffer();
            if(alive.current){
              saveQueue.current?.syncRevision(nextMeta.revision);
              setMeta(nextMeta);
              captureFreezeFrame();
              if(!editor.current?.reloadBytes(nextMeta.name||meta?.name||reference.name,content,nextMeta.revision)){
                setFreezing(false);
                setBytes(content);
              }
            }
          }
          currentAnswers=syncPending.current;
        }
        return lastMeta;
      }catch(cause){
        console.error('同步应答到左侧 Word 原件失败', cause);
        setFreezing(false);
        return null;
      }finally{
        syncingRef.current=false;
      }
    }
    editorHandleRef.current={
      isDirty:()=>dirtyRef.current||pendingSaves.current>0,
      saveIfDirty:async()=>{
        if(!dirtyRef.current&&!pendingSaves.current) { return true; }
        if(!canSaveFile||!editor.current) { return false; }
        const settled=new Promise(resolve=>{
          const timer=window.setTimeout(()=>resolve(!dirtyRef.current&&!pendingSaves.current),10000);
          saveWaiters.current.push(ok=>{window.clearTimeout(timer);resolve(ok);});
        });
        await saveFile();
        if(!dirtyRef.current&&!pendingSaves.current) { return true; }
        return settled;
      },
      syncAnswers:runSync,
    };
    return()=>{ if(editorHandleRef.current) { editorHandleRef.current=null; } };
  },[editorHandleRef,canSaveFile,reference?.id,reference?.access,meta?.fileType,meta?.revision]);

  useEffect(()=>{
    if(!hasSelectionOverlayActions||!editor.current){
      setSelectionSnapshot(null);
      return;
    }
    let cancelled=false;
    const instance=editor.current;
    const timer=window.setTimeout(async()=>{
      try{
        const selection=await instance.readSelection();
        if(cancelled||!alive.current||editor.current!==instance) { return; }
        const matchedRows=matchClausesInSelection(latest.current.rows,selection?.text||'');
        setSelectionSnapshot({selection,matchedRows});
      }catch{
        if(!cancelled&&alive.current) { setSelectionSnapshot(null); }
      }
    },180);
    return()=>{cancelled=true;window.clearTimeout(timer);};
  },[hasSelectionOverlayActions,editorState.selectionRect?.x,editorState.selectionRect?.y,editorState.selectionRect?.w,editorState.selectionRect?.h,rows.length]);

  async function toggleEditorTools(){
    if(!editor.current||!editorState.editorToolsControlled) { return; }
    try{await editor.current.setEditorTools(!editorState.editorToolsVisible);}
    catch(cause){if(alive.current) { setError(cause.message); }}
  }
  async function extractSelection(){
    const instance=editor.current;
    if(!instance||!canExtractSelection||readingSelection) { return; }
    setSelectionError('');
    setReadingSelection(true);
    try{
      const selection=await instance.readSelection();
      if(alive.current&&editor.current===instance) { onExtractSelection(selection); }
    }catch(cause){
      if(alive.current&&editor.current===instance) { setSelectionError('无法读取选中的原文，请重新选择。'); }
    }finally{
      if(alive.current) { setReadingSelection(false); }
    }
  }
  async function directAddSelection(){
    const instance=editor.current;
    if(!instance||!onDirectAddSelection||readingSelection) { return; }
    setSelectionError('');
    setReadingSelection(true);
    try{
      const selection=selectionSnapshot?.selection||await instance.readSelection();
      if(alive.current&&editor.current===instance) { await onDirectAddSelection(selection); }
    }catch(cause){
      if(alive.current&&editor.current===instance) { setSelectionError(cause?.message||'无法读取选中的原文，请重新选择。'); }
    }finally{
      if(alive.current) { setReadingSelection(false); }
    }
  }
  const selectionMatchedRows=selectionSnapshot?.matchedRows||[];
  const selectionBubblePos=hasSelectionOverlayActions
    ? clampFloatingBox(editorState.selectionRect,editorState.geometry?.clip,{width:selectionMatchedRows.length>=2?320:340,height:38})
    : null;
  return <section className={`office-source craft-source detail-source ${expanded?'office-source-expanded':''}${selectionBubblePos?' craft-has-selection-bubble':''}`} aria-label="Word / PDF 原文件批阅">
    <link rel="stylesheet" href={`${import.meta.env.BASE_URL}word-comments.css`} precedence="craft-comments"/>
    <div className={`office-toolbar ${toolbar?'rfq-document-toolbar':''}`} role={toolbar?'toolbar':undefined} aria-label={toolbar?'文档工具栏':undefined}>
      {toolbar?<div className="office-title rfq-document-identity"><div className="rfq-document-file">{toolbar.fileSelector}</div>{toolbar.fileAction}<span className="rfq-document-version">{source.sourceVersion}</span><small className={`rfq-file-state is-${fileState}`} role="status" aria-label="文件保存状态" title={`${fileStateText} · 批阅副本 · ${accessText} · ${fileName}`}><i aria-hidden="true"/><span className="rfq-file-state-label">{fileStateText}</span></small></div>:<div className="office-title"><FileText size={17}/><div><strong>{fileName}</strong><small role="status">批阅副本 · {accessText} · 批注与协作记录联动{saving?' · 保存中':dirty?' · 有未保存修改':''}</small></div></div>}
      <div className="office-actions">{toolbar?.actions}{showFormatToolbarControl&&<Button size="small" type={editorState.editorToolsVisible?'primary':'default'} aria-label="Word 格式工具栏" title={editorState.editorToolsVisible?'隐藏 Word 格式工具栏':'展开 Word 格式工具栏（表格/填空/勾选/撤销）'} icon={<Pencil size={13}/>} onClick={()=>void toggleEditorTools()}><span className="rfq-editor-tools-label">格式</span></Button>}<Button size="small" title={expanded?'还原原文件区':'放大原文件区'} aria-label={expanded?'还原原文件区':'放大原文件区'} onClick={()=>setExpanded(!expanded)}>{expanded?<FullscreenExitOutlined/>:<FullscreenOutlined/>}</Button>
      <Dropdown open={moreOpen} onOpenChange={setMoreOpen} trigger={['click']} placement="bottomRight" destroyOnHidden overlayClassName="rfq-file-menu" menu={{items:[{key:'save',disabled:!canSaveFile||saving||requestingSave,label:<span className="rfq-file-menu-save"><span>保存批阅稿</span><kbd>Ctrl/Cmd+S</kbd></span>},{type:'divider'},{key:'original',disabled:!canDownloadFile||downloading,label:'下载原件'},{key:'review',disabled:!canDownloadFile||downloading,label:'下载已保存批阅稿'}],onClick:({key})=>{setMoreOpen(false);if(key==='save') { void saveFile(); } else { void downloadFile(key); }},onKeyDown:event=>{if(event.key==='Escape'){event.preventDefault();event.stopPropagation();setMoreOpen(false);moreTrigger.current?.focus();}}}}><Button ref={moreTrigger} size="small" aria-label="更多文件操作" title="更多" aria-haspopup="menu" aria-expanded={moreOpen} icon={<MoreHorizontal size={14}/>}/></Dropdown></div>
    </div>
    {directory}
    {selectionError&&<Alert type="error" showIcon message={selectionError} closable onClose={()=>setSelectionError('')}/>}
    {downloadError&&<Alert type="error" showIcon message={downloadError.message} action={<Button size="small" disabled={downloading||!canDownloadFile} onClick={()=>downloadFile(downloadError.kind)}>重试下载</Button>}/>}
    {error&&<Alert type="error" showIcon message={error} action={<div className="office-actions">{backup&&dirty&&<><Button size="small" onClick={()=>downloadCraftBlob(backup.blob,backup.name)}>下载本地备份</Button><Button size="small" disabled={saving||requestingSave||loading} onClick={reopen}>重新打开</Button></>}<Button size="small" disabled={saving||requestingSave||Boolean((saveFailed||backup&&dirty)&&!canSaveFile)} onClick={retryFile}>重试</Button></div>}/>}
    {!!editorState.conflicts?.length&&<Alert type="warning" showIcon message="部分批注两边都有新修改，已保留内容，请核对后再保存。"/>}
    <div className="craft-native-workspace" hidden={!bytes}>
      <AnnotationFilterView.Provider value={Boolean(bytes)}>
      <div className="word-classic-document review-tools" ref={tools}/>
      <div className="craft-editor-and-advice">
      <div className="craft-editor-viewport">
        <iframe key={frameEpoch} ref={frame} title={meta?.fileType==='pdf'?'PDF 原文与统一批注':'Word 原文与统一批注'} allow="fullscreen; clipboard-read; clipboard-write"/>
        <canvas ref={freezeCanvas} className="craft-freeze-overlay" hidden={!freezing} aria-hidden="true"/>
        <div className="word-classic-document original-comments" ref={overlay}/>
        {selectionBubblePos&&<div className="rfq-word-selection-bubble" role="toolbar" aria-label="文档划选快捷操作" style={{left:selectionBubblePos.left+'px',top:selectionBubblePos.top+'px'}} onMouseDown={event=>event.preventDefault()}>
          {selectionMatchedRows.length>=2&&onSelectionBatchAction?<>
            <span className="rfq-word-selection-count">已框中 {selectionMatchedRows.length} 条</span>
            <Button size="small" type="primary" onClick={()=>onSelectionBatchAction('confirm',selectionMatchedRows)}>批量确认</Button>
            {canManage&&<Button size="small" onClick={()=>onSelectionBatchAction('exclude',selectionMatchedRows)}>无需应答</Button>}
          </>:<>
            {onDirectAddSelection&&<Button size="small" type="primary" loading={readingSelection} icon={<Plus size={12}/>} onClick={()=>void directAddSelection()}>直接设为条款</Button>}
            {onExtractSelection&&<Button size="small" loading={readingSelection} onClick={()=>void extractSelection()}>AI 拆解</Button>}
            {onClauseQuickAction&&activeClauseMeta&&<>
              <button type="button" className={`rfq-gutter-btn is-confirm${activeClauseMeta.confirmed?' is-done':''}`} disabled={!activeClauseMeta.canConfirm||activeClauseMeta.busy} title={activeClauseMeta.confirmed?'本条已确认放行':activeClauseMeta.canConfirm?'签字放行本条（确认）':'当前账号无本条确认权限'} aria-label="确认放行本条" onClick={()=>onClauseQuickAction('confirm')}><Check size={13}/></button>
              {activeClauseMeta.canExclude&&<button type="button" className="rfq-gutter-btn is-danger" disabled={activeClauseMeta.busy} title="标为无需应答（移出待处理）" aria-label="标为无需应答" onClick={()=>onClauseQuickAction('exclude')}><X size={13}/></button>}
            </>}
          </>}
        </div>}
        {!editorState.ready&&!error&&<div className="office-loading"><Spin/><span>正在打开原文件…</span></div>}
        {showLocationNotice&&<div className="office-clause-status craft-location-notice" data-clause-status={sourceStatus} aria-label="定位结果">
          <span role="status">{locationText}</span>
          {sourceStatus!=='matched'&&<div className="office-actions"><Button size="small" disabled={locating} loading={locating} onClick={()=>locateClause()}>重新定位</Button></div>}
        </div>}
      </div>
      <CraftResponseAdvice key={craftSourceKey(source)} showResponses={showResponses} nativeNotes={editorState.nativeNotes} nativeActiveId={editorState.nativeActiveId} onOpenNativeComment={key=>editor.current?.openFileComment(key,{locate:true})} rows={rows} responsePreview={responsePreview} activeId={selectedAnchor?.requirementId} geometry={editorState.geometry} frame={frame} onSelectAnchor={anchor=>{const allowed=onSelectAnchor?.(anchor);if(allowed!==false&&editorState.ready) { void locateClause(anchor.requirementId); } return allowed;}} onQuote={onQuote} canEditRow={canEditRow}/>
      </div>
      </AnnotationFilterView.Provider>
    </div>
    {!bytes&&(loading?<div className="office-missing"><Spin/><p>正在读取项目原件…</p></div>:<div className="office-missing"><Empty description="尚未关联原文件"/><p>上传对应 DOCX / PDF 后，可在这里批阅并同步协作记录。</p>{canManage?<Button type="primary" icon={<Upload size={15}/>} onClick={()=>picker.current?.click()}>上传对应原文件</Button>:<p>请由项目 SR 关联原件。</p>}</div>)}
    <input ref={picker} type="file" accept=".docx,.pdf" hidden aria-label="上传对应原文件" onChange={attach}/>
  </section>;
}
