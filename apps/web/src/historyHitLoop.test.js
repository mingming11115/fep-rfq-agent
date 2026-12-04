import assert from 'node:assert/strict';
import test from 'node:test';
import {build} from 'esbuild';
import {mkdir,readFile} from 'node:fs/promises';
import {fileURLToPath,pathToFileURL} from 'node:url';
import path from 'node:path';
import {Window} from 'happy-dom';
import React,{act} from 'react';
import {assertBusinessAction} from './taskDomain.js';

async function harness(name){
  const window=new Window({url:'http://127.0.0.1:5174',settings:{disableJavaScriptEvaluation:true,disableCSSFileLoading:true,handleDisabledFileLoadingAsSuccess:true,disableJavaScriptFileLoading:true,disableIframePageLoading:true}});
  Object.assign(globalThis,{window,document:window.document,Element:window.Element,HTMLElement:window.HTMLElement,SVGElement:window.SVGElement,ShadowRoot:window.ShadowRoot,DOMParser:window.DOMParser,CSS:window.CSS,location:window.location,localStorage:window.localStorage,getComputedStyle:window.getComputedStyle.bind(window),ResizeObserver:class{observe(){}unobserve(){}disconnect(){}},requestAnimationFrame:window.requestAnimationFrame.bind(window),cancelAnimationFrame:window.cancelAnimationFrame.bind(window),IS_REACT_ACT_ENVIRONMENT:true});
  const directory=fileURLToPath(new URL('../node_modules/.cache/',import.meta.url));await mkdir(directory,{recursive:true});const output=path.join(directory,`history-hit-loop-${name}.mjs`);
  await build({stdin:{contents:"export {ResponsePage} from './pages/ResponsePage.jsx';",resolveDir:fileURLToPath(new URL('.',import.meta.url)),loader:'jsx'},outfile:output,bundle:true,format:'esm',platform:'node',packages:'external',jsx:'automatic',loader:{'.css':'empty'},define:{'import.meta.env':'{"BASE_URL":"/"}'},plugins:[{name:'raw-template',setup(b){b.onResolve({filter:/\.html\?raw$/},args=>({path:path.resolve(args.resolveDir,args.path.slice(0,-4)),namespace:'raw'}));b.onLoad({filter:/.*/,namespace:'raw'},async args=>({contents:await readFile(args.path,'utf8'),loader:'text'}));}}]});
  const components=await import(pathToFileURL(output));const {createRoot}=await import('react-dom/client');const node=document.createElement('div');document.body.append(node);const root=createRoot(node);
  const settle=async()=>{for(let i=0;i<12;i++)await new Promise(resolve=>setTimeout(resolve,0));};
  return {...components,node,root,settle,async close(){await act(async()=>root.unmount());await window.happyDOM.cancelAsync();}};
}

test('mysql 模式历史命中自动预填结论与草稿且不陷入渲染循环',async t=>{

  const h=await harness('history-hit');
  const {ResponsePage,node,settle}=h;
  const row={id:'R1',projectId:'P',sourceFileId:'F',source:'Customer.docx',sourceVersion:'1',
    clause:'4.3',title:'试制设备精度验证',original:'要求切割精度 ≤ 50μm',conclusion:null,status:'待处理',
    version:1,backendVersion:0,sourceRequirementVersion:null,confirmationAssigneeId:'sr',confirmationAssignmentSource:'explicit'};
  const route={page:'response',projectId:'P',requirementId:'R1',fileId:'F',sourceVersion:'1'};
  const appState={dataSource:'mysql',actorId:'sr',actorRole:'SR',accountsById:{sr:{enabled:true}},
    businessUnits:[{id:'BU'}],
    buPersonnelByBuId:{BU:[{userId:'sr',roles:['SR'],enabled:true,canConfirm:true}]},
    projects:[{id:'P',name:'Project',buId:'BU',participantIds:['sr'],defaultConfirmationAssigneeId:'sr'}],
    requirementsByProject:{P:[row]},reviewsByProject:{P:[]},resourcesByBuId:{BU:{historyDocuments:[{id:'DOC-9',name:'HIST.docx',version:'v1'}]}},
    commentsByProject:{},membersByProject:{},audit:[]};
  const writes=[];
  const props={project:appState.projects[0],requirements:[row],reviews:[],route,appState,
    actorRole:'SR',actorId:'sr',
    canBusinessAction:(objectType,objectId,action='save')=>{try{assertBusinessAction(appState,{projectId:'P',objectType,objectId,action,route});return true;}catch{return false;}},
    onUpdateRequirement:(id,patch,version,choice)=>{writes.push([id,patch,version,choice]);return true;},
    onConfirm:()=>true,onAppUpdate:()=>{},navigate:()=>{},toast:()=>{},logEvent:()=>{}};
  const originalFetch=globalThis.fetch;
  globalThis.fetch=async url=>{
    if(String(url).endsWith('/match-result')) {
      return Response.json({code:0,data:{runId:'RUN-H',status:'completed',sourceRequirementVersion:0,
        result:{matchedLibrary:'history_rfq',conclusion:'有条件 Comply',knowledgeGap:false,
          stages:{history_rfq:{status:'hit',candidates:[{id:'HC-1',version:2,title:'历史条款',
            businessSimilarity:0.92,requirement:'要求切割精度 ≤ 50μm',answer:'可满足 ≤50μm',
            conditions:'以硅材料为准',documentId:'DOC-9'}]}}}}});
    }
    return Response.json({code:0,data:null});
  };
  try{
    await act(async()=>{h.root.render(React.createElement(ResponsePage,props));await settle();});
    const selected=()=>node.querySelector('[aria-label="应答结论"] input:checked')?.value;
    await settle();
    assert.equal(selected(),'有条件 Comply','结论按模型输出自动选上');
    const reply=node.querySelector('[aria-label="备注"]');
    assert.ok(reply,'选中有条件 Comply 后出现备注文本框');
    assert.match(reply.value,/可满足/,'参考答复带入备注');
  } finally { globalThis.fetch=originalFetch; await h.close(); }
});
