<script lang="ts" setup>
import { axiosInstance } from "@halo-dev/api-client";
import {
  Dialog,
  IconArrowDown,
  IconRefreshLine,
  Toast,
  VButton,
  VCard,
  VDropdown,
  VDropdownItem,
  VLoading,
  VPageHeader,
  VSwitch,
} from "@halo-dev/components";
import { useQuery, useQueryClient } from "@tanstack/vue-query";
import { computed, ref } from "vue";
import { membersBatchApiClient, membersCoreApiClient } from "@/api";
import { QK_MEMBER_VERIFIED, invalidateMemberViews } from "@/api/query-keys";
import { useMemberGroupFetch } from "@/composables/use-group-fetch";
import { errorMessage } from "@/utils/error";
import type { Member } from "@/types";

/** 控制台插件设置接口返回的表单结构（这里只用到字段名与当前值）。 */
interface SettingField {
  name?: string;
  value?: unknown;
}
interface SettingForm {
  formSchema?: SettingField[];
}

/*
 * 「已认证」标识的统一开关页。
 *
 * 为什么单开一页：徽标是逐张成员卡渲染的，若只能进每个人的编辑弹窗去改，
 * 成员一多就要来回开十几个弹窗；这里一屏列完 + 搜索 + 全部开关，改完即时生效。
 *
 * 三级取值（与主题 cards.html 保持一致）：
 *   spec.verified = true  → 一定显示
 *   spec.verified = false → 一定不显示
 *   spec.verified = null  → 跟随插件设置里的全局默认（设置 → 前台展示 → 显示「已认证」标识）
 */

const queryClient = useQueryClient();
const { groups } = useMemberGroupFetch();

const keyword = ref("");
const savingNames = ref<string[]>([]);
const bulkRunning = ref(false);

const { data: members, isLoading, isFetching, refetch } = useQuery<Member[]>({
  queryKey: [QK_MEMBER_VERIFIED],
  // 只看已通过的成员：没通过的成员前台压根不渲染卡片，列在这里只会干扰判断。
  queryFn: async () => {
    const { data } = await membersBatchApiClient.member.list({
      page: 1,
      size: 10000,
      status: "APPROVED",
    });
    return data.items || [];
  },
});

/**
 * 全局默认（设置 → 前台展示）：要不要显示徽标 + 用哪个模板。
 * 值藏在 spec.forms[].formSchema[].value 里，按字段名各取一次。
 * 读不到（无权限 / 接口变动）就按「显示 + 默认款」兜底，与插件侧 effective* 的默认一致。
 */
const { data: globalDisplay } = useQuery<{ show: boolean; style: string }>({
  queryKey: [QK_MEMBER_VERIFIED, "default"],
  staleTime: 60_000,
  queryFn: async () => {
    try {
      const { data } = await axiosInstance.get(
        "/apis/api.console.halo.run/v1alpha1/plugins/PluginMembers/setting"
      );
      const forms: SettingForm[] = data?.spec?.forms || [];
      const fields = forms.flatMap((form: SettingForm) => form.formSchema || []);
      const pick = (name: string) => fields.find((item) => item.name === name)?.value;
      return {
        show: pick("showVerifiedBadge") !== false,
        style: String(pick("verifiedStyle") || "classic") === "gold" ? "gold" : "classic",
      };
    } catch {
      return { show: true, style: "classic" };
    }
  },
});

const defaultVisible = computed(() => globalDisplay.value?.show !== false);
const defaultStyle = computed(() => globalDisplay.value?.style || "classic");
const styleLabel = (style: string) => (style === "gold" ? "黑金款" : "默认款");

/** 下拉里显示什么。空值 = 跟随默认，按钮上不再重复写当前默认是哪种，面板里带一句说明。 */
const styleText = (member: Member) =>
  member.spec.verifiedStyle ? styleLabel(member.spec.verifiedStyle) : "跟随默认";

const styleOptions = computed(() => [
  { value: "", label: `跟随默认（当前：${styleLabel(defaultStyle.value)}）` },
  { value: "classic", label: "默认款（绿色）" },
  { value: "gold", label: "黑金款" },
]);

/** 工作证版式：历史数据为空按品牌红处理 */
const badgeStyleLabel = (value?: string) => (value === "gold" ? "黑金" : "品牌红");
const badgeStyleOptions = [
  { value: "red", label: "品牌红（默认）" },
  { value: "gold", label: "黑金" },
];

const groupLabelOf = (groupName?: string) => {
  if (!groupName) return "未分组";
  const hit = groups.value?.find((item) => item.metadata.name === groupName);
  return hit?.spec?.displayName || groupName;
};

