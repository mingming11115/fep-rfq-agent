import React from 'react';
import { ArrowLeft } from "./icons";
import { RESPONSE_CONCLUSIONS } from '../domain';
import { Radio } from 'antd';
import { UiButton } from './AntContent';
export default function AssessmentPanel({ row,
  canEdit, conclusion, onConclusionChange, responseAnswer,
  onWriteToWord, writingToWord, canWriteToWord }) {
  return <section className="response-advice response-wide">
    {onConclusionChange && <>
      <header className="response-advice-heading">
        <h3>应答结论</h3>
        {onWriteToWord && <UiButton type="button" className="btn btn-sm btn-primary response-write-btn" onClick={onWriteToWord}
          disabled={!canWriteToWord || writingToWord} title="将当前结论与备注单向写入左侧 Word 批阅稿，不覆盖左侧手工修改">
          <ArrowLeft size={13} aria-hidden="true"/>
          {writingToWord ? '写入中…' : '写入左侧 Word'}
        </UiButton>}
      </header>
      <Radio.Group aria-label="应答结论" className="rfq-conclusion-radio"
        value={conclusion} disabled={!canEdit} options={RESPONSE_CONCLUSIONS}
        onChange={event => onConclusionChange(event.target.value)}/>
    </>}
    {responseAnswer}
    {row.previousOriginal&&<details><summary>查看变更前要求</summary><p>{row.previousOriginal}</p></details>}
  </section>;
}
