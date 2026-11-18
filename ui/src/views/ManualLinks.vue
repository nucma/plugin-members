<script lang="ts" setup>
import {
  IconAddCircle,
  IconDeleteBin,
  IconInformation,
  IconLink,
  IconRefreshLine,
  Toast,
  VButton,
  VCard,
  VLoading,
  VPageHeader,
} from "@halo-dev/components";
import { useQuery, useQueryClient } from "@tanstack/vue-query";
import { computed, ref } from "vue";
import { manualLinksApiClient, membersBatchApiClient, schoolAffinityApiClient } from "@/api";
import type { ManualLink } from "@/api";
import { QK_MANUAL_LINKS } from "@/api/query-keys";
import { errorMessage } from "@/utils/error";
import type { Member } from "@/types";
import MemberCombo from "@/components/MemberCombo.vue";
import StrengthSelect from "@/components/StrengthSelect.vue";

/*
 * 「关联配置」页：手动维护成员之间的关系。
 *
 * 为什么要手动：AI 只能从公开网页推断校与校的关系，很多加盟 / 旗下 / 线下往来
 * 搜不到；而且「重庆校墙联和谁有关」这类关系，得由联盟自己说了算。
 *
 * 语义（前台 network.js 按此消费）：
 *   - 只要一端是组织型成员（名字含「校墙联 / 联盟 / 总会 / 联合会」），
 *     这条关系就以本页配置为准 —— 没配的 AI 边会被前台移除；
 *   - 其余成员之间：AI 结果照常显示，本页配的作为补充一并保留。
 *
 * 每行 = 成员A + 成员B + 强度 + 说明。两端都能从已通过成员里下拉选，也可以直接手输
 * 校名（成员没入库、或只想按学校关联时用）。强度分强 / 中 / 弱三档，说明会显示在
 * 前台关系卡上（如「开展学校合作」「联合举办活动」），留空则用默认的类别文案。
 */

interface Row {
  a: string;
  b: string;
  strength: number;
  note: string;
}

const queryClient = useQueryClient();
const saving = ref(false);
const refreshing = ref(false);
const rows = ref<Row[]>([]);
const loaded = ref(false);

/** 强度下拉：值就是前台用的 0-1 强度，强≥0.7 / 中≥0.45 / 弱<0.45。 */
const strengthOptions = [
  { value: 0.85, label: "强关联（金色）", dot: "bg-amber-400" },
  { value: 0.6, label: "中关联（绿色）", dot: "bg-emerald-400" },
  { value: 0.4, label: "弱关联（朱红）", dot: "bg-red-400" },
];

/** 已通过成员，供两端下拉选；同时收集校名做输入建议。 */
const { data: members, isLoading: membersLoading } = useQuery<Member[]>({
  queryKey: ["plugin:members:manual-links", "members"],
  queryFn: async () => {
    const { data } = await membersBatchApiClient.member.list({
      page: 1,
      size: 10000,
      status: "APPROVED",
    });
    return data.items || [];
  },
});

const { isLoading: linksLoading, refetch } = useQuery<ManualLink[]>({
  queryKey: [QK_MANUAL_LINKS],
  queryFn: async () => {
    const { data } = await manualLinksApiClient.list();
    return data.links || [];
  },
  onSuccess(links) {
    if (!loaded.value) {
      rows.value = links.map((l) => ({
        a: l.a || "",
        b: l.b || "",
        strength: l.strength || 0.6,
        note: l.note || "",
      }));
      loaded.value = true;
    }
  },
});

const addRow = () => {
  rows.value.push({ a: "", b: "", strength: 0.6, note: "" });
};

const removeRow = (index: number) => {
  rows.value.splice(index, 1);
};

const isValid = (row: Row) => row.a.trim() !== "" && row.b.trim() !== "" && row.a.trim() !== row.b.trim();
const validCount = computed(() => rows.value.filter(isValid).length);

