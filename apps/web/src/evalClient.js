import {api} from './authClient';

export const evalClient = {
  datasets: buId => api.get(`/eval/datasets${buId ? `?buId=${encodeURIComponent(buId)}` : ''}`),
  dataset: id => api.get(`/eval/datasets/${id}`),
  previewDocument: id => api.get(`/eval/datasets/${id}/document-preview`),
  original: (id, options) => api.download(`/eval/datasets/${id}/original`, options),
  createDataset: form => api.upload('/eval/datasets', form),
  deleteDataset: id => api.delete(`/eval/datasets/${id}`),
  defaultConfig: () => api.get('/eval/default-config'),
  template: kind => api.download(`/eval/template${kind ? `?kind=${encodeURIComponent(kind)}` : ''}`),
  startRun: body => api.post('/eval/runs', body),
  runs: (datasetId, runType, limit = 20) => api.get(`/eval/runs?datasetId=${encodeURIComponent(datasetId)}${runType ? `&runType=${encodeURIComponent(runType)}` : ''}&limit=${limit}`),
  run: id => api.get(`/eval/runs/${id}`),
  // 召回评测
  startRecall: body => api.post('/eval/recall-runs', body),
  recallRuns: (limit = 20) => api.get(`/eval/recall-runs?limit=${limit}`),
  recallRun: id => api.get(`/eval/recall-runs/${id}`),
  // 导出评测
  exportSnapshots: () => api.get('/eval/export-snapshots'),
  startExport: body => api.post('/eval/export-runs', body),
  exportRuns: (limit = 20) => api.get(`/eval/export-runs?limit=${limit}`),
  exportRun: id => api.get(`/eval/export-runs/${id}`),
  // 端到端评测
  startE2E: body => api.post('/eval/e2e-runs', body),
  e2eRuns: (limit = 20) => api.get(`/eval/e2e-runs?limit=${limit}`),
  e2eRun: id => api.get(`/eval/e2e-runs/${id}`),
};