const filteredMembers = computed(() => {
  const kw = keyword.value.trim().toLowerCase();
  const list = members.value || [];
  if (!kw) return list;
  return list.filter((member) => {
    const haystack = [
      member.spec.displayName,
      member.spec.school,
      member.spec.schoolAlias,
      member.spec.qq,
      groupLabelOf(member.spec.groupName),
    ]
      .filter(Boolean)
      .join(" ")
      .toLowerCase();
    return haystack.includes(kw);
  });
});

/** 当前生效值：成员自己设过就听成员的，没设过跟全局默认。 */
const isVisible = (member: Member) =>
  member.spec.verified != null ? member.spec.verified : defaultVisible.value;

/** 「单独设置过」既可能是显示状态，也可能是模板 —— 两个字段任一非空都算。 */
const isOverridden = (member: Member) =>
  member.spec.verified != null || member.spec.verifiedStyle != null || member.spec.badgeStyle != null;

const overriddenCount = computed(
  () => (members.value || []).filter((member) => isOverridden(member)).length
);

const writeVerified = async (member: Member, next: boolean | null) => {
  const name = member.metadata.name;
  await membersCoreApiClient.member.patch(name, [
    next === null
      ? { op: "remove", path: "/spec/verified" }
      : { op: "add", path: "/spec/verified", value: next },
  ]);
  // 就地改本地缓存：一次开关不值得整页重拉，重拉还会让列表跳动。
  if (next === null) {
    delete member.spec.verified;
  } else {
    member.spec.verified = next;
  }
  void invalidateMemberViews(queryClient);
};

/**
 * 写模板。空值 = 跟随全局默认，用 remove 把字段摘掉。
 *
 * ⚠️ JSON Patch 的 remove 打在**不存在**的路径上会 500
 * （`JsonPatchException: no such path in target JSON document`），
 * 所以先看本地这份数据有没有这个字段，没有就直接跳过（本来就是「跟随默认」）。
 */
const handleStyleChange = async (member: Member, value: string) => {
  const name = member.metadata.name;
  if (savingNames.value.includes(name)) return;
  const next = value === "" ? null : value;
  if (next === null && member.spec.verifiedStyle == null) return;
  savingNames.value = [...savingNames.value, name];
  try {
    await membersCoreApiClient.member.patch(name, [
      next === null
        ? { op: "remove", path: "/spec/verifiedStyle" }
        : { op: "add", path: "/spec/verifiedStyle", value: next },
    ]);
    if (next === null) {
      delete member.spec.verifiedStyle;
    } else {
      member.spec.verifiedStyle = next;
    }
    void invalidateMemberViews(queryClient);
    Toast.success(
      next === null
        ? `${member.spec.displayName}：模板已恢复跟随全局默认`
        : `${member.spec.displayName}：模板已设为${styleLabel(next)}`
    );
  } catch (error: unknown) {
    Toast.error(errorMessage(error, "保存失败"));
    void refetch();
  } finally {
    savingNames.value = savingNames.value.filter((item) => item !== name);
  }
};

/** 逐成员切换工作证版式（黑金 / 品牌红） */
const handleBadgeStyleChange = async (member: Member, value: string) => {
  const name = member.metadata.name;
  if (savingNames.value.includes(name)) return;
  savingNames.value = [...savingNames.value, name];
  try {
    await membersCoreApiClient.member.patch(name, [
      { op: "add", path: "/spec/badgeStyle", value },
    ]);
    member.spec.badgeStyle = value;
    void invalidateMemberViews(queryClient);
    Toast.success(`${member.spec.displayName}：工作证版式已设为${badgeStyleLabel(value)}`);
  } catch (error: unknown) {
    Toast.error(errorMessage(error, "保存失败"));
    void refetch();
  } finally {
    savingNames.value = savingNames.value.filter((item) => item !== name);
  }
};

const handleToggle = async (member: Member, value: boolean) => {  const name = member.metadata.name;
  if (savingNames.value.includes(name)) return;
  savingNames.value = [...savingNames.value, name];
  try {
    await writeVerified(member, value);
    Toast.success(value ? `${member.spec.displayName}：已显示认证标识` : `${member.spec.displayName}：已隐藏认证标识`);
  } catch (error: unknown) {
    Toast.error(errorMessage(error, "保存失败"));
    void refetch();
  } finally {
    savingNames.value = savingNames.value.filter((item) => item !== name);
  }
};

