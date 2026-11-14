<script lang="ts" setup>
import { membersBatchApiClient, membersCoreApiClient } from "@/api";
import { invalidateMemberViews } from "@/api/query-keys";
import { useMemberGroupFetch } from "@/composables/use-group-fetch";
import { errorMessage } from "@/utils/error";
import type { GroupWithMembers } from "@/utils/group-members";
import type { Member, MemberGroup } from "@/types";
import {
  Dialog,
  IconArrowLeft,
  IconArrowRight,
  IconMore,
  Toast,
  VButton,
  VCard,
  VDropdown,
  VDropdownItem,
  VSpace,
} from "@halo-dev/components";
import { useQueryClient } from "@tanstack/vue-query";
import { computed, defineAsyncComponent, ref, watch } from "vue";
import { VueDraggable } from "vue-draggable-plus";
import MemberBadge from "./MemberBadge.vue";

const GroupEditingModal = defineAsyncComponent(() => import("./GroupEditingModal.vue"));
const MemberCreationModal = defineAsyncComponent(() => import("./MemberCreationModal.vue"));
const MemberEditingModal = defineAsyncComponent(() => import("./MemberEditingModal.vue"));

const props = defineProps<{
  groupWithMembers: GroupWithMembers;
  /** 是否允许长按拖动排序（仅「手动顺序」模式下开启） */
  sortable?: boolean;
}>();

const group = computed(() => props.groupWithMembers.group);
const members = computed(() => props.groupWithMembers.members);

// VueDraggable 要往数组里写，而 props 不可变：维护一份本地副本，
// 服务端数据刷新（props 换了数组引用）时重新对齐；正在写序号时不覆盖，
// 否则保存过程中回来的旧顺序会把用户刚拖好的位置抹掉。
const savingOrder = ref(false);
const draggableMembers = ref<Member[]>([]);
watch(
  members,
  (next) => {
    if (!savingOrder.value) draggableMembers.value = [...next];
  },
  { immediate: true },
);

// 拖完松手时 Sortable 仍可能把这一次按压当成 click 传给卡片，
// 不拦住就会在排完序后莫名弹开一个编辑框。
let orderJustChangedAt = 0;

const queryClient = useQueryClient();
const { groups } = useMemberGroupFetch();
const otherGroups = computed(() => groups.value?.filter((i: MemberGroup) => i.metadata.name !== group.value?.metadata.name));

const creationModalVisible = ref(false);
const groupEditingModalVisible = ref(false);
const enabledSelect = ref(false);
const selectedMemberNames = ref<string[]>([]);
const selectedMember = ref<Member | undefined>();
const memberEditingModalVisible = ref(false);

function handleOpenEdit(member: Member) {
  if (Date.now() - orderJustChangedAt < 300) return;
  selectedMember.value = member;
  memberEditingModalVisible.value = true;
}

// 只绑 @end，不绑 @start：vue-draggable-plus 把 onXxx 声明成了 props，
// 传进去会顶掉库内部的同名回调（onStart 负责记录 DOM 快照与克隆数据，
// onUpdate 靠它把新顺序写回 v-model），顶掉之后顺序就存不下来了。
async function handleDragEnd() {
  orderJustChangedAt = Date.now();
  if (savingOrder.value) return;

  // 序号只在分组内比较，跨组拖动会顺手改掉 groupName，所以只在本组内重排。
  // 落库写的是「在本组里的下标」，且只补写位置真的变了的成员：历史上排过序、
  // 中途又新增的成员（序号为空）会一起被补上，不会出现两个同号。
  const snapshot = [...draggableMembers.value];
  if (snapshot.every((member, index) => member.spec?.sortOrder === index)) return;

  savingOrder.value = true;
  const failedNames: string[] = [];
  try {
    // 逐条串行 PATCH：并发写同一批扩展会互相覆盖，顺序保存失败一半比慢一点更糟。
    for (const [index, member] of snapshot.entries()) {
      if (member.spec?.sortOrder === index) continue;
      try {
        await membersCoreApiClient.member.patch(member.metadata.name, [
          { op: "add", path: "/spec/sortOrder", value: index },
        ]);
        if (member.spec) member.spec.sortOrder = index;
      } catch {
        failedNames.push(member.spec?.displayName || member.metadata.name);
      }
    }
  } finally {
    savingOrder.value = false;
  }

  void invalidateMemberViews(queryClient);
  if (failedNames.length) {
    Toast.error(`顺序未保存：${failedNames.join("、")}`);
    return;
  }
  Toast.success("顺序已保存，前台同步显示");
}

