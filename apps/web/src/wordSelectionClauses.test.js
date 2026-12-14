import test from 'node:test';
import assert from 'node:assert/strict';
import { activeClauseGutterPosition, clampFloatingBox, matchClausesInSelection } from './wordSelectionClauses.js';

test('matchClausesInSelection detects multiple fragmented clauses inside one Word selection', () => {
  const rows = [
    { id: 'R1', title: '门禁联锁', original: '防护门打开时立即停止危险运动' },
    { id: 'R2', title: '急停回路', original: '急停按钮需满足双通道安全回路要求' },
    { id: 'R3', title: '包装运输', original: '木箱防潮包装并附装箱清单' },
  ];
  const matched = matchClausesInSelection(
    rows,
    '3.2 安全要求\n防护门打开时立即停止危险运动\n急停按钮需满足双通道安全回路要求'
  );
  assert.deepEqual(matched.map(row => row.id), ['R1', 'R2']);
  assert.deepEqual(matchClausesInSelection(rows, '全新未抽取的客户补充要求'), []);
});

test('clampFloatingBox keeps the selection bubble inside clip and avoids covering text', () => {
  const clip = { x: 10, y: 20, w: 600, h: 400 };
  const above = clampFloatingBox({ x: 80, y: 120, w: 200, h: 24 }, clip, { width: 240, height: 38 });
  assert.equal(above.left, 80);
  assert.equal(above.top, 74);

  const nearTop = clampFloatingBox({ x: 520, y: 24, w: 80, h: 20 }, clip, { width: 240, height: 38 });
  assert.equal(nearTop.left, 362);
  assert.equal(nearTop.top, 52);
});

test('activeClauseGutterPosition aligns the capsule to the visible page left edge', () => {
  const pos = activeClauseGutterPosition({
    status: 'matched',
    clip: { x: 0, y: 0, w: 700, h: 500 },
    pages: [{ page: 0, x: 40, y: 10, w: 600, h: 800 }],
    ranges: [{ page: 0, x: 110, y: 150, w: 300, h: 22 }],
  });
  assert.deepEqual(pos, { left: 44, top: 150 });
  assert.equal(activeClauseGutterPosition({ status: 'missing', clip: { x: 0, y: 0, w: 700, h: 500 }, ranges: [] }), null);
});
