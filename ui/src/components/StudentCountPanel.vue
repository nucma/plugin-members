<script lang="ts" setup>
import { IconRefreshLine, Toast, VButton, VCard, VLoading } from "@halo-dev/components";
import { useQuery } from "@tanstack/vue-query";
import { computed, ref, watch } from "vue";
import { studentCountApiClient } from "@/api";
import type { StudentCountItem, StudentTasksResult } from "@/api";
import { errorMessage } from "@/utils/error";
import { useUiPermissions } from "@/composables/use-ui-permissions";
import UiPermissionsError from "@/components/UiPermissionsError.vue";

/*
 * 覆盖在校生（首页「服务人数 / 用户」）：按学校存数，同一学校只记一次，首屏按校求和。
 * 勾选「AI 计算」= 允许按月重算；不勾选 = 人工填写，AI 永不覆盖。
 * 重算失败或未搜到数据不会把原有人数清零。
 */
interface Draft {
  count: number | string;
  ai: boolean;
}

const drafts = ref<Record<string, Draft>>({});
const saving = ref<string>("");
const refreshing = ref<string>("");
const refreshingAll = ref(false);
const newSchool = ref("");

// 只读角色仅可查看：写操作按钮统一按 manage 权限禁用（后端同样按角色拒绝写入）。
const { can } = useUiPermissions();
const canManage = computed(() => can("plugin:members:manage"));

/** 只把 http/https 链接渲染为可点击来源，javascript: 等 scheme 一律降级为纯文本。 */
const safeHttpUrl = (value?: string) => {
  if (!value) return "";
  try {
    const url = new URL(value);
    return url.protocol === "http:" || url.protocol === "https:" ? url.href : "";
  } catch {
    return "";
  }
};

const { data, isLoading, refetch } = useQuery<StudentTasksResult>({
  queryKey: ["plugin:members:student-tasks"],
  queryFn: async () => {
    const { data } = await studentCountApiClient.tasks();
    return data;
  },
  refetchInterval: 8000,
});

const statusLabel: Record<string, string> = {
  PENDING: "待计算",
  RUNNING: "计算中",
  DONE: "已完成",
  ESTIMATED: "有依据估算",
  FAILED: "失败（保留原数）",
  NEEDS_MANUAL: "待人工填写",
};

const formatTime = (value?: string) => {
  if (!value) return "—";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString("zh-CN", { hour12: false });
};

const items = computed(() => data.value?.items || []);

// 只为新出现的学校初始化草稿；已有草稿不被后台轮询覆盖，避免正在输入的数字被冲掉。
watch(
  data,
  (value) => {
    if (!value || !Array.isArray(value.items)) return;
    for (const item of value.items) {
      if (item.school && !(item.school in drafts.value)) {
        drafts.value[item.school] = {
          count: item.count || "",
          ai: item.mode !== "manual",
        };
      }
    }
  },
  { immediate: true },
);

const draftOf = (item: StudentCountItem): Draft => {
  const key = item.school;
  if (!drafts.value[key]) {
    drafts.value[key] = { count: item.count || "", ai: item.mode !== "manual" };
  }
  return drafts.value[key];
};

const totalLabel = computed(() => {
  const t = data.value?.total;
  return typeof t === "number" ? t : "—";
});

const handleSave = async (item: StudentCountItem) => {
  const draft = draftOf(item);
  const count = Number(draft.count);
  if (!item.school.trim() || !Number.isFinite(count) || count < 0) {
    Toast.warning("请填写学校和有效人数");
    return;
  }
  saving.value = item.school;
  try {
    const { data: result } = await studentCountApiClient.update({
      school: item.school.trim(),
      count,
      mode: draft.ai ? "ai" : "manual",
      sourceTitle: item.sourceTitle || "",
      sourceUrl: item.sourceUrl || "",
      sourceDate: item.sourceDate || "",
    });
    if (!result.accepted) {
      Toast.warning(result.message || "保存失败");
      return;
    }
    Toast.success(result.message || "已保存");
    await refetch();
  } catch (error) {
    Toast.error(errorMessage(error, "保存失败，请稍后重试"));
  } finally {
    saving.value = "";
  }
};

const handleRefresh = async (school?: string) => {
  const target = (school || "").trim();
  if (school !== undefined && !target) {
    Toast.warning("请先填写学校名称");
    return;
  }
  if (target) refreshing.value = target;
  else refreshingAll.value = true;
  try {
    const { data: result } = await studentCountApiClient.refresh(target);
    if (result.status === "DONE" || result.status === "ESTIMATED" || result.status === "QUEUED") {
      Toast.success(result.message || "已完成");
      if (target) newSchool.value = "";
    } else {
      Toast.warning(result.message || "重算未成功，原有人数已保留");
    }
    await refetch();
  } catch (error) {
    Toast.error(errorMessage(error, "提交失败，请稍后重试"));
  } finally {
    refreshing.value = "";
    refreshingAll.value = false;
  }
};

const handleAddAndRun = () => {
  handleRefresh(newSchool.value.trim());
};
</script>

