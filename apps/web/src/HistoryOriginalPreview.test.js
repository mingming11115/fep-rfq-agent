import test from 'node:test';
import assert from 'node:assert/strict';
import {build} from 'esbuild';
import {mkdir} from 'node:fs/promises';
import {fileURLToPath,pathToFileURL} from 'node:url';
import {Window} from 'happy-dom';
import React,{act} from 'react';

test('wordcraft preview sends sourceRefs, switches anchors and retries at row level',async()=>{
  const window=new Window({url:'http://localhost',settings:{disableJavaScriptFileLoading:true,disableIframePageLoading:true}});
  Object.assign(globalThis,{window,document:window.document,localStorage:window.localStorage,sessionStorage:window.sessionStorage,
    Document:window.Document,Element:window.Element,HTMLElement:window.HTMLElement,SVGElement:window.SVGElement,
    ShadowRoot:window.ShadowRoot,getComputedStyle:window.getComputedStyle.bind(window),
    ResizeObserver:class{observe(){}unobserve(){}disconnect(){}},IS_REACT_ACT_ENVIRONMENT:true});
  localStorage.setItem('fep-rfq-auth',JSON.stringify({token:'test-token',user:{id:'reviewer'}}));
  globalThis.fetch=async path=>{
    assert.match(path,/\/original\?part=(main|answer)$/);
    return new Response('original bytes',{headers:{'Content-Disposition':"attachment; filename*=UTF-8''source.docx"}});
  };
  const cache=fileURLToPath(new URL('../node_modules/.cache/',import.meta.url));
  await mkdir(cache,{recursive:true});
  const outfile=cache+'history-original-preview-test.mjs';
  await build({entryPoints:[fileURLToPath(new URL('./components/HistoryOriginalPreview.jsx',import.meta.url))],outfile,
    bundle:true,format:'esm',platform:'node',packages:'external',jsx:'automatic',loader:{'.css':'empty'}});
  const {default:Preview}=await import(pathToFileURL(outfile));
  const {createRoot}=await import('react-dom/client');
  const host=document.createElement('div');document.body.append(host);
  const root=createRoot(host);
  const row={id:'H',title:'历史条款',clauseNo:'3.2',originalText:'原件完整要求',requirement:'短要求',
    answer:'历史答复',requirementAnchor:'main:body/12/r4/c2/0',answerAnchor:'answer:body/12/r4/c3/0'};
  const settle=()=>new Promise(resolve=>setTimeout(resolve,20));
  async function waitForFrame(){
    for(let index=0;index<50&&!host.querySelector('iframe');index++){await settle();}
    const frame=host.querySelector('iframe');
    assert.ok(frame);
    return frame;
  }
  async function configure(part){
    const frame=await waitForFrame(),messages=[],viewer={postMessage:message=>messages.push(JSON.parse(message.payload))};
    Object.defineProperty(frame,'contentWindow',{configurable:true,value:viewer});
    await act(async()=>{
      window.dispatchEvent(new window.MessageEvent('message',{origin:'http://localhost',source:viewer,
        data:{type:'wordcraft:ready'}}));
      await settle();
    });
    await act(async()=>{
      window.dispatchEvent(new window.MessageEvent('message',{origin:'http://localhost',source:viewer,
        data:{type:'wordcraft:reviewState',payload:{document:7,fileName:'source.docx'}}}));
      await settle();
    });
    return {viewer,messages,request:messages.find(message=>message.request===1)};
  }
  try{
    await act(async()=>{root.render(React.createElement(Preview,{buId:'BU',documentId:'D',row}));await settle();});
    const main=await configure('main');
    assert.equal(main.request.params.targets[0].sourceRefs[0].anchor,'body/12/r4/c2/0');
    assert.equal(main.request.params.targets[0].sourceRefs[0].quote,'原件完整要求');
    await act(async()=>{
      window.dispatchEvent(new window.MessageEvent('message',{origin:'http://localhost',source:main.viewer,
        data:{type:'wordcraft:reviewResult',payload:{request:1,result:{status:'not_matched'}}}}));
      await settle();
    });
    const retry=main.messages.find(message=>message.request===2);
    assert.equal(retry.params.targets[0].sourceRefs[0].anchor,'body/12/r4');
    assert.equal(retry.params.targets[0].sourceRefs[0].quote,'短要求');
    const answerButton=[...host.querySelectorAll('button')].find(button=>button.textContent==='定位到历史答复');
    await act(async()=>{answerButton.click();await settle();});
    const answer=await configure('answer');
    assert.equal(answer.request.params.targets[0].sourceRefs[0].anchor,'body/12/r4/c3/0');
    assert.equal(answer.request.params.targets[0].sourceRefs[0].quote,'历史答复');
  }finally{
    await act(async()=>root.unmount());
  }
});
