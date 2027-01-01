<script lang="ts" setup>
import { useUiPermissions } from "@/composables/use-ui-permissions";
import { VButton } from "@halo-dev/components";

// 与页面共用同一个 /users/- 查询缓存（queryKey 相同）：
// 读取失败时显示错误提示与重试，而不是让管理入口静默消失（HALO-200）。
const { isError, isLoading, refetch } = useUiPermissions();
</script>

<template>
  <div
    v-if="isError"
    class=":uno: mb-4 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-700"
    role="alert"
  >
    <span>读取当前账号权限失败，管理按钮已暂时隐藏（后端仍会校验权限）。</span>
    <VButton size="xs" type="secondary" :loading="isLoading" @click="refetch()">
      重试
    </VButton>
  </div>
</template>