function handleSelectPrevious() {
  if (!members.value.length) return;
  const idx = members.value.findIndex((m) => m.metadata.name === selectedMember.value?.metadata.name);
  selectedMember.value = idx > 0 ? members.value[idx - 1] : undefined;
}

function handleSelectNext() {
  if (!members.value.length) return;
  if (!selectedMember.value) { selectedMember.value = members.value[0]; return; }
  const idx = members.value.findIndex((m) => m.metadata.name === selectedMember.value?.metadata.name);
  if (idx < members.value.length - 1) selectedMember.value = members.value[idx + 1];
}

function handleEditingModalClose() {
  memberEditingModalVisible.value = false;
  selectedMember.value = undefined;
}

function handleSelectAll() {
  selectedMemberNames.value = members.value.map((m) => m.metadata.name);
}

function handleDeleteInBatch() {
  Dialog.warning({
    title: "是否确认删除选中的成员？",
    description: "删除之后将无法恢复。",
    confirmType: "danger",
    onConfirm: async () => {
      try {
        // 逐条 await 删除：慢、不原子，中途失败时前面的已经删掉，后面的没动，
        // 而异常又被 Dialog 吞掉，用户只看到按钮转一圈就恢复原样。
        const { data } = await membersBatchApiClient.member.batchDelete(
          selectedMemberNames.value
        );
        if (data.failed > 0) {
          Toast.warning(`已删除 ${data.success} 位，失败 ${data.failed} 位`);
        } else {
          Toast.success(`已删除 ${data.success} 位成员`);
        }
        void invalidateMemberViews(queryClient);
        enabledSelect.value = false;
        selectedMemberNames.value.length = 0;
      } catch (error: any) {
        Toast.error(errorMessage(error, "删除失败"));
      }
    },
  });
}

function handleMoveToGroup(targetGroup: MemberGroup) {
  Dialog.warning({
    title: "移动到分组",
    description: `确认将选中的成员移动到${targetGroup.spec?.displayName}分组吗？`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        const { data } = await membersBatchApiClient.member.batchChangeGroup(
          selectedMemberNames.value,
          targetGroup.metadata.name
        );
        if (data.failed > 0) {
          Toast.warning(`已移动 ${data.success} 位，失败 ${data.failed} 位`);
        } else {
          Toast.success(`已移动 ${data.success} 位成员`);
        }
        void invalidateMemberViews(queryClient);
        enabledSelect.value = false;
        selectedMemberNames.value.length = 0;
      } catch (error: any) {
        Toast.error(errorMessage(error, "移动失败"));
      }
    },
  });
}

function handleDeleteGroup({ deleteMembers }: { deleteMembers: boolean }) {
  const title = deleteMembers ? "删除分组及成员" : "仅删除分组";
  const description = deleteMembers
    ? "将同时删除该分组下所有成员，此操作不可恢复。"
    : "该分组下的成员将变为未分组，此操作不可恢复。";

  Dialog.warning({
    title,
    description,
    confirmType: "danger",
    onConfirm: async () => {
      if (!group.value) return;
      try {
        if (deleteMembers) {
          const names = members.value.map((member) => member.metadata.name);
          if (names.length > 0) {
            await membersBatchApiClient.member.batchDelete(names);
          }
        }
        await membersCoreApiClient.memberGroup.delete(group.value.metadata.name);
        Toast.success("删除成功");
        void invalidateMemberViews(queryClient);
      } catch (error: any) {
        Toast.error(errorMessage(error, "删除失败"));
      }
    },
  });
}
</script>

