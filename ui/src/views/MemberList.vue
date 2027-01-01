<script lang="ts" setup>
import MembersCard from "@/components/MembersCard.vue";
import StudentCountPanel from "@/components/StudentCountPanel.vue";
import { groupMembers, type GroupWithMembers } from "@/utils/group-members";
import {
  IconExternalLinkLine,
  IconRefreshLine,
  VButton,
  VLoading,
  VPageHeader,
  VSpace,
} from "@halo-dev/components";
import { useQuery } from "@tanstack/vue-query";
import { computed, defineAsyncComponent, ref, shallowRef } from "vue";
import { useUiPermissions } from "@/composables/use-ui-permissions";
import { membersBatchApiClient, membersCoreApiClient } from "@/api";
import { QK_GROUPED_MEMBERS } from "@/api/query-keys";
import TeamLineIcon from "@/components/TeamLineIcon";
import ListFilterSelect from "@/components/ListFilterSelect.vue";

import type { Member } from "@/types";

const GroupCreationModal = defineAsyncComponent(
  () => import("@/components/GroupCreationModal.vue"),
);
const MemberImportModal = defineAsyncComponent(
  () => import("@/components/MemberImportModal.vue"),
);

const { can, isError: permissionsError, isLoading: permissionsLoading, refetch: refetchPermissions } = useUiPermissions();

const handleRouteToFront = () => {
  window.open("/members", "_blank", "noopener,noreferrer");
};

const groupCreationModalVisible = ref(false);
const memberImportModalVisible = ref(false);
const selectedStatusFilter = shallowRef<string>("all");
// 默认「手动顺序」：前台展示的就是这个顺序，管理员一进页面就能看到并拖动。
const selectedSortFilter = shallowRef<string>("sortOrder-asc");

const statusFilterOptions = [
  { label: "全部", value: "all" },
  { label: "已通过", value: "APPROVED" },
  { label: "待审核", value: "PENDING" },
  { label: "已拒绝", value: "REJECTED" },
];

const sortFilterOptions = [
  { label: "手动顺序", value: "sortOrder-asc" },
  { label: "创建时间 ↓", value: "createdTime-desc" },
  { label: "创建时间 ↑", value: "createdTime-asc" },
  { label: "名称 A-Z", value: "name-asc" },
  { label: "名称 Z-A", value: "name-desc" },
];

const { data, isLoading, isFetching, isError, refetch } = useQuery<GroupWithMembers[]>({
  queryKey: [QK_GROUPED_MEMBERS, selectedStatusFilter, selectedSortFilter],
  queryFn: async () => {
    const { data: groupsData } = await membersCoreApiClient.memberGroup.list();
    // 控制台分组是纯前端聚合：必须拿到全量成员才能按分组归堆，
    // 服务端没有「按分组聚合成员」的接口，分页拉取会让分组统计失真。
    // 当前站点规模（个位数到百级成员）下全量一次可接受；状态与排序已下推服务端。
    const params: Record<string, unknown> = { page: 1, size: 10000 };
    if (selectedStatusFilter.value !== "all") params.status = selectedStatusFilter.value;
    params.sort = selectedSortFilter.value;
    const { data: membersData } = await membersBatchApiClient.member.list(params);
    return groupMembers(groupsData.items || [], membersData.items || []);
  },
  // 有成员/分组正在删除时轮询反映进度。1s 全量重拉太重，降到 3s；
  // 后台标签页默认暂停轮询（refetchIntervalInBackground=false）。
  refetchInterval: (data) => {
    const hasDeleting = data?.some((g) =>
      g.members.some((m: Member) => !!m.metadata.deletionTimestamp)
    ) || data?.some((g) => !!g.group?.metadata.deletionTimestamp);
    return hasDeleting ? 3000 : false;
  },
});

const filteredGroups = computed(() => data.value || []);

