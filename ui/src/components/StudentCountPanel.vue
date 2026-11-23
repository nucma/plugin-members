<script lang="ts" setup>
import { IconRefreshLine, Toast, VButton, VCard, VLoading } from "@halo-dev/components";
import { useQuery } from "@tanstack/vue-query";
import { computed, ref, watch } from "vue";
import { studentCountApiClient } from "@/api";
import type { StudentCountItem, StudentTasksResult } from "@/api";
import { errorMessage } from "@/utils/error";

/*
 * 覆盖在校生：按学校存数，同一学校只记一次，首屏按校求和。
 * 勾选「AI 计算」= 允许按月重算；不勾选 = 人工填写，AI 永不覆盖。
 */
interface Row {
  school: string;
  count: number | string;
  ai: boolean;
  sourceTitle: string;
  sourceUrl: string;
}

const rows = ref<Row[]>([]);
const saving = ref<string>("");
const refreshing = ref<string>("");
const refreshingAll = ref(false);
const loaded = ref(false);

const { data, isLoading, refetch } = useQuery<StudentTasksResult>({
  queryKey: ["plugin:members:student-tasks"],
  queryFn: async () => {
    const { data } = await studentCountApiClient.tasks();
    return data;
  },
  refetchInterval: 30000,
});

const statusLabel: Record<string, string> = {
  PENDING: "待计算",
  RUNNING: "计算中",
  DONE: "已完成",
  ESTIMATED: "有依据估算",
  FAILED: "失败待重试",
  NEEDS_MANUAL: "待人工填写",
};

const formatTime = (value?: string) => {
  if (!value) return "—";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString("zh-CN", { hour12: false });
};

const counts = computed(() => data.value?.counts);

watch(
  data,
  (value) => {
    if (loaded.value || !value || !Array.isArray(value.items)) return;
    rows.value = value.items.map((item: StudentCountItem) => ({
      school: item.school || "",
      count: item.count || "",
      ai: item.mode !== "manual",
      sourceTitle: item.sourceTitle || "",
      sourceUrl: item.sourceUrl || "",
    }));
    loaded.value = true;
  },
  { immediate: true },
);

const handleSave = async (row: Row) => {
  const count = Number(row.count);
  if (!row.school.trim() || !Number.isFinite(count) || count < 0) {
    Toast.warning("请填写学校和有效人数");
    return;
  }
  saving.value = row.school;
  try {
    const { data: result } = await studentCountApiClient.update({
      school: row.school.trim(),
      count,
      mode: row.ai ? "ai" : "manual",
      sourceTitle: row.sourceTitle,
      sourceUrl: row.sourceUrl,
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
  if (school) refreshing.value = school;
  else refreshingAll.value = true;
  try {
    const { data: result } = await studentCountApiClient.refresh(school);
    if (!result.accepted && !String(result.status).includes("accepted")) {
      Toast.warning(result.message || "暂时无法重算");
      return;
    }
    Toast.success(result.message || "已提交计算");
    await refetch();
  } catch (error) {
    Toast.error(errorMessage(error, "提交失败，请稍后重试"));
  } finally {
    refreshing.value = "";
    refreshingAll.value = false;
  }
};
</script>

<template>
  <VCard>
    <div class="p-5">
      <div class="mb-4 flex items-center justify-between">
        <div>
          <h3 class="text-sm font-semibold text-gray-900">覆盖在校生</h3>
          <p class="mt-1 text-xs text-gray-500">
            按学校统计，首屏按校去重累加。勾选「AI 计算」允许按月重算；取消勾选即人工填写，AI 不再覆盖。
            检索不到可引用数据时会标为待人工填写，不会编造人数。
          </p>
        </div>
        <div class="flex items-center gap-2">
          <span
            v-if="counts"
            class="rounded-full bg-gray-100 px-2 py-0.5 text-xs font-normal text-gray-500"
          >
            待 {{ counts.pending }} · 失败 {{ counts.failed }} · 待人工 {{ counts.manualNeeded }}
          </span>
          <VButton size="sm" type="secondary" :loading="refreshingAll" @click="handleRefresh()">
            <template #icon><IconRefreshLine /></template>
            全部重算
          </VButton>
        </div>
      </div>

      <VLoading v-if="isLoading" />
      <div
        v-else-if="!rows.length"
        class="rounded-lg border border-dashed border-gray-300 bg-gray-50/50 py-8 text-center text-sm text-gray-500"
      >
        还没有学校数据。新成员通过 5 分钟后会自动检索；也可以先在成员资料里填写学校，
        再用「全部重算」拉取。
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
            v-for="(row, index) in rows"
            :key="row.school || index"
            class="border-b border-gray-100 align-middle transition-colors hover:bg-gray-50/70"
          >
            <td class="py-2.5 pr-3">{{ row.school }}</td>
            <td class="py-2.5 pr-3">
              <input v-model="row.count" type="number" min="0" class=":uno: h-9 w-28 rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500" style="border: 1px solid #d1d5db" />
            </td>
            <td class="py-2.5 pr-3">
              <input v-model="row.ai" type="checkbox" class=":uno: h-4 w-4 rounded border-gray-300 accent-blue-600" />
            </td>
            <td class="py-2.5 pr-3">
              <span class="text-xs text-gray-600">
                {{ statusLabel[data?.items?.[index]?.status || ""] || data?.items?.[index]?.status || "—" }}
              </span>
              <div v-if="data?.items?.[index]?.estimated" class="text-xs text-amber-600">有依据估算</div>
            </td>
            <td class="py-2.5 pr-3">
              <a
                v-if="data?.items?.[index]?.sourceUrl"
                :href="data.items[index].sourceUrl"
                target="_blank"
                rel="noopener"
                class="text-xs text-blue-600 hover:underline"
              >
                {{ data.items[index].sourceTitle || "查看来源" }}
              </a>
              <span v-else class="text-xs text-gray-400">—</span>
            </td>
            <td class="py-2.5 pr-3 text-xs text-gray-500">
              {{ formatTime(data?.items?.[index]?.nextRunAt) }}
            </td>
            <td class="py-2.5 text-right whitespace-nowrap">
              <VButton size="xs" type="secondary" :loading="refreshing === row.school" @click="handleRefresh(row.school)">
                重算
              </VButton>
              <VButton size="xs" class="ml-1" :loading="saving === row.school" @click="handleSave(row)">
                保存
              </VButton>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </VCard>
</template>
