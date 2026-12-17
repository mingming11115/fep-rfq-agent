const isOpen = review => !['已关闭', '已取消'].includes(review.status);
const linkedTo = (row, reviews) => reviews.filter(review => review.requirementId === row.id);
// 卡片状态标签（保留「待处理 / 评审中 / 已确认」用于单条状态徽标与目录筛选）。
export const RESPONSE_STATUS_LABELS = {pending: '待处理', waiting: '评审中', confirmed: '已确认'};
// 顶部统计 Tab：移除逐条确认动作后不再强调「待确认 / 已确认」，聚焦实际有效状态。
export const RESPONSE_STAT_TABS = {all: '全部', waiting: '评审中', ordinary: '普通条款'};

function hasOpenReview(row, reviews) {
  return Boolean(row.pendingReviewProposal) || linkedTo(row, reviews).some(isOpen);
}

function cardStatus(row, reviews) {
  if (row.status === '已确认') { return 'confirmed'; }
  if (row.status === '评审中') { return 'waiting'; }
  if (row.status === '待处理') { return 'pending'; }
  // 兼容尚未回写状态的旧数据：缺失或为历史取值「待确认」时按评审事项推导一次。
  return hasOpenReview(row, reviews) ? 'waiting' : 'pending';
}

export function responseStatusLabel(row, reviews = []) {
  return RESPONSE_STATUS_LABELS[cardStatus(row, reviews)];
}

export function responseCardStatTab(row, reviews = []) {
  return hasOpenReview(row, reviews) ? 'waiting' : 'ordinary';
}

export function responseCardStats(requirements = [], reviews = []) {
  const stats = { all: requirements.length, waiting: 0, ordinary: 0 };
  for (const row of requirements) stats[responseCardStatTab(row, reviews)]++;
  return stats;
}

export function selectResponseCards(requirements = [], reviews = [], filters = {}) {
  const query = String(filters.query || '').trim().toLocaleLowerCase();
  return requirements.filter(row => {
    const linked = linkedTo(row, reviews);
    const text = [row.clause, row.title, row.original, row.owner, ...linked.flatMap(r => [r.id, r.title, r.owner, r.description])].join(' ').toLocaleLowerCase();
    if (query && !text.includes(query)) { return false; }
    if (filters.status && filters.status !== 'all' && responseCardStatTab(row, reviews) !== filters.status) { return false; }
    if (filters.type === 'ordinary' && linked.length) { return false; }
    if (filters.type === 'review' && !linked.some(r => r.kind !== 'clarification')) { return false; }
    if (filters.type === 'clarification' && !linked.some(r => r.kind === 'clarification')) { return false; }
    if (filters.source && filters.source !== 'all' && !linked.some(r => String(r.source || '').includes(filters.source))) { return false; }
    return true;
  });
}

export function nextResponseCard(rows = [], currentId, deferredIds = []) {
  const index = rows.findIndex(row => row.id === currentId);
  const ordered = index < 0 ? rows : [...rows.slice(index + 1), ...rows.slice(0, index)];
  return ordered.find(row => row.id !== currentId && row.status !== '已确认' && !deferredIds.includes(row.id)) || null;
}

export function guardCardNavigation({ dirty, onBlock, previous }, next) {
  if (!dirty) { return !previous || previous(next); }
  onBlock(() => { if (!previous || previous(next)) { next(); } });
  return false;
}
