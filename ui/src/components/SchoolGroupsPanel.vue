<script lang="ts" setup>
import { IconAddCircle, IconDeleteBin, Toast, VButton, VCard } from "@halo-dev/components";
import { useQuery } from "@tanstack/vue-query";
import { ref, watch } from "vue";
import { schoolGroupsApiClient } from "@/api";
import type { SchoolGroup } from "@/api";
import { errorMessage } from "@/utils/error";

/*
 * 集团归属（人工可信来源）：前台据此画「集团校」实线。
 * AI 字典里的集团字段不信，只画疑似标签——结构层必须有人工依据。
 */
interface Row {
  school: string;
  host: string;
  kind: string;
  note: string;
}

const rows = ref<Row[]>([]);
const saving = ref(false);
const loaded = ref(false);

const kindOptions = [
  { value: "group-school", label: "集团校" },
  { value: "cloud-class", label: "云校班" },
  { value: "trusteeship", label: "托管" },
];

const { data, isLoading, refetch } = useQuery<SchoolGroup[]>({
  queryKey: ["plugin:members:school-groups"],
  queryFn: async () => {
    const { data } = await schoolGroupsApiClient.list();
    return data.groups || [];
  },
});

watch(
  data,
  (value) => {
    if (!loaded.value && Array.isArray(value)) {
      rows.value = value.map((g) => ({
        school: g.school || "",
        host: g.host || "",
        kind: g.kind || "group-school",
        note: g.note || "",
      }));
      loaded.value = true;
    }
  },
  { immediate: true },
);

const valid = (row: Row) => row.school.trim() !== "" && row.host.trim() !== "";
const validCount = () => rows.value.filter(valid).length;

const addRow = () => {
  rows.value.push({ school: "", host: "", kind: "group-school", note: "" });
};

const removeRow = (index: number) => {
  rows.value.splice(index, 1);
};

const handleSave = async () => {
  saving.value = true;
  try {
    const payload = rows.value
      .filter(valid)
      .map((r) => ({
        school: r.school.trim(),
        host: r.host.trim(),
        kind: r.kind,
        note: r.note.trim(),
      }));
    await schoolGroupsApiClient.save(payload);
    const verify = await schoolGroupsApiClient.list();
    if (!Array.isArray(verify?.data?.groups) || verify.data.groups.length !== payload.length) {
      Toast.error("保存未生效，登录状态可能已过期，请刷新页面后重试");
      await refetch();
      return;
    }
    Toast.success(`已保存 ${payload.length} 条集团归属`);
    await refetch();
  } catch (error) {
    Toast.error(errorMessage(error, "保存失败，请稍后重试"));
  } finally {
    saving.value = false;
  }
};
</script>

<template>
  <VCard>
    <div class="p-5">
      <div class="mb-4 flex items-center justify-between">
        <div>
          <h3 class="text-sm font-semibold text-gray-900">集团归属（人工可信）</h3>
          <p class="mt-1 text-xs text-gray-500">
            同属一个主办校的成员之间会画出集团校实线；留空的由 AI 字典推断，只显示疑似标签。
          </p>
        </div>
        <div class="flex items-center gap-2">
          <span class="rounded-full bg-gray-100 px-2 py-0.5 text-xs font-normal text-gray-500">
            {{ validCount() }} 条
          </span>
          <VButton size="sm" type="secondary" @click="addRow">
            <template #icon><IconAddCircle /></template>
            添加
          </VButton>
          <VButton size="sm" :loading="saving" @click="handleSave">保存</VButton>
        </div>
      </div>

      <VLoading v-if="isLoading" />
      <div
        v-else-if="!rows.length"
        class="rounded-lg border border-dashed border-gray-300 bg-gray-50/50 py-8 text-center text-sm text-gray-500"
      >
        还没配置集团归属。添加一行后，同集团成员之间会自动连线。
      </div>
      <table v-else class="w-full border-collapse text-sm">
        <thead>
          <tr class="border-b border-gray-200 text-left text-xs font-medium text-gray-500">
            <th class="py-2 pr-3">学校</th>
            <th class="py-2 pr-3">集团主办校</th>
            <th class="py-2 pr-3">关系类型</th>
            <th class="py-2 pr-3">说明</th>
            <th class="py-2"></th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="(row, index) in rows"
            :key="index"
            class="border-b border-gray-100 align-middle transition-colors hover:bg-gray-50/70"
          >
            <td class="py-2.5 pr-3">
              <input v-model="row.school" class=":uno: h-9 w-full rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500" style="border: 1px solid #d1d5db" placeholder="成员档案里的学校全称" />
            </td>
            <td class="py-2.5 pr-3">
              <input v-model="row.host" class=":uno: h-9 w-full rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500" style="border: 1px solid #d1d5db" placeholder="主办校全称" />
            </td>
            <td class="py-2.5 pr-3">
              <select v-model="row.kind" class=":uno: h-9 w-full rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500" style="border: 1px solid #d1d5db">
                <option v-for="option in kindOptions" :key="option.value" :value="option.value">
                  {{ option.label }}
                </option>
              </select>
            </td>
            <td class="py-2.5 pr-3">
              <input v-model="row.note" class=":uno: h-9 w-full rounded-md bg-white px-2.5 text-sm outline-none transition-colors focus:border-blue-500" style="border: 1px solid #d1d5db" placeholder="可选" />
            </td>
            <td class="py-2.5 text-right">
              <VButton size="xs" type="secondary" @click="removeRow(index)">
                <template #icon><IconDeleteBin /></template>
              </VButton>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </VCard>
</template>
