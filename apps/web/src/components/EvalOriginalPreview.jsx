import {useEffect,useRef,useState} from 'react';
import {Alert,Spin} from 'antd';
import {evalClient} from '../evalClient';

/**
 * 评测集原始文档只读预览：用项目已有的 wordcraft/pdfcraft 编辑器渲染上传的 docx/pdf 原件。
 * 与历史知识库「查看原文」同源，但不做条款定位——评测场景只需核对模型读的原件本身。
 */
export default function EvalOriginalPreview({datasetId}) {
  const frame=useRef(null);
  const [loading,setLoading]=useState(true),[notice,setNotice]=useState(null);
  useEffect(()=>{
    const viewer=frame.current;
    const abort=new AbortController();
    const origin=window.location.origin;
    let engine='',filename='',bytes=null,opened=false,timer;
    function finish(message,type='warning') {
      clearTimeout(timer);
      setLoading(false);
      setNotice(message?{message,type}:null);
    }
    function receive(event) {
      if(event.origin!==origin||event.source!==viewer.contentWindow||abort.signal.aborted) { return; }
      const message=event.data;
      if(message?.type===engine+':ready'&&bytes&&!opened) {
        opened=true;
        viewer.contentWindow.postMessage({type:engine+':open',name:filename,bytes},origin,[bytes]);
        return;
      }
      if(message?.type===engine+':failed') {
        finish('无法预览原文，请下载原件核对。','error');
      }
    }
    window.addEventListener('message',receive);
    setLoading(true);setNotice(null);
    async function load() {
      try {
        const original=await evalClient.original(datasetId,{signal:abort.signal});
        filename=original.filename;
        bytes=await original.blob.arrayBuffer();
        if(abort.signal.aborted) { return; }
        engine=/\.pdf$/i.test(filename)?'pdfcraft':'wordcraft';
        timer=setTimeout(()=>finish('原文预览超时，请下载原件核对。'),30000);
        viewer.src=`${import.meta.env?.BASE_URL||'/'}craft-editors/${engine}-classic/index.html?host=parent&comments=classic&readonly=1&body=0&tools=host`;
      } catch(cause) {
        if(!abort.signal.aborted) { finish(cause.message,'error'); }
      }
    }
    void load();
    return()=>{abort.abort();clearTimeout(timer);window.removeEventListener('message',receive);};
  },[datasetId]);

  return <div className="eval-original-preview">
    {loading&&<Spin tip="正在打开原文"><div className="eval-original-progress"/></Spin>}
    {notice&&<Alert showIcon {...notice}/>}
    <div className="eval-original-viewport"><iframe ref={frame} title="评测原始文档原文"/></div>
  </div>;
}