const handleReset = async (member: Member) => {
  const name = member.metadata.name;
  if (savingNames.value.includes(name)) return;
  savingNames.value = [...savingNames.value, name];
  try {
    await writeVerified(member, null);
    Toast.success(`${member.spec.displayName}：已恢复跟随全局默认`);
  } catch (error: unknown) {
    Toast.error(errorMessage(error, "保存失败"));
    void refetch();
  } finally {
    savingNames.value = savingNames.value.filter((item) => item !== name);
  }
};

/** 批量：只作用于「当前筛选出来的这些成员」，避免误伤没在看的人。 */
const handleApplyAll = (value: boolean) => {
  const targets = [...filteredMembers.value];
  if (!targets.length) return;
  Dialog.warning({
    title: value ? "把这些成员都设为显示？" : "把这些成员都设为不显示？",
    description: `将对当前列表中的 ${targets.length} 位成员写入「${value ? "显示" : "不显示"}」，覆盖他们各自的设置。`,
    confirmType: value ? "primary" : "danger",
    onConfirm: async () => {
      bulkRunning.value = true;
      let success = 0;
      const failed: string[] = [];
      // 逐条写：批量接口只覆盖审核/分组/删除，这里靠小而稳的串行，失败也能说清是谁没成。
      for (const member of targets) {
        try {
          await writeVerified(member, value);
          success += 1;
        } catch {
          failed.push(member.spec.displayName || member.metadata.name);
        }
      }
      bulkRunning.value = false;
      if (failed.length) {
        Toast.warning(`已设置 ${success} 位，失败 ${failed.length} 位：${failed.slice(0, 5).join("、")}`);
      } else {
        Toast.success(`已设置 ${success} 位成员`);
      }
      void refetch();
    },
  });
};
</script>

