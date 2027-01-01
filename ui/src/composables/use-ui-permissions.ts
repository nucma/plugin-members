import { axiosInstance } from "@halo-dev/api-client";
import { useQuery } from "@tanstack/vue-query";
import { computed, ref, type ComputedRef } from "vue";

const UI_PERMISSIONS_ANNOTATION = "rbac.authorization.halo.run/ui-permissions";

export const QK_CURRENT_USER = "plugin:members:current-user";

/**
 * 同页多个组件都渲染 UiPermissionsError 时只允许第一个挂载者显示横幅（HALO-251）。
 * 登记所有已挂载实例，首个挂载者持有展示权；owner 卸载时自动移交给下一个仍在挂载的实例，
 * 既不会出现两条重复横幅，也不会变成零条。
 */
export const permissionsErrorBannerOwners = ref<symbol[]>([]);
export const permissionsErrorBannerOwner = computed(
  () => permissionsErrorBannerOwners.value[0] ?? null,
);

export function registerPermissionsErrorBanner(owner: symbol) {
  if (!permissionsErrorBannerOwners.value.includes(owner)) {
    permissionsErrorBannerOwners.value = [
      ...permissionsErrorBannerOwners.value,
      owner,
    ];
  }
}

export function unregisterPermissionsErrorBanner(owner: symbol) {
  permissionsErrorBannerOwners.value = permissionsErrorBannerOwners.value.filter(
    (item) => item !== owner,
  );
}

interface CurrentUserResponse {
  user?: { metadata?: { name?: string } };
  roles?: Array<{
    metadata?: { name?: string; annotations?: Record<string, string> };
  }>;
}

/**
 * 读取当前账号的 UI 权限（角色注解里的 `ui-permissions`）。
 *
 * 控制台的 `v-permission` 指令只能作用在元素上，管不到 `VTabbar` 的 items 这类数据，
 * 而 `stores.currentUser()` 在插件上下文里并不保证已经载入（实测为空，权限判断会
 * 一直是「未知」）。这里直接读 `/users/-`：任何能进控制台的账号都能读自己，
 * 一次请求、缓存到会话结束。
 *
 * 请求未完成或读取失败时 `permissions` 为 null，`can()` 按无权限处理（后端已强制校验）；读取成功后按实际权限收敛。
 */
export function useUiPermissions() {
  const { data, isError, isLoading, refetch } = useQuery({
    queryKey: [QK_CURRENT_USER],
    queryFn: async () => {
      const { data } = await axiosInstance.get<CurrentUserResponse>(
        "/apis/api.console.halo.run/v1alpha1/users/-",
      );
      return data;
    },
    staleTime: Infinity,
    retry: 1,
  });

  const permissions: ComputedRef<Set<string> | null> = computed(() => {
    const roles = data.value?.roles;
    if (!roles) {
      return null;
    }
    const granted = new Set<string>();
    for (const role of roles) {
      const raw = role.metadata?.annotations?.[UI_PERMISSIONS_ANNOTATION];
      if (!raw) {
        continue;
      }
      try {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          parsed.forEach((item) => granted.add(String(item)));
        }
      } catch {
        // 注解写坏不该让控制台白屏，忽略这条角色即可。
      }
    }
    return granted;
  });

  /** 超级管理员角色是通配 `*`，与 v-permission 指令的处理保持一致；权限未读到时按无权限收敛（fail-closed）。 */
  function can(permission: string) {
    if (!permissions.value) {
      return false;
    }
    return permissions.value.has("*") || permissions.value.has(permission);
  }

  /** 权限读取失败时，管理入口按 fail-closed 隐藏；调用方应展示错误提示与重试，避免管理员误以为插件坏了（HALO-200）。 */
  return { permissions, can, isError, isLoading, refetch };
}
