import test from 'node:test';
import assert from 'node:assert/strict';
import {build} from 'esbuild';
import {mkdir} from 'node:fs/promises';
import {fileURLToPath,pathToFileURL} from 'node:url';
import {Window} from 'happy-dom';
import React,{act} from 'react';

test('history candidates expand to Top-5 and preserve full source/adoption callbacks',async()=>{
  const window=new Window({url:'http://localhost',settings:{disableJavaScriptFileLoading:true,disableIframePageLoading:true}});
  Object.assign(globalThis,{window,document:window.document,localStorage:window.localStorage,sessionStorage:window.sessionStorage,
    Document:window.Document,Element:window.Element,HTMLElement:window.HTMLElement,SVGElement:window.SVGElement,
    ShadowRoot:window.ShadowRoot,getComputedStyle:window.getComputedStyle.bind(window),
    ResizeObserver:class{observe(){}unobserve(){}disconnect(){}},IS_REACT_ACT_ENVIRONMENT:true});
  localStorage.setItem('fep-rfq-auth',JSON.stringify({token:'test-token',user:{id:'reviewer'}}));
  const candidates=Array.from({length:6},(_,index)=>({
    id:`H${index+1}`,version:1,documentId:`D${index+1}`,source:`来源${index+1}.docx`,clauseNo:`3.${index+1}`,
    title:`历史候选${index+1}`,requirement:`要求${index+1}`,answer:`答复${index+1}`,
    requirementAnchor:`main:body/${index+1}`,answerAnchor:`answer:body/${index+1}`,
    diffFlags:index===0?['NUMERIC_DIFF']:[],scoreDetail:{semantic:0.9,lexical:0.8,final:0.88-index/100},
  }));
  globalThis.fetch=async()=>new Response(JSON.stringify({code:0,data:{id:'RUN',status:'completed',matchOrder:['history_rfq'],
    result:{stages:{history_rfq:{status:'hit',candidates}}}}}),{status:200});
  const cache=fileURLToPath(new URL('../node_modules/.cache/',import.meta.url));
  await mkdir(cache,{recursive:true});
  const outfile=cache+'requirement-match-panel-test.mjs';
  await build({entryPoints:[fileURLToPath(new URL('./components/RequirementMatchPanel.jsx',import.meta.url))],outfile,
    bundle:true,format:'esm',platform:'node',packages:'external',jsx:'automatic',loader:{'.css':'empty'}});
  const {default:Panel}=await import(pathToFileURL(outfile));
  const {createRoot}=await import('react-dom/client');
  const host=document.createElement('div');document.body.append(host);
  const root=createRoot(host),opened=[],adopted=[];
  const historyDocuments=candidates.map(candidate=>({id:candidate.documentId,name:candidate.source}));
  await act(async()=>{
    root.render(React.createElement(Panel,{row:{id:'REQ'},resources:{historyDocuments},canAdopt:true,
      onOpenSource:(document,candidate)=>opened.push({document,candidate}),
      onAdoptCandidate:(run,candidate)=>adopted.push(candidate)}));
    await new Promise(resolve=>setTimeout(resolve,30));
  });
  assert.equal(host.querySelectorAll('details').length,1);
  assert.match(host.textContent,/数值差异/);
  assert.match(host.textContent,/评分明细/);
  const expand=[...host.querySelectorAll('button')].find(button=>button.textContent.includes('展开其余 4 条'));
  assert.ok(expand);
  await act(async()=>{expand.click();await new Promise(resolve=>setTimeout(resolve,20));});
  assert.equal(host.querySelectorAll('details').length,5);
  assert.doesNotMatch(host.textContent,/历史候选6/);
  const second=host.querySelectorAll('details')[1];
  const source=[...second.querySelectorAll('button')].find(button=>button.classList.contains('history-source-link'));
  await act(async()=>{source.click();});
  assert.equal(opened.length,1);
  assert.equal(opened[0].document.id,'D2');
  assert.deepEqual(opened[0].candidate,candidates[1]);
  const adopt=[...second.querySelectorAll('button')].find(button=>button.textContent==='采纳为本条参考');
  await act(async()=>{adopt.click();});
  assert.deepEqual(adopted,[candidates[1]]);
  await act(async()=>root.unmount());
});
