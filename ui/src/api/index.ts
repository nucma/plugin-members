import { axiosInstance } from "@halo-dev/api-client";
import type { CronMemberSubmit, JsonPatchOperation, Member, MemberGroup } from "@/types";

const baseURL = "/apis/member.plugin.halo.run/v1alpha1";
const batchBaseURL = "/apis/api.member.plugin.halo.run/v1alpha1";
const publicBaseURL = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers";

/**
 * 学校在校生数：按学校存储，前台首屏「覆盖在校生」按校去重累加。
 * mode=manual 人工锁定（AI 永不覆盖）；mode=ai 允许按月排队重算。
 */
export interface StudentCountItem {
  school: string;
  count: number;
  mode: "ai" | "manual";
  status: "PENDING" | "RUNNING" | "DONE" | "ESTIMATED" | "FAILED" | "NEEDS_MANUAL";
  sourceTitle?: string;
  sourceUrl?: string;
  sourceDate?: string;
  basis?: string;
  estimated?: boolean;
  attempts?: number;
  nextRunAt?: string;
  updatedAt?: string;
  error?: string;
}

export interface StudentStatsResult {
  total: number;
  previousTotal: number;
  schoolCount: number;
  computedAt: string;
  items: StudentCountItem[];
}

export interface StudentTasksResult {
  enabled: boolean;
  aiEnabled?: boolean;
  retryAt: string;
  total?: number;
  previousTotal?: number;
  computedAt?: string;
  counts: { pending: number; running: number; done: number; failed: number; manualNeeded: number };
  items: StudentCountItem[];
}

export interface StudentRefreshResult {
  school: string;
  accepted: boolean;
  status: string;
  message: string;
  queued?: number;
}

interface StudentCountApi {
  stats: () => ApiResponse<StudentStatsResult>;
  tasks: () => ApiResponse<StudentTasksResult>;
  refresh: (school?: string) => ApiResponse<StudentRefreshResult>;
  update: (payload: {
    school: string;
    count: number;
    mode: "ai" | "manual";
    sourceTitle?: string;
    sourceUrl?: string;
    sourceDate?: string;
  }) => ApiResponse<StudentRefreshResult>;
}

export const studentCountApiClient: StudentCountApi = {
  stats: () => axiosInstance.get(`${publicBaseURL}/student-stats`),
  tasks: () => axiosInstance.get(`${publicBaseURL}/student-tasks`),
  refresh: (school?: string) => axiosInstance.post(`${publicBaseURL}/student-refresh`, { school: school || "" }),
  update: (payload) => axiosInstance.post(`${publicBaseURL}/student-update`, payload),
};

export interface ListResult<T> {
  page: number;
  size: number;
  total: number;
  items: T[];
}

type ApiResponse<T = unknown> = Promise<{ data: T }>;

export interface MemberQueryParams {
  page?: number;
  size?: number;
  keyword?: string;
  status?: string;
  groupName?: string;
  sort?: string;
}

export interface BatchOperationResult {
  total: number;
  success: number;
  failed: number;
  failedMembers: string[];
  message: string;
}

interface MembersCoreApiClient {
  member: {
    list: (params?: { page?: number; size?: number }) => ApiResponse<ListResult<Member>>;
    create: (member: Member) => ApiResponse<Member>;
    patch: (name: string, patch: JsonPatchOperation[]) => ApiResponse<Member>;
    delete: (name: string) => ApiResponse<unknown>;
  };
  memberGroup: {
    list: () => ApiResponse<ListResult<MemberGroup>>;
    create: (group: MemberGroup) => ApiResponse<MemberGroup>;
    patch: (name: string, patch: JsonPatchOperation[]) => ApiResponse<MemberGroup>;
    delete: (name: string) => ApiResponse<unknown>;
  };
  cronMemberSubmit: {
    list: (params?: { page?: number; size?: number }) => ApiResponse<ListResult<CronMemberSubmit>>;
    create: (task: CronMemberSubmit) => ApiResponse<CronMemberSubmit>;
    update: (name: string, task: CronMemberSubmit) => ApiResponse<CronMemberSubmit>;
  };
}

interface MembersBatchApiClient {
  member: {
    list: (params?: MemberQueryParams) => ApiResponse<ListResult<Member>>;
    batchApprove: (
      memberNames: string[],
      approved: boolean
    ) => ApiResponse<BatchOperationResult>;
    batchDelete: (memberNames: string[]) => ApiResponse<BatchOperationResult>;
    batchChangeGroup: (
      memberNames: string[],
      groupName: string
    ) => ApiResponse<BatchOperationResult>;
    importCsv: (
      csvData: string,
      defaultGroup?: string | null
    ) => ApiResponse<BatchOperationResult>;
  };
}