const handleSave = async () => {
  if (!validCount.value) {
    Toast.warning("请至少填一条有效的关联（两端名称不同）");
    return;
  }
  saving.value = true;
  try {
    // 只存有效行；去掉首尾空格，避免前台匹配不上。note 允许留空。
    const payload = rows.value
      .filter(isValid)
      .map((r) => ({ a: r.a.trim(), b: r.b.trim(), strength: r.strength, note: r.note.trim() }));
    await manualLinksApiClient.save(payload);
    // 会话过期时后端会把写请求重定向到登录页，HTTP 仍是 200 但响应是 HTML，
    // axios 不会抛错——不回读就会把「没存上」误报成成功。回读确认条数一致再提示。
    const verify = await manualLinksApiClient.list();
    const saved = verify?.data?.links;
    if (!Array.isArray(saved) || saved.length !== payload.length) {
      Toast.error("保存未生效，登录状态可能已过期，请刷新页面后重新保存");
      await queryClient.invalidateQueries({ queryKey: [QK_MANUAL_LINKS] });
      await refetch();
      return;
    }
    Toast.success(`已保存 ${payload.length} 条关联`);
    await queryClient.invalidateQueries({ queryKey: [QK_MANUAL_LINKS] });
    await refetch();
  } catch (error) {
    Toast.error(errorMessage(error, "保存失败，请稍后重试"));
  } finally {
    saving.value = false;
  }
};

/**
 * 立刻跑一轮 AI 关联分析（POST school-affinity/refresh）。
 *
 * 平时不需要点：成员审批通过约 10 分钟后会自动跑一轮，批量通过合并成一轮。
 * 这个按钮只是给「刚改完成员/学校、想马上看到前台连线」的场景省时间。
 */
const handleRefreshAffinity = async () => {
  if (refreshing.value) return;
  refreshing.value = true;
  try {
    const { data } = await schoolAffinityApiClient.refresh();
    if (!data.enabled) {
      if (data.reason === "ai-unavailable") {
        Toast.warning("AI 暂时不可用：请确认已安装并启用 AI Foundation，且配置了默认语言模型");
      } else {
        Toast.warning("插件设置里的「启用学校关联分析」还没打开，打开后再试");
      }
      return;
    }
    if (data.reason === "pending") {
      Toast.warning("上一轮分析失败或还在冷却中，请稍后再试");
      return;
    }
    if (data.reason === "ai-failed") {
      // 模型没配默认语言模型 / 调用超时：前台仍是上一份缓存，不能报「已完成」。
      Toast.warning("这轮没跑通：请检查 AI Foundation 的默认语言模型是否已配置，前台仍显示上一份结果");
      return;
    }
    const count = Array.isArray(data.links) ? data.links.length : 0;
    Toast.success(
      `分析完成：${count} 条 AI 关联${validCount.value ? `（另有 ${validCount.value} 条手动关联）` : ""}`,
    );
  } catch (error) {
    Toast.error(errorMessage(error, "分析失败，请稍后重试"));
  } finally {
    refreshing.value = false;
  }
};
</script>