<template>
  <VPageHeader title="认证标识">
    <template #actions>
      <VButton size="sm" type="secondary" @click="$router.push('/members')">返回成员管理</VButton>
      <VButton v-tooltip="'刷新'" aria-label="刷新成员列表" size="sm" ghost @click="refetch()">
        <template #icon>
          <IconRefreshLine :class="{ ':uno: animate-spin': isFetching }" class=":uno: h-4 w-4" />
        </template>
      </VButton>
    </template>
  </VPageHeader>

  <div class=":uno: space-y-4 p-4">
    <div class=":uno: rounded-lg border border-gray-200 bg-white/90 p-4 text-sm text-gray-600 shadow-sm">
      <div class=":uno: mb-1 font-semibold text-gray-900">成员卡上的「已认证」徽标可以逐个开关、逐个换模板</div>
      没有单独设置过的成员跟随全局默认（当前：<span class=":uno: font-semibold text-gray-900">{{
        defaultVisible ? "显示" : "不显示"
      }}</span>，模板：<span class=":uno: font-semibold text-gray-900">{{ styleLabel(defaultStyle) }}</span>），
      全局默认在「设置 → 前台展示」里改。
      <div class=":uno: mt-1 text-xs text-gray-500">
        徽标只在成员卡渲染时决定要不要输出，不影响成员的审核状态；「待补全」标识不受这里影响。
        「模板」列把个别成员换成黑金款，就能在全局关掉徽标的前提下单独亮出这几位。
      </div>
    </div>

    <VCard>
      <template #header>
        <div class=":uno: flex w-full flex-wrap items-center justify-between gap-2 px-4 py-2">
          <div class=":uno: flex flex-wrap items-center gap-3">
            <input
              v-model="keyword"
              type="search"
              placeholder="搜索成员名称 / 学校 / QQ / 分组"
              class=":uno: h-9 w-64 rounded-md border border-gray-300 px-3 text-sm outline-none focus:border-primary"
            />
            <span class=":uno: text-xs text-gray-500">
              共 {{ filteredMembers.length }} 位
              <template v-if="overriddenCount">· 其中 {{ overriddenCount }} 位单独设置过</template>
            </span>
          </div>
          <div class=":uno: flex items-center gap-2">
            <VButton size="sm" :disabled="bulkRunning || !filteredMembers.length" @click="handleApplyAll(true)">
              全部显示
            </VButton>
            <VButton
              size="sm"
              type="danger"
              :disabled="bulkRunning || !filteredMembers.length"
              @click="handleApplyAll(false)"
            >
              全部不显示
            </VButton>
          </div>
        </div>
      </template>

      <VLoading v-if="isLoading" />
      <div
        v-else-if="!filteredMembers.length"
        class=":uno: py-12 text-center text-sm text-gray-500"
      >
        没有符合条件的成员
      </div>
      <table v-else class="w-full">
        <thead>
          <tr class=":uno: border-b border-gray-100 text-left text-xs text-gray-500">
            <th class=":uno: px-4 py-2 font-normal">成员</th>
            <th class=":uno: px-4 py-2 font-normal">学校</th>
            <th class=":uno: px-4 py-2 font-normal">分组</th>
            <th class=":uno: px-4 py-2 font-normal">模板</th>
            <th class=":uno: px-4 py-2 font-normal">工作证版式</th>
            <th class=":uno: px-4 py-2 text-right font-normal">认证标识</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="member in filteredMembers"
            :key="member.metadata.name"
            class=":uno: border-b border-gray-100 last:border-b-0 hover:bg-gray-50"
          >
            <td class=":uno: px-4 py-2.5">
              <div class=":uno: flex items-center gap-2">
                <span class=":uno: text-sm text-gray-900">{{ member.spec.displayName }}</span>
                <span
                  v-if="isOverridden(member)"
                  class=":uno: rounded bg-gray-100 px-1.5 py-0.5 text-[11px] text-gray-600"
                  title="这位成员的显示状态或模板单独设置过，不再跟随全局默认"
                >已单独设置</span>
              </div>
            </td>
            <td class=":uno: px-4 py-2.5 text-sm text-gray-600">
              {{ member.spec.schoolAlias || member.spec.school || "—" }}
            </td>
            <td class=":uno: px-4 py-2.5 text-sm text-gray-600">
              {{ groupLabelOf(member.spec.groupName) }}
            </td>
            <td class=":uno: px-4 py-2.5">
              <!-- 模板选择用 Halo 自己的 VDropdown：原生 select 的展开面板是系统绘制的
                   （方角、系统蓝高亮），在控制台里非常突兀，样式也没法改。 -->
              <VDropdown placement="bottom-end" :distance="6">
                <button
                  type="button"
                  :disabled="savingNames.includes(member.metadata.name)"
                  class=":uno: inline-flex h-8 w-[7.5rem] cursor-pointer items-center justify-between gap-2 rounded-md border border-gray-200 bg-white px-2.5 text-sm text-gray-700 transition-colors hover:border-gray-300 hover:bg-gray-50 disabled:cursor-default disabled:opacity-60"
                >
                  <span class=":uno: truncate">{{ styleText(member) }}</span>
                  <IconArrowDown class=":uno: h-3.5 w-3.5 shrink-0 text-gray-400" />
                </button>
                <template #popper>
                  <VDropdownItem
                    v-for="option in styleOptions"
                    :key="option.value"
                    :selected="(member.spec.verifiedStyle || '') === option.value"
                    @click="handleStyleChange(member, option.value)"
                  >
                    <span class=":uno: whitespace-nowrap">{{ option.label }}</span>
                  </VDropdownItem>
                </template>
              </VDropdown>
            </td>
            <td class=":uno: px-4 py-2.5">
              <VDropdown>
                <button
                  type="button"
                  :disabled="savingNames.includes(member.metadata.name)"
                  class=":uno: inline-flex h-8 w-[7.5rem] cursor-pointer items-center justify-between gap-2 rounded-md border px-2.5 text-sm transition-colors disabled:cursor-default disabled:opacity-60"
                  :class="member.spec.badgeStyle === 'gold'
                    ? 'border-[#d8b45c] bg-[#fff8e4] text-[#8a6a1f] hover:bg-[#fff0c9]'
                    : 'border-[#e0a7a7] bg-[#fff2f2] text-[#a63d3d] hover:bg-[#ffe6e6]'"
                >
                  <span class=":uno: truncate">{{ badgeStyleLabel(member.spec.badgeStyle) }}</span>
                  <IconArrowDown class=":uno: h-3.5 w-3.5 shrink-0 opacity-70" />
                </button>
                <template #popper>
                  <VDropdownItem
                    v-for="option in badgeStyleOptions"
                    :key="option.value"
                    :selected="(member.spec.badgeStyle || 'red') === option.value"
                    @click="handleBadgeStyleChange(member, option.value)"
                  >
                    <span class=":uno: whitespace-nowrap">{{ option.label }}</span>
                  </VDropdownItem>
                </template>
              </VDropdown>
            </td>
            <td class=":uno: px-4 py-2.5">
              <div class=":uno: flex items-center justify-end gap-3">
                <button
                  v-if="member.spec.verified != null"
                  type="button"
                  class=":uno: cursor-pointer text-xs text-gray-500 hover:text-primary"
                  @click="handleReset(member)"
                >
                  跟随默认
                </button>
                <VSwitch
                  :model-value="isVisible(member)"
                  :loading="savingNames.includes(member.metadata.name)"
                  @change="(value: boolean) => handleToggle(member, value)"
                />
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </VCard>
  </div>
</template>
