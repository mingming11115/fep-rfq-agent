import React,{useId,useState,useRef} from 'react';
import useContentTransition from './useContentTransition';
import {X} from './icons';
import {Tabs} from 'antd';

export default function RfqDirectory({children,documentOutline,onNavigateHeading,onClose}){
  const [tab,setTab]=useState('headings');
  const clausesRef=useRef(null),headingsRef=useRef(null);
  useContentTransition(tab==='headings'?headingsRef:clausesRef,tab,{kind:'tab',position:tab==='headings'?0:1});
  const id=useId(),outline=documentOutline||{},headings=outline.items||[];
  const tabs=[['headings','文档目录'],['clauses','条款']];

  return <aside className="detail-outline" aria-label="文件目录">
    <div className="detail-outline-heading"><strong>文件目录</strong><button type="button" className="icon-btn" aria-label="关闭文档目录" onClick={onClose}><X size={15}/></button></div>
    <Tabs className="rfq-directory-native-tabs" aria-label="目录视图" activeKey={tab} onChange={setTab} animated={{ inkBar:true, tabPane:false }} items={tabs.map(([key,label])=>({key,label}))}/>
    <div ref={headingsRef} className="rfq-directory-content" role="tabpanel" id={`${id}-headings`} aria-label="文档目录" hidden={tab!=='headings'}>
      {!outline.ready?<p className="rfq-directory-empty" role="status">正在读取文档目录…</p>:outline.supported===false?<p className="rfq-directory-empty">当前文件不提供文档目录，可切换到“条款”导航。</p>:!headings.length?<p className="rfq-directory-empty">没有可导航的文档目录，可切换到“条款”导航。</p>:<nav className="rfq-document-headings" aria-label="文档目录导航">{headings.map(item=><button type="button" key={item.index} data-document-heading={item.index} style={{paddingInlineStart:12+Math.min(8,Math.max(0,item.level))*14}} onClick={()=>onNavigateHeading?.({document:outline.document,revision:outline.revision,index:item.index})}>{item.text}</button>)}</nav>}
    </div>
    <div ref={clausesRef} className="rfq-directory-content" role="tabpanel" id={`${id}-clauses`} aria-label="条款" hidden={tab!=='clauses'}>{children}</div>
  </aside>;
}
