<script lang="ts" setup>
import {
  permissionsErrorBannerOwner,
  useUiPermissions,
} from "@/composables/use-ui-permissions";
import { VButton } from "@halo-dev/components";
import { computed, onMounted, onUnmounted } from "vue";

// 与页面共用同一个 /users/- 查询缓存（queryKey 相同）：
// 读取失败时显示错误提示与重试，而不是让管理入口静默消失（HALO-200）。
const { isError, isLoading, refetch } = useUiPermissions();

// 同页只渲染一条权限错误横幅：首个挂载的组件持有展示权，卸载后释放（HALO-251）
const owner = Symbol("UiPermissionsError");
onMounted(() => {
  if (permissionsErrorBannerOwner.value === null) {
    permissionsErrorBannerOwner.value = owner;
  }
});
onUnmounted(() => {
  if (permissionsErrorBannerOwner.value === owner) {
    permissionsErrorBannerOwner.value = null;
  }
});
const shouldShow = computed(
  () => isError.value && permissionsErrorBannerOwner.value === owner,
);
</script>

<template>
  <div
    v-if="shouldShow"
    class=":uno: mb-4 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-700"
    role="alert"
  >
    <span>读取当前账号权限失败，管理按钮已暂时隐藏（后端仍会校验权限）。</span>
    <VButton size="xs" type="secondary" :loading="isLoading" @click="refetch()">
      重试
    </VButton>
  </div>
</template>