export const membersCoreApiClient: MembersCoreApiClient = {
  member: {
    list: (params?: { page?: number; size?: number }) => {
      return axiosInstance.get(`${baseURL}/members`, { params });
    },
    create: (member: Member) => {
      return axiosInstance.post(`${baseURL}/members`, member);
    },
    patch: (name: string, patch: JsonPatchOperation[]) => {
      return axiosInstance.patch(`${baseURL}/members/${name}`, patch, {
        headers: { "Content-Type": "application/json-patch+json" },
      });
    },
    delete: (name: string) => {
      return axiosInstance.delete(`${baseURL}/members/${name}`);
    },
  },
  memberGroup: {
    list: () => {
      return axiosInstance.get(`${baseURL}/membergroups`);
    },
    create: (group: MemberGroup) => {
      return axiosInstance.post(`${baseURL}/membergroups`, group);
    },
    patch: (name: string, patch: JsonPatchOperation[]) => {
      return axiosInstance.patch(`${baseURL}/membergroups/${name}`, patch, {
        headers: { "Content-Type": "application/json-patch+json" },
      });
    },
    delete: (name: string) => {
      return axiosInstance.delete(`${baseURL}/membergroups/${name}`);
    },
  },
  cronMemberSubmit: {
    list: (params?: { page?: number; size?: number }) => {
      return axiosInstance.get(`${baseURL}/cronmembersubmits`, { params });
    },
    create: (task: CronMemberSubmit) => {
      return axiosInstance.post(`${baseURL}/cronmembersubmits`, task);
    },
    update: (name: string, task: CronMemberSubmit) => {
      return axiosInstance.put(`${baseURL}/cronmembersubmits/${name}`, task);
    },
  },
};

export const membersBatchApiClient: MembersBatchApiClient = {
  member: {
    list: (params?: MemberQueryParams) => {
      return axiosInstance.get(`${batchBaseURL}/members`, { params });
    },
    batchApprove: (memberNames: string[], approved: boolean) => {
      return axiosInstance.post(`${batchBaseURL}/members/-/batch-approve`, {
        memberNames,
        approved,
      });
    },
    batchDelete: (memberNames: string[]) => {
      return axiosInstance.post(`${batchBaseURL}/members/-/batch-delete`, {
        memberNames,
      });
    },
    batchChangeGroup: (memberNames: string[], groupName: string) => {
      return axiosInstance.post(`${batchBaseURL}/members/-/batch-change-group`, {
        memberNames,
        groupName,
      });
    },
    importCsv: (csvData: string, defaultGroup?: string | null) => {
      return axiosInstance.post(`${batchBaseURL}/members/-/import-csv`, {
        csvData,
        defaultGroup: defaultGroup || null,
      });
    },
  },
};

/**
 * 获取撤回申请列表（管理员）
 */
export async function getWithdrawRequests(): Promise<any> {
  return axiosInstance.get('/apis/console.api.member.plugin.halo.run/v1alpha1/members/-/withdraw-requests')
}

/**
 * 批准撤回申请（管理员）
 */
export async function approveWithdraw(memberName: string): Promise<any> {
  return axiosInstance.post(`/apis/console.api.member.plugin.halo.run/v1alpha1/members/-/withdraw-approve/${memberName}`)
}

/**
 * 拒绝撤回申请（管理员）
 */
export async function rejectWithdraw(memberName: string): Promise<any> {
  return axiosInstance.post(`/apis/console.api.member.plugin.halo.run/v1alpha1/members/-/withdraw-reject/${memberName}`)
}

/** 邮件模板：成员管理后台可编辑 Halo NotificationTemplate，插件发信时实时读取。 */
export interface MailTemplate {
  name: string;
  title: string;
  htmlBody: string;
  rawBody: string;
}

interface MailTemplatesApi {
  list: () => ApiResponse<Record<string, MailTemplate>>;
  update: (name: string, body: Pick<MailTemplate, "title" | "htmlBody" | "rawBody">) => ApiResponse<MailTemplate>;
}

export const mailTemplatesApiClient: MailTemplatesApi = {
  list: () => axiosInstance.get(`${batchBaseURL}/mail-templates`),
  update: (name, body) => axiosInstance.put(`${batchBaseURL}/mail-templates/${name}`, body),
};
