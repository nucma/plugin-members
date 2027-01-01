<script lang="ts" setup>
import { membersCoreApiClient } from "@/api";
import { useUiPermissions } from "@/composables/use-ui-permissions";
import UiPermissionsError from "@/components/UiPermissionsError.vue";
import type { CronMemberSubmit } from "@/types";
import { formatDatetime } from "@/utils/date";
import { errorMessage } from "@/utils/error";
import {
  Toast,
  VAlert,
  VButton,
  VDescription,
  VDescriptionItem,
  VLoading,
} from "@halo-dev/components";
import { useMutation, useQuery } from "@tanstack/vue-query";
import { computed, ref } from "vue";

const TASK_NAME = "cron-member-submit-default";

const { can } = useUiPermissions();
const canManage = computed(() => can("plugin:members:manage"));

// Spring 的 @Scheduled 只认 6 段（秒 分 时 日 月 周）与 7 个 @ 预设。
// 这里只做形状校验，不判断取值是否越界——越界由调度器在保存后报错，
// 但至少不再让「随便打一串字」静默保存成不跑的任务。
const CRON_PRESETS = [
  "@yearly",
  "@annually",
  "@monthly",
  "@weekly",
  "@daily",
  "@midnight",
  "@hourly",
];
const CRON_FIELD = /^[0-9*/,?LW#-]+$/i;

function isValidCronExpression(value?: string) {
  const raw = (value || "").trim();
  if (!raw) return false;
  if (CRON_PRESETS.includes(raw.toLowerCase())) return true;
  const parts = raw.split(/\s+/);
  return parts.length === 6 && parts.every((part) => CRON_FIELD.test(part));
}

function createDefaultTask(): CronMemberSubmit {
  return {
    apiVersion: "member.plugin.halo.run/v1alpha1",
    kind: "CronMemberSubmit",
    metadata: { name: TASK_NAME },
    spec: {
      cron: "@daily",
      enabled: false,
      cleanupRejected: true,
      rejectedRetentionDays: 30,
      cleanupPending: false,
      pendingRetentionDays: 90,
    },
  };
}

const formState = ref<CronMemberSubmit>(createDefaultTask());
const taskExists = computed(() => Boolean(formState.value.metadata.creationTimestamp));

const cronOptions = [
  { label: "每月（每月 1 日 0 点）", value: "@monthly" },
  { label: "每周（每周一 0 点）", value: "@weekly" },
  { label: "每天（每天 0 点）", value: "@daily" },
  { label: "每小时", value: "@hourly" },
];

// Halo 的列表接口是 1 基分页：page<1 会被服务端钳到 1，所以这里显式传 1 与接口语义一致。
// 任务尚未创建时接口本身返回空列表属正常，只有真正请求失败才提示。
const { isLoading, isError, error, refetch } = useQuery({
  queryKey: ["plugin:members:cron-submit"],
  queryFn: async () => {
    const { data } = await membersCoreApiClient.cronMemberSubmit.list({ page: 1, size: 100 });
    return data.items.find((item) => item.metadata.name === TASK_NAME);
  },
  // 401/403 是权限问题，重试没有意义；其余情况（插件升级/重启窗口里 CRD 尚未就绪的 404、
  // 网关 5xx）重试两次，避免站长刚升级完插件打开页面就看到红字。
  retry: (failureCount, err) => {
    const status = (err as { response?: { status?: number } })?.response?.status;
    if (status === 401 || status === 403) return false;
    return failureCount < 2;
  },
  retryDelay: (attempt) => Math.min(1000 * 2 ** attempt, 4000),
  onSuccess(task) {
    formState.value = task || createDefaultTask();
  },
});

// 失败原因要说人话：403/404 与普通 5xx 的处理方式完全不同，
// 一句「可能是无权限或服务异常」会让站长无从下手。
const loadErrorText = computed(() => {
  const status = (error.value as { response?: { status?: number } })?.response?.status;
  if (status === 403) {
    return `没有读取定时任务配置的权限（403）：当前账号缺少插件授予的成员管理权限（plugin:members:manage / plugin:members:view），请联系站点管理员授权。`;
  }
  if (status === 404) {
    return `定时任务接口暂时不存在（404）：插件可能正在升级或重启，稍后点「重试」；若持续出现，请确认插件已启用且版本与后台一致。`;
  }
  if (status === 401) {
    return `登录状态已失效（401）：请重新登录控制台后再试。`;
  }
  const detail = errorMessage(error.value, "");
  const prefix = status ? `定时任务配置加载失败（HTTP ${status}）` : "定时任务配置加载失败";
  return detail ? `${prefix}：${detail}` : `${prefix}：服务异常，请稍后重试或查看服务端日志。`;
});

const { mutate: save, isLoading: isSaving } = useMutation({
  mutationKey: ["plugin:members:cron-submit:save"],
  mutationFn: async () => {
    if (taskExists.value) {
      return membersCoreApiClient.cronMemberSubmit.update(TASK_NAME, formState.value);
    }
    return membersCoreApiClient.cronMemberSubmit.create(formState.value);
  },
  onSuccess(response) {
    formState.value = response.data;
    Toast.success("定时任务已保存");
  },
  onError() {
    Toast.error("定时任务保存失败，请稍后重试");
  },
});

function formatStatusTime(value?: string) {
  return value ? formatDatetime(value) : "尚未执行";
}

function handleSubmit() {
  if (!canManage.value) return;
  if (!isValidCronExpression(formState.value.spec.cron)) {
    Toast.error(
      "执行周期格式不正确：可填 @daily / @weekly 等预设，或 6 段 Spring Cron（秒 分 时 日 月 周），例如 0 0 3 * * *"
    );
    return;
  }
  save();
}
</script>

<template>
  <div class=":uno: space-y-4 p-4">
    <UiPermissionsError />
    <VAlert
      type="info"
      title="仅清理过期申请记录"
      description="定时任务默认关闭，且永远不会删除已通过成员。清理长期待审核申请需要单独开启。"
      :closable="false"
    />

    <div v-if="isLoading" class=":uno: py-12">
      <VLoading />
    </div>

    <div v-else-if="isError" class=":uno: py-12 text-center text-sm text-gray-500">
      {{ loadErrorText }}
      <div class=":uno: mt-3">
        <VButton size="sm" @click="refetch()">重试</VButton>
      </div>
    </div>

    <FormKit
      v-else
      id="member-cron-setting"
      type="form"
      :actions="false"
      :disabled="!canManage"
      @submit="handleSubmit"
    >
      <FormKit
        v-model="formState.spec.enabled"
        type="switch"
        name="enabled"
        label="启用定时任务"
      />
      <FormKit
        v-model="formState.spec.cron"
        type="select"
        name="cron"
        label="执行周期"
        searchable
        allow-create
        validation="required"
        :options="cronOptions"
        help="可选常用周期，也可填写 6 段 Spring Cron（秒 分 时 日 月 周），例如 0 0 3 * * *"
      />
      <FormKit
        v-model="formState.spec.cleanupRejected"
        type="switch"
        name="cleanupRejected"
        label="清理已拒绝申请"
      />
      <FormKit
        v-if="formState.spec.cleanupRejected"
        v-model="formState.spec.rejectedRetentionDays"
        type="number"
        name="rejectedRetentionDays"
        label="已拒绝申请保留天数"
        :min="1"
        :max="3650"
        validation="required|min:1|max:3650"
      />
      <FormKit
        v-model="formState.spec.cleanupPending"
        type="switch"
        name="cleanupPending"
        label="清理长期待审核申请"
        help="开启后，超过保留期仍未处理的申请将被删除"
      />
      <FormKit
        v-if="formState.spec.cleanupPending"
        v-model="formState.spec.pendingRetentionDays"
        type="number"
        name="pendingRetentionDays"
        label="待审核申请保留天数"
        :min="1"
        :max="3650"
        validation="required|min:1|max:3650"
      />
      <div v-permission="['plugin:members:manage']" class=":uno: border-t border-gray-100 pt-4">
        <FormKit
          type="submit"
          :label="isSaving ? '保存中...' : '保存'"
          :disabled="isLoading || isSaving"
        />
      </div>
    </FormKit>

    <div v-if="formState.status" class=":uno: rounded border border-gray-100 p-4">
      <h3 class=":uno: mb-3 text-sm text-gray-900 font-medium">运行状态</h3>
      <VDescription>
        <VDescriptionItem label="上次执行">
          {{ formatStatusTime(formState.status.lastScheduledTimestamp) }}
        </VDescriptionItem>
        <VDescriptionItem label="下次执行">
          {{ formState.status.nextSchedulingTimestamp ? formatDatetime(formState.status.nextSchedulingTimestamp) : "未计划" }}
        </VDescriptionItem>
        <VDescriptionItem label="上次结果">
          {{ formState.status.lastMessage || "暂无记录" }}
        </VDescriptionItem>
      </VDescription>
    </div>
  </div>
</template>