<template>
  <VCard>
    <template #header>
      <div class=":uno: w-full flex flex-wrap items-center justify-between gap-2 px-4 py-2">
        <div class=":uno: flex flex-wrap items-center gap-3">
          <div class=":uno: text-sm text-gray-900 font-semibold">
            {{ group?.spec?.displayName || "未分组" }}（{{ members.length }}）
          </div>
          <!-- 批量选择模式 -->
          <VSpace v-if="enabledSelect" v-permission="['plugin:members:manage']" class=":uno: flex-wrap">
            <VButton size="sm" @click="handleSelectAll">全选</VButton>
            <VButton size="sm" @click="selectedMemberNames.length = 0">清空</VButton>
            <VDropdown>
              <VButton size="sm" :disabled="selectedMemberNames.length === 0 || !otherGroups?.length">移动</VButton>
              <template #popper>
                <VDropdownItem
                  @click="handleMoveToGroup(item)"
                  v-for="item in otherGroups"
                  :key="item.metadata.name"
                  :value="item.metadata.name"
                >
                  {{ item.spec?.displayName }}
                </VDropdownItem>
              </template>
            </VDropdown>
            <VButton size="sm" type="danger" :disabled="selectedMemberNames.length === 0" @click="handleDeleteInBatch">删除</VButton>
            <VButton size="sm" @click="enabledSelect = false">取消</VButton>
          </VSpace>
          <!-- 普通模式 -->
          <VSpace v-else v-permission="['plugin:members:manage']" class=":uno: flex-wrap">
            <VDropdown v-if="members.length || group">
              <VButton size="sm" ghost aria-label="打开分组操作"><IconMore /></VButton>
              <template #popper>
                <VDropdownItem v-if="members.length" @click="enabledSelect = true">批量选择</VDropdownItem>
                <VDropdownItem v-if="group" @click="groupEditingModalVisible = true">编辑分组</VDropdownItem>
                <VDropdown>
                  <VDropdownItem v-if="group" type="danger">删除分组</VDropdownItem>
                  <template #popper>
                    <VDropdownItem v-if="group" type="danger" @click="handleDeleteGroup({ deleteMembers: false })">仅删除分组</VDropdownItem>
                    <VDropdownItem v-if="group" type="danger" @click="handleDeleteGroup({ deleteMembers: true })">删除分组及成员</VDropdownItem>
                  </template>
                </VDropdown>
              </template>
            </VDropdown>
          </VSpace>
        </div>
        <div>
          <VButton v-permission="['plugin:members:manage']" type="secondary" size="sm" @click="creationModalVisible = true">新建</VButton>
        </div>
      </div>
    </template>
    <div v-if="!members.length" class=":uno: px-4 py-3 text-center text-sm text-gray-500">此分组下暂无成员</div>
    <VueDraggable
      v-else
      v-model="draggableMembers"
      :delay="260"
      :touch-start-threshold="6"
      :animation="160"
      :disabled="!sortable || enabledSelect || savingOrder"
      ghost-class="member-drag-ghost"
      chosen-class="member-drag-chosen"
      drag-class="member-drag-flying"
      class=":uno: grid grid-cols-1 gap-2.5 2xl:grid-cols-5 3xl:grid-cols-6 4xl:grid-cols-7 5xl:grid-cols-8 lg:grid-cols-3 sm:grid-cols-2 xl:grid-cols-4"
      @end="handleDragEnd"
    >
      <MemberBadge
        v-for="member in draggableMembers"
        :key="member.metadata.name"
        :member="member"
        :select-mode="enabledSelect"
        @open-detail="handleOpenEdit(member)"
      >
        <template #checkbox>
          <input type="checkbox" v-model="selectedMemberNames" :value="member.metadata.name" />
        </template>
      </MemberBadge>
    </VueDraggable>
  </VCard>

  <MemberCreationModal v-if="creationModalVisible" :group="group" @close="creationModalVisible = false" />
  <GroupEditingModal v-if="groupEditingModalVisible && group" :group="group" @close="groupEditingModalVisible = false" />
  <MemberEditingModal v-if="memberEditingModalVisible && selectedMember" :member="selectedMember" @close="handleEditingModalClose">
    <template #append-actions>
      <!-- 用原生 button：span 不可键盘聚焦，读屏也读不出这是个可点的东西 -->
      <button
        type="button"
        class=":uno: cursor-pointer rounded px-1 py-0.5 hover:bg-gray-100"
        aria-label="上一个成员"
        title="上一个成员"
        @click="handleSelectPrevious"
      >
        <IconArrowLeft />
      </button>
      <button
        type="button"
        class=":uno: cursor-pointer rounded px-1 py-0.5 hover:bg-gray-100"
        aria-label="下一个成员"
        title="下一个成员"
        @click="handleSelectNext"
      >
        <IconArrowRight />
      </button>
    </template>
  </MemberEditingModal>
</template>

<style scoped>
/* 拖动状态：MemberBadge 自带 .member-badge:hover 与本条同特异性，
   两个组件的 CSS 分块先后不保证，靠顺序压不住，这里用 !important 固定。 */
.member-drag-ghost {
  opacity: 0.3 !important;
  background: rgb(226 232 240) !important;
  border-style: dashed !important;
  border-color: rgb(148 163 184) !important;
}

.member-drag-chosen {
  border-color: rgb(59 130 246) !important;
  box-shadow: 0 6px 16px rgb(15 23 42 / 0.18) !important;
  cursor: grabbing;
}

.member-drag-flying {
  opacity: 0.9 !important;
  transform: rotate(1.5deg);
  box-shadow: 0 10px 24px rgb(15 23 42 / 0.22) !important;
}
</style>
