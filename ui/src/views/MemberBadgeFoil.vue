<script lang="ts" setup>
import ListFilterSelect from "@/components/ListFilterSelect.vue";
import { axiosInstance } from "@halo-dev/api-client";
import { Toast, VButton, VCard, VLoading, VPageHeader } from "@halo-dev/components";
import { useQuery, useQueryClient } from "@tanstack/vue-query";
import { ref } from "vue";

/*
 * 黑金工作证金箔设置页（成员管理 → 工作证金箔）。
 * 数据存在成员插件 ConfigMap 的 data.display JSON 里（与 display 设置组同源）。
 * 注意：/plugins/PluginMembers/setting 是 Halo 生成的只读 Setting schema，
 * 只支持 GET，PUT 会 404；真正可写的是 ConfigMap。主题侧通过公开 config API 读取。
 */
const CONFIGMAP_URL = "/api/v1alpha1/configmaps/plugin-members-configmap";
const queryKey = ["plugin-members-display-configmap"];
const queryClient = useQueryClient();
const saving = ref(false);
const desktop = ref<string | undefined>("video");
const mobile = ref<string | undefined>("canvas");

/** 从 ConfigMap 的 data.display JSON 里取两个字段；兼容 value 为对象或字符串。 */
function readDisplay(data: Record<string, unknown>): Record<string, unknown> {
  const raw = data?.display;
  if (!raw) return {};
  if (typeof raw === "string") {
    try { return JSON.parse(raw); } catch { return {}; }
  }
  return raw as Record<string, unknown>;
}

const desktopOptions = [
  { label: "视频（推荐｜主线程零开销，约 32MB）", value: "video" },
  { label: "Canvas（不占流量）", value: "canvas" },
  { label: "关闭（只留暗底，无飘落彩带）", value: "none" },
];
const mobileOptions = [
  { label: "Canvas（推荐｜0 流量）", value: "canvas" },
  { label: "视频（更省 CPU，但吃流量）", value: "video" },
  { label: "关闭（只留暗底，无飘落彩带）", value: "none" },
];

const { isLoading } = useQuery({
  queryKey,
  queryFn: async () => {
    const { data } = await axiosInstance.get(CONFIGMAP_URL);
    const display = readDisplay(data?.data);
    desktop.value = String(display.badgeFoilDesktop || "video");
    mobile.value = String(display.badgeFoilMobile || "canvas");
    return data;
  },
});

async function save() {
  saving.value = true;
  try {
    const { data: cm } = await axiosInstance.get(CONFIGMAP_URL);
    const display = readDisplay(cm?.data);
    display.badgeFoilDesktop = desktop.value;
    display.badgeFoilMobile = mobile.value;
    cm.data = cm.data || {};
    cm.data.display = JSON.stringify(display);
    await axiosInstance.put(CONFIGMAP_URL, cm);
    await queryClient.invalidateQueries({ queryKey });
    Toast.success("工作证金箔设置已保存");
  } catch (e) {
    const detail = (e as { response?: { data?: { detail?: string; message?: string } } })?.response?.data;
    Toast.error(`保存失败：${detail?.detail || detail?.message || "请稍后重试"}`);
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <VPageHeader title="工作证金箔">
    <template #actions>
      <VButton size="sm" type="secondary" @click="$router.push('/members')">返回成员管理</VButton>
      <VButton type="secondary" :loading="saving" @click="save">保存设置</VButton>
    </template>
  </VPageHeader>

  <div class=":uno: space-y-4 p-4">
    <div class=":uno: rounded-lg border border-gray-200 bg-white/90 p-4 text-sm text-gray-600 shadow-sm">
      <div class=":uno: mb-1 font-semibold text-gray-900">控制黑金工作证弹层的飘落金箔（彩带）</div>
      设置只在打开工作证时生效。系统开启「减少动效」时始终按关闭处理；手机端在弱网/低核设备上即使选视频也会自动降为 Canvas。
      <div class=":uno: mt-1 text-xs text-gray-500">电脑与手机分开设置：桌面端（≥1024px 且精确指针）走「电脑」，窄屏或触摸设备走「手机」。</div>
    </div>

    <VLoading v-if="isLoading" />

    <template v-else>
      <VCard>
        <template #header>
          <div class=":uno: flex w-full flex-wrap items-center justify-between gap-2 px-4 py-2">
            <div class=":uno: font-semibold text-gray-900">黑金工作证 · 电脑</div>
          </div>
        </template>
        <div class=":uno: flex flex-wrap items-center gap-4 px-4 py-4">
          <ListFilterSelect v-model="desktop" label="播放方式" :items="desktopOptions" />
          <span class=":uno: text-xs text-gray-500">桌面端（≥1024px 且精确指针）使用这一项</span>
        </div>
      </VCard>

      <VCard>
        <template #header>
          <div class=":uno: flex w-full flex-wrap items-center justify-between gap-2 px-4 py-2">
            <div class=":uno: font-semibold text-gray-900">黑金工作证 · 手机</div>
          </div>
        </template>
        <div class=":uno: flex flex-wrap items-center gap-4 px-4 py-4">
          <ListFilterSelect v-model="mobile" label="播放方式" :items="mobileOptions" />
          <span class=":uno: text-xs text-gray-500">窄屏（&lt;1024px）或触摸设备走这一项</span>
        </div>
      </VCard>
    </template>
  </div>
</template>