<template>
  <UiPermissionsError />
  <VCard>
    <div class="p-5">
      <div class="mb-4 flex items-center justify-between">
        <div>
          <h3 class="text-sm font-semibold text-gray-900">覆盖在校生（首页「服务人数 / 用户」）</h3>
          <p class="mt-1 text-xs text-gray-500">
            按学校统计，首页按校去重累加。勾选「AI 计算」允许按月重算；取消勾选即人工填写，AI 不再覆盖。
            重算失败或搜不到数据时保留原有人数，不会清零。
          </p>
        </div>
        <div class="flex items-center gap-2">
          <span
            v-if="data?.counts"
            class="rounded-full bg-gray-100 px-2 py-0.5 text-xs font-normal text-gray-500"
          >
            待 {{ data.counts.pending }} · 计算中 {{ data.counts.running }} · 失败 {{ data.counts.failed }} · 待人工 {{ data.counts.manualNeeded }}
          </span>
          <VButton size="sm" type="secondary" :loading="refreshingAll" :disabled="!canManage" @click="handleRefresh()">
            <template #icon><IconRefreshLine /></template>
            全部重算
          </VButton>
        </div>
      </div>

      <div class="mb-4 flex flex-wrap items-center gap-x-6 gap-y-1 rounded-md bg-gray-50 px-3 py-2 text-xs text-gray-600">
        <span>当前首页服务人数合计：<b class="text-sm text-gray-900">{{ totalLabel }}</b> 人</span>
        <span>上次成功计算：{{ formatTime(data?.computedAt) }}</span>
        <span v-if="data && !data.enabled" class="text-red-600">统计总开关已关闭，重算不会执行</span>
        <span v-else-if="data && data.aiEnabled === false" class="text-amber-600">AI 计算开关已关闭，重算不会执行</span>
      </div>

      <VLoading v-if="isLoading" />
      <div
        v-else-if="!items.length"
        class="rounded-lg border border-dashed border-gray-300 bg-gray-50/50 py-8 text-center text-sm text-gray-500"
      >
        还没有学校数据。可在下方直接输入学校名称立即计算，或等新成员通过后自动检索。
      </div>
      <table v-else class="w-full border-collapse text-sm">
        <thead>
          <tr class="border-b border-gray-200 text-left text-xs font-medium text-gray-500">
            <th class="py-2 pr-3">学校</th>
            <th class="py-2 pr-3">人数</th>
            <th class="py-2 pr-3">AI 计算</th>
            <th class="py-2 pr-3">状态</th>
            <th class="py-2 pr-3">依据</th>
            <th class="py-2 pr-3">下次重试</th>
            <th class="py-2"></th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="item in items"
            :key="item.school"
            class="border-b border-gray-100 align-middle transition-colors hover:bg-gray-50/70"
          >
            <td class="py-2.5 pr-3">{{ item.school }}</td>
            <td class="py-2.5 pr-3">
              <input
                v-model="draftOf(item).count"
                :disabled="!canManage"
                type="number"
                min="0"
                class=":uno: h-9 w-28 rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500"
                style="border: 1px solid #d1d5db"
              />
            </td>
            <td class="py-2.5 pr-3">
              <input
                v-model="draftOf(item).ai"
                :disabled="!canManage"
                type="checkbox"
                class=":uno: h-4 w-4 rounded border-gray-300 accent-blue-600"
              />
            </td>
            <td class="py-2.5 pr-3">
              <span class="text-xs text-gray-600">
                {{ statusLabel[item.status] || item.status || "—" }}
              </span>
              <div v-if="item.error" class="max-w-[220px] break-words text-xs text-red-500">
                {{ item.error }}
              </div>
            </td>
            <td class="py-2.5 pr-3">
              <a
                v-if="safeHttpUrl(item.sourceUrl)"
                :href="safeHttpUrl(item.sourceUrl)"
                target="_blank"
                rel="noopener"
                class="line-clamp-2 max-w-[220px] text-xs text-blue-600 hover:underline"
                :title="item.basis || item.sourceTitle"
              >
                {{ item.sourceTitle || "查看来源" }}
              </a>
              <span v-else-if="item.basis" class="line-clamp-2 block max-w-[220px] text-xs text-gray-500">
                {{ item.basis }}
              </span>
              <span v-else class="text-xs text-gray-400">—</span>
            </td>
            <td class="py-2.5 pr-3 text-xs text-gray-500">
              {{ formatTime(item.nextRunAt) }}
            </td>
            <td class="py-2.5 text-right whitespace-nowrap">
              <VButton
                size="xs"
                type="secondary"
                :loading="refreshing === item.school || item.status === 'RUNNING'"
                :disabled="!canManage"
                @click="handleRefresh(item.school)"
              >
                重算
              </VButton>
              <VButton size="xs" class="ml-1" :loading="saving === item.school" :disabled="!canManage" @click="handleSave(item)">
                保存
              </VButton>
            </td>
          </tr>
        </tbody>
      </table>

      <div class="mt-4 flex items-center gap-2 border-t border-gray-100 pt-4">
        <input
          v-model="newSchool"
          :disabled="!canManage"
          type="text"
          placeholder="输入学校全称，如：重庆市××中学（立即检索计算并加入列表）"
          class=":uno: h-9 max-w-md flex-1 rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500"
          style="border: 1px solid #d1d5db"
          @keyup.enter="handleAddAndRun"
        />
        <VButton size="sm" type="primary" :loading="!!refreshing && refreshing === newSchool.trim()" :disabled="!canManage" @click="handleAddAndRun">
          新增并立即计算
        </VButton>
      </div>
    </div>
  </VCard>
</template>
