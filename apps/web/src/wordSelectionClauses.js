const normalize = value => String(value || '').replace(/\s+/g, ' ').trim().toLowerCase();

export function matchClausesInSelection(rows = [], selectionText = '') {
  const haystack = normalize(selectionText);
  if (!haystack || haystack.length < 2) { return []; }
  return rows.filter(row => {
    const candidates = [
      row?.original,
      row?.requirementText,
      ...(Array.isArray(row?.sourceRefs) ? row.sourceRefs.map(ref => ref?.quote) : []),
    ].map(normalize).filter(text => text.length >= 4);
    if (!candidates.length) {
      const title = normalize(row?.title);
      return title.length >= 2 && haystack.includes(title);
    }
    return candidates.some(snippet => {
      if (haystack.includes(snippet)) { return true; }
      if (snippet.length >= 16 && haystack.length >= 12) {
        const probe = snippet.slice(0, Math.min(28, snippet.length));
        if (haystack.includes(probe)) { return true; }
      }
      return false;
    });
  });
}

export function clampFloatingBox(rect, clip, { width = 260, height = 38, offsetY = 8 } = {}) {
  if (!rect || !clip) { return null; }
  const left = Math.max(clip.x + 8, Math.min(rect.x, clip.x + clip.w - width - 8));
  const above = rect.y - height - offsetY;
  const top = above >= clip.y + 6 ? above : Math.min(rect.y + rect.h + offsetY, clip.y + clip.h - height - 8);
  return { left, top };
}

export function activeClauseGutterPosition(geometry) {
  if (geometry?.status !== 'matched' || !geometry?.clip || !Array.isArray(geometry?.ranges) || !geometry.ranges.length) {
    return null;
  }
  const clip = geometry.clip;
  const visible = geometry.ranges.filter(r =>
    Number.isFinite(r.x) && Number.isFinite(r.y) && Number.isFinite(r.h)
    && r.y + r.h > clip.y && r.y < clip.y + clip.h
  );
  const first = visible[0];
  if (!first) { return null; }
  const page = (geometry.pages || []).find(item => item.page === first.page);
  const left = page ? Math.max(clip.x + 4, page.x + 4) : Math.max(clip.x + 4, first.x - 38);
  const top = Math.max(clip.y + 6, Math.min(first.y, clip.y + clip.h - 34));
  return { left, top };
}
