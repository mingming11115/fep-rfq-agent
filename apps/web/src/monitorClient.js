import {api} from './authClient';

/** 系统管理员运行监控接口；仅 system_admin 账号可用。 */
export const monitorClient = {
  overview: () => api.get('/monitor/overview'),
};