// 只有「手动顺序」才允许拖动：其它排序是服务端算出来的，拖完界面立刻会被下一次
// refetch 按时间/名称排回去，看起来就像「没拖动成功」。
const manualOrder = computed(() => selectedSortFilter.value === "sortOrder-asc");
</script>
<template>
  <VPageHeader title="成员管理">
    <template #icon>
      <TeamLineIcon />
    </template>
    <template #actions>
      <VButton size="sm" type="secondary" @click="$router.push('/members/submits')">自助提交管理</VButton>
      <!-- /members/claims 路由要求 manage：只有 view 的账号点进去只会看到无权限页。 -->
      <VButton
        v-permission="['plugin:members:manage']"
        size="sm"
        type="secondary"
        @click="$router.push('/members/claims')"
      >认领链接</VButton>
      <VButton
        v-permission="['plugin:members:manage']"
        size="sm"
        type="secondary"
        @click="$router.push('/members/verified')"
      >认证标识</VButton>
      <VButton
        v-permission="['plugin:members:manage']"
        size="sm"
        type="secondary"
        @click="$router.push('/members/badge-foil')"
      >工作证金箔</VButton>
      <VButton
        v-permission="['plugin:members:manage']"
        size="sm"
        type="secondary"
        @click="$router.push('/members/mail-templates')"
      >邮件模板</VButton>
      <VButton @click="handleRouteToFront" size="sm" ghost>
        <template #icon>
          <IconExternalLinkLine />
        </template>
        跳转到前台
      </VButton>
    </template>
  </VPageHeader>
  <div class=":uno: p-4">
    <div
      v-if="permissionsError"
      class=":uno: mb-4 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-700"
      role="alert"
    >
      <span>读取当前账号权限失败，管理按钮已暂时隐藏（后端仍会校验权限）。</span>
      <VButton size="xs" type="secondary" :loading="permissionsLoading" @click="refetchPermissions()">
        重试
      </VButton>
    </div>
    <div
      class=":uno: mb-4 flex flex-col gap-3 border border-gray-200 rounded-lg bg-white/90 p-3 shadow-sm md:flex-row md:items-center md:justify-between"
    >
      <VSpace v-permission="['plugin:members:manage']" class=":uno: flex-wrap">
        <VButton size="sm" @click="groupCreationModalVisible = true">新建分组</VButton>
        <VButton size="sm" @click="memberImportModalVisible = true">批量导入</VButton>
      </VSpace>

      <div class=":uno: flex items-center gap-2">
        <span
          v-if="manualOrder"
          class=":uno: mr-1 hidden text-xs text-gray-500 lg:inline"
        >长按卡片可拖动排序，前台同步</span>
        <ListFilterSelect v-model="selectedStatusFilter" label="状态" :items="statusFilterOptions" />
        <ListFilterSelect v-model="selectedSortFilter" label="排序" :items="sortFilterOptions" />

        <VButton
          v-tooltip="'刷新'"
          aria-label="刷新成员列表"
          size="sm"
          ghost
          @click="refetch()"
        >
          <template #icon>
            <IconRefreshLine
              :class="{ ':uno: animate-spin': isFetching }"
              class=":uno: h-4 w-4"
            />
          </template>
        </VButton>
      </div>
    </div>

    <VLoading v-if="isLoading" />

    <div
      v-else-if="isError"
      class=":uno: border border-gray-200 rounded-lg border-dashed bg-white py-12 text-center text-sm text-gray-500"
    >
      成员列表加载失败：可能是无权限或服务异常
      <div class=":uno: mt-3">
        <VButton size="sm" @click="refetch()">重试</VButton>
      </div>
    </div>

    <div class=":uno: space-y-4" v-else-if="filteredGroups.length">
      <MembersCard
        v-for="groupWithMembers in filteredGroups"
        :group-with-members="groupWithMembers"
        :sortable="manualOrder"
        :key="groupWithMembers.group?.metadata.name || 'ungrouped'"
      />
    </div>
    <div
      v-else
      class=":uno: border border-gray-200 rounded-lg border-dashed bg-white py-12 text-center text-sm text-gray-500"
    >
      暂无符合条件的成员
    </div>

    <div v-if="can('plugin:members:manage')" class=":uno: mt-6">
      <StudentCountPanel />
    </div>
  </div>

  <GroupCreationModal v-if="groupCreationModalVisible" @close="groupCreationModalVisible = false" />
  <MemberImportModal v-if="memberImportModalVisible" @close="memberImportModalVisible = false" />
</template>
