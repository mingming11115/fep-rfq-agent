import {api} from './authClient';

export const evalClient = {
  datasets: buId => api.get(`/eval/datasets${buId ? `?buId=${encodeURIComponent(buId)}` : ''}`),
  dataset: id => api.get(`/eval/datasets/${id}`),
  previewDocument: id => api.get(`/eval/datasets/${id}/document-preview`),
  original: (id, options) => api.download(`/eval/datasets/${id}/original`, options),
  createDataset: form => api.upload('/eval/datasets', form),
  deleteDataset: id => api.delete(`/eval/datasets/${id}`),
  defaultConfig: () => api.get('/eval/default-config'),
  startRun: body => api.post('/eval/runs', body),
  runs: (datasetId, limit = 20) => api.get(`/eval/runs?datasetId=${encodeURIComponent(datasetId)}&limit=${limit}`),
  run: id => api.get(`/eval/runs/${id}`),
};