<template>
  <VPageHeader title="关联配置">
    <template #description>
      手动维护成员之间的关系。涉及「校墙联 / 联盟」这类组织的关系只认这里；其他关系与 AI 分析并存。
    </template>
    <template #actions>
      <VButton class="shrink-0" size="sm" type="secondary" @click="$router.push('/members')">返回成员管理</VButton>
      <VButton
        class="shrink-0 whitespace-nowrap"
        size="sm"
        type="secondary"
        :loading="refreshing"
        @click="handleRefreshAffinity"
      >
        <template #icon><IconRefreshLine /></template>
        重新分析
      </VButton>
      <VButton class="shrink-0 whitespace-nowrap" size="sm" type="secondary" @click="addRow">
        <template #icon><IconAddCircle /></template>
        添加关联
      </VButton>
      <VButton class="shrink-0" size="sm" type="secondary" :loading="saving" @click="handleSave">保存</VButton>
    </template>
  </VPageHeader>

  <div class="px-4 pb-8">
    <!-- 规则说明：把最容易踩坑的语义放在最显眼处 -->
    <div class="mb-4 flex gap-2.5 rounded-lg border border-blue-100 bg-blue-50/70 px-4 py-3 text-xs leading-relaxed text-gray-600">
      <IconInformation class="mt-0.5 shrink-0 text-blue-500" />
      <div>
        <p><b class="font-medium text-gray-800">组织关系只认这里：</b>凡一端是「校墙联 / 联盟 / 总会」，AI 判的关联会被前台移除，只显示下表配的。</p>
        <p class="mt-0.5"><b class="font-medium text-gray-800">其他成员：</b>下表配的与 AI 分析结果并存；同一对成员只显示强度较高的那条。</p>
        <p class="mt-0.5"><b class="font-medium text-gray-800">关于「重新分析」：</b>AI 平时只在成员审批通过约 10 分钟后自动跑一轮；想立刻看到新连线，点右上角「重新分析」当场算一次（需插件设置里已开启学校关联分析）。</p>
      </div>
    </div>

    <VCard>
      <div class="p-5">
        <div class="mb-4 flex items-center justify-between">
          <div>
            <p class="flex items-center gap-2 text-sm font-semibold text-gray-900">
              成员关联列表
              <span class="rounded-full bg-gray-100 px-2 py-0.5 text-xs font-normal text-gray-500">{{ validCount }} 条</span>
            </p>
            <p class="mt-1 text-xs text-gray-500">
              下拉按成员名称显示、输入学校名也能搜到；也可直接手输校名。强度决定颜色，说明显示在关系卡上。
            </p>
          </div>
        </div>

        <VLoading v-if="linksLoading || membersLoading" />

        <div
          v-else-if="!rows.length"
          class="rounded-lg border border-dashed border-gray-300 bg-gray-50/50 py-12 text-center"
        >
          <IconLink class="mx-auto mb-2 text-2xl text-gray-300" />
          <p class="text-sm text-gray-600">还没有手动关联</p>
          <p class="mt-1 text-xs text-gray-400">点「添加关联」开始配置，填清楚谁和谁、有多近、为什么。</p>
          <VButton class="mt-3 shrink-0" size="sm" type="secondary" @click="addRow">
            <template #icon><IconAddCircle /></template>
            添加第一条关联
          </VButton>
        </div>

        <div v-else class="overflow-x-auto">
          <table class="w-full border-collapse text-sm">
            <thead>
              <tr class="border-b border-gray-200 text-left text-xs font-medium text-gray-500">
                <th class="w-9 py-2.5 font-medium">#</th>
                <th class="py-2.5 pr-3 font-medium">成员 / 学校 A</th>
                <th class="py-2.5 pr-3 font-medium">成员 / 学校 B</th>
                <th class="py-2.5 pr-3 font-medium">关联说明</th>
                <th class="w-44 py-2.5 pr-3 font-medium">关联强度</th>
                <th class="w-12 py-2.5 font-medium"></th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="(row, index) in rows"
                :key="index"
                class="border-b border-gray-100 align-middle transition-colors hover:bg-gray-50/70"
                :class="!isValid(row) ? 'opacity-60' : ''"
              >
                <td class="py-2.5 text-gray-400">{{ index + 1 }}</td>
                <td class="py-2.5 pr-3">
                  <MemberCombo
                    v-model="row.a"
                    :members="members || []"
                    :id="`manual-link-a-${index}`"
                    placeholder="选成员或输入校名"
                  />
                </td>
                <td class="py-2.5 pr-3">
                  <MemberCombo
                    v-model="row.b"
                    :members="members || []"
                    :id="`manual-link-b-${index}`"
                    placeholder="选成员或输入校名"
                  />
                </td>
                <td class="py-2.5 pr-3">
                  <input
                    v-model="row.note"
                    type="text"
                    placeholder="如：开展学校合作"
                    class="w-full rounded-md border border-gray-300 bg-white px-2.5 py-2 text-sm outline-none transition placeholder:text-gray-400 focus:border-blue-400 focus:ring-2 focus:ring-blue-100"
                  />
                </td>
                <td class="w-44 py-2.5 pr-3">
                  <StrengthSelect v-model="row.strength" :options="strengthOptions" />
                </td>
                <td class="py-2.5 text-right">
                  <button
                    type="button"
                    class="rounded p-1.5 text-gray-400 transition-colors hover:bg-red-50 hover:text-red-500"
                    title="删除这条"
                    @click="removeRow(index)"
                  >
                    <IconDeleteBin />
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <p v-if="rows.length" class="mt-3 text-xs text-gray-400">
          说明留空时，关系卡会用默认文案（组织关系显示「旗下成员 / 加盟」，其他显示类别名）。
        </p>
      </div>
    </VCard>
  </div>
</template>
